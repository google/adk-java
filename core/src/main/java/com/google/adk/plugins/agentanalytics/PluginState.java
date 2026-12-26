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

import static com.google.adk.plugins.agentanalytics.BigQueryUtils.getVersionHeaderValue;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.api.gax.batching.FlowController;
import com.google.api.gax.core.FixedCredentialsProvider;
import com.google.api.gax.retrying.RetrySettings;
import com.google.api.gax.rpc.FixedHeaderProvider;
import com.google.cloud.bigquery.storage.v1.BigQueryWriteClient;
import com.google.cloud.bigquery.storage.v1.BigQueryWriteSettings;
import com.google.cloud.bigquery.storage.v1.StreamWriter;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.VerifyException;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.functions.Action;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;
import org.threeten.bp.Duration;

/** Manages state for the BigQueryAgentAnalyticsPlugin. */
class PluginState {
  private static final Logger logger = Logger.getLogger(PluginState.class.getName());
  private static final int GCS_OFFLOAD_CORE_POOL_SIZE = 2;
  private static final int GCS_OFFLOAD_MAX_THREADS = 10;
  // Max number of tasks in the queue before we start rejecting tasks and executing them in the
  // caller thread.
  private static final int GCS_OFFLOAD_QUEUE_SIZE = 100;
  // Idle time before threads are terminated.
  private static final int GCS_OFFLOAD_IDLE_TIME_SECONDS = 30;

  // Bounded detached-close service shared by all BatchProcessors.
  private static final int WRITER_CLOSE_MAX_THREADS = 2;
  private static final int WRITER_CLOSE_QUEUE_SIZE = 256;
  // Hard cap on LIVE StreamWriters (each owns an internal client and a NON-DAEMON append thread
  // that only its own close() stops). A permit is acquired BEFORE construction and released only
  // when that writer's close has run, so a constructed writer can never lose its cleanup owner
  // and process-level resource growth is bounded even under a sustained Storage outage.
  // INVARIANT: must be <= WRITER_CLOSE_QUEUE_SIZE so a pending close always has a queue slot and
  // pre-shutdown closer rejection is impossible.
  @VisibleForTesting static final int MAX_LIVE_WRITERS = 64;

  private final BigQueryLoggerConfig config;
  private final ScheduledExecutorService executor;
  private final ExecutorService offloadExecutor;
  private final ThreadPoolExecutor writerCloseExecutor;
  private final @Nullable BigQueryWriteClient writeClient;
  private static final AtomicLong threadCounter = new AtomicLong(0);
  // Map of run handle to BatchProcessor.
  private final ConcurrentHashMap<RunHandle, BatchProcessor> batchProcessors =
      new ConcurrentHashMap<>();
  // Map of run handle to TraceManager.
  private final ConcurrentHashMap<RunHandle, TraceManager> traceManagers =
      new ConcurrentHashMap<>();
  private final @Nullable GcsOffloader offloader;
  private final Parser parser;
  private final ConcurrentHashMap<RunHandle, Set<CompletableFuture<Void>>> pendingTasks =
      new ConcurrentHashMap<>();
  // Active run of each invocation ID. A HITL or long-running tool pause ends a run normally, and
  // the resume reuses the same invocation ID, so the resume starts a new run handle instead of
  // being rejected by an invocation-level tombstone. A finished handle is removed when its run is
  // finalized; callbacks arriving after a run ended, with no new run started, are dropped based on
  // recentlyFinishedInvocations.
  private final ConcurrentHashMap<String, RunHandle> currentRuns = new ConcurrentHashMap<>();
  // Invocation IDs whose latest run has ended, kept only in a bounded cache (same bounds as the
  // former processed-invocations tombstone) so finished runs do not accumulate forever. It only
  // answers "did this invocation's last run end, with no new run started since" for callbacks that
  // carry no lifecycle token; late continuations are gated by their captured token instead. Once an
  // entry expires, such a late callback is treated like a fresh invocation, as it was after the old
  // tombstone expired.
  private static final int FINISHED_INVOCATIONS_MAX_SIZE = 10000;
  private static final java.time.Duration FINISHED_INVOCATIONS_TTL =
      java.time.Duration.ofMinutes(10);
  private final Cache<String, Boolean> recentlyFinishedInvocations =
      CacheBuilder.newBuilder()
          .maximumSize(FINISHED_INVOCATIONS_MAX_SIZE)
          .expireAfterWrite(FINISHED_INVOCATIONS_TTL)
          .build();

  /**
   * Plugin-allocated identity of one run of an invocation, {@code (invocationId, runId)}. Per-run
   * state (lifecycle token, trace manager, batch processor, pending tasks) is keyed by this handle,
   * so a resumed run under the same invocation ID gets fresh state while continuations of the
   * finished run keep referring to the old handle through their captured lifecycle token.
   */
  static final class RunHandle {
    private final String invocationId;
    private final InvocationLifecycle lifecycle = new InvocationLifecycle();

    RunHandle(String invocationId) {
      this.invocationId = invocationId;
      this.lifecycle.attach(this);
    }

    String invocationId() {
      return invocationId;
    }
  }

  /**
   * Terminal-state token for one run; see {@link #currentRuns}.
   *
   * <p>Admission and finalization share this token's monitor: {@link #runIfActive} executes an
   * append admission atomically against {@link #markFinalized}, so a continuation cannot pass the
   * gate, get descheduled across finalization (processor close + final stats delivery), and then
   * append into a torn-down processor or record a loss the final snapshot has already missed.
   * Critical sections are short: the append side only holds the monitor through a non-blocking
   * queue offer.
   */
  static final class InvocationLifecycle {
    private @Nullable RunHandle run;
    private boolean finalized;
    // Set when finalization of this run has begun (before pending tasks are awaited), so a resume
    // under the same invocation ID starts a fresh run instead of reusing this ending one.
    private boolean ending;

    private void attach(RunHandle run) {
      this.run = run;
    }

    /** The run this token belongs to. */
    RunHandle run() {
      return java.util.Objects.requireNonNull(run);
    }

    /**
     * Runs {@code action} iff the invocation is not finalized, atomically with {@link
     * #markFinalized}. Returns whether the action ran.
     */
    synchronized boolean runIfActive(Runnable action) {
      if (finalized) {
        return false;
      }
      action.run();
      return true;
    }

    synchronized void markFinalized() {
      finalized = true;
    }

    synchronized boolean isFinalized() {
      return finalized;
    }

    synchronized void markEnding() {
      ending = true;
    }

    /** Whether this run is ending or already finalized, i.e. must not be reused by a new start. */
    synchronized boolean isEndingOrFinalized() {
      return ending || finalized;
    }
  }

  // Drop counters accumulated from BatchProcessors that have already been closed/removed, so the
  // aggregate survives per-invocation processor churn.
  private final AtomicLong droppedQueueFull = new AtomicLong();
  private final AtomicLong droppedAppendError = new AtomicLong();
  private final AtomicLong droppedSerializationError = new AtomicLong();
  private final AtomicLong droppedAfterClose = new AtomicLong();
  private final AtomicLong droppedShutdownTimeout = new AtomicLong();
  // Rows lost before a BatchProcessor existed (StreamWriter construction failed) or because their
  // continuation completed after the invocation was already finalized.
  private final AtomicLong droppedWriterCreateError = new AtomicLong();
  private final AtomicLong droppedAfterFinalize = new AtomicLong();
  // Rows dropped because the live-writer permit cap was exhausted (sustained Storage outage).
  private final AtomicLong droppedWriterPermitExhausted = new AtomicLong();
  // Rows whose content failed to parse and fell back to the "[CONTENT_PARSE_FAILED]" JSON sentinel.
  private final AtomicLong contentParseFailed = new AtomicLong();
  private final Semaphore writerPermits = new Semaphore(MAX_LIVE_WRITERS);
  // Cleanup owners for admitted writers, registered BEFORE StreamWriter construction so a writer
  // can never exist without an owner (a construction/startup failure or a plugin close racing
  // admission would otherwise abandon its internal client and non-daemon append thread).
  private final Set<WriterLease> liveLeases = ConcurrentHashMap.newKeySet();
  // Plugin-wide closing gate, set by closeInternal's cleanup before it drains leases and
  // processors; creators racing it re-check after publication and self-close.
  private volatile boolean closing = false;

  /**
   * Cleanup owner for one admitted writer, alive from permit acquisition until the writer's
   * detached close task has run (which is the single permit-release point). State transitions are
   * monitor-guarded so "dispatch the close exactly once" holds no matter whether the creator, the
   * processor's teardown, or plugin close gets there first.
   */
  static final class WriterLease {
    private @Nullable StreamWriter writer;
    private boolean closeRequested;
    private boolean closeDispatched;

    /**
     * Attaches the constructed writer. Returns true if a close was already requested (plugin
     * closing raced admission): the creator must dispatch the close and must not publish.
     */
    synchronized boolean attachWriter(StreamWriter writer) {
      this.writer = writer;
      return closeRequested;
    }

    /**
     * Marks the lease close-requested and returns the writer to dispatch, or null if none is
     * attached yet (the creator will dispatch on attach) or the close was already dispatched.
     */
    synchronized @Nullable StreamWriter requestClose() {
      closeRequested = true;
      return takeForCloseLocked();
    }

    /** Returns the writer to dispatch exactly once, or null. */
    synchronized @Nullable StreamWriter takeForClose() {
      return takeForCloseLocked();
    }

    private @Nullable StreamWriter takeForCloseLocked() {
      if (writer == null || closeDispatched) {
        return null;
      }
      closeDispatched = true;
      return writer;
    }
  }

  PluginState(BigQueryLoggerConfig config) throws IOException {
    this.config = config;
    this.executor =
        Executors.newScheduledThreadPool(
            2, r -> new Thread(r, "bq-analytics-plugin-" + threadCounter.getAndIncrement()));
    this.offloadExecutor = createGcsOffloadThreadPool();
    this.writerCloseExecutor =
        new ThreadPoolExecutor(
            WRITER_CLOSE_MAX_THREADS,
            WRITER_CLOSE_MAX_THREADS,
            30,
            SECONDS,
            new ArrayBlockingQueue<>(WRITER_CLOSE_QUEUE_SIZE),
            r -> {
              Thread t =
                  new Thread(r, "bq-analytics-writer-close-" + threadCounter.getAndIncrement());
              t.setDaemon(true);
              return t;
            },
            new ThreadPoolExecutor.AbortPolicy());
    this.writerCloseExecutor.allowCoreThreadTimeOut(true);
    // One write client per plugin instance, shared by all invocations.
    this.writeClient = config.enabled() ? createWriteClient(config) : null;
    this.offloader = config.enabled() ? getGcsOffloader(config) : null;
    this.parser =
        new Parser(
            offloader,
            config.maxContentLength(),
            config.connectionId().orElse(null),
            config.logMultiModalContent());
  }

  private static ExecutorService createGcsOffloadThreadPool() {
    return new ThreadPoolExecutor(
        GCS_OFFLOAD_CORE_POOL_SIZE, // The lower limit of threads.
        GCS_OFFLOAD_MAX_THREADS, // The upper limit of threads.
        GCS_OFFLOAD_IDLE_TIME_SECONDS, // Time to keep idle threads alive.
        SECONDS,
        new ArrayBlockingQueue<>(GCS_OFFLOAD_QUEUE_SIZE), // workQueue: Hand off tasks directly.
        r -> new Thread(r, "bq-analytics-plugin-offload-" + threadCounter.getAndIncrement()),
        // Reject tasks if the queue is full.
        new ThreadPoolExecutor.AbortPolicy());
  }

  ScheduledExecutorService getExecutor() {
    return executor;
  }

  private RunHandle newRun(String invocationId) {
    return new RunHandle(invocationId);
  }

  /**
   * Starts a run for the invocation, called from the callbacks that begin a run ({@code
   * onUserMessageCallback}, {@code beforeRunCallback}). If the invocation has no run yet, or its
   * current run has already ended or begun ending, a fresh run handle is allocated; otherwise (both
   * start callbacks fire within one run, or runs overlap) the active run is reused.
   */
  void startRun(String invocationId) {
    currentRuns.compute(
        invocationId,
        (id, current) -> {
          if (current == null || current.lifecycle.isEndingOrFinalized()) {
            recentlyFinishedInvocations.invalidate(id);
            return newRun(id);
          }
          return current;
        });
  }

  /** Returns the invocation's current run, creating one if no run has started yet. */
  RunHandle currentRun(String invocationId) {
    return currentRuns.computeIfAbsent(invocationId, this::newRun);
  }

  /**
   * Returns whether the invocation's current run has ended and no new run has started since. Used
   * to drop callbacks that arrive after a run ended; a resumed run starts a fresh handle first. A
   * run whose finalization has begun but is still waiting for pending tasks counts as ended too, so
   * a duplicate end callback is dropped while that run's captured continuations still complete.
   */
  boolean isProcessed(String invocationId) {
    RunHandle current = currentRuns.get(invocationId);
    boolean isProcessed =
        current != null
            ? current.lifecycle.isEndingOrFinalized()
            : recentlyFinishedInvocations.getIfPresent(invocationId) != null;
    if (isProcessed) {
      logger.fine("Invocation ID: " + invocationId + "  already processed");
    }
    return isProcessed;
  }

  @VisibleForTesting
  void markProcessed(String invocationId) {
    RunHandle run = currentRun(invocationId);
    run.lifecycle.markFinalized();
    // Unlike real finalization, the handle stays mapped so tests can still inspect its state.
  }

  protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) throws IOException {
    BigQueryWriteSettings.Builder settingsBuilder =
        BigQueryWriteSettings.newBuilder()
            .setHeaderProvider(
                FixedHeaderProvider.create(ImmutableMap.of("user-agent", getVersionHeaderValue())));
    if (config.credentials() != null) {
      settingsBuilder.setCredentialsProvider(FixedCredentialsProvider.create(config.credentials()));
    }
    return BigQueryWriteClient.create(settingsBuilder.build());
  }

  protected StreamWriter createWriter() {
    BigQueryLoggerConfig.RetryConfig retryConfig = config.retryConfig();
    // StreamWriter treats maxAttempts as a retry count; 0 disables retries.
    RetrySettings retrySettings =
        RetrySettings.newBuilder()
            .setMaxAttempts(retryConfig.maxRetries())
            .setInitialRetryDelay(Duration.ofMillis(retryConfig.initialDelay().toMillis()))
            .setRetryDelayMultiplier(retryConfig.multiplier())
            .setMaxRetryDelay(Duration.ofMillis(retryConfig.maxDelay().toMillis()))
            .build();

    String streamName = getStreamName(config);
    try {
      return StreamWriter.newBuilder(streamName, writeClient)
          .setTraceId(BigQueryUtils.getVersionHeaderValue() + ":" + UUID.randomUUID())
          // Nonblocking admission: the default LimitExceededBehavior.Block parks append() for up
          // to five minutes waiting on inflight quota, escaping every shutdownTimeout bound this
          // plugin enforces. ThrowException surfaces quota saturation as an append failure, which
          // the flush path catches and accounts as dropped rows.
          .setLimitExceededBehavior(FlowController.LimitExceededBehavior.ThrowException)
          .setRetrySettings(retrySettings)
          .setWriterSchema(BigQuerySchema.getArrowSchema())
          // Route Storage Write append RPCs to the dataset's region. Without this, appends to any
          // location other than the US multi-region can fail with stream-not-found errors.
          .setLocation(config.location())
          .build();
    } catch (Exception e) {
      throw new VerifyException("Failed to create StreamWriter for " + streamName, e);
    }
  }

  /**
   * Normal-operation per-append RPC deadline for a {@link BatchProcessor}. Sized to cover the
   * StreamWriter's full retry budget (summed backoff over {@code maxRetries} steps, each capped by
   * {@code maxDelay}) plus one {@code shutdownTimeout} of per-attempt RPC headroom, so a batch that
   * would eventually succeed is not cancelled mid-retry and miscounted as {@code append_error}.
   * {@code shutdownTimeout} is deliberately NOT reused as the steady-state deadline: it bounds only
   * the close-time final drain, where dropping rows to honor the caller's shutdown budget is
   * acceptable.
   */
  @VisibleForTesting
  static java.time.Duration appendTimeout(BigQueryLoggerConfig config) {
    BigQueryLoggerConfig.RetryConfig retry = config.retryConfig();
    long backoffMillis = 0;
    long delayMillis = retry.initialDelay().toMillis();
    long maxDelayMillis = retry.maxDelay().toMillis();
    for (int i = 0; i < Math.max(0, retry.maxRetries()); i++) {
      backoffMillis += Math.min(delayMillis, maxDelayMillis);
      delayMillis = (long) (delayMillis * retry.multiplier());
    }
    return config.shutdownTimeout().plusMillis(backoffMillis);
  }

  @VisibleForTesting
  String getStreamName(BigQueryLoggerConfig config) {
    return String.format(
        "projects/%s/datasets/%s/tables/%s/streams/_default",
        config.projectId(), config.datasetId(), config.tableName());
  }

  /**
   * Returns the lifecycle token of the invocation's current run. Called at logEvent time, while the
   * run is active, so the token each continuation captures predates finalization and pins the run
   * the row belongs to.
   */
  InvocationLifecycle getLifecycle(String invocationId) {
    return currentRun(invocationId).lifecycle;
  }

  @VisibleForTesting
  TraceManager getTraceManager(String invocationId) {
    return traceManagers.computeIfAbsent(currentRun(invocationId), run -> new TraceManager());
  }

  @VisibleForTesting
  BatchProcessor getBatchProcessor(String invocationId) {
    return batchProcessors.computeIfAbsent(
        currentRun(invocationId),
        id -> {
          BatchProcessor p = tryCreateProcessor();
          if (p == null) {
            throw new IllegalStateException(
                "Writer admission refused (permit cap exhausted or plugin closing)");
          }
          return p;
        });
  }

  /**
   * Creates and starts a processor, or returns null when admission is refused (permit cap
   * exhausted, or plugin close raced admission). Accounting for refusals happens here.
   *
   * <p>Ownership protocol: the permit is acquired and a {@link WriterLease} registered BEFORE
   * {@link #createWriter()}, so from the instant a StreamWriter exists it has a cleanup owner. Any
   * failure after construction — including {@code start()} rejection when the shared scheduler has
   * concurrently shut down — routes the writer to the detached closer through the lease rather than
   * releasing the permit directly; the close task's completion remains the single permit-release
   * point.
   */
  private @Nullable BatchProcessor tryCreateProcessor() {
    if (!writerPermits.tryAcquire()) {
      droppedWriterPermitExhausted.incrementAndGet();
      logger.severe(
          "Dropping analytics row: live-writer permit cap exhausted (pending StreamWriter closes"
              + " have not completed; likely a Storage outage).");
      return null;
    }
    WriterLease lease = new WriterLease();
    liveLeases.add(lease);
    BatchProcessor p = null;
    try {
      StreamWriter writer = createWriter();
      boolean closeAlreadyRequested = lease.attachWriter(writer);
      if (closeAlreadyRequested || closing) {
        // Plugin close raced admission: do not publish; the writer goes straight to cleanup.
        var unused = dispatchLeaseClose(lease);
        droppedAfterFinalize.incrementAndGet();
        logger.warning("Dropping analytics row: plugin is closing.");
        return null;
      }
      p =
          new BatchProcessor(
              writer,
              config.batchSize(),
              config.batchFlushInterval(),
              config.queueMaxSize(),
              executor,
              appendTimeout(config),
              config.shutdownTimeout(),
              unusedWriter -> {
                var unused = dispatchLeaseClose(lease);
              });
      p.start();
      return p;
    } catch (RuntimeException e) {
      if (p != null) {
        // Constructed but start() failed: processor teardown closes the Arrow resources and
        // dispatches the writer through the lease.
        p.close();
      } else if (!dispatchLeaseClose(lease)) {
        // No writer was ever attached (createWriter itself failed): release directly.
        liveLeases.remove(lease);
        writerPermits.release();
      }
      throw e;
    }
  }

  /**
   * Dispatches the lease's writer to the detached closer exactly once; returns whether a writer was
   * dispatched. The close task retires the lease and releases the permit.
   */
  private boolean dispatchLeaseClose(WriterLease lease) {
    StreamWriter writer = lease.takeForClose();
    if (writer == null) {
      return false;
    }
    submitWriterClose(writer, lease);
    return true;
  }

  /**
   * Detached, owner-preserving StreamWriter close: never blocks the caller; the close task retires
   * the lease and releases the permit — the ONLY permit-release point for an attached writer.
   * Pre-shutdown rejection is impossible (MAX_LIVE_WRITERS &lt;= closer queue capacity); a
   * rejection can therefore only mean the closer service was already shut down, in which case
   * ownership transfers to a bounded daemon reclaim thread rather than abandoning the writer.
   */
  private void submitWriterClose(StreamWriter writer, WriterLease lease) {
    Runnable closeTask =
        () -> {
          try {
            writer.close();
          } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to close BigQuery writer", e);
          } finally {
            liveLeases.remove(lease);
            writerPermits.release();
          }
        };
    try {
      writerCloseExecutor.execute(closeTask);
    } catch (RejectedExecutionException e) {
      // Closer already shut down (this close raced plugin close). Bounded by the permit cap.
      Thread reclaim =
          new Thread(
              closeTask, "bq-analytics-writer-close-reclaim-" + threadCounter.getAndIncrement());
      reclaim.setDaemon(true);
      reclaim.start();
    }
  }

  /**
   * Appends a row for the given invocation, honoring the invocation lifecycle and accounting for
   * every loss mode that can occur before a {@link BatchProcessor} accepts the row:
   *
   * <ul>
   *   <li>A continuation (late parse/offload) completing after {@code ensureInvocationCompleted}
   *       finalized the invocation must not recreate a processor that nothing will ever close; the
   *       row is dropped and counted under {@code late_after_finalize}.
   *   <li>A {@link StreamWriter} construction failure must not silently discard the row; it is
   *       counted under {@code writer_create_error} and surfaced in the log. The processor mapping
   *       is not populated on failure, so a later event retries construction.
   * </ul>
   */
  void appendRow(InvocationLifecycle lifecycle, String invocationId, Map<String, Object> row) {
    BatchProcessor processor;
    RunHandle run = lifecycle.run();
    try {
      processor = getOrCreateProcessorIfActive(lifecycle, run);
    } catch (RuntimeException e) {
      droppedWriterCreateError.incrementAndGet();
      logger.log(
          Level.SEVERE,
          "Dropping analytics row: failed to create BigQuery writer for invocation " + invocationId,
          e);
      return;
    }
    if (processor == null) {
      // Accounted inside the creation gate (finalized invocation or permit exhaustion).
      return;
    }
    // Admit the row atomically with finalization: without this, a continuation could pass the
    // gate above, get descheduled while finalization closes the processor and delivers its final
    // stats, and then either offer into a drained queue or record an after_close drop the folded
    // snapshot has already missed.
    boolean admitted = lifecycle.runIfActive(() -> processor.append(row));
    if (!admitted) {
      droppedAfterFinalize.incrementAndGet();
      logger.warning(
          "Dropping late analytics row: invocation "
              + invocationId
              + " finalized during admission.");
    }
  }

  /**
   * Atomically returns the invocation's processor, creating it only while the invocation is still
   * active.
   *
   * <p>The run's lifecycle check runs INSIDE the {@code computeIfAbsent} mapping function, i.e.
   * under the map's per-key lock, closing the check-then-act race with {@code
   * ensureInvocationCompleted}: finalization marks the run's lifecycle token finalized BEFORE
   * removing the processor mapping, so a continuation that finds no mapping after removal is
   * guaranteed to observe the terminal state and installs nothing (a null mapping-function result
   * adds no entry). If a continuation instead wins the key lock first and creates the processor,
   * finalization subsequently removes and closes that same processor, and the late row is accounted
   * by {@link BatchProcessor#append}'s closed gate.
   *
   * <p>Cache eviction is not a correctness hole: every continuation checks its captured durable
   * {@link InvocationLifecycle} token first, which — unlike the bounded tombstone cache — cannot be
   * evicted, so a finalized invocation's processor cannot be resurrected regardless of cache state.
   */
  private @Nullable BatchProcessor getOrCreateProcessorIfActive(
      InvocationLifecycle lifecycle, RunHandle run) {
    BatchProcessor processor =
        batchProcessors.computeIfAbsent(
            run,
            r -> {
              // The run's durable token is the gate: it is marked finalized before the processor
              // mapping is removed, so a continuation that finds no mapping after removal observes
              // the terminal state and installs nothing. It is scoped to this run, so a resumed
              // run under the same invocation ID is not affected.
              if (lifecycle.isFinalized() || closing) {
                droppedAfterFinalize.incrementAndGet();
                logger.warning(
                    "Dropping late analytics row: invocation "
                        + run.invocationId()
                        + " is already finalized or the plugin is closing.");
                return null;
              }
              // Refusal accounting (permit exhaustion / closing race) happens inside.
              return tryCreateProcessor();
            });
    if (processor != null && closing) {
      // Plugin close may have iterated the processor map before this publication became visible.
      // Exactly one party wins the identity-remove: either the close iteration owns the
      // processor, or we self-close it here — never neither.
      if (batchProcessors.remove(run, processor)) {
        processor.closeAndFold(this::foldStats, Instant.now().plus(config.shutdownTimeout()));
      }
      droppedAfterFinalize.incrementAndGet();
      logger.warning("Dropping analytics row: plugin is closing.");
      return null;
    }
    return processor;
  }

  protected @Nullable GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
    if (config.gcsBucketName().isEmpty()) {
      return null;
    }
    if (!config.logMultiModalContent()) {
      logger.warning(
          "GCS offload disabled: logMultiModalContent is false, so content_parts (which holds the"
              + " offloaded object reference) is not persisted; large text is kept inline"
              + " (truncated) and binary parts are recorded as placeholders instead of being"
              + " uploaded to "
              + config.gcsBucketName()
              + ".");
      return null;
    }
    return new GcsOffloader(
        config.projectId(), config.gcsBucketName(), offloadExecutor, config.credentials(), null);
  }

  Parser getParser() {
    return parser;
  }

  @VisibleForTesting
  Collection<TraceManager> getTraceManagers() {
    return traceManagers.values();
  }

  @VisibleForTesting
  Collection<BatchProcessor> getBatchProcessors() {
    return batchProcessors.values();
  }

  // Removal is keyed by the run handle, not the invocation ID: finalization removes exactly the
  // pinned run's state, even if a resumed run has since become the invocation's current run.
  @VisibleForTesting
  TraceManager removeTraceManager(RunHandle run) {
    return traceManagers.remove(run);
  }

  @VisibleForTesting
  protected BatchProcessor removeProcessor(RunHandle run) {
    return batchProcessors.remove(run);
  }

  void clearTraceManagers() {
    traceManagers.clear();
  }

  void clearBatchProcessors() {
    batchProcessors.clear();
  }

  @VisibleForTesting
  protected Set<CompletableFuture<Void>> getPendingTasksForInvocation(String invocationId) {
    return pendingTasks.computeIfAbsent(
        currentRun(invocationId), k -> ConcurrentHashMap.newKeySet());
  }

  // Relies on reference (identity) equality of CompletableFuture: the exact same future instance is
  // added here and removed on completion, which is well-defined under the default Object.equals /
  // hashCode. The set must remain concurrent (ConcurrentHashMap.newKeySet), so a JDK
  // IdentityHashMap-based set is not an option.
  @SuppressWarnings("CollectionUndefinedEquality")
  void addPendingTask(String invocationId, CompletableFuture<Void> task) {
    addPendingTask(getLifecycle(invocationId), task);
  }

  void addPendingTask(InvocationLifecycle lifecycle, CompletableFuture<Void> task) {
    Set<CompletableFuture<Void>> tasks =
        pendingTasks.computeIfAbsent(lifecycle.run(), k -> ConcurrentHashMap.newKeySet());
    tasks.add(task);
    var unused = task.whenComplete((res, err) -> tasks.remove(task));
  }

  Completable ensureInvocationCompleted(String invocationId) {
    // ONE absolute deadline for the whole finalization: waiting for pending tasks and draining
    // the processor share it, so shutdownTimeout is the total bound rather than restarting per
    // phase (a stuck parse consuming one full timeout must not grant the drain another).
    // Deferred so the budget starts at subscription, not assembly.
    return Completable.defer(
        () -> {
          Instant finalizeDeadline = Instant.now().plus(config.shutdownTimeout());
          // Pin the run being finalized now: a resumed run under the same invocation ID may start
          // before this finalization's cleanup executes, and it must not be finalized instead.
          RunHandle run = currentRuns.get(invocationId);
          if (run != null) {
            // Mark the pinned run as ending before waiting for its pending tasks, atomically with
            // startRun's compute. Otherwise a resume arriving during that wait would reuse this
            // run, and this run's cleanup would then finalize the resumed run. The lifecycle stays
            // open (not finalized) so this run's already-captured continuations still complete.
            currentRuns.compute(
                invocationId,
                (id, current) -> {
                  if (current == run) {
                    run.lifecycle.markEnding();
                  }
                  return current;
                });
          }
          return finalizeInvocation(invocationId, run, finalizeDeadline);
        });
  }

  private Completable finalizeInvocation(
      String invocationId, @Nullable RunHandle run, Instant finalizeDeadline) {
    Set<CompletableFuture<Void>> tasks = run == null ? null : pendingTasks.get(run);
    Completable tasksState = Completable.complete();
    if (tasks != null && !tasks.isEmpty()) {
      tasksState =
          Completable.fromCompletionStage(
              CompletableFuture.allOf(tasks.toArray(new CompletableFuture<?>[0])));
    }
    logger.fine("Waiting for pending tasks to complete for invocation ID: " + invocationId);
    // Idempotent cleanup shared by the completion-ordered andThen (normal path) and doFinally
    // (disposal path): RxJava's doFinally notifies the downstream FIRST and runs its action
    // afterwards, so relying on it alone would let blockingAwait()/subscribers observe success
    // while finalization is still running. andThen(fromAction) runs the cleanup BEFORE the
    // returned Completable completes.
    Action cleanup =
        runOnce(
            () -> {
              // Mark the durable lifecycle token FIRST (before removing the processor), so any
              // continuation that later finds no mapping is guaranteed to observe the terminal
              // state. Outstanding continuations keep the token reachable through their captured
              // reference.
              if (run != null) {
                run.lifecycle.markFinalized();
              }
              // Remove by the pinned run handle, never by re-reading currentRuns: a resumed run
              // may have replaced the pinned run there, and its processor must not be closed.
              // Goes through removeProcessor so subclasses and tests can observe the removal.
              BatchProcessor processor = run == null ? null : removeProcessor(run);
              if (processor != null) {
                // closeAndFold drains under the SAME absolute deadline the pending-task wait
                // consumed from, so the total finalization is bounded by one shutdownTimeout.
                // Folding happens via the teardown callback, which fires when teardown ACTUALLY
                // completes (possibly after close() returns, if an in-flight flush owns the
                // resources past the deadline), so counters recorded by that last flush are never
                // lost.
                processor.closeAndFold(this::foldStats, finalizeDeadline);
              }
              TraceManager traceManager = run == null ? null : removeTraceManager(run);
              if (traceManager != null) {
                traceManager.clearStack();
              }
              logger.fine("Removing pending tasks for invocation ID: " + invocationId);
              if (run != null) {
                pendingTasks.remove(run);
              }
              if (run != null) {
                // Remember that the invocation's latest run ended, in a bounded cache, and release
                // the finished handle from currentRuns (unless a resumed run already replaced it).
                // Callbacks after the end are still dropped via the cache; a resume starts fresh.
                // Done inside compute so the identity check, the finished marker, and the removal
                // are atomic with startRun's compute.
                currentRuns.compute(
                    invocationId,
                    (id, current) -> {
                      if (current == run) {
                        recentlyFinishedInvocations.put(id, true);
                        return null;
                      }
                      return current;
                    });
              }
            });
    return tasksState
        .timeout(config.shutdownTimeout().toMillis(), MILLISECONDS)
        .doOnError(
            e -> {
              if (e instanceof TimeoutException) {
                logger.log(
                    Level.WARNING,
                    "Timeout while waiting for pending tasks to complete for invocation ID: "
                        + invocationId,
                    e);
              }
            })
        .onErrorComplete()
        .andThen(Completable.fromAction(cleanup))
        .doFinally(cleanup);
  }

  /** Wraps an action so repeated invocations (completion path + disposal path) run it once. */
  private static Action runOnce(Action delegate) {
    AtomicBoolean ran = new AtomicBoolean(false);
    return () -> {
      if (ran.compareAndSet(false, true)) {
        delegate.run();
      }
    };
  }

  /**
   * Drains the closer service's unstarted queue to a bounded reclaim owner, WITHOUT interrupting
   * active closes (they finish naturally on their daemon workers). The drained tasks' writers (each
   * holding an internal client and non-daemon append thread) must still be closed; one daemon
   * thread runs them sequentially, and the backlog is bounded by the writer permit cap.
   */
  private void drainQueuedWriterCloses() {
    List<Runnable> pending = new ArrayList<>();
    writerCloseExecutor.getQueue().drainTo(pending);
    reclaimPendingWriterCloses(pending);
  }

  private void reclaimPendingWriterCloses(List<Runnable> pending) {
    if (pending.isEmpty()) {
      return;
    }
    Thread reclaim =
        new Thread(
            () -> pending.forEach(Runnable::run),
            "bq-analytics-writer-close-reclaim-" + threadCounter.getAndIncrement());
    reclaim.setDaemon(true);
    reclaim.start();
  }

  private void foldStats(ImmutableMap<String, Long> stats) {
    droppedQueueFull.addAndGet(stats.getOrDefault("queue_full", 0L));
    droppedAppendError.addAndGet(stats.getOrDefault("append_error", 0L));
    droppedSerializationError.addAndGet(stats.getOrDefault("serialization_error", 0L));
    droppedAfterClose.addAndGet(stats.getOrDefault("after_close", 0L));
    droppedShutdownTimeout.addAndGet(stats.getOrDefault("shutdown_timeout", 0L));
  }

  void recordContentParseFailed() {
    contentParseFailed.incrementAndGet();
  }

  /**
   * Aggregated dropped-row counters across closed and still-live BatchProcessors, plus rows lost
   * before a processor existed ({@code writer_create_error}) or after their invocation was
   * finalized ({@code late_after_finalize}), and {@code content_parse_failed}. Non-zero values for
   * the drop counters indicate analytics rows that never reached BigQuery, whereas {@code
   * content_parse_failed} counts rows whose content failed to parse and were still written with the
   * {@code "[CONTENT_PARSE_FAILED]"} sentinel.
   */
  ImmutableMap<String, Long> getDropStats() {
    long queueFull = droppedQueueFull.get();
    long appendError = droppedAppendError.get();
    long serializationError = droppedSerializationError.get();
    long afterClose = droppedAfterClose.get();
    long shutdownTimeout = droppedShutdownTimeout.get();
    for (BatchProcessor processor : getBatchProcessors()) {
      ImmutableMap<String, Long> stats = processor.getDropStats();
      queueFull += stats.getOrDefault("queue_full", 0L);
      appendError += stats.getOrDefault("append_error", 0L);
      serializationError += stats.getOrDefault("serialization_error", 0L);
      afterClose += stats.getOrDefault("after_close", 0L);
      shutdownTimeout += stats.getOrDefault("shutdown_timeout", 0L);
    }
    return ImmutableMap.<String, Long>builder()
        .put("queue_full", queueFull)
        .put("append_error", appendError)
        .put("serialization_error", serializationError)
        .put("after_close", afterClose)
        .put("shutdown_timeout", shutdownTimeout)
        .put("writer_permit_exhausted", droppedWriterPermitExhausted.get())
        .put("writer_create_error", droppedWriterCreateError.get())
        .put("late_after_finalize", droppedAfterFinalize.get())
        .put("content_parse_failed", contentParseFailed.get())
        .buildOrThrow();
  }

  Completable close() {
    // ONE absolute deadline for the whole plugin shutdown: the pending-task wait, every
    // processor's drain, and executor termination all consume from the same shutdownTimeout
    // budget, so total shutdown is bounded by one timeout rather than one per phase/processor.
    // Deferred so the budget starts at subscription, not assembly.
    return Completable.defer(() -> closeInternal(Instant.now().plus(config.shutdownTimeout())));
  }

  private Completable closeInternal(Instant closeDeadline) {
    ImmutableList<CompletableFuture<Void>> tasks =
        pendingTasks.values().stream().flatMap(Set::stream).collect(toImmutableList());
    Completable tasksState = Completable.complete();
    if (tasks != null && !tasks.isEmpty()) {
      tasksState =
          Completable.fromCompletionStage(
              CompletableFuture.allOf(tasks.toArray(new CompletableFuture<?>[0])));
    }
    // Completion-ordered cleanup shared with the disposal path; see finalizeInvocation.
    Action cleanup =
        runOnce(
            () -> {
              // Publish the closing gate FIRST: creators observing it refuse admission (or
              // self-close after publication), so the drains below plus the creator-side
              // rechecks cover every interleaving from permit acquisition to publication.
              closing = true;
              // Finalize every run that still owns state, not only the invocation's current run:
              // an ending run can already have been replaced in currentRuns by a resumed run while
              // it is still waiting for its pending tasks, and its continuations must observe the
              // terminal state once its processor is closed below.
              for (RunHandle run : currentRuns.values()) {
                run.lifecycle.markFinalized();
              }
              for (RunHandle run : batchProcessors.keySet()) {
                run.lifecycle.markFinalized();
              }
              for (RunHandle run : traceManagers.keySet()) {
                run.lifecycle.markFinalized();
              }
              for (RunHandle run : pendingTasks.keySet()) {
                run.lifecycle.markFinalized();
              }
              currentRuns.clear();
              recentlyFinishedInvocations.invalidateAll();
              // Drain every registered writer lease: constructed writers dispatch to the closer
              // now; writers still mid-construction dispatch when their creator attaches them
              // (attachWriter returns closeRequested).
              for (WriterLease lease : liveLeases) {
                StreamWriter leasedWriter = lease.requestClose();
                if (leasedWriter != null) {
                  submitWriterClose(leasedWriter, lease);
                }
              }
              // Identity-remove each published processor while closing it: a creator racing
              // publication re-checks the closing gate and self-closes if it still owns the
              // mapping — exactly one party wins remove(id, processor), never neither. A blind
              // clear() could silently drop a processor published after this iteration.
              for (Map.Entry<RunHandle, BatchProcessor> entry : batchProcessors.entrySet()) {
                if (batchProcessors.remove(entry.getKey(), entry.getValue())) {
                  // Fold via the teardown callback; each drain consumes only the REMAINING
                  // shared budget, so N processors cannot take N timeouts.
                  entry.getValue().closeAndFold(this::foldStats, closeDeadline);
                }
              }
              for (TraceManager traceManager : getTraceManagers()) {
                traceManager.clearStack();
              }
              clearTraceManagers();

              if (writeClient != null) {
                try {
                  writeClient.close();
                } catch (RuntimeException e) {
                  logger.log(Level.WARNING, "Failed to close BigQueryWriteClient", e);
                }
              }
              try {
                executor.shutdown();
                offloadExecutor.shutdown();
                long remainingMillis =
                    java.time.Duration.between(Instant.now(), closeDeadline).toMillis();
                if (remainingMillis <= 0
                    || !executor.awaitTermination(remainingMillis, MILLISECONDS)) {
                  executor.shutdownNow();
                }
                remainingMillis =
                    java.time.Duration.between(Instant.now(), closeDeadline).toMillis();
                if (remainingMillis > 0) {
                  if (!offloadExecutor.awaitTermination(remainingMillis, MILLISECONDS)) {
                    offloadExecutor.shutdownNow();
                  }
                } else {
                  offloadExecutor.shutdownNow();
                }
                // Detached writer closes drain without interruption: active closes finish on
                // their daemon workers, and the unstarted queue transfers to a bounded reclaim
                // owner so no writer loses its cleanup owner.
                writerCloseExecutor.shutdown();
                remainingMillis =
                    java.time.Duration.between(Instant.now(), closeDeadline).toMillis();
                if (remainingMillis <= 0
                    || !writerCloseExecutor.awaitTermination(remainingMillis, MILLISECONDS)) {
                  // Deadline expired with closes still pending. Do NOT shutdownNow(): that would
                  // interrupt ACTIVE closes mid-join, leaving partially-closed writers with no
                  // retry. Instead drain the unstarted queue to a bounded reclaim owner; active
                  // closes run to natural completion on their daemon worker threads.
                  drainQueuedWriterCloses();
                }
              } catch (InterruptedException e) {
                executor.shutdownNow();
                offloadExecutor.shutdownNow();
                writerCloseExecutor.shutdown();
                drainQueuedWriterCloses();
                Thread.currentThread().interrupt();
              }

              try {
                if (offloader != null) {
                  offloader.close();
                }
              } catch (Exception e) {
                logger.log(Level.WARNING, "Failed to close GCS offloader", e);
              }
            });
    return tasksState
        .timeout(config.shutdownTimeout().toMillis(), MILLISECONDS)
        .doOnError(
            e -> {
              if (e instanceof TimeoutException) {
                logger.log(
                    Level.WARNING, "Timeout while waiting for pending tasks to complete.", e);
              }
            })
        .onErrorComplete()
        .andThen(Completable.fromAction(cleanup))
        .doFinally(cleanup);
  }
}
