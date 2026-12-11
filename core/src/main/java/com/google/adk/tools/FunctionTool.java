/*
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.agents.InvocationContext;
import com.google.adk.sessions.StateSchemaException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.FunctionDeclaration;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** FunctionTool implements a customized function calling tool. */
public class FunctionTool extends BaseTool {

  private static final Logger logger = LoggerFactory.getLogger(FunctionTool.class);

  private final @Nullable Object instance;
  private final Method func;
  private volatile DeclarationState declarationState;
  private final boolean requireConfirmation;
  private final ObjectMapper objectMapper;

  public static FunctionTool create(Object instance, Method func) {
    return create(instance, func, /* requireConfirmation= */ false);
  }

  public static FunctionTool create(Object instance, Method func, boolean requireConfirmation) {
    return create(instance, func, requireConfirmation, false);
  }

  public static FunctionTool create(
      Object instance, Method func, boolean requireConfirmation, boolean isLongRunning) {
    if (!areParametersAnnotatedWithSchema(func) && wasCompiledWithDefaultParameterNames(func)) {
      logger.error(
          """
          Functions used in tools must have their parameters annotated with @Schema or at least
           the code must be compiled with the -parameters flag as a fallback. Your function
           tool will likely not work as expected and exit at runtime.
          """);
    }
    if (!Modifier.isStatic(func.getModifiers()) && !func.getDeclaringClass().isInstance(instance)) {
      throw new IllegalArgumentException(
          String.format(
              "The instance provided is not an instance of the declaring class of the method."
                  + " Expected: %s, Actual: %s",
              func.getDeclaringClass().getName(), instance.getClass().getName()));
    }
    return new FunctionTool(
        instance, func, isLongRunning, /* requireConfirmation= */ requireConfirmation);
  }

  public static FunctionTool create(Method func) {
    return create(func, /* requireConfirmation= */ false);
  }

  public static FunctionTool create(Method func, boolean requireConfirmation) {
    return create(func, requireConfirmation, false);
  }

  public static FunctionTool create(
      Method func, boolean requireConfirmation, boolean isLongRunning) {
    if (!areParametersAnnotatedWithSchema(func) && wasCompiledWithDefaultParameterNames(func)) {
      logger.error(
          """
          Functions used in tools must have their parameters annotated with @Schema or at least
           the code must be compiled with the -parameters flag as a fallback. Your function
           tool will likely not work as expected and exit at runtime.
          """);
    }
    if (!Modifier.isStatic(func.getModifiers())) {
      throw new IllegalArgumentException("The method provided must be static.");
    }
    return new FunctionTool(null, func, isLongRunning, requireConfirmation);
  }

  public static FunctionTool create(Class<?> cls, String methodName) {
    return create(cls, methodName, /* requireConfirmation= */ false);
  }

  public static FunctionTool create(Class<?> cls, String methodName, boolean requireConfirmation) {
    return create(cls, methodName, requireConfirmation, false);
  }

  public static FunctionTool create(
      Class<?> cls, String methodName, boolean requireConfirmation, boolean isLongRunning) {
    for (Method method : cls.getMethods()) {
      if (method.getName().equals(methodName) && Modifier.isStatic(method.getModifiers())) {
        return create(null, method, requireConfirmation, isLongRunning);
      }
    }
    throw new IllegalArgumentException(
        String.format("Static method %s not found in class %s.", methodName, cls.getName()));
  }

  public static FunctionTool create(Object instance, String methodName) {
    return create(instance, methodName, /* requireConfirmation= */ false);
  }

  public static FunctionTool create(
      Object instance, String methodName, boolean requireConfirmation) {
    return create(instance, methodName, requireConfirmation, false);
  }

  public static FunctionTool create(
      Object instance, String methodName, boolean requireConfirmation, boolean isLongRunning) {
    Class<?> cls = instance.getClass();
    for (Method method : cls.getMethods()) {
      if (method.getName().equals(methodName) && !Modifier.isStatic(method.getModifiers())) {
        return create(instance, method, requireConfirmation, isLongRunning);
      }
    }
    throw new IllegalArgumentException(
        String.format("Instance method %s not found in class %s.", methodName, cls.getName()));
  }

  private static boolean areParametersAnnotatedWithSchema(Method func) {
    for (Parameter parameter : func.getParameters()) {
      if (!parameter.isAnnotationPresent(Annotations.Schema.class)
          || parameter.getAnnotation(Annotations.Schema.class).name().isEmpty()) {
        return false;
      }
    }
    return true;
  }

  // Rough check to see if the code wasn't compiled with the -parameters flag.
  private static boolean wasCompiledWithDefaultParameterNames(Method func) {
    for (Parameter parameter : func.getParameters()) {
      String parameterName = parameter.getName();
      if (!parameterName.matches("arg\\d+")) {
        return false;
      }
    }
    return true;
  }

  protected FunctionTool(@Nullable Object instance, Method func, boolean isLongRunning) {
    this(
        instance, func, isLongRunning, /* requireConfirmation= */ false, JsonBaseModel.getMapper());
  }

  protected FunctionTool(
      @Nullable Object instance, Method func, boolean isLongRunning, boolean requireConfirmation) {
    this(instance, func, isLongRunning, requireConfirmation, JsonBaseModel.getMapper());
  }

  protected FunctionTool(
      @Nullable Object instance, Method func, boolean isLongRunning, ObjectMapper objectMapper) {
    this(instance, func, isLongRunning, /* requireConfirmation= */ false, objectMapper);
  }

  /**
   * Creates a tool without changing the supplied mapper. Object-property {@code @Schema}
   * annotations use a shared, isolated view of its configuration. Modules and features configured
   * through mapper APIs after construction are picked up by subsequent tool operations. Complete
   * configuration before concurrent use, as required by Jackson.
   *
   * <p>Mix-ins, subtype registrations, default visibility/inclusion/setter/mergeable/leniency
   * settings, {@code configOverride(Class)}, {@code coercionConfigFor(...)} and {@code
   * coercionConfigDefaults()} must be configured before the first tool or schema operation;
   * in-place changes to these settings are not tracked. Each invocation uses the same resolved
   * mapper for its arguments and result, including deferred {@code Single}/{@code Maybe} results.
   *
   * <p>Tool views are selected from declared property types only. Annotations found only on
   * polymorphic subtypes or runtime values behind {@code Object} or raw containers do not activate
   * a view. Declare the annotated DTO or a typed container directly when property-level
   * {@code @Schema} support is needed. Without a tool view, wrapped results retain their original
   * Java values.
   *
   * <p>For annotated types, mapper subclasses that inherit {@code ObjectMapper.copy()} or {@code
   * JsonMapper.copy()} are copied as Jackson configuration. Subclasses with additional behavior
   * should implement {@code copy()} to preserve that behavior in the tool view.
   */
  protected FunctionTool(
      @Nullable Object instance,
      Method func,
      boolean isLongRunning,
      boolean requireConfirmation,
      ObjectMapper objectMapper) {
    super(
        func.isAnnotationPresent(Annotations.Schema.class)
                && !func.getAnnotation(Annotations.Schema.class).name().isEmpty()
            ? func.getAnnotation(Annotations.Schema.class).name()
            : func.getName(),
        func.isAnnotationPresent(Annotations.Schema.class)
            ? func.getAnnotation(Annotations.Schema.class).description()
            : "",
        isLongRunning);
    boolean isStatic = Modifier.isStatic(func.getModifiers());
    if (isStatic && instance != null) {
      throw new IllegalArgumentException("Static function tool must not have an instance.");
    } else if (!isStatic && instance == null) {
      throw new IllegalArgumentException("Instance function tool must have an instance.");
    }

    this.instance = instance;
    this.func = func;
    this.objectMapper = objectMapper;
    this.declarationState = buildDeclaration(toolMapper());
    this.requireConfirmation = requireConfirmation;
  }

  @Override
  public Optional<FunctionDeclaration> declaration() {
    ToolSchemaObjectMapper.ResolvedMapper resolved = toolMapper();
    DeclarationState state = declarationState;
    if (state.mapper() != resolved.mapper() || state.configuration() != resolved.configuration()) {
      state = buildDeclaration(resolved);
      declarationState = state;
    }
    return Optional.of(state.declaration());
  }

  private DeclarationState buildDeclaration(ToolSchemaObjectMapper.ResolvedMapper resolved) {
    return new DeclarationState(
        resolved.mapper(),
        resolved.configuration(),
        FunctionCallingUtils.buildFunctionDeclaration(
            func, ImmutableList.of("toolContext", "inputStream"), resolved));
  }

  private ToolSchemaObjectMapper.ResolvedMapper toolMapper() {
    return ToolSchemaObjectMapper.forMethod(objectMapper, func);
  }

  private record DeclarationState(
      ObjectMapper mapper, Object configuration, FunctionDeclaration declaration) {}

  /** Returns the underlying function {@link Method}. */
  public Method func() {
    return func;
  }

  /** Returns the underlying function's {@link Object} instance if present. */
  @Nullable Object instance() {
    return instance;
  }

  /** Returns whether the function requires confirmation */
  boolean requireConfirmation() {
    return requireConfirmation;
  }

  /** Returns true if the wrapped function returns a Flowable and can be used for streaming. */
  public boolean isStreaming() {
    Type returnType = func.getGenericReturnType();
    if (returnType instanceof ParameterizedType parameterizedType) {
      if (parameterizedType.getRawType() instanceof Class<?> rawType) {
        return Flowable.class.isAssignableFrom(rawType);
      }
    }
    return false;
  }

  /**
   * Calls the function. An exception the function throws becomes a generic error result, except a
   * {@link StateSchemaException} from a state write, which fails the returned {@code Single}.
   */
  @Override
  public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
    try {
      if (requireConfirmation) {
        if (toolContext.toolConfirmation().isEmpty()) {
          toolContext.requestConfirmation(
              String.format(
                  "Please approve or reject the tool call %s() by responding with a"
                      + " FunctionResponse with an expected ToolConfirmation payload.",
                  name()));
          // Python ends every turn here; limit to workflow nodes to keep other agents unchanged.
          if (toolContext.invocationContext().nodePath().isPresent()) {
            toolContext.eventActions().setSkipSummarization(true);
          }
          return Single.just(
              ImmutableMap.of(
                  "error", "This tool call requires confirmation, please approve or reject."));
        } else if (!toolContext.toolConfirmation().get().confirmed()) {
          return Single.just(ImmutableMap.of("error", "This tool call is rejected."));
        }
      }
      ObjectMapper mapper = toolMapper().mapper();
      return this.call(args, toolContext, mapper).defaultIfEmpty(ImmutableMap.of());
    } catch (Exception e) {
      // As in Python, a state schema rejection fails the call instead of becoming its result.
      if (e instanceof InvocationTargetException && e.getCause() instanceof StateSchemaException) {
        return Single.error(e.getCause());
      }
      logger.error("Exception occurred while calling function tool: " + func.getName(), e);
      return Single.just(
          ImmutableMap.of("status", "error", "message", "An internal error occurred."));
    }
  }

  private Maybe<Map<String, Object>> call(
      Map<String, Object> args, ToolContext toolContext, ObjectMapper mapper)
      throws IllegalAccessException, InvocationTargetException {
    Object[] arguments = buildArguments(args, toolContext, null, mapper);
    Object result = func.invoke(instance, arguments);
    if (result == null || isEmptyOptional(result)) {
      return Maybe.empty();
    } else if (result instanceof Maybe) {
      return ((Maybe<?>) result)
          .filter(data -> !isEmptyOptional(data))
          .map(value -> convertToMapOrResult(value, mapper));
    } else if (result instanceof Single) {
      return ((Single<?>) result)
          .toMaybe()
          .filter(data -> !isEmptyOptional(data))
          .map(value -> convertToMapOrResult(value, mapper));
    } else {
      return Maybe.just(convertToMapOrResult(result, mapper));
    }
  }

  private Map<String, Object> convertToMapOrResult(Object value, ObjectMapper mapper) {
    if (value instanceof Optional) {
      value = ((Optional<?>) value).get();
    }
    try {
      Map<String, Object> map =
          mapper.convertValue(value, new TypeReference<Map<String, Object>>() {});
      if (map == null) {
        return ImmutableMap.of();
      }
      return map;
    } catch (IllegalArgumentException e) {
      // Conversion to map failed, in this case we follow
      // https://google.github.io/adk-docs/tools-custom/function-tools/#return-type and return
      // the { "result": $result }
      return ImmutableMap.of(
          "result",
          ToolSchemaObjectMapper.isSchemaMapper(mapper)
              ? mapper.convertValue(value, Object.class)
              : value);
    }
  }

  private static boolean isEmptyOptional(Object value) {
    return value instanceof Optional && ((Optional<?>) value).isEmpty();
  }

  @SuppressWarnings("unchecked")
  public Flowable<Map<String, Object>> callLive(
      Map<String, Object> args, ToolContext toolContext, InvocationContext invocationContext)
      throws IllegalAccessException, InvocationTargetException {
    ObjectMapper mapper = toolMapper().mapper();
    Object[] arguments = buildArguments(args, toolContext, invocationContext, mapper);
    Object result = func.invoke(instance, arguments);
    if (result instanceof Flowable) {
      return (Flowable<Map<String, Object>>) result;
    } else {
      throw new IllegalArgumentException(
          "callLive was called but the underlying function does not return a Flowable.");
    }
  }

  @SuppressWarnings("unchecked") // For tool parameter type casting.
  private @Nullable Object resolveArgumentValue(
      @Nullable Object argValue,
      Class<?> paramType,
      Type parameterizedType,
      String paramName,
      ObjectMapper mapper) {
    if (paramType.equals(List.class)) {
      if (argValue instanceof List) {
        Type type = ((ParameterizedType) parameterizedType).getActualTypeArguments()[0];
        Class<?> typeArgClass = getTypeClass(type, paramName);
        return createList((List<Object>) argValue, typeArgClass, mapper);
      }
    } else if (argValue instanceof Map) {
      return mapper.convertValue(argValue, paramType);
    }
    return castValue(argValue, paramType, mapper);
  }

  @SuppressWarnings("unchecked") // For tool parameter type casting.
  private Object[] buildArguments(
      Map<String, Object> args,
      ToolContext toolContext,
      @Nullable InvocationContext invocationContext,
      ObjectMapper mapper) {
    Parameter[] parameters = func.getParameters();
    Object[] arguments = new Object[parameters.length];
    for (int i = 0; i < parameters.length; i++) {
      String paramName =
          parameters[i].isAnnotationPresent(Annotations.Schema.class)
                  && !parameters[i].getAnnotation(Annotations.Schema.class).name().isEmpty()
              ? parameters[i].getAnnotation(Annotations.Schema.class).name()
              : parameters[i].getName();
      if ("toolContext".equals(paramName)) {
        arguments[i] = toolContext;
        continue;
      }
      if ("inputStream".equals(paramName)) {
        if (invocationContext != null
            && invocationContext.activeStreamingTools().containsKey(this.name())
            && invocationContext.activeStreamingTools().get(this.name()).stream() != null) {
          arguments[i] = invocationContext.activeStreamingTools().get(this.name()).stream();
        } else {
          arguments[i] = null;
        }
        continue;
      }
      Annotations.Schema schema = parameters[i].getAnnotation(Annotations.Schema.class);
      Class<?> paramType = parameters[i].getType();
      if (!args.containsKey(paramName)) {
        if (schema != null && schema.optional()) {
          if (paramType.equals(Optional.class)) {
            arguments[i] = Optional.empty();
          } else {
            arguments[i] = null;
          }
          continue;
        } else {
          throw new IllegalArgumentException(
              String.format(
                  "The parameter '%s' was not found in the arguments provided by the model.",
                  paramName));
        }
      }
      Object argValue = args.get(paramName);
      if (paramType.equals(Optional.class)) {
        if (argValue == null) {
          arguments[i] = Optional.empty();
        } else {
          Type innerType;
          Type paramParameterizedType = parameters[i].getParameterizedType();
          if (paramParameterizedType instanceof ParameterizedType pType) {
            innerType = pType.getActualTypeArguments()[0];
          } else {
            innerType = Object.class;
          }
          Class<?> innerClass = getTypeClass(innerType, paramName);
          Object resolvedValue =
              resolveArgumentValue(argValue, innerClass, innerType, paramName, mapper);
          arguments[i] = Optional.ofNullable(resolvedValue);
        }
      } else {
        arguments[i] =
            resolveArgumentValue(
                argValue, paramType, parameters[i].getParameterizedType(), paramName, mapper);
      }
    }
    return arguments;
  }

  private static Class<?> getTypeClass(Type type, String paramName) {
    if (type instanceof Class) {
      // Case 1: The argument is a simple class like String, Integer, etc.
      return (Class<?>) type;
    } else if (type instanceof ParameterizedType pType) {
      // Case 2: The argument is another parameterized type like Map<String, Integer>
      return (Class<?>) pType.getRawType(); // Get the raw class (e.g., Map)
    } else {
      throw new IllegalArgumentException(
          String.format("Unsupported parameterized type %s for '%s'", type, paramName));
    }
  }

  private List<Object> createList(List<Object> values, Class<?> type, ObjectMapper mapper) {
    List<Object> list = new ArrayList<>();
    // List of parameterized type is not supported.
    if (type == null) {
      return list;
    }
    Class<?> cls = type;
    for (Object value : values) {
      if (cls == Integer.class
          || cls == Long.class
          || cls == Double.class
          || cls == Float.class
          || cls == Boolean.class
          || cls == String.class) {
        list.add(castValue(value, cls, mapper));
      } else {
        list.add(mapper.convertValue(value, type));
      }
    }
    return list;
  }

  private Object castValue(Object value, Class<?> type, ObjectMapper mapper) {
    if (type.equals(Integer.class) || type.equals(int.class)) {
      if (value instanceof Integer) {
        return value;
      }
    }
    if (type.equals(Long.class) || type.equals(long.class)) {
      if (value instanceof Long) {
        return value;
      }
      if (value instanceof Integer i) {
        return i.longValue();
      }
    } else if (type.equals(Double.class) || type.equals(double.class)) {
      if (value instanceof Double d) {
        return d.doubleValue();
      }
      if (value instanceof Float f) {
        return f.doubleValue();
      }
      if (value instanceof Integer i) {
        return i.doubleValue();
      }
      if (value instanceof Long l) {
        return l.doubleValue();
      }
    } else if (type.equals(Float.class) || type.equals(float.class)) {
      if (value instanceof Double d) {
        return d.floatValue();
      }
      if (value instanceof Float f) {
        return f.floatValue();
      }
      if (value instanceof Integer i) {
        return i.floatValue();
      }
      if (value instanceof Long l) {
        return l.floatValue();
      }
    } else if (type.equals(Boolean.class) || type.equals(boolean.class)) {
      if (value instanceof Boolean) {
        return value;
      }
    } else if (type.equals(String.class)) {
      if (value instanceof String) {
        return value;
      }
    }
    return mapper.convertValue(value, type);
  }
}
