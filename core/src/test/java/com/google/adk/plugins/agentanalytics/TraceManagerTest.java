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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.events.Event;
import com.google.adk.plugins.agentanalytics.TraceManager.LiveTurnBoundaryKind;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.reactivex.rxjava3.core.Flowable;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jspecify.annotations.Nullable;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class TraceManagerTest {
  @Rule public final OpenTelemetryRule openTelemetryRule = OpenTelemetryRule.create();
  private InvocationContext mockContext;
  private BaseAgent mockAgent;
  private Map<String, Object> callbackData;
  private TraceManager traceManager;
  private Tracer tracer;

  @Before
  public void setUp() {
    tracer = openTelemetryRule.getOpenTelemetry().getTracer("test");
    callbackData = new ConcurrentHashMap<>();
    mockAgent =
        new BaseAgent("test-agent", "desc", null, null, null) {
          @Override
          protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
            return Flowable.empty();
          }

          @Override
          protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
            return Flowable.empty();
          }
        };
    mockContext = branchContext("test-invocation-id", null);
    traceManager = new TraceManager();
  }

  private InvocationContext branchContext(String invocationId, @Nullable String branch) {
    InvocationContext ctx = mock(InvocationContext.class);
    when(ctx.callbackContextData()).thenReturn(callbackData);
    when(ctx.invocationId()).thenReturn(invocationId);
    when(ctx.branch()).thenReturn(Optional.ofNullable(branch));
    when(ctx.agent()).thenReturn(mockAgent);
    return ctx;
  }

  /** Stubs {@code context.now()} to return {@code epochMillis} until it is stubbed again. */
  private static void setNow(InvocationContext context, long epochMillis) {
    when(context.now()).thenReturn(Instant.ofEpochMilli(epochMillis));
  }

  @Test
  public void pushSpan_createsValidSpanId() {
    String spanId = traceManager.pushSpan(mockContext, "test-span");
    assertNotNull(spanId);
    assertTrue(spanId.length() >= 16);
  }

  @Test
  public void pushSpan_maintainsParentChildRelationship() {
    String parentId = traceManager.pushSpan(mockContext, "parent");
    String childId = traceManager.pushSpan(mockContext, "child");

    TraceManager.SpanIds ids = traceManager.getCurrentSpanAndParent(mockContext);
    assertEquals(childId, ids.spanId().orElse(null));
    assertEquals(parentId, ids.parentSpanId().orElse(null));
  }

  @Test
  public void popSpan_removesFromStack() {
    String parentId = traceManager.pushSpan(mockContext, "parent");
    traceManager.pushSpan(mockContext, "child");

    Optional<TraceManager.RecordData> popped = traceManager.popSpan(mockContext, "");
    assertTrue(popped.isPresent());
    assertFalse(popped.get().duration().isNegative());

    String currentId = traceManager.getCurrentSpanId(mockContext).orElse(null);
    assertEquals(parentId, currentId);

    TraceManager.SpanIds ids = traceManager.getCurrentSpanAndParent(mockContext);
    assertEquals(parentId, ids.spanId().orElse(null));
    assertFalse(ids.parentSpanId().isPresent());
  }

  @Test
  public void popSpan_kindMismatch_doesNotPop() {
    traceManager.pushSpan(mockContext, "agent:root");

    // An error callback firing without its matching push must not pop an unrelated record.
    assertFalse(traceManager.popSpan(mockContext, "llm_request").isPresent());

    Optional<TraceManager.RecordData> popped = traceManager.popSpan(mockContext, "agent:");
    assertTrue(popped.isPresent());
  }

  @Test
  public void parallelBranches_outOfOrderCompletion_preserveSpanOwnership() {
    // Same invocation ID across all branches, exactly like ParallelAgent's merged sub-agents.
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String rootSpan = traceManager.getCurrentSpanId(root).orElse(null);
    assertNotNull(rootSpan);

    InvocationContext branchA = branchContext("inv", "par.agentA");
    InvocationContext branchB = branchContext("inv", "par.agentB");
    // Branch A starts first, branch B second.
    String spanA = traceManager.pushSpan(branchA, "agent:agentA");
    String spanB = traceManager.pushSpan(branchB, "agent:agentB");

    // Rows logged concurrently in each branch see their own span, parented to the invocation root.
    TraceManager.SpanIds idsA = traceManager.getCurrentSpanAndParent(branchA);
    TraceManager.SpanIds idsB = traceManager.getCurrentSpanAndParent(branchB);
    assertEquals(spanA, idsA.spanId().orElse(null));
    assertEquals(rootSpan, idsA.parentSpanId().orElse(null));
    assertEquals(spanB, idsB.spanId().orElse(null));
    assertEquals(rootSpan, idsB.parentSpanId().orElse(null));

    // Branch A completes FIRST (out of order relative to a global LIFO): it must pop its OWN span,
    // not branch B's.
    Optional<TraceManager.RecordData> poppedA = traceManager.popSpan(branchA, "agent:");
    assertTrue(poppedA.isPresent());
    assertEquals(spanA, poppedA.get().spanId());

    // Branch B still owns its span and pops it on its own completion.
    assertEquals(spanB, traceManager.getCurrentSpanId(branchB).orElse(null));
    Optional<TraceManager.RecordData> poppedB = traceManager.popSpan(branchB, "agent:");
    assertTrue(poppedB.isPresent());
    assertEquals(spanB, poppedB.get().spanId());

    // The invocation root span remains for INVOCATION_COMPLETED.
    assertEquals(rootSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void nestedSpansWithinBranch_parentWithinOwnStackFirst() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);

    InvocationContext branchA = branchContext("inv", "par.agentA");
    String agentSpan = traceManager.pushSpan(branchA, "agent:agentA");
    String llmSpan = traceManager.pushSpan(branchA, "llm_request");

    TraceManager.SpanIds ids = traceManager.getCurrentSpanAndParent(branchA);
    assertEquals(llmSpan, ids.spanId().orElse(null));
    assertEquals(agentSpan, ids.parentSpanId().orElse(null));
  }

  @Test
  public void spanLifecycle_exportsZeroPluginOwnedSpans() {
    // Full push/pop lifecycle across kinds: the manager must never create real OTel spans, so a
    // host with an SDK exporter configured receives no duplicate plugin-owned span tree.
    traceManager.ensureInvocationSpan(mockContext);
    traceManager.pushSpan(mockContext, "agent:test-agent");
    traceManager.pushSpan(mockContext, "llm_request");
    traceManager.popSpan(mockContext, "llm_request");
    traceManager.pushSpan(mockContext, "tool");
    traceManager.popSpan(mockContext, "tool");
    traceManager.popSpan(mockContext, "agent:");
    traceManager.popSpan(mockContext, "invocation");
    traceManager.clearStack();

    assertTrue("BQAA must not export plugin-owned spans", openTelemetryRule.getSpans().isEmpty());
  }

  @Test
  public void ensureInvocationSpan_isIdempotent() {
    traceManager.ensureInvocationSpan(mockContext);
    String id1 = traceManager.getCurrentSpanId(mockContext).orElse(null);

    traceManager.ensureInvocationSpan(mockContext);
    String id2 = traceManager.getCurrentSpanId(mockContext).orElse(null);

    assertEquals(id1, id2);
  }

  @Test
  public void ensureInvocationSpan_clearsStaleRecords() {
    Span ambientSpan = tracer.spanBuilder("ambient").startSpan();
    try (Scope scope = ambientSpan.makeCurrent()) {
      traceManager.ensureInvocationSpan(mockContext);
    } finally {
      ambientSpan.end();
    }
    String id1 = traceManager.getCurrentSpanId(mockContext).orElse(null);
    // Create a new context with same callback data but different invocation ID
    InvocationContext mockContext2 = branchContext("new-invocation-id", null);
    Span ambientSpan2 = tracer.spanBuilder("ambient2").startSpan();
    try (Scope scope = ambientSpan2.makeCurrent()) {
      traceManager.ensureInvocationSpan(mockContext2);
    } finally {
      ambientSpan2.end();
    }
    String id2 = traceManager.getCurrentSpanId(mockContext2).orElse(null);

    assertNotEquals(id1, id2);
    // Should only have 1 record now
    TraceManager.SpanIds ids = traceManager.getCurrentSpanAndParent(mockContext2);
    assertFalse(ids.parentSpanId().isPresent());
  }

  @Test
  public void ensureInvocationSpan_newInvocationWithoutAmbient_doesNotReuseOldTraceId() {
    Span ambientSpan = tracer.spanBuilder("ambient").startSpan();
    try (Scope scope = ambientSpan.makeCurrent()) {
      traceManager.ensureInvocationSpan(mockContext);
    } finally {
      ambientSpan.end();
    }
    String firstTraceId = traceManager.getTraceId(mockContext);
    assertEquals(ambientSpan.getSpanContext().getTraceId(), firstTraceId);

    // Second invocation seeds with no ambient context: it must fall back to its own invocation ID
    // rather than reusing the previous invocation's inherited trace ID.
    InvocationContext mockContext2 = branchContext("new-invocation-id", null);
    try (Scope ignored = Context.root().makeCurrent()) {
      traceManager.ensureInvocationSpan(mockContext2);
      assertEquals("new-invocation-id", traceManager.getTraceId(mockContext2));
    }
  }

  @Test
  public void attachCurrentSpan_usesAmbientSpan() {
    Span ambientSpan = tracer.spanBuilder("ambient").startSpan();
    try (Scope scope = ambientSpan.makeCurrent()) {
      String attachedId = traceManager.attachCurrentSpan(mockContext);
      String expectedId = ambientSpan.getSpanContext().getSpanId();
      assertEquals(expectedId, attachedId);
    } finally {
      ambientSpan.end();
    }
  }

  @Test
  public void getTraceId_returnsCurrentTraceId() {
    traceManager.pushSpan(mockContext, "test");
    String traceId = traceManager.getTraceId(mockContext);
    assertNotNull(traceId);
    if (traceId.equals("test-invocation-id")) {
      assertEquals("test-invocation-id", traceId);
    } else {
      assertTrue(traceId.matches("[0-9a-f]{32}"));
    }
  }

  @Test
  public void getTraceId_returnsInvocationId_whenRecordsIsEmpty() {
    // Pin to the root context so an ambient span leaked by another test sharing this JVM cannot
    // make Span.current() valid and divert getTraceId away from the invocation-id fallback.
    try (Scope ignored = Context.root().makeCurrent()) {
      String traceId = traceManager.getTraceId(mockContext);
      assertEquals("test-invocation-id", traceId);
    }
  }

  @Test
  public void getTraceId_returnsAmbientTraceId_whenRecordsIsEmpty_butAmbientIsPresent() {
    Span ambientSpan = tracer.spanBuilder("ambient").startSpan();
    try (Scope scope = ambientSpan.makeCurrent()) {
      String expectedTraceId = ambientSpan.getSpanContext().getTraceId();
      String traceId = traceManager.getTraceId(mockContext);
      assertEquals(expectedTraceId, traceId);
    } finally {
      ambientSpan.end();
    }
  }

  @Test
  public void attachCurrentSpan_worksWithoutAmbientSpan() {
    try (Scope ignored = Context.root().makeCurrent()) {
      String attachedId = traceManager.attachCurrentSpan(mockContext);
      assertNotNull(attachedId);
      assertEquals(16, attachedId.length());

      // Verify it's in records
      assertEquals(attachedId, traceManager.getCurrentSpanId(mockContext).orElse(null));
    }
  }

  @Test
  public void getTraceId_fallsBackToInvocationId_whenNoAmbientContext() {
    // Pin to the root context so a span leaked by another test sharing this JVM does not make the
    // ambient fallback valid; attachCurrentSpan with no ambient context records a locally
    // generated span ID and no trace ID, exercising the invocation-id fallback.
    try (Scope ignored = Context.root().makeCurrent()) {
      traceManager.attachCurrentSpan(mockContext);

      String traceId = traceManager.getTraceId(mockContext);
      assertEquals("test-invocation-id", traceId);
    }
  }

  @Test
  public void popSpan_returnsEmpty_whenRecordsIsEmpty() {
    Optional<TraceManager.RecordData> popped = traceManager.popSpan(mockContext, "");
    assertFalse(popped.isPresent());
  }

  @Test
  public void clearStack_doesNothing_whenRecordsIsEmpty() {
    traceManager.clearStack();
    assertTrue(traceManager.getCurrentSpanAndParent(mockContext).spanId().isEmpty());
  }

  @Test
  public void initTraceIfNeeded_setsRootAgentNameFromContext() {
    assertEquals(TraceManager.DEFAULT_ROOT_AGENT_NAME, traceManager.getRootAgentName());
    traceManager.initTraceIfNeeded(mockContext);
    assertEquals("test-agent", traceManager.getRootAgentName());
  }

  @Test
  public void initTraceIfNeeded_nullAgent_keepsSentinel() {
    InvocationContext ctx = mock(InvocationContext.class);
    when(ctx.agent()).thenReturn(null);
    traceManager.initTraceIfNeeded(ctx);
    assertEquals(TraceManager.DEFAULT_ROOT_AGENT_NAME, traceManager.getRootAgentName());
  }

  @Test
  public void initTrace_nullRootAgent_keepsSentinelWithoutThrowing() {
    // rootAgent() may be null (e.g. workflow-driven callbacks with no resolved root); initTrace
    // must
    // guard on it directly rather than NPE. Called directly (not via initTraceIfNeeded, whose
    // try/catch would otherwise mask a missing rootAgent null-check).
    BaseAgent agentWithNullRoot = mock(BaseAgent.class);
    when(agentWithNullRoot.rootAgent()).thenReturn(null);
    InvocationContext ctx = mock(InvocationContext.class);
    when(ctx.agent()).thenReturn(agentWithNullRoot);

    traceManager.initTrace(ctx);

    assertEquals(TraceManager.DEFAULT_ROOT_AGENT_NAME, traceManager.getRootAgentName());
  }

  @Test
  public void concurrentToolsInOneBranch_popByOperationIdentity() {
    // ADK executes an event's function calls concurrently by default, all under the SAME branch:
    // branch + kind alone cannot discriminate, so tool records carry an operation identity.
    InvocationContext ctx = branchContext("inv", null);
    traceManager.ensureInvocationSpan(ctx);
    String agentSpan = traceManager.pushSpan(ctx, "agent:worker");

    TraceManager.SpanRecord toolA = traceManager.pushSpanRecord(ctx, "tool", "fc-a");
    TraceManager.SpanRecord toolB = traceManager.pushSpanRecord(ctx, "tool", "fc-b");

    // Both concurrent tools parent to the enclosing agent span, not to each other.
    assertEquals(agentSpan, toolA.parentSpanId());
    assertEquals(agentSpan, toolB.parentSpanId());

    // Tool A completes FIRST even though tool B sits above it on the stack: identity pop must
    // remove A's record, not B's.
    Optional<TraceManager.RecordData> poppedA = traceManager.popSpan(ctx, "tool", "fc-a");
    assertTrue(poppedA.isPresent());
    assertEquals(toolA.spanId(), poppedA.get().spanId());
    assertEquals(agentSpan, poppedA.get().parentSpanId().orElse(null));

    Optional<TraceManager.RecordData> poppedB = traceManager.popSpan(ctx, "tool", "fc-b");
    assertTrue(poppedB.isPresent());
    assertEquals(toolB.spanId(), poppedB.get().spanId());
    assertEquals(agentSpan, poppedB.get().parentSpanId().orElse(null));

    // The agent span remains for AGENT_COMPLETED.
    assertEquals(agentSpan, traceManager.getCurrentSpanId(ctx).orElse(null));
  }

  @Test
  public void popSpan_unknownOperationId_popsNothing() {
    InvocationContext ctx = branchContext("inv", null);
    traceManager.pushSpanRecord(ctx, "tool", "fc-a");

    assertFalse(traceManager.popSpan(ctx, "tool", "fc-unknown").isPresent());
    assertTrue(traceManager.popSpan(ctx, "tool", "fc-a").isPresent());
  }

  @Test
  public void popSpan_concurrentSameKindContention_neverPopsParentSpan() throws Exception {
    // Live callbacks run on different threads, so concurrent pops may succeed only once.
    InvocationContext ctx = branchContext("inv", null);
    int iterations = 2_000;
    int corruptedIterations = 0;
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < iterations; i++) {
        traceManager.clearStack();
        String agentSpan = traceManager.pushSpan(ctx, "agent:root");
        traceManager.pushSpan(ctx, "llm_request");
        CyclicBarrier start = new CyclicBarrier(2);
        Callable<Boolean> pop =
            () -> {
              start.await();
              return traceManager.popSpan(ctx, "llm_request").isPresent();
            };
        Future<Boolean> first = executor.submit(pop);
        Future<Boolean> second = executor.submit(pop);
        int popped = (first.get(10, SECONDS) ? 1 : 0) + (second.get(10, SECONDS) ? 1 : 0);
        if (popped != 1 || !agentSpan.equals(traceManager.getCurrentSpanId(ctx).orElse(null))) {
          corruptedIterations++;
        }
      }
    } finally {
      executor.shutdownNow();
    }
    assertEquals(
        "Iterations where both pops succeeded or the parent span was popped",
        0,
        corruptedIterations);
  }

  @Test
  public void unwindSpan_agentKind_unwindsChildrenOnCurrentBranchOnly() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String rootSpan = traceManager.getCurrentSpanId(root).orElseThrow();
    InvocationContext branchA = branchContext("inv", "par.agentA");
    InvocationContext branchB = branchContext("inv", "par.agentB");
    String agentSpanA = traceManager.pushSpan(branchA, "agent:agentA");
    // A short-circuited model call never pops its own span.
    traceManager.pushSpan(branchA, "llm_request");
    String agentSpanB = traceManager.pushSpan(branchB, "agent:agentB");

    Optional<TraceManager.RecordData> unwound = traceManager.unwindSpan(branchA, "agent:agentA");

    assertTrue(unwound.isPresent());
    assertEquals(agentSpanA, unwound.get().spanId());
    assertEquals(rootSpan, unwound.get().parentSpanId().orElse(null));
    // Branch A's stack is now empty, so its rows fall back to the invocation root.
    assertEquals(rootSpan, traceManager.getCurrentSpanId(branchA).orElse(null));
    assertEquals(agentSpanB, traceManager.getCurrentSpanId(branchB).orElse(null));
    assertEquals(rootSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void unwindSpan_invocationKind_unwindsAcrossEnclosingBranch() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String rootSpan = traceManager.getCurrentSpanId(root).orElseThrow();
    traceManager.pushSpan(root, "agent:root");
    traceManager.pushSpan(root, "llm_request");
    // Unwinding an invocation from a sub-agent branch must also clear descendant branches.
    InvocationContext subAgent = branchContext("inv", "root.sub");
    traceManager.pushSpan(subAgent, "agent:sub");
    traceManager.pushSpan(subAgent, "llm_request");

    Optional<TraceManager.RecordData> unwound = traceManager.unwindSpan(subAgent, "invocation");

    assertTrue(unwound.isPresent());
    assertEquals(rootSpan, unwound.get().spanId());
    assertFalse(unwound.get().parentSpanId().isPresent());
    assertTrue(traceManager.getCurrentSpanId(subAgent).isEmpty());
    assertTrue(traceManager.getCurrentSpanId(root).isEmpty());
  }

  @Test
  public void unwindSpan_missingKind_leavesParentAndSiblingSpansIntact() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String parentSpan = traceManager.pushSpan(root, "agent:parent");
    InvocationContext branchA = branchContext("inv", "parent.agentA");
    InvocationContext branchB = branchContext("inv", "parent.agentB");
    String llmSpanA = traceManager.pushSpan(branchA, "llm_request");
    String agentSpanB = traceManager.pushSpan(branchB, "agent:agentB");

    // agentA never pushed its own span, and agent spans are not looked up in enclosing branches.
    assertFalse(traceManager.unwindSpan(branchA, "agent:agentA").isPresent());
    assertFalse(traceManager.unwindSpan(branchA, "agent:parent").isPresent());

    assertEquals(llmSpanA, traceManager.getCurrentSpanId(branchA).orElse(null));
    assertEquals(agentSpanB, traceManager.getCurrentSpanId(branchB).orElse(null));
    assertEquals(parentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void unwindSpan_agentKindNotOnBranch_leavesParentAgentSpan() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String parentSpan = traceManager.pushSpan(root, "agent:parent");
    String llmSpan = traceManager.pushSpan(root, "llm_request");

    assertFalse(traceManager.unwindSpan(root, "agent:child").isPresent());

    assertEquals(llmSpan, traceManager.getCurrentSpanId(root).orElse(null));
    assertTrue(traceManager.popSpan(root, "llm_request").isPresent());
    assertEquals(parentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void unwindSpan_reentrantSameAgentName_unwindsNewestMatchOnly() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String outerSpan = traceManager.pushSpan(root, "agent:x");
    String middleSpan = traceManager.pushSpan(root, "agent:y");
    String innerSpan = traceManager.pushSpan(root, "agent:x");
    traceManager.pushSpan(root, "llm_request");

    Optional<TraceManager.RecordData> unwound = traceManager.unwindSpan(root, "agent:x");

    assertTrue(unwound.isPresent());
    assertEquals(innerSpan, unwound.get().spanId());
    assertEquals(middleSpan, unwound.get().parentSpanId().orElse(null));
    assertEquals(middleSpan, traceManager.getCurrentSpanId(root).orElse(null));
    assertTrue(traceManager.popSpan(root, "agent:y").isPresent());
    assertEquals(outerSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void popLlmRequestSpanForEvent_andPopLiveLlmRequestSpan_handleEventIdMatching() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String llmSpan = traceManager.replaceTopSpanRecord(root, "llm_request", "evt-2").spanId();

    // Non-live event from an earlier turn must not pop the active model span.
    assertFalse(
        traceManager.popLlmRequestSpanForEvent(root, /* eventBranch= */ null, "evt-1").isPresent());
    assertEquals(llmSpan, traceManager.getCurrentSpanId(root).orElse(null));

    // Live mode closes the active llm_request span regardless of event ID.
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.TERMINAL);
    assertTrue(popped.isPresent());
    assertEquals(llmSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void popLiveLlmRequestSpan_bareInterruptedBeforeOrderedOutput_keepsSpanOpenUntilOutput() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String llmSpan = traceManager.replaceTopSpanRecord(root, "llm_request", "evt-live").spanId();

    // Receive-thread firstTokenTime alone must not let a delayed bare interrupted close the span.
    setNow(root, 150L);
    assertTrue(
        traceManager
            .captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true)
            .timeToFirstToken()
            .isPresent());
    assertFalse(
        traceManager
            .popLiveLlmRequestSpan(
                root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_INTERRUPTED)
            .isPresent());
    assertEquals(llmSpan, traceManager.getCurrentSpanId(root).orElse(null));

    // Once ordered output is observed, bare interrupted closes the span back to agentSpan.
    traceManager.markLiveOutputObserved(root, /* eventBranch= */ null);
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_INTERRUPTED);
    assertTrue(popped.isPresent());
    assertEquals(llmSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void popLiveLlmRequestSpan_bareTurnCompleteOnReopenedSpan_keepsSpanOpenUntilOutput() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String reopenedSpan =
        traceManager.ensureLiveLlmRequestSpan(root, /* eventBranch= */ null).spanId();

    // Receive-thread firstTokenTime alone must not let a stale turn_complete close the span.
    setNow(root, 150L);
    assertTrue(
        traceManager
            .captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true)
            .timeToFirstToken()
            .isPresent());
    assertFalse(
        traceManager
            .popLiveLlmRequestSpan(
                root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE)
            .isPresent());
    assertEquals(reopenedSpan, traceManager.getCurrentSpanId(root).orElse(null));

    // Once ordered output is observed, turn_complete closes the span back to agentSpan.
    traceManager.markLiveOutputObserved(root, /* eventBranch= */ null);
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE);
    assertTrue(popped.isPresent());
    assertEquals(reopenedSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void popLiveLlmRequestSpan_secondBareTurnCompleteOnSilentReopenedSpan_closesSpan() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String reopenedSpan =
        traceManager.ensureLiveLlmRequestSpan(root, /* eventBranch= */ null).spanId();

    // Only the first turn_complete can trail the tool-call turn; the next ends a silent reply.
    assertFalse(
        traceManager
            .popLiveLlmRequestSpan(
                root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE)
            .isPresent());
    assertEquals(reopenedSpan, traceManager.getCurrentSpanId(root).orElse(null));
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE);

    assertTrue(popped.isPresent());
    assertEquals(reopenedSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void ensureLiveLlmRequestSpan_reusingRacedSyntheticSpan_ignoresOneStaleTurnComplete() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");

    // The reply's first chunk can open the span before the tool response event is processed.
    String outputSpan =
        traceManager
            .captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true)
            .spanId()
            .orElseThrow();
    TraceManager.SpanRecord reused =
        traceManager.ensureLiveLlmRequestSpan(root, /* eventBranch= */ null);
    assertEquals(outputSpan, reused.spanId());
    assertTrue(reused.hasSyntheticStartTime());
    assertFalse(
        traceManager
            .popLiveLlmRequestSpan(
                root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE)
            .isPresent());

    // The span still has no request start, so later chunks keep omitting latency.
    setNow(root, 150L);
    TraceManager.LlmResponseSpanSnapshot nextChunk =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true);
    assertEquals(outputSpan, nextChunk.spanId().orElse(null));
    assertTrue(nextChunk.duration().isEmpty());

    // Once ordered output is observed, the reply's own turn_complete closes the span.
    traceManager.markLiveOutputObserved(root, /* eventBranch= */ null);
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE);
    assertTrue(popped.isPresent());
    assertEquals(outputSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void popLiveLlmRequestSpan_bareTurnCompleteOnSyntheticSpan_closesBeforeOutput() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String outputSpan =
        traceManager
            .captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true)
            .spanId()
            .orElseThrow();

    // Only a tool response makes a span wait out the tool-call turn's turn_complete.
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE);

    assertTrue(popped.isPresent());
    assertEquals(outputSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void popLiveLlmRequestSpan_bareTurnCompleteOnCallbackSpan_closesSpanBeforeOutput() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String llmSpan = traceManager.replaceTopSpanRecord(root, "llm_request", "evt-live").spanId();

    // A turn that a model callback opened ends on its turn_complete even without any output.
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.BARE_TURN_COMPLETE);

    assertTrue(popped.isPresent());
    assertEquals(llmSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void popLiveLlmRequestSpan_terminalBoundaryOnReopenedSpan_closesSpanBeforeOutput() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String reopenedSpan =
        traceManager.ensureLiveLlmRequestSpan(root, /* eventBranch= */ null).spanId();

    // Only a bare turn_complete can trail the tool-call turn; any other boundary ends the span.
    Optional<TraceManager.RecordData> popped =
        traceManager.popLiveLlmRequestSpan(
            root, /* eventBranch= */ null, LiveTurnBoundaryKind.TERMINAL);

    assertTrue(popped.isPresent());
    assertEquals(reopenedSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void replaceTopSpanRecord_concurrentCalls_neverNestsLlmRequests() throws Exception {
    InvocationContext ctx = branchContext("inv", null);
    int iterations = 1_000;
    int nestedIterations = 0;
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < iterations; i++) {
        traceManager.clearStack();
        String agentSpan = traceManager.pushSpan(ctx, "agent:root");
        CyclicBarrier start = new CyclicBarrier(2);
        Callable<TraceManager.SpanRecord> replace =
            () -> {
              start.await();
              return traceManager.replaceTopSpanRecord(ctx, "llm_request", "evt");
            };
        Future<TraceManager.SpanRecord> first = executor.submit(replace);
        Future<TraceManager.SpanRecord> second = executor.submit(replace);
        TraceManager.SpanRecord r1 = first.get(10, SECONDS);
        TraceManager.SpanRecord r2 = second.get(10, SECONDS);
        if (!agentSpan.equals(r1.parentSpanId()) || !agentSpan.equals(r2.parentSpanId())) {
          nestedIterations++;
        }
        traceManager.popSpan(ctx, "llm_request");
        if (!agentSpan.equals(traceManager.getCurrentSpanId(ctx).orElse(null))) {
          nestedIterations++;
        }
      }
    } finally {
      executor.shutdownNow();
    }
    assertEquals(
        "Iterations where concurrent replace nested llm_request spans", 0, nestedIterations);
  }

  @Test
  public void pushToolSpanRecord_closesOpenLlmRequestAndKeepsConcurrentSiblingTool() {
    InvocationContext ctx = branchContext("inv", null);
    traceManager.ensureInvocationSpan(ctx);
    String agentSpan = traceManager.pushSpan(ctx, "agent:root");
    traceManager.replaceTopSpanRecord(ctx, "llm_request", "evt-tool");

    TraceManager.SpanRecord firstTool = traceManager.pushToolSpanRecord(ctx, "fc-1");
    TraceManager.SpanRecord secondTool = traceManager.pushToolSpanRecord(ctx, "fc-2");

    assertEquals(agentSpan, firstTool.parentSpanId());
    assertEquals(agentSpan, secondTool.parentSpanId());
    assertTrue(traceManager.popSpan(ctx, "tool", "fc-1").isPresent());
    assertTrue(traceManager.popSpan(ctx, "tool", "fc-2").isPresent());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(ctx).orElse(null));
  }

  @Test
  public void popLlmRequestSpanForEvent_nullCallbackEventId_closesSpan() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    String llmSpan = traceManager.pushSpan(root, "llm_request");

    Optional<TraceManager.RecordData> popped =
        traceManager.popLlmRequestSpanForEvent(root, /* eventBranch= */ null, "evt-any");

    assertTrue(popped.isPresent());
    assertEquals(llmSpan, popped.get().spanId());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void pushAgentSpanRecord_openLlmRequest_closesLlmRequestAndParentsToEnclosingAgent() {
    InvocationContext ctx = branchContext("inv", null);
    traceManager.ensureInvocationSpan(ctx);
    String coordinatorSpan = traceManager.pushSpan(ctx, "agent:coordinator");
    traceManager.replaceTopSpanRecord(ctx, "llm_request", "evt-transfer");

    TraceManager.SpanRecord workerSpan = traceManager.pushAgentSpanRecord(ctx, "agent:worker");

    assertEquals(coordinatorSpan, workerSpan.parentSpanId());
    assertTrue(traceManager.unwindSpan(ctx, "agent:worker").isPresent());
    assertEquals(coordinatorSpan, traceManager.getCurrentSpanId(ctx).orElse(null));
  }

  @Test
  public void pushAgentSpanRecord_childBranchWithAncestorLlmRequest_parentsToAncestorAgent() {
    InvocationContext coordinator = branchContext("inv", "par.coord");
    traceManager.ensureInvocationSpan(coordinator);
    String coordinatorSpan = traceManager.pushSpan(coordinator, "agent:coord");
    traceManager.replaceTopSpanRecord(coordinator, "llm_request", "evt-coord");

    InvocationContext worker = branchContext("inv", "par.coord.worker");
    TraceManager.SpanRecord workerSpan = traceManager.pushAgentSpanRecord(worker, "agent:worker");

    assertEquals(coordinatorSpan, workerSpan.parentSpanId());
  }

  @Test
  public void replaceTopSpanRecord_nonLiveAfterPartialChunk_preservesNextTurnFirstTokenTime() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    traceManager.pushSpan(root, "agent:root");
    TraceManager.SpanRecord step1 =
        traceManager.replaceTopSpanRecord(root, "llm_request", "evt-step-1");
    setNow(root, 120L);
    assertEquals(
        Optional.of(Duration.ofMillis(20L)),
        traceManager
            .captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ true)
            .timeToFirstToken());

    // Step 1 never got a final response, so step 2 replaces it and times its own first token.
    setNow(root, 200L);
    TraceManager.SpanRecord step2 =
        traceManager.replaceTopSpanRecord(root, "llm_request", "evt-step-2");
    assertNotEquals(step1.spanId(), step2.spanId());
    setNow(root, 250L);
    TraceManager.LlmResponseSpanSnapshot step2Chunk =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ true);

    assertEquals(step2.spanId(), step2Chunk.spanId().orElse(null));
    assertEquals(Optional.of(Duration.ofMillis(50L)), step2Chunk.timeToFirstToken());
  }

  @Test
  public void ensureLiveLlmRequestSpan_opensWhenAbsentAndReusesExistingTop() {
    InvocationContext root = branchContext("inv", null);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");

    TraceManager.SpanRecord opened =
        traceManager.ensureLiveLlmRequestSpan(root, /* eventBranch= */ null);
    TraceManager.SpanRecord reused =
        traceManager.ensureLiveLlmRequestSpan(root, /* eventBranch= */ null);

    assertEquals(agentSpan, opened.parentSpanId());
    assertFalse(opened.hasSyntheticStartTime());
    assertEquals(opened.spanId(), reused.spanId());
    assertTrue(traceManager.popSpan(root, "llm_request").isPresent());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void replaceTopSpanRecord_withRunningAsyncTool_parentsLlmRequestToAgent() {
    InvocationContext ctx = branchContext("inv", null);
    traceManager.ensureInvocationSpan(ctx);
    String agentSpan = traceManager.pushSpan(ctx, "agent:root");
    TraceManager.SpanRecord toolSpan = traceManager.pushToolSpanRecord(ctx, "fc-running");

    TraceManager.SpanRecord llmSpan =
        traceManager.replaceTopSpanRecord(ctx, "llm_request", "evt-concurrent");

    assertEquals(agentSpan, llmSpan.parentSpanId());
    TraceManager.SpanIds currentAndParent = traceManager.getCurrentSpanAndParent(ctx);
    assertEquals(llmSpan.spanId(), currentAndParent.spanId().orElse(null));
    assertEquals(agentSpan, currentAndParent.parentSpanId().orElse(null));
    assertTrue(traceManager.popSpan(ctx, "llm_request").isPresent());

    // An empty sub-branch preserves its ancestor branch's tool span as parent.
    InvocationContext subBranch = branchContext("inv", "sub");
    TraceManager.SpanRecord subLlmSpan =
        traceManager.replaceTopSpanRecord(subBranch, "llm_request", "evt-sub");
    assertEquals(toolSpan.spanId(), subLlmSpan.parentSpanId());
    assertTrue(traceManager.popSpan(subBranch, "llm_request").isPresent());

    assertTrue(traceManager.popSpan(ctx, "tool", "fc-running").isPresent());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(ctx).orElse(null));
  }

  @Test
  public void ensureInvocationSpan_afterClear_reseedsSpanForSameInvocation() {
    // hasAnyRecords() must report EMPTY after clearStack, so a same-invocation ensureInvocationSpan
    // re-seeds the root span instead of early-returning on a stale activeInvocationId match. A
    // hasAnyRecords()-always-true bug would take the equals() early return and leave no span.
    try (Scope ignored = Context.root().makeCurrent()) {
      traceManager.ensureInvocationSpan(mockContext);
      assertTrue(traceManager.getCurrentSpanId(mockContext).isPresent());

      // Stacks are now empty, but activeInvocationId still matches this invocation.
      traceManager.clearStack();
      assertTrue(traceManager.getCurrentSpanId(mockContext).isEmpty());

      traceManager.ensureInvocationSpan(mockContext);
      assertTrue(
          "ensureInvocationSpan must re-seed the root span once the stack has been cleared",
          traceManager.getCurrentSpanId(mockContext).isPresent());
    }
  }

  @Test
  public void
      getCurrentAgentOrInvocationSpanAndParent_skipsActiveLlmAndToolSpansAndPrefersAuthor() {
    InvocationContext root = branchContext("inv", null);
    String invocationSpan = traceManager.pushSpan(root, "invocation");
    String rootAgentSpan = traceManager.pushSpan(root, "agent:root");
    String workerAgentSpan = traceManager.pushSpan(root, "agent:worker");
    traceManager.pushToolSpanRecord(root, "fc-running");
    traceManager.replaceTopSpanRecord(root, "llm_request", "evt-turn-1");

    // A matching author wins over the newer agent span of a sub-agent that has already started.
    TraceManager.SpanIds authored =
        traceManager.getCurrentAgentOrInvocationSpanAndParent(
            root, /* eventBranch= */ null, "root");
    assertEquals(rootAgentSpan, authored.spanId().orElse(null));
    assertEquals(invocationSpan, authored.parentSpanId().orElse(null));

    // Without a matching agent span, the newest span that is no model or tool span is used.
    TraceManager.SpanIds unauthored =
        traceManager.getCurrentAgentOrInvocationSpanAndParent(
            root, /* eventBranch= */ null, /* author= */ null);
    assertEquals(workerAgentSpan, unauthored.spanId().orElse(null));
    assertEquals(rootAgentSpan, unauthored.parentSpanId().orElse(null));
    TraceManager.SpanIds unmatched =
        traceManager.getCurrentAgentOrInvocationSpanAndParent(
            root, /* eventBranch= */ null, "unmatched");
    assertEquals(workerAgentSpan, unmatched.spanId().orElse(null));
    assertEquals(rootAgentSpan, unmatched.parentSpanId().orElse(null));

    // With no agent span at all, that fallback is the invocation span.
    traceManager.clearStack();
    String loneInvocationSpan = traceManager.pushSpan(root, "invocation");
    traceManager.replaceTopSpanRecord(root, "llm_request", "evt-turn-2");
    TraceManager.SpanIds invocationOnly =
        traceManager.getCurrentAgentOrInvocationSpanAndParent(
            root, /* eventBranch= */ null, "unmatched");
    assertEquals(loneInvocationSpan, invocationOnly.spanId().orElse(null));
    assertTrue(invocationOnly.parentSpanId().isEmpty());
  }

  @Test
  public void captureLlmResponseSpan_liveOpenSpan_recordsMonotonicFirstTokenAndDuration() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    TraceManager.SpanRecord llmSpan =
        traceManager.replaceTopSpanRecord(root, "llm_request", "evt-1");

    setNow(root, 150L);
    TraceManager.LlmResponseSpanSnapshot firstPartial =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true);
    assertEquals(llmSpan.spanId(), firstPartial.spanId().orElse(null));
    assertEquals(agentSpan, firstPartial.parentSpanId().orElse(null));
    assertEquals(Optional.of(Duration.ofMillis(50L)), firstPartial.timeToFirstToken());
    assertEquals(Optional.of(Duration.ofMillis(50L)), firstPartial.duration());
    assertEquals(llmSpan.spanId(), traceManager.getCurrentSpanId(root).orElse(null));

    setNow(root, 220L);
    TraceManager.LlmResponseSpanSnapshot secondPartial =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true);
    assertEquals(Optional.of(Duration.ofMillis(50L)), secondPartial.timeToFirstToken());
    assertEquals(Optional.of(Duration.ofMillis(120L)), secondPartial.duration());

    setNow(root, 300L);
    TraceManager.LlmResponseSpanSnapshot finalResponse =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ false);
    assertEquals(llmSpan.spanId(), finalResponse.spanId().orElse(null));
    assertEquals(agentSpan, finalResponse.parentSpanId().orElse(null));
    assertEquals(Optional.of(Duration.ofMillis(50L)), finalResponse.timeToFirstToken());
    assertEquals(Optional.of(Duration.ofMillis(200L)), finalResponse.duration());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void captureLlmResponseSpan_liveSyntheticSpan_omitsLatencyAndSkipsRunningToolAsParent() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    traceManager.pushToolSpanRecord(root, "fc-running");

    setNow(root, 150L);
    TraceManager.LlmResponseSpanSnapshot partial =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ true);
    assertTrue(partial.spanId().isPresent());
    assertEquals(agentSpan, partial.parentSpanId().orElse(null));
    assertTrue(partial.duration().isEmpty());
    assertTrue(partial.timeToFirstToken().isEmpty());

    setNow(root, 250L);
    TraceManager.LlmResponseSpanSnapshot finalResponse =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ true, /* isPartial= */ false);
    assertEquals(partial.spanId(), finalResponse.spanId());
    assertEquals(agentSpan, finalResponse.parentSpanId().orElse(null));
    assertTrue(finalResponse.duration().isEmpty());
    assertTrue(finalResponse.timeToFirstToken().isEmpty());
  }

  @Test
  public void captureLlmResponseSpan_nonLivePartialAndFinal_usesSingleTimestampAndPopsOnFinal() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    String agentSpan = traceManager.pushSpan(root, "agent:root");
    TraceManager.SpanRecord llmSpan =
        traceManager.replaceTopSpanRecord(root, "llm_request", "evt-1");

    setNow(root, 130L);
    TraceManager.LlmResponseSpanSnapshot partial =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ true);
    assertEquals(llmSpan.spanId(), partial.spanId().orElse(null));
    assertEquals(Optional.of(Duration.ofMillis(30L)), partial.timeToFirstToken());
    assertEquals(Optional.of(Duration.ofMillis(30L)), partial.duration());
    assertEquals(llmSpan.spanId(), traceManager.getCurrentSpanId(root).orElse(null));

    setNow(root, 200L);
    TraceManager.LlmResponseSpanSnapshot finalResponse =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ false);
    assertEquals(llmSpan.spanId(), finalResponse.spanId().orElse(null));
    assertEquals(agentSpan, finalResponse.parentSpanId().orElse(null));
    assertEquals(Optional.of(Duration.ofMillis(30L)), finalResponse.timeToFirstToken());
    assertEquals(Optional.of(Duration.ofMillis(100L)), finalResponse.duration());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void captureLlmResponseSpan_zeroElapsedTime_preservesZeroDurationAndTtft() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    traceManager.pushSpan(root, "agent:root");
    traceManager.replaceTopSpanRecord(root, "llm_request", "evt-1");

    // No time has passed since the request, which is a measured zero and not a missing latency.
    TraceManager.LlmResponseSpanSnapshot partial =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ true);
    assertEquals(Optional.of(Duration.ZERO), partial.duration());
    assertEquals(Optional.of(Duration.ZERO), partial.timeToFirstToken());

    TraceManager.LlmResponseSpanSnapshot finalResponse =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ false);
    assertEquals(Optional.of(Duration.ZERO), finalResponse.duration());
    assertEquals(Optional.of(Duration.ZERO), finalResponse.timeToFirstToken());
  }

  @Test
  public void captureLlmResponseSpan_nonLiveEmptyStack_returnsEmptySnapshotWithoutThrowing() {
    InvocationContext root = branchContext("inv", null);
    TraceManager.LlmResponseSpanSnapshot empty =
        TraceManager.LlmResponseSpanSnapshot.create(
            /* spanId= */ null,
            /* parentSpanId= */ null,
            /* duration= */ null,
            /* timeToFirstToken= */ null);

    // The branch has no stack yet.
    assertEquals(
        empty,
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ true));
    assertEquals(
        empty,
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ false));

    // The branch's stack exists but has been drained.
    traceManager.pushSpan(root, "agent:root");
    assertTrue(traceManager.popSpan(root, "agent:").isPresent());
    assertEquals(
        empty,
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ true));
    assertEquals(
        empty,
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ false));
  }

  @Test
  public void
      captureLlmResponseSpan_nonLiveChildBranchWithAncestorLlmRequest_usesAncestorAgentNoTiming() {
    InvocationContext coordinator = branchContext("inv", "par.coord");
    traceManager.ensureInvocationSpan(coordinator);
    String invocationSpan = traceManager.getCurrentSpanId(coordinator).orElseThrow();
    String coordinatorSpan = traceManager.pushSpan(coordinator, "agent:coord");
    String coordinatorLlmSpan =
        traceManager.replaceTopSpanRecord(coordinator, "llm_request", "evt-coord").spanId();
    InvocationContext worker = branchContext("inv", "par.coord.worker");

    // The worker has no span of its own, and the coordinator's model call is not the worker's.
    TraceManager.LlmResponseSpanSnapshot snapshot =
        traceManager.captureLlmResponseSpan(worker, /* isLive= */ false, /* isPartial= */ false);

    assertEquals(coordinatorSpan, snapshot.spanId().orElse(null));
    assertEquals(invocationSpan, snapshot.parentSpanId().orElse(null));
    assertTrue(snapshot.duration().isEmpty());
    assertTrue(snapshot.timeToFirstToken().isEmpty());
    assertTrue(traceManager.getFirstTokenTime(coordinatorLlmSpan).isEmpty());
    assertEquals(coordinatorLlmSpan, traceManager.getCurrentSpanId(coordinator).orElse(null));
  }

  @Test
  public void
      captureLlmResponseSpan_nonLiveWithoutLlmRequestSpan_preservesIdsWithoutTimingOrMutation() {
    InvocationContext root = branchContext("inv", null);
    setNow(root, 100L);
    traceManager.ensureInvocationSpan(root);
    String invocationSpan = traceManager.getCurrentSpanId(root).orElseThrow();
    String agentSpan = traceManager.pushSpan(root, "agent:root");

    setNow(root, 150L);
    TraceManager.LlmResponseSpanSnapshot partial =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ true);
    assertEquals(agentSpan, partial.spanId().orElse(null));
    assertEquals(invocationSpan, partial.parentSpanId().orElse(null));
    assertTrue(partial.duration().isEmpty());
    assertTrue(partial.timeToFirstToken().isEmpty());
    assertTrue(traceManager.getFirstTokenTime(agentSpan).isEmpty());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));

    setNow(root, 200L);
    TraceManager.LlmResponseSpanSnapshot finalResponse =
        traceManager.captureLlmResponseSpan(root, /* isLive= */ false, /* isPartial= */ false);
    assertEquals(agentSpan, finalResponse.spanId().orElse(null));
    assertEquals(invocationSpan, finalResponse.parentSpanId().orElse(null));
    assertTrue(finalResponse.duration().isEmpty());
    assertTrue(finalResponse.timeToFirstToken().isEmpty());
    assertTrue(traceManager.getFirstTokenTime(agentSpan).isEmpty());
    assertEquals(agentSpan, traceManager.getCurrentSpanId(root).orElse(null));
  }

  @Test
  public void captureLlmResponseSpan_concurrentLiveReplace_alwaysReturnsConsistentSnapshot()
      throws Exception {
    InvocationContext ctx = branchContext("inv", null);
    int iterations = 1_000;
    int inconsistent = 0;
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < iterations; i++) {
        traceManager.clearStack();
        String agentSpan = traceManager.pushSpan(ctx, "agent:root");
        traceManager.replaceTopSpanRecord(ctx, "llm_request", "evt-1");
        CyclicBarrier start = new CyclicBarrier(2);
        Future<TraceManager.SpanRecord> replaceFuture =
            executor.submit(() -> {
              start.await();
              return traceManager.replaceTopSpanRecord(ctx, "llm_request", "evt-2");
            });
        Future<TraceManager.LlmResponseSpanSnapshot> captureFuture =
            executor.submit(() -> {
              start.await();
              return traceManager.captureLlmResponseSpan(
                  ctx, /* isLive= */ true, /* isPartial= */ true);
            });
        replaceFuture.get(10, SECONDS);
        TraceManager.LlmResponseSpanSnapshot snapshot = captureFuture.get(10, SECONDS);
        if (snapshot.spanId().isEmpty()
            || !agentSpan.equals(snapshot.parentSpanId().orElse(null))
            || snapshot.duration().isEmpty()
            || snapshot.timeToFirstToken().isEmpty()
            || snapshot.duration().get().isNegative()
            || snapshot.timeToFirstToken().get().compareTo(snapshot.duration().get()) > 0) {
          inconsistent++;
        }
      }
    } finally {
      executor.shutdownNow();
    }
    assertEquals("Iterations with inconsistent live response snapshots", 0, inconsistent);
  }
}
