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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Strings.isNullOrEmpty;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.Context;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.events.Event;
import com.google.adk.sessions.State;
import com.google.adk.sessions.StateSchemaException;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.primitives.Ints;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Schema;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * The state of one workflow node run, held by the run's {@link Context}. Only the workflow runtime
 * creates it and updates the bookkeeping that records which results an event has carried. Its
 * output, interrupt IDs and child run IDs are safe to update from several threads, since children
 * that a node runs itself may start and finish on other threads.
 */
public final class NodeExecutionState {

  private static final OutputState NO_OUTPUT = new OutputState(OutputStatus.NONE, null);
  private static final OutputState DELEGATED_OUTPUT = new OutputState(OutputStatus.DELEGATED, null);
  private static final String SECOND_OUTPUT_MESSAGE =
      "Node '%s' produced a second output; a node produces at most one output.";

  private final Node node;
  private final NodeRunner.EventSink eventSink;
  private final @Nullable Context parent;
  // The parent's state when this run's output is also the parent's.
  private final @Nullable NodeExecutionState outputParent;
  private final String runId;
  private final int attemptCount;
  private final String nodePath;
  private final ImmutableList<String> outputFor;
  private final @Nullable String isolationScope;
  // This node's state schema, or else the nearest ancestor's.
  private final @Nullable Schema stateSchema;
  private final Map<String, @Nullable Object> resumeInputs;
  private final ConcurrentMap<String, Integer> childRunCounts;
  private final ConcurrentMap<String, NodeRunner.SharedChildRun> childRuns;
  // Paths of runs started but not finished in this turn, shared under one root and its attempts.
  private final Set<String> unfinishedNodePaths;
  // Paths of runs that failed this turn and have not finished cleanly since, shared the same way.
  private final Set<String> failedNodePaths;
  // Run counts of the nodes that run beside this run's root, shared under the root.
  private final ConcurrentMap<String, Integer> topLevelRunCounts;
  private final Set<String> interruptIds = new CopyOnWriteArraySet<>();
  private final AtomicReference<OutputState> outputState = new AtomicReference<>(NO_OUTPUT);
  // Set once the node drops its own output because a useAsOutput child holds the output.
  private final AtomicBoolean droppedOwnOutput = new AtomicBoolean();
  private final ActivationScope scope;
  private String eventAuthor;
  private @Nullable ImmutableList<Route> selectedRoutes;
  private boolean routesEmitted;
  private boolean replay;
  // Set when the run ends because a child waits for input, such as a task that asked the user.
  private volatile boolean waitsOnChild;
  private @Nullable Exception failure;
  private @Nullable String failureNodePath;
  private @Nullable ImmutableMap<String, ResumeScan.RecoveredNode> recoveredChildren;
  private final AtomicReference<FunctionNode.@Nullable BodyRun> bodyRun = new AtomicReference<>();
  // The trace context this run's children start in: its span's, once the span opens.
  private volatile NodeTracing.TraceContext traceContext = NodeTracing.TraceContext.current();

  private NodeExecutionState(Builder builder) {
    checkState(builder.node != null, "A node state needs a node.");
    checkState(builder.eventSink != null, "A node state needs an event sink.");
    checkState(builder.runId != null, "A node state needs a run ID.");
    this.node = builder.node;
    this.eventSink = builder.eventSink;
    this.parent = builder.parent;
    this.runId = builder.runId;
    NodeExecutionState parentState = parent == null ? null : parent.requireNodeState();
    this.outputParent = builder.useAsOutput ? parentState : null;
    this.scope =
        new ActivationScope(
            builder.enclosingScope != null
                ? builder.enclosingScope
                : parentState == null ? null : parentState.scope);
    this.nodePath =
        NodeRunner.appendSegment(
            parentState == null ? builder.basePath : parentState.nodePath,
            node.name(),
            runId,
            /* separator= */ '/');
    if (outputParent == null) {
      this.outputFor = ImmutableList.of(nodePath);
    } else if (outputParent.checksItsOutput()) {
      // Past a workflow that checks its output, only the workflow's own event carries it on.
      this.outputFor = ImmutableList.of(nodePath, outputParent.nodePath);
    } else {
      this.outputFor =
          ImmutableList.<String>builder().add(nodePath).addAll(outputParent.outputFor).build();
    }
    this.eventAuthor = parentState == null ? "" : parentState.eventAuthor;
    if (builder.isolationScope != null) {
      this.isolationScope = builder.isolationScope;
    } else if (node instanceof LlmAgent agent && agent.hasMode(AgentMode.TASK)) {
      // A task works in a scope of its own, named by its node path.
      this.isolationScope = nodePath;
    } else {
      this.isolationScope = parentState == null ? null : parentState.isolationScope;
    }
    this.stateSchema =
        node.stateSchema().orElse(parentState == null ? null : parentState.stateSchema);
    NodeExecutionState previousAttempt = builder.previousAttempt;
    this.attemptCount = previousAttempt == null ? 1 : previousAttempt.attemptCount + 1;
    // A hop at the top shares the root's records, so its run IDs and paths cannot collide.
    NodeExecutionState turnRecords =
        parentState != null
            ? parentState
            : previousAttempt != null ? previousAttempt : builder.topLevelPeer;
    this.unfinishedNodePaths =
        turnRecords == null ? ConcurrentHashMap.newKeySet() : turnRecords.unfinishedNodePaths;
    this.failedNodePaths =
        turnRecords == null ? ConcurrentHashMap.newKeySet() : turnRecords.failedNodePaths;
    // A retried workflow restarts the count, as it restarts its node numbering, so its hops replay.
    boolean restartsTopLevelRuns =
        parentState == null && previousAttempt != null && node instanceof Workflow;
    if (turnRecords != null && !restartsTopLevelRuns) {
      this.topLevelRunCounts = turnRecords.topLevelRunCounts;
    } else {
      // A root takes the runs on its own path, so a top-level hop to one of them gets a new ID.
      this.topLevelRunCounts = new ConcurrentHashMap<>();
      takeRunsOnPath(topLevelRunCounts, nodePath);
    }
    this.resumeInputs = Collections.unmodifiableMap(new LinkedHashMap<>(builder.resumeInputs));
    // A retried workflow restarts its node numbering, so its finished nodes replay.
    boolean continuesChildRuns = previousAttempt != null && !(node instanceof Workflow);
    this.childRunCounts =
        continuesChildRuns ? previousAttempt.childRunCounts : new ConcurrentHashMap<>();
    this.childRuns = continuesChildRuns ? previousAttempt.childRuns : new ConcurrentHashMap<>();
  }

  /** Returns a builder for the state of one node run. */
  static Builder builder() {
    return new Builder();
  }

  /** Returns the node this run belongs to. */
  public Node node() {
    return node;
  }

  /**
   * Returns the path of this run: {@code name@runId} segments joined by {@code /}, starting at the
   * outermost node.
   */
  public String nodePath() {
    return nodePath;
  }

  /** Returns the ID of this run among the node's runs, counting from {@code "1"}. */
  public String runId() {
    return runId;
  }

  /** Returns the number of this attempt at running the node, counting from 1. */
  public int attemptCount() {
    return attemptCount;
  }

  /**
   * Returns the context of the node that ran this node, or empty for a run at the top of the
   * invocation: a root node or a handoff target that runs beside it.
   */
  public Optional<Context> parent() {
    return Optional.ofNullable(parent);
  }

  /**
   * Returns the isolation scope this run's events carry unless they set their own, or empty when
   * unscoped. A run takes its parent's scope unless it was started with its own.
   */
  public Optional<String> isolationScope() {
    return Optional.ofNullable(isolationScope);
  }

  /**
   * Returns the author of the events this run emits, or empty to use the node's name. A run under a
   * parent starts with the parent's author.
   */
  public String eventAuthor() {
    return eventAuthor;
  }

  /** Sets the author of the events this run emits. */
  public void eventAuthor(String eventAuthor) {
    this.eventAuthor = checkNotNull(eventAuthor);
  }

  /**
   * Returns the node's output, which is the output of its {@code useAsOutput} child once that child
   * emits one, or empty if it has none.
   */
  public Optional<Object> output() {
    return Optional.ofNullable(outputState.get().value());
  }

  /**
   * Records the node's output, which an event carries when the node finishes unless an earlier
   * event already carried it. A node produces at most one output. Once the node delegates its
   * output to a {@code useAsOutput} child, an output it produces itself is dropped, as in Python
   * ADK.
   *
   * @throws IllegalStateException if the node already produced an output of its own, even one that
   *     was dropped
   */
  public void produceOutput(Object output) {
    tryProduceOutput(output);
  }

  /**
   * Records {@code output} as {@link #produceOutput} does, and returns {@code false} if it was
   * dropped because a {@code useAsOutput} child holds the node's output.
   *
   * @throws IllegalStateException if the node already produced an output of its own, even one that
   *     was dropped
   */
  @CanIgnoreReturnValue
  boolean tryProduceOutput(Object output) {
    checkNotNull(output);
    OutputState updated =
        outputState.updateAndGet(
            current -> {
              if (current.status().isDelegated()) {
                return current;
              }
              checkState(
                  current.status() == OutputStatus.NONE && !droppedOwnOutput.get(),
                  SECOND_OUTPUT_MESSAGE,
                  node.name());
              return new OutputState(OutputStatus.PRODUCED, output);
            });
    if (!updated.status().isDelegated()) {
      return true;
    }
    // As in Python ADK, a dropped output still counts, so a later one fails as a second output.
    checkState(droppedOwnOutput.compareAndSet(false, true), SECOND_OUTPUT_MESSAGE, node.name());
    return false;
  }

  /**
   * Returns the routes the node selected, which decide the outgoing edges to follow, or empty if it
   * made no routing decision. An empty list is a decision that selects no route.
   */
  public Optional<ImmutableList<Route>> selectedRoutes() {
    return Optional.ofNullable(selectedRoutes);
  }

  /**
   * Selects the node's routes, replacing any earlier selection. An event carries them when the node
   * finishes unless an earlier event already carried them.
   */
  public void selectRoutes(List<? extends Route> routes) {
    this.selectedRoutes = ImmutableList.copyOf(routes);
    this.routesEmitted = false;
  }

  /** Returns the IDs of the long-running tool calls the node is waiting on. */
  public ImmutableSet<String> interruptIds() {
    return ImmutableSet.copyOf(interruptIds);
  }

  /**
   * Returns the user's answers to the requests for input and long-running calls that this node or
   * its descendants raised in an earlier turn, keyed by interrupt ID. A null answer has a null
   * value in the map. The map is empty unless the node reruns on resume.
   */
  public Map<String, @Nullable Object> resumeInputs() {
    return resumeInputs;
  }

  /** Returns the state schema in force for this run: its node's own or the nearest ancestor's. */
  public Optional<Schema> stateSchema() {
    return Optional.ofNullable(stateSchema);
  }

  /** Returns {@code value} as this run's state schema reads {@code key}. */
  Object checkStateValue(String key, Object value) {
    return checkStateValue(stateSchema, key, value);
  }

  /**
   * Returns {@code value} checked against {@code stateSchema} for {@code key}, in the form a stored
   * session reads back, as for node outputs; public only for {@link Context}. Keys with a colon,
   * {@link State#REMOVED} and writes under no schema pass unchecked.
   *
   * @throws StateSchemaException if the schema does not declare {@code key}, or if the value does
   *     not match or converts to null
   */
  public static Object checkStateValue(@Nullable Schema stateSchema, String key, Object value) {
    checkNotNull(key, "null key");
    checkNotNull(value, "null value");
    if (stateSchema == null || key.contains(":") || value == State.REMOVED) {
      return value;
    }
    Schema propertySchema = stateSchema.properties().map(p -> p.get(key)).orElse(null);
    if (propertySchema == null) {
      throw new StateSchemaException(
          String.format(
              "validation error: state key '%s' is not declared in the state schema.", key));
    }
    String what = "state key '" + key + "'";
    Object checked;
    try {
      checked = SchemaValues.check(value, propertySchema, what);
    } catch (IllegalArgumentException e) {
      throw new StateSchemaException(e.getMessage(), e);
    }
    if (checked == null) {
      throw new StateSchemaException(
          String.format("validation error: state key '%s' is null.", key));
    }
    return checked;
  }

  /** Returns {@code delta} with each value passed through {@link #checkStateValue}. */
  Map<String, Object> checkStateDelta(Map<String, Object> delta) {
    if (stateSchema == null) {
      return delta;
    }
    Map<String, Object> checked = new LinkedHashMap<>();
    delta.forEach((key, value) -> checked.put(key, checkStateValue(key, value)));
    return checked;
  }

  /** Returns {@code event} with its state delta converted to the state schema's types. */
  Event withCheckedStateDelta(Event event) {
    Map<String, Object> delta = event.actions().stateDelta();
    Map<String, Object> checked = checkStateDelta(delta);
    // By identity: a mutable list equals its checked, unmodifiable copy.
    if (delta.keySet().stream().allMatch(key -> checked.get(key) == delta.get(key))) {
      return event;
    }
    return event.toBuilder()
        .actions(event.actions().toBuilder().stateDelta(checked).build())
        .build();
  }

  NodeRunner.EventSink eventSink() {
    return eventSink;
  }

  /**
   * Sends {@code event}, which needs an ID, on behalf of {@link Context#emit(Event)}; false if no
   * body runs.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public boolean emitFromBody(Event event) {
    checkArgument(!isNullOrEmpty(checkNotNull(event).id()), "Context.emit needs an event ID.");
    FunctionNode.BodyRun run = bodyRun.get();
    // Checked here too so the body's emit throws a rejection, as Kotlin's flow emit does.
    return run != null && run.emit(event, this::withCheckedStateDelta);
  }

  /**
   * Makes {@code run} the body run that {@link #emitFromBody} sends to; false if another run
   * claimed this state first.
   */
  boolean claimBodyRun(FunctionNode.BodyRun run) {
    return bodyRun.compareAndSet(null, run);
  }

  /** Throws the state-schema rejection that the body run's {@code emit} recorded, if any. */
  void throwIfBodyRejected() {
    FunctionNode.BodyRun run = bodyRun.get();
    if (run != null) {
      run.throwIfRejected();
    }
  }

  /**
   * Returns the state-schema rejection that the body run's {@code emit} recorded, with {@code
   * failure} suppressed, else {@code failure}.
   */
  Throwable bodyRejectionOr(Throwable failure) {
    FunctionNode.BodyRun run = bodyRun.get();
    return run != null ? run.rejectionOr(failure) : failure;
  }

  /** Releases the {@link #emitFromBody} call that waits for {@code event}, if any. */
  void markProcessed(Event event) {
    FunctionNode.BodyRun run = bodyRun.get();
    // A partial event never waits, so it must not release a later event with the same ID.
    if (run != null && !event.partial().orElse(false)) {
      run.markProcessed(event.id());
    }
  }

  /**
   * Returns the paths of the nodes that use this run's output as their output, starting with this
   * run's path.
   */
  ImmutableList<String> outputFor() {
    return outputFor;
  }

  /**
   * Returns whether a non-workflow node takes this run's output, directly or through enclosing
   * workflows, as with {@code useAsOutput}. An enclosing workflow that checks its output passes on
   * its own output instead, so the search stops there.
   */
  boolean isDelegatedToANode() {
    for (NodeExecutionState parent = outputParent; parent != null; parent = parent.outputParent) {
      if (!(parent.node instanceof Workflow)) {
        return true;
      }
      if (parent.checksItsOutput()) {
        return false;
      }
    }
    return false;
  }

  /**
   * Returns whether this run is of a workflow with an output schema, whose descendants' output
   * reaches the workflow's own delegating ancestors only once the workflow has checked it.
   */
  private boolean checksItsOutput() {
    return node instanceof Workflow && node.outputSchema().isPresent();
  }

  /** Returns the trace context the children of this run start in. */
  NodeTracing.TraceContext traceContext() {
    return traceContext;
  }

  /** Sets the trace context the children of this run start in. */
  void traceContext(NodeTracing.TraceContext traceContext) {
    this.traceContext = checkNotNull(traceContext);
  }

  /** Returns the next run ID for a child node named {@code name}, counting from {@code "1"}. */
  String nextChildRunId(String name) {
    return String.valueOf(childRunCounts.merge(name, 1, Integer::sum));
  }

  /** Records that this run ended because a child waits for input. */
  void markWaitsOnChild() {
    waitsOnChild = true;
  }

  /** Returns whether this run ended because a child waits for input. */
  boolean waitsOnChild() {
    return waitsOnChild;
  }

  /** Returns the run counts of the nodes that run at the top of the invocation. */
  ConcurrentMap<String, Integer> topLevelRunCounts() {
    return topLevelRunCounts;
  }

  /**
   * Returns the next run ID that {@code runCounts}, the run counts at the top of an invocation,
   * gives a node named {@code name} under its ancestor agents' {@code parentPath}, which is null
   * when it has none.
   */
  static String nextTopLevelRunId(
      ConcurrentMap<String, Integer> runCounts, @Nullable String parentPath, String name) {
    String key = parentPath == null ? name : parentPath + "/" + name;
    return String.valueOf(runCounts.merge(key, 1, Integer::sum));
  }

  /** Records each run on {@code path}, such as {@code a@1/b@2}, as taken in {@code runCounts}. */
  static void takeRunsOnPath(ConcurrentMap<String, Integer> runCounts, String path) {
    String prefix = null;
    for (String segment : Splitter.on('/').split(path)) {
      int at = segment.lastIndexOf('@');
      if (at < 0) {
        return;
      }
      String name = segment.substring(0, at);
      // A run ID that isn't a count, such as a caller's own, takes no count.
      Integer run = Ints.tryParse(segment.substring(at + 1));
      if (run != null) {
        runCounts.merge(prefix == null ? name : prefix + "/" + name, run, Math::max);
      }
      prefix = prefix == null ? segment : prefix + "/" + segment;
    }
  }

  /**
   * Returns the runs of the children this node runs itself, keyed by {@code name@runId}, which
   * calls with the same run ID share.
   */
  ConcurrentMap<String, NodeRunner.SharedChildRun> childRuns() {
    return childRuns;
  }

  /** Records that this run started; it counts as canceled mid-run until it finishes. */
  void markStarted() {
    unfinishedNodePaths.add(nodePath);
  }

  /** Records that this run finished, with or without a result. */
  void markFinished() {
    unfinishedNodePaths.remove(nodePath);
    if (failure == null) {
      failedNodePaths.remove(nodePath);
    } else {
      failedNodePaths.add(nodePath);
    }
  }

  /** Returns the scope of the work this attempt started. */
  ActivationScope scope() {
    return scope;
  }

  /**
   * Returns whether this run's child {@code childKey}, a {@code name@runId} segment, started in
   * this turn and has not finished. When read before the child runs again, this means a failing
   * sibling or caller canceled it.
   */
  boolean childCanceledMidRun(String childKey) {
    return unfinishedNodePaths.contains(nodePath + "/" + childKey);
  }

  /**
   * Returns whether this run's child {@code childKey} failed in this turn and has not finished
   * cleanly since. A child that takes on its own child's failure leaves no error event to show it.
   */
  boolean childFailedThisTurn(String childKey) {
    return failedNodePaths.contains(nodePath + "/" + childKey);
  }

  /**
   * Returns whether another run at {@code path}, under the same root, started in this turn and has
   * not finished, such as a delegator whose task handed off to this run.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public boolean otherRunInProgress(String path) {
    return !path.equals(nodePath) && unfinishedNodePaths.contains(path);
  }

  /**
   * Returns whether the run at {@code path}, under the same root, started in this turn and has not
   * finished; read before it runs again, this means it was canceled mid-run.
   */
  boolean runCanceledMidRun(String path) {
    return unfinishedNodePaths.contains(path);
  }

  /** Returns whether the run at {@code path}, under the same root, failed in this turn. */
  boolean runFailedThisTurn(String path) {
    return failedNodePaths.contains(path);
  }

  /**
   * Returns the states of this node's children from earlier turns, keyed by {@code name@runId},
   * which the first call reconstructs from the events of {@code invocationContext}.
   */
  synchronized ImmutableMap<String, ResumeScan.RecoveredNode> recoveredChildren(
      InvocationContext invocationContext) {
    if (recoveredChildren == null) {
      recoveredChildren = ResumeScan.scan(invocationContext, nodePath);
    }
    return recoveredChildren;
  }

  /** Returns the parent's state if this run's output is also the parent's, or null. */
  @Nullable NodeExecutionState outputParent() {
    return outputParent;
  }

  /** Returns whether an event has carried the node's own or delegated output. */
  boolean outputEmitted() {
    OutputStatus status = outputState.get().status();
    return status == OutputStatus.EMITTED || status == OutputStatus.DELEGATE_EMITTED;
  }

  /**
   * Records that an event carried the output the node produced, which also makes it the output of
   * each ancestor that delegated its output to this run, up to a workflow that checks its output.
   *
   * @throws IllegalStateException if the node has no unsent output.
   */
  void markOutputEmitted() {
    Object emitted =
        outputState
            .updateAndGet(
                current -> {
                  checkState(
                      current.status() == OutputStatus.PRODUCED
                          || current.status() == OutputStatus.DELEGATE_PRODUCED,
                      "Node '%s' has no unsent output to mark as emitted.",
                      node.name());
                  // It stays delegated, so an output the node produces later is still dropped.
                  return new OutputState(
                      current.status().isDelegated()
                          ? OutputStatus.DELEGATE_EMITTED
                          : OutputStatus.EMITTED,
                      current.value());
                })
            .value();
    for (NodeExecutionState ancestor = outputParent;
        ancestor != null;
        ancestor = ancestor.outputParent) {
      ancestor.recordDelegatedOutput(emitted);
      if (ancestor.checksItsOutput()) {
        break;
      }
    }
  }

  /**
   * Records {@code output}, emitted by a {@code useAsOutput} descendant, as the node's output if
   * the node delegated its output. A later output replaces an earlier one, as when a workflow
   * records its own output after its terminal node's.
   */
  private void recordDelegatedOutput(@Nullable Object output) {
    outputState.updateAndGet(
        current ->
            current.status() == OutputStatus.DELEGATED
                    || current.status() == OutputStatus.DELEGATE_EMITTED
                ? new OutputState(OutputStatus.DELEGATE_EMITTED, output)
                : current);
  }

  /**
   * Delegates the node's output to a {@code useAsOutput} child.
   *
   * @throws IllegalStateException if the node already has an output or a delegate.
   */
  void claimOutputDelegation() {
    outputState.updateAndGet(
        current -> {
          checkState(
              !current.status().isDelegated(),
              "Node '%s' already delegated its output to a useAsOutput child.",
              node.name());
          checkState(
              current.status() == OutputStatus.NONE,
              "Node '%s' already produced an output and cannot delegate it to a useAsOutput child.",
              node.name());
          return DELEGATED_OUTPUT;
        });
  }

  /** Withdraws the delegation of the node's output, unless the delegate has emitted an output. */
  void releaseOutputDelegation() {
    outputState.compareAndSet(DELEGATED_OUTPUT, NO_OUTPUT);
  }

  /**
   * Records {@code output} from a {@code useAsOutput} child as this node's own unsent output when
   * no event carried it for this run, as when the child replays an earlier turn's output.
   *
   * @throws IllegalStateException if the node has no pending delegation
   */
  void adoptReplayedOutput(Object output) {
    checkState(
        outputState.compareAndSet(
            DELEGATED_OUTPUT,
            new OutputState(OutputStatus.DELEGATE_PRODUCED, checkNotNull(output))),
        "Node '%s' adopted a replayed output without a pending delegation.",
        node.name());
  }

  /** Returns whether a {@code useAsOutput} child holds the run's output, so its own is dropped. */
  boolean hasOutputDelegate() {
    return outputState.get().status().isDelegated();
  }

  /**
   * Returns the output a {@code useAsOutput} descendant gave this run, or that the run adopted on
   * replay, or empty if the run did not delegate its output or holds no output yet.
   */
  Optional<Object> delegatedOutput() {
    OutputState current = outputState.get();
    return current.status().isDelegated() ? Optional.ofNullable(current.value()) : Optional.empty();
  }

  /**
   * Replaces the run's delegated output with {@code output}, not yet sent, so the run's final event
   * carries it as the run's own output.
   *
   * @throws IllegalStateException if the run holds no delegated output
   */
  void replaceDelegatedOutput(Object output) {
    checkNotNull(output);
    outputState.updateAndGet(
        current -> {
          checkState(
              current.status() == OutputStatus.DELEGATE_EMITTED
                  || current.status() == OutputStatus.DELEGATE_PRODUCED,
              "Node '%s' has no delegated output to replace.",
              node.name());
          return new OutputState(OutputStatus.DELEGATE_PRODUCED, output);
        });
  }

  /** Returns whether this run replays an outcome recorded in an earlier turn instead of running. */
  boolean isReplay() {
    return replay;
  }

  void markReplay() {
    replay = true;
  }

  /** Returns whether an event has carried the node's current route selection. */
  boolean routesEmitted() {
    return routesEmitted;
  }

  void markRoutesEmitted() {
    routesEmitted = true;
  }

  void addInterruptIds(Collection<String> ids) {
    interruptIds.addAll(ids);
  }

  /** Returns the exception the node failed with, if it failed. */
  Optional<Exception> failure() {
    return Optional.ofNullable(failure);
  }

  /** Records that the node failed with {@code failure}, which it raised itself. */
  void failure(Exception failure) {
    failure(failure, nodePath);
  }

  /**
   * Records that the node failed with {@code failure}, which the node at {@code failureNodePath}
   * raised.
   */
  void failure(Exception failure, String failureNodePath) {
    this.failure = checkNotNull(failure);
    this.failureNodePath = checkNotNull(failureNodePath);
  }

  /**
   * Returns the path of the node that raised {@link #failure()}: this run's path, or the path of a
   * descendant whose failure the node carried up. Empty if the node has not failed.
   */
  Optional<String> failureNodePath() {
    return Optional.ofNullable(failureNodePath);
  }

  /** Status of a run's output. */
  private enum OutputStatus {
    /** The run has no output and no delegate. */
    NONE,
    /** A {@code useAsOutput} child owns the run's output and has emitted none yet. */
    DELEGATED,
    /** The run produced an output that no event has carried yet. */
    PRODUCED,
    /** An event carried the output the run produced. */
    EMITTED,
    /** The run holds a delegate's output, such as a replayed child's, to send on its own event. */
    DELEGATE_PRODUCED,
    /** An event carried the run's delegated output, sent by a descendant or by the run. */
    DELEGATE_EMITTED;

    boolean isDelegated() {
      return this == DELEGATED || this == DELEGATE_PRODUCED || this == DELEGATE_EMITTED;
    }
  }

  /** A run's output status and its output, held together so that each update is atomic. */
  private record OutputState(OutputStatus status, @Nullable Object value) {}

  /** Builder for {@link NodeExecutionState}. */
  static final class Builder {
    private @Nullable Node node;
    private NodeRunner.@Nullable EventSink eventSink;
    private @Nullable Context parent;
    private @Nullable String runId;
    private boolean useAsOutput;
    private @Nullable String isolationScope;
    private Map<String, @Nullable Object> resumeInputs = ImmutableMap.of();
    private @Nullable NodeExecutionState previousAttempt;
    private @Nullable NodeExecutionState topLevelPeer;
    private @Nullable ActivationScope enclosingScope;
    private @Nullable String basePath;

    private Builder() {}

    /** Sets the node this run belongs to. */
    @CanIgnoreReturnValue
    Builder node(Node node) {
      this.node = checkNotNull(node);
      return this;
    }

    /** Sets the sink that receives the events of the run. */
    @CanIgnoreReturnValue
    Builder eventSink(NodeRunner.EventSink eventSink) {
      this.eventSink = checkNotNull(eventSink);
      return this;
    }

    /**
     * Sets the context of the node that ran this node, or null for a root node. A run under a
     * parent extends the parent's node path and starts with the parent's event author.
     */
    @CanIgnoreReturnValue
    Builder parent(@Nullable Context parent) {
      this.parent = parent;
      return this;
    }

    /** Sets the ID of this run among the node's runs. */
    @CanIgnoreReturnValue
    Builder runId(String runId) {
      this.runId = checkNotNull(runId);
      return this;
    }

    /** Sets whether this run's output is also its parent's output. */
    @CanIgnoreReturnValue
    Builder useAsOutput(boolean useAsOutput) {
      this.useAsOutput = useAsOutput;
      return this;
    }

    /** Sets the isolation scope of the run, or null to take the parent's. */
    @CanIgnoreReturnValue
    Builder isolationScope(@Nullable String isolationScope) {
      this.isolationScope = isolationScope;
      return this;
    }

    /** Sets the answers the node resumes with, keyed by interrupt ID. */
    @CanIgnoreReturnValue
    Builder resumeInputs(Map<String, @Nullable Object> resumeInputs) {
      this.resumeInputs = checkNotNull(resumeInputs);
      return this;
    }

    /**
     * Sets the state of the run's previous attempt, or null for a first attempt. A later attempt's
     * count is one higher. It shares the previous attempt's records of unfinished and failed runs
     * and, unless the node is a workflow, its child run IDs and child runs.
     */
    @CanIgnoreReturnValue
    Builder previousAttempt(@Nullable NodeExecutionState previousAttempt) {
      this.previousAttempt = previousAttempt;
      return this;
    }

    /**
     * Sets the state of the root run that this parentless run starts beside, whose records of
     * top-level run IDs and of unfinished and failed runs it shares, or null for a root run.
     */
    @CanIgnoreReturnValue
    Builder topLevelPeer(@Nullable NodeExecutionState topLevelPeer) {
      this.topLevelPeer = topLevelPeer;
      return this;
    }

    /**
     * Sets the scope whose attempt waits for this run's attempts, when it is not the parent's, or
     * null for the parent's.
     */
    @CanIgnoreReturnValue
    Builder enclosingScope(@Nullable ActivationScope enclosingScope) {
      this.enclosingScope = enclosingScope;
      return this;
    }

    /**
     * Sets the node path that a run without a parent extends, such as the path of the ancestor
     * agents of an agent that runs at the top of the invocation, or null to start a new path.
     */
    @CanIgnoreReturnValue
    Builder basePath(@Nullable String basePath) {
      this.basePath = basePath;
      return this;
    }

    /**
     * Builds the state.
     *
     * @throws IllegalStateException if the node, the event sink, or the run ID is not set.
     */
    NodeExecutionState build() {
      return new NodeExecutionState(this);
    }
  }
}
