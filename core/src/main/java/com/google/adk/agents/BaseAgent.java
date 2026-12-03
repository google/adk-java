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

package com.google.adk.agents;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.base.Strings.nullToEmpty;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.lang.String.format;

import com.google.adk.agents.Callbacks.AfterAgentCallback;
import com.google.adk.agents.Callbacks.BeforeAgentCallback;
import com.google.adk.annotations.Experimental;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.flows.llmflows.PersistBarrier;
import com.google.adk.plugins.Plugin;
import com.google.adk.telemetry.Instrumentation;
import com.google.adk.telemetry.Instrumentation.AgentInvocation;
import com.google.adk.telemetry.Tracing;
import com.google.adk.utils.AgentEnums.AgentOrigin;
import com.google.adk.workflow.BaseNode;
import com.google.adk.workflow.NodeExecutionState;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.DoNotCall;
import com.google.genai.types.Content;
import io.opentelemetry.context.Context;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.FlowableTransformer;
import io.reactivex.rxjava3.core.Maybe;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/** Base class for all agents. */
public abstract class BaseAgent extends BaseNode {

  // Pattern for valid agent names.
  private static final String IDENTIFIER_REGEX = "^_?[a-zA-Z0-9]*([. _-][a-zA-Z0-9]+)*$";
  private static final Pattern IDENTIFIER_PATTERN = Pattern.compile(IDENTIFIER_REGEX);

  /**
   * The parent agent in the agent tree. Note that one agent cannot be added to two different
   * parents' sub-agents lists.
   */
  private BaseAgent parentAgent;

  private final ImmutableList<? extends BaseAgent> subAgents;

  private final ImmutableList<? extends BeforeAgentCallback> beforeAgentCallback;
  private final ImmutableList<? extends AfterAgentCallback> afterAgentCallback;

  /**
   * Creates a new BaseAgent.
   *
   * @param name Unique agent name. Cannot be "user" (reserved).
   * @param description Agent purpose; null is treated as an empty string.
   * @param subAgents Agents managed by this agent.
   * @param beforeAgentCallback Callbacks before agent execution. Invoked in order until one doesn't
   *     return null.
   * @param afterAgentCallback Callbacks after agent execution. Invoked in order until one doesn't
   *     return null.
   */
  public BaseAgent(
      String name,
      @Nullable String description,
      @Nullable List<? extends BaseAgent> subAgents,
      @Nullable List<? extends BeforeAgentCallback> beforeAgentCallback,
      @Nullable List<? extends AfterAgentCallback> afterAgentCallback) {
    super(validateAgentName(name), nullToEmpty(description));
    this.parentAgent = null;
    this.subAgents = (subAgents != null) ? ImmutableList.copyOf(subAgents) : ImmutableList.of();
    validateSubAgents(name, this.subAgents);
    this.beforeAgentCallback =
        (beforeAgentCallback != null)
            ? ImmutableList.copyOf(beforeAgentCallback)
            : ImmutableList.of();
    this.afterAgentCallback =
        (afterAgentCallback != null)
            ? ImmutableList.copyOf(afterAgentCallback)
            : ImmutableList.of();

    // Establish parent relationships for all sub-agents if needed.
    for (BaseAgent subAgent : this.subAgents) {
      subAgent.parentAgent(this);
    }
  }

  /**
   * Closes all sub-agents.
   *
   * @return a {@link Completable} that completes when all sub-agents are closed.
   */
  public Completable close() {
    List<Completable> completables = new ArrayList<>();
    this.subAgents.forEach(subAgent -> completables.add(subAgent.close()));
    return Completable.mergeDelayError(completables);
  }

  /**
   * Validates the agent name.
   *
   * @param name The agent name to validate.
   * @return the validated name.
   * @throws IllegalArgumentException if the agent name is null, empty, or does not match the
   *     identifier pattern.
   */
  @CanIgnoreReturnValue
  private static String validateAgentName(String name) {
    if (isNullOrEmpty(name)) {
      throw new IllegalArgumentException("Agent name cannot be null or empty.");
    }
    if (!IDENTIFIER_PATTERN.matcher(name).matches()) {
      throw new IllegalArgumentException(
          format("Agent name '%s' does not match regex '%s'.", name, IDENTIFIER_REGEX));
    }
    checkArgument(
        !name.equals(Role.USER), "Agent name cannot be 'user'; reserved for end-user input.");
    return name;
  }

  /**
   * Validates the sub-agents.
   *
   * @param name The name of the parent agent.
   * @param subAgents The list of sub-agents to validate.
   * @throws IllegalArgumentException if the sub-agents have duplicate names.
   */
  private static void validateSubAgents(
      String name, @Nullable List<? extends BaseAgent> subAgents) {
    if (subAgents == null) {
      return;
    }
    HashSet<String> subAgentNames = new HashSet<>();
    HashSet<String> duplicateSubAgentNames = new HashSet<>();
    for (BaseAgent subAgent : subAgents) {
      String subAgentName = subAgent.name();
      // NOTE: Mocked agents have null names because BaseAgent.name() is a final method that
      // cannot be mocked.
      if (subAgentName != null && !subAgentNames.add(subAgentName)) {
        duplicateSubAgentNames.add(subAgentName);
      }
    }
    if (!duplicateSubAgentNames.isEmpty()) {
      throw new IllegalArgumentException(
          format(
              "Agent named '%s' has sub-agents with duplicate names: %s. Sub-agents: %s",
              name, duplicateSubAgentNames, subAgents));
    }
  }

  /**
   * Retrieves the parent agent in the agent tree.
   *
   * @return the parent agent, or {@code null} if this agent does not have a parent.
   */
  public BaseAgent parentAgent() {
    return parentAgent;
  }

  /**
   * Sets the parent agent.
   *
   * @param parentAgent The parent agent to set.
   */
  protected void parentAgent(BaseAgent parentAgent) {
    this.parentAgent = parentAgent;
  }

  /**
   * Returns the root agent for this agent by traversing up the parent chain.
   *
   * @return the root agent.
   */
  public BaseAgent rootAgent() {
    BaseAgent agent = this;
    while (agent.parentAgent() != null) {
      agent = agent.parentAgent();
    }
    return agent;
  }

  /**
   * Finds an agent (this or descendant) by name.
   *
   * @return an {@link Optional} containing the agent or descendant with the given name, or {@link
   *     Optional#empty()} if not found.
   */
  public Optional<BaseAgent> findAgent(String name) {
    if (this.name().equals(name)) {
      return Optional.of(this);
    }
    return findSubAgent(name);
  }

  /**
   * Recursively search sub agent by name.
   *
   * @return an {@link Optional} containing the sub agent with the given name, or {@link
   *     Optional#empty()} if not found.
   */
  public Optional<BaseAgent> findSubAgent(String name) {
    return subAgents.stream()
        .map(subAgent -> subAgent.findAgent(name))
        .flatMap(Optional::stream)
        .findFirst();
  }

  public List<? extends BaseAgent> subAgents() {
    return subAgents;
  }

  public ImmutableList<? extends BeforeAgentCallback> beforeAgentCallback() {
    return beforeAgentCallback;
  }

  public ImmutableList<? extends AfterAgentCallback> afterAgentCallback() {
    return afterAgentCallback;
  }

  /**
   * Returns the origin of the tool when this agent is used as a tool.
   *
   * @return the tool origin, defaults to "BASE_AGENT".
   */
  public AgentOrigin toolOrigin() {
    return AgentOrigin.BASE_AGENT;
  }

  /**
   * The resolved beforeAgentCallback field as a list.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public ImmutableList<? extends BeforeAgentCallback> canonicalBeforeAgentCallbacks() {
    return beforeAgentCallback;
  }

  /**
   * The resolved afterAgentCallback field as a list.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public ImmutableList<? extends AfterAgentCallback> canonicalAfterAgentCallbacks() {
    return afterAgentCallback;
  }

  /**
   * Creates a shallow copy of the parent context with the agent properly being set to this
   * instance.
   *
   * @param parentContext Parent context to copy.
   * @param keepBranch Whether to keep the parent's branch instead of appending this agent's name.
   * @return the new context for this agent.
   */
  private InvocationContext createInvocationContext(
      InvocationContext parentContext, boolean keepBranch) {
    InvocationContext.Builder builder = parentContext.toBuilder();
    // An agent's context runs that agent, not the node that its parent context ran.
    builder.agent(this).node(null);
    if (!keepBranch) {
      // Only the node's agent, or the target it runs inline in single-turn mode, runs children.
      if (!runsInlineInASingleTurnNode(parentContext)) {
        builder.nodeContext(null);
      }
      // Check for branch to be truthy (not None, not empty string),
      parentContext
          .branch()
          .filter(s -> !s.isEmpty())
          .ifPresent(branch -> builder.branch(branch + "." + name()));
    }
    return builder.build();
  }

  /**
   * Returns whether {@code parentContext} runs inside a single-turn workflow node, which runs every
   * transfer target, however many hops away, inside its node.
   */
  private static boolean runsInlineInASingleTurnNode(InvocationContext parentContext) {
    return parentContext
        .nodeContext()
        .map(nodeContext -> nodeContext.requireNodeState().node())
        .filter(
            node -> node instanceof LlmAgent llmAgent && llmAgent.hasMode(AgentMode.SINGLE_TURN))
        .isPresent();
  }

  /**
   * Runs the agent asynchronously.
   *
   * @param parentContext Parent context to inherit.
   * @return stream of agent-generated events.
   */
  public Flowable<Event> runAsync(InvocationContext parentContext) {
    return runWithCallbacks(parentContext, /* keepBranch= */ false, this::runAsyncImpl);
  }

  /**
   * Runs the agent with the given implementation.
   *
   * @param parentContext Parent context to inherit.
   * @param keepBranch Whether to keep the parent's branch instead of appending this agent's name.
   * @param runImplementation The agent-specific logic to run.
   * @return stream of agent-generated events.
   */
  private Flowable<Event> runWithCallbacks(
      InvocationContext parentContext,
      boolean keepBranch,
      Function<InvocationContext, Flowable<Event>> runImplementation) {
    return Flowable.using(
        () -> {
          Context otelContext = Context.current();
          return Instrumentation.recordAgentInvocation(
              createInvocationContext(parentContext, keepBranch), this, otelContext);
        },
        agentInvocation -> {
          InvocationContext invocationContext = agentInvocation.getCtx();
          if (invocationContext.isCancellationRequested()) {
            return Flowable.empty();
          }
          Context otelContext = agentInvocation.context().otelContext();
          Flowable<Event> mainAndAfterEvents =
              Flowable.defer(
                      () ->
                          invocationContext.isCancellationRequested()
                              ? Flowable.empty()
                              : runImplementation.apply(invocationContext))
                  .compose(Tracing.withContext(otelContext))
                  .concatWith(
                      Flowable.defer(
                              () ->
                                  invocationContext.isCancellationRequested()
                                      ? Flowable.empty()
                                      : callCallback(
                                              afterCallbacksToFunctions(
                                                  invocationContext.pluginManager(),
                                                  afterAgentCallback),
                                              invocationContext)
                                          .toFlowable())
                          .compose(Tracing.withContext(otelContext)));

          return Flowable.defer(
                  () ->
                      invocationContext.isCancellationRequested()
                          ? Flowable.empty()
                          : callCallback(
                                  beforeCallbacksToFunctions(
                                      invocationContext.pluginManager(), beforeAgentCallback),
                                  invocationContext)
                              .compose(Tracing.withContext(otelContext))
                              .flatMapPublisher(
                                  beforeEvent -> {
                                    if (invocationContext.endInvocation()
                                        || invocationContext.isCancellationRequested()) {
                                      return Flowable.just(beforeEvent);
                                    }
                                    return Flowable.just(beforeEvent)
                                        .concatWith(mainAndAfterEvents);
                                  })
                              .switchIfEmpty(
                                  Flowable.defer(
                                      () ->
                                          invocationContext.isCancellationRequested()
                                              ? Flowable.empty()
                                              : mainAndAfterEvents)))
              .doOnNext(agentInvocation::addEvent)
              .doOnError(agentInvocation::setError)
              .compose(Tracing.withContext(otelContext));
        },
        AgentInvocation::close);
  }

  /**
   * Converts before-agent callbacks to functions.
   *
   * @param callbacks Before-agent callbacks.
   * @return callback functions.
   */
  private ImmutableList<Function<CallbackContext, Maybe<Content>>> beforeCallbacksToFunctions(
      Plugin pluginManager, List<? extends BeforeAgentCallback> callbacks) {
    return callbacksToFunctions(
        ctx -> pluginManager.beforeAgentCallback(this, ctx), callbacks, c -> c::call);
  }

  /**
   * Converts after-agent callbacks to functions.
   *
   * @param callbacks After-agent callbacks.
   * @return callback functions.
   */
  private ImmutableList<Function<CallbackContext, Maybe<Content>>> afterCallbacksToFunctions(
      Plugin pluginManager, List<? extends AfterAgentCallback> callbacks) {
    return callbacksToFunctions(
        ctx -> pluginManager.afterAgentCallback(this, ctx), callbacks, c -> c::call);
  }

  private <T> ImmutableList<Function<CallbackContext, Maybe<Content>>> callbacksToFunctions(
      Function<CallbackContext, Maybe<Content>> pluginCallback,
      List<T> callbacks,
      Function<T, Function<CallbackContext, Maybe<Content>>> mapper) {
    return Stream.concat(Stream.of(pluginCallback), callbacks.stream().map(mapper))
        .collect(toImmutableList());
  }

  /**
   * Calls agent callbacks and returns the first produced event, if any.
   *
   * @param agentCallbacks Callback functions.
   * @param invocationContext Current invocation context.
   * @return maybe emitting first event, or empty if none.
   */
  private Maybe<Event> callCallback(
      List<Function<CallbackContext, Maybe<Content>>> agentCallbacks,
      InvocationContext invocationContext) {
    if (agentCallbacks.isEmpty()) {
      return Maybe.empty();
    }

    CallbackContext callbackContext =
        new CallbackContext(invocationContext, /* eventActions= */ null);

    return Flowable.fromIterable(agentCallbacks)
        .concatMap(
            callback -> {
              if (invocationContext.isCancellationRequested()) {
                return Flowable.empty();
              }
              Maybe<Content> maybeContent =
                  Maybe.defer(() -> callback.apply(callbackContext))
                      .takeUntil(
                          invocationContext.cancellationToken().onCancellation().toFlowable());

              return maybeContent
                  .flatMap(
                      content -> {
                        if (invocationContext.isCancellationRequested()) {
                          return Maybe.empty();
                        }
                        invocationContext.setEndInvocation(true);
                        return Maybe.just(
                            Event.builder()
                                .id(invocationContext.newUuid())
                                .timestamp(invocationContext.now().toEpochMilli())
                                .invocationId(invocationContext.invocationId())
                                .author(name())
                                .branch(invocationContext.branch().orElse(null))
                                .actions(callbackContext.eventActions())
                                .content(content)
                                .build());
                      })
                  .toFlowable();
            })
        .firstElement()
        .switchIfEmpty(
            Maybe.defer(
                () -> {
                  if (invocationContext.isCancellationRequested()) {
                    return Maybe.empty();
                  }
                  if (callbackContext.state().hasDelta()
                      || !callbackContext.eventActions().artifactDelta().isEmpty()) {
                    Event.Builder eventBuilder =
                        Event.builder()
                            .id(invocationContext.newUuid())
                            .timestamp(invocationContext.now().toEpochMilli())
                            .invocationId(invocationContext.invocationId())
                            .author(name())
                            .branch(invocationContext.branch().orElse(null))
                            .actions(callbackContext.eventActions());

                    return Maybe.just(eventBuilder.build());
                  } else {
                    return Maybe.empty();
                  }
                }));
  }

  /**
   * Runs the agent synchronously.
   *
   * @param parentContext Parent context to inherit.
   * @return stream of agent-generated events.
   */
  public Flowable<Event> runLive(InvocationContext parentContext) {
    return runWithCallbacks(parentContext, /* keepBranch= */ false, this::runLiveImpl);
  }

  /**
   * Records this agent's end-of-agent checkpoint and returns it as a single-event stream. The
   * recorded state is cleared and the agent marked finished, so a later run skips it.
   *
   * @param context Current invocation context.
   * @return stream of the single {@code endOfAgent = true} checkpoint event.
   */
  final Flowable<Event> endOfAgentAndRecord(InvocationContext context) {
    context.setAgentState(name(), /* agentState= */ null, /* endOfAgent= */ true);
    return Flowable.just(checkpointEvent(context, EventActions.builder().endOfAgent(true).build()));
  }

  /**
   * Records {@code agentState} for this agent and returns the matching checkpoint event as a
   * single-event stream. The agent is left unfinished, so a later run resumes from this checkpoint.
   *
   * @param context Current invocation context.
   * @param agentState The serialized agent state to persist.
   * @return stream of the single checkpoint event carrying {@code agentState}.
   */
  final Flowable<Event> checkpointAndRecord(
      InvocationContext context, Map<String, Object> agentState) {
    context.setAgentState(name(), agentState, /* endOfAgent= */ false);
    return Flowable.just(
        checkpointEvent(context, EventActions.builder().agentState(agentState).build()));
  }

  /** Builds a resumability checkpoint event authored by this agent carrying {@code actions}. */
  private Event checkpointEvent(InvocationContext context, EventActions actions) {
    return Event.builder()
        .id(context.newUuid())
        .timestamp(context.now().toEpochMilli())
        .invocationId(context.invocationId())
        .author(name())
        .branch(context.branch().orElse(null))
        .actions(actions)
        .build();
  }

  /**
   * Delays a sub-agent's completion until the {@code Runner} has saved its last non-partial event
   * that has an id; partial events are not appended to the session, and {@link PersistBarrier}
   * tracks events by id. The {@code Runner} saves events in order, so once that event is saved the
   * earlier ones are too, and the next sub-agent sees their state. That event must reach the {@code
   * Runner} as it is emitted, or the returned stream never completes.
   */
  static FlowableTransformer<Event, Event> completeAfterPersisted(InvocationContext context) {
    return events ->
        Flowable.defer(() -> {
          Context spanContext = Context.current();
          AtomicReference<Event> lastPersistable = new AtomicReference<>();
          return events
              .doOnNext(event -> {
                if (!event.partial().orElse(false) && event.id() != null) {
                  lastPersistable.set(event);
                }
              })
              .concatWith(
                  Completable.defer(
                          () -> {
                            Event last = lastPersistable.get();
                            if (last == null) {
                              return Completable.complete();
                            }
                            return PersistBarrier.awaitPersisted(context, ImmutableList.of(last))
                                // Runner fails the run; complete() would start the next sub-agent.
                                .onErrorResumeNext(unusedError -> Completable.never());
                          })
                      // The wait can end on another thread, without the workflow's trace context.
                      .compose(Tracing.withContext(spanContext)));
        });
  }

  /**
   * Runs this agent as a workflow node, on the node's branch so the nodes after it see its events.
   * It runs the callbacks and {@link #runAsyncImpl} that {@link #runAsync} runs, but does not call
   * an override of {@link #runAsync}. The node input is not used, and each event's author is copied
   * into the node state so that the agent's events keep their own authors instead of an inherited
   * author or the node's name.
   *
   * @throws IllegalStateException if {@code context} is not the context of a workflow node.
   */
  @Experimental
  @Override
  public Flowable<Event> runNode(
      com.google.adk.agents.Context context, @Nullable Object nodeInput) {
    return runAsNode(context, context.invocationContext());
  }

  /** Runs this agent as {@link #runNode} does, but on {@code invocationContext}. */
  final Flowable<Event> runAsNode(
      com.google.adk.agents.Context context, InvocationContext invocationContext) {
    NodeExecutionState nodeState = context.requireNodeState();
    return runWithCallbacks(
            invocationContext.toBuilder()
                .nodePath(nodeState.nodePath())
                .isolationScope(nodeState.isolationScope().orElse(null))
                .nodeContext(context)
                .build(),
            /* keepBranch= */ true,
            this::runAsyncImpl)
        .doOnNext(event -> {
          if (!isNullOrEmpty(event.author())) {
            nodeState.eventAuthor(event.author());
          }
        });
  }

  /**
   * Agent-specific asynchronous logic.
   *
   * @param invocationContext Current invocation context.
   * @return stream of agent-generated events.
   */
  protected abstract Flowable<Event> runAsyncImpl(InvocationContext invocationContext);

  /**
   * Agent-specific synchronous logic.
   *
   * @param invocationContext Current invocation context.
   * @return stream of agent-generated events.
   */
  protected abstract Flowable<Event> runLiveImpl(InvocationContext invocationContext);

  /**
   * Creates a new agent instance from a configuration object.
   *
   * @param config Agent configuration.
   * @param configAbsPath Absolute path to the configuration file.
   * @return new agent instance.
   */
  // TODO: Makes `BaseAgent.fromConfig` a final method and let sub-class to optionally override
  // `_parse_config` to update kwargs if needed.
  @DoNotCall("Always throws java.lang.UnsupportedOperationException")
  public static BaseAgent fromConfig(BaseAgentConfig config, String configAbsPath) {
    throw new UnsupportedOperationException(
        "BaseAgent is abstract. Override fromConfig in concrete subclasses.");
  }

  /**
   * Base Builder for all agents.
   *
   * @param <B> The concrete builder type.
   */
  public abstract static class Builder<B extends Builder<B>> {
    protected String name;
    protected String description;
    protected ImmutableList<BaseAgent> subAgents;
    protected ImmutableList<BeforeAgentCallback> beforeAgentCallback;
    protected ImmutableList<AfterAgentCallback> afterAgentCallback;

    /** This is a safe cast to the concrete builder type. */
    @SuppressWarnings("unchecked")
    protected B self() {
      return (B) this;
    }

    @CanIgnoreReturnValue
    public B name(String name) {
      this.name = name;
      return self();
    }

    @CanIgnoreReturnValue
    public B description(String description) {
      this.description = description;
      return self();
    }

    @CanIgnoreReturnValue
    public B subAgents(List<? extends BaseAgent> subAgents) {
      this.subAgents = ImmutableList.copyOf(subAgents);
      return self();
    }

    @CanIgnoreReturnValue
    public B subAgents(BaseAgent... subAgents) {
      return subAgents(ImmutableList.copyOf(subAgents));
    }

    @CanIgnoreReturnValue
    public B beforeAgentCallback(BeforeAgentCallback beforeAgentCallback) {
      this.beforeAgentCallback = ImmutableList.of(beforeAgentCallback);
      return self();
    }

    @CanIgnoreReturnValue
    public B beforeAgentCallback(List<Callbacks.BeforeAgentCallbackBase> beforeAgentCallback) {
      this.beforeAgentCallback =
          ImmutableList.copyOf(CallbackUtil.getBeforeAgentCallbacks(beforeAgentCallback));
      return self();
    }

    @CanIgnoreReturnValue
    public B afterAgentCallback(AfterAgentCallback afterAgentCallback) {
      this.afterAgentCallback = ImmutableList.of(afterAgentCallback);
      return self();
    }

    @CanIgnoreReturnValue
    public B afterAgentCallback(List<Callbacks.AfterAgentCallbackBase> afterAgentCallback) {
      this.afterAgentCallback =
          ImmutableList.copyOf(CallbackUtil.getAfterAgentCallbacks(afterAgentCallback));
      return self();
    }

    public abstract BaseAgent build();
  }
}
