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
import static com.google.adk.workflow.WorkflowResumeTesting.modelText;
import static com.google.adk.workflow.WorkflowResumeTesting.outputEventAt;
import static com.google.adk.workflow.WorkflowResumeTesting.pathOf;
import static com.google.adk.workflow.WorkflowResumeTesting.pathsOf;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.ToolExecutionMode;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.models.LlmRequest;
import com.google.adk.runner.Runner;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.workflow.WorkflowResumeTesting.WorkflowSession;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class LlmAgentModeTest {

  private static final Schema CITY_SCHEMA =
      Schema.builder()
          .type("OBJECT")
          .properties(ImmutableMap.of("city", Schema.builder().type("STRING").build()))
          .required(ImmutableList.of("city"))
          .build();

  @Test
  public void chatAgentNode_continuesTheConversationNextTurnWithoutRunningItsSuccessor() {
    TestLlm model =
        TestLlm.create(
            createTextLlmResponse("Which city?"), createTextLlmResponse("Paris is lovely."));
    LlmAgent guide = LlmAgent.builder().name("guide").model(model).mode(AgentMode.CHAT).build();
    Node after = emitter("after", "AFTER");
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, guide), new Edge(guide, after)));

    var firstTurn = session.turn(userText("Plan a trip"));
    var secondTurn = session.turn(userText("Paris"));

    assertThat(model.getLastRequest().contents())
        .containsExactly(userText("Plan a trip"), modelText("Which city?"), userText("Paris"))
        .inOrder();
    assertThat(pathsOf(firstTurn)).doesNotContain("wf@1/after@1");
    assertThat(pathsOf(secondTurn)).doesNotContain("wf@1/after@1");
  }

  @Test
  public void chatAgentInANestedWorkflow_letsTheOuterWorkflowGoOnEachTurn() {
    TestLlm model =
        TestLlm.create(
            createTextLlmResponse("Which city?"), createTextLlmResponse("Paris is lovely."));
    LlmAgent guide = LlmAgent.builder().name("guide").model(model).mode(AgentMode.CHAT).build();
    Node inner = workflow("inner", new Edge(START, guide));
    Node after = captureInput("after");
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, inner), new Edge(inner, after)));
    var firstTurn = session.turn(userText("Plan a trip"));

    var secondTurn = session.turn(userText("Paris"));

    // As in ADK Kotlin and Python, the nested workflow ends with the chat agent still open.
    assertThat(session.invocationIds()).hasSize(2);
    assertThat(model.getLastRequest().contents())
        .containsExactly(userText("Plan a trip"), modelText("Which city?"), userText("Paris"))
        .inOrder();
    assertThat(outputEventAt(firstTurn, "wf@1/after@1").output())
        .hasValue(Collections.singletonMap("received", null));
    assertThat(outputEventAt(secondTurn, "wf@1/after@1").output())
        .hasValue(Collections.singletonMap("received", null));
  }

  @Test
  public void taskAgentInANestedWorkflowRunWithRaiseOnWait_pausesItsCallerUntilTheTaskFinishes() {
    TestLlm model =
        TestLlm.create(
            createTextLlmResponse("Which city?"),
            createFunctionCallLlmResponse(
                "finish_1", "finish_task", ImmutableMap.of("result", "Booked Paris.")));
    LlmAgent booker = LlmAgent.builder().name("booker").model(model).mode(AgentMode.TASK).build();
    Node inner = workflow("inner", new Edge(START, booker));
    Node caller =
        dispatcher(
            "caller",
            (ctx, input) ->
                ctx.runNode(
                        inner, "Book a hotel", RunNodeConfig.builder().raiseOnWait(true).build())
                    .map(output -> "caller got " + output)
                    .defaultIfEmpty("caller got nothing")
                    .toFlowable());
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, caller)));
    var asked = session.turn(go());

    var finished = session.turn(userText("Paris"));

    // As in ADK Kotlin and Python, the task waits on the user inside the nested workflow.
    assertThat(asked.stream().filter(event -> event.output().isPresent())).isEmpty();
    assertThat(model.getLastRequest().contents())
        .containsExactly(userText("Book a hotel"), modelText("Which city?"), userText("Paris"))
        .inOrder();
    assertThat(outputEventAt(finished, "wf@1/caller@1").output())
        .hasValue("caller got {result=Booked Paris.}");
  }

  @Test
  public void sequenceNodeWithStepsWithoutAMode_runsItsStepsInItsOwnNode() {
    TestLlm firstModel = TestLlm.create("First.");
    TestLlm secondModel = TestLlm.create("Second.");
    SequentialAgent seq =
        SequentialAgent.builder()
            .name("seq")
            .subAgents(
                LlmAgent.builder().name("first").model(firstModel).build(),
                LlmAgent.builder().name("second").model(secondModel).build())
            .build();

    var events = new WorkflowSession(workflow(new Edge(START, seq))).turn(go());

    // A workflow agent node runs its steps as before; only an LlmAgent node takes a default mode.
    assertThat(firstModel.getRequests()).hasSize(1);
    assertThat(secondModel.getRequests()).hasSize(1);
    assertThat(pathsOf(events)).doesNotContain("wf@1/seq@1/first@1");
  }

  @Test
  public void agentWithSubAgentsButNoModeInANestedWorkflow_runsAsAChatAgent() {
    LlmAgent guide =
        LlmAgent.builder()
            .name("guide")
            .model(TestLlm.create("Hello!"))
            .subAgents(LlmAgent.builder().name("helper").model(TestLlm.create("ok")).build())
            .build();
    Node inner = workflow("inner", new Edge(START, guide));
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, inner), new Edge(inner, captureInput("after"))));

    var events = session.turn(userText("Plan a trip"));

    // It defaults to a chat agent, whose reply is not an output, so the outer successor gets none.
    assertThat(pathsOf(events)).contains("wf@1/inner@1/guide@1");
    assertThat(outputEventAt(events, "wf@1/after@1").output())
        .hasValue(Collections.singletonMap("received", null));
  }

  @Test
  public void chatAgentInAWorkflowThatARootNodeRuns_stillRuns() {
    LlmAgent guide = agent("guide", AgentMode.CHAT);
    Node inner = workflow("inner", new Edge(START, guide));
    Node root = dispatcher("root", (ctx, input) -> ctx.runNode(inner, input).toFlowable());

    var events = new WorkflowSession(root).turn(userText("Hi"));

    assertThat(pathsOf(events)).contains("root@1/inner@1/guide@1");
  }

  @Test
  public void finishedChatAgent_doesNotRunAgainWhenASiblingResumesFromAnInterrupt() {
    TestLlm model = TestLlm.create("Hello!", "Hello again!");
    LlmAgent guide = LlmAgent.builder().name("guide").model(model).mode(AgentMode.CHAT).build();
    WorkflowSession session =
        new WorkflowSession(
            workflow(new Edge(START, guide), new Edge(START, longRunningAsk("ask", "i1"))));
    session.advance(go());

    session.advance(answer("i1", ImmutableMap.of("ok", true)));

    assertThat(model.getRequests()).hasSize(1);
  }

  @Test
  public void chatAgentInATopLevelWorkflow_stillRuns() {
    LlmAgent guide = agent("guide", AgentMode.CHAT);

    var events = new WorkflowSession(workflow(new Edge(START, guide))).turn(userText("Hi"));

    assertThat(pathsOf(events)).contains("wf@1/guide@1");
  }

  @Test
  public void chatAgentFollowingANodeOtherThanStart_failsValidation() {
    LlmAgent guide = agent("guide", AgentMode.CHAT);
    Node source = emitter("source", "S");
    Edge first = new Edge(START, source);
    Edge second = new Edge(source, guide);

    GraphValidationException e =
        assertThrows(GraphValidationException.class, () -> workflow(first, second));

    assertThat(e).hasMessageThat().contains("AgentMode.CHAT following node 'source'");
  }

  @Test
  public void agentWithoutModeInATreeWithModes_isAChatAgent() {
    LlmAgent helper = agent("helper", AgentMode.SINGLE_TURN);
    LlmAgent worker = LlmAgent.builder().name("worker").model(TestLlm.create("ok")).build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(TestLlm.create("ok"))
            .subAgents(helper, worker)
            .build();

    assertThat(coordinator.waitForOutput()).isTrue();
    assertThat(worker.waitForOutput()).isTrue();
    assertThat(helper.waitForOutput()).isFalse();
  }

  @Test
  public void agentWithoutAMode_isSingleTurnAloneAndChatWithAParentOrSubAgents() {
    LlmAgent standalone = modeless("standalone");
    LlmAgent child = modeless("child");
    LlmAgent parent =
        LlmAgent.builder().name("parent").model(TestLlm.create("ok")).subAgents(child).build();

    assertThat(standalone.isChatNode()).isFalse();
    assertThat(standalone.waitForOutput()).isFalse();
    assertThat(parent.isChatNode()).isTrue();
    assertThat(child.isChatNode()).isTrue();
    assertThat(parent.waitForOutput()).isTrue();
  }

  @Test
  public void agentWithSubAgentsWithoutModeAfterAnotherNode_isRejectedAsAChatAgent() {
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(TestLlm.create("ok"))
            .subAgents(LlmAgent.builder().name("worker").model(TestLlm.create("ok")).build())
            .build();
    Node source = emitter("source", "S");

    // As in ADK Kotlin, an agent without a mode that has sub-agents is a chat agent.
    GraphValidationException error =
        assertThrows(
            GraphValidationException.class,
            () -> workflow(new Edge(START, source), new Edge(source, coordinator)));

    assertThat(error).hasMessageThat().contains("AgentMode.CHAT following node 'source'");
    assertThat(error).hasMessageThat().contains("because it has a parent or sub-agents");
  }

  @Test
  public void agentMadeAChatAgentAfterTheGraphWasBuilt_failsTheRun() {
    LlmAgent worker = LlmAgent.builder().name("worker").model(TestLlm.create("ok")).build();
    Node source = emitter("source", "S");
    Workflow graph = workflow(new Edge(START, source), new Edge(source, worker));
    LlmAgent unused =
        LlmAgent.builder()
            .name("coordinator")
            .model(TestLlm.create("ok"))
            .subAgents(worker, agent("helper", AgentMode.SINGLE_TURN))
            .build();

    Throwable error = new WorkflowSession(graph).failingTurn(go()).error();

    assertThat(error).isInstanceOf(GraphValidationException.class);
    assertThat(error).hasMessageThat().contains("AgentMode.CHAT following node 'source'");
    assertThat(error).hasMessageThat().contains("The agent has no mode");
  }

  @Test
  public void chatAgent_callsASingleTurnSubAgentAsAToolOnItsOwnBranch() {
    TestLlm helperModel = TestLlm.create(createTextLlmResponse("Paris"));
    LlmAgent helper = singleTurn("helper", helperModel);
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "call_1", "helper", ImmutableMap.of("request", "Capital of France?")),
            createTextLlmResponse("It is Paris."));
    LlmAgent coordinator = chat("coordinator", model, helper);

    var events = new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(helperModel.getLastRequest().contents())
        .containsExactly(userText("Capital of France?"));
    assertThat(functionResponses(model)).containsExactly(ImmutableMap.of("result", "Paris"));
    Event helperAnswer =
        events.stream()
            .filter(event -> event.author().equals("helper") && event.content().isPresent())
            .collect(onlyElement());
    assertThat(pathOf(helperAnswer)).isEqualTo("wf@1/coordinator@1/helper@call_1");
    assertThat(helperAnswer.branch()).hasValue("helper@call_1");
  }

  @Test
  public void singleTurnSubAgentThatWaitsOnTheUser_resumesWithTheAnswer() {
    TestLlm helperModel =
        TestLlm.create(
            createFunctionCallLlmResponse("ask_1", "pendingTool", ImmutableMap.of("message", "?")),
            createTextLlmResponse("Paris"));
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(helperModel)
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "call_1", "helper", ImmutableMap.of("request", "Capital of France?")),
            createTextLlmResponse("It is Paris."));
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, helper))));
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("status", "Paris"), "pendingTool"));

    assertThat(functionResponses(model)).containsExactly(ImmutableMap.of("result", "Paris"));
    assertThat(model.getRequests()).hasSize(2);
  }

  @Test
  public void toolBesideASingleTurnSubAgentThatWaits_runsOnceAcrossTheResume() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "ask_1", "pendingTool", ImmutableMap.of("message", "?")),
                    createTextLlmResponse("Paris")))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    Content bookAndAsk =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder().id("b1").name("book").args(ImmutableMap.of()))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("call_1")
                            .name("helper")
                            .args(ImmutableMap.of("request", "Capital?")))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(bookAndAsk), createTextLlmResponse("Booked, Paris."));
    AtomicInteger bookings = new AtomicInteger();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(countingTool("book", bookings))
            .subAgents(helper)
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    session.advance(go());

    session.advance(answer("ask_1", ImmutableMap.of("status", "Paris"), "pendingTool"));

    assertThat(bookings.get()).isEqualTo(1);
    assertThat(functionResponses(model))
        .containsExactly(ImmutableMap.of("result", "booked"), ImmutableMap.of("result", "Paris"));
  }

  @Test
  public void
      confirmedToolBesideAConfirmedSingleTurnSubAgentThatWaits_keepsItsAnswerAndResumesTheAgent() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "ask_1", "pendingTool", ImmutableMap.of("message", "?")),
                    createTextLlmResponse("Paris")))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    Content bookAndAsk =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder().id("b1").name("book").args(ImmutableMap.of()))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("call_1")
                            .name("helper")
                            .args(ImmutableMap.of("request", "Capital?")))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(bookAndAsk), createTextLlmResponse("Booked, Paris."));
    AtomicInteger bookings = new AtomicInteger();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(countingTool("book", bookings))
            .subAgents(helper)
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              if (toolContext.toolConfirmation().isPresent()) {
                return Maybe.empty();
              }
              toolContext.requestConfirmation("Approve?");
              return Maybe.just(ImmutableMap.of("error", "Needs approval."));
            })
            .build();
    WorkflowSession session = new WorkflowSession(workflow(new Edge(START, coordinator)));
    ImmutableList<Event> first = session.turn(go());
    ImmutableList<FunctionCall> confirmations =
        first.stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(toImmutableList());
    assertThat(confirmations).hasSize(2);
    session.advance(
        Content.builder()
            .role("user")
            .parts(
                confirmations.stream()
                    .map(call ->
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id(call.id().get())
                                    .name(call.name().get())
                                    .response(ImmutableMap.of("confirmed", true)))
                            .build())
                    .collect(toImmutableList()))
            .build());

    session.advance(answer("ask_1", ImmutableMap.of("status", "Paris"), "pendingTool"));

    assertThat(bookings.get()).isEqualTo(1);
    assertThat(functionResponses(model))
        .containsAtLeast(ImmutableMap.of("result", "booked"), ImmutableMap.of("result", "Paris"));
  }

  @Test
  public void
      sequentialConfirmedToolAfterAConfirmedSingleTurnSubAgentThatWaits_runsOnceAndResumes() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "ask_1", "pendingTool", ImmutableMap.of("message", "?")),
                    createTextLlmResponse("Paris")))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    Content bookAndAsk =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder().id("b1").name("book").args(ImmutableMap.of()))
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .id("call_1")
                            .name("helper")
                            .args(ImmutableMap.of("request", "Capital?")))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(createLlmResponse(bookAndAsk), createTextLlmResponse("Booked, Paris."));
    AtomicInteger bookings = new AtomicInteger();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .tools(countingTool("book", bookings))
            .subAgents(helper)
            .beforeToolCallback((invocationContext, tool, args, toolContext) -> {
              if (toolContext.toolConfirmation().isPresent()) {
                return Maybe.empty();
              }
              toolContext.requestConfirmation("Approve?");
              return Maybe.just(ImmutableMap.of("error", "Needs approval."));
            })
            .build();
    // Confirmed calls run in the confirmation request's order, which follows hash order and may put
    // helper first; book must still run exactly once.
    WorkflowSession session =
        new WorkflowSession(workflow(new Edge(START, coordinator)))
            .withRunConfig(
                RunConfig.builder().setToolExecutionMode(ToolExecutionMode.SEQUENTIAL).build());
    ImmutableList<Event> first = session.turn(go());
    ImmutableList<FunctionCall> confirmations =
        first.stream()
            .flatMap(event -> Functions.getAskUserConfirmationFunctionCalls(event).stream())
            .collect(toImmutableList());
    session.advance(
        Content.builder()
            .role("user")
            .parts(
                confirmations.stream()
                    .map(call ->
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id(call.id().get())
                                    .name(call.name().get())
                                    .response(ImmutableMap.of("confirmed", true)))
                            .build())
                    .collect(toImmutableList()))
            .build());

    session.advance(answer("ask_1", ImmutableMap.of("status", "Paris"), "pendingTool"));

    assertThat(bookings.get()).isEqualTo(1);
    assertThat(functionResponses(model))
        .containsAtLeast(ImmutableMap.of("result", "booked"), ImmutableMap.of("result", "Paris"));
  }

  @Test
  public void singleTurnSubAgentThatWaits_isNotHandledByAToolErrorCallback() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "ask_1", "pendingTool", ImmutableMap.of("message", "?"))))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("done"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(model)
            .mode(AgentMode.CHAT)
            .subAgents(helper)
            .onToolErrorCallback((context, tool, args, toolContext, error) ->
                Maybe.just(ImmutableMap.of("error", "handled")))
            .build();

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(model.getRequests()).hasSize(1);
  }

  @Test
  public void transferTarget_doesNotSeeASingleTurnToolsSubBranch() {
    TestLlm otherModel = TestLlm.create(createTextLlmResponse("Hi."));
    LlmAgent other = LlmAgent.builder().name("other").model(otherModel).build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createFunctionCallLlmResponse(
                "call_2", "transfer_to_agent", ImmutableMap.of("agent_name", "other")));
    LlmAgent coordinator =
        chat(
            "coordinator",
            model,
            singleTurn("helper", TestLlm.create(createTextLlmResponse("Paris"))),
            other);

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(otherModel.getLastRequest().contents().toString()).doesNotContain("[helper]");
  }

  @Test
  public void nodeFromAnotherAgentTree_doesNotSeeASingleTurnToolsSubBranch() {
    TestLlm step1Model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("Done."));
    LlmAgent step1 =
        LlmAgent.builder()
            .name("step1")
            .model(step1Model)
            .mode(AgentMode.SINGLE_TURN)
            .subAgents(singleTurn("helper", TestLlm.create(createTextLlmResponse("Paris"))))
            .build();
    TestLlm step2Model = TestLlm.create(createTextLlmResponse("Hi."));
    LlmAgent step2 = LlmAgent.builder().name("step2").model(step2Model).build();

    new WorkflowSession(workflow(new Edge(START, step1), new Edge(step1, step2))).advance(go());

    assertThat(step2Model.getLastRequest().contents().toString()).doesNotContain("[helper]");
  }

  @Test
  public void chatAgent_offersASingleTurnSubAgentAsAToolRatherThanATransferTarget() {
    TestLlm model = TestLlm.create(createTextLlmResponse("Hi."));
    LlmAgent coordinator =
        chat(
            "coordinator",
            model,
            singleTurn("helper", TestLlm.create("ok")),
            LlmAgent.builder().name("other").model(TestLlm.create("ok")).build());

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    LlmRequest request = model.getLastRequest();
    assertThat(request.tools().keySet()).containsAtLeast("helper", "transfer_to_agent");
    assertThat(String.join("\n", request.getSystemInstructions())).contains("Agent name: other");
    assertThat(String.join("\n", request.getSystemInstructions()))
        .doesNotContain("Agent name: helper");
  }

  @Test
  public void chatAgent_cannotTransferToASingleTurnSubAgent() {
    TestLlm helperModel = TestLlm.create(createTextLlmResponse("Paris"));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "call_1", "transfer_to_agent", ImmutableMap.of("agent_name", "helper")),
            createTextLlmResponse("done"));
    LlmAgent coordinator = chat("coordinator", model, singleTurn("helper", helperModel));

    var unused = new WorkflowSession(workflow(new Edge(START, coordinator))).turn(go());

    assertThat(helperModel.getRequests()).isEmpty();
  }

  @Test
  public void chatAgentInANonResumableApp_cannotTransferToASingleTurnSubAgent() {
    TestLlm helperModel = TestLlm.create(createTextLlmResponse("Paris"));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "call_1", "transfer_to_agent", ImmutableMap.of("agent_name", "helper")),
            createTextLlmResponse("done"));
    // A regular peer makes the agent offer transfer_to_agent at all.
    LlmAgent coordinator =
        chat(
            "coordinator",
            model,
            singleTurn("helper", helperModel),
            LlmAgent.builder().name("other").model(TestLlm.create("ok")).build());

    var failed =
        new WorkflowSession(workflow(new Edge(START, coordinator)), /* resumable= */ false)
            .failingTurn(go());

    assertThat(helperModel.getRequests()).isEmpty();
    assertThat(failed.error()).hasMessageThat().contains("Cannot transfer to 'helper'");
  }

  @Test
  public void singleTurnSubAgentWithAnInputSchema_getsTheArgsAsItsInput() {
    TestLlm helperModel = TestLlm.create(createTextLlmResponse("Sunny"));
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(helperModel)
            .mode(AgentMode.SINGLE_TURN)
            .inputSchema(CITY_SCHEMA)
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("city", "Paris")),
            createTextLlmResponse("done"));

    new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, helper))))
        .advance(go());

    assertThat(helperModel.getLastRequest().contents())
        .containsExactly(userText("{\"city\":\"Paris\"}"));
  }

  @Test
  public void singleTurnSubAgentWithAnInputSchema_getsTheDefaultsOfOmittedArgs() {
    TestLlm helperModel = TestLlm.create(createTextLlmResponse("Sunny"));
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(helperModel)
            .mode(AgentMode.SINGLE_TURN)
            .inputSchema(
                CITY_SCHEMA.toBuilder()
                    .properties(
                        ImmutableMap.of(
                            "city",
                            Schema.builder().type("STRING").build(),
                            "unit",
                            Schema.builder().type("STRING").default_("celsius").build()))
                    .build())
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("city", "Paris")),
            createTextLlmResponse("done"));

    new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, helper))))
        .advance(go());

    assertThat(helperModel.getLastRequest().contents())
        .containsExactly(userText("{\"city\":\"Paris\",\"unit\":\"celsius\"}"));
  }

  @Test
  public void agent_doesNotListASingleTurnPeerAsATransferTarget() {
    LlmAgent agent = LlmAgent.builder().name("agent").model(TestLlm.create("ok")).build();
    LlmAgent peer = LlmAgent.builder().name("peer").model(TestLlm.create("ok")).build();
    LlmAgent helper = singleTurn("helper", TestLlm.create("ok"));
    LlmAgent unused =
        LlmAgent.builder()
            .name("parent")
            .model(TestLlm.create("ok"))
            .subAgents(agent, peer, helper)
            .build();

    assertThat(agent.transferTargets().stream().map(BaseAgent::name))
        .containsExactly("peer", "parent");
  }

  @Test
  public void singleTurnSubAgentWithAMapOutput_answersWithThatMap() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(TestLlm.create(createTextLlmResponse("{\"city\": \"Paris\"}")))
            .mode(AgentMode.SINGLE_TURN)
            .outputSchema(CITY_SCHEMA)
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("done"));

    new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, helper))))
        .advance(go());

    assertThat(functionResponses(model)).containsExactly(ImmutableMap.of("city", "Paris"));
  }

  @Test
  public void singleTurnSubAgentWithoutOutput_answersWithANullResult() {
    LlmAgent helper =
        singleTurn(
            "helper",
            TestLlm.create(createFunctionCallLlmResponse("x", "missing", ImmutableMap.of())));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("done"));

    new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, helper))))
        .advance(go());

    assertThat(onlyResult(model)).isNull();
  }

  @Test
  public void singleTurnSubAgent_argsThatDoNotMatchItsInputSchema_answerWithAnError() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .model(TestLlm.create("ok"))
            .mode(AgentMode.SINGLE_TURN)
            .inputSchema(CITY_SCHEMA)
            .build();
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("town", "Paris")),
            createTextLlmResponse("done"));

    new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, helper))))
        .advance(go());

    assertThat(onlyResult(model)).startsWith("Error validating input:");
  }

  @Test
  public void failingSingleTurnSubAgent_answersWithAnError() {
    LlmAgent helper =
        singleTurn("helper", TestLlm.create(null, new IllegalStateException("model down")));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("done"));

    new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, helper))))
        .advance(go());

    assertThat(onlyResult(model)).startsWith("Error running sub-agent:");
  }

  @Test
  public void singleTurnSubAgentOfARootNodeAgent_runsAsATool() {
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("done"));
    LlmAgent coordinator =
        chat(
            "coordinator",
            model,
            singleTurn("helper", TestLlm.create(createTextLlmResponse("Paris"))));

    new WorkflowSession(coordinator).advance(go());

    assertThat(onlyResult(model)).isEqualTo("Paris");
  }

  @Test
  public void singleTurnSubAgentUnderAClassicRootAgent_isRejectedWhenTheRunnerIsBuilt() {
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(TestLlm.create("ok"))
            .subAgents(singleTurn("helper", TestLlm.create("Paris")))
            .build();

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                Runner.builder()
                    .app(App.builder().name("app").rootAgent(coordinator).build())
                    .build());

    assertThat(error).hasMessageThat().contains("Agents [helper] set a mode");
  }

  @Test
  public void singleTurnToolOfATransferTarget_runsInTheTargetsNode() {
    TestLlm specialistModel =
        TestLlm.create(
            createFunctionCallLlmResponse("call_1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("done"));
    LlmAgent specialist =
        chat(
            "specialist",
            specialistModel,
            singleTurn("helper", TestLlm.create(createTextLlmResponse("ok"))));
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "t_1", "transfer_to_agent", ImmutableMap.of("agent_name", "specialist")));

    new WorkflowSession(workflow(new Edge(START, chat("coordinator", model, specialist))))
        .advance(go());

    // The workflow runs a transfer target as its own node, so its single-turn tool can run.
    assertThat(onlyResult(specialistModel)).isEqualTo("ok");
  }

  @Test
  public void singleTurnSubAgent_callIdThatCannotBeARunId_answersWithAnError() {
    TestLlm model =
        TestLlm.create(
            createFunctionCallLlmResponse("1", "helper", ImmutableMap.of("request", "hi")),
            createTextLlmResponse("done"));
    LlmAgent coordinator = chat("coordinator", model, singleTurn("helper", TestLlm.create("ok")));

    new WorkflowSession(workflow(new Edge(START, coordinator))).advance(go());

    assertThat(onlyResult(model))
        .isEqualTo("Error running sub-agent: runId \"1\" must contain a non-digit character.");
  }

  /** Returns a tool named {@code name} that counts its runs in {@code runs}. */
  private static BaseTool countingTool(String name, AtomicInteger runs) {
    return new BaseTool(name, "Counts its runs.") {
      @Override
      public Optional<FunctionDeclaration> declaration() {
        return Optional.of(FunctionDeclaration.builder().name(name).build());
      }

      @Override
      public Single<Map<String, Object>> runAsync(
          Map<String, Object> args, ToolContext toolContext) {
        runs.incrementAndGet();
        return Single.just(ImmutableMap.of("result", "booked"));
      }
    };
  }

  @Test
  public void taskSubAgentWithADottedName_isRejected() {
    LlmAgent worker = agent("billing.desk", AgentMode.TASK);
    TestLlm model = TestLlm.create("ok");

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> chat("coordinator", model, worker));

    assertThat(e).hasMessageThat().contains("'billing.desk'");
  }

  @Test
  public void singleTurnSubAgentWithADottedName_isRejected() {
    LlmAgent helper = agent("notes.writer", AgentMode.SINGLE_TURN);
    TestLlm model = TestLlm.create("ok");

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> chat("coordinator", model, helper));

    assertThat(e).hasMessageThat().contains("'notes.writer'");
  }

  @Test
  public void rejectedAgent_leavesItsSubAgentsWithoutAParent() {
    LlmAgent sibling = agent("valid_worker", AgentMode.TASK);
    LlmAgent dotted = agent("billing.desk", AgentMode.TASK);
    TestLlm model = TestLlm.create("ok");

    assertThrows(IllegalArgumentException.class, () -> chat("coordinator", model, sibling, dotted));

    assertThat(sibling.parentAgent()).isNull();
  }

  @Test
  public void chatOrModelessSubAgentWithADottedName_isAllowed() {
    LlmAgent parent =
        chat(
            "coordinator",
            TestLlm.create("ok"),
            agent("billing.desk", AgentMode.CHAT),
            modeless("notes.writer"));

    assertThat(parent.subAgents()).hasSize(2);
  }

  @Test
  public void graphWithADottedAgentBelowAnAgentNode_failsValidation() {
    LlmAgent child =
        LlmAgent.builder()
            .name("support")
            .model(TestLlm.create("ok"))
            .subAgents(modeless("billing.desk"))
            .build();
    LlmAgent lead = chat("lead", TestLlm.create("ok"), child);
    Edge edge = new Edge(START, lead);

    GraphValidationException e = assertThrows(GraphValidationException.class, () -> workflow(edge));

    assertThat(e)
        .hasMessageThat()
        .contains("Agents [billing.desk] that graph node 'lead' can hand off to");
  }

  @Test
  public void graphWithADottedAgentBelowAParallelAgentNode_failsValidation() {
    LlmAgent lead = chat("lead", TestLlm.create("ok"), modeless("billing.desk"));
    Edge edge = new Edge(START, ParallelWorkers.parallelNode(ParallelWorkers.parallelNode(lead)));

    GraphValidationException e = assertThrows(GraphValidationException.class, () -> workflow(edge));

    assertThat(e).hasMessageThat().contains("[billing.desk]");
  }

  @Test
  public void graphWithADottedAgentThatRunsInline_passesValidation() {
    SequentialAgent pipeline =
        SequentialAgent.builder().name("pipeline").subAgents(modeless("billing.desk")).build();
    LlmAgent lead = chat("lead", TestLlm.create("ok"), pipeline);

    // Building the workflow does not throw.
    var unused = workflow(new Edge(START, lead));
  }

  @Test
  public void graphWithADottedAgentBelowASingleTurnNode_passesValidation() {
    // A single-turn node runs its handoff target inline.
    LlmAgent lead =
        LlmAgent.builder()
            .name("lead")
            .model(TestLlm.create("ok"))
            .mode(AgentMode.SINGLE_TURN)
            .subAgents(modeless("billing.desk"))
            .build();

    // Building the workflow does not throw.
    var unused = workflow(new Edge(START, lead));
  }

  @Test
  public void graphWithADottedPeerOfAnAgentNode_failsValidation() {
    LlmAgent lead = chat("lead", TestLlm.create("ok"));
    LlmAgent unusedRoot = chat("root", TestLlm.create("ok"), lead, modeless("billing.desk"));
    Edge edge = new Edge(START, lead);

    GraphValidationException e = assertThrows(GraphValidationException.class, () -> workflow(edge));

    assertThat(e).hasMessageThat().contains("[billing.desk]");
  }

  @Test
  public void graphWithADottedAgentBelowATaskPeer_passesValidation() {
    LlmAgent lead =
        LlmAgent.builder()
            .name("lead")
            .model(TestLlm.create("ok"))
            .mode(AgentMode.CHAT)
            .disallowTransferToParent(true)
            .build();
    LlmAgent peerTask =
        LlmAgent.builder()
            .name("peer_task")
            .model(TestLlm.create("ok"))
            .mode(AgentMode.TASK)
            .subAgents(modeless("billing.desk"))
            .build();
    LlmAgent unusedRoot = chat("root", TestLlm.create("ok"), lead, peerTask);

    // A task peer is not a handoff target, and the parent is out of reach, so are its sub-agents.
    var unused = workflow(new Edge(START, lead));
  }

  @Test
  public void graphWithADottedAgentBelowATaskSubAgent_failsValidation() {
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .model(TestLlm.create("ok"))
            .mode(AgentMode.TASK)
            .subAgents(modeless("billing.desk"))
            .build();
    LlmAgent lead = chat("lead", TestLlm.create("ok"), worker);
    Edge edge = new Edge(START, lead);

    // The delegated task runs as a child node and can hand off to its own sub-agents.
    GraphValidationException e = assertThrows(GraphValidationException.class, () -> workflow(edge));

    assertThat(e).hasMessageThat().contains("[billing.desk]");
  }

  @Test
  public void graphWithADottedParentOfAnAgentNode_failsValidation() {
    LlmAgent lead = chat("lead", TestLlm.create("ok"));
    LlmAgent unusedRoot = chat("front.desk", TestLlm.create("ok"), lead);
    Edge edge = new Edge(START, lead);

    GraphValidationException e = assertThrows(GraphValidationException.class, () -> workflow(edge));

    assertThat(e).hasMessageThat().contains("[front.desk]");
  }

  @Test
  public void graphWithADottedAgentThatTheNodeCannotReach_passesValidation() {
    LlmAgent lead =
        LlmAgent.builder()
            .name("lead")
            .model(TestLlm.create("ok"))
            .mode(AgentMode.CHAT)
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent unusedRoot = chat("root", TestLlm.create("ok"), lead, modeless("billing.desk"));

    // Building the workflow does not throw.
    var unused = workflow(new Edge(START, lead));
  }

  @Test
  public void graphWithADottedParentThatIsNotAnLlmAgent_passesValidation() {
    LlmAgent lead = chat("lead", TestLlm.create("ok"));
    SequentialAgent unusedParent =
        SequentialAgent.builder().name("intake.flow").subAgents(lead).build();

    // An agent can hand off only to an LlmAgent parent, so this one is out of its reach.
    var unused = workflow(new Edge(START, lead));
  }

  @Test
  public void standaloneNodeThatGainsAParentWithADottedPeerLater_failsWhenTheWorkflowRuns() {
    LlmAgent lead = modeless("lead");
    Workflow workflow = workflow(new Edge(START, lead));
    LlmAgent unusedRoot = chat("root", TestLlm.create("ok"), lead, modeless("billing.desk"));

    Throwable error = new WorkflowSession(workflow).failingTurn(go()).error();

    // The graph passed validation while lead stood alone; its new peer is caught when it runs.
    assertThat(error).isInstanceOf(GraphValidationException.class);
    assertThat(error).hasMessageThat().contains("[billing.desk]");
  }

  @Test
  public void graphWithADottedAgentInATreeWithoutModes_failsValidation() {
    LlmAgent lead =
        LlmAgent.builder()
            .name("lead")
            .model(TestLlm.create("ok"))
            .subAgents(modeless("billing.desk"))
            .build();

    // As in ADK Kotlin, the chat agent's sub-agents can run as nodes, so their names must fit.
    GraphValidationException error =
        assertThrows(GraphValidationException.class, () -> workflow(new Edge(START, lead)));

    assertThat(error).hasMessageThat().contains("[billing.desk]");
  }

  private static LlmAgent chat(String name, TestLlm model, BaseAgent... subAgents) {
    return LlmAgent.builder()
        .name(name)
        .model(model)
        .mode(AgentMode.CHAT)
        .subAgents(subAgents)
        .build();
  }

  private static LlmAgent singleTurn(String name, TestLlm model) {
    return LlmAgent.builder().name(name).model(model).mode(AgentMode.SINGLE_TURN).build();
  }

  /** Returns the function responses in the last request {@code model} got. */
  private static ImmutableList<Map<String, Object>> functionResponses(TestLlm model) {
    return model.getLastRequest().contents().stream()
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .flatMap(part -> part.functionResponse().stream())
        .map(response -> response.response().orElse(ImmutableMap.of()))
        .collect(toImmutableList());
  }

  private static String onlyResult(TestLlm model) {
    return (String) functionResponses(model).stream().collect(onlyElement()).get("result");
  }

  private static LlmAgent modeless(String name) {
    return LlmAgent.builder().name(name).model(TestLlm.create("ok")).build();
  }

  private static LlmAgent agent(String name, AgentMode mode) {
    return LlmAgent.builder().name(name).model(TestLlm.create("ok")).mode(mode).build();
  }

  private static Content userText(String text) {
    return Content.builder().role("user").parts(Part.fromText(text)).build();
  }
}
