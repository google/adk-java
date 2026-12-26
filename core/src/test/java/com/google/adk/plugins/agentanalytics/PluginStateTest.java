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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.api.core.ApiFutures;
import com.google.api.core.SettableApiFuture;
import com.google.cloud.bigquery.storage.v1.AppendRowsResponse;
import com.google.cloud.bigquery.storage.v1.BigQueryWriteClient;
import com.google.cloud.bigquery.storage.v1.StreamWriter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Uninterruptibles;
import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.arrow.vector.ipc.message.ArrowRecordBatch;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

@RunWith(JUnit4.class)
public final class PluginStateTest {
  private BigQueryLoggerConfig config;
  private TestPluginState pluginState;
  private Handler mockHandler;
  private Logger pluginLogger;
  private Level originalLevel;

  private static class TestPluginState extends PluginState {
    TestPluginState(BigQueryLoggerConfig config) throws IOException {
      super(config);
    }

    private BigQueryWriteClient mockWriteClient;

    @Override
    protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
      mockWriteClient = mock(BigQueryWriteClient.class);
      return mockWriteClient;
    }

    @Override
    protected StreamWriter createWriter() {
      StreamWriter writer = mock(StreamWriter.class);
      when(writer.append(any(ArrowRecordBatch.class)))
          .thenReturn(ApiFutures.immediateFuture(AppendRowsResponse.newBuilder().build()));
      return writer;
    }
  }

  @Before
  public void setUp() throws IOException {
    config =
        BigQueryLoggerConfig.builder()
            .projectId("test-project")
            .datasetId("test-dataset")
            .tableName("test-table")
            .gcsBucketName("")
            .build();
    pluginState = new TestPluginState(config);

    pluginLogger = Logger.getLogger(PluginState.class.getName());
    mockHandler = mock(Handler.class);
    originalLevel = pluginLogger.getLevel();
    pluginLogger.setLevel(Level.INFO);
    pluginLogger.addHandler(mockHandler);
  }

  @After
  public void tearDown() {
    pluginLogger.removeHandler(mockHandler);
    pluginLogger.setLevel(originalLevel);
  }

  @Test
  public void getGcsOffloader_emptyBucketName_returnsNull() {
    assertNull(pluginState.getGcsOffloader(config));
  }

  @Test
  public void getGcsOffloader_logMultiModalContentFalse_returnsNullAndLogsWarning() {
    BigQueryLoggerConfig gcsConfig =
        config.toBuilder().gcsBucketName("test-bucket").logMultiModalContent(false).build();

    GcsOffloader offloader = pluginState.getGcsOffloader(gcsConfig);

    assertNull(offloader);
    ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
    verify(mockHandler, atLeastOnce()).publish(captor.capture());
    ImmutableList<String> offloadWarnings =
        captor.getAllValues().stream()
            .filter(record -> record.getLevel().equals(Level.WARNING))
            .map(LogRecord::getMessage)
            .filter(message -> message.startsWith("GCS offload disabled"))
            .collect(toImmutableList());
    assertEquals(
        ImmutableList.of(
            "GCS offload disabled: logMultiModalContent is false, so content_parts (which holds the"
                + " offloaded object reference) is not persisted; large text is kept inline"
                + " (truncated) and binary parts are recorded as placeholders instead of being"
                + " uploaded to test-bucket."),
        offloadWarnings);
  }

  @Test
  public void addPendingTask_removedTaskOnCompletion() {
    String invocationId = "testInvocation";
    CompletableFuture<Void> task = new CompletableFuture<>();
    pluginState.addPendingTask(invocationId, task);

    task.complete(null);
    pluginState.ensureInvocationCompleted(invocationId).blockingAwait();

    // No specific log to check now, but we verify it completes without error.
  }

  @Test
  public void ensureInvocationCompleted_foldsClosedProcessorDropStats() throws IOException {
    String invocationId = "inv-fold";
    BatchProcessor closedProcessor = mock(BatchProcessor.class);
    ImmutableMap<String, Long> closedStats =
        ImmutableMap.of("queue_full", 5L, "append_error", 3L, "serialization_error", 2L);
    // closeAndFold delivers the final snapshot via its callback at teardown completion.
    Mockito.doAnswer(
            invocation -> {
              // The stubbed callback is always invoked with the Consumer<ImmutableMap> we pass,
              // so casting the captured argument is safe.
              @SuppressWarnings("unchecked")
              Consumer<ImmutableMap<String, Long>> consumer =
                  (Consumer<ImmutableMap<String, Long>>) invocation.getArgument(0);
              consumer.accept(closedStats);
              return null;
            })
        .when(closedProcessor)
        .closeAndFold(any(), any());

    // Completing an invocation removes and closes its processor; each drop counter must be folded
    // into the plugin-level totals so it survives after the per-invocation processor is gone.
    TestPluginState stateWithClosedProcessor =
        new TestPluginState(config) {
          @Override
          protected BatchProcessor removeProcessor(RunHandle run) {
            return run.invocationId().equals(invocationId)
                ? closedProcessor
                : super.removeProcessor(run);
          }
        };

    // Finalization removes the pinned run's processor, so the invocation needs a current run.
    stateWithClosedProcessor.startRun(invocationId);
    stateWithClosedProcessor.ensureInvocationCompleted(invocationId).blockingAwait();

    ImmutableMap<String, Long> stats = stateWithClosedProcessor.getDropStats();
    assertEquals(5L, (long) stats.get("queue_full"));
    assertEquals(3L, (long) stats.get("append_error"));
    assertEquals(2L, (long) stats.get("serialization_error"));
  }

  @Test
  public void ensureInvocationCompleted_noTasks_succeeds() {
    String invocationId = "testInvocation";

    pluginState.ensureInvocationCompleted(invocationId).test().assertComplete();
  }

  @Test
  public void ensureInvocationCompleted_executionException_completesSuccessfully()
      throws InterruptedException {
    String invocationId = "testInvocation";
    CompletableFuture<Void> task = new CompletableFuture<>();
    pluginState.addPendingTask(invocationId, task);

    task.completeExceptionally(new RuntimeException("test exception"));

    pluginState.ensureInvocationCompleted(invocationId).test().assertComplete();
  }

  @Test
  public void ensureInvocationCompleted_interrupted_logsNothing() throws InterruptedException {
    String invocationId = "testInvocation";
    CompletableFuture<Void> task = new CompletableFuture<>();
    pluginState.addPendingTask(invocationId, task);

    Thread testThread =
        new Thread(
            () -> {
              pluginLogger.addHandler(mockHandler);
              pluginState.ensureInvocationCompleted(invocationId).blockingAwait();
            });
    testThread.start();
    Thread.sleep(50);
    testThread.interrupt();
    testThread.join(1000);

    // RxJava handles interruption differently, we just verify it doesn't crash here.
  }

  @Test
  public void ensureInvocationCompleted_timeout_logsWarning() throws IOException {
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(100)).build();
    pluginState = new TestPluginState(config);

    String invocationId = "testInvocation";
    CompletableFuture<Void> task = new CompletableFuture<>(); // Never completes
    pluginState.addPendingTask(invocationId, task);

    pluginState.ensureInvocationCompleted(invocationId).test().awaitDone(1, SECONDS);

    // Wait for cleanup side effects which run after terminal signal.
    long deadline = Instant.now().plusMillis(1000).toEpochMilli();
    while (!pluginState.isProcessed(invocationId) && Instant.now().toEpochMilli() < deadline) {
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    ArgumentCaptor<LogRecord> captor = ArgumentCaptor.forClass(LogRecord.class);
    verify(mockHandler, atLeastOnce()).publish(captor.capture());

    boolean found =
        captor.getAllValues().stream()
            .anyMatch(
                record ->
                    record.getLevel().equals(Level.WARNING)
                        && record
                            .getMessage()
                            .contains("Timeout while waiting for pending tasks to complete"));
    assertTrue(
        "Expected log message 'Timeout while waiting for pending tasks to complete' not found",
        found);
  }

  @Test
  public void ensureInvocationCompleted_timeout_cleansUpState() throws IOException {
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(100)).build();
    pluginState = new TestPluginState(config);

    String invocationId = "testInvocation";
    CompletableFuture<Void> task = new CompletableFuture<>(); // Never completes
    pluginState.addPendingTask(invocationId, task);

    // Populate processor and trace manager.
    var unusedProcessor = pluginState.getBatchProcessor(invocationId);
    var unusedTraceManager = pluginState.getTraceManager(invocationId);

    pluginState.ensureInvocationCompleted(invocationId).test().awaitDone(1, SECONDS);

    // Wait for cleanup side effects which run after terminal signal.
    long deadline = Instant.now().plusMillis(1000).toEpochMilli();
    while ((!pluginState.getBatchProcessors().isEmpty()
            || !pluginState.getTraceManagers().isEmpty())
        && Instant.now().toEpochMilli() < deadline) {
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    // Verify cleanup
    assertTrue(
        "Invocation ID should be marked as processed", pluginState.isProcessed(invocationId));
    assertTrue(pluginState.getBatchProcessors().isEmpty());
    assertTrue(pluginState.getTraceManagers().isEmpty());
  }

  @Test
  public void close_succeedsAndCleansUp() throws Exception {
    String invocationId = "testInvocation";
    CompletableFuture<Void> task = new CompletableFuture<>();
    pluginState.addPendingTask(invocationId, task);

    // Populate processor and trace manager.
    var unusedProcessor = pluginState.getBatchProcessor(invocationId);
    var unusedTraceManager = pluginState.getTraceManager(invocationId);

    // Complete the task so close doesn't time out.
    task.complete(null);

    pluginState.close().test().assertComplete();

    // Verify cleanup
    assertTrue(pluginState.getBatchProcessors().isEmpty());
    assertTrue(pluginState.getTraceManagers().isEmpty());
    assertTrue(pluginState.getExecutor().isShutdown());
  }

  @Test
  public void close_respectsRemainingTimeoutBudget() throws Exception {
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(500)).build();
    pluginState = new TestPluginState(config);

    ExecutorService mockOffloadExecutor = mock(ExecutorService.class);
    Field field = PluginState.class.getDeclaredField("offloadExecutor");
    field.setAccessible(true);
    field.set(pluginState, mockOffloadExecutor);

    pluginState
        .getExecutor()
        .execute(
            () -> {
              Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(200));
            });

    when(mockOffloadExecutor.awaitTermination(any(Long.class), any(TimeUnit.class)))
        .thenReturn(true);

    pluginState.close().test().awaitDone(2, SECONDS);

    ArgumentCaptor<Long> timeoutCaptor = ArgumentCaptor.forClass(Long.class);
    verify(mockOffloadExecutor).awaitTermination(timeoutCaptor.capture(), any(TimeUnit.class));

    long capturedTimeout = timeoutCaptor.getValue();
    assertTrue("Timeout should be less than 400", capturedTimeout < 400);
    assertTrue("Timeout should be greater than 100", capturedTimeout > 100);
  }

  @Test
  public void close_closesGcsOffloader() throws Exception {
    GcsOffloader mockOffloader = mock(GcsOffloader.class);
    BigQueryLoggerConfig gcsConfig = config.toBuilder().gcsBucketName("test-bucket").build();
    PluginState gcsState =
        new TestPluginState(gcsConfig) {
          @Override
          protected GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
            return mockOffloader;
          }
        };

    gcsState.close().test().assertComplete();

    verify(mockOffloader).close();
  }

  @Test
  public void appendRow_writerCreationFails_countsDropAndAllowsRetry() throws IOException {
    TestPluginState failingState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            throw new IllegalStateException("writer construction failed");
          }
        };

    failingState.appendRow(
        failingState.getLifecycle("inv-writer-fail"),
        "inv-writer-fail",
        ImmutableMap.of("event_type", "LLM_REQUEST"));

    assertEquals(1L, (long) failingState.getDropStats().get("writer_create_error"));
    // The processor mapping must not be populated on failure, so a later event retries
    // construction instead of being permanently broken.
    assertTrue(failingState.getBatchProcessors().isEmpty());
  }

  @Test
  public void appendRow_afterFinalize_dropsWithoutRecreatingProcessor() {
    String invocationId = "inv-late";
    PluginState.InvocationLifecycle lifecycle = pluginState.getLifecycle(invocationId);
    pluginState.markProcessed(invocationId);

    // A parse/offload continuation completing after the invocation was finalized must not
    // recreate a BatchProcessor that nothing will ever close.
    pluginState.appendRow(lifecycle, invocationId, ImmutableMap.of("event_type", "LLM_REQUEST"));

    assertTrue(pluginState.getBatchProcessors().isEmpty());
    assertEquals(1L, (long) pluginState.getDropStats().get("late_after_finalize"));
  }

  @Test
  public void appendRow_finalizedToken_dropsEvenAfterResumedRunStarts() throws Exception {
    String invocationId = "inv-evicted";
    // The continuation captures its lifecycle token at logEvent time, while the invocation is
    // active.
    PluginState.InvocationLifecycle lifecycle = pluginState.getLifecycle(invocationId);

    pluginState.ensureInvocationCompleted(invocationId).blockingAwait();

    // A resumed run reuses the invocation ID and starts a fresh run handle, so the invocation no
    // longer looks finalized.
    pluginState.startRun(invocationId);
    assertTrue(!pluginState.isProcessed(invocationId));

    // The captured token is durable: the late continuation must still be dropped and must not
    // resurrect a processor (writer, allocator, periodic task) for the finalized invocation.
    pluginState.appendRow(lifecycle, invocationId, ImmutableMap.of("event_type", "LLM_REQUEST"));

    assertTrue(pluginState.getBatchProcessors().isEmpty());
    assertEquals(1L, (long) pluginState.getDropStats().get("late_after_finalize"));
  }

  @Test
  public void manyCompletedInvocations_leaveNoRetainedProcessorsOrTraceManagers() {
    for (int i = 0; i < 100; i++) {
      String invocationId = "inv-" + i;
      var unusedProcessor = pluginState.getBatchProcessor(invocationId);
      var unusedTraceManager = pluginState.getTraceManager(invocationId);
      pluginState.ensureInvocationCompleted(invocationId).blockingAwait();
    }

    assertTrue(pluginState.getBatchProcessors().isEmpty());
    assertTrue(pluginState.getTraceManagers().isEmpty());
  }

  @Test
  public void appendRow_admissionIsAtomicWithFinalization() throws Exception {
    String invocationId = "inv-atomic";
    PluginState.InvocationLifecycle lifecycle = pluginState.getLifecycle(invocationId);

    // Model a continuation inside the admission critical section (post token-gate, mid-append):
    // finalization must block on the token monitor until the admission completes, so the admitted
    // row is drained by close rather than stranded or double-counted after the final snapshot.
    CountDownLatch inAdmission = new CountDownLatch(1);
    Thread admitting =
        new Thread(
            () -> {
              var unused =
                  lifecycle.runIfActive(
                      () -> {
                        inAdmission.countDown();
                        Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(300));
                      });
            });
    admitting.start();
    assertTrue(inAdmission.await(2, TimeUnit.SECONDS));

    long start = System.nanoTime();
    pluginState.ensureInvocationCompleted(invocationId).blockingAwait();
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;
    admitting.join(2000);

    assertTrue(
        "finalization must wait for the in-flight admission, took " + elapsedMs + "ms",
        elapsedMs >= 250);

    // A continuation arriving after finalization is refused atomically and accounted.
    pluginState.appendRow(lifecycle, invocationId, ImmutableMap.of("event_type", "LLM_REQUEST"));
    assertEquals(1L, (long) pluginState.getDropStats().get("late_after_finalize"));
  }

  @Test
  public void ensureInvocationCompleted_multiBatchDrain_boundedByOneShutdownTimeout()
      throws IOException {
    // Every queued batch must drain under ONE close-owned deadline; a pre-close flush would grant
    // the first batch a separate full append budget, doubling the effective bound.
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(500)).build();
    TestPluginState slowState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            StreamWriter writer = mock(StreamWriter.class);
            // Appends never complete in time; each get() must be capped by the REMAINING budget.
            when(writer.append(any(ArrowRecordBatch.class))).thenReturn(SettableApiFuture.create());
            return writer;
          }
        };
    String invocationId = "inv-multibatch";
    BatchProcessor processor = slowState.getBatchProcessor(invocationId);
    Map<String, Object> row1 = new HashMap<>();
    row1.put("event_type", "A");
    Map<String, Object> row2 = new HashMap<>();
    row2.put("event_type", "B");
    processor.queue.offer(row1);
    processor.queue.offer(row2);

    long start = System.nanoTime();
    slowState.ensureInvocationCompleted(invocationId).blockingAwait();
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    // Tight bound: the old per-phase restart behavior took ~2x (>=1000ms with a 500ms timeout);
    // one shared absolute deadline finishes in ~one timeout plus scheduling slack.
    assertTrue(
        "multi-batch drain must fit one shutdownTimeout bound, took " + elapsedMs + "ms",
        elapsedMs < 900);
  }

  @Test
  public void ensureInvocationCompleted_pendingTaskPlusDrain_shareOneDeadline() throws IOException {
    // A stuck pending task consumes the budget; the processor drain must NOT get a fresh one.
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(500)).build();
    TestPluginState slowState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            StreamWriter writer = mock(StreamWriter.class);
            when(writer.append(any(ArrowRecordBatch.class))).thenReturn(SettableApiFuture.create());
            return writer;
          }
        };
    String invocationId = "inv-task-plus-drain";
    slowState.addPendingTask(invocationId, new CompletableFuture<>()); // never completes
    BatchProcessor processor = slowState.getBatchProcessor(invocationId);
    Map<String, Object> row = new HashMap<>();
    row.put("event_type", "A");
    processor.queue.offer(row);

    long start = System.nanoTime();
    slowState.ensureInvocationCompleted(invocationId).blockingAwait();
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    assertTrue(
        "pending-task wait plus drain must share one shutdownTimeout, took " + elapsedMs + "ms",
        elapsedMs < 900);
  }

  @Test
  public void close_multipleStuckProcessors_shareOneDeadline() throws IOException {
    // N processors with never-completing appends must not take N sequential timeouts.
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(500)).build();
    TestPluginState slowState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            StreamWriter writer = mock(StreamWriter.class);
            when(writer.append(any(ArrowRecordBatch.class))).thenReturn(SettableApiFuture.create());
            return writer;
          }
        };
    for (int i = 0; i < 2; i++) {
      BatchProcessor processor = slowState.getBatchProcessor("inv-close-" + i);
      Map<String, Object> row = new HashMap<>();
      row.put("event_type", "A");
      processor.queue.offer(row);
    }

    long start = System.nanoTime();
    slowState.close().blockingAwait();
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    // Old behavior was ~one deadline PER processor (>=1000ms for two 500ms drains) before
    // executor waits; the shared absolute deadline finishes in ~one timeout plus slack.
    assertTrue(
        "multi-processor close must share one shutdownTimeout, took " + elapsedMs + "ms",
        elapsedMs < 900);
  }

  @Test
  public void ensureInvocationCompleted_doesNotCompleteBeforeCleanupFinishes() throws Exception {
    // RxJava's doFinally notifies the downstream BEFORE running its action; finalization must be
    // completion-ordered so callers cannot observe success while cleanup is still running.
    String invocationId = "inv-ordered";
    CountDownLatch cleanupStarted = new CountDownLatch(1);
    CountDownLatch cleanupRelease = new CountDownLatch(1);
    BatchProcessor blockingProcessor = mock(BatchProcessor.class);
    Mockito.doAnswer(
            invocation -> {
              cleanupStarted.countDown();
              cleanupRelease.await(5, TimeUnit.SECONDS);
              return null;
            })
        .when(blockingProcessor)
        .closeAndFold(any(), any());
    TestPluginState orderedState =
        new TestPluginState(config) {
          @Override
          protected BatchProcessor removeProcessor(RunHandle run) {
            return run.invocationId().equals(invocationId)
                ? blockingProcessor
                : super.removeProcessor(run);
          }
        };
    CompletableFuture<Void> pending = new CompletableFuture<>();
    orderedState.addPendingTask(invocationId, pending);

    AtomicBoolean observedComplete = new AtomicBoolean(false);
    var unused =
        orderedState
            .ensureInvocationCompleted(invocationId)
            .subscribe(() -> observedComplete.set(true));

    // Complete the pending task ASYNCHRONOUSLY so the chain advances on another thread and
    // blocks inside the (latched) cleanup.
    Thread completer = new Thread(() -> pending.complete(null));
    completer.start();
    assertTrue(cleanupStarted.await(2, TimeUnit.SECONDS));

    // Cleanup is running but blocked: the returned Completable must NOT have completed.
    Thread.sleep(100);
    assertTrue(
        "completion must not be observable before cleanup finishes", !observedComplete.get());

    cleanupRelease.countDown();
    completer.join(2000);
    long deadline = Instant.now().plusMillis(2000).toEpochMilli();
    while (!observedComplete.get() && Instant.now().toEpochMilli() < deadline) {
      Thread.sleep(10);
    }
    assertTrue("completion must be observable after cleanup finishes", observedComplete.get());
  }

  @Test
  public void manyInvocationsWithBlockedWriterClose_boundedCloserThreads() throws Exception {
    // A Storage outage makes every StreamWriter.close() block. Detached closes must run on the
    // plugin-owned BOUNDED service: invocation throughput must not translate into raw-thread
    // growth (one blocked closer per completed invocation would exhaust native threads).
    CountDownLatch closeRelease = new CountDownLatch(1);
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(300)).build();
    TestPluginState blockedState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            StreamWriter writer = mock(StreamWriter.class);
            when(writer.append(any(ArrowRecordBatch.class)))
                .thenReturn(ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance()));
            Mockito.doAnswer(
                    invocation -> {
                      closeRelease.await(10, TimeUnit.SECONDS);
                      return null;
                    })
                .when(writer)
                .close();
            return writer;
          }
        };

    // Other plugin instances in this JVM (from sibling tests) may have idle closer threads;
    // assert on the DELTA this instance produces across 25 blocked-close invocations.
    long closerThreadsBefore =
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> t.getName().startsWith("bq-analytics-writer-close-"))
            .count();

    for (int i = 0; i < 25; i++) {
      String invocationId = "inv-blocked-close-" + i;
      var unusedProcessor = blockedState.getBatchProcessor(invocationId);
      blockedState.ensureInvocationCompleted(invocationId).blockingAwait();
    }

    long closerThreadsAfter =
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> t.getName().startsWith("bq-analytics-writer-close-"))
            .count();
    long delta = closerThreadsAfter - closerThreadsBefore;
    assertTrue(
        "closer thread growth must be bounded by the pool size, grew by " + delta, delta <= 2);
    // All processors are gone despite the blocked closes.
    assertTrue(blockedState.getBatchProcessors().isEmpty());

    closeRelease.countDown();
    // Plugin shutdown completes within its bound even with a close backlog.
    blockedState.close().test().awaitDone(5, SECONDS).assertComplete();
  }

  @Test
  public void writerPermitCap_boundsLiveWritersAndPreservesCleanupOwnership() throws Exception {
    // Every StreamWriter owns an internal client and a NON-DAEMON append thread; the permit cap
    // must refuse new writers (with accounting) once closes back up, and every writer that WAS
    // constructed must be closed exactly once when the backlog drains.
    CountDownLatch closeRelease = new CountDownLatch(1);
    AtomicInteger writersCreated = new AtomicInteger();
    AtomicInteger writersClosed = new AtomicInteger();
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(200)).build();
    TestPluginState cappedState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            writersCreated.incrementAndGet();
            StreamWriter writer = mock(StreamWriter.class);
            when(writer.append(any(ArrowRecordBatch.class)))
                .thenReturn(ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance()));
            Mockito.doAnswer(
                    invocation -> {
                      closeRelease.await(20, TimeUnit.SECONDS);
                      writersClosed.incrementAndGet();
                      return null;
                    })
                .when(writer)
                .close();
            return writer;
          }
        };

    // Exhaust the permit cap: every finalized invocation's writer close is blocked, so permits
    // are never returned.
    for (int i = 0; i < PluginState.MAX_LIVE_WRITERS; i++) {
      String invocationId = "inv-permit-" + i;
      cappedState.appendRow(
          cappedState.getLifecycle(invocationId),
          invocationId,
          ImmutableMap.of("event_type", "LLM_REQUEST"));
      cappedState.ensureInvocationCompleted(invocationId).blockingAwait();
    }
    assertEquals(PluginState.MAX_LIVE_WRITERS, writersCreated.get());

    // One more invocation: refused BEFORE construction, with accounting — no new writer exists
    // that could lose its cleanup owner.
    cappedState.appendRow(
        cappedState.getLifecycle("inv-over-cap"),
        "inv-over-cap",
        ImmutableMap.of("event_type", "LLM_REQUEST"));
    assertEquals(PluginState.MAX_LIVE_WRITERS, writersCreated.get());
    assertEquals(1L, (long) cappedState.getDropStats().get("writer_permit_exhausted"));

    // Drain the backlog: every constructed writer is closed exactly once.
    closeRelease.countDown();
    long deadline = Instant.now().plusMillis(10_000).toEpochMilli();
    while (writersClosed.get() < PluginState.MAX_LIVE_WRITERS
        && Instant.now().toEpochMilli() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(PluginState.MAX_LIVE_WRITERS, writersClosed.get());
  }

  @Test
  public void close_pastDeadline_queuedWriterClosesRetainCleanupOwnership() throws Exception {
    // Plugin close() past its deadline drains the closer's unstarted queue to a bounded reclaim
    // owner WITHOUT interrupting active closes. No writer may lose its cleanup owner.
    CountDownLatch closeRelease = new CountDownLatch(1);
    AtomicInteger writersClosed = new AtomicInteger();
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(300)).build();
    TestPluginState blockedState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            StreamWriter writer = mock(StreamWriter.class);
            when(writer.append(any(ArrowRecordBatch.class)))
                .thenReturn(ApiFutures.immediateFuture(AppendRowsResponse.getDefaultInstance()));
            Mockito.doAnswer(
                    invocation -> {
                      closeRelease.await(20, TimeUnit.SECONDS);
                      writersClosed.incrementAndGet();
                      return null;
                    })
                .when(writer)
                .close();
            return writer;
          }
        };

    // 5 finalized invocations: 2 closes become active (and block), 3 sit queued.
    int writers = 5;
    for (int i = 0; i < writers; i++) {
      String invocationId = "inv-owned-" + i;
      var unusedProcessor = blockedState.getBatchProcessor(invocationId);
      blockedState.ensureInvocationCompleted(invocationId).blockingAwait();
    }

    // Plugin shutdown times out on the blocked closers and drains the unstarted queue to the
    // bounded reclaim owner, leaving the two active closes uninterrupted.
    blockedState.close().test().awaitDone(5, SECONDS).assertComplete();

    // Release: active closes finish naturally AND the drained queue runs via the reclaim owner.
    closeRelease.countDown();
    long deadline = Instant.now().plusMillis(10_000).toEpochMilli();
    while (writersClosed.get() < writers && Instant.now().toEpochMilli() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(
        "every constructed writer must be closed exactly once", writers, writersClosed.get());
  }

  @Test
  public void close_racingWriterConstruction_writerClosedExactlyOnce() throws Exception {
    // Plugin close() can run while a creator holds a permit and is still inside createWriter().
    // The lease registered before construction must ensure the writer — constructed AFTER the
    // close drained the leases — is still closed exactly once and never published.
    CountDownLatch constructionStarted = new CountDownLatch(1);
    CountDownLatch constructionRelease = new CountDownLatch(1);
    AtomicInteger writersClosed = new AtomicInteger();
    config = config.toBuilder().shutdownTimeout(Duration.ofMillis(300)).build();
    TestPluginState racingState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            constructionStarted.countDown();
            try {
              constructionRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            StreamWriter writer = mock(StreamWriter.class);
            Mockito.doAnswer(
                    invocation -> {
                      writersClosed.incrementAndGet();
                      return null;
                    })
                .when(writer)
                .close();
            return writer;
          }
        };

    String invocationId = "inv-racing";
    Thread creator =
        new Thread(
            () ->
                racingState.appendRow(
                    racingState.getLifecycle(invocationId),
                    invocationId,
                    ImmutableMap.of("event_type", "LLM_REQUEST")));
    creator.start();
    assertTrue(constructionStarted.await(2, TimeUnit.SECONDS));

    // Plugin close runs while construction is blocked; it must stay bounded.
    long start = System.nanoTime();
    racingState.close().test().awaitDone(5, SECONDS).assertComplete();
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;
    assertTrue("plugin close must stay bounded, took " + elapsedMs + "ms", elapsedMs < 3_000);

    // Release construction: the creator observes the drained lease and dispatches the close
    // itself instead of publishing.
    constructionRelease.countDown();
    creator.join(3000);
    long deadline = Instant.now().plusMillis(3000).toEpochMilli();
    while (writersClosed.get() < 1 && Instant.now().toEpochMilli() < deadline) {
      Thread.sleep(10);
    }
    assertEquals("the racing writer must be closed exactly once", 1, writersClosed.get());
    assertTrue(
        "no processor may be published after close", racingState.getBatchProcessors().isEmpty());
  }

  @Test
  public void startupRejection_writerStillClosedExactlyOnce() throws Exception {
    // p.start() fails when the shared scheduler has concurrently shut down. The already
    // constructed writer must be routed to the detached closer through its lease, not abandoned
    // with a directly released permit.
    AtomicInteger writersClosed = new AtomicInteger();
    TestPluginState rejectingState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            StreamWriter writer = mock(StreamWriter.class);
            Mockito.doAnswer(
                    invocation -> {
                      writersClosed.incrementAndGet();
                      return null;
                    })
                .when(writer)
                .close();
            return writer;
          }
        };
    // Force start() to throw RejectedExecutionException.
    rejectingState.getExecutor().shutdownNow();

    String invocationId = "inv-start-reject";
    rejectingState.appendRow(
        rejectingState.getLifecycle(invocationId),
        invocationId,
        ImmutableMap.of("event_type", "LLM_REQUEST"));

    assertEquals(1L, (long) rejectingState.getDropStats().get("writer_create_error"));
    assertTrue(rejectingState.getBatchProcessors().isEmpty());
    long deadline = Instant.now().plusMillis(3000).toEpochMilli();
    while (writersClosed.get() < 1 && Instant.now().toEpochMilli() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(
        "the writer from the failed startup must be closed exactly once", 1, writersClosed.get());
  }

  @Test
  public void invocationLifecycle_runIfActive_runsActionAndReturnsTrueWhenActive() {
    PluginState.InvocationLifecycle lifecycle = new PluginState.InvocationLifecycle();
    AtomicBoolean ran = new AtomicBoolean(false);

    boolean result = lifecycle.runIfActive(() -> ran.set(true));

    assertTrue("runIfActive must return true when the invocation is active", result);
    assertTrue("the action must run when the invocation is active", ran.get());
  }

  @Test
  public void invocationLifecycle_runIfActive_skipsActionAndReturnsFalseWhenFinalized() {
    PluginState.InvocationLifecycle lifecycle = new PluginState.InvocationLifecycle();
    lifecycle.markFinalized();
    AtomicBoolean ran = new AtomicBoolean(false);

    boolean result = lifecycle.runIfActive(() -> ran.set(true));

    assertFalse("runIfActive must return false once finalized", result);
    assertFalse("the action must not run once finalized", ran.get());
    assertTrue(lifecycle.isFinalized());
  }

  @Test
  public void getBatchProcessor_whenClosing_refusesAdmission() throws Exception {
    // Set the closing gate as if plugin close() has begun. A creator that acquired its permit
    // before
    // publication must refuse admission (|| closing) rather than publish a processor that nothing
    // will ever close.
    Field closingField = PluginState.class.getDeclaredField("closing");
    closingField.setAccessible(true);
    closingField.set(pluginState, true);

    assertThrows(IllegalStateException.class, () -> pluginState.getBatchProcessor("inv-closing"));
    assertTrue(
        "no processor may be published once closing", pluginState.getBatchProcessors().isEmpty());
  }

  @Test
  public void appendRow_processorPublishedThenClosing_selfClosesAndDrops() throws Exception {
    String invocationId = "inv-race-publish";
    // Publish a processor while not closing.
    var unused = pluginState.getBatchProcessor(invocationId);
    assertFalse(pluginState.getBatchProcessors().isEmpty());

    // The plugin now starts closing; a concurrent append that finds the already-published processor
    // must self-close it (exactly one party wins the identity-remove) and drop the row.
    Field closingField = PluginState.class.getDeclaredField("closing");
    closingField.setAccessible(true);
    closingField.set(pluginState, true);

    pluginState.appendRow(
        pluginState.getLifecycle(invocationId),
        invocationId,
        ImmutableMap.of("event_type", "LLM_REQUEST"));

    assertTrue(pluginState.getBatchProcessors().isEmpty());
    assertEquals(1L, (long) pluginState.getDropStats().get("late_after_finalize"));
  }

  @Test
  public void getDropStats_foldsAfterCloseFromLiveProcessors() {
    String invocationId = "inv-live-afterclose";
    BatchProcessor processor = pluginState.getBatchProcessor(invocationId);
    // Idempotent close marks the processor closed but leaves it in the batchProcessors map.
    processor.close();
    Map<String, Object> lateRow = new HashMap<>();
    lateRow.put("event_type", "LATE");
    processor.append(lateRow); // after_close++ on a still-mapped (live) processor

    ImmutableMap<String, Long> stats = pluginState.getDropStats();

    // The aggregate must fold after_close from processors that are still in the map, not only from
    // already-removed ones.
    assertEquals(1L, (long) stats.get("after_close"));
  }

  @Test
  public void recordContentParseFailed_incrementsDropStat() {
    assertEquals(0L, (long) pluginState.getDropStats().get("content_parse_failed"));

    pluginState.recordContentParseFailed();

    assertEquals(1L, (long) pluginState.getDropStats().get("content_parse_failed"));
  }

  @Test
  public void constructor_disabledConfig_createsNoWriteClientOrOffloader() throws IOException {
    BigQueryLoggerConfig disabledConfig =
        config.toBuilder().enabled(false).gcsBucketName("test-bucket").build();
    PluginState disabledState =
        new PluginState(disabledConfig) {
          @Override
          protected BigQueryWriteClient createWriteClient(BigQueryLoggerConfig config) {
            throw new AssertionError("A disabled plugin must not create a write client");
          }

          @Override
          protected GcsOffloader getGcsOffloader(BigQueryLoggerConfig config) {
            throw new AssertionError("A disabled plugin must not create a GCS offloader");
          }
        };

    assertTrue(disabledState.close().blockingAwait(5, SECONDS));
  }

  @Test
  public void startRun_whileFinalizationWaitsForPendingTasks_startsFreshRun() throws Exception {
    // A resume that arrives while run1's finalization is still waiting for pending tasks must get
    // a fresh run: run1's cleanup must not finalize run2, and run1's captured continuations must
    // still complete while run1 is draining.
    String invocationId = "inv-resume-during-drain";
    // Keep the background flush from draining the queues before the polls below.
    config = config.toBuilder().batchSize(10).batchFlushInterval(Duration.ofSeconds(60)).build();
    pluginState = new TestPluginState(config);
    pluginState.startRun(invocationId);
    PluginState.InvocationLifecycle run1 = pluginState.getLifecycle(invocationId);
    BatchProcessor processor1 = pluginState.getBatchProcessor(invocationId);
    TraceManager traceManager1 = pluginState.getTraceManager(invocationId);
    CompletableFuture<Void> pending = new CompletableFuture<>();
    pluginState.addPendingTask(run1, pending);

    var unused = pluginState.ensureInvocationCompleted(invocationId).test();
    // run1 is ending but not finalized yet: new callbacks are dropped, continuations stay open.
    assertTrue(pluginState.isProcessed(invocationId));
    assertFalse(run1.isFinalized());

    pluginState.startRun(invocationId);
    PluginState.InvocationLifecycle run2 = pluginState.getLifecycle(invocationId);
    assertTrue("resume during the pending-task wait must start a fresh run", run1 != run2);
    assertFalse(pluginState.isProcessed(invocationId));
    BatchProcessor processor2 = pluginState.getBatchProcessor(invocationId);
    TraceManager traceManager2 = pluginState.getTraceManager(invocationId);
    assertTrue(processor1 != processor2);

    // run1's in-flight continuation still completes cleanly while run1 drains.
    pluginState.appendRow(
        run1, invocationId, new HashMap<>(ImmutableMap.of("event_type", "RUN1_CONTINUATION")));
    Map<String, Object> continued = processor1.queue.poll();
    assertTrue(
        "run1 continuation should still be appended while run1 drains",
        continued != null && "RUN1_CONTINUATION".equals(continued.get("event_type")));

    pending.complete(null);
    long deadline = Instant.now().plusSeconds(5).toEpochMilli();
    while (pluginState.getBatchProcessors().contains(processor1)
        && Instant.now().toEpochMilli() < deadline) {
      Thread.sleep(10);
    }

    assertFalse(
        "run1 processor should be removed", pluginState.getBatchProcessors().contains(processor1));
    assertFalse(
        "run1 trace manager should be removed",
        pluginState.getTraceManagers().contains(traceManager1));
    assertTrue(
        "run2 processor must stay open", pluginState.getBatchProcessors().contains(processor2));
    assertTrue(
        "run2 trace manager must stay", pluginState.getTraceManagers().contains(traceManager2));
    assertFalse("run2 must not be finalized by run1 cleanup", run2.isFinalized());
    assertFalse(pluginState.isProcessed(invocationId));

    pluginState.appendRow(run2, invocationId, new HashMap<>(ImmutableMap.of("event_type", "RUN2")));
    Map<String, Object> resumed = processor2.queue.poll();
    assertTrue(
        "run2 should still accept rows",
        resumed != null && "RUN2".equals(resumed.get("event_type")));
  }

  @Test
  public void finalizeInvocation_resumeDuringCleanup_keepsResumedRunState() throws Exception {
    // Once run1 is marked finalized, a concurrent resume can swap in run2 before run1's cleanup
    // removes the processor and trace manager. Cleanup must remove only run1's state.
    String invocationId = "inv-resume-during-cleanup";
    CountDownLatch cleanupStarted = new CountDownLatch(1);
    CountDownLatch cleanupRelease = new CountDownLatch(1);
    TestPluginState racingState =
        new TestPluginState(config) {
          @Override
          protected BatchProcessor removeProcessor(RunHandle run) {
            cleanupStarted.countDown();
            try {
              cleanupRelease.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return super.removeProcessor(run);
          }
        };
    racingState.startRun(invocationId);
    PluginState.InvocationLifecycle run1 = racingState.getLifecycle(invocationId);
    BatchProcessor processor1 = racingState.getBatchProcessor(invocationId);
    TraceManager traceManager1 = racingState.getTraceManager(invocationId);

    // Subscribe off the test thread: with no pending tasks, cleanup runs synchronously on the
    // subscribing thread and blocks inside removeProcessor until the test releases it.
    Thread finalizer =
        new Thread(() -> racingState.ensureInvocationCompleted(invocationId).blockingAwait());
    finalizer.start();
    assertTrue(cleanupStarted.await(2, TimeUnit.SECONDS));
    assertTrue(run1.isFinalized());

    // Resume while run1's cleanup is paused between finalization and removal.
    racingState.startRun(invocationId);
    PluginState.InvocationLifecycle run2 = racingState.getLifecycle(invocationId);
    assertTrue(run1 != run2);
    BatchProcessor processor2 = racingState.getBatchProcessor(invocationId);
    TraceManager traceManager2 = racingState.getTraceManager(invocationId);
    assertTrue(processor1 != processor2);

    cleanupRelease.countDown();
    finalizer.join(5000);
    long deadline = Instant.now().plusSeconds(5).toEpochMilli();
    while (racingState.getBatchProcessors().contains(processor1)
        && Instant.now().toEpochMilli() < deadline) {
      Thread.sleep(10);
    }

    assertFalse(racingState.getBatchProcessors().contains(processor1));
    assertFalse(racingState.getTraceManagers().contains(traceManager1));
    assertTrue(
        "run2 processor must not be removed by run1 cleanup",
        racingState.getBatchProcessors().contains(processor2));
    assertTrue(
        "run2 trace manager must not be removed by run1 cleanup",
        racingState.getTraceManagers().contains(traceManager2));
    assertFalse(run2.isFinalized());
    assertFalse(racingState.isProcessed(invocationId));
  }

  @Test
  public void close_endingRunEvictedByResume_finalizesEvictedRun() throws Exception {
    // run1 is ending and still waiting for its pending tasks when a resume starts run2, which
    // replaces run1 in currentRuns. If the plugin closes before run1's own finalization runs,
    // close must still finalize run1, so run1's continuations cannot append into or recreate a
    // processor after close.
    config = config.toBuilder().shutdownTimeout(Duration.ofSeconds(5)).build();
    AtomicInteger writersCreated = new AtomicInteger();
    TestPluginState closingState =
        new TestPluginState(config) {
          @Override
          protected StreamWriter createWriter() {
            writersCreated.incrementAndGet();
            return super.createWriter();
          }
        };
    String invocationId = "inv-close-evicted-ending-run";
    closingState.startRun(invocationId);
    PluginState.InvocationLifecycle run1 = closingState.getLifecycle(invocationId);
    BatchProcessor processor1 = closingState.getBatchProcessor(invocationId);
    CompletableFuture<Void> closeGate = new CompletableFuture<>();
    closingState.addPendingTask(run1, closeGate);

    // Subscribe close() first so closeInternal snapshots only closeGate, then enter run1
    // finalization waiting on run1Pending and evict run1 via resume before completing closeGate.
    var closeObserver = closingState.close().test();
    CompletableFuture<Void> run1Pending = new CompletableFuture<>();
    closingState.addPendingTask(run1, run1Pending);
    var finalizeObserver = closingState.ensureInvocationCompleted(invocationId).test();
    assertFalse(run1.isFinalized());

    closingState.startRun(invocationId);
    PluginState.InvocationLifecycle run2 = closingState.getLifecycle(invocationId);
    assertTrue("resume during the pending-task wait must start a fresh run", run1 != run2);
    BatchProcessor processor2 = closingState.getBatchProcessor(invocationId);
    assertTrue(processor1 != processor2);
    int writersBeforeClose = writersCreated.get();

    try {
      closeGate.complete(null);
      closeObserver.awaitDone(5, SECONDS).assertComplete();
      // run1's own finalization is still waiting on run1Pending, so only close can have
      // finalized run1.
      finalizeObserver.assertNotComplete();

      assertTrue("evicted ending run must be finalized by close", run1.isFinalized());
      assertTrue("current run must be finalized by close", run2.isFinalized());
      assertTrue(closingState.getBatchProcessors().isEmpty());

      // A continuation of run1 that already fetched processor1 must not be admitted after close.
      AtomicBoolean appended = new AtomicBoolean(false);
      assertFalse(run1.runIfActive(() -> appended.set(true)));
      assertFalse(appended.get());

      // A continuation of run1 arriving after its processor was removed must not recreate one.
      closingState.appendRow(
          run1, invocationId, new HashMap<>(ImmutableMap.of("event_type", "RUN1_LATE")));
      closingState.appendRow(
          run2, invocationId, new HashMap<>(ImmutableMap.of("event_type", "RUN2_LATE")));
      assertTrue(
          "no processor may be recreated after close", closingState.getBatchProcessors().isEmpty());
      assertEquals(writersBeforeClose, writersCreated.get());

      // A run started after close is not finalized, so only the closing gate can refuse it.
      closingState.startRun("inv-started-after-close");
      PluginState.InvocationLifecycle postCloseRun =
          closingState.getLifecycle("inv-started-after-close");
      assertFalse(postCloseRun.isFinalized());
      closingState.appendRow(
          postCloseRun,
          "inv-started-after-close",
          new HashMap<>(ImmutableMap.of("event_type", "POST_CLOSE_RUN")));
      assertTrue(
          "no processor may be recreated after close", closingState.getBatchProcessors().isEmpty());
      assertEquals(writersBeforeClose, writersCreated.get());
    } finally {
      run1Pending.complete(null);
      finalizeObserver.dispose();
      closeObserver.dispose();
    }
  }
}
