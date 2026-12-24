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

import static com.google.common.truth.Truth.assertThat;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.tools.BaseTool;
import com.google.adk.workflow.Edge;
import com.google.adk.workflow.Start;
import com.google.adk.workflow.Workflow;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests for {@link StepResume}. Most histories end with the user answering another agent's
 * long-running call, so the step checks whether this agent's earlier calls still need replaying.
 */
@RunWith(JUnit4.class)
public final class StepResumeTest {

  private static final String AGENT = "agent";
  private static final String OTHER_AGENT = "other_agent";
  private static final String USER = "user";
  private static final String INVOCATION = "invocation";

  @Test
  public void decide_partlyAnsweredParallelCalls_replaysOnlyTheUnansweredCall() {
    StepResume.Decision decision =
        decide(
            event(AGENT, callPart("x", "c1"), callPart("y", "c2")),
            event(AGENT, responsePart("x", "c1")));

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().functionCalls()).containsExactly(call("y", "c2"));
  }

  @Test
  public void decide_partlyAnsweredCallsWithText_keepsTheTextInTheReplay() {
    Part text = Part.fromText("Checking both.");
    StepResume.Decision decision =
        decide(
            event(AGENT, text, callPart("x", "c1"), callPart("y", "c2")),
            event(AGENT, responsePart("x", "c1")));

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().content().get().parts().get())
        .containsExactly(text, callPart("y", "c2"))
        .inOrder();
  }

  @Test
  public void decide_noCallAnswered_replaysTheCallEventUnchanged() {
    Event callEvent = event(AGENT, callPart("x", "c1"), callPart("y", "c2"));

    StepResume.Decision decision = decide(callEvent);

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent()).isEqualTo(callEvent);
  }

  @Test
  public void decide_idlessCallAnsweredByName_doesNotReplay() {
    StepResume.Decision decision =
        decide(event(AGENT, callPart("x", null)), event(AGENT, responsePart("x", null)));

    assertThat(decision.action).isEqualTo(StepResume.Action.CONTINUE);
  }

  @Test
  public void decide_idMatch_leavesTheNameOnlyResponseForAnotherCall() {
    StepResume.Decision decision =
        decide(
            event(AGENT, callPart("x", "c1"), callPart("x", "c2")),
            event(AGENT, responsePart("x", "c1"), responsePart("x", null)));

    assertThat(decision.action).isEqualTo(StepResume.Action.CONTINUE);
  }

  @Test
  public void decide_idMatchWithAnotherName_replaysTheCall() {
    StepResume.Decision decision =
        decide(event(AGENT, callPart("x", "c1")), event(AGENT, responsePart("y", "c1")));

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().functionCalls()).containsExactly(call("x", "c1"));
  }

  @Test
  public void decide_nameOnlyResponseBeforeTheCall_doesNotAnswerIt() {
    StepResume.Decision decision =
        decide(
            event(AGENT, callPart("x", null)),
            event(AGENT, responsePart("x", null)),
            event(AGENT, callPart("x", null), callPart("y", "c2")),
            event(AGENT, responsePart("y", "c2")));

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().functionCalls()).containsExactly(call("x", null));
  }

  @Test
  public void decide_agentWithoutAgentTools_continuesAfterAnAnswerOnItsCallsBranch() {
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .subAgents(LlmAgent.builder().name("worker").build())
            .build();

    StepResume.Decision decision =
        StepResume.decide(answeredOnCallBranch(coordinator), ImmutableMap.of());

    assertThat(decision.action).isEqualTo(StepResume.Action.CONTINUE);
  }

  @Test
  public void decide_agentWithASingleTurnTool_replaysTheCallThatOpenedTheAnswersBranch() {
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .subAgents(LlmAgent.builder().name("worker").mode(AgentMode.SINGLE_TURN).build())
            .build();

    StepResume.Decision decision =
        StepResume.decide(answeredOnCallBranch(coordinator), ImmutableMap.of());

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().functionCalls()).containsExactly(call("worker", "c1"));
  }

  @Test
  public void decide_agentWithASingleTurnTool_replaysOnlyTheCallsNothingAnswered() {
    StepResume.Decision decision =
        StepResume.decide(
            contextWith(
                coordinatorWithSingleTurnWorker(),
                /* branch= */ null,
                event("coordinator", callPart("worker", "c1"), callPart("lookup", "l1")),
                event(USER, responsePart("lookup", "l1")),
                event(USER, responsePart("approve", "w1")).toBuilder().branch("worker@c1").build()),
            ImmutableMap.of());

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().functionCalls()).containsExactly(call("worker", "c1"));
  }

  @Test
  public void decide_agentWithASingleTurnTool_doesNotReplayAPendingLongRunningCall() {
    StepResume.Decision decision =
        StepResume.decide(
            contextWith(
                coordinatorWithSingleTurnWorker(),
                /* branch= */ null,
                event("coordinator", callPart("worker", "c1"), callPart("lookup", "l1")).toBuilder()
                    .longRunningToolIds(ImmutableSet.of("l1"))
                    .build(),
                event(USER, responsePart("approve", "w1")).toBuilder().branch("worker@c1").build()),
            ImmutableMap.of());

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().functionCalls()).containsExactly(call("worker", "c1"));
  }

  @Test
  public void decide_answerBelowACallOfTheSameIdAboveTheAgentsBranch_replaysTheAgentsOwnCall() {
    // The coordinator runs on the branch its parent's call c1 opened, and also made a call c1.
    StepResume.Decision decision =
        StepResume.decide(
            contextWith(
                coordinatorWithSingleTurnWorker(),
                /* branch= */ "coordinator@c1",
                event("coordinator", callPart("worker", "c2")).toBuilder()
                    .branch("coordinator@c1")
                    .build(),
                event("coordinator", callPart("worker", "c1")).toBuilder()
                    .branch("coordinator@c1")
                    .build(),
                event("worker", callPart("approve", "w1")).toBuilder()
                    .branch("coordinator@c1.worker@c2")
                    .build(),
                event(USER, responsePart("approve", "w1")).toBuilder()
                    .branch("coordinator@c1.worker@c2")
                    .build()),
            ImmutableMap.of());

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent().functionCalls()).containsExactly(call("worker", "c2"));
  }

  @Test
  public void decide_answerOnTheBranchOfACallAlreadyAnswered_continues() {
    StepResume.Decision decision =
        StepResume.decide(
            contextWith(
                coordinatorWithSingleTurnWorker(),
                /* branch= */ null,
                event("coordinator", callPart("worker", "c1")),
                event(USER, responsePart("worker", "c1")),
                event(USER, responsePart("approve", "w1")).toBuilder().branch("worker@c1").build()),
            ImmutableMap.of());

    assertThat(decision.action).isEqualTo(StepResume.Action.CONTINUE);
  }

  @Test
  public void decide_outsideAWorkflow_pausesOnAnUnansweredCallFollowedByText() {
    StepResume.Decision decision =
        decideOver(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                event(AGENT, callPart("x", "c1")),
                event(AGENT, Part.fromText("Still working."))));

    assertThat(decision.action).isEqualTo(StepResume.Action.PAUSE);
  }

  @Test
  public void decide_inAWorkflowNode_pausesOnAnOpenApprovalAfterAnotherAgentsSafetyError() {
    Event approval =
        event(AGENT, callPart("approve", "p1")).toBuilder()
            .branch("both." + AGENT)
            .longRunningToolIds(ImmutableSet.of("p1"))
            .build();
    // Use the agent's own branch so the step sees it and the approval is no longer last.
    Event safetyError =
        Event.builder()
            .id(Event.generateEventId())
            .invocationId(INVOCATION)
            .author(OTHER_AGENT)
            .branch("both." + AGENT)
            .errorCode(new FinishReason(FinishReason.Known.SAFETY))
            .build();
    InvocationContext context =
        inWorkflowNode(
            ImmutableList.of(event(USER, Part.fromText("go")), approval, safetyError),
            "both." + AGENT);

    StepResume.Decision decision = StepResume.decide(context, ImmutableMap.of());

    assertThat(decision.action).isEqualTo(StepResume.Action.PAUSE);
  }

  @Test
  public void decide_inAWorkflowNode_replaysTheTrailingCallAfterAnUnansweredOne() {
    Event trailingCall = event(AGENT, callPart("y", "c2")).toBuilder().branch("node").build();
    InvocationContext context =
        inWorkflowNode(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                event(AGENT, callPart("x", "c1")).toBuilder().branch("node").build(),
                event(AGENT, Part.fromText("Retrying.")).toBuilder().branch("node").build(),
                trailingCall),
            "node");

    StepResume.Decision decision =
        StepResume.decide(
            context,
            ImmutableMap.of("x", new BaseTool("x", "x") {}, "y", new BaseTool("y", "y") {}));

    assertThat(decision.action).isEqualTo(StepResume.Action.REPLAY_CALLS);
    assertThat(decision.replayEvent()).isEqualTo(trailingCall);
  }

  @Test
  public void decide_inAWorkflowNode_pausesOnItsOwnOpenApprovalAfterAnUnansweredCall() {
    InvocationContext context =
        inWorkflowNode(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                event(AGENT, callPart("x", "c1")).toBuilder().branch("node").build(),
                event(AGENT, callPart("approve", "p1")).toBuilder()
                    .branch("node")
                    .longRunningToolIds(ImmutableSet.of("p1"))
                    .build()),
            "node");

    StepResume.Decision decision =
        StepResume.decide(
            context,
            ImmutableMap.of(
                "x", new BaseTool("x", "x") {}, "approve", new BaseTool("approve", "approve") {}));

    assertThat(decision.action).isEqualTo(StepResume.Action.PAUSE);
  }

  @Test
  public void decide_reusedLongRunningCallIdInLaterStep_pausesUntilNewCallAnswered() {
    Event firstPause =
        event(AGENT, callPart("x", "c1")).toBuilder()
            .longRunningToolIds(ImmutableSet.of("c1"))
            .build();
    Event secondPause =
        event(AGENT, callPart("x", "c1"), callPart("y", "c2")).toBuilder()
            .longRunningToolIds(ImmutableSet.of("c1", "c2"))
            .build();

    StepResume.Decision decision =
        decideOver(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                firstPause,
                event(USER, responsePart("x", "c1")),
                secondPause,
                event(USER, responsePart("y", "c2"))));

    assertThat(decision.action).isEqualTo(StepResume.Action.PAUSE);
  }

  @Test
  public void decide_confirmingLongRunningCallAfterApprovalWithoutResult_pauses() {
    StepResume.Decision decision =
        decideOver(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                longRunningCallEvent("x", "c1"),
                confirmationCallEvent("conf_1"),
                withConfirmationRequest(event(AGENT, responsePart("x", "c1")), "c1"),
                event(
                    USER,
                    responsePart(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME, "conf_1"))));

    assertThat(decision.action).isEqualTo(StepResume.Action.PAUSE);
  }

  @Test
  public void decide_confirmingLongRunningCallAfterApprovalAndResult_continues() {
    StepResume.Decision decision =
        decideOver(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                longRunningCallEvent("x", "c1"),
                confirmationCallEvent("conf_1"),
                withConfirmationRequest(event(AGENT, responsePart("x", "c1")), "c1"),
                event(
                    USER,
                    responsePart(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME, "conf_1")),
                event(USER, responsePart("x", "c1"))));

    assertThat(decision.action).isEqualTo(StepResume.Action.CONTINUE);
  }

  @Test
  public void
      decide_mergedConfirmationPlaceholderAndRealSibling_continuesOnceConfirmedCallAnswered() {
    Event mixedCalls =
        event(AGENT, callPart("x", "c1"), callPart("y", "c2")).toBuilder()
            .longRunningToolIds(ImmutableSet.of("c1"))
            .build();
    Event mergedResponses =
        withConfirmationRequest(
            event(AGENT, responsePart("x", "c1"), responsePart("y", "c2")), "c1");

    StepResume.Decision beforeLroResult =
        decideOver(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                mixedCalls,
                confirmationCallEvent("conf_1"),
                mergedResponses,
                event(
                    USER,
                    responsePart(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME, "conf_1"))));
    StepResume.Decision afterLroResult =
        decideOver(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                mixedCalls,
                confirmationCallEvent("conf_1"),
                mergedResponses,
                event(
                    USER,
                    responsePart(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME, "conf_1")),
                event(USER, responsePart("x", "c1"))));

    assertThat(beforeLroResult.action).isEqualTo(StepResume.Action.PAUSE);
    assertThat(afterLroResult.action).isEqualTo(StepResume.Action.CONTINUE);
  }

  @Test
  public void decide_trailingConfirmationWithPlaceholderAndUnexecutedSibling_pauses() {
    Event mixedCalls =
        event(AGENT, callPart("x", "c1"), callPart("y", "c2")).toBuilder()
            .longRunningToolIds(ImmutableSet.of("c1"))
            .build();

    StepResume.Decision decision =
        decideOver(
            ImmutableList.of(
                event(USER, Part.fromText("go")),
                mixedCalls,
                withConfirmationRequest(
                    event(AGENT, responsePart("x", "c1"), responsePart("other", "o1")), "c1"),
                confirmationCallEvent("conf_1")));

    assertThat(decision.action).isEqualTo(StepResume.Action.PAUSE);
  }

  private static Event longRunningCallEvent(String toolName, String callId) {
    return event(AGENT, callPart(toolName, callId)).toBuilder()
        .longRunningToolIds(ImmutableSet.of(callId))
        .build();
  }

  private static Event confirmationCallEvent(String confirmationId) {
    return event(AGENT, callPart(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME, confirmationId))
        .toBuilder()
        .longRunningToolIds(ImmutableSet.of(confirmationId))
        .build();
  }

  private static Event withConfirmationRequest(Event responseEvent, String callId) {
    return responseEvent.toBuilder()
        .actions(
            EventActions.builder()
                .requestedToolConfirmations(
                    ImmutableMap.of(callId, ToolConfirmation.builder().hint("allow?").build()))
                .build())
        .build();
  }

  private static LlmAgent coordinatorWithSingleTurnWorker() {
    return LlmAgent.builder()
        .name("coordinator")
        .subAgents(LlmAgent.builder().name("worker").mode(AgentMode.SINGLE_TURN).build())
        .build();
  }

  /**
   * Returns a context, not resumable, whose session has the coordinator's call {@code c1} and then
   * the user's answer to another call on branch {@code worker@c1}.
   */
  private static InvocationContext answeredOnCallBranch(LlmAgent coordinator) {
    return contextWith(
        coordinator,
        /* branch= */ null,
        event("coordinator", callPart("worker", "c1")),
        event(USER, responsePart("approve", "w1")).toBuilder().branch("worker@c1").build());
  }

  /** Returns a context, not resumable, for {@code agent} on {@code branch} over {@code events}. */
  private static InvocationContext contextWith(
      LlmAgent agent, @Nullable String branch, Event... events) {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session = sessionService.createSession("app", USER).blockingGet();
    session.addEvents(ImmutableList.copyOf(events));
    return InvocationContext.builder()
        .invocationId(INVOCATION)
        .agent(agent)
        .branch(branch)
        .session(session)
        .sessionService(sessionService)
        .build();
  }

  /**
   * Decides the next step for {@code history} followed by the user's answer to another agent's
   * long-running call.
   */
  private static StepResume.Decision decide(Event... history) {
    Event otherAgentsCall =
        event(OTHER_AGENT, callPart("z", "lro1")).toBuilder()
            .longRunningToolIds(ImmutableSet.of("lro1"))
            .build();
    ImmutableList<Event> events =
        ImmutableList.<Event>builder()
            .add(event(USER, Part.fromText("go")))
            .add(history)
            .add(otherAgentsCall)
            .add(event(USER, responsePart("z", "lro1")))
            .build();
    return decideOver(events);
  }

  /** Decides the next step for a resumable agent over {@code events}, outside any workflow. */
  private static StepResume.Decision decideOver(ImmutableList<Event> events) {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session = sessionService.createSession("app", USER).blockingGet();
    session.addEvents(events);
    InvocationContext context =
        InvocationContext.builder()
            .invocationId(INVOCATION)
            .agent(LlmAgent.builder().name(AGENT).build())
            .session(session)
            .sessionService(sessionService)
            .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
            .build();
    ImmutableMap<String, BaseTool> tools =
        ImmutableMap.of("x", new BaseTool("x", "x") {}, "y", new BaseTool("y", "y") {});
    return StepResume.decide(context, tools);
  }

  /**
   * Returns a resumable context over {@code events} for {@code AGENT} running as a workflow node on
   * {@code branch}.
   */
  private static InvocationContext inWorkflowNode(ImmutableList<Event> events, String branch) {
    AtomicReference<InvocationContext> nodeContext = new AtomicReference<>();
    LlmAgent agent =
        LlmAgent.builder()
            .name(AGENT)
            .beforeAgentCallbackSync(callback -> {
              nodeContext.set(callback.invocationContext());
              return Optional.of(Content.fromParts(Part.fromText("done")));
            })
            .build();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("app")
                    .rootNode(
                        Workflow.builder()
                            .name("wf")
                            .edges(new Edge(Start.INSTANCE, agent))
                            .build())
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .build();
    String sessionId = runner.sessionService().createSession("app", USER).blockingGet().id();
    runner.runAsync(USER, sessionId, Content.fromParts(Part.fromText("go"))).blockingSubscribe();
    Session session = new InMemorySessionService().createSession("app", USER).blockingGet();
    session.addEvents(events);
    return nodeContext.get().toBuilder()
        .invocationId(INVOCATION)
        .session(session)
        .branch(branch)
        .build();
  }

  private static Event event(String author, Part... parts) {
    return Event.builder()
        .id(Event.generateEventId())
        .invocationId(INVOCATION)
        .author(author)
        .content(
            Content.builder()
                .role(author.equals(USER) ? USER : "model")
                .parts(ImmutableList.copyOf(parts))
                .build())
        .build();
  }

  private static FunctionCall call(String name, @Nullable String id) {
    FunctionCall.Builder call = FunctionCall.builder().name(name);
    if (id != null) {
      call.id(id);
    }
    return call.build();
  }

  private static Part callPart(String name, @Nullable String id) {
    return Part.builder().functionCall(call(name, id)).build();
  }

  private static Part responsePart(String name, @Nullable String id) {
    FunctionResponse.Builder response =
        FunctionResponse.builder().name(name).response(ImmutableMap.of("ok", true));
    if (id != null) {
      response.id(id);
    }
    return Part.builder().functionResponse(response.build()).build();
  }
}
