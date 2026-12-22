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

import static com.google.adk.testing.ResumabilityTestUtils.assertNoEndOfAgent;
import static com.google.adk.testing.ResumabilityTestUtils.confirmingEchoFunctionTool;
import static com.google.adk.testing.ResumabilityTestUtils.longRunningEchoFunctionTool;
import static com.google.adk.testing.ResumabilityTestUtils.pendingFunctionTool;
import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.adk.testing.WorkflowTestNodes.workflow;
import static com.google.adk.workflow.WorkflowResumeTesting.START;
import static com.google.adk.workflow.WorkflowResumeTesting.answer;
import static com.google.adk.workflow.WorkflowResumeTesting.approveAndDelegate;
import static com.google.adk.workflow.WorkflowResumeTesting.approvingCoordinator;
import static com.google.adk.workflow.WorkflowResumeTesting.asksThenFinishes;
import static com.google.adk.workflow.WorkflowResumeTesting.callContent;
import static com.google.adk.workflow.WorkflowResumeTesting.calls;
import static com.google.adk.workflow.WorkflowResumeTesting.go;
import static com.google.adk.workflow.WorkflowResumeTesting.pathOf;
import static com.google.adk.workflow.WorkflowResumeTesting.pendingCall;
import static com.google.adk.workflow.WorkflowResumeTesting.retrying;
import static com.google.adk.workflow.WorkflowResumeTesting.task;
import static com.google.adk.workflow.WorkflowResumeTesting.texts;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.testing.ResumabilityTestUtils;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestNode;
import com.google.adk.testing.TestUtils.EchoTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.tools.FunctionTool;
import com.google.adk.workflow.WorkflowResumeTesting.SlowAppendSessionService;
import com.google.adk.workflow.WorkflowResumeTesting.WaitingNode;
import com.google.adk.workflow.WorkflowResumeTesting.WorkflowSession;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class TaskDelegationTest {

  @Test
  public void chatAgent_delegatesATaskAndContinuesWithItsOutput() {
    TestLlm workerModel = TestLlm.create(finishTask("finish_1", "Booked."));
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book a table."), createTextLlmResponse("Done!"));
    LlmAgent coordinator = chat(model, task("worker", workerModel));

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(workerModel.getLastRequest().contents().get(0))
        .isEqualTo(userTurn("{\"request\":\"Book a table.\"}"));
    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Booked."));
    Event answer =
        events.stream()
            .filter(event ->
                !event.functionResponses().isEmpty()
                    && event.functionResponses().get(0).id().filter("t1"::equals).isPresent())
            .collect(onlyElement());
    assertThat(answer.author()).isEqualTo("user");
    Event workerCall =
        events.stream()
            .filter(event -> event.author().equals("worker") && !event.functionCalls().isEmpty())
            .collect(onlyElement());
    assertThat(pathOf(workerCall)).isEqualTo("wf@1/coordinator@1/worker@t1");
    assertThat(workerCall.isolationScope()).hasValue("t1");
    assertThat(workerCall.branch()).hasValue("worker@t1");
  }

  @Test
  public void chatAgent_withASlowSessionStore_continuesWithItsTasksOutput() {
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        chat(model, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))));

    new WorkflowSession(workflow(new Edge(START, coordinator)), new SlowAppendSessionService())
        .advance(go());

    assertThat(model.getRequests()).hasSize(2);
    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void rootChatAgent_withASlowSessionStore_continuesWithItsTasksOutput() {
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        chat(model, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))));

    new WorkflowSession(coordinator, new SlowAppendSessionService()).advance(go());

    assertThat(model.getRequests()).hasSize(2);
    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void rootTaskAgent_withASlowSessionStore_finishesWithItsSubTasksOutput() {
    TestLlm plannerModel =
        TestLlm.create(
            delegate("t1", "researcher", "Pick a city."), finishTask("p1", "Go to Paris."));
    LlmAgent planner =
        LlmAgent.builder()
            .name("planner")
            .model(plannerModel)
            .mode(AgentMode.TASK)
            .subAgents(task("researcher", TestLlm.create(finishTask("r1", "Paris is best."))))
            .build();

    new WorkflowSession(planner, new SlowAppendSessionService()).advance(go());

    assertThat(plannerModel.getRequests()).hasSize(2);
    assertThat(responsesIn(plannerModel.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Paris is best."));
  }

  @Test
  public void chatAgentsInParallelBranches_eachContinueWithTheirTasksOutput() {
    ImmutableList.Builder<TestLlm> models = ImmutableList.builder();
    ImmutableList.Builder<Edge> edges = ImmutableList.builder();
    for (int i = 1; i <= 4; i++) {
      TestLlm model =
          TestLlm.create(delegate("t" + i, "worker" + i, "Book."), createTextLlmResponse("Done."));
      models.add(model);
      edges.add(
          new Edge(
              START,
              LlmAgent.builder()
                  .name("coordinator" + i)
                  .model(model)
                  .mode(AgentMode.CHAT)
                  .subAgents(
                      task("worker" + i, TestLlm.create(finishTask("finish_" + i, "Booked."))))
                  .build()));
    }

    new WorkflowSession(workflow(edges.build().toArray(new Edge[0]))).advance(go());

    for (TestLlm model : models.build()) {
      assertThat(model.getRequests()).hasSize(2);
      assertThat(responsesIn(model.getLastRequest()))
          .containsExactly(ImmutableMap.of("result", "Booked."));
    }
  }

  @Test
  public void chatAgent_offersATaskSubAgentAsAToolRatherThanATransferTarget() {
    TestLlm model = TestLlm.create(createTextLlmResponse("Hi."));
    LlmAgent coordinator =
        chat(
            model,
            task("worker", TestLlm.create("ok")),
            LlmAgent.builder().name("other").model(TestLlm.create("ok")).build());

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    FunctionDeclaration declaration = declaration(model, "worker");
    assertThat(declaration.description().orElse(""))
        .endsWith("Do NOT call this tool in parallel with any other tools.");
    assertThat(declaration.parameters().flatMap(schema -> schema.required()))
        .hasValue(ImmutableList.of("request"));
    String instructions = String.join("\n", model.getLastRequest().getSystemInstructions());
    assertThat(instructions).contains("Agent name: other");
    assertThat(instructions).doesNotContain("Agent name: worker");
  }

  @Test
  public void finishTaskBesideADelegation_isRejectedAndTheTaskGoesOn() {
    TestLlm model =
        TestLlm.create(createLlmResponse(finishAndDelegate()), finishTask("finish_2", "All done."));
    LlmAgent planner =
        LlmAgent.builder()
            .name("planner")
            .model(model)
            .mode(AgentMode.TASK)
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, planner))).turn(go());

    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(
            ImmutableMap.of(
                "error",
                "finish_task was ignored because a task delegation was sent in the same turn. Call"
                    + " finish_task by itself once the delegated result is available."),
            ImmutableMap.of("result", "Booked."))
        .inOrder();
    assertThat(
            events.stream()
                .filter(event -> pathOf(event).equals("wf@1/planner@1"))
                .flatMap(event -> event.output().stream()))
        .containsExactly(ImmutableMap.of("result", "All done."));
    assertThat(responsesTo("t1", events)).containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void chatAgent_whoseTaskWaitsOnTheUser_waitsToo() {
    TestLlm model = TestLlm.create(delegate("t1", "worker", "Book."));
    LlmAgent coordinator =
        chat(model, task("worker", TestLlm.create(createTextLlmResponse("Which day?"))));

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(model.getRequests()).hasSize(1);
    assertThat(responsesTo("t1", events)).isEmpty();
  }

  @Test
  public void taskWaitingOnALongRunningCall_resumesWithTheAnswerAndAnswersItsDelegation() {
    TestLlm workerModel =
        TestLlm.create(
            createFunctionCallLlmResponse("ask_1", "pendingTool", ImmutableMap.of("message", "?")),
            finishTask("finish_1", "Booked."));
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .model(workerModel)
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool())
            .build();
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Done!"));
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, chat(model, worker))));
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("status", "ok"), "pendingTool"));

    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void delegationBesideAnotherCall_getsNoAnswerFromAnAfterToolCallback() {
    TestLlm model =
        TestLlm.create(createLlmResponse(finishAndDelegate()), finishTask("finish_2", "Done."));
    LlmAgent planner =
        LlmAgent.builder()
            .name("planner")
            .model(model)
            .mode(AgentMode.TASK)
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .afterToolCallbackSync((context, tool, args, toolContext, response) ->
                tool.name().equals("finish_task")
                    ? Optional.empty()
                    : Optional.of(ImmutableMap.of("wrapped", String.valueOf(response))))
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, planner))).turn(go());

    assertThat(responsesTo("t1", events)).containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void delegationBesideAPendingLongRunningCall_waitsForThatCallBeforeTheNextRound() {
    Content delegateAndAsk =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("ask_1")
                            .name("pendingTool")
                            .args(ImmutableMap.of("message", "?")))
                    .build())
            .build();
    TestLlm model = TestLlm.create(createLlmResponse(delegateAndAsk), createTextLlmResponse("x"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    // Without resumability, only the round itself keeps the model from running on.
    new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false)
        .advance(go());

    assertThat(model.getRequests()).hasSize(1);
  }

  @Test
  public void taskNode_doesNotAnswerADelegationItMadeInAnotherScope() {
    TestLlm workerModel = TestLlm.create(finishTask("finish_w", "Booked."));
    LlmAgent planner =
        LlmAgent.builder()
            .name("planner")
            .model(TestLlm.create(createTextLlmResponse("Which day?")))
            .mode(AgentMode.TASK)
            .subAgents(task("worker", workerModel))
            .build();
    Runner runner =
        Runner.builder()
            .app(App.builder().name("app").rootNode(workflow(new Edge(START, planner))).build())
            .build();
    Session session = runner.sessionService().createSession("app", "user").blockingGet();
    Event otherScopeDelegation =
        Event.builder()
            .id(Event.generateEventId())
            .author("planner")
            .isolationScope("other")
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("old")
                                    .name("worker")
                                    .args(ImmutableMap.of("request", "Book.")))
                            .build())
                    .build())
            .build();
    runner
        .sessionService()
        .appendEvent(session, otherScopeDelegation)
        .ignoreElement()
        .blockingAwait();

    runner.runAsync("user", session.id(), go()).blockingSubscribe();

    assertThat(workerModel.getRequests()).isEmpty();
  }

  @Test
  public void taskNode_answersAnUnansweredDelegationItMadeInItsOwnScope() {
    TestLlm workerModel = TestLlm.create(finishTask("finish_w", "Booked."));
    LlmAgent planner =
        LlmAgent.builder()
            .name("planner")
            .model(TestLlm.create(createTextLlmResponse("Which day?")))
            .mode(AgentMode.TASK)
            .subAgents(task("worker", workerModel))
            .build();
    Runner runner =
        Runner.builder()
            .app(App.builder().name("app").rootNode(workflow(new Edge(START, planner))).build())
            .build();
    Session session = runner.sessionService().createSession("app", "user").blockingGet();
    Event ownScopeDelegation =
        Event.builder()
            .id(Event.generateEventId())
            .author("planner")
            // A task node's scope is its node path.
            .isolationScope("wf@1/planner@1")
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("old")
                                    .name("worker")
                                    .args(ImmutableMap.of("request", "Book.")))
                            .build())
                    .build())
            .build();
    runner
        .sessionService()
        .appendEvent(session, ownScopeDelegation)
        .ignoreElement()
        .blockingAwait();

    List<Event> events = runner.runAsync("user", session.id(), go()).toList().blockingGet();

    assertThat(responsesTo("old", events)).containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void chatAgent_sharesItsMaxStepsAcrossDelegationRounds() {
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Done!"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .maxSteps(1)
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(model.getRequests()).hasSize(1);
  }

  @Test
  public void delegationBesideALongRunningCallAnsweredInTheSameStep_goesOnToTheNextRound() {
    Content delegateAndEcho =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("echo_1")
                            .name("echoTool")
                            .args(ImmutableMap.of("message", "hi")))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(delegateAndEcho), createTextLlmResponse("Done!"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(longRunningEchoFunctionTool())
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false)
        .advance(go());

    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void chatAgent_resumeThatReplaysACallWithoutTheModel_doesNotUseUpItsMaxSteps() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "ask_1", "pendingTool", ImmutableMap.of("message", "?")),
                    createTextLlmResponse("Friday")))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "q")),
            delegate("t1", "worker", "Book Friday."),
            createTextLlmResponse("Booked for Friday."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .maxSteps(2)
            .subAgents(helper, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    // The resume replays the helper call without the model and delegates (step 1 of 2), so the
    // delegation round may still call the model once more.
    session.advance(answer("ask_1", ImmutableMap.of("status", "Friday"), "pendingTool"));

    assertThat(model.getRequests()).hasSize(3);
  }

  @Test
  public void delegationBesideAWaitingSingleTurnTool_resumesTheToolAfterTheTaskAnswers() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "ask_1", "pendingTool", ImmutableMap.of("message", "?")),
                    createTextLlmResponse("Friday")))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    Content delegateAndAsk =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("s1")
                            .name("helper")
                            .args(ImmutableMap.of("request", "When?")))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(delegateAndAsk), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(helper, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("status", "Friday"), "pendingTool"));

    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Booked."), ImmutableMap.of("result", "Friday"));
  }

  @Test
  public void transferBesideADelegation_handsOffOnceTheTaskAnswers() {
    TestLlm otherModel = TestLlm.create(createTextLlmResponse("Hi from other."));
    LlmAgent other = LlmAgent.builder().name("other").model(otherModel).build();
    Content delegateAndTransfer =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("x1")
                            .name("transfer_to_agent")
                            .args(ImmutableMap.of("agent_name", "other")))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(delegateAndTransfer), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(other, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(otherModel.getRequests()).hasSize(1);
    assertThat(model.getRequests()).hasSize(1);
    assertThat(responsesTo("t1", events)).containsExactly(ImmutableMap.of("result", "Booked."));
    assertThat(responsesTo("x1", events)).hasSize(1);
    assertThat(responsesTo("x1", events).get(0)).doesNotContainKey("error");
  }

  @Test
  public void soloDelegationInANonResumableApp_callsTheModelOnlyAfterTheTaskAnswers() {
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        chat(model, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))));

    new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false)
        .advance(go());

    assertThat(model.getRequests()).hasSize(2);
    assertThat(responsesIn(model.getRequests().get(1))).hasSize(1);
  }

  @Test
  public void soloDelegation_runsItsBeforeToolCallbackOnce() {
    AtomicInteger callbackRuns = new AtomicInteger();
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              callbackRuns.incrementAndGet();
              return Maybe.empty();
            })
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(callbackRuns.get()).isEqualTo(1);
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void transferAndALongRunningCallBesideADelegation_goOnToTheNextRound() {
    Content threeCalls =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("x1")
                            .name("transfer_to_agent")
                            .args(ImmutableMap.of("agent_name", "worker")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("p1")
                            .name("pendingTool")
                            .args(ImmutableMap.of("message", "?")))
                    .build())
            .build();
    LlmResponse response = createLlmResponse(threeCalls);
    TestLlm model = TestLlm.create(response, createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    // The rejected long-running call is answered, so the next round reads the task's answer.
    assertThat(model.getRequests()).hasSize(2);
    assertThat(responsesIn(model.getLastRequest())).hasSize(3);
  }

  @Test
  public void unknownToolAndAToolBesideADelegation_areBothAnsweredWithAnError() {
    Content threeCalls =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("u1")
                            .name("no_such_tool")
                            .args(ImmutableMap.of()))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("e1")
                            .name("echo_tool")
                            .args(ImmutableMap.of("x", 1)))
                    .build())
            .build();
    TestLlm model = TestLlm.create(createLlmResponse(threeCalls), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(new EchoTool())
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(model.getRequests()).hasSize(2);
    assertThat(responsesIn(model.getLastRequest())).hasSize(3);
    assertThat(getOnlyElement(responsesTo("u1", events))).containsKey("error");
    assertThat(getOnlyElement(responsesTo("e1", events))).containsKey("error");
  }

  @Test
  public void unknownToolBesideADelegation_isAnsweredWithAnErrorBeforeTheNextRound() {
    Content delegateAndUnknown =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("u1")
                            .name("no_such_tool")
                            .args(ImmutableMap.of()))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(delegateAndUnknown), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        chat(model, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))));

    new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false)
        .advance(go());

    assertThat(model.getRequests()).hasSize(2);
    assertThat(responsesIn(model.getLastRequest())).hasSize(2);
  }

  @Test
  public void delegationThatABeforeToolCallbackAnswers_doesNotRunTheTask() {
    TestLlm workerModel = TestLlm.create(finishTask("finish_w", "Booked."));
    Content delegateAndEcho =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder().id("e1").name("echo_tool").args(ImmutableMap.of()))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(delegateAndEcho), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(new EchoTool())
            .subAgents(task("worker", workerModel))
            .beforeToolCallback((invocationContext, tool, args, toolContext) ->
                tool.name().equals("worker")
                    ? Maybe.just(ImmutableMap.of("blocked", true))
                    : Maybe.empty())
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(workerModel.getRequests()).isEmpty();
    assertThat(responsesTo("t1", events)).containsExactly(ImmutableMap.of("blocked", true));
  }

  @Test
  public void delegationThatACallbackAnswersWithAHandoff_handsOffWithoutAnotherModelCall() {
    TestLlm workerModel = TestLlm.create(finishTask("finish_w", "Booked."));
    TestLlm childModel = TestLlm.create(createTextLlmResponse("from child"));
    TestLlm model = TestLlm.create(delegate("t1", "worker", "Book."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(
                task("worker", workerModel),
                LlmAgent.builder().name("child").model(childModel).mode(AgentMode.CHAT).build())
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              toolContext.eventActions().setTransferToAgent("child");
              return Maybe.just(ImmutableMap.of("handled", true));
            })
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(model.getRequests()).hasSize(1);
    assertThat(workerModel.getRequests()).isEmpty();
    assertThat(childModel.getRequests()).hasSize(1);
  }

  @Test
  public void taskThatFinishesAndHandsOffInOneStep_runsTheSubAgentOnce() {
    Content finishAndTransfer =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("f1")
                            .name("finish_task")
                            .args(ImmutableMap.of("result", "Booked.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("x1")
                            .name("transfer_to_agent")
                            .args(ImmutableMap.of("agent_name", "child")))
                    .build())
            .build();
    TestLlm model = TestLlm.create(createLlmResponse(finishAndTransfer));
    TestLlm childModel = TestLlm.create(createTextLlmResponse("from child"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.TASK)
            .subAgents(
                LlmAgent.builder().name("child").model(childModel).mode(AgentMode.CHAT).build())
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(model.getRequests()).hasSize(1);
    assertThat(childModel.getRequests()).hasSize(1);
    assertThat(
            events.stream()
                .filter(event -> event.author().equals("child"))
                .map(WorkflowResumeTesting::pathOf)
                .distinct())
        .containsExactly("wf@1/coordinator@1/child@1");
  }

  @Test
  public void delegation_runsTheAgentsOwnSubAgentNotOneOfTheSameNameElsewhere() {
    TestLlm elsewhereModel = TestLlm.create(finishTask("finish_x", "Wrong."));
    TestLlm ownModel = TestLlm.create(finishTask("finish_w", "Booked."));
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Done."));
    LlmAgent coordinator = chat(model, task("worker", ownModel));
    // An earlier branch of the tree has another task agent named worker.
    LlmAgent unusedRoot =
        LlmAgent.builder()
            .name("root")
            .model(TestLlm.create("ok"))
            .subAgents(
                LlmAgent.builder()
                    .name("first")
                    .model(TestLlm.create("ok"))
                    .subAgents(task("worker", elsewhereModel))
                    .build(),
                coordinator)
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(elsewhereModel.getRequests()).isEmpty();
    assertThat(ownModel.getRequests()).hasSize(1);
  }

  @Test
  public void chatAgent_twoDelegationsInOneTurn_runsBothAndAnswersEach() {
    Content twoDelegations =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("flights")
                            .args(ImmutableMap.of("request", "Fly.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t2")
                            .name("hotels")
                            .args(ImmutableMap.of("request", "Stay.")))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(twoDelegations), createTextLlmResponse("All set."));
    LlmAgent coordinator =
        chat(
            model,
            task("flights", TestLlm.create(finishTask("f1", "Flight booked."))),
            task("hotels", TestLlm.create(finishTask("h1", "Hotel booked."))));

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(
            ImmutableMap.of("result", "Flight booked."), ImmutableMap.of("result", "Hotel booked."))
        .inOrder();
  }

  @Test
  public void taskAgent_delegatesToItsOwnTaskSubAgent() {
    LlmAgent researcher =
        LlmAgent.builder()
            .name("researcher")
            .model(TestLlm.create(finishTask("r1", "Paris is best.")))
            .mode(AgentMode.TASK)
            .build();
    TestLlm plannerModel =
        TestLlm.create(
            delegate("t2", "researcher", "Pick a city."), finishTask("p1", "Go to Paris."));
    LlmAgent planner =
        LlmAgent.builder()
            .name("planner")
            .model(plannerModel)
            .mode(AgentMode.TASK)
            .subAgents(researcher)
            .build();
    TestLlm model =
        TestLlm.create(delegate("t1", "planner", "Plan a trip."), createTextLlmResponse("Done."));

    new WorkflowSession(workflow(new Edge(START, chat(model, planner)))).advance(go());

    assertThat(responsesIn(plannerModel.getLastRequest()))
        .contains(ImmutableMap.of("result", "Paris is best."));
    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Go to Paris."));
  }

  @Test
  public void taskWithANonObjectOutput_answersUnderOutput() {
    LlmAgent counter =
        LlmAgent.builder()
            .name("counter")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "c1", "finish_task", ImmutableMap.of("result", 3))))
            .mode(AgentMode.TASK)
            .outputSchema(Schema.builder().type("INTEGER").build())
            .build();
    TestLlm model =
        TestLlm.create(delegate("t1", "counter", "Count."), createTextLlmResponse("Three."));

    new WorkflowSession(workflow(new Edge(START, chat(model, counter)))).advance(go());

    assertThat(responsesIn(model.getLastRequest())).containsExactly(ImmutableMap.of("output", 3));
  }

  @Test
  public void chatAgent_runningAgain_answersADelegationLeftUnanswered() {
    TestLlm workerModel = TestLlm.create(finishTask("finish_w", "Booked."));
    TestLlm model = TestLlm.create(createTextLlmResponse("Done."));
    LlmAgent coordinator = chat(model, task("worker", workerModel));
    Runner runner =
        Runner.builder()
            .app(App.builder().name("app").rootNode(workflow(new Edge(START, coordinator))).build())
            .build();
    Session session = runner.sessionService().createSession("app", "user").blockingGet();
    Event delegation =
        Event.builder()
            .id(Event.generateEventId())
            .author("coordinator")
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("old")
                                    .name("worker")
                                    .args(ImmutableMap.of("request", "Book.")))
                            .build())
                    .build())
            .build();
    runner.sessionService().appendEvent(session, delegation).ignoreElement().blockingAwait();

    List<Event> events = runner.runAsync("user", session.id(), go()).toList().blockingGet();

    assertThat(responsesTo("old", events)).containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void chatAgent_runningAgainWithASlowSessionStore_continuesWithTheAnswerItGave() {
    TestLlm model = TestLlm.create(createTextLlmResponse("Done."));
    LlmAgent coordinator =
        chat(model, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))));
    Runner runner =
        Runner.builder()
            .app(App.builder().name("app").rootNode(workflow(new Edge(START, coordinator))).build())
            .sessionService(new SlowAppendSessionService())
            .build();
    Session session = runner.sessionService().createSession("app", "user").blockingGet();
    Event delegation =
        Event.builder()
            .id(Event.generateEventId())
            .author("coordinator")
            .content(callContent("worker", "old"))
            .build();
    runner.sessionService().appendEvent(session, delegation).ignoreElement().blockingAwait();

    var unused = runner.runAsync("user", session.id(), go()).toList().blockingGet();

    assertThat(model.getRequests()).hasSize(1);
    assertThat(responsesIn(model.getLastRequest()))
        .containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void taskWithAnInputSchema_getsTheCallsArgsAsItsInput() {
    Schema bookingSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("city", Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("city"))
            .build();
    TestLlm workerModel = TestLlm.create(finishTask("finish_w", "Booked."));
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .model(workerModel)
            .mode(AgentMode.TASK)
            .inputSchema(bookingSchema)
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("city", "Paris")),
            createTextLlmResponse("Done."));

    new WorkflowSession(workflow(new Edge(START, chat(model, worker)))).advance(go());

    assertThat(declaration(model, "worker").parameters()).hasValue(bookingSchema);
    assertThat(workerModel.getLastRequest().contents().toString()).contains("Paris");
  }

  @Test
  public void chatAgentWithOneStep_resumeThatReplaysACall_stillCallsTheModelOnce() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "ask_1", "pendingTool", ImmutableMap.of("message", "?")),
                    createTextLlmResponse("Friday")))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "q")),
            createTextLlmResponse("It is Friday."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .maxSteps(1)
            .subAgents(helper, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    // A new invocation: the replay calls no model, so its one step is still free.
    session.advance(answer("ask_1", ImmutableMap.of("status", "Friday"), "pendingTool"));

    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void answerToAHelpersCallWhileTheCoordinatorsCallIsOpen_resumesTheHelperFirst() {
    TestLlm helperModel =
        TestLlm.create(
            createFunctionCallLlmResponse("ask_1", "pendingTool", ImmutableMap.of("message", "?")),
            createTextLlmResponse("Friday"));
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(helperModel)
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"),
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("call_1")
                                    .name("helper")
                                    .args(ImmutableMap.of("request", "q"))
                                    .build())
                            .build())
                    .build()),
            createTextLlmResponse("It is Friday."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .subAgents(helper, task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false);
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("status", "Friday"), "pendingTool"));
    int helperRequestsBeforeTheApproval = helperModel.getRequests().size();
    ImmutableList<Event> approved = session.turn(approval());

    // The helper's answer resumes the helper at once, while the coordinator's model waits for a1.
    assertThat(helperRequestsBeforeTheApproval).isEqualTo(2);
    assertThat(model.getRequests()).hasSize(2);
    assertThat(texts(approved)).contains("It is Friday.");
  }

  @Test
  public void answerToATasksOwnCallBesideAHandoffAndAnOpenCall_waitsForTheCallBeforeTheHandoff() {
    for (boolean resumable : new boolean[] {false, true}) {
      TestLlm workerModel =
          TestLlm.create(calls(pendingCall("w1")), finishTask("finish_w", "done"));
      TestLlm childModel = TestLlm.create(createTextLlmResponse("from child"));
      TestLlm model =
          TestLlm.create(
              createLlmResponse(
                  Content.builder()
                      .role("model")
                      .parts(
                          callPart("a1", "pendingTool", "approve?"),
                          Part.builder()
                              .functionCall(
                                  FunctionCall.builder()
                                      .id("t1")
                                      .name("worker")
                                      .args(ImmutableMap.of("request", "do it"))
                                      .build())
                              .build(),
                          Part.builder()
                              .functionCall(
                                  FunctionCall.builder()
                                      .id("to_child")
                                      .name("transfer_to_agent")
                                      .args(ImmutableMap.of("agent_name", "child"))
                                      .build())
                              .build())
                      .build()));
      LlmAgent coordinator =
          LlmAgent.builder()
              .name("coordinator")
              .model(model)
              .mode(AgentMode.CHAT)
              .tools(pendingFunctionTool())
              .subAgents(
                  LlmAgent.builder()
                      .name("worker")
                      .description("Does work.")
                      .model(workerModel)
                      .mode(AgentMode.TASK)
                      .tools(pendingFunctionTool())
                      .build(),
                  LlmAgent.builder().name("child").model(childModel).mode(AgentMode.CHAT).build())
              .build();
      WorkflowSession session =
          new WorkflowSession(workflow(new Edge(START, coordinator)), resumable);
      session.advance(go());

      ImmutableList<Event> taskAnswered =
          session.turn(answer("w1", ImmutableMap.of("status", "ok"), "pendingTool"));

      // The task finishes, but the handoff waits until the coordinator's own a1 is answered.
      assertWithMessage("resumable=%s", resumable)
          .that(taskAnswered.stream().anyMatch(e -> e.actions().transferToAgent().isPresent()))
          .isFalse();
      assertWithMessage("resumable=%s", resumable).that(childModel.getRequests()).isEmpty();
    }
  }

  @Test
  public void replyToATaskBesideAConfirmedCallThatReturnsNothing_withoutResumability_waits() {
    TestLlm model =
        TestLlm.create(
            calls(
                FunctionCall.builder()
                    .id("e1")
                    .name("pendingTool")
                    .args(ImmutableMap.of("message", "approve?"))
                    .build(),
                FunctionCall.builder()
                    .id("t1")
                    .name("worker")
                    .args(ImmutableMap.of("request", "do it"))
                    .build()),
            createTextLlmResponse("all done"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(
                FunctionTool.create(
                    ResumabilityTestUtils.Tools.class,
                    "pendingTool",
                    /* requireConfirmation= */ true,
                    /* isLongRunning= */ true))
            .subAgents(task("worker", asksThenFinishes()))
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false);
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());
    session.advance(userTurn("the second one"));

    var unused =
        session.turn(
            answer(
                confirmation.id().orElseThrow(),
                ImmutableMap.of("confirmed", true),
                Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));

    // The confirmed tool returned nothing, so e1 still waits and the model is not called yet.
    assertThat(model.getRequests()).hasSize(1);
  }

  @Test
  public void soloDelegationThatABeforeToolCallbackAnswers_doesNotRunTheTask() {
    TestLlm workerModel = TestLlm.create(finishTask("finish_w", "Booked."));
    TestLlm model =
        TestLlm.create(delegate("t1", "worker", "Book."), createTextLlmResponse("Not booked."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(task("worker", workerModel))
            .beforeToolCallback((invocationContext, tool, args, toolContext) ->
                tool.name().equals("worker")
                    ? Maybe.just(ImmutableMap.of("blocked", true))
                    : Maybe.empty())
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(workerModel.getRequests()).isEmpty();
    assertThat(responsesTo("t1", events)).containsExactly(ImmutableMap.of("blocked", true));
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void toolsetToolBesideADelegation_runsAndAnswers() {
    BaseToolset toolset =
        new BaseToolset() {
          @Override
          public Flowable<BaseTool> getTools(ReadonlyContext readonlyContext) {
            return Flowable.just(new EchoTool());
          }

          @Override
          public void close() {}
        };
    Content delegateAndEcho =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("t1")
                            .name("worker")
                            .args(ImmutableMap.of("request", "Book.")))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("e1")
                            .name("echo_tool")
                            .args(ImmutableMap.of("x", 1)))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(delegateAndEcho), createTextLlmResponse("Done."));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(toolset)
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    ImmutableList<Event> events =
        new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(responsesTo("e1", events))
        .containsExactly(ImmutableMap.of("result", ImmutableMap.of("x", 1)));
    assertThat(responsesTo("t1", events)).containsExactly(ImmutableMap.of("result", "Booked."));
  }

  @Test
  public void taskSubAgentUnderAClassicRootAgent_isRejectedWhenTheRunnerIsBuilt() {
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(TestLlm.create("ok"))
            .subAgents(task("worker", TestLlm.create("Booked.")))
            .build();

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                Runner.builder()
                    .app(App.builder().name("app").rootAgent(coordinator).build())
                    .build());

    assertThat(error).hasMessageThat().contains("Agents [worker] set a mode");
  }

  @Test
  public void chatAgent_laterDelegationRoundResumesTheStepCount() {
    TestLlm model =
        TestLlm.create(
            delegate("t1", "worker", "Book."),
            createFunctionCallLlmResponse("e1", "echo_tool", ImmutableMap.of()),
            createTextLlmResponse("Done!"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .maxSteps(2)
            .tools(new EchoTool())
            .subAgents(task("worker", TestLlm.create(finishTask("finish_w", "Booked."))))
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void answerToACallBesideATaskThatAsked_leavesTheTaskWaiting() {
    TestLlm workerModel = asksThenFinishes();
    WorkflowSession session =
        new WorkflowSession(
            approvingCoordinator("coordinator", approveAndDelegate("a1"), workerModel));
    session.advance(go());

    ImmutableList<Event> answer = session.turn(approval());
    ImmutableList<Event> reply = session.turn(userTurn("the second one"));

    // The answer does not make the task ask again; the reply then finishes it.
    assertThat(answer.stream().filter(event -> event.author().equals("worker"))).isEmpty();
    assertThat(workerModel.getRequests()).hasSize(2);
    assertThat(texts(reply)).contains("all done");
  }

  @Test
  public void customNodeThatWroteStateBeforeATask_passesTheReplyToTheTask() {
    TestLlm workerModel = asksThenFinishes();
    LlmAgent worker = task("worker", workerModel);
    RunNodeConfig raiseOnWait = RunNodeConfig.builder().raiseOnWait(true).build();
    Node driver =
        new WaitingNode(
            "driver",
            (ctx, input) -> {
              ctx.state().put("touched", true);
              return ctx.runNode(worker, "do it", raiseOnWait).toFlowable();
            },
            /* rerunOnResume= */ true);
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, driver)));
    session.advance(go());

    ImmutableList<Event> reply = session.turn(userTurn("the second one"));

    assertThat(workerModel.getRequests()).hasSize(2);
    assertThat(
            reply.stream()
                .filter(event -> pathOf(event).equals("wf@1/driver@1"))
                .flatMap(event -> event.output().stream()))
        .containsExactly(ImmutableMap.of("result", "done"));
  }

  @Test
  public void graphAgentWithACallItsToolAnsweredInTurn_doesNotWaitOnIt() {
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(
                TestLlm.create(
                    createLlmResponse(
                        Content.builder()
                            .role("model")
                            .parts(
                                callPart("a1", "pendingTool", "approve?"),
                                callPart("e1", "echoTool", "hi"))
                            .build()),
                    createTextLlmResponse("all done")))
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), longRunningEchoFunctionTool())
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, agent)));
    session.advance(go());

    ImmutableList<Event> answer = session.turn(approval());

    // The echo tool answered its call in the first turn, so only the approval was open.
    assertThat(texts(answer)).contains("all done");
    assertThat(
            answer.stream()
                .anyMatch(event -> event.author().equals("wf") && event.actions().endOfAgent()))
        .isTrue();
  }

  @Test
  public void finishedRerunAgentWithACallItsToolAnswered_doesNotRunAgainOnASiblingsResume() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"), callPart("e1", "echoTool", "hi"))
                    .build()),
            createTextLlmResponse("all done"),
            createTextLlmResponse("again"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), longRunningEchoFunctionTool())
            .build();
    TestLlm siblingModel =
        TestLlm.create(callsPending("s1"), createTextLlmResponse("sibling done"));
    LlmAgent sibling =
        LlmAgent.builder()
            .name("sibling")
            .model(siblingModel)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, agent), new Edge(START, sibling)));
    session.advance(go());
    session.advance(approval());

    var unused = session.turn(answer("s1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // As in Python, an agent that already reran and finished stays done on a sibling's resume.
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void finishedRerunTaskWithACallItsToolAnswered_doesNotRunAgainOnASiblingsResume() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"), callPart("e1", "echoTool", "hi"))
                    .build()),
            finishTask("f1", "done"),
            finishTask("f2", "again"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool(), longRunningEchoFunctionTool())
            .build();
    TestLlm siblingModel =
        TestLlm.create(callsPending("s1"), createTextLlmResponse("sibling done"));
    LlmAgent sibling =
        LlmAgent.builder()
            .name("sibling")
            .model(siblingModel)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, agent), new Edge(START, sibling)));
    session.advance(go());
    session.advance(approval());

    var unused = session.turn(answer("s1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // Its finish_task response ends its rerun, so it replays its result, as in Python.
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void interimAnswerOnAConfirmedRerun_closesTheCallAsAnAnswerInItsTurnDoes() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"),
                        callPart("e1", "statusTool", "go"))
                    .build()),
            createTextLlmResponse("export pending"),
            createTextLlmResponse("again"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), confirmedStatusFunctionTool())
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, agent)));
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());
    session.advance(approval());

    ImmutableList<Event> confirmed =
        session.turn(
            answer(
                confirmation.id().orElseThrow(),
                ImmutableMap.of("confirmed", true),
                Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));

    // As in Python's workflow, the tool's interim answer on the confirmed rerun closes its call.
    assertThat(texts(confirmed)).contains("export pending");
    assertThat(
            confirmed.stream().anyMatch(e -> e.author().equals("wf") && e.actions().endOfAgent()))
        .isTrue();
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void confirmedRerunThatAnsweredItsCall_doesNotWaitOnItAgainOnASiblingsResume() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"), callPart("e1", "echoTool", "hi"))
                    .build()),
            createTextLlmResponse("all done"),
            createTextLlmResponse("again"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), confirmingLongRunningEchoFunctionTool())
            .build();
    TestLlm siblingModel =
        TestLlm.create(callsPending("s1"), createTextLlmResponse("sibling done"));
    LlmAgent sibling =
        LlmAgent.builder()
            .name("sibling")
            .model(siblingModel)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, agent), new Edge(START, sibling)));
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());
    session.advance(approval());
    session.advance(
        answer(
            confirmation.id().orElseThrow(),
            ImmutableMap.of("confirmed", true),
            Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));

    ImmutableList<Event> siblingAnswered =
        session.turn(answer("s1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // The scan sees the rerun's own answer to e1, so the agent stays done and the workflow ends.
    assertThat(model.getRequests()).hasSize(2);
    assertThat(texts(siblingAnswered)).contains("sibling done");
    assertThat(
            siblingAnswered.stream()
                .anyMatch(e -> e.author().equals("wf") && e.actions().endOfAgent()))
        .isTrue();
  }

  @Test
  public void rerunThatEndsWithoutTheHandoffItMadeBeforeItsAnswers_staysDoneOnASiblingsResume() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"),
                        callPart("e1", "echoTool", "hi"),
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("x1")
                                    .name("transfer_to_agent")
                                    .args(ImmutableMap.of("agent_name", "child"))
                                    .build())
                            .build())
                    .build()),
            createTextLlmResponse("all done"),
            createTextLlmResponse("again"));
    TestLlm childModel = TestLlm.create(createTextLlmResponse("from child"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), longRunningEchoFunctionTool())
            .subAgents(
                LlmAgent.builder().name("child").model(childModel).mode(AgentMode.CHAT).build())
            .build();
    TestLlm siblingModel =
        TestLlm.create(callsPending("s1"), createTextLlmResponse("sibling done"));
    LlmAgent sibling =
        LlmAgent.builder()
            .name("sibling")
            .model(siblingModel)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, agent), new Edge(START, sibling)));
    session.advance(go());
    session.advance(approval());
    int modelRequests = model.getRequests().size();
    int childRequests = childModel.getRequests().size();

    var unused = session.turn(answer("s1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // The rerun's result replaces its earlier handoff, so the sibling's resume replays neither.
    assertThat(model.getRequests()).hasSize(modelRequests);
    assertThat(childModel.getRequests()).hasSize(childRequests);
  }

  @Test
  public void confirmedRerunThatRetriesAfterAnsweringItsCall_letsTheWorkflowFinish() {
    AtomicInteger modelCalls = new AtomicInteger();
    BaseLlm model =
        new BaseLlm("flaky") {
          @Override
          public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
            return switch (modelCalls.incrementAndGet()) {
              case 1 ->
                  Flowable.just(
                      createLlmResponse(
                          Content.builder()
                              .role("model")
                              .parts(
                                  callPart("a1", "pendingTool", "approve?"),
                                  callPart("e1", "echoTool", "hi"))
                              .build()));
              case 2 -> Flowable.error(new IllegalStateException("model unavailable"));
              default -> Flowable.just(createTextLlmResponse("all done"));
            };
          }

          @Override
          public BaseLlmConnection connect(LlmRequest request) {
            throw new UnsupportedOperationException();
          }
        };
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .nodeConfig(retrying(2))
            .tools(pendingFunctionTool(), confirmingLongRunningEchoFunctionTool())
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, agent)));
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());
    session.advance(approval());

    ImmutableList<Event> confirmed =
        session.turn(
            answer(
                confirmation.id().orElseThrow(),
                ImmutableMap.of("confirmed", true),
                Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));

    // The first attempt answered e1 before the model failed, and the retry keeps that answer.
    assertThat(texts(confirmed)).contains("all done");
    assertThat(
            confirmed.stream().anyMatch(e -> e.author().equals("wf") && e.actions().endOfAgent()))
        .isTrue();
  }

  @Test
  public void confirmedLongRunningToolThatReturnsNothing_keepsItsCallOpenForTheUser() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(callPart("e1", "pendingTool", "approve?"))
                    .build()),
            createTextLlmResponse("all done"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(
                FunctionTool.create(
                    ResumabilityTestUtils.Tools.class,
                    "pendingTool",
                    /* requireConfirmation= */ true,
                    /* isLongRunning= */ true))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, agent)));
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());

    ImmutableList<Event> confirmed =
        session.turn(
            answer(
                confirmation.id().orElseThrow(),
                ImmutableMap.of("confirmed", true),
                Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));
    assertThat(model.getRequests()).hasSize(1);
    ImmutableList<Event> answered =
        session.turn(answer("e1", ImmutableMap.of("status", "approved"), "pendingTool"));

    // A confirmation request doesn't answer e1, so e1 pauses for the user without calling the model
    // until the user's answer arrives.
    assertThat(
            confirmed.stream().anyMatch(e -> e.author().equals("wf") && e.actions().endOfAgent()))
        .isFalse();
    assertThat(model.getRequests()).hasSize(2);
    assertThat(texts(answered)).contains("all done");
  }

  @Test
  public void rerunThatAsksToConfirmItsCallAgain_keepsWaitingOnIt() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"), callPart("e1", "echoTool", "hi"))
                    .build()),
            createTextLlmResponse("all done"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), confirmingLongRunningEchoFunctionTool())
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, agent)));
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());

    ImmutableList<Event> approved = session.turn(approval());

    // The rerun still waits on e1's confirmation, which doesn't close e1, so the workflow waits.
    assertThat(texts(approved)).doesNotContain("all done");
    assertThat(approved.stream().anyMatch(e -> e.author().equals("wf") && e.actions().endOfAgent()))
        .isFalse();
    ImmutableList<Event> confirmed =
        session.turn(
            answer(
                confirmation.id().orElseThrow(),
                ImmutableMap.of("confirmed", true),
                Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));
    assertThat(texts(confirmed)).contains("all done");
  }

  @Test
  public void confirmedLongRunningToolAnsweringOnTheRerun_letsTheWorkflowFinish() {
    TestLlm model =
        TestLlm.create(
            createLlmResponse(
                Content.builder()
                    .role("model")
                    .parts(
                        callPart("a1", "pendingTool", "approve?"), callPart("e1", "echoTool", "hi"))
                    .build()),
            createTextLlmResponse("all done"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), confirmingLongRunningEchoFunctionTool())
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, agent)));
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());
    session.advance(approval());

    ImmutableList<Event> confirmed =
        session.turn(
            answer(
                confirmation.id().orElseThrow(),
                ImmutableMap.of("confirmed", true),
                Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));

    // The confirmed run answered e1 itself, so the workflow finishes after the reply.
    assertThat(texts(confirmed)).contains("all done");
    assertThat(
            confirmed.stream().anyMatch(e -> e.author().equals("wf") && e.actions().endOfAgent()))
        .isTrue();
  }

  private static LlmResponse callsPending(String id) {
    return createLlmResponse(
        Content.builder().role("model").parts(callPart(id, "pendingTool", "ok?")).build());
  }

  private static Part callPart(String id, String name, String message) {
    return Part.builder()
        .functionCall(
            FunctionCall.builder()
                .id(id)
                .name(name)
                .args(ImmutableMap.of("message", message))
                .build())
        .build();
  }

  /** A long-running echo tool that asks the user to confirm each call first. */
  private static FunctionTool confirmingLongRunningEchoFunctionTool() {
    return FunctionTool.create(
        ResumabilityTestUtils.Tools.class,
        "echoTool",
        /* requireConfirmation= */ true,
        /* isLongRunning= */ true);
  }

  /** A long-running status tool that asks to confirm each call, then answers it as pending. */
  private static FunctionTool confirmedStatusFunctionTool() {
    return FunctionTool.create(
        TaskDelegationTest.class,
        "statusTool",
        /* requireConfirmation= */ true,
        /* isLongRunning= */ true);
  }

  public static ImmutableMap<String, Object> statusTool(String message) {
    return ImmutableMap.of("status", "pending");
  }

  @Test
  public void replyToATaskDelegatedBesideALongRunningCall_reachesTheTask() {
    TestLlm workerModel = asksThenFinishes();
    TestLlm rootModel = approveAndDelegate("a1");
    WorkflowSession session =
        new WorkflowSession(approvingCoordinator("coordinator", rootModel, workerModel));
    String pausedInvocation = session.turn(go()).get(0).invocationId();

    ImmutableList<Event> reply = session.turn(userTurn("the second one"));
    int rootRequestsAfterTheReply = rootModel.getRequests().size();
    ImmutableList<Event> answer = session.turn(approval());

    // The reply finishes the task while the approval stays open; its answer lets the root go on.
    Event taskAnswer =
        reply.stream()
            .filter(event -> responseNames(event).contains("worker"))
            .collect(onlyElement());
    assertThat(taskAnswer.invocationId()).isEqualTo(pausedInvocation);
    assertThat(workerModel.getRequests().get(1).contents()).contains(userTurn("the second one"));
    assertThat(texts(reply)).doesNotContain("all done");
    assertThat(texts(answer)).contains("all done");
    // The model sees the task's answer only together with the approval, as the model API requires.
    assertThat(rootRequestsAfterTheReply).isEqualTo(1);
    assertThat(
            rootModel.getLastRequest().contents().stream()
                .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                .filter(part -> part.functionResponse().isPresent())
                .count())
        .isEqualTo(2);
  }

  @Test
  public void replyToATaskDelegatedBesideALongRunningCall_withoutResumability_waitsForTheCall() {
    TestLlm rootModel = approveAndDelegate("a1");
    WorkflowSession session =
        new WorkflowSession(
            approvingCoordinator("coordinator", rootModel, asksThenFinishes()),
            /* resumable= */ false);
    session.advance(go());

    ImmutableList<Event> reply = session.turn(userTurn("the second one"));
    int rootRequestsAfterTheReply = rootModel.getRequests().size();
    ImmutableList<Event> answer = session.turn(approval());

    // The model API needs every answer of a step together, so the model waits for the approval.
    assertThat(texts(reply)).doesNotContain("all done");
    assertThat(rootRequestsAfterTheReply).isEqualTo(1);
    assertThat(texts(answer)).contains("all done");
  }

  @Test
  public void answerToATasksOwnCallBesideALongRunningCall_withoutResumability_waitsForTheCall() {
    TestLlm workerModel =
        TestLlm.create(calls(pendingCall("w1")), finishTask("finish_w", "worker done"));
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does work.")
            .model(workerModel)
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool())
            .build();
    TestLlm rootModel = approveAndDelegate("a1");
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(rootModel)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool())
            .subAgents(worker)
            .build();
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false);
    session.advance(go());

    ImmutableList<Event> taskAnswered =
        session.turn(answer("w1", ImmutableMap.of("status", "approved"), "pendingTool"));
    int rootRequestsAfterTheTask = rootModel.getRequests().size();
    ImmutableList<Event> approved = session.turn(approval());

    // The task's answer finishes it, but the model waits for a1 to see both answers together.
    assertThat(texts(taskAnswered)).doesNotContain("all done");
    assertThat(rootRequestsAfterTheTask).isEqualTo(1);
    assertThat(texts(approved)).contains("all done");
  }

  @Test
  public void replyToATaskBesideALongRunningCallAfterAnEarlierAnswer_withoutResumability_waits() {
    TestLlm rootModel =
        TestLlm.create(
            calls(pendingCall("p1")),
            calls(
                pendingCall("a1"),
                FunctionCall.builder()
                    .id("t1")
                    .name("worker")
                    .args(ImmutableMap.of("request", "do it"))
                    .build()),
            createTextLlmResponse("all done"));
    WorkflowSession session =
        new WorkflowSession(
            approvingCoordinator("coordinator", rootModel, asksThenFinishes()),
            /* resumable= */ false);
    session.advance(go());
    // The answer to p1 resumes the same invocation, where the model delegates beside a1.
    session.advance(answer("p1", ImmutableMap.of("status", "approved"), "pendingTool"));

    ImmutableList<Event> reply = session.turn(userTurn("the second one"));
    int rootRequestsAfterTheReply = rootModel.getRequests().size();
    ImmutableList<Event> answer = session.turn(approval());

    // The earlier answer to p1 is no new answer, so the model still waits for a1.
    assertThat(texts(reply)).doesNotContain("all done");
    assertThat(rootRequestsAfterTheReply).isEqualTo(2);
    assertThat(texts(answer)).contains("all done");
  }

  @Test
  public void graphCoordinatorReplyToATaskBesideALongRunningCall_reachesTheTask() {
    TestLlm workerModel = asksThenFinishes();
    LlmAgent coordinator =
        approvingCoordinator("coordinator", approveAndDelegate("a1"), workerModel);
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    ImmutableList<Event> reply = session.turn(userTurn("the second one"));
    int workerRequestsAfterReply = workerModel.getRequests().size();
    ImmutableList<Event> answer = session.turn(approval());

    // The reply reaches the task while the workflow keeps waiting on the approval.
    assertThat(workerRequestsAfterReply).isEqualTo(2);
    assertThat(workerModel.getRequests().get(1).contents()).contains(userTurn("the second one"));
    assertThat(texts(reply)).doesNotContain("all done");
    assertNoEndOfAgent(reply, "wf");
    assertThat(texts(answer)).contains("all done");
  }

  @Test
  public void taskNodeReplyToItsTaskWhileItsCallIsOpen_reachesTheTask() {
    TestLlm workerModel = asksThenFinishes();
    TestLlm taskModel =
        TestLlm.create(
            calls(
                pendingCall("a1"),
                FunctionCall.builder()
                    .id("t1")
                    .name("worker")
                    .args(ImmutableMap.of("request", "do it"))
                    .build()),
            finishTask("finish_1", "all done"));
    LlmAgent outer =
        LlmAgent.builder()
            .name("outer")
            .model(taskModel)
            .description("Does outer.")
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool())
            .subAgents(task("worker", workerModel))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, outer)));
    session.advance(go());

    ImmutableList<Event> reply = session.turn(userTurn("the second one"));
    int workerRequestsAfterReply = workerModel.getRequests().size();
    int outerRequestsAfterReply = taskModel.getRequests().size();
    ImmutableList<Event> answer = session.turn(approval());

    // A task node has a scope of its own, so only a reply in its task's scope reaches the task.
    assertThat(workerRequestsAfterReply).isEqualTo(2);
    assertThat(workerModel.getRequests().get(1).contents()).contains(userTurn("the second one"));
    assertThat(outerRequestsAfterReply).isEqualTo(1);
    assertNoEndOfAgent(reply, "wf");
    assertThat(
            answer.stream()
                .flatMap(event -> event.functionCalls().stream())
                .map(call -> call.name().orElse("")))
        .contains("finish_task");
  }

  @Test
  public void taskNodeWithAHelperMessagedWhileACallIsOpen_keepsWaiting() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(TestLlm.create(createTextLlmResponse("a hint")))
            .description("Helps.")
            .mode(AgentMode.SINGLE_TURN)
            .build();
    TestLlm taskModel =
        TestLlm.create(
            createFunctionCallLlmResponse("h1", "helper", ImmutableMap.of("request", "hint?")),
            createFunctionCallLlmResponse("a1", "pendingTool", ImmutableMap.of("message", "ok?")),
            finishTask("finish_1", "done"));
    LlmAgent task =
        LlmAgent.builder()
            .name("task")
            .model(taskModel)
            .description("Does task.")
            .mode(AgentMode.TASK)
            .tools(pendingFunctionTool())
            .subAgents(helper)
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, task)));
    session.advance(go());

    ImmutableList<Event> message = session.turn(userTurn("any news?"));
    ImmutableList<Event> answer = session.turn(approval());

    // The message is not a reply to the helper, so the task waits without running again.
    assertThat(message.stream().filter(event -> event.author().equals("task"))).isEmpty();
    assertNoEndOfAgent(message, "wf");
    assertThat(answer.stream().flatMap(event -> event.output().stream()))
        .contains(ImmutableMap.of("result", "done"));
  }

  @Test
  public void graphCoordinatorWhoseTaskAsksAgain_answerToAnotherBranchLeavesItWaiting() {
    TestLlm workerModel =
        TestLlm.create(
            createTextLlmResponse("which one?"),
            createTextLlmResponse("which color?"),
            finishTask("finish_w", "done"));
    LlmAgent coordinator =
        approvingCoordinator("coordinator", approveAndDelegate("a1"), workerModel);
    Node other =
        new TestNode(
            "other",
            (ctx, input) ->
                Flowable.just(
                    RequestInput.builder().interruptId("ask_other").message("?").build()));
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, coordinator), new Edge(START, other)));
    session.advance(go());
    session.advance(userTurn("the second one"));

    ImmutableList<Event> answer =
        session.turn(
            answer("ask_other", ImmutableMap.of("ok", true), RequestInput.FUNCTION_CALL_NAME));

    // `other` finishes, while the task keeps its question and the workflow keeps waiting.
    assertThat(
            answer.stream()
                .filter(event -> pathOf(event).equals("wf@1/other@1"))
                .flatMap(event -> event.output().stream()))
        .containsExactly(ImmutableMap.of("ok", true));
    assertThat(workerModel.getRequests()).hasSize(2);
    assertNoEndOfAgent(answer, "wf");
  }

  private static ImmutableList<String> responseNames(Event event) {
    return event.functionResponses().stream()
        .flatMap(response -> response.name().stream())
        .collect(toImmutableList());
  }

  @Test
  public void confirmationAnsweredBeforeTheOtherOpenCall_runsTheConfirmedTool() {
    TestLlm model =
        TestLlm.create(
            calls(
                FunctionCall.builder()
                    .id("c1")
                    .name("echoTool")
                    .args(ImmutableMap.of("message", "hi"))
                    .build(),
                pendingCall("a1")),
            createTextLlmResponse("all done"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), confirmingEchoFunctionTool())
            .subAgents(task("worker", asksThenFinishes()))
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    FunctionCall confirmation =
        session.turn(go()).stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(onlyElement());

    ImmutableList<Event> confirmed =
        session.turn(
            answer(
                confirmation.id().orElseThrow(),
                ImmutableMap.of("confirmed", true),
                Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME));
    int requestsAfterConfirming = model.getRequests().size();
    ImmutableList<Event> answered = session.turn(approval());

    // The confirmed tool runs on the confirmation, while the model and checkpoint wait for a1.
    assertThat(
            confirmed.stream()
                .flatMap(event -> event.functionResponses().stream())
                .filter(response -> response.id().filter("c1"::equals).isPresent())
                .map(response -> response.response().orElse(ImmutableMap.of())))
        .containsExactly(ImmutableMap.of("message", "hi"));
    assertThat(requestsAfterConfirming).isEqualTo(1);
    assertNoEndOfAgent(confirmed, "coordinator");
    assertThat(responsesIn(model.getLastRequest())).contains(ImmutableMap.of("message", "hi"));
    assertThat(texts(answered)).contains("all done");
  }

  @Test
  public void chatNodeWithOneOfTwoOpenCallsAnswered_keepsItsCheckpointBack() {
    TestLlm model =
        TestLlm.create(
            calls(
                pendingCall("p1"),
                pendingCall("p2"),
                FunctionCall.builder()
                    .id("e1")
                    .name("echo_tool")
                    .args(ImmutableMap.of("x", 1))
                    .build()),
            createTextLlmResponse("all done"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(pendingFunctionTool(), new EchoTool())
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    ImmutableList<Event> first =
        session.turn(answer("p1", ImmutableMap.of("status", "approved"), "pendingTool"));
    int requestsAfterFirst = model.getRequests().size();
    ImmutableList<Event> second =
        session.turn(answer("p2", ImmutableMap.of("status", "approved"), "pendingTool"));

    // The e1 response leaves no call in the last two events, so only the open p2 holds it back.
    assertNoEndOfAgent(first, "coordinator");
    assertThat(requestsAfterFirst).isEqualTo(1);
    assertThat(texts(second)).contains("all done");
  }

  private static Content approval() {
    return answer("a1", ImmutableMap.of("status", "approved"), "pendingTool");
  }

  private static LlmAgent chat(TestLlm model, BaseAgent... subAgents) {
    return LlmAgent.builder()
        .name("coordinator")
        .model(model)
        .mode(AgentMode.CHAT)
        .subAgents(subAgents)
        .build();
  }

  private static LlmResponse delegate(String id, String agent, String request) {
    return createFunctionCallLlmResponse(id, agent, ImmutableMap.of("request", request));
  }

  private static LlmResponse finishTask(String id, String result) {
    return createFunctionCallLlmResponse(id, "finish_task", ImmutableMap.of("result", result));
  }

  private static Content userTurn(String text) {
    return Content.builder().role("user").parts(Part.fromText(text)).build();
  }

  private static ImmutableList<Map<String, Object>> responsesIn(LlmRequest request) {
    return request.contents().stream()
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .flatMap(part -> part.functionResponse().stream())
        .map(response -> response.response().orElse(ImmutableMap.of()))
        .collect(toImmutableList());
  }

  private static Content finishAndDelegate() {
    return Content.builder()
        .role("model")
        .parts(
            Part.builder()
                .functionCall(
                    FunctionCall.builder()
                        .id("finish_1")
                        .name("finish_task")
                        .args(ImmutableMap.of("result", "Too early.")))
                .build(),
            Part.builder()
                .functionCall(
                    FunctionCall.builder()
                        .id("t1")
                        .name("worker")
                        .args(ImmutableMap.of("request", "Book.")))
                .build())
        .build();
  }

  private static ImmutableList<Map<String, Object>> responsesTo(String id, List<Event> events) {
    return events.stream()
        .flatMap(event -> event.functionResponses().stream())
        .filter(response -> response.id().filter(id::equals).isPresent())
        .map(response -> response.response().orElse(ImmutableMap.of()))
        .collect(toImmutableList());
  }

  private static FunctionDeclaration declaration(TestLlm model, String name) {
    return model.getLastRequest().config().orElseThrow().tools().orElseThrow().stream()
        .flatMap(tool -> tool.functionDeclarations().orElse(ImmutableList.of()).stream())
        .filter(declaration -> declaration.name().filter(name::equals).isPresent())
        .collect(onlyElement());
  }
}
