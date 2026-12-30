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

import static com.google.adk.testing.TestUtils.createEvent;
import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createRootAgent;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.common.truth.Truth.assertThat;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.ToolExecutionMode;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.State;
import com.google.adk.testing.RecordingScheduler;
import com.google.adk.testing.TestUtils;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.workflow.NodeInfo;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link Functions}. */
@RunWith(JUnit4.class)
public final class FunctionsTest {

  private static final Event EVENT_WITH_NO_CONTENT =
      Event.builder().id("event1").invocationId("invocation1").author("agent").build();

  private static final Event EVENT_WITH_NO_PARTS =
      Event.builder()
          .id("event1")
          .invocationId("invocation1")
          .author("agent")
          .content(Content.builder().role("model").parts(ImmutableList.of()).build())
          .build();

  private static final Event EVENT_WITH_NO_FUNCTION_CALLS =
      Event.builder()
          .id("event1")
          .invocationId("invocation1")
          .author("agent")
          .content(Content.fromParts(Part.fromText("hello")))
          .build();

  private static final Event EVENT_WITH_NON_CONFIRMATION_FUNCTION_CALL =
      Event.builder()
          .id("event1")
          .invocationId("invocation1")
          .author("agent")
          .content(Content.fromParts(Part.fromFunctionCall("other_function", ImmutableMap.of())))
          .build();

  @Test
  public void handleFunctionCalls_noFunctionCalls() {
    InvocationContext invocationContext = createInvocationContext(createRootAgent());
    Event event = createEvent("event");

    Event functionResponseEvent =
        Functions.handleFunctionCalls(invocationContext, event, /* tools= */ ImmutableMap.of())
            .blockingGet();

    assertThat(functionResponseEvent).isNull();
  }

  @Test
  public void handleFunctionCalls_missingTool() {
    InvocationContext invocationContext = createInvocationContext(createRootAgent());
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.fromText("..."), Part.fromFunctionCall("missing_tool", ImmutableMap.of())))
            .build();

    Event functionResponseEvent =
        Functions.handleFunctionCalls(invocationContext, event, /* tools= */ ImmutableMap.of())
            .blockingGet();

    assertThat(functionResponseEvent).isNull();
  }

  @Test
  public void handleFunctionCalls_singleFunctionCall() {
    InvocationContext invocationContext = createInvocationContext(createRootAgent());
    ImmutableMap<String, Object> args = ImmutableMap.<String, Object>of("key", "value");
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.fromText("..."),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("function_call_id")
                                .name("echo_tool")
                                .args(args)
                                .build())
                        .build()))
            .build();

    Event functionResponseEvent =
        Functions.handleFunctionCalls(
                invocationContext, event, ImmutableMap.of("echo_tool", new TestUtils.EchoTool()))
            .blockingGet();

    assertThat(functionResponseEvent).isNotNull();
    assertThat(functionResponseEvent.toBuilder().id("").timestamp(0).build())
        .isEqualTo(
            Event.builder()
                .id("")
                .timestamp(0)
                .invocationId(invocationContext.invocationId())
                .author(invocationContext.agent().name())
                .content(
                    Content.builder()
                        .role("user")
                        .parts(
                            ImmutableList.of(
                                Part.builder()
                                    .functionResponse(
                                        FunctionResponse.builder()
                                            .id("function_call_id")
                                            .name("echo_tool")
                                            .response(ImmutableMap.of("result", args))
                                            .build())
                                    .build()))
                        .build())
                .build());
  }

  @Test
  public void handleFunctionCalls_multipleFunctionCalls_parallel() {
    InvocationContext invocationContext =
        createInvocationContext(
            createRootAgent(),
            RunConfig.builder().setToolExecutionMode(ToolExecutionMode.PARALLEL).build());
    ImmutableMap<String, Object> args1 = ImmutableMap.<String, Object>of("key1", "value2");
    ImmutableMap<String, Object> args2 = ImmutableMap.<String, Object>of("key2", "value2");
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.fromText("..."),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("function_call_id1")
                                .name("echo_tool")
                                .args(args1)
                                .build())
                        .build(),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("function_call_id2")
                                .name("echo_tool")
                                .args(args2)
                                .build())
                        .build()))
            .build();

    Event functionResponseEvent =
        Functions.handleFunctionCalls(
                invocationContext, event, ImmutableMap.of("echo_tool", new TestUtils.EchoTool()))
            .blockingGet();

    assertThat(functionResponseEvent).isNotNull();
    assertThat(functionResponseEvent.content().get().parts().get())
        .containsExactly(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("function_call_id1")
                        .name("echo_tool")
                        .response(ImmutableMap.of("result", args1))
                        .build())
                .build(),
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("function_call_id2")
                        .name("echo_tool")
                        .response(ImmutableMap.of("result", args2))
                        .build())
                .build())
        .inOrder();
  }

  @Test
  public void handleFunctionCalls_multipleFunctionCalls_sequential() {
    InvocationContext invocationContext =
        createInvocationContext(
            createRootAgent(),
            RunConfig.builder().setToolExecutionMode(ToolExecutionMode.SEQUENTIAL).build());
    ImmutableMap<String, Object> args1 = ImmutableMap.<String, Object>of("key1", "value2");
    ImmutableMap<String, Object> args2 = ImmutableMap.<String, Object>of("key2", "value2");
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.fromText("..."),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("function_call_id1")
                                .name("echo_tool")
                                .args(args1)
                                .build())
                        .build(),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("function_call_id2")
                                .name("echo_tool")
                                .args(args2)
                                .build())
                        .build()))
            .build();

    Event functionResponseEvent =
        Functions.handleFunctionCalls(
                invocationContext, event, ImmutableMap.of("echo_tool", new TestUtils.EchoTool()))
            .blockingGet();

    assertThat(functionResponseEvent).isNotNull();
    assertThat(functionResponseEvent.content().get().parts().get())
        .containsExactly(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("function_call_id1")
                        .name("echo_tool")
                        .response(ImmutableMap.of("result", args1))
                        .build())
                .build(),
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("function_call_id2")
                        .name("echo_tool")
                        .response(ImmutableMap.of("result", args2))
                        .build())
                .build())
        .inOrder();
  }

  @Test
  public void populateClientFunctionCallId_withMissingId_populatesId() {
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .name("echo_tool")
                                .args(ImmutableMap.of("key", "value"))
                                .build())
                        .build()))
            .build();

    Functions.populateClientFunctionCallId(event);
    FunctionCall functionCall = event.content().get().parts().get().get(0).functionCall().get();
    assertThat(functionCall.id()).isPresent();
    assertThat(functionCall.id().get()).isNotEmpty();
  }

  @Test
  public void populateClientFunctionCallId_withEmptyId_populatesId() {
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .name("echo_tool")
                                .id("")
                                .args(ImmutableMap.of("key", "value"))
                                .build())
                        .build()))
            .build();

    Functions.populateClientFunctionCallId(event);
    FunctionCall functionCall = event.content().get().parts().get().get(0).functionCall().get();
    assertThat(functionCall.id()).isPresent();
    assertThat(functionCall.id().get()).isNotEmpty();
  }

  @Test
  public void populateClientFunctionCallId_withExistingId_noChange() {
    String id = "some_id";
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .name("echo_tool")
                                .id(id)
                                .args(ImmutableMap.of("key", "value"))
                                .build())
                        .build()))
            .build();

    Functions.populateClientFunctionCallId(event);

    assertThat(event.content().get().parts().get().get(0).functionCall().get().id()).hasValue(id);
  }

  @Test
  public void getAskUserConfirmationFunctionCalls_eventWithNoContent_returnsEmptyList() {
    assertThat(Functions.getAskUserConfirmationFunctionCalls(EVENT_WITH_NO_CONTENT)).isEmpty();
  }

  @Test
  public void getAskUserConfirmationFunctionCalls_eventWithNoParts_returnsEmptyList() {
    assertThat(Functions.getAskUserConfirmationFunctionCalls(EVENT_WITH_NO_PARTS)).isEmpty();
  }

  @Test
  public void getAskUserConfirmationFunctionCalls_eventWithNoFunctionCalls_returnsEmptyList() {
    assertThat(Functions.getAskUserConfirmationFunctionCalls(EVENT_WITH_NO_FUNCTION_CALLS))
        .isEmpty();
  }

  @Test
  public void
      getAskUserConfirmationFunctionCalls_eventWithNonConfirmationFunctionCall_returnsEmptyList() {
    assertThat(
            Functions.getAskUserConfirmationFunctionCalls(
                EVENT_WITH_NON_CONFIRMATION_FUNCTION_CALL))
        .isEmpty();
  }

  @Test
  public void getAskUserConfirmationFunctionCalls_eventWithConfirmationFunctionCall_returnsCall() {
    FunctionCall confirmationCall =
        FunctionCall.builder().name(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME).build();
    Event event =
        Event.builder()
            .id("event1")
            .invocationId("invocation1")
            .author("agent")
            .content(Content.fromParts(Part.builder().functionCall(confirmationCall).build()))
            .build();
    ImmutableList<FunctionCall> result = Functions.getAskUserConfirmationFunctionCalls(event);
    assertThat(result).containsExactly(confirmationCall);
  }

  @Test
  public void
      getAskUserConfirmationFunctionCalls_eventWithMixedParts_returnsOnlyConfirmationCalls() {
    FunctionCall confirmationCall1 =
        FunctionCall.builder().name(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME).build();
    FunctionCall confirmationCall2 =
        FunctionCall.builder().name(Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME).build();
    Event event =
        Event.builder()
            .id("event1")
            .invocationId("invocation1")
            .author("agent")
            .content(
                Content.fromParts(
                    Part.fromText("hello"),
                    Part.builder().functionCall(confirmationCall1).build(),
                    Part.fromFunctionCall("other_function", ImmutableMap.of()),
                    Part.builder().functionCall(confirmationCall2).build()))
            .build();
    ImmutableList<FunctionCall> result = Functions.getAskUserConfirmationFunctionCalls(event);
    assertThat(result).containsExactly(confirmationCall1, confirmationCall2);
  }

  @Test
  public void hasPendingLongRunningCall_singleEventWithFunctionResponse_returnsFalse() {
    // One event cannot hold both a paused call and its response, so nothing is pending.
    assertThat(Functions.hasPendingLongRunningCall(ImmutableList.of(functionResponseEvent("c1"))))
        .isFalse();
  }

  // Default ToolExecutionMode.NONE behaves like PARALLEL: blocking tools still execute serially
  // on the caller thread (no worker scheduler is used), preserving the historical default.
  @Test
  public void handleFunctionCalls_defaultMode_blockingTools_runSerially() {
    long sleepMillis = 300L;
    int toolCount = 2;
    InvocationContext invocationContext =
        createInvocationContext(createRootAgent(), RunConfig.builder().build());

    Map<String, BaseTool> tools = new LinkedHashMap<>();
    List<Part> callParts = new ArrayList<>();
    for (int i = 1; i <= toolCount; i++) {
      String toolName = "slow_tool_" + i;
      tools.put(toolName, new SleepingTool(toolName, sleepMillis));
      callParts.add(
          Part.builder()
              .functionCall(
                  FunctionCall.builder()
                      .id("call_" + i)
                      .name(toolName)
                      .args(ImmutableMap.of())
                      .build())
              .build());
    }
    Event event =
        createEvent("event").toBuilder()
            .content(Content.fromParts(callParts.toArray(new Part[0])))
            .build();

    long start = System.currentTimeMillis();
    Event functionResponseEvent =
        Functions.handleFunctionCalls(invocationContext, event, tools).blockingGet();
    long durationMillis = System.currentTimeMillis() - start;

    assertThat(functionResponseEvent).isNotNull();
    assertThat(durationMillis).isAtLeast((long) toolCount * sleepMillis);
  }

  // PARALLEL mode does NOT introduce worker threads; blocking tools still run serially on the
  // caller thread. PARALLEL_SUBSCRIBE is the mode that runs blocking tools concurrently.
  @Test
  public void handleFunctionCalls_parallel_blockingTools_runSerially() {
    long sleepMillis = 300L;
    int toolCount = 2;
    InvocationContext invocationContext =
        createInvocationContext(
            createRootAgent(),
            RunConfig.builder().setToolExecutionMode(ToolExecutionMode.PARALLEL).build());

    Map<String, BaseTool> tools = new LinkedHashMap<>();
    List<Part> callParts = new ArrayList<>();
    for (int i = 1; i <= toolCount; i++) {
      String toolName = "slow_tool_" + i;
      tools.put(toolName, new SleepingTool(toolName, sleepMillis));
      callParts.add(
          Part.builder()
              .functionCall(
                  FunctionCall.builder()
                      .id("call_" + i)
                      .name(toolName)
                      .args(ImmutableMap.of())
                      .build())
              .build());
    }
    Event event =
        createEvent("event").toBuilder()
            .content(Content.fromParts(callParts.toArray(new Part[0])))
            .build();

    long start = System.currentTimeMillis();
    Event functionResponseEvent =
        Functions.handleFunctionCalls(invocationContext, event, tools).blockingGet();
    long durationMillis = System.currentTimeMillis() - start;

    assertThat(functionResponseEvent).isNotNull();
    assertThat(durationMillis).isAtLeast((long) toolCount * sleepMillis);
  }

  @Test
  public void handleFunctionCalls_parallelSubscribe_blockingTools_runConcurrently_twoTools() {
    runParallelSubscribeBlockingToolsTest(/* toolCount= */ 2);
  }

  @Test
  public void handleFunctionCalls_parallelSubscribe_blockingTools_runConcurrently_threeTools() {
    runParallelSubscribeBlockingToolsTest(/* toolCount= */ 3);
  }

  @Test
  public void handleFunctionCalls_parallelSubscribe_blockingTools_runConcurrently_fiveTools() {
    runParallelSubscribeBlockingToolsTest(/* toolCount= */ 5);
  }

  @Test
  public void handleFunctionCalls_parallelSubscribe_usesInvocationScheduler() {
    // Each tool was subscribed on the invocation's scheduler.
    assertThat(workersCreatedForParallelSubscribe(createRootAgent())).isEqualTo(2);
  }

  @Test
  public void
      handleFunctionCalls_parallelSubscribe_llmAgentWithoutExecutor_usesInvocationScheduler() {
    LlmAgent agentWithoutExecutor =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused"))).build();

    assertThat(workersCreatedForParallelSubscribe(agentWithoutExecutor)).isEqualTo(2);
  }

  @Test
  public void handleFunctionCalls_parallelSubscribe_agentExecutorTakesPrecedenceOverScheduler() {
    LlmAgent agentWithExecutor =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .executor(Runnable::run)
            .build();

    assertThat(workersCreatedForParallelSubscribe(agentWithExecutor)).isEqualTo(0);
  }

  /**
   * Runs two tool calls for {@code agent} in PARALLEL_SUBSCRIBE mode on an invocation whose
   * scheduler records its use, asserts that both responses arrived, and returns how many workers
   * that scheduler handed out.
   */
  private static int workersCreatedForParallelSubscribe(BaseAgent agent) {
    RecordingScheduler recordingScheduler = new RecordingScheduler(Schedulers.trampoline());
    InvocationContext invocationContext =
        createInvocationContext(
                agent,
                RunConfig.builder().toolExecutionMode(ToolExecutionMode.PARALLEL_SUBSCRIBE).build())
            .toBuilder()
            .scheduler(recordingScheduler)
            .build();

    Event functionResponseEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                twoToolCallsEvent(),
                ImmutableMap.of(
                    "tool_1",
                    new SleepingTool("tool_1", 0L),
                    "tool_2",
                    new SleepingTool("tool_2", 0L)))
            .blockingGet();

    assertThat(functionResponseEvent).isNotNull();
    assertThat(functionResponseEvent.functionResponses()).hasSize(2);
    return recordingScheduler.workersCreated();
  }

  private static Event twoToolCallsEvent() {
    return toolCallsEvent("tool_1", "tool_2");
  }

  /** Single-tool case bypasses the parallel scheduler path; must still return the correct event. */
  @Test
  public void handleFunctionCalls_parallelSubscribe_blockingTool_singleTool() {
    long sleepMillis = 200L;
    InvocationContext invocationContext =
        createInvocationContext(
            createRootAgent(),
            RunConfig.builder().setToolExecutionMode(ToolExecutionMode.PARALLEL_SUBSCRIBE).build());
    SleepingTool tool = new SleepingTool("slow_tool_1", sleepMillis);
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("call_1")
                                .name("slow_tool_1")
                                .args(ImmutableMap.of())
                                .build())
                        .build()))
            .build();

    Event functionResponseEvent =
        Functions.handleFunctionCalls(
                invocationContext, event, ImmutableMap.of("slow_tool_1", tool))
            .blockingGet();

    assertThat(functionResponseEvent).isNotNull();
    assertThat(functionResponseEvent.content().get().parts().get())
        .containsExactly(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id("call_1")
                        .name("slow_tool_1")
                        .response(ImmutableMap.of("tool", "slow_tool_1"))
                        .build())
                .build());
  }

  @Test
  public void hasPendingLongRunningCall_eventWithLongRunningCall_returnsTrue() {
    assertThat(Functions.hasPendingLongRunningCall(longRunningCallEvent("call1"))).isTrue();
  }

  @Test
  public void hasPendingLongRunningCall_eventWithoutLongRunningIds_returnsFalse() {
    assertThat(Functions.hasPendingLongRunningCall(functionCallEvent("call1", null))).isFalse();
  }

  @Test
  public void hasPendingLongRunningCall_callIdNotMarkedLongRunning_returnsFalse() {
    assertThat(Functions.hasPendingLongRunningCall(functionCallEvent("call1", "other_id")))
        .isFalse();
  }

  @Test
  public void hasPendingLongRunningCall_list_callInSecondToLastEvent_returnsTrue() {
    ImmutableList<Event> events =
        ImmutableList.of(createEvent("first"), longRunningCallEvent("call1"), createEvent("last"));
    assertThat(Functions.hasPendingLongRunningCall(events)).isTrue();
  }

  @Test
  public void hasPendingLongRunningCall_list_callOlderThanLastTwoEvents_returnsFalse() {
    ImmutableList<Event> events =
        ImmutableList.of(longRunningCallEvent("call1"), createEvent("middle"), createEvent("last"));
    assertThat(Functions.hasPendingLongRunningCall(events)).isFalse();
  }

  @Test
  public void hasPendingLongRunningCall_emptyList_returnsFalse() {
    assertThat(Functions.hasPendingLongRunningCall(ImmutableList.<Event>of())).isFalse();
  }

  @Test
  public void hasPendingLongRunningCall_list_matchingResponse_stillReturnsTrue() {
    // This legacy predicate does not match responses to calls; StepResume does that when resumable.
    ImmutableList<Event> events =
        ImmutableList.of(longRunningCallEvent("call1"), functionResponseEvent("call1"));
    assertThat(Functions.hasPendingLongRunningCall(events)).isTrue();
  }

  private static Event longRunningCallEvent(String callId) {
    return functionCallEvent(callId, callId);
  }

  private static Event functionResponseEvent(String callId) {
    return Event.builder()
        .id("response_" + callId)
        .invocationId("invocation1")
        .author("user")
        .content(
            Content.fromParts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id(callId)
                            .name("tool")
                            .response(ImmutableMap.of())
                            .build())
                    .build()))
        .build();
  }

  private static Event functionResponseEvent(
      String id,
      String invocationId,
      String author,
      @Nullable String branch,
      String callId,
      String toolName) {
    return Event.builder()
        .id(id)
        .invocationId(invocationId)
        .author(author)
        .branch(branch)
        .content(
            Content.fromParts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id(callId)
                            .name(toolName)
                            .response(ImmutableMap.of("ok", true))
                            .build())
                    .build()))
        .build();
  }

  // Event with a function call; longRunningId, when non-null, is marked long-running.
  private static Event functionCallEvent(String callId, String longRunningId) {
    Event.Builder builder =
        Event.builder()
            .id("event_" + callId)
            .invocationId("invocation1")
            .author("agent")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(FunctionCall.builder().id(callId).name("tool").build())
                        .build()));
    if (longRunningId != null) {
      builder.longRunningToolIds(ImmutableSet.of(longRunningId));
    }
    return builder.build();
  }

  /**
   * Asserts that {@code toolCount} blocking tools in PARALLEL_SUBSCRIBE mode run faster than
   * sequential, since each tool is subscribed on a worker thread.
   */
  private static void runParallelSubscribeBlockingToolsTest(int toolCount) {
    long sleepMillis = 500L;
    InvocationContext invocationContext =
        createInvocationContext(
            createRootAgent(),
            RunConfig.builder().setToolExecutionMode(ToolExecutionMode.PARALLEL_SUBSCRIBE).build());

    Map<String, BaseTool> tools = new LinkedHashMap<>();
    List<Part> callParts = new ArrayList<>();
    List<Part> expectedResponseParts = new ArrayList<>();
    for (int i = 1; i <= toolCount; i++) {
      String toolName = "slow_tool_" + i;
      String callId = "call_" + i;
      tools.put(toolName, new SleepingTool(toolName, sleepMillis));
      callParts.add(
          Part.builder()
              .functionCall(
                  FunctionCall.builder().id(callId).name(toolName).args(ImmutableMap.of()).build())
              .build());
      expectedResponseParts.add(
          Part.builder()
              .functionResponse(
                  FunctionResponse.builder()
                      .id(callId)
                      .name(toolName)
                      .response(ImmutableMap.of("tool", toolName))
                      .build())
              .build());
    }
    Event event =
        createEvent("event").toBuilder()
            .content(Content.fromParts(callParts.toArray(new Part[0])))
            .build();

    long start = System.currentTimeMillis();
    Event functionResponseEvent =
        Functions.handleFunctionCalls(invocationContext, event, tools).blockingGet();
    long durationMillis = System.currentTimeMillis() - start;

    assertThat(functionResponseEvent).isNotNull();
    assertThat(functionResponseEvent.content().get().parts().get())
        .containsExactlyElementsIn(expectedResponseParts)
        .inOrder();
    // Sequential would be ~toolCount * sleepMillis; parallel is ~sleepMillis + fixed overhead.
    assertThat(durationMillis).isLessThan((long) toolCount * sleepMillis);
  }

  /** Tool that blocks the executing thread for {@code sleepMillis} before returning. */
  private static final class SleepingTool extends BaseTool {
    private final long sleepMillis;

    SleepingTool(String name, long sleepMillis) {
      super(name, "Blocking tool used to verify parallel execution.");
      this.sleepMillis = sleepMillis;
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
      return Optional.of(FunctionDeclaration.builder().name(name()).build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      return Single.fromCallable(
          () -> {
            Thread.sleep(sleepMillis);
            return ImmutableMap.<String, Object>of("tool", name());
          });
    }
  }

  @Test
  public void populateClientFunctionCallId_withProvider_usesProvider() {
    Event event =
        Event.builder()
            .id("event1")
            .invocationId("invocation1")
            .author("agent")
            .content(Content.fromParts(Part.fromFunctionCall("some_function", ImmutableMap.of())))
            .build();

    Functions.populateClientFunctionCallId(event, () -> "deterministic-uuid");

    Part populatedPart = event.content().get().parts().get().get(0);
    assertThat(populatedPart.functionCall().get().id()).hasValue("adk-deterministic-uuid");
  }

  @Test
  public void handleFunctionCalls_singleCall_responseEventUsesInvocationProviders() {
    InvocationContext invocationContext = providerContext();

    Event responseEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("tool_1"),
                ImmutableMap.of("tool_1", new SleepingTool("tool_1", 0L)))
            .blockingGet();

    assertThat(responseEvent.id()).isEqualTo("fixed-uuid");
    assertThat(responseEvent.timestamp()).isEqualTo(0L);
    assertThat(responseEvent.functionResponses()).hasSize(1);
  }

  @Test
  public void handleFunctionCalls_parallelCalls_mergedEventUsesInvocationProviders() {
    InvocationContext invocationContext = providerContext();

    Event mergedEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("tool_1", "tool_2"),
                ImmutableMap.of(
                    "tool_1",
                    new SleepingTool("tool_1", 0L),
                    "tool_2",
                    new SleepingTool("tool_2", 0L)))
            .blockingGet();

    assertThat(mergedEvent.id()).isEqualTo("fixed-uuid");
    assertThat(mergedEvent.timestamp()).isEqualTo(0L);
    assertThat(mergedEvent.functionResponses()).hasSize(2);
  }

  @Test
  public void findMatchingFunctionCallEvent_prefersUnansweredLongRunningCallOverNewerRegularCall() {
    Event waitingLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-a")
            .invocationId("inv")
            .author("agent_a")
            .branch("parallel.agent_a")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event siblingCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-b")
            .invocationId("inv")
            .author("agent_b")
            .branch("parallel.agent_b")
            .build();
    Event siblingResponse =
        functionResponseEvent("resp-b", "inv", "agent_b", "parallel.agent_b", "call_1", "echoTool");
    Event userAnswer =
        functionResponseEvent("resp-u", "inv", "user", null, "call_1", "pendingTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(waitingLro, siblingCall, siblingResponse, userAnswer));

    assertThat(matched).hasValue(waitingLro);
  }

  @Test
  public void findMatchingFunctionCallEvent_prefersUnansweredLongRunningCallOverAnsweredLro() {
    Event firstLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-a")
            .invocationId("inv")
            .author("agent_a")
            .branch("parallel.agent_a")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event secondLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-b")
            .invocationId("inv")
            .author("agent_b")
            .branch("parallel.agent_b")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event answerToSecond =
        functionResponseEvent("resp-1", "inv", "user", "parallel.agent_b", "call_1", "pendingTool");
    Event answerToFirst =
        functionResponseEvent("resp-2", "inv", "user", null, "call_1", "pendingTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(firstLro, secondLro, answerToSecond, answerToFirst));

    assertThat(matched).hasValue(firstLro);
  }

  @Test
  public void findMatchingFunctionCallEvent_fallsBackToNewestCallWhenNoneIsUnansweredLro() {
    Event olderCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-a")
            .invocationId("inv")
            .author("agent_a")
            .branch("parallel.agent_a")
            .build();
    Event newerCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-b")
            .invocationId("inv")
            .author("agent_b")
            .branch("parallel.agent_b")
            .build();
    Event userResponse = functionResponseEvent("resp-u", "inv", "user", null, "call_1", "echoTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(olderCall, newerCall, userResponse));

    assertThat(matched).hasValue(newerCall);
  }

  @Test
  public void
      findMatchingFunctionCallEvent_twoRootInvocationsSharingLroCallId_staysInNewerInvocation() {
    Event firstLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-1")
            .invocationId("inv-1")
            .author("agent")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event secondLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-2")
            .invocationId("inv-2")
            .author("agent")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event answerToSecond =
        functionResponseEvent("resp-1", "inv-2", "user", null, "call_1", "pendingTool");

    // Without an explicit invocationId, a follow-up/duplicate stays scoped to the newer invocation
    // instead of resurrecting an older abandoned LRO.
    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(firstLro, secondLro, answerToSecond), ImmutableSet.of("call_1"));

    assertThat(matched).hasValue(secondLro);
  }

  @Test
  public void findMatchingFunctionCallEvent_newerInvocationRegularCallBeatsAbandonedOlderLro() {
    Event abandonedOldLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-old")
            .invocationId("inv-1")
            .author("agent")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event newerRegularCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-new")
            .invocationId("inv-2")
            .author("agent")
            .build();

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(abandonedOldLro, newerRegularCall), ImmutableSet.of("call_1"));

    assertThat(matched).hasValue(newerRegularCall);
  }

  @Test
  public void findMatchingFunctionCallEvent_honorsResponseBranchOverUnrelatedUnansweredLro() {
    Event branchBLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-b")
            .invocationId("inv")
            .author("agent_b")
            .branch("parallel.agent_b")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event branchACall =
        toolCallsEvent("echoTool", "otherTool").toBuilder()
            .id("call-a")
            .invocationId("inv")
            .author("agent_a")
            .branch("parallel.agent_a")
            .build();
    Event multiResponseOnA =
        Event.builder()
            .id("resp-a")
            .invocationId("inv")
            .author("user")
            .branch("parallel.agent_a")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("call_2")
                                .name("otherTool")
                                .response(ImmutableMap.of("ok", true))
                                .build())
                        .build(),
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("call_1")
                                .name("echoTool")
                                .response(ImmutableMap.of("ok", true))
                                .build())
                        .build()))
            .build();

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(branchBLro, branchACall, multiResponseOnA));

    assertThat(matched).hasValue(branchACall);
  }

  @Test
  public void
      findMatchingFunctionCallEvent_nonResumableReusedCallIdAfterAnswer_doesNotReviveOldLro() {
    Event oldLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-old")
            .invocationId("inv-1")
            .author("agent_a")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event answerInNewInv =
        functionResponseEvent("resp-1", "inv-2", "user", null, "call_1", "pendingTool");
    Event newLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-new")
            .invocationId("inv-2")
            .author("agent_b")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event secondAnswer =
        functionResponseEvent("resp-2", "inv-3", "user", null, "call_1", "pendingTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(oldLro, answerInNewInv, newLro, secondAnswer));

    assertThat(matched).hasValue(newLro);
  }

  @Test
  public void findMatchingFunctionCallEvent_unbranchedResponseAnswersRootBeforeSubBranch() {
    Event rootLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-root")
            .invocationId("inv-1")
            .author("root")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event subBranchLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-sub")
            .invocationId("inv-1")
            .author("sub")
            .branch("sub")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event rootAnswer =
        functionResponseEvent("resp-root", "inv-1", "user", null, "call_1", "pendingTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(rootLro, subBranchLro, rootAnswer), ImmutableSet.of("call_1"));

    assertThat(matched).hasValue(subBranchLro);
  }

  @Test
  public void
      findMatchingFunctionCallEvent_crossInvocationExactBranchBeatsDifferentBranchSameInvocation() {
    Event oldBranchALro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-a")
            .invocationId("inv-1")
            .author("agent_a")
            .branch("parallel.agent_a")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event newBranchBRegular =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-b")
            .invocationId("inv-2")
            .author("agent_b")
            .branch("parallel.agent_b")
            .build();
    Event newBranchBResponse =
        functionResponseEvent(
            "resp-b", "inv-2", "agent_b", "parallel.agent_b", "call_1", "echoTool");
    Event responseOnBranchAInInv2 =
        functionResponseEvent(
            "resp-a", "inv-2", "user", "parallel.agent_a", "call_1", "pendingTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(
                oldBranchALro, newBranchBRegular, newBranchBResponse, responseOnBranchAInInv2));

    assertThat(matched).hasValue(oldBranchALro);
  }

  @Test
  public void
      findMatchingFunctionCallEvent_duplicateUserResponseInNewerInvocation_doesNotReviveOrClearOlderLro() {
    Event olderLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-1")
            .invocationId("inv-1")
            .author("agent")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event olderSiblingRegular =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-1-reg")
            .invocationId("inv-1")
            .author("agent_b")
            .branch("parallel.agent_b")
            .build();
    Event newerLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-2")
            .invocationId("inv-2")
            .author("agent")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event firstInv2Answer =
        functionResponseEvent("resp-1", "inv-2", "user", null, "call_1", "pendingTool");
    Event duplicateInv2Answer =
        functionResponseEvent("resp-2", "inv-2", "user", null, "call_1", "pendingTool");
    Event explicitInv1Answer =
        functionResponseEvent("resp-3", "inv-1", "user", null, "call_1", "pendingTool");

    // Unscoped lookup stays on inv-2 (never revives inv-1).
    Optional<Event> unscoped =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(
                olderLro, olderSiblingRegular, newerLro, firstInv2Answer, duplicateInv2Answer),
            ImmutableSet.of("call_1"));
    // Explicit inv-1 answer still sees olderLro as unanswered (preferred over olderSiblingRegular).
    Optional<Event> scopedToInv1 =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(
                olderLro,
                olderSiblingRegular,
                newerLro,
                firstInv2Answer,
                duplicateInv2Answer,
                explicitInv1Answer));

    assertThat(unscoped).hasValue(newerLro);
    assertThat(scopedToInv1).hasValue(olderLro);
  }

  @Test
  public void findMatchingFunctionCallEvent_honorsWorkflowNodePathScope() {
    Event nodeALro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-a")
            .invocationId("inv-1")
            .author("node_a")
            .nodeInfo(NodeInfo.builder().path("wf@1/a@1").build())
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event nodeBLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-b")
            .invocationId("inv-1")
            .author("node_b")
            .nodeInfo(NodeInfo.builder().path("wf@1/b@1").build())
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event responseOnNodeA =
        functionResponseEvent("resp-a", "inv-1", "user", null, "call_1", "pendingTool").toBuilder()
            .nodeInfo(NodeInfo.builder().path("wf@1/a@1").build())
            .build();

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(nodeALro, nodeBLro, responseOnNodeA));

    assertThat(matched).hasValue(nodeALro);
  }

  @Test
  public void
      findMatchingFunctionCallEvent_twoTurnsWithRootAndNodePathLros_answersBothDistinctly() {
    Event rootLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-root")
            .invocationId("inv-1")
            .author("root")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event nodeLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-node")
            .invocationId("inv-1")
            .author("node_a")
            .nodeInfo(NodeInfo.builder().path("wf@1/node_a@1").build())
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();

    Event firstMatched =
        Functions.findMatchingFunctionCallEvent(
                ImmutableList.of(rootLro, nodeLro), ImmutableSet.of("call_1"))
            .orElseThrow();
    Event firstAnswer =
        functionResponseEvent(
            "resp-1", "inv-1", "user", firstMatched.branch().orElse(null), "call_1", "pendingTool");
    Event secondMatched =
        Functions.findMatchingFunctionCallEvent(
                ImmutableList.of(rootLro, nodeLro, firstAnswer), ImmutableSet.of("call_1"))
            .orElseThrow();

    assertThat(firstMatched).isEqualTo(nodeLro);
    assertThat(secondMatched).isEqualTo(rootLro);
  }

  @Test
  public void
      findMatchingFunctionCallEvent_newerSubBranchCallBeatsOlderRootCallWhenNeitherIsUnansweredLro() {
    Event olderRootCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-root")
            .invocationId("inv-1")
            .author("root")
            .build();
    Event newerSubCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-sub")
            .invocationId("inv-2")
            .author("sub")
            .branch("parallel.sub")
            .build();
    Event unbranchedUserResponse =
        functionResponseEvent("resp-1", "inv-2", "user", null, "call_1", "echoTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(olderRootCall, newerSubCall, unbranchedUserResponse));

    assertThat(matched).hasValue(newerSubCall);
  }

  @Test
  public void findMatchingFunctionCallEvent_newerSubBranchLroBeatsOlderAbandonedRootLro() {
    Event abandonedRootLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-root")
            .invocationId("inv-1")
            .author("root")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event activeSubLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-sub")
            .invocationId("inv-2")
            .author("sub")
            .branch("parallel.sub")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(abandonedRootLro, activeSubLro), ImmutableSet.of("call_1"));

    assertThat(matched).hasValue(activeSubLro);
  }

  @Test
  public void
      findMatchingFunctionCallEvent_crossInvocationBranchAnswerNotBlockedByOtherBranchInNewInv() {
    Event oldBranchALro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-old-a")
            .invocationId("inv-1")
            .author("agent_a")
            .branch("parallel.agent_a")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event oldBranchARegular =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-old-a-reg")
            .invocationId("inv-1")
            .author("agent_a")
            .branch("parallel.agent_a")
            .build();
    Event newBranchBRegular =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-new-b")
            .invocationId("inv-2")
            .author("agent_b")
            .branch("parallel.agent_b")
            .build();
    Event answerToOldBranchAInInv2 =
        functionResponseEvent(
            "resp-old-a", "inv-2", "user", "parallel.agent_a", "call_1", "pendingTool");
    Event followUpOnInv1BranchA =
        functionResponseEvent(
            "resp-inv1-a", "inv-1", "user", "parallel.agent_a", "call_1", "echoTool");

    // answerToOldBranchAInInv2 must mark oldBranchALro answered despite inv-2's call on branch B,
    // so a follow-up scoped to inv-1/branch A resolves to oldBranchARegular instead of
    // oldBranchALro.
    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(
                oldBranchALro,
                oldBranchARegular,
                newBranchBRegular,
                answerToOldBranchAInInv2,
                followUpOnInv1BranchA));

    assertThat(matched).hasValue(oldBranchARegular);
  }

  @Test
  public void findMatchingFunctionCallEvent_lroAndUnansweredRegularCall_answersBothDistinctly() {
    Event lroCall =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-lro")
            .invocationId("inv-1")
            .author("agent")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event regularCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-reg")
            .invocationId("inv-1")
            .author("agent")
            .build();

    Event firstMatched =
        Functions.findMatchingFunctionCallEvent(
                ImmutableList.of(lroCall, regularCall), ImmutableSet.of("call_1"))
            .orElseThrow();
    Event firstAnswer =
        functionResponseEvent("resp-1", "inv-1", "user", null, "call_1", "pendingTool");
    Event secondMatched =
        Functions.findMatchingFunctionCallEvent(
                ImmutableList.of(lroCall, regularCall, firstAnswer), ImmutableSet.of("call_1"))
            .orElseThrow();

    assertThat(firstMatched).isEqualTo(lroCall);
    assertThat(secondMatched).isEqualTo(regularCall);
  }

  @Test
  public void findMatchingFunctionCallEvent_multiIdLookupDoesNotLeakEarlierInvocationAcrossIds() {
    Event olderLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-old-c1")
            .invocationId("inv-1")
            .author("agent")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event olderFallback =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-old-c1-reg")
            .invocationId("inv-1")
            .author("agent")
            .build();
    Event newerOtherIdCall =
        Event.builder()
            .id("call-new-c2")
            .invocationId("inv-2")
            .author("agent")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("call_2")
                                .name("echoTool")
                                .args(ImmutableMap.of())
                                .build())
                        .build()))
            .build();
    Event answerToOlderLroInInv2 =
        functionResponseEvent("resp-c1", "inv-2", "user", null, "call_1", "pendingTool");
    Event multiResponseInInv1 =
        Event.builder()
            .id("resp-inv1-multi")
            .invocationId("inv-1")
            .author("user")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("call_1")
                                .name("echoTool")
                                .response(ImmutableMap.of("ok", true))
                                .build())
                        .build(),
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("call_2")
                                .name("echoTool")
                                .response(ImmutableMap.of("ok", true))
                                .build())
                        .build()))
            .build();

    // answerToOlderLroInInv2 must mark olderLro answered despite inv-2's unrelated call_2,
    // so a multi-id lookup scoped to inv-1 matches olderFallback rather than olderLro.
    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(
                olderLro,
                olderFallback,
                newerOtherIdCall,
                answerToOlderLroInInv2,
                multiResponseInInv1));

    assertThat(matched).hasValue(olderFallback);
  }

  @Test
  public void findMatchingFunctionCallEvent_ignoresConfirmationRequestResponseForLongRunningCall() {
    Event confirmingLro =
        toolCallsEvent("pendingTool").toBuilder()
            .id("call-a")
            .invocationId("inv-1")
            .author("agent_a")
            .branch("parallel.agent_a")
            .longRunningToolIds(ImmutableSet.of("call_1"))
            .build();
    Event confirmationPlaceholder =
        functionResponseEvent(
                "resp-confirm", "inv-1", "agent_a", "parallel.agent_a", "call_1", "pendingTool")
            .toBuilder()
            .actions(
                EventActions.builder()
                    .requestedToolConfirmations(
                        ImmutableMap.of(
                            "call_1",
                            ToolConfirmation.builder().hint("confirm?").confirmed(false).build()))
                    .build())
            .build();
    Event siblingRegularCall =
        toolCallsEvent("echoTool").toBuilder()
            .id("call-b")
            .invocationId("inv-1")
            .author("agent_b")
            .branch("parallel.agent_b")
            .build();
    Event siblingResponse =
        functionResponseEvent(
            "resp-b", "inv-1", "agent_b", "parallel.agent_b", "call_1", "echoTool");

    Optional<Event> matched =
        Functions.findMatchingFunctionCallEvent(
            ImmutableList.of(
                confirmingLro, confirmationPlaceholder, siblingRegularCall, siblingResponse),
            ImmutableSet.of("call_1"));

    assertThat(matched).hasValue(confirmingLro);
  }

  @Test
  public void handleFunctionCalls_longRunningEmptyWithNoDeltas_returnsEmpty() {
    InvocationContext invocationContext = providerContext();
    BaseTool pendingTool = longRunningTool("lro_tool", ctx -> Single.just(ImmutableMap.of()));

    Event responseEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    assertThat(responseEvent).isNull();
  }

  @Test
  public void handleFunctionCalls_longRunningEmptyWithStateDelta_returnsContentlessEvent() {
    InvocationContext invocationContext =
        providerContext().toBuilder().branch("sub.branch").build();
    invocationContext.session().state().put("old_key", "old_val");
    BaseTool pendingTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.state().put("status", "started");
              ctx.state().remove("old_key");
              return Single.just(ImmutableMap.of());
            });

    Event deltaEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    assertThat(deltaEvent).isNotNull();
    assertThat(deltaEvent.id()).isEqualTo("fixed-uuid");
    assertThat(deltaEvent.timestamp()).isEqualTo(0L);
    assertThat(deltaEvent.invocationId()).isEqualTo(invocationContext.invocationId());
    assertThat(deltaEvent.author()).isEqualTo(invocationContext.agent().name());
    assertThat(deltaEvent.branch()).hasValue("sub.branch");
    assertThat(deltaEvent.content()).isEmpty();
    assertThat(deltaEvent.functionResponses()).isEmpty();
    assertThat(deltaEvent.actions().stateDelta())
        .containsExactly("status", "started", "old_key", State.REMOVED);
  }

  @Test
  public void handleFunctionCalls_longRunningEmptyWithArtifactDeltaOnly_returnsContentlessEvent() {
    InvocationContext invocationContext = providerContext();
    AtomicReference<EventActions> capturedActions = new AtomicReference<>();
    BaseTool pendingTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.eventActions().artifactDelta().put("report.txt", 2);
              capturedActions.set(ctx.eventActions());
              return Single.just(ImmutableMap.of());
            });

    Event deltaEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    // Mutate original actions to verify the emitted event holds defensive copies.
    capturedActions.get().artifactDelta().put("other.txt", 1);

    assertThat(deltaEvent).isNotNull();
    assertThat(deltaEvent.content()).isEmpty();
    assertThat(deltaEvent.actions().artifactDelta()).containsExactly("report.txt", 2);
    assertThat(deltaEvent.actions().deletedArtifactIds()).isEmpty();
  }

  @Test
  public void
      handleFunctionCalls_longRunningEmptyWithDeletedArtifactIdOnly_returnsContentlessEvent() {
    InvocationContext invocationContext = providerContext();
    AtomicReference<EventActions> capturedActions = new AtomicReference<>();
    BaseTool pendingTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.eventActions().deletedArtifactIds().add("stale.txt");
              capturedActions.set(ctx.eventActions());
              return Single.just(ImmutableMap.of());
            });

    Event deltaEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    // Mutate original actions to verify the emitted event holds defensive copies.
    capturedActions.get().deletedArtifactIds().add("other_deleted.txt");

    assertThat(deltaEvent).isNotNull();
    assertThat(deltaEvent.content()).isEmpty();
    assertThat(deltaEvent.actions().artifactDelta()).isEmpty();
    assertThat(deltaEvent.actions().deletedArtifactIds()).containsExactly("stale.txt");
  }

  @Test
  public void handleFunctionCalls_longRunningEmptyWithControlFlowActionsOnly_returnsEmpty() {
    InvocationContext invocationContext = providerContext();
    BaseTool pendingTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.eventActions().setTransferToAgent("other_agent");
              ctx.eventActions().setEscalate(true);
              ctx.eventActions().setSkipSummarization(true);
              ctx.eventActions()
                  .requestedToolConfirmations()
                  .put("call_1", ToolConfirmation.builder().hint("confirm").build());
              return Single.just(ImmutableMap.of());
            });

    Event responseEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    assertThat(responseEvent).isNull();
  }

  @Test
  public void
      handleFunctionCalls_longRunningEmptyWithDataAndControlFlowActions_copiesOnlyDataDeltas() {
    InvocationContext invocationContext = providerContext();
    BaseTool pendingTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.state().put("k", "v");
              ctx.eventActions().setTransferToAgent("other_agent");
              ctx.eventActions().setEscalate(true);
              ctx.eventActions().setSkipSummarization(true);
              ctx.eventActions()
                  .requestedToolConfirmations()
                  .put("call_1", ToolConfirmation.builder().hint("confirm").build());
              return Single.just(ImmutableMap.of());
            });

    Event deltaEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    assertThat(deltaEvent).isNotNull();
    assertThat(deltaEvent.content()).isEmpty();
    assertThat(deltaEvent.actions().stateDelta()).containsExactly("k", "v");
    assertThat(deltaEvent.actions().transferToAgent()).isEmpty();
    assertThat(deltaEvent.actions().escalate()).isEmpty();
    assertThat(deltaEvent.actions().skipSummarization()).isEmpty();
    assertThat(deltaEvent.actions().requestedToolConfirmations()).isEmpty();
  }

  @Test
  public void handleFunctionCalls_parallelEmptyLongRunningCallsWithDeltas_mergesContentlessEvent() {
    InvocationContext invocationContext = providerContext();
    BaseTool lro1 =
        longRunningTool(
            "lro_1",
            ctx -> {
              ctx.state().put("k1", "v1");
              return Single.just(ImmutableMap.of());
            });
    BaseTool lro2 =
        longRunningTool(
            "lro_2",
            ctx -> {
              ctx.state().put("k2", "v2");
              return Single.just(ImmutableMap.of());
            });

    Event mergedEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_1", "lro_2"),
                ImmutableMap.of("lro_1", lro1, "lro_2", lro2))
            .blockingGet();

    assertThat(mergedEvent).isNotNull();
    assertThat(mergedEvent.content()).isEmpty();
    assertThat(mergedEvent.functionResponses()).isEmpty();
    assertThat(mergedEvent.longRunningToolIds()).isEmpty();
    assertThat(mergedEvent.actions().stateDelta()).containsExactly("k1", "v1", "k2", "v2");
  }

  @Test
  public void
      handleFunctionCalls_parallelEmptyLongRunningAndRegularTool_mergesDeltasIntoResponseEvent() {
    InvocationContext invocationContext = providerContext();
    BaseTool lroTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.state().put("lro_flag", true);
              return Single.just(ImmutableMap.of());
            });
    BaseTool regularTool = new SleepingTool("regular_tool", 0L);

    Event mergedEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool", "regular_tool"),
                ImmutableMap.of("lro_tool", lroTool, "regular_tool", regularTool))
            .blockingGet();

    assertThat(mergedEvent).isNotNull();
    assertThat(mergedEvent.functionResponses()).hasSize(1);
    assertThat(mergedEvent.functionResponses().get(0).name()).hasValue("regular_tool");
    assertThat(mergedEvent.functionResponses().get(0).id()).hasValue("call_2");
    assertThat(mergedEvent.actions().stateDelta()).containsExactly("lro_flag", true);
  }

  @Test
  public void handleFunctionCallsLive_longRunningEmptyWithStateDelta_returnsContentlessEvent() {
    InvocationContext invocationContext = providerContext();
    BaseTool pendingTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.state().put("live_key", "saved");
              return Single.just(ImmutableMap.of());
            });

    Event deltaEvent =
        Functions.handleFunctionCallsLive(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    assertThat(deltaEvent).isNotNull();
    assertThat(deltaEvent.content()).isEmpty();
    assertThat(deltaEvent.functionResponses()).isEmpty();
    assertThat(deltaEvent.actions().stateDelta()).containsExactly("live_key", "saved");
  }

  @Test
  public void handleFunctionCalls_longRunningEmpty_preservesDeltasFromAfterToolCallback() {
    LlmAgent afterAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .afterToolCallback((invocationContext, tool, args, toolContext, response) -> {
              toolContext.state().put("after_key", "recorded");
              return Maybe.empty();
            })
            .build();
    BaseTool pendingTool = longRunningTool("lro_tool", ctx -> Single.just(ImmutableMap.of()));

    Event afterDeltaEvent =
        Functions.handleFunctionCalls(
                createInvocationContext(afterAgent),
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool))
            .blockingGet();

    assertThat(afterDeltaEvent).isNotNull();
    assertThat(afterDeltaEvent.content()).isEmpty();
    assertThat(afterDeltaEvent.actions().stateDelta()).containsExactly("after_key", "recorded");
  }

  @Test
  public void handleFunctionCalls_longRunningEmpty_preservesDeltasFromOnToolErrorCallback() {
    LlmAgent errorAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .onToolErrorCallback((invocationContext, tool, args, toolContext, error) -> {
              toolContext.state().put("error_key", "handled");
              return Maybe.just(ImmutableMap.of());
            })
            .build();
    BaseTool failingLro =
        longRunningTool("lro_tool", ctx -> Single.error(new RuntimeException("boom")));

    Event errorDeltaEvent =
        Functions.handleFunctionCalls(
                createInvocationContext(errorAgent),
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", failingLro))
            .blockingGet();

    assertThat(errorDeltaEvent).isNotNull();
    assertThat(errorDeltaEvent.content()).isEmpty();
    assertThat(errorDeltaEvent.actions().stateDelta()).containsExactly("error_key", "handled");
  }

  @Test
  public void handleFunctionCalls_confirmedLongRunningOnResumableInvocation_writesPendingMarker() {
    InvocationContext invocationContext =
        resumableProviderContext().toBuilder().branch("sub.branch").build();

    Event markerEvent =
        handlePendingLro(
            invocationContext,
            ImmutableMap.of("call_1", ToolConfirmation.builder().confirmed(true).build()));

    assertThat(markerEvent).isNotNull();
    assertThat(markerEvent.id()).isEqualTo("fixed-uuid");
    assertThat(markerEvent.timestamp()).isEqualTo(0L);
    assertThat(markerEvent.invocationId()).isEqualTo(invocationContext.invocationId());
    assertThat(markerEvent.author()).isEqualTo(invocationContext.agent().name());
    assertThat(markerEvent.branch()).hasValue("sub.branch");
    assertThat(markerEvent.content()).isEmpty();
    assertThat(markerEvent.functionResponses()).isEmpty();
    assertThat(markerEvent.longRunningToolIds()).hasValue(ImmutableSet.of("call_1"));
    assertThat(markerEvent.actions().stateDelta()).isEmpty();
    assertThat(markerEvent.actions().artifactDelta()).isEmpty();
    assertThat(markerEvent.actions().deletedArtifactIds()).isEmpty();
  }

  @Test
  public void
      handleFunctionCalls_confirmedLongRunningOnNodeRootWithoutResumability_writesPendingMarker() {
    Event markerEvent =
        handlePendingLro(
            nodeRootContextWithoutResumability(),
            ImmutableMap.of("call_1", ToolConfirmation.builder().confirmed(true).build()));

    assertThat(markerEvent).isNotNull();
    assertThat(markerEvent.content()).isEmpty();
    assertThat(markerEvent.functionResponses()).isEmpty();
    assertThat(markerEvent.longRunningToolIds()).hasValue(ImmutableSet.of("call_1"));
  }

  @Test
  public void handleFunctionCalls_confirmedLongRunningOnNonResumableInvocation_writesNoMarker() {
    Event responseEvent =
        handlePendingLro(
            providerContext(),
            ImmutableMap.of("call_1", ToolConfirmation.builder().confirmed(true).build()));

    assertThat(responseEvent).isNull();
  }

  @Test
  public void handleFunctionCalls_rejectedLongRunningConfirmation_writesNoMarker() {
    Event responseEvent =
        handlePendingLro(
            resumableProviderContext(),
            ImmutableMap.of("call_1", ToolConfirmation.builder().confirmed(false).build()));

    assertThat(responseEvent).isNull();
  }

  @Test
  public void handleFunctionCalls_resumableLongRunningWithoutConfirmationOrDeltas_returnsEmpty() {
    Event responseEvent = handlePendingLro(resumableProviderContext(), ImmutableMap.of());

    assertThat(responseEvent).isNull();
  }

  @Test
  public void
      handleFunctionCalls_resumableLongRunningWithDeltasAndNoConfirmation_returnsEventWithoutMarker() {
    InvocationContext invocationContext = resumableProviderContext();
    BaseTool pendingTool =
        longRunningTool(
            "lro_tool",
            ctx -> {
              ctx.state().put("status", "started");
              return Single.just(ImmutableMap.of());
            });

    Event deltaEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                toolCallsEvent("lro_tool"),
                ImmutableMap.of("lro_tool", pendingTool),
                ImmutableMap.of())
            .blockingGet();

    assertThat(deltaEvent).isNotNull();
    assertThat(deltaEvent.content()).isEmpty();
    assertThat(deltaEvent.functionResponses()).isEmpty();
    assertThat(deltaEvent.longRunningToolIds()).isEmpty();
    assertThat(deltaEvent.actions().stateDelta()).containsExactly("status", "started");
  }

  @Test
  public void
      handleFunctionCalls_parallelConfirmedLongRunningCalls_mergesPendingIdsInEncounterOrder() {
    InvocationContext invocationContext =
        resumableProviderContext().toBuilder()
            .runConfig(RunConfig.builder().toolExecutionMode(ToolExecutionMode.PARALLEL).build())
            .build();
    BaseTool lro1 = longRunningTool("lro_1", ctx -> Single.just(ImmutableMap.of()));
    BaseTool lro2 = longRunningTool("lro_2", ctx -> Single.just(ImmutableMap.of()));
    // Encounter order here differs from both sorted and HashSet order.
    Event callEvent =
        createEvent("event").toBuilder()
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("call_second")
                                    .name("lro_1")
                                    .args(ImmutableMap.of())
                                    .build())
                            .build(),
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("call_first")
                                    .name("lro_2")
                                    .args(ImmutableMap.of())
                                    .build())
                            .build())
                    .build())
            .build();
    ToolConfirmation approved = ToolConfirmation.builder().confirmed(true).build();

    Event mergedEvent =
        Functions.handleFunctionCalls(
                invocationContext,
                callEvent,
                ImmutableMap.of("lro_1", lro1, "lro_2", lro2),
                ImmutableMap.of("call_second", approved, "call_first", approved))
            .blockingGet();

    assertThat(mergedEvent).isNotNull();
    assertThat(mergedEvent.content()).isEmpty();
    assertThat(mergedEvent.functionResponses()).isEmpty();
    assertThat(mergedEvent.longRunningToolIds()).isPresent();
    assertThat(mergedEvent.longRunningToolIds().orElseThrow())
        .containsExactly("call_second", "call_first")
        .inOrder();
  }

  private static @Nullable Event handlePendingLro(
      InvocationContext invocationContext, Map<String, ToolConfirmation> toolConfirmations) {
    BaseTool pendingTool = longRunningTool("lro_tool", ctx -> Single.just(ImmutableMap.of()));
    return Functions.handleFunctionCalls(
            invocationContext,
            toolCallsEvent("lro_tool"),
            ImmutableMap.of("lro_tool", pendingTool),
            toolConfirmations)
        .blockingGet();
  }

  private static BaseTool longRunningTool(
      String name, Function<ToolContext, Single<Map<String, Object>>> runner) {
    return new BaseTool(name, "Long-running test tool.", /* isLongRunning= */ true) {
      @Override
      public Optional<FunctionDeclaration> declaration() {
        return Optional.of(FunctionDeclaration.builder().name(name()).build());
      }

      @Override
      public Single<Map<String, Object>> runAsync(
          Map<String, Object> args, ToolContext toolContext) {
        return runner.apply(toolContext);
      }
    };
  }

  /** A context whose clock is fixed at the epoch and whose ids are all {@code fixed-uuid}. */
  private static InvocationContext providerContext() {
    return createInvocationContext(createRootAgent()).toBuilder()
        .instantSource(InstantSource.fixed(Instant.EPOCH))
        .uuidProvider(() -> "fixed-uuid")
        .build();
  }

  private static InvocationContext resumableProviderContext() {
    return providerContext().toBuilder()
        .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
        .build();
  }

  private static InvocationContext nodeRootContextWithoutResumability() {
    AtomicReference<InvocationContext> captured = new AtomicReference<>();
    LlmAgent agent =
        LlmAgent.builder()
            .name("root_agent")
            .beforeAgentCallbackSync(callback -> {
              captured.set(callback.invocationContext());
              return Optional.of(Content.fromParts(Part.fromText("done")));
            })
            .build();
    Runner runner = Runner.builder().app(App.builder().name("app").rootNode(agent).build()).build();
    String sessionId = runner.sessionService().createSession("app", "user").blockingGet().id();
    runner.runAsync("user", sessionId, Content.fromParts(Part.fromText("go"))).blockingSubscribe();
    InvocationContext context = captured.get();
    if (context == null || context.isResumable() || context.nodePath().isEmpty()) {
      throw new IllegalStateException("Expected non-resumable context with a node path");
    }
    return context;
  }

  /** A model event calling each named tool once, with model-assigned call ids. */
  private static Event toolCallsEvent(String... toolNames) {
    ImmutableList.Builder<Part> parts = ImmutableList.builder();
    for (int i = 0; i < toolNames.length; i++) {
      parts.add(
          Part.builder()
              .functionCall(
                  FunctionCall.builder()
                      .id("call_" + (i + 1))
                      .name(toolNames[i])
                      .args(ImmutableMap.of())
                      .build())
              .build());
    }
    return createEvent("event").toBuilder()
        .content(Content.builder().role("model").parts(parts.build()).build())
        .build();
  }
}
