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

package com.google.adk.plugins.agentanalytics;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Callbacks.BeforeModelCallback;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.Gemini;
import com.google.adk.models.GeminiLiveTransport;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.GetSessionConfig;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.ListEventsResponse;
import com.google.adk.sessions.ListSessionsResponse;
import com.google.adk.sessions.Session;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.api.core.ApiFutures;
import com.google.auth.Credentials;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.bigquery.Table;
import com.google.cloud.bigquery.TableId;
import com.google.cloud.bigquery.storage.v1.AppendRowsResponse;
import com.google.cloud.bigquery.storage.v1.BigQueryWriteClient;
import com.google.cloud.bigquery.storage.v1.StreamWriter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.LiveConnectConfig;
import com.google.genai.types.LiveSendClientContentParameters;
import com.google.genai.types.LiveSendRealtimeInputParameters;
import com.google.genai.types.LiveSendToolResponseParameters;
import com.google.genai.types.LiveServerContent;
import com.google.genai.types.LiveServerGoAway;
import com.google.genai.types.LiveServerMessage;
import com.google.genai.types.LiveServerToolCall;
import com.google.genai.types.Part;
import com.google.genai.types.Transcription;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.VectorLoader;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.message.ArrowRecordBatch;
import org.jspecify.annotations.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class BigQueryAgentAnalyticsPluginE2ETest {
  private BigQuery mockBigQuery;
  private StreamWriter mockWriter;
  private BigQueryWriteClient mockWriteClient;
  private BigQueryLoggerConfig config;
  private PluginState state;
  private BigQueryAgentAnalyticsPlugin plugin;
  private Runner runner;
  private BaseAgent fakeAgent;
  private final List<Map<String, Object>> capturedRows = new CopyOnWriteArrayList<>();

  @Before
  public void setUp() throws Exception {
    mockBigQuery = mock(BigQuery.class);
    mockWriter = mock(StreamWriter.class);
    mockWriteClient = mock(BigQueryWriteClient.class);

    config =
        BigQueryLoggerConfig.builder()
            .enabled(true)
            .projectId("project")
            .datasetId("dataset")
            .tableName("table")
            .batchSize(10)
            .batchFlushInterval(Duration.ofSeconds(10))
            .credentials(mock(Credentials.class))
            .build();

    when(mockBigQuery.getOptions())
        .thenReturn(BigQueryOptions.newBuilder().setProjectId("test-project").build());
    when(mockBigQuery.getTable(any(TableId.class))).thenReturn(mock(Table.class));
    when(mockWriter.append(any(ArrowRecordBatch.class)))
        .thenReturn(ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance()));

    state =
        new PluginState(config) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }

          @Override
          protected BatchProcessor removeProcessor(String invocationId) {
            return null;
          }
        };

    plugin = new BigQueryAgentAnalyticsPlugin(config, mockBigQuery, state);
    stubArrowDecodingWriter(
        mockWriter, () -> state.getBatchProcessors().iterator().next(), capturedRows);

    fakeAgent = new FakeAgent("test_agent");
    runner = Runner.builder().agent(fakeAgent).appName("test_app").plugins(plugin).build();
  }

  @After
  public void tearDown() {
    if (plugin != null) {
      plugin.close().blockingAwait();
    }
  }

  @Test
  public void runAgent_logsAgentStartingAndCompleted() throws Exception {
    Session session = runner.sessionService().createSession("test_app", "user").blockingGet();
    String sessionId = session.id();

    runner
        .runAsync("user", sessionId, Content.fromParts(Part.fromText("hello")))
        .blockingSubscribe();

    // Ensure everything is flushed. The BatchProcessor flushes asynchronously sometimes,
    // but the direct flush() call should help. We wait up to 2 seconds for all 5 expected events.
    BatchProcessor batchProcessor = state.getBatchProcessors().iterator().next();
    for (int i = 0; i < 20 && capturedRows.size() < 5; i++) {
      batchProcessor.flush();
      if (capturedRows.size() < 5) {
        Thread.sleep(100);
      }
    }

    // Verify presence of expected events
    List<String> eventTypes =
        capturedRows.stream().map(row -> (String) row.get("event_type")).toList();

    assertFalse("capturedRows should not be empty", capturedRows.isEmpty());
    assertTrue(
        "Events should contain AGENT_STARTING. Actual: " + eventTypes,
        eventTypes.contains("AGENT_STARTING"));
    assertTrue(
        "Events should contain AGENT_COMPLETED. Actual: " + eventTypes,
        eventTypes.contains("AGENT_COMPLETED"));
    assertTrue(
        "Events should contain USER_MESSAGE_RECEIVED. Actual: " + eventTypes,
        eventTypes.contains("USER_MESSAGE_RECEIVED"));
    assertTrue(
        "Events should contain INVOCATION_STARTING. Actual: " + eventTypes,
        eventTypes.contains("INVOCATION_STARTING"));
    assertTrue(
        "Events should contain INVOCATION_COMPLETED. Actual: " + eventTypes,
        eventTypes.contains("INVOCATION_COMPLETED"));

    // Verify common fields for one of the rows
    Map<String, Object> agentStartingRow =
        capturedRows.stream()
            .filter(row -> Objects.equals(row.get("event_type"), "AGENT_STARTING"))
            .findFirst()
            .orElseThrow();

    assertEquals("test_agent", agentStartingRow.get("agent"));
    assertEquals(sessionId, agentStartingRow.get("session_id"));
    assertEquals("user", agentStartingRow.get("user_id"));
    assertNotNull("invocation_id should be populated", agentStartingRow.get("invocation_id"));
    assertTrue("timestamp should be positive", (Long) agentStartingRow.get("timestamp") > 0);
    // AGENT_STARTING is not a content-bearing event, so is_truncated is not set and should be null.
    assertNull(agentStartingRow.get("is_truncated"));

    // Verify content for USER_MESSAGE_RECEIVED
    Map<String, Object> userMessageRow =
        capturedRows.stream()
            .filter(row -> Objects.equals(row.get("event_type"), "USER_MESSAGE_RECEIVED"))
            .findFirst()
            .orElseThrow();
    String contentJson = (String) userMessageRow.get("content");
    assertTrue("Content should contain 'hello'", contentJson.contains("hello"));

    // Verify order
    int userMessageIdx = eventTypes.indexOf("USER_MESSAGE_RECEIVED");
    int invocationStartIdx = eventTypes.indexOf("INVOCATION_STARTING");
    int agentStartIdx = eventTypes.indexOf("AGENT_STARTING");
    int agentCompletedIdx = eventTypes.indexOf("AGENT_COMPLETED");
    int invocationCompletedIdx = eventTypes.indexOf("INVOCATION_COMPLETED");

    assertTrue(
        "USER_MESSAGE_RECEIVED should be first by Runner implementation",
        userMessageIdx < invocationStartIdx);
    assertTrue(
        "INVOCATION_STARTING should be before AGENT_STARTING", invocationStartIdx < agentStartIdx);
    assertTrue(
        "AGENT_STARTING should be before AGENT_COMPLETED", agentStartIdx < agentCompletedIdx);
    assertTrue(
        "AGENT_COMPLETED should be before INVOCATION_COMPLETED",
        agentCompletedIdx < invocationCompletedIdx);
  }

  @Test
  public void runAsync_shortCircuitedBeforeModel_closesLlmAgentAndInvocationSpans()
      throws Exception {
    // The plugin's before-model callback runs first, then the agent's callback answers instead.
    LlmAgent agent =
        LlmAgent.builder()
            .name("short_circuit_agent")
            .model(new UnreachableLlm())
            .beforeModelCallbackSync((callbackContext, llmRequest) ->
                Optional.of(
                    LlmResponse.builder()
                        .content(Content.fromParts(Part.fromText("cached answer")))
                        .build()))
            .build();
    Runner shortCircuitRunner =
        Runner.builder().agent(agent).appName("test_app").plugins(plugin).build();
    Session session =
        shortCircuitRunner.sessionService().createSession("test_app", "user").blockingGet();

    shortCircuitRunner
        .runAsync("user", session.id(), Content.fromParts(Part.fromText("hello")))
        .blockingSubscribe();
    awaitCapturedRows(7);

    Map<String, Object> invocationStarting = onlyRow("INVOCATION_STARTING");
    Map<String, Object> agentStarting = onlyRow("AGENT_STARTING");
    Map<String, Object> agentResponse = onlyRow("AGENT_RESPONSE");
    Map<String, Object> agentCompleted = onlyRow("AGENT_COMPLETED");
    Map<String, Object> invocationCompleted = onlyRow("INVOCATION_COMPLETED");
    assertTrue(
        capturedRows.stream()
            .noneMatch(row -> Objects.equals(row.get("event_type"), "LLM_RESPONSE")));
    assertEquals(agentStarting.get("span_id"), onlyRow("LLM_REQUEST").get("parent_span_id"));
    // The callback's answer replaces the model call, so it belongs to the agent span.
    assertEquals(agentStarting.get("span_id"), agentResponse.get("span_id"));
    assertEquals(invocationStarting.get("span_id"), agentResponse.get("parent_span_id"));
    assertEquals(agentStarting.get("span_id"), agentCompleted.get("span_id"));
    assertEquals(invocationStarting.get("span_id"), agentCompleted.get("parent_span_id"));
    assertNotNull("AGENT_COMPLETED should record latency", agentCompleted.get("latency_ms"));
    assertEquals(invocationStarting.get("span_id"), invocationCompleted.get("span_id"));
    assertNull(invocationCompleted.get("parent_span_id"));
    assertNotNull(
        "INVOCATION_COMPLETED should record latency", invocationCompleted.get("latency_ms"));
  }

  @Test
  public void runAsync_asyncAppendEventWithTransfer_preservesNextAgentLlmRequestSpan()
      throws Exception {
    CompletableFuture<Void> transferAppendEntered = new CompletableFuture<>();
    CompletableFuture<Void> releaseTransferAppend = new CompletableFuture<>();
    CompletableFuture<Void> workerModelEntered = new CompletableFuture<>();
    CompletableFuture<Void> releaseWorkerModel = new CompletableFuture<>();

    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .model(new FixedReplyLlm("worker answer", workerModelEntered, releaseWorkerModel))
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .model(new FixedReplyLlm("handing off"))
            .subAgents(worker)
            .afterModelCallbackSync((ctx, resp) -> {
              ctx.eventActions().setTransferToAgent("worker");
              return Optional.of(resp);
            })
            .build();
    // Hold coordinator's transfer onEventCallback until worker's LLM_REQUEST span is open.
    BasePlugin gateTransferEventPlugin =
        new BasePlugin("gate_transfer_event") {
          @Override
          public Maybe<Event> onEventCallback(InvocationContext invocationContext, Event event) {
            if (event.actions().transferToAgent().isPresent()) {
              return Completable.fromFuture(workerModelEntered)
                  .subscribeOn(Schedulers.io())
                  .andThen(Maybe.empty());
            }
            return Maybe.empty();
          }
        };
    InMemorySessionService delegate = new InMemorySessionService();
    BaseSessionService asyncSessions =
        new DelayedAppendSessionService(
            delegate,
            event -> event.actions().transferToAgent().isPresent(),
            transferAppendEntered,
            releaseTransferAppend);
    Runner transferRunner =
        Runner.builder()
            .agent(coordinator)
            .appName("test_app")
            .sessionService(asyncSessions)
            .plugins(gateTransferEventPlugin, plugin)
            .build();
    Session session = delegate.createSession("test_app", "user").blockingGet();

    TestSubscriber<Event> testSubscriber =
        transferRunner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("go")))
            .test();
    transferAppendEntered.get(5, SECONDS);
    releaseTransferAppend.complete(null);
    workerModelEntered.get(5, SECONDS);
    await(
        "coordinator transfer event processed while worker model call is open",
        () ->
            testSubscriber.values().stream()
                .anyMatch(event -> event.actions().transferToAgent().isPresent()));
    releaseWorkerModel.complete(null);
    assertTrue(testSubscriber.await(5, SECONDS));
    testSubscriber.assertComplete();
    awaitInvocationCompleted();

    ImmutableList<Map<String, Object>> agentStartings = rowsOfType("AGENT_STARTING");
    ImmutableList<Map<String, Object>> llmRequests = rowsOfType("LLM_REQUEST");
    ImmutableList<Map<String, Object>> llmResponses = rowsOfType("LLM_RESPONSE");
    assertEquals(2, agentStartings.size());
    assertEquals(2, llmRequests.size());
    assertEquals(2, llmResponses.size());
    assertEquals(llmRequests.get(0).get("span_id"), llmResponses.get(0).get("span_id"));
    assertEquals(llmRequests.get(1).get("span_id"), llmResponses.get(1).get("span_id"));
    assertEquals(agentStartings.get(1).get("span_id"), llmResponses.get(1).get("parent_span_id"));
    // The coordinator's reply is logged with the worker's spans open, yet keeps its own span.
    ImmutableList<Map<String, Object>> agentResponses = rowsOfType("AGENT_RESPONSE");
    assertEquals(2, agentResponses.size());
    assertTrue(((String) agentResponses.get(0).get("content")).contains("handing off"));
    assertEquals(agentStartings.get(0).get("span_id"), agentResponses.get(0).get("span_id"));
    assertTrue(((String) agentResponses.get(1).get("content")).contains("worker answer"));
    assertEquals(agentStartings.get(1).get("span_id"), agentResponses.get(1).get("span_id"));
    assertEquals(2, rowsOfType("AGENT_COMPLETED").size());
    assertNotNull(
        "INVOCATION_COMPLETED should record latency",
        onlyRow("INVOCATION_COMPLETED").get("latency_ms"));
  }

  @Test
  public void runLive_withBigQueryAgentAnalyticsPlugin_unwindsLlmAgentAndInvocationSpans()
      throws Exception {
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      // Agent beforeModelCallback writes state without blocking, emitting a STATE_DELTA event.
      LlmAgent agent =
          LlmAgent.builder()
              .name("agent")
              .model(model)
              // Run send-loop screening on the test thread for deterministic step ordering.
              .executor(Runnable::run)
              .beforeModelCallback((callbackContext, llmRequestBuilder) -> {
                callbackContext.state().put("screened", true);
                return Maybe.empty();
              })
              .build();
      Runner liveRunner =
          Runner.builder().agent(agent).appName("test_app").plugins(live.plugin).build();
      Session session = liveRunner.sessionService().createSession("test_app", "user").blockingGet();
      LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      // 1. Partial typed input followed by complete typed input before model responds.
      liveRequestQueue.content(
          Content.fromParts(Part.fromText("partial input")), /* partial= */ true);
      await(
          "first typed input request",
          () ->
              transport.clientContents.size() == 1
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 1
                  && rowsOfType(live.rows, "STATE_DELTA").size() == 1);
      liveRequestQueue.content(Content.fromParts(Part.fromText("complete input")));
      await(
          "second typed input request",
          () ->
              transport.clientContents.size() == 2
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 2
                  && rowsOfType(live.rows, "STATE_DELTA").size() == 2);

      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");
      String request2SpanId = (String) rowsOfType(live.rows, "LLM_REQUEST").get(1).get("span_id");

      // 2. Mid-turn audio chunk before partial outputTranscription chunks and turnComplete=true.
      int eventsBeforeAudio = testSubscriber.values().size();
      transport.push(audioChunk(new byte[] {1, 2, 3}));
      await(
          "audio inlineData chunk",
          () ->
              testSubscriber.values().stream()
                  .skip(eventsBeforeAudio)
                  .anyMatch(BigQueryAgentAnalyticsPluginE2ETest::hasAudioInlineData));
      assertEquals(request2SpanId, live.currentRootSpanId(invocationId).orElse(null));
      transport.push(spoken("Hel"));
      transport.push(spoken("lo"));
      await(
          "first turn output transcription",
          () ->
              testSubscriber.values().size() >= eventsBeforeAudio + 3
                  && rowsOfType(live.rows, "LLM_RESPONSE").size() == 2);
      transport.push(turnComplete());
      await(
          "first turn complete",
          () ->
              testSubscriber.values().stream().filter(e -> e.turnComplete().orElse(false)).count()
                  >= 1);
      // Turn end must close llm_request immediately before the next beforeModelCallback pre-pop.
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      // 3. Spoken input turn: finished inputTranscription triggers screening before output.
      transport.push(heardFinished("What is the weather?"));
      await(
          "spoken input screening",
          () ->
              rowsOfType(live.rows, "LLM_REQUEST").size() == 3
                  && rowsOfType(live.rows, "STATE_DELTA").size() == 3
                  && testSubscriber.values().stream()
                      .anyMatch(e ->
                          e.inputTranscription().flatMap(Transcription::finished).orElse(false)));
      transport.push(spoken("Sun"));
      transport.push(spoken("ny"));
      await(
          "second turn output transcription",
          () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 4);
      transport.push(turnComplete());
      await(
          "second turn complete",
          () ->
              testSubscriber.values().stream().filter(e -> e.turnComplete().orElse(false)).count()
                  >= 2);
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      // 4. Typed input + partial output transcription, then close mid-turn.
      liveRequestQueue.content(Content.fromParts(Part.fromText("third input")));
      await(
          "third typed input request",
          () ->
              transport.clientContents.size() == 3
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 4
                  && rowsOfType(live.rows, "STATE_DELTA").size() == 4);
      int eventsBeforeThirdOutput = testSubscriber.values().size();
      transport.push(spoken("Mid turn"));
      await(
          "third turn output transcription",
          () ->
              testSubscriber.values().size() > eventsBeforeThirdOutput
                  && rowsOfType(live.rows, "LLM_RESPONSE").size() == 5);

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();
      assertEquals(1, transport.closeCount.get());

      ImmutableList<Map<String, Object>> llmRequests = rowsOfType(live.rows, "LLM_REQUEST");
      assertEquals(4, llmRequests.size());
      Set<String> llmRequestSpanIds = new HashSet<>();
      for (Map<String, Object> llmRequest : llmRequests) {
        assertEquals(agentSpanId, llmRequest.get("parent_span_id"));
        String spanId = (String) llmRequest.get("span_id");
        assertNotEquals(agentSpanId, spanId);
        llmRequestSpanIds.add(spanId);
      }
      assertEquals(4, llmRequestSpanIds.size());

      ImmutableList<Map<String, Object>> stateDeltas = rowsOfType(live.rows, "STATE_DELTA");
      assertEquals(4, stateDeltas.size());
      for (int i = 0; i < 4; i++) {
        assertEquals(llmRequests.get(i).get("span_id"), stateDeltas.get(i).get("span_id"));
        assertEquals(agentSpanId, stateDeltas.get(i).get("parent_span_id"));
      }

      ImmutableList<Map<String, Object>> llmResponses = rowsOfType(live.rows, "LLM_RESPONSE");
      assertEquals(5, llmResponses.size());
      assertEquals(llmRequests.get(1).get("span_id"), llmResponses.get(0).get("span_id"));
      assertEquals(llmRequests.get(1).get("span_id"), llmResponses.get(1).get("span_id"));
      assertEquals(llmRequests.get(2).get("span_id"), llmResponses.get(2).get("span_id"));
      assertEquals(llmRequests.get(2).get("span_id"), llmResponses.get(3).get("span_id"));
      assertEquals(llmRequests.get(3).get("span_id"), llmResponses.get(4).get("span_id"));
      for (Map<String, Object> llmResponse : llmResponses) {
        assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
      }

      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    }
  }

  @Test
  public void runLive_toolCall_reopensLlmRequestSpanForPostToolResponse() throws Exception {
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder()
              .name("weather_agent")
              .model(model)
              .executor(Runnable::run)
              .tools(new FixedTool("lookup_weather", ImmutableMap.of("temp_f", 72)))
              .build();
      Runner liveRunner =
          Runner.builder().agent(agent).appName("test_app").plugins(live.plugin).build();
      Session session = liveRunner.sessionService().createSession("test_app", "user").blockingGet();
      LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("What is the weather?")));
      await(
          "initial typed request",
          () ->
              transport.clientContents.size() == 1
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");
      String initialLlmSpanId = (String) onlyRow(live.rows, "LLM_REQUEST").get("span_id");

      // Tool responses bypass beforeModelCallback, so onEventCallback reopens an llm_request span.
      transport.push(spoken("Checking"));
      await("pre-tool speech", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 1);
      transport.push(toolCall("fc-weather", "lookup_weather"));
      await(
          "tool execution and forwarded function response",
          () ->
              transport.toolResponses.size() == 1
                  && rowsOfType(live.rows, "TOOL_COMPLETED").size() == 1
                  && testSubscriber.values().stream()
                      .anyMatch(event -> !event.functionResponses().isEmpty()));

      String postToolLlmSpanId = live.currentRootSpanId(invocationId).orElseThrow();
      assertNotEquals(agentSpanId, postToolLlmSpanId);
      assertNotEquals(initialLlmSpanId, postToolLlmSpanId);

      transport.push(spoken("It is 72 degrees."));
      await("post-tool speech", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 2);
      transport.push(turnComplete());
      await(
          "post-tool turn complete",
          () -> testSubscriber.values().stream().anyMatch(e -> e.turnComplete().orElse(false)));
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      Map<String, Object> toolStarting = onlyRow(live.rows, "TOOL_STARTING");
      Map<String, Object> toolCompleted = onlyRow(live.rows, "TOOL_COMPLETED");
      assertEquals(agentSpanId, toolStarting.get("parent_span_id"));
      assertEquals(toolStarting.get("span_id"), toolCompleted.get("span_id"));
      assertEquals(agentSpanId, toolCompleted.get("parent_span_id"));
      assertNotNull(toolCompleted.get("latency_ms"));

      ImmutableList<Map<String, Object>> llmResponses = rowsOfType(live.rows, "LLM_RESPONSE");
      assertEquals(2, llmResponses.size());
      assertEquals(initialLlmSpanId, llmResponses.get(0).get("span_id"));
      assertEquals(agentSpanId, llmResponses.get(0).get("parent_span_id"));
      assertEquals(postToolLlmSpanId, llmResponses.get(1).get("span_id"));
      assertEquals(agentSpanId, llmResponses.get(1).get("parent_span_id"));
      assertNotEquals(toolStarting.get("span_id"), llmResponses.get(1).get("span_id"));

      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    }
  }

  @Test
  public void
      runLive_toolCall_ignoresEmptyTranscriptionAndPreOutputTurnCompleteBeforePostToolReply()
          throws Exception {
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder()
              .name("weather_agent")
              .model(model)
              .executor(Runnable::run)
              .tools(new FixedTool("lookup_weather", ImmutableMap.of("temp_f", 72)))
              .build();
      Runner liveRunner =
          Runner.builder().agent(agent).appName("test_app").plugins(live.plugin).build();
      Session session = liveRunner.sessionService().createSession("test_app", "user").blockingGet();
      LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("What is the weather?")));
      await(
          "initial typed request",
          () ->
              transport.clientContents.size() == 1
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");

      transport.push(toolCall("fc-weather", "lookup_weather"));
      await(
          "tool execution and forwarded function response",
          () ->
              transport.toolResponses.size() == 1
                  && rowsOfType(live.rows, "TOOL_COMPLETED").size() == 1
                  && testSubscriber.values().stream()
                      .anyMatch(event -> !event.functionResponses().isEmpty()));
      String postToolLlmSpanId = live.currentRootSpanId(invocationId).orElseThrow();
      assertNotEquals(agentSpanId, postToolLlmSpanId);

      // The server ends the tool-call turn after the tool response, before the reply starts.
      transport.push(spokenFinished(""));
      transport.push(turnComplete());
      await(
          "empty transcription and tool-call turn complete",
          () ->
              testSubscriber.values().stream().anyMatch(e -> hasOutputTranscription(e, ""))
                  && testSubscriber.values().stream()
                      .anyMatch(e -> e.turnComplete().orElse(false)));
      assertEquals(postToolLlmSpanId, live.currentRootSpanId(invocationId).orElse(null));

      transport.push(spoken("It is 72 degrees."));
      await("post-tool speech", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 1);
      transport.push(turnComplete());
      await(
          "post-tool turn complete",
          () ->
              testSubscriber.values().stream().filter(e -> e.turnComplete().orElse(false)).count()
                  == 2);
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      // The reply is measured on the reopened span rather than a synthetic one without latency.
      Map<String, Object> llmResponse = onlyRow(live.rows, "LLM_RESPONSE");
      assertEquals(postToolLlmSpanId, llmResponse.get("span_id"));
      assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
      assertNotNull(llmResponse.get("latency_ms"));
      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    }
  }

  @Test
  public void runLive_delayedFunctionCallPersistence_preservesPostToolLlmRequestSpan()
      throws Exception {
    CompletableFuture<Void> functionCallAppendEntered = new CompletableFuture<>();
    CompletableFuture<Void> releaseFunctionCallAppend = new CompletableFuture<>();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder()
              .name("weather_agent")
              .model(model)
              .executor(Runnable::run)
              .tools(new FixedTool("lookup_weather", ImmutableMap.of("temp_f", 72)))
              .build();
      InMemorySessionService delegate = new InMemorySessionService();
      Runner liveRunner =
          Runner.builder()
              .agent(agent)
              .appName("test_app")
              .sessionService(
                  new DelayedAppendSessionService(
                      delegate,
                      event -> !event.functionCalls().isEmpty(),
                      functionCallAppendEntered,
                      releaseFunctionCallAppend))
              .plugins(live.plugin)
              .build();
      Session session = delegate.createSession("test_app", "user").blockingGet();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("What is the weather?")));
      await(
          "initial typed request",
          () ->
              transport.clientContents.size() == 1
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");
      String initialLlmSpanId = (String) onlyRow(live.rows, "LLM_REQUEST").get("span_id");

      // Hold FunctionCall persistence while the tool completes and post-tool output arrives.
      transport.push(toolCall("fc-weather", "lookup_weather"));
      functionCallAppendEntered.get(5, SECONDS);
      await(
          "forwarded function response",
          () ->
              transport.toolResponses.size() == 1
                  && rowsOfType(live.rows, "TOOL_COMPLETED").size() == 1);

      transport.push(spoken("It is "));
      await("post-tool chunk 1", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 1);
      String postToolLlmSpanId = live.currentRootSpanId(invocationId).orElseThrow();
      assertNotEquals(agentSpanId, postToolLlmSpanId);
      assertNotEquals(initialLlmSpanId, postToolLlmSpanId);

      // Releasing the delayed FunctionCall event must not close the active post-tool span.
      releaseFunctionCallAppend.complete(null);
      await(
          "delayed function call and response persisted",
          () ->
              testSubscriber.values().stream()
                  .anyMatch(event -> !event.functionResponses().isEmpty()));
      assertEquals(postToolLlmSpanId, live.currentRootSpanId(invocationId).orElse(null));

      transport.push(spoken("72 degrees."));
      transport.push(turnComplete());
      await(
          "post-tool chunk 2 and turn complete",
          () ->
              rowsOfType(live.rows, "LLM_RESPONSE").size() == 2
                  && testSubscriber.values().stream()
                      .anyMatch(event -> event.turnComplete().orElse(false)));
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      ImmutableList<Map<String, Object>> llmResponses = rowsOfType(live.rows, "LLM_RESPONSE");
      assertEquals(2, llmResponses.size());
      assertEquals(postToolLlmSpanId, llmResponses.get(0).get("span_id"));
      assertEquals(agentSpanId, llmResponses.get(0).get("parent_span_id"));
      assertEquals(postToolLlmSpanId, llmResponses.get(1).get("span_id"));
      assertEquals(agentSpanId, llmResponses.get(1).get("parent_span_id"));
      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    } finally {
      releaseFunctionCallAppend.complete(null);
      liveRequestQueue.close();
    }
  }

  @Test
  public void runLive_delayedToolCallTurnCompletePersistence_preservesPostToolLlmRequestSpan()
      throws Exception {
    CompletableFuture<Void> turnCompleteAppendEntered = new CompletableFuture<>();
    CompletableFuture<Void> releaseTurnCompleteAppend = new CompletableFuture<>();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder()
              .name("weather_agent")
              .model(model)
              .executor(Runnable::run)
              .tools(new FixedTool("lookup_weather", ImmutableMap.of("temp_f", 72)))
              .build();
      InMemorySessionService delegate = new InMemorySessionService();
      Runner liveRunner =
          Runner.builder()
              .agent(agent)
              .appName("test_app")
              .sessionService(
                  new DelayedAppendSessionService(
                      delegate,
                      event -> event.turnComplete().orElse(false),
                      turnCompleteAppendEntered,
                      releaseTurnCompleteAppend))
              .plugins(live.plugin)
              .build();
      Session session = delegate.createSession("test_app", "user").blockingGet();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("What is the weather?")));
      await(
          "initial typed request",
          () ->
              transport.clientContents.size() == 1
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");

      transport.push(toolCall("fc-weather", "lookup_weather"));
      await(
          "tool execution and forwarded function response",
          () ->
              transport.toolResponses.size() == 1
                  && rowsOfType(live.rows, "TOOL_COMPLETED").size() == 1
                  && testSubscriber.values().stream()
                      .anyMatch(event -> !event.functionResponses().isEmpty()));
      String postToolLlmSpanId = live.currentRootSpanId(invocationId).orElseThrow();
      assertNotEquals(agentSpanId, postToolLlmSpanId);

      // Hold the tool-call turn's turn_complete while the reply's first chunk is screened.
      transport.push(spokenFinished(""));
      transport.push(turnComplete());
      turnCompleteAppendEntered.get(5, SECONDS);
      transport.push(spoken("It is "));
      await("post-tool chunk 1", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 1);

      // A response already logged on the span must not let the stale turn_complete close it.
      releaseTurnCompleteAppend.complete(null);
      await(
          "delayed turn complete and post-tool chunk 1 events",
          () ->
              testSubscriber.values().stream().anyMatch(e -> e.turnComplete().orElse(false))
                  && testSubscriber.values().stream()
                      .anyMatch(e -> hasOutputTranscription(e, "It is ")));
      assertEquals(postToolLlmSpanId, live.currentRootSpanId(invocationId).orElse(null));

      transport.push(spoken("72 degrees."));
      await("post-tool chunk 2", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 2);
      transport.push(turnComplete());
      await(
          "post-tool turn complete",
          () ->
              testSubscriber.values().stream().filter(e -> e.turnComplete().orElse(false)).count()
                  == 2);
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      ImmutableList<Map<String, Object>> llmResponses = rowsOfType(live.rows, "LLM_RESPONSE");
      assertEquals(2, llmResponses.size());
      for (Map<String, Object> llmResponse : llmResponses) {
        assertEquals(postToolLlmSpanId, llmResponse.get("span_id"));
        assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
        assertNotNull(llmResponse.get("latency_ms"));
      }
      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    } finally {
      releaseTurnCompleteAppend.complete(null);
      liveRequestQueue.close();
    }
  }

  @Test
  public void
      runLive_delayedFunctionResponsePersistence_preservesSharedSpanAcrossStaleTurnComplete()
          throws Exception {
    CompletableFuture<Void> functionResponseAppendEntered = new CompletableFuture<>();
    CompletableFuture<Void> releaseFunctionResponseAppend = new CompletableFuture<>();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder()
              .name("weather_agent")
              .model(model)
              .executor(Runnable::run)
              .tools(new FixedTool("lookup_weather", ImmutableMap.of("temp_f", 72)))
              .build();
      InMemorySessionService delegate = new InMemorySessionService();
      Runner liveRunner =
          Runner.builder()
              .agent(agent)
              .appName("test_app")
              .sessionService(
                  new DelayedAppendSessionService(
                      delegate,
                      event -> !event.functionResponses().isEmpty(),
                      functionResponseAppendEntered,
                      releaseFunctionResponseAppend))
              .plugins(live.plugin)
              .build();
      Session session = delegate.createSession("test_app", "user").blockingGet();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("What is the weather?")));
      await(
          "initial typed request",
          () ->
              transport.clientContents.size() == 1
                  && rowsOfType(live.rows, "LLM_REQUEST").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");

      // Hold the tool response's persistence while the tool-call turn ends and the reply starts.
      transport.push(toolCall("fc-weather", "lookup_weather"));
      functionResponseAppendEntered.get(5, SECONDS);
      await(
          "forwarded function response",
          () ->
              transport.toolResponses.size() == 1
                  && rowsOfType(live.rows, "TOOL_COMPLETED").size() == 1);
      transport.push(spokenFinished(""));
      transport.push(turnComplete());
      transport.push(spoken("It is "));
      await("post-tool chunk 1", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 1);
      String postToolLlmSpanId = live.currentRootSpanId(invocationId).orElseThrow();
      assertNotEquals(agentSpanId, postToolLlmSpanId);

      // The tool response finds the reply's span open, so the stale turn_complete keeps it open.
      releaseFunctionResponseAppend.complete(null);
      await(
          "delayed function response, turn complete and post-tool chunk 1 events",
          () ->
              testSubscriber.values().stream().anyMatch(e -> !e.functionResponses().isEmpty())
                  && testSubscriber.values().stream().anyMatch(e -> e.turnComplete().orElse(false))
                  && testSubscriber.values().stream()
                      .anyMatch(e -> hasOutputTranscription(e, "It is ")));
      assertEquals(postToolLlmSpanId, live.currentRootSpanId(invocationId).orElse(null));

      transport.push(spoken("72 degrees."));
      await("post-tool chunk 2", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 2);
      transport.push(turnComplete());
      await(
          "post-tool turn complete",
          () ->
              testSubscriber.values().stream().filter(e -> e.turnComplete().orElse(false)).count()
                  == 2);
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      // First output opened the shared span, so it has no request start to measure from.
      ImmutableList<Map<String, Object>> llmResponses = rowsOfType(live.rows, "LLM_RESPONSE");
      assertEquals(2, llmResponses.size());
      for (Map<String, Object> llmResponse : llmResponses) {
        assertEquals(postToolLlmSpanId, llmResponse.get("span_id"));
        assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
        assertNull(llmResponse.get("latency_ms"));
      }
      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    } finally {
      releaseFunctionResponseAppend.complete(null);
      liveRequestQueue.close();
    }
  }

  @Test
  public void runLive_goAwayMidTurn_keepsLlmRequestSpanOpen() throws Exception {
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder().name("agent").model(model).executor(Runnable::run).build();
      Runner liveRunner =
          Runner.builder().agent(agent).appName("test_app").plugins(live.plugin).build();
      Session session = liveRunner.sessionService().createSession("test_app", "user").blockingGet();
      LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("Hello")));
      await("initial request", () -> rowsOfType(live.rows, "LLM_REQUEST").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");
      String llmSpanId = (String) onlyRow(live.rows, "LLM_REQUEST").get("span_id");

      // Unhandled server messages like goAway emit a synthetic error that must not pop the span.
      transport.push(goAway());
      await(
          "goAway synthetic error event",
          () -> testSubscriber.values().stream().anyMatch(e -> e.errorCode().isPresent()));
      assertEquals(llmSpanId, live.currentRootSpanId(invocationId).orElse(null));

      transport.push(spoken("Still responding"));
      await("post-goAway speech", () -> rowsOfType(live.rows, "LLM_RESPONSE").size() == 1);
      transport.push(turnComplete());
      await(
          "turn_complete",
          () -> testSubscriber.values().stream().anyMatch(e -> e.turnComplete().orElse(false)));
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      Map<String, Object> llmResponse = onlyRow(live.rows, "LLM_RESPONSE");
      assertEquals(llmSpanId, llmResponse.get("span_id"));
      assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    }
  }

  @Test
  public void runLive_interruptedWithContentOnFirstChunk_closesLlmRequestBeforeAgentResponse()
      throws Exception {
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder().name("agent").model(model).executor(Runnable::run).build();
      Runner liveRunner =
          Runner.builder().agent(agent).appName("test_app").plugins(live.plugin).build();
      Session session = liveRunner.sessionService().createSession("test_app", "user").blockingGet();
      LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("Tell a story")));
      await("initial request", () -> rowsOfType(live.rows, "LLM_REQUEST").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");

      // Model text and interrupted=true arrive together on the first chunk with no prior partial.
      transport.push(
          LiveServerMessage.builder()
              .serverContent(
                  LiveServerContent.builder()
                      .modelTurn(
                          Content.builder()
                              .role("model")
                              .parts(Part.fromText("Once upon a"))
                              .build())
                      .interrupted(true)
                      .build())
              .build());
      await("interrupted content event", () -> rowsOfType(live.rows, "AGENT_RESPONSE").size() == 1);
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      Map<String, Object> agentResponse = onlyRow(live.rows, "AGENT_RESPONSE");
      assertEquals(agentSpanId, agentResponse.get("span_id"));
      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    }
  }

  @Test
  public void runLive_shortCircuitedBeforeModel_closesReplacementSpanAndUnwindsCleanly()
      throws Exception {
    try (LiveTestHarness live = newLiveTestHarness()) {
      FakeLiveModel model = new FakeLiveModel();
      LlmAgent agent =
          LlmAgent.builder()
              .name("agent")
              .model(model)
              .executor(Runnable::run)
              .beforeModelCallback(blockInputContaining("secret"))
              .build();
      Runner liveRunner =
          Runner.builder().agent(agent).appName("test_app").plugins(live.plugin).build();
      Session session = liveRunner.sessionService().createSession("test_app", "user").blockingGet();
      LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

      TestSubscriber<Event> testSubscriber =
          liveRunner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
      FakeLiveTransport transport = model.awaitConnection(0);

      liveRequestQueue.content(Content.fromParts(Part.fromText("secret")));
      await(
          "blocked live input replacement",
          () ->
              rowsOfType(live.rows, "LLM_REQUEST").size() == 1
                  && rowsOfType(live.rows, "AGENT_RESPONSE").size() == 1);
      String invocationId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("invocation_id");
      String invocationSpanId = (String) onlyRow(live.rows, "INVOCATION_STARTING").get("span_id");
      String agentSpanId = (String) onlyRow(live.rows, "AGENT_STARTING").get("span_id");
      assertTrue(transport.clientContents.isEmpty());
      assertEquals(agentSpanId, onlyRow(live.rows, "AGENT_RESPONSE").get("span_id"));
      assertEquals(agentSpanId, live.currentRootSpanId(invocationId).orElse(null));

      liveRequestQueue.close();
      assertTrue(testSubscriber.await(5, SECONDS));
      testSubscriber.assertComplete();

      live.assertCleanFinalization(invocationSpanId, agentSpanId);
    }
  }

  /** Returns a before-model callback that blocks any input whose text contains {@code marker}. */
  private static BeforeModelCallback blockInputContaining(String marker) {
    return (callbackContext, llmRequest) ->
        hasTextContaining(llmRequest, marker)
            ? Maybe.just(
                LlmResponse.builder()
                    .content(Content.fromParts(Part.fromText("Blocked input.")))
                    .build())
            : Maybe.empty();
  }

  private static boolean hasTextContaining(LlmRequest.Builder llmRequest, String marker) {
    return llmRequest.build().contents().stream()
        .flatMap(content -> content.parts().stream().flatMap(List::stream))
        .anyMatch(part -> part.text().map(text -> text.contains(marker)).orElse(false));
  }

  private LiveTestHarness newLiveTestHarness() throws Exception {
    InvocationContext rootBranchProbe = mock(InvocationContext.class);
    when(rootBranchProbe.branch()).thenReturn(Optional.empty());
    StreamWriter liveWriter = mock(StreamWriter.class);
    List<Map<String, Object>> liveRows = new CopyOnWriteArrayList<>();
    List<Map<String, Object>> arrowDecodedRows = new CopyOnWriteArrayList<>();
    AtomicReference<BatchProcessor> liveProcessor = new AtomicReference<>();
    AtomicReference<Optional<String>> remainingSpanBeforeClear =
        new AtomicReference<>(Optional.of("unobserved"));
    PluginState liveState =
        new PluginState(config) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig cfg) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return liveWriter;
          }

          @Override
          void appendRow(
              InvocationLifecycle lifecycle, String invocationId, Map<String, Object> row) {
            liveRows.add(row);
            super.appendRow(lifecycle, invocationId, row);
          }

          @Override
          protected BatchProcessor removeProcessor(String invocationId) {
            BatchProcessor removed = super.removeProcessor(invocationId);
            if (removed != null) {
              liveProcessor.set(removed);
            }
            return removed;
          }

          @Override
          TraceManager removeTraceManager(String invocationId) {
            TraceManager removed = super.removeTraceManager(invocationId);
            if (removed != null) {
              remainingSpanBeforeClear.set(removed.getCurrentSpanId(rootBranchProbe));
            }
            return removed;
          }
        };
    stubArrowDecodingWriter(
        liveWriter,
        () -> liveState.getBatchProcessors().stream().findFirst().orElseGet(liveProcessor::get),
        arrowDecodedRows);
    BigQueryAgentAnalyticsPlugin livePlugin =
        new BigQueryAgentAnalyticsPlugin(config, mockBigQuery, liveState);
    return new LiveTestHarness(
        livePlugin,
        liveState,
        liveRows,
        arrowDecodedRows,
        remainingSpanBeforeClear,
        rootBranchProbe);
  }

  private static boolean hasAudioInlineData(Event event) {
    return event.content().flatMap(Content::parts).stream()
        .flatMap(List::stream)
        .anyMatch(part ->
            part.inlineData().flatMap(Blob::mimeType).map("audio/pcm"::equals).orElse(false));
  }

  private static boolean hasOutputTranscription(Event event, String text) {
    return event.outputTranscription().flatMap(Transcription::text).map(text::equals).orElse(false);
  }

  private static LiveServerMessage audioChunk(byte[] pcmBytes) {
    return LiveServerMessage.builder()
        .serverContent(
            LiveServerContent.builder()
                .modelTurn(
                    Content.builder()
                        .role("model")
                        .parts(Part.fromBytes(pcmBytes, "audio/pcm"))
                        .build())
                .turnComplete(false)
                .build())
        .build();
  }

  private static LiveServerMessage heardFinished(String text) {
    return LiveServerMessage.builder()
        .serverContent(
            LiveServerContent.builder()
                .inputTranscription(Transcription.builder().text(text).finished(true).build())
                .build())
        .build();
  }

  private static LiveServerMessage spoken(String text) {
    return LiveServerMessage.builder()
        .serverContent(
            LiveServerContent.builder()
                .outputTranscription(Transcription.builder().text(text).finished(false).build())
                .build())
        .build();
  }

  private static LiveServerMessage spokenFinished(String text) {
    return LiveServerMessage.builder()
        .serverContent(
            LiveServerContent.builder()
                .outputTranscription(Transcription.builder().text(text).finished(true).build())
                .build())
        .build();
  }

  private static LiveServerMessage turnComplete() {
    return LiveServerMessage.builder()
        .serverContent(LiveServerContent.builder().turnComplete(true).build())
        .build();
  }

  private static LiveServerMessage goAway() {
    return LiveServerMessage.builder().goAway(LiveServerGoAway.builder().build()).build();
  }

  private static LiveServerMessage toolCall(String id, String name) {
    return LiveServerMessage.builder()
        .toolCall(
            LiveServerToolCall.builder()
                .functionCalls(ImmutableList.of(FunctionCall.builder().id(id).name(name).build()))
                .build())
        .build();
  }

  private static void await(String description, BooleanSupplier condition)
      throws InterruptedException {
    for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) {
      Thread.sleep(50);
    }
    assertTrue("Timed out waiting for " + description, condition.getAsBoolean());
  }

  private static void stubArrowDecodingWriter(
      StreamWriter writer,
      Supplier<BatchProcessor> processorSupplier,
      List<Map<String, Object>> sink) {
    when(writer.append(any(ArrowRecordBatch.class)))
        .thenAnswer(invocation -> {
          ArrowRecordBatch recordedBatch = invocation.getArgument(0);
          BatchProcessor batchProcessor = processorSupplier.get();
          try (VectorSchemaRoot root =
              VectorSchemaRoot.create(BigQuerySchema.getArrowSchema(), batchProcessor.allocator)) {
            VectorLoader loader = new VectorLoader(root);
            loader.load(recordedBatch);
            for (int i = 0; i < root.getRowCount(); i++) {
              Map<String, Object> row = new HashMap<>();
              row.put("event_type", String.valueOf(root.getVector("event_type").getObject(i)));
              row.put("agent", String.valueOf(root.getVector("agent").getObject(i)));
              row.put("session_id", String.valueOf(root.getVector("session_id").getObject(i)));
              row.put(
                  "invocation_id", String.valueOf(root.getVector("invocation_id").getObject(i)));
              row.put("user_id", String.valueOf(root.getVector("user_id").getObject(i)));
              row.put("timestamp", ((TimeStampMicroTZVector) root.getVector("timestamp")).get(i));
              row.put("is_truncated", root.getVector("is_truncated").getObject(i));
              row.put("content", String.valueOf(root.getVector("content").getObject(i)));
              row.put("span_id", Objects.toString(root.getVector("span_id").getObject(i), null));
              row.put(
                  "parent_span_id",
                  Objects.toString(root.getVector("parent_span_id").getObject(i), null));
              row.put(
                  "latency_ms", Objects.toString(root.getVector("latency_ms").getObject(i), null));
              sink.add(row);
            }
          } catch (RuntimeException e) {
            throw new RuntimeException("Error in thenAnswer", e);
          }
          return ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance());
        });
  }

  /** Flushes until at least {@code count} rows reach the writer, for up to about two seconds. */
  private void awaitCapturedRows(int count) throws InterruptedException {
    awaitFlushed(count + " captured rows", () -> capturedRows.size() >= count);
  }

  private void awaitInvocationCompleted() throws InterruptedException {
    awaitFlushed(
        "INVOCATION_COMPLETED row",
        () ->
            capturedRows.stream()
                .anyMatch(row -> Objects.equals(row.get("event_type"), "INVOCATION_COMPLETED")));
  }

  private void awaitFlushed(String description, BooleanSupplier condition)
      throws InterruptedException {
    BatchProcessor batchProcessor = state.getBatchProcessors().iterator().next();
    for (int i = 0; i < 20 && !condition.getAsBoolean(); i++) {
      batchProcessor.flush();
      if (!condition.getAsBoolean()) {
        Thread.sleep(100);
      }
    }
    assertTrue("Timed out waiting for " + description, condition.getAsBoolean());
  }

  private ImmutableList<Map<String, Object>> rowsOfType(String eventType) {
    return rowsOfType(capturedRows, eventType);
  }

  private static ImmutableList<Map<String, Object>> rowsOfType(
      List<Map<String, Object>> rows, String eventType) {
    return rows.stream()
        .filter(row -> eventType.equals(row.get("event_type")))
        .collect(toImmutableList());
  }

  private Map<String, Object> onlyRow(String eventType) {
    return onlyRow(capturedRows, eventType);
  }

  private static Map<String, Object> onlyRow(List<Map<String, Object>> rows, String eventType) {
    ImmutableList<Map<String, Object>> matching = rowsOfType(rows, eventType);
    assertEquals("Number of " + eventType + " rows", 1, matching.size());
    return matching.get(0);
  }

  /** A {@link Gemini} whose live connections run over in-process transports. */
  private static final class FakeLiveModel extends Gemini {
    final List<FakeLiveTransport> transports = new CopyOnWriteArrayList<>();

    FakeLiveModel() {
      super("gemini-live-test", "test-api-key");
    }

    @Override
    protected CompletableFuture<GeminiLiveTransport> connectLiveTransport(
        String modelName, LiveConnectConfig config) {
      FakeLiveTransport transport = new FakeLiveTransport();
      transports.add(transport);
      return CompletableFuture.completedFuture(transport);
    }

    FakeLiveTransport awaitConnection(int index) throws InterruptedException {
      await(
          "live transport connection",
          () -> transports.size() > index && transports.get(index).receiver.isDone());
      return transports.get(index);
    }
  }

  /** Captures rows, Arrow decoding, and final trace-stack state for a live E2E test. */
  private static final class LiveTestHarness implements AutoCloseable {
    final BigQueryAgentAnalyticsPlugin plugin;
    final PluginState state;
    final List<Map<String, Object>> rows;
    final List<Map<String, Object>> arrowDecodedRows;
    final AtomicReference<Optional<String>> remainingSpanBeforeClear;
    final InvocationContext rootBranchProbe;

    LiveTestHarness(
        BigQueryAgentAnalyticsPlugin plugin,
        PluginState state,
        List<Map<String, Object>> rows,
        List<Map<String, Object>> arrowDecodedRows,
        AtomicReference<Optional<String>> remainingSpanBeforeClear,
        InvocationContext rootBranchProbe) {
      this.plugin = plugin;
      this.state = state;
      this.rows = rows;
      this.arrowDecodedRows = arrowDecodedRows;
      this.remainingSpanBeforeClear = remainingSpanBeforeClear;
      this.rootBranchProbe = rootBranchProbe;
    }

    Optional<String> currentRootSpanId(String invocationId) {
      return state.getTraceManager(invocationId).getCurrentSpanId(rootBranchProbe);
    }

    void assertCleanFinalization(String invocationSpanId, String agentSpanId) {
      Map<String, Object> agentCompleted = onlyRow(rows, "AGENT_COMPLETED");
      assertEquals(agentSpanId, agentCompleted.get("span_id"));
      assertEquals(invocationSpanId, agentCompleted.get("parent_span_id"));
      assertNotNull(agentCompleted.get("latency_ms"));

      Map<String, Object> invocationCompleted = onlyRow(rows, "INVOCATION_COMPLETED");
      assertEquals(invocationSpanId, invocationCompleted.get("span_id"));
      assertNull(invocationCompleted.get("parent_span_id"));
      assertNotNull(invocationCompleted.get("latency_ms"));
      assertEquals(Optional.empty(), remainingSpanBeforeClear.get());

      assertEquals(0L, (long) plugin.getDropStats().getOrDefault("append_error", 0L));
      assertEquals(0L, (long) plugin.getDropStats().getOrDefault("serialization_error", 0L));
      assertEquals(0L, (long) plugin.getDropStats().getOrDefault("late_after_finalize", 0L));
      assertEquals(rows.size(), arrowDecodedRows.size());
    }

    @Override
    public void close() {
      plugin.close().blockingAwait();
    }
  }

  /** A tool returning a fixed map result immediately. */
  private static final class FixedTool extends BaseTool {
    private final ImmutableMap<String, Object> result;

    FixedTool(String name, ImmutableMap<String, Object> result) {
      super(name, "Returns a fixed result.");
      this.result = result;
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
      return Optional.of(FunctionDeclaration.builder().name(name()).build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      return Single.just(result);
    }
  }

  /** Records what the connection sends and lets the test push server messages. */
  private static final class FakeLiveTransport implements GeminiLiveTransport {
    final List<LiveSendClientContentParameters> clientContents = new CopyOnWriteArrayList<>();
    final List<LiveSendToolResponseParameters> toolResponses = new CopyOnWriteArrayList<>();
    final AtomicInteger closeCount = new AtomicInteger();
    final CompletableFuture<Consumer<LiveServerMessage>> receiver = new CompletableFuture<>();

    void push(LiveServerMessage message) {
      receiver.join().accept(message);
    }

    @Override
    public CompletableFuture<Void> sendClientContent(LiveSendClientContentParameters params) {
      clientContents.add(params);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> sendRealtimeInput(LiveSendRealtimeInputParameters params) {
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> sendToolResponse(LiveSendToolResponseParameters params) {
      toolResponses.add(params);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> receive(
        Consumer<LiveServerMessage> onMessage, Runnable onStreamEnd) {
      receiver.complete(onMessage);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> close() {
      closeCount.incrementAndGet();
      return CompletableFuture.completedFuture(null);
    }
  }

  /** A model returning a fixed single-turn reply, optionally gated on a future. */
  private static final class FixedReplyLlm extends BaseLlm {
    private final String reply;
    private final @Nullable CompletableFuture<Void> entered;
    private final @Nullable CompletableFuture<Void> release;

    FixedReplyLlm(String reply) {
      this(reply, null, null);
    }

    FixedReplyLlm(
        String reply,
        @Nullable CompletableFuture<Void> entered,
        @Nullable CompletableFuture<Void> release) {
      super("fixed-reply-model");
      this.reply = reply;
      this.entered = entered;
      this.release = release;
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
      Flowable<LlmResponse> response =
          Flowable.just(
              LlmResponse.builder().content(Content.fromParts(Part.fromText(reply))).build());
      if (entered != null && release != null) {
        entered.complete(null);
        return Completable.fromFuture(release).subscribeOn(Schedulers.io()).andThen(response);
      }
      return response;
    }

    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
      throw new UnsupportedOperationException();
    }
  }

  /** A model that fails the run if the flow ever calls it. */
  private static final class UnreachableLlm extends BaseLlm {
    UnreachableLlm() {
      super("unreachable-model");
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
      return Flowable.error(new AssertionError("The before-model callback should answer instead"));
    }

    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
      throw new UnsupportedOperationException();
    }
  }

  private static class FakeAgent extends BaseAgent {
    FakeAgent(String name) {
      super(name, "description", null, null, null);
    }

    @Override
    protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
      return Flowable.empty();
    }

    @Override
    protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
      return Flowable.empty();
    }
  }

  /** {@link BaseSessionService} that gates matching {@link #appendEvent} calls on a future. */
  private static final class DelayedAppendSessionService implements BaseSessionService {
    private final BaseSessionService delegate;
    private final Predicate<Event> gatePredicate;
    private final CompletableFuture<Void> gateEntered;
    private final CompletableFuture<Void> gateRelease;

    DelayedAppendSessionService(
        BaseSessionService delegate,
        Predicate<Event> gatePredicate,
        CompletableFuture<Void> gateEntered,
        CompletableFuture<Void> gateRelease) {
      this.delegate = delegate;
      this.gatePredicate = gatePredicate;
      this.gateEntered = gateEntered;
      this.gateRelease = gateRelease;
    }

    // Required abstract method on BaseSessionService.
    @SuppressWarnings("deprecation")
    @Override
    public Single<Session> createSession(
        String appName,
        String userId,
        @Nullable ConcurrentMap<String, Object> state,
        @Nullable String sessionId) {
      return delegate.createSession(appName, userId, state, sessionId);
    }

    @Override
    public Maybe<Session> getSession(
        String appName, String userId, String sessionId, Optional<GetSessionConfig> config) {
      return delegate.getSession(appName, userId, sessionId, config);
    }

    @Override
    public Single<ListSessionsResponse> listSessions(String appName, String userId) {
      return delegate.listSessions(appName, userId);
    }

    @Override
    public Completable deleteSession(String appName, String userId, String sessionId) {
      return delegate.deleteSession(appName, userId, sessionId);
    }

    @Override
    public Single<ListEventsResponse> listEvents(String appName, String userId, String sessionId) {
      return delegate.listEvents(appName, userId, sessionId);
    }

    @Override
    public Single<Event> appendEvent(Session session, Event event) {
      if (gatePredicate.test(event)) {
        gateEntered.complete(null);
        return Completable.fromFuture(gateRelease)
            .subscribeOn(Schedulers.io())
            .andThen(Single.defer(() -> delegate.appendEvent(session, event)));
      }
      return delegate.appendEvent(session, event);
    }
  }
}
