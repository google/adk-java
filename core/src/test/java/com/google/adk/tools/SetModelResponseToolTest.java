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

import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createTestAgent;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.truth.Truth.assertThat;

import com.google.adk.SchemaUtils;
import com.google.adk.models.LlmResponse;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SetModelResponseToolTest {

  private static ToolContext createToolContext() {
    return ToolContext.builder(
            createInvocationContext(createTestAgent(createTestLlm(LlmResponse.builder().build()))))
        .build();
  }

  @Test
  public void declaration_returnsCorrectFunctionDeclaration() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("field1", Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("field1"))
            .build();

    SetModelResponseTool tool = new SetModelResponseTool(outputSchema);
    FunctionDeclaration declaration = tool.declaration().get();

    assertThat(declaration.name()).hasValue("set_model_response");
    assertThat(declaration.description()).isPresent();
    assertThat(declaration.description().get()).contains("Set your final response");
    assertThat(declaration.parameters()).hasValue(outputSchema);
  }

  @Test
  public void runAsync_returnsArgsAndRecordsValidatedResponse() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("field1", Schema.builder().type("STRING").build()))
            .build();

    SetModelResponseTool tool = new SetModelResponseTool(outputSchema);
    ToolContext toolContext = createToolContext();
    Map<String, Object> args = ImmutableMap.of("field1", "value1");

    Map<String, Object> result = tool.runAsync(args, toolContext).blockingGet();

    assertThat(result).isEqualTo(args);
    assertThat(toolContext.actions().setModelResponse()).hasValue(args);
  }

  @Test
  public void runAsync_invalidArgs_returnsValidationFeedback() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("field1", Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("field1"))
            .build();

    SetModelResponseTool tool = new SetModelResponseTool(outputSchema);
    ToolContext toolContext = createToolContext();
    Map<String, Object> invalidArgs = ImmutableMap.of();

    Map<String, Object> result = tool.runAsync(invalidArgs, toolContext).blockingGet();

    assertThat(result).containsKey("error");
    assertThat((String) result.get("error")).contains("field1");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_nullableNull_excludesNullFromReturnedAndRecordedResponse() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "a",
                    Schema.builder().type("STRING").build(),
                    "b",
                    Schema.builder().type("STRING").nullable(true).build()))
            .required(ImmutableList.of("a"))
            .build();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("a", "x");
    args.put("b", null);

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    assertThat(result).containsExactly("a", "x");
    assertThat(toolContext.actions().setModelResponse()).hasValue(ImmutableMap.of("a", "x"));
  }

  @Test
  public void runAsync_requiredNullableNull_keepsTheNull() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "a",
                    Schema.builder().type("STRING").build(),
                    "b",
                    Schema.builder().type("STRING").nullable(true).build()))
            .required(ImmutableList.of("a", "b"))
            .build();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("a", "x");
    args.put("b", null);

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    assertThat(result).containsExactly("a", "x", "b", null).inOrder();
    assertThat(toolContext.actions().setModelResponse()).hasValue(result);
    // Throws if the result does not match the schema, as dropping the null did.
    SchemaUtils.validateMapOnSchema(result, outputSchema, /* isInput= */ false);
  }

  @Test
  public void runAsync_requiredUntypedNull_keepsTheNull() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("extra", Schema.builder().build()))
            .required(ImmutableList.of("extra"))
            .build();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("extra", null);

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    assertThat(result).isEqualTo(args);
    assertThat(toolContext.actions().setModelResponse()).hasValue(args);
  }

  @Test
  public void runAsync_requiredAndOptionalNullableNulls_keepsOnlyTheRequiredOne() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "kept",
                    Schema.builder().type("STRING").nullable(true).build(),
                    "dropped",
                    Schema.builder().type("STRING").nullable(true).build()))
            .required(ImmutableList.of("kept"))
            .build();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("kept", null);
    args.put("dropped", null);

    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, createToolContext()).blockingGet();

    assertThat(result).containsExactly("kept", null);
  }

  @Test
  public void runAsync_nestedRequiredNullableNull_keepsTheNull() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("addr", requiredNullableZipAddressSchema()))
            .required(ImmutableList.of("addr"))
            .build();
    Map<String, Object> address = new LinkedHashMap<>();
    address.put("city", "NYC");
    address.put("zip", null);

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema)
            .runAsync(ImmutableMap.of("addr", address), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("addr", address);
    assertThat(toolContext.actions().setModelResponse()).hasValue(result);
  }

  @Test
  public void runAsync_arrayItemRequiredNullableNull_keepsTheNull() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "addresses",
                    Schema.builder()
                        .type("ARRAY")
                        .items(requiredNullableZipAddressSchema())
                        .build()))
            .required(ImmutableList.of("addresses"))
            .build();
    Map<String, Object> address = new LinkedHashMap<>();
    address.put("city", "NYC");
    address.put("zip", null);

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema)
            .runAsync(ImmutableMap.of("addresses", ImmutableList.of(address)), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("addresses", ImmutableList.of(address));
    assertThat(toolContext.actions().setModelResponse()).hasValue(result);
  }

  private static Schema requiredNullableZipAddressSchema() {
    return Schema.builder()
        .type("OBJECT")
        .properties(
            ImmutableMap.of(
                "city",
                Schema.builder().type("STRING").build(),
                "zip",
                Schema.builder().type("STRING").nullable(true).build()))
        .required(ImmutableList.of("city", "zip"))
        .build();
  }

  @Test
  public void runAsync_nestedNullableNull_excludesNullFromReturnedAndRecordedResponse() {
    Schema addressSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "city",
                    Schema.builder().type("STRING").build(),
                    "zip",
                    Schema.builder().type("STRING").nullable(true).build()))
            .required(ImmutableList.of("city"))
            .build();
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "name", Schema.builder().type("STRING").build(), "addr", addressSchema))
            .required(ImmutableList.of("name", "addr"))
            .build();
    Map<String, Object> address = new LinkedHashMap<>();
    address.put("city", "NYC");
    address.put("zip", null);

    Map<String, Object> args = ImmutableMap.of("name", "x", "addr", address);

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    Map<String, Object> expected =
        ImmutableMap.of("name", "x", "addr", ImmutableMap.of("city", "NYC"));
    assertThat(result).isEqualTo(expected);
    assertThat(toolContext.actions().setModelResponse()).hasValue(expected);
  }

  @Test
  public void runAsync_arrayOfObjects_excludesNestedNullFromReturnedAndRecordedResponse() {
    Schema addressSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "city",
                    Schema.builder().type("STRING").build(),
                    "zip",
                    Schema.builder().type("STRING").nullable(true).build()))
            .required(ImmutableList.of("city"))
            .build();
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "addresses", Schema.builder().type("ARRAY").items(addressSchema).build()))
            .required(ImmutableList.of("addresses"))
            .build();
    Map<String, Object> address = new LinkedHashMap<>();
    address.put("city", "NYC");
    address.put("zip", null);
    Map<String, Object> args = ImmutableMap.of("addresses", ImmutableList.of(address));

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    Map<String, Object> expected =
        ImmutableMap.of("addresses", ImmutableList.of(ImmutableMap.of("city", "NYC")));
    assertThat(result).isEqualTo(expected);
    assertThat(toolContext.actions().setModelResponse()).hasValue(expected);
  }

  @Test
  public void runAsync_emptyArrayWithoutItems_returnsAndRecordsEmptyArray() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("tags", Schema.builder().type("ARRAY").build()))
            .required(ImmutableList.of("tags"))
            .build();
    Map<String, Object> args = ImmutableMap.of("tags", ImmutableList.of());

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    assertThat(result).isEqualTo(args);
    assertThat(toolContext.actions().setModelResponse()).hasValue(args);
  }

  @Test
  public void runAsync_arrayWithNullElement_preservesNullInReturnedAndRecordedResponse() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "tags",
                    Schema.builder()
                        .type("ARRAY")
                        .items(Schema.builder().type("STRING").nullable(true).build())
                        .build()))
            .required(ImmutableList.of("tags"))
            .build();
    Map<String, Object> args = ImmutableMap.of("tags", Arrays.asList("first", null, "last"));

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    assertThat(result).isEqualTo(args);
    assertThat(toolContext.actions().setModelResponse()).hasValue(args);
  }

  @Test
  public void runAsync_unknownArg_feedbackOmitsSchemaDump() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("field1", Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("field1"))
            .build();

    SetModelResponseTool tool = new SetModelResponseTool(outputSchema);
    Map<String, Object> invalidArgs = ImmutableMap.of("field2", "value2");

    Map<String, Object> result = tool.runAsync(invalidArgs, createToolContext()).blockingGet();

    String error = (String) result.get("error");
    assertThat(error).contains("field2");
    assertThat(error).contains("does not match agent output schema");
    assertThat(error).doesNotContain(outputSchema.toString());
  }

  @Test
  public void runAsync_validatesComplexArgs() {
    Schema complexSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "id",
                    Schema.builder().type("INTEGER").build(),
                    "tags",
                    Schema.builder()
                        .type("ARRAY")
                        .items(Schema.builder().type("STRING").build())
                        .build(),
                    "metadata",
                    Schema.builder()
                        .type("OBJECT")
                        .properties(ImmutableMap.of("key", Schema.builder().type("STRING").build()))
                        .build()))
            .required(ImmutableList.of("id", "tags", "metadata"))
            .build();

    SetModelResponseTool tool = new SetModelResponseTool(complexSchema);
    ToolContext toolContext = createToolContext();
    Map<String, Object> complexArgs =
        ImmutableMap.of(
            "id", 123,
            "tags", ImmutableList.of("tag1", "tag2"),
            "metadata", ImmutableMap.of("key", "value"));

    Map<String, Object> result = tool.runAsync(complexArgs, toolContext).blockingGet();

    assertThat(result).containsEntry("id", 123);
    assertThat(result).containsEntry("tags", ImmutableList.of("tag1", "tag2"));
    assertThat(result).containsEntry("metadata", ImmutableMap.of("key", "value"));
    assertThat(toolContext.actions().setModelResponse()).hasValue(complexArgs);
  }

  @Test
  public void runAsync_omittedPropertyWithDefault_recordsTheDefault() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "a",
                    Schema.builder().type("STRING").build(),
                    "b",
                    Schema.builder().type("STRING").default_("fallback").build()))
            .build();

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema)
            .runAsync(ImmutableMap.of("a", "x"), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("a", "x", "b", "fallback");
    assertThat(toolContext.actions().setModelResponse())
        .hasValue(ImmutableMap.of("a", "x", "b", "fallback"));
  }

  @Test
  public void runAsync_nullForPropertyWithDefault_dropsItWithoutTheDefault() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "a",
                    Schema.builder().type("STRING").build(),
                    "b",
                    Schema.builder().type("STRING").nullable(true).default_("fallback").build()))
            .build();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("a", "x");
    args.put("b", null);

    ToolContext toolContext = createToolContext();
    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(args, toolContext).blockingGet();

    assertThat(result).containsExactly("a", "x");
    assertThat(toolContext.actions().setModelResponse()).hasValue(ImmutableMap.of("a", "x"));
  }

  @Test
  public void declaration_arraySchema_wrapsItInAResponseParameter() {
    SetModelResponseTool tool = new SetModelResponseTool(STRING_ARRAY_SCHEMA);

    FunctionDeclaration declaration = tool.declaration().get();

    assertThat(declaration.parameters()).hasValue(wrapped(STRING_ARRAY_SCHEMA));
  }

  @Test
  public void declaration_untypedSchemaWithOnlyItems_wrapsItAsAnArray() {
    Schema itemsOnly = Schema.builder().items(Schema.builder().type("STRING").build()).build();
    SetModelResponseTool tool = new SetModelResponseTool(itemsOnly);

    FunctionDeclaration declaration = tool.declaration().get();

    assertThat(declaration.parameters())
        .hasValue(wrapped(itemsOnly.toBuilder().type(Type.Known.ARRAY).build()));
  }

  @Test
  public void runAsync_unspecifiedTypeWithOnlyItems_acceptsAnArray() {
    Schema itemsOnly =
        Schema.builder()
            .type(Type.Known.TYPE_UNSPECIFIED)
            .items(Schema.builder().type("STRING").build())
            .build();
    SetModelResponseTool tool = new SetModelResponseTool(itemsOnly);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("response", ImmutableList.of("a", "b")), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("result", ImmutableList.of("a", "b"));
  }

  @Test
  public void runAsync_arraySchema_recordsTheArrayAndReturnsItAsResult() {
    SetModelResponseTool tool = new SetModelResponseTool(STRING_ARRAY_SCHEMA);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("response", ImmutableList.of("a", "b")), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("result", ImmutableList.of("a", "b"));
    assertThat(toolContext.actions().setModelResponse()).hasValue(ImmutableList.of("a", "b"));
  }

  @Test
  public void runAsync_primitiveSchema_recordsTheValue() {
    SetModelResponseTool tool = new SetModelResponseTool(Schema.builder().type("INTEGER").build());
    ToolContext toolContext = createToolContext();

    Map<String, Object> unused =
        tool.runAsync(ImmutableMap.of("response", 7), toolContext).blockingGet();

    assertThat(toolContext.actions().setModelResponse()).hasValue(7);
  }

  @Test
  public void runAsync_arrayOfObjectsSchema_dropsOptionalNulls() {
    Schema arrayOfObjects =
        Schema.builder()
            .type("ARRAY")
            .items(
                Schema.builder()
                    .type("OBJECT")
                    .properties(
                        ImmutableMap.of(
                            "name", Schema.builder().type("STRING").build(),
                            "note", Schema.builder().type("STRING").nullable(true).build()))
                    .build())
            .build();
    SetModelResponseTool tool = new SetModelResponseTool(arrayOfObjects);
    ToolContext toolContext = createToolContext();
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("name", "a");
    item.put("note", null);

    Map<String, Object> unused =
        tool.runAsync(ImmutableMap.of("response", ImmutableList.of(item)), toolContext)
            .blockingGet();

    assertThat(toolContext.actions().setModelResponse())
        .hasValue(ImmutableList.of(ImmutableMap.of("name", "a")));
  }

  @Test
  public void runAsync_arraySchemaWithAWrongValue_returnsValidationFeedback() {
    SetModelResponseTool tool = new SetModelResponseTool(STRING_ARRAY_SCHEMA);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("response", "a"), toolContext).blockingGet();

    assertThat((String) result.get("error")).contains("Output arg: response does not match");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_arraySchemaWithoutResponse_returnsValidationFeedback() {
    SetModelResponseTool tool = new SetModelResponseTool(STRING_ARRAY_SCHEMA);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result = tool.runAsync(ImmutableMap.of(), toolContext).blockingGet();

    assertThat((String) result.get("error")).contains("does not contain required response");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_nullableArraySchemaWithNullResponse_returnsValidationFeedback() {
    SetModelResponseTool tool =
        new SetModelResponseTool(STRING_ARRAY_SCHEMA.toBuilder().nullable(true).build());
    ToolContext toolContext = createToolContext();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("response", null);

    Map<String, Object> result = tool.runAsync(args, toolContext).blockingGet();

    assertThat((String) result.get("error")).contains("response must not be null");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_valueOutsideTheEnum_returnsValidationFeedback() {
    SetModelResponseTool tool = new SetModelResponseTool(YES_NO_SCHEMA);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("answer", "MAYBE"), toolContext).blockingGet();

    String error = (String) result.get("error");
    assertThat(error)
        .contains(
            "property 'answer' does not match its schema: it is not one of the schema's enum"
                + " values");
    assertThat(error).doesNotContain("MAYBE");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_valueOutsideTheEnumInAnAnyOfAlternative_namesTheProperty() {
    Schema code =
        Schema.builder().type("STRING").enum_(ImmutableList.of("TOOL_FAILURE", "TIMEOUT")).build();
    Schema error =
        Schema.builder().type("OBJECT").properties(ImmutableMap.of("code", code)).build();
    Schema result = Schema.builder().type("STRING").build();
    // Structured like a required proto oneof schema: each field has an anyOf member requiring it.
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("result", result, "error", error))
            .anyOf(
                ImmutableList.of(
                    Schema.builder()
                        .type("OBJECT")
                        .properties(ImmutableMap.of("result", result))
                        .required(ImmutableList.of("result"))
                        .build(),
                    Schema.builder()
                        .type("OBJECT")
                        .properties(ImmutableMap.of("error", error))
                        .required(ImmutableList.of("error"))
                        .build()))
            .build();
    SetModelResponseTool tool = new SetModelResponseTool(outputSchema);
    ToolContext toolContext = createToolContext();

    Map<String, Object> response =
        tool.runAsync(
                ImmutableMap.of("error", ImmutableMap.of("code", "UNKNOWN_CODE")), toolContext)
            .blockingGet();

    String feedback = (String) response.get("error");
    assertThat(feedback)
        .contains(
            "property 'error.code' does not match its schema: it is not one of the schema's enum"
                + " values");
    assertThat(feedback).doesNotContain("UNKNOWN_CODE");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_omittedPropertyWithADefaultOutsideTheEnum_returnsValidationFeedback() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "answer",
                    Schema.builder()
                        .type("STRING")
                        .enum_(ImmutableList.of("YES", "NO"))
                        .default_("MAYBE")
                        .build()))
            .build();
    SetModelResponseTool tool = new SetModelResponseTool(outputSchema);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result = tool.runAsync(ImmutableMap.of(), toolContext).blockingGet();

    assertThat((String) result.get("error"))
        .contains(
            "property 'answer' does not match its schema: it is not one of the schema's enum"
                + " values");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_wrappedValueOutsideTheEnum_returnsValidationFeedback() {
    Schema yesOrNo = Schema.builder().type("STRING").enum_(ImmutableList.of("YES", "NO")).build();
    SetModelResponseTool tool = new SetModelResponseTool(yesOrNo);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("response", "MAYBE"), toolContext).blockingGet();

    String error = (String) result.get("error");
    assertThat(error).contains("it is not one of the schema's enum values");
    assertThat(error).doesNotContain("MAYBE");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  @Test
  public void runAsync_valueInTheEnum_recordsIt() {
    SetModelResponseTool tool = new SetModelResponseTool(YES_NO_SCHEMA);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("answer", "YES"), toolContext).blockingGet();

    assertThat(result).containsExactly("answer", "YES");
    assertThat(toolContext.actions().setModelResponse()).hasValue(ImmutableMap.of("answer", "YES"));
  }

  @Test
  public void runAsync_enumDecidesTheAnyOfBranchThatNeedsANull_recordsTheNull() {
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("kind", "A");
    args.put("a", null);
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        new SetModelResponseTool(kindAOrBSchema()).runAsync(args, toolContext).blockingGet();

    assertThat(result).isEqualTo(args);
    assertThat(toolContext.actions().setModelResponse()).hasValue(args);
  }

  @Test
  public void runAsync_anyOfBranchOmittingAParentKey_recordsTheAnswer() {
    Schema text = Schema.builder().type("STRING").build();
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("kind", text, "a", text, "note", text))
            .anyOf(
                ImmutableList.of(
                    Schema.builder()
                        .properties(ImmutableMap.of("kind", stringEnum("A"), "a", text))
                        .required(ImmutableList.of("kind", "a"))
                        .build()))
            .build();
    ImmutableMap<String, Object> answer = ImmutableMap.of("kind", "A", "a", "x", "note", "hi");
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        new SetModelResponseTool(outputSchema).runAsync(answer, toolContext).blockingGet();

    assertThat(result).isEqualTo(answer);
    assertThat(toolContext.actions().setModelResponse()).hasValue(answer);
  }

  @Test
  public void runAsync_wrappedItemsWhoseAnyOfBranchNeedsANull_recordsTheNull() {
    SetModelResponseTool tool = new SetModelResponseTool(arrayOf(kindAOrBSchema()));
    ToolContext toolContext = createToolContext();
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("kind", "A");
    item.put("a", null);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("response", ImmutableList.of(item)), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("result", ImmutableList.of(item));
    assertThat(toolContext.actions().setModelResponse()).hasValue(ImmutableList.of(item));
  }

  @Test
  public void runAsync_wrappedItemsMissingTheKeyTheirAnyOfBranchNeeds_returnsValidationFeedback() {
    SetModelResponseTool tool = new SetModelResponseTool(arrayOf(kindAOrBSchema()));
    ToolContext toolContext = createToolContext();

    Map<String, Object> result =
        tool.runAsync(
                ImmutableMap.of("response", ImmutableList.of(ImmutableMap.of("kind", "A"))),
                toolContext)
            .blockingGet();

    assertThat(result).containsKey("error");
    assertThat(toolContext.actions().setModelResponse()).isEmpty();
  }

  private static final Schema YES_NO_SCHEMA =
      Schema.builder()
          .type("OBJECT")
          .properties(
              ImmutableMap.of(
                  "answer",
                  Schema.builder().type("STRING").enum_(ImmutableList.of("YES", "NO")).build()))
          .required(ImmutableList.of("answer"))
          .build();

  private static final Schema STRING_ARRAY_SCHEMA =
      Schema.builder().type("ARRAY").items(Schema.builder().type("STRING").build()).build();

  /** The set_model_response parameters that carry {@code schema} in a {@code response} field. */
  private static Schema wrapped(Schema schema) {
    return Schema.builder()
        .type("OBJECT")
        .properties(ImmutableMap.of("response", schema))
        .required(ImmutableList.of("response"))
        .build();
  }

  /** Returns an object whose {@code kind} picks the branch; branch A needs a nullable {@code a}. */
  private static Schema kindAOrBSchema() {
    Schema nullableString = Schema.builder().type("STRING").nullable(true).build();
    return Schema.builder()
        .type("OBJECT")
        .properties(
            ImmutableMap.of("kind", Schema.builder().type("STRING").build(), "a", nullableString))
        .anyOf(
            ImmutableList.of(
                Schema.builder()
                    .properties(ImmutableMap.of("kind", stringEnum("A"), "a", nullableString))
                    .required(ImmutableList.of("kind", "a"))
                    .build(),
                Schema.builder()
                    .properties(ImmutableMap.of("kind", stringEnum("B")))
                    .required(ImmutableList.of("kind"))
                    .build()))
        .build();
  }

  private static Schema stringEnum(String value) {
    return Schema.builder().type("STRING").enum_(ImmutableList.of(value)).build();
  }

  private static Schema arrayOf(Schema items) {
    return Schema.builder().type("ARRAY").items(items).build();
  }
}
