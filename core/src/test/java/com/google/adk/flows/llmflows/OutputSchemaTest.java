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

package com.google.adk.flows.llmflows;

import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestAgent;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.truth.Truth.assertThat;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.flows.llmflows.RequestProcessor.RequestProcessingResult;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmCapabilities;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.SetModelResponseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.time.Instant;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class OutputSchemaTest {

  private static final Schema TEST_OUTPUT_SCHEMA =
      Schema.builder()
          .type("OBJECT")
          .properties(ImmutableMap.of("field1", Schema.builder().type("STRING").build()))
          .required(ImmutableList.of("field1"))
          .build();

  /** A Gemini 2 model name, which answers through set_model_response. */
  private static final String GEMINI_2_MODEL = "gemini-2.5-flash";

  private OutputSchema outputSchemaProcessor;
  private TestLlm testLlm;
  private LlmRequest initialRequest;

  @Before
  public void setUp() {
    outputSchemaProcessor = new OutputSchema();
    testLlm = createTestLlm(LlmResponse.builder().build());
    initialRequest = LlmRequest.builder().model("gemini-2.0-pro").build();
  }

  public static class TestTool extends BaseTool {
    public TestTool() {
      super("test_tool", "test description");
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
      return Optional.of(
          FunctionDeclaration.builder().name(name()).description(description()).build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      return Single.just(ImmutableMap.of());
    }
  }

  @Test
  public void createFinalModelResponseEvent_usesInvocationProviders() {
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).build();
    InvocationContext context =
        createInvocationContext(agent).toBuilder()
            .instantSource(InstantSource.fixed(Instant.ofEpochMilli(1234L)))
            .uuidProvider(() -> "fixed-uuid")
            .build();

    Event event = OutputSchema.createFinalModelResponseEvent(context, "{\"answer\": 42}");

    assertThat(event.id()).isEqualTo("fixed-uuid");
    assertThat(event.timestamp()).isEqualTo(1234L);
    assertThat(event.invocationId()).isEqualTo(context.invocationId());
  }

  @Test
  public void processRequest_noOutputSchema_doesNothing() {
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(testLlm)
            .tools(ImmutableList.of(new TestTool()))
            .build();
    InvocationContext context = createInvocationContext(agent);

    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, initialRequest).blockingGet();

    assertThat(result.updatedRequest()).isEqualTo(initialRequest);
    assertThat(result.events()).isEmpty();
  }

  @Test
  public void processRequest_noTools_doesNothing() {
    LlmAgent agent =
        LlmAgent.builder().name("agent").model(testLlm).outputSchema(TEST_OUTPUT_SCHEMA).build();
    InvocationContext context = createInvocationContext(agent);

    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, initialRequest).blockingGet();

    assertThat(result.updatedRequest()).isEqualTo(initialRequest);
    assertThat(result.events()).isEmpty();
  }

  @Test
  public void processRequest_withOutputSchemaAndSubAgents_addsSetModelResponseTool() {
    // Agent transfer declares the transfer_to_agent tool, so it counts as a tool.
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(new RenamedLlm("gemini-2.0-pro", testLlm))
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .subAgents(LlmAgent.builder().name("helper").model(testLlm).build())
            .build();
    InvocationContext context = createInvocationContext(agent);

    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, initialRequest).blockingGet();

    assertThat(result.updatedRequest().tools()).containsKey(SetModelResponseTool.NAME);
  }

  @Test
  public void processRequest_withOutputSchemaUnderAnLlmAgentParent_addsSetModelResponseTool() {
    // A sub-agent can transfer back to its parent, so its requests declare transfer_to_agent.
    LlmAgent leaf =
        LlmAgent.builder()
            .name("leaf")
            .model(new RenamedLlm("gemini-2.0-pro", testLlm))
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .build();
    LlmAgent unused = LlmAgent.builder().name("root").model(testLlm).subAgents(leaf).build();
    InvocationContext context = createInvocationContext(leaf);

    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, initialRequest).blockingGet();

    assertThat(result.updatedRequest().tools()).containsKey(SetModelResponseTool.NAME);
  }

  @Test
  public void processRequest_withOutputSchemaAndTransfersDisallowed_keepsTheResponseSchema() {
    // With both transfers disallowed, the sub-agent declares no transfer_to_agent tool.
    LlmAgent leaf =
        LlmAgent.builder()
            .name("leaf")
            .model(new RenamedLlm("gemini-2.0-pro", testLlm))
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent unused = LlmAgent.builder().name("root").model(testLlm).subAgents(leaf).build();
    InvocationContext context = createInvocationContext(leaf);

    LlmRequest basicRequest =
        new Basic().processRequest(context, initialRequest).blockingGet().updatedRequest();
    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, basicRequest).blockingGet();

    assertThat(basicRequest.config().flatMap(GenerateContentConfig::responseSchema))
        .hasValue(TEST_OUTPUT_SCHEMA);
    assertThat(result.updatedRequest().tools()).doesNotContainKey(SetModelResponseTool.NAME);
  }

  @Test
  public void processRequest_taskAgentWithoutToolsOutsideATaskNode_doesNothing() {
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(new RenamedLlm("gemini-2.0-pro", testLlm))
            .mode(AgentMode.TASK)
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .build();
    InvocationContext context = createInvocationContext(agent);
    LlmRequest request = LlmRequest.builder().model("gemini-2.0-pro").build();

    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, request).blockingGet();

    assertThat(result.updatedRequest()).isEqualTo(request);
  }

  @Test
  public void processRequest_taskAgentWithToolsOutsideATaskNode_addsSetModelResponseTool() {
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(new RenamedLlm("gemini-2.0-pro", testLlm))
            .mode(AgentMode.TASK)
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .tools(ImmutableList.of(new TestTool()))
            .build();
    InvocationContext context = createInvocationContext(agent);
    LlmRequest request = LlmRequest.builder().model("gemini-2.0-pro").build();

    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, request).blockingGet();

    assertThat(result.updatedRequest().tools()).containsKey(SetModelResponseTool.NAME);
  }

  @Test
  public void processRequest_withOutputSchemaAndTools_addsSetModelResponseTool() {
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(new RenamedLlm("gemini-2.5-pro", testLlm))
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .tools(ImmutableList.of(new TestTool()))
            .build();
    InvocationContext context = createInvocationContext(agent);
    LlmRequest requestWithTools =
        LlmRequest.builder()
            .model("gemini-2.5-pro")
            .tools(ImmutableMap.of("test_tool", new TestTool()))
            .build();

    RequestProcessingResult result =
        outputSchemaProcessor.processRequest(context, requestWithTools).blockingGet();

    LlmRequest updatedRequest = result.updatedRequest();
    assertThat(updatedRequest.tools()).hasSize(2);
    assertThat(
            updatedRequest.tools().values().stream()
                .anyMatch(t -> t instanceof SetModelResponseTool))
        .isTrue();
    assertThat(updatedRequest.tools().values().stream().anyMatch(t -> t.name().equals("test_tool")))
        .isTrue();
    assertThat(updatedRequest.getSystemInstructions()).isNotEmpty();
    assertThat(updatedRequest.getSystemInstructions().get(0))
        .contains("you must provide your final response using the set_model_response tool");
    assertThat(result.events()).isEmpty();
  }

  @Test
  public void getStructuredModelResponse_withSetModelResponse_returnsJson() {
    FunctionResponse fr =
        FunctionResponse.builder()
            .name(SetModelResponseTool.NAME)
            .response(ImmutableMap.of("field1", "rawResponse"))
            .build();
    Event event =
        Event.builder()
            .actions(
                EventActions.builder()
                    .setModelResponse(ImmutableMap.of("field1", "validatedValue"))
                    .build())
            .content(
                Content.builder()
                    .parts(Part.builder().functionResponse(fr).build())
                    .role("model")
                    .build())
            .build();

    // The result must come from the validated response on the event actions, not from the
    // function response content.
    assertThat(OutputSchema.getStructuredModelResponse(event))
        .hasValue("{\"field1\":\"validatedValue\"}");
  }

  @Test
  public void getStructuredModelResponse_withValidationFeedback_returnsEmpty() {
    FunctionResponse fr =
        FunctionResponse.builder()
            .name(SetModelResponseTool.NAME)
            .response(
                ImmutableMap.of(
                    "error",
                    "Validation Error found: field1 is required. Fix the errors and call it"
                        + " again."))
            .build();
    Event event =
        Event.builder()
            .content(
                Content.builder()
                    .parts(Part.builder().functionResponse(fr).build())
                    .role("user")
                    .build())
            .build();

    assertThat(OutputSchema.getStructuredModelResponse(event)).isEmpty();
  }

  @Test
  public void getStructuredModelResponse_withoutSetModelResponse_returnsEmpty() {
    FunctionResponse fr =
        FunctionResponse.builder()
            .name("other_tool")
            .response(ImmutableMap.of("field1", "value1"))
            .build();
    Event event =
        Event.builder()
            .content(
                Content.builder()
                    .parts(Part.builder().functionResponse(fr).build())
                    .role("model")
                    .build())
            .build();

    assertThat(OutputSchema.getStructuredModelResponse(event)).isEmpty();
  }

  @Test
  public void createFinalModelResponseEvent_createsModelResponseEvent() {
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).build();
    InvocationContext context = createInvocationContext(agent);
    String jsonResponse = "{\"field1\":\"value1\"}";

    Event event = OutputSchema.createFinalModelResponseEvent(context, jsonResponse);

    assertThat(event.invocationId()).isEqualTo(context.invocationId());
    assertThat(event.author()).isEqualTo("agent");
    assertThat(event.content().get().role()).hasValue("model");
    assertThat(event.content().get().parts().get()).containsExactly(Part.fromText(jsonResponse));
  }

  @Test
  public void run_validEmptySetModelResponse_emitsFinalResponse() {
    Schema optionalOutputSchema =
        TEST_OUTPUT_SCHEMA.toBuilder().required(ImmutableList.of()).build();
    Content emptyCall =
        Content.fromParts(Part.fromFunctionCall(SetModelResponseTool.NAME, ImmutableMap.of()));
    TestLlm testLlm = createTestLlm(createLlmResponse(emptyCall));
    InvocationContext invocationContext = createInvocationContext(createTestAgent(testLlm));
    RequestProcessor injectSetModelResponseTool =
        (context, request) -> {
          LlmRequest.Builder builder = request.toBuilder();
          return new SetModelResponseTool(optionalOutputSchema)
              .processLlmRequest(builder, ToolContext.builder(context).build())
              .andThen(
                  Single.fromCallable(
                      () -> RequestProcessingResult.create(builder.build(), ImmutableList.of())));
        };
    BaseLlmFlow flow =
        new BaseLlmFlow(
            ImmutableList.of(injectSetModelResponseTool), ImmutableList.of(), Optional.empty()) {};

    List<Event> events = flow.run(invocationContext).toList().blockingGet();

    assertThat(testLlm.getRequests()).hasSize(1);
    assertThat(events).hasSize(3);
    Event validatedEvent = events.get(1);
    assertThat(validatedEvent.functionResponses().get(0).response()).hasValue(ImmutableMap.of());
    assertThat(validatedEvent.actions().setModelResponse()).hasValue(ImmutableMap.of());

    Event finalEvent = events.get(2);
    assertThat(finalEvent.functionCalls()).isEmpty();
    assertThat(finalEvent.functionResponses()).isEmpty();
    assertThat(finalEvent.content().get().role()).hasValue("model");
    assertThat(finalEvent.content().get().parts().get()).containsExactly(Part.fromText("{}"));
  }

  @Test
  public void run_invalidThenValidSetModelResponse_emitsFeedbackThenFinalResponse() {
    Content invalidCall =
        Content.fromParts(Part.fromFunctionCall(SetModelResponseTool.NAME, ImmutableMap.of()));
    Content validCall =
        Content.fromParts(
            Part.fromFunctionCall(SetModelResponseTool.NAME, ImmutableMap.of("field1", "value1")));
    TestLlm testLlm = createTestLlm(createLlmResponse(invalidCall), createLlmResponse(validCall));
    InvocationContext invocationContext = createInvocationContext(createTestAgent(testLlm));
    // Registers set_model_response on the request the same way OutputSchema.processRequest does,
    // without the model-name gating which is covered separately above.
    RequestProcessor injectSetModelResponseTool =
        (context, request) -> {
          LlmRequest.Builder builder = request.toBuilder();
          return new SetModelResponseTool(TEST_OUTPUT_SCHEMA)
              .processLlmRequest(builder, ToolContext.builder(context).build())
              .andThen(
                  Single.fromCallable(
                      () -> RequestProcessingResult.create(builder.build(), ImmutableList.of())));
        };
    BaseLlmFlow flow =
        new BaseLlmFlow(
            ImmutableList.of(injectSetModelResponseTool), ImmutableList.of(), Optional.empty()) {};

    List<Event> events = flow.run(invocationContext).toList().blockingGet();

    // The invalid call must trigger a second LLM call (the retry); the tool must be declared on
    // both requests. History assembly for the retry request is the Contents processor's own
    // responsibility, covered by ContentsTest.
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(testLlm.getRequests().get(0).tools()).containsKey(SetModelResponseTool.NAME);
    assertThat(testLlm.getRequests().get(1).tools()).containsKey(SetModelResponseTool.NAME);

    // Invalid call produces only the feedback function response (no promoted final event), the
    // corrected call produces the validated function response plus the final model response.
    assertThat(events).hasSize(5);

    Event feedbackEvent = events.get(1);
    Map<String, Object> feedback = feedbackEvent.functionResponses().get(0).response().get();
    assertThat(feedback).containsKey("error");
    assertThat((String) feedback.get("error")).contains("field1");
    assertThat(feedbackEvent.actions().setModelResponse()).isEmpty();

    Event validatedEvent = events.get(3);
    assertThat(validatedEvent.functionResponses().get(0).response().get())
        .containsExactly("field1", "value1");
    assertThat(validatedEvent.actions().setModelResponse())
        .hasValue(ImmutableMap.of("field1", "value1"));

    Event finalEvent = events.get(4);
    assertThat(finalEvent.functionCalls()).isEmpty();
    assertThat(finalEvent.functionResponses()).isEmpty();
    assertThat(finalEvent.content().get().role()).hasValue("model");
    assertThat(finalEvent.content().get().parts().get().get(0).text())
        .hasValue("{\"field1\":\"value1\"}");
  }

  @Test
  public void runner_invalidSetModelResponse_feedbackIsSentBackToModel() {
    Content invalidCall =
        Content.fromParts(Part.fromFunctionCall(SetModelResponseTool.NAME, ImmutableMap.of()));
    Content validCall =
        Content.fromParts(
            Part.fromFunctionCall(SetModelResponseTool.NAME, ImmutableMap.of("field1", "value1")));
    TestLlm scriptedLlm =
        createTestLlm(createLlmResponse(invalidCall), createLlmResponse(validCall));
    // The output-schema workaround only activates for models that cannot combine tools with an
    // output schema, so the scripted TestLlm is wrapped under a gemini-2 model name.
    BaseLlm gemini2NamedLlm = new RenamedLlm("gemini-2.0-flash", scriptedLlm);
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(gemini2NamedLlm)
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .tools(ImmutableList.of(new TestTool()))
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent, "test-app");
    Session session = runner.sessionService().createSession("test-app", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("hello")))
            .toList()
            .blockingGet();

    // The retry request must carry the validation feedback from the first call back to the model:
    // the feedback names the missing required field, tying it to the first call's failure.
    assertThat(scriptedLlm.getRequests()).hasSize(2);
    Optional<String> feedbackError =
        scriptedLlm.getRequests().get(1).contents().stream()
            .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
            .map(Part::functionResponse)
            .flatMap(Optional::stream)
            .filter(fr -> Objects.equals(fr.name().orElse(""), SetModelResponseTool.NAME))
            .map(fr -> fr.response().orElse(ImmutableMap.of()).get("error"))
            .filter(String.class::isInstance)
            .map(String.class::cast)
            .findFirst();
    assertThat(feedbackError).isPresent();
    assertThat(feedbackError.get()).contains("Validation Error found");
    assertThat(feedbackError.get()).contains("field1");

    // Only the corrected, validated response becomes the final structured output.
    Event finalEvent = events.get(events.size() - 1);
    assertThat(finalEvent.content().get().parts().get().get(0).text())
        .hasValue("{\"field1\":\"value1\"}");
  }

  @Test
  public void setModelResponseWithARequiredNullableNull_keepsItInTheAnswerAndOutputKey() {
    Schema schema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "city",
                    Schema.builder().type("STRING").build(),
                    "note",
                    Schema.builder().type("STRING").nullable(true).build()))
            .required(ImmutableList.of("city", "note"))
            .build();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("city", "Paris");
    args.put("note", null);
    TestLlm scriptedLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(Part.fromFunctionCall(SetModelResponseTool.NAME, args))));
    // Only a model that can't combine tools with an output schema answers via set_model_response.
    BaseLlm gemini2NamedLlm = new RenamedLlm("gemini-2.0-flash", scriptedLlm);
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(gemini2NamedLlm)
            .outputSchema(schema)
            .tools(ImmutableList.of(new TestTool()))
            .outputKey("answer")
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent, "test-app");
    Session session = runner.sessionService().createSession("test-app", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("hello")))
            .toList()
            .blockingGet();

    Event finalEvent = events.get(events.size() - 1);
    assertThat(finalEvent.content().get().parts().get().get(0).text())
        .hasValue("{\"city\":\"Paris\",\"note\":null}");
    assertThat(finalEvent.actions().stateDelta()).containsEntry("answer", args);
  }

  @Test
  public void capabilities_customModelDefaultFollowsGemini2Name() {
    assertThat(new RenamedLlm("gemini-2.5-flash", testLlm).capabilities().outputSchemaAndTools())
        .isFalse();
    assertThat(
            new RenamedLlm("models/gemini-2.5-flash", testLlm)
                .capabilities()
                .outputSchemaAndTools())
        .isFalse();
    assertThat(new RenamedLlm("my-model", testLlm).capabilities().outputSchemaAndTools()).isTrue();
  }

  @Test
  public void processRequest_modelReportingNoOutputSchemaWithTools_addsSetModelResponseTool() {
    LlmRequest request =
        basicThenOutputSchema(
            withCapabilities("my-model", testLlm, LlmCapabilities.builder().build()));

    assertThat(request.tools()).containsKey(SetModelResponseTool.NAME);
    assertThat(request.config().flatMap(GenerateContentConfig::responseSchema)).isEmpty();
  }

  @Test
  public void processRequest_modelReportingOutputSchemaWithTools_keepsTheResponseSchema() {
    LlmRequest request =
        basicThenOutputSchema(
            withCapabilities(
                "my-model", testLlm, LlmCapabilities.builder().outputSchemaAndTools(true).build()));

    assertThat(request.tools()).doesNotContainKey(SetModelResponseTool.NAME);
    assertThat(request.config().flatMap(GenerateContentConfig::responseSchema))
        .hasValue(TEST_OUTPUT_SCHEMA);
  }

  @Test
  public void processRequest_gemini2ModelReportingOutputSchemaWithTools_keepsTheResponseSchema() {
    LlmRequest request =
        basicThenOutputSchema(
            withCapabilities(
                "gemini-2.5-flash",
                testLlm,
                LlmCapabilities.builder().outputSchemaAndTools(true).build()));

    assertThat(request.tools()).doesNotContainKey(SetModelResponseTool.NAME);
    assertThat(request.config().flatMap(GenerateContentConfig::responseSchema))
        .hasValue(TEST_OUTPUT_SCHEMA);
  }

  @Test
  public void processRequest_modelWithNullCapabilities_followsTheRequestName() {
    LlmRequest gemini2Request =
        basicThenOutputSchema(
            withCapabilities("gemini-2.5-flash", testLlm, /* capabilities= */ null));
    LlmRequest otherRequest =
        basicThenOutputSchema(withCapabilities("my-model", testLlm, /* capabilities= */ null));

    assertThat(gemini2Request.tools()).containsKey(SetModelResponseTool.NAME);
    assertThat(otherRequest.tools()).doesNotContainKey(SetModelResponseTool.NAME);
  }

  @Test
  public void runner_untypedSchemaWithProperties_getsSetModelResponseWithObjectParameters() {
    Schema untypedSchema =
        Schema.builder()
            .properties(ImmutableMap.of("field1", Schema.builder().type("STRING").build()))
            .build();

    LlmRequest request = firstRequest(GEMINI_2_MODEL, untypedSchema, new TestTool());

    assertUsesSetModelResponse(request);
    assertThat(
            request
                .tools()
                .get(SetModelResponseTool.NAME)
                .declaration()
                .flatMap(FunctionDeclaration::parameters))
        .hasValue(untypedSchema.toBuilder().type(Type.Known.OBJECT).build());
  }

  @Test
  public void runner_arrayOutputSchemaWithTools_endsWithTheArray() {
    Schema arraySchema =
        Schema.builder().type("ARRAY").items(Schema.builder().type("STRING").build()).build();
    TestLlm scriptedLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(
                    Part.fromFunctionCall(
                        SetModelResponseTool.NAME,
                        ImmutableMap.of("response", ImmutableList.of("a", "b"))))));
    LlmAgent agent =
        agentBuilder(new RenamedLlm(GEMINI_2_MODEL, scriptedLlm), arraySchema, new TestTool())
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent, "test-app");
    Session session = runner.sessionService().createSession("test-app", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                Content.fromParts(Part.fromText("hello")),
                // A rejected answer would make the model retry; stop instead of looping.
                RunConfig.builder().maxLlmCalls(2).build())
            .toList()
            .blockingGet();

    Event finalEvent = events.get(events.size() - 1);
    assertThat(finalEvent.content().get().parts().get().get(0).text()).hasValue("[\"a\",\"b\"]");
  }

  @Test
  public void runner_arrayOutputSchemaWithToolsAndOutputKey_savesTheList() {
    Schema arraySchema =
        Schema.builder().type("ARRAY").items(Schema.builder().type("STRING").build()).build();
    TestLlm scriptedLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(
                    Part.fromFunctionCall(
                        SetModelResponseTool.NAME,
                        ImmutableMap.of("response", ImmutableList.of("a", "b"))))));
    LlmAgent agent =
        agentBuilder(new RenamedLlm(GEMINI_2_MODEL, scriptedLlm), arraySchema, new TestTool())
            .outputKey("answer")
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent, "test-app");
    Session session = runner.sessionService().createSession("test-app", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("hello")))
            .toList()
            .blockingGet();

    Event finalEvent = events.get(events.size() - 1);
    assertThat(finalEvent.actions().stateDelta())
        .containsEntry("answer", ImmutableList.of("a", "b"));
  }

  @Test
  public void runner_nullForNullableArrayOutputSchema_retriesUntilAnArray() {
    Schema nullableArraySchema =
        Schema.builder()
            .type("ARRAY")
            .items(Schema.builder().type("STRING").build())
            .nullable(true)
            .build();
    Map<String, Object> nullAnswer = new LinkedHashMap<>();
    nullAnswer.put("response", null);
    TestLlm scriptedLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(Part.fromFunctionCall(SetModelResponseTool.NAME, nullAnswer))),
            createLlmResponse(
                Content.fromParts(
                    Part.fromFunctionCall(
                        SetModelResponseTool.NAME,
                        ImmutableMap.of("response", ImmutableList.of("a", "b"))))));
    LlmAgent agent =
        agentBuilder(
                new RenamedLlm(GEMINI_2_MODEL, scriptedLlm), nullableArraySchema, new TestTool())
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent, "test-app");
    Session session = runner.sessionService().createSession("test-app", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                Content.fromParts(Part.fromText("hello")),
                RunConfig.builder().maxLlmCalls(3).build())
            .toList()
            .blockingGet();

    Event finalEvent = events.get(events.size() - 1);
    assertThat(finalEvent.content().get().parts().get().get(0).text()).hasValue("[\"a\",\"b\"]");
    assertThat(scriptedLlm.getRequests()).hasSize(2);
  }

  /**
   * Forwards generateContent and connect to {@code delegate} under the model name {@code name}. It
   * does not forward capabilities(), which follows {@code name}.
   */
  private static class RenamedLlm extends BaseLlm {
    private final BaseLlm delegate;

    RenamedLlm(String name, BaseLlm delegate) {
      super(name);
      this.delegate = delegate;
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
      return delegate.generateContent(llmRequest, stream);
    }

    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
      return delegate.connect(llmRequest);
    }
  }

  /** {@code delegate} under {@code name}, reporting {@code capabilities}. */
  private static BaseLlm withCapabilities(
      String name, BaseLlm delegate, @Nullable LlmCapabilities capabilities) {
    return new RenamedLlm(name, delegate) {
      @Override
      public LlmCapabilities capabilities() {
        return capabilities;
      }
    };
  }

  /** Runs Basic, then OutputSchema, for an agent on {@code model} with a tool and a schema. */
  private LlmRequest basicThenOutputSchema(BaseLlm model) {
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .outputSchema(TEST_OUTPUT_SCHEMA)
            .tools(ImmutableList.of(new TestTool()))
            .build();
    InvocationContext context = createInvocationContext(agent);
    LlmRequest basicRequest =
        new Basic().processRequest(context, initialRequest).blockingGet().updatedRequest();
    return outputSchemaProcessor
        .processRequest(context, basicRequest)
        .blockingGet()
        .updatedRequest();
  }

  @Test
  public void setModelResponseWithARequiredUntypedNull_keepsItInTheOutputKey() {
    Schema schema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("extra", Schema.builder().build()))
            .required(ImmutableList.of("extra"))
            .build();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("extra", null);
    TestLlm scriptedLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(Part.fromFunctionCall(SetModelResponseTool.NAME, args))));
    BaseLlm gemini2NamedLlm =
        new BaseLlm("gemini-2.0-flash") {
          @Override
          public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
            return scriptedLlm.generateContent(llmRequest, stream);
          }

          @Override
          public BaseLlmConnection connect(LlmRequest llmRequest) {
            return scriptedLlm.connect(llmRequest);
          }
        };
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(gemini2NamedLlm)
            .outputSchema(schema)
            .tools(ImmutableList.of(new TestTool()))
            .outputKey("answer")
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent, "test-app");
    Session session = runner.sessionService().createSession("test-app", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                Content.fromParts(Part.fromText("hello")),
                // A rejected answer would make the model retry; stop instead of looping.
                RunConfig.builder().maxLlmCalls(2).build())
            .toList()
            .blockingGet();

    Event finalEvent = events.get(events.size() - 1);
    assertThat(finalEvent.content().get().parts().get().get(0).text()).hasValue("{\"extra\":null}");
    assertThat(finalEvent.actions().stateDelta()).containsEntry("answer", args);
  }

  private static LlmAgent.Builder agentBuilder(
      BaseLlm model, Schema outputSchema, BaseTool... tools) {
    return LlmAgent.builder()
        .name("agent")
        .model(model)
        .outputSchema(outputSchema)
        .tools(ImmutableList.copyOf(tools));
  }

  /** Runs {@code agent} once in an {@link InMemoryRunner} and returns its events. */
  @CanIgnoreReturnValue
  private static List<Event> runAgent(LlmAgent agent) {
    InMemoryRunner runner = new InMemoryRunner(agent, "test-app");
    Session session = runner.sessionService().createSession("test-app", "user").blockingGet();
    return runner
        .runAsync("user", session.id(), Content.fromParts(Part.fromText("hello")))
        .toList()
        .blockingGet();
  }

  /**
   * Returns the first request an agent with {@code outputSchema} and {@code tools} sends to a model
   * named {@code modelName}.
   */
  private static LlmRequest firstRequest(String modelName, Schema outputSchema, BaseTool... tools) {
    TestLlm scriptedLlm = createTestLlm(createLlmResponse(Content.fromParts(Part.fromText("{}"))));
    runAgent(agentBuilder(new RenamedLlm(modelName, scriptedLlm), outputSchema, tools).build());
    return scriptedLlm.getRequests().get(0);
  }

  private static void assertUsesSetModelResponse(LlmRequest request) {
    assertThat(request.tools()).containsKey(SetModelResponseTool.NAME);
    assertThat(request.tools()).containsKey("test_tool");
    assertThat(String.join("\n", request.getSystemInstructions()))
        .contains("you must provide your final response using the set_model_response tool");
    assertThat(request.config().flatMap(GenerateContentConfig::responseSchema)).isEmpty();
  }
}
