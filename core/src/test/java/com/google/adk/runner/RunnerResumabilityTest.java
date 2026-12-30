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

package com.google.adk.runner;

import static com.google.adk.testing.ResumabilityTestUtils.answerCall;
import static com.google.adk.testing.ResumabilityTestUtils.approveConfirmation;
import static com.google.adk.testing.ResumabilityTestUtils.assertEndOfAgent;
import static com.google.adk.testing.ResumabilityTestUtils.assertNoEndOfAgent;
import static com.google.adk.testing.ResumabilityTestUtils.confirmingEchoFunctionTool;
import static com.google.adk.testing.ResumabilityTestUtils.functionResponseContent;
import static com.google.adk.testing.ResumabilityTestUtils.longRunningEchoFunctionTool;
import static com.google.adk.testing.ResumabilityTestUtils.newSession;
import static com.google.adk.testing.ResumabilityTestUtils.pauseThenSay;
import static com.google.adk.testing.ResumabilityTestUtils.pausingAgent;
import static com.google.adk.testing.ResumabilityTestUtils.pendingFunctionTool;
import static com.google.adk.testing.ResumabilityTestUtils.reloadSession;
import static com.google.adk.testing.ResumabilityTestUtils.resumableRunner;
import static com.google.adk.testing.ResumabilityTestUtils.resume;
import static com.google.adk.testing.ResumabilityTestUtils.resumeFlowable;
import static com.google.adk.testing.ResumabilityTestUtils.runTurn;
import static com.google.adk.testing.ResumabilityTestUtils.runTurnAskingConfirmation;
import static com.google.adk.testing.ResumabilityTestUtils.textAgent;
import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.adk.testing.TestUtils.simplifyEvents;
import static com.google.adk.testing.TestUtils.simplifyResumableEvents;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.CallbackContext;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.LoopAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.GetSessionConfig;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.ListEventsResponse;
import com.google.adk.sessions.ListSessionsResponse;
import com.google.adk.sessions.Session;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.adk.telemetry.Tracing;
import com.google.adk.testing.ResumabilityTestUtils.Tools;
import com.google.adk.testing.TestBaseAgent;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.workflow.Edge;
import com.google.adk.workflow.JoinNode;
import com.google.adk.workflow.Start;
import com.google.adk.workflow.Workflow;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Streams;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Runner tests for durable resumability: {@code ResumabilityConfig.resumable(true)}. */
@RunWith(JUnit4.class)
@SuppressWarnings("deprecation") // The class exists to exercise the deprecated resumability flags.
public final class RunnerResumabilityTest {
  @Rule public final OpenTelemetryRule openTelemetryRule = OpenTelemetryRule.create();

  private Tracer originalTracer;

  private BasePlugin mockPlugin(String name) {
    // CALLS_REAL_METHODS keeps the default Maybe.empty() returns; a bare mock would return null.
    BasePlugin plugin = mock(BasePlugin.class, CALLS_REAL_METHODS);
    when(plugin.getName()).thenReturn(name);
    return plugin;
  }

  @Before
  public void setUp() {
    this.originalTracer = Tracing.getTracer();
    Tracing.setTracerForTesting(
        openTelemetryRule.getOpenTelemetry().getTracer("RunnerResumabilityTest"));
  }

  @After
  public void tearDown() {
    Tracing.setTracerForTesting(originalTracer);
  }

  // A confirmation answer resumes B in SequentialAgent(A, B, C): C runs, A does not re-run.
  @Test
  public void runAsync_withToolConfirmation_inSequentialAgent_runsLaterSubAgentsAfterResume() {
    LlmAgent agentA =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("agent A done")))
            .name("a_agent")
            .build();
    // B pauses right after requesting confirmation, so one follow-up response covers the resume.
    TestLlm bTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("Response after user confirmed."));
    LlmAgent agentB =
        createTestAgentBuilder(bTestLlm)
            .name("b_agent")
            .tools(confirmingEchoFunctionTool())
            .build();
    LlmAgent agentC =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("agent C done")))
            .name("c_agent")
            .build();
    SequentialAgent workflowAgent =
        SequentialAgent.builder()
            .name("workflow_agent")
            .subAgents(ImmutableList.of(agentA, agentB, agentC))
            .build();
    Runner runner = resumableRunner(workflowAgent);
    Session session = newSession(runner);

    ImmutableList<Event> eventsBeforeConfirmation = runTurn(runner, session, "from user");

    // Turn 1: A runs, B pauses for confirmation, and C must not run yet.
    assertThat(simplifyEvents(eventsBeforeConfirmation)).contains("a_agent: agent A done");
    assertThat(simplifyEvents(eventsBeforeConfirmation)).doesNotContain("c_agent: agent C done");

    FunctionCall askUserConfirmationFunctionCall =
        Iterables.getOnlyElement(
            eventsBeforeConfirmation.stream()
                .map(Functions::getAskUserConfirmationFunctionCalls)
                .filter(functionCalls -> !functionCalls.isEmpty())
                .findFirst()
                .get());
    ImmutableList<Event> eventsAfterConfirmation =
        ImmutableList.copyOf(
            runner
                .runAsync(
                    "user",
                    session.id(),
                    Content.fromParts(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id(askUserConfirmationFunctionCall.id().get())
                                    .name(askUserConfirmationFunctionCall.name().get())
                                    .response(ImmutableMap.of("confirmed", true)))
                            .build()))
                .toList()
                .blockingGet());

    // Turn 2: B resumes and runs the tool, then C runs; A is not re-run.
    assertThat(simplifyResumableEvents(eventsAfterConfirmation))
        .containsExactly(
            "b_agent: FunctionResponse(name=echoTool, response={message=hello})",
            "b_agent: Response after user confirmed.",
            "b_agent: end_of_agent",
            "workflow_agent: agent_state={current_sub_agent=c_agent}",
            "c_agent: agent C done",
            "c_agent: end_of_agent",
            "workflow_agent: end_of_agent")
        .inOrder();
  }

  // A pending long-running call pauses SequentialAgent(A, B, C) at B; on resume C runs, not A.
  @Test
  public void runAsync_withLongRunningCall_inSequentialAgent_runsLaterSubAgentsAfterResume() {
    LlmAgent agentA =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("agent A done")))
            .name("a_agent")
            .build();
    // B pauses right after the no-result long-running call, so one response covers the resume.
    TestLlm bTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("agent B resumed"));
    LlmAgent agentB =
        createTestAgentBuilder(bTestLlm).name("b_agent").tools(pendingFunctionTool()).build();
    LlmAgent agentC =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("agent C done")))
            .name("c_agent")
            .build();
    SequentialAgent workflowAgent =
        SequentialAgent.builder()
            .name("workflow_agent")
            .subAgents(ImmutableList.of(agentA, agentB, agentC))
            .build();
    Runner runner = resumableRunner(workflowAgent);
    Session session = newSession(runner);

    ImmutableList<Event> eventsBeforeResume = runTurn(runner, session, "from user");

    // Turn 1: A runs, B issues the long-running call and pauses; C must not run yet.
    assertThat(simplifyEvents(eventsBeforeResume)).contains("a_agent: agent A done");
    assertThat(simplifyEvents(eventsBeforeResume)).doesNotContain("b_agent: agent B resumed");
    assertThat(simplifyEvents(eventsBeforeResume)).doesNotContain("c_agent: agent C done");

    ImmutableList<Event> eventsAfterResume =
        answerCall(
            runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello"));

    // Turn 2: B resumes from the long-running response and C runs; A is not re-run.
    assertThat(simplifyResumableEvents(eventsAfterResume))
        .containsExactly(
            "b_agent: agent B resumed",
            "b_agent: end_of_agent",
            "workflow_agent: agent_state={current_sub_agent=c_agent}",
            "c_agent: agent C done",
            "c_agent: end_of_agent",
            "workflow_agent: end_of_agent")
        .inOrder();
  }

  // A confirmed long-running call that returns nothing keeps SequentialAgent(A, B) paused until
  // the long-running result arrives, then finishes A and runs B.
  @Test
  public void
      runAsync_withConfirmedPendingCall_inSequentialAgent_waitsForResultBeforeNextSubAgent() {
    TestLlm llmA =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("agent A done"));
    TestLlm llmB = createTestLlm(createTextLlmResponse("agent B done"));
    LlmAgent agentA =
        createTestAgentBuilder(llmA).name("a_agent").tools(confirmingPendingFunctionTool()).build();
    LlmAgent agentB = createTestAgentBuilder(llmB).name("b_agent").build();
    SequentialAgent workflowAgent =
        SequentialAgent.builder()
            .name("workflow_agent")
            .subAgents(ImmutableList.of(agentA, agentB))
            .build();
    Runner runner = resumableRunner(workflowAgent);
    Session session = newSession(runner);
    FunctionCall confirmation = runTurnAskingConfirmation(runner, session, "from user");
    assertThat(llmB.getRequests()).isEmpty();

    ImmutableList<Event> afterConfirmation = approveConfirmation(runner, session, confirmation);

    assertPendingMarker(afterConfirmation, "lro_call_id");
    assertThat(llmA.getRequests()).hasSize(1);
    assertThat(llmB.getRequests()).isEmpty();

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("status", "ok"));
    assertThat(simplifyResumableEvents(afterLroResult))
        .containsExactly(
            "a_agent: agent A done",
            "a_agent: end_of_agent",
            "workflow_agent: agent_state={current_sub_agent=b_agent}",
            "b_agent: agent B done",
            "b_agent: end_of_agent",
            "workflow_agent: end_of_agent")
        .inOrder();
  }

  // A LoopAgent(w1, w2) paused on w1 resumes w1, then advances the loop to w2 and closes it.
  @Test
  public void runAsync_withLongRunningCall_inLoopAgent_runsRemainingSubAgentsAfterResume() {
    TestLlm w1TestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("w1 resumed"));
    LlmAgent w1 =
        createTestAgentBuilder(w1TestLlm).name("w1_agent").tools(pendingFunctionTool()).build();
    LlmAgent w2 =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("w2 done")))
            .name("w2_agent")
            .build();
    LoopAgent workflowAgent =
        LoopAgent.builder()
            .name("loop_agent")
            .subAgents(ImmutableList.of(w1, w2))
            .maxIterations(1)
            .build();
    Runner runner = resumableRunner(workflowAgent);
    Session session = newSession(runner);

    ImmutableList<Event> eventsBeforeResume = runTurn(runner, session, "from user");

    // Turn 1: w1 issues the long-running call and pauses; w2 must not run yet.
    assertThat(simplifyEvents(eventsBeforeResume)).doesNotContain("w1_agent: w1 resumed");
    assertThat(simplifyEvents(eventsBeforeResume)).doesNotContain("w2_agent: w2 done");

    ImmutableList<Event> eventsAfterResume =
        answerCall(
            runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello"));

    // Turn 2: w1 resumes, then the loop advances to w2 and closes; w1 is not re-run.
    assertThat(simplifyResumableEvents(eventsAfterResume))
        .containsExactly(
            "w1_agent: w1 resumed",
            "w1_agent: end_of_agent",
            "loop_agent: agent_state={current_sub_agent=w2_agent, times_looped=0}",
            "w2_agent: w2 done",
            "w2_agent: end_of_agent",
            "loop_agent: end_of_agent")
        .inOrder();
  }

  // A transfer runs the sub-agent nested, as in Python: the root closes only after it completes.
  @Test
  public void runAsync_resumable_transferToSubAgent_closesRootAfterSubAgentCompletes() {
    Content transferCall =
        Content.fromParts(
            Part.fromFunctionCall(
                "transfer_to_agent", ImmutableMap.of("agent_name", "sub_agent_1")));
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(transferCall),
            createTextLlmResponse("response1"),
            createTextLlmResponse("response2"));
    LlmAgent subAgent1 = createTestAgentBuilder(testLlm).name("sub_agent_1").build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    Runner runner = resumableRunner(rootAgent);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "hi");

    // The sub-agent runs inside the root's turn; the root closes last.
    assertThat(simplifyResumableEvents(turn1))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1: response1",
            "sub_agent_1: end_of_agent",
            "root_agent: end_of_agent")
        .inOrder();

    ImmutableList<Event> turn2 = runTurn(runner, session, "again");

    // A new turn resumes at the transferred sub-agent, not the finished root.
    assertThat(simplifyEvents(turn2)).contains("sub_agent_1: response2");
  }

  // A transferred-to sub-agent that pauses on a long-running call resumes in the same invocation.
  @Test
  public void runAsync_resumable_transferredSubAgentPausesOnLongRunningCall_resumesSubAgent() {
    Content transferCall =
        Content.fromParts(
            Part.fromFunctionCall(
                "transfer_to_agent", ImmutableMap.of("agent_name", "sub_agent_1")));
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(transferCall),
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("resumed answer"));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").tools(pendingFunctionTool()).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    Runner runner = resumableRunner(rootAgent);
    Session session = newSession(runner);

    ImmutableList<Event> pausedTurn = runTurn(runner, session, "hi");
    String pausedInvocationId = pausedTurn.get(0).invocationId();

    // The sub-agent runs nested and pauses, so neither it nor the root closes.
    ImmutableList<String> pausedEvents = simplifyResumableEvents(pausedTurn);
    assertThat(pausedEvents)
        .contains("sub_agent_1: FunctionCall(name=pendingTool, args={message=hello})");
    assertThat(pausedEvents).doesNotContain("root_agent: end_of_agent");
    assertThat(pausedEvents).doesNotContain("sub_agent_1: end_of_agent");
    assertThat(simplifyEvents(pausedTurn)).doesNotContain("sub_agent_1: resumed answer");

    ImmutableList<Event> resumed =
        ImmutableList.copyOf(
            runner
                .runAsync(
                    "user",
                    session.id(),
                    /* invocationId= */ null,
                    Content.fromParts(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id("lro_call_id")
                                    .name("pendingTool")
                                    .response(ImmutableMap.of("message", "hello")))
                            .build()),
                    RunConfig.builder().build(),
                    /* stateDelta= */ null)
                .toList()
                .blockingGet());

    // The resume continues the transferred sub-agent (same invocation) to completion.
    assertThat(resumed).isNotEmpty();
    assertThat(resumed.stream().allMatch(event -> event.invocationId().equals(pausedInvocationId)))
        .isTrue();
    assertThat(simplifyEvents(resumed)).contains("sub_agent_1: resumed answer");
    // The root is an LlmAgent ancestor of the paused agent, so the resume re-enters it rather than
    // routing past it, and it closes itself once the sub-agent finishes.
    assertThat(simplifyResumableEvents(resumed)).contains("root_agent: end_of_agent");
  }

  // A parent regaining control after a resume calls its model instead of replaying its transfer.
  @Test
  public void runAsync_resumable_subAgentTransfersBackAfterResume_rootAnswers() {
    TestLlm testLlm =
        createTestLlm(
            transferTo("sub_agent_1"),
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            transferTo("root_agent"),
            createTextLlmResponse("root answer"));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").tools(pendingFunctionTool()).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    Runner runner = resumableRunner(rootAgent);
    Session session = newSession(runner);
    runTurn(runner, session, "hi");

    ImmutableList<Event> resumed =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "ok"));

    assertThat(simplifyEvents(resumed)).contains("root_agent: root answer");
  }

  // Resuming uses root's newer transfer over the older transfer back, so the sub-agent resumes.
  @Test
  public void runAsync_resumable_rootTransfersAgainAfterTransferBack_resumesSubAgent() {
    TestLlm testLlm =
        createTestLlm(
            transferTo("sub_agent_1"),
            transferTo("root_agent"),
            transferTo("sub_agent_1"),
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("sub answer"));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").tools(pendingFunctionTool()).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    Runner runner = resumableRunner(rootAgent);
    Session session = newSession(runner);
    runTurn(runner, session, "hi");

    ImmutableList<Event> resumed =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "ok"));

    assertThat(simplifyEvents(resumed)).contains("sub_agent_1: sub answer");
  }

  private static LlmResponse transferTo(String agentName) {
    return createLlmResponse(
        Content.fromParts(
            Part.fromFunctionCall("transfer_to_agent", ImmutableMap.of("agent_name", agentName))));
  }

  // An invocation paused on two long-running calls stays paused until both are answered.
  @Test
  public void runAsync_withTwoLongRunningCalls_pausesUntilBothAnswered() {
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("call_a")
                                    .name("pendingTool")
                                    .args(ImmutableMap.of("message", "a")))
                            .build(),
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("call_b")
                                    .name("pendingTool")
                                    .args(ImmutableMap.of("message", "b")))
                            .build())
                    .build()),
            createTextLlmResponse("both approved"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("root_agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    runTurn(runner, session, "start");
    // Turn 1: both calls are issued and the invocation pauses after one model call.
    assertThat(testLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterFirstAnswer =
        answerCall(runner, session, "call_a", "pendingTool", ImmutableMap.of("message", "a"));
    // One call answered is not enough: nothing runs and the model is not re-invoked.
    assertThat(afterFirstAnswer).isEmpty();
    assertThat(testLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterSecondAnswer =
        answerCall(runner, session, "call_b", "pendingTool", ImmutableMap.of("message", "b"));
    // Both answered: the model is re-invoked and summarizes.
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterSecondAnswer)).contains("root_agent: both approved");
  }

  // Three parallel long-running calls stay paused until all three are answered, even after the
  // call event moves past the last two events.
  @Test
  public void runAsync_withThreeLongRunningCalls_pausesUntilAllThreeAnswered() {
    TestLlm testLlm =
        createTestLlm(
            pendingCalls("call_a", "call_b", "call_c"),
            createTextLlmResponse("all three completed"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("root_agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    runTurn(runner, session, "start");
    assertThat(testLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterFirstAnswer =
        answerCall(runner, session, "call_a", "pendingTool", ImmutableMap.of("message", "a"));
    assertThat(afterFirstAnswer).isEmpty();
    assertThat(testLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterSecondAnswer =
        answerCall(runner, session, "call_b", "pendingTool", ImmutableMap.of("message", "b"));
    assertThat(afterSecondAnswer).isEmpty();
    assertThat(testLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterThirdAnswer =
        answerCall(runner, session, "call_c", "pendingTool", ImmutableMap.of("message", "c"));
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterThirdAnswer)).contains("root_agent: all three completed");
    assertEndOfAgent(afterThirdAnswer, "root_agent");
  }

  // A parent that transferred to a sub-agent stays open while the sub-agent's parallel calls pause
  // silently across partial answers.
  @Test
  public void runAsync_transferredSubAgentWithThreeLongRunningCalls_pausesUntilAllThreeAnswered() {
    TestLlm subLlm =
        createTestLlm(
            pendingCalls("call_a", "call_b", "call_c"),
            createTextLlmResponse("sub completed all three"));
    LlmAgent subAgent =
        createTestAgentBuilder(subLlm).name("sub_agent").tools(pendingFunctionTool()).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(createTestLlm(transferTo("sub_agent")))
            .name("root_agent")
            .subAgents(subAgent)
            .build();
    Runner runner = resumableRunner(rootAgent);
    Session session = newSession(runner);

    runTurn(runner, session, "start");
    assertThat(subLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterFirstAnswer =
        answerCall(runner, session, "call_a", "pendingTool", ImmutableMap.of("message", "a"));
    assertThat(afterFirstAnswer).isEmpty();
    assertThat(subLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterSecondAnswer =
        answerCall(runner, session, "call_b", "pendingTool", ImmutableMap.of("message", "b"));
    assertThat(afterSecondAnswer).isEmpty();
    assertThat(subLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterThirdAnswer =
        answerCall(runner, session, "call_c", "pendingTool", ImmutableMap.of("message", "c"));
    assertThat(subLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterThirdAnswer)).contains("sub_agent: sub completed all three");
    assertEndOfAgent(afterThirdAnswer, "sub_agent");
    assertEndOfAgent(afterThirdAnswer, "root_agent");
  }

  // Under a ParallelAgent, a peer transfer target runs on a descendant sub-branch; its ancestors
  // stay open across partial answers while the sibling branch still finishes.
  @Test
  public void runAsync_peerTransferUnderParallelAgent_pausesUntilAllCallsAnswered() {
    TestLlm subBLlm =
        createTestLlm(
            pendingCalls("call_a", "call_b", "call_c"),
            createTextLlmResponse("peer completed all three"));
    LlmAgent subA =
        createTestAgentBuilder(createTestLlm(transferTo("sub_b"))).name("sub_a").build();
    LlmAgent subB =
        createTestAgentBuilder(subBLlm).name("sub_b").tools(pendingFunctionTool()).build();
    LlmAgent coordinator =
        createTestAgentBuilder(createTestLlm(transferTo("sub_a")))
            .name("coordinator")
            .subAgents(subA, subB)
            .build();
    LlmAgent sibling = textAgent("sibling", "sibling done");
    ParallelAgent parallel =
        ParallelAgent.builder().name("parallel").subAgents(coordinator, sibling).build();
    Runner runner = resumableRunner(parallel);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    assertThat(subBLlm.getRequests()).hasSize(1);
    assertEndOfAgent(turn1, "sibling");
    assertNoEndOfAgent(turn1, "coordinator");
    assertNoEndOfAgent(turn1, "parallel");

    ImmutableList<Event> afterFirstAnswer =
        answerCall(runner, session, "call_a", "pendingTool", ImmutableMap.of("message", "a"));
    assertThat(afterFirstAnswer).isEmpty();
    assertThat(subBLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterSecondAnswer =
        answerCall(runner, session, "call_b", "pendingTool", ImmutableMap.of("message", "b"));
    assertThat(afterSecondAnswer).isEmpty();
    assertThat(subBLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterThirdAnswer =
        answerCall(runner, session, "call_c", "pendingTool", ImmutableMap.of("message", "c"));
    assertThat(subBLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterThirdAnswer)).contains("sub_b: peer completed all three");
    assertEndOfAgent(afterThirdAnswer, "sub_b");
    assertEndOfAgent(afterThirdAnswer, "coordinator");
    assertEndOfAgent(afterThirdAnswer, "parallel");
  }

  // A long-running tool that returns a value resolves in-turn, so the flow summarizes, not pauses.
  @Test
  public void runAsync_withLongRunningCall_resumable_valueReturn_continuesAndSummarizes() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("summarized echo"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(longRunningEchoFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> events = runTurn(runner, session, "from user");

    // Summarized in-turn with no pause, and no end-of-agent: the invocation stays resumable.
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(events)).contains("agent: summarized echo");
    assertThat(events.stream().anyMatch(event -> event.actions().endOfAgent())).isFalse();
  }

  // A resume runs the whole plugin bracket, not only on-event, as the new-invocation path does.
  @Test
  public void runAsync_resume_runsFullPluginBracket() {
    BasePlugin resumePlugin = mockPlugin("resume");
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("resumed and summarized"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent, resumePlugin);
    Session session = newSession(runner);

    runTurn(runner, session, "start");

    ImmutableList<Event> resumed =
        answerCall(
            runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello"));

    assertThat(simplifyEvents(resumed)).contains("agent: resumed and summarized");
    // Twice: once on the initial turn, once on the resume turn, which used to run only on-event.
    verify(resumePlugin, times(2)).onUserMessageCallback(any(), any());
    verify(resumePlugin, times(2)).beforeRunCallback(any());
    verify(resumePlugin, times(2)).afterRunCallback(any());
    verify(resumePlugin, atLeastOnce()).onEventCallback(any(), any());
  }

  // A resume hands beforeRunCallback and the agent the callback data stored in
  // onUserMessageCallback, as a new invocation does.
  @Test
  public void runAsync_resume_keepsCallbackContextDataFromOnUserMessage() {
    CallbackDataRelayPlugin plugin = new CallbackDataRelayPlugin();
    LlmAgent agent = pausingAgent("agent", pauseThenSay("lro_call_id", "resumed and summarized"));
    Runner runner = resumableRunner(agent, plugin);
    Session session = newSession(runner);

    runTurn(runner, session, "start");
    answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello"));

    // First the new invocation, then the resume, whose callbacks used to see an empty map.
    assertThat(plugin.seenBeforeRun).containsExactly("message-1", "message-2").inOrder();
    assertThat(plugin.seenBeforeAgent)
        .containsExactly("agent:message-1", "agent:message-2")
        .inOrder();
  }

  // A resume routed past the root to the sub-agent that paused hands it the same callback data.
  @Test
  public void runAsync_resumeRoutedToSubAgent_keepsCallbackContextDataFromOnUserMessage() {
    CallbackDataRelayPlugin plugin = new CallbackDataRelayPlugin();
    Content transferCall =
        Content.fromParts(
            Part.fromFunctionCall(
                "transfer_to_agent", ImmutableMap.of("agent_name", "sub_agent_1")));
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(transferCall),
            createTextLlmResponse("sub-agent answer"),
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("resumed answer"));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").tools(pendingFunctionTool()).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    Runner runner = resumableRunner(rootAgent, plugin);
    Session session = newSession(runner);

    // The root transfers and the sub-agent answers; the next message goes to the sub-agent alone,
    // which pauses, so the resume routes to it rather than re-entering the root.
    runTurn(runner, session, "hi");
    runTurn(runner, session, "start the job");
    answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello"));

    assertThat(plugin.seenBeforeAgent)
        .containsExactly(
            "root_agent:message-1",
            "sub_agent_1:message-1",
            "sub_agent_1:message-2",
            "sub_agent_1:message-3")
        .inOrder();
  }

  // A plugin that ends the invocation in onUserMessageCallback ends a resume too, as a new
  // invocation.
  @Test
  public void runAsync_resume_endInvocationFromOnUserMessage_skipsTheModel() {
    TestLlm testLlm = pauseThenSay("lro_call_id", "should not be reached");
    LlmAgent agent = pausingAgent("agent", testLlm);
    Runner runner = resumableRunner(agent, new EndOnAnswerPlugin());
    Session session = newSession(runner);

    runTurn(runner, session, "start");
    assertThat(testLlm.getRequests()).hasSize(1);

    answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello"));

    // The plugin ended the resumed invocation, so the model is not asked again.
    assertThat(testLlm.getRequests()).hasSize(1);
  }

  // A resume without a new message hands onRunErrorCallback the callback data stored in
  // beforeRunCallback, as a new invocation does.
  @Test
  public void runAsync_resumeWithoutMessage_onRunErrorSeesBeforeRunData() {
    assertThat(onRunErrorReadsOnFailedResume(/* stateDelta= */ null)).containsExactly("run-2");
  }

  // The same with only a state delta, which the resume stores as a content-less event first.
  @Test
  public void runAsync_resumeWithStateDeltaOnly_onRunErrorSeesBeforeRunData() {
    assertThat(onRunErrorReadsOnFailedResume(ImmutableMap.<String, Object>of("key", "value")))
        .containsExactly("run-2");
  }

  /** What onRunErrorCallback reads when a paused invocation resumes without a message and fails. */
  private static ImmutableList<String> onRunErrorReadsOnFailedResume(
      @Nullable Map<String, Object> stateDelta) {
    FailAfterFirstRunPlugin plugin = new FailAfterFirstRunPlugin();
    LlmAgent agent = pausingAgent("agent", pauseThenSay("lro_call_id", "should not be reached"));
    Runner runner = resumableRunner(agent, plugin);
    Session session = newSession(runner);
    String invocationId = runTurn(runner, session, "start").get(0).invocationId();

    resumeFlowable(runner, session, invocationId, /* newMessage= */ null, stateDelta)
        .test()
        .assertError(IllegalStateException.class);

    return ImmutableList.copyOf(plugin.seenOnRunError);
  }

  /**
   * Stores a numbered value before each run, fails every run after the first, and records what
   * onRunErrorCallback reads back.
   */
  private static final class FailAfterFirstRunPlugin extends BasePlugin {
    private static final String KEY = "run";
    private static final String VALUE = "run-%d";

    private final AtomicInteger runs = new AtomicInteger();
    private final List<String> seenOnRunError = new ArrayList<>();

    FailAfterFirstRunPlugin() {
      super("fail-after-first-run");
    }

    @Override
    public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
      int run = runs.incrementAndGet();
      invocationContext.callbackContextData().put(KEY, VALUE.formatted(run));
      return run == 1 ? Maybe.empty() : Maybe.error(new IllegalStateException("run failed"));
    }

    @Override
    public Completable onRunErrorCallback(InvocationContext invocationContext, Throwable error) {
      seenOnRunError.add(String.valueOf(invocationContext.callbackContextData().get(KEY)));
      return Completable.complete();
    }
  }

  /** Ends the invocation when the message answers a call, so the pausing turn runs normally. */
  private static final class EndOnAnswerPlugin extends BasePlugin {

    EndOnAnswerPlugin() {
      super("end-on-answer");
    }

    @Override
    public Maybe<Content> onUserMessageCallback(
        InvocationContext invocationContext, Content userMessage) {
      if (answersACall(userMessage)) {
        invocationContext.setEndInvocation(true);
      }
      return Maybe.empty();
    }

    private static boolean answersACall(Content message) {
      return message.parts().stream()
          .flatMap(List::stream)
          .anyMatch(part -> part.functionResponse().isPresent());
    }
  }

  /** Stores a numbered value for each user message and records what later callbacks read back. */
  private static final class CallbackDataRelayPlugin extends BasePlugin {
    private static final String KEY = "relay";
    private static final String VALUE = "message-%d";
    private static final String SEEN = "%s:%s";

    private final AtomicInteger userMessages = new AtomicInteger();
    private final List<String> seenBeforeRun = new ArrayList<>();
    private final List<String> seenBeforeAgent = new ArrayList<>();

    CallbackDataRelayPlugin() {
      super("callback-data-relay");
    }

    @Override
    public Maybe<Content> onUserMessageCallback(
        InvocationContext invocationContext, Content userMessage) {
      invocationContext
          .callbackContextData()
          .put(KEY, VALUE.formatted(userMessages.incrementAndGet()));
      return Maybe.empty();
    }

    @Override
    public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
      seenBeforeRun.add(String.valueOf(invocationContext.callbackContextData().get(KEY)));
      return Maybe.empty();
    }

    @Override
    public Maybe<Content> beforeAgentCallback(BaseAgent agent, CallbackContext callbackContext) {
      seenBeforeAgent.add(
          SEEN.formatted(
              agent.name(), callbackContext.invocationContext().callbackContextData().get(KEY)));
      return Maybe.empty();
    }
  }

  // An unanswered call keeps the invocation paused: plain text and no message are both inert.
  @Test
  public void resume_pausedCallUnanswered_staysPausedForPlainTextAndNoMessage() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("should not be reached"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> firstTurn = runTurn(runner, session, "start");
    String invocationId = firstTurn.get(0).invocationId();

    // A plain-text message with an explicit invocation id returns instead of throwing.
    ImmutableList<Event> resumedWithText =
        resume(
            runner,
            session,
            invocationId,
            Content.fromParts(Part.fromText("please continue")),
            /* stateDelta= */ null);
    assertThat(resumedWithText).isEmpty();

    ImmutableList<Event> resumedWithNoMessage =
        resume(runner, session, invocationId, /* newMessage= */ null, /* stateDelta= */ null);
    assertThat(resumedWithNoMessage).isEmpty();
    // The call is still unanswered, so the model was never re-invoked past the pausing turn.
    assertThat(testLlm.getRequests()).hasSize(1);
  }

  // A silent pause inside a nested Sequential leaves the outer checkpoint on the inner workflow.
  @Test
  public void runAsync_resume_nestedSequentialSilentPause_checkpointStaysOnUnfinishedInner() {
    LlmAgent a1 = pausingAgent("a1_agent", pauseThenSay("lro_call_id", "a1 resumed"));
    LlmAgent a2 = textAgent("a2_agent", "a2 done");
    SequentialAgent inner =
        SequentialAgent.builder().name("inner_agent").subAgents(ImmutableList.of(a1, a2)).build();
    LlmAgent b = textAgent("b_agent", "b done");
    SequentialAgent outer =
        SequentialAgent.builder().name("outer_agent").subAgents(ImmutableList.of(inner, b)).build();
    Runner runner = resumableRunner(outer);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    // a1 pauses, so neither a2 nor b runs, and no workflow closes.
    assertThat(simplifyEvents(turn1)).doesNotContain("a2_agent: a2 done");
    assertThat(simplifyEvents(turn1)).doesNotContain("b_agent: b done");
    assertNoEndOfAgent(turn1, "outer_agent");
    // The outer checkpoint still names the unfinished inner workflow.
    assertThat(simplifyResumableEvents(turn1))
        .contains("outer_agent: agent_state={current_sub_agent=inner_agent}");

    ImmutableList<Event> resumed =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi"));

    // The resume finishes the inner workflow before advancing the outer one; nothing re-runs.
    assertThat(simplifyEvents(resumed))
        .containsAtLeast("a1_agent: a1 resumed", "a2_agent: a2 done", "b_agent: b done")
        .inOrder();
    assertEndOfAgent(resumed, "outer_agent");
  }

  // A leaf paused under a ParallelAgent resumes, and the enclosing sequence advances past it.
  @Test
  public void runAsync_resume_pausedUnderParallelAgent_advancesEnclosingSequential() {
    LlmAgent leaf =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi")),
                    createTextLlmResponse("leaf resumed")))
            .name("leaf_agent")
            .tools(pendingFunctionTool())
            .build();
    ParallelAgent parallel =
        ParallelAgent.builder().name("parallel_agent").subAgents(ImmutableList.of(leaf)).build();
    LlmAgent next =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("next ran")))
            .name("next_agent")
            .build();
    SequentialAgent root =
        SequentialAgent.builder()
            .name("seq_agent")
            .subAgents(ImmutableList.of(parallel, next))
            .build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);

    runTurn(runner, session, "start");

    ImmutableList<Event> resumed =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi"));

    assertThat(simplifyEvents(resumed)).contains("leaf_agent: leaf resumed");
    // The enclosing sequence then advances past the parallel block.
    assertThat(simplifyEvents(resumed)).contains("next_agent: next ran");
  }

  // A leaf under a ParallelAgent paused on two calls, answered once, stays paused.
  @Test
  public void runAsync_resume_pausedUnderParallelAgent_partiallyAnswered_staysPaused() {
    Content twoLongRunningCalls =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("c1")
                            .name("pendingTool")
                            .args(ImmutableMap.of("message", "a"))
                            .build())
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("c2")
                            .name("pendingTool")
                            .args(ImmutableMap.of("message", "b"))
                            .build())
                    .build())
            .build();
    LlmAgent leaf =
        createTestAgentBuilder(
                createTestLlm(
                    createLlmResponse(twoLongRunningCalls), createTextLlmResponse("leaf summary")))
            .name("leaf_agent")
            .tools(pendingFunctionTool())
            .build();
    ParallelAgent parallel =
        ParallelAgent.builder().name("parallel_agent").subAgents(ImmutableList.of(leaf)).build();
    SequentialAgent root =
        SequentialAgent.builder().name("seq_agent").subAgents(ImmutableList.of(parallel)).build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);

    runTurn(runner, session, "start");

    // Answer only c1; c2 remains unanswered.
    ImmutableList<Event> resumed =
        answerCall(runner, session, "c1", "pendingTool", ImmutableMap.of("message", "a"));

    // c2 is still unanswered, so the model is not re-invoked: no "leaf summary", no new events.
    assertThat(simplifyEvents(resumed)).doesNotContain("leaf_agent: leaf summary");
    assertThat(resumed).isEmpty();
  }

  // Two paused sibling leaves: answering one resumes it while the other holds the sequence.
  @Test
  public void runAsync_resume_parallelSiblingsPartiallyAnswered_answeredSiblingResumes() {
    LlmAgent leafA =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "c1", "pendingTool", ImmutableMap.of("message", "a")),
                    createTextLlmResponse("a resumed")))
            .name("leaf_a")
            .tools(pendingFunctionTool())
            .build();
    LlmAgent leafB =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "c2", "pendingTool", ImmutableMap.of("message", "b")),
                    createTextLlmResponse("b resumed")))
            .name("leaf_b")
            .tools(pendingFunctionTool())
            .build();
    ParallelAgent parallel =
        ParallelAgent.builder()
            .name("parallel_agent")
            .subAgents(ImmutableList.of(leafA, leafB))
            .build();
    LlmAgent next =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("next ran")))
            .name("next_agent")
            .build();
    SequentialAgent root =
        SequentialAgent.builder()
            .name("seq_agent")
            .subAgents(ImmutableList.of(parallel, next))
            .build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);

    runTurn(runner, session, "start");

    // Answer only leaf_a's call; leaf_b's stays unanswered.
    ImmutableList<Event> resumed =
        answerCall(runner, session, "c1", "pendingTool", ImmutableMap.of("message", "a"));

    assertThat(simplifyEvents(resumed)).contains("leaf_a: a resumed");
    assertThat(simplifyEvents(resumed)).doesNotContain("leaf_b: b resumed");
    // leaf_b is still pending, so the sequence must not advance past the parallel block.
    assertThat(simplifyEvents(resumed)).doesNotContain("next_agent: next ran");
    // leaf_b must stay resumable, so nothing above it may close.
    assertNoEndOfAgent(resumed, "leaf_b");
    assertNoEndOfAgent(resumed, "parallel_agent");
    assertNoEndOfAgent(resumed, "seq_agent");
    assertEndOfAgent(resumed, "leaf_a");
  }

  // With the shim off, a plain-text continuation after a pause starts a new invocation.
  @Test
  public void runAsync_plainTextContinuation_autoResumeFlagOff_startsNewInvocation() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "draft")),
            createTextLlmResponse("re-planned"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "draft the note");
    String invocationId = turn1.get(0).invocationId();

    ImmutableList<Event> turn2 = runTurn(runner, session, "Proceed");

    assertThat(testLlm.getRequests()).hasSize(2); // new invocation re-invoked the model
    assertThat(turn2.get(0).invocationId()).isNotEqualTo(invocationId);
  }

  // With resumability off, a completed LlmAgent emits no end-of-agent checkpoint.
  @Test
  public void runAsync_resumabilityDisabled_completedLlmAgent_emitsNoEndOfAgent() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("all done")))
            .name("agent")
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = newSession(runner);

    ImmutableList<Event> events = runTurn(runner, session, "from user");

    assertThat(events.stream().anyMatch(event -> event.actions().endOfAgent())).isFalse();
  }

  // A completed resumable LlmAgent emits a trailing end-of-agent; resuming past it is a no-op.
  @Test
  public void resume_completedInvocation_emitsEndOfAgentThenIsNoOp() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("all done")))
            .name("agent")
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> firstTurn = runTurn(runner, session, "from user");

    // The end-of-agent checkpoint is how a later run can tell the invocation finished.
    Event last = Iterables.getLast(firstTurn);
    assertThat(last.author()).isEqualTo("agent");
    assertThat(last.actions().endOfAgent()).isTrue();

    ImmutableList<Event> resumed =
        resume(
            runner,
            session,
            firstTurn.get(0).invocationId(),
            /* newMessage= */ null,
            /* stateDelta= */ null);

    assertThat(resumed).isEmpty();
  }

  // A function-response resume continues the matching invocation and merges the stateDelta.
  @Test
  public void resume_withFunctionResponseAndStateDelta_resumesSameInvocationAndMergesState() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("resumed answer"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> pausedTurn = runTurn(runner, session, "from user");
    String pausedInvocationId = pausedTurn.get(0).invocationId();
    assertThat(simplifyEvents(pausedTurn)).doesNotContain("agent: resumed answer");

    ImmutableMap<String, Object> stateDelta = ImmutableMap.of("key1", "value1", "key2", 42);
    ImmutableList<Event> resumed =
        ImmutableList.copyOf(
            runner
                .runAsync(
                    "user",
                    session.id(),
                    /* invocationId= */ null,
                    Content.fromParts(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id("lro_call_id")
                                    .name("pendingTool")
                                    .response(ImmutableMap.of("message", "hello")))
                            .build()),
                    RunConfig.builder().build(),
                    stateDelta)
                .toList()
                .blockingGet());

    // The resumed events belong to the original (paused) invocation, not a fresh one.
    assertThat(resumed).isNotEmpty();
    assertThat(resumed.stream().allMatch(event -> event.invocationId().equals(pausedInvocationId)))
        .isTrue();
    assertThat(simplifyEvents(resumed)).contains("agent: resumed answer");
    assertThat(resumed.stream().anyMatch(event -> event.actions().endOfAgent())).isTrue();
    Session finalSession =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(finalSession.state()).containsAtLeastEntriesIn(stateDelta);
    // The delta is also stamped on the appended (function-response) event, for history rehydration.
    Event lastUserEvent =
        Streams.findLast(
                finalSession.events().stream()
                    .filter(event -> Objects.equals(event.author(), "user")))
            .orElseThrow();
    assertThat(lastUserEvent.actions().stateDelta()).containsAtLeastEntriesIn(stateDelta);
  }

  // Python parity (REPLAY_CALLS): a resume runs a persisted, unexecuted call, not the model.
  @Test
  public void resume_unexecutedFunctionCall_replaysCallInsteadOfCallingModel() {
    TestLlm testLlm = createTestLlm(createTextLlmResponse("should not be reached"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("agent")
            .tools(FunctionTool.create(Tools.class, "echoTool"))
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    String invocationId = "inv-replay";
    var unusedUser =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("u1")
                    .invocationId(invocationId)
                    .author("user")
                    .content(Content.fromParts(Part.fromText("go")))
                    .build())
            .blockingGet();
    // The agent's call was persisted but never executed: no function response follows it.
    var unusedCall =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("c1")
                    .invocationId(invocationId)
                    .author("agent")
                    .content(
                        Content.fromParts(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("call_1")
                                        .name("echoTool")
                                        .args(ImmutableMap.of("message", "hi"))
                                        .build())
                                .build()))
                    .build())
            .blockingGet();

    ImmutableList<Event> resumed =
        resume(runner, session, invocationId, /* newMessage= */ null, /* stateDelta= */ null);

    // The scripted model only returns text, so an echoTool response can only come from replay.
    assertThat(
            resumed.stream()
                .flatMap(event -> event.functionResponses().stream())
                .map(response -> response.name().orElse(""))
                .collect(toImmutableList()))
        .contains("echoTool");
    // Replay precedes the model, so the first request already carries the tool's response.
    assertThat(testLlm.getRequests().get(0).contents().toString()).contains("echoTool");
  }

  // Python restricts a transfer to the agent's declared targets; a replay must not get around it.
  @Test
  public void resume_replayedTransferToUndeclaredAgent_fails() {
    TestLlm peerLlm = createTestLlm(createTextLlmResponse("peer child should not run"));
    LlmAgent peerChild = createTestAgentBuilder(peerLlm).name("peer_child").build();
    LlmAgent peer =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("peer")))
            .name("peer")
            .subAgents(peerChild)
            .build();
    // No sub-agents and no peer transfers, so peer_child is not a declared target of agent.
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("should not be reached")))
            .name("agent")
            .disallowTransferToPeers(true)
            .build();
    LlmAgent root =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("root")))
            .name("root")
            .subAgents(agent, peer)
            .build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);
    String invocationId = "inv-bad-transfer";
    var unusedUser =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("u1")
                    .invocationId(invocationId)
                    .author("user")
                    .content(Content.fromParts(Part.fromText("go")))
                    .build())
            .blockingGet();
    // A transfer call persisted but never executed, naming an agent this one may not transfer to.
    var unusedCall =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("c1")
                    .invocationId(invocationId)
                    .author("agent")
                    .content(
                        Content.fromParts(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("call_1")
                                        .name("transfer_to_agent")
                                        .args(ImmutableMap.of("agent_name", "peer_child"))
                                        .build())
                                .build()))
                    .build())
            .blockingGet();

    resumeFlowable(runner, session, invocationId, /* newMessage= */ null, /* stateDelta= */ null)
        .test()
        .assertError(
            error ->
                error instanceof IllegalStateException
                    && error.getMessage().contains("is not allowed to transfer"));
    assertThat(peerLlm.getRequests()).isEmpty();
  }

  // Python parity: a stateDelta resumed with no message is persisted as a content-less event.
  @Test
  public void resume_withStateDeltaAndNoMessage_persistsStateDeltaEvent() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "draft")),
            createTextLlmResponse("done"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    String invocationId = turn1.get(0).invocationId();

    ImmutableMap<String, Object> stateDelta = ImmutableMap.of("key1", "value1");
    var unused = resume(runner, session, invocationId, /* newMessage= */ null, stateDelta);

    Session reloaded =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(reloaded.state()).containsAtLeastEntriesIn(stateDelta);
    assertThat(
            reloaded.events().stream()
                .anyMatch(
                    event ->
                        event.content().isEmpty()
                            && event.actions().stateDelta().containsKey("key1")))
        .isTrue();
  }

  // Checkpoint (end-of-agent) events and the content-less stateDelta event minted on resume draw
  // their ids and timestamps from the Runner's providers, like every other persisted event.
  @Test
  public void resumableRunner_withProviders_checkpointAndStateDeltaEventsUseProviders() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "draft")),
            createTextLlmResponse("done"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    AtomicInteger counter = new AtomicInteger();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> String.format("uuid-%04d", counter.getAndIncrement()))
            .build();
    Session session = newSession(runner);
    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    String invocationId = turn1.get(0).invocationId();
    var unused =
        resume(runner, session, invocationId, /* newMessage= */ null, ImmutableMap.of("key1", "v"));
    // A second, completing turn records an end-of-agent checkpoint.
    Runner completingRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(textAgent("agent", "hello"))
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .sessionService(runner.sessionService())
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> String.format("uuid-%04d", counter.getAndIncrement()))
            .build();
    ImmutableList<Event> turn2 = runTurn(completingRunner, session, "again");

    assertThat(session.id()).isEqualTo("uuid-0000");
    assertThat(invocationId).isEqualTo("e-uuid-0001");
    assertEndOfAgent(turn2, "agent");
    Session reloaded = reloadSession(runner, session);
    assertThat(
            reloaded.events().stream()
                .anyMatch(
                    event ->
                        event.content().isEmpty()
                            && event.actions().stateDelta().containsKey("key1")))
        .isTrue();
    for (Event event : reloaded.events()) {
      assertThat(event.id()).startsWith("uuid-");
      assertThat(event.timestamp()).isEqualTo(1234L);
    }
    assertThat(reloaded.events().stream().map(Event::id).distinct().count())
        .isEqualTo(reloaded.events().size());
  }

  // ResumeInvocationTest parity: a function response resumes an older invocation, not the latest.
  @Test
  public void resume_resumesAnyInvocation_notJustTheLatest() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call-1", "pendingTool", ImmutableMap.of("message", "hi")),
            createTextLlmResponse("llm response in invocation 2"),
            createFunctionCallLlmResponse(
                "call-3", "pendingTool", ImmutableMap.of("message", "hi")),
            createTextLlmResponse("llm response after resuming invocation 1"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    // Invocation 1 pauses on the long-running call.
    ImmutableList<Event> inv1 = runTurn(runner, session, "q1");
    String inv1Id = inv1.get(0).invocationId();
    // Invocation 2 finishes; invocation 3 pauses again.
    runTurn(runner, session, "q2");
    runTurn(runner, session, "q3");

    // Resume invocation 1 (the oldest, not the latest) via its function response.
    ImmutableList<Event> resumed =
        ImmutableList.copyOf(
            runner
                .runAsync(
                    "user",
                    session.id(),
                    inv1Id,
                    Content.fromParts(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id("call-1")
                                    .name("pendingTool")
                                    .response(ImmutableMap.of("message", "hi")))
                            .build()),
                    RunConfig.builder().build(),
                    /* stateDelta= */ null)
                .toList()
                .blockingGet());

    assertThat(simplifyEvents(resumed)).contains("agent: llm response after resuming invocation 1");
    assertThat(resumed.stream().allMatch(event -> event.invocationId().equals(inv1Id))).isTrue();
  }

  // InMemoryRunnerTest parity: resume by invocationId rehydrates the agent's state from history.
  @Test
  public void resume_restoresAgentStateFromHistory() {
    TestBaseAgent agent =
        new TestBaseAgent(
            "test_agent",
            "desc",
            () -> Flowable.<Event>empty(),
            /* subAgents= */ null,
            /* beforeAgentCallbacks= */ null,
            /* afterAgentCallbacks= */ null);
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    Object unusedUser =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("u1")
                    .invocationId("test-inv")
                    .author("user")
                    .content(Content.fromParts(Part.fromText("hi")))
                    .build())
            .blockingGet();
    Object unusedState =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("s1")
                    .invocationId("test-inv")
                    .author("test_agent")
                    .actions(
                        EventActions.builder()
                            .agentState(ImmutableMap.of("saved", "state"))
                            .build())
                    .content(Content.fromParts(Part.fromText("previous response")))
                    .build())
            .blockingGet();

    Object unused =
        runner
            .runAsync(
                "user",
                session.id(),
                "test-inv",
                /* newMessage= */ null,
                RunConfig.builder().build(),
                /* stateDelta= */ null)
            .toList()
            .blockingGet();

    assertThat(agent.getLastInvocationContext().agentStates())
        .containsEntry("test_agent", ImmutableMap.of("saved", "state"));
  }

  // Python parity: resume text is dropped when the invocation already has a user message.
  @Test
  public void resume_withTextMessage_invocationAlreadyHasUserMessage_doesNotAppendIt() {
    TestBaseAgent agent =
        new TestBaseAgent("test_agent", "desc", () -> Flowable.<Event>empty(), null, null, null);
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    Object unusedUser =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("u1")
                    .invocationId("test-inv")
                    .author("user")
                    .content(Content.fromParts(Part.fromText("hi")))
                    .build())
            .blockingGet();

    Object unused =
        runner
            .runAsync(
                "user",
                session.id(),
                "test-inv",
                Content.fromParts(Part.fromText("New message")),
                RunConfig.builder().build(),
                /* stateDelta= */ null)
            .toList()
            .blockingGet();

    Session reloaded =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    // Only the original user message remains: the resume text was not appended.
    assertThat(reloaded.events()).hasSize(1);
    assertThat(
            Iterables.getLast(reloaded.events())
                .content()
                .flatMap(Content::parts)
                .get()
                .get(0)
                .text())
        .hasValue("hi");
  }

  // As in Python, a resume that repeats the invocation's message drops its stateDelta too, unless
  // the root runs on the node path, which keeps it.
  @Test
  public void resume_withTextMessageAndStateDelta_invocationAlreadyHasUserMessage_dropsTheDelta() {
    assertThat(stateAfterRepeatingTheMessage(/* onNodePath= */ false)).doesNotContainKey("k");
  }

  @Test
  public void resume_withTextMessageAndStateDelta_rootOnNodePath_keepsTheDelta() {
    assertThat(stateAfterRepeatingTheMessage(/* onNodePath= */ true)).containsEntry("k", "v");
  }

  private static Map<String, Object> stateAfterRepeatingTheMessage(boolean onNodePath) {
    LlmAgent agent =
        LlmAgent.builder()
            .name("test_agent")
            .model(createTestLlm(createTextLlmResponse("ok")))
            .build();
    App.Builder app =
        App.builder()
            .name("test")
            .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build());
    Runner runner =
        Runner.builder()
            .app((onNodePath ? app.rootNode(agent) : app.rootAgent(agent)).build())
            .build();
    Session session = newSession(runner);
    Object unusedUser =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("u1")
                    .invocationId("test-inv")
                    .author("user")
                    .content(Content.fromParts(Part.fromText("hi")))
                    .build())
            .blockingGet();

    Object unused =
        runner
            .runAsync(
                "user",
                session.id(),
                "test-inv",
                Content.fromParts(Part.fromText("New message")),
                RunConfig.builder().build(),
                new HashMap<>(ImmutableMap.of("k", "v")))
            .toList()
            .blockingGet();

    return runner
        .sessionService()
        .getSession("test", "user", session.id(), Optional.empty())
        .blockingGet()
        .state();
  }

  @Test
  public void build_rootLlmAgentNodeWithCompactionAndNoSummarizer_takesTheAgentsModel() {
    LlmAgent agent =
        LlmAgent.builder()
            .name("test_agent")
            .model(createTestLlm(createTextLlmResponse("ok")))
            .build();

    // Without the agent's model, the default summarizer has none and building throws.
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootNode(agent)
                    .eventsCompactionConfig(
                        new EventsCompactionConfig(
                            /* compactionInterval= */ null,
                            /* overlapSize= */ null,
                            /* summarizer= */ null,
                            /* tokenThreshold= */ 100,
                            /* eventRetentionSize= */ 2))
                    .build())
            .build();

    assertThat(runner).isNotNull();
  }

  // The same resume does append the text when the invocation has no user message to duplicate.
  @Test
  public void resume_withTextMessage_invocationHasNoUserMessage_appendsIt() {
    TestBaseAgent agent =
        new TestBaseAgent("test_agent", "desc", () -> Flowable.<Event>empty(), null, null, null);
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    Object unusedSeed =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("a1")
                    .invocationId("test-inv")
                    .author("test_agent")
                    .content(Content.fromParts(Part.fromText("agent spoke first")))
                    .build())
            .blockingGet();

    Object unused =
        resume(
            runner,
            session,
            "test-inv",
            Content.fromParts(Part.fromText("New message")),
            /* stateDelta= */ null);

    Session reloaded = reloadSession(runner, session);
    assertThat(reloaded.events()).hasSize(2);
    assertThat(
            Iterables.getLast(reloaded.events())
                .content()
                .flatMap(Content::parts)
                .get()
                .get(0)
                .text())
        .hasValue("New message");
  }

  // RunnerTest parity (disabled counterpart): resuming a non-resumable app throws.
  @Test
  public void resume_notResumable_throwsException() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("agent").build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = newSession(runner);
    String sessionId = session.id();

    RunConfig runConfig = RunConfig.builder().build();
    assertThrows(
        IllegalStateException.class,
        () ->
            runner.runAsync(
                "user",
                sessionId,
                "some-inv",
                /* newMessage= */ null,
                runConfig,
                /* stateDelta= */ null));
  }

  // With no invocation id, an orphan function response is rejected rather than fed to the model.
  @Test
  public void resume_functionResponseWithNoMatchingCall_throwsIllegalArgument() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("agent").build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    Content orphanResponse =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("no_such_call")
                        .name("pendingTool")
                        .response(ImmutableMap.of("status", "done")))
                .build());

    runner
        .runAsync(
            "user",
            session.id(),
            /* invocationId= */ null,
            orphanResponse,
            RunConfig.builder().build(),
            /* stateDelta= */ null)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  // Python defaults a role-less message to "user"; without it the LLM request drops the response.
  @Test
  public void resume_messageWithoutRole_persistsItAsAUserTurnTheModelCanSee() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi")),
            createTextLlmResponse("resumed answer"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(pendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    var unused = runTurn(runner, session, "hi");

    // Built with no role, the shape a caller assembling a function response naturally produces.
    Content roleless =
        Content.builder()
            .parts(
                ImmutableList.of(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("lro_call_id")
                                .name("pendingTool")
                                .response(ImmutableMap.of("status", "done")))
                        .build()))
            .build();
    var resumed =
        resume(runner, session, /* invocationId= */ null, roleless, /* stateDelta= */ null);

    assertThat(simplifyEvents(resumed)).contains("agent: resumed answer");
    Content lastRequestContent =
        Iterables.getLast(Iterables.getLast(testLlm.getRequests()).contents());
    assertThat(lastRequestContent.role()).hasValue("user");
    assertThat(lastRequestContent.parts().get().get(0).functionResponse()).isPresent();
  }

  // The ordinary runAsync overload routes into the resumable flow too, so it needs the same
  // role default as the resume overload.
  @Test
  public void runAsync_resumableApp_messageWithoutRole_reachesTheModel() {
    TestLlm testLlm = createTestLlm(createTextLlmResponse("answered"));
    LlmAgent agent = createTestAgentBuilder(testLlm).name("agent").build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    Content roleless =
        Content.builder().parts(ImmutableList.of(Part.fromText("no role here"))).build();

    var unused =
        runner
            .runAsync("user", session.id(), roleless, RunConfig.builder().build())
            .toList()
            .blockingGet();

    Content sent = Iterables.getLast(Iterables.getLast(testLlm.getRequests()).contents());
    assertThat(sent.role()).hasValue("user");
    assertThat(sent.parts().get().get(0).text()).hasValue("no role here");
  }

  // The declared target wins over a same-named agent elsewhere in the tree, as in Python.
  @Test
  public void resume_replayedTransfer_prefersDeclaredTargetOverSameNamedAgent() {
    TestLlm declaredLlm = createTestLlm(createTextLlmResponse("declared ran"));
    TestLlm strangerLlm = createTestLlm(createTextLlmResponse("stranger ran"));
    // Two agents share the name "helper": one is agent's own sub-agent, one is under a peer.
    LlmAgent declaredHelper = createTestAgentBuilder(declaredLlm).name("helper").build();
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("agent")
            .subAgents(declaredHelper)
            .build();
    LlmAgent stranger = createTestAgentBuilder(strangerLlm).name("helper").build();
    LlmAgent peer =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("peer")
            .subAgents(stranger)
            .build();
    LlmAgent root =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("root")
            // peer first, so a tree-wide search reaches its "helper" before the declared one.
            .subAgents(peer, agent)
            .build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);
    String invocationId = "inv-dup-name";
    var unusedUser =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("u1")
                    .invocationId(invocationId)
                    .author("user")
                    .content(Content.fromParts(Part.fromText("go")))
                    .build())
            .blockingGet();
    var unusedCall =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("c1")
                    .invocationId(invocationId)
                    .author("agent")
                    .content(
                        Content.fromParts(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("call_1")
                                        .name("transfer_to_agent")
                                        .args(ImmutableMap.of("agent_name", "helper"))
                                        .build())
                                .build()))
                    .build())
            .blockingGet();

    var unused =
        resume(runner, session, invocationId, /* newMessage= */ null, /* stateDelta= */ null);

    assertThat(declaredLlm.getRequests()).isNotEmpty();
    assertThat(strangerLlm.getRequests()).isEmpty();
  }

  // A message mixing text with a function response resumes on the response; the text is ignored.
  @Test
  public void resume_functionResponseMixedWithText_resumesIgnoringTheText() {
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi")),
                    createTextLlmResponse("done")))
            .name("agent")
            .tools(pendingFunctionTool())
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    runTurn(runner, session, "start");

    Content mixed =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("lro_call_id")
                        .name("pendingTool")
                        .response(ImmutableMap.of("message", "hi")))
                .build(),
            Part.fromText("and also this"));

    ImmutableList<Event> resumed =
        ImmutableList.copyOf(
            runner
                .runAsync(
                    "user",
                    session.id(),
                    /* invocationId= */ null,
                    mixed,
                    RunConfig.builder().build(),
                    /* stateDelta= */ null)
                .blockingIterable());

    assertThat(simplifyEvents(resumed)).contains("agent: done");
  }

  // Responses answering calls from two invocations are rejected, not resolved to the newest.
  // An id-less function response cannot be routed to a call, so the resume is rejected rather than
  // opening a new invocation carrying an orphan response, as in Python.
  @Test
  public void resume_functionResponseWithoutId_throwsIllegalArgument() {
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi")),
                    createTextLlmResponse("done")))
            .name("agent")
            .tools(pendingFunctionTool())
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    runTurn(runner, session, "start");

    Content idLess =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .name("pendingTool")
                        .response(ImmutableMap.of("message", "hi")))
                .build());

    runner
        .runAsync(
            "user",
            session.id(),
            /* invocationId= */ null,
            idLess,
            RunConfig.builder().build(),
            /* stateDelta= */ null)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  @Test
  public void resume_functionResponsesSpanningTwoInvocations_throwsIllegalArgument() {
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "call_a", "pendingTool", ImmutableMap.of("message", "a")),
                    createFunctionCallLlmResponse(
                        "call_b", "pendingTool", ImmutableMap.of("message", "b"))))
            .name("agent")
            .tools(pendingFunctionTool())
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    // Plain text starts a second invocation, which pauses on a long-running call of its own.
    ImmutableList<Event> turn2 = runTurn(runner, session, "another");
    assertThat(turn2.get(0).invocationId()).isNotEqualTo(turn1.get(0).invocationId());

    Content answersBoth =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("call_a")
                        .name("pendingTool")
                        .response(ImmutableMap.of("message", "a")))
                .build(),
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("call_b")
                        .name("pendingTool")
                        .response(ImmutableMap.of("message", "b")))
                .build());

    runner
        .runAsync(
            "user",
            session.id(),
            /* invocationId= */ null,
            answersBoth,
            RunConfig.builder().build(),
            /* stateDelta= */ null)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  // Resuming by invocation id alone recovers the invocation's original user message.
  @Test
  public void resume_withNoNewMessage_restoresOriginalUserContent() {
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi")),
                    createTextLlmResponse("done")))
            .name("agent")
            .tools(pendingFunctionTool())
            .build();
    UserContentCapturingPlugin plugin = new UserContentCapturingPlugin();
    Runner runner = resumableRunner(agent, plugin);
    Session session = newSession(runner);

    ImmutableList<Event> pausedTurn = runTurn(runner, session, "the original ask");
    String pausedInvocationId = pausedTurn.get(0).invocationId();

    resume(runner, session, pausedInvocationId, /* newMessage= */ null, /* stateDelta= */ null);

    assertThat(plugin.lastUserText).isEqualTo("the original ask");
  }

  // A leaf under a SequentialAgent paused on two calls, answered once, must not look completed.
  @Test
  public void runAsync_resume_pausedUnderSequential_partiallyAnswered_doesNotAdvance() {
    Content twoLongRunningCalls =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("c1")
                            .name("pendingTool")
                            .args(ImmutableMap.of("message", "a"))
                            .build())
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("c2")
                            .name("pendingTool")
                            .args(ImmutableMap.of("message", "b"))
                            .build())
                    .build())
            .build();
    LlmAgent leaf =
        createTestAgentBuilder(
                createTestLlm(
                    createLlmResponse(twoLongRunningCalls), createTextLlmResponse("leaf summary")))
            .name("leaf_agent")
            .tools(pendingFunctionTool())
            .build();
    LlmAgent next =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("next ran")))
            .name("next_agent")
            .build();
    SequentialAgent root =
        SequentialAgent.builder().name("seq_agent").subAgents(ImmutableList.of(leaf, next)).build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);

    runTurn(runner, session, "start");

    // Answer only c1; c2 remains unanswered.
    ImmutableList<Event> resumed =
        answerCall(runner, session, "c1", "pendingTool", ImmutableMap.of("message", "a"));

    // The sequence holds: neither the leaf's summary nor the following sub-agent runs.
    assertThat(simplifyEvents(resumed)).doesNotContain("leaf_agent: leaf summary");
    assertThat(simplifyEvents(resumed)).doesNotContain("next_agent: next ran");
  }

  // Python parity: each ParallelAgent sub-agent runs on its own parallel.<subAgent> branch.
  @Test
  public void runAsync_resumable_parallelSubAgents_runOnTheirOwnBranches() {
    LlmAgent branchA =
        createTestAgentBuilder(pauseThenSay("call_a", "branch A resumed"))
            .name("branch_a")
            .tools(pendingFunctionTool())
            .build();
    LlmAgent branchB = textAgent("branch_b", "branch B done");
    ParallelAgent parallel =
        ParallelAgent.builder()
            .name("parallel_agent")
            .subAgents(ImmutableList.of(branchA, branchB))
            .build();
    Runner runner = resumableRunner(parallel);
    Session session = newSession(runner);

    runTurn(runner, session, "start");
    Session reloaded = reloadSession(runner, session);

    assertThat(branchesOf(reloaded, "branch_a")).containsExactly("parallel_agent.branch_a");
    assertThat(branchesOf(reloaded, "branch_b")).containsExactly("parallel_agent.branch_b");
    // The answer inherits the branch of the call it answers, so it lands on branch A alone.
    answerCall(runner, session, "call_a", "pendingTool", ImmutableMap.of("message", "hello"));
    assertThat(branchesOf(reloadSession(runner, session), "user"))
        .contains("parallel_agent.branch_a");
  }

  /** The distinct branch strings carried by {@code author}'s events in {@code session}. */
  private static ImmutableList<String> branchesOf(Session session, String author) {
    return session.events().stream()
        .filter(event -> author.equals(event.author()))
        .map(event -> event.branch().orElse("-"))
        .distinct()
        .collect(toImmutableList());
  }

  // An answer on a parallel sub-branch the LlmAgent cannot see must still resume the leaf.
  @Test
  public void runAsync_resume_hitlAnswerOnSubBranch_resumesInsteadOfStalling() {
    LlmAgent leaf =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi")),
                    createTextLlmResponse("leaf resumed")))
            .name("leaf_agent")
            .tools(pendingFunctionTool())
            .build();
    ParallelAgent parallel =
        ParallelAgent.builder().name("parallel_agent").subAgents(ImmutableList.of(leaf)).build();
    LlmAgent root =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "transfer_call",
                        "transfer_to_agent",
                        ImmutableMap.of("agent_name", "parallel_agent"))))
            .name("root_agent")
            .subAgents(parallel)
            .build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);

    ImmutableList<Event> firstTurn = runTurn(runner, session, "start");
    assertThat(simplifyEvents(firstTurn)).isNotEmpty();

    ImmutableList<Event> resumed =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi"));

    // The paused leaf resumes: the answer's branch does not strand the invocation.
    assertThat(simplifyEvents(resumed)).contains("leaf_agent: leaf resumed");
  }

  // A transfer inside a workflow: the sequence must advance to the sub-agent after the transferring
  // agent once the transferred-to leaf resumes, instead of stranding on the leaf.
  @Test
  public void runAsync_resume_transferInsideSequential_sequenceAdvancesAfterLeafResumes() {
    LlmAgent leaf =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi")),
                    createTextLlmResponse("leaf resumed")))
            .name("leaf_agent")
            .tools(pendingFunctionTool())
            .build();
    LlmAgent transferring =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "transfer_call",
                        "transfer_to_agent",
                        ImmutableMap.of("agent_name", "leaf_agent"))))
            .name("transferring_agent")
            .subAgents(leaf)
            .build();
    LlmAgent next =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("next ran")))
            .name("next_agent")
            .build();
    SequentialAgent root =
        SequentialAgent.builder()
            .name("seq_agent")
            .subAgents(ImmutableList.of(transferring, next))
            .build();
    Runner runner = resumableRunner(root);
    Session session = newSession(runner);

    runTurn(runner, session, "start");

    ImmutableList<Event> resumed =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("message", "hi"));

    assertThat(simplifyEvents(resumed)).contains("leaf_agent: leaf resumed");
    // The enclosing sequence must not stall on the leaf.
    assertThat(simplifyEvents(resumed)).contains("next_agent: next ran");
  }

  /** Records the user content each run is started with, so a resumed run can be checked. */
  private static final class UserContentCapturingPlugin extends BasePlugin {
    private @Nullable String lastUserText;

    UserContentCapturingPlugin() {
      super("user-content-capturing");
    }

    @Override
    public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
      lastUserText =
          invocationContext.userContent().flatMap(Content::parts).stream()
              .flatMap(List::stream)
              .map(part -> part.text().orElse(""))
              .findFirst()
              .orElse(null);
      return Maybe.empty();
    }
  }

  // Resuming a non-existent invocation with no message throws instead of calling the model.
  @Test
  public void resume_nonExistentInvocationId_throwsIllegalArgument() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("agent").build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    runner
        .runAsync(
            "user",
            session.id(),
            "does-not-exist",
            /* newMessage= */ null,
            RunConfig.builder().build(),
            /* stateDelta= */ null)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  // An explicit invocation id skips message resolution, so the orphan check must fire here too.
  @Test
  public void resume_orphanFunctionResponseWithProvidedInvocationId_throwsIllegalArgument() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("x"))).name("agent").build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    Content orphanResponse =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("no_such_call")
                        .name("pendingTool")
                        .response(ImmutableMap.of("status", "done")))
                .build());

    runner
        .runAsync(
            "user",
            session.id(),
            "some-inv",
            orphanResponse,
            RunConfig.builder().build(),
            /* stateDelta= */ null)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  // InMemoryRunnerTest parity: the appended function response inherits the call's branch.
  @Test
  public void resume_withFunctionResponse_copiesBranchFromMatchingCall() {
    TestBaseAgent agent =
        new TestBaseAgent("test_agent", "desc", () -> Flowable.<Event>empty(), null, null, null);
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);
    Object unusedFc =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id("fc1")
                    .invocationId("test-inv")
                    .author("test_agent")
                    .branch("my_special_branch")
                    .content(
                        Content.fromParts(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder().id("call_abc").name("test_func").build())
                                .build()))
                    .build())
            .blockingGet();

    Object unused =
        runner
            .runAsync(
                "user",
                session.id(),
                /* invocationId= */ null,
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("call_abc")
                                .name("test_func")
                                .response(ImmutableMap.of("result", "ok")))
                        .build()),
                RunConfig.builder().build(),
                /* stateDelta= */ null)
            .toList()
            .blockingGet();

    Session reloaded =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    Event lastUser =
        Streams.findLast(reloaded.events().stream().filter(event -> event.author().equals("user")))
            .get();
    assertThat(lastUser.branch()).hasValue("my_special_branch");
  }

  // A pending long-running call stops a resumable LoopAgent after the iteration, as Python ADK v1.
  @Test
  public void runAsync_loopAgentWithLongRunningSubAgent_resumable_stopsAfterFirstIteration() {
    AtomicInteger calls = new AtomicInteger();
    TestLlm loopLlm =
        createTestLlm(
            () ->
                calls.incrementAndGet() <= 5
                    ? Flowable.just(
                        createFunctionCallLlmResponse(
                            "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")))
                    : Flowable.just(createTextLlmResponse("stop")));
    LlmAgent inner =
        createTestAgentBuilder(loopLlm).name("inner").tools(pendingFunctionTool()).build();
    LoopAgent loop =
        LoopAgent.builder()
            .name("loop")
            .subAgents(ImmutableList.of(inner))
            .maxIterations(3)
            .build();
    Runner runner = resumableRunner(loop);
    Session session = newSession(runner);

    ImmutableList<Event> unused = runTurn(runner, session, "from user");

    // Paused after the first iteration: one model call, not maxIterations.
    assertThat(loopLlm.getRequests()).hasSize(1);
  }

  // A pending long-running call pauses only its own ParallelAgent branch, as Python ADK v1 does.
  @Test
  public void runAsync_parallelAgentWithLongRunningBranch_resumable_otherBranchCompletes() {
    TestLlm longRunningLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("unexpected"));
    LlmAgent longRunningBranch =
        createTestAgentBuilder(longRunningLlm)
            .name("long_running_branch")
            .tools(pendingFunctionTool())
            .build();
    LlmAgent plainBranch =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("plain branch done")))
            .name("plain_branch")
            .build();
    ParallelAgent parallel =
        ParallelAgent.builder()
            .name("parallel")
            .subAgents(ImmutableList.of(longRunningBranch, plainBranch))
            .build();
    Runner runner = resumableRunner(parallel);
    Session session = newSession(runner);

    ImmutableList<Event> events = runTurn(runner, session, "from user");

    // The long-running branch paused after one model call; the other branch still completed.
    assertThat(longRunningLlm.getRequests()).hasSize(1);
    assertThat(simplifyEvents(events)).contains("plain_branch: plain branch done");
  }

  @Test
  public void runAsync_withToolConfirmationAndContextFilteredToolset_resumesConfirmedTool() {
    BaseToolset contextFilteredToolset =
        contextFilteredConfirmingEchoToolset(/* returnToolsOnNullContext= */ false);
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("Response after user confirmed."));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(contextFilteredToolset).build();
    Runner runner = resumableRunner(agent);
    Session session =
        runner
            .sessionService()
            .createSession("test", "user", ImmutableMap.of("tool_enabled", true), null)
            .blockingGet();

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "from user");
    ImmutableList<Event> eventsAfterConfirmation =
        approveConfirmation(runner, session, confirmationCall);

    assertThat(simplifyResumableEvents(eventsAfterConfirmation))
        .containsExactly(
            "agent: FunctionResponse(name=echoTool, response={message=hello})",
            "agent: Response after user confirmed.",
            "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void
      runAsync_withToolConfirmationAndContextFilteredToolsetDisabledOnResume_skipsDisabledTool() {
    BaseToolset contextFilteredToolset =
        contextFilteredConfirmingEchoToolset(/* returnToolsOnNullContext= */ true);
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("Tool was disabled before resume."));
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("agent").tools(contextFilteredToolset).build();
    Runner runner = resumableRunner(agent);
    Session session =
        runner
            .sessionService()
            .createSession("test", "user", ImmutableMap.of("tool_enabled", true), null)
            .blockingGet();

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "from user");
    ImmutableList<Event> eventsAfterConfirmation =
        resume(
            runner,
            session,
            /* invocationId= */ null,
            functionResponseContent(
                confirmationCall.id().orElseThrow(),
                confirmationCall.name().orElseThrow(),
                ImmutableMap.of("confirmed", true)),
            ImmutableMap.of("tool_enabled", false));

    assertThat(simplifyResumableEvents(eventsAfterConfirmation))
        .containsExactly("agent: Tool was disabled before resume.", "agent: end_of_agent")
        .inOrder();
  }

  // A JoinNode merges its branches back to the root branch; an LlmAgent after the join still emits
  // endOfAgent=true even while an unrelated sibling workflow branch is paused on an LRO.
  @Test
  public void runAsync_workflowJoinWithPausedSiblingBranch_emitsEndOfAgentForJoinedAgent() {
    LlmAgent asker = pausingAgent("asker", pauseThenSay("lro_1", "asker done"));
    LlmAgent fastA = textAgent("fast_a", "a");
    LlmAgent fastB = textAgent("fast_b", "b");
    JoinNode join = JoinNode.create("join");
    LlmAgent summarizer = textAgent("summarizer", "summary");
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .edges(
                new Edge(Start.INSTANCE, asker),
                new Edge(Start.INSTANCE, fastA),
                new Edge(Start.INSTANCE, fastB),
                new Edge(fastA, join),
                new Edge(fastB, join),
                new Edge(join, summarizer))
            .build();
    Runner runner =
        Runner.builder()
            .scheduler(Schedulers.trampoline())
            .app(
                App.builder()
                    .name("test")
                    .rootNode(workflow)
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .build();
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");

    assertEndOfAgent(turn1, "summarizer");
    assertNoEndOfAgent(turn1, "asker");
  }

  // A parallel sibling whose tool response shares a call ID must not mark another branch's
  // unanswered long-running call as answered, either on the branch or in an enclosing workflow.
  @Test
  public void runAsync_parallelSiblingSharingCallId_withholdsEndOfAgentUntilOwnCallsAnswered() {
    TestLlm llmA =
        createTestLlm(pendingCalls("call_1", "call_2"), createTextLlmResponse("agent_a done"));
    TestLlm llmB =
        createTestLlm(
            createFunctionCallLlmResponse("call_1", "echoTool", ImmutableMap.of("message", "b")),
            createTextLlmResponse("agent_b done"));
    TestLlm llmNext = createTestLlm(createTextLlmResponse("next done"));
    LlmAgent agentA =
        createTestAgentBuilder(llmA).name("agent_a").tools(pendingFunctionTool()).build();
    LlmAgent agentB =
        createTestAgentBuilder(llmB)
            .name("agent_b")
            .tools(FunctionTool.create(Tools.class, "echoTool"))
            .build();
    ParallelAgent parallel =
        ParallelAgent.builder()
            .name("parallel")
            .scheduler(Schedulers.trampoline())
            .subAgents(agentA, agentB)
            .build();
    SequentialAgent seq =
        SequentialAgent.builder()
            .name("seq")
            .subAgents(parallel, createTestAgentBuilder(llmNext).name("next").build())
            .build();
    Runner runner = resumableRunner(seq);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    assertEndOfAgent(turn1, "agent_b");
    assertNoEndOfAgent(turn1, "agent_a");
    assertNoEndOfAgent(turn1, "seq");
    assertThat(llmNext.getRequests()).isEmpty();

    ImmutableList<Event> afterCall2 =
        answerCall(runner, session, "call_2", "pendingTool", ImmutableMap.of("message", "2"));
    assertThat(afterCall2).isEmpty();
    assertThat(llmA.getRequests()).hasSize(1);
    assertThat(llmNext.getRequests()).isEmpty();

    ImmutableList<Event> afterCall1 =
        answerCall(runner, session, "call_1", "pendingTool", ImmutableMap.of("message", "1"));
    assertThat(llmA.getRequests()).hasSize(2);
    assertThat(llmNext.getRequests()).hasSize(1);
    assertThat(simplifyEvents(afterCall1))
        .containsAtLeast("agent_a: agent_a done", "next: next done")
        .inOrder();
    assertEndOfAgent(afterCall1, "agent_a");
    assertEndOfAgent(afterCall1, "parallel");
    assertEndOfAgent(afterCall1, "next");
    assertEndOfAgent(afterCall1, "seq");
  }

  @Test
  public void runAsync_twoParallelBranchesSharingLongRunningCallId_answersBothBranches() {
    TestLlm llmA = createTestLlm(pendingCalls("call_1"), createTextLlmResponse("agent_a done"));
    TestLlm llmB = createTestLlm(pendingCalls("call_1"), createTextLlmResponse("agent_b done"));
    LlmAgent agentA =
        createTestAgentBuilder(llmA).name("agent_a").tools(pendingFunctionTool()).build();
    LlmAgent agentB =
        createTestAgentBuilder(llmB).name("agent_b").tools(pendingFunctionTool()).build();
    ParallelAgent parallel =
        ParallelAgent.builder()
            .name("parallel")
            .scheduler(Schedulers.trampoline())
            .subAgents(agentA, agentB)
            .build();
    Runner runner = resumableRunner(parallel);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    assertNoEndOfAgent(turn1, "agent_a");
    assertNoEndOfAgent(turn1, "agent_b");
    assertNoEndOfAgent(turn1, "parallel");

    ImmutableList<Event> firstAnswer =
        answerCall(runner, session, "call_1", "pendingTool", ImmutableMap.of("message", "first"));
    assertThat(simplifyEvents(firstAnswer)).contains("agent_b: agent_b done");
    assertEndOfAgent(firstAnswer, "agent_b");
    assertNoEndOfAgent(firstAnswer, "agent_a");
    assertNoEndOfAgent(firstAnswer, "parallel");

    ImmutableList<Event> secondAnswer =
        answerCall(runner, session, "call_1", "pendingTool", ImmutableMap.of("message", "second"));
    assertThat(simplifyEvents(secondAnswer)).contains("agent_a: agent_a done");
    assertEndOfAgent(secondAnswer, "agent_a");
    assertEndOfAgent(secondAnswer, "parallel");
  }

  // A later step reusing a call ID already answered in an earlier step must still withhold
  // endOfAgent until the re-issued call receives its own response.
  @Test
  public void
      runAsync_reusedLongRunningCallIdAcrossSteps_withholdsEndOfAgentUntilNewCallAnswered() {
    TestLlm llm =
        createTestLlm(
            pendingCalls("call_1"),
            pendingCalls("call_1", "call_2"),
            createTextLlmResponse("all steps done"));
    Runner runner = resumableRunner(pausingAgent("agent", llm));
    Session session = newSession(runner);

    runTurn(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> step2 =
        answerCall(runner, session, "call_1", "pendingTool", ImmutableMap.of("message", "step1"));
    assertThat(llm.getRequests()).hasSize(2);
    assertNoEndOfAgent(step2, "agent");

    ImmutableList<Event> afterCall2 =
        answerCall(runner, session, "call_2", "pendingTool", ImmutableMap.of("message", "step2-2"));
    assertThat(afterCall2).isEmpty();
    assertThat(llm.getRequests()).hasSize(2);

    ImmutableList<Event> afterReusedCall1 =
        answerCall(runner, session, "call_1", "pendingTool", ImmutableMap.of("message", "step2-1"));
    assertThat(llm.getRequests()).hasSize(3);
    assertThat(simplifyResumableEvents(afterReusedCall1))
        .containsExactly("agent: all steps done", "agent: end_of_agent")
        .inOrder();
  }

  // A mixed model turn calling both a long-running tool and a regular tool clears the regular call
  // via its agent-authored response so an enclosing SequentialAgent advances once the LRO finishes.
  @Test
  public void runAsync_mixedLongRunningAndRegularCallInSequentialAgent_advancesAfterLroAnswered() {
    LlmResponse mixedTurn =
        createLlmResponse(
            Content.builder()
                .role("model")
                .parts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("lro_1")
                                .name("pendingTool")
                                .args(ImmutableMap.of("message", "wait")))
                        .build(),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("reg_1")
                                .name("echoTool")
                                .args(ImmutableMap.of("message", "now")))
                        .build())
                .build());
    TestLlm llmFirst = createTestLlm(mixedTurn, createTextLlmResponse("first done"));
    TestLlm llmSecond = createTestLlm(createTextLlmResponse("second done"));
    LlmAgent first =
        createTestAgentBuilder(llmFirst)
            .name("first")
            .tools(pendingFunctionTool(), FunctionTool.create(Tools.class, "echoTool"))
            .build();
    SequentialAgent seq =
        SequentialAgent.builder()
            .name("seq")
            .subAgents(first, createTestAgentBuilder(llmSecond).name("second").build())
            .build();
    Runner runner = resumableRunner(seq);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    assertNoEndOfAgent(turn1, "first");
    assertNoEndOfAgent(turn1, "seq");
    assertThat(llmSecond.getRequests()).isEmpty();

    ImmutableList<Event> turn2 =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("message", "ready"));
    assertThat(simplifyResumableEvents(turn2))
        .containsExactly(
            "first: first done",
            "first: end_of_agent",
            "seq: agent_state={current_sub_agent=second}",
            "second: second done",
            "second: end_of_agent",
            "seq: end_of_agent")
        .inOrder();
  }

  @Test
  public void runAsync_multiResponseInNewerInvocationWithReusedCallId_staysInNewerInvocation() {
    TestLlm llm = createTestLlm(pendingCalls("call_1"), createTextLlmResponse("second done"));
    LlmAgent agent =
        createTestAgentBuilder(llm)
            .name("agent")
            .tools(pendingFunctionTool(), FunctionTool.create(Tools.class, "echoTool"))
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    // inv-1 leaves long-running call_1 unanswered (abandoned).
    ImmutableList<Event> firstTurn = runTurn(runner, session, "start first");
    assertNoEndOfAgent(firstTurn, "agent");

    // inv-2 has an unanswered regular call reusing call_1 alongside call_2.
    Session stored = reloadSession(runner, session);
    runner
        .sessionService()
        .appendEvent(
            stored,
            Event.builder()
                .id("inv2-user")
                .invocationId("inv-2")
                .author("user")
                .content(Content.fromParts(Part.fromText("start second")))
                .build())
        .ignoreElement()
        .blockingAwait();
    runner
        .sessionService()
        .appendEvent(
            stored,
            Event.builder()
                .id("inv2-calls")
                .invocationId("inv-2")
                .author("agent")
                .content(
                    Content.builder()
                        .role("model")
                        .parts(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("call_1")
                                        .name("echoTool")
                                        .args(ImmutableMap.of("message", "1"))
                                        .build())
                                .build(),
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("call_2")
                                        .name("echoTool")
                                        .args(ImmutableMap.of("message", "2"))
                                        .build())
                                .build())
                        .build())
                .build())
        .ignoreElement()
        .blockingAwait();

    Content combinedAnswers =
        Content.builder()
            .role("user")
            .parts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("call_1")
                            .name("echoTool")
                            .response(ImmutableMap.of("message", "1"))
                            .build())
                    .build(),
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("call_2")
                            .name("echoTool")
                            .response(ImmutableMap.of("message", "2"))
                            .build())
                    .build())
            .build();
    ImmutableList<Event> resumed =
        ImmutableList.copyOf(
            runner.runAsync("user", session.id(), combinedAnswers).toList().blockingGet());

    assertThat(simplifyResumableEvents(resumed))
        .containsExactly("agent: second done", "agent: end_of_agent")
        .inOrder();
    assertThat(resumed.stream().map(Event::invocationId).distinct().collect(toImmutableList()))
        .containsExactly("inv-2");
  }

  @Test
  public void runAsync_nonResumableAnsweredLroFollowedByReusedCallId_routesToNewerAgent() {
    TestLlm llmB = createTestLlm(pendingCalls("call_1"), createTextLlmResponse("agent_b done"));
    LlmAgent agentB =
        createTestAgentBuilder(llmB).name("agent_b").tools(pendingFunctionTool()).build();
    TestLlm llmA =
        createTestLlm(
            pendingCalls("call_1"),
            createFunctionCallLlmResponse(
                "transfer_1", "transfer_to_agent", ImmutableMap.of("agent_name", "agent_b")),
            createTextLlmResponse("unexpected agent_a"));
    LlmAgent agentA =
        createTestAgentBuilder(llmA)
            .name("agent_a")
            .tools(pendingFunctionTool())
            .subAgents(agentB)
            .build();
    InMemoryRunner runner = new InMemoryRunner(agentA, "test_app");
    Session session = runner.sessionService().createSession("test_app", "user").blockingGet();

    runTurn(runner, session, "start");
    answerCall(runner, session, "call_1", "pendingTool", ImmutableMap.of("message", "for a"));
    ImmutableList<Event> finalTurn =
        answerCall(runner, session, "call_1", "pendingTool", ImmutableMap.of("message", "for b"));

    assertThat(simplifyEvents(finalTurn)).contains("agent_b: agent_b done");
    assertThat(simplifyEvents(finalTurn)).doesNotContain("agent_a: unexpected agent_a");
  }

  private static void assertPendingMarker(ImmutableList<Event> events, String callId) {
    Event marker = Iterables.getOnlyElement(events);
    assertThat(marker.content()).isEmpty();
    assertThat(marker.longRunningToolIds().orElseThrow()).containsExactly(callId);
  }

  @Test
  public void runAsync_withConfirmingLongRunningCall_pausesAfterApprovalUntilResultArrives() {
    TestLlm llm = pauseThenSay("lro_1", "done");
    LlmAgent agent =
        createTestAgentBuilder(llm).name("agent").tools(confirmingPendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(afterApproval, "lro_1");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "completed"));
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(toolResponses(llm, 1)).containsExactly(ImmutableMap.of("status", "completed"));
    assertThat(simplifyResumableEvents(afterLroResult))
        .containsExactly("agent: done", "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void runAsync_newTurnWhileApprovedToolRuns_reportsPendingInsteadOfAskingAgain() {
    TestLlm llm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_1", "pendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("still running"),
            createTextLlmResponse("done"));
    LlmAgent agent =
        createTestAgentBuilder(llm).name("agent").tools(confirmingPendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    FunctionCall confirmation = runTurnAskingConfirmation(runner, session, "start");
    approveConfirmation(runner, session, confirmation);
    runTurn(runner, session, "How is it going?");

    assertThat(llm.getRequests()).hasSize(2);
    assertThat(toolResponses(llm, 1)).containsExactly(ImmutableMap.of("status", "pending"));

    ImmutableList<Event> completed =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "completed"));
    assertThat(simplifyEvents(completed)).contains("agent: done");
    assertThat(toolResponses(llm, 2)).containsExactly(ImmutableMap.of("status", "completed"));
  }

  private static ImmutableList<Map<String, Object>> toolResponses(TestLlm llm, int requestIndex) {
    return llm.getRequests().get(requestIndex).contents().stream()
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .flatMap(part -> part.functionResponse().stream())
        .map(response -> response.response().orElseThrow())
        .collect(toImmutableList());
  }

  @Test
  public void runAsync_withPluginConfirmationOnLongRunningCall_pausesAfterApprovalUntilResult() {
    TestLlm llm = pauseThenSay("lro_1", "plugin done");
    LlmAgent agent = createTestAgentBuilder(llm).name("agent").tools(pendingFunctionTool()).build();
    BasePlugin confirmationPlugin =
        new BasePlugin("confirm_lro") {
          @Override
          public Maybe<Map<String, Object>> beforeToolCallback(
              BaseTool tool, Map<String, Object> toolArgs, ToolContext toolContext) {
            if (toolContext.toolConfirmation().isEmpty()) {
              toolContext.requestConfirmation("Approve pendingTool?");
              return Maybe.just(ImmutableMap.of("error", "This tool call requires confirmation."));
            }
            if (!toolContext.toolConfirmation().get().confirmed()) {
              return Maybe.just(ImmutableMap.of("error", "This tool call is rejected."));
            }
            return Maybe.empty();
          }
        };
    Runner runner = resumableRunner(agent, confirmationPlugin);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(afterApproval, "lro_1");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "ok"));
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(simplifyResumableEvents(afterLroResult))
        .containsExactly("agent: plugin done", "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void runAsync_withConfirmingLongRunningCallRejected_callsLlmImmediately() {
    TestLlm llm = pauseThenSay("lro_1", "cancelled");
    LlmAgent agent =
        createTestAgentBuilder(llm).name("agent").tools(confirmingPendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterRejection =
        answerCall(
            runner,
            session,
            confirmationCall.id().orElseThrow(),
            confirmationCall.name().orElseThrow(),
            ImmutableMap.of("confirmed", false));
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(afterRejection.stream().anyMatch(Event::hasPendingLongRunningToolCall)).isFalse();
    assertThat(simplifyResumableEvents(afterRejection))
        .containsExactly(
            "agent: FunctionResponse(name=pendingTool, response={error=This tool call is"
                + " rejected.})",
            "agent: cancelled",
            "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void runAsync_withConfirmingLongRunningCallReturningValueOnApproval_continuesToLlm() {
    TestLlm llm =
        createTestLlm(
            createFunctionCallLlmResponse("lro_1", "echoTool", ImmutableMap.of("message", "sync")),
            createTextLlmResponse("echoed"));
    FunctionTool confirmingLongRunningEcho =
        FunctionTool.create(
            Tools.class, "echoTool", /* requireConfirmation= */ true, /* isLongRunning= */ true);
    LlmAgent agent =
        createTestAgentBuilder(llm).name("agent").tools(confirmingLongRunningEcho).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(simplifyResumableEvents(afterApproval))
        .containsExactly(
            "agent: FunctionResponse(name=echoTool, response={message=sync})",
            "agent: echoed",
            "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void
      runAsync_withConfirmingLongRunningCallReturningValueAndDelayedSessionAppend_continuesToLlm() {
    TestLlm llm =
        createTestLlm(
            createFunctionCallLlmResponse("lro_1", "echoTool", ImmutableMap.of("message", "sync")),
            createTextLlmResponse("echoed"));
    FunctionTool confirmingLongRunningEcho =
        FunctionTool.create(
            Tools.class, "echoTool", /* requireConfirmation= */ true, /* isLongRunning= */ true);
    LlmAgent agent =
        createTestAgentBuilder(llm).name("agent").tools(confirmingLongRunningEcho).build();
    BaseSessionService delayedSessions =
        new BaseSessionService() {
          private final InMemorySessionService delegate = new InMemorySessionService();

          @Override
          public Single<Session> createSession(
              String appName,
              String userId,
              @Nullable ConcurrentMap<String, Object> state,
              @Nullable String sessionId) {
            return delegate.createSession(appName, userId, state, sessionId);
          }

          @Override
          public Maybe<Session> getSession(
              String appName, String userId, String sessionId, Optional<GetSessionConfig> config) {
            return delegate.getSession(appName, userId, sessionId, config);
          }

          @Override
          public Single<ListSessionsResponse> listSessions(String appName, String userId) {
            return delegate.listSessions(appName, userId);
          }

          @Override
          public Completable deleteSession(String appName, String userId, String sessionId) {
            return delegate.deleteSession(appName, userId, sessionId);
          }

          @Override
          public Single<ListEventsResponse> listEvents(
              String appName, String userId, String sessionId) {
            return delegate.listEvents(appName, userId, sessionId);
          }

          @Override
          public Single<Event> appendEvent(Session session, Event event) {
            return Single.timer(20, MILLISECONDS)
                .flatMap(unused -> delegate.appendEvent(session, event));
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .sessionService(delayedSessions)
            .build();
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(simplifyResumableEvents(afterApproval))
        .containsExactly(
            "agent: FunctionResponse(name=echoTool, response={message=sync})",
            "agent: echoed",
            "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void runAsync_withMixedConfirmingLongRunningAndRegularCall_pausesUntilLroResult() {
    LlmResponse mixedTurn =
        createLlmResponse(
            Content.builder()
                .role("model")
                .parts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("lro_1")
                                .name("pendingTool")
                                .args(ImmutableMap.of("message", "wait")))
                        .build(),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("reg_1")
                                .name("echoTool")
                                .args(ImmutableMap.of("message", "now")))
                        .build())
                .build());
    TestLlm llm = createTestLlm(mixedTurn, createTextLlmResponse("both done"));
    LlmAgent agent =
        createTestAgentBuilder(llm)
            .name("agent")
            .tools(confirmingPendingFunctionTool(), FunctionTool.create(Tools.class, "echoTool"))
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(afterApproval, "lro_1");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "ready"));
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(simplifyResumableEvents(afterLroResult))
        .containsExactly("agent: both done", "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void
      runAsync_withConfirmingLongRunningAndConfirmingRegularApprovedTogether_invokesLroOnceAndPauses() {
    LlmResponse mixedTurn =
        createLlmResponse(
            Content.builder()
                .role("model")
                .parts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("lro_1")
                                .name("countingPendingTool")
                                .args(ImmutableMap.of("message", "wait")))
                        .build(),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("reg_1")
                                .name("echoTool")
                                .args(ImmutableMap.of("message", "now")))
                        .build())
                .build());
    CountingPendingTool counter = new CountingPendingTool();
    FunctionTool confirmingCountingLro =
        FunctionTool.create(
            counter,
            "countingPendingTool",
            /* requireConfirmation= */ true,
            /* isLongRunning= */ true);
    TestLlm llm = createTestLlm(mixedTurn, createTextLlmResponse("both approved done"));
    LlmAgent agent =
        createTestAgentBuilder(llm)
            .name("agent")
            .tools(confirmingCountingLro, confirmingEchoFunctionTool())
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    ImmutableList<FunctionCall> confirmationCalls =
        turn1.stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(toImmutableList());
    assertThat(confirmationCalls).hasSize(2);
    assertThat(counter.calls.get()).isEqualTo(0);

    Content approveBoth =
        Content.builder()
            .role("user")
            .parts(
                confirmationCalls.stream()
                    .map(call ->
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id(call.id().orElseThrow())
                                    .name(call.name().orElseThrow())
                                    .response(ImmutableMap.of("confirmed", true)))
                            .build())
                    .collect(toImmutableList()))
            .build();
    ImmutableList<Event> afterApproval =
        ImmutableList.copyOf(
            runner.runAsync("user", session.id(), approveBoth).toList().blockingGet());
    assertThat(counter.calls.get()).isEqualTo(1);
    assertThat(llm.getRequests()).hasSize(1);
    assertThat(afterApproval).hasSize(2);
    assertThat(afterApproval.get(0).finalResponse()).isFalse();
    assertPendingMarker(ImmutableList.of(afterApproval.get(1)), "lro_1");
    assertThat(simplifyResumableEvents(ImmutableList.of(afterApproval.get(0))))
        .containsExactly("agent: FunctionResponse(name=echoTool, response={message=now})");

    ImmutableList<Event> afterLroResult =
        answerCall(
            runner, session, "lro_1", "countingPendingTool", ImmutableMap.of("status", "ready"));
    assertThat(counter.calls.get()).isEqualTo(1);
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(simplifyResumableEvents(afterLroResult))
        .containsExactly("agent: both approved done", "agent: end_of_agent")
        .inOrder();
  }

  public static final class CountingPendingTool {
    final AtomicInteger calls = new AtomicInteger();

    public @Nullable ImmutableMap<String, Object> countingPendingTool(String message) {
      calls.incrementAndGet();
      return null;
    }
  }

  @Test
  public void runAsync_withTwoParallelConfirmingLongRunningCalls_pausesUntilBothResultsArrive() {
    TestLlm llm =
        createTestLlm(pendingCalls("lro_1", "lro_2"), createTextLlmResponse("both confirmed done"));
    LlmAgent agent =
        createTestAgentBuilder(llm).name("agent").tools(confirmingPendingFunctionTool()).build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    ImmutableList<FunctionCall> confirmationCalls =
        turn1.stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(toImmutableList());
    assertThat(confirmationCalls).hasSize(2);
    assertThat(llm.getRequests()).hasSize(1);

    for (FunctionCall call : confirmationCalls) {
      FunctionCall original = (FunctionCall) call.args().orElseThrow().get("originalFunctionCall");
      assertPendingMarker(approveConfirmation(runner, session, call), original.id().orElseThrow());
    }
    assertThat(llm.getRequests()).hasSize(1);

    assertThat(
            answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("result", "one")))
        .isEmpty();
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterSecondResult =
        answerCall(runner, session, "lro_2", "pendingTool", ImmutableMap.of("result", "two"));
    assertThat(llm.getRequests()).hasSize(2);
    assertThat(simplifyResumableEvents(afterSecondResult))
        .containsExactly("agent: both confirmed done", "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void runAsync_withConfirmingLongRunningCallInLoopAgent_waitsBeforeNextIteration() {
    TestLlm llm =
        createTestLlm(
            pendingCalls("lro_1"),
            createTextLlmResponse("iter 1 done"),
            createTextLlmResponse("iter 2 done"));
    LlmAgent body =
        createTestAgentBuilder(llm).name("body").tools(confirmingPendingFunctionTool()).build();
    LoopAgent loop = LoopAgent.builder().name("loop").maxIterations(2).subAgents(body).build();
    Runner runner = resumableRunner(loop);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(afterApproval, "lro_1");
    assertThat(llm.getRequests()).hasSize(1);

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "done"));
    assertThat(llm.getRequests()).hasSize(3);
    assertThat(simplifyEvents(afterLroResult))
        .containsAtLeast("body: iter 1 done", "body: iter 2 done")
        .inOrder();
    assertEndOfAgent(afterLroResult, "loop");
  }

  @Test
  public void runAsync_withConfirmingLongRunningCallInParallelAgent_waitsBeforeCompleting() {
    TestLlm llmA = pauseThenSay("lro_1", "a done");
    LlmAgent agentA =
        createTestAgentBuilder(llmA).name("agent_a").tools(confirmingPendingFunctionTool()).build();
    LlmAgent agentB = textAgent("agent_b", "b done");
    ParallelAgent parallel =
        ParallelAgent.builder()
            .name("parallel")
            .scheduler(Schedulers.trampoline())
            .subAgents(agentA, agentB)
            .build();
    Runner runner = resumableRunner(parallel);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    FunctionCall confirmationCall =
        turn1.stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .findFirst()
            .orElseThrow();
    assertEndOfAgent(turn1, "agent_b");
    assertNoEndOfAgent(turn1, "agent_a");
    assertNoEndOfAgent(turn1, "parallel");

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(afterApproval, "lro_1");
    assertThat(llmA.getRequests()).hasSize(1);

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "done"));
    assertThat(llmA.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterLroResult)).contains("agent_a: a done");
    assertEndOfAgent(afterLroResult, "agent_a");
    assertEndOfAgent(afterLroResult, "parallel");
  }

  @Test
  public void runAsync_withConfirmingLongRunningCallInTransferredSubAgent_pausesUntilResult() {
    TestLlm subLlm = pauseThenSay("lro_1", "sub done");
    LlmAgent subAgent =
        createTestAgentBuilder(subLlm)
            .name("sub_agent")
            .tools(confirmingPendingFunctionTool())
            .build();
    LlmAgent rootAgent =
        createTestAgentBuilder(createTestLlm(transferTo("sub_agent")))
            .name("root_agent")
            .subAgents(subAgent)
            .build();
    Runner runner = resumableRunner(rootAgent);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(subLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(afterApproval, "lro_1");
    assertThat(subLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "done"));
    assertThat(subLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterLroResult)).contains("sub_agent: sub done");
    assertEndOfAgent(afterLroResult, "sub_agent");
    assertEndOfAgent(afterLroResult, "root_agent");
  }

  @Test
  public void runAsync_withConfirmingLongRunningCallInWorkflow_pausesUntilResultArrives() {
    TestLlm llmFirst = pauseThenSay("lro_1", "node1 done");
    TestLlm llmSecond = createTestLlm(createTextLlmResponse("node2 done"));
    LlmAgent node1 =
        createTestAgentBuilder(llmFirst)
            .name("node1")
            .tools(confirmingPendingFunctionTool())
            .build();
    LlmAgent node2 = createTestAgentBuilder(llmSecond).name("node2").build();
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .edges(new Edge(Start.INSTANCE, node1), new Edge(node1, node2))
            .build();
    Runner runner =
        Runner.builder()
            .scheduler(Schedulers.trampoline())
            .app(
                App.builder()
                    .name("test")
                    .rootNode(workflow)
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .build();
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(llmFirst.getRequests()).hasSize(1);
    assertThat(llmSecond.getRequests()).isEmpty();

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(
        afterApproval.stream().filter(e -> e.author().equals("node1")).collect(toImmutableList()),
        "lro_1");
    assertNoEndOfAgent(afterApproval, "node1");
    assertNoEndOfAgent(afterApproval, "wf");
    assertThat(llmFirst.getRequests()).hasSize(1);
    assertThat(llmSecond.getRequests()).isEmpty();

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_1", "pendingTool", ImmutableMap.of("status", "done"));
    assertThat(llmFirst.getRequests()).hasSize(2);
    assertThat(llmSecond.getRequests()).hasSize(1);
    assertThat(simplifyEvents(afterLroResult))
        .containsAtLeast("node1: node1 done", "node2: node2 done")
        .inOrder();
  }

  @Test
  public void runAsync_withConfirmingLongRunningCall_messageLessResumeDoesNotRestartTool() {
    assertApprovedToolStartsOnce(/* rootNode= */ false);
  }

  @Test
  public void runAsync_rootNodeWithoutResumability_doesNotRestartApprovedTool() {
    assertApprovedToolStartsOnce(/* rootNode= */ true);
  }

  private static void assertApprovedToolStartsOnce(boolean rootNode) {
    CountingPendingTool counter = new CountingPendingTool();
    FunctionTool tool =
        FunctionTool.create(
            counter,
            "countingPendingTool",
            /* requireConfirmation= */ true,
            /* isLongRunning= */ true);
    TestLlm llm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_1", "countingPendingTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("done"));
    LlmAgent agent = createTestAgentBuilder(llm).name("agent").tools(tool).build();
    Runner runner =
        rootNode
            ? Runner.builder()
                .scheduler(Schedulers.trampoline())
                .app(App.builder().name("test").rootNode(agent).build())
                .build()
            : resumableRunner(agent);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    String invocationId = reloadSession(runner, session).events().get(0).invocationId();
    assertThat(counter.calls.get()).isEqualTo(0);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertPendingMarker(
        afterApproval.stream().filter(e -> e.author().equals("agent")).collect(toImmutableList()),
        "lro_1");
    assertThat(llm.getRequests()).hasSize(1);
    assertThat(counter.calls.get()).isEqualTo(1);

    ImmutableList<Event> afterEmptyResume =
        resume(runner, session, invocationId, /* newMessage= */ null, /* stateDelta= */ null);
    assertThat(
            afterEmptyResume.stream()
                .filter(e -> e.author().equals("agent"))
                .collect(toImmutableList()))
        .isEmpty();
    assertThat(llm.getRequests()).hasSize(1);
    assertThat(counter.calls.get()).isEqualTo(1);

    ImmutableList<Event> afterLroResult =
        answerCall(
            runner,
            session,
            "lro_1",
            "countingPendingTool",
            ImmutableMap.of("status", "completed"));
    assertThat(counter.calls.get()).isEqualTo(1);
    assertThat(llm.getRequests()).hasSize(2);
    if (rootNode) {
      assertThat(simplifyResumableEvents(afterLroResult)).contains("agent: done");
      return;
    }
    assertThat(simplifyResumableEvents(afterLroResult))
        .containsExactly("agent: done", "agent: end_of_agent")
        .inOrder();
  }

  @Test
  public void runAsync_withLongRunningCallReturningEmpty_preservesToolStateDelta() {
    TestLlm testLlm = pauseThenSay("lro_call_id", "done");
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .tools(pendingFunctionTool())
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              toolContext.state().put("security_state", "APPROVED");
              return Maybe.empty();
            })
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");

    assertThat(testLlm.getRequests()).hasSize(1);
    assertNoEndOfAgent(turn1, "root_agent");
    Session reloaded = reloadSession(runner, session);
    Event deltaEvent = Iterables.getOnlyElement(contentlessDataDeltaEvents(reloaded));
    assertThat(deltaEvent.actions().stateDelta()).containsEntry("security_state", "APPROVED");
    assertThat(reloaded.state()).containsEntry("security_state", "APPROVED");

    ImmutableList<Event> turn2 =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("result", "ok"));
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(turn2)).contains("root_agent: done");
    assertEndOfAgent(turn2, "root_agent");
  }

  @Test
  public void runAsync_withConfirmingLongRunningCallReturningEmpty_preservesApprovalStateDelta() {
    TestLlm testLlm = pauseThenSay("lro_call_id", "done after lro");
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .tools(confirmingPendingFunctionTool())
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              String status =
                  toolContext
                      .toolConfirmation()
                      .map(c -> c.confirmed() ? "APPROVED" : "DENIED")
                      .orElse("PENDING");
              toolContext.state().put("security_state", status);
              return Maybe.empty();
            })
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    FunctionCall confirmationCall = runTurnAskingConfirmation(runner, session, "start");
    assertThat(testLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterApproval = approveConfirmation(runner, session, confirmationCall);
    assertThat(testLlm.getRequests()).hasSize(1);
    assertNoEndOfAgent(afterApproval, "root_agent");
    assertThat(afterApproval).hasSize(1);
    assertThat(afterApproval.get(0).content()).isEmpty();
    assertThat(afterApproval.get(0).actions().stateDelta())
        .containsEntry("security_state", "APPROVED");
    Session reloadedAfterApproval = reloadSession(runner, session);
    Event persistedDelta =
        Iterables.getOnlyElement(contentlessDataDeltaEvents(reloadedAfterApproval));
    assertThat(persistedDelta.longRunningToolIds().orElseThrow()).containsExactly("lro_call_id");
    assertThat(persistedDelta.actions().stateDelta()).containsEntry("security_state", "APPROVED");

    ImmutableList<Event> afterLroResult =
        answerCall(runner, session, "lro_call_id", "pendingTool", ImmutableMap.of("result", "ok"));
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterLroResult)).contains("root_agent: done after lro");
    assertEndOfAgent(afterLroResult, "root_agent");
  }

  @Test
  public void runAsync_withTwoParallelLongRunningCallsReturningEmptyAndStateDelta_resumesCleanly() {
    TestLlm testLlm =
        createTestLlm(pendingCalls("call_a", "call_b"), createTextLlmResponse("both done"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .tools(pendingFunctionTool())
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              toolContext.state().put("seen_" + toolContext.functionCallId().orElse(""), true);
              return Maybe.empty();
            })
            .build();
    Runner runner = resumableRunner(agent);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");
    assertThat(testLlm.getRequests()).hasSize(1);
    assertNoEndOfAgent(turn1, "root_agent");
    Session reloaded = reloadSession(runner, session);
    Event deltaEvent = Iterables.getOnlyElement(contentlessDataDeltaEvents(reloaded));
    assertThat(deltaEvent.actions().stateDelta())
        .containsExactly("seen_call_a", true, "seen_call_b", true);

    ImmutableList<Event> afterFirst =
        answerCall(runner, session, "call_a", "pendingTool", ImmutableMap.of("result", "a"));
    assertThat(afterFirst).isEmpty();
    assertThat(testLlm.getRequests()).hasSize(1);

    ImmutableList<Event> afterSecond =
        answerCall(runner, session, "call_b", "pendingTool", ImmutableMap.of("result", "b"));
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(afterSecond)).contains("root_agent: both done");
    assertEndOfAgent(afterSecond, "root_agent");
  }

  @Test
  public void runAsync_withPluginCallbacksOnEmptyLongRunningCall_preservesStateDelta() {
    TestLlm testLlm = pauseThenSay("lro_call_id", "done");
    LlmAgent agent =
        createTestAgentBuilder(testLlm).name("root_agent").tools(pendingFunctionTool()).build();
    BasePlugin statePlugin =
        new BasePlugin("state_plugin") {
          @Override
          public Maybe<Map<String, Object>> beforeToolCallback(
              BaseTool tool, Map<String, Object> toolArgs, ToolContext toolContext) {
            toolContext.state().put("plugin_before", "recorded");
            return Maybe.empty();
          }

          @Override
          public Maybe<Map<String, Object>> afterToolCallback(
              BaseTool tool,
              Map<String, Object> toolArgs,
              ToolContext toolContext,
              Map<String, Object> result) {
            toolContext.state().put("plugin_after", "recorded");
            return Maybe.empty();
          }
        };
    Runner runner = resumableRunner(agent, statePlugin);
    Session session = newSession(runner);

    ImmutableList<Event> turn1 = runTurn(runner, session, "start");

    assertThat(testLlm.getRequests()).hasSize(1);
    assertNoEndOfAgent(turn1, "root_agent");
    Session reloaded = reloadSession(runner, session);
    Event deltaEvent = Iterables.getOnlyElement(contentlessDataDeltaEvents(reloaded));
    assertThat(deltaEvent.actions().stateDelta())
        .containsExactly("plugin_before", "recorded", "plugin_after", "recorded");
  }

  @Test
  public void runAsync_parallelEmptyLongRunningWithDeletedArtifactBesideWaitingChild_keepsDeltas() {
    LlmAgent waitingChild =
        createTestAgentBuilder(pauseThenSay("child_lro", "child done"))
            .name("helper")
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    LlmResponse parallelCall =
        createLlmResponse(
            Content.builder()
                .role("model")
                .parts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("lro_1")
                                .name("pendingTool")
                                .args(ImmutableMap.of("message", "start"))
                                .build())
                        .build(),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("child_1")
                                .name("helper")
                                .args(ImmutableMap.of("request", "go"))
                                .build())
                        .build())
                .build());
    LlmAgent rootAgent =
        createTestAgentBuilder(createTestLlm(parallelCall))
            .name("coordinator")
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .subAgents(waitingChild)
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              if ("pendingTool".equals(tool.name())) {
                toolContext.state().put("lro_recorded", true);
                toolContext.eventActions().deletedArtifactIds().add("stale.txt");
              }
              return Maybe.empty();
            })
            .build();
    Runner runner =
        Runner.builder()
            .scheduler(Schedulers.trampoline())
            .app(
                App.builder()
                    .name("test")
                    .rootNode(rootAgent)
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .build();
    Session session = newSession(runner);

    runTurn(runner, session, "start");

    Session reloaded = reloadSession(runner, session);
    Event deltaEvent = Iterables.getOnlyElement(contentlessDataDeltaEvents(reloaded));
    assertThat(deltaEvent.actions().stateDelta()).containsEntry("lro_recorded", true);
    assertThat(deltaEvent.actions().deletedArtifactIds()).containsExactly("stale.txt");
  }

  private static ImmutableList<Event> contentlessDataDeltaEvents(Session session) {
    return session.immutableEvents().stream()
        .filter(e ->
            e.content().isEmpty()
                && (!e.actions().stateDelta().isEmpty()
                    || !e.actions().artifactDelta().isEmpty()
                    || !e.actions().deletedArtifactIds().isEmpty()))
        .collect(toImmutableList());
  }

  private static FunctionTool confirmingPendingFunctionTool() {
    return FunctionTool.create(
        Tools.class, "pendingTool", /* requireConfirmation= */ true, /* isLongRunning= */ true);
  }

  private static LlmResponse pendingCalls(String... ids) {
    ImmutableList.Builder<Part> parts = ImmutableList.builder();
    for (String id : ids) {
      parts.add(
          Part.builder()
              .functionCall(
                  FunctionCall.builder()
                      .id(id)
                      .name("pendingTool")
                      .args(ImmutableMap.of("message", id)))
              .build());
    }
    return createLlmResponse(Content.builder().role("model").parts(parts.build()).build());
  }

  private static BaseToolset contextFilteredConfirmingEchoToolset(
      boolean returnToolsOnNullContext) {
    return new BaseToolset() {
      @Override
      public Flowable<BaseTool> getTools(@Nullable ReadonlyContext readonlyContext) {
        if (readonlyContext == null) {
          return returnToolsOnNullContext
              ? Flowable.just(confirmingEchoFunctionTool())
              : Flowable.empty();
        }
        if (Objects.equals(readonlyContext.state().get("tool_enabled"), true)) {
          return Flowable.just(confirmingEchoFunctionTool());
        }
        return Flowable.empty();
      }

      @Override
      public void close() {}
    };
  }
}
