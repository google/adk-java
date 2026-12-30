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
import com.google.adk.apps.ResumabilityConfig;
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
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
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
    ImmutableMap<String, FunctionCall> callsById =
        ImmutableList.of("fc_a", "fc_b", "fc_c").stream()
            .collect(
                toImmutableMap(
                    id -> id,
                    id ->
                        FunctionCall.builder()
                            .id(id)
                            .name(ECHO_TOOL_NAME)
                            .args(ORIGINAL_FUNCTION_CALL_ARGS)
                            .build()));
    // The confirmations are asked for in another order than the calls were made.
    ImmutableList<String> confirmationOrder = ImmutableList.of("fc_c", "fc_a", "fc_b");
    Session session =
        sessionWithConfirmedCalls(
            /* branch= */ null,
            callsById.values().asList(),
            confirmationOrder.stream().map(callsById::get).collect(toImmutableList()));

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
  public void runAsync_confirmedToolFailsOutsideAWorkflow_resumesWithNoEvents() {
    LlmAgent agent =
        createTestAgentBuilder(TestLlm.create(ImmutableList.of()))
            .tools(new FailingTool(ECHO_TOOL_NAME))
            .build();
    Session session = Session.builder("session_id").events(CONFIRMED_CALL_EVENTS).build();

    ImmutableList<Event> resumed = resumedEvents(agent, session);

    assertThat(resumed).isEmpty();
  }

  @Test
  public void runAsync_mixedImmediateAndDeferredApproval_splitsIntoNonFinalResponseAndMarker() {
    String pendingToolName = "pending_tool";
    LlmAgent agent =
        createTestAgentBuilder(TestLlm.create(ImmutableList.of()))
            .tools(new EchoTool(), new DeferredLongRunningTool(pendingToolName))
            .build();
    FunctionCall echoCall =
        FunctionCall.builder()
            .id("echo_call")
            .name(ECHO_TOOL_NAME)
            .args(ORIGINAL_FUNCTION_CALL_ARGS)
            .build();
    FunctionCall pendingCall =
        FunctionCall.builder()
            .id("pending_call")
            .name(pendingToolName)
            .args(ImmutableMap.of())
            .build();
    Session session = sessionWithConfirmedCalls("agent.sub", echoCall, pendingCall);
    AtomicInteger nextUuid = new AtomicInteger(1);
    InvocationContext context =
        buildInvocationContext(agent, session, "agent.sub").toBuilder()
            .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
            .uuidProvider(() -> "id-" + nextUuid.getAndIncrement())
            .build();

    ImmutableList<Event> resumed = resumedEvents(context);

    assertThat(resumed).hasSize(2);
    Event response = resumed.get(0);
    assertThat(response.functionResponses()).hasSize(1);
    FunctionResponse fr = response.functionResponses().get(0);
    assertThat(fr.id()).hasValue("echo_call");
    assertThat(fr.name()).hasValue(ECHO_TOOL_NAME);
    assertThat(fr.response()).hasValue(ImmutableMap.of("result", ORIGINAL_FUNCTION_CALL_ARGS));
    assertThat(response.longRunningToolIds()).isEmpty();
    assertThat(response.hasPendingLongRunningToolCall()).isFalse();
    assertThat(response.finalResponse()).isFalse();
    assertThat(response.actions().stateDelta()).containsExactly("started", true);
    assertThat(response.branch()).hasValue("agent.sub");

    Event marker = resumed.get(1);
    assertThat(response.id()).startsWith("id-");
    assertThat(marker.id()).startsWith("id-");
    assertThat(marker.id()).isNotEqualTo(response.id());
    assertThat(marker.invocationId()).isEqualTo(response.invocationId());
    assertThat(marker.author()).isEqualTo(AGENT_NAME);
    assertThat(marker.branch()).hasValue("agent.sub");
    assertThat(marker.content()).isEmpty();
    assertThat(marker.functionResponses()).isEmpty();
    assertThat(marker.longRunningToolIds()).hasValue(ImmutableSet.of("pending_call"));
    assertThat(marker.hasPendingLongRunningToolCall()).isTrue();
    assertThat(marker.actions().stateDelta()).isEmpty();
  }

  @Test
  public void runAsync_mixedApproval_timestampsPendingMarkerFromInvocationClock() {
    String pendingToolName = "pending_tool";
    LlmAgent agent =
        createTestAgentBuilder(TestLlm.create(ImmutableList.of()))
            .tools(new EchoTool(), new DeferredLongRunningTool(pendingToolName))
            .build();
    Session session =
        sessionWithConfirmedCalls(
            /* branch= */ null,
            FunctionCall.builder()
                .id("echo_call")
                .name(ECHO_TOOL_NAME)
                .args(ORIGINAL_FUNCTION_CALL_ARGS)
                .build(),
            FunctionCall.builder()
                .id("pending_call")
                .name(pendingToolName)
                .args(ImmutableMap.of())
                .build());
    long fixedMillis = 1234L;
    InvocationContext context =
        buildInvocationContext(agent, session).toBuilder()
            .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
            .instantSource(InstantSource.fixed(Instant.ofEpochMilli(fixedMillis)))
            .build();

    ImmutableList<Event> resumed = resumedEvents(context);

    assertThat(resumed).hasSize(2);
    assertThat(resumed.get(0).timestamp()).isEqualTo(fixedMillis);
    assertThat(resumed.get(1).longRunningToolIds()).hasValue(ImmutableSet.of("pending_call"));
    assertThat(resumed.get(1).timestamp()).isEqualTo(fixedMillis);
  }

  @Test
  public void runAsync_markerOnlyApproval_passesMarkerThroughUnchanged() {
    LlmAgent agent =
        createTestAgentBuilder(TestLlm.create(ImmutableList.of()))
            .tools(new DeferredLongRunningTool(ECHO_TOOL_NAME))
            .build();
    Session session = Session.builder("session_id").events(CONFIRMED_CALL_EVENTS).build();
    InvocationContext context =
        buildInvocationContext(agent, session).toBuilder()
            .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
            .build();

    ImmutableList<Event> resumed = resumedEvents(context);

    assertThat(resumed).hasSize(1);
    Event marker = resumed.get(0);
    assertThat(marker.author()).isEqualTo(AGENT_NAME);
    assertThat(marker.content()).isEmpty();
    assertThat(marker.functionResponses()).isEmpty();
    assertThat(marker.longRunningToolIds()).hasValue(ImmutableSet.of(ORIGINAL_FUNCTION_CALL_ID));
    assertThat(marker.hasPendingLongRunningToolCall()).isTrue();
    assertThat(marker.actions().stateDelta()).containsExactly("started", true);
  }

  private static Session sessionWithConfirmedCalls(@Nullable String branch, FunctionCall... calls) {
    ImmutableList<FunctionCall> callList = ImmutableList.copyOf(calls);
    return sessionWithConfirmedCalls(branch, callList, callList);
  }

  private static Session sessionWithConfirmedCalls(
      @Nullable String branch, List<FunctionCall> calls, List<FunctionCall> confirmationOrder) {
    Event callEvent =
        Event.builder()
            .author(AGENT_NAME)
            .branch(branch)
            .content(
                Content.builder()
                    .parts(parts(calls, fc -> Part.builder().functionCall(fc).build()))
                    .build())
            .build();
    Event requestedEvent =
        Event.builder()
            .author(AGENT_NAME)
            .branch(branch)
            .content(
                Content.builder()
                    .parts(
                        parts(
                            calls,
                            fc ->
                                Part.builder()
                                    .functionResponse(
                                        FunctionResponse.builder()
                                            .id(fc.id().orElseThrow())
                                            .name(fc.name().orElseThrow())
                                            .response(
                                                ImmutableMap.of("error", "requires confirmation"))
                                            .build())
                                    .build()))
                    .build())
            .actions(
                EventActions.builder()
                    .requestedToolConfirmations(
                        calls.stream()
                            .collect(
                                toImmutableMap(
                                    fc -> fc.id().orElseThrow(),
                                    fc -> ToolConfirmation.builder().hint("confirm").build())))
                    .build())
            .build();
    Event confirmationCalls =
        Event.builder()
            .author(AGENT_NAME)
            .branch(branch)
            .content(
                Content.builder()
                    .parts(
                        parts(
                            confirmationOrder,
                            fc ->
                                Part.builder()
                                    .functionCall(
                                        FunctionCall.builder()
                                            .id("confirm_" + fc.id().orElseThrow())
                                            .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
                                            .args(
                                                ImmutableMap.of(
                                                    "originalFunctionCall",
                                                    ImmutableMap.of(
                                                        "id", fc.id(), "name", fc.name(), "args",
                                                        fc.args())))
                                            .build())
                                    .build()))
                    .build())
            .build();
    Event approvals =
        Event.builder()
            .author("user")
            .branch(branch)
            .content(
                Content.builder()
                    .parts(
                        parts(
                            calls,
                            fc ->
                                Part.builder()
                                    .functionResponse(
                                        FunctionResponse.builder()
                                            .id("confirm_" + fc.id().orElseThrow())
                                            .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
                                            .response(ImmutableMap.of("confirmed", true))
                                            .build())
                                    .build()))
                    .build())
            .build();
    return Session.builder("session_id")
        .events(ImmutableList.of(callEvent, requestedEvent, confirmationCalls, approvals))
        .build();
  }

  private static ImmutableList<Part> parts(
      List<FunctionCall> calls, Function<FunctionCall, Part> mapper) {
    return calls.stream().map(mapper).collect(toImmutableList());
  }

  private static ImmutableList<Event> resumedEvents(InvocationContext context) {
    return ImmutableList.copyOf(
        processor.processRequest(context, LlmRequest.builder().build()).blockingGet().events());
  }

  private static ImmutableList<Event> resumedEvents(LlmAgent agent, Session session) {
    return resumedEvents(buildInvocationContext(agent, session));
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
            .map(
                event ->
                    event.toBuilder()
                        .branch(event.author().equals("user") ? approvalBranch : agentBranch)
                        .build())
            .collect(toImmutableList());
    return Session.builder("session_id").events(events).build();
  }

  private static ImmutableList<Event> resumedEventsOnBranch(
      LlmAgent agent, Session session, String branch) {
    return resumedEvents(buildInvocationContext(agent, session, branch));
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

  /** A long-running tool that records a state delta and defers its result. */
  private static final class DeferredLongRunningTool extends BaseTool {
    DeferredLongRunningTool(String name) {
      super(name, "Defers its result.", /* isLongRunning= */ true);
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      toolContext.state().put("started", true);
      return Single.just(ImmutableMap.of());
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
