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

import static com.google.adk.plugins.agentanalytics.BigQueryUtils.createAnalyticsViews;
import static com.google.adk.plugins.agentanalytics.BigQueryUtils.getVersionHeaderValue;
import static com.google.adk.plugins.agentanalytics.BigQueryUtils.maybeUpgradeSchema;
import static com.google.adk.plugins.agentanalytics.JsonFormatter.convertToJsonNode;
import static com.google.adk.plugins.agentanalytics.JsonFormatter.smartTruncate;
import static com.google.adk.plugins.agentanalytics.JsonFormatter.toJavaObject;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.CallbackContext;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.events.Event;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.plugins.agentanalytics.JsonFormatter.TruncationResult;
import com.google.adk.plugins.agentanalytics.TraceManager.LlmResponseSpanSnapshot;
import com.google.adk.plugins.agentanalytics.TraceManager.RecordData;
import com.google.adk.plugins.agentanalytics.TraceManager.SpanIds;
import com.google.adk.plugins.agentanalytics.TraceManager.SpanRecord;
import com.google.adk.sessions.Session;
import com.google.adk.tools.AgentTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.tools.mcp.AbstractMcpTool;
import com.google.adk.utils.AgentEnums.AgentOrigin;
import com.google.api.gax.rpc.FixedHeaderProvider;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.bigquery.BigQuery;
import com.google.cloud.bigquery.BigQueryException;
import com.google.cloud.bigquery.BigQueryOptions;
import com.google.cloud.bigquery.Clustering;
import com.google.cloud.bigquery.Schema;
import com.google.cloud.bigquery.StandardTableDefinition;
import com.google.cloud.bigquery.Table;
import com.google.cloud.bigquery.TableId;
import com.google.cloud.bigquery.TableInfo;
import com.google.cloud.bigquery.TimePartitioning;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import com.google.genai.types.Transcription;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Maybe;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;

/**
 * BigQuery Agent Analytics Plugin for Java.
 *
 * <p>Logs agent execution events directly to a BigQuery table using the Storage Write API.
 */
public class BigQueryAgentAnalyticsPlugin extends BasePlugin {
  private static final Logger logger =
      Logger.getLogger(BigQueryAgentAnalyticsPlugin.class.getName());
  private static final ImmutableList<String> DEFAULT_AUTH_SCOPES =
      ImmutableList.of("https://www.googleapis.com/auth/cloud-platform");
  // Mirrors package-private TaskCompletedTool.NAME in com.google.adk.flows.llmflows.
  private static final String TASK_COMPLETED_TOOL_NAME = "task_completed";
  // Mirrors GeminiLlmConnection's synthetic error code for unhandled server messages (e.g. goAway).
  private static final String UNKNOWN_LIVE_SERVER_MESSAGE_ERROR = "Unknown server message.";
  private static final ImmutableMap<String, String> HITL_EVENT_TYPES =
      ImmutableMap.of(
          "adk_request_credential",
          "HITL_CREDENTIAL_REQUEST",
          "adk_request_confirmation",
          "HITL_CONFIRMATION_REQUEST",
          "adk_request_input",
          "HITL_INPUT_REQUEST");

  // pause_kind discriminator for TOOL_PAUSED rows, keyed by the synthetic HITL function-call NAME
  // (mirrors the Python plugin's _HITL_PAUSE_KIND_MAP). Long-running calls that are not HITL carry
  // pause_kind = "tool".
  private static final ImmutableMap<String, String> HITL_PAUSE_KIND_MAP =
      ImmutableMap.of(
          "adk_request_credential",
          "hitl_credential",
          "adk_request_confirmation",
          "hitl_confirmation",
          "adk_request_input",
          "hitl_input");

  private final BigQueryLoggerConfig config;
  private final @Nullable BigQuery bigQuery;
  private final Object tableEnsuredLock = new Object();
  private final PluginState state;
  private volatile boolean tableEnsured = false;
  // Set only on enabled public construction paths (see registerShutdownHook); null for disabled
  // configs (enabled(false)) and for the package-private test constructor. Deregistered in close()
  // so an explicit close does not leave the hook pinning this plugin for the JVM's lifetime.
  private @Nullable Thread shutdownHook;

  public BigQueryAgentAnalyticsPlugin(BigQueryLoggerConfig config) throws IOException {
    // A disabled plugin resolves no credentials and builds no BigQuery client.
    this(config, config.enabled() ? createBigQuery(config) : null, new PluginState(config));
    registerShutdownHook();
  }

  public BigQueryAgentAnalyticsPlugin(BigQueryLoggerConfig config, BigQuery bigQuery)
      throws IOException {
    this(config, bigQuery, new PluginState(config));
    // Register on the public construction paths only (not the package-private test constructor),
    // so a host that never calls close() still gets a best-effort drain at JVM exit.
    registerShutdownHook();
  }

  BigQueryAgentAnalyticsPlugin(
      BigQueryLoggerConfig config, @Nullable BigQuery bigQuery, PluginState state) {
    super("bigquery_agent_analytics");
    this.config = config;
    this.bigQuery = bigQuery;
    this.state = state;
  }

  private void registerShutdownHook() {
    if (!config.enabled()) {
      return;
    }
    shutdownHook =
        new Thread(
            () -> {
              try {
                boolean unused =
                    state
                        .close()
                        .blockingAwait(config.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS);
              } catch (RuntimeException e) {
                logger.log(Level.WARNING, "Error draining BQAA analytics on JVM shutdown", e);
              }
            },
            "bq-analytics-shutdown");
    Runtime.getRuntime().addShutdownHook(shutdownHook);
  }

  private void removeShutdownHook() {
    if (shutdownHook == null) {
      return;
    }
    try {
      Runtime.getRuntime().removeShutdownHook(shutdownHook);
    } catch (IllegalStateException e) {
      // The JVM is already shutting down; the hook is running (or has run) and cannot be removed.
    }
  }

  /**
   * Returns aggregated analytics loss and fallback counters keyed by reason (e.g., {@code
   * queue_full}, {@code append_error}, {@code serialization_error}, {@code content_parse_failed}).
   * Non-zero values for drop counters indicate analytics rows that never reached BigQuery; {@code
   * content_parse_failed} counts rows whose content failed to parse and were still written with the
   * {@code "[CONTENT_PARSE_FAILED]"} sentinel.
   */
  public ImmutableMap<String, Long> getDropStats() {
    return state.getDropStats();
  }

  private static BigQuery createBigQuery(BigQueryLoggerConfig config) throws IOException {
    BigQueryOptions.Builder builder = BigQueryOptions.newBuilder();
    builder.setHeaderProvider(
        FixedHeaderProvider.create(ImmutableMap.of("user-agent", getVersionHeaderValue())));
    if (config.credentials() != null) {
      builder.setCredentials(config.credentials());
    } else {
      builder.setCredentials(
          GoogleCredentials.getApplicationDefault().createScoped(DEFAULT_AUTH_SCOPES));
    }
    builder = builder.setLocation(config.location());
    builder.setProjectId(config.projectId());
    return builder.build().getService();
  }

  private void ensureTableExistsOnce() {
    if (bigQuery == null) {
      return;
    }
    if (!tableEnsured) {
      synchronized (tableEnsuredLock) {
        if (!tableEnsured) {
          // Only mark the table as ensured after a successful setup, so a transient first-run
          // failure (auth blip, missing dataset, quota) is retried on subsequent events instead
          // of permanently disabling table creation/upgrade for this plugin instance.
          if (ensureTableExists(bigQuery, config)) {
            tableEnsured = true;
          }
        }
      }
    }
  }

  /** Returns true if the events table is present (created or already existed) and ready. */
  private boolean ensureTableExists(BigQuery bigQuery, BigQueryLoggerConfig config) {
    TableId tableId = TableId.of(config.projectId(), config.datasetId(), config.tableName());
    Schema schema = BigQuerySchema.getEventsSchema();
    boolean tableReady = false;
    try {
      Table table = bigQuery.getTable(tableId);
      logger.fine("BigQuery table: " + tableId);
      if (table == null) {
        logger.info("Creating BigQuery table: " + tableId);
        StandardTableDefinition.Builder tableDefinitionBuilder =
            StandardTableDefinition.newBuilder()
                .setSchema(schema)
                // Day-partition on the event timestamp for cost/pruning parity with the Python
                // plugin. Time-filtered analytics queries prune partitions instead of full scans.
                .setTimePartitioning(
                    TimePartitioning.newBuilder(TimePartitioning.Type.DAY)
                        .setField("timestamp")
                        .build());
        if (!config.clusteringFields().isEmpty()) {
          tableDefinitionBuilder.setClustering(
              Clustering.newBuilder().setFields(config.clusteringFields()).build());
        }
        TableInfo tableInfo =
            TableInfo.newBuilder(tableId, tableDefinitionBuilder.build())
                .setLabels(
                    ImmutableMap.of(
                        BigQuerySchema.SCHEMA_VERSION_LABEL_KEY, BigQuerySchema.SCHEMA_VERSION))
                .build();
        try {
          bigQuery.create(tableInfo);
        } catch (BigQueryException e) {
          // Another writer may have created the table concurrently; treat that as success.
          String msg = e.getMessage();
          if (msg != null && msg.toLowerCase(Locale.ROOT).contains("already exists")) {
            logger.info("BigQuery table already exists (concurrent create): " + tableId);
          } else {
            throw e;
          }
        }
        tableReady = true;
      } else if (config.autoSchemaUpgrade()) {
        // Only treat the table as ready if the schema upgrade actually succeeded, so a failed
        // upgrade is retried on a later event instead of being masked by tableEnsured=true.
        tableReady = maybeUpgradeSchema(bigQuery, table);
      } else {
        tableReady = true;
      }
    } catch (BigQueryException e) {
      processBigQueryException(e, "Failed to check or create/upgrade BigQuery table: " + tableId);
    } catch (RuntimeException e) {
      logger.log(Level.WARNING, "Failed to check or create/upgrade BigQuery table: " + tableId, e);
    }

    try {
      if (config.createViews()) {
        var unused = state.getExecutor().submit(() -> createAnalyticsViews(bigQuery, config));
      }
    } catch (RuntimeException e) {
      logger.log(Level.WARNING, "Failed to create/update BigQuery views for table: " + tableId, e);
    }
    return tableReady;
  }

  private void processBigQueryException(BigQueryException e, String logMessage) {
    String message = e.getMessage();
    if (message != null && message.contains("invalid_grant")) {
      logger.log(Level.SEVERE, "Failed to authenticate with BigQuery.", e);
    } else {
      logger.log(Level.WARNING, logMessage, e);
    }
  }

  private static String formatErrorMessage(Throwable error) {
    String message = error.getMessage();
    return (message != null && !message.isEmpty()) ? message : error.getClass().getName();
  }

  private Completable logEvent(
      String eventType,
      InvocationContext invocationContext,
      @Nullable Object content,
      Optional<EventData> eventData) {
    return logEvent(eventType, invocationContext, content, false, eventData);
  }

  private Completable logEvent(
      String eventType,
      InvocationContext invocationContext,
      @Nullable Object content,
      boolean isContentTruncated,
      Optional<EventData> eventData) {
    if (!config.enabled()) {
      return Completable.complete();
    }
    if (!config.eventAllowlist().isEmpty() && !config.eventAllowlist().contains(eventType)) {
      return Completable.complete();
    }
    if (config.eventDenylist().contains(eventType)) {
      return Completable.complete();
    }
    if (state.isProcessed(invocationContext.invocationId())) {
      return Completable.complete();
    }
    if (config.contentFormatter() != null && content != null) {
      try {
        content = config.contentFormatter().apply(content, eventType);
      } catch (RuntimeException e) {
        logger.log(
            Level.WARNING,
            "Failed to format content for invocation ID: " + invocationContext.invocationId(),
            e);
        content = null; // Fail-closed to avoid leaking unmasked sensitive data
      }
    }

    // Resolve IDs before going async
    ResolvedTraceIds traceIds = getResolvedTraceIds(invocationContext, eventData);
    // Ensure table exists before logging.
    ensureTableExistsOnce();
    // Log common fields
    Map<String, Object> row = new HashMap<>();
    row.put("timestamp", Instant.now());
    row.put("event_id", UUID.randomUUID().toString().replace("-", ""));
    row.put("event_type", eventType);
    row.put("agent", resolveAgentName(invocationContext, eventData));
    row.put("session_id", invocationContext.session().id());
    row.put("invocation_id", invocationContext.invocationId());
    row.put("user_id", invocationContext.userId());
    row.put("trace_id", traceIds.traceId());
    row.put("span_id", traceIds.spanId());
    row.put("parent_span_id", traceIds.parentSpanId());

    EventData data = eventData.orElse(EventData.builder().build());
    row.put("status", data.status());
    data.errorMessage().ifPresent(msg -> row.put("error_message", msg));

    Map<String, Object> latencyMap = extractLatency(data);
    if (latencyMap != null) {
      row.put("latency_ms", convertToJsonNode(latencyMap));
    }
    // Redact the complete assembled attributes tree at the output boundary, regardless of which
    // producer populated it (state deltas, custom tags, labels, extra attributes). redactTree
    // walks raw containers and fails CLOSED on unserializable values (one bad custom tag or
    // session-state object must not route the whole map through a textual fallback that would
    // expose sibling secrets). Redaction intentionally does not set is_truncated (parity with the
    // Python plugin).
    row.put("attributes", JsonFormatter.redactTree(getAttributes(data, invocationContext)));

    CompletableFuture<Void> parseFuture;
    if (content != null) {
      parseFuture =
          state
              .getParser()
              .parse(
                  content,
                  traceIds.traceId(),
                  traceIds.spanId() != null ? traceIds.spanId() : "no_span")
              .thenAccept(parsedContent -> {
                row.put(
                    "content_parts",
                    config.logMultiModalContent() ? parsedContent.parts() : ImmutableList.of());
                row.put("content", parsedContent.content());
                row.put("is_truncated", isContentTruncated || parsedContent.isTruncated());
              })
              .exceptionally(ex -> {
                logger.log(
                    Level.WARNING,
                    "Failed to parse content for invocation ID: "
                        + invocationContext.invocationId(),
                    ex);
                state.recordContentParseFailed();
                row.put("content", "\"[CONTENT_PARSE_FAILED]\"");
                row.put("content_parts", ImmutableList.of());
                row.put("is_truncated", true);
                return null;
              });
    } else {
      parseFuture = CompletableFuture.completedFuture(null);
    }

    // Capture the durable lifecycle token NOW, while the invocation is active: the continuation
    // below may complete arbitrarily late (e.g. after a parse/offload timeout), and the captured
    // token — unlike a per-invocation marker — cannot be evicted, so a late
    // completion can never resurrect a processor for a finalized invocation.
    PluginState.InvocationLifecycle lifecycle =
        state.getLifecycle(invocationContext.invocationId());
    CompletableFuture<Void> appendFuture =
        parseFuture.thenRun(
            // appendRow enforces the invocation lifecycle gate and accounts for writer
            // construction failures instead of losing the row silently.
            () -> state.appendRow(lifecycle, invocationContext.invocationId(), row));
    state.addPendingTask(lifecycle, appendFuture);
    return Completable.complete();
  }

  /**
   * Resolves the agent name defensively. Workflow-driven callbacks may have no current agent; fall
   * back to the event author (via {@code EventData.fallbackAgentName}, mirroring the Python plugin)
   * and finally to a sentinel, rather than letting an NPE drop the row.
   */
  private static String resolveAgentName(
      InvocationContext invocationContext, Optional<EventData> eventData) {
    BaseAgent agent = null;
    try {
      // Only the agent() lookup can throw; keep the guarded region narrow so a genuinely present
      // agent still yields its (validated, non-null) name rather than being swallowed.
      agent = invocationContext.agent();
    } catch (RuntimeException e) {
      // Fall through to the author/sentinel fallback below.
    }
    if (agent != null) {
      return agent.name();
    }
    return eventData.flatMap(EventData::fallbackAgentName).orElse("unknown");
  }

  // Synthetic operation identities for tool calls whose function-call ID is absent: the framework
  // materializes ToolContext.functionCallId as "" when the model omitted the ID, so two concurrent
  // id-less calls would collide on "" and cross-pop each other's spans. The same ToolContext
  // instance flows through the before/after/error callbacks of one call, so it keys a unique
  // synthetic ID; weakKeys gives identity semantics plus GC-based cleanup for calls whose
  // completion callback never fires.
  private final Cache<ToolContext, String> syntheticToolCallIds =
      CacheBuilder.newBuilder().weakKeys().build();

  /**
   * Operation identity for a tool call's span: the real function-call ID when present and
   * non-empty, else a per-ToolContext synthetic ID (see {@link #syntheticToolCallIds}).
   */
  private String toolOperationId(ToolContext toolContext) {
    String id = toolContext.functionCallId().orElse("");
    if (!id.isEmpty()) {
      return id;
    }
    return syntheticToolCallIds
        .asMap()
        .computeIfAbsent(toolContext, tc -> "tool-ctx-" + UUID.randomUUID());
  }

  /**
   * Pause/resume pair keys for a HITL completion row: {@code pause_kind} derived from the synthetic
   * call name and, when the response carries one, the {@code function_call_id} that joins the
   * completion to its HITL_*_REQUEST / TOOL_PAUSED rows.
   */
  private static ImmutableMap<String, Object> hitlPairKeys(
      String hitlName, Optional<String> functionCallId) {
    ImmutableMap.Builder<String, Object> keys = ImmutableMap.builder();
    keys.put("pause_kind", HITL_PAUSE_KIND_MAP.getOrDefault(hitlName, "tool"));
    // The framework materializes an absent ID as "", which is useless as a join key.
    functionCallId.filter(id -> !id.isEmpty()).ifPresent(id -> keys.put("function_call_id", id));
    return keys.buildOrThrow();
  }

  @CanIgnoreReturnValue
  private static EventData.Builder withFallbackAgent(
      EventData.Builder builder, @Nullable String author) {
    if (author != null && !author.isEmpty()) {
      builder.setFallbackAgentName(author);
    }
    return builder;
  }

  private ResolvedTraceIds getResolvedTraceIds(
      InvocationContext invocationContext, Optional<EventData> eventData) {
    TraceManager traceManager = state.getTraceManager(invocationContext.invocationId());
    String traceId =
        eventData
            .flatMap(EventData::traceIdOverride)
            .orElseGet(() -> traceManager.getTraceId(invocationContext));
    // span_id / parent_span_id must reference the BQAA internal execution tree (spans that are
    // written as rows), not an ambient OpenTelemetry framework span that is never logged as a row.
    // Otherwise parent_span_id would dangle. Ambient OTel still governs trace_id (via getTraceId)
    // for cross-system correlation.
    Optional<String> spanIdOverride = eventData.flatMap(EventData::spanIdOverride);
    if (spanIdOverride.isPresent()) {
      return new ResolvedTraceIds(
          traceId,
          spanIdOverride.get(),
          eventData.flatMap(EventData::parentSpanIdOverride).orElse(null));
    }
    SpanIds spanIds = traceManager.getCurrentSpanAndParent(invocationContext);

    return new ResolvedTraceIds(
        traceId,
        spanIds.spanId().orElse(null),
        eventData
            .flatMap(EventData::parentSpanIdOverride)
            .orElse(spanIds.parentSpanId().orElse(null)));
  }

  private record ResolvedTraceIds(
      String traceId, @Nullable String spanId, @Nullable String parentSpanId) {}

  private @Nullable Map<String, Object> extractLatency(EventData eventData) {
    Map<String, Object> latencyMap = new HashMap<>();
    eventData.latency().ifPresent(v -> latencyMap.put("total_ms", v.toMillis()));
    eventData
        .timeToFirstToken()
        .ifPresent(v -> latencyMap.put("time_to_first_token_ms", v.toMillis()));
    return latencyMap.isEmpty() ? null : latencyMap;
  }

  private Map<String, Object> getAttributes(
      EventData eventData, InvocationContext invocationContext) {
    Map<String, Object> attributes = new HashMap<>(eventData.extraAttributes());
    TraceManager traceManager = state.getTraceManager(invocationContext.invocationId());
    // Populate the root agent name from the invocation context if it has not been set yet, so
    // attributes.root_agent_name is a real name rather than the sentinel default.
    traceManager.initTraceIfNeeded(invocationContext);
    attributes.put("root_agent_name", traceManager.getRootAgentName());
    eventData.model().ifPresent(m -> attributes.put("model", m));
    eventData.modelVersion().ifPresent(mv -> attributes.put("model_version", mv));
    eventData
        .usageMetadata()
        .ifPresent(
            um -> {
              TruncationResult result = smartTruncate(um, config.maxContentLength());
              attributes.put("usage_metadata", toJavaObject(result.node()));
            });

    if (config.logSessionMetadata()) {
      try {
        Session session = invocationContext.session();
        Map<String, Object> sessionMeta = new HashMap<>();
        sessionMeta.put("session_id", session.id());
        sessionMeta.put("app_name", session.appName());
        sessionMeta.put("user_id", session.userId());

        if (!session.state().isEmpty()) {
          // Redact BEFORE truncating: smartTruncate's whole-object fallback stringifies the map
          // when one value is unserializable, which would put embedded secrets beyond the reach
          // of the final redaction boundary (a string leaf has no keys to redact). redactTree is
          // fail-closed per leaf and returns a JsonNode, which smartTruncate then length-bounds
          // without ever hitting the textual fallback.
          TruncationResult result =
              smartTruncate(JsonFormatter.redactTree(session.state()), config.maxContentLength());
          sessionMeta.put("state", toJavaObject(result.node()));
        }
        attributes.put("session_metadata", sessionMeta);
      } catch (RuntimeException e) {
        logger.log(
            Level.WARNING,
            "Failed to log session metadata for invocation ID: " + invocationContext.invocationId(),
            e);
      }
    }

    if (!config.customTags().isEmpty()) {
      attributes.put("custom_tags", config.customTags());
    }

    return attributes;
  }

  @Override
  public Completable close() {
    // Deregister the JVM shutdown hook first: an explicit close() supersedes the best-effort drain
    // at exit, and leaving the hook registered would pin this plugin for the JVM's lifetime.
    return Completable.fromRunnable(this::removeShutdownHook).andThen(state.close());
  }

  @VisibleForTesting
  PluginState getState() {
    return state;
  }

  @VisibleForTesting
  @Nullable BigQuery getBigQuery() {
    return bigQuery;
  }

  @VisibleForTesting
  @Nullable Thread getShutdownHook() {
    return shutdownHook;
  }

  private Optional<EventData> getCompletedEventData(
      InvocationContext invocationContext, String expectedKind) {
    TraceManager traceManager = state.getTraceManager(invocationContext.invocationId());
    String traceId = traceManager.getTraceId(invocationContext);
    // Pop the completed span along with any child spans whose closing callback never ran.
    Optional<RecordData> popped = traceManager.unwindSpan(invocationContext, expectedKind);
    if (popped.isEmpty()) {
      // No matching span to pop.
      logger.info("No span of kind '" + expectedKind + "' to pop.");
      return Optional.empty();
    }
    Optional<String> parentSpanId = popped.get().parentSpanId();

    EventData.Builder eventDataBuilder = EventData.builder();
    eventDataBuilder.setTraceIdOverride(traceId);
    eventDataBuilder.setLatency(popped.get().duration());
    // Always record the internal execution-tree span so the STARTING/COMPLETED pair stays
    // internally joinable and parent_span_id references a logged row, regardless of ambient OTel.
    if (parentSpanId.isPresent()) {
      eventDataBuilder.setParentSpanIdOverride(parentSpanId.get());
    }
    // RecordData.spanId() is always populated by the trace manager, so record it unconditionally.
    eventDataBuilder.setSpanIdOverride(popped.get().spanId());
    return Optional.of(eventDataBuilder.build());
  }

  // --- Plugin callbacks ---
  @Override
  public Maybe<Content> onUserMessageCallback(
      InvocationContext invocationContext, Content userMessage) {
    if (!config.enabled()) {
      return Maybe.empty();
    }
    // A run starts here (before beforeRunCallback); a resume after a HITL or long-running tool
    // pause reuses the invocation ID and gets a fresh run handle.
    state.startRun(invocationContext.invocationId());
    if (state.isProcessed(invocationContext.invocationId())) {
      return Maybe.empty();
    }
    state.getTraceManager(invocationContext.invocationId()).ensureInvocationSpan(invocationContext);
    Completable logCompletable =
        logEvent("USER_MESSAGE_RECEIVED", invocationContext, userMessage, Optional.empty());

    // Resumed input arrives in the user message as FunctionResponse parts (a FunctionCall never
    // appears here): HITL responses complete their HITL_*_REQUEST / TOOL_PAUSED pair, and a
    // non-HITL FunctionResponse is by construction the resume side of a paused long-running tool
    // (regular tools complete inside the agent run via afterToolCallback), so it emits
    // TOOL_COMPLETED carrying the pause pair keys.
    if (userMessage.parts().isPresent()) {
      for (Part part : userMessage.parts().get()) {
        if (part.functionResponse().isEmpty()) {
          continue;
        }
        FunctionResponse functionResponse = part.functionResponse().get();
        String responseName = functionResponse.name().orElse("");
        TruncationResult truncatedResult =
            smartTruncate(functionResponse.response(), config.maxContentLength());
        ImmutableMap<String, Object> contentMap =
            ImmutableMap.of("tool", responseName, "result", truncatedResult.node());
        if (HITL_EVENT_TYPES.containsKey(responseName)) {
          // HITL completions stay on the HITL_*_COMPLETED stream — they must not also emit
          // TOOL_COMPLETED. The pair keys make the completion joinable to its HITL_*_REQUEST /
          // TOOL_PAUSED rows even when multiple HITL requests share an invocation.
          logCompletable =
              logCompletable.andThen(
                  logEvent(
                      HITL_EVENT_TYPES.get(responseName) + "_COMPLETED",
                      invocationContext,
                      contentMap,
                      truncatedResult.isTruncated(),
                      Optional.of(
                          EventData.builder()
                              .setExtraAttributes(hitlPairKeys(responseName, functionResponse.id()))
                              .build())));
        } else {
          if (functionResponse.id().isEmpty()) {
            logger.fine(
                "User-message function response for tool "
                    + responseName
                    + " has no id; the resulting TOOL_COMPLETED row cannot pair with a TOOL_PAUSED"
                    + " row.");
          }
          ImmutableMap.Builder<String, Object> pairKeys = ImmutableMap.builder();
          pairKeys.put("pause_kind", "tool");
          functionResponse.id().ifPresent(id -> pairKeys.put("function_call_id", id));
          logCompletable =
              logCompletable.andThen(
                  logEvent(
                      "TOOL_COMPLETED",
                      invocationContext,
                      contentMap,
                      truncatedResult.isTruncated(),
                      Optional.of(
                          EventData.builder()
                              .setExtraAttributes(pairKeys.buildOrThrow())
                              .build())));
        }
      }
    }
    return logCompletable.andThen(Maybe.empty());
  }

  @Override
  public Maybe<Event> onEventCallback(InvocationContext invocationContext, Event event) {
    if (!config.enabled() || state.isProcessed(invocationContext.invocationId())) {
      return Maybe.empty();
    }
    // Function-response and input-transcription events never close an open llm_request span.
    boolean isLive = isLiveInvocation(invocationContext);
    TraceManager traceManager = state.getTraceManager(invocationContext.invocationId());
    String eventBranch = event.branch().orElse(null);
    if (event.functionResponses().isEmpty() && event.inputTranscription().isEmpty()) {
      if (isLive) {
        if (!event.partial().orElse(false) && isLiveTurnBoundary(event)) {
          traceManager.popLiveLlmRequestSpan(
              invocationContext, eventBranch, isBareLiveInterrupted(event));
        } else if (!Objects.equals(event.author(), "user")
            && event.functionCalls().isEmpty()
            && (event.content().isPresent() || hasNonEmptyOutputTranscription(event))) {
          traceManager.markLiveOutputObserved(invocationContext, eventBranch);
        }
      } else if (!event.partial().orElse(false)) {
        traceManager.popLlmRequestSpanForEvent(invocationContext, eventBranch, event.id());
      }
    }
    // Only emit STATE_DELTA when there is an actual state change, matching the Python plugin
    // (which does not write a STATE_DELTA row for events with an empty state delta).
    Completable logCompletable = Completable.complete();
    if (!event.actions().stateDelta().isEmpty()) {
      EventData.Builder eventDataBuilder =
          withFallbackAgent(
              EventData.builder()
                  .setExtraAttributes(
                      ImmutableMap.<String, Object>builder()
                          .put("state_delta", event.actions().stateDelta())
                          .put("author", event.author())
                          .buildOrThrow()),
              event.author());
      logCompletable =
          logEvent(
              "STATE_DELTA",
              invocationContext,
              event.content().orElse(null),
              Optional.of(eventDataBuilder.build()));
    }

    if (event.content().isPresent() && event.content().get().parts().isPresent()) {
      Set<String> longRunningIds = event.longRunningToolIds().orElse(ImmutableSet.of());
      for (Part part : event.content().get().parts().get()) {
        if (part.functionCall().isPresent()) {
          FunctionCall functionCall = part.functionCall().get();
          String callName = functionCall.name().orElse("");
          // A synthetic adk_request_* function call is the HITL *request* (the pause side), not a
          // completion: emit the plain HITL_*_REQUEST event. The response side emits _COMPLETED.
          if (HITL_EVENT_TYPES.containsKey(callName)) {
            String hitlEvent = HITL_EVENT_TYPES.get(callName);
            TruncationResult truncatedResult =
                smartTruncate(functionCall.args(), config.maxContentLength());
            logCompletable =
                logCompletable.andThen(
                    logEvent(
                        hitlEvent,
                        invocationContext,
                        ImmutableMap.of("tool", callName, "args", truncatedResult.node()),
                        truncatedResult.isTruncated(),
                        Optional.empty()));
          }
          // Any long-running function call (HITL or ordinary) suspends awaiting resumption: emit
          // a pairable TOOL_PAUSED row. pause_kind derives from the call NAME so HITL pauses read
          // hitl_* and ordinary long-running tools read "tool"; function_call_id joins the pair
          // to the later resumed completion row.
          if (functionCall.id().isPresent() && longRunningIds.contains(functionCall.id().get())) {
            TruncationResult truncatedResult =
                smartTruncate(functionCall.args(), config.maxContentLength());
            EventData.Builder pausedData =
                withFallbackAgent(
                    EventData.builder()
                        .setExtraAttributes(
                            ImmutableMap.<String, Object>builder()
                                .put(
                                    "pause_kind",
                                    HITL_PAUSE_KIND_MAP.getOrDefault(callName, "tool"))
                                .put("function_call_id", functionCall.id().get())
                                .buildOrThrow()),
                    event.author());
            logCompletable =
                logCompletable.andThen(
                    logEvent(
                        "TOOL_PAUSED",
                        invocationContext,
                        ImmutableMap.of("tool", callName, "args", truncatedResult.node()),
                        truncatedResult.isTruncated(),
                        Optional.of(pausedData.build())));
          }
        }
        if (part.functionResponse().isPresent()
            && HITL_EVENT_TYPES.containsKey(part.functionResponse().get().name().orElse(""))) {
          FunctionResponse hitlResponse = part.functionResponse().get();
          String hitlEvent = HITL_EVENT_TYPES.get(hitlResponse.name().get());
          TruncationResult truncatedResult =
              smartTruncate(hitlResponse.response(), config.maxContentLength());
          logCompletable =
              logCompletable.andThen(
                  logEvent(
                      hitlEvent + "_COMPLETED",
                      invocationContext,
                      // "result" matches the Python plugin's HITL completion content on BOTH
                      // producer paths, so one event type has one queryable content shape.
                      ImmutableMap.of(
                          "tool", hitlResponse.name().get(), "result", truncatedResult.node()),
                      truncatedResult.isTruncated(),
                      Optional.of(
                          EventData.builder()
                              .setExtraAttributes(
                                  hitlPairKeys(hitlResponse.name().get(), hitlResponse.id()))
                              .build())));
        }
      }
    }

    // --- A2A interaction logging ---
    if (event.customMetadata().isPresent()) {
      Map<String, Object> a2aKeys = new HashMap<>();
      for (CustomMetadata cm : event.customMetadata().get()) {
        if (cm.key().isPresent() && cm.key().get().startsWith(BigQueryUtils.A2A_PREFIX)) {
          cm.stringValue().ifPresent(val -> a2aKeys.put(cm.key().get(), val));
        }
      }
      if (a2aKeys.containsKey(BigQueryUtils.A2A_REQUEST_KEY)
          || a2aKeys.containsKey(BigQueryUtils.A2A_RESPONSE_KEY)) {
        Object responsePayload = a2aKeys.get(BigQueryUtils.A2A_RESPONSE_KEY);
        Object contentObject = null;
        boolean contentTruncated = false;
        if (responsePayload != null) {
          TruncationResult responseTruncated =
              smartTruncate(responsePayload, config.maxContentLength());
          contentObject = toJavaObject(responseTruncated.node());
          contentTruncated = responseTruncated.isTruncated();
        }

        // Exclude a2a:response from a2a_metadata to save storage space and avoid duplication
        Map<String, Object> a2aMetaKeys = new HashMap<>(a2aKeys);
        a2aMetaKeys.remove(BigQueryUtils.A2A_RESPONSE_KEY);
        TruncationResult a2aTruncated = smartTruncate(a2aMetaKeys, config.maxContentLength());

        Map<String, Object> extraAttributes = new HashMap<>();
        Object a2aMeta = toJavaObject(a2aTruncated.node());
        if (a2aMeta != null) {
          extraAttributes.put("a2a_metadata", a2aMeta);
        }

        logCompletable =
            logCompletable.andThen(
                logEvent(
                    "A2A_INTERACTION",
                    invocationContext,
                    contentObject,
                    a2aTruncated.isTruncated() || contentTruncated,
                    Optional.of(
                        withFallbackAgent(
                                EventData.builder().setExtraAttributes(extraAttributes),
                                event.author())
                            .build())));
      }
    }

    // --- Final agent response logging ---
    if (isFinalAgentResponse(event)) {
      List<Part> visibleParts = new ArrayList<>();
      for (Part part : event.content().get().parts().get()) {
        if (part.text().isPresent() && !part.thought().orElse(false)) {
          visibleParts.add(part);
        }
      }
      if (!visibleParts.isEmpty()) {
        Content visibleContent =
            Content.builder()
                .role(event.content().get().role().orElse("model"))
                .parts(visibleParts)
                .build();

        Map<String, Object> extraAttributes = new HashMap<>();
        if (event.id() != null) {
          extraAttributes.put("source_event_id", event.id());
        }
        if (event.author() != null) {
          extraAttributes.put("source_event_author", event.author());
        }
        event.branch().ifPresent(branch -> extraAttributes.put("source_event_branch", branch));

        EventData.Builder agentResponseData =
            withFallbackAgent(
                EventData.builder().setExtraAttributes(extraAttributes), event.author());
        SpanIds enclosingSpan =
            traceManager.getCurrentAgentOrInvocationSpanAndParent(
                invocationContext, eventBranch, event.author());
        enclosingSpan.spanId().ifPresent(agentResponseData::setSpanIdOverride);
        enclosingSpan.parentSpanId().ifPresent(agentResponseData::setParentSpanIdOverride);

        logCompletable =
            logCompletable.andThen(
                logEvent(
                    "AGENT_RESPONSE",
                    invocationContext,
                    visibleContent,
                    false,
                    Optional.of(agentResponseData.build())));
      }
    }

    // Reopen an llm_request span for live post-tool replies, which skip beforeModelCallback.
    if (isLive
        && !event.partial().orElse(false)
        && !event.functionResponses().isEmpty()
        && continuesLiveConnectionAfterFunctionResponse(event)) {
      traceManager.ensureLiveLlmRequestSpan(invocationContext, eventBranch);
    }

    return logCompletable.andThen(Maybe.empty());
  }

  private static boolean isLiveTurnBoundary(Event event) {
    return event.turnComplete().orElse(false)
        || event.interrupted().orElse(false)
        || hasTerminalLiveError(event);
  }

  private static boolean isBareLiveInterrupted(Event event) {
    return event.interrupted().orElse(false)
        && !event.turnComplete().orElse(false)
        && event.content().isEmpty()
        && !hasNonEmptyOutputTranscription(event)
        && !hasTerminalLiveError(event);
  }

  /**
   * Returns whether {@code event} carries spoken model output. A live server may end a
   * transcription with an empty finished chunk, which carries no output for the turn it arrives in.
   */
  private static boolean hasNonEmptyOutputTranscription(Event event) {
    return event
        .outputTranscription()
        .flatMap(Transcription::text)
        .filter(text -> !text.isEmpty())
        .isPresent();
  }

  private static boolean hasTerminalLiveError(Event event) {
    return event
        .errorCode()
        .filter(BigQueryAgentAnalyticsPlugin::isTerminalLiveErrorCode)
        .isPresent();
  }

  private static boolean continuesLiveConnectionAfterFunctionResponse(Event event) {
    if (event.actions().transferToAgent().isPresent()) {
      return false;
    }
    List<Part> parts = event.content().flatMap(Content::parts).orElse(ImmutableList.of());
    if (parts.isEmpty() || !parts.stream().allMatch(part -> part.functionResponse().isPresent())) {
      return false;
    }
    return event.functionResponses().stream()
        .noneMatch(
            response -> Objects.equals(response.name().orElse(null), TASK_COMPLETED_TOOL_NAME));
  }

  @Override
  public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
    if (!config.enabled()) {
      return Maybe.empty();
    }
    // Idempotent with onUserMessageCallback when that ran first for the same run.
    state.startRun(invocationContext.invocationId());
    if (state.isProcessed(invocationContext.invocationId())) {
      return Maybe.empty();
    }
    state.getTraceManager(invocationContext.invocationId()).ensureInvocationSpan(invocationContext);
    return logEvent("INVOCATION_STARTING", invocationContext, null, Optional.empty())
        .andThen(Maybe.empty());
  }

  @Override
  public Completable afterRunCallback(InvocationContext invocationContext) {
    if (!config.enabled() || state.isProcessed(invocationContext.invocationId())) {
      return Completable.complete();
    }
    return logEvent(
            "INVOCATION_COMPLETED",
            invocationContext,
            null,
            getCompletedEventData(invocationContext, "invocation"))
        .andThen(state.ensureInvocationCompleted(invocationContext.invocationId()));
  }

  @Override
  public Maybe<Content> beforeAgentCallback(BaseAgent agent, CallbackContext callbackContext) {
    if (!config.enabled()
        || state.isProcessed(callbackContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    SpanRecord agentSpan =
        state
            .getTraceManager(callbackContext.invocationContext().invocationId())
            .pushAgentSpanRecord(callbackContext.invocationContext(), "agent:" + agent.name());
    EventData startingData = withSpanRecord(EventData.builder(), agentSpan).build();
    return logEvent(
            "AGENT_STARTING", callbackContext.invocationContext(), null, Optional.of(startingData))
        .andThen(Maybe.empty());
  }

  @Override
  public Maybe<Content> afterAgentCallback(BaseAgent agent, CallbackContext callbackContext) {
    if (!config.enabled()
        || state.isProcessed(callbackContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    return logEvent(
            "AGENT_COMPLETED",
            callbackContext.invocationContext(),
            null,
            getCompletedEventData(callbackContext.invocationContext(), "agent:" + agent.name()))
        .andThen(Maybe.empty());
  }

  /**
   * Callback before LLM call.
   *
   * <p>Logs the LLM request details including: 1. Prompt content 2. System instruction (if
   * available)
   *
   * <p>The content is formatted as 'Prompt: {prompt} | System Prompt: {system_prompt}'.
   */
  @Override
  public Maybe<LlmResponse> beforeModelCallback(
      CallbackContext callbackContext, LlmRequest.Builder llmRequest) {
    if (!config.enabled()
        || state.isProcessed(callbackContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    Map<String, Object> attributes = new HashMap<>();
    Map<String, Object> llmConfig = new HashMap<>();
    LlmRequest req = llmRequest.build();
    if (req.config().isPresent()) {
      if (req.config().get().temperature().isPresent()) {
        llmConfig.put("temperature", req.config().get().temperature().get());
      }
      if (req.config().get().topP().isPresent()) {
        llmConfig.put("top_p", req.config().get().topP().get());
      }
      if (req.config().get().topK().isPresent()) {
        llmConfig.put("top_k", req.config().get().topK().get());
      }
      if (req.config().get().candidateCount().isPresent()) {
        llmConfig.put("candidate_count", req.config().get().candidateCount().get());
      }
      if (req.config().get().maxOutputTokens().isPresent()) {
        llmConfig.put("max_output_tokens", req.config().get().maxOutputTokens().get());
      }
      if (req.config().get().stopSequences().isPresent()) {
        llmConfig.put("stop_sequences", req.config().get().stopSequences().get());
      }
      if (req.config().get().presencePenalty().isPresent()) {
        llmConfig.put("presence_penalty", req.config().get().presencePenalty().get());
      }
      if (req.config().get().frequencyPenalty().isPresent()) {
        llmConfig.put("frequency_penalty", req.config().get().frequencyPenalty().get());
      }
      if (req.config().get().responseMimeType().isPresent()) {
        llmConfig.put("response_mime_type", req.config().get().responseMimeType().get());
      }
      if (req.config().get().responseSchema().isPresent()) {
        llmConfig.put("response_schema", req.config().get().responseSchema().get());
      }
      if (req.config().get().seed().isPresent()) {
        llmConfig.put("seed", req.config().get().seed().get());
      }
      if (req.config().get().responseLogprobs().isPresent()) {
        llmConfig.put("response_logprobs", req.config().get().responseLogprobs().get());
      }
      if (req.config().get().logprobs().isPresent()) {
        llmConfig.put("logprobs", req.config().get().logprobs().get());
      }
      // Put labels in attributes instead of LLM config.
      if (req.config().get().labels().isPresent()) {
        attributes.put("labels", req.config().get().labels().get());
      }
    }
    if (!llmConfig.isEmpty()) {
      attributes.put("llm_config", llmConfig);
    }
    if (!req.tools().isEmpty()) {
      attributes.put("tools", req.tools().keySet());
    }
    InvocationContext invocationContext = callbackContext.invocationContext();
    TraceManager traceManager = state.getTraceManager(invocationContext.invocationId());
    // Atomically replace any open llm_request span and stamp from the returned record.
    SpanRecord llmSpan =
        traceManager.replaceTopSpanRecord(
            invocationContext, "llm_request", callbackContext.eventId());
    EventData eventData =
        withSpanRecord(
                EventData.builder().setModel(req.model().orElse("")).setExtraAttributes(attributes),
                llmSpan)
            .build();
    return logEvent("LLM_REQUEST", invocationContext, req, Optional.of(eventData))
        .andThen(Maybe.empty());
  }

  @Override
  public Maybe<LlmResponse> afterModelCallback(
      CallbackContext callbackContext, LlmResponse llmResponse) {
    if (!config.enabled()
        || state.isProcessed(callbackContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    InvocationContext invocationContext = callbackContext.invocationContext();
    TraceManager traceManager = state.getTraceManager(invocationContext.invocationId());

    Map<String, Object> usageDict = new HashMap<>();
    llmResponse
        .usageMetadata()
        .ifPresent(
            usage -> {
              usage.promptTokenCount().ifPresent(c -> usageDict.put("prompt", c));
              usage.candidatesTokenCount().ifPresent(c -> usageDict.put("completion", c));
              usage.totalTokenCount().ifPresent(c -> usageDict.put("total", c));
              usage
                  .cachedContentTokenCount()
                  .ifPresent(c -> usageDict.put("cached_content_token_count", c));
            });

    LlmResponseSpanSnapshot spanSnapshot =
        traceManager.captureLlmResponseSpan(
            invocationContext,
            isLiveInvocation(invocationContext),
            llmResponse.partial().orElse(false));

    EventData.Builder eventDataBuilder = EventData.builder();
    spanSnapshot.duration().ifPresent(eventDataBuilder::setLatency);
    spanSnapshot.timeToFirstToken().ifPresent(eventDataBuilder::setTimeToFirstToken);
    llmResponse.modelVersion().ifPresent(eventDataBuilder::setModelVersion);

    if (!usageDict.isEmpty()) {
      eventDataBuilder.setUsageMetadata(usageDict);
    }

    // Stamp the captured internal execution-tree span IDs so concurrent callbacks cannot divert it.
    spanSnapshot.spanId().ifPresent(eventDataBuilder::setSpanIdOverride);
    spanSnapshot.parentSpanId().ifPresent(eventDataBuilder::setParentSpanIdOverride);

    return logEvent(
            "LLM_RESPONSE",
            invocationContext,
            llmResponse,
            false,
            Optional.of(eventDataBuilder.build()))
        .andThen(Maybe.empty());
  }

  @Override
  public Maybe<LlmResponse> onModelErrorCallback(
      CallbackContext callbackContext, LlmRequest.Builder llmRequest, Throwable error) {
    if (!config.enabled()
        || state.isProcessed(callbackContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    InvocationContext invocationContext = callbackContext.invocationContext();
    TraceManager traceManager = state.getTraceManager(invocationContext.invocationId());
    LlmResponseSpanSnapshot spanSnapshot = traceManager.captureLlmErrorSpan(invocationContext);

    EventData.Builder eventDataBuilder =
        EventData.builder().setStatus("ERROR").setErrorMessage(formatErrorMessage(error));
    spanSnapshot.duration().ifPresent(eventDataBuilder::setLatency);
    // Stamp the captured span IDs so a concurrent callback cannot divert the row to another span.
    spanSnapshot.spanId().ifPresent(eventDataBuilder::setSpanIdOverride);
    spanSnapshot.parentSpanId().ifPresent(eventDataBuilder::setParentSpanIdOverride);
    return logEvent("LLM_ERROR", invocationContext, null, Optional.of(eventDataBuilder.build()))
        .andThen(Maybe.empty());
  }

  @Override
  public Maybe<Map<String, Object>> beforeToolCallback(
      BaseTool tool, Map<String, Object> toolArgs, ToolContext toolContext) {
    if (!config.enabled() || state.isProcessed(toolContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    ImmutableMap<String, Object> contentMap =
        ImmutableMap.of("tool_origin", getToolOrigin(tool), "tool", tool.name(), "args", toolArgs);
    // Close any open llm_request first, then push the tool span keyed by function-call ID.
    InvocationContext invocationContext = toolContext.invocationContext();
    SpanRecord toolSpan =
        state
            .getTraceManager(invocationContext.invocationId())
            .pushToolSpanRecord(invocationContext, toolOperationId(toolContext));
    EventData startingData = withSpanRecord(EventData.builder(), toolSpan).build();
    return logEvent("TOOL_STARTING", invocationContext, contentMap, Optional.of(startingData))
        .andThen(Maybe.empty());
  }

  @Override
  public Maybe<Map<String, Object>> afterToolCallback(
      BaseTool tool,
      Map<String, Object> toolArgs,
      ToolContext toolContext,
      Map<String, Object> result) {
    if (!config.enabled() || state.isProcessed(toolContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    state
        .getTraceManager(toolContext.invocationContext().invocationId())
        .ensureInvocationSpan(toolContext.invocationContext());
    Optional<RecordData> popped =
        state
            .getTraceManager(toolContext.invocationContext().invocationId())
            .popSpan(toolContext.invocationContext(), "tool", toolOperationId(toolContext));
    TruncationResult truncationResult = smartTruncate(result, config.maxContentLength());
    ImmutableMap<String, Object> contentMap =
        ImmutableMap.of(
            "tool",
            tool.name(),
            "result",
            truncationResult.node(),
            "tool_origin",
            getToolOrigin(tool));

    EventData.Builder eventDataBuilder = EventData.builder();
    if (popped.isPresent()) {
      eventDataBuilder.setLatency(popped.get().duration());
    }
    // Always record the internal execution-tree span so parent_span_id references a logged row.
    // The parent comes from the popped record (captured at push time): under concurrent tool
    // execution the branch's stack top may be a sibling tool, not this span's parent.
    popped.ifPresent(p -> eventDataBuilder.setSpanIdOverride(p.spanId()));
    popped.flatMap(RecordData::parentSpanId).ifPresent(eventDataBuilder::setParentSpanIdOverride);

    return logEvent(
            "TOOL_COMPLETED",
            toolContext.invocationContext(),
            contentMap,
            truncationResult.isTruncated(),
            Optional.of(eventDataBuilder.build()))
        .andThen(Maybe.empty());
  }

  @Override
  public Maybe<Map<String, Object>> onToolErrorCallback(
      BaseTool tool, Map<String, Object> toolArgs, ToolContext toolContext, Throwable error) {
    if (!config.enabled() || state.isProcessed(toolContext.invocationContext().invocationId())) {
      return Maybe.empty();
    }
    state
        .getTraceManager(toolContext.invocationContext().invocationId())
        .ensureInvocationSpan(toolContext.invocationContext());
    Optional<RecordData> popped =
        state
            .getTraceManager(toolContext.invocationContext().invocationId())
            .popSpan(toolContext.invocationContext(), "tool", toolOperationId(toolContext));

    TruncationResult truncationResult = smartTruncate(toolArgs, config.maxContentLength());
    ImmutableMap<String, Object> contentMap =
        ImmutableMap.<String, Object>builder()
            .put("tool", tool.name())
            .put("args", truncationResult.node())
            .put("tool_origin", getToolOrigin(tool))
            .buildOrThrow();

    EventData.Builder eventDataBuilder =
        EventData.builder().setStatus("ERROR").setErrorMessage(formatErrorMessage(error));
    if (popped.isPresent()) {
      eventDataBuilder.setLatency(popped.get().duration());
    }
    // Always record the internal execution-tree span so parent_span_id references a logged row.
    // The parent comes from the popped record (captured at push time): under concurrent tool
    // execution the branch's stack top may be a sibling tool, not this span's parent.
    popped.ifPresent(p -> eventDataBuilder.setSpanIdOverride(p.spanId()));
    popped.flatMap(RecordData::parentSpanId).ifPresent(eventDataBuilder::setParentSpanIdOverride);

    return logEvent(
            "TOOL_ERROR",
            toolContext.invocationContext(),
            contentMap,
            truncationResult.isTruncated(),
            Optional.of(eventDataBuilder.build()))
        .andThen(Maybe.empty());
  }

  private String getToolOrigin(BaseTool tool) {
    if (tool instanceof AbstractMcpTool) {
      return "MCP";
    }
    if (tool instanceof AgentTool agentTool) {
      return agentTool.getAgent().toolOrigin().equals(AgentOrigin.BASE_AGENT)
          ? AgentOrigin.SUB_AGENT.toString()
          : agentTool.getAgent().toolOrigin().toString();
    }
    if (tool.name().equals("transfer_to_agent")) {
      return "TRANSFER_AGENT";
    }
    if (tool instanceof FunctionTool) {
      return "LOCAL";
    }
    return "UNKNOWN";
  }

  /**
   * Returns true if the event represents a final agent response.
   *
   * <p>We verify finalResponse() along with empty checks for partial, function calls/responses, and
   * long-running tool IDs. This is required because finalResponse() would otherwise return true
   * even for thought-only, short-circuited skipSummarization() events (which ADK treats as
   * invisible internal reasoning and should not be logged as agent responses).
   */
  private boolean isFinalAgentResponse(Event event) {
    return event.content().isPresent()
        && event.content().get().parts().isPresent()
        && event.finalResponse()
        && !event.partial().orElse(false)
        && event.functionCalls().isEmpty()
        && event.functionResponses().isEmpty()
        && event.longRunningToolIds().map(Set::isEmpty).orElse(true);
  }

  private static boolean isLiveInvocation(InvocationContext invocationContext) {
    return invocationContext.liveRequestQueue().isPresent()
        || (invocationContext.runConfig() != null
            && invocationContext.runConfig().streamingMode() == StreamingMode.BIDI);
  }

  private static boolean isTerminalLiveErrorCode(FinishReason errorCode) {
    return !Objects.equals(errorCode.toString(), UNKNOWN_LIVE_SERVER_MESSAGE_ERROR);
  }

  @CanIgnoreReturnValue
  private static EventData.Builder withSpanRecord(
      EventData.Builder builder, SpanRecord spanRecord) {
    builder.setSpanIdOverride(spanRecord.spanId());
    if (spanRecord.parentSpanId() != null) {
      builder.setParentSpanIdOverride(spanRecord.parentSpanId());
    }
    return builder;
  }
}
