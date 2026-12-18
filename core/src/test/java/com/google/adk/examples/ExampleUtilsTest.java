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

import static com.google.common.truth.Truth.assertThat;

import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.google.adk.JsonBaseModel;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponsePart;
import com.google.genai.types.FunctionResponseScheduling;
import com.google.genai.types.Part;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class ExampleUtilsTest {

  private static final Content USER_INPUT =
      Content.builder().role("user").parts(Part.fromText("User input")).build();

  private static final String PLAIN_FENCE_EXAMPLES =
      """
      <EXAMPLES>
      Begin few-shot
      The following are examples of user queries and model responses using the available tools.

      EXAMPLE 1:
      Begin example
      [user]
      User input
      [model]
      ```
      test_function(arg='value')
      ```
      ```
      {"name": "test_function", "response": {"result": 1}}
      ```
      End example

      End few-shot
      <EXAMPLES>\
      """;

  private static final class WithoutJsonProperties {
    @Override
    public String toString() {
      return "not_json";
    }
  }

  private static final class ThrowsOnSerialization {
    public String getValue() {
      throw new IllegalStateException();
    }

    @Override
    public String toString() {
      return "throws";
    }
  }

  /** Serialized as JSON properties until a test registers a serializer for it. */
  private static final class RegisteredLater {
    public int getCents() {
      return 1234;
    }

    @Override
    public String toString() {
      return "registered_later";
    }
  }

  private static BaseExampleProvider providerOf(Example... examples) {
    ImmutableList<Example> list = ImmutableList.copyOf(examples);
    return unusedQuery -> list;
  }

  private static Content modelText(String text) {
    return Content.builder().role("model").parts(Part.fromText(text)).build();
  }

  private static Content userText(String text) {
    return Content.builder().role("user").parts(Part.fromText(text)).build();
  }

  private static Example functionResponseExample(FunctionResponse response) {
    return Example.builder()
        .input(USER_INPUT)
        .output(
            ImmutableList.of(
                Content.builder()
                    .role("model")
                    .parts(Part.builder().functionResponse(response).build())
                    .build()))
        .build();
  }

  private static Example functionCallExample(Map<String, Object> args) {
    return Example.builder()
        .input(USER_INPUT)
        .output(
            ImmutableList.of(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .functionCall(FunctionCall.builder().name("f").args(args).build())
                            .build())
                    .build()))
        .build();
  }

  private static Example functionCallAndResponseExample() {
    return Example.builder()
        .input(USER_INPUT)
        .output(
            ImmutableList.of(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .name("test_function")
                                    .args(ImmutableMap.of("arg", "value")))
                            .build(),
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .name("test_function")
                                    .response(ImmutableMap.of("result", 1)))
                            .build())
                    .build()))
        .build();
  }

  @Test
  public void buildExampleSi_noExamples_returnsIntroAndEnd() {
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_textExample_rendersUserAndModelTurns() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(ImmutableList.of(modelText("Model response")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        Model response
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_functionCall_rendersCallInPlainFence() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("model")
                        .parts(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .name("test_function")
                                        .args(ImmutableMap.of("arg1", "value1", "arg2", 123))
                                        .build())
                                .build())
                        .build()))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        ```
        test_function(arg1='value1', arg2=123)
        ```
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_functionResponse_rendersJsonInPlainFence() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("model")
                        .parts(
                            Part.builder()
                                .functionResponse(
                                    FunctionResponse.builder()
                                        .name("test_function")
                                        .response(ImmutableMap.of("result", "success"))
                                        .build())
                                .build())
                        .build()))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        ```
        {"name": "test_function", "response": {"result": "success"}}
        ```
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_mixedParts_rendersPartsInOrder() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("model")
                        .parts(
                            Part.fromText("Some text"),
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .name("func1")
                                        .args(ImmutableMap.of("a", "b"))
                                        .build())
                                .build(),
                            Part.builder()
                                .functionResponse(
                                    FunctionResponse.builder()
                                        .name("func1")
                                        .response(ImmutableMap.of("c", "d"))
                                        .build())
                                .build(),
                            Part.fromText("More text"))
                        .build()))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        Some text
        ```
        func1(a='b')
        ```
        ```
        {"name": "func1", "response": {"c": "d"}}
        ```
        More text
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_multipleExamples_numbersEachExample() {
    Example example1 =
        Example.builder()
            .input(userText("User input 1"))
            .output(ImmutableList.of(modelText("Model response 1")))
            .build();
    Example example2 =
        Example.builder()
            .input(userText("User input 2"))
            .output(ImmutableList.of(modelText("Model response 2")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input 1
        [model]
        Model response 1
        End example

        EXAMPLE 2:
        Begin example
        [user]
        User input 2
        [model]
        Model response 2
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example1, example2), "test query"))
        .isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_inputWithoutParts_rendersBareUserPrefix() {
    Example example =
        Example.builder()
            .input(Content.builder().build()) // Provide an empty Content for input
            .output(ImmutableList.of(modelText("Model response")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        [model]
        Model response
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_multiPartModelText_rendersOnePartPerLine() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("model")
                        .parts(
                            Part.fromText("test_output_1"),
                            Part.fromText("test_output_2"),
                            Part.fromText("test_output_3"))
                        .build()))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        test_output_1
        test_output_2
        test_output_3
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_alternatingRoles_prefixesEveryRoleChange() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    modelText("test_output_1"),
                    userText("test_output_2"),
                    modelText("test_output_3")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        test_output_1
        [user]
        test_output_2
        [model]
        test_output_3
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_consecutiveContentsWithSameRole_prefixesRoleOnce() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    modelText("test_output_1"),
                    modelText("test_output_2"),
                    userText("test_output_3"),
                    userText("test_output_4")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        test_output_1
        test_output_2
        [user]
        test_output_3
        test_output_4
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_contentsWithoutParts_rendersRolePrefixes() {
    Example example =
        Example.builder()
            .input(Content.builder().role("user").build())
            .output(ImmutableList.of(Content.builder().role("model").build()))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        [model]
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_contentWithOnlyUnrenderedParts_keepsRolePrefix() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("model")
                        .parts(Part.fromBytes(new byte[] {1}, "image/png"), Part.fromText(""))
                        .build(),
                    userText("Follow-up")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        [user]
        Follow-up
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_emptyPartListAndEmptyText_renderNothing() {
    Example example =
        Example.builder()
            .input(Content.builder().role("user").parts(ImmutableList.of()).build())
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("model")
                        .parts(Part.fromText(""), Part.fromText("Model response"))
                        .build()))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        [model]
        Model response
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_inputWithSeveralParts_joinsAllNonEmptyTexts() {
    Example example =
        Example.builder()
            .input(
                Content.builder()
                    .role("user")
                    .parts(
                        Part.fromText("first"),
                        Part.fromBytes(new byte[] {1}, "application/pdf"),
                        Part.fromText("second"),
                        Part.fromText(""))
                    .build())
            .output(ImmutableList.of(modelText("Model response")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        first
        second
        [model]
        Model response
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_inputWithoutText_rendersEmptyUserTurn() {
    Example example =
        Example.builder()
            .input(
                Content.builder()
                    .role("user")
                    .parts(Part.fromBytes(new byte[] {1}, "application/pdf"))
                    .build())
            .output(ImmutableList.of(modelText("Model response")))
            .build();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]

        [model]
        Model response
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(providerOf(example), "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_passesQueryToProvider() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(ImmutableList.of(modelText("Model response")))
            .build();
    BaseExampleProvider provider =
        query -> query.equals("test query") ? ImmutableList.of(example) : ImmutableList.of();
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        Model response
        End example

        End few-shot
        <EXAMPLES>\
        """;
    assertThat(ExampleUtils.buildExampleSi(provider, "test query")).isEqualTo(expected);
  }

  @Test
  public void buildExampleSi_functionResponse_rendersJsonWithoutUnsetFields() {
    Example example =
        functionResponseExample(
            FunctionResponse.builder()
                .id("call_1")
                .name("test_function")
                .response(
                    ImmutableMap.of("test_string_argument", "test_value", "test_int_argument", 1))
                .build());

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result)
        .contains(
            """
            {"id": "call_1", "name": "test_function", "response": {"test_string_argument": \
            "test_value", "test_int_argument": 1}}\
            """);
  }

  @Test
  public void buildExampleSi_functionResponseNestedValue_rendersOneLineJson() {
    Example example =
        functionResponseExample(
            FunctionResponse.builder()
                .name("test_function")
                .response(ImmutableMap.of("nested", Part.fromText("nested_value")))
                .build());

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result)
        .contains(
            """
            ```
            {"name": "test_function", "response": {"nested": {"text": "nested_value"}}}
            ```
            """);
  }

  @Test
  public void buildExampleSi_functionResponseValueWithoutJsonProperties_writesItsStringForm() {
    Example example =
        functionResponseExample(
            FunctionResponse.builder()
                .id("call_1")
                .name("test_function")
                .response(ImmutableMap.of("nested", new WithoutJsonProperties()))
                .build());

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result)
        .contains(
            "{\"id\": \"call_1\", \"name\": \"test_function\", \"response\": {\"nested\":"
                + " \"not_json\"}}");
  }

  @Test
  public void buildExampleSi_functionResponse_usesSerializersRegisteredOnAdkMapperLater() {
    Example example =
        functionResponseExample(
            FunctionResponse.builder()
                .name("test_function")
                .response(ImmutableMap.of("value", new RegisteredLater()))
                .build());
    String unused = ExampleUtils.buildExampleSi(providerOf(example), "test query");
    JsonBaseModel.getMapper()
        .registerModule(
            new SimpleModule()
                .addSerializer(
                    RegisteredLater.class, new ToStringSerializer(RegisteredLater.class)));

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result)
        .contains("{\"name\": \"test_function\", \"response\": {\"value\": \"registered_later\"}}");
  }

  @Test
  public void buildExampleSi_functionResponseSerializationThrows_fallbackKeepsAllSetFields() {
    Example example =
        functionResponseExample(
            FunctionResponse.builder()
                .willContinue(true)
                .scheduling(FunctionResponseScheduling.Known.SILENT)
                .parts(FunctionResponsePart.fromUri("gs://bucket/chart.png", "image/png"))
                .id("call_1")
                .name("test_function")
                .response(ImmutableMap.of("nested", new ThrowsOnSerialization()))
                .build());

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result).contains("{willContinue=true, scheduling=SILENT, parts=[");
    assertThat(result).contains("gs://bucket/chart.png");
    assertThat(result).contains("], id=call_1, name=test_function, response={nested=throws}}");
  }

  @Test
  public void buildExampleSi_functionResponseSerializationThrowsFromPartFactory_omitsEmptyParts() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("user")
                        .parts(
                            Part.fromFunctionResponse(
                                "test_function",
                                ImmutableMap.of("nested", new ThrowsOnSerialization())))
                        .build()))
            .build();

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result).contains("{name=test_function, response={nested=throws}}");
  }

  @Test
  public void buildExampleSi_functionResponseNullValue_keepsNull() {
    Map<String, Object> response = new LinkedHashMap<>();
    response.put("result", null);
    Example example =
        functionResponseExample(
            FunctionResponse.builder().name("test_function").response(response).build());

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result).contains("{\"name\": \"test_function\", \"response\": {\"result\": null}}");
  }

  @Test
  public void buildExampleSi_functionResponseFromPartFactory_omitsEmptyParts() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("user")
                        .parts(
                            Part.fromFunctionResponse(
                                "test_function", ImmutableMap.of("result", "success")))
                        .build()))
            .build();

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result)
        .contains(
            """
            [user]
            ```
            {"name": "test_function", "response": {"result": "success"}}
            ```
            """);
  }

  @Test
  public void buildExampleSi_functionResponseWithParts_keepsParts() {
    Example example =
        Example.builder()
            .input(USER_INPUT)
            .output(
                ImmutableList.of(
                    Content.builder()
                        .role("user")
                        .parts(
                            Part.fromFunctionResponse(
                                "test_function",
                                ImmutableMap.of("result", "success"),
                                FunctionResponsePart.fromUri("gs://bucket/chart.png", "image/png")))
                        .build()))
            .build();

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result)
        .contains(
            """
            {"parts": [{"fileData": {"fileUri": "gs://bucket/chart.png", "mimeType": "image/png"}}], \
            "name": "test_function", "response": {"result": "success"}}\
            """);
  }

  @Test
  public void buildExampleSi_functionResponseNonAsciiText_keepsCharacters() {
    Example example =
        functionResponseExample(
            FunctionResponse.builder()
                .name("test_function")
                .response(ImmutableMap.of("city", "北京"))
                .build());

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result).contains("{\"name\": \"test_function\", \"response\": {\"city\": \"北京\"}}");
  }

  @Test
  public void buildExampleSi_functionCallArgs_quotesStringsAndWritesOtherValuesAsJson() {
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("s", "text");
    args.put("b", true);
    args.put("n", null);
    args.put("i", 1);
    args.put("d", 1.5);
    args.put("m", ImmutableMap.of("k", "v"));
    args.put("l", ImmutableList.of(1, "a"));

    String result =
        ExampleUtils.buildExampleSi(providerOf(functionCallExample(args)), "test query");

    assertThat(result)
        .contains("f(s='text', b=true, n=null, i=1, d=1.5, m={\"k\": \"v\"}, l=[1, \"a\"])");
  }

  @Test
  public void buildExampleSi_functionCallMapArg_keepsValueBoundaries() {
    String result =
        ExampleUtils.buildExampleSi(
            providerOf(
                functionCallExample(
                    ImmutableMap.of(
                        "filter", ImmutableMap.of("city", "Kraków, Poland", "tag", "a=b")))),
            "test query");

    assertThat(result).contains("f(filter={\"city\": \"Kraków, Poland\", \"tag\": \"a=b\"})");
  }

  @Test
  public void buildExampleSi_functionCallArgWithoutJsonProperties_writesItsStringForm() {
    String result =
        ExampleUtils.buildExampleSi(
            providerOf(
                functionCallExample(
                    ImmutableMap.of("m", ImmutableMap.of("k", new WithoutJsonProperties())))),
            "test query");

    assertThat(result).contains("f(m={\"k\": \"not_json\"})");
  }

  @Test
  public void buildExampleSi_functionCallArgSerializationThrows_fallsBackToStringForm() {
    String result =
        ExampleUtils.buildExampleSi(
            providerOf(functionCallExample(ImmutableMap.of("x", new ThrowsOnSerialization()))),
            "test query");

    assertThat(result).contains("f(x=throws)");
  }

  @Test
  public void buildExampleSi_stringArgWithApostrophe_usesDoubleQuotes() {
    assertThat(renderedCall("O'Brien")).contains("f(q=\"O'Brien\")");
  }

  @Test
  public void buildExampleSi_stringArgWithDoubleQuotes_keepsSingleQuotes() {
    assertThat(renderedCall("say \"hi\"")).contains("f(q='say \"hi\"')");
  }

  @Test
  public void buildExampleSi_stringArgWithBothQuotes_escapesApostrophe() {
    assertThat(renderedCall("it's \"x\"")).contains("f(q='it\\'s \"x\"')");
  }

  @Test
  public void buildExampleSi_stringArgWithNewline_staysOnOneLine() {
    assertThat(renderedCall("line one\nline two")).contains("f(q='line one\\nline two')");
  }

  @Test
  public void buildExampleSi_stringArgWithBackslash_doublesIt() {
    assertThat(renderedCall("back\\slash")).contains("f(q='back\\\\slash')");
  }

  @Test
  public void buildExampleSi_stringArgWithTabAndControlCharacters_escapesThem() {
    assertThat(renderedCall("a\tb\r\u0001\u007f")).contains("f(q='a\\tb\\r\\x01\\x7f')");
  }

  @Test
  public void buildExampleSi_stringArgWithNonAscii_keepsIt() {
    assertThat(renderedCall("Kraków")).contains("f(q='Kraków')");
  }

  private static String renderedCall(String value) {
    return ExampleUtils.buildExampleSi(
        providerOf(functionCallExample(ImmutableMap.of("q", value))), "test query");
  }

  @Test
  public void buildExampleSi_functionResponseEmptyContainers_rendersWithoutPadding() {
    Example example =
        functionResponseExample(
            FunctionResponse.builder()
                .name("test_function")
                .response(
                    ImmutableMap.of(
                        "empty_map",
                        ImmutableMap.of(),
                        "empty_list",
                        ImmutableList.of(),
                        "list",
                        ImmutableList.of(1, 2)))
                .build());

    String result = ExampleUtils.buildExampleSi(providerOf(example), "test query");

    assertThat(result)
        .contains(
            """
            {"name": "test_function", "response": {"empty_map": {}, "empty_list": [], \
            "list": [1, 2]}}\
            """);
  }

  @Test
  public void buildExampleSi_geminiModel_usesPlainFence() {
    assertThat(
            ExampleUtils.buildExampleSi(
                providerOf(functionCallAndResponseExample()), "test query", "gemini-2.5-flash"))
        .isEqualTo(PLAIN_FENCE_EXAMPLES);
  }

  @Test
  public void buildExampleSi_vendorHostedGeminiModel_usesPlainFence() {
    assertThat(
            ExampleUtils.buildExampleSi(
                providerOf(functionCallAndResponseExample()),
                "test query",
                "google.gemini-2.5-flash"))
        .isEqualTo(PLAIN_FENCE_EXAMPLES);
  }

  @Test
  public void buildExampleSi_noModel_usesPlainFence() {
    assertThat(
            ExampleUtils.buildExampleSi(
                providerOf(functionCallAndResponseExample()), "test query", /* model= */ null))
        .isEqualTo(PLAIN_FENCE_EXAMPLES);
  }

  @Test
  public void buildExampleSi_nonGeminiModel_usesToolCodeAndToolOutputsFences() {
    String expected =
        """
        <EXAMPLES>
        Begin few-shot
        The following are examples of user queries and model responses using the available tools.

        EXAMPLE 1:
        Begin example
        [user]
        User input
        [model]
        ```tool_code
        test_function(arg='value')
        ```
        ```tool_outputs
        {"name": "test_function", "response": {"result": 1}}
        ```
        End example

        End few-shot
        <EXAMPLES>\
        """;

    assertThat(
            ExampleUtils.buildExampleSi(
                providerOf(functionCallAndResponseExample()), "test query", "llama3_vertex_agent"))
        .isEqualTo(expected);
  }
}
