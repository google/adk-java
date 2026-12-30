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
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.CallbackContext;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.sessions.Session;
import com.google.adk.tools.AgentTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.utils.AgentEnums.AgentOrigin;
import com.google.api.core.ApiFutures;
import com.google.auth.Credentials;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryException;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.bigquery.Field.Mode;
import com.google.cloud.bigquery.FieldList;
import com.google.cloud.bigquery.QueryJobConfiguration;
import com.google.cloud.bigquery.StandardSQLTypeName;
import com.google.cloud.bigquery.StandardTableDefinition;
import com.google.cloud.bigquery.Table;
import com.google.cloud.bigquery.TableDefinition;
import com.google.cloud.bigquery.TableId;
import com.google.cloud.bigquery.storage.v1.AppendRowsResponse;
import com.google.cloud.bigquery.storage.v1.BigQueryWriteClient;
import com.google.cloud.bigquery.storage.v1.StreamWriter;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobTargetOption;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Candidate;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Transcription;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.VectorLoader;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.ipc.message.ArrowRecordBatch;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

@RunWith(JUnit4.class)
public class BigQueryAgentAnalyticsPluginTest {
  @Rule public MockitoRule mockitoRule = MockitoJUnit.rule();
  @Rule public final OpenTelemetryRule openTelemetryRule = OpenTelemetryRule.create();

  @Mock private BigQuery mockBigQuery;
  @Mock private StreamWriter mockWriter;
  @Mock private BigQueryWriteClient mockWriteClient;
  @Mock private InvocationContext mockInvocationContext;
  @Captor private ArgumentCaptor<Map<String, String>> labelsCaptor;
  private BaseAgent fakeAgent;

  private BigQueryLoggerConfig config;
  private PluginState state;
  private BigQueryAgentAnalyticsPlugin plugin;
  private Session defaultSession;
  private final List<BigQueryAgentAnalyticsPlugin> pluginsToClose = new ArrayList<>();
  private Handler mockHandler;
  private Tracer tracer;

  @Before
  public void setUp() throws Exception {
    tracer = openTelemetryRule.getOpenTelemetry().getTracer("test-plugin");
    fakeAgent = new FakeAgent("agent_name");
    config =
        BigQueryLoggerConfig.builder()
            .enabled(true)
            .projectId("project")
            .datasetId("dataset")
            .tableName("table")
            .batchSize(10)
            .batchFlushInterval(Duration.ofSeconds(10))
            .autoSchemaUpgrade(false)
            .credentials(mock(Credentials.class))
            .customTags(ImmutableMap.of("global_tag", "global_value"))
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
        };

    plugin = new BigQueryAgentAnalyticsPlugin(config, mockBigQuery, state);

    defaultSession = Session.builder("session_id").appName("test_app").userId("test_user").build();
    when(mockInvocationContext.session()).thenReturn(defaultSession);
    when(mockInvocationContext.invocationId()).thenReturn("invocation_id");
    when(mockInvocationContext.agent()).thenReturn(fakeAgent);
    when(mockInvocationContext.callbackContextData()).thenReturn(new ConcurrentHashMap<>());
    when(mockInvocationContext.userId()).thenReturn("user_id");

    Logger logger = Logger.getLogger(BatchProcessor.class.getName());
    mockHandler = mock(Handler.class);
    logger.addHandler(mockHandler);
  }

  @After
  public void tearDown() {
    for (BigQueryAgentAnalyticsPlugin recordingPlugin : pluginsToClose) {
      recordingPlugin.close().blockingAwait();
    }
    pluginsToClose.clear();
    Logger logger = Logger.getLogger(BatchProcessor.class.getName());
    if (mockHandler != null) {
      logger.removeHandler(mockHandler);
    }
  }

  @Test
  public void onUserMessageCallback_appendsToWriter() throws Exception {
    Content content = Content.builder().build();

    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();
    state.getBatchProcessor("invocation_id").flush();

    verify(mockWriter, atLeastOnce()).append(any(ArrowRecordBatch.class));
  }

  @Test
  public void onUserMessageCallback_ensuresInvocationSpan() throws Exception {
    Content content = Content.builder().build();

    // Verify initial state
    assertTrue(
        state.getTraceManager("invocation_id").getCurrentSpanId(mockInvocationContext).isEmpty());

    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    // Verify that ensureInvocationSpan was called and created a span
    assertTrue(
        state.getTraceManager("invocation_id").getCurrentSpanId(mockInvocationContext).isPresent());
  }

  @Test
  public void beforeRunCallback_appendsToWriter() throws Exception {
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    state.getBatchProcessor("invocation_id").flush();

    verify(mockWriter, atLeastOnce()).append(any(ArrowRecordBatch.class));
  }

  @Test
  public void beforeRunCallback_ensuresInvocationSpan() throws Exception {
    // Verify initial state
    assertTrue(
        state.getTraceManager("invocation_id").getCurrentSpanId(mockInvocationContext).isEmpty());

    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();

    // Verify that ensureInvocationSpan was called and created a span
    assertTrue(
        state.getTraceManager("invocation_id").getCurrentSpanId(mockInvocationContext).isPresent());
  }

  @Test
  public void beforeRunCallback_addPendingTask() throws Exception {
    final boolean[] addPendingTaskCalled = {false};
    PluginState customState =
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
          void addPendingTask(
              PluginState.InvocationLifecycle lifecycle, CompletableFuture<Void> task) {
            super.addPendingTask(lifecycle, task);
            addPendingTaskCalled[0] = true;
          }
        };
    BigQueryAgentAnalyticsPlugin customPlugin =
        new BigQueryAgentAnalyticsPlugin(config, mockBigQuery, customState);

    customPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();

    assertTrue("addPendingTask should have been called", addPendingTaskCalled[0]);
  }

  @Test
  public void afterRunCallback_waitsForPendingTasks() throws Exception {
    CompletableFuture<Void> pendingTask = new CompletableFuture<>();
    String invocationId = "invocation_id";

    // Manually add a pending task to the state
    state.addPendingTask(invocationId, pendingTask);

    // Complete the task after a short delay
    var unused =
        Executors.newSingleThreadScheduledExecutor()
            .schedule(() -> pendingTask.complete(null), 100, MILLISECONDS);

    // afterRunCallback should wait for the pending task
    plugin.afterRunCallback(mockInvocationContext).blockingSubscribe();

    assertTrue("Pending task should be completed after afterRunCallback", pendingTask.isDone());
  }

  @Test
  public void afterRunCallback_flushesAndAppends() throws Exception {
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    plugin.afterRunCallback(mockInvocationContext).blockingSubscribe();

    verify(mockWriter, atLeastOnce()).append(any(ArrowRecordBatch.class));
  }

  @Test
  public void getStreamName_returnsCorrectFormat() {
    BigQueryLoggerConfig config =
        BigQueryLoggerConfig.builder()
            .projectId("test-project")
            .datasetId("test-dataset")
            .tableName("test-table")
            .build();

    String streamName = state.getStreamName(config);

    assertEquals(
        "projects/test-project/datasets/test-dataset/tables/test-table/streams/_default",
        streamName);
  }

  @Test
  public void formatContentParts_populatesCorrectFields() {
    Content content = Content.fromParts(Part.fromText("hello"));
    ArrayNode nodes = state.getParser().formatContentParts(Optional.of(content));

    assertEquals(1, nodes.size());
    ObjectNode node = (ObjectNode) nodes.get(0);
    assertEquals(0, node.get("part_index").asInt());
    assertEquals("INLINE", node.get("storage_mode").asText());
    assertEquals("hello", node.get("text").asText());
    assertEquals("text/plain", node.get("mime_type").asText());
  }

  @Test
  public void arrowSchema_hasJsonMetadata() {
    Schema schema = BigQuerySchema.getArrowSchema();
    Field contentField = schema.findField("content");
    assertNotNull(contentField);
    assertEquals("google:sqlType:json", contentField.getMetadata().get("ARROW:extension:name"));
  }

  @Test
  public void onUserMessageCallback_handlesTableCreationFailure() throws Exception {
    Logger logger = Logger.getLogger(BigQueryAgentAnalyticsPlugin.class.getName());
    Handler mockHandler = mock(Handler.class);
    logger.addHandler(mockHandler);
    try {
      when(mockBigQuery.getTable(any(TableId.class)))
          .thenThrow(new RuntimeException("Table check failed"));
      Content content = Content.builder().build();

      // Should not throw exception
      plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

      state.getBatchProcessor("invocation_id").flush();

      ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
      verify(mockHandler, atLeastOnce()).publish(captor.capture());
      boolean found =
          captor.getAllValues().stream()
              .anyMatch(
                  record ->
                      record
                              .getMessage()
                              .contains("Failed to check or create/upgrade BigQuery table")
                          && Objects.equals(record.getLevel(), Level.WARNING));
      assertTrue("Should have logged table creation failure warning", found);
    } finally {
      logger.removeHandler(mockHandler);
    }
  }

  @Test
  public void onUserMessageCallback_handlesAppendFailure() throws Exception {
    when(mockWriter.append(any(ArrowRecordBatch.class)))
        .thenReturn(ApiFutures.immediateFailedFuture(new RuntimeException("Append failed")));
    Content content = Content.builder().build();

    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    // Flush should handle the failed future from writer.append()
    state.getBatchProcessor("invocation_id").flush();

    verify(mockWriter, atLeastOnce()).append(any(ArrowRecordBatch.class));
    ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
    verify(mockHandler, atLeastOnce()).publish(captor.capture());
    assertTrue(captor.getValue().getMessage().contains("Failed to write batch to BigQuery"));
    assertEquals(Level.SEVERE, captor.getValue().getLevel());
  }

  @Test
  public void ensureTableExists_calledOnlyOnce() throws Exception {
    Content content = Content.builder().build();

    // Multiple calls to logEvent via different callbacks
    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    plugin.afterRunCallback(mockInvocationContext).blockingSubscribe();

    // Verify getting table was only done once. Using fully qualified name to avoid ambiguity.
    verify(mockBigQuery).getTable(any(TableId.class));
  }

  @Test
  public void ensureTableExists_retriesAfterFailure() throws Exception {
    when(mockBigQuery.getTable(any(TableId.class)))
        .thenThrow(new RuntimeException("Table check failed"));
    Content content = Content.builder().build();

    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();
    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    // A failed bootstrap must leave the table un-ensured so it is retried on the next event, rather
    // than being masked as ready. With retry, getTable is invoked once per event.
    verify(mockBigQuery, times(2)).getTable(any(TableId.class));
  }

  @Test
  public void afterAgentCallback_stampsInternalExecutionTreeSpanIds() throws Exception {
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);

    // Establish the invocation-level span, then push a child agent span.
    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .blockingSubscribe();
    plugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();

    TraceManager.SpanIds current =
        state.getTraceManager("invocation_id").getCurrentSpanAndParent(mockInvocationContext);
    String agentSpanId = current.spanId().orElseThrow();
    String invocationSpanId = current.parentSpanId().orElseThrow();

    // Completing the agent pops the agent span and must stamp the row from the internal execution
    // tree: span_id = the popped agent span, parent_span_id = the enclosing invocation span.
    plugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();

    Map<String, Object> completedRow = null;
    Map<String, Object> row;
    while ((row = state.getBatchProcessor("invocation_id").queue.poll()) != null) {
      if (Objects.equals(row.get("event_type"), "AGENT_COMPLETED")) {
        completedRow = row;
      }
    }
    assertNotNull("AGENT_COMPLETED row not found", completedRow);
    assertEquals(agentSpanId, completedRow.get("span_id"));
    assertEquals(invocationSpanId, completedRow.get("parent_span_id"));
  }

  @Test
  public void arrowSchema_handlesNestedFields() {
    Schema schema = BigQuerySchema.getArrowSchema();
    Field contentPartsField = schema.findField("content_parts");
    assertNotNull(contentPartsField);
    // Repeated struct becomes a List of Structs
    assertTrue(contentPartsField.getType() instanceof ArrowType.List);

    Field element = contentPartsField.getChildren().get(0);
    assertEquals("element", element.getName());

    // Check object_ref which is a nested STRUCT
    Field objectRef =
        element.getChildren().stream()
            .filter(f -> f.getName().equals("object_ref"))
            .findFirst()
            .orElse(null);
    assertNotNull(objectRef);
    assertTrue(objectRef.getType() instanceof ArrowType.Struct);
    assertFalse(objectRef.getChildren().isEmpty());
  }

  @Test
  public void arrowSchema_handlesFieldNullability() {
    Schema schema = BigQuerySchema.getArrowSchema();

    // timestamp is REQUIRED in BigQuerySchema.getEventsSchema()
    Field timestampField = schema.findField("timestamp");
    assertNotNull(timestampField);
    assertFalse(timestampField.isNullable());

    // event_id is NULLABLE in BigQuerySchema.getEventsSchema()
    Field eventIdField = schema.findField("event_id");
    assertNotNull(eventIdField);
    assertTrue(eventIdField.isNullable());

    // event_type is NULLABLE in BigQuerySchema.getEventsSchema()
    Field eventTypeField = schema.findField("event_type");
    assertNotNull(eventTypeField);
    assertTrue(eventTypeField.isNullable());
  }

  @Test
  public void logEvent_populatesCommonFields() throws Exception {
    final boolean[] checksPassed = {false};
    final String[] failureMessage = {null};

    when(mockWriter.append(any(ArrowRecordBatch.class)))
        .thenAnswer(
            invocation -> {
              ArrowRecordBatch recordedBatch = invocation.getArgument(0);
              Schema schema = BigQuerySchema.getArrowSchema();
              try (VectorSchemaRoot root =
                  VectorSchemaRoot.create(
                      schema, state.getBatchProcessor("invocation_id").allocator)) {
                VectorLoader loader = new VectorLoader(root);
                loader.load(recordedBatch);

                if (root.getRowCount() != 1) {
                  failureMessage[0] = "Expected 1 row, got " + root.getRowCount();
                } else if (!Objects.equals(
                    root.getVector("event_type").getObject(0).toString(),
                    "USER_MESSAGE_RECEIVED")) {
                  failureMessage[0] =
                      "Wrong event_type: " + root.getVector("event_type").getObject(0);
                } else if (!root.getVector("event_id")
                    .getObject(0)
                    .toString()
                    .matches("^[0-9a-f]{32}$")) {
                  failureMessage[0] = "Wrong event_id: " + root.getVector("event_id").getObject(0);
                } else if (!root.getVector("agent").getObject(0).toString().equals("agent_name")) {
                  failureMessage[0] = "Wrong agent: " + root.getVector("agent").getObject(0);
                } else if (!root.getVector("session_id")
                    .getObject(0)
                    .toString()
                    .equals("session_id")) {
                  failureMessage[0] =
                      "Wrong session_id: " + root.getVector("session_id").getObject(0);
                } else if (!root.getVector("invocation_id")
                    .getObject(0)
                    .toString()
                    .equals("invocation_id")) {
                  failureMessage[0] =
                      "Wrong invocation_id: " + root.getVector("invocation_id").getObject(0);
                } else if (!root.getVector("user_id").getObject(0).toString().equals("user_id")) {
                  failureMessage[0] = "Wrong user_id: " + root.getVector("user_id").getObject(0);
                } else if (((TimeStampMicroTZVector) root.getVector("timestamp")).get(0) <= 0) {
                  failureMessage[0] = "Timestamp not populated";
                } else if (!Objects.equals(root.getVector("is_truncated").getObject(0), false)) {
                  failureMessage[0] =
                      "Wrong is_truncated: " + root.getVector("is_truncated").getObject(0);
                } else {
                  // Check content and content_parts
                  String contentJson = root.getVector("content").getObject(0).toString();
                  if (!contentJson.contains("test message")) {
                    failureMessage[0] = "Wrong content: " + contentJson;
                  } else {
                    ListVector contentPartsVector = (ListVector) root.getVector("content_parts");
                    if (((List<?>) contentPartsVector.getObject(0)).isEmpty()) {
                      failureMessage[0] = "content_parts is empty";
                    } else {
                      // Check attributes
                      String attributesJson = root.getVector("attributes").getObject(0).toString();
                      if (!attributesJson.contains("global_tag")
                          || !attributesJson.contains("global_value")) {
                        failureMessage[0] = "Wrong attributes: " + attributesJson;
                      } else {
                        checksPassed[0] = true;
                      }
                    }
                  }
                }
              } catch (RuntimeException e) {
                failureMessage[0] = "Exception during inspection: " + e.getMessage();
              }
              return ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance());
            });

    Content content = Content.fromParts(Part.fromText("test message"));
    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();
    state.getBatchProcessor("invocation_id").flush();

    assertTrue(failureMessage[0], checksPassed[0]);
  }

  @Test
  public void schemaAndViews_exposeEventId() {
    com.google.cloud.bigquery.Schema schema = BigQuerySchema.getEventsSchema();
    com.google.cloud.bigquery.Field eventIdField = schema.getFields().get("event_id");
    assertNotNull(eventIdField);
    assertEquals(StandardSQLTypeName.STRING, eventIdField.getType().getStandardType());
    assertEquals(Mode.NULLABLE, eventIdField.getMode());
    assertTrue(BigQueryUtils.VIEW_COMMON_COLUMNS.contains("event_id"));
  }

  @Test
  public void eachEmittedRow_hasDistinctHexEventId() throws Exception {
    List<String> eventIds = new ArrayList<>();
    when(mockWriter.append(any(ArrowRecordBatch.class)))
        .thenAnswer(
            invocation -> {
              ArrowRecordBatch recordedBatch = invocation.getArgument(0);
              Schema schema = BigQuerySchema.getArrowSchema();
              try (VectorSchemaRoot root =
                  VectorSchemaRoot.create(
                      schema, state.getBatchProcessor("invocation_id").allocator)) {
                VectorLoader loader = new VectorLoader(root);
                loader.load(recordedBatch);
                for (int i = 0; i < root.getRowCount(); i++) {
                  eventIds.add(root.getVector("event_id").getObject(i).toString());
                }
              }
              return ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance());
            });

    Content content1 = Content.fromParts(Part.fromText("hello"));
    Content content2 = Content.fromParts(Part.fromText("world"));
    plugin.onUserMessageCallback(mockInvocationContext, content1).blockingSubscribe();
    plugin.onUserMessageCallback(mockInvocationContext, content2).blockingSubscribe();
    state.getBatchProcessor("invocation_id").flush();

    assertEquals(2, eventIds.size());
    assertNotEquals(eventIds.get(0), eventIds.get(1));
    for (String eventId : eventIds) {
      assertEquals(32, eventId.length());
      assertEquals(eventId.toLowerCase(Locale.ROOT), eventId);
      assertTrue(eventId.matches("^[0-9a-f]{32}$"));
    }
  }

  @Test
  public void logEvent_populatesTraceDetails() throws Exception {
    String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
    String spanId = "00f067aa0ba902b7";

    SpanContext mockSpanContext = mock(SpanContext.class);
    when(mockSpanContext.isValid()).thenReturn(true);
    when(mockSpanContext.getTraceId()).thenReturn(traceId);
    when(mockSpanContext.getSpanId()).thenReturn(spanId);

    Span mockSpan = Span.wrap(mockSpanContext);

    try (Scope scope = mockSpan.makeCurrent()) {
      state.getTraceManager("invocation_id").attachCurrentSpan(mockInvocationContext);

      Content content = Content.builder().build();
      plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

      Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
      assertNotNull("Row not found in queue", row);
      assertEquals(traceId, row.get("trace_id"));
      assertEquals(spanId, row.get("span_id"));
    }
  }

  @Test
  public void complexType_appendsToWriter() throws Exception {
    Part part = Part.fromText("test text");
    Content content = Content.fromParts(part);
    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    state.getBatchProcessor("invocation_id").flush();

    verify(mockWriter, atLeastOnce()).append(any(ArrowRecordBatch.class));
  }

  @Test
  public void onEventCallback_populatesCorrectFields() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .actions(EventActions.builder().stateDelta(ImmutableMap.of("key", "new_value")).build())
            .content(Content.fromParts(Part.fromText("event content")))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("STATE_DELTA", row.get("event_type"));
    assertEquals("agent_name", row.get("agent"));
    ObjectNode attributes = (ObjectNode) row.get("attributes");
    assertEquals("agent_author", attributes.get("author").asText());
    assertEquals("new_value", attributes.get("state_delta").get("key").asText());
    assertTrue(row.get("content").toString().contains("event content"));
    assertEquals(false, row.get("is_truncated"));
  }

  @Test
  public void onEventCallback_noCurrentAgent_fallsBackToEventAuthor() throws Exception {
    // Workflow-driven callbacks may have no current agent; the "agent" column must fall back to the
    // event author rather than the "unknown" sentinel.
    when(mockInvocationContext.agent()).thenReturn(null);
    Event event =
        Event.builder()
            .author("agent_author")
            .actions(EventActions.builder().stateDelta(ImmutableMap.of("key", "new_value")).build())
            .content(Content.fromParts(Part.fromText("event content")))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("STATE_DELTA", row.get("event_type"));
    assertEquals("agent_author", row.get("agent"));
  }

  @Test
  public void onEventCallback_emptyAuthorNoCurrentAgent_fallsBackToUnknownSentinel()
      throws Exception {
    // An empty author is not a usable fallback: withFallbackAgent guards on
    // `author != null && !author.isEmpty()`, so fallbackAgentName stays unset and resolveAgentName
    // yields the "unknown" sentinel rather than an empty agent name. Pins the `&&` against a
    // `||`-mutation, which would stamp "" as the agent for empty-author events.
    when(mockInvocationContext.agent()).thenReturn(null);
    Event event =
        Event.builder()
            .author("")
            .actions(EventActions.builder().stateDelta(ImmutableMap.of("key", "new_value")).build())
            .content(Content.fromParts(Part.fromText("event content")))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("STATE_DELTA", row.get("event_type"));
    assertEquals("unknown", row.get("agent"));
  }

  @Test
  public void onEventCallback_nullAuthorNoCurrentAgent_fallsBackToUnknownSentinelWithoutNpe()
      throws Exception {
    // A null author must be short-circuited by the `author != null` half of withFallbackAgent's
    // guard so `author.isEmpty()` is never dereferenced. Exercised via the AGENT_RESPONSE path
    // (whose extraAttributes tolerate a null author, unlike the STATE_DELTA map). Pins the `&&`
    // against a `||`-mutation, which would NPE on null authors.
    when(mockInvocationContext.agent()).thenReturn(null);
    Event event =
        Event.builder()
            .id("evt-id")
            .content(Content.fromParts(Part.fromText("agent final answer")))
            .build();
    assertNull("Precondition: author must be null for this test", event.author());

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("AGENT_RESPONSE row not found in queue", row);
    assertEquals("AGENT_RESPONSE", row.get("event_type"));
    assertEquals("unknown", row.get("agent"));
  }

  @Test
  public void onEventCallback_emptyStateDelta_doesNotEmitStateDelta() throws Exception {
    Event event = Event.builder().author("agent_author").build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();

    assertNull(
        "No STATE_DELTA row should be emitted for an empty state delta",
        state.getBatchProcessor("invocation_id").queue.poll());
  }

  @Test
  public void onEventCallback_withA2AMetadata_emitsA2AInteraction() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .customMetadata(
                ImmutableList.of(
                    CustomMetadata.builder().key("a2a:task_id").stringValue("task-123").build(),
                    CustomMetadata.builder()
                        .key("a2a:response")
                        .stringValue("a2a_payload")
                        .build()))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    Map<String, Object> a2aRow = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("A2A_INTERACTION row not found in queue", a2aRow);
    assertEquals("A2A_INTERACTION", a2aRow.get("event_type"));
    assertEquals("agent_name", a2aRow.get("agent"));

    // Assert the stored content is a scalar containing the A2A response
    JsonNode contentNode = (JsonNode) a2aRow.get("content");
    assertNotNull("A2A response content should not be null", contentNode);
    assertTrue(contentNode.isTextual());
    assertEquals("a2a_payload", contentNode.asText());

    ObjectNode attributes = (ObjectNode) a2aRow.get("attributes");
    ObjectNode a2aMetadata = (ObjectNode) attributes.get("a2a_metadata");

    // Assert keys present and absent in a2a_metadata
    assertNotNull("a2a_metadata should not be null", a2aMetadata);
    assertEquals("task-123", a2aMetadata.get("a2a:task_id").asText());
    assertFalse(
        "a2a:response should be excluded from a2a_metadata to avoid duplication",
        a2aMetadata.has("a2a:response"));
  }

  @Test
  public void onEventCallback_agentResponse_emitsAgentResponse() throws Exception {
    Event event =
        Event.builder()
            .id("evt-id")
            .author("agent_author")
            .branch("branch-val")
            .content(Content.fromParts(Part.fromText("agent final answer")))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    Map<String, Object> agentResponseRow = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("AGENT_RESPONSE row not found in queue", agentResponseRow);
    assertEquals("AGENT_RESPONSE", agentResponseRow.get("event_type"));
    assertEquals("agent_name", agentResponseRow.get("agent"));

    // Assert that the stored content actually has a scalar at $.text_summary
    JsonNode contentNode = (JsonNode) agentResponseRow.get("content");
    assertTrue("content should contain 'text_summary'", contentNode.has("text_summary"));
    assertEquals("agent final answer", contentNode.get("text_summary").asText());

    ObjectNode attributes = (ObjectNode) agentResponseRow.get("attributes");
    assertEquals("evt-id", attributes.get("source_event_id").asText());
    assertEquals("agent_author", attributes.get("source_event_author").asText());
    assertEquals("branch-val", attributes.get("source_event_branch").asText());
  }

  @Test
  public void onEventCallback_skipSummarizationAndFunctionCall_doesNotEmitAgentResponse()
      throws Exception {
    Event event =
        Event.builder()
            .id("evt-id")
            .author("agent_author")
            .branch("branch-val")
            .actions(EventActions.builder().skipSummarization(true).build())
            .content(
                Content.builder()
                    .parts(
                        Part.fromText("agent final answer"),
                        Part.builder()
                            .functionCall(FunctionCall.builder().name("my_tool").build())
                            .build())
                    .build())
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    Map<String, Object> nextRow = state.getBatchProcessor("invocation_id").queue.poll();
    assertNull("No AGENT_RESPONSE row should be emitted", nextRow);
  }

  @Test
  public void onEventCallback_longRunningToolIdsPresent_doesNotEmitAgentResponse()
      throws Exception {
    Event event =
        Event.builder()
            .id("evt-id")
            .author("agent_author")
            .branch("branch-val")
            .actions(EventActions.builder().skipSummarization(true).build())
            .longRunningToolIds(ImmutableSet.of("long_running_tool_id"))
            .content(Content.builder().parts(Part.fromText("agent final answer")).build())
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    Map<String, Object> nextRow = state.getBatchProcessor("invocation_id").queue.poll();
    assertNull("No AGENT_RESPONSE row should be emitted", nextRow);
  }

  @Test
  public void onEventCallback_withA2ARequestOnlyMetadata_emitsA2AInteraction() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .customMetadata(
                ImmutableList.of(
                    CustomMetadata.builder().key("a2a:task_id").stringValue("task-456").build(),
                    CustomMetadata.builder().key("a2a:context_id").stringValue("ctx-789").build(),
                    CustomMetadata.builder().key("a2a:request").stringValue("req_payload").build()))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    Map<String, Object> a2aRow = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("A2A_INTERACTION row not found in queue", a2aRow);
    assertEquals("A2A_INTERACTION", a2aRow.get("event_type"));
    assertEquals("agent_name", a2aRow.get("agent"));
    assertFalse(
        "Content should not contain a2a_response payload since it was absent",
        a2aRow.containsKey("content"));
    ObjectNode attributes = (ObjectNode) a2aRow.get("attributes");
    ObjectNode a2aMetadata = (ObjectNode) attributes.get("a2a_metadata");

    // Assert keys present and absent in a2a_metadata
    assertEquals("task-456", a2aMetadata.get("a2a:task_id").asText());
    assertEquals("ctx-789", a2aMetadata.get("a2a:context_id").asText());
    assertEquals("req_payload", a2aMetadata.get("a2a:request").asText());
    assertFalse(a2aMetadata.has("a2a:response"));
  }

  @Test
  public void onEventCallback_agentResponse_filtersThoughtAndAppliesTruncation() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .content(
                Content.builder()
                    .parts(
                        Part.builder().text("internal reasoning process").thought(true).build(),
                        Part.fromText("this text is very long and will exceed the limit"))
                    .build())
            .build();

    BigQueryLoggerConfig customConfig = config.toBuilder().maxContentLength(20).build();
    PluginState customState =
        new PluginState(customConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }
        };
    BigQueryAgentAnalyticsPlugin customPlugin =
        new BigQueryAgentAnalyticsPlugin(customConfig, mockBigQuery, customState);

    customPlugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    CompletableFuture.allOf(
            customState
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    // Get AGENT_RESPONSE
    Map<String, Object> agentResponseRow =
        customState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("AGENT_RESPONSE row not found in queue", agentResponseRow);
    assertEquals("AGENT_RESPONSE", agentResponseRow.get("event_type"));

    // Check content and truncation behavior on the parsed JSON object
    JsonNode contentNode = (JsonNode) agentResponseRow.get("content");
    assertTrue("content should contain 'text_summary'", contentNode.has("text_summary"));
    String textSummary = contentNode.get("text_summary").asText();

    assertTrue("Content should be marked as truncated", textSummary.contains("truncated"));
    assertFalse("Thought part should be filtered out", textSummary.contains("reasoning"));
    assertEquals(true, agentResponseRow.get("is_truncated"));
  }

  @Test
  public void onModelErrorCallback_populatesCorrectFields() throws Exception {
    CallbackContext mockCallbackContext = mock(CallbackContext.class);
    when(mockCallbackContext.invocationContext()).thenReturn(mockInvocationContext);
    LlmRequest.Builder mockLlmRequestBuilder = mock(LlmRequest.Builder.class);
    Throwable error = new RuntimeException("model error message");

    state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "llm_request");
    plugin
        .onModelErrorCallback(mockCallbackContext, mockLlmRequestBuilder, error)
        .blockingSubscribe();

    Map<String, Object> row = plugin.getState().getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("LLM_ERROR", row.get("event_type"));
    assertEquals("agent_name", row.get("agent"));
    assertEquals("ERROR", row.get("status"));
    assertEquals("model error message", row.get("error_message"));
    assertNotNull(row.get("latency_ms"));
    assertFalse("Row should not contain content when it is null", row.containsKey("content"));
    assertFalse(
        "Row should not contain content_parts when it is null", row.containsKey("content_parts"));
    assertFalse(
        "Row should not contain is_truncated when content is null",
        row.containsKey("is_truncated"));
  }

  @Test
  public void onModelErrorCallback_stampsPoppedSpanId() throws Exception {
    CallbackContext mockCallbackContext = mock(CallbackContext.class);
    when(mockCallbackContext.invocationContext()).thenReturn(mockInvocationContext);
    LlmRequest.Builder mockLlmRequestBuilder = mock(LlmRequest.Builder.class);

    String llmSpanId =
        state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "llm_request");
    plugin
        .onModelErrorCallback(
            mockCallbackContext, mockLlmRequestBuilder, new RuntimeException("boom"))
        .blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("LLM_ERROR", row.get("event_type"));
    // The error row's span_id must come from the popped internal span, not the post-pop stack.
    assertEquals(llmSpanId, row.get("span_id"));
  }

  @Test
  public void afterModelCallback_populatesCorrectFields() throws Exception {
    CallbackContext mockCallbackContext = mock(CallbackContext.class);
    when(mockCallbackContext.invocationContext()).thenReturn(mockInvocationContext);

    GenerateContentResponseUsageMetadata usage =
        GenerateContentResponseUsageMetadata.builder()
            .promptTokenCount(10)
            .candidatesTokenCount(20)
            .totalTokenCount(30)
            .cachedContentTokenCount(5)
            .build();

    GenerateContentResponse response =
        GenerateContentResponse.builder()
            .modelVersion("v1")
            .usageMetadata(usage)
            .candidates(
                ImmutableList.of(
                    Candidate.builder()
                        .content(Content.fromParts(Part.fromText("llm response")))
                        .build()))
            .build();

    LlmResponse adkResponse = LlmResponse.create(response);

    Span parentSpan = tracer.spanBuilder("parent_request").startSpan();
    Span ambientSpan =
        tracer.spanBuilder("ambient").setParent(Context.current().with(parentSpan)).startSpan();
    // Set valid ambient span context
    try (Scope scope = ambientSpan.makeCurrent()) {
      String parentSpanId =
          state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "parent_request");
      state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "llm_request");
      plugin.afterModelCallback(mockCallbackContext, adkResponse).blockingSubscribe();
      // A final response closes llm_request right away, without waiting for a later callback.
      assertEquals(
          Optional.of(parentSpanId),
          state.getTraceManager("invocation_id").getCurrentSpanId(mockInvocationContext));
    } finally {
      ambientSpan.end();
    }
    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("LLM_RESPONSE", row.get("event_type"));
    ObjectNode contentMap = (ObjectNode) row.get("content");
    assertNotNull(contentMap.get("response"));
    ObjectNode usageMap = (ObjectNode) contentMap.get("usage");
    assertEquals(10, usageMap.get("prompt").asInt());

    ObjectNode attributes = (ObjectNode) row.get("attributes");
    assertEquals("v1", attributes.get("model_version").asText());
    ObjectNode usageAttr = (ObjectNode) attributes.get("usage_metadata");
    assertEquals(10, usageAttr.get("prompt").asInt());
    assertEquals(5, usageAttr.get("cached_content_token_count").asInt());

    assertEquals(false, row.get("is_truncated"));
    assertNotNull(row.get("parent_span_id"));
    ObjectNode latencyMs = (ObjectNode) row.get("latency_ms");
    assertNotNull("latency_ms should not be null", latencyMs);
    assertTrue("latency_ms should contain total_ms", latencyMs.has("total_ms"));
    assertTrue(
        "latency_ms should contain time_to_first_token_ms",
        latencyMs.has("time_to_first_token_ms"));
  }

  @Test
  public void afterToolCallback_populatesCorrectFields() throws Exception {
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);

    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("test_tool");

    ImmutableMap<String, Object> toolArgs = ImmutableMap.of("arg1", "value1");
    ImmutableMap<String, Object> result = ImmutableMap.of("res1", "value2");

    // Mirror the production flow: beforeToolCallback pushes the tool span with the SAME
    // operation identity (from the ToolContext) that afterToolCallback pops with.
    state.getTraceManager("invocation_id").ensureInvocationSpan(mockInvocationContext);
    plugin.beforeToolCallback(mockTool, toolArgs, mockToolContext).blockingSubscribe();
    plugin.afterToolCallback(mockTool, toolArgs, mockToolContext, result).blockingSubscribe();

    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();
    Map<String, Object> row;
    do {
      row = state.getBatchProcessor("invocation_id").queue.poll();
      assertNotNull("TOOL_COMPLETED row not found in queue", row);
    } while (!Objects.equals(row.get("event_type"), "TOOL_COMPLETED"));
    assertEquals("TOOL_COMPLETED", row.get("event_type"));
    assertEquals("agent_name", row.get("agent"));
    ObjectNode contentMap = (ObjectNode) row.get("content");
    assertEquals("test_tool", contentMap.get("tool").asText());
    assertNotNull(contentMap.get("result"));
    assertEquals("UNKNOWN", contentMap.get("tool_origin").asText());
    assertEquals(false, row.get("is_truncated"));
    assertNotNull(row.get("latency_ms"));
  }

  @Test
  public void afterToolCallback_identifiesA2AOrigin() throws Exception {
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);

    BaseAgent a2aAgent =
        new FakeAgent("a2a_agent") {
          @Override
          public AgentOrigin toolOrigin() {
            return AgentOrigin.A2A;
          }
        };

    AgentTool a2aTool = AgentTool.create(a2aAgent);

    state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "tool_request");
    plugin
        .afterToolCallback(a2aTool, ImmutableMap.of(), mockToolContext, ImmutableMap.of())
        .blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    ObjectNode contentMap = (ObjectNode) row.get("content");
    assertEquals("A2A", contentMap.get("tool_origin").asText());
  }

  @Test
  public void afterToolCallback_stampsPoppedToolSpanId() throws Exception {
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);
    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("test_tool");

    // Establish the invocation span first (so afterTool's ensureInvocationSpan keeps the stack),
    // then push the tool span that afterTool must pop and stamp onto the row.
    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .blockingSubscribe();
    String toolSpanId =
        state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "tool");
    // After the tool span is pushed, the enclosing span is the invocation span; afterTool must
    // stamp
    // it as the row's parent_span_id once the tool span is popped.
    String invocationSpanId =
        state
            .getTraceManager("invocation_id")
            .getCurrentSpanAndParent(mockInvocationContext)
            .parentSpanId()
            .orElseThrow();

    plugin
        .afterToolCallback(mockTool, ImmutableMap.of(), mockToolContext, ImmutableMap.of("r", "v"))
        .blockingSubscribe();

    Map<String, Object> completedRow = null;
    Map<String, Object> row;
    while ((row = state.getBatchProcessor("invocation_id").queue.poll()) != null) {
      if (Objects.equals(row.get("event_type"), "TOOL_COMPLETED")) {
        completedRow = row;
      }
    }
    assertNotNull("TOOL_COMPLETED row not found", completedRow);
    // span_id must be the popped tool span, not the enclosing invocation span left on the stack.
    assertEquals(toolSpanId, completedRow.get("span_id"));
    // parent_span_id must reference the enclosing invocation span from the post-pop stack top.
    assertEquals(invocationSpanId, completedRow.get("parent_span_id"));
  }

  @Test
  public void beforeToolCallback_concurrentTool_stampsEnclosingParentNotSibling() throws Exception {
    // Two tools run concurrently in one branch. The second tool's TOOL_STARTING parent must be its
    // PUSH-TIME parent (the enclosing invocation span), not the current stack top (its sibling tool
    // A). beforeTool stamps that push-time parent via an override; dropping the override would
    // misparent the row to the sibling.
    ToolContext ctxA = mock(ToolContext.class);
    when(ctxA.invocationContext()).thenReturn(mockInvocationContext);
    when(ctxA.functionCallId()).thenReturn(Optional.of("fc-A"));
    ToolContext ctxB = mock(ToolContext.class);
    when(ctxB.invocationContext()).thenReturn(mockInvocationContext);
    when(ctxB.functionCallId()).thenReturn(Optional.of("fc-B"));
    BaseTool toolA = mock(BaseTool.class);
    when(toolA.name()).thenReturn("tool_a");
    BaseTool toolB = mock(BaseTool.class);
    when(toolB.name()).thenReturn("tool_b");

    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .blockingSubscribe();
    String invocationSpanId =
        state
            .getTraceManager("invocation_id")
            .getCurrentSpanId(mockInvocationContext)
            .orElseThrow();

    // Tool A starts first (its span stays on the stack), then tool B starts concurrently.
    plugin.beforeToolCallback(toolA, ImmutableMap.of(), ctxA).blockingSubscribe();
    plugin.beforeToolCallback(toolB, ImmutableMap.of(), ctxB).blockingSubscribe();

    Map<String, Object> startingB = null;
    Map<String, Object> row;
    while ((row = state.getBatchProcessor("invocation_id").queue.poll()) != null) {
      if (Objects.equals(row.get("event_type"), "TOOL_STARTING")
          && Objects.equals(((ObjectNode) row.get("content")).get("tool").asText(), "tool_b")) {
        startingB = row;
      }
    }
    assertNotNull("TOOL_STARTING row for tool_b not found", startingB);
    // Push-time parent is the enclosing invocation span, NOT sibling tool A's span.
    assertEquals(invocationSpanId, startingB.get("parent_span_id"));
  }

  @Test
  public void afterToolCallback_stampsParentFromPoppedRecord() throws Exception {
    // With a matching operation identity on both sides, afterTool pops the record beforeTool pushed
    // and must stamp TOOL_COMPLETED's parent from that POPPED record (captured at push time). After
    // the pop the stack top is the invocation span (whose own parent is null), so dropping the
    // override would leave the row with no parent link.
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);
    when(mockToolContext.functionCallId()).thenReturn(Optional.of("fc-complete"));
    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("test_tool");

    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .blockingSubscribe();
    String invocationSpanId =
        state
            .getTraceManager("invocation_id")
            .getCurrentSpanId(mockInvocationContext)
            .orElseThrow();

    plugin.beforeToolCallback(mockTool, ImmutableMap.of(), mockToolContext).blockingSubscribe();
    plugin
        .afterToolCallback(mockTool, ImmutableMap.of(), mockToolContext, ImmutableMap.of("r", "v"))
        .blockingSubscribe();

    Map<String, Object> completedRow = drainRowsByEventType().get("TOOL_COMPLETED");
    assertNotNull("TOOL_COMPLETED row not found", completedRow);
    assertEquals(invocationSpanId, completedRow.get("parent_span_id"));
  }

  @Test
  public void onToolErrorCallback_popsToolSpanAndStampsParent() throws Exception {
    // onToolError must pop the tool span pushed by beforeTool and stamp its push-time parent (the
    // enclosing invocation span) onto the TOOL_ERROR row.
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);
    when(mockToolContext.functionCallId()).thenReturn(Optional.of("fc-error"));
    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("failing_tool");

    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .blockingSubscribe();
    String invocationSpanId =
        state
            .getTraceManager("invocation_id")
            .getCurrentSpanId(mockInvocationContext)
            .orElseThrow();

    plugin
        .beforeToolCallback(mockTool, ImmutableMap.of("a", "b"), mockToolContext)
        .blockingSubscribe();
    plugin
        .onToolErrorCallback(
            mockTool, ImmutableMap.of("a", "b"), mockToolContext, new RuntimeException("boom"))
        .blockingSubscribe();

    Map<String, Object> errorRow = drainRowsByEventType().get("TOOL_ERROR");
    assertNotNull("TOOL_ERROR row not found", errorRow);
    // A present parent proves the tool span was popped (empty pop would leave no parent to stamp).
    assertEquals(invocationSpanId, errorRow.get("parent_span_id"));
  }

  @Test
  public void logEvent_includesSessionMetadata_whenEnabled() throws Exception {
    // Config default has logSessionMetadata(true)
    Content content = Content.fromParts(Part.fromText("test message"));
    plugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    ObjectNode attributes = (ObjectNode) row.get("attributes");
    assertTrue("attributes should contain session_metadata", attributes.has("session_metadata"));
    ObjectNode sessionMeta = (ObjectNode) attributes.get("session_metadata");
    assertEquals("session_id", sessionMeta.get("session_id").asText());
    assertEquals("test_user", sessionMeta.get("user_id").asText());
    assertEquals("test_app", sessionMeta.get("app_name").asText());
  }

  @Test
  public void logEvent_excludesSessionMetadata_whenDisabled() throws Exception {
    BigQueryLoggerConfig disabledConfig = config.toBuilder().logSessionMetadata(false).build();
    PluginState disabledState =
        new PluginState(disabledConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }
        };
    BigQueryAgentAnalyticsPlugin disabledPlugin =
        new BigQueryAgentAnalyticsPlugin(disabledConfig, mockBigQuery, disabledState);

    Content content = Content.fromParts(Part.fromText("test message"));
    disabledPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    Map<String, Object> row = disabledState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    ObjectNode attributes = (ObjectNode) row.get("attributes");
    assertFalse(
        "attributes should not contain session_metadata", attributes.has("session_metadata"));
  }

  @Test
  public void logEvent_usesContentFormatter_whenConfigured() throws Exception {
    BiFunction<Object, String, Object> formatter =
        (content, eventType) -> {
          if (Objects.equals(eventType, "USER_MESSAGE_RECEIVED") && content instanceof Content) {
            return "Formatted: " + content;
          }
          return content;
        };

    BigQueryLoggerConfig formattedConfig = config.toBuilder().contentFormatter(formatter).build();
    PluginState formattedState =
        new PluginState(formattedConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }
        };
    BigQueryAgentAnalyticsPlugin formattedPlugin =
        new BigQueryAgentAnalyticsPlugin(formattedConfig, mockBigQuery, formattedState);

    Content content = Content.fromParts(Part.fromText("test message"));
    formattedPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    Map<String, Object> row = formattedState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    assertTrue(row.get("content").toString().contains("Formatted: "));
  }

  @Test
  public void logEvent_handlesNullContentFromFormatter() throws Exception {
    BiFunction<Object, String, Object> formatter = (content, eventType) -> null;

    BigQueryLoggerConfig formattedConfig = config.toBuilder().contentFormatter(formatter).build();
    PluginState formattedState =
        new PluginState(formattedConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }
        };
    BigQueryAgentAnalyticsPlugin formattedPlugin =
        new BigQueryAgentAnalyticsPlugin(formattedConfig, mockBigQuery, formattedState);

    Content content = Content.fromParts(Part.fromText("test message"));
    formattedPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    Map<String, Object> row = formattedState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    assertFalse(
        "Row should not contain content when formatter returns null", row.containsKey("content"));
    assertFalse(
        "Row should not contain content_parts when formatter returns null",
        row.containsKey("content_parts"));
  }

  @Test
  public void logEvent_handlesExceptionFromFormatter() throws Exception {
    BiFunction<Object, String, Object> formatter =
        (content, eventType) -> {
          throw new RuntimeException("Formatter error");
        };

    BigQueryLoggerConfig formattedConfig = config.toBuilder().contentFormatter(formatter).build();
    PluginState formattedState =
        new PluginState(formattedConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }
        };
    BigQueryAgentAnalyticsPlugin formattedPlugin =
        new BigQueryAgentAnalyticsPlugin(formattedConfig, mockBigQuery, formattedState);

    Content content = Content.fromParts(Part.fromText("test message"));
    formattedPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    Map<String, Object> row = formattedState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    assertFalse(
        "Row should not contain content when formatter throws exception",
        row.containsKey("content"));
    assertFalse(
        "Row should not contain content_parts when formatter throws exception",
        row.containsKey("content_parts"));
  }

  @Test
  public void maybeUpgradeSchema_addsNewTopLevelField() throws Exception {
    Table mockTable = mock(Table.class);
    when(mockTable.getTableId()).thenReturn(TableId.of("project", "dataset", "table"));
    when(mockTable.getLabels()).thenReturn(ImmutableMap.of());

    // Initial schema missing one field, e.g., 'is_truncated'
    ImmutableList<com.google.cloud.bigquery.Field> initialFields =
        BigQuerySchema.getEventsSchema().getFields().stream()
            .filter(f -> !f.getName().equals("is_truncated"))
            .collect(toImmutableList());
    StandardTableDefinition tableDefinition =
        StandardTableDefinition.newBuilder()
            .setSchema(com.google.cloud.bigquery.Schema.of(initialFields))
            .build();
    when(mockTable.getDefinition()).thenReturn(tableDefinition);

    Table.Builder mockTableBuilder = mock(Table.Builder.class);
    when(mockTable.toBuilder()).thenReturn(mockTableBuilder);
    when(mockTableBuilder.setDefinition(any(TableDefinition.class))).thenReturn(mockTableBuilder);
    when(mockTableBuilder.setLabels(anyMap())).thenReturn(mockTableBuilder);
    when(mockTableBuilder.build()).thenReturn(mockTable);

    boolean upgraded = BigQueryUtils.maybeUpgradeSchema(mockBigQuery, mockTable);

    // A successful upgrade must report the table as ready.
    assertTrue(upgraded);
    ArgumentCaptor<StandardTableDefinition> definitionCaptor =
        ArgumentCaptor.forClass(StandardTableDefinition.class);
    verify(mockTableBuilder).setDefinition(definitionCaptor.capture());
    com.google.cloud.bigquery.Schema updatedSchema = definitionCaptor.getValue().getSchema();
    assertNotNull(updatedSchema.getFields().get("is_truncated"));

    verify(mockTableBuilder).setLabels(labelsCaptor.capture());
    assertEquals(
        BigQuerySchema.SCHEMA_VERSION,
        labelsCaptor.getValue().get(BigQuerySchema.SCHEMA_VERSION_LABEL_KEY));

    verify(mockBigQuery).update(any(Table.class));
  }

  @Test
  public void maybeUpgradeSchema_addsNewNestedField() throws Exception {
    Table mockTable = mock(Table.class);
    when(mockTable.getTableId()).thenReturn(TableId.of("project", "dataset", "table"));
    when(mockTable.getLabels()).thenReturn(ImmutableMap.of());

    // Initial schema missing 'storage_mode' in 'content_parts'
    ImmutableList<com.google.cloud.bigquery.Field> initialFields =
        BigQuerySchema.getEventsSchema().getFields().stream()
            .map(
                f -> {
                  if (f.getName().equals("content_parts")) {
                    ImmutableList<com.google.cloud.bigquery.Field> subFields =
                        f.getSubFields().stream()
                            .filter(sf -> !sf.getName().equals("storage_mode"))
                            .collect(toImmutableList());
                    return f.toBuilder()
                        .setType(StandardSQLTypeName.STRUCT, FieldList.of(subFields))
                        .build();
                  }
                  return f;
                })
            .collect(toImmutableList());

    StandardTableDefinition tableDefinition =
        StandardTableDefinition.newBuilder()
            .setSchema(com.google.cloud.bigquery.Schema.of(initialFields))
            .build();
    when(mockTable.getDefinition()).thenReturn(tableDefinition);

    Table.Builder mockTableBuilder = mock(Table.Builder.class);
    when(mockTable.toBuilder()).thenReturn(mockTableBuilder);
    when(mockTableBuilder.setDefinition(any(TableDefinition.class))).thenReturn(mockTableBuilder);
    when(mockTableBuilder.setLabels(anyMap())).thenReturn(mockTableBuilder);
    when(mockTableBuilder.build()).thenReturn(mockTable);

    var unused = BigQueryUtils.maybeUpgradeSchema(mockBigQuery, mockTable);

    ArgumentCaptor<StandardTableDefinition> definitionCaptor =
        ArgumentCaptor.forClass(StandardTableDefinition.class);
    verify(mockTableBuilder).setDefinition(definitionCaptor.capture());
    com.google.cloud.bigquery.Field contentParts =
        definitionCaptor.getValue().getSchema().getFields().get("content_parts");
    assertNotNull(contentParts.getSubFields().get("storage_mode"));

    verify(mockBigQuery).update(any(Table.class));
  }

  @Test
  public void maybeUpgradeSchema_warnsOnStructModeDrift() throws Exception {
    Table mockTable = mock(Table.class);
    when(mockTable.getTableId()).thenReturn(TableId.of("project", "dataset", "table"));
    when(mockTable.getLabels()).thenReturn(ImmutableMap.of());

    // Existing table has 'content_parts' as a NULLABLE STRUCT instead of the expected REPEATED
    ImmutableList<com.google.cloud.bigquery.Field> initialFields =
        BigQuerySchema.getEventsSchema().getFields().stream()
            .map(
                f ->
                    f.getName().equals("content_parts")
                        ? f.toBuilder().setMode(Mode.NULLABLE).build()
                        : f)
            .collect(toImmutableList());

    StandardTableDefinition tableDefinition =
        StandardTableDefinition.newBuilder()
            .setSchema(com.google.cloud.bigquery.Schema.of(initialFields))
            .build();
    when(mockTable.getDefinition()).thenReturn(tableDefinition);

    Logger logger = Logger.getLogger(BigQueryUtils.class.getName());
    Handler mockLogHandler = mock(Handler.class);
    logger.addHandler(mockLogHandler);
    try {
      var unused = BigQueryUtils.maybeUpgradeSchema(mockBigQuery, mockTable);
    } finally {
      logger.removeHandler(mockLogHandler);
    }

    ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
    verify(mockLogHandler, atLeastOnce()).publish(captor.capture());
    assertTrue(
        "Should have warned about STRUCT mode drift on content_parts",
        captor.getAllValues().stream()
            .anyMatch(
                record ->
                    Objects.equals(record.getLevel(), Level.WARNING)
                        && record
                            .getMessage()
                            .contains("Incompatible schema drift on column 'content_parts'")));

    // Mode drift alone is not auto-upgradeable, so no table update should be attempted.
    verify(mockBigQuery, never()).update(any(Table.class));
  }

  @Test
  public void maybeUpgradeSchema_noChanges_returnsTrueWithoutUpdateOrDriftWarning()
      throws Exception {
    Table mockTable = mock(Table.class);
    when(mockTable.getTableId()).thenReturn(TableId.of("project", "dataset", "table"));
    StandardTableDefinition tableDefinition =
        StandardTableDefinition.newBuilder().setSchema(BigQuerySchema.getEventsSchema()).build();
    when(mockTable.getDefinition()).thenReturn(tableDefinition);

    Logger logger = Logger.getLogger(BigQueryUtils.class.getName());
    Handler mockLogHandler = mock(Handler.class);
    logger.addHandler(mockLogHandler);
    boolean upgraded;
    try {
      upgraded = BigQueryUtils.maybeUpgradeSchema(mockBigQuery, mockTable);
    } finally {
      logger.removeHandler(mockLogHandler);
    }

    // When the existing schema already matches, the table is ready and no update is attempted.
    assertTrue(upgraded);
    verify(mockBigQuery, never()).update(any(Table.class));

    // Every matching field has equal modes, so no incompatible-drift warning must be emitted.
    ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
    verify(mockLogHandler, atLeast(0)).publish(captor.capture());
    assertFalse(
        "No drift warning should be logged when the schema already matches",
        captor.getAllValues().stream()
            .anyMatch(record -> record.getMessage().contains("Incompatible schema drift")));
  }

  @Test
  public void maybeUpgradeSchema_treatsNullModeAsNullable_noDriftWarning() throws Exception {
    Table mockTable = mock(Table.class);
    when(mockTable.getTableId()).thenReturn(TableId.of("project", "dataset", "table"));
    when(mockTable.getLabels()).thenReturn(ImmutableMap.of());

    // BigQuery reports getMode() == null for NULLABLE columns. Represent the NULLABLE 'event_type'
    // column with an unset (null) mode so its comparison against the NULLABLE desired field
    // exercises normalizeMode's null -> NULLABLE path. Build the field WITHOUT setMode: the OSS
    // BigQuery client stores toBuilder().setMode(null) as an empty mode string and throws on
    // getMode(), whereas an unset mode is genuinely null. Every other field matches exactly.
    com.google.cloud.bigquery.Field nullModeEventType =
        com.google.cloud.bigquery.Field.newBuilder("event_type", StandardSQLTypeName.STRING)
            .build();
    ImmutableList<com.google.cloud.bigquery.Field> initialFields =
        BigQuerySchema.getEventsSchema().getFields().stream()
            .map(f -> f.getName().equals("event_type") ? nullModeEventType : f)
            .collect(toImmutableList());
    StandardTableDefinition tableDefinition =
        StandardTableDefinition.newBuilder()
            .setSchema(com.google.cloud.bigquery.Schema.of(initialFields))
            .build();
    when(mockTable.getDefinition()).thenReturn(tableDefinition);

    Logger logger = Logger.getLogger(BigQueryUtils.class.getName());
    Handler mockLogHandler = mock(Handler.class);
    logger.addHandler(mockLogHandler);
    boolean upgraded;
    try {
      upgraded = BigQueryUtils.maybeUpgradeSchema(mockBigQuery, mockTable);
    } finally {
      logger.removeHandler(mockLogHandler);
    }

    // A null (unset) mode is semantically NULLABLE, so the column already matches: the table is
    // ready, no update is attempted, and no incompatible-drift warning must be emitted for it.
    assertTrue(upgraded);
    verify(mockBigQuery, never()).update(any(Table.class));

    ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
    verify(mockLogHandler, atLeast(0)).publish(captor.capture());
    assertFalse(
        "A null mode must be normalized to NULLABLE, so no drift warning should be logged for"
            + " 'event_type'",
        captor.getAllValues().stream()
            .anyMatch(
                record ->
                    record
                        .getMessage()
                        .contains("Incompatible schema drift on column 'event_type'")));
  }

  @Test
  public void maybeUpgradeSchema_warnsOnTypeDrift() throws Exception {
    Table mockTable = mock(Table.class);
    when(mockTable.getTableId()).thenReturn(TableId.of("project", "dataset", "table"));
    when(mockTable.getLabels()).thenReturn(ImmutableMap.of());

    // Existing 'timestamp' column has type STRING instead of the expected TIMESTAMP (same mode), so
    // only the type-drift branch should fire.
    ImmutableList<com.google.cloud.bigquery.Field> initialFields =
        BigQuerySchema.getEventsSchema().getFields().stream()
            .map(
                f ->
                    f.getName().equals("timestamp")
                        ? f.toBuilder().setType(StandardSQLTypeName.STRING).build()
                        : f)
            .collect(toImmutableList());
    StandardTableDefinition tableDefinition =
        StandardTableDefinition.newBuilder()
            .setSchema(com.google.cloud.bigquery.Schema.of(initialFields))
            .build();
    when(mockTable.getDefinition()).thenReturn(tableDefinition);

    Logger logger = Logger.getLogger(BigQueryUtils.class.getName());
    Handler mockLogHandler = mock(Handler.class);
    logger.addHandler(mockLogHandler);
    try {
      var unused = BigQueryUtils.maybeUpgradeSchema(mockBigQuery, mockTable);
    } finally {
      logger.removeHandler(mockLogHandler);
    }

    ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
    verify(mockLogHandler, atLeastOnce()).publish(captor.capture());
    assertTrue(
        "Should have warned about type drift on the timestamp column",
        captor.getAllValues().stream()
            .anyMatch(
                record ->
                    Objects.equals(record.getLevel(), Level.WARNING)
                        && record
                            .getMessage()
                            .contains("Incompatible schema drift on column 'timestamp'")));
  }

  @Test
  public void isSafeIdentifier_nullIsRejectedWithoutThrowing() throws Exception {
    // A null identifier must be rejected by the explicit guard. Without it, Pattern.matcher(null)
    // would throw an NPE instead of returning false, so the DDL-safety check must short-circuit.
    assertFalse(BigQueryUtils.isSafeIdentifier(null));
    // Sanity: well-formed identifiers pass and unsafe characters are rejected.
    assertTrue(BigQueryUtils.isSafeIdentifier("project_123-abc"));
    assertFalse(BigQueryUtils.isSafeIdentifier("bad;drop table"));
  }

  @Test
  public void createAnalyticsViews_executesQueries() throws Exception {
    BigQueryUtils.createAnalyticsViews(mockBigQuery, config);

    // Verify a few specific views are created
    verify(mockBigQuery, atLeastOnce()).query(any(QueryJobConfiguration.class));

    ArgumentCaptor<QueryJobConfiguration> captor =
        ArgumentCaptor.forClass(QueryJobConfiguration.class);
    verify(mockBigQuery, atLeastOnce()).query(captor.capture());

    ImmutableList<String> queries =
        captor.getAllValues().stream()
            .map(QueryJobConfiguration::getQuery)
            .collect(toImmutableList());

    assertTrue(
        queries.stream()
            .anyMatch(
                q ->
                    q.contains(
                        "CREATE OR REPLACE VIEW `project.dataset.v_user_message_received`")));
    assertTrue(
        queries.stream()
            .anyMatch(q -> q.contains("CREATE OR REPLACE VIEW `project.dataset.v_llm_request`")));
    assertTrue(
        queries.stream()
            .anyMatch(q -> q.contains("CREATE OR REPLACE VIEW `project.dataset.v_llm_response`")));
    assertTrue(
        queries.stream()
            .anyMatch(
                q -> q.contains("CREATE OR REPLACE VIEW `project.dataset.v_a2a_interaction`")));
    assertTrue(
        queries.stream()
            .anyMatch(
                q -> q.contains("CREATE OR REPLACE VIEW `project.dataset.v_agent_response`")));
  }

  @Test
  public void multipleInvocations_logsCorrectly() throws Exception {
    BigQueryLoggerConfig testConfig = config.toBuilder().batchSize(10).build();
    PluginState testState =
        new PluginState(testConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }
        };
    BigQueryAgentAnalyticsPlugin testPlugin =
        new BigQueryAgentAnalyticsPlugin(testConfig, mockBigQuery, testState);

    InvocationContext context1 = mock(InvocationContext.class);
    when(context1.invocationId()).thenReturn("inv-1");
    when(context1.agent()).thenReturn(fakeAgent);
    when(context1.session()).thenReturn(Session.builder("s1").build());

    InvocationContext context2 = mock(InvocationContext.class);
    when(context2.invocationId()).thenReturn("inv-2");
    when(context2.agent()).thenReturn(fakeAgent);
    when(context2.session()).thenReturn(Session.builder("s2").build());

    var unused1 = testPlugin.beforeRunCallback(context1).blockingGet();
    var unused2 =
        testPlugin
            .onUserMessageCallback(context1, Content.fromParts(Part.fromText("msg1")))
            .blockingGet();

    var unused3 = testPlugin.beforeRunCallback(context2).blockingGet();
    var unused4 =
        testPlugin
            .onUserMessageCallback(context2, Content.fromParts(Part.fromText("msg2")))
            .blockingGet();

    // Verify processors are created and have correct data in their queues
    BatchProcessor p1 = testState.getBatchProcessor("inv-1");
    BatchProcessor p2 = testState.getBatchProcessor("inv-2");

    assertNotNull("Processor for inv-1 should exist", p1);
    assertNotNull("Processor for inv-2 should exist", p2);
    assertFalse("Queue for inv-1 should not be empty", p1.queue.isEmpty());
    assertFalse("Queue for inv-2 should not be empty", p2.queue.isEmpty());

    assertTrue(
        "All logs for inv-1 should have correct invocation_id",
        p1.queue.stream().allMatch(row -> row.get("invocation_id").equals("inv-1")));
    assertTrue(
        "All logs for inv-2 should have correct invocation_id",
        p2.queue.stream().allMatch(row -> row.get("invocation_id").equals("inv-2")));

    // Now flush and verify writer was called
    testPlugin.afterRunCallback(context1).blockingAwait();
    testPlugin.afterRunCallback(context2).blockingAwait();

    verify(mockWriter, atLeastOnce()).append(any(ArrowRecordBatch.class));
  }

  @Test
  public void logEvent_createsUniqueProcessorPerInvocation() throws Exception {
    int numInvocations = 5;
    ExecutorService testExecutor = Executors.newFixedThreadPool(numInvocations);
    Set<BatchProcessor> processors = ConcurrentHashMap.newKeySet();
    CountDownLatch latch = new CountDownLatch(numInvocations);

    for (int i = 0; i < numInvocations; i++) {
      final String invocationId = "inv-" + i;
      testExecutor.execute(
          () -> {
            try {
              InvocationContext context = mock(InvocationContext.class);
              when(context.invocationId()).thenReturn(invocationId);
              when(context.agent()).thenReturn(fakeAgent);
              Session session = Session.builder("s").build();
              when(context.session()).thenReturn(session);

              plugin.beforeRunCallback(context).blockingSubscribe();
              processors.add(state.getBatchProcessor(invocationId));
            } finally {
              latch.countDown();
            }
          });
    }

    latch.await();
    assertEquals(numInvocations, processors.size());
    testExecutor.shutdown();
  }

  @Test
  public void logEvent_offloadsToGcs_whenLargeContent() throws Exception {
    GcsOffloader mockOffloader = mock(GcsOffloader.class);
    when(mockOffloader.uploadContent(anyString(), anyString(), anyString()))
        .thenReturn(CompletableFuture.completedFuture("gs://test-bucket/large.txt"));

    BigQueryLoggerConfig gcsConfig = config.toBuilder().gcsBucketName("test-bucket").build();
    PluginState gcsState =
        new PluginState(gcsConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }

          @Override
          protected GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
            return mockOffloader;
          }
        };
    BigQueryAgentAnalyticsPlugin gcsPlugin =
        new BigQueryAgentAnalyticsPlugin(gcsConfig, mockBigQuery, gcsState);

    // Large text (> 32KB default threshold)
    String largeText = "a".repeat(40000);
    Content content = Content.fromParts(Part.fromText(largeText));
    gcsPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    verify(mockOffloader, atLeastOnce()).uploadContent(anyString(), anyString(), anyString());

    Map<String, Object> row = gcsState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    @SuppressWarnings("unchecked") // Test only
    List<JsonNode> contentParts = (List<JsonNode>) row.get("content_parts");
    assertEquals("GCS_REFERENCE", contentParts.get(0).get("storage_mode").asText());
    assertEquals("gs://test-bucket/large.txt", contentParts.get(0).get("uri").asText());
  }

  @Test
  public void logEvent_offloadsToGcs_whenMultimodalContent() throws Exception {
    GcsOffloader mockOffloader = mock(GcsOffloader.class);
    when(mockOffloader.uploadContent(any(byte[].class), anyString(), anyString()))
        .thenReturn(CompletableFuture.completedFuture("gs://test-bucket/image.png"));

    BigQueryLoggerConfig gcsConfig = config.toBuilder().gcsBucketName("test-bucket").build();
    PluginState gcsState =
        new PluginState(gcsConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }

          @Override
          protected GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
            return mockOffloader;
          }
        };
    BigQueryAgentAnalyticsPlugin gcsPlugin =
        new BigQueryAgentAnalyticsPlugin(gcsConfig, mockBigQuery, gcsState);

    Content content = Content.fromParts(Part.fromBytes("test-data".getBytes(UTF_8), "image/png"));
    gcsPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    verify(mockOffloader, atLeastOnce()).uploadContent(any(byte[].class), anyString(), anyString());

    Map<String, Object> row = gcsState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    @SuppressWarnings("unchecked") // Test only
    List<JsonNode> contentParts = (List<JsonNode>) row.get("content_parts");
    assertEquals("GCS_REFERENCE", contentParts.get(0).get("storage_mode").asText());
    assertEquals("gs://test-bucket/image.png", contentParts.get(0).get("uri").asText());
  }

  @Test
  public void logEvent_integrationWithRealGcsOffloader_whenLargeContent() throws Exception {
    Storage mockStorage = mock(Storage.class);

    BigQueryLoggerConfig gcsConfig = config.toBuilder().gcsBucketName("test-bucket").build();
    PluginState gcsState =
        new PluginState(gcsConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }

          @Override
          protected GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
            return new GcsOffloader(
                config.projectId(),
                config.gcsBucketName(),
                Runnable::run, // Use direct executor for synchronous execution
                config.credentials(),
                mockStorage);
          }
        };
    BigQueryAgentAnalyticsPlugin gcsPlugin =
        new BigQueryAgentAnalyticsPlugin(gcsConfig, mockBigQuery, gcsState);

    // Large text (> 32KB default threshold)
    String largeText = "a".repeat(40000);
    Content content = Content.fromParts(Part.fromText(largeText));
    gcsPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();

    verify(mockStorage, atLeastOnce())
        .create(any(BlobInfo.class), any(byte[].class), eq(BlobTargetOption.doesNotExist()));

    Map<String, Object> row = gcsState.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull(row);
    @SuppressWarnings("unchecked") // Test only
    List<JsonNode> contentParts = (List<JsonNode>) row.get("content_parts");
    assertEquals("GCS_REFERENCE", contentParts.get(0).get("storage_mode").asText());
    assertTrue(contentParts.get(0).get("uri").asText().startsWith("gs://test-bucket/"));
  }

  @Test
  public void
      onUserMessageCallback_gcsBucketWithLogMultiModalFalse_keepsLargeTextInlineAndWritesEmptyParts()
          throws Exception {
    BigQueryLoggerConfig gcsConfig =
        config.toBuilder()
            .gcsBucketName("test-bucket")
            .logMultiModalContent(false)
            .maxContentLength(100 * 1024)
            .build();
    GcsOffloader recordingOffloader = mock(GcsOffloader.class);
    when(recordingOffloader.uploadContent(anyString(), anyString(), anyString()))
        .thenReturn(CompletableFuture.completedFuture("gs://test-bucket/large.txt"));
    List<GcsOffloader> builtOffloaders = new ArrayList<>();
    PluginState gcsState =
        new PluginState(gcsConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }

          @Override
          protected GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
            // Runs the real factory; a built offloader is swapped for a recording fake so a
            // regression fails the assertions below without reaching GCS.
            GcsOffloader offloader = super.getGcsOffloader(config);
            if (offloader == null) {
              return null;
            }
            builtOffloaders.add(offloader);
            return recordingOffloader;
          }
        };
    BigQueryAgentAnalyticsPlugin gcsPlugin =
        new BigQueryAgentAnalyticsPlugin(gcsConfig, mockBigQuery, gcsState);
    String largeText = "x".repeat(40 * 1024);

    gcsPlugin
        .onUserMessageCallback(mockInvocationContext, Content.fromParts(Part.fromText(largeText)))
        .test()
        .await()
        .assertResult();
    CompletableFuture.allOf(
            gcsState
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();
    Map<String, Object> row = gcsState.getBatchProcessor("invocation_id").queue.poll();

    assertTrue("No GcsOffloader may be built", builtOffloaders.isEmpty());
    verify(recordingOffloader, never()).uploadContent(anyString(), anyString(), anyString());
    assertNotNull(row);
    assertEquals("USER_MESSAGE_RECEIVED", row.get("event_type"));
    assertEquals(ImmutableList.of(), row.get("content_parts"));
    assertEquals(false, row.get("is_truncated"));
    String textSummary = ((JsonNode) row.get("content")).get("text_summary").asText();
    assertEquals(40 * 1024, textSummary.length());
  }

  @Test
  public void logEvent_parseFailure_writesJsonSentinelAndCountsContentParseFailed()
      throws Exception {
    GcsOffloader throwingOffloader = mock(GcsOffloader.class);
    when(throwingOffloader.uploadContent(any(byte[].class), anyString(), anyString()))
        .thenThrow(new IllegalStateException("boom"));

    List<String> serializedContentValues = new ArrayList<>();
    BigQueryLoggerConfig gcsConfig = config.toBuilder().gcsBucketName("test-bucket").build();
    PluginState gcsState =
        new PluginState(gcsConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }

          @Override
          protected GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
            return throwingOffloader;
          }
        };
    BigQueryAgentAnalyticsPlugin gcsPlugin =
        new BigQueryAgentAnalyticsPlugin(gcsConfig, mockBigQuery, gcsState);
    pluginsToClose.add(gcsPlugin);

    when(mockWriter.append(any(ArrowRecordBatch.class)))
        .thenAnswer(invocation -> {
          ArrowRecordBatch recordedBatch = invocation.getArgument(0);
          Schema schema = BigQuerySchema.getArrowSchema();
          try (VectorSchemaRoot root =
              VectorSchemaRoot.create(
                  schema, gcsState.getBatchProcessor("invocation_id").allocator)) {
            new VectorLoader(root).load(recordedBatch);
            for (int i = 0; i < root.getRowCount(); i++) {
              serializedContentValues.add(root.getVector("content").getObject(i).toString());
            }
          }
          return ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance());
        });

    Content content = Content.fromParts(Part.fromBytes("test-data".getBytes(UTF_8), "image/png"));
    gcsPlugin.onUserMessageCallback(mockInvocationContext, content).blockingSubscribe();
    CompletableFuture.allOf(
            gcsState
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();

    Map<String, Object> row = gcsState.getBatchProcessor("invocation_id").queue.peek();
    assertNotNull(row);
    assertEquals("\"[CONTENT_PARSE_FAILED]\"", row.get("content"));
    assertEquals(ImmutableList.of(), row.get("content_parts"));
    assertEquals(true, row.get("is_truncated"));
    assertEquals(1L, (long) gcsPlugin.getDropStats().get("content_parse_failed"));

    gcsState.getBatchProcessor("invocation_id").flush();
    assertEquals(ImmutableList.of("\"[CONTENT_PARSE_FAILED]\""), serializedContentValues);
    JsonNode parsedContent = JsonFormatter.mapper.readTree(serializedContentValues.get(0));
    assertTrue(parsedContent.isTextual());
    assertEquals("[CONTENT_PARSE_FAILED]", parsedContent.asText());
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

  private Map<String, Map<String, Object>> drainRowsByEventType() {
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();
    Map<String, Map<String, Object>> rowsByType = new HashMap<>();
    Map<String, Object> row;
    while ((row = state.getBatchProcessor("invocation_id").queue.poll()) != null) {
      rowsByType.put((String) row.get("event_type"), row);
    }
    return rowsByType;
  }

  @Test
  public void logEvent_redactsSensitiveKeysAtFinalAttributesBoundary() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .actions(
                EventActions.builder()
                    .stateDelta(
                        ImmutableMap.of(
                            "access_token",
                            "super-secret",
                            "nested",
                            ImmutableMap.of("api_key", "k-123"),
                            "safe",
                            "visible"))
                    .build())
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("STATE_DELTA", row.get("event_type"));
    JsonNode attributes = (JsonNode) row.get("attributes");
    // state_delta enters attributes directly (not via the content formatter); the final
    // output-boundary pass must still redact sensitive keys, including nested ones.
    assertEquals("[REDACTED]", attributes.get("state_delta").get("access_token").asText());
    assertEquals("[REDACTED]", attributes.get("state_delta").get("nested").get("api_key").asText());
    assertEquals("visible", attributes.get("state_delta").get("safe").asText());
  }

  @Test
  public void onEventCallback_hitlFunctionCall_emitsRequestNotCompleted() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .name("adk_request_confirmation")
                                .id("fc-1")
                                .args(ImmutableMap.of("prompt", "approve?"))
                                .build())
                        .build()))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    Map<String, Map<String, Object>> rows = drainRowsByEventType();

    // The synthetic function CALL is the HITL request (the pause side), not a completion.
    assertTrue(
        "Expected HITL_CONFIRMATION_REQUEST, got: " + rows.keySet(),
        rows.containsKey("HITL_CONFIRMATION_REQUEST"));
    assertFalse(rows.containsKey("HITL_CONFIRMATION_REQUEST_COMPLETED"));
  }

  @Test
  public void onEventCallback_longRunningHitlCall_emitsPairedToolPaused() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .longRunningToolIds(ImmutableSet.of("fc-1"))
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .name("adk_request_credential")
                                .id("fc-1")
                                .args(ImmutableMap.of("scope", "email"))
                                .build())
                        .build()))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    Map<String, Map<String, Object>> rows = drainRowsByEventType();

    assertTrue(rows.containsKey("HITL_CREDENTIAL_REQUEST"));
    Map<String, Object> paused = rows.get("TOOL_PAUSED");
    assertNotNull("TOOL_PAUSED row not found, got: " + rows.keySet(), paused);
    JsonNode attributes = (JsonNode) paused.get("attributes");
    assertEquals("hitl_credential", attributes.get("pause_kind").asText());
    assertEquals("fc-1", attributes.get("function_call_id").asText());
  }

  @Test
  public void onEventCallback_longRunningOrdinaryCall_emitsToolPausedWithToolKind()
      throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .longRunningToolIds(ImmutableSet.of("fc-2"))
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .name("my_long_tool")
                                .id("fc-2")
                                .args(ImmutableMap.of("job", "batch-7"))
                                .build())
                        .build()))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    Map<String, Map<String, Object>> rows = drainRowsByEventType();

    Map<String, Object> paused = rows.get("TOOL_PAUSED");
    assertNotNull("TOOL_PAUSED row not found, got: " + rows.keySet(), paused);
    JsonNode attributes = (JsonNode) paused.get("attributes");
    assertEquals("tool", attributes.get("pause_kind").asText());
    assertEquals("fc-2", attributes.get("function_call_id").asText());
    // An ordinary long-running call is not a HITL request.
    assertFalse(rows.keySet().stream().anyMatch(k -> k.startsWith("HITL_")));
  }

  @Test
  public void onUserMessageCallback_hitlFunctionResponse_emitsCompleted() throws Exception {
    Content userMessage =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .name("adk_request_input")
                        .id("fc-3")
                        .response(ImmutableMap.of("value", "user typed this"))
                        .build())
                .build());

    plugin.onUserMessageCallback(mockInvocationContext, userMessage).blockingSubscribe();
    Map<String, Map<String, Object>> rows = drainRowsByEventType();

    assertTrue(rows.containsKey("USER_MESSAGE_RECEIVED"));
    // The resumed HITL input arrives as a FunctionResponse and completes the HITL pair; it must
    // not also emit TOOL_COMPLETED.
    Map<String, Object> completed = rows.get("HITL_INPUT_REQUEST_COMPLETED");
    assertNotNull("Expected HITL_INPUT_REQUEST_COMPLETED, got: " + rows.keySet(), completed);
    assertFalse(rows.containsKey("TOOL_COMPLETED"));
    // The completion carries the pause pair keys so it joins its HITL_*_REQUEST / TOOL_PAUSED
    // rows even when multiple HITL requests share an invocation.
    JsonNode completedAttributes = (JsonNode) completed.get("attributes");
    assertEquals("hitl_input", completedAttributes.get("pause_kind").asText());
    assertEquals("fc-3", completedAttributes.get("function_call_id").asText());
  }

  @Test
  public void onUserMessageCallback_nonHitlFunctionResponse_emitsToolCompletedWithPairKeys()
      throws Exception {
    Content userMessage =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .name("my_long_tool")
                        .id("fc-4")
                        .response(ImmutableMap.of("status", "done"))
                        .build())
                .build());

    plugin.onUserMessageCallback(mockInvocationContext, userMessage).blockingSubscribe();
    Map<String, Map<String, Object>> rows = drainRowsByEventType();

    // A non-HITL FunctionResponse in a user message is the resume side of a paused long-running
    // tool; it emits TOOL_COMPLETED carrying the pause pair keys for the BigQuery join.
    Map<String, Object> completed = rows.get("TOOL_COMPLETED");
    assertNotNull("TOOL_COMPLETED row not found, got: " + rows.keySet(), completed);
    JsonNode attributes = (JsonNode) completed.get("attributes");
    assertEquals("tool", attributes.get("pause_kind").asText());
    assertEquals("fc-4", attributes.get("function_call_id").asText());
    JsonNode content = (JsonNode) completed.get("content");
    assertEquals("my_long_tool", content.get("tool").asText());
    assertNotNull(content.get("result"));
  }

  @Test
  public void onEventCallback_hitlFunctionResponse_completionCarriesPairKeys() throws Exception {
    Event event =
        Event.builder()
            .author("agent_author")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .name("adk_request_confirmation")
                                .id("fc-7")
                                .response(ImmutableMap.of("confirmed", true))
                                .build())
                        .build()))
            .build();

    plugin.onEventCallback(mockInvocationContext, event).blockingSubscribe();
    Map<String, Map<String, Object>> rows = drainRowsByEventType();

    Map<String, Object> completed = rows.get("HITL_CONFIRMATION_REQUEST_COMPLETED");
    assertNotNull(
        "HITL_CONFIRMATION_REQUEST_COMPLETED row not found, got: " + rows.keySet(), completed);
    JsonNode attributes = (JsonNode) completed.get("attributes");
    assertEquals("hitl_confirmation", attributes.get("pause_kind").asText());
    assertEquals("fc-7", attributes.get("function_call_id").asText());
    // Content key parity: both HITL completion producer paths (event and user-message) use
    // "result", matching the Python plugin, so one event type has one queryable content shape.
    JsonNode content = (JsonNode) completed.get("content");
    assertNotNull("content.result must be present on the event path", content.get("result"));
  }

  @Test
  public void concurrentIdLessTools_keepSpanOwnership() throws Exception {
    // The framework materializes an absent function-call ID as "" — two concurrent id-less calls
    // must not collide on it and cross-pop each other's spans.
    BaseTool toolA = mock(BaseTool.class);
    when(toolA.name()).thenReturn("tool_a");
    BaseTool toolB = mock(BaseTool.class);
    when(toolB.name()).thenReturn("tool_b");
    ToolContext contextA = mock(ToolContext.class);
    when(contextA.invocationContext()).thenReturn(mockInvocationContext);
    when(contextA.functionCallId()).thenReturn(Optional.of(""));
    ToolContext contextB = mock(ToolContext.class);
    when(contextB.invocationContext()).thenReturn(mockInvocationContext);
    when(contextB.functionCallId()).thenReturn(Optional.of(""));

    state.getTraceManager("invocation_id").ensureInvocationSpan(mockInvocationContext);
    plugin.beforeToolCallback(toolA, ImmutableMap.of(), contextA).blockingSubscribe();
    plugin.beforeToolCallback(toolB, ImmutableMap.of(), contextB).blockingSubscribe();
    // A completes FIRST even though B's record sits above it.
    plugin
        .afterToolCallback(toolA, ImmutableMap.of(), contextA, ImmutableMap.of())
        .blockingSubscribe();
    plugin
        .afterToolCallback(toolB, ImmutableMap.of(), contextB, ImmutableMap.of())
        .blockingSubscribe();

    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();
    Map<String, String> startingSpanByTool = new HashMap<>();
    Map<String, String> completedSpanByTool = new HashMap<>();
    Map<String, Object> row;
    while ((row = state.getBatchProcessor("invocation_id").queue.poll()) != null) {
      String tool = ((JsonNode) row.get("content")).get("tool").asText();
      if (Objects.equals(row.get("event_type"), "TOOL_STARTING")) {
        startingSpanByTool.put(tool, (String) row.get("span_id"));
      } else if (Objects.equals(row.get("event_type"), "TOOL_COMPLETED")) {
        completedSpanByTool.put(tool, (String) row.get("span_id"));
      }
    }

    // Each tool's completion row references ITS OWN starting span, not the sibling's.
    assertEquals(startingSpanByTool.get("tool_a"), completedSpanByTool.get("tool_a"));
    assertEquals(startingSpanByTool.get("tool_b"), completedSpanByTool.get("tool_b"));
    assertFalse(
        "sibling id-less tools must not share a span",
        startingSpanByTool.get("tool_a").equals(startingSpanByTool.get("tool_b")));
  }

  @Test
  public void logEvent_sessionState_redactedBeforeTruncationFallback() throws Exception {
    // One unserializable session-state value must not stringify the whole state map (which would
    // put the sibling secret beyond the reach of key redaction); state is redacted BEFORE
    // truncation, per leaf.
    Session sessionWithState =
        Session.builder("session_id").appName("test_app").userId("test_user").build();
    when(mockInvocationContext.session()).thenReturn(sessionWithState);
    sessionWithState.state().put("api_key", "super-secret");
    sessionWithState.state().put("bad", new Object());
    sessionWithState.state().put("ok", "visible");

    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    JsonNode stateNode = ((JsonNode) row.get("attributes")).get("session_metadata").get("state");
    assertTrue("session state must remain structured, not stringified", stateNode.isObject());
    assertEquals("[REDACTED]", stateNode.get("api_key").asText());
    assertEquals("[UNSERIALIZABLE]", stateNode.get("bad").asText());
    assertEquals("visible", stateNode.get("ok").asText());
  }

  @Test
  public void publicConstructor_disabledConfig_callbacksAndCloseAreNoOps() throws Exception {
    // No credentials are set: an enabled plugin would resolve ADC and build clients here.
    BigQueryLoggerConfig disabledConfig =
        BigQueryLoggerConfig.builder()
            .enabled(false)
            .projectId("project")
            .datasetId("dataset")
            .build();
    BigQueryAgentAnalyticsPlugin disabledPlugin = new BigQueryAgentAnalyticsPlugin(disabledConfig);
    assertNull(disabledPlugin.getBigQuery());
    assertNull(disabledPlugin.getShutdownHook());
    PluginState disabledState = disabledPlugin.getState();
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    ToolContext toolContext = mock(ToolContext.class);
    when(toolContext.invocationContext()).thenReturn(mockInvocationContext);
    BaseTool tool = mock(BaseTool.class);
    when(tool.name()).thenReturn("test_tool");
    Content message = Content.fromParts(Part.fromText("hello"));
    Event event = Event.builder().author("agent_name").content(message).build();
    RuntimeException error = new RuntimeException("boom");

    disabledPlugin.onUserMessageCallback(mockInvocationContext, message).test().assertResult();
    disabledPlugin.onEventCallback(mockInvocationContext, event).test().assertResult();
    disabledPlugin.beforeRunCallback(mockInvocationContext).test().assertResult();
    disabledPlugin.beforeAgentCallback(fakeAgent, callbackContext).test().assertResult();
    disabledPlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).test().assertResult();
    disabledPlugin
        .afterModelCallback(callbackContext, LlmResponse.builder().build())
        .test()
        .assertResult();
    disabledPlugin
        .onModelErrorCallback(callbackContext, LlmRequest.builder(), error)
        .test()
        .assertResult();
    disabledPlugin.beforeToolCallback(tool, ImmutableMap.of(), toolContext).test().assertResult();
    disabledPlugin
        .afterToolCallback(tool, ImmutableMap.of(), toolContext, ImmutableMap.of())
        .test()
        .assertResult();
    disabledPlugin
        .onToolErrorCallback(tool, ImmutableMap.of(), toolContext, error)
        .test()
        .assertResult();
    disabledPlugin.afterAgentCallback(fakeAgent, callbackContext).test().assertResult();
    // afterRun finalization would drop trace managers, so check for spans before it runs.
    assertTrue(disabledState.getTraceManagers().isEmpty());
    disabledPlugin.afterRunCallback(mockInvocationContext).test().assertResult();

    assertFalse(disabledState.isProcessed("invocation_id"));
    assertTrue(disabledState.getBatchProcessors().isEmpty());
    assertTrue(disabledPlugin.close().blockingAwait(5_000, MILLISECONDS));
  }

  @Test
  public void publicConstructor_enabledConfig_registersShutdownHookUntilClose() throws Exception {
    // A mock's null metrics type would NPE in gax's ClientContext header builder.
    when(config.credentials().getMetricsCredentialType()).thenCallRealMethod();
    BigQueryAgentAnalyticsPlugin enabledPlugin = new BigQueryAgentAnalyticsPlugin(config);
    Thread shutdownHook = enabledPlugin.getShutdownHook();
    assertTrue(enabledPlugin.close().blockingAwait(5_000, MILLISECONDS));

    assertNotNull(enabledPlugin.getBigQuery());
    assertNotNull(shutdownHook);
    // close() deregistered the hook, so removing it again finds nothing.
    assertFalse(Runtime.getRuntime().removeShutdownHook(shutdownHook));
  }

  @Test
  public void onModelErrorCallback_nullErrorMessage_recordsExceptionClassName() throws Exception {
    CallbackContext mockCallbackContext = mock(CallbackContext.class);
    when(mockCallbackContext.invocationContext()).thenReturn(mockInvocationContext);
    state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "llm_request");

    // An explicitly constructed NPE has a null message (helpful NPE text is JVM-raised only).
    plugin
        .onModelErrorCallback(
            mockCallbackContext, mock(LlmRequest.Builder.class), new NullPointerException())
        .blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("LLM_ERROR", row.get("event_type"));
    assertEquals("java.lang.NullPointerException", row.get("error_message"));
  }

  @Test
  public void onToolErrorCallback_nullErrorMessage_recordsExceptionClassName() throws Exception {
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);
    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("failing_tool");

    plugin
        .onToolErrorCallback(
            mockTool, ImmutableMap.of(), mockToolContext, new NullPointerException())
        .blockingSubscribe();

    Map<String, Object> errorRow = drainRowsByEventType().get("TOOL_ERROR");
    assertNotNull("TOOL_ERROR row not found", errorRow);
    assertEquals("java.lang.NullPointerException", errorRow.get("error_message"));
  }

  @Test
  public void onToolErrorCallback_emptyErrorMessage_recordsExceptionClassName() throws Exception {
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);
    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("failing_tool");

    plugin
        .onToolErrorCallback(
            mockTool, ImmutableMap.of(), mockToolContext, new IllegalStateException(""))
        .blockingSubscribe();

    Map<String, Object> errorRow = drainRowsByEventType().get("TOOL_ERROR");
    assertNotNull("TOOL_ERROR row not found", errorRow);
    assertEquals("java.lang.IllegalStateException", errorRow.get("error_message"));
  }

  @Test
  public void onModelErrorCallback_emptyErrorMessage_recordsExceptionClassName() throws Exception {
    CallbackContext mockCallbackContext = mock(CallbackContext.class);
    when(mockCallbackContext.invocationContext()).thenReturn(mockInvocationContext);
    state.getTraceManager("invocation_id").pushSpan(mockInvocationContext, "llm_request");

    plugin
        .onModelErrorCallback(
            mockCallbackContext, mock(LlmRequest.Builder.class), new IllegalStateException(""))
        .blockingSubscribe();

    Map<String, Object> row = state.getBatchProcessor("invocation_id").queue.poll();
    assertNotNull("Row not found in queue", row);
    assertEquals("LLM_ERROR", row.get("event_type"));
    assertEquals("java.lang.IllegalStateException", row.get("error_message"));
  }

  @Test
  public void afterAgentCallback_processedInvocation_doesNotRecreateTraceManager() {
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    // Finalization marks the invocation processed and removes its trace manager.
    state.markProcessed("invocation_id");

    plugin.afterAgentCallback(fakeAgent, callbackContext).test().assertResult();

    assertTrue(state.getTraceManagers().isEmpty());
  }

  @Test
  public void afterAgentCallback_alreadyProcessed_skipsSpanPopAndLogging() throws Exception {
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);

    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .blockingSubscribe();
    plugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    state.getBatchProcessor("invocation_id").queue.clear();
    String agentSpanId =
        state
            .getTraceManager("invocation_id")
            .getCurrentSpanAndParent(mockInvocationContext)
            .spanId()
            .orElseThrow();
    state.markProcessed("invocation_id");

    plugin.afterAgentCallback(fakeAgent, callbackContext).test().assertResult();

    assertTrue(state.getBatchProcessor("invocation_id").queue.isEmpty());
    assertEquals(
        agentSpanId,
        state
            .getTraceManager("invocation_id")
            .getCurrentSpanAndParent(mockInvocationContext)
            .spanId()
            .orElseThrow());
  }

  @Test
  public void onUserMessageCallback_tableCheckErrorWithoutMessage_stillCompletes()
      throws Exception {
    when(mockBigQuery.getTable(any(TableId.class))).thenThrow(new BigQueryException(500, null));

    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .test()
        .assertResult();

    verify(mockBigQuery).getTable(any(TableId.class));
  }

  @Test
  public void onUserMessageCallback_withoutBigQueryClient_skipsTableSetupAndQueuesRow()
      throws Exception {
    BigQueryAgentAnalyticsPlugin pluginWithoutClient =
        new BigQueryAgentAnalyticsPlugin(config, /* bigQuery= */ null, state);
    Logger logger = Logger.getLogger(BigQueryAgentAnalyticsPlugin.class.getName());
    Handler logHandler = mock(Handler.class);
    logger.addHandler(logHandler);
    try {
      pluginWithoutClient
          .onUserMessageCallback(mockInvocationContext, Content.fromParts(Part.fromText("hi")))
          .test()
          .assertResult();
    } finally {
      logger.removeHandler(logHandler);
    }

    assertNotNull(drainRowsByEventType().get("USER_MESSAGE_RECEIVED"));
    // A table check against the missing client would log a WARNING on every event.
    verify(logHandler, never())
        .publish(argThat(record -> record.getLevel().intValue() >= Level.WARNING.intValue()));
  }

  @Test
  public void liveCallbackSequence_multipleInputsAndPartialChunks_unwindsAllSpans()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.runConfig())
        .thenReturn(RunConfig.builder().streamingMode(RunConfig.StreamingMode.BIDI).build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-live-req-1", "evt-live-req-2");
    Content chunk = Content.fromParts(Part.fromText("Hel"));

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    // A live run screens each typed input, so a second request can start before any answer.
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    livePlugin
        .afterModelCallback(
            callbackContext, LlmResponse.builder().content(chunk).partial(true).build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder().author("agent_name").content(chunk).partial(true).build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("Hello")))
                .build())
        .blockingSubscribe();
    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    String invocationSpanId = (String) onlyRow(rows, "INVOCATION_STARTING").get("span_id");
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    ImmutableList<Map<String, Object>> llmRequests = rowsOfType(rows, "LLM_REQUEST");
    assertEquals(2, llmRequests.size());
    // The first request never got a final response, so it must not parent the second one.
    assertEquals(agentSpanId, llmRequests.get(1).get("parent_span_id"));
    Map<String, Object> llmResponse = onlyRow(rows, "LLM_RESPONSE");
    assertEquals(llmRequests.get(1).get("span_id"), llmResponse.get("span_id"));
    assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
    Map<String, Object> agentResponse = onlyRow(rows, "AGENT_RESPONSE");
    assertEquals(agentSpanId, agentResponse.get("span_id"));
    assertEquals(invocationSpanId, agentResponse.get("parent_span_id"));
    Map<String, Object> agentCompleted = onlyRow(rows, "AGENT_COMPLETED");
    assertClosedSpan(agentCompleted, agentSpanId);
    assertEquals(invocationSpanId, agentCompleted.get("parent_span_id"));
    Map<String, Object> invocationCompleted = onlyRow(rows, "INVOCATION_COMPLETED");
    assertClosedSpan(invocationCompleted, invocationSpanId);
    assertNull(invocationCompleted.get("parent_span_id"));
  }

  @Test
  public void liveCallbackSequence_finishedInputTranscription_keepsLlmRequestSpanOpen()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.runConfig())
        .thenReturn(RunConfig.builder().streamingMode(RunConfig.StreamingMode.BIDI).build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-spoken-screen");
    Content chunk = Content.fromParts(Part.fromText("Hel"));

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    // Finished input transcription arrives as a non-partial event after spoken-input screening.
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-input-transcription")
                .author("user")
                .inputTranscription(Transcription.builder().text("hi").finished(true).build())
                .build())
        .blockingSubscribe();
    livePlugin
        .afterModelCallback(
            callbackContext, LlmResponse.builder().content(chunk).partial(true).build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-output")
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("Hello")))
                .build())
        .blockingSubscribe();
    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    String llmSpanId = (String) onlyRow(rows, "LLM_REQUEST").get("span_id");
    Map<String, Object> llmResponse = onlyRow(rows, "LLM_RESPONSE");
    assertEquals(llmSpanId, llmResponse.get("span_id"));
    assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
    assertEquals(agentSpanId, onlyRow(rows, "AGENT_RESPONSE").get("span_id"));
    assertClosedSpan(onlyRow(rows, "AGENT_COMPLETED"), agentSpanId);
  }

  @Test
  public void liveCallbackSequence_audioChunksAndCallbackWrites_keepsLlmRequestSpanOpen()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-live-audio-req");

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    TraceManager traceManager = livePlugin.getState().getTraceManager("invocation_id");
    String llmSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();

    // Mid-turn state deltas, audio chunks, and usage updates keep the llm_request span open.
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-delta")
                .author("agent_name")
                .actions(EventActions.builder().stateDelta(ImmutableMap.of("k", "v")).build())
                .build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-audio")
                .author("agent_name")
                .content(Content.fromParts(Part.fromBytes(new byte[] {1, 2, 3}, "audio/pcm")))
                .partial(false)
                .turnComplete(false)
                .build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-usage")
                .author("agent_name")
                .usageMetadata(
                    GenerateContentResponseUsageMetadata.builder().totalTokenCount(7).build())
                .partial(false)
                .build())
        .blockingSubscribe();
    assertEquals(llmSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    livePlugin
        .afterModelCallback(
            callbackContext,
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("Hi")))
                .partial(true)
                .build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder().id("evt-turn-done").author("agent_name").turnComplete(true).build())
        .blockingSubscribe();
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    Map<String, Object> llmResponse = onlyRow(rows, "LLM_RESPONSE");
    assertEquals(llmSpanId, llmResponse.get("span_id"));
    assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
    assertClosedSpan(onlyRow(rows, "AGENT_COMPLETED"), agentSpanId);
    assertClosedSpan(
        onlyRow(rows, "INVOCATION_COMPLETED"),
        (String) onlyRow(rows, "INVOCATION_STARTING").get("span_id"));
  }

  @Test
  public void liveCallbackSequence_defaultRunConfigFinalTextEvent_closesLlmRequestOnTurnComplete()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    // Standard Runner.runLive calls default RunConfig.streamingMode() to NONE.
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-live-screen");

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-live-text-reply")
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("All set.")))
                .build())
        .blockingSubscribe();
    // A non-partial text event may be a mid-turn flush, so only the turn_complete closes the span.
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder().id("evt-live-done").author("agent_name").turnComplete(true).build())
        .blockingSubscribe();
    String invocationSpanId = (String) onlyRow(rows, "INVOCATION_STARTING").get("span_id");
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    assertEquals(
        agentSpanId,
        livePlugin
            .getState()
            .getTraceManager("invocation_id")
            .getCurrentSpanId(mockInvocationContext)
            .orElse(null));
    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    Map<String, Object> agentResponse = onlyRow(rows, "AGENT_RESPONSE");
    assertEquals(agentSpanId, agentResponse.get("span_id"));
    assertEquals(invocationSpanId, agentResponse.get("parent_span_id"));
    assertClosedSpan(onlyRow(rows, "AGENT_COMPLETED"), agentSpanId);
    assertClosedSpan(onlyRow(rows, "INVOCATION_COMPLETED"), invocationSpanId);
  }

  @Test
  public void onEventCallback_nonLiveUnmatchedEventId_preservesNextStepLlmRequestSpan()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin seqPlugin = newRowRecordingPlugin(rows);
    CallbackContext step1Context = mock(CallbackContext.class);
    when(step1Context.invocationContext()).thenReturn(mockInvocationContext);
    when(step1Context.eventId()).thenReturn("evt-step-1");
    CallbackContext step2Context = mock(CallbackContext.class);
    when(step2Context.invocationContext()).thenReturn(mockInvocationContext);
    when(step2Context.eventId()).thenReturn("evt-step-2");

    seqPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    seqPlugin.beforeAgentCallback(fakeAgent, step1Context).blockingSubscribe();
    seqPlugin.beforeModelCallback(step1Context, LlmRequest.builder()).blockingSubscribe();
    seqPlugin
        .afterModelCallback(
            step1Context,
            LlmResponse.builder().content(Content.fromParts(Part.fromText("step 1"))).build())
        .blockingSubscribe();
    // Step 1's final response closes its own span before step 2 opens the next one.
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    assertEquals(
        agentSpanId,
        seqPlugin
            .getState()
            .getTraceManager("invocation_id")
            .getCurrentSpanId(mockInvocationContext)
            .orElse(null));
    // Simulate step 2 starting as soon as step 1 persists, before onEventCallback runs for step 1.
    seqPlugin.beforeModelCallback(step2Context, LlmRequest.builder()).blockingSubscribe();
    seqPlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-step-1")
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("step 1")))
                .build())
        .blockingSubscribe();
    seqPlugin
        .afterModelCallback(
            step2Context,
            LlmResponse.builder().content(Content.fromParts(Part.fromText("step 2"))).build())
        .blockingSubscribe();
    seqPlugin.afterAgentCallback(fakeAgent, step2Context).blockingSubscribe();
    seqPlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    ImmutableList<Map<String, Object>> llmRequests = rowsOfType(rows, "LLM_REQUEST");
    ImmutableList<Map<String, Object>> llmResponses = rowsOfType(rows, "LLM_RESPONSE");
    assertEquals(2, llmRequests.size());
    assertEquals(2, llmResponses.size());
    assertEquals(llmRequests.get(1).get("span_id"), llmResponses.get(1).get("span_id"));
    assertEquals(agentSpanId, llmResponses.get(1).get("parent_span_id"));
  }

  @Test
  public void onEventCallback_branchedShortCircuitedEvent_popsEventBranchSpan() throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin branchedPlugin = newRowRecordingPlugin(rows);
    InvocationContext branchedCtx = mock(InvocationContext.class);
    when(branchedCtx.session()).thenReturn(defaultSession);
    when(branchedCtx.invocationId()).thenReturn("invocation_id");
    FakeAgent subAgent = new FakeAgent("subA");
    when(branchedCtx.agent()).thenReturn(subAgent);
    when(branchedCtx.callbackContextData()).thenReturn(new ConcurrentHashMap<>());
    when(branchedCtx.userId()).thenReturn("user_id");
    when(branchedCtx.branch()).thenReturn(Optional.of("par.subA"));
    CallbackContext subCallbackContext = mock(CallbackContext.class);
    when(subCallbackContext.invocationContext()).thenReturn(branchedCtx);
    when(subCallbackContext.eventId()).thenReturn("evt-sub-short");

    branchedPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    branchedPlugin.beforeAgentCallback(subAgent, subCallbackContext).blockingSubscribe();
    branchedPlugin
        .beforeModelCallback(subCallbackContext, LlmRequest.builder())
        .blockingSubscribe();
    // Runner.processEvent invokes onEventCallback with the root context while event carries branch.
    branchedPlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-sub-short")
                .author("subA")
                .branch("par.subA")
                .content(Content.fromParts(Part.fromText("cached branch reply")))
                .build())
        .blockingSubscribe();

    String subAgentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    assertEquals(
        subAgentSpanId,
        branchedPlugin
            .getState()
            .getTraceManager("invocation_id")
            .getCurrentSpanId(branchedCtx)
            .orElse(null));
    branchedPlugin.afterAgentCallback(subAgent, subCallbackContext).blockingSubscribe();
    branchedPlugin.afterRunCallback(mockInvocationContext).blockingAwait();
    assertClosedSpan(onlyRow(rows, "AGENT_COMPLETED"), subAgentSpanId);
  }

  @Test
  public void liveCallbackSequence_closedBeforeFinishedTurn_unwindsOpenLlmSpan() throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.runConfig())
        .thenReturn(RunConfig.builder().streamingMode(RunConfig.StreamingMode.BIDI).build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    LlmResponse chunk =
        LlmResponse.builder()
            .content(Content.fromParts(Part.fromText("Hel")))
            .partial(true)
            .build();

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    livePlugin.afterModelCallback(callbackContext, chunk).blockingSubscribe();
    // Simulate closing the run mid-turn before any final model response arrives.
    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    String invocationSpanId = (String) onlyRow(rows, "INVOCATION_STARTING").get("span_id");
    Map<String, Object> agentCompleted = onlyRow(rows, "AGENT_COMPLETED");
    assertClosedSpan(agentCompleted, (String) onlyRow(rows, "AGENT_STARTING").get("span_id"));
    assertEquals(invocationSpanId, agentCompleted.get("parent_span_id"));
    assertClosedSpan(onlyRow(rows, "INVOCATION_COMPLETED"), invocationSpanId);
  }

  @Test
  public void liveCallbackSequence_cancelledStreamSkippingAfterAgent_unwindsToInvocationSpan()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.runConfig())
        .thenReturn(RunConfig.builder().streamingMode(RunConfig.StreamingMode.BIDI).build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    // Simulate ending an invocation after beforeModelCallback without running afterAgentCallback.
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    Map<String, Object> invocationCompleted = onlyRow(rows, "INVOCATION_COMPLETED");
    assertClosedSpan(
        invocationCompleted, (String) onlyRow(rows, "INVOCATION_STARTING").get("span_id"));
    assertNull(invocationCompleted.get("parent_span_id"));
  }

  @Test
  public void onEventCallback_partialEvent_keepsLlmRequestSpanOpen() throws Exception {
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-partial");
    plugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    plugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    TraceManager traceManager = state.getTraceManager("invocation_id");
    String llmSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();

    plugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-partial")
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("Hel")))
                .partial(true)
                .build())
        .blockingSubscribe();

    // A streamed chunk does not end the model call, which still records time to first token.
    assertEquals(llmSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
  }

  @Test
  public void liveCallbackSequence_nonPartialThoughtOnlyEvent_keepsLlmRequestSpanOpen()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.runConfig())
        .thenReturn(RunConfig.builder().streamingMode(RunConfig.StreamingMode.BIDI).build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-live-thought");

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    // Thinking models flush a non-partial thought block before emitting the visible answer.
    Content thoughtOnly =
        Content.fromParts(Part.builder().text("reasoning step").thought(true).build());
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder().author("agent_name").content(thoughtOnly).build())
        .blockingSubscribe();
    livePlugin
        .afterModelCallback(
            callbackContext,
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("Hel")))
                .partial(true)
                .build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("Hello")))
                .turnComplete(true)
                .build())
        .blockingSubscribe();
    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    String llmSpanId = (String) onlyRow(rows, "LLM_REQUEST").get("span_id");
    Map<String, Object> llmResponse = onlyRow(rows, "LLM_RESPONSE");
    assertEquals(llmSpanId, llmResponse.get("span_id"));
    assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
    assertClosedSpan(onlyRow(rows, "AGENT_COMPLETED"), agentSpanId);
  }

  @Test
  public void beforeToolCallback_openLlmRequestSpan_closesLlmRequestAndParentsToolToAgent()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-short-tool");
    BaseTool tool = mock(BaseTool.class);
    when(tool.name()).thenReturn("lookup");
    ToolContext toolContext = mock(ToolContext.class);
    when(toolContext.invocationContext()).thenReturn(mockInvocationContext);
    when(toolContext.functionCallId()).thenReturn(Optional.of("fc-1"));

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    // Simulate async session persistence running beforeToolCallback before onEventCallback.
    livePlugin.beforeToolCallback(tool, ImmutableMap.of(), toolContext).blockingSubscribe();
    livePlugin
        .afterToolCallback(tool, ImmutableMap.of(), toolContext, ImmutableMap.of("ok", true))
        .blockingSubscribe();
    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    Map<String, Object> toolStarting = onlyRow(rows, "TOOL_STARTING");
    assertEquals(agentSpanId, toolStarting.get("parent_span_id"));
    assertClosedSpan(onlyRow(rows, "TOOL_COMPLETED"), (String) toolStarting.get("span_id"));
    assertClosedSpan(onlyRow(rows, "AGENT_COMPLETED"), agentSpanId);
  }

  @Test
  public void liveOnEventCallback_closingSignals_closeLlmRequestSpan() throws Exception {
    ImmutableList<Event> closingEvents =
        ImmutableList.of(
            Event.builder().author("agent_name").interrupted(true).build(),
            Event.builder()
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("Interrupted partial")))
                .interrupted(true)
                .build(),
            Event.builder()
                .author("agent_name")
                .errorCode(new FinishReason(FinishReason.Known.SAFETY))
                .build());
    when(mockInvocationContext.runConfig())
        .thenReturn(RunConfig.builder().streamingMode(RunConfig.StreamingMode.BIDI).build());

    for (Event closingEvent : closingEvents) {
      List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
      BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
      CallbackContext callbackContext = mock(CallbackContext.class);
      when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
      when(callbackContext.eventId()).thenReturn("evt-live-close");

      livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
      livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
      livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
      if (closingEvent.interrupted().orElse(false) && closingEvent.content().isEmpty()) {
        // Ordered audio output alone marks output observed so bare interrupted closes the span.
        livePlugin
            .onEventCallback(
                mockInvocationContext,
                Event.builder()
                    .author("agent_name")
                    .content(Content.fromParts(Part.fromBytes(new byte[] {1, 2}, "audio/pcm")))
                    .build())
            .blockingSubscribe();
      }
      livePlugin.onEventCallback(mockInvocationContext, closingEvent).blockingSubscribe();

      String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
      assertEquals(
          agentSpanId,
          livePlugin
              .getState()
              .getTraceManager("invocation_id")
              .getCurrentSpanId(mockInvocationContext)
              .orElse(null));
    }

    // Bare interrupted before output, FunctionCall, transcription, and unknown errors stay open.
    ImmutableList<Event> nonClosingEvents =
        ImmutableList.of(
            Event.builder().author("agent_name").interrupted(true).build(),
            Event.builder()
                .author("agent_name")
                .content(
                    Content.fromParts(
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder().id("fc-live").name("lookup").build())
                            .build()))
                .build(),
            Event.builder()
                .author("agent_name")
                .outputTranscription(Transcription.builder().text("done").finished(true).build())
                .build(),
            Event.builder()
                .author("agent_name")
                .errorCode(new FinishReason("Unknown server message."))
                .build());
    for (Event nonClosingEvent : nonClosingEvents) {
      List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
      BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
      CallbackContext callbackContext = mock(CallbackContext.class);
      when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
      when(callbackContext.eventId()).thenReturn("evt-live-keep-open");

      livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
      livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
      livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
      String llmSpanId = (String) onlyRow(rows, "LLM_REQUEST").get("span_id");
      if (nonClosingEvent.interrupted().orElse(false)) {
        // Receive-thread output and user-authored events do not mark ordered model output.
        livePlugin.afterModelCallback(callbackContext, spokenChunk("Raced")).blockingSubscribe();
        livePlugin
            .onEventCallback(
                mockInvocationContext,
                Event.builder()
                    .author("user")
                    .content(Content.fromParts(Part.fromText("typed input")))
                    .build())
            .blockingSubscribe();
      }
      livePlugin.onEventCallback(mockInvocationContext, nonClosingEvent).blockingSubscribe();
      if (!nonClosingEvent.functionCalls().isEmpty()) {
        // A lagging FunctionCall must not mark ordered output so a bare interrupted keeps it open.
        livePlugin
            .onEventCallback(
                mockInvocationContext,
                Event.builder().author("agent_name").interrupted(true).build())
            .blockingSubscribe();
      }

      assertEquals(
          llmSpanId,
          livePlugin
              .getState()
              .getTraceManager("invocation_id")
              .getCurrentSpanId(mockInvocationContext)
              .orElse(null));
    }
  }

  @Test
  public void beforeAgentCallback_openLlmRequestSpan_closesLlmRequestAndParentsAgentToCaller()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin transferPlugin = newRowRecordingPlugin(rows);
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-transfer");
    BaseAgent worker = new FakeAgent("worker");

    transferPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    transferPlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    transferPlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    // Simulate async transfer starting the next agent before onEventCallback closes llm_request.
    transferPlugin.beforeAgentCallback(worker, callbackContext).blockingSubscribe();
    transferPlugin.afterAgentCallback(worker, callbackContext).blockingSubscribe();
    transferPlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    transferPlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    ImmutableList<Map<String, Object>> agentStartings = rowsOfType(rows, "AGENT_STARTING");
    assertEquals(2, agentStartings.size());
    assertEquals(agentStartings.get(0).get("span_id"), agentStartings.get(1).get("parent_span_id"));
    ImmutableList<Map<String, Object>> agentCompleteds = rowsOfType(rows, "AGENT_COMPLETED");
    assertEquals(2, agentCompleteds.size());
    assertClosedSpan(agentCompleteds.get(0), (String) agentStartings.get(1).get("span_id"));
    assertClosedSpan(agentCompleteds.get(1), (String) agentStartings.get(0).get("span_id"));
  }

  @Test
  public void liveOnEventCallback_functionResponse_reopensLlmRequestUnlessConnectionEnds()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-live-tool-turn");
    BaseTool tool = mock(BaseTool.class);
    when(tool.name()).thenReturn("lookup_weather");
    ToolContext toolContext = mock(ToolContext.class);
    when(toolContext.invocationContext()).thenReturn(mockInvocationContext);
    when(toolContext.functionCallId()).thenReturn(Optional.of("fc-weather"));

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    String initialLlmSpanId = (String) onlyRow(rows, "LLM_REQUEST").get("span_id");
    livePlugin.beforeToolCallback(tool, ImmutableMap.of(), toolContext).blockingSubscribe();
    livePlugin
        .afterToolCallback(tool, ImmutableMap.of(), toolContext, ImmutableMap.of("temp_f", 72))
        .blockingSubscribe();

    // Live FunctionResponse logs its state delta on the agent span, then reopens llm_request.
    Event ordinaryToolResponse =
        Event.builder()
            .id("evt-fr-weather")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("fc-weather")
                                .name("lookup_weather")
                                .response(ImmutableMap.of("temp_f", 72))
                                .build())
                        .build()))
            .actions(EventActions.builder().stateDelta(ImmutableMap.of("temp_f", 72)).build())
            .build();
    livePlugin.onEventCallback(mockInvocationContext, ordinaryToolResponse).blockingSubscribe();

    TraceManager traceManager = livePlugin.getState().getTraceManager("invocation_id");
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    String reopenedLlmSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();
    assertNotEquals(agentSpanId, reopenedLlmSpanId);
    assertNotEquals(initialLlmSpanId, reopenedLlmSpanId);
    assertEquals(agentSpanId, onlyRow(rows, "STATE_DELTA").get("span_id"));

    livePlugin
        .afterModelCallback(
            callbackContext,
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("72F")))
                .partial(true)
                .build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-post-tool-done")
                .author("agent_name")
                .turnComplete(true)
                .build())
        .blockingSubscribe();
    assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    Map<String, Object> llmResponse = onlyRow(rows, "LLM_RESPONSE");
    assertEquals(reopenedLlmSpanId, llmResponse.get("span_id"));
    assertEquals(agentSpanId, llmResponse.get("parent_span_id"));

    // Connection-ending FunctionResponses (transfer, task_completed) must not reopen.
    ImmutableList<Event> connectionEndingResponses =
        ImmutableList.of(
            Event.builder()
                .id("evt-fr-transfer")
                .author("agent_name")
                .content(
                    Content.fromParts(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id("fc-transfer")
                                    .name("transfer_to_agent")
                                    .response(ImmutableMap.of())
                                    .build())
                            .build()))
                .actions(EventActions.builder().transferToAgent("worker").build())
                .build(),
            Event.builder()
                .id("evt-fr-task-done")
                .author("agent_name")
                .content(
                    Content.fromParts(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id("fc-task")
                                    .name("task_completed")
                                    .response(ImmutableMap.of())
                                    .build())
                            .build()))
                .build());
    for (Event endingResponse : connectionEndingResponses) {
      livePlugin.onEventCallback(mockInvocationContext, endingResponse).blockingSubscribe();
      assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
    }

    livePlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.afterRunCallback(mockInvocationContext).blockingAwait();
    assertClosedSpan(onlyRow(rows, "AGENT_COMPLETED"), agentSpanId);
  }

  @Test
  public void
      liveCallbackSequence_afterInterruptedWithoutTurnComplete_replacementTurnClosesBeforeAgentResponse()
          throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-turn-1", "evt-turn-2");

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    livePlugin
        .afterModelCallback(
            callbackContext,
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("Partial reply")))
                .partial(true)
                .build())
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-turn-1-partial")
                .author("agent_name")
                .outputTranscription(
                    Transcription.builder().text("Partial reply").finished(false).build())
                .partial(true)
                .build())
        .blockingSubscribe();
    // Turn 1 ends with interrupted=true and no trailing turnComplete.
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder().id("evt-turn-1-int").author("agent_name").interrupted(true).build())
        .blockingSubscribe();
    // Turn 2 ends in a single replacement event carrying content + turnComplete=true.
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-turn-2-replacement")
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("Blocked replacement")))
                .turnComplete(true)
                .build())
        .blockingSubscribe();

    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    assertEquals(
        agentSpanId,
        livePlugin
            .getState()
            .getTraceManager("invocation_id")
            .getCurrentSpanId(mockInvocationContext)
            .orElse(null));
    assertEquals(agentSpanId, onlyRow(rows, "AGENT_RESPONSE").get("span_id"));
  }

  @Test
  public void onEventCallback_nonLiveFunctionResponse_keepsNullCallbackEventIdLlmRequestOpen()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin seqPlugin = newRowRecordingPlugin(rows);
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn(null);

    seqPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    seqPlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    seqPlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    TraceManager traceManager = seqPlugin.getState().getTraceManager("invocation_id");
    String llmSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();

    Event functionResponseEvent =
        Event.builder()
            .id("evt-fr")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("fc-1")
                                .name("lookup")
                                .response(ImmutableMap.of("ok", true))
                                .build())
                        .build()))
            .build();
    seqPlugin.onEventCallback(mockInvocationContext, functionResponseEvent).blockingSubscribe();

    assertEquals(llmSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
  }

  @Test
  public void onModelErrorCallback_withRunningAsyncTool_parentsErrorToAgent() throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin errPlugin = newRowRecordingPlugin(rows);
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-model-err");
    BaseTool tool = mock(BaseTool.class);
    when(tool.name()).thenReturn("async_tool");
    ToolContext toolContext = mock(ToolContext.class);
    when(toolContext.invocationContext()).thenReturn(mockInvocationContext);
    when(toolContext.functionCallId()).thenReturn(Optional.of("fc-async"));

    errPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    errPlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    errPlugin.beforeToolCallback(tool, ImmutableMap.of(), toolContext).blockingSubscribe();
    errPlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    errPlugin
        .onModelErrorCallback(
            callbackContext, LlmRequest.builder(), new IllegalStateException("model boom"))
        .blockingSubscribe();
    errPlugin
        .afterToolCallback(tool, ImmutableMap.of(), toolContext, ImmutableMap.of("done", true))
        .blockingSubscribe();
    errPlugin.afterAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    errPlugin.afterRunCallback(mockInvocationContext).blockingAwait();

    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    Map<String, Object> llmError = onlyRow(rows, "LLM_ERROR");
    assertEquals(onlyRow(rows, "LLM_REQUEST").get("span_id"), llmError.get("span_id"));
    assertEquals(agentSpanId, llmError.get("parent_span_id"));
  }

  @Test
  public void liveOnEventCallback_mixedFunctionResponseAndText_doesNotReopenLlmRequestSpan()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    TraceManager traceManager = livePlugin.getState().getTraceManager("invocation_id");
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");

    Event mixedEvent =
        Event.builder()
            .id("evt-mixed-fr")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("fc-1")
                                .name("lookup")
                                .response(ImmutableMap.of("ok", true))
                                .build())
                        .build(),
                    Part.fromText("extra text")))
            .build();
    livePlugin.onEventCallback(mockInvocationContext, mixedEvent).blockingSubscribe();
    // Mixed FunctionResponse + text uses beforeModelCallback, so do not reopen llm_request.
    assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    Event pureFunctionResponse =
        Event.builder()
            .id("evt-pure-fr")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("fc-2")
                                .name("lookup")
                                .response(ImmutableMap.of("ok", true))
                                .build())
                        .build()))
            .build();
    livePlugin.onEventCallback(mockInvocationContext, pureFunctionResponse).blockingSubscribe();
    assertNotEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
  }

  @Test
  public void liveCallbackSequence_midTurnTextFlush_keepsLlmRequestSpanOpenUntilTurnComplete()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    AtomicLong clockMillis = new AtomicLong(100L);
    when(mockInvocationContext.now())
        .thenAnswer(invocation -> Instant.ofEpochMilli(clockMillis.get()));
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-turn-1");

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    TraceManager traceManager = livePlugin.getState().getTraceManager("invocation_id");
    String llmSpanId = (String) onlyRow(rows, "LLM_REQUEST").get("span_id");
    clockMillis.set(150L);
    livePlugin.afterModelCallback(callbackContext, spokenChunk("Let me")).blockingSubscribe();
    // The connection re-emits streamed text in full when the model switches part kinds mid-turn.
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .id("evt-text-flush")
                .author("agent_name")
                .content(Content.fromParts(Part.fromText("Let me check.")))
                .build())
        .blockingSubscribe();
    assertEquals(llmSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    clockMillis.set(200L);
    livePlugin.afterModelCallback(callbackContext, spokenChunk("It is sunny")).blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder().id("evt-turn-1-done").author("agent_name").turnComplete(true).build())
        .blockingSubscribe();
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    ImmutableList<Map<String, Object>> llmResponses = rowsOfType(rows, "LLM_RESPONSE");
    assertEquals(2, llmResponses.size());
    assertEquals(llmSpanId, llmResponses.get(0).get("span_id"));
    assertEquals(llmSpanId, llmResponses.get(1).get("span_id"));
    // The chunk after the flush still measures from the request start and the first chunk.
    JsonNode latencyAfterFlush = (JsonNode) llmResponses.get(1).get("latency_ms");
    assertEquals(100L, latencyAfterFlush.get("total_ms").asLong());
    assertEquals(50L, latencyAfterFlush.get("time_to_first_token_ms").asLong());
  }

  @Test
  public void afterModelCallback_livePartialAndSyntheticResponses_logAtomicSpanAndLatency()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    AtomicLong clockMillis = new AtomicLong(100L);
    when(mockInvocationContext.now())
        .thenAnswer(invocation -> Instant.ofEpochMilli(clockMillis.get()));
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-live-1");

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    String reqSpanId = (String) onlyRow(rows, "LLM_REQUEST").get("span_id");

    clockMillis.set(140L);
    livePlugin.afterModelCallback(callbackContext, spokenChunk("First")).blockingSubscribe();
    clockMillis.set(210L);
    livePlugin.afterModelCallback(callbackContext, spokenChunk("Second")).blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder().id("evt-live-done").author("agent_name").turnComplete(true).build())
        .blockingSubscribe();
    // Output with no open llm_request opens a synthetic span and omits distorted latency.
    clockMillis.set(300L);
    livePlugin.afterModelCallback(callbackContext, spokenChunk("Synthetic")).blockingSubscribe();

    ImmutableList<Map<String, Object>> llmResponses = rowsOfType(rows, "LLM_RESPONSE");
    assertEquals(3, llmResponses.size());
    assertEquals(reqSpanId, llmResponses.get(0).get("span_id"));
    assertEquals(agentSpanId, llmResponses.get(0).get("parent_span_id"));
    JsonNode firstLatency = (JsonNode) llmResponses.get(0).get("latency_ms");
    assertEquals(40L, firstLatency.get("total_ms").asLong());
    assertEquals(40L, firstLatency.get("time_to_first_token_ms").asLong());
    JsonNode secondLatency = (JsonNode) llmResponses.get(1).get("latency_ms");
    assertEquals(110L, secondLatency.get("total_ms").asLong());
    assertEquals(40L, secondLatency.get("time_to_first_token_ms").asLong());
    assertNotEquals(reqSpanId, llmResponses.get(2).get("span_id"));
    assertEquals(agentSpanId, llmResponses.get(2).get("parent_span_id"));
    assertNull(llmResponses.get(2).get("latency_ms"));
  }

  @Test
  public void afterModelCallback_zeroElapsedTime_emitsZeroTotalMsAndTtft() throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin fastPlugin = newRowRecordingPlugin(rows);
    // A coarse clock can report the request and its response at the same instant.
    when(mockInvocationContext.now()).thenReturn(Instant.ofEpochMilli(100L));
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-instant");

    fastPlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    fastPlugin
        .afterModelCallback(
            callbackContext,
            LlmResponse.builder().content(Content.fromParts(Part.fromText("done"))).build())
        .blockingSubscribe();

    JsonNode latency = (JsonNode) onlyRow(rows, "LLM_RESPONSE").get("latency_ms");
    assertNotNull("latency_ms should be recorded", latency);
    assertTrue("latency_ms should contain total_ms", latency.has("total_ms"));
    assertEquals(0L, latency.get("total_ms").asLong());
    assertEquals(0L, latency.get("time_to_first_token_ms").asLong());
  }

  @Test
  public void beforeModelCallback_concurrentSpanPushDuringContentFormatting_pinsLlmRequestSpanId()
      throws Exception {
    AtomicReference<TraceManager> traceManagerRef = new AtomicReference<>();
    // The formatter runs between the span push and the row's ID lookup, like a racing callback.
    BiFunction<Object, String, Object> formatter =
        (content, eventType) -> {
          if (eventType.equals("LLM_REQUEST")) {
            traceManagerRef.get().pushSpan(mockInvocationContext, "concurrent");
          }
          return content;
        };
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin formattingPlugin =
        newRowRecordingPlugin(config.toBuilder().contentFormatter(formatter).build(), rows);
    TraceManager traceManager = formattingPlugin.getState().getTraceManager("invocation_id");
    traceManagerRef.set(traceManager);
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-concurrent-push");

    formattingPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    formattingPlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    formattingPlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();

    // The pushed span now tops the stack, with the llm_request span as its parent.
    String llmSpanId =
        traceManager.getCurrentSpanAndParent(mockInvocationContext).parentSpanId().orElseThrow();
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    assertNotEquals(agentSpanId, llmSpanId);
    Map<String, Object> llmRequest = onlyRow(rows, "LLM_REQUEST");
    assertEquals(llmSpanId, llmRequest.get("span_id"));
    assertEquals(agentSpanId, llmRequest.get("parent_span_id"));
  }

  @Test
  public void
      onModelErrorCallback_withoutOpenLlmRequestSpan_parentsErrorToInvocationWithoutSelfLoop()
          throws Exception {
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    TraceManager traceManager = state.getTraceManager("invocation_id");
    String invocationSpanId = traceManager.pushSpan(mockInvocationContext, "invocation");
    String agentSpanId = traceManager.pushSpan(mockInvocationContext, "agent:agent_name");

    // An error raised before this plugin's before-model callback finds no llm_request span open.
    plugin
        .onModelErrorCallback(
            callbackContext, mock(LlmRequest.Builder.class), new RuntimeException("model boom"))
        .blockingSubscribe();

    Map<String, Object> llmError = drainRowsByEventType().get("LLM_ERROR");
    assertNotNull("LLM_ERROR row not found", llmError);
    assertEquals(agentSpanId, llmError.get("span_id"));
    assertEquals(invocationSpanId, llmError.get("parent_span_id"));
    assertNotEquals(llmError.get("span_id"), llmError.get("parent_span_id"));
    assertNull(llmError.get("latency_ms"));
  }

  @Test
  public void onModelErrorCallback_childBranchWithoutSpans_skipsAncestorLlmRequestSpan()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin errPlugin = newRowRecordingPlugin(rows);
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-parent-model");
    InvocationContext childContext = mock(InvocationContext.class);
    when(childContext.session()).thenReturn(defaultSession);
    when(childContext.invocationId()).thenReturn("invocation_id");
    when(childContext.agent()).thenReturn(new FakeAgent("child"));
    when(childContext.userId()).thenReturn("user_id");
    when(childContext.branch()).thenReturn(Optional.of("agent_name.child"));
    CallbackContext childCallbackContext = mock(CallbackContext.class);
    when(childCallbackContext.invocationContext()).thenReturn(childContext);

    errPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    errPlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    errPlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    TraceManager traceManager = errPlugin.getState().getTraceManager("invocation_id");
    String parentLlmSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();
    // The child branch has no span of its own, and the parent's model call is not the child's.
    errPlugin
        .onModelErrorCallback(
            childCallbackContext, LlmRequest.builder(), new IllegalStateException("model boom"))
        .blockingSubscribe();

    Map<String, Object> llmError = onlyRow(rows, "LLM_ERROR");
    assertEquals(onlyRow(rows, "AGENT_STARTING").get("span_id"), llmError.get("span_id"));
    assertEquals(
        onlyRow(rows, "INVOCATION_STARTING").get("span_id"), llmError.get("parent_span_id"));
    assertNull(llmError.get("latency_ms"));
    assertEquals(
        parentLlmSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
  }

  @Test
  public void onModelErrorCallback_runningToolWithoutLlmRequestSpan_skipsToolSpan()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin errPlugin = newRowRecordingPlugin(rows);
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    BaseTool tool = mock(BaseTool.class);
    when(tool.name()).thenReturn("async_tool");
    ToolContext toolContext = mock(ToolContext.class);
    when(toolContext.invocationContext()).thenReturn(mockInvocationContext);
    when(toolContext.functionCallId()).thenReturn(Optional.of("fc-async"));

    errPlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    errPlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    errPlugin.beforeToolCallback(tool, ImmutableMap.of(), toolContext).blockingSubscribe();
    TraceManager traceManager = errPlugin.getState().getTraceManager("invocation_id");
    String toolSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();
    // The model call fails before this plugin opened a span for it, while the tool still runs.
    errPlugin
        .onModelErrorCallback(
            callbackContext, LlmRequest.builder(), new IllegalStateException("model boom"))
        .blockingSubscribe();

    Map<String, Object> llmError = onlyRow(rows, "LLM_ERROR");
    assertEquals(onlyRow(rows, "AGENT_STARTING").get("span_id"), llmError.get("span_id"));
    assertEquals(
        onlyRow(rows, "INVOCATION_STARTING").get("span_id"), llmError.get("parent_span_id"));
    assertNull(llmError.get("latency_ms"));
    assertEquals(toolSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
  }

  @Test
  public void afterToolCallback_withoutOpenSpan_seedsInvocationSpanForRow() throws Exception {
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);
    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("test_tool");

    // No earlier callback has opened a span for this invocation.
    plugin
        .afterToolCallback(mockTool, ImmutableMap.of(), mockToolContext, ImmutableMap.of("r", "v"))
        .blockingSubscribe();

    Optional<String> seededSpanId =
        state.getTraceManager("invocation_id").getCurrentSpanId(mockInvocationContext);
    assertTrue(seededSpanId.isPresent());
    Map<String, Object> completedRow = drainRowsByEventType().get("TOOL_COMPLETED");
    assertNotNull("TOOL_COMPLETED row not found", completedRow);
    assertEquals(seededSpanId.get(), completedRow.get("span_id"));
  }

  @Test
  public void onToolErrorCallback_withoutOpenSpan_seedsInvocationSpanForRow() throws Exception {
    ToolContext mockToolContext = mock(ToolContext.class);
    when(mockToolContext.invocationContext()).thenReturn(mockInvocationContext);
    BaseTool mockTool = mock(BaseTool.class);
    when(mockTool.name()).thenReturn("failing_tool");

    // No earlier callback has opened a span for this invocation.
    plugin
        .onToolErrorCallback(
            mockTool, ImmutableMap.of(), mockToolContext, new RuntimeException("boom"))
        .blockingSubscribe();

    Optional<String> seededSpanId =
        state.getTraceManager("invocation_id").getCurrentSpanId(mockInvocationContext);
    assertTrue(seededSpanId.isPresent());
    Map<String, Object> errorRow = drainRowsByEventType().get("TOOL_ERROR");
    assertNotNull("TOOL_ERROR row not found", errorRow);
    assertEquals(seededSpanId.get(), errorRow.get("span_id"));
  }

  @Test
  public void liveOnEventCallback_emptyOutputTranscription_doesNotMarkOutputObserved()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    when(callbackContext.eventId()).thenReturn("evt-live-empty-transcription");
    Event bareInterrupted = Event.builder().author("agent_name").interrupted(true).build();

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    TraceManager traceManager = livePlugin.getState().getTraceManager("invocation_id");
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    String llmSpanId = (String) onlyRow(rows, "LLM_REQUEST").get("span_id");

    // An empty finished transcription is no output, so a bare interrupted stays an input ack.
    livePlugin
        .onEventCallback(mockInvocationContext, outputTranscriptionEvent("", /* finished= */ true))
        .blockingSubscribe();
    livePlugin.onEventCallback(mockInvocationContext, bareInterrupted).blockingSubscribe();
    assertEquals(llmSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    // Spoken text is output, so the next bare interrupted ends the turn.
    livePlugin
        .onEventCallback(
            mockInvocationContext, outputTranscriptionEvent("Hi", /* finished= */ false))
        .blockingSubscribe();
    livePlugin.onEventCallback(mockInvocationContext, bareInterrupted).blockingSubscribe();
    assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
  }

  @Test
  public void liveCallbackSequence_silentPostToolTurn_laterOutputOpensFreshSpanWithoutLatency()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    AtomicLong clockMillis = new AtomicLong(100L);
    when(mockInvocationContext.now())
        .thenAnswer(invocation -> Instant.ofEpochMilli(clockMillis.get()));
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);

    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    TraceManager traceManager = livePlugin.getState().getTraceManager("invocation_id");
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");
    livePlugin.onEventCallback(mockInvocationContext, toolResponseEvent()).blockingSubscribe();
    String reopenedLlmSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();
    assertNotEquals(agentSpanId, reopenedLlmSpanId);

    // The model says nothing after the tool response, so the turn ends on one turn_complete.
    livePlugin
        .onEventCallback(mockInvocationContext, outputTranscriptionEvent("", /* finished= */ true))
        .blockingSubscribe();
    livePlugin
        .onEventCallback(
            mockInvocationContext, Event.builder().author("agent_name").turnComplete(true).build())
        .blockingSubscribe();
    assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

    // Later output without a model request must not be timed from the tool response.
    clockMillis.set(10_100L);
    livePlugin.afterModelCallback(callbackContext, spokenChunk("Hello")).blockingSubscribe();
    Map<String, Object> llmResponse = onlyRow(rows, "LLM_RESPONSE");
    assertNotEquals(reopenedLlmSpanId, llmResponse.get("span_id"));
    assertEquals(agentSpanId, llmResponse.get("parent_span_id"));
    assertNull(llmResponse.get("latency_ms"));
  }

  @Test
  public void liveOnEventCallback_interruptedBeforeOrderedOutput_closesLlmRequestUnlessBare()
      throws Exception {
    List<Map<String, Object>> rows = new CopyOnWriteArrayList<>();
    BigQueryAgentAnalyticsPlugin livePlugin = newRowRecordingPlugin(rows);
    when(mockInvocationContext.liveRequestQueue()).thenReturn(Optional.of(new LiveRequestQueue()));
    when(mockInvocationContext.runConfig()).thenReturn(RunConfig.builder().build());
    CallbackContext callbackContext = mock(CallbackContext.class);
    when(callbackContext.invocationContext()).thenReturn(mockInvocationContext);
    livePlugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    livePlugin.beforeAgentCallback(fakeAgent, callbackContext).blockingSubscribe();
    TraceManager traceManager = livePlugin.getState().getTraceManager("invocation_id");
    String agentSpanId = (String) onlyRow(rows, "AGENT_STARTING").get("span_id");

    // Spoken text, a terminal error or a turn_complete on the same event ends the turn.
    ImmutableList<Event> closingEvents =
        ImmutableList.of(
            Event.builder()
                .author("agent_name")
                .outputTranscription(Transcription.builder().text("Stop").finished(true).build())
                .interrupted(true)
                .build(),
            Event.builder()
                .author("agent_name")
                .errorCode(new FinishReason(FinishReason.Known.SAFETY))
                .interrupted(true)
                .build(),
            Event.builder().author("agent_name").interrupted(true).turnComplete(true).build());
    for (Event closingEvent : closingEvents) {
      livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
      assertNotEquals(
          agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));

      livePlugin.onEventCallback(mockInvocationContext, closingEvent).blockingSubscribe();

      assertEquals(agentSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
    }

    // An empty transcription adds no output, so the interrupted that carries it stays a bare ack.
    livePlugin.beforeModelCallback(callbackContext, LlmRequest.builder()).blockingSubscribe();
    String llmSpanId = traceManager.getCurrentSpanId(mockInvocationContext).orElseThrow();
    livePlugin
        .onEventCallback(
            mockInvocationContext,
            Event.builder()
                .author("agent_name")
                .outputTranscription(Transcription.builder().text("").finished(true).build())
                .interrupted(true)
                .build())
        .blockingSubscribe();
    assertEquals(llmSpanId, traceManager.getCurrentSpanId(mockInvocationContext).orElse(null));
  }

  /** Returns a partial live response carrying one chunk of the model's spoken output. */
  private static LlmResponse spokenChunk(String text) {
    return LlmResponse.builder()
        .outputTranscription(Transcription.builder().text(text).finished(false).build())
        .partial(true)
        .build();
  }

  /** Returns a live model event carrying only an output transcription chunk. */
  private static Event outputTranscriptionEvent(String text, boolean finished) {
    return Event.builder()
        .author("agent_name")
        .outputTranscription(Transcription.builder().text(text).finished(finished).build())
        .partial(!finished)
        .build();
  }

  /** Returns a live event carrying only a tool's response, which reopens an llm_request span. */
  private static Event toolResponseEvent() {
    return Event.builder()
        .author("agent_name")
        .content(
            Content.fromParts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("fc-weather")
                            .name("lookup_weather")
                            .response(ImmutableMap.of("temp_f", 72))
                            .build())
                    .build()))
        .build();
  }

  /** Returns a plugin whose state also records every appended row, in append order. */
  private BigQueryAgentAnalyticsPlugin newRowRecordingPlugin(List<Map<String, Object>> rows)
      throws IOException {
    return newRowRecordingPlugin(config, rows);
  }

  /** Returns a plugin for {@code pluginConfig} whose state also records every appended row. */
  private BigQueryAgentAnalyticsPlugin newRowRecordingPlugin(
      BigQueryLoggerConfig pluginConfig, List<Map<String, Object>> rows) throws IOException {
    PluginState recordingState =
        new PluginState(pluginConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            return mockWriteClient;
          }

          @Override
          protected StreamWriter createWriter() {
            return mockWriter;
          }

          @Override
          void appendRow(
              InvocationLifecycle lifecycle, String invocationId, Map<String, Object> row) {
            rows.add(row);
            super.appendRow(lifecycle, invocationId, row);
          }
        };
    BigQueryAgentAnalyticsPlugin recordingPlugin =
        new BigQueryAgentAnalyticsPlugin(pluginConfig, mockBigQuery, recordingState);
    pluginsToClose.add(recordingPlugin);
    return recordingPlugin;
  }

  private static ImmutableList<Map<String, Object>> rowsOfType(
      List<Map<String, Object>> rows, String eventType) {
    return rows.stream()
        .filter(row -> eventType.equals(row.get("event_type")))
        .collect(toImmutableList());
  }

  private static Map<String, Object> onlyRow(List<Map<String, Object>> rows, String eventType) {
    ImmutableList<Map<String, Object>> matching = rowsOfType(rows, eventType);
    assertEquals("Number of " + eventType + " rows", 1, matching.size());
    return matching.get(0);
  }

  /** Asserts that a completion row closed {@code spanId} and recorded the span's latency. */
  private static void assertClosedSpan(Map<String, Object> completedRow, String spanId) {
    assertEquals(spanId, completedRow.get("span_id"));
    assertNotNull("latency_ms should be recorded", completedRow.get("latency_ms"));
  }

  @Test
  public void onUserMessageCallback_longRunningToolResumeAfterRunEnd_logsResumedRows()
      throws Exception {
    // Roadmap #1745, Milestone 1 section 1.1 item 2 recipe: pause on a long-running tool, end the
    // first run, then resume with the tool's FunctionResponse under the same invocation id.
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    plugin.afterRunCallback(mockInvocationContext).blockingAwait();
    drainRowsByEventType();

    Content resumeMessage =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .name("my_long_tool")
                        .id("fc-4")
                        .response(ImmutableMap.of("status", "done"))
                        .build())
                .build());
    plugin.onUserMessageCallback(mockInvocationContext, resumeMessage).blockingSubscribe();
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    Map<String, Map<String, Object>> rows = drainRowsByEventType();

    assertTrue(
        "Expected USER_MESSAGE_RECEIVED on resume, got: " + rows.keySet(),
        rows.containsKey("USER_MESSAGE_RECEIVED"));
    assertTrue(
        "Expected TOOL_COMPLETED on resume, got: " + rows.keySet(),
        rows.containsKey("TOOL_COMPLETED"));
    assertTrue(
        "Expected INVOCATION_STARTING on resume, got: " + rows.keySet(),
        rows.containsKey("INVOCATION_STARTING"));
  }

  @Test
  public void onUserMessageCallback_hitlResumeAfterRunEnd_logsCompletedRows() throws Exception {
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    plugin.afterRunCallback(mockInvocationContext).blockingAwait();

    Content resumeMessage =
        Content.fromParts(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder()
                        .name("adk_request_confirmation")
                        .id("fc-5")
                        .response(ImmutableMap.of("confirmed", true))
                        .build())
                .build());
    plugin.onUserMessageCallback(mockInvocationContext, resumeMessage).blockingSubscribe();
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    BatchProcessor resumedProcessor = state.getBatchProcessor("invocation_id");
    // afterRunCallback flushes and closes the run's processor, so capture the rows the resumed
    // run appends to the writer instead of reading a processor queue after it closed.
    List<String> resumedTypes = new CopyOnWriteArrayList<>();
    when(mockWriter.append(any(ArrowRecordBatch.class)))
        .thenAnswer(
            invocation -> {
              ArrowRecordBatch batch = invocation.getArgument(0);
              try (VectorSchemaRoot root =
                  VectorSchemaRoot.create(
                      BigQuerySchema.getArrowSchema(), resumedProcessor.allocator)) {
                new VectorLoader(root).load(batch);
                for (int i = 0; i < root.getRowCount(); i++) {
                  resumedTypes.add(root.getVector("event_type").getObject(i).toString());
                }
              }
              return ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance());
            });
    plugin.afterRunCallback(mockInvocationContext).blockingAwait();

    assertTrue(
        "Expected HITL_CONFIRMATION_REQUEST_COMPLETED on resume, got: " + resumedTypes,
        resumedTypes.contains("HITL_CONFIRMATION_REQUEST_COMPLETED"));
    assertTrue(
        "Expected INVOCATION_COMPLETED for the resumed run, got: " + resumedTypes,
        resumedTypes.contains("INVOCATION_COMPLETED"));
    assertTrue(state.getBatchProcessors().isEmpty());
    assertTrue(state.getTraceManagers().isEmpty());
  }

  @Test
  public void callbacks_afterRunEndWithoutResume_areStillDropped() throws Exception {
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    plugin.afterRunCallback(mockInvocationContext).blockingAwait();

    // No new run started: a late callback for the finished run must not log or recreate state.
    CallbackContext lateContext = mock(CallbackContext.class);
    when(lateContext.invocationContext()).thenReturn(mockInvocationContext);
    plugin
        .onModelErrorCallback(
            lateContext, mock(LlmRequest.Builder.class), new IllegalStateException("late"))
        .blockingSubscribe();

    assertTrue(state.getBatchProcessors().isEmpty());
    assertTrue(state.getTraceManagers().isEmpty());
  }

  @Test
  public void lateContinuationOfFinishedRun_afterResume_isDroppedAndResumedRunUnaffected()
      throws Exception {
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    PluginState.InvocationLifecycle firstRun = state.getLifecycle("invocation_id");
    plugin.afterRunCallback(mockInvocationContext).blockingAwait();
    drainRowsByEventType();

    // Resume under the same invocation id starts a fresh run.
    plugin
        .onUserMessageCallback(mockInvocationContext, Content.builder().build())
        .blockingSubscribe();
    PluginState.InvocationLifecycle resumedRun = state.getLifecycle("invocation_id");
    assertTrue(firstRun != resumedRun);

    // A parse/offload continuation of the first run completing now must be dropped...
    state.appendRow(
        firstRun, "invocation_id", new HashMap<>(ImmutableMap.of("event_type", "LATE")));
    // ...while the resumed run keeps accepting rows.
    state.appendRow(
        resumedRun, "invocation_id", new HashMap<>(ImmutableMap.of("event_type", "RESUMED")));

    List<String> types = new ArrayList<>();
    Map<String, Object> row;
    CompletableFuture.allOf(
            state
                .getPendingTasksForInvocation("invocation_id")
                .toArray(new CompletableFuture<?>[0]))
        .join();
    while ((row = state.getBatchProcessor("invocation_id").queue.poll()) != null) {
      types.add((String) row.get("event_type"));
    }
    assertFalse(
        "Late row of the finished run must be dropped, got: " + types, types.contains("LATE"));
    assertTrue("Resumed run row missing, got: " + types, types.contains("RESUMED"));
    assertEquals(1L, (long) state.getDropStats().get("late_after_finalize"));
  }

  @Test
  public void afterRunCallback_duplicateAfterRunEnd_doesNotResurrectRun() throws Exception {
    List<String> eventTypes = new CopyOnWriteArrayList<>();
    plugin.beforeRunCallback(mockInvocationContext).blockingSubscribe();
    when(mockWriter.append(any(ArrowRecordBatch.class)))
        .thenAnswer(
            invocation -> {
              ArrowRecordBatch batch = invocation.getArgument(0);
              // Decode with a test-owned allocator: the run's processor (and its allocator) is
              // closed by the first afterRunCallback, so reusing it would make a resurrected run's
              // append fail inside this stub and hide the resurrection.
              try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
                // Arrow only lets a batch be loaded into vectors of an allocator sharing its root,
                // so copy the batch's buffers into the test-owned allocator before decoding.
                List<ArrowBuf> copiedBuffers = new ArrayList<>();
                try {
                  for (ArrowBuf buffer : batch.getBuffers()) {
                    ArrowBuf copy = allocator.buffer(buffer.capacity());
                    copy.setBytes(0, buffer, 0, buffer.capacity());
                    copy.writerIndex(buffer.capacity());
                    copiedBuffers.add(copy);
                  }
                  try (ArrowRecordBatch copied =
                          new ArrowRecordBatch(batch.getLength(), batch.getNodes(), copiedBuffers);
                      VectorSchemaRoot root =
                          VectorSchemaRoot.create(BigQuerySchema.getArrowSchema(), allocator)) {
                    new VectorLoader(root).load(copied);
                    for (int i = 0; i < root.getRowCount(); i++) {
                      eventTypes.add(root.getVector("event_type").getObject(i).toString());
                    }
                  }
                } finally {
                  // This ArrowRecordBatch constructor does not take ownership of its buffers.
                  for (ArrowBuf copy : copiedBuffers) {
                    copy.close();
                  }
                }
              }
              return ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance());
            });

    plugin.afterRunCallback(mockInvocationContext).blockingAwait();
    assertTrue(state.isProcessed("invocation_id"));
    assertTrue(state.getBatchProcessors().isEmpty());
    assertTrue(state.getTraceManagers().isEmpty());
    long completedAfterFirst = eventTypes.stream().filter("INVOCATION_COMPLETED"::equals).count();
    assertEquals(1L, completedAfterFirst);

    plugin.afterRunCallback(mockInvocationContext).blockingAwait();

    long completedAfterDuplicate =
        eventTypes.stream().filter("INVOCATION_COMPLETED"::equals).count();
    assertEquals(
        "duplicate afterRunCallback must not log another INVOCATION_COMPLETED",
        1L,
        completedAfterDuplicate);
    assertTrue(
        "duplicate afterRunCallback must not resurrect a processor",
        state.getBatchProcessors().isEmpty());
    assertTrue(
        "duplicate afterRunCallback must not resurrect a trace manager",
        state.getTraceManagers().isEmpty());
    assertTrue(state.isProcessed("invocation_id"));
    verify(mockWriter, times(1)).append(any(ArrowRecordBatch.class));
    assertEquals(0L, (long) state.getDropStats().get("append_error"));
  }
}
