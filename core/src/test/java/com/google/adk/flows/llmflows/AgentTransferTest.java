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

import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.adk.testing.TestUtils.simplifyEvents;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequest;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.LoopAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestUtils.EchoTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.processors.PublishProcessor;
import io.reactivex.rxjava3.processors.UnicastProcessor;
import io.reactivex.rxjava3.schedulers.TestScheduler;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class AgentTransferTest {
  public static Part createTransferCallPart(String agentName) {
    return Part.fromFunctionCall("transfer_to_agent", ImmutableMap.of("agent_name", agentName));
  }

  public static Part createTransferResponsePart() {
    return Part.fromFunctionResponse("transfer_to_agent", ImmutableMap.<String, Object>of());
  }

  // Helper tool for testing LoopAgent
  public static class ExitLoopTool extends BaseTool {
    public ExitLoopTool() {
      super("exit_loop", "Exits the current loop.");
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
      return Optional.of(
          FunctionDeclaration.builder()
              .name(name())
              .description(description())
              .parameters(Schema.builder().type("OBJECT").build()) // No parameters needed
              .build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      toolContext.setActions(toolContext.actions().toBuilder().escalate(true).build());
      return Single.just(ImmutableMap.of());
    }
  }

  // Order is load-bearing: this list is rendered into the model's transfer instruction.
  @Test
  public void transferTargets_ordersSubAgentsThenParentThenPeers() {
    LlmAgent child =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("child")
            .build();
    LlmAgent peerA =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("peer_a")
            .build();
    LlmAgent subject =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("subject")
            .subAgents(child)
            .build();
    LlmAgent peerB =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("peer_b")
            .build();
    LlmAgent unused =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("parent")
            .subAgents(peerA, subject, peerB)
            .build();

    assertThat(AgentTransfer.transferTargets(subject).stream().map(BaseAgent::name))
        .containsExactly("child", "parent", "peer_a", "peer_b")
        .inOrder();
  }

  @Test
  public void transferTargets_disallowedParentAndPeers_returnsOnlySubAgents() {
    LlmAgent child =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("child")
            .build();
    LlmAgent peer =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused"))).name("peer").build();
    LlmAgent subject =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("subject")
            .subAgents(child)
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent unused =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("parent")
            .subAgents(subject, peer)
            .build();

    assertThat(AgentTransfer.transferTargets(subject).stream().map(BaseAgent::name))
        .containsExactly("child");
  }

  @Test
  public void transferTargets_noLlmAgentParent_returnsOnlySubAgents() {
    LlmAgent child =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("child")
            .build();
    LlmAgent subject =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("unused")))
            .name("subject")
            .subAgents(child)
            .build();

    assertThat(AgentTransfer.transferTargets(subject).stream().map(BaseAgent::name))
        .containsExactly("child");
  }

  @Test
  public void transferToAgent_onTheNodePath_offersOnlyItsTargetsAsAgentNames() {
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(Content.fromParts(createTransferCallPart("subject"))),
            createTextLlmResponse("done"));
    LlmAgent child = createTestAgentBuilder(testLlm).name("child").build();
    LlmAgent peer = createTestAgentBuilder(testLlm).name("peer").build();
    LlmAgent booker = createTestAgentBuilder(testLlm).name("booker").mode(AgentMode.TASK).build();
    LlmAgent subject = createTestAgentBuilder(testLlm).name("subject").subAgents(child).build();
    LlmAgent parent =
        createTestAgentBuilder(testLlm).name("parent").subAgents(subject, peer, booker).build();
    Runner runner =
        Runner.builder().app(App.builder().name("app").rootNode(parent).build()).build();
    Session session = runner.sessionService().createSession("app", "user").blockingGet();

    runner
        .runAsync(session.userId(), session.id(), Content.fromParts(Part.fromText("hi")))
        .blockingSubscribe();

    // As in Python, the model can only name allowed transfer targets, not a task agent.
    assertThat(transferAgentNames(testLlm.getRequests().get(0)))
        .hasValue(ImmutableList.of("subject", "peer"));
    assertThat(transferAgentNames(testLlm.getRequests().get(1)))
        .hasValue(ImmutableList.of("child", "parent", "peer"));
  }

  @Test
  public void transferToAgent_onTheClassicFlow_keepsItsDeclaration() {
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent child = createTestAgentBuilder(testLlm).name("child").build();
    LlmAgent parent = createTestAgentBuilder(testLlm).name("parent").subAgents(child).build();
    InMemoryRunner runner = new InMemoryRunner(parent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    runner
        .runAsync(session.userId(), session.id(), Content.fromParts(Part.fromText("hi")))
        .blockingSubscribe();

    assertThat(transferDeclaration(testLlm.getRequests().get(0)))
        .isEqualTo(
            FunctionTool.create(AgentTransfer.class, "transferToAgent")
                .declaration()
                .orElseThrow());
  }

  private static FunctionDeclaration transferDeclaration(LlmRequest request) {
    return request.config().orElseThrow().tools().orElseThrow().stream()
        .flatMap(tool -> tool.functionDeclarations().orElse(ImmutableList.of()).stream())
        .filter(declaration -> declaration.name().filter("transfer_to_agent"::equals).isPresent())
        .collect(onlyElement());
  }

  private static Optional<List<String>> transferAgentNames(LlmRequest request) {
    return transferDeclaration(request)
        .parameters()
        .orElseThrow()
        .properties()
        .orElseThrow()
        .get("agent_name")
        .enum_();
  }

  @Test
  public void runLive_transferToAgent_closesConnection() throws Exception {
    // Arrange
    Content transferCallContent = Content.fromParts(createTransferCallPart("sub_agent_1"));
    Content response1 = Content.fromParts(Part.fromText("response1"));

    CompletableSubject subAgentDone = CompletableSubject.create();
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(transferCallContent)),
            Flowable.just(createLlmResponse(response1)).concatWith(subAgentDone.toFlowable()));

    LlmAgent subAgent1 = createTestAgentBuilder(testLlm).name("sub_agent_1").build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);

    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    // Act
    TestSubscriber<Event> testSubscriber =
        runner
            .runLive(invocationContext.session(), liveRequestQueue, RunConfig.builder().build())
            .test();
    liveRequestQueue.content(Content.fromParts(Part.fromText("hi")));
    testSubscriber.awaitCount(3).assertValueCount(3);
    // Counted while the sub-agent's call is still up, so only the transfer has closed one.
    long closedConnectionsCount =
        testLlm.getLiveRequestHistory().stream().filter(LiveRequest::shouldClose).count();
    subAgentDone.onComplete();
    testSubscriber.await();

    // Assert
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values()))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1: response1")
        .inOrder();
    assertThat(closedConnectionsCount).isEqualTo(1);
    // The sub-agent's call closes when its model stream ends.
    assertThat(testLlm.getLiveRequestHistory().stream().filter(LiveRequest::shouldClose).count())
        .isEqualTo(2);
  }

  @Test
  public void runLive_transferToAgent_nextAgentHistoryIncludesUserContent() throws Exception {
    UnicastProcessor<LlmResponse> rootResponses = UnicastProcessor.create();
    TestLlm testLlm =
        createTestLlm(
            rootResponses,
            Flowable.just(createLlmResponse(Content.fromParts(Part.fromText("response1")))));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").executor(Runnable::run).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .executor(Runnable::run)
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);
    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner
            .runLive(invocationContext.session(), liveRequestQueue, RunConfig.builder().build())
            .test();
    liveRequestQueue.content(Content.fromParts(Part.fromText("hi")));
    rootResponses.onNext(
        createLlmResponse(Content.fromParts(createTransferCallPart("sub_agent_1"))));
    rootResponses.onComplete();
    testSubscriber.await();

    testSubscriber.assertComplete();
    Content userContent = Content.builder().role("user").parts(Part.fromText("hi")).build();
    assertThat(testLlm.getRequests().get(1).contents()).contains(userContent);
    Session session =
        runner
            .sessionService()
            .getSession(
                invocationContext.session().appName(),
                invocationContext.session().userId(),
                invocationContext.session().id(),
                Optional.empty())
            .blockingGet();
    assertThat(
            session.immutableEvents().stream()
                .filter(event -> event.author().equals("user"))
                .map(event -> event.content().get()))
        .containsExactly(userContent);
  }

  @Test
  public void runLive_transferToAgentAndBack_sendsEachFunctionResponseOnce() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(
                createLlmResponse(Content.fromParts(createTransferCallPart("sub_agent_1")))),
            Flowable.just(
                createLlmResponse(
                    Content.fromParts(Part.fromFunctionCall("echo_tool", ImmutableMap.of()))),
                createLlmResponse(Content.fromParts(createTransferCallPart("root_agent")))),
            Flowable.just(createLlmResponse(Content.fromParts(Part.fromText("response1")))));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1")
            .executor(Runnable::run)
            .tools(new EchoTool())
            .build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .executor(Runnable::run)
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);
    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner
            .runLive(invocationContext.session(), liveRequestQueue, RunConfig.builder().build())
            .test();
    liveRequestQueue.content(Content.fromParts(Part.fromText("hi")));
    testSubscriber.await();

    testSubscriber.assertComplete();
    assertThat(
            testLlm.getLiveRequestHistory().stream()
                .flatMap(request -> request.content().stream())
                .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                .flatMap(part -> part.functionResponse().stream())
                .map(response -> response.name().get()))
        .containsExactly("transfer_to_agent", "echo_tool", "transfer_to_agent")
        .inOrder();
  }

  @Test
  public void runLive_transferWhileSendsRunOnWorker_sendsTransferResponseBeforeClosing()
      throws Exception {
    ScheduledExecutorService sender = Executors.newSingleThreadScheduledExecutor();
    // Prevent the close timeout from firing so only sending the response ends the wait.
    TestScheduler frozenClock = new TestScheduler();
    RxJavaPlugins.setComputationSchedulerHandler(unused -> frozenClock);
    try {
      TestLlm testLlm =
          createTestLlm(
              Flowable.just(
                  createLlmResponse(Content.fromParts(createTransferCallPart("sub_agent_1")))),
              Flowable.just(createLlmResponse(Content.fromParts(Part.fromText("response1")))));
      LlmAgent subAgent1 =
          createTestAgentBuilder(testLlm).name("sub_agent_1").executor(Runnable::run).build();
      LlmAgent rootAgent =
          createTestAgentBuilder(testLlm)
              .name("root_agent")
              // Sends lag on a worker, so a close that does not wait for them comes first.
              .executor(command -> {
                ScheduledFuture<?> unused = sender.schedule(command, 100, MILLISECONDS);
              })
              .subAgents(ImmutableList.of(subAgent1))
              .build();
      InvocationContext invocationContext = createInvocationContext(rootAgent);
      Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());

      TestSubscriber<Event> testSubscriber =
          runner
              .runLive(
                  invocationContext.session(), new LiveRequestQueue(), RunConfig.builder().build())
              .test();
      assertThat(testSubscriber.await(5, SECONDS)).isTrue();

      testSubscriber.assertComplete();
      List<LiveRequest> history = testLlm.getLiveRequestHistory();
      int transferResponse =
          Iterables.indexOf(
              history,
              request ->
                  request.content().stream()
                      .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                      .flatMap(part -> part.functionResponse().stream())
                      .anyMatch(response -> response.name().get().equals("transfer_to_agent")));
      // The root agent's connection gets the response before it closes.
      assertThat(transferResponse).isAtLeast(0);
      assertThat(transferResponse).isLessThan(Iterables.indexOf(history, LiveRequest::shouldClose));
    } finally {
      RxJavaPlugins.setComputationSchedulerHandler(null);
      sender.shutdownNow();
    }
  }

  /** A streaming tool whose updates are sent by the test. */
  public static final class StreamingSource {
    final PublishProcessor<Object> updates = PublishProcessor.create();
    final AtomicBoolean started = new AtomicBoolean();

    public Flowable<Object> monitor() {
      return updates.doOnSubscribe(unused -> started.set(true));
    }
  }

  @Test
  public void runLive_transfer_stopsStreamingToolsOfPreviousAgent() throws Exception {
    StreamingSource source = new StreamingSource();
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(
                createLlmResponse(
                    Content.fromParts(Part.fromFunctionCall("monitor", ImmutableMap.of()))),
                createLlmResponse(Content.fromParts(createTransferCallPart("sub_agent_1")))),
            Flowable.just(createTextLlmResponse("response1")).concatWith(Flowable.never()));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").executor(Runnable::run).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .executor(Runnable::run)
            .tools(FunctionTool.create(source, "monitor"))
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);
    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());

    TestSubscriber<Event> testSubscriber =
        runner
            .runLive(
                invocationContext.session(),
                new LiveRequestQueue(),
                RunConfig.builder().setStreamingMode(StreamingMode.BIDI).build())
            .test();
    testSubscriber.awaitCount(5);
    assertThat(simplifyEvents(testSubscriber.values())).contains("sub_agent_1: response1");
    source.updates.onNext(ImmutableMap.of("update", "after transfer"));

    assertThat(testLlm.getFunctionResponses("monitor"))
        .doesNotContain(ImmutableMap.of("update", "after transfer"));
    assertThat(source.started.get()).isTrue();
    assertThat(source.updates.hasSubscribers()).isFalse();
    testSubscriber.cancel();
  }

  @Test
  public void runLive_transferAfterTwoCallsOfOneStreamingTool_deliversNoLaterMessage()
      throws Exception {
    StreamingSource source = new StreamingSource();
    Event message =
        Event.builder().content(Content.fromParts(Part.fromText("after transfer"))).build();
    LlmResponse call =
        createLlmResponse(Content.fromParts(Part.fromFunctionCall("monitor", ImmutableMap.of())));
    UnicastProcessor<LlmResponse> subAgentResponses = UnicastProcessor.create();
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(
                call,
                call,
                createLlmResponse(Content.fromParts(createTransferCallPart("sub_agent_1")))),
            subAgentResponses.doOnSubscribe(unused -> source.updates.onNext(message)));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").executor(Runnable::run).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .executor(Runnable::run)
            .tools(FunctionTool.create(source, "monitor"))
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);
    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());

    TestSubscriber<Event> testSubscriber =
        runner
            .runLive(
                invocationContext.session(),
                new LiveRequestQueue(),
                RunConfig.builder().setStreamingMode(StreamingMode.BIDI).build())
            .test();
    subAgentResponses.onNext(createTextLlmResponse("response1"));
    testSubscriber.awaitCount(7);
    source.updates.onNext(message);
    subAgentResponses.onNext(createTextLlmResponse("response2"));
    testSubscriber.awaitCount(8);

    assertThat(simplifyEvents(testSubscriber.values()).subList(6, 8))
        .containsExactly("sub_agent_1: response1", "sub_agent_1: response2")
        .inOrder();
    testSubscriber.cancel();
  }

  @Test
  public void runLive_streamingToolAndTransferInOneResponse_stopsTheTool() throws Exception {
    StreamingSource source = new StreamingSource();
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(
                createLlmResponse(
                    Content.fromParts(
                        Part.fromFunctionCall("monitor", ImmutableMap.of()),
                        createTransferCallPart("sub_agent_1")))),
            Flowable.just(createTextLlmResponse("response1")).concatWith(Flowable.never()));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").executor(Runnable::run).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .executor(Runnable::run)
            .tools(FunctionTool.create(source, "monitor"))
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);
    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());

    TestSubscriber<Event> testSubscriber =
        runner
            .runLive(
                invocationContext.session(),
                new LiveRequestQueue(),
                RunConfig.builder().setStreamingMode(StreamingMode.BIDI).build())
            .test();
    testSubscriber.awaitCount(3);
    assertThat(simplifyEvents(testSubscriber.values())).contains("sub_agent_1: response1");
    source.updates.onNext(ImmutableMap.of("update", "after transfer"));

    assertThat(testLlm.getFunctionResponses("monitor"))
        .doesNotContain(ImmutableMap.of("update", "after transfer"));
    assertThat(source.started.get()).isTrue();
    assertThat(source.updates.hasSubscribers()).isFalse();
    testSubscriber.cancel();
  }

  @Test
  public void runLive_transfer_stopsReadingOldConnection() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(
                createLlmResponse(Content.fromParts(createTransferCallPart("sub_agent_1"))),
                createLlmResponse(Content.fromParts(Part.fromText("after transfer")))),
            Flowable.just(createLlmResponse(Content.fromParts(Part.fromText("response1")))));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").executor(Runnable::run).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .executor(Runnable::run)
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);
    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());

    TestSubscriber<Event> testSubscriber =
        runner
            .runLive(
                invocationContext.session(), new LiveRequestQueue(), RunConfig.builder().build())
            .test();

    assertThat(testSubscriber.await(5, SECONDS)).isTrue();
    testSubscriber.assertComplete();
    ImmutableList<String> events = simplifyEvents(testSubscriber.values());
    // Anything sent by the old connection after the transfer is not read.
    assertThat(events).doesNotContain("root_agent: after transfer");
    assertThat(events).contains("sub_agent_1: response1");
  }

  @Test
  public void runLive_transferAfterCallerHungUp_closesWithoutWaiting() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(
                createLlmResponse(Content.fromParts(createTransferCallPart("sub_agent_1")))),
            Flowable.just(createLlmResponse(Content.fromParts(Part.fromText("response1")))));
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm).name("sub_agent_1").executor(Runnable::run).build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .executor(Runnable::run)
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);
    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    // The caller hangs up first, so the transfer's response is never sent.
    liveRequestQueue.close();

    // Prevent the close timeout from firing so only the caller's hang-up ends the wait.
    TestScheduler frozenClock = new TestScheduler();
    RxJavaPlugins.setComputationSchedulerHandler(unused -> frozenClock);
    try {
      TestSubscriber<Event> testSubscriber =
          runner
              .runLive(invocationContext.session(), liveRequestQueue, RunConfig.builder().build())
              .test();

      assertThat(testSubscriber.await(5, SECONDS)).isTrue();
      testSubscriber.assertComplete();
      assertThat(simplifyEvents(testSubscriber.values())).contains("sub_agent_1: response1");
    } finally {
      RxJavaPlugins.setComputationSchedulerHandler(null);
    }
  }

  @Test
  public void testAutoToAuto() {
    Content transferCallContent = Content.fromParts(createTransferCallPart("sub_agent_1"));
    Content response1 = Content.fromParts(Part.fromText("response1"));
    Content response2 = Content.fromParts(Part.fromText("response2"));

    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(transferCallContent)),
            Flowable.just(createLlmResponse(response1)),
            Flowable.just(createLlmResponse(response2)));

    LlmAgent subAgent1 = createTestAgentBuilder(testLlm).name("sub_agent_1").build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);

    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    List<Event> actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1: response1")
        .inOrder();

    actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents)).containsExactly("sub_agent_1: response2");
  }

  @Test
  public void testAutoToSingle() {
    Content transferCallContent = Content.fromParts(createTransferCallPart("sub_agent_1"));
    Content response1 = Content.fromParts(Part.fromText("response1"));
    Content response2 = Content.fromParts(Part.fromText("response2"));

    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(transferCallContent)),
            Flowable.just(createLlmResponse(response1)),
            Flowable.just(createLlmResponse(response2)));

    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);

    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    List<Event> actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1: response1")
        .inOrder();

    actualEvents = runRunner(runner, invocationContext);
    // Since sub_agent_1 is a SingleFlow, the next turn starts from the root agent.
    assertThat(simplifyEvents(actualEvents)).containsExactly("root_agent: response2");
  }

  @Test
  public void testAutoToAutoToSingle() {
    Content transferCall1 = Content.fromParts(createTransferCallPart("sub_agent_1"));
    Content transferCall2 = Content.fromParts(createTransferCallPart("sub_agent_1_1"));
    Content response1 = Content.fromParts(Part.fromText("response1"));
    Content response2 = Content.fromParts(Part.fromText("response2"));

    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(transferCall1)),
            Flowable.just(createLlmResponse(transferCall2)),
            Flowable.just(createLlmResponse(response1)),
            Flowable.just(createLlmResponse(response2)));

    LlmAgent subAgent11 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_1")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent subAgent1 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1")
            .subAgents(ImmutableList.of(subAgent11))
            .build();
    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);

    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    List<Event> actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1_1})",
            "sub_agent_1: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1_1: response1")
        .inOrder();

    actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents)).containsExactly("sub_agent_1: response2");
  }

  @Test
  public void testAutoToSequential() {
    Content transferCallContent = Content.fromParts(createTransferCallPart("sub_agent_1"));
    Content response1 = Content.fromParts(Part.fromText("response1"));
    Content response2 = Content.fromParts(Part.fromText("response2"));
    Content response3 = Content.fromParts(Part.fromText("response3"));

    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(transferCallContent)),
            Flowable.just(createLlmResponse(response1)),
            Flowable.just(createLlmResponse(response2)),
            Flowable.just(createLlmResponse(response3)));

    LlmAgent subAgent11 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_1")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent subAgent12 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_2")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    SequentialAgent subAgent1 =
        SequentialAgent.builder()
            .name("sub_agent_1")
            .description("sequential agent")
            .subAgents(ImmutableList.of(subAgent11, subAgent12))
            .build();

    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);

    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    List<Event> actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1_1: response1",
            "sub_agent_1_2: response2")
        .inOrder();

    actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents)).containsExactly("root_agent: response3");
  }

  @Test
  public void testAutoToSequentialToAuto() {
    Content transferCall1 = Content.fromParts(createTransferCallPart("sub_agent_1"));
    Content response1 = Content.fromParts(Part.fromText("response1"));
    Content transferCall2 = Content.fromParts(createTransferCallPart("sub_agent_1_2_1"));
    Content response2 = Content.fromParts(Part.fromText("response2"));
    Content response3 = Content.fromParts(Part.fromText("response3"));
    Content response4 = Content.fromParts(Part.fromText("response4"));

    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(transferCall1)),
            Flowable.just(createLlmResponse(response1)),
            Flowable.just(createLlmResponse(transferCall2)),
            Flowable.just(createLlmResponse(response2)),
            Flowable.just(createLlmResponse(response3)),
            Flowable.just(createLlmResponse(response4)));

    LlmAgent subAgent11 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_1")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent subAgent121 = createTestAgentBuilder(testLlm).name("sub_agent_1_2_1").build();
    LlmAgent subAgent12 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_2")
            .subAgents(ImmutableList.of(subAgent121))
            .build();
    LlmAgent subAgent13 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_3")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    SequentialAgent subAgent1 =
        SequentialAgent.builder()
            .name("sub_agent_1")
            .subAgents(ImmutableList.of(subAgent11, subAgent12, subAgent13))
            .build();

    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);

    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    List<Event> actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1_1: response1",
            "sub_agent_1_2: FunctionCall(name=transfer_to_agent,"
                + " args={agent_name=sub_agent_1_2_1})",
            "sub_agent_1_2: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1_2_1: response2",
            "sub_agent_1_3: response3")
        .inOrder();
    actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents)).containsExactly("root_agent: response4");
  }

  @Test
  public void testAutoToLoop() {
    Content transferCallContent = Content.fromParts(createTransferCallPart("sub_agent_1"));
    Content response1 = Content.fromParts(Part.fromText("response1"));
    Content response2 = Content.fromParts(Part.fromText("response2"));
    Content response3 = Content.fromParts(Part.fromText("response3"));
    Content exitCallContent =
        Content.fromParts(Part.fromFunctionCall("exit_loop", ImmutableMap.of()));
    Content response4 = Content.fromParts(Part.fromText("response4"));
    Content response5 = Content.fromParts(Part.fromText("response5"));

    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(transferCallContent)),
            Flowable.just(createLlmResponse(response1)),
            Flowable.just(createLlmResponse(response2)),
            Flowable.just(createLlmResponse(response3)),
            Flowable.just(createLlmResponse(exitCallContent)),
            Flowable.just(createLlmResponse(response4)),
            Flowable.just(createLlmResponse(response5)));

    LlmAgent subAgent11 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_1")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .build();
    LlmAgent subAgent12 =
        createTestAgentBuilder(testLlm)
            .name("sub_agent_1_2")
            .disallowTransferToParent(true)
            .disallowTransferToPeers(true)
            .tools(ImmutableList.of(new ExitLoopTool()))
            .build();
    LoopAgent subAgent1 =
        LoopAgent.builder()
            .name("sub_agent_1")
            .description("loop agent")
            .subAgents(ImmutableList.of(subAgent11, subAgent12))
            .build();

    LlmAgent rootAgent =
        createTestAgentBuilder(testLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(subAgent1))
            .build();
    InvocationContext invocationContext = createInvocationContext(rootAgent);

    Runner runner = getRunnerAndCreateSession(rootAgent, invocationContext.session());
    List<Event> actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents))
        .containsExactly(
            "root_agent: FunctionCall(name=transfer_to_agent, args={agent_name=sub_agent_1})",
            "root_agent: FunctionResponse(name=transfer_to_agent, response={})",
            "sub_agent_1_1: response1",
            "sub_agent_1_2: response2",
            "sub_agent_1_1: response3",
            "sub_agent_1_2: FunctionCall(name=exit_loop, args={})",
            "sub_agent_1_2: FunctionResponse(name=exit_loop, response={})",
            "root_agent: response4")
        .inOrder();
    actualEvents = runRunner(runner, invocationContext);

    assertThat(simplifyEvents(actualEvents)).containsExactly("root_agent: response5");
  }

  private Runner getRunnerAndCreateSession(LlmAgent agent, Session session) {
    Runner runner = new InMemoryRunner(agent, session.appName());
    // Ensure the session exists before running the agent.
    var unused =
        runner
            .sessionService()
            .createSession(session.appName(), session.userId(), session.state(), session.id())
            .blockingGet(); // Block to ensure session creation completes.
    return runner;
  }

  private List<Event> runRunner(Runner runner, InvocationContext invocationContext) {
    Session session = invocationContext.session();
    RunConfig runConfig = RunConfig.builder().build(); // Default RunConfig

    return runner
        .runAsync(
            session.userId(), session.id(), invocationContext.userContent().orElse(null), runConfig)
        .toList()
        .blockingGet();
  }
}
