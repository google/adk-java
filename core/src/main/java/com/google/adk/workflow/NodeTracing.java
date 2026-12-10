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

package com.google.adk.workflow;

import static com.google.common.base.Strings.nullToEmpty;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.telemetry.Tracing;
import com.google.common.collect.ImmutableList;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Opens the spans Python ADK's schema v1 records for workflow nodes.
 *
 * <p>This class is only for use by Agent Development Kit.
 */
public final class NodeTracing {

  private static final String INVOKE_WORKFLOW = "invoke_workflow";
  private static final String INVOKE_NODE = "invoke_node";
  private static final AttributeKey<String> GEN_AI_OPERATION_NAME =
      AttributeKey.stringKey("gen_ai.operation.name");
  private static final AttributeKey<String> GEN_AI_CONVERSATION_ID =
      AttributeKey.stringKey("gen_ai.conversation.id");
  private static final AttributeKey<String> GEN_AI_WORKFLOW_NAME =
      AttributeKey.stringKey("gen_ai.workflow.name");
  private static final AttributeKey<Boolean> GEN_AI_WORKFLOW_NESTED =
      AttributeKey.booleanKey("gen_ai.workflow.nested");
  private static final AttributeKey<List<String>> ASSOCIATED_EVENT_IDS =
      AttributeKey.stringArrayKey("gcp.vertex.agent.associated_event_ids");
  private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
  private static final AttributeKey<String> INVOCATION_ID =
      AttributeKey.stringKey("gcp.vertex.agent.invocation_id");

  // Set in a workflow's span, so a workflow started there, even by another runner, is nested.
  private static final ContextKey<Boolean> IN_WORKFLOW = ContextKey.named("adk-in-workflow");
  // The current turn's root workflow and span, so that root opens no span of its own.
  private static final ContextKey<TurnSpan> TURN_SPAN = ContextKey.named("adk-turn-span");

  private NodeTracing() {}

  /**
   * Runs {@code body} in the span Python ADK opens for {@code node}: none for an agent, which opens
   * its own {@code invoke_agent} span; {@code invoke_workflow} for a workflow; {@code invoke_node}
   * for any other node. The span records an error {@code body} signals, or else the failure that
   * {@code failureOf} finds in its result, since a workflow hands a child's failure back as data.
   *
   * @param nested whether a workflow encloses {@code node}; a workflow started in another
   *     workflow's span is flagged nested even when this is false
   * @param eventIds the events {@code node} emitted, listed once {@code body} returns or pauses
   * @param describeFailure describes the failure {@code failureOf} finds for the ERROR status
   */
  static <T> Single<T> trace(
      Node node,
      InvocationContext invocationContext,
      boolean nested,
      List<String> eventIds,
      Function<? super T, Optional<Exception>> failureOf,
      Function<Throwable, String> describeFailure,
      Single<T> body) {
    if (node instanceof BaseAgent) {
      return body;
    }
    return Single.defer(() -> {
      boolean isWorkflow = node instanceof Workflow;
      String operation = isWorkflow ? INVOKE_WORKFLOW : INVOKE_NODE;
      Context parent = Context.current();
      SpanBuilder builder =
          Tracing.getTracer()
              .spanBuilder(operation + " " + node.name())
              .setParent(parent)
              .setAttribute(GEN_AI_OPERATION_NAME, operation);
      String conversationId = conversationId(invocationContext);
      if (conversationId != null) {
        builder.setAttribute(GEN_AI_CONVERSATION_ID, conversationId);
      }
      if (!invocationContext.invocationId().isEmpty()) {
        builder.setAttribute(INVOCATION_ID, invocationContext.invocationId());
      }
      if (isWorkflow) {
        builder.setAttribute(GEN_AI_WORKFLOW_NAME, node.name());
        if (nested || parent.get(IN_WORKFLOW) != null) {
          builder.setAttribute(GEN_AI_WORKFLOW_NESTED, true);
        }
      }
      Span span = builder.startSpan();
      Context spanContext = parent.with(span);
      if (isWorkflow) {
        spanContext = spanContext.with(IN_WORKFLOW, true);
      }
      // Ends the span before the result goes downstream, so it never outlives its parent.
      return body.compose(Tracing.withContext(spanContext))
          .doOnSuccess(result -> {
            failureOf
                .apply(result)
                .ifPresent(returned -> recordFailure(span, returned, describeFailure));
            recordAssociatedEvents(span, eventIds);
            span.end();
          })
          .doOnError(error -> {
            // A node waiting on a child pauses rather than fails.
            if (error instanceof NodeInterruptedException) {
              recordAssociatedEvents(span, eventIds);
            } else {
              recordFailure(span, error, NodeTracing::failureDescription);
            }
            span.end();
          })
          // On a cancel, children end first, so no span outlives its parent.
          .doFinally(span::end);
    });
  }

  /**
   * Runs {@code turn}, a runner's turn of a workflow {@code root}, in the {@code invoke_workflow}
   * span Python ADK's schema v1 runner opens, so the run-level callbacks and the work after the
   * root run in it and the root opens no span of its own. Any other root's turn runs as it is.
   */
  public static <T> Flowable<T> traceTurn(
      @Nullable Node root, String conversationId, Flowable<T> turn) {
    if (!(root instanceof Workflow workflow)) {
      return turn;
    }
    return Flowable.defer(() -> {
      Context parent = Context.current();
      SpanBuilder builder =
          Tracing.getTracer()
              .spanBuilder(INVOKE_WORKFLOW + " " + workflow.name())
              .setParent(parent)
              .setAttribute(GEN_AI_OPERATION_NAME, INVOKE_WORKFLOW)
              .setAttribute(GEN_AI_CONVERSATION_ID, conversationId)
              .setAttribute(GEN_AI_WORKFLOW_NAME, workflow.name());
      if (parent.get(IN_WORKFLOW) != null) {
        builder.setAttribute(GEN_AI_WORKFLOW_NESTED, true);
      }
      Span span = builder.startSpan();
      Context spanContext =
          parent
              .with(span)
              .with(IN_WORKFLOW, true)
              .with(TURN_SPAN, new TurnSpan(workflow, span, Span.fromContext(parent)));
      // Ends before the end goes downstream, so it never outlives invocation; a cancel ends it too.
      return turn.compose(Tracing.withContext(spanContext))
          .doOnComplete(span::end)
          .doOnError(error -> {
            if (!(error instanceof NodeInterruptedException)) {
              recordFailure(span, error, NodeTracing::failureDescription);
            }
            span.end();
          })
          .doFinally(span::end);
    });
  }

  /** Returns the span the current turn's span nests under, or the current span outside a turn. */
  public static Span spanOutsideTurn() {
    return spanOutsideTurn(Context.current());
  }

  /** Returns the span {@code context}'s turn span nests under, or {@code context}'s own span. */
  static Span spanOutsideTurn(Context context) {
    TurnSpan turn = turnOf(context);
    return turn != null ? turn.parentSpan() : Span.fromContext(context);
  }

  /** Returns whether the current turn's span, opened by {@link #traceTurn}, covers {@code root}. */
  static boolean inTurnOf(Workflow root) {
    TurnSpan turn = currentTurn();
    return turn != null && turn.root() == root;
  }

  /**
   * Stamps the invocation ID on the turn's {@code invoke_workflow} span, which opens before the
   * runner resolves the invocation, as Python ADK's {@code set_invocation_id} does.
   */
  public static void setTurnInvocationId(InvocationContext invocationContext) {
    TurnSpan turn = currentTurn();
    if (turn != null && !invocationContext.invocationId().isEmpty()) {
      turn.span().setAttribute(INVOCATION_ID, invocationContext.invocationId());
    }
  }

  /**
   * Returns the turn whose span is current, or null. As in Python ADK, a runner nested in another
   * runner's turn, whose own span is current, is not in that turn.
   */
  private static @Nullable TurnSpan currentTurn() {
    return turnOf(Context.current());
  }

  private static @Nullable TurnSpan turnOf(Context context) {
    TurnSpan turn = context.get(TURN_SPAN);
    return turn != null && Span.fromContext(context).equals(turn.span()) ? turn : null;
  }

  /** A turn's root workflow, the {@code invoke_workflow} span covering it, and its parent span. */
  private record TurnSpan(Workflow root, Span span, Span parentSpan) {}

  /** A trace context the workflow runtime carries between threads without naming OpenTelemetry. */
  static final class TraceContext {
    private final Context context;

    private TraceContext(Context context) {
      this.context = context;
    }

    /** Returns the trace context current on this thread. */
    static TraceContext current() {
      return new TraceContext(Context.current());
    }

    /** Returns whether this trace context holds a span. */
    boolean hasSpan() {
      return Span.fromContext(context).getSpanContext().isValid();
    }

    /** Returns a transformer that makes this trace context current for a stream's work. */
    <T> Tracing.ContextTransformer<T> restore() {
      return Tracing.withContext(context);
    }
  }

  /** Describes {@code error} for an ERROR status as OpenTelemetry does: class name and message. */
  static String failureDescription(Throwable error) {
    return className(error) + ": " + nullToEmpty(error.getMessage());
  }

  /**
   * Returns the {@code error.type} for {@code error}: the HTTP status code of a GenAI API error,
   * since the SDK raises one class for every 4xx, else the class name.
   */
  static String errorType(Throwable error) {
    return Tracing.errorType(error);
  }

  private static String className(Throwable error) {
    String name = error.getClass().getSimpleName();
    return name.isEmpty() ? "Exception" : name;
  }

  /** Describes {@code error} by its message, as Python ADK does for a nested workflow's child. */
  static String messageDescription(Throwable error) {
    return nullToEmpty(error.getMessage());
  }

  /**
   * Records {@code error}'s {@code error.type} and an ERROR status. As in ADK Kotlin, the exception
   * event and {@code describe}'s text, which can carry user data, need content capture.
   */
  private static void recordFailure(
      Span span, Throwable error, Function<Throwable, String> describe) {
    String type = errorType(error);
    span.setAttribute(ERROR_TYPE, type);
    if (Tracing.capturesMessageContent()) {
      span.recordException(error);
      span.setStatus(StatusCode.ERROR, describe.apply(error));
    } else {
      span.setStatus(StatusCode.ERROR, type);
    }
  }

  private static void recordAssociatedEvents(Span span, List<String> eventIds) {
    if (!eventIds.isEmpty()) {
      span.setAttribute(ASSOCIATED_EVENT_IDS, ImmutableList.copyOf(eventIds));
    }
  }

  private static @Nullable String conversationId(InvocationContext invocationContext) {
    return invocationContext.session() == null ? null : invocationContext.session().id();
  }
}
