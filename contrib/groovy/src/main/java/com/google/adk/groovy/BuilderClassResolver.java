/*
 * Copyright 2026 Google LLC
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

package com.google.adk.groovy;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.codehaus.groovy.ast.AnnotationNode;
import org.codehaus.groovy.ast.ClassHelper;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ConstructorNode;
import org.codehaus.groovy.ast.ImportNode;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.Parameter;
import org.jspecify.annotations.Nullable;

/**
 * Resolves ADK and Google GenAI builder classes and verifies builder capabilities from Groovy AST
 * {@link ClassNode} metadata.
 */
final class BuilderClassResolver {

  private static final String ADK_PACKAGE_PREFIX = "com.google.adk.";
  private static final String GENAI_PACKAGE_PREFIX = "com.google.genai.";
  private static final ClassNode CLOSURE_TYPE = ClassHelper.CLOSURE_TYPE;
  private static final ClassNode FUNCTIONAL_INTERFACE_TYPE =
      ClassHelper.make(FunctionalInterface.class);

  /**
   * Describes how to instantiate and invoke a builder for a resolved target class.
   *
   * @param targetType the product type being built (for example, {@code LlmAgent})
   * @param builderType the builder type returned by {@code builder(...)} or instantiated directly
   * @param usesStaticFactory {@code true} if {@code targetType.builder(...)} exists; {@code false}
   *     if {@code new Builder(...)} should be used directly (for example, {@code AgentExecutor})
   */
  record BuilderSpec(ClassNode targetType, ClassNode builderType, boolean usesStaticFactory) {}

  private final ModuleNode module;
  private final ClassLoader classLoader;
  private final Map<String, Optional<ClassNode>> classCache = new HashMap<>();
  private final Map<String, Optional<ClassNode>> simpleNameCache = new HashMap<>();

  BuilderClassResolver(ModuleNode module, ClassLoader classLoader) {
    this.module = module;
    this.classLoader = classLoader;
  }

  /** Returns {@code true} if {@code type} belongs to {@code com.google.adk.*} or {@code com.google.genai.*}. */
  static boolean isTargetPackage(@Nullable ClassNode type) {
    if (type == null) {
      return false;
    }
    String name = type.redirect().getName();
    return name.startsWith(ADK_PACKAGE_PREFIX) || name.startsWith(GENAI_PACKAGE_PREFIX);
  }

  /** Resolves an unqualified class name using imports, same-package classes, and star imports. */
  @Nullable ClassNode resolveSimpleName(String name) {
    Optional<ClassNode> cached = simpleNameCache.get(name);
    if (cached != null) {
      return cached.orElse(null);
    }
    ClassNode resolved = resolveSimpleNameUncached(name);
    simpleNameCache.put(name, Optional.ofNullable(resolved));
    return resolved;
  }

  private @Nullable ClassNode resolveSimpleNameUncached(String name) {
    // 1. Explicit imports (including aliases like `import ...LlmAgent as MyAgent`).
    for (ImportNode imp : module.getImports()) {
      if (name.equals(imp.getAlias()) && imp.getType() != null) {
        return imp.getType().redirect();
      }
    }

    // 2. Static imports referencing a nested static class (e.g., `import static ...Question.Choice`).
    ImportNode staticImp = module.getStaticImports().get(name);
    if (staticImp != null && staticImp.getType() != null && staticImp.getFieldName() != null) {
      ClassNode nested =
          loadClass(staticImp.getType().redirect().getName() + "$" + staticImp.getFieldName());
      if (nested != null) {
        return nested;
      }
    }

    // 3. Same-package classes.
    if (module.hasPackageName()) {
      String pkg = normalizePackagePrefix(module.getPackageName());
      for (ClassNode cls : module.getClasses()) {
        if (cls.getName().equals(pkg + name)) {
          return cls;
        }
      }
      ClassNode samePkg = loadClass(pkg + name);
      if (samePkg != null) {
        return samePkg;
      }
    } else {
      for (ClassNode cls : module.getClasses()) {
        if (cls.getName().equals(name)) {
          return cls;
        }
      }
    }

    // 4. Star imports (e.g., `import com.google.adk.agents.*`).
    for (ImportNode star : module.getStarImports()) {
      String pkg = normalizePackagePrefix(star.getPackageName());
      ClassNode candidate = loadClass(pkg + name);
      if (candidate != null) {
        return candidate;
      }
    }

    // 5. Static star imports (e.g., `import static com.google.adk.classifiers.Question.*`).
    for (ImportNode staticStar : module.getStaticStarImports().values()) {
      if (staticStar.getType() != null) {
        ClassNode candidate = loadClass(staticStar.getType().redirect().getName() + "$" + name);
        if (candidate != null) {
          return candidate;
        }
      }
    }

    return null;
  }

  /** Resolves a nested class {@code outer$innerName}. */
  @Nullable ClassNode resolveInnerClass(@Nullable ClassNode outer, String innerName) {
    if (outer == null) {
      return null;
    }
    return loadClass(outer.redirect().getName() + "$" + innerName);
  }

  /**
   * Resolves a dot-qualified class name such as {@code com.google.adk.agents.LlmAgent} or a
   * dot-qualified nested class such as {@code com.google.adk.classifiers.Question.Choice}.
   */
  @Nullable ClassNode resolveQualifiedName(String fqcn) {
    ClassNode direct = loadClass(fqcn);
    if (direct != null) {
      return direct;
    }
    // Convert trailing `.Inner` segments to `$Inner` for nested classes.
    String candidate = fqcn;
    for (int attempt = 0; attempt < 3; attempt++) {
      int lastDot = candidate.lastIndexOf('.');
      if (lastDot < 0) {
        break;
      }
      candidate = candidate.substring(0, lastDot) + "$" + candidate.substring(lastDot + 1);
      ClassNode nested = loadClass(candidate);
      if (nested != null) {
        return nested;
      }
    }
    return null;
  }

  /**
   * Finds a builder specification for {@code targetClass} accepting {@code leadingArgCount}
   * arguments before the configuration closure, or {@code null} if {@code targetClass} is not an
   * eligible ADK/GenAI builder-backed class.
   */
  @Nullable BuilderSpec findBuilderSpec(@Nullable ClassNode targetClass, int leadingArgCount) {
    if (!isTargetPackage(targetClass)) {
      return null;
    }
    ClassNode target = targetClass.redirect();

    // Primary: public static builder(...) returning a type with public non-void build().
    List<MethodNode> builderMethods = target.getMethods("builder");
    BuilderSpec staticSpec = findStaticBuilderSpec(target, builderMethods, leadingArgCount, false);
    if (staticSpec != null) {
      return staticSpec;
    }
    staticSpec = findStaticBuilderSpec(target, builderMethods, leadingArgCount, true);
    if (staticSpec != null) {
      return staticSpec;
    }

    // Fallback: public static non-abstract nested `Builder` class (e.g., AgentExecutor).
    ClassNode nestedBuilder = resolveInnerClass(target, "Builder");
    if (nestedBuilder != null
        && !nestedBuilder.isInterface()
        && Modifier.isPublic(nestedBuilder.getModifiers())
        && Modifier.isStatic(nestedBuilder.getModifiers())
        && !Modifier.isAbstract(nestedBuilder.getModifiers())
        && hasMatchingPublicConstructor(nestedBuilder, leadingArgCount)
        && hasPublicBuildMethod(nestedBuilder)) {
      return new BuilderSpec(target, nestedBuilder, false);
    }

    return null;
  }

  /**
   * Finds an unambiguous nested builder specification for a 1-argument setter on {@code
   * activeBuilder} (for example, {@code generateContentConfig { ... }} inside {@code LlmAgent}).
   */
  @Nullable BuilderSpec findNestedPropertyBuilderSpec(
      @Nullable ClassNode activeBuilder, String methodName) {
    if (activeBuilder == null) {
      return null;
    }
    List<MethodNode> methods = activeBuilder.redirect().getMethods(methodName);
    if (methods.isEmpty()) {
      return null;
    }

    // Abort if any 1-arg overload accepts Closure, Object, or a functional/SAM interface.
    for (MethodNode m : methods) {
      if (!m.isPublic() || m.isStatic()) {
        continue;
      }
      Parameter[] params = m.getParameters();
      if (params.length != 1) {
        continue;
      }
      ClassNode paramType = params[0].getType().redirect();
      if (CLOSURE_TYPE.equals(paramType)
          || ClassHelper.OBJECT_TYPE.equals(paramType)
          || isFunctionalInterface(paramType)) {
        return null;
      }
    }

    BuilderSpec matched = null;
    String matchedParamName = null;
    for (MethodNode m : methods) {
      if (!m.isPublic() || m.isStatic()) {
        continue;
      }
      Parameter[] params = m.getParameters();
      if (params.length != 1) {
        continue;
      }
      ClassNode paramType = params[0].getType().redirect();
      BuilderSpec spec = findBuilderSpec(paramType, 0);
      if (spec != null) {
        String paramName = paramType.getName();
        if (matched == null) {
          matched = spec;
          matchedParamName = paramName;
        } else if (!paramName.equals(matchedParamName)) {
          // Ambiguous overloads taking distinct builder-backed types.
          return null;
        }
      }
    }
    return matched;
  }

  /**
   * Returns {@code true} if {@code activeBuilder} has a public non-static 1-argument method named
   * {@code methodName}.
   */
  boolean hasSingleArgBuilderSetter(@Nullable ClassNode activeBuilder, String methodName) {
    if (activeBuilder == null) {
      return false;
    }
    for (MethodNode m : activeBuilder.redirect().getMethods(methodName)) {
      if (m.isPublic() && !m.isStatic() && m.getParameters().length == 1) {
        return true;
      }
    }
    return false;
  }

  private @Nullable BuilderSpec findStaticBuilderSpec(
      ClassNode target, List<MethodNode> methods, int leadingArgCount, boolean allowVarargs) {
    for (MethodNode m : methods) {
      if (!m.isPublic() || !m.isStatic()) {
        continue;
      }
      if (!matchesArgCount(m.getParameters(), leadingArgCount, allowVarargs)) {
        continue;
      }
      ClassNode builderType = m.getReturnType().redirect();
      if (hasPublicBuildMethod(builderType)) {
        return new BuilderSpec(target, builderType, true);
      }
    }
    return null;
  }

  private static boolean matchesArgCount(
      Parameter[] params, int argCount, boolean allowVarargs) {
    if (!allowVarargs) {
      return params.length == argCount;
    }
    return params.length > 0
        && params[params.length - 1].getType().isArray()
        && argCount >= params.length - 1;
  }

  private static boolean hasMatchingPublicConstructor(ClassNode builderType, int argCount) {
    List<ConstructorNode> constructors = builderType.getDeclaredConstructors();
    if (constructors.isEmpty()) {
      return argCount == 0;
    }
    for (ConstructorNode c : constructors) {
      if (c.isPublic() && matchesArgCount(c.getParameters(), argCount, false)) {
        return true;
      }
    }
    for (ConstructorNode c : constructors) {
      if (c.isPublic() && matchesArgCount(c.getParameters(), argCount, true)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasPublicBuildMethod(@Nullable ClassNode builderType) {
    if (builderType == null || ClassHelper.VOID_TYPE.equals(builderType)) {
      return false;
    }
    for (MethodNode m : builderType.getMethods("build")) {
      if (isZeroArgNonVoidBuild(m)) {
        return true;
      }
    }
    for (ClassNode iface : builderType.getAllInterfaces()) {
      for (MethodNode m : iface.getMethods("build")) {
        if (isZeroArgNonVoidBuild(m)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isZeroArgNonVoidBuild(MethodNode method) {
    return method.isPublic()
        && !method.isStatic()
        && method.getParameters().length == 0
        && !ClassHelper.VOID_TYPE.equals(method.getReturnType());
  }

  private static boolean isFunctionalInterface(ClassNode type) {
    if (!type.isInterface()) {
      return false;
    }
    for (AnnotationNode ann : type.getAnnotations()) {
      if (FUNCTIONAL_INTERFACE_TYPE.equals(ann.getClassNode())) {
        return true;
      }
    }
    Set<String> abstractSignatures = new HashSet<>();
    collectAbstractInterfaceMethods(type, abstractSignatures);
    for (ClassNode superIface : type.getAllInterfaces()) {
      collectAbstractInterfaceMethods(superIface, abstractSignatures);
    }
    return abstractSignatures.size() == 1;
  }

  private static void collectAbstractInterfaceMethods(ClassNode iface, Set<String> signatures) {
    for (MethodNode m : iface.getMethods()) {
      if (m.isStatic() || !m.isAbstract() || isObjectMethod(m)) {
        continue;
      }
      signatures.add(m.getTypeDescriptor());
    }
  }

  private static boolean isObjectMethod(MethodNode method) {
    for (MethodNode objMethod : ClassHelper.OBJECT_TYPE.getDeclaredMethods(method.getName())) {
      if (objMethod.getParameters().length == method.getParameters().length
          && objMethod.getTypeDescriptor().equals(method.getTypeDescriptor())) {
        return true;
      }
    }
    return false;
  }

  private @Nullable ClassNode loadClass(String fqcn) {
    Optional<ClassNode> cached = classCache.get(fqcn);
    if (cached != null) {
      return cached.orElse(null);
    }
    ClassNode loaded = null;
    try {
      Class<?> clazz = Class.forName(fqcn, false, classLoader);
      loaded = ClassHelper.make(clazz);
    } catch (ClassNotFoundException | LinkageError ignored) {
      // Not a loadable class at this name; cache miss below.
    }
    classCache.put(fqcn, Optional.ofNullable(loaded));
    return loaded;
  }

  private static String normalizePackagePrefix(String pkg) {
    return pkg.endsWith(".") ? pkg : pkg + ".";
  }
}
