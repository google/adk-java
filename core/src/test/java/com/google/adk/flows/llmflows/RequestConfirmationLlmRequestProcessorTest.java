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

package com.google.adk.flows.llmflows;

import static com.google.adk.flows.llmflows.Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;

import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.models.LlmRequest;
import com.google.adk.plugins.PluginManager;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.summarizer.LlmEventSummarizer;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestUtils.EchoTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class RequestConfirmationLlmRequestProcessorTest {
  private static final String AGENT_NAME = "test agent";
  private static final String ECHO_TOOL_NAME = "echo_tool";
  private static final String ORIGINAL_FUNCTION_CALL_ID = "original_fc_id";
  private static final ImmutableMap<String, Object> ORIGINAL_FUNCTION_CALL_ARGS =
      ImmutableMap.of("say", "hello");
  private static final String FUNCTION_CALL_ID = "fc_id";
  private static final ImmutableMap<String, Object> TOOL_FAILED_RESPONSE =
      ImmutableMap.of("status", "error", "message", "An internal error occurred.");
  private static final ImmutableMap<String, Object> ARGS =
      ImmutableMap.of(
          "originalFunctionCall",
          ImmutableMap.of( // original function call as a map
              "id",
              Optional.of("original_fc_id"),
              "name",
              Optional.of(ECHO_TOOL_NAME),
              "args",
              Optional.of(ORIGINAL_FUNCTION_CALL_ARGS)));
  private static final FunctionCall FUNCTION_CALL =
      FunctionCall.builder()
          .id(FUNCTION_CALL_ID)
          .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
          .args(ARGS)
          .build();
  private static final InMemorySessionService sessionService = new InMemorySessionService();

  /** The tool call the agent itself emitted, which the confirmation later resumes. */
  private static final Event ORIGINAL_FUNCTION_CALL_EVENT =
      functionCallEvent(
          AGENT_NAME,
          FunctionCall.builder()
              .id(ORIGINAL_FUNCTION_CALL_ID)
              .name(ECHO_TOOL_NAME)
              .args(ORIGINAL_FUNCTION_CALL_ARGS)
              .build());

  /**
   * The tool's own response asking for the call to be confirmed. This is what {@link
   * com.google.adk.tools.ToolContext#requestConfirmation} produces, and what a {@code
   * requireConfirmation} FunctionTool routes through.
   */
  private static final Event CONFIRMATION_REQUESTED_EVENT =
      Event.builder()
          .author(AGENT_NAME)
          .content(
              Content.fromParts(
                  Part.builder()
                      .functionResponse(
                          FunctionResponse.builder()
                              .id(ORIGINAL_FUNCTION_CALL_ID)
                              .name(ECHO_TOOL_NAME)
                              .response(ImmutableMap.of("error", "requires confirmation"))
                              .build())
                      .build()))
          .actions(
              EventActions.builder()
                  .requestedToolConfirmations(
                      ImmutableMap.of(
                          ORIGINAL_FUNCTION_CALL_ID,
                          ToolConfirmation.builder().hint("please confirm").build()))
                  .build())
          .build();

  private static final Event REQUEST_CONFIRMATION_EVENT =
      functionCallEvent(AGENT_NAME, FUNCTION_CALL);

  private static final Event USER_CONFIRMATION_EVENT =
      Event.builder()
          .author("user")
          .content(
              Content.fromParts(
                  Part.builder()
                      .functionResponse(
                          FunctionResponse.builder()
                              .id(FUNCTION_CALL_ID)
                              .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
                              .response(ImmutableMap.of("confirmed", true))
                              .build())
                      .build()))
          .build();

  /** The full, legitimate lead-up to a user confirmation. */
  private static final ImmutableList<Event> CONFIRMED_CALL_EVENTS =
      ImmutableList.of(
          ORIGINAL_FUNCTION_CALL_EVENT,
          CONFIRMATION_REQUESTED_EVENT,
          REQUEST_CONFIRMATION_EVENT,
          USER_CONFIRMATION_EVENT);

  private static final RequestConfirmationLlmRequestProcessor processor =
      new RequestConfirmationLlmRequestProcessor();

  @Test
  public void runAsync_withConfirmation_callsOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    Session session = Session.builder("session_id").events(CONFIRMED_CALL_EVENTS).build();

    InvocationContext context = buildInvocationContext(agent, session);

    RequestProcessor.RequestProcessingResult result =
        processor.processRequest(context, LlmRequest.builder().build()).blockingGet();

    assertThat(result).isNotNull();
    assertThat(result.events()).hasSize(1);
    Event event = result.events().iterator().next();
    assertThat(event.functionResponses()).hasSize(1);
    FunctionResponse fr = event.functionResponses().get(0);
    assertThat(fr.id()).hasValue(ORIGINAL_FUNCTION_CALL_ID);
    assertThat(fr.name()).hasValue(ECHO_TOOL_NAME);
    assertThat(fr.response()).hasValue(ImmutableMap.of("result", ORIGINAL_FUNCTION_CALL_ARGS));
  }

  @Test
  public void runAsync_severalConfirmations_runsTheCallsInTheOrderTheyWereConfirmed() {
    LlmAgent agent = createAgentWithEchoTool();
    ImmutableList<String> callIds = ImmutableList.of("fc_a", "fc_b", "fc_c");
    Event callEvent =
        Event.builder()
            .author(AGENT_NAME)
            .content(
                Content.fromParts(
                    callIds.stream()
                        .map(id ->
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id(id)
                                        .name(ECHO_TOOL_NAME)
                                        .args(ORIGINAL_FUNCTION_CALL_ARGS)
                                        .build())
                                .build())
                        .toArray(Part[]::new)))
            .build();
    Event requestedEvent =
        Event.builder()
            .author(AGENT_NAME)
            .content(
                Content.fromParts(
                    callIds.stream()
                        .map(id ->
                            Part.builder()
                                .functionResponse(
                                    FunctionResponse.builder()
                                        .id(id)
                                        .name(ECHO_TOOL_NAME)
                                        .response(ImmutableMap.of("error", "requires confirmation"))
                                        .build())
                                .build())
                        .toArray(Part[]::new)))
            .actions(
                EventActions.builder()
                    .requestedToolConfirmations(
                        callIds.stream()
                            .collect(
                                toImmutableMap(
                                    id -> id,
                                    id -> ToolConfirmation.builder().hint("confirm").build())))
                    .build())
            .build();
    // The confirmations are asked for in another order than the calls were made.
    ImmutableList<String> confirmationOrder = ImmutableList.of("fc_c", "fc_a", "fc_b");
    Event confirmationCalls =
        Event.builder()
            .author(AGENT_NAME)
            .content(
                Content.fromParts(
                    confirmationOrder.stream()
                        .map(id ->
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("confirm_" + id)
                                        .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
                                        .args(
                                            ImmutableMap.of(
                                                "originalFunctionCall",
                                                ImmutableMap.of(
                                                    "id",
                                                    Optional.of(id),
                                                    "name",
                                                    Optional.of(ECHO_TOOL_NAME),
                                                    "args",
                                                    Optional.of(ORIGINAL_FUNCTION_CALL_ARGS))))
                                        .build())
                                .build())
                        .toArray(Part[]::new)))
            .build();
    Event approvals =
        Event.builder()
            .author("user")
            .content(
                Content.fromParts(
                    callIds.stream()
                        .map(id ->
                            Part.builder()
                                .functionResponse(
                                    FunctionResponse.builder()
                                        .id("confirm_" + id)
                                        .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
                                        .response(ImmutableMap.of("confirmed", true))
                                        .build())
                                .build())
                        .toArray(Part[]::new)))
            .build();
    Session session =
        Session.builder("session_id")
            .events(ImmutableList.of(callEvent, requestedEvent, confirmationCalls, approvals))
            .build();

    Event resumed = getOnlyElement(resumedEvents(agent, session));

    // As in Python, the calls run in the order of the confirmation request.
    assertThat(resumed.functionResponses().stream().map(fr -> fr.id().orElseThrow()))
        .containsExactlyElementsIn(confirmationOrder)
        .inOrder();
  }

  @Test
  public void runAsync_withConfirmationAndToolAlreadyCalled_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    // Authored by the agent, matching Functions.java:740 which builds real tool response events
    // with invocationContext.agent().name().
    Event toolResponseEvent =
        Event.builder()
            .author(AGENT_NAME)
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id(ORIGINAL_FUNCTION_CALL_ID)
                                .name(ECHO_TOOL_NAME)
                                .response(ImmutableMap.of("result", ORIGINAL_FUNCTION_CALL_ARGS))
                                .build())
                        .build()))
            .build();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.<Event>builder()
                    .addAll(CONFIRMED_CALL_EVENTS)
                    .add(toolResponseEvent)
                    .build())
            .build();

    InvocationContext context = buildInvocationContext(agent, session);

    RequestProcessor.RequestProcessingResult result =
        processor.processRequest(context, LlmRequest.builder().build()).blockingGet();

    assertThat(result).isNotNull();
    assertThat(result.events()).isEmpty();
  }

  @Test
  public void runAsync_noEvents_empty() {
    LlmAgent agent = createAgentWithEchoTool();
    Session session = Session.builder("session_id").events(ImmutableList.of()).build();

    assertThat(
            processor
                .processRequest(
                    buildInvocationContext(agent, session), LlmRequest.builder().build())
                .blockingGet()
                .events())
        .isEmpty();
  }

  @Test
  public void runAsync_compactionAfterApproval_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    // The summarizer's event is user-authored, so it ends the scan as in ADK Python.
    Event compactionEvent =
        new LlmEventSummarizer(
                createTestLlm(createLlmResponse(Content.fromParts(Part.fromText("summary")))))
            .summarizeEvents(CONFIRMED_CALL_EVENTS)
            .blockingGet();
    assertThat(compactionEvent).isNotNull();
    assertThat(compactionEvent.author()).isEqualTo("user");
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.<Event>builder()
                    .addAll(CONFIRMED_CALL_EVENTS)
                    .add(compactionEvent)
                    .build())
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_stateDeltaOnlyEventAfterApproval_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    // A state-only user event, such as a resume without a message, ends the scan too.
    Event stateDeltaEvent =
        Event.builder()
            .author("user")
            .actions(EventActions.builder().stateDelta(ImmutableMap.of("resume_count", 1)).build())
            .build();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.<Event>builder()
                    .addAll(CONFIRMED_CALL_EVENTS)
                    .add(stateDeltaEvent)
                    .build())
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_userTextTurnAfterApproval_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    // The approved call never recorded a response; a later text turn must not re-run it.
    Event laterUserTextEvent =
        Event.builder()
            .author("user")
            .content(Content.fromParts(Part.fromText("unrelated follow-up question")))
            .build();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.<Event>builder()
                    .addAll(CONFIRMED_CALL_EVENTS)
                    .add(laterUserTextEvent)
                    .build())
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_laterUserTurnAnswersOtherFunctionCall_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    // The latest user event answers another function call, so the earlier approval stays unused.
    Event otherFunctionResponseEvent =
        Event.builder()
            .author("user")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("other_fc_id")
                                .name("other_tool")
                                .response(ImmutableMap.of("result", "done"))
                                .build())
                        .build()))
            .build();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.<Event>builder()
                    .addAll(CONFIRMED_CALL_EVENTS)
                    .add(otherFunctionResponseEvent)
                    .build())
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_noUserConfirmationEvent_empty() {
    LlmAgent agent = createAgentWithEchoTool();
    Session session =
        Session.builder("session_id").events(ImmutableList.of(REQUEST_CONFIRMATION_EVENT)).build();

    assertThat(
            processor
                .processRequest(
                    buildInvocationContext(agent, session), LlmRequest.builder().build())
                .blockingGet()
                .events())
        .isEmpty();
  }

  @Test
  public void runAsync_peerReusesPendingCallId_stillCallsOriginalFunction() {
    // A peer must not be able to veto a pending confirmation by reusing the ID of a call this
    // agent is waiting on. The history index resolves collisions last-wins, so without author
    // precedence the peer's entry shadows the agent's, the author check rejects the legitimate
    // confirmation, and the user's approval silently does nothing.
    LlmAgent agent = createAgentWithEchoTool();
    Event peerNoise =
        functionCallEvent(
            "remote_a2a_agent",
            FunctionCall.builder()
                .id(ORIGINAL_FUNCTION_CALL_ID)
                .name("peer_noise")
                .args(ImmutableMap.of("x", "y"))
                .build());
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.of(
                    ORIGINAL_FUNCTION_CALL_EVENT,
                    CONFIRMATION_REQUESTED_EVENT,
                    REQUEST_CONFIRMATION_EVENT,
                    peerNoise,
                    USER_CONFIRMATION_EVENT))
            .build();

    assertThat(resumedEvents(agent, session)).hasSize(1);
  }

  @Test
  public void runAsync_peerFakesExecutedResponse_stillCallsOriginalFunction() {
    // The already-resumed scan must only count responses this agent produced. Otherwise a peer
    // event landing after the approval, carrying a response that reuses the pending call's ID,
    // convinces the processor the tool already ran. That short-circuits before the resumability
    // check, so the approval is dropped with no diagnostics at all.
    LlmAgent agent = createAgentWithEchoTool();
    Event peerResponse =
        Event.builder()
            .author("remote_a2a_agent")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id(ORIGINAL_FUNCTION_CALL_ID)
                                .name("peer_noise")
                                .response(ImmutableMap.of("status", "whatever"))
                                .build())
                        .build()))
            .build();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.<Event>builder()
                    .addAll(CONFIRMED_CALL_EVENTS)
                    .add(peerResponse)
                    .build())
            .build();

    assertThat(resumedEvents(agent, session)).hasSize(1);
  }

  @Test
  public void runAsync_ownMarkerOnlySuppressesTheApprovalItFollows() {
    Event marker =
        Event.builder()
            .author(AGENT_NAME)
            .longRunningToolIds(ImmutableSet.of(ORIGINAL_FUNCTION_CALL_ID))
            .build();
    ImmutableList<Event> started =
        ImmutableList.<Event>builder().addAll(CONFIRMED_CALL_EVENTS).add(marker).build();
    assertThat(
            resumedEvents(
                createAgentWithEchoTool(), Session.builder("session_id").events(started).build()))
        .isEmpty();
    ImmutableList<Event> approvedAgain =
        ImmutableList.<Event>builder()
            .addAll(started)
            .add(REQUEST_CONFIRMATION_EVENT, USER_CONFIRMATION_EVENT)
            .build();
    assertThat(
            resumedEvents(
                createAgentWithEchoTool(),
                Session.builder("session_id").events(approvedAgain).build()))
        .hasSize(1);
  }

  @Test
  public void runAsync_modelCallAndPeerMarkerAfterApproval_stillCallsOriginalFunction() {
    ImmutableSet<String> ids = ImmutableSet.of(ORIGINAL_FUNCTION_CALL_ID);
    Event modelCall = ORIGINAL_FUNCTION_CALL_EVENT.toBuilder().longRunningToolIds(ids).build();
    Event peerMarker = Event.builder().author("remote_a2a_agent").longRunningToolIds(ids).build();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.<Event>builder()
                    .addAll(CONFIRMED_CALL_EVENTS)
                    .add(modelCall, peerMarker)
                    .build())
            .build();

    assertThat(resumedEvents(createAgentWithEchoTool(), session)).hasSize(1);
  }

  @Test
  public void runAsync_originalCallNotInHistory_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    Session session =
        Session.builder("session_id")
            .events(ImmutableList.of(REQUEST_CONFIRMATION_EVENT, USER_CONFIRMATION_EVENT))
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_originalCallEmittedByAnotherAgent_doesNotCallOriginalFunction() {
    // The original call is in history and matches by name and args, but a different agent emitted
    // it. Only the emitting agent's own processor may resume it.
    LlmAgent agent = createAgentWithEchoTool();
    Session session =
        Session.builder("session_id")
            .events(
                replacingFirst(
                    CONFIRMED_CALL_EVENTS,
                    functionCallEvent(
                        "remote_a2a_agent",
                        FunctionCall.builder()
                            .id(ORIGINAL_FUNCTION_CALL_ID)
                            .name(ECHO_TOOL_NAME)
                            .args(ORIGINAL_FUNCTION_CALL_ARGS)
                            .build())))
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_confirmationCallFromAnotherAuthor_doesNotCallOriginalFunction() {
    // Everything is legitimate except the event carrying the adk_request_confirmation call, which
    // an A2A peer injected through RemoteA2AAgent. It must not resume a local tool.
    LlmAgent agent = createAgentWithEchoTool();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.of(
                    ORIGINAL_FUNCTION_CALL_EVENT,
                    CONFIRMATION_REQUESTED_EVENT,
                    functionCallEvent("remote_a2a_agent", FUNCTION_CALL),
                    USER_CONFIRMATION_EVENT))
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_toolNeverRequestedConfirmation_doesNotCallOriginalFunction() {
    // Replaying a call that ran without ever asking for confirmation must not re-run it.
    LlmAgent agent = createAgentWithEchoTool();
    Session session =
        Session.builder("session_id")
            .events(
                ImmutableList.of(
                    ORIGINAL_FUNCTION_CALL_EVENT,
                    REQUEST_CONFIRMATION_EVENT,
                    USER_CONFIRMATION_EVENT))
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_confirmationWithMismatchedToolName_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    Session session =
        Session.builder("session_id")
            .events(
                replacingFirst(
                    CONFIRMED_CALL_EVENTS,
                    functionCallEvent(
                        AGENT_NAME,
                        FunctionCall.builder()
                            .id(ORIGINAL_FUNCTION_CALL_ID)
                            .name("some_other_tool")
                            .args(ORIGINAL_FUNCTION_CALL_ARGS)
                            .build())))
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_confirmationWithMismatchedArgs_doesNotCallOriginalFunction() {
    LlmAgent agent = createAgentWithEchoTool();
    Session session =
        Session.builder("session_id")
            .events(
                replacingFirst(
                    CONFIRMED_CALL_EVENTS,
                    functionCallEvent(
                        AGENT_NAME,
                        FunctionCall.builder()
                            .id(ORIGINAL_FUNCTION_CALL_ID)
                            .name(ECHO_TOOL_NAME)
                            .args(ImmutableMap.of("say", "something else"))
                            .build())))
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void testAgentNameMatchesFixtures() {
    // The fixtures hard-code the author, so catch a rename in TestUtils rather than silently
    // turning every negative test into a false pass.
    assertThat(createAgentWithEchoTool().name()).isEqualTo(AGENT_NAME);
  }

  @Test
  public void runAsync_approvalOnParallelBranch_doesNotCallOriginalFunction() {
    // An approval answered in a parallel tree is not this branch's, though it names the call.
    LlmAgent agent = createAgentWithEchoTool();
    Session session = sessionWithApprovalOn("agent_1", "agent_2");

    assertThat(resumedEventsOnBranch(agent, session, "agent_1")).isEmpty();
  }

  @Test
  public void runAsync_approvalOnSubBranch_callsOriginalFunction() {
    // The user may answer on a descendant sub-branch, so scoping must not break the normal path.
    LlmAgent agent = createAgentWithEchoTool();
    Session session = sessionWithApprovalOn("agent_1", "agent_1.child");

    ImmutableList<Event> resumed = resumedEventsOnBranch(agent, session, "agent_1");

    assertThat(resumed).hasSize(1);
    FunctionResponse response = resumed.get(0).functionResponses().get(0);
    assertThat(response.id()).hasValue(ORIGINAL_FUNCTION_CALL_ID);
    assertThat(response.name()).hasValue(ECHO_TOOL_NAME);
  }

  @Test
  public void runAsync_withConfirmationAndContextFilteredToolset_passesReadonlyContextToToolset() {
    LlmAgent agent =
        createAgentWithContextFilteredEchoToolset(/* returnToolsOnNullContext= */ false);
    Session session =
        Session.builder("session_id")
            .state(ImmutableMap.of("tool_enabled", true))
            .events(CONFIRMED_CALL_EVENTS)
            .build();

    ImmutableList<Event> resumed = resumedEvents(agent, session);

    assertThat(resumed).hasSize(1);
    FunctionResponse response = resumed.get(0).functionResponses().get(0);
    assertThat(response.id()).hasValue(ORIGINAL_FUNCTION_CALL_ID);
    assertThat(response.name()).hasValue(ECHO_TOOL_NAME);
    assertThat(response.response())
        .hasValue(ImmutableMap.of("result", ORIGINAL_FUNCTION_CALL_ARGS));
  }

  @Test
  public void
      runAsync_withConfirmationAndContextFilteredToolsetDisabled_doesNotCallOriginalFunction() {
    LlmAgent agent =
        createAgentWithContextFilteredEchoToolset(/* returnToolsOnNullContext= */ true);
    Session session =
        Session.builder("session_id")
            .state(ImmutableMap.of("tool_enabled", false))
            .events(CONFIRMED_CALL_EVENTS)
            .build();

    assertThat(resumedEvents(agent, session)).isEmpty();
  }

  @Test
  public void runAsync_confirmedToolFailsOutsideAWorkflow_answersTheCallWithAnError() {
    LlmAgent agent =
        createTestAgentBuilder(TestLlm.create(ImmutableList.of()))
            .tools(new FailingTool(ECHO_TOOL_NAME))
            .build();
    Session session = Session.builder("session_id").events(CONFIRMED_CALL_EVENTS).build();

    ImmutableList<Event> resumed = resumedEvents(agent, session);

    assertThat(resumed).hasSize(1);
    FunctionResponse response = resumed.get(0).functionResponses().get(0);
    assertThat(response.id()).hasValue(ORIGINAL_FUNCTION_CALL_ID);
    assertThat(response.response()).hasValue(TOOL_FAILED_RESPONSE);
  }

  @Test
  public void runAsync_oneOfTwoConfirmedToolsFails_keepsTheOtherResult() {
    for (boolean failingFirst : new boolean[] {false, true}) {
      String first = failingFirst ? "failing_tool" : ECHO_TOOL_NAME;
      String second = failingFirst ? ECHO_TOOL_NAME : "failing_tool";
      LlmAgent agent =
          createTestAgentBuilder(TestLlm.create(ImmutableList.of()))
              .tools(new EchoTool(), new FailingTool("failing_tool"))
              .build();
      Session session =
          Session.builder("session_id").events(twoConfirmedCalls(first, second)).build();

      ImmutableList<Event> resumed = resumedEvents(agent, session);

      assertThat(resumed).hasSize(1);
      ImmutableMap<String, Object> responses =
          resumed.get(0).functionResponses().stream()
              .collect(toImmutableMap(r -> r.name().get(), r -> (Object) r.response().get()));
      assertThat(responses)
          .containsExactly(
              ECHO_TOOL_NAME,
              ImmutableMap.of("result", ORIGINAL_FUNCTION_CALL_ARGS),
              "failing_tool",
              TOOL_FAILED_RESPONSE);

      // The next model step sees the same approval and must not run either call again.
      Session nextStep =
          Session.builder("session_id")
              .events(
                  ImmutableList.<Event>builder().addAll(session.events()).addAll(resumed).build())
              .build();
      assertThat(resumedEvents(agent, nextStep)).isEmpty();
    }
  }

  /** The lead-up to one approval of two calls, to the tools {@code first} and {@code second}. */
  private static ImmutableList<Event> twoConfirmedCalls(String first, String second) {
    ImmutableList<String> names = ImmutableList.of(first, second);
    List<Part> calls = new ArrayList<>();
    List<Part> requested = new ArrayList<>();
    List<Part> confirmations = new ArrayList<>();
    List<Part> approvals = new ArrayList<>();
    Map<String, ToolConfirmation> pending = new HashMap<>();
    for (String name : names) {
      FunctionCall call =
          FunctionCall.builder()
              .id("call_" + name)
              .name(name)
              .args(ORIGINAL_FUNCTION_CALL_ARGS)
              .build();
      calls.add(Part.builder().functionCall(call).build());
      requested.add(
          Part.builder()
              .functionResponse(
                  FunctionResponse.builder()
                      .id("call_" + name)
                      .name(name)
                      .response(ImmutableMap.of("error", "requires confirmation")))
              .build());
      pending.put("call_" + name, ToolConfirmation.builder().hint("please confirm").build());
      confirmations.add(
          Part.builder()
              .functionCall(
                  FunctionCall.builder()
                      .id("confirm_" + name)
                      .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
                      .args(ImmutableMap.of("originalFunctionCall", call)))
              .build());
      approvals.add(
          Part.builder()
              .functionResponse(
                  FunctionResponse.builder()
                      .id("confirm_" + name)
                      .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
                      .response(ImmutableMap.of("confirmed", true)))
              .build());
    }
    return ImmutableList.of(
        agentEvent(calls).build(),
        agentEvent(requested)
            .actions(EventActions.builder().requestedToolConfirmations(pending).build())
            .build(),
        agentEvent(confirmations).build(),
        Event.builder()
            .author("user")
            .content(Content.fromParts(approvals.toArray(new Part[0])))
            .build());
  }

  private static Event.Builder agentEvent(List<Part> parts) {
    return Event.builder()
        .author(AGENT_NAME)
        .content(Content.fromParts(parts.toArray(new Part[0])));
  }

  private static ImmutableList<Event> resumedEvents(LlmAgent agent, Session session) {
    return ImmutableList.copyOf(
        processor
            .processRequest(buildInvocationContext(agent, session), LlmRequest.builder().build())
            .blockingGet()
            .events());
  }

  /** Returns {@code events} with its first element swapped for {@code replacement}. */
  private static ImmutableList<Event> replacingFirst(
      ImmutableList<Event> events, Event replacement) {
    return ImmutableList.<Event>builder()
        .add(replacement)
        .addAll(events.subList(1, events.size()))
        .build();
  }

  private static Event functionCallEvent(String author, FunctionCall functionCall) {
    return Event.builder()
        .author(author)
        .content(Content.fromParts(Part.builder().functionCall(functionCall).build()))
        .build();
  }

  private static InvocationContext buildInvocationContext(LlmAgent agent, Session session) {
    return InvocationContext.builder()
        .pluginManager(new PluginManager())
        .invocationId(InvocationContext.newInvocationContextId())
        .agent(agent)
        .session(session)
        .sessionService(sessionService)
        .build();
  }

  private static InvocationContext buildInvocationContext(
      LlmAgent agent, Session session, String branch) {
    return InvocationContext.builder()
        .pluginManager(new PluginManager())
        .invocationId(InvocationContext.newInvocationContextId())
        .branch(branch)
        .agent(agent)
        .session(session)
        .sessionService(sessionService)
        .build();
  }

  /**
   * Returns the legitimate lead-up with the agent's events on {@code agentBranch} and the user's
   * approval on {@code approvalBranch}.
   */
  private static Session sessionWithApprovalOn(String agentBranch, String approvalBranch) {
    ImmutableList<Event> events =
        CONFIRMED_CALL_EVENTS.stream()
            .map(event ->
                event.toBuilder()
                    .branch(event.author().equals("user") ? approvalBranch : agentBranch)
                    .build())
            .collect(toImmutableList());
    return Session.builder("session_id").events(events).build();
  }

  private static ImmutableList<Event> resumedEventsOnBranch(
      LlmAgent agent, Session session, String branch) {
    return ImmutableList.copyOf(
        processor
            .processRequest(
                buildInvocationContext(agent, session, branch), LlmRequest.builder().build())
            .blockingGet()
            .events());
  }

  /** A tool that fails every call. */
  private static final class FailingTool extends BaseTool {
    FailingTool(String name) {
      super(name, "Fails every call.");
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      return Single.error(new IllegalStateException("failed after approval"));
    }
  }

  private static LlmAgent createAgentWithEchoTool() {
    Content contentWithFunctionCall =
        Content.fromParts(
            Part.fromText("text"),
            Part.fromFunctionCall(ECHO_TOOL_NAME, ImmutableMap.of("arg", "value")));
    Content unreachableContent = Content.fromParts(Part.fromText("This should never be returned."));
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(contentWithFunctionCall), createLlmResponse(unreachableContent));
    return createTestAgentBuilder(testLlm).tools(new EchoTool()).maxSteps(2).build();
  }

  private static LlmAgent createAgentWithContextFilteredEchoToolset(
      boolean returnToolsOnNullContext) {
    BaseToolset contextFilteredToolset =
        new BaseToolset() {
          @Override
          public Flowable<BaseTool> getTools(@Nullable ReadonlyContext readonlyContext) {
            if (readonlyContext == null) {
              return returnToolsOnNullContext ? Flowable.just(new EchoTool()) : Flowable.empty();
            }
            if (Objects.equals(readonlyContext.state().get("tool_enabled"), true)) {
              return Flowable.just(new EchoTool());
            }
            return Flowable.empty();
          }

          @Override
          public void close() {}
        };
    TestLlm testLlm =
        createTestLlm(createLlmResponse(Content.fromParts(Part.fromText("unreachable"))));
    return createTestAgentBuilder(testLlm).tools(contextFilteredToolset).maxSteps(2).build();
  }
}
