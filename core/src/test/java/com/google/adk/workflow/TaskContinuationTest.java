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

package com.google.adk.workflow;

import static com.google.adk.testing.ResumabilityTestUtils.pendingFunctionTool;
import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.adk.testing.WorkflowTestNodes.dispatcher;
import static com.google.adk.testing.WorkflowTestNodes.emitter;
import static com.google.adk.testing.WorkflowTestNodes.workflow;
import static com.google.adk.workflow.WorkflowResumeTesting.START;
import static com.google.adk.workflow.WorkflowResumeTesting.answer;
import static com.google.adk.workflow.WorkflowResumeTesting.captureInput;
import static com.google.adk.workflow.WorkflowResumeTesting.go;
import static com.google.adk.workflow.WorkflowResumeTesting.longRunningAsk;
import static com.google.adk.workflow.WorkflowResumeTesting.lookalikeFinishTask;
import static com.google.adk.workflow.WorkflowResumeTesting.outputEventAt;
import static com.google.adk.workflow.WorkflowResumeTesting.pathOf;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.EventCompaction;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.summarizer.BaseEventSummarizer;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestNode;
import com.google.adk.tools.BaseTool;
import com.google.adk.workflow.WorkflowResumeTesting.WorkflowSession;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class TaskContinuationTest {
  @Test
  public void waitingTaskNode_continuesWithThePlainReplyInItsInvocation() {
    assertWaitingTaskNodeContinuesWithThePlainReply(/* resumable= */ true);
  }

  @Test
  public void waitingTaskNodeWithoutResumability_continuesWithThePlainReplyInItsInvocation() {
    assertWaitingTaskNodeContinuesWithThePlainReply(/* resumable= */ false);
  }

  private static void assertWaitingTaskNodeContinuesWithThePlainReply(boolean resumable) {
    TestLlm model =
        TestLlm.create(createTextLlmResponse("Which date?"), finishTask("Booked for Tuesday."));
    LlmAgent task = task("task", model);
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, task), new Edge(task, captureInput("after"))), resumable);
    ImmutableList<Event> first = session.turn(go());

    ImmutableList<Event> second = session.turn(userText("Tuesday"));

    assertThat(model.getLastRequest().contents()).contains(userText("Tuesday"));
    assertThat(outputEventAt(second, "wf@1/after@1").output())
        .hasValue(ImmutableMap.of("received", ImmutableMap.of("result", "Booked for Tuesday.")));
    assertThat(second.get(0).invocationId()).isEqualTo(first.get(0).invocationId());
    Event reply =
        session.storedEvents().stream()
            .filter(event -> event.content().filter(userText("Tuesday")::equals).isPresent())
            .collect(onlyElement());
    assertThat(reply.isolationScope()).hasValue("wf@1/task@1");
  }

  @Test
  public void waitingTaskNode_takesAReplyThatNamesItsInvocation() {
    TestLlm model =
        TestLlm.create(createTextLlmResponse("Which date?"), finishTask("Booked for Tuesday."));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task("task", model))));
    String invocationId = session.turn(go()).get(0).invocationId();

    var unused = session.resume(invocationId, userText("Tuesday"));

    assertThat(model.getLastRequest().contents()).contains(userText("Tuesday"));
    assertThat(session.invocationIds()).containsExactly(invocationId);
  }

  @Test
  public void afterTheTaskFinishes_aNewMessageStartsAFreshInvocation() {
    TestLlm model =
        TestLlm.create(
            createTextLlmResponse("Which date?"),
            finishTask("Booked."),
            createTextLlmResponse("What now?"));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task("task", model))));
    session.advance(go());
    session.advance(userText("Tuesday"));

    session.advance(userText("Something else"));

    assertThat(session.invocationIds()).hasSize(2);
    Event message =
        session.storedEvents().stream()
            .filter(event -> event.content().filter(userText("Something else")::equals).isPresent())
            .collect(onlyElement());
    assertThat(message.isolationScope()).isEmpty();
  }

  @Test
  public void taskNodePausingAgainInALaterInvocation_takesTheNextReplyThere() {
    TestLlm model =
        TestLlm.create(
            createTextLlmResponse("Which date?"),
            finishTask("Booked."),
            createTextLlmResponse("Which date this time?"),
            finishTask("Booked again."));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task("task", model))));
    session.advance(go());
    session.advance(userText("Tuesday"));
    ImmutableList<Event> third = session.turn(userText("Book another"));

    ImmutableList<Event> fourth = session.turn(userText("Friday"));

    assertThat(fourth.get(0).invocationId()).isEqualTo(third.get(0).invocationId());
    assertThat(session.invocationIds()).hasSize(2);
  }

  @Test
  public void failedTaskNode_doesNotTakeLaterMessages() {
    LlmAgent task = task("task", TestLlm.create(null, new IllegalStateException("model down")));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task)));
    var unused = session.failingTurn(go());

    var unusedAgain = session.failingTurn(userText("Try again"));

    assertThat(session.invocationIds()).hasSize(2);
  }

  @Test
  public void taskNodeThatWaitsAfterARetriedError_takesTheNextReply() {
    AtomicInteger calls = new AtomicInteger();
    TestLlm model =
        new TestLlm(() ->
            calls.getAndIncrement() == 0
                ? Flowable.error(new IllegalStateException("model down"))
                : Flowable.just(createTextLlmResponse("Which date?")));
    LlmAgent task =
        new LlmAgent(LlmAgent.builder().name("task").model(model).mode(AgentMode.TASK)) {
          @Override
          public NodeConfig config() {
            return NodeConfig.builder()
                .retryConfig(
                    RetryConfig.builder().maxAttempts(2).initialDelay(Duration.ZERO).build())
                .build();
          }
        };
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task)));
    session.advance(go());

    session.advance(userText("Tuesday"));

    assertThat(session.invocationIds()).hasSize(1);
  }

  @Test
  public void taskNodeWhoseModelReturnsAnEmptyResponse_takesTheNextReply() {
    TestLlm model =
        TestLlm.create(
            LlmResponse.create(GenerateContentResponse.builder().build()),
            createTextLlmResponse("Which date?"));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task("task", model))));
    session.advance(go());

    session.advance(userText("Tuesday"));

    assertThat(session.invocationIds()).hasSize(1);
  }

  @Test
  public void taskNodeWhoseModelReturnsAnErrorCode_takesTheNextReply() {
    TestLlm model =
        TestLlm.create(
            LlmResponse.builder()
                .errorCode(new FinishReason(FinishReason.Known.SAFETY))
                .errorMessage("blocked")
                .build(),
            createTextLlmResponse("Which date?"));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task("task", model))));
    session.advance(go());

    session.advance(userText("Tuesday"));

    assertThat(session.invocationIds()).hasSize(1);
  }

  @Test
  public void waitingDelegatedTask_continuesWithThePlainReply() {
    assertWaitingDelegatedTaskContinuesWithThePlainReply(/* resumable= */ true);
  }

  @Test
  public void waitingDelegatedTaskWithoutResumability_continuesWithThePlainReply() {
    assertWaitingDelegatedTaskContinuesWithThePlainReply(/* resumable= */ false);
  }

  private static void assertWaitingDelegatedTaskContinuesWithThePlainReply(boolean resumable) {
    TestLlm workerModel =
        TestLlm.create(createTextLlmResponse("Which day?"), finishTask("Booked for Friday."));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "Book.")),
            createTextLlmResponse("Done!"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(task("worker", workerModel))
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, coordinator)), resumable);
    session.advance(go());

    session.advance(userText("Friday"));

    assertThat(workerModel.getLastRequest().contents()).contains(userText("Friday"));
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void delegatedTaskThatHandedOff_doesNotTakeLaterMessages() {
    TestLlm otherModel =
        TestLlm.create(createTextLlmResponse("Other here."), createTextLlmResponse("Other again."));
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "x1", "transfer_to_agent", ImmutableMap.of("agent_name", "other"))))
            .mode(AgentMode.TASK)
            .subAgents(
                LlmAgent.builder().name("other").model(otherModel).mode(AgentMode.CHAT).build())
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "Help.")),
            createTextLlmResponse("Done!"),
            createTextLlmResponse("Hi again."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(worker)
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    session.advance(userText("Thanks"));

    // The target answered, so the delegation was answered and the reply starts a new turn.
    assertThat(session.invocationIds()).hasSize(2);
    assertThat(model.getLastRequest().contents()).contains(userText("Thanks"));
    assertThat(otherModel.getRequests()).hasSize(1);
  }

  @Test
  public void nodeInACallerPickedScope_doesNotTakeLaterMessages() {
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        emitter("child", "C"),
                        input,
                        RunNodeConfig.builder().overrideIsolationScope("picked").build())
                    .toFlowable());
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, caller)));
    session.advance(go());

    session.advance(userText("Again"));

    assertThat(session.invocationIds()).hasSize(2);
  }

  @Test
  public void taskInACallerPickedScope_takesTheReplyWhenItPausesInALaterInvocation() {
    TestLlm model =
        TestLlm.create(
            finishTask("Booked Tokyo."),
            createTextLlmResponse("Which Paris hotel?"),
            finishTask("Booked Paris."));
    LlmAgent intake = task("intake", model);
    Node driver =
        dispatcher(
            "driver",
            (ctx, input) ->
                ctx.runNode(
                        intake,
                        "Book a hotel.",
                        RunNodeConfig.builder()
                            .overrideIsolationScope("intake_scope")
                            .raiseOnWait(true)
                            .build())
                    .toFlowable());
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, driver)));
    session.advance(userText("Tokyo"));
    ImmutableList<Event> asked = session.turn(userText("Paris"));

    ImmutableList<Event> reply = session.turn(userText("Ritz"));

    // As in Python, any scoped run that waits on the user takes the reply, not only a task node's.
    assertThat(reply.get(0).invocationId()).isEqualTo(asked.get(0).invocationId());
    Event userEvent =
        session.storedEvents().stream()
            .filter(event -> event.author().equals("user"))
            .reduce((first, second) -> second)
            .orElseThrow();
    assertThat(userEvent.isolationScope()).hasValue("intake_scope");
    assertThat(model.getRequests()).hasSize(3);
  }

  @Test
  public void chatAgentInACallerPickedScope_takesTheNextMessage() {
    TestLlm model = TestLlm.create(createTextLlmResponse("Hi!"), createTextLlmResponse("Sure."));
    LlmAgent chat = LlmAgent.builder().name("chat").model(model).mode(AgentMode.CHAT).build();
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        chat,
                        input,
                        RunNodeConfig.builder().overrideIsolationScope("picked").build())
                    .toFlowable());
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, caller)));
    session.advance(go());

    session.advance(userText("Again"));

    // As in Python, a plain reply does not end the run, so it takes the next message.
    assertThat(model.getLastRequest().contents()).contains(userText("Again"));
    assertThat(session.invocationIds()).hasSize(1);
    Event message =
        session.storedEvents().stream()
            .filter(event -> event.content().filter(userText("Again")::equals).isPresent())
            .collect(onlyElement());
    assertThat(message.isolationScope()).hasValue("picked");
  }

  @Test
  public void longRunningCallInACallerPickedScope_takesAPlainReplyAndKeepsWaiting() {
    AtomicInteger afterRuns = new AtomicInteger();
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        longRunningAsk("asker", "ask_1"),
                        input,
                        RunNodeConfig.builder().overrideIsolationScope("picked").build())
                    .toFlowable());
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, caller), new Edge(caller, countingNode("after", afterRuns))));
    session.advance(go());

    session.advance(userText("Any news?"));

    // As in Python, the reply joins the waiting run, which still waits on its call's answer.
    assertThat(session.invocationIds()).hasSize(1);
    assertThat(afterRuns.get()).isEqualTo(0);
    Event message =
        session.storedEvents().stream()
            .filter(event -> event.content().filter(userText("Any news?")::equals).isPresent())
            .collect(onlyElement());
    assertThat(message.isolationScope()).hasValue("picked");
  }

  @Test
  public void runThatWaitsAfterAnOutputInItsScope_takesTheNextMessage() {
    Event message =
        messageAfter(
            Event.builder()
                .id("e1")
                .invocationId("inv_1")
                .author("step_1")
                .isolationScope("shared")
                .output("step_1 done")
                .build(),
            Event.builder()
                .id("e2")
                .invocationId("inv_1")
                .author("step_2")
                .isolationScope("shared")
                .longRunningToolIds(ImmutableSet.of("lro_1"))
                .build());

    // As in Python, a run that ended with an output takes messages again once it waits again.
    assertThat(message.isolationScope()).hasValue("shared");
    assertThat(message.invocationId()).isEqualTo("inv_1");
  }

  @Test
  public void runWaitingInAnEarlierInvocation_takesTheMessageWhenALaterRunInItsScopeEnds() {
    Event message =
        messageAfter(
            Event.builder()
                .id("e1")
                .invocationId("inv_1")
                .author("step")
                .isolationScope("shared")
                .content(WorkflowResumeTesting.modelText("Which date?"))
                .nodeInfo(NodeInfo.builder().path("wf@1/step@1").build())
                .build(),
            Event.builder()
                .id("e2")
                .invocationId("inv_2")
                .author("step")
                .isolationScope("shared")
                .output("done")
                .build());

    // As in Python, a run's end closes only that run, not earlier ones in the same scope.
    assertThat(message.isolationScope()).hasValue("shared");
    assertThat(message.invocationId()).isEqualTo("inv_1");
  }

  @Test
  public void runThatEndedWithARouteOrAMessageAsOutput_doesNotTakeTheNextMessage() {
    Event asked =
        Event.builder()
            .id("e1")
            .invocationId("inv_1")
            .author("writer")
            .isolationScope("shared")
            .content(WorkflowResumeTesting.modelText("Which date?"))
            .nodeInfo(NodeInfo.builder().path("wf@1/writer@1").build())
            .build();
    Event routed =
        Event.builder()
            .id("e2")
            .invocationId("inv_1")
            .author("writer")
            .isolationScope("shared")
            .actions(EventActions.builder().route(ImmutableList.of(new Route.Tag("next"))).build())
            .nodeInfo(NodeInfo.builder().path("wf@1/writer@1").build())
            .build();
    Event messageAsOutput =
        Event.builder()
            .id("e2")
            .invocationId("inv_1")
            .author("writer")
            .isolationScope("shared")
            .content(WorkflowResumeTesting.modelText("Summary."))
            .nodeInfo(NodeInfo.builder().path("wf@1/writer@1").messageAsOutput(true).build())
            .build();

    // As in Python, a route or a message used as output ends a run that waited before it.
    assertThat(messageAfter(asked).isolationScope()).hasValue("shared");
    assertThat(messageAfter(asked, routed).isolationScope()).isEmpty();
    assertThat(messageAfter(asked, messageAsOutput).isolationScope()).isEmpty();
  }

  @Test
  public void runUnderACallerThatFailedOrWaitsAgain_takesTheNextMessage() {
    Event asked =
        Event.builder()
            .id("e1")
            .invocationId("inv_1")
            .author("task")
            .isolationScope("shared")
            .content(WorkflowResumeTesting.modelText("Which date?"))
            .nodeInfo(NodeInfo.builder().path("wf@1/caller@1/task@1").build())
            .build();
    NodeInfo caller = NodeInfo.builder().path("wf@1/caller@1").build();
    Event failed =
        Event.builder()
            .id("e2")
            .invocationId("inv_1")
            .author("caller")
            .errorCode(new FinishReason("IllegalStateException"))
            .nodeInfo(caller)
            .build();
    Event routed =
        Event.builder()
            .id("e2")
            .invocationId("inv_1")
            .author("caller")
            .actions(EventActions.builder().route(ImmutableList.of(new Route.Tag("next"))).build())
            .nodeInfo(caller)
            .build();
    Event waits =
        Event.builder()
            .id("e3")
            .invocationId("inv_1")
            .author("caller")
            .longRunningToolIds(ImmutableSet.of("lro_1"))
            .nodeInfo(caller)
            .build();

    // A caller that a retry or a resume runs again, or that waits again, has not ended.
    assertThat(messageAfter(asked, failed).invocationId()).isEqualTo("inv_1");
    assertThat(messageAfter(asked, routed, waits).invocationId()).isEqualTo("inv_1");
  }

  @Test
  public void taskUnderACallerThatEnded_doesNotTakeLaterMessages() {
    TestLlm model =
        TestLlm.create(createTextLlmResponse("Which date?"), createTextLlmResponse("Which date?"));
    LlmAgent intake = task("intake", model);
    AtomicInteger afterRuns = new AtomicInteger();
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(intake, "Book a hotel.")
                    .ignoreElement()
                    .andThen(Flowable.just("done")));
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, caller), new Edge(caller, countingNode("after", afterRuns))));
    session.advance(go());

    session.advance(userText("Tuesday"));

    // Unlike Python, the caller's output ended the task's run, so a new invocation starts.
    assertThat(session.invocationIds()).hasSize(2);
    assertThat(afterRuns.get()).isEqualTo(2);
  }

  @Test
  public void chatAgentUnderACallerThatEnded_doesNotTakeLaterMessages() {
    TestLlm model = TestLlm.create(createTextLlmResponse("Hi!"), createTextLlmResponse("Sure."));
    LlmAgent chat = LlmAgent.builder().name("chat").model(model).mode(AgentMode.CHAT).build();
    AtomicInteger afterRuns = new AtomicInteger();
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        chat,
                        input,
                        RunNodeConfig.builder().overrideIsolationScope("picked").build())
                    .ignoreElement()
                    .andThen(Flowable.just("done")));
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, caller), new Edge(caller, countingNode("after", afterRuns))));
    session.advance(go());

    session.advance(userText("Again"));

    // The chat run ended with its caller's output, so the message starts a new invocation.
    assertThat(session.invocationIds()).hasSize(2);
    assertThat(afterRuns.get()).isEqualTo(2);
  }

  @Test
  public void plainNoteInACallerPickedScope_doesNotTakeLaterMessages() {
    AtomicInteger afterRuns = new AtomicInteger();
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        new TestNode("child", (childCtx, childInput) -> Flowable.just(noteEvent())),
                        input,
                        RunNodeConfig.builder().overrideIsolationScope("picked").build())
                    .ignoreElement()
                    .<Object>toFlowable());
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, caller), new Edge(caller, countingNode("after", afterRuns))));
    session.advance(go());

    session.advance(userText("Again"));

    // Unlike Python, a note from a node that is not an agent leaves nothing waiting on the user.
    assertThat(session.invocationIds()).hasSize(2);
    assertThat(afterRuns.get()).isEqualTo(2);
  }

  @Test
  public void plainNoteUnderANodeRootThatIsNotAWorkflow_doesNotTakeLaterMessages() {
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        new TestNode("child", (childCtx, childInput) -> Flowable.just(noteEvent())),
                        input,
                        RunNodeConfig.builder().overrideIsolationScope("picked").build())
                    .ignoreElement()
                    .<Object>toFlowable());
    WorkflowSession session = new WorkflowSession(caller);
    session.advance(go());

    session.advance(userText("Again"));

    // Without a workflow, a node writes as itself, so its note does not pass for an agent's reply.
    assertThat(session.invocationIds()).hasSize(2);
  }

  @Test
  public void chatAgentUnderANodeRootThatIsNotAWorkflow_doesNotTakeTheNextMessage() {
    TestLlm model = TestLlm.create(createTextLlmResponse("Hi!"), createTextLlmResponse("Sure."));
    LlmAgent chat = LlmAgent.builder().name("chat").model(model).mode(AgentMode.CHAT).build();
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        chat,
                        input,
                        RunNodeConfig.builder().overrideIsolationScope("picked").build())
                    .toFlowable());
    WorkflowSession session = new WorkflowSession(caller);
    session.advance(go());

    session.advance(userText("Again"));

    // Without a workflow, an agent's reply looks like a node's note, so the run does not wait.
    assertThat(session.invocationIds()).hasSize(2);
    Event message =
        session.storedEvents().stream()
            .filter(event -> event.content().filter(userText("Again")::equals).isPresent())
            .collect(onlyElement());
    assertThat(message.isolationScope()).isEmpty();
  }

  @Test
  public void runThatWaitedThenWroteANote_doesNotTakeTheNextMessage() {
    Event asked =
        Event.builder()
            .id("e1")
            .invocationId("inv_1")
            .author("asker")
            .isolationScope("shared")
            .content(WorkflowResumeTesting.modelText("Which date?"))
            .nodeInfo(NodeInfo.builder().path("wf@1/asker@1").build())
            .build();
    Event note =
        Event.builder()
            .id("e2")
            .invocationId("inv_1")
            .author("wf")
            .isolationScope("shared")
            .content(WorkflowResumeTesting.modelText("Noted."))
            .nodeInfo(NodeInfo.builder().path("wf@1/logger@1").build())
            .build();

    // A run waits only while its latest event does, so a later note in it stops the wait.
    assertThat(messageAfter(asked).invocationId()).isEqualTo("inv_1");
    Event message = messageAfter(asked, note);
    assertThat(message.invocationId()).isNotEqualTo("inv_1");
    assertThat(message.isolationScope()).isEmpty();
  }

  @Test
  public void nodeWhoseScopeIsItsRunId_doesNotTakeLaterMessages() {
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        emitter("child", "C"),
                        input,
                        RunNodeConfig.builder().runId("r1").overrideIsolationScope("r1").build())
                    .toFlowable());
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, caller)));
    session.advance(go());

    session.advance(userText("Again"));

    assertThat(session.invocationIds()).hasSize(2);
  }

  @Test
  public void replyToAWaitingTask_doesNotRunASiblingChatAgentAgain() {
    TestLlm chatModel = TestLlm.create(createTextLlmResponse("Hi!"), createTextLlmResponse("x"));
    LlmAgent chat = LlmAgent.builder().name("chat").model(chatModel).mode(AgentMode.CHAT).build();
    LlmAgent task =
        task("task", TestLlm.create(createTextLlmResponse("Which date?"), finishTask("Booked.")));
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, task), new Edge(START, chat)));
    session.advance(go());

    session.advance(userText("Tuesday"));

    assertThat(chatModel.getRequests()).hasSize(1);
  }

  @Test
  public void failedDelegatedTask_letsTheCoordinatorAnswerLaterMessages() {
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "Book.")),
            createTextLlmResponse("Sorry, try again."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(
                task("worker", TestLlm.create(null, new IllegalStateException("model down"))))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    var unused = session.failingTurn(go());

    session.advance(userText("again"));

    // The failed task ended, so the coordinator answers instead of waiting on it.
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void failedDelegatedTaskWithACompactionSummaryInItsScope_letsTheCoordinatorAnswer() {
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "Book.")),
            createTextLlmResponse("Sorry, try again."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(
                task("worker", TestLlm.create(null, new IllegalStateException("model down"))))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    var unused = session.failingTurn(go());
    // A summary carries an invocation ID of its own, so it must not read as the task waiting.
    session.store(
        Event.builder()
            .id("summary")
            .invocationId("summary_invocation")
            .author("user")
            .isolationScope("t1")
            .actions(
                EventActions.builder()
                    .compaction(
                        EventCompaction.builder()
                            .startTimestamp(0L)
                            .endTimestamp(1L)
                            .compactedContent(Content.fromParts(Part.fromText("Summary.")))
                            .build())
                    .build())
            .build());

    session.advance(userText("again"));

    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void coordinatorInALaterInvocation_waitsOnItsTaskThatWaitsInAnEarlierOne() {
    TestLlm workerModel =
        TestLlm.create(createTextLlmResponse("Which day?"), createTextLlmResponse("unused"));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "Book.")),
            createTextLlmResponse("unused"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(task("worker", workerModel))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    var unused = session.resume("later_invocation", userText("Anything else?"));

    // The coordinator ran in the later invocation, but its task waits in the first one.
    assertThat(session.invocationIds()).contains("later_invocation");
    assertThat(workerModel.getRequests()).hasSize(1);
    assertThat(model.getRequests()).hasSize(1);
  }

  @Test
  public void singleTurnToolsLookalikeFinishTask_leavesTheDelegatedTaskWaiting() {
    BaseTool lookalike = lookalikeFinishTask();
    // The helper runs in the task's call-ID scope, but it is not the task.
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("f1", "finish_task", ImmutableMap.of()),
                    createTextLlmResponse("Helped.")))
            .mode(AgentMode.SINGLE_TURN)
            .tools(lookalike)
            .build();
    TestLlm workerModel =
        TestLlm.create(
            createFunctionCallLlmResponse("h1", "helper", ImmutableMap.of("request", "help")),
            createTextLlmResponse("Which day?"),
            createTextLlmResponse("Which time?"));
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .model(workerModel)
            .mode(AgentMode.TASK)
            .subAgents(helper)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "t1", "worker", ImmutableMap.of("request", "Book.")),
                    createTextLlmResponse("Done.")))
            .mode(AgentMode.CHAT)
            .subAgents(worker)
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    session.advance(userText("Tuesday"));

    // The helper's lookalike did not end the task, so the reply continues it.
    assertThat(session.storedEvents().stream().filter(LlmAgent::finishesTask)).isEmpty();
    assertThat(session.invocationIds()).hasSize(1);
    assertThat(workerModel.getLastRequest().contents()).contains(userText("Tuesday"));
  }

  @Test
  public void resumingAnInvocationWhoseDelegatedTaskFailed_runsTheTaskAgain() {
    AtomicInteger workerCalls = new AtomicInteger();
    TestLlm workerModel =
        new TestLlm(() ->
            workerCalls.incrementAndGet() == 1
                ? Flowable.error(new IllegalStateException("model down"))
                : Flowable.just(finishTask("Booked.")));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "t1", "worker", ImmutableMap.of("request", "Book.")),
                    createTextLlmResponse("Done.")))
            .mode(AgentMode.CHAT)
            .subAgents(task("worker", workerModel))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    var unused = session.failingTurn(go());
    String invocationId = session.storedEvents().get(0).invocationId();

    ImmutableList<Event> resumed = session.resume(invocationId);

    // Resuming the failed invocation retries the task rather than reporting its failure.
    assertThat(workerCalls.get()).isEqualTo(2);
    assertThat(resumed.stream().map(Event::stringifyContent)).contains("Done.");
  }

  @Test
  public void transferTargetsLookalikeFinishTask_leavesTheTaskNodeWaitingForTheReply() {
    BaseTool lookalike = lookalikeFinishTask();
    TestLlm otherModel =
        TestLlm.create(
            createFunctionCallLlmResponse("f1", "finish_task", ImmutableMap.of()),
            createTextLlmResponse("Which day?"),
            createTextLlmResponse("Tuesday it is."));
    LlmAgent other = LlmAgent.builder().name("other").model(otherModel).tools(lookalike).build();
    TestLlm taskModel =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "x1", "transfer_to_agent", ImmutableMap.of("agent_name", "other")),
            finishTask("Booked."));
    LlmAgent task =
        LlmAgent.builder()
            .name("task")
            .model(taskModel)
            .mode(AgentMode.TASK)
            .subAgents(other)
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task)));
    session.advance(go());

    session.advance(userText("Tuesday"));

    // The lookalike did not end the task, so the reply continues it in its invocation, where
    // the agent it handed off to answers.
    assertThat(session.invocationIds()).hasSize(1);
    assertThat(otherModel.getLastRequest().contents()).contains(userText("Tuesday"));
  }

  @Test
  public void userSentFinishTaskResponse_doesNotEndTheWaitingTask() {
    TestLlm model =
        TestLlm.create(
            createTextLlmResponse("Which day?"),
            createTextLlmResponse("That is not a day."),
            createTextLlmResponse("Which time?"));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task("task", model))));
    session.advance(go());
    session.advance(
        Content.builder()
            .role("user")
            .parts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .name("finish_task")
                            .response(ImmutableMap.of("result", "Task completed.")))
                    .build())
            .build());

    session.advance(userText("Tuesday"));

    assertThat(session.invocationIds()).hasSize(1);
  }

  @Test
  public void responseWithoutACallId_continuesTheWaitingTask() {
    TestLlm model =
        TestLlm.create(createTextLlmResponse("Which day?"), createTextLlmResponse("Got it."));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task("task", model))));
    session.advance(go());

    session.advance(
        Content.builder()
            .role("user")
            .parts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .name("pick_day")
                            .response(ImmutableMap.of("day", "Tuesday")))
                    .build())
            .build());

    // A response that answers no call reaches the task as its reply, but not its model.
    assertThat(model.getRequests()).hasSize(2);
    assertThat(session.invocationIds()).hasSize(1);
    assertThat(
            model.getRequests().get(1).contents().stream()
                .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                .filter(part -> part.functionResponse().isPresent()))
        .isEmpty();
  }

  @Test
  public void replyToADelegatedTask_reachesItWhileTheCoordinatorsOtherCallIsOpen() {
    TestLlm workerModel =
        TestLlm.create(createTextLlmResponse("Which day?"), finishTask("Booked."));
    Content callAndDelegate =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("p1")
                            .name("pendingTool")
                            .args(ImmutableMap.of("message", "approve?")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build())
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(
                TestLlm.create(createLlmResponse(callAndDelegate), createTextLlmResponse("Done.")))
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .subAgents(task("worker", workerModel))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    var unused = session.turn(userText("Friday"));
    int workerCallsWhileWaiting = workerModel.getRequests().size();
    ImmutableList<Event> answered =
        session.turn(answer("p1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // The task gets the reply while the coordinator still waits on p1.
    assertThat(workerCallsWhileWaiting).isEqualTo(2);
    assertThat(workerModel.getRequests()).hasSize(2);
    assertThat(workerModel.getLastRequest().contents()).contains(userText("Friday"));
    assertThat(answered.stream().map(Event::stringifyContent)).contains("Done.");
  }

  @Test
  public void waitingTaskNode_keepsOtherNodesFromStarting() {
    AtomicInteger otherRuns = new AtomicInteger();
    // The gate ends only once the task waits on its question.
    Node gate = gateAfterWait("gate", "task", "Which date?", "G");
    Workflow workflow =
        workflow(
            new Edge(START, askingTask()),
            new Edge(START, gate),
            new Edge(gate, countingNode("other", otherRuns)));

    assertOtherNodeStartsOnlyOnceTheTaskIsAnswered(workflow, /* resumable= */ true, otherRuns);
  }

  @Test
  public void waitingTaskNodeWithoutResumability_keepsOtherNodesFromStarting() {
    AtomicInteger otherRuns = new AtomicInteger();
    // Without checkpoints to wait for, one node at a time queues the other node behind the task.
    Workflow workflow =
        Workflow.builder()
            .name("wf")
            .maxConcurrency(1)
            .edges(new Edge(START, askingTask()), new Edge(START, countingNode("other", otherRuns)))
            .build();

    assertOtherNodeStartsOnlyOnceTheTaskIsAnswered(workflow, /* resumable= */ false, otherRuns);
  }

  private static void assertOtherNodeStartsOnlyOnceTheTaskIsAnswered(
      Workflow workflow, boolean resumable, AtomicInteger otherRuns) {
    WorkflowSession session = new WorkflowSession(workflow, resumable);

    session.advance(go());
    int otherRunsWhileTaskWaited = otherRuns.get();
    session.advance(userText("Tuesday"));

    // As in Python, the other node starts only once the task is answered.
    assertThat(otherRunsWhileTaskWaited).isEqualTo(0);
    assertThat(otherRuns.get()).isEqualTo(1);
  }

  @Test
  public void replyToATaskWhileAnotherTaskWaits_reachesItsTaskAsInPython() {
    CountDownLatch t2Started = new CountDownLatch(1);
    TestLlm t1Model =
        TestLlm.create(createTextLlmResponse("T1 asks?"), createTextLlmResponse("T1 again?"));
    // t1 asks only once t2 has started, so both tasks run and ask in turn 1.
    LlmAgent t1 =
        LlmAgent.builder()
            .name("t1")
            .model(t1Model)
            .mode(AgentMode.TASK)
            .beforeModelCallback((callbackContext, request) ->
                Completable.fromAction(() -> awaitOrFail(t2Started))
                    .andThen(Maybe.<LlmResponse>empty()))
            .build();
    TestLlm t2Model = TestLlm.create(createTextLlmResponse("T2 asks?"), finishTask("Booked."));
    // t2 asks only after t1 has, so the reply goes to t2.
    LlmAgent t2 =
        LlmAgent.builder()
            .name("t2")
            .model(t2Model)
            .mode(AgentMode.TASK)
            .beforeModelCallback((callbackContext, request) -> {
              t2Started.countDown();
              return Flowable.interval(5, TimeUnit.MILLISECONDS)
                  .filter(unused ->
                      taskWaitRecorded(
                          callbackContext.invocationContext().session(), "t1", "T1 asks?"))
                  .take(1)
                  .timeout(10, TimeUnit.SECONDS)
                  .ignoreElements()
                  .andThen(Maybe.<LlmResponse>empty());
            })
            .build();
    Node a = emitter("a", "A");
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, t1), new Edge(START, a), new Edge(a, t2)));
    session.advance(go());

    session.advance(userText("Tuesday"));
    int t1RequestsAfterFirstReply = t1Model.getRequests().size();
    session.advance(userText("Friday"));

    // As in Python ADK, t2 asked last, so it takes the first reply; the next one goes to t1.
    assertThat(t2Model.getRequests()).hasSize(2);
    assertThat(t2Model.getLastRequest().contents()).contains(userText("Tuesday"));
    assertThat(t1RequestsAfterFirstReply).isEqualTo(1);
    assertThat(t1Model.getLastRequest().contents()).contains(userText("Friday"));
  }

  @Test
  public void answerToANodeBehindAPlainNodeWhileATaskWaits_reachesThatNode() {
    CountDownLatch t2CalledModel = new CountDownLatch(1);
    LlmAgent task =
        LlmAgent.builder()
            .name("task")
            .model(TestLlm.create(createTextLlmResponse("Which date?")))
            .mode(AgentMode.TASK)
            // Calls its model only once t2 has, so t2 starts before the task waits.
            .beforeModelCallback((ctx, req) ->
                Completable.fromAction(() -> awaitOrFail(t2CalledModel))
                    .andThen(Maybe.<LlmResponse>empty()))
            .build();
    TestLlm t2Model =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "ask_1", "pendingTool", ImmutableMap.of("message", "approve?")),
            createTextLlmResponse("T2 got it."));
    LlmAgent t2 =
        LlmAgent.builder()
            .name("t2")
            .model(t2Model)
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool())
            .beforeModelCallback((ctx, req) -> {
              t2CalledModel.countDown();
              return Maybe.empty();
            })
            .build();
    Node g = emitter("g", "G");
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, task), new Edge(START, g), new Edge(g, t2)));
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // The task only replayed its wait in turn 2, so the answer still reaches t2, as in Python.
    assertThat(t2Model.getRequests()).hasSize(2);
  }

  @Test
  public void answerToAnotherNodeWhileATaskWaits_keepsANestedOpenCallWaiting() {
    LlmAgent task = task("task", TestLlm.create(createTextLlmResponse("Which date?")));
    Node sub = workflow("sub", new Edge(START, longRunningAsk("asker", "ask_1")));
    WorkflowSession session =
        new WorkflowSession(
            workflow(
                new Edge(START, task),
                new Edge(START, sub),
                new Edge(START, longRunningAsk("other", "ask_2"))));
    session.advance(go());

    ImmutableList<Event> second = session.turn(answer("ask_2", ImmutableMap.of("ok", true)));

    // Nobody answered ask_1, so the workflow keeps waiting on it rather than finishing.
    assertThat(
            second.stream()
                .anyMatch(event -> event.actions().endOfAgent() && pathOf(event).isEmpty()))
        .isFalse();
  }

  @Test
  public void taskThatRunsAgainAfterReplayingItsWait_holdsNodesQueuedAfterItsNewWait() {
    TestLlm t1Model =
        TestLlm.create(createTextLlmResponse("T1 asks?"), createTextLlmResponse("T1 again?"));
    LlmAgent t1 = task("t1", t1Model);
    Node other = longRunningAsk("other", "ask_1");
    // Waits on t1's new question, as the one it replayed is followed by checkpoints already.
    Node gate2 = gateAfterWait("gate2", "t1", "T1 again?", "G2");
    AtomicInteger heldRuns = new AtomicInteger();
    Node held =
        new TestNode(
            "held",
            (ctx, input) -> {
              heldRuns.incrementAndGet();
              return Flowable.just("H");
            });
    WorkflowSession session =
        new WorkflowSession(
            workflow(
                new Edge(START, t1),
                new Edge(START, other),
                new Edge(other, t1),
                new Edge(other, gate2),
                new Edge(gate2, held)));
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("ok", true)));

    // t1 replayed its first wait, then ran again and waits, so held stays held.
    assertThat(t1Model.getRequests()).hasSize(2);
    assertThat(heldRuns.get()).isEqualTo(0);
  }

  @Test
  public void answerToANodeBehindAPlainNodeWhileATaskWaitsOnACall_reachesThatNode() {
    CountDownLatch t2CalledModel = new CountDownLatch(1);
    TestLlm taskModel =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "ask_task", "pendingTool", ImmutableMap.of("message", "task approve?")));
    LlmAgent task =
        LlmAgent.builder()
            .name("task")
            .model(taskModel)
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool())
            // Calls its model only once t2 has, so t2 starts before the task waits.
            .beforeModelCallback((ctx, req) ->
                Completable.fromAction(() -> awaitOrFail(t2CalledModel))
                    .andThen(Maybe.<LlmResponse>empty()))
            .build();
    TestLlm t2Model =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "ask_1", "pendingTool", ImmutableMap.of("message", "approve?")),
            createTextLlmResponse("T2 got it."));
    LlmAgent t2 =
        LlmAgent.builder()
            .name("t2")
            .model(t2Model)
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool())
            .beforeModelCallback((ctx, req) -> {
              t2CalledModel.countDown();
              return Maybe.empty();
            })
            .build();
    Node g = emitter("g", "G");
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, task), new Edge(START, g), new Edge(g, t2)));
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // The task only replayed its open call in turn 2, so the answer still reaches t2, as in Python.
    assertThat(t2Model.getRequests()).hasSize(2);
  }

  /** Returns a node that emits {@code output} once {@code task} waits on {@code question}. */
  private static Node gateAfterWait(String name, String task, String question, String output) {
    return new TestNode(
        name,
        (ctx, input) ->
            Flowable.interval(5, TimeUnit.MILLISECONDS)
                .filter(
                    unused -> taskWaitRecorded(ctx.invocationContext().session(), task, question))
                .take(1)
                .map(unused -> output)
                .timeout(10, TimeUnit.SECONDS));
  }

  /**
   * Returns whether a workflow checkpoint in which {@code task} waits follows its last {@code
   * question} in {@code session}.
   */
  private static boolean taskWaitRecorded(Session session, String task, String question) {
    ImmutableList<Event> events = session.immutableEvents();
    int asked = -1;
    for (int i = 0; i < events.size(); i++) {
      if (events.get(i).author().equals(task)
          && events.get(i).stringifyContent().equals(question)) {
        asked = i;
      }
    }
    return asked >= 0
        && events.subList(asked + 1, events.size()).stream()
            .anyMatch(event -> isWaiting(event, task));
  }

  /** Returns whether {@code event} is a workflow checkpoint in which {@code node} waits. */
  private static boolean isWaiting(Event event, String node) {
    return event
        .actions()
        .agentState()
        .map(state -> state.get(NodeState.NODES_KEY))
        .filter(Map.class::isInstance)
        .map(nodes -> ((Map<?, ?>) nodes).get(node))
        .filter(Map.class::isInstance)
        .map(state -> ((Map<?, ?>) state).get("status"))
        .filter(
            status -> status instanceof Number code && code.intValue() == NodeStatus.WAITING.code())
        .isPresent();
  }

  /** Waits for {@code latch}, failing fast rather than letting the test go on after a timeout. */
  private static void awaitOrFail(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(10, TimeUnit.SECONDS)) {
      throw new IllegalStateException("Timed out waiting for the latch.");
    }
  }

  /** Returns a task node that asks once and finishes with the reply. */
  private static LlmAgent askingTask() {
    return task(
        "task", TestLlm.create(createTextLlmResponse("Which date?"), finishTask("Booked.")));
  }

  /** Returns a node that counts its runs in {@code runs} and ends without an output. */
  private static Node countingNode(String name, AtomicInteger runs) {
    return new TestNode(
        name, (ctx, input) -> Flowable.empty().doOnSubscribe(unused -> runs.incrementAndGet()));
  }

  @Test
  public void taskPastTheTokenThreshold_compactsOnlyItsOwnHistory() {
    TestLlm workerModel =
        TestLlm.create(
            withPromptTokens(createTextLlmResponse("Which day?"), 500),
            withPromptTokens(createTextLlmResponse("Which time?"), 500),
            createFunctionCallLlmResponse(
                "f1", "finish_task", ImmutableMap.of("result", "Booked.")));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "Book.")),
            createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(task("worker", workerModel))
            .build();
    BaseEventSummarizer summarizer =
        events ->
            Maybe.just(
                Event.builder()
                    .id(Event.generateEventId())
                    .author("user")
                    .actions(
                        EventActions.builder()
                            .compaction(
                                EventCompaction.builder()
                                    .startTimestamp(events.get(0).timestamp())
                                    .endTimestamp(events.get(events.size() - 1).timestamp())
                                    .compactedContent(
                                        Content.builder()
                                            .role("model")
                                            .parts(Part.fromText("Task summary."))
                                            .build())
                                    .build())
                            .build())
                    .build());
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, coordinator)),
            new EventsCompactionConfig(
                /* compactionInterval= */ null,
                /* overlapSize= */ null,
                summarizer,
                /* tokenThreshold= */ 100,
                /* eventRetentionSize= */ 1));
    session.advance(go());
    session.advance(userText("Monday"));

    session.advance(userText("Noon"));

    // The task's request carries the summary instead of its compacted turns; the coordinator's
    // never sees them.
    assertThat(workerModel.getLastRequest().contents().toString()).contains("Task summary.");
    assertThat(workerModel.getLastRequest().contents().toString()).doesNotContain("Which day?");
    assertThat(model.getLastRequest().contents().toString()).doesNotContain("Task summary.");
    assertThat(model.getLastRequest().contents().toString()).doesNotContain("Which day?");
  }

  private static LlmResponse withPromptTokens(LlmResponse response, int tokens) {
    return response.toBuilder()
        .usageMetadata(
            GenerateContentResponseUsageMetadata.builder().promptTokenCount(tokens).build())
        .build();
  }

  /** Returns an event with a plain model message and no output. */
  private static Event noteEvent() {
    return Event.builder()
        .id(Event.generateEventId())
        .author("")
        .content(WorkflowResumeTesting.modelText("Noted."))
        .build();
  }

  /** Returns the user event a message gets once {@code history} is in a node root's session. */
  private static Event messageAfter(Event... history) {
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("app")
                    .rootNode(workflow(new Edge(START, emitter("node", "N"))))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("app", "user").blockingGet();
    for (Event event : history) {
      var unused = runner.sessionService().appendEvent(session, event).blockingGet();
    }
    runner.runAsync("user", session.id(), userText("Tuesday")).blockingSubscribe();
    return runner
        .sessionService()
        .getSession("app", "user", session.id(), Optional.empty())
        .blockingGet()
        .immutableEvents()
        .stream()
        .filter(event -> event.author().equals("user"))
        .collect(onlyElement());
  }

  private static LlmAgent task(String name, TestLlm model) {
    return LlmAgent.builder().name(name).model(model).mode(AgentMode.TASK).build();
  }

  private static LlmResponse finishTask(String result) {
    return createFunctionCallLlmResponse(
        "finish_" + result.hashCode(), "finish_task", ImmutableMap.of("result", result));
  }

  private static Content userText(String text) {
    return Content.builder().role("user").parts(Part.fromText(text)).build();
  }
}
