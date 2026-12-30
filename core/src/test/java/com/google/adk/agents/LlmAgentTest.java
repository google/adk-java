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

package com.google.adk.agents;

import static com.google.adk.testing.TestUtils.assertEqualIgnoringFunctionIds;
import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createSubAgent;
import static com.google.adk.testing.TestUtils.createTestAgent;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.adk.testing.TestUtils.simplifyEvents;
import static com.google.common.collect.Iterables.getLast;
import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.Callbacks.AfterModelCallback;
import com.google.adk.agents.Callbacks.AfterToolCallback;
import com.google.adk.agents.Callbacks.BeforeModelCallback;
import com.google.adk.agents.Callbacks.BeforeToolCallback;
import com.google.adk.agents.Callbacks.OnModelErrorCallback;
import com.google.adk.agents.Callbacks.OnToolErrorCallback;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.examples.Example;
import com.google.adk.models.LlmRegistry;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.models.Model;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.telemetry.Tracing;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestUtils.EchoTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.tools.ExampleTool;
import com.google.adk.workflow.NodeConfig;
import com.google.adk.workflow.RetryConfig;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link LlmAgent}. */
@RunWith(JUnit4.class)
public final class LlmAgentTest {
  @Rule public final OpenTelemetryRule openTelemetryRule = OpenTelemetryRule.create();

  private Tracer originalTracer;

  @Before
  public void setup() {
    this.originalTracer = Tracing.getTracer();
    Tracing.setTracerForTesting(openTelemetryRule.getOpenTelemetry().getTracer("gcp.vertex.agent"));
  }

  @After
  public void tearDown() {
    Tracing.setTracerForTesting(originalTracer);
  }

  private static class ClosableToolset implements BaseToolset {
    final AtomicBoolean closed = new AtomicBoolean(false);

    @Override
    public Flowable<BaseTool> getTools(ReadonlyContext readonlyContext) {
      return Flowable.empty();
    }

    @Override
    public void close() {
      closed.set(true);
    }
  }

  @Test
  public void testRun_withNoCallbacks() {
    Content modelContent = Content.fromParts(Part.fromText("Real LLM response"));
    TestLlm testLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent agent = createTestAgent(testLlm);
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(getOnlyElement(events).content()).hasValue(modelContent);
  }

  @Test
  public void testRun_withOutputKey_savesState() {
    Content modelContent = Content.fromParts(Part.fromText("Saved output"));
    TestLlm testLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent agent = createTestAgentBuilder(testLlm).outputKey("myOutput").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).content()).hasValue(modelContent);
    assertThat(events.get(0).finalResponse()).isTrue();

    assertThat(events.get(0).actions().stateDelta()).containsEntry("myOutput", "Saved output");
  }

  @Test
  public void testRun_withOutputKeyAndArrayOutputSchema_savesTheList() {
    Schema outputSchema =
        Schema.builder().type("ARRAY").items(Schema.builder().type("STRING").build()).build();
    TestLlm testLlm = createTestLlm(createTextLlmResponse("[\"a\",\"b\"]"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).outputSchema(outputSchema).outputKey("answer").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(getOnlyElement(events).actions().stateDelta())
        .containsEntry("answer", ImmutableList.of("a", "b"));
  }

  @Test
  public void testRun_withOutputKeyAndIntegerOutputSchema_savesTheNumber() {
    Schema outputSchema = Schema.builder().type("INTEGER").build();
    TestLlm testLlm = createTestLlm(createTextLlmResponse("7"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).outputSchema(outputSchema).outputKey("answer").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(getOnlyElement(events).actions().stateDelta()).containsEntry("answer", 7);
  }

  @Test
  public void testRun_withOutputKeyAndNullForANullableArrayOutputSchema_savesAnEmptyString() {
    Schema outputSchema =
        Schema.builder()
            .type("ARRAY")
            .items(Schema.builder().type("STRING").build())
            .nullable(true)
            .build();
    TestLlm testLlm = createTestLlm(createTextLlmResponse("null"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).outputSchema(outputSchema).outputKey("answer").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(getOnlyElement(events).actions().stateDelta()).containsEntry("answer", "");
  }

  @Test
  public void testRun_withOutputKeyAndFreeFormOutputSchema_savesParsedState() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "city",
                    Schema.builder().type("STRING").build(),
                    "details",
                    Schema.builder().type("OBJECT").build(),
                    "tags",
                    Schema.builder().type("ARRAY").build(),
                    "extra",
                    Schema.builder().build()))
            .build();
    TestLlm testLlm =
        createTestLlm(
            createTextLlmResponse(
                "{\"city\":\"Paris\",\"details\":{\"population\":2100000},"
                    + "\"tags\":[\"a\",1],\"extra\":null}"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).outputSchema(outputSchema).outputKey("answer").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Map<String, Object> expected = new HashMap<>();
    expected.put("city", "Paris");
    expected.put("details", ImmutableMap.of("population", 2100000));
    expected.put("tags", ImmutableList.of("a", 1));
    expected.put("extra", null);
    assertThat(getOnlyElement(events).actions().stateDelta()).containsEntry("answer", expected);
  }

  @Test
  public void testRun_withOutputKeyAndOutputSchema_savesTheDefaultsOfOmittedProperties() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "city",
                    Schema.builder().type("STRING").build(),
                    "country",
                    Schema.builder().type("STRING").default_("France").build()))
            .build();
    TestLlm testLlm = createTestLlm(createTextLlmResponse("{\"city\":\"Paris\"}"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).outputSchema(outputSchema).outputKey("answer").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(getOnlyElement(events).actions().stateDelta())
        .containsEntry("answer", ImmutableMap.of("city", "Paris", "country", "France"));
  }

  @Test
  public void testRun_withOutputKey_savesMultiPartState() {
    Content modelContent = Content.fromParts(Part.fromText("Part 1."), Part.fromText(" Part 2."));
    TestLlm testLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent agent = createTestAgentBuilder(testLlm).outputKey("myMultiPartOutput").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).content()).hasValue(modelContent);
    assertThat(events.get(0).finalResponse()).isTrue();

    assertThat(events.get(0).actions().stateDelta())
        .containsEntry("myMultiPartOutput", "Part 1. Part 2.");
  }

  @Test
  public void testRun_withOutputKey_savesState_ignoresThoughts() {
    Content modelContent =
        Content.fromParts(
            Part.fromText("Saved output"),
            Part.fromText("Ignored thought").toBuilder().thought(true).build());
    TestLlm testLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent agent = createTestAgentBuilder(testLlm).outputKey("myOutput").build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).content()).hasValue(modelContent);
    assertThat(events.get(0).finalResponse()).isTrue();

    assertThat(events.get(0).actions().stateDelta()).containsEntry("myOutput", "Saved output");
  }

  @Test
  public void testRun_withOutputKey_doesNotSaveTheOutputOfATransferredToAgent() {
    LlmAgent subAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("Sub-agent answer")))
            .name("sub_agent")
            .outputKey("subAgentOutput")
            .build();
    Content transferCall =
        Content.fromParts(
            Part.fromFunctionCall("transfer_to_agent", ImmutableMap.of("agent_name", "sub_agent")));
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createLlmResponse(transferCall)))
            .outputKey("myOutput")
            .subAgents(subAgent)
            .build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Event subAgentAnswer = getLast(events);
    assertThat(subAgentAnswer.author()).isEqualTo("sub_agent");
    assertThat(subAgentAnswer.finalResponse()).isTrue();
    assertThat(subAgentAnswer.actions().stateDelta()).doesNotContainKey("myOutput");
    assertThat(subAgentAnswer.actions().stateDelta())
        .containsEntry("subAgentOutput", "Sub-agent answer");
  }

  @Test
  public void testRun_withoutOutputKey_doesNotSaveState() {
    Content modelContent = Content.fromParts(Part.fromText("Some output"));
    TestLlm testLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent agent = createTestAgentBuilder(testLlm).build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).content()).hasValue(modelContent);
    assertThat(events.get(0).finalResponse()).isTrue();

    assertThat(events.get(0).actions().stateDelta()).isEmpty();
  }

  @Test
  public void run_withToolsAndMaxSteps_stopsAfterMaxSteps() {
    ImmutableMap<String, Object> echoArgs = ImmutableMap.of("arg", "value");
    Content contentWithFunctionCall =
        Content.fromParts(Part.fromText("text"), Part.fromFunctionCall("echo_tool", echoArgs));
    Content unreachableContent = Content.fromParts(Part.fromText("This should never be returned."));
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(contentWithFunctionCall),
            createLlmResponse(contentWithFunctionCall),
            createLlmResponse(unreachableContent));
    LlmAgent agent = createTestAgentBuilder(testLlm).tools(new EchoTool()).maxSteps(2).build();
    InvocationContext invocationContext = createInvocationContext(agent);

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Content expectedFunctionResponseContent =
        Content.fromParts(
            Part.fromFunctionResponse(
                "echo_tool", ImmutableMap.<String, Object>of("result", echoArgs)));
    assertThat(events).hasSize(4);
    assertEqualIgnoringFunctionIds(events.get(0).content().get(), contentWithFunctionCall);
    assertEqualIgnoringFunctionIds(events.get(1).content().get(), expectedFunctionResponseContent);
    assertEqualIgnoringFunctionIds(events.get(2).content().get(), contentWithFunctionCall);
    assertEqualIgnoringFunctionIds(events.get(3).content().get(), expectedFunctionResponseContent);
  }

  @Test
  public void testBuild_withNullInstruction_setsInstructionToEmptyString() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .instruction((String) null)
            .build();

    assertThat(agent.instruction()).isEqualTo(new Instruction.Static(""));
  }

  @Test
  public void testCanonicalInstruction_acceptsPlainString() {
    String instruction = "Test static instruction";
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .instruction(instruction)
            .build();
    ReadonlyContext invocationContext = new ReadonlyContext(createInvocationContext(agent));

    String canonicalInstruction =
        agent.canonicalInstruction(invocationContext).blockingGet().getKey();

    assertThat(canonicalInstruction).isEqualTo(instruction);
  }

  @Test
  public void testCanonicalInstruction_providerInstructionInjectsContext() {
    String instruction = "Test provider instruction for invocation: ";
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .instruction(
                new Instruction.Provider(
                    context -> Single.just(instruction + context.invocationId())))
            .build();
    ReadonlyContext invocationContext = new ReadonlyContext(createInvocationContext(agent));

    String canonicalInstruction =
        agent.canonicalInstruction(invocationContext).blockingGet().getKey();

    assertThat(canonicalInstruction).isEqualTo(instruction + invocationContext.invocationId());
  }

  @Test
  public void testBuild_withNullGlobalInstruction_setsGlobalInstructionToEmptyString() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .globalInstruction((String) null)
            .build();

    assertThat(agent.globalInstruction()).isEqualTo(new Instruction.Static(""));
  }

  @Test
  public void testCanonicalGlobalInstruction_acceptsPlainString() {
    String instruction = "Test static global instruction";
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .globalInstruction(instruction)
            .build();
    ReadonlyContext invocationContext = new ReadonlyContext(createInvocationContext(agent));

    String canonicalInstruction =
        agent.canonicalGlobalInstruction(invocationContext).blockingGet().getKey();

    assertThat(canonicalInstruction).isEqualTo(instruction);
  }

  @Test
  public void testCanonicalGlobalInstruction_providerInstructionInjectsContext() {
    String instruction = "Test provider global instruction for invocation: ";
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .globalInstruction(
                new Instruction.Provider(
                    context -> Single.just(instruction + context.invocationId())))
            .build();
    ReadonlyContext invocationContext = new ReadonlyContext(createInvocationContext(agent));

    String canonicalInstruction =
        agent.canonicalGlobalInstruction(invocationContext).blockingGet().getKey();

    assertThat(canonicalInstruction).isEqualTo(instruction + invocationContext.invocationId());
  }

  @Test
  public void resolveModel_withModelName_resolvesFromRegistry() {
    // LlmRegistry caches the model it creates for a name for the life of the JVM, so use a name
    // that no earlier run has resolved.
    String modelName = "test-model-" + UUID.randomUUID();
    TestLlm testLlm = createTestLlm(LlmResponse.builder().build());
    LlmRegistry.registerLlm(modelName, (unusedName) -> testLlm);
    LlmAgent agent = createTestAgentBuilder(testLlm).model(modelName).build();
    Model resolvedModel = agent.resolvedModel();

    assertThat(resolvedModel.modelName()).hasValue(modelName);
    assertThat(resolvedModel.model()).hasValue(testLlm);
  }

  @Test
  public void resolveModel_withModel_usesProvidedModel() {
    TestLlm testLlm = createTestLlm(LlmResponse.builder().build());
    LlmAgent testAgent = createTestAgent(testLlm);

    Model resolvedModel = testAgent.resolvedModel();

    assertThat(resolvedModel.model()).hasValue(testLlm);
    assertThat(resolvedModel.modelName()).hasValue(testLlm.model());
  }

  @Test
  public void canonicalCallbacks_returnsEmptyListWhenNull() {
    TestLlm testLlm = createTestLlm(LlmResponse.builder().build());
    LlmAgent agent = createTestAgent(testLlm);

    assertThat(agent.canonicalBeforeModelCallbacks()).isEmpty();
    assertThat(agent.canonicalAfterModelCallbacks()).isEmpty();
    assertThat(agent.canonicalOnModelErrorCallbacks()).isEmpty();
    assertThat(agent.canonicalBeforeToolCallbacks()).isEmpty();
    assertThat(agent.canonicalAfterToolCallbacks()).isEmpty();
    assertThat(agent.canonicalOnToolErrorCallbacks()).isEmpty();

    assertThat(agent.beforeModelCallback()).isEmpty();
    assertThat(agent.afterModelCallback()).isEmpty();
    assertThat(agent.onModelErrorCallback()).isEmpty();
    assertThat(agent.beforeToolCallback()).isEmpty();
    assertThat(agent.afterToolCallback()).isEmpty();
    assertThat(agent.onToolErrorCallback()).isEmpty();
  }

  @Test
  public void canonicalCallbacks_returnsListWhenPresent() {
    BeforeModelCallback bmc = (unusedCtx, unusedReq) -> Maybe.empty();
    AfterModelCallback amc = (unusedCtx, unusedRes) -> Maybe.empty();
    OnModelErrorCallback omec = (unusedCtx, unusedReq, unusedErr) -> Maybe.empty();
    BeforeToolCallback btc = (unusedInvCtx, unusedTool, unusedArgs, unusedToolCtx) -> Maybe.empty();
    AfterToolCallback atc =
        (unusedInvCtx, unusedTool, unusedArgs, unusedToolCtx, unusedRes) -> Maybe.empty();
    OnToolErrorCallback otec =
        (unusedInvCtx, unusedTool, unusedArgs, unusedToolCtx, unusedErr) -> Maybe.empty();

    TestLlm testLlm = createTestLlm(LlmResponse.builder().build());
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .beforeModelCallback(ImmutableList.of(bmc))
            .afterModelCallback(ImmutableList.of(amc))
            .onModelErrorCallback(ImmutableList.of(omec))
            .beforeToolCallback(ImmutableList.of(btc))
            .afterToolCallback(ImmutableList.of(atc))
            .onToolErrorCallback(ImmutableList.of(otec))
            .build();

    assertThat(agent.canonicalBeforeModelCallbacks()).containsExactly(bmc);
    assertThat(agent.canonicalAfterModelCallbacks()).containsExactly(amc);
    assertThat(agent.canonicalOnModelErrorCallbacks()).containsExactly(omec);
    assertThat(agent.canonicalBeforeToolCallbacks()).containsExactly(btc);
    assertThat(agent.canonicalAfterToolCallbacks()).containsExactly(atc);
    assertThat(agent.canonicalOnToolErrorCallbacks()).containsExactly(otec);

    assertThat(agent.beforeModelCallback()).containsExactly(bmc);
    assertThat(agent.afterModelCallback()).containsExactly(amc);
    assertThat(agent.onModelErrorCallback()).containsExactly(omec);
    assertThat(agent.beforeToolCallback()).containsExactly(btc);
    assertThat(agent.afterToolCallback()).containsExactly(atc);
    assertThat(agent.onToolErrorCallback()).containsExactly(otec);
  }

  @Test
  public void run_sequentialAgents_shareTempStateViaSession() {
    // 1. Setup Session Service and Session
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session =
        sessionService
            .createSession("app", "user", new ConcurrentHashMap<>(), "session1")
            .blockingGet();

    // 2. Agent 1: runs and produces output "value1" to state "temp:key1"
    Content model1Content = Content.fromParts(Part.fromText("value1"));
    TestLlm testLlm1 = createTestLlm(createLlmResponse(model1Content));
    LlmAgent agent1 =
        createTestAgentBuilder(testLlm1).name("agent1").outputKey("temp:key1").build();
    InvocationContext invocationContext1 = createInvocationContext(agent1, sessionService, session);

    List<Event> events1 = agent1.runAsync(invocationContext1).toList().blockingGet();
    assertThat(events1).hasSize(1);
    Event event1 = events1.get(0);
    assertThat(event1.actions()).isNotNull();
    assertThat(event1.actions().stateDelta()).containsEntry("temp:key1", "value1");

    // 3. Simulate orchestrator: append event1 to session, updating its state
    var unused = sessionService.appendEvent(session, event1).blockingGet();
    assertThat(session.state()).containsEntry("temp:key1", "value1");

    // 4. Agent 2: uses Instruction.Provider to read "temp:key1" from session state
    // and generates an instruction based on it.
    TestLlm testLlm2 =
        createTestLlm(createLlmResponse(Content.fromParts(Part.fromText("response2"))));
    LlmAgent agent2 =
        createTestAgentBuilder(testLlm2)
            .name("agent2")
            .instruction(
                new Instruction.Provider(
                    ctx ->
                        Single.just(
                            "Instruction for Agent2 based on Agent1 output: "
                                + ctx.state().get("temp:key1"))))
            .build();
    InvocationContext invocationContext2 = createInvocationContext(agent2, sessionService, session);
    List<Event> events2 = agent2.runAsync(invocationContext2).toList().blockingGet();
    assertThat(events2).hasSize(1);

    // 5. Verify that agent2's LLM received an instruction containing agent1's output
    assertThat(testLlm2.getRequests()).hasSize(1);
    LlmRequest request2 = testLlm2.getRequests().get(0);
    assertThat(request2.getFirstSystemInstruction().get())
        .contains("Instruction for Agent2 based on Agent1 output: value1");
  }

  @Test
  public void close_closesToolsets() throws Exception {
    ClosableToolset toolset1 = new ClosableToolset();
    ClosableToolset toolset2 = new ClosableToolset();
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .tools(toolset1, toolset2)
            .build();
    agent.close().blockingAwait();
    assertThat(toolset1.closed.get()).isTrue();
    assertThat(toolset2.closed.get()).isTrue();
  }

  @Test
  public void close_closesToolsetsOnException() {
    ClosableToolset toolset1 =
        new ClosableToolset() {
          @Override
          public Flowable<BaseTool> getTools(ReadonlyContext readonlyContext) {
            return Flowable.empty();
          }

          @Override
          public void close() {
            super.close();
            throw new RuntimeException("toolset1 failed to close");
          }
        };
    ClosableToolset toolset2 = new ClosableToolset();
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .tools(toolset1, toolset2)
            .build();
    agent.close().test().assertError(RuntimeException.class);
    assertThat(toolset1.closed.get()).isTrue();
    assertThat(toolset2.closed.get()).isTrue();
  }

  @Test
  public void runAsync_createsInvokeAgentSpan() throws InterruptedException {
    Content modelContent = Content.fromParts(Part.fromText("response"));
    TestLlm testLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent agent = createTestAgent(testLlm);
    InvocationContext invocationContext = createInvocationContext(agent);

    agent.runAsync(invocationContext).test().await().assertComplete();

    List<SpanData> spans = openTelemetryRule.getSpans();
    assertThat(spans.stream().anyMatch(s -> s.getName().equals("invoke_agent test agent")))
        .isTrue();
  }

  @Test
  public void runAsync_withTools_createsToolSpans() throws InterruptedException {
    ImmutableMap<String, Object> echoArgs = ImmutableMap.of("arg", "value");
    Content contentWithFunctionCall =
        Content.fromParts(Part.fromText("text"), Part.fromFunctionCall("echo_tool", echoArgs));
    Content finalResponse = Content.fromParts(Part.fromText("finished"));
    TestLlm testLlm =
        createTestLlm(createLlmResponse(contentWithFunctionCall), createLlmResponse(finalResponse));
    LlmAgent agent = createTestAgentBuilder(testLlm).tools(new EchoTool()).build();
    InvocationContext invocationContext = createInvocationContext(agent);

    agent.runAsync(invocationContext).test().await().assertComplete();

    List<SpanData> spans = openTelemetryRule.getSpans();
    SpanData agentSpan = findSpanByName(spans, "invoke_agent test agent");
    List<SpanData> llmSpans = findSpansByName(spans, "call_llm");
    List<SpanData> toolSpans = findSpansByName(spans, "execute_tool echo_tool");

    assertThat(llmSpans).hasSize(2);
    assertThat(toolSpans).hasSize(1);

    String agentSpanId = agentSpan.getSpanContext().getSpanId();
    llmSpans.forEach(s -> assertEquals(agentSpanId, s.getParentSpanContext().getSpanId()));

    // The tool calls and responses are children of the first LLM call that produced the function
    // call.
    String firstLlmSpanId = llmSpans.get(0).getSpanContext().getSpanId();
    toolSpans.forEach(s -> assertEquals(firstLlmSpanId, s.getParentSpanContext().getSpanId()));
  }

  @Test
  public void runAsync_afterToolCallback_propagatesContext() throws InterruptedException {
    ImmutableMap<String, Object> echoArgs = ImmutableMap.of("arg", "value");
    Content contentWithFunctionCall =
        Content.fromParts(Part.fromText("text"), Part.fromFunctionCall("echo_tool", echoArgs));
    Content finalResponse = Content.fromParts(Part.fromText("finished"));
    TestLlm testLlm =
        createTestLlm(createLlmResponse(contentWithFunctionCall), createLlmResponse(finalResponse));

    AfterToolCallback afterToolCallback =
        (invCtx, tool, input, toolCtx, response) -> {
          // Verify that the OpenTelemetry context is correctly propagated to the callback.
          assertThat(Span.current().getSpanContext().isValid()).isTrue();
          return Maybe.empty();
        };

    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .tools(new EchoTool())
            .afterToolCallback(ImmutableList.of(afterToolCallback))
            .build();
    InvocationContext invocationContext = createInvocationContext(agent);

    agent.runAsync(invocationContext).test().await().assertComplete();

    List<SpanData> spans = openTelemetryRule.getSpans();
    findSpanByName(spans, "invoke_agent test agent");
  }

  @Test
  public void runAsync_withSubAgents_createsSpans() throws InterruptedException {
    LlmAgent subAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("sub response")))
            .name("sub-agent")
            .build();

    // Force a transfer to sub-agent using a callback
    AfterModelCallback transferCallback =
        (ctx, response) -> {
          ctx.eventActions().setTransferToAgent(subAgent.name());
          return Maybe.empty();
        };

    TestLlm testLlm = createTestLlm(createTextLlmResponse("initial"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .subAgents(subAgent)
            .afterModelCallback(ImmutableList.of(transferCallback))
            .build();
    InvocationContext invocationContext = createInvocationContext(agent);

    agent.runAsync(invocationContext).test().await().assertComplete();

    List<SpanData> spans = openTelemetryRule.getSpans();
    assertThat(spans.stream().anyMatch(s -> s.getName().equals("invoke_agent test agent")))
        .isTrue();
    assertThat(spans.stream().anyMatch(s -> s.getName().equals("invoke_agent sub-agent"))).isTrue();

    List<SpanData> llmSpans = findSpansByName(spans, "call_llm");
    assertThat(llmSpans).hasSize(2); // One for main agent, one for sub agent
  }

  @Test
  public void run_outputSchemaWithTools_allowed() {
    Schema personShema =
        Schema.builder()
            .type(Type.Known.OBJECT)
            .properties(
                ImmutableMap.of(
                    "name", Schema.builder().type(Type.Known.STRING).build(),
                    "age", Schema.builder().type(Type.Known.INTEGER).build(),
                    "city", Schema.builder().type(Type.Known.STRING).build()))
            .build();
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .outputSchema(personShema)
            .tools(new EchoTool())
            .build();
    assertThat(agent.outputSchema()).hasValue(personShema);
    assertThat(
            agent
                .canonicalTools(new ReadonlyContext(createInvocationContext(agent)))
                .count()
                .blockingGet())
        .isEqualTo(1);
  }

  private List<SpanData> findSpansByName(List<SpanData> spans, String name) {
    return spans.stream().filter(s -> s.getName().equals(name)).toList();
  }

  @CanIgnoreReturnValue
  private SpanData findSpanByName(List<SpanData> spans, String name) {
    return spans.stream()
        .filter(s -> s.getName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("Span not found: " + name));
  }

  @Test
  public void run_withExampleTool_doesNotAddFunctionDeclarations() {
    ExampleTool tool =
        ExampleTool.builder()
            .addExample(
                Example.builder()
                    .input(Content.fromParts(Part.fromText("qin")))
                    .output(ImmutableList.of(Content.fromParts(Part.fromText("qout"))))
                    .build())
            .build();

    Content modelContent = Content.fromParts(Part.fromText("Real LLM response"));
    TestLlm testLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent agent = createTestAgentBuilder(testLlm).tools(tool).build();
    InvocationContext invocationContext = createInvocationContext(agent);

    var unused = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(testLlm.getRequests()).hasSize(1);
    LlmRequest request = testLlm.getRequests().get(0);

    assertThat(request.config().isPresent()).isTrue();
    var config = request.config().get();
    assertThat(config.tools().isPresent()).isFalse();
  }

  @Test
  public void run_withExampleToolWithoutExamples_sendsTheSameSystemInstructionAsWithoutIt() {
    Optional<Content> withTool =
        runAndGetSystemInstruction(ImmutableList.of(ExampleTool.builder().build()));
    Optional<Content> withoutTool = runAndGetSystemInstruction(ImmutableList.of());

    assertThat(withTool).isEqualTo(withoutTool);
  }

  private static Optional<Content> runAndGetSystemInstruction(ImmutableList<BaseTool> tools) {
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent = createTestAgentBuilder(testLlm).instruction("Be brief.").tools(tools).build();

    var unused = agent.runAsync(createInvocationContext(agent)).toList().blockingGet();

    return getOnlyElement(testLlm.getRequests())
        .config()
        .flatMap(GenerateContentConfig::systemInstruction);
  }

  private static String runWithFunctionCallExampleAndGetSystemInstruction(String modelName) {
    ExampleTool tool =
        ExampleTool.builder()
            .addExample(
                Example.builder()
                    .input(Content.fromParts(Part.fromText("What is the weather in Paris?")))
                    .output(
                        ImmutableList.of(
                            Content.builder()
                                .role("model")
                                .parts(
                                    Part.builder()
                                        .functionCall(
                                            FunctionCall.builder()
                                                .name("get_weather")
                                                .args(ImmutableMap.of("city", "Paris")))
                                        .build())
                                .build(),
                            Content.builder()
                                .role("user")
                                .parts(
                                    Part.builder()
                                        .functionResponse(
                                            FunctionResponse.builder()
                                                .name("get_weather")
                                                .response(ImmutableMap.of("temp", 3)))
                                        .build())
                                .build(),
                            Content.builder()
                                .role("model")
                                .parts(Part.fromText("It is 3 degrees in Paris."))
                                .build()))
                    .build())
            .build();
    TestLlm testLlm = new TestLlm(ImmutableList.of(createTextLlmResponse("done")), modelName);
    LlmAgent agent = createTestAgentBuilder(testLlm).tools(tool).build();

    var unused = agent.runAsync(createInvocationContext(agent)).toList().blockingGet();

    return String.join("\n", getOnlyElement(testLlm.getRequests()).getSystemInstructions());
  }

  @Test
  public void run_withExampleTool_geminiModel_rendersExamplesWithPlainFence() {
    String systemInstruction =
        runWithFunctionCallExampleAndGetSystemInstruction("gemini-2.5-flash");

    assertThat(systemInstruction)
        .contains(
            """
            <EXAMPLES>
            Begin few-shot
            The following are examples of user queries and model responses using the available tools.

            EXAMPLE 1:
            Begin example
            [user]
            What is the weather in Paris?
            [model]
            ```
            get_weather(city='Paris')
            ```
            [user]
            ```
            {"name": "get_weather", "response": {"temp": 3}}
            ```
            [model]
            It is 3 degrees in Paris.
            End example

            End few-shot
            <EXAMPLES>\
            """);
  }

  @Test
  public void run_withExampleTool_nonGeminiModel_rendersExamplesWithToolCodeFence() {
    String systemInstruction =
        runWithFunctionCallExampleAndGetSystemInstruction("llama3_vertex_agent");

    assertThat(systemInstruction)
        .contains(
            """
            <EXAMPLES>
            Begin few-shot
            The following are examples of user queries and model responses using the available tools.

            EXAMPLE 1:
            Begin example
            [user]
            What is the weather in Paris?
            [model]
            ```tool_code
            get_weather(city='Paris')
            ```
            [user]
            ```tool_outputs
            {"name": "get_weather", "response": {"temp": 3}}
            ```
            [model]
            It is 3 degrees in Paris.
            End example

            End few-shot
            <EXAMPLES>\
            """);
  }

  @Test
  public void run_withExampleTool_userMessageStartingWithAttachment_appendsExamples() {
    ExampleTool tool =
        ExampleTool.builder()
            .addExample(
                Example.builder()
                    .input(Content.fromParts(Part.fromText("qin")))
                    .output(
                        ImmutableList.of(
                            Content.builder().role("model").parts(Part.fromText("qout")).build()))
                    .build())
            .build();
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent = createTestAgentBuilder(testLlm).tools(tool).build();
    InvocationContext invocationContext =
        createInvocationContext(agent).toBuilder()
            .userContent(
                Content.fromParts(
                    Part.fromBytes(new byte[] {1, 2, 3}, "application/pdf"),
                    Part.fromText("Summarize this document")))
            .build();

    var unused = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(String.join("\n", getOnlyElement(testLlm.getRequests()).getSystemInstructions()))
        .contains("[user]\nqin\n[model]\nqout\n");
  }

  // ---- Resumability: resume into a transferred sub-agent (ResumableLlmAgentTest parity). ----

  private static InvocationContext resumableContextWithSeededEvent(
      LlmAgent rootAgent, Event seededEvent) {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session = sessionService.createSession("app", "user").blockingGet();
    var unused = sessionService.appendEvent(session, seededEvent).blockingGet();
    return InvocationContext.builder()
        .sessionService(sessionService)
        .artifactService(new InMemoryArtifactService())
        .invocationId("inv")
        .agent(rootAgent)
        .session(session)
        .userContent(Content.fromParts(Part.fromText("hi")))
        .runConfig(RunConfig.builder().build())
        .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
        .build();
  }

  /**
   * A transfer event shaped the way the flow really records one: the {@code transfer_to_agent}
   * tool's function response, authored by the transferring agent and carrying the transfer action.
   */
  private static Event transferEvent(String author, String targetAgent) {
    return Event.builder()
        .id("t1")
        .invocationId("inv")
        .author(author)
        .actions(EventActions.builder().transferToAgent(targetAgent).build())
        .content(
            Content.builder()
                .role("user")
                .parts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("transfer-call")
                                .name("transfer_to_agent")
                                .response(ImmutableMap.of())
                                .build())
                        .build())
                .build())
        .build();
  }

  @Test
  public void runAsync_resumeFromTransferCall_runsTransferredSubAgent() {
    LlmAgent sub =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("sub response")))
            .name("sub")
            .build();
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root should not run"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").subAgents(sub).build();
    InvocationContext context = resumableContextWithSeededEvent(root, transferEvent("root", "sub"));
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = root.runAsync(context).toList().blockingGet();

    // The transferred sub-agent runs; the root model is not re-invoked; root marks end-of-agent.
    assertThat(simplifyEvents(events)).contains("sub: sub response");
    assertThat(rootLlm.getRequests()).isEmpty();
    assertThat(
            events.stream()
                .anyMatch(event -> event.author().equals("root") && event.actions().endOfAgent()))
        .isTrue();
    // Recorded in the invocation state too, so a later resume no-ops instead of re-running root.
    assertThat(context.endOfAgents()).containsEntry("root", true);
  }

  @Test
  public void runAsync_resumeUserResponseWithNoMatchingCall_throws() {
    // A user function response matching no prior call is rejected, not silently continued.
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root should not run"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").build();
    Event userResponse =
        Event.builder()
            .id("u1")
            .invocationId("inv")
            .author("user")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("nomatch")
                                .name("tool")
                                .response(ImmutableMap.of("k", "v"))
                                .build())
                        .build()))
            .build();
    InvocationContext context = resumableContextWithSeededEvent(root, userResponse);
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    var resumed = root.runAsync(context).toList();
    assertThrows(IllegalArgumentException.class, resumed::blockingGet);
    assertThat(rootLlm.getRequests()).isEmpty();
  }

  @Test
  public void runAsync_resumeFromTransfer_subAgentRepauses_rootDoesNotEndOfAgent() {
    // The transferred sub-agent pauses again on its own long-running call when resumed.
    Event subPause =
        Event.builder()
            .id("p1")
            .invocationId("inv")
            .author("sub")
            .content(
                Content.builder()
                    .parts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("lro")
                                    .name("waitTool")
                                    .args(ImmutableMap.of())))
                    .role("model")
                    .build())
            .longRunningToolIds(ImmutableSet.of("lro"))
            .build();
    BaseAgent sub = createSubAgent("sub", subPause);
    LlmAgent root =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("root should not run")))
            .name("root")
            .subAgents(sub)
            .build();
    InvocationContext context = resumableContextWithSeededEvent(root, transferEvent("root", "sub"));
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = root.runAsync(context).toList().blockingGet();

    // The sub-agent re-pauses, so root must not mark end-of-agent.
    assertThat(
            events.stream()
                .anyMatch(event -> event.author().equals("root") && event.actions().endOfAgent()))
        .isFalse();
  }

  @Test
  public void runAsync_resumeTransferActionWithoutTransferResponse_continuesRootAgent() {
    // Only a transfer_to_agent function response records a transfer, not the action alone.
    LlmAgent sub =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("sub should not run")))
            .name("sub")
            .build();
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root continues"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").subAgents(sub).build();
    Event actionOnPlainText =
        Event.builder()
            .id("t1")
            .invocationId("inv")
            .author("root")
            .actions(EventActions.builder().transferToAgent("sub").build())
            .content(Content.fromParts(Part.fromText("just text")))
            .build();
    InvocationContext context = resumableContextWithSeededEvent(root, actionOnPlainText);
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = root.runAsync(context).toList().blockingGet();

    assertThat(simplifyEvents(events)).contains("root: root continues");
    assertThat(simplifyEvents(events)).doesNotContain("sub: sub should not run");
  }

  // A user event answering no call must not strand the transfer: the sub-agent still owns the turn.
  @Test
  public void runAsync_resumeAfterTransfer_userEventWithoutFunctionResponse_resumesSubAgent() {
    LlmAgent sub =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("sub resumes")))
            .name("sub")
            .build();
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root should not run"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").subAgents(sub).build();
    InvocationContext context = resumableContextWithSeededEvent(root, transferEvent("root", "sub"));
    var unused =
        context
            .sessionService()
            .appendEvent(
                context.session(),
                Event.builder()
                    .id("u1")
                    .invocationId("inv")
                    .author("user")
                    .content(Content.fromParts(Part.fromText("carry on")))
                    .build())
            .blockingGet();
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = root.runAsync(context).toList().blockingGet();

    assertThat(simplifyEvents(events)).contains("sub: sub resumes");
    assertThat(rootLlm.getRequests()).isEmpty();
  }

  // A sub-agent's transfer to its own sub-agent is not a transfer back to the root.
  @Test
  public void runAsync_resumeAfterSubAgentTransfersToItsSubAgent_resumesThatAgent() {
    LlmAgent grandchild =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("grandchild resumes")))
            .name("grandchild")
            .build();
    TestLlm subLlm = createTestLlm(createTextLlmResponse("sub should not run"));
    LlmAgent sub = createTestAgentBuilder(subLlm).name("sub").subAgents(grandchild).build();
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root should not run"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").subAgents(sub).build();
    InvocationContext context = resumableContextWithSeededEvent(root, transferEvent("root", "sub"));
    var unused =
        context
            .sessionService()
            .appendEvent(
                context.session(), transferEvent("sub", "grandchild").toBuilder().id("t2").build())
            .blockingGet();
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);
    context.setAgentState("sub", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = root.runAsync(context).toList().blockingGet();

    assertThat(simplifyEvents(events)).contains("grandchild: grandchild resumes");
    assertThat(rootLlm.getRequests()).isEmpty();
    assertThat(subLlm.getRequests()).isEmpty();
  }

  // A transfer-back action with no transfer_to_agent response leaves the turn with the sub-agent.
  @Test
  public void runAsync_resumeTransferBackActionWithoutTransferResponse_resumesSubAgent() {
    LlmAgent sub =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("sub resumes")))
            .name("sub")
            .build();
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root should not run"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").subAgents(sub).build();
    InvocationContext context = resumableContextWithSeededEvent(root, transferEvent("root", "sub"));
    var unused =
        context
            .sessionService()
            .appendEvent(
                context.session(),
                Event.builder()
                    .id("t2")
                    .invocationId("inv")
                    .author("sub")
                    .actions(EventActions.builder().transferToAgent("root").build())
                    .content(Content.fromParts(Part.fromText("just text")))
                    .build())
            .blockingGet();
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = root.runAsync(context).toList().blockingGet();

    assertThat(simplifyEvents(events)).contains("sub: sub resumes");
    assertThat(rootLlm.getRequests()).isEmpty();
  }

  // Mirrors AgentTransferTest.transferTargets_ordersSubAgentsThenParentThenPeers: the flow keeps a
  // second copy of this rule that the agents package cannot reach, so both copies are pinned.
  @Test
  public void transferTargets_ordersSubAgentsThenParentThenPeers() {
    LlmAgent child =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("child").build();
    LlmAgent peerA =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("peer_a").build();
    LlmAgent subject =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x")))
            .name("subject")
            .subAgents(child)
            .build();
    LlmAgent peerB =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("peer_b").build();
    LlmAgent unused =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x")))
            .name("parent")
            .subAgents(peerA, subject, peerB)
            .build();

    assertThat(subject.transferTargets().stream().map(BaseAgent::name))
        .containsExactly("child", "parent", "peer_a", "peer_b")
        .inOrder();
  }

  @Test
  public void transferTargets_noLlmAgentParent_returnsOnlySubAgents() {
    LlmAgent child =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("child").build();
    LlmAgent subject =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x")))
            .name("subject")
            .subAgents(child)
            .build();

    assertThat(subject.transferTargets().stream().map(BaseAgent::name)).containsExactly("child");
  }

  @Test
  public void runAsync_resumeFromTransferToMissingAgent_throws() {
    // The transferred-to agent is gone: a resumed transfer must fail, as a live one does.
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root should not run"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").build();
    InvocationContext context =
        resumableContextWithSeededEvent(root, transferEvent("root", "removed_agent"));
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    var resumed = root.runAsync(context).toList();
    assertThrows(IllegalStateException.class, resumed::blockingGet);
    assertThat(rootLlm.getRequests()).isEmpty();
  }

  @Test
  public void runAsync_resumeNoTransfer_continuesRootAgent() {
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("root continues"));
    LlmAgent root = createTestAgentBuilder(rootLlm).name("root").build();
    Event priorModelResponse =
        Event.builder()
            .id("m1")
            .invocationId("inv")
            .author("root")
            .content(Content.fromParts(Part.fromText("earlier response")))
            .build();
    InvocationContext context = resumableContextWithSeededEvent(root, priorModelResponse);
    context.setAgentState("root", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = root.runAsync(context).toList().blockingGet();

    // No transfer recorded: the root agent continues by invoking its model.
    assertThat(simplifyEvents(events)).contains("root: root continues");
    assertThat(rootLlm.getRequests()).hasSize(1);
  }

  @Test
  public void runAsync_resumeFromTransferToPeer_runsTransferredPeerAgent() {
    LlmAgent root =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("root")))
            .name("root")
            .subAgents(
                createTestAgentBuilder(
                        createTestLlm(createTextLlmResponse("agent A should not re-run")))
                    .name("agent_a")
                    .build(),
                createTestAgentBuilder(createTestLlm(createTextLlmResponse("agent B response")))
                    .name("agent_b")
                    .build())
            .build();
    // agent_a transferred to its peer agent_b (not a descendant), then the invocation paused.
    LlmAgent agentA = (LlmAgent) root.findAgent("agent_a").get();
    InvocationContext context =
        resumableContextWithSeededEvent(agentA, transferEvent("agent_a", "agent_b"));
    context.setAgentState("agent_a", ImmutableMap.of(), /* endOfAgent= */ false);

    List<Event> events = agentA.runAsync(context).toList().blockingGet();

    // The transferred peer runs; agent_a does not re-run itself.
    assertThat(simplifyEvents(events)).contains("agent_b: agent B response");
    assertThat(simplifyEvents(events)).doesNotContain("agent_a: agent A should not re-run");
  }

  @Test
  public void builder_nodeConfig_isTheAgentsNodeConfig() {
    NodeConfig nodeConfig =
        NodeConfig.builder()
            .retryConfig(RetryConfig.builder().maxAttempts(3).build())
            .timeout(Duration.ofSeconds(5))
            .build();

    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(createTestLlm(createTextLlmResponse("hi")))
            .nodeConfig(nodeConfig)
            .build();

    assertThat(agent.config()).isEqualTo(nodeConfig);
  }

  @Test
  public void builder_noNodeConfig_usesTheDefault() {
    LlmAgent agent =
        LlmAgent.builder().name("agent").model(createTestLlm(createTextLlmResponse("hi"))).build();

    assertThat(agent.config()).isEqualTo(NodeConfig.builder().build());
  }

  @Test
  public void builder_nullNodeConfig_throws() {
    LlmAgent.Builder builder = LlmAgent.builder();

    assertThrows(NullPointerException.class, () -> builder.nodeConfig(null));
  }
}
