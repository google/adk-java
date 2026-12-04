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

import com.google.adk.agents.InvocationContext;
import com.google.auto.value.AutoValue;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;

/**
 * Manages the BQAA-internal execution tree of ID-only span records for one invocation; it creates
 * no OpenTelemetry spans, so an SDK exporter never receives a duplicate span tree, and ambient
 * context only supplies the {@code trace_id} and the invocation root's {@code span_id}. Records are
 * kept in per-branch stacks keyed by {@link InvocationContext#branch()}, so concurrent {@code
 * ParallelAgent} branches never pop each other's spans; pops verify the record's {@code kind}, and
 * tool spans, which run concurrently within a branch, are popped by function-call ID. All state is
 * guarded by the manager's monitor, since live runs invoke model and event callbacks on different
 * threads.
 */
public final class TraceManager {
  private static final Logger logger = Logger.getLogger(TraceManager.class.getName());

  static final String DEFAULT_ROOT_AGENT_NAME = "_bq_analytics_root_agent_name";
  private static final String ROOT_BRANCH = "";

  // Span records keyed by ADK branch string ("" for the invocation root / unbranched flows).
  @GuardedBy("this")
  private final Map<String, Deque<SpanRecord>> stacksByBranch = new HashMap<>();

  @GuardedBy("this")
  private String rootAgentName = DEFAULT_ROOT_AGENT_NAME;

  @GuardedBy("this")
  private String activeInvocationId = "_bq_analytics_active_invocation_id";

  // Ambient OpenTelemetry trace ID captured at root seeding, or null to use the invocation ID.
  @GuardedBy("this")
  private @Nullable String traceId;

  TraceManager() {}

  @AutoValue
  abstract static class SpanRecord {
    abstract String spanId();

    /** Span kind ("invocation", "agent:NAME", "llm_request", "tool") for ownership-checked pops. */
    abstract String kind();

    /**
     * Function-call ID of a tool span, or null for spans that run sequentially within a branch.
     * Concurrent tool calls share a branch, so tool spans are popped by this identity.
     */
    abstract @Nullable String operationId();

    /**
     * Event ID of the model callback that pushed this span, or null when absent, so non-live event
     * completion pops only the {@code llm_request} span belonging to that event.
     */
    abstract @Nullable String callbackEventId();

    /** The enclosing span at push time, so concurrent siblings do not corrupt parent linkage. */
    abstract @Nullable String parentSpanId();

    abstract Instant startTime();

    abstract AtomicReference<Instant> firstTokenTime();

    /** True once ordered {@code onEventCallback} output has been observed for this span. */
    abstract AtomicBoolean orderedOutputObserved();

    /** True when first model output opened this span, so its start time measures no latency. */
    abstract boolean hasSyntheticStartTime();

    /**
     * True while a bare {@code turn_complete} may still end the tool-call turn whose tool response
     * opened or found this span. That one is ignored before ordered output.
     */
    abstract AtomicBoolean awaitingToolCallTurnComplete();

    static SpanRecord create(
        String spanId,
        String kind,
        @Nullable String operationId,
        @Nullable String callbackEventId,
        @Nullable String parentSpanId,
        Instant startTime,
        SpanOrigin origin) {
      return new AutoValue_TraceManager_SpanRecord(
          spanId,
          kind,
          operationId,
          callbackEventId,
          parentSpanId,
          startTime,
          new AtomicReference<>(),
          new AtomicBoolean(),
          origin == SpanOrigin.SYNTHETIC,
          new AtomicBoolean(origin == SpanOrigin.REOPENED_AFTER_TOOL));
    }
  }

  @AutoValue
  abstract static class RecordData {
    abstract String spanId();

    abstract Optional<String> parentSpanId();

    abstract Duration duration();

    abstract boolean hasSyntheticStartTime();

    static RecordData create(
        String spanId,
        @Nullable String parentSpanId,
        Duration duration,
        boolean hasSyntheticStartTime) {
      return new AutoValue_TraceManager_RecordData(
          spanId, Optional.ofNullable(parentSpanId), duration, hasSyntheticStartTime);
    }
  }

  @AutoValue
  abstract static class SpanIds {
    abstract Optional<String> spanId();

    abstract Optional<String> parentSpanId();

    static SpanIds create(@Nullable String spanId, @Nullable String parentSpanId) {
      return new AutoValue_TraceManager_SpanIds(
          Optional.ofNullable(spanId), Optional.ofNullable(parentSpanId));
    }
  }

  @AutoValue
  abstract static class LlmResponseSpanSnapshot {
    abstract Optional<String> spanId();

    abstract Optional<String> parentSpanId();

    /** Time since the model request started, absent when no request start was recorded. */
    abstract Optional<Duration> duration();

    /** Time from the model request start to its first response, absent like the duration. */
    abstract Optional<Duration> timeToFirstToken();

    static LlmResponseSpanSnapshot create(
        @Nullable String spanId,
        @Nullable String parentSpanId,
        @Nullable Duration duration,
        @Nullable Duration timeToFirstToken) {
      return new AutoValue_TraceManager_LlmResponseSpanSnapshot(
          Optional.ofNullable(spanId),
          Optional.ofNullable(parentSpanId),
          Optional.ofNullable(duration),
          Optional.ofNullable(timeToFirstToken));
    }
  }

  /** How a live event ends a model turn, which decides whether it closes an open span. */
  enum LiveTurnBoundaryKind {
    /** Interrupted alone, which a live server also sends to acknowledge new input. */
    BARE_INTERRUPTED,
    /** Turn complete alone, which may trail a tool-call turn after its tool response. */
    BARE_TURN_COMPLETE,
    /** A boundary with output, a terminal error, or both interrupted and turn complete. */
    TERMINAL
  }

  /** What opened a span, which decides how its latency and trailing turn boundaries are read. */
  enum SpanOrigin {
    /** A callback at the start of the work that the span measures. */
    NORMAL,
    /** First model output with no open model request, so the start time measures no latency. */
    SYNTHETIC,
    /** A live tool response, after which the server may still end the tool-call turn. */
    REOPENED_AFTER_TOOL
  }

  public synchronized String getRootAgentName() {
    return rootAgentName;
  }

  public synchronized void initTrace(InvocationContext context) {
    var rootAgent = context.agent().rootAgent();
    if (rootAgent != null && rootAgent.name() != null) {
      this.rootAgentName = rootAgent.name();
    }
  }

  /**
   * Sets the root agent name from {@code context} if it is still the sentinel default. A callback
   * with no current agent leaves the sentinel in place for a later event to resolve.
   */
  public synchronized void initTraceIfNeeded(InvocationContext context) {
    if (!Objects.equals(rootAgentName, DEFAULT_ROOT_AGENT_NAME)) {
      return;
    }
    try {
      initTrace(context);
    } catch (RuntimeException e) {
      // Leave the sentinel; a subsequent event may be able to resolve the root agent.
    }
  }

  public synchronized String getTraceId(InvocationContext context) {
    String tid = this.traceId;
    if (tid != null) {
      return tid;
    }
    // Fallback to the ambient span.
    SpanContext ambient = Span.current().getSpanContext();
    if (ambient.isValid()) {
      return ambient.getTraceId();
    }
    // Fallback to the invocation ID.
    return context.invocationId();
  }

  /** Pushes an ID-only span record onto the calling branch's stack. No OTel span is created. */
  @CanIgnoreReturnValue
  public String pushSpan(InvocationContext context, String spanName) {
    return pushSpanRecord(context, spanName, /* operationId= */ null).spanId();
  }

  /**
   * Records the ambient OpenTelemetry span's IDs as the invocation root without creating or owning
   * any span, so plugin-emitted rows correlate with the host's existing tracing.
   */
  @CanIgnoreReturnValue
  public synchronized String attachCurrentSpan(InvocationContext context) {
    SpanContext ambient = Span.current().getSpanContext();
    String spanId;
    if (ambient.isValid()) {
      spanId = ambient.getSpanId();
      this.traceId = ambient.getTraceId();
    } else {
      spanId = newSpanId();
    }
    stackFor(branchKey(context))
        .addLast(
            SpanRecord.create(
                spanId,
                "invocation",
                /* operationId= */ null,
                /* callbackEventId= */ null,
                /* parentSpanId= */ null,
                instantOrSystemNow(context),
                SpanOrigin.NORMAL));
    return spanId;
  }

  public synchronized void ensureInvocationSpan(InvocationContext context) {
    String currentInv = context.invocationId();

    if (hasAnyRecords()) {
      if (currentInv.equals(activeInvocationId)) {
        return;
      }
      logger.fine("Clearing stale span records from previous invocation.");
      clearStack();
    }

    activeInvocationId = currentInv;
    // Reset the inherited trace ID so a new invocation without ambient context does not reuse it.
    this.traceId = null;

    if (Span.current().getSpanContext().isValid()) {
      attachCurrentSpan(context);
    } else {
      pushSpan(context, "invocation");
    }
  }

  /** Pops the calling branch's top span record if its kind matches {@code expectedKindPrefix}. */
  @CanIgnoreReturnValue
  public Optional<RecordData> popSpan(InvocationContext context, String expectedKindPrefix) {
    return popSpan(context, expectedKindPrefix, /* operationId= */ null);
  }

  /**
   * Pops the calling branch's matching span record, never another branch's. With an {@code
   * operationId}, the newest record of that kind and operation identity is removed, even when a
   * concurrent sibling tool's record sits above it. Without one, only the top record is popped, and
   * only when its kind matches, so a callback without its matching push pops nothing unrelated.
   */
  @CanIgnoreReturnValue
  public synchronized Optional<RecordData> popSpan(
      InvocationContext context, String expectedKindPrefix, @Nullable String operationId) {
    String branch = branchKey(context);
    Deque<SpanRecord> stack = stacksByBranch.get(branch);
    if (stack == null || stack.isEmpty()) {
      return Optional.empty();
    }
    if (operationId != null) {
      Iterator<SpanRecord> descending = stack.descendingIterator();
      while (descending.hasNext()) {
        SpanRecord record = descending.next();
        if (record.kind().startsWith(expectedKindPrefix)
            && operationId.equals(record.operationId())) {
          descending.remove();
          return Optional.of(toRecordData(record, instantOrSystemNow(context)));
        }
      }
      logger.fine(
          "No '" + expectedKindPrefix + "' span to pop for operation '" + operationId + "'.");
      return Optional.empty();
    }
    SpanRecord top = stack.peekLast();
    if (!top.kind().startsWith(expectedKindPrefix)) {
      logger.fine("Not popping '" + top.kind() + "' span: expected '" + expectedKindPrefix + "'.");
      return Optional.empty();
    }
    return Optional.of(toRecordData(stack.removeLast(), instantOrSystemNow(context)));
  }

  public synchronized void clearStack() {
    // Records are ID-only; there are no OTel spans to end.
    stacksByBranch.clear();
  }

  public synchronized SpanIds getCurrentSpanAndParent(InvocationContext context) {
    return toSpanIds(newestRecord(branchKey(context), (branch, record) -> true));
  }

  public synchronized Optional<String> getCurrentSpanId(InvocationContext context) {
    return getCurrentSpanAndParent(context).spanId();
  }

  public Optional<Instant> getStartTime(String spanId) {
    return findSpanRecord(spanId).map(SpanRecord::startTime);
  }

  public Optional<Instant> getFirstTokenTime(String spanId) {
    return findSpanRecord(spanId).map(record -> record.firstTokenTime().get());
  }

  public void recordFirstToken(String spanId) {
    findSpanRecord(spanId)
        .ifPresent(record -> record.firstTokenTime().compareAndSet(null, Instant.now()));
  }

  /**
   * Pushes an ID-only span record with an optional operation identity (a tool's function-call ID).
   * The parent is resolved at push time, skipping concurrent siblings of the same kind, so a second
   * tool that starts while the first is running parents to the enclosing agent span.
   */
  @CanIgnoreReturnValue
  synchronized SpanRecord pushSpanRecord(
      InvocationContext context, String spanName, @Nullable String operationId) {
    return pushSpanRecordOnBranch(
        branchKey(context),
        spanName,
        operationId,
        /* callbackEventId= */ null,
        SpanOrigin.NORMAL,
        instantOrSystemNow(context));
  }

  /** Atomically replaces any open top span of kind {@code spanName} on the current branch. */
  @CanIgnoreReturnValue
  synchronized SpanRecord replaceTopSpanRecord(
      InvocationContext context, String spanName, @Nullable String callbackEventId) {
    return pushSpanClosingTopKind(
        context, spanName, /* closeTopKind= */ spanName, /* operationId= */ null, callbackEventId);
  }

  /** Atomically closes any open top {@code llm_request} span before pushing a tool span. */
  @CanIgnoreReturnValue
  synchronized SpanRecord pushToolSpanRecord(
      InvocationContext context, @Nullable String operationId) {
    return pushSpanClosingTopKind(
        context,
        /* spanName= */ "tool",
        /* closeTopKind= */ "llm_request",
        operationId,
        /* callbackEventId= */ null);
  }

  /** Atomically closes any open top {@code llm_request} span before pushing an agent span. */
  @CanIgnoreReturnValue
  synchronized SpanRecord pushAgentSpanRecord(InvocationContext context, String agentSpanName) {
    return pushSpanClosingTopKind(
        context,
        agentSpanName,
        /* closeTopKind= */ "llm_request",
        /* operationId= */ null,
        /* callbackEventId= */ null);
  }

  /** Ensures an open top {@code llm_request} span on the target branch for post-tool replies. */
  @CanIgnoreReturnValue
  synchronized SpanRecord ensureLiveLlmRequestSpan(
      InvocationContext context, @Nullable String eventBranch) {
    return ensureLiveLlmRequestSpanOnBranch(
        resolveBranch(context, eventBranch),
        SpanOrigin.REOPENED_AFTER_TOOL,
        instantOrSystemNow(context));
  }

  /**
   * Atomically captures span IDs, first-token timing, and latency for an {@code LLM_RESPONSE} row,
   * popping the {@code llm_request} span on final responses. In live runs, ensures an open {@code
   * llm_request} span exists before recording first-token timing.
   */
  synchronized LlmResponseSpanSnapshot captureLlmResponseSpan(
      InvocationContext context, boolean isLive, boolean isPartial) {
    String branch = branchKey(context);
    Instant now = instantOrSystemNow(context);
    // Without a span of its own, a non-live response must not borrow an ancestor's llm_request.
    SpanRecord current =
        isLive
            ? ensureLiveLlmRequestSpanOnBranch(branch, SpanOrigin.SYNTHETIC, now)
            : newestRecord(
                    branch,
                    (key, record) -> key.equals(branch) || !record.kind().equals("llm_request"))
                .orElse(null);

    String spanId = null;
    String parentSpanId = null;
    Duration duration = null;
    Duration timeToFirstToken = null;
    if (current != null) {
      spanId = current.spanId();
      parentSpanId = current.parentSpanId();
      if (current.kind().equals("llm_request")) {
        current.firstTokenTime().compareAndSet(null, now);
        if (!current.hasSyntheticStartTime()) {
          duration = Duration.between(current.startTime(), now);
          timeToFirstToken = Duration.between(current.startTime(), current.firstTokenTime().get());
        }
      }
    }

    if (!isPartial) {
      // The branch's open llm_request span, if any, is the record captured above.
      Deque<SpanRecord> stack = stacksByBranch.get(branch);
      if (stack != null && !stack.isEmpty() && stack.peekLast().kind().equals("llm_request")) {
        stack.removeLast();
      }
    }
    return LlmResponseSpanSnapshot.create(spanId, parentSpanId, duration, timeToFirstToken);
  }

  /**
   * Pops the target branch's top {@code llm_request} span on a non-partial non-live event, closing
   * a turn whose {@code afterModelCallback} never ran. A mismatching {@code callbackEventId} keeps
   * the span of a next step that started before this event was persisted.
   */
  @CanIgnoreReturnValue
  synchronized Optional<RecordData> popLlmRequestSpanForEvent(
      InvocationContext context, @Nullable String eventBranch, @Nullable String eventId) {
    String branch = resolveBranch(context, eventBranch);
    Deque<SpanRecord> stack = stacksByBranch.get(branch);
    SpanRecord top = stack != null ? stack.peekLast() : null;
    if (top == null || !top.kind().equals("llm_request")) {
      return Optional.empty();
    }
    if (top.callbackEventId() != null && !top.callbackEventId().equals(eventId)) {
      logger.fine("Not popping llm_request span for unmatched event '" + eventId + "'.");
      return Optional.empty();
    }
    return Optional.of(toRecordData(stack.removeLast(), instantOrSystemNow(context)));
  }

  /** Marks the target branch's top {@code llm_request} span as having observed ordered output. */
  synchronized void markLiveOutputObserved(
      InvocationContext context, @Nullable String eventBranch) {
    String branch = resolveBranch(context, eventBranch);
    Deque<SpanRecord> stack = stacksByBranch.get(branch);
    if (stack != null && !stack.isEmpty() && stack.peekLast().kind().equals("llm_request")) {
      stack.peekLast().orderedOutputObserved().set(true);
    }
  }

  /**
   * Pops the target branch's top {@code llm_request} span on a live turn boundary. A bare boundary
   * keeps a span without ordered output open when it may belong to an earlier turn; first-token
   * time is not consulted, since model callbacks run ahead of the ordered events.
   */
  @CanIgnoreReturnValue
  synchronized Optional<RecordData> popLiveLlmRequestSpan(
      InvocationContext context, @Nullable String eventBranch, LiveTurnBoundaryKind boundaryKind) {
    String branch = resolveBranch(context, eventBranch);
    Deque<SpanRecord> stack = stacksByBranch.get(branch);
    if (stack == null || stack.isEmpty() || !stack.peekLast().kind().equals("llm_request")) {
      return Optional.empty();
    }
    SpanRecord top = stack.peekLast();
    boolean hasOrderedOutput = top.orderedOutputObserved().get();
    if (boundaryKind == LiveTurnBoundaryKind.BARE_INTERRUPTED && !hasOrderedOutput) {
      // A live server may acknowledge new input with a bare interrupted before ordered output.
      return Optional.empty();
    }
    if (boundaryKind == LiveTurnBoundaryKind.BARE_TURN_COMPLETE
        && !hasOrderedOutput
        && top.awaitingToolCallTurnComplete().compareAndSet(true, false)) {
      // A live server may still end the tool-call turn after its tool response, but only once.
      return Optional.empty();
    }
    return Optional.of(toRecordData(stack.removeLast(), instantOrSystemNow(context)));
  }

  /**
   * Pops the newest span of {@code expectedKind} along with any spans above it whose closing
   * callback never ran, such as a short-circuited or unfinished model call. Only the invocation
   * span is also looked up in enclosing branches, and unwinding it clears descendant branches.
   */
  @CanIgnoreReturnValue
  synchronized Optional<RecordData> unwindSpan(InvocationContext context, String expectedKind) {
    String branch = branchKey(context);
    boolean isInvocation = expectedKind.equals("invocation");
    ImmutableList<String> keys = isInvocation ? branchKeyChain(branch) : ImmutableList.of(branch);
    for (String key : keys) {
      Deque<SpanRecord> stack = stacksByBranch.get(key);
      if (stack != null && stack.stream().anyMatch(span -> span.kind().equals(expectedKind))) {
        SpanRecord record = stack.removeLast();
        while (!record.kind().equals(expectedKind)) {
          record = stack.removeLast();
        }
        String prefix = key.isEmpty() ? "" : key + ".";
        if (isInvocation) {
          stacksByBranch.keySet().removeIf(other -> !other.equals(key) && other.startsWith(prefix));
        }
        return Optional.of(toRecordData(record, instantOrSystemNow(context)));
      }
    }
    logger.fine("No span of kind '" + expectedKind + "' to unwind.");
    return Optional.empty();
  }

  /**
   * Returns the enclosing agent (or invocation) span and its parent for {@code eventBranch},
   * preferring a matching {@code agent:<author>} record. Open {@code llm_request} and {@code tool}
   * spans are skipped so {@code AGENT_RESPONSE} never inherits a model or tool span.
   */
  synchronized SpanIds getCurrentAgentOrInvocationSpanAndParent(
      InvocationContext context, @Nullable String eventBranch, @Nullable String author) {
    String branch = resolveBranch(context, eventBranch);
    Optional<SpanRecord> enclosing = Optional.empty();
    if (author != null && !author.isEmpty()) {
      String authorKind = "agent:" + author;
      enclosing = newestRecord(branch, (key, record) -> record.kind().equals(authorKind));
    }
    if (enclosing.isEmpty()) {
      enclosing =
          newestRecord(
              branch,
              (key, record) ->
                  !record.kind().equals("llm_request") && !record.kind().equals("tool"));
    }
    return toSpanIds(enclosing);
  }

  @GuardedBy("this")
  private SpanRecord ensureLiveLlmRequestSpanOnBranch(
      String branch, SpanOrigin origin, Instant now) {
    Deque<SpanRecord> stack = stackFor(branch);
    if (!stack.isEmpty() && stack.peekLast().kind().equals("llm_request")) {
      SpanRecord top = stack.peekLast();
      if (origin == SpanOrigin.REOPENED_AFTER_TOOL) {
        // First output may open the span before the tool response event is processed.
        top.awaitingToolCallTurnComplete().set(true);
      }
      return top;
    }
    return pushSpanRecordOnBranch(
        branch,
        /* spanName= */ "llm_request",
        /* operationId= */ null,
        /* callbackEventId= */ null,
        origin,
        now);
  }

  /** Pushes a span after closing the branch's top record when it is of {@code closeTopKind}. */
  @GuardedBy("this")
  private SpanRecord pushSpanClosingTopKind(
      InvocationContext context,
      String spanName,
      String closeTopKind,
      @Nullable String operationId,
      @Nullable String callbackEventId) {
    String branch = branchKey(context);
    Deque<SpanRecord> stack = stacksByBranch.get(branch);
    if (stack != null && !stack.isEmpty() && stack.peekLast().kind().equals(closeTopKind)) {
      stack.removeLast();
    }
    return pushSpanRecordOnBranch(
        branch,
        spanName,
        operationId,
        callbackEventId,
        SpanOrigin.NORMAL,
        instantOrSystemNow(context));
  }

  /**
   * Pushes a record whose parent is the newest record in the branch chain. Skipped as parents are
   * concurrent same-kind siblings carrying an operation identity, in-flight current-branch tools
   * for an {@code llm_request}, and open {@code llm_request} spans for an {@code agent:} span.
   */
  @GuardedBy("this")
  private SpanRecord pushSpanRecordOnBranch(
      String branch,
      String spanName,
      @Nullable String operationId,
      @Nullable String callbackEventId,
      SpanOrigin origin,
      Instant startTime) {
    boolean isLlmRequest = spanName.equals("llm_request");
    boolean isAgent = spanName.startsWith("agent:");
    BiPredicate<String, SpanRecord> isSkipped =
        (key, record) -> {
          boolean isConcurrentSibling = operationId != null && record.kind().equals(spanName);
          boolean isBranchTool = isLlmRequest && key.equals(branch) && record.kind().equals("tool");
          return (record.operationId() != null && (isConcurrentSibling || isBranchTool))
              || (isAgent && record.kind().equals("llm_request"));
        };
    SpanRecord record =
        SpanRecord.create(
            newSpanId(),
            spanName,
            operationId,
            callbackEventId,
            newestRecord(branch, isSkipped.negate()).map(SpanRecord::spanId).orElse(null),
            startTime,
            origin);
    stackFor(branch).addLast(record);
    return record;
  }

  /** Returns the newest record that {@code filter} accepts, from {@code branch} up to the root. */
  @GuardedBy("this")
  private Optional<SpanRecord> newestRecord(String branch, BiPredicate<String, SpanRecord> filter) {
    for (String key : branchKeyChain(branch)) {
      Deque<SpanRecord> stack = stacksByBranch.get(key);
      if (stack == null) {
        continue;
      }
      Iterator<SpanRecord> descending = stack.descendingIterator();
      while (descending.hasNext()) {
        SpanRecord record = descending.next();
        if (filter.test(key, record)) {
          return Optional.of(record);
        }
      }
    }
    return Optional.empty();
  }

  @GuardedBy("this")
  private boolean hasAnyRecords() {
    return stacksByBranch.values().stream().anyMatch(stack -> !stack.isEmpty());
  }

  @GuardedBy("this")
  private Deque<SpanRecord> stackFor(String branch) {
    return stacksByBranch.computeIfAbsent(branch, b -> new ArrayDeque<>());
  }

  private synchronized Optional<SpanRecord> findSpanRecord(String spanId) {
    return stacksByBranch.values().stream()
        .flatMap(Deque::stream)
        .filter(record -> record.spanId().equals(spanId))
        .findFirst();
  }

  private static RecordData toRecordData(SpanRecord record, Instant now) {
    return RecordData.create(
        record.spanId(),
        record.parentSpanId(),
        Duration.between(record.startTime(), now),
        record.hasSyntheticStartTime());
  }

  private static SpanIds toSpanIds(Optional<SpanRecord> record) {
    return SpanIds.create(
        record.map(SpanRecord::spanId).orElse(null),
        record.map(SpanRecord::parentSpanId).orElse(null));
  }

  private static Instant instantOrSystemNow(@Nullable InvocationContext context) {
    Instant now = context != null ? context.now() : null;
    return now != null ? now : Instant.now();
  }

  private static String newSpanId() {
    // Aligns with the OpenTelemetry span ID format (16 hex chars).
    return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
  }

  private static String branchKey(InvocationContext context) {
    try {
      return context.branch().orElse(ROOT_BRANCH);
    } catch (RuntimeException e) {
      return ROOT_BRANCH;
    }
  }

  private static String resolveBranch(InvocationContext context, @Nullable String eventBranch) {
    return eventBranch != null && !eventBranch.isEmpty() ? eventBranch : branchKey(context);
  }

  /**
   * Returns the branch keys from {@code branch} up its ancestor chain to the root branch, most
   * specific first. A branch "p.a" resolves to ["p.a", "p", ""].
   */
  private static ImmutableList<String> branchKeyChain(String branch) {
    ImmutableList.Builder<String> keys = ImmutableList.builder();
    String key = branch;
    while (true) {
      keys.add(key);
      if (key.isEmpty()) {
        break;
      }
      int lastDot = key.lastIndexOf('.');
      key = lastDot >= 0 ? key.substring(0, lastDot) : ROOT_BRANCH;
    }
    return keys.build();
  }
}
