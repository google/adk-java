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

import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Callbacks;
import com.google.adk.agents.CancellationToken;
import com.google.adk.agents.CancellationTokenSource;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequest;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.processors.PublishProcessor;
import io.reactivex.rxjava3.schedulers.TestScheduler;
import io.reactivex.rxjava3.subscribers.DisposableSubscriber;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests that cancelling a {@link BaseLlmFlow#run} subscription reaches the model stream. */
@RunWith(JUnit4.class)
public final class BaseLlmFlowCancelTest {

  private static final Content FUNCTION_CALL =
      Content.fromParts(Part.fromFunctionCall("my_function", ImmutableMap.of("arg1", "value1")));
  private static final Content TEXT = Content.fromParts(Part.fromText("LLM response"));

  @Test
  public void run_disposedWhileModelStreams_cancelsModelStream() throws Exception {
    NeverEndingModel model = new NeverEndingModel();
    InvocationContext invocationContext =
        createInvocationContext(createTestAgentBuilder(model.llm).build());

    Disposable subscription =
        createBaseLlmFlow().run(invocationContext).subscribe(event -> {}, error -> {});
    assertThat(model.subscribed.await(5, SECONDS)).isTrue();
    subscription.dispose();

    assertThat(model.cancelled.await(2, SECONDS)).isTrue();
  }

  @Test
  public void runner_disposedWhileModelStreams_cancelsModelStream() throws Exception {
    NeverEndingModel model = new NeverEndingModel();
    LlmAgent agent = createTestAgentBuilder(model.llm).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    Disposable subscription =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("hi")))
            .subscribe(event -> {}, error -> {});
    assertThat(model.subscribed.await(5, SECONDS)).isTrue();
    subscription.dispose();

    assertThat(model.cancelled.await(2, SECONDS)).isTrue();
  }

  @Test
  public void runLive_disposed_closesConnectionAndStopsSending() throws Exception {
    TestLlm testLlm = createTestLlm(Flowable::never);
    LlmAgent agent = createTestAgentBuilder(testLlm).executor(Runnable::run).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    Disposable subscription =
        runner
            .runLive(session, liveRequestQueue, RunConfig.builder().build())
            .subscribe(event -> {}, error -> {});
    subscription.dispose();
    liveRequestQueue.content(Content.fromParts(Part.fromText("after dispose")));

    assertThat(testLlm.getLiveRequestHistory())
        .containsExactly(LiveRequest.builder().close(true).build());
  }

  @Test
  public void runLive_modelStreamFails_closesConnectionAndStopsSending() throws Exception {
    TestLlm testLlm = createTestLlm(() -> Flowable.error(new IllegalStateException("failed")));
    LlmAgent agent = createTestAgentBuilder(testLlm).executor(Runnable::run).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
    assertThat(testSubscriber.await(5, SECONDS)).isTrue();
    liveRequestQueue.content(Content.fromParts(Part.fromText("after the failure")));

    testSubscriber.assertError(IllegalStateException.class);
    assertThat(testLlm.getLiveRequestHistory())
        .containsExactly(LiveRequest.builder().close(true).build());
  }

  @Test
  public void runLive_modelStreamEnds_closesConnectionAndStopsSending() throws Exception {
    PublishProcessor<LlmResponse> responses = PublishProcessor.create();
    CountDownLatch subscribed = new CountDownLatch(1);
    TestLlm testLlm =
        createTestLlm(() -> responses.doOnSubscribe(unused -> subscribed.countDown()));
    LlmAgent agent = createTestAgentBuilder(testLlm).executor(Runnable::run).build();
    List<LiveRequest> sentBeforeAfterRun = new ArrayList<>();
    BasePlugin plugin =
        new BasePlugin("record_after_run") {
          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            sentBeforeAfterRun.addAll(testLlm.getLiveRequestHistory());
            return Completable.complete();
          }
        };
    InMemoryRunner runner = new InMemoryRunner(agent, "test_app", ImmutableList.of(plugin));
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
    assertThat(subscribed.await(5, SECONDS)).isTrue();
    // End after subscribe returns, like a real model stream. A stream ending inside subscribe
    // (e.g. Flowable.empty()) closes before afterRun even with doFinally.
    responses.onComplete();
    assertThat(testSubscriber.await(5, SECONDS)).isTrue();
    liveRequestQueue.content(Content.fromParts(Part.fromText("after the stream ended")));

    testSubscriber.assertComplete();
    assertThat(testLlm.getLiveRequestHistory())
        .containsExactly(LiveRequest.builder().close(true).build());
    // The connection closes before completion reaches downstream, so afterRun sees the close.
    assertThat(sentBeforeAfterRun).containsExactly(LiveRequest.builder().close(true).build());
  }

  @Test
  public void runLive_closedWhileSending_leavesUnsentRequestsQueued() throws Exception {
    LlmAgent agent =
        createTestAgentBuilder(new NeverSendingModel()).executor(Runnable::run).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    Disposable subscription =
        runner
            .runLive(session, liveRequestQueue, RunConfig.builder().build())
            .subscribe(event -> {}, error -> {});
    // The connection never finishes sending the first request.
    liveRequestQueue.content(Content.fromParts(Part.fromText("first")));
    liveRequestQueue.content(Content.fromParts(Part.fromText("second")));
    liveRequestQueue.content(Content.fromParts(Part.fromText("third")));
    subscription.dispose();

    // What a later connection's send loop reads from the queue.
    assertThat(
            liveRequestQueue.get().test().values().stream()
                .map(request -> request.content().get().text()))
        .containsExactly("second", "third")
        .inOrder();
  }

  @Test
  public void run_disposedBeforeFunctionCallArrives_doesNotRunTool() throws Exception {
    PublishProcessor<LlmResponse> responses = PublishProcessor.create();
    CountDownLatch cancelled = new CountDownLatch(1);
    TestLlm testLlm = createTestLlm(() -> responses.doOnCancel(cancelled::countDown));
    RecordingTool tool = new RecordingTool();
    InvocationContext invocationContext =
        createInvocationContext(
            createTestAgentBuilder(testLlm).tools(ImmutableList.of(tool)).build());

    Disposable subscription =
        createBaseLlmFlow().run(invocationContext).subscribe(event -> {}, error -> {});
    assertThat(responses.hasSubscribers()).isTrue();
    subscription.dispose();
    assertThat(cancelled.await(2, SECONDS)).isTrue();
    responses.onNext(createLlmResponse(FUNCTION_CALL));
    responses.onComplete();

    assertThat(tool.runCount.get()).isEqualTo(0);
    assertThat(testLlm.getRequests()).hasSize(1);
  }

  @Test
  public void run_consumedToCompletion_runsToolAndEmitsEveryEvent() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            Flowable.just(createLlmResponse(FUNCTION_CALL)),
            Flowable.just(createLlmResponse(TEXT)));
    RecordingTool tool = new RecordingTool();
    InvocationContext invocationContext =
        createInvocationContext(
            createTestAgentBuilder(testLlm).tools(ImmutableList.of(tool)).build());

    List<Event> events = createBaseLlmFlow().run(invocationContext).toList().blockingGet();

    assertThat(tool.runCount.get()).isEqualTo(1);
    assertThat(events).hasSize(3);
    assertThat(events.get(2).content()).hasValue(TEXT);
    assertThat(testLlm.getRequests()).hasSize(2);
  }

  @Test
  public void run_boundedDemand_deliversFinalEventAndCompletion() {
    TestLlm testLlm = createTestLlm(createLlmResponse(TEXT));
    InvocationContext invocationContext =
        createInvocationContext(createTestAgentBuilder(testLlm).build());

    TestSubscriber<Event> subscriber = createBaseLlmFlow().run(invocationContext).test(1);

    subscriber.assertValueCount(1).assertComplete();
    assertThat(testLlm.getRequests()).hasSize(1);
  }

  @Test
  public void run_boundedDemand_deliversModelErrorAfterBufferedEvent() {
    TestLlm testLlm =
        createTestLlm(
            () ->
                Flowable.concat(
                    Flowable.just(createLlmResponse(TEXT)),
                    Flowable.error(new IllegalStateException("model failed"))));
    InvocationContext invocationContext =
        createInvocationContext(createTestAgentBuilder(testLlm).build());

    TestSubscriber<Event> subscriber = createBaseLlmFlow().run(invocationContext).test(1);

    subscriber.assertValueCount(1).assertError(IllegalStateException.class);
  }

  @Test
  public void run_cancelledInOnSubscribe_doesNotLeaveModelStreaming() throws Exception {
    NeverEndingModel model = new NeverEndingModel();
    InvocationContext invocationContext =
        createInvocationContext(createTestAgentBuilder(model.llm).build());
    // A single step subscribes to the cached step directly, with no concatWith in front of it.
    BaseLlmFlow singleStepFlow =
        new BaseLlmFlow(ImmutableList.of(), ImmutableList.of(), Optional.of(1)) {};

    singleStepFlow
        .run(invocationContext)
        .subscribe(
            new DisposableSubscriber<Event>() {
              @Override
              protected void onStart() {
                cancel();
              }

              @Override
              public void onNext(Event event) {}

              @Override
              public void onError(Throwable error) {}

              @Override
              public void onComplete() {}
            });

    boolean neverSubscribed = model.subscribed.getCount() == 1;
    assertThat(neverSubscribed || model.cancelled.await(2, SECONDS)).isTrue();
  }

  @Test
  public void run_subscribedAgainAfterCancel_startsNewRunAndCompletes() throws Exception {
    PublishProcessor<LlmResponse> responses = PublishProcessor.create();
    CountDownLatch cancelled = new CountDownLatch(1);
    TestLlm testLlm = createTestLlm(() -> responses.doOnCancel(cancelled::countDown));
    InvocationContext invocationContext =
        createInvocationContext(createTestAgentBuilder(testLlm).build());
    Flowable<Event> events = createBaseLlmFlow().run(invocationContext);

    TestSubscriber<Event> first = events.test();
    responses.onNext(createLlmResponse(TEXT));
    first.assertValueCount(1).assertNotComplete();
    first.cancel();
    assertThat(cancelled.await(2, SECONDS)).isTrue();

    TestSubscriber<Event> second = events.test();
    responses.onNext(createLlmResponse(TEXT));
    responses.onComplete();

    second.assertValueCount(1).assertComplete();
    assertThat(second.values().get(0).content()).hasValue(TEXT);
    assertThat(testLlm.getRequests()).hasSize(2);
  }

  @Test
  public void parallelAgent_subAgentEscalates_cancelsSiblingModelStream() throws Exception {
    NeverEndingModel model = new NeverEndingModel();
    LlmAgent streamingAgent = createTestAgentBuilder(model.llm).name("streaming_agent").build();
    TestScheduler scheduler = new TestScheduler();
    ParallelAgent parallelAgent =
        ParallelAgent.builder()
            .name("parallel_agent")
            .subAgents(streamingAgent, new EscalatingAgent())
            .scheduler(scheduler)
            .build();
    InvocationContext invocationContext = createInvocationContext(parallelAgent);

    TestSubscriber<Event> subscriber = parallelAgent.runAsync(invocationContext).test();
    // Subscribes the branches in order: the model starts streaming, then the sibling escalates.
    scheduler.triggerActions();

    assertThat(model.subscribed.getCount()).isEqualTo(0);
    subscriber.assertValueCount(1).assertComplete();
    assertThat(subscriber.values().get(0).actions().escalate()).hasValue(true);
    assertThat(model.cancelled.await(2, SECONDS)).isTrue();
  }

  @Test
  public void token_cancelledBeforeSubscription_completesWithoutCallingModel() {
    NeverEndingModel model = new NeverEndingModel();
    CancellationTokenSource cancellation = new CancellationTokenSource();
    cancellation.cancel();
    InvocationContext invocationContext =
        createInvocationContext(
            createTestAgentBuilder(model.llm).build(),
            RunConfig.builder().cancellationToken(cancellation.token()).build());

    createBaseLlmFlow().run(invocationContext).test().assertComplete().assertNoErrors().assertNoValues();

    assertThat(model.subscribed.getCount()).isEqualTo(1);
  }

  @Test
  public void token_cancelledDuringStreamedModelOutput_stopsRemainingChunksAndCompletes()
      throws Exception {
    PublishProcessor<LlmResponse> responses = PublishProcessor.create();
    CountDownLatch cancelled = new CountDownLatch(1);
    TestLlm testLlm = createTestLlm(() -> responses.doOnCancel(cancelled::countDown));
    CancellationTokenSource cancellation = new CancellationTokenSource();
    InvocationContext invocationContext =
        createInvocationContext(
            createTestAgentBuilder(testLlm).build(),
            RunConfig.builder()
                .streamingMode(RunConfig.StreamingMode.SSE)
                .cancellationToken(cancellation.token())
                .build());

    TestSubscriber<Event> subscriber = createBaseLlmFlow().run(invocationContext).test();
    LlmResponse chunk1 =
        createLlmResponse(Content.fromParts(Part.fromText("partial"))).toBuilder()
            .partial(true)
            .build();
    responses.onNext(chunk1);
    subscriber.assertValueCount(1).assertNotComplete();

    cancellation.cancel();

    assertThat(cancelled.await(2, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors().assertValueCount(1);
    // Late chunk after cancellation must not be emitted.
    responses.onNext(createLlmResponse(TEXT));
    subscriber.assertValueCount(1);
  }

  @Test
  public void token_cancelledWhileModelErrorsOnDispose_doesNotInvokeOnModelErrorCallback() {
    AtomicBoolean errorCallbackInvoked = new AtomicBoolean();
    AtomicBoolean cancelled = new AtomicBoolean();
    // Polling-only token forces the model's onError to race directly into onErrorResumeNext.
    CancellationToken pollingToken = cancelled::get;
    TestLlm testLlm =
        createTestLlm(
            () ->
                Flowable.defer(
                    () -> {
                      cancelled.set(true);
                      return Flowable.error(new IllegalStateException("transport aborted"));
                    }));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .onModelErrorCallback(
                (ctx, req, err) -> {
                  errorCallbackInvoked.set(true);
                  return Maybe.just(createLlmResponse(TEXT));
                })
            .build();
    InvocationContext invocationContext =
        createInvocationContext(
            agent, RunConfig.builder().cancellationToken(pollingToken).build());

    createBaseLlmFlow()
        .run(invocationContext)
        .test()
        .assertComplete()
        .assertNoErrors()
        .assertNoValues();

    assertThat(errorCallbackInvoked.get()).isFalse();
  }

  @Test
  public void token_cancelledDuringAsyncRequestProcessor_disposesProcessorAndSkipsModel()
      throws Exception {
    CountDownLatch processorSubscribed = new CountDownLatch(1);
    CountDownLatch processorDisposed = new CountDownLatch(1);
    AtomicInteger modelCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              modelCalls.incrementAndGet();
              return Flowable.just(createLlmResponse(TEXT));
            });
    RequestProcessor hangingProcessor =
        (ctx, req) ->
            Single.<RequestProcessor.RequestProcessingResult>never()
                .doOnSubscribe(unused -> processorSubscribed.countDown())
                .doOnDispose(processorDisposed::countDown);
    BaseLlmFlow flow =
        new BaseLlmFlow(ImmutableList.of(hangingProcessor), ImmutableList.of(), Optional.empty()) {};
    CancellationTokenSource cancellation = new CancellationTokenSource();
    InvocationContext invocationContext =
        createInvocationContext(
            createTestAgentBuilder(testLlm).build(),
            RunConfig.builder().cancellationToken(cancellation.token()).build());

    TestSubscriber<Event> subscriber = flow.run(invocationContext).test();
    assertThat(processorSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(processorDisposed.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors().assertNoValues();
    assertThat(modelCalls.get()).isEqualTo(0);
  }

  @Test
  public void token_cancelledDuringAsyncResponseProcessor_disposesProcessorAndSkipsEmit()
      throws Exception {
    CountDownLatch processorSubscribed = new CountDownLatch(1);
    CountDownLatch processorDisposed = new CountDownLatch(1);
    TestLlm testLlm = createTestLlm(createLlmResponse(TEXT));
    ResponseProcessor hangingProcessor =
        (ctx, resp) ->
            Single.<ResponseProcessor.ResponseProcessingResult>never()
                .doOnSubscribe(unused -> processorSubscribed.countDown())
                .doOnDispose(processorDisposed::countDown);
    BaseLlmFlow flow =
        new BaseLlmFlow(ImmutableList.of(), ImmutableList.of(hangingProcessor), Optional.empty()) {};
    CancellationTokenSource cancellation = new CancellationTokenSource();
    InvocationContext invocationContext =
        createInvocationContext(
            createTestAgentBuilder(testLlm).build(),
            RunConfig.builder().cancellationToken(cancellation.token()).build());

    TestSubscriber<Event> subscriber = flow.run(invocationContext).test();
    assertThat(processorSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(processorDisposed.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors().assertNoValues();
  }

  @Test
  public void token_cancelledBetweenModelSteps_preservesStepOneAndSkipsStepTwo() {
    AtomicInteger modelCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              if (modelCalls.incrementAndGet() == 1) {
                return Flowable.just(createLlmResponse(FUNCTION_CALL));
              }
              return Flowable.just(createLlmResponse(TEXT));
            });
    CancellationTokenSource cancellation = new CancellationTokenSource();
    RecordingTool tool = new RecordingTool();
    Callbacks.AfterToolCallback cancelAfterTool =
        (unusedCtx, unusedTool, unusedArgs, unusedToolCtx, result) -> {
          cancellation.cancel();
          return Maybe.empty();
        };
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .tools(ImmutableList.of(tool))
            .afterToolCallback(cancelAfterTool)
            .build();
    InvocationContext invocationContext =
        createInvocationContext(
            agent, RunConfig.builder().cancellationToken(cancellation.token()).build());

    List<Event> events = createBaseLlmFlow().run(invocationContext).toList().blockingGet();

    assertThat(tool.runCount.get()).isEqualTo(1);
    assertThat(modelCalls.get()).isEqualTo(1);
    assertThat(events).hasSize(2);
    assertThat(events.get(0).functionCalls()).hasSize(1);
    assertThat(events.get(1).functionResponses()).hasSize(1);
  }

  @Test
  public void token_cancelledDuringBeforeModelCallback_skipsModelAndAfterModelCallback() {
    NeverEndingModel model = new NeverEndingModel();
    AtomicBoolean afterModelCalled = new AtomicBoolean();
    CancellationTokenSource cancellation = new CancellationTokenSource();
    LlmAgent agent =
        createTestAgentBuilder(model.llm)
            .beforeModelCallback(
                (ctx, req) -> {
                  cancellation.cancel();
                  return Maybe.just(createLlmResponse(TEXT));
                })
            .afterModelCallback(
                (ctx, resp) -> {
                  afterModelCalled.set(true);
                  return Maybe.empty();
                })
            .build();
    InvocationContext invocationContext =
        createInvocationContext(
            agent, RunConfig.builder().cancellationToken(cancellation.token()).build());

    createBaseLlmFlow().run(invocationContext).test().assertComplete().assertNoErrors().assertNoValues();

    assertThat(model.subscribed.getCount()).isEqualTo(1);
    assertThat(afterModelCalled.get()).isFalse();
  }

  @Test
  public void token_cancelledDuringAfterModelCallback_skipsToolExecution() {
    TestLlm testLlm = createTestLlm(createLlmResponse(FUNCTION_CALL));
    RecordingTool tool = new RecordingTool();
    CancellationTokenSource cancellation = new CancellationTokenSource();
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .tools(ImmutableList.of(tool))
            .afterModelCallback(
                (ctx, resp) -> {
                  cancellation.cancel();
                  return Maybe.empty();
                })
            .build();
    InvocationContext invocationContext =
        createInvocationContext(
            agent, RunConfig.builder().cancellationToken(cancellation.token()).build());

    createBaseLlmFlow().run(invocationContext).test().assertComplete().assertNoErrors().assertNoValues();

    assertThat(tool.runCount.get()).isEqualTo(0);
  }

  @Test
  public void token_cancelledBeforeToolExecution_preservesModelEventAndSkipsTool() {
    TestLlm testLlm = createTestLlm(createLlmResponse(FUNCTION_CALL));
    RecordingTool tool = new RecordingTool();
    AtomicBoolean afterToolCalled = new AtomicBoolean();
    CancellationTokenSource cancellation = new CancellationTokenSource();
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .tools(ImmutableList.of(tool))
            .beforeToolCallback(
                (unusedCtx, unusedTool, unusedArgs, unusedToolCtx) -> {
                  cancellation.cancel();
                  return Maybe.empty();
                })
            .afterToolCallback(
                (unusedCtx, unusedTool, unusedArgs, unusedToolCtx, result) -> {
                  afterToolCalled.set(true);
                  return Maybe.empty();
                })
            .build();
    InvocationContext invocationContext =
        createInvocationContext(
            agent, RunConfig.builder().cancellationToken(cancellation.token()).build());

    List<Event> events = createBaseLlmFlow().run(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).functionCalls()).hasSize(1);
    assertThat(tool.runCount.get()).isEqualTo(0);
    assertThat(afterToolCalled.get()).isFalse();
  }

  @Test
  public void token_cancelledDuringRunLive_closesConnectionAndStopsSending() throws Exception {
    TestLlm testLlm = createTestLlm(Flowable::never);
    LlmAgent agent = createTestAgentBuilder(testLlm).executor(Runnable::run).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runLive(
                session,
                liveRequestQueue,
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    cancellation.cancel();
    assertThat(subscriber.await(5, SECONDS)).isTrue();
    liveRequestQueue.content(Content.fromParts(Part.fromText("after cancel")));

    subscriber.assertComplete().assertNoErrors();
    assertThat(testLlm.getLiveRequestHistory())
        .containsExactly(LiveRequest.builder().close(true).build());
  }

  private static BaseLlmFlow createBaseLlmFlow() {
    return new BaseLlmFlow(ImmutableList.of(), ImmutableList.of(), Optional.empty()) {};
  }

  /** A live model whose connection never finishes sending content. */
  private static final class NeverSendingModel extends BaseLlm {
    NeverSendingModel() {
      super("never-sending-model");
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
      return Flowable.empty();
    }

    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
      return new BaseLlmConnection() {
        @Override
        public Completable sendHistory(List<Content> history) {
          return Completable.complete();
        }

        @Override
        public Completable sendContent(Content content) {
          return Completable.never();
        }

        @Override
        public Completable sendRealtime(Blob blob) {
          return Completable.complete();
        }

        @Override
        public Flowable<LlmResponse> receive() {
          return Flowable.never();
        }

        @Override
        public void close() {}

        @Override
        public void close(Throwable throwable) {}
      };
    }
  }

  /** A model whose stream never completes and reports when it is subscribed to and cancelled. */
  private static final class NeverEndingModel {
    final CountDownLatch subscribed = new CountDownLatch(1);
    final CountDownLatch cancelled = new CountDownLatch(1);
    final TestLlm llm =
        createTestLlm(
            () ->
                Flowable.<LlmResponse>never()
                    .doOnSubscribe(subscription -> subscribed.countDown())
                    .doOnCancel(cancelled::countDown));
  }

  /** A sub-agent that escalates with its first event. */
  private static final class EscalatingAgent extends BaseAgent {
    EscalatingAgent() {
      super("escalating_agent", "escalates immediately", ImmutableList.of(), null, null);
    }

    @Override
    protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
      return Flowable.just(
          Event.builder()
              .author(name())
              .invocationId(invocationContext.invocationId())
              .branch(invocationContext.branch().orElse(null))
              .content(Content.fromParts(Part.fromText("escalating")))
              .actions(EventActions.builder().escalate(true).build())
              .build());
    }

    @Override
    protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
      throw new UnsupportedOperationException("Not implemented");
    }
  }

  private static final class RecordingTool extends BaseTool {
    final AtomicInteger runCount = new AtomicInteger();

    RecordingTool() {
      super("my_function", "tool description for my_function");
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
      return Optional.of(FunctionDeclaration.builder().name(name()).build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      runCount.incrementAndGet();
      return Single.just(ImmutableMap.of("response", "response for my_function"));
    }
  }
}
