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

package com.google.adk.tools.streaming;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequest;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.Annotations.Schema;
import com.google.adk.tools.FunctionTool;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class StreamingToolTest {

  private static final RunConfig BIDI_STREAMING_RUN_CONFIG =
      RunConfig.builder().setStreamingMode(StreamingMode.BIDI).build();
  private static final String CALL_ID = "call-1";

  /** A value that Jackson cannot serialize. */
  private static final class Door {
    @Override
    public String toString() {
      return "front door";
    }
  }

  public static final class StreamingTools {
    public static Flowable<ImmutableMap<String, Object>> monitorStockPrice(
        @Schema(name = "stockSymbol") String stockSymbol) {
      return Flowable.just(
              ImmutableMap.<String, Object>of(
                  "price_alert", String.format("Stock %s price: $150", stockSymbol)),
              ImmutableMap.<String, Object>of(
                  "price_alert", String.format("Stock %s price: $155", stockSymbol)),
              ImmutableMap.<String, Object>of(
                  "price_alert", String.format("Stock %s price: $160", stockSymbol)))
          .doOnSubscribe(
              disposable ->
                  System.out.println("STREAM STARTED: Monitoring stock price for " + stockSymbol))
          .doOnComplete(() -> System.out.println("STREAM COMPLETED: Monitoring " + stockSymbol))
          .doOnCancel(
              () -> System.out.println("STREAM STOPPED: Stopped monitoring " + stockSymbol));
    }

    public static Flowable<ImmutableMap<String, Object>> monitorVideoStream(
        LiveRequestQueue inputStream) {
      return inputStream
          .get()
          .filter(req -> req.blob().isPresent())
          .map(
              liveRequest -> {
                return "Processed frame: detected 2 people";
              })
          .take(3)
          .map(detection -> ImmutableMap.<String, Object>of("people_count_alert", detection));
    }

    public static Flowable<ImmutableMap<String, Object>> countFrames(LiveRequestQueue inputStream) {
      return inputStream.get().map(request -> ImmutableMap.<String, Object>of("frame", "seen"));
    }

    public static Flowable<ImmutableMap<String, Object>> failOnFirstFrame(
        LiveRequestQueue inputStream) {
      return inputStream
          .get()
          .filter(request -> request.blob().isPresent())
          .flatMap(request ->
              Flowable.<ImmutableMap<String, Object>>error(
                  new IllegalStateException("Camera disconnected")));
    }

    public static Flowable<String> countDown() {
      return Flowable.just("two", "one");
    }

    public static Flowable<ImmutableMap<Integer, String>> rankCities() {
      return Flowable.just(ImmutableMap.of(1, "Oslo"));
    }

    public static Flowable<ImmutableMap<String, Object>> openDoor() {
      return Flowable.just(ImmutableMap.of("door", new Door()));
    }

    public static Flowable<Object> analyze() {
      return Flowable.just(
          message("Connecting"),
          ImmutableMap.of("rows", 1),
          message("Almost done"),
          ImmutableMap.of("rows", 2));
    }

    private static Event message(String text) {
      return Event.builder().content(Content.fromParts(Part.fromText(text))).build();
    }

    public static Flowable<Event> sendCrowdedEvent() {
      return Flowable.just(
          Event.builder()
              .author("sendCrowdedEvent")
              .invocationId("not-this-one")
              .timestamp(1)
              .branch("somewhere.else")
              .content(Content.builder().role("model").parts(Part.fromText("Working")).build())
              .actions(
                  EventActions.builder()
                      .stateDelta(new ConcurrentHashMap<>(ImmutableMap.of("stage", "done")))
                      .build())
              .output("ten rows")
              .turnComplete(true)
              .build());
    }

    public static Flowable<?> reuseOneEvent() {
      List<Part> parts = new ArrayList<>(ImmutableList.of(Part.fromText("")));
      Event event =
          Event.builder().content(Content.builder().role("user").parts(parts).build()).build();
      return Flowable.just("Tick", "Tock")
          .map(text -> {
            parts.set(0, Part.fromText(text));
            return event;
          });
    }

    public static Flowable<Event> forwardAnotherAgentsEvent() {
      Part answer = Part.fromFunctionResponse("task_completed", ImmutableMap.of("rows", 1));
      return Flowable.just(
          Event.builder()
              .content(Content.fromParts(answer, Part.fromText("Looked it up")))
              .build());
    }

    public static Flowable<Object> sendEmptyEvent() {
      return Flowable.just(Event.builder().build(), ImmutableMap.of("rows", 1));
    }

    public static Flowable<Map<String, Object>> reuseOneMap() {
      List<Integer> steps = new ArrayList<>();
      Map<String, Object> update = new HashMap<>();
      update.put("steps", steps);
      return Flowable.just(1, 2)
          .map(step -> {
            steps.add(step);
            return update;
          });
    }

    public static ImmutableMap<String, Object> stopStreaming(String functionName) {
      return ImmutableMap.of("status", "stopped " + functionName);
    }

    private StreamingTools() {}
  }

  /** A streaming tool that never completes and records whether it was canceled. */
  public static final class EndlessWatch {
    final CountDownLatch canceled = new CountDownLatch(1);

    public Flowable<ImmutableMap<String, Object>> watchForever() {
      return Flowable.<ImmutableMap<String, Object>>never().doOnCancel(canceled::countDown);
    }
  }

  /** A streaming tool that sends a video frame while subscribing to its input stream. */
  public static final class FrameAtStartTool {
    private final LiveRequestQueue liveRequestQueue;
    private final TestLlm testLlm;

    FrameAtStartTool(LiveRequestQueue liveRequestQueue, TestLlm testLlm) {
      this.liveRequestQueue = liveRequestQueue;
      this.testLlm = testLlm;
    }

    public Flowable<ImmutableMap<String, Object>> readFirstFrame(LiveRequestQueue inputStream) {
      return inputStream
          .get()
          .doOnSubscribe(unused -> sendFrameAndAwaitSend())
          .filter(request -> request.blob().isPresent())
          .take(1)
          .map(request -> ImmutableMap.<String, Object>of("frame", "received"));
    }

    // Returns once the frame reaches the model, so the send loop has already decided whether the
    // tool's stream receives it while the tool is still subscribing.
    private void sendFrameAndAwaitSend() throws InterruptedException {
      sendVideoFrames(liveRequestQueue, 1);
      Instant deadline = Instant.now().plusSeconds(10);
      while (Instant.now().isBefore(deadline)
          && testLlm.getLiveRequestHistory().stream()
              .noneMatch(request -> request.blob().isPresent())) {
        Thread.sleep(10);
      }
    }
  }

  public static ImmutableMap<String, Object> getWeather(String location, String unit) {
    return ImmutableMap.of(
        "temperature", 22, "condition", "sunny", "location", location, "unit", unit);
  }

  @Test
  public void runLive_asyncFunctionCall_succeeds() throws Exception {
    Part functionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .name("getWeather")
                    .args(ImmutableMap.of("location", "San Francisco", "unit", "celsius"))
                    .build())
            .build();

    LlmResponse response1 =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(ImmutableList.of(functionCall)).build())
            .turnComplete(false)
            .build();
    LlmResponse response2 = LlmResponse.builder().turnComplete(true).build();

    TestLlm testLlm = new TestLlm(ImmutableList.of(response1, response2));

    LlmAgent rootAgent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(ImmutableList.of(FunctionTool.create(StreamingToolTest.class, "getWeather")))
            .build();

    InMemoryRunner runner = new InMemoryRunner(rootAgent);
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    liveRequestQueue.send(
        LiveRequest.builder()
            .blob(
                Part.fromBytes("What is the weather in San Francisco?".getBytes(UTF_8), "audio/pcm")
                    .inlineData()
                    .get())
            .build());

    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    List<Event> resEvents =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).toList().blockingGet();

    assertThat(resEvents).isNotNull();
    assertThat(resEvents).isNotEmpty();

    boolean functionCallFound = false;
    boolean functionResponseFound = false;

    for (Event event : resEvents) {
      if (event.content().isPresent()) {
        for (Part part : event.content().get().parts().orElse(ImmutableList.of())) {
          if (part.functionCall().isPresent()) {
            FunctionCall fc = part.functionCall().get();
            if (fc.name().get().equals("getWeather")) {
              functionCallFound = true;
              assertThat(fc.args().get().get("location")).isEqualTo("San Francisco");
              assertThat(fc.args().get().get("unit")).isEqualTo("celsius");
            }
          } else if (part.functionResponse().isPresent()) {
            FunctionResponse fr = part.functionResponse().get();
            if (fr.name().get().equals("getWeather")) {
              functionResponseFound = true;
              assertThat(fr.response().get().get("temperature")).isEqualTo(22);
              assertThat(fr.response().get().get("condition")).isEqualTo("sunny");
            }
          }
        }
      }
    }

    assertThat(functionCallFound).isTrue();
    assertThat(functionResponseFound).isTrue();
  }

  public static ImmutableMap<String, Object> getWeatherWithError(String location) {
    if (location.equals("Invalid Location")) {
      return ImmutableMap.of("error", "Location not found");
    }
    return ImmutableMap.of("temperature", 22, "condition", "sunny", "location", location);
  }

  @Test
  public void runLive_functionCall_returnsErrors() throws Exception {
    Part functionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .name("getWeatherWithError")
                    .args(ImmutableMap.of("location", "Invalid Location"))
                    .build())
            .build();

    LlmResponse response1 =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(ImmutableList.of(functionCall)).build())
            .turnComplete(false)
            .build();
    LlmResponse response2 = LlmResponse.builder().turnComplete(true).build();

    TestLlm testLlm = new TestLlm(ImmutableList.of(response1, response2));

    LlmAgent rootAgent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(
                ImmutableList.of(
                    FunctionTool.create(StreamingToolTest.class, "getWeatherWithError")))
            .build();

    InMemoryRunner runner = new InMemoryRunner(rootAgent);
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    liveRequestQueue.send(
        LiveRequest.builder()
            .blob(
                Part.fromBytes("What is weather in Invalid Location?".getBytes(UTF_8), "audio/pcm")
                    .inlineData()
                    .get())
            .build());

    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    List<Event> resEvents =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).toList().blockingGet();

    assertThat(resEvents).isNotNull();
    assertThat(resEvents).isNotEmpty();

    boolean functionCallFound = false;
    boolean functionResponseFound = false;
    for (Event event : resEvents) {
      if (event.content().isPresent()) {
        for (Part part : event.content().get().parts().orElse(ImmutableList.of())) {
          if (part.functionCall().isPresent()) {
            FunctionCall fc = part.functionCall().get();
            if (fc.name().get().equals("getWeatherWithError")) {
              functionCallFound = true;
              assertThat(fc.args().get().get("location")).isEqualTo("Invalid Location");
            }
          } else if (part.functionResponse().isPresent()) {
            FunctionResponse fr = part.functionResponse().get();
            if (fr.name().get().equals("getWeatherWithError")) {
              functionResponseFound = true;
              assertThat(fr.response().get().get("error")).isEqualTo("Location not found");
            }
          }
        }
      }
    }
    assertThat(functionCallFound).isTrue();
    assertThat(functionResponseFound).isTrue();
  }

  @Test
  public void runLive_videoStreamingTool_receivesVideoFramesAndSendsResultsToLlm()
      throws Exception {
    // Setup LLM to return a function call to monitorVideoStream, then a final response.
    Part functionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .id(CALL_ID)
                    .name("monitorVideoStream")
                    .args(ImmutableMap.of())
                    .build())
            .build();
    LlmResponse response1 =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(ImmutableList.of(functionCall)).build())
            .turnComplete(false)
            .build();
    LlmResponse response2 = LlmResponse.builder().turnComplete(true).build();
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm testLlm = openModelStream(modelDone, response1, response2);
    LlmAgent rootAgent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(
                ImmutableList.of(
                    FunctionTool.create(StreamingTools.class, "monitorVideoStream"),
                    FunctionTool.create(StreamingTools.class, "stopStreaming")))
            .build();

    InMemoryRunner runner = new InMemoryRunner(rootAgent);
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();

    // Send initial request to trigger the tool.
    liveRequestQueue.send(
        LiveRequest.builder()
            .content(Content.fromParts(Part.fromText("Monitor the video stream")))
            .build());

    // Run the agent and collect events.
    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();
    assertThat(awaitToolStarted(run, "monitorVideoStream")).isTrue();
    // The tool has started, so it reads video frames sent from this point on.
    sendVideoFrames(liveRequestQueue, 3);

    // Wait for the tool to send its 3 results back to the LLM
    assertThat(testLlm.waitForStreamingToolResults("monitorVideoStream", 3, Duration.ofSeconds(20)))
        .isTrue();
    List<Event> resEvents = finishRun(run, liveRequestQueue, modelDone);
    // Assert that the function call was made.
    boolean functionCallFound =
        resEvents.stream()
            .anyMatch(
                event ->
                    event.content().isPresent()
                        && event.content().get().parts().orElse(ImmutableList.of()).stream()
                            .anyMatch(
                                part ->
                                    part.functionCall().isPresent()
                                        && part.functionCall()
                                            .get()
                                            .name()
                                            .get()
                                            .equals("monitorVideoStream")));
    assertThat(functionCallFound).isTrue();

    // Assert that the tool's output was sent back to the LLM.
    Content frameResult =
        toolResult(
            "monitorVideoStream",
            ImmutableMap.of("people_count_alert", "Processed frame: detected 2 people"));
    assertThat(partialContentsSent(testLlm)).containsExactly(frameResult, frameResult, frameResult);
  }

  @Test
  public void runLive_inputStreamTools_onlyRunningToolReceivesRequests() throws Exception {
    Part functionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder().name("monitorVideoStream").args(ImmutableMap.of()).build())
            .build();
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm testLlm =
        openModelStream(
            modelDone,
            LlmResponse.builder()
                .content(
                    Content.builder().role("model").parts(ImmutableList.of(functionCall)).build())
                .turnComplete(false)
                .build(),
            LlmResponse.builder().turnComplete(true).build());
    LlmAgent rootAgent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(
                ImmutableList.of(
                    FunctionTool.create(StreamingTools.class, "monitorVideoStream"),
                    FunctionTool.create(StreamingTools.class, "countFrames")))
            .build();
    AtomicReference<InvocationContext> runContext = new AtomicReference<>();
    BasePlugin captureContext =
        new BasePlugin("capture_context") {
          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            runContext.set(invocationContext);
            return Maybe.empty();
          }
        };
    InMemoryRunner runner =
        new InMemoryRunner(rootAgent, "test-app", ImmutableList.of(captureContext));
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    liveRequestQueue.content(Content.fromParts(Part.fromText("Monitor the video stream")));

    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();
    assertThat(awaitToolStarted(run, "monitorVideoStream")).isTrue();
    LiveRequestQueue idleToolStream =
        runContext.get().activeStreamingTools().get("countFrames").stream();
    sendVideoFrames(liveRequestQueue, 3);

    assertThat(testLlm.waitForStreamingToolResults("monitorVideoStream", 3, Duration.ofSeconds(20)))
        .isTrue();
    idleToolStream.get().test().assertNoValues();
    List<Event> unused = finishRun(run, liveRequestQueue, modelDone);
  }

  @Test
  public void runLive_streamingToolReadingInputAtStart_receivesRequestSentWhileStarting()
      throws Exception {
    Part functionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder().name("readFirstFrame").args(ImmutableMap.of()).build())
            .build();
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm testLlm =
        openModelStream(
            modelDone,
            LlmResponse.builder()
                .content(
                    Content.builder().role("model").parts(ImmutableList.of(functionCall)).build())
                .turnComplete(false)
                .build());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    LlmAgent rootAgent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(
                ImmutableList.of(
                    FunctionTool.create(
                        new FrameAtStartTool(liveRequestQueue, testLlm), "readFirstFrame")))
            .build();
    InMemoryRunner runner = new InMemoryRunner(rootAgent);
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();

    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();

    assertThat(testLlm.waitForStreamingToolResults("readFirstFrame", 1, Duration.ofSeconds(20)))
        .isTrue();
    List<Event> unused = finishRun(run, liveRequestQueue, modelDone);
  }

  @Test
  public void runLive_failedInputStreamTool_receivesNoMoreRequests() throws Exception {
    Part functionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder().name("failOnFirstFrame").args(ImmutableMap.of()).build())
            .build();
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm testLlm =
        openModelStream(
            modelDone,
            LlmResponse.builder()
                .content(
                    Content.builder().role("model").parts(ImmutableList.of(functionCall)).build())
                .turnComplete(false)
                .build(),
            LlmResponse.builder().turnComplete(true).build());
    LlmAgent rootAgent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(ImmutableList.of(FunctionTool.create(StreamingTools.class, "failOnFirstFrame")))
            .build();
    AtomicReference<InvocationContext> runContext = new AtomicReference<>();
    BasePlugin captureContext =
        new BasePlugin("capture_context") {
          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            runContext.set(invocationContext);
            return Maybe.empty();
          }
        };
    InMemoryRunner runner =
        new InMemoryRunner(rootAgent, "test-app", ImmutableList.of(captureContext));
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    liveRequestQueue.content(Content.fromParts(Part.fromText("Watch the camera")));

    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();
    assertThat(awaitToolStarted(run, "failOnFirstFrame")).isTrue();
    LiveRequestQueue failedToolStream =
        runContext.get().activeStreamingTools().get("failOnFirstFrame").stream();
    // The first frame causes the tool to fail; the rest are sent after the failure.
    sendVideoFrames(liveRequestQueue, 4);

    assertThat(awaitFramesSent(testLlm, 4)).isTrue();
    assertThat(runContext.get().activeStreamingTools().get("failOnFirstFrame").task().isDisposed())
        .isTrue();
    failedToolStream.get().test().assertNoValues();
    List<Event> unused = finishRun(run, liveRequestQueue, modelDone);
  }

  /** Waits for the model to receive {@code count} video frames, and returns whether it did. */
  private static boolean awaitFramesSent(TestLlm testLlm, int count) throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(20);
    while (Instant.now().isBefore(deadline) && framesSent(testLlm) < count) {
      Thread.sleep(10);
    }
    return framesSent(testLlm) >= count;
  }

  private static long framesSent(TestLlm testLlm) {
    return testLlm.getLiveRequestHistory().stream()
        .filter(request -> request.blob().isPresent())
        .count();
  }

  /**
   * Returns a model whose live stream sends {@code responses} and stays open until {@code done}.
   */
  private static TestLlm openModelStream(CompletableSubject done, LlmResponse... responses) {
    return new TestLlm(
        () -> Flowable.fromArray(responses).concatWith(done.<LlmResponse>toFlowable()));
  }

  /**
   * Waits for the run to emit the response to the call that started {@code toolName}, and returns
   * whether it did.
   */
  private static boolean awaitToolStarted(TestSubscriber<Event> run, String toolName)
      throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(20);
    while (Instant.now().isBefore(deadline)) {
      if (run.values().stream()
          .flatMap(event -> event.functionResponses().stream())
          .anyMatch(response -> response.name().orElse("").equals(toolName))) {
        return true;
      }
      Thread.sleep(10);
    }
    return false;
  }

  /**
   * Closes the queue and the model stream, waits for the run to complete, and returns its events.
   */
  private static List<Event> finishRun(
      TestSubscriber<Event> run, LiveRequestQueue liveRequestQueue, CompletableSubject modelDone)
      throws InterruptedException {
    liveRequestQueue.close();
    modelDone.onComplete();
    assertThat(run.await(20, TimeUnit.SECONDS)).isTrue();
    run.assertComplete().assertNoErrors();
    return run.values();
  }

  private static void sendVideoFrames(LiveRequestQueue liveRequestQueue, int count) {
    for (int i = 1; i <= count; i++) {
      liveRequestQueue.realtime(
          Part.fromBytes(("fake_jpeg_data_" + i).getBytes(UTF_8), "image/jpeg").inlineData().get());
    }
  }

  @Test
  public void runLive_stopStreamingTool() throws Exception {
    Part startFunctionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .name("monitorStockPrice")
                    .args(ImmutableMap.of("stockSymbol", "TSLA"))
                    .build())
            .build();
    Part stopFunctionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .name("stopStreaming")
                    .args(ImmutableMap.of("functionName", "monitorStockPrice"))
                    .build())
            .build();

    LlmResponse response1 =
        LlmResponse.builder()
            .content(
                Content.builder().role("model").parts(ImmutableList.of(startFunctionCall)).build())
            .turnComplete(false)
            .build();
    LlmResponse response2 =
        LlmResponse.builder()
            .content(
                Content.builder().role("model").parts(ImmutableList.of(stopFunctionCall)).build())
            .turnComplete(false)
            .build();
    LlmResponse response3 = LlmResponse.builder().turnComplete(true).build();

    TestLlm testLlm = new TestLlm(ImmutableList.of(response1, response2, response3));

    LlmAgent rootAgent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(
                ImmutableList.of(
                    FunctionTool.create(StreamingTools.class, "monitorStockPrice"),
                    FunctionTool.create(StreamingTools.class, "stopStreaming")))
            .build();

    InMemoryRunner runner = new InMemoryRunner(rootAgent);
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    liveRequestQueue.send(
        LiveRequest.builder()
            .content(Content.fromParts(Part.fromText("Monitor TSLA and then stop")))
            .build());

    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    List<Event> resEvents =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).toList().blockingGet();

    assertThat(resEvents).isNotNull();
    assertThat(resEvents.size()).isAtLeast(1);

    boolean monitorCallFound =
        resEvents.stream()
            .anyMatch(
                event ->
                    event.content().isPresent()
                        && event.content().get().parts().orElse(ImmutableList.of()).stream()
                            .anyMatch(
                                part ->
                                    part.functionCall().isPresent()
                                        && part.functionCall()
                                            .get()
                                            .name()
                                            .get()
                                            .equals("monitorStockPrice")
                                        && part.functionCall()
                                            .get()
                                            .args()
                                            .get()
                                            .get("stockSymbol")
                                            .equals("TSLA")));
    assertThat(monitorCallFound).isTrue();

    boolean stopCallFound =
        resEvents.stream()
            .anyMatch(
                event ->
                    event.content().isPresent()
                        && event.content().get().parts().orElse(ImmutableList.of()).stream()
                            .anyMatch(
                                part ->
                                    part.functionCall().isPresent()
                                        && part.functionCall()
                                            .get()
                                            .name()
                                            .get()
                                            .equals("stopStreaming")
                                        && part.functionCall()
                                            .get()
                                            .args()
                                            .get()
                                            .get("functionName")
                                            .equals("monitorStockPrice")));
    assertThat(stopCallFound).isTrue();
  }

  @Test
  public void runLive_modelStreamEnds_stopsStreamingTools() throws Exception {
    EndlessWatch watch = new EndlessWatch();
    CompletableSubject modelDone = CompletableSubject.create();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> run = startWatch(watch, modelDone, liveRequestQueue);

    List<Event> unused = finishRun(run, liveRequestQueue, modelDone);

    assertThat(watch.canceled.getCount()).isEqualTo(0);
  }

  @Test
  public void runLive_callerCancels_stopsStreamingTools() throws Exception {
    EndlessWatch watch = new EndlessWatch();
    TestSubscriber<Event> run =
        startWatch(watch, CompletableSubject.create(), new LiveRequestQueue());

    run.cancel();

    assertThat(watch.canceled.getCount()).isEqualTo(0);
  }

  /** Starts a run where the model calls {@code watch}'s tool and waits until the tool runs. */
  private static TestSubscriber<Event> startWatch(
      EndlessWatch watch, CompletableSubject modelDone, LiveRequestQueue liveRequestQueue)
      throws InterruptedException {
    TestLlm testLlm =
        openModelStream(
            modelDone,
            LlmResponse.builder()
                .content(
                    Content.builder()
                        .role("model")
                        .parts(Part.fromFunctionCall("watchForever", ImmutableMap.of()))
                        .build())
                .build(),
            LlmResponse.builder().turnComplete(true).build());
    LlmAgent agent =
        LlmAgent.builder()
            .name("root_agent")
            .model(testLlm)
            .tools(ImmutableList.of(FunctionTool.create(watch, "watchForever")))
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();
    assertThat(awaitToolStarted(run, "watchForever")).isTrue();
    assertThat(watch.canceled.getCount()).isEqualTo(1);
    return run;
  }

  @Test
  public void runLive_streamingTool_sendsResultsAsPartialFunctionResponses() throws Exception {
    ImmutableList<Content> sent =
        partialContentsSentWhenCalling(
            "monitorStockPrice", ImmutableMap.of("stockSymbol", "GOOG"), /* resultCount= */ 3);

    assertThat(sent)
        .containsExactly(
            toolResult(
                "monitorStockPrice", ImmutableMap.of("price_alert", "Stock GOOG price: $150")),
            toolResult(
                "monitorStockPrice", ImmutableMap.of("price_alert", "Stock GOOG price: $155")),
            toolResult(
                "monitorStockPrice", ImmutableMap.of("price_alert", "Stock GOOG price: $160")))
        .inOrder();
  }

  @Test
  public void runLive_streamingToolWithNonMapResults_wrapsEachInResult() throws Exception {
    ImmutableList<Content> sent =
        partialContentsSentWhenCalling("countDown", ImmutableMap.of(), /* resultCount= */ 2);

    assertThat(sent)
        .containsExactly(
            toolResult("countDown", ImmutableMap.of("result", "two")),
            toolResult("countDown", ImmutableMap.of("result", "one")))
        .inOrder();
  }

  @Test
  public void runLive_streamingToolWithNonStringKeys_sendsKeysAsStrings() throws Exception {
    ImmutableList<Content> sent =
        partialContentsSentWhenCalling("rankCities", ImmutableMap.of(), /* resultCount= */ 1);

    assertThat(sent).containsExactly(toolResult("rankCities", ImmutableMap.of("1", "Oslo")));
  }

  @Test
  public void runLive_streamingToolWithValueWithoutJsonForm_sendsText() throws Exception {
    ImmutableList<Content> sent =
        partialContentsSentWhenCalling("openDoor", ImmutableMap.of(), /* resultCount= */ 1);

    assertThat(sent)
        .containsExactly(toolResult("openDoor", ImmutableMap.of("result", "{door=front door}")));
  }

  @Test
  public void runLive_streamingToolReusingOneMap_sendsEachUpdate() throws Exception {
    ImmutableList<Content> sent =
        partialContentsSentWhenCalling("reuseOneMap", ImmutableMap.of(), /* resultCount= */ 2);

    assertThat(sent)
        .containsExactly(
            toolResult("reuseOneMap", ImmutableMap.of("steps", ImmutableList.of(1))),
            toolResult("reuseOneMap", ImmutableMap.of("steps", ImmutableList.of(1, 2))))
        .inOrder();
  }

  @Test
  public void runLive_streamingToolResults_areNotUserInput() throws Exception {
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm testLlm =
        modelCallingTool(modelDone, "monitorStockPrice", ImmutableMap.of("stockSymbol", "GOOG"));
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    liveRequestQueue.content(Content.fromParts(Part.fromText("Monitor GOOG")));
    List<Content> screened = new CopyOnWriteArrayList<>();
    InMemoryRunner runner =
        new InMemoryRunner(
            LlmAgent.builder()
                .name("root_agent")
                .model(testLlm)
                .tools(FunctionTool.create(StreamingTools.class, "monitorStockPrice"))
                .beforeModelCallbackSync((context, request) -> {
                  screened.addAll(request.build().contents());
                  return Optional.empty();
                })
                .build());
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();

    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();
    // The user's message, the pending answer and three results.
    assertThat(awaitContentsSent(testLlm, 5)).isTrue();
    List<Event> unused = finishRun(run, liveRequestQueue, modelDone);
    ImmutableList<Event> saved =
        runner.sessionService().listEvents(session.sessionKey()).blockingGet().events();

    assertThat(screened.stream().map(Content::text)).containsExactly("Monitor GOOG");
    assertThat(
            saved.stream()
                .filter(event -> event.author().equals("user"))
                .map(event -> event.content().get().text()))
        .containsExactly("Monitor GOOG");
  }

  @Test
  public void runLive_streamingToolYieldsEvents_userGetsThemAndModelDoesNot() throws Exception {
    ToolRun run = runCalling("analyze", /* resultCount= */ 2, /* messageCount= */ 2);

    assertThat(run.messages().stream().map(event -> event.content().get().text()))
        .containsExactly("Connecting", "Almost done")
        .inOrder();
    assertThat(run.contentsSent())
        .containsExactly(
            toolResult("analyze", ImmutableMap.of("rows", 1)),
            toolResult("analyze", ImmutableMap.of("rows", 2)))
        .inOrder();
  }

  @Test
  public void runLive_streamingToolYieldsEvents_savesThemAsTheAgentsUnderTheCall()
      throws Exception {
    ToolRun run = runCalling("analyze", /* resultCount= */ 2, /* messageCount= */ 2);

    Event message = run.messages().get(0);
    assertThat(message.author()).isEqualTo("root_agent");
    assertThat(message.content().get().role()).hasValue("user");
    assertThat(message.branch()).hasValue("analyze@" + CALL_ID);
    assertThat(message.invocationId()).isEqualTo(run.events().get(0).invocationId());
    assertThat(run.saved()).containsAtLeastElementsIn(run.messages()).inOrder();
  }

  @Test
  public void runLive_streamingToolYieldsEventWithOtherFields_deliversOnlyTheContent()
      throws Exception {
    ToolRun run = runCalling("sendCrowdedEvent", /* resultCount= */ 0, /* messageCount= */ 1);

    Event message = run.messages().get(0);
    assertThat(message)
        .isEqualTo(
            Event.builder()
                .id(message.id())
                .timestamp(message.timestamp())
                .invocationId(run.events().get(0).invocationId())
                .author("root_agent")
                .branch("sendCrowdedEvent@" + CALL_ID)
                .content(Content.builder().role("user").parts(Part.fromText("Working")).build())
                .build());
    assertThat(message.timestamp()).isGreaterThan(1);
  }

  @Test
  public void runLive_streamingToolReusesOneEvent_deliversEachAsItWas() throws Exception {
    ToolRun run = runCalling("reuseOneEvent", /* resultCount= */ 0, /* messageCount= */ 2);

    assertThat(run.messages().stream().map(event -> event.content().get().text()))
        .containsExactly("Tick", "Tock")
        .inOrder();
    assertThat(run.messages().stream().map(Event::id).collect(toImmutableSet())).hasSize(2);
  }

  @Test
  public void runLive_streamingToolForwardsAnAnswerInAnEvent_modelDoesNotGetIt() throws Exception {
    ToolRun run =
        runCalling("forwardAnotherAgentsEvent", /* resultCount= */ 0, /* messageCount= */ 1);

    assertThat(run.testLlm().getFunctionResponses("task_completed")).isEmpty();
  }

  @Test
  public void runLive_streamingToolYieldsEventWithoutContent_dropsItAndGoesOn() throws Exception {
    ToolRun run = runCalling("sendEmptyEvent", /* resultCount= */ 1, /* messageCount= */ 0);

    assertThat(run.messages()).isEmpty();
    assertThat(run.contentsSent())
        .containsExactly(toolResult("sendEmptyEvent", ImmutableMap.of("rows", 1)));
  }

  @Test
  public void runLive_afterStreamingToolYieldedEvents_historyLeavesThemOut() throws Exception {
    ToolRun first = runCalling("analyze", /* resultCount= */ 2, /* messageCount= */ 2);

    Session session =
        first
            .runner()
            .sessionService()
            .getSession(first.sessionKey(), /* config= */ null)
            .blockingGet();
    TestSubscriber<Event> second =
        first.runner().runLive(session, new LiveRequestQueue(), BIDI_STREAMING_RUN_CONFIG).test();
    assertThat(second.await(20, TimeUnit.SECONDS)).isTrue();
    second.assertNoErrors();

    List<Content> history = first.testLlm().getRequests().get(1).contents();
    assertThat(history.toString()).contains("analyze");
    assertThat(history.toString()).doesNotContain("Connecting");
  }

  @Test
  public void runLive_streamingToolYieldsEvents_outputKeyGetsOnlyTheModelsAnswer()
      throws Exception {
    CompletableSubject modelDone = CompletableSubject.create();
    Part functionCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder().id(CALL_ID).name("analyze").args(ImmutableMap.of()).build())
            .build();
    TestLlm testLlm =
        openModelStream(
            modelDone,
            LlmResponse.builder()
                .content(Content.builder().role("model").parts(functionCall).build())
                .turnComplete(false)
                .build(),
            LlmResponse.builder()
                // In the user role, as an answer from a model callback can be.
                .content(Content.fromParts(Part.fromText("Two rows")))
                .turnComplete(true)
                .build());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    InMemoryRunner runner =
        new InMemoryRunner(
            LlmAgent.builder()
                .name("root_agent")
                .model(testLlm)
                .tools(FunctionTool.create(StreamingTools.class, "analyze"))
                .outputKey("answer")
                .build());
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();
    assertThat(awaitMessages(run, /* count= */ 3)).isTrue();
    List<Event> events = finishRun(run, liveRequestQueue, modelDone);

    assertThat(
            events.stream()
                .filter(event -> event.actions().stateDelta().containsKey("answer"))
                .map(event -> event.actions().stateDelta().get("answer")))
        .containsExactly("Two rows");
  }

  /** What a live run did after its model called a streaming tool. */
  private record ToolRun(
      InMemoryRunner runner,
      SessionKey sessionKey,
      TestLlm testLlm,
      ImmutableList<Event> events,
      ImmutableList<Event> saved,
      ImmutableList<Content> contentsSent) {

    /** Returns the events with text; the model in these tests says nothing itself. */
    ImmutableList<Event> messages() {
      return events.stream().filter(StreamingToolTest::hasText).collect(toImmutableList());
    }
  }

  private static boolean hasText(Event event) {
    return event.content().map(Content::text).filter(text -> !text.isEmpty()).isPresent();
  }

  private static boolean awaitMessages(TestSubscriber<Event> run, int count)
      throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(20);
    while (run.values().stream().filter(StreamingToolTest::hasText).count() < count) {
      if (Instant.now().isAfter(deadline)) {
        return false;
      }
      Thread.sleep(10);
    }
    return true;
  }

  private static ToolRun runCalling(String toolName, int resultCount, int messageCount)
      throws InterruptedException {
    return runCalling(toolName, ImmutableMap.of(), resultCount, messageCount);
  }

  /** Runs an agent whose model calls {@code toolName} of {@link StreamingTools}. */
  private static ToolRun runCalling(
      String toolName, ImmutableMap<String, Object> args, int resultCount, int messageCount)
      throws InterruptedException {
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm testLlm = modelCallingTool(modelDone, toolName, args);
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    InMemoryRunner runner =
        new InMemoryRunner(
            LlmAgent.builder()
                .name("root_agent")
                .model(testLlm)
                .tools(FunctionTool.create(StreamingTools.class, toolName))
                .build());
    Session session = runner.sessionService().createSession("test-app", "test-user").blockingGet();
    TestSubscriber<Event> run =
        runner.runLive(session, liveRequestQueue, BIDI_STREAMING_RUN_CONFIG).test();
    // The pending answer comes on top of the results.
    assertThat(awaitContentsSent(testLlm, resultCount + 1)).isTrue();
    assertThat(awaitMessages(run, messageCount)).isTrue();
    List<Event> events = finishRun(run, liveRequestQueue, modelDone);
    return new ToolRun(
        runner,
        session.sessionKey(),
        testLlm,
        ImmutableList.copyOf(events),
        runner.sessionService().listEvents(session.sessionKey()).blockingGet().events(),
        partialContentsSent(testLlm));
  }

  /**
   * Runs an agent whose model calls {@code toolName} of {@link StreamingTools}, and returns the
   * partial contents the model receives.
   */
  private static ImmutableList<Content> partialContentsSentWhenCalling(
      String toolName, ImmutableMap<String, Object> args, int resultCount)
      throws InterruptedException {
    return runCalling(toolName, args, resultCount, /* messageCount= */ 0).contentsSent();
  }

  /** Returns a model that calls {@code toolName} once and streams until {@code done}. */
  private static TestLlm modelCallingTool(
      CompletableSubject done, String toolName, ImmutableMap<String, Object> args) {
    Part functionCall =
        Part.builder()
            .functionCall(FunctionCall.builder().id(CALL_ID).name(toolName).args(args).build())
            .build();
    return openModelStream(
        done,
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(functionCall).build())
            .turnComplete(false)
            .build(),
        LlmResponse.builder().turnComplete(true).build());
  }

  private static boolean awaitContentsSent(TestLlm testLlm, int count) {
    return testLlm.waitForLiveRequests(
        request -> request.content().isPresent(), count, Duration.ofSeconds(20));
  }

  private static ImmutableList<Content> partialContentsSent(TestLlm testLlm) {
    return testLlm.getLiveRequestHistory().stream()
        .filter(LiveRequest::isPartial)
        .flatMap(request -> request.content().stream())
        .collect(toImmutableList());
  }

  private static Content toolResult(String toolName, ImmutableMap<String, Object> response) {
    return Content.builder()
        .role("user")
        .parts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .id(CALL_ID)
                        .name(toolName)
                        .response(response)
                        .build())
                .build())
        .build();
  }
}
