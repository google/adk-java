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

package com.google.adk.examples;

import static java.util.stream.Collectors.joining;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter.NopIndenter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.core.util.Separators.Spacing;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier;
import com.fasterxml.jackson.databind.ser.impl.UnknownSerializer;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.google.adk.JsonBaseModel;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Utility class for examples. */
public final class ExampleUtils {

  // Constant parts of the example string
  private static final String EXAMPLES_INTRO =
      "<EXAMPLES>\nBegin few-shot\nThe following are examples of user queries and"
          + " model responses using the available tools.\n\n";
  private static final String EXAMPLES_END = "End few-shot\n<EXAMPLES>";

  @SuppressWarnings("InlineFormatString")
  private static final String EXAMPLE_START = "EXAMPLE %d:\nBegin example\n";

  private static final String EXAMPLE_END = "End example\n\n";
  private static final String USER_PREFIX = "[user]\n";
  private static final String MODEL_PREFIX = "[model]\n";
  private static final String FUNCTION_PREFIX = "```\n";
  private static final String FUNCTION_CALL_PREFIX = "```tool_code\n";
  private static final String FUNCTION_CALL_SUFFIX = "\n```\n";
  private static final String FUNCTION_RESPONSE_PREFIX = "```tool_outputs\n";
  private static final String FUNCTION_RESPONSE_SUFFIX = "\n```\n";

  // The separators of Python's json.dumps, as in ADK Python's function responses.
  private static final DefaultPrettyPrinter JSON_DUMPS_PRINTER =
      new DefaultPrettyPrinter(
              Separators.createDefaultInstance()
                  .withObjectFieldValueSpacing(Spacing.AFTER)
                  .withObjectEntrySpacing(Spacing.AFTER)
                  .withObjectEmptySeparator("")
                  .withArrayValueSpacing(Spacing.AFTER)
                  .withArrayEmptySeparator(""))
          .withObjectIndenter(NopIndenter.instance)
          .withArrayIndenter(NopIndenter.instance);

  // A value with no JSON properties is written as its string form, like Python's default=str.
  private static final SimpleModule TO_STRING_FOR_UNKNOWN =
      new SimpleModule()
          .setSerializerModifier(
              new BeanSerializerModifier() {
                @Override
                public JsonSerializer<?> modifySerializer(
                    SerializationConfig config,
                    BeanDescription description,
                    JsonSerializer<?> serializer) {
                  return serializer instanceof UnknownSerializer
                      ? ToStringSerializer.instance
                      : serializer;
                }
              });

  /**
   * Converts a list of examples into a formatted few-shot prompt string.
   *
   * @param examples List of examples.
   * @param model Name of the model the prompt is for, or {@code null}.
   * @return string representation of the examples block, or an empty string without examples.
   */
  private static String convertExamplesToText(List<Example> examples, @Nullable String model) {
    // An empty block makes some models read the conversation that follows it as examples.
    if (examples.isEmpty()) {
      return "";
    }
    // Loose match: vendor-hosted ids like "google.gemini-2.5-flash" are Gemini.
    boolean isGemini = model == null || model.contains("gemini-");
    StringBuilder examplesStr = new StringBuilder(EXAMPLES_INTRO);

    for (int i = 0; i < examples.size(); i++) {
      Example example = examples.get(i);
      examplesStr.append(String.format(EXAMPLE_START, i + 1)).append(USER_PREFIX);
      appendInput(example.input(), examplesStr);

      String previousRolePrefix = null;
      for (Content content : example.output()) {
        String rolePrefix = content.role().orElse("").equals("model") ? MODEL_PREFIX : USER_PREFIX;
        if (!rolePrefix.equals(previousRolePrefix)) {
          examplesStr.append(rolePrefix);
        }
        previousRolePrefix = rolePrefix;
        for (Part part : content.parts().orElse(ImmutableList.of())) {
          appendOutputPart(part, isGemini, examplesStr);
        }
      }

      examplesStr.append(EXAMPLE_END);
    }

    return examplesStr.append(EXAMPLES_END).toString();
  }

  private static void appendInput(Content input, StringBuilder builder) {
    List<Part> parts = input.parts().orElse(ImmutableList.of());
    if (!parts.isEmpty()) {
      builder
          .append(
              parts.stream()
                  .flatMap(part -> part.text().stream())
                  .filter(text -> !text.isEmpty())
                  .collect(joining("\n")))
          .append("\n");
    }
  }

  private static void appendOutputPart(Part part, boolean isGemini, StringBuilder builder) {
    if (part.functionCall().isPresent()) {
      builder
          .append(isGemini ? FUNCTION_PREFIX : FUNCTION_CALL_PREFIX)
          .append(functionCallText(part.functionCall().get()))
          .append(FUNCTION_CALL_SUFFIX);
    } else if (part.functionResponse().isPresent()) {
      builder
          .append(isGemini ? FUNCTION_PREFIX : FUNCTION_RESPONSE_PREFIX)
          .append(functionResponseText(part.functionResponse().get()))
          .append(FUNCTION_RESPONSE_SUFFIX);
    } else {
      part.text()
          .filter(text -> !text.isEmpty())
          .ifPresent(text -> builder.append(text).append("\n"));
    }
  }

  private static String functionCallText(FunctionCall functionCall) {
    String argsString =
        functionCall.args().stream()
            .flatMap(argsMap -> argsMap.entrySet().stream())
            .map(entry -> {
              String key = entry.getKey();
              Object value = entry.getValue();
              if (value instanceof String string) {
                return key + "=" + stringArgumentText(string);
              } else {
                return String.format("%s=%s", key, argumentText(value));
              }
            })
            .collect(joining(", "));
    return functionCall.name().orElse("") + "(" + argsString + ")";
  }

  // Python's repr() for ASCII, so a quote or newline cannot cut the value; non-ASCII stays as is.
  private static String stringArgumentText(String value) {
    char quote = value.indexOf('\'') >= 0 && value.indexOf('"') < 0 ? '"' : '\'';
    StringBuilder literal = new StringBuilder().append(quote);
    for (char c : value.toCharArray()) {
      if (c == '\\' || c == quote) {
        literal.append('\\').append(c);
      } else if (c == '\n') {
        literal.append("\\n");
      } else if (c == '\r') {
        literal.append("\\r");
      } else if (c == '\t') {
        literal.append("\\t");
      } else if (c < 0x20 || c == 0x7f) {
        literal.append(String.format(Locale.ROOT, "\\x%02x", (int) c));
      } else {
        literal.append(c);
      }
    }
    return literal.append(quote).toString();
  }

  // Quoted JSON keeps a comma or '=' inside a map or list value from reading as a separator.
  private static String argumentText(@Nullable Object value) {
    try {
      return jsonMapper().writer(JSON_DUMPS_PRINTER).writeValueAsString(value);
    } catch (JsonProcessingException e) {
      return String.valueOf(value);
    }
  }

  private static String functionResponseText(FunctionResponse response) {
    try {
      ObjectMapper mapper = jsonMapper();
      JsonNode json = mapper.valueToTree(response);
      // Part.fromFunctionResponse always sets an empty parts list, which ADK Python leaves unset.
      if (json instanceof ObjectNode object && object.path("parts").isEmpty()) {
        object.remove("parts");
      }
      return mapper.writer(JSON_DUMPS_PRINTER).writeValueAsString(json);
    } catch (IllegalArgumentException | JsonProcessingException e) {
      // Values JSON cannot represent fall back to a string form rather than failing every example.
      Map<String, Object> data = new LinkedHashMap<>();
      response.willContinue().ifPresent(willContinue -> data.put("willContinue", willContinue));
      response.scheduling().ifPresent(scheduling -> data.put("scheduling", scheduling));
      response
          .parts()
          .filter(parts -> !parts.isEmpty())
          .ifPresent(parts -> data.put("parts", parts));
      response.id().ifPresent(id -> data.put("id", id));
      response.name().ifPresent(name -> data.put("name", name));
      response.response().ifPresent(value -> data.put("response", value));
      return data.toString();
    }
  }

  // A per-call copy sees modules added to the ADK mapper, which keeps null map values.
  private static ObjectMapper jsonMapper() {
    return JsonBaseModel.getMapper().copy().registerModule(TO_STRING_FOR_UNKNOWN);
  }

  /**
   * Builds a formatted few-shot example string for the given query. The string can be used for
   * system instructions (i.e., the method name means "Build Example System Instructions"). Function
   * calls and responses are formatted as for Gemini models.
   *
   * @param exampleProvider Source of examples.
   * @param query User query.
   * @return formatted string with few-shot examples, or an empty string if there are none.
   */
  public static String buildExampleSi(BaseExampleProvider exampleProvider, String query) {
    return buildExampleSi(exampleProvider, query, /* model= */ null);
  }

  /**
   * Builds a formatted few-shot example string for the given query, formatting function calls and
   * responses for {@code model} (as for Gemini when it is {@code null}). Returns an empty string if
   * the provider returns no examples.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public static String buildExampleSi(
      BaseExampleProvider exampleProvider, String query, @Nullable String model) {
    return convertExamplesToText(exampleProvider.getExamples(query), model);
  }

  private ExampleUtils() {}
}
