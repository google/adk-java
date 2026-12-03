/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.runner;

import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestAgent;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.CancellationTokenSource;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.LoopAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.events.Event;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestNode;
import com.google.adk.tools.AgentTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.workflow.Node;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.processors.PublishProcessor;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subjects.MaybeSubject;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** End-to-end tests for cooperative run cancellation across {@link Runner}. */
@RunWith(JUnit4.class)
public final class RunnerCancellationTest {

  private static Content userContent(String text) {
    return Content.fromParts(Part.fromText(text));
  }

  private static LlmResponse textResponse(String text) {
    return createLlmResponse(Content.fromParts(Part.fromText(text)));
  }

  private static Session createSession(Runner runner) {
    return runner.sessionService().createSession(runner.appName(), "user").blockingGet();
  }

  @Test
  public void runAsync_cancelledBeforeStart_skipsAgentUserEventAndAfterRun() {
    AtomicInteger modelCalls = new AtomicInteger();
    AtomicInteger beforeRunCalls = new AtomicInteger();
    AtomicInteger afterRunCalls = new AtomicInteger();
    AtomicInteger onRunErrorCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              modelCalls.incrementAndGet();
              return Flowable.just(textResponse("unreachable"));
            });
    BasePlugin plugin =
        new BasePlugin("lifecycle") {
          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            beforeRunCalls.incrementAndGet();
            return Maybe.empty();
          }

          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            afterRunCalls.incrementAndGet();
            return Completable.complete();
          }

          @Override
          public Completable onRunErrorCallback(
              InvocationContext invocationContext, Throwable error) {
            onRunErrorCalls.incrementAndGet();
            return Completable.complete();
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("cancel_before_start")
                    .rootAgent(createTestAgent(testLlm))
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();
    cancellation.cancel();

    runner
        .runAsync(
            "user",
            session.id(),
            userContent("hi"),
            RunConfig.builder().cancellationToken(cancellation.token()).build())
        .test()
        .assertComplete()
        .assertNoErrors()
        .assertNoValues();

    assertThat(modelCalls.get()).isEqualTo(0);
    assertThat(beforeRunCalls.get()).isEqualTo(0);
    assertThat(afterRunCalls.get()).isEqualTo(0);
    assertThat(onRunErrorCalls.get()).isEqualTo(0);
    Session reloaded =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(reloaded.events()).isEmpty();
  }

  @Test
  public void runAsync_cancelledDuringBeforeRunCallback_skipsAgentAndAfterRun() throws Exception {
    AtomicInteger modelCalls = new AtomicInteger();
    AtomicInteger afterRunCalls = new AtomicInteger();
    CountDownLatch beforeRunSubscribed = new CountDownLatch(1);
    MaybeSubject<Content> beforeRunSubject = MaybeSubject.create();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              modelCalls.incrementAndGet();
              return Flowable.just(textResponse("unreachable"));
            });
    BasePlugin plugin =
        new BasePlugin("before_run_cancel") {
          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            return beforeRunSubject.doOnSubscribe(unused -> beforeRunSubscribed.countDown());
          }

          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            afterRunCalls.incrementAndGet();
            return Completable.complete();
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("cancel_before_run")
                    .rootAgent(createTestAgent(testLlm))
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("hi"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(beforeRunSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    subscriber.assertComplete().assertNoErrors().assertNoValues();
    assertThat(modelCalls.get()).isEqualTo(0);
    assertThat(afterRunCalls.get()).isEqualTo(0);
  }

  @Test
  public void runAsync_cancelledInBeforeAgentCallback_skipsAgentAndAfterAgentCallback() {
    AtomicInteger bodyCalls = new AtomicInteger();
    AtomicInteger afterAgentCalls = new AtomicInteger();
    CancellationTokenSource cancellation = new CancellationTokenSource();
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(
                    () -> {
                      bodyCalls.incrementAndGet();
                      return Flowable.just(textResponse("unreachable"));
                    }))
            .beforeAgentCallback(
                ctx -> {
                  cancellation.cancel();
                  return Maybe.empty();
                })
            .afterAgentCallback(
                ctx -> {
                  afterAgentCalls.incrementAndGet();
                  return Maybe.empty();
                })
            .build();
    Runner runner = new InMemoryRunner(agent);
    Session session = createSession(runner);

    runner
        .runAsync(
            "user",
            session.id(),
            userContent("hi"),
            RunConfig.builder().cancellationToken(cancellation.token()).build())
        .test()
        .assertComplete()
        .assertNoErrors()
        .assertNoValues();

    assertThat(bodyCalls.get()).isEqualTo(0);
    assertThat(afterAgentCalls.get()).isEqualTo(0);
  }

  @Test
  public void runAsync_cancelledDuringModelCall_disposesStreamAndInvokesAfterRunOnce()
      throws Exception {
    CountDownLatch subscribed = new CountDownLatch(1);
    CountDownLatch disposed = new CountDownLatch(1);
    AtomicInteger afterRunCalls = new AtomicInteger();
    AtomicInteger onRunErrorCalls = new AtomicInteger();
    TestLlm neverEndingLlm =
        createTestLlm(
            () ->
                Flowable.<LlmResponse>never()
                    .doOnSubscribe(unused -> subscribed.countDown())
                    .doFinally(disposed::countDown));
    BasePlugin plugin =
        new BasePlugin("after_run") {
          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            afterRunCalls.incrementAndGet();
            return Completable.complete();
          }

          @Override
          public Completable onRunErrorCallback(
              InvocationContext invocationContext, Throwable error) {
            onRunErrorCalls.incrementAndGet();
            return Completable.complete();
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("cancel_model")
                    .rootAgent(createTestAgent(neverEndingLlm))
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("stop"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(subscribed.await(5, SECONDS)).isTrue();

    // Repeated cancellation calls must be idempotent and run cleanup only once.
    cancellation.cancel();
    cancellation.cancel();

    assertThat(disposed.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors().assertNoValues();
    assertThat(afterRunCalls.get()).isEqualTo(1);
    assertThat(onRunErrorCalls.get()).isEqualTo(0);
  }

  @Test
  public void runAsync_cancelledInStepTwo_preservesStepOnePersistedEvents() throws Exception {
    CountDownLatch stepTwoSubscribed = new CountDownLatch(1);
    CountDownLatch stepTwoDisposed = new CountDownLatch(1);
    AtomicInteger modelStep = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              if (modelStep.incrementAndGet() == 1) {
                return Flowable.just(
                    createLlmResponse(
                        Content.fromParts(
                            Part.fromFunctionCall("echo_tool", ImmutableMap.of("v", "1")))));
              }
              return Flowable.<LlmResponse>never()
                  .doOnSubscribe(unused -> stepTwoSubscribed.countDown())
                  .doFinally(stepTwoDisposed::countDown);
            });
    BaseTool echoTool =
        new BaseTool("echo_tool", "echoes") {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(FunctionDeclaration.builder().name(name()).build());
          }

          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext toolContext) {
            return Single.just(ImmutableMap.of("echo", args.getOrDefault("v", "")));
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("preserve_events")
                    .rootAgent(
                        createTestAgentBuilder(testLlm).tools(ImmutableList.of(echoTool)).build())
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("go"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(stepTwoSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(stepTwoDisposed.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors().assertValueCount(2);

    Session reloaded =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet();
    // User message + step 1 model function call + step 1 function response.
    assertThat(reloaded.events()).hasSize(3);
    assertThat(reloaded.events().get(1).functionCalls()).hasSize(1);
    assertThat(reloaded.events().get(2).functionResponses()).hasSize(1);
  }

  private static BaseAgent inlineAgent(
      String name, java.util.function.Function<InvocationContext, Flowable<Event>> impl) {
    return new BaseAgent(name, name, ImmutableList.of(), null, null) {
      @Override
      protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
        return impl.apply(invocationContext);
      }

      @Override
      protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
        return Flowable.empty();
      }
    };
  }

  @Test
  public void runAsync_sequentialAgentCancelledAfterFirstSubAgent_skipsSecondSubAgent() {
    CancellationTokenSource cancellation = new CancellationTokenSource();
    AtomicInteger secondRuns = new AtomicInteger();
    BaseAgent first =
        inlineAgent(
            "first",
            ctx -> {
              cancellation.cancel();
              return Flowable.just(
                  Event.builder()
                      .id(ctx.newUuid())
                      .invocationId(ctx.invocationId())
                      .author("first")
                      .content(Content.fromParts(Part.fromText("first done")))
                      .build());
            });
    BaseAgent second =
        inlineAgent(
            "second",
            ctx -> {
              secondRuns.incrementAndGet();
              return Flowable.just(
                  Event.builder()
                      .id(ctx.newUuid())
                      .invocationId(ctx.invocationId())
                      .author("second")
                      .content(Content.fromParts(Part.fromText("second done")))
                      .build());
            });
    SequentialAgent seq = SequentialAgent.builder().name("seq").subAgents(first, second).build();
    Runner runner = new InMemoryRunner(seq);
    Session session = createSession(runner);

    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("hi"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .toList()
            .blockingGet();

    assertThat(secondRuns.get()).isEqualTo(0);
    assertThat(events).hasSize(1);
    assertThat(events.get(0).author()).isEqualTo("first");
  }

  @Test
  public void runAsync_loopAgentCancelledDuringFirstIteration_stopsLoop() {
    CancellationTokenSource cancellation = new CancellationTokenSource();
    AtomicInteger iterations = new AtomicInteger();
    BaseAgent step =
        inlineAgent(
            "step",
            ctx -> {
              iterations.incrementAndGet();
              cancellation.cancel();
              return Flowable.just(
                  Event.builder()
                      .id(ctx.newUuid())
                      .invocationId(ctx.invocationId())
                      .author("step")
                      .content(Content.fromParts(Part.fromText("iter")))
                      .build());
            });
    LoopAgent loop = LoopAgent.builder().name("loop").subAgents(step).build();
    Runner runner = new InMemoryRunner(loop);
    Session session = createSession(runner);

    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("go"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .toList()
            .blockingGet();

    assertThat(iterations.get()).isEqualTo(1);
    assertThat(events).hasSize(1);
  }

  @Test
  public void runAsync_parallelAgentCancelledWhileStreaming_disposesAllBranches() throws Exception {
    CountDownLatch subscribed = new CountDownLatch(2);
    CountDownLatch disposed = new CountDownLatch(2);
    TestLlm llm1 =
        createTestLlm(
            () ->
                Flowable.<LlmResponse>never()
                    .doOnSubscribe(unused -> subscribed.countDown())
                    .doFinally(disposed::countDown));
    TestLlm llm2 =
        createTestLlm(
            () ->
                Flowable.<LlmResponse>never()
                    .doOnSubscribe(unused -> subscribed.countDown())
                    .doFinally(disposed::countDown));
    ParallelAgent parallel =
        ParallelAgent.builder()
            .name("parallel")
            .subAgents(
                createTestAgentBuilder(llm1).name("a1").build(),
                createTestAgentBuilder(llm2).name("a2").build())
            .build();
    Runner runner = new InMemoryRunner(parallel);
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("go"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(subscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(disposed.await(5, SECONDS)).isTrue();
    assertThat(subscriber.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void runAsync_agentToolCancelled_propagatesToNestedAgentModelStream() throws Exception {
    CountDownLatch childSubscribed = new CountDownLatch(1);
    CountDownLatch childDisposed = new CountDownLatch(1);
    TestLlm childLlm =
        createTestLlm(
            () ->
                Flowable.<LlmResponse>never()
                    .doOnSubscribe(unused -> childSubscribed.countDown())
                    .doFinally(childDisposed::countDown));
    LlmAgent childAgent =
        createTestAgentBuilder(childLlm).name("child_agent").description("child").build();
    TestLlm parentLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(
                    Part.fromFunctionCall("child_agent", ImmutableMap.of("request", "work")))));
    LlmAgent parentAgent =
        createTestAgentBuilder(parentLlm)
            .name("parent_agent")
            .tools(ImmutableList.of(AgentTool.create(childAgent)))
            .build();
    Runner runner = new InMemoryRunner(parentAgent);
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("delegate"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(childSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(childDisposed.await(5, SECONDS)).isTrue();
    assertThat(subscriber.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void runAsync_cancelledBeforeTransfer_doesNotRunTargetAgent() {
    CancellationTokenSource cancellation = new CancellationTokenSource();
    AtomicInteger targetRuns = new AtomicInteger();
    BaseAgent target =
        inlineAgent(
            "target",
            ctx -> {
              targetRuns.incrementAndGet();
              return Flowable.just(
                  Event.builder()
                      .id(ctx.newUuid())
                      .invocationId(ctx.invocationId())
                      .author("target")
                      .content(Content.fromParts(Part.fromText("target")))
                      .build());
            });
    TestLlm parentLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(
                    Part.fromFunctionCall(
                        "transfer_to_agent", ImmutableMap.of("agent_name", "target")))));
    LlmAgent parent =
        createTestAgentBuilder(parentLlm)
            .name("parent")
            .subAgents(target)
            .afterToolCallback(
                (unusedCtx, unusedTool, unusedArgs, unusedToolCtx, result) -> {
                  cancellation.cancel();
                  return Maybe.empty();
                })
            .build();
    Runner runner = new InMemoryRunner(parent);
    Session session = createSession(runner);

    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("transfer"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .toList()
            .blockingGet();

    assertThat(targetRuns.get()).isEqualTo(0);
    assertThat(events.stream().noneMatch(e -> "target".equals(e.author()))).isTrue();
  }

  @Test
  public void runAsync_resumableCancelledMidRun_doesNotRecordEndOfAgent() throws Exception {
    CountDownLatch stepTwoSubscribed = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              if (calls.incrementAndGet() == 1) {
                return Flowable.just(
                    createLlmResponse(
                        Content.fromParts(
                            Part.fromFunctionCall("echo_tool", ImmutableMap.of()))));
              }
              return Flowable.<LlmResponse>never()
                  .doOnSubscribe(unused -> stepTwoSubscribed.countDown());
            });
    BaseTool echoTool =
        new BaseTool("echo_tool", "echoes") {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(FunctionDeclaration.builder().name(name()).build());
          }

          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext toolContext) {
            return Single.just(ImmutableMap.of("ok", true));
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("resumable_cancel")
                    .rootAgent(
                        createTestAgentBuilder(testLlm).tools(ImmutableList.of(echoTool)).build())
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("start"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(stepTwoSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    subscriber.assertComplete().assertNoErrors();
    Session reloaded =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(reloaded.events().stream().anyMatch(e -> e.actions().endOfAgent())).isFalse();
  }

  @Test
  public void runAsync_workflowNodeRootCancelled_cancelsNodeAndCompletesNormally()
      throws Exception {
    CountDownLatch nodeSubscribed = new CountDownLatch(1);
    CountDownLatch nodeDisposed = new CountDownLatch(1);
    Node node =
        new TestNode(
            "hanging_node",
            (context, input) ->
                Flowable.never()
                    .doOnSubscribe(unused -> nodeSubscribed.countDown())
                    .doFinally(nodeDisposed::countDown));
    Runner runner =
        Runner.builder()
            .app(App.builder().name("node_cancel").rootNode(node).build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("run node"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(nodeSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(nodeDisposed.await(5, SECONDS)).isTrue();
    assertThat(subscriber.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors();
  }

  @Test
  public void runLive_cancelledBeforeBeforeRunCompletes_skipsConnectionAndAfterRun()
      throws Exception {
    AtomicInteger connectCalls = new AtomicInteger();
    AtomicInteger afterRunCalls = new AtomicInteger();
    CountDownLatch beforeRunSubscribed = new CountDownLatch(1);
    MaybeSubject<Content> beforeRunSubject = MaybeSubject.create();
    TestLlm testLlm =
        createTestLlm(Flowable::never);
    BasePlugin plugin =
        new BasePlugin("live_before_run") {
          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            return beforeRunSubject.doOnSubscribe(unused -> beforeRunSubscribed.countDown());
          }

          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            afterRunCalls.incrementAndGet();
            return Completable.complete();
          }
        };
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .beforeAgentCallback(
                ctx -> {
                  connectCalls.incrementAndGet();
                  return Maybe.empty();
                })
            .build();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("live_cancel_before_run")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runLive(
                session,
                new LiveRequestQueue(),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(beforeRunSubscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    subscriber.assertComplete().assertNoErrors().assertNoValues();
    assertThat(connectCalls.get()).isEqualTo(0);
    assertThat(afterRunCalls.get()).isEqualTo(0);
  }

  private static final AtomicReference<CountDownLatch> STREAMING_TOOL_DISPOSED =
      new AtomicReference<>();

  public static Flowable<Map<String, Object>> neverEndingStreamingTool(
      LiveRequestQueue inputStream) {
    return Flowable.<Map<String, Object>>never()
        .doFinally(
            () -> {
              CountDownLatch latch = STREAMING_TOOL_DISPOSED.get();
              if (latch != null) {
                latch.countDown();
              }
            });
  }

  @Test
  public void runLive_cancelledAfterStart_stopsStreamingToolAndInvokesAfterRunOnce()
      throws Exception {
    CountDownLatch streamingToolDisposed = new CountDownLatch(1);
    STREAMING_TOOL_DISPOSED.set(streamingToolDisposed);
    try {
    AtomicBoolean streamingToolStarted = new AtomicBoolean();
    AtomicInteger afterRunCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () ->
                Flowable.just(
                        createLlmResponse(
                            Content.fromParts(
                                Part.fromFunctionCall(
                                    "neverEndingStreamingTool", ImmutableMap.of()))))
                    .concatWith(Flowable.never()));
    FunctionTool streamingTool =
        FunctionTool.create(
            RunnerCancellationTest.class, "neverEndingStreamingTool");
    BasePlugin plugin =
        new BasePlugin("live_after_run") {
          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            afterRunCalls.incrementAndGet();
            return Completable.complete();
          }
        };
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .executor(Runnable::run)
            .tools(ImmutableList.of(streamingTool))
            .build();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("live_cancel_after_start")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = createSession(runner);
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runLive(
                session,
                liveRequestQueue,
                RunConfig.builder()
                    .streamingMode(RunConfig.StreamingMode.BIDI)
                    .cancellationToken(cancellation.token())
                    .build())
            .doOnNext(unused -> streamingToolStarted.set(true))
            .test();
    // Wait for the function call + response events so the live connection and tool have started.
    subscriber.awaitCount(2);
    subscriber.assertValueCount(2);

    cancellation.cancel();
    assertThat(subscriber.await(5, SECONDS)).isTrue();
    assertThat(streamingToolDisposed.await(5, SECONDS)).isTrue();

    subscriber.assertComplete().assertNoErrors();
    assertThat(streamingToolStarted.get()).isTrue();
    assertThat(afterRunCalls.get()).isEqualTo(1);
    } finally {
      STREAMING_TOOL_DISPOSED.set(null);
    }
  }

  @Test
  public void runAsync_concurrentCancelAndCompletion_neverErrorsOrDuplicatesEvents()
      throws Exception {
    int iterations = 25;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < iterations; i++) {
        TestLlm testLlm =
            createTestLlm(
                () ->
                    Flowable.just(textResponse("ok"))
                        .subscribeOn(Schedulers.computation()));
        Runner runner = new InMemoryRunner(createTestAgent(testLlm));
        Session session = createSession(runner);
        CancellationTokenSource cancellation = new CancellationTokenSource();
        CountDownLatch ready = new CountDownLatch(2);

        Future<List<Event>> runFuture =
            pool.submit(
                () -> {
                  ready.countDown();
                  ready.await();
                  return runner
                      .runAsync(
                          "user",
                          session.id(),
                          userContent("race"),
                          RunConfig.builder().cancellationToken(cancellation.token()).build())
                      .toList()
                      .blockingGet();
                });
        Future<?> cancelFuture =
            pool.submit(
                () -> {
                  ready.countDown();
                  ready.await();
                  cancellation.cancel();
                  return null;
                });

        List<Event> events = runFuture.get(5, SECONDS);
        cancelFuture.get(5, SECONDS);
        assertThat(events.size()).isAtMost(1);
        Session reloaded =
            runner
                .sessionService()
                .getSession(runner.appName(), "user", session.id(), Optional.empty())
                .blockingGet();
        // Either empty (cancelled before user append) or [user] or [user, model] (never duplicates).
        assertThat(reloaded.events().size()).isAtMost(2);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void runAsync_cancelledWhileQueuedBehindActiveRun_doesNotInterruptActiveOrNextRun()
      throws Exception {
    PublishProcessor<LlmResponse> runAResponses = PublishProcessor.create();
    CountDownLatch runASubscribed = new CountDownLatch(1);
    AtomicInteger modelCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              int call = modelCalls.incrementAndGet();
              if (call == 1) {
                return runAResponses.doOnSubscribe(unused -> runASubscribed.countDown());
              }
              return Flowable.just(textResponse("run " + call));
            });
    Runner runner = new InMemoryRunner(createTestAgent(testLlm));
    Session session = createSession(runner);
    CancellationTokenSource cancelB = new CancellationTokenSource();

    TestSubscriber<Event> subA = runner.runAsync("user", session.id(), userContent("A")).test();
    assertThat(runASubscribed.await(5, SECONDS)).isTrue();

    TestSubscriber<Event> subB =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("B"),
                RunConfig.builder().cancellationToken(cancelB.token()).build())
            .test();
    TestSubscriber<Event> subC = runner.runAsync("user", session.id(), userContent("C")).test();

    cancelB.cancel();
    assertThat(subB.await(5, SECONDS)).isTrue();
    subB.assertComplete().assertNoErrors().assertNoValues();
    subA.assertNotComplete();
    subC.assertNotComplete();

    runAResponses.onNext(textResponse("A done"));
    runAResponses.onComplete();

    assertThat(subA.await(5, SECONDS)).isTrue();
    assertThat(subC.await(5, SECONDS)).isTrue();
    subA.assertComplete().assertNoErrors().assertValueCount(1);
    subC.assertComplete().assertNoErrors().assertValueCount(1);
    assertThat(subC.values().get(0).content().get().text()).isEqualTo("run 2");
    assertThat(modelCalls.get()).isEqualTo(2);
  }

  @Test
  public void runAsync_resumableResumeByInvocationId_cancelledBeforeStartAndMidRun()
      throws Exception {
    CountDownLatch stepTwoSubscribed = new CountDownLatch(1);
    AtomicInteger modelCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              int call = modelCalls.incrementAndGet();
              if (call == 1) {
                return Flowable.just(
                    createLlmResponse(
                        Content.fromParts(
                            Part.builder()
                                .functionCall(
                                FunctionCall.builder()
                                    .id("call-1")
                                    .name("confirm_tool")
                                    .args(ImmutableMap.of())
                                    .build())
                                .build())));
              }
              return Flowable.<LlmResponse>never()
                  .doOnSubscribe(unused -> stepTwoSubscribed.countDown());
            });
    BaseTool longRunningTool =
        new BaseTool("confirm_tool", "waits", /* isLongRunning= */ true) {
          @Override
          public Optional<FunctionDeclaration> declaration() {
            return Optional.of(FunctionDeclaration.builder().name(name()).build());
          }

          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext toolContext) {
            return Single.just(ImmutableMap.of());
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("resumable_resume_cancel")
                    .rootAgent(
                        createTestAgentBuilder(testLlm)
                            .tools(ImmutableList.of(longRunningTool))
                            .build())
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .build();
    Session session = createSession(runner);

    List<Event> firstTurn =
        runner.runAsync("user", session.id(), userContent("start")).toList().blockingGet();
    String invocationId = firstTurn.get(0).invocationId();

    Content answer =
        Content.builder()
            .role("user")
            .parts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("call-1")
                            .name("confirm_tool")
                            .response(ImmutableMap.of("ok", true))
                            .build())
                    .build())
            .build();

    // Pre-cancelled resume-by-invocationId skips resuming completely.
    CancellationTokenSource preCancelled = new CancellationTokenSource();
    preCancelled.cancel();
    runner
        .runAsync(
            "user",
            session.id(),
            invocationId,
            answer,
            RunConfig.builder().cancellationToken(preCancelled.token()).build(),
            /* stateDelta= */ null)
        .test()
        .assertComplete()
        .assertNoErrors()
        .assertNoValues();
    assertThat(modelCalls.get()).isEqualTo(1);

    // Mid-run cancellation during resumed execution must not mark endOfAgent.
    CancellationTokenSource midRunCancel = new CancellationTokenSource();
    TestSubscriber<Event> resumeSub =
        runner
            .runAsync(
                "user",
                session.id(),
                invocationId,
                answer,
                RunConfig.builder().cancellationToken(midRunCancel.token()).build(),
                /* stateDelta= */ null)
            .test();
    assertThat(stepTwoSubscribed.await(5, SECONDS)).isTrue();

    midRunCancel.cancel();

    assertThat(resumeSub.await(5, SECONDS)).isTrue();
    resumeSub.assertComplete().assertNoErrors();
    Session reloaded =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(reloaded.events().stream().anyMatch(e -> e.actions().endOfAgent())).isFalse();
  }

  @Test
  public void runLive_cancelledBeforeStart_skipsConnectionAndAfterRun() {
    AtomicInteger agentCalls = new AtomicInteger();
    AtomicInteger afterRunCalls = new AtomicInteger();
    TestLlm testLlm = createTestLlm(Flowable::never);
    BasePlugin plugin =
        new BasePlugin("live_pre_cancel") {
          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            afterRunCalls.incrementAndGet();
            return Completable.complete();
          }
        };
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .beforeAgentCallback(
                ctx -> {
                  agentCalls.incrementAndGet();
                  return Maybe.empty();
                })
            .build();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("live_pre_cancel")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();
    cancellation.cancel();
    RunConfig config = RunConfig.builder().cancellationToken(cancellation.token()).build();

    runner
        .runLive("user", session.id(), new LiveRequestQueue(), config)
        .test()
        .assertComplete()
        .assertNoErrors()
        .assertNoValues();
    runner
        .runLive(session, new LiveRequestQueue(), config)
        .test()
        .assertComplete()
        .assertNoErrors()
        .assertNoValues();

    assertThat(agentCalls.get()).isEqualTo(0);
    assertThat(afterRunCalls.get()).isEqualTo(0);
    assertThat(testLlm.getLiveRequestHistory()).isEmpty();
  }

  @Test
  public void runAsync_cancelledDuringAsyncOnUserMessageCallback_disposesAndSkipsRun()
      throws Exception {
    CountDownLatch subscribed = new CountDownLatch(1);
    CountDownLatch disposed = new CountDownLatch(1);
    AtomicInteger modelCalls = new AtomicInteger();
    AtomicInteger onRunErrorCalls = new AtomicInteger();
    AtomicInteger afterRunCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              modelCalls.incrementAndGet();
              return Flowable.just(textResponse("unreachable"));
            });
    BasePlugin plugin =
        new BasePlugin("async_user_msg") {
          @Override
          public Maybe<Content> onUserMessageCallback(
              InvocationContext invocationContext, Content userMessage) {
            return Maybe.<Content>never()
                .doOnSubscribe(unused -> subscribed.countDown())
                .doOnDispose(disposed::countDown);
          }

          @Override
          public Completable afterRunCallback(InvocationContext invocationContext) {
            afterRunCalls.incrementAndGet();
            return Completable.complete();
          }

          @Override
          public Completable onRunErrorCallback(
              InvocationContext invocationContext, Throwable error) {
            onRunErrorCalls.incrementAndGet();
            return Completable.complete();
          }
        };
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("async_user_msg_cancel")
                    .rootAgent(createTestAgent(testLlm))
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("hello"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(subscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(disposed.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors().assertNoValues();
    assertThat(modelCalls.get()).isEqualTo(0);
    assertThat(afterRunCalls.get()).isEqualTo(0);
    assertThat(onRunErrorCalls.get()).isEqualTo(0);
    Session reloaded =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(reloaded.events()).isEmpty();
  }

  @Test
  public void runAsync_cancelledDuringAsyncBeforeAgentCallback_disposesAndSkipsStateDelta()
      throws Exception {
    CountDownLatch subscribed = new CountDownLatch(1);
    CountDownLatch disposed = new CountDownLatch(1);
    AtomicInteger modelCalls = new AtomicInteger();
    TestLlm testLlm =
        createTestLlm(
            () -> {
              modelCalls.incrementAndGet();
              return Flowable.just(textResponse("unreachable"));
            });
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .beforeAgentCallback(
                ctx -> {
                  ctx.state().put("should_not_emit", "value");
                  return Maybe.<Content>never()
                      .doOnSubscribe(unused -> subscribed.countDown())
                      .doOnDispose(disposed::countDown);
                })
            .build();
    Runner runner = new InMemoryRunner(agent);
    Session session = createSession(runner);
    CancellationTokenSource cancellation = new CancellationTokenSource();

    TestSubscriber<Event> subscriber =
        runner
            .runAsync(
                "user",
                session.id(),
                userContent("hi"),
                RunConfig.builder().cancellationToken(cancellation.token()).build())
            .test();
    assertThat(subscribed.await(5, SECONDS)).isTrue();

    cancellation.cancel();

    assertThat(disposed.await(5, SECONDS)).isTrue();
    subscriber.assertComplete().assertNoErrors().assertNoValues();
    assertThat(modelCalls.get()).isEqualTo(0);
    Session reloaded =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet();
    // Only the initial user message was persisted; no callback state-delta event was emitted.
    assertThat(reloaded.events()).hasSize(1);
    assertThat(reloaded.events().get(0).author()).isEqualTo("user");
  }
}
