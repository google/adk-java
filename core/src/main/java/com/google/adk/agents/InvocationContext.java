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

import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.google.adk.annotations.Experimental;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.events.Event;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.memory.BaseMemoryService;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.models.LlmCallsLimitExceededException;
import com.google.adk.platform.UuidProvider;
import com.google.adk.plugins.Plugin;
import com.google.adk.plugins.PluginManager;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.Session;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.adk.workflow.Node;
import com.google.adk.workflow.NodeInfo;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/** The context for an agent invocation. */
public class InvocationContext {

  private final BaseSessionService sessionService;
  private final BaseArtifactService artifactService;
  private final BaseMemoryService memoryService;
  private final Plugin pluginManager;
  @Nullable private final LiveRequestQueue liveRequestQueue;
  private final Map<String, ActiveStreamingTool> activeStreamingTools;
  private final String invocationId;
  private final Session session;
  @Nullable private final Content userContent;
  private final RunConfig runConfig;
  @Nullable private final EventsCompactionConfig eventsCompactionConfig;
  @Nullable private final ContextCacheConfig contextCacheConfig;
  private final FileUriPolicy fileUriPolicy;
  private final @Nullable ResumabilityConfig resumabilityConfig;
  private final InvocationCostManager invocationCostManager;
  private final Map<String, Object> callbackContextData;
  // Shared by reference so a sub-agent's checkpoint is visible to its parent and the runner.
  private final Map<String, Map<String, Object>> agentStates;
  private final Map<String, Boolean> endOfAgents;
  // Shared by reference, so every context of the invocation sees the inputs that nodes inject.
  private final Set<Event> nodeInputs;
  @Nullable private final Scheduler scheduler;
  private final InstantSource instantSource;
  private final UuidProvider uuidProvider;

  @Nullable private String branch;
  private BaseAgent agent;
  private final @Nullable Node node;
  private final @Nullable LlmAgent rootAgentNode;
  private final @Nullable AgentModeOverride agentModeOverride;
  private final @Nullable String nodePath;
  private final @Nullable String isolationScope;
  private final @Nullable Context nodeContext;
  private boolean endInvocation;

  protected InvocationContext(Builder builder) {
    this.sessionService = builder.sessionService;
    this.artifactService = builder.artifactService;
    this.memoryService = builder.memoryService;
    this.pluginManager = builder.pluginManager;
    this.liveRequestQueue = builder.liveRequestQueue;
    this.activeStreamingTools = builder.activeStreamingTools;
    this.branch = builder.branch;
    // Resolved here so subclasses that construct from a builder without build() also get an id.
    this.invocationId = builder.resolveInvocationId();
    this.agent = builder.agent;
    this.node = builder.node;
    this.rootAgentNode = builder.rootAgentNode;
    this.agentModeOverride = builder.agentModeOverride;
    this.nodePath = builder.nodePath;
    this.isolationScope = builder.isolationScope;
    this.nodeContext = builder.nodeContext;
    this.session = builder.session;
    this.userContent = builder.userContent;
    this.runConfig = builder.runConfig;
    this.endInvocation = builder.endInvocation;
    this.eventsCompactionConfig = builder.eventsCompactionConfig;
    this.contextCacheConfig = builder.contextCacheConfig;
    this.fileUriPolicy = builder.fileUriPolicy;
    this.resumabilityConfig = builder.resumabilityConfig;
    this.invocationCostManager = builder.invocationCostManager;
    // Don't copy the callback context data.  This should be the same instance for the full
    // invocation invocation so that Plugins can access the same data it during the invocation
    // across all types of callbacks.
    this.callbackContextData = builder.callbackContextData;
    this.agentStates = builder.agentStates;
    this.endOfAgents = builder.endOfAgents;
    this.nodeInputs = builder.nodeInputs;
    this.scheduler = builder.scheduler;
    this.instantSource = builder.instantSource;
    this.uuidProvider = builder.uuidProvider;
  }

  /** Returns a new {@link Builder} for creating {@link InvocationContext} instances. */
  public static Builder builder() {
    return new Builder();
  }

  /** Returns a {@link Builder} initialized with the values of this instance. */
  public Builder toBuilder() {
    return new Builder(this);
  }

  /** Returns the session service for managing session state. */
  public BaseSessionService sessionService() {
    return sessionService;
  }

  /** Returns the artifact service for persisting artifacts. */
  public BaseArtifactService artifactService() {
    return artifactService;
  }

  /** Returns the memory service for accessing agent memory. */
  public BaseMemoryService memoryService() {
    return memoryService;
  }

  /** Returns the plugin manager for accessing tools and plugins. */
  public Plugin pluginManager() {
    return pluginManager;
  }

  /** Returns a map of tool call IDs to active streaming tools for the current invocation. */
  public Map<String, ActiveStreamingTool> activeStreamingTools() {
    return activeStreamingTools;
  }

  /** Returns the queue for managing live requests, if available for this invocation. */
  public Optional<LiveRequestQueue> liveRequestQueue() {
    return Optional.ofNullable(liveRequestQueue);
  }

  /** Returns the unique ID for this invocation. */
  public String invocationId() {
    return invocationId;
  }

  /**
   * Sets the [branch] ID for the current invocation. A branch represents a fork in the conversation
   * history.
   */
  public void branch(@Nullable String branch) {
    this.branch = branch;
  }

  /**
   * Returns the branch ID for the current invocation, if one is set. A branch represents a fork in
   * the conversation history.
   */
  public Optional<String> branch() {
    return Optional.ofNullable(branch);
  }

  /** Returns the agent being invoked. */
  public BaseAgent agent() {
    return agent;
  }

  /**
   * Returns the workflow node this invocation runs, or empty when it runs an agent. When it runs a
   * node, {@link #agent()} returns a {@link NodeViewAgent} that stands in for it.
   */
  public Optional<Node> node() {
    return Optional.ofNullable(node);
  }

  /**
   * Returns the {@link LlmAgent} passed as the app's root node, whose agent tree runs on the node
   * path, or empty when the app has none.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public Optional<LlmAgent> rootAgentNode() {
    return Optional.ofNullable(rootAgentNode);
  }

  /**
   * Returns the mode {@code agent} runs in as a workflow node in this context, or empty when it
   * runs without one.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public Optional<AgentMode> agentMode(BaseAgent agent) {
    return agentModeOverride != null && agentModeOverride.agent().equals(agent)
        ? Optional.of(agentModeOverride.mode())
        : Optional.empty();
  }

  /**
   * Returns the model steps {@code agent} has taken in its workflow node run, which its delegation
   * rounds share, or 0 outside such a run.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public int stepsTaken(BaseAgent agent) {
    return agentModeOverride != null && agentModeOverride.agent().equals(agent)
        ? agentModeOverride.steps().count.get()
        : 0;
  }

  /**
   * Counts a model call of {@code agent} in its workflow node run, and does nothing outside one.
   */
  private void countStep(BaseAgent agent) {
    if (agentModeOverride != null && agentModeOverride.agent().equals(agent)) {
      agentModeOverride.steps().count.incrementAndGet();
    }
  }

  /**
   * Returns the path of the workflow node the agent runs as, or empty outside a workflow.
   * Sub-agents of the node share this path.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public Optional<String> nodePath() {
    return Optional.ofNullable(nodePath);
  }

  /**
   * Returns the isolation scope of the workflow node that the agent runs as, or the scope set on
   * the builder, or empty when there is none.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public Optional<String> isolationScope() {
    return Optional.ofNullable(isolationScope);
  }

  /**
   * Returns the context of the workflow node that the agent runs as, so its tools can run a
   * sub-agent as a child node, or empty outside a workflow and for the node agent's sub-agents.
   */
  Optional<Context> nodeContext() {
    return Optional.ofNullable(nodeContext);
  }

  /**
   * Returns whether {@code event} is a user turn that a workflow node other than this context's
   * added as its input, which the agent here does not see. Outside a node, every node's input is
   * another node's.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public boolean isOtherNodeInput(Event event) {
    return nodeInputs.contains(event) && !event.nodeInfo().map(NodeInfo::path).equals(nodePath());
  }

  /**
   * Records {@code event} as a node's input for the rest of the invocation. It stays recorded after
   * the node removes it, so a copy of the session events taken earlier still filters it out.
   */
  void trackNodeInput(Event event) {
    nodeInputs.add(event);
  }

  /** Returns the session associated with this invocation. */
  public Session session() {
    return session;
  }

  /**
   * Returns a snapshot of the session's events, keeping only those on the branch this invocation is
   * running on, without other workflow nodes' inputs.
   *
   * <p>The rule is author-asymmetric on purpose, so a confirmation the user answered on a
   * sub-branch stays visible while a descendant agent's own events do not.
   */
  public ImmutableList<Event> eventsOnCurrentBranch() {
    ImmutableList<Event> events = session.immutableEvents();
    // Snapshot the mutable branch too, so it cannot change between the id set and the filter.
    @Nullable String scopeBranch = branch;
    // Only the user-response cross-check needs these, and a null or empty branch skips it.
    ImmutableSet<String> branchFunctionCallIds =
        isNullOrEmpty(scopeBranch) ? ImmutableSet.of() : branchFunctionCallIds(events, scopeBranch);
    // Another node's input can be the latest user event, which confirmation and resume read.
    return events.stream()
        .filter(event -> !isOtherNodeInput(event))
        .filter(event -> isOnCurrentBranch(event, scopeBranch, branchFunctionCallIds))
        .collect(toImmutableList());
  }

  /**
   * Returns whether {@code event} belongs to this invocation's branch.
   *
   * <p>A user event matches this branch, a descendant sub-branch, or no branch at all; one carrying
   * function responses must additionally answer a call issued on this branch or below, which is
   * what stops a reply leaking in from a parallel tree. Any other event must sit on exactly this
   * branch, so a descendant's own events stay hidden.
   */
  private boolean isOnCurrentBranch(
      Event event, @Nullable String scopeBranch, ImmutableSet<String> branchFunctionCallIds) {
    @Nullable String eventBranch = event.branch().orElse(null);
    if (!Objects.equals(event.author(), Role.USER)) {
      return Objects.equals(eventBranch, scopeBranch);
    }
    if (!isNullOrEmpty(scopeBranch)) {
      ImmutableSet<String> responseIds =
          event.functionResponses().stream()
              .map(FunctionResponse::id)
              .flatMap(Optional::stream)
              .collect(toImmutableSet());
      if (!responseIds.isEmpty() && Collections.disjoint(responseIds, branchFunctionCallIds)) {
        return false;
      }
    }
    // Mirrors Python's `self.branch` guard: an empty branch has no descendants.
    return eventBranch == null
        || scopeBranch == null
        || eventBranch.equals(scopeBranch)
        || (!scopeBranch.isEmpty() && eventBranch.startsWith(scopeBranch + "."));
  }

  /**
   * Returns the IDs of function calls issued on this branch or on a descendant sub-branch.
   *
   * <p>Branches are dot-joined, so the trailing dot keeps the prefix test on a segment boundary.
   */
  private ImmutableSet<String> branchFunctionCallIds(
      ImmutableList<Event> events, String scopeBranch) {
    return events.stream()
        .filter(event -> isOnBranchOrDescendant(event.branch().orElse(null), scopeBranch))
        .flatMap(event -> event.functionCalls().stream())
        .map(FunctionCall::id)
        .flatMap(Optional::stream)
        .collect(toImmutableSet());
  }

  /**
   * Returns whether {@code eventBranch} is on {@code scopeBranch} or a dot-separated descendant.
   * When {@code scopeBranch} is null or empty, every branch counts.
   */
  private static boolean isOnBranchOrDescendant(
      @Nullable String eventBranch, @Nullable String scopeBranch) {
    if (isNullOrEmpty(scopeBranch)) {
      return true;
    }
    return !isNullOrEmpty(eventBranch)
        && (eventBranch.equals(scopeBranch) || eventBranch.startsWith(scopeBranch + "."));
  }

  /** Returns the user content that triggered this invocation, if any. */
  public Optional<Content> userContent() {
    return Optional.ofNullable(userContent);
  }

  /** Returns the configuration for the current agent run. */
  public RunConfig runConfig() {
    return runConfig;
  }

  /**
   * Returns a map for storing temporary context data that can be shared between different parts of
   * the invocation (e.g., before/on/after model callbacks).
   */
  public Map<String, Object> callbackContextData() {
    return callbackContextData;
  }

  /**
   * Returns whether this invocation should be ended, e.g., due to reaching a terminal state or
   * error.
   */
  public boolean endInvocation() {
    return endInvocation;
  }

  /** Sets whether this invocation should be ended. */
  public void setEndInvocation(boolean endInvocation) {
    this.endInvocation = endInvocation;
  }

  /** Returns the application name associated with the session. */
  public String appName() {
    return session.appName();
  }

  /** Returns the user ID associated with the session. */
  public String userId() {
    return session.userId();
  }

  /**
   * Returns the {@link Scheduler} on which this invocation runs the work ADK hands to worker
   * threads: the sub-agents of a {@code ParallelAgent}, tool calls in {@code
   * ToolExecutionMode.PARALLEL_SUBSCRIBE} mode, the nodes of a workflow graph and the items of a
   * {@code parallelNode}, workflow node retries and attempts with a timeout, the hop that starts
   * the live send loop, and the work that resumes after a wait for the {@code Runner} to save
   * events. A workflow {@code FunctionNode} decodes its input and runs its confirmation predicate
   * and body on it, unless {@code FunctionNode.Builder#scheduler} sets another; then only the
   * hand-back after them runs on it. An agent-level setting ({@code
   * ParallelAgent.Builder#scheduler}, {@code LlmAgent.Builder#executor}) takes precedence over this
   * scheduler, which defaults to {@link Schedulers#io()}. A bounded scheduler limits how many
   * thread-blocking graph nodes run at once, and it deadlocks once every thread holds a node
   * blocked on {@code runNode(...).blockingGet()} for a child, such as a nested workflow or a
   * {@code FunctionNode}, that also needs a thread.
   */
  public Scheduler scheduler() {
    return scheduler != null ? scheduler : Schedulers.io();
  }

  /** Returns the {@link InstantSource} for this invocation. */
  public InstantSource instantSource() {
    return instantSource;
  }

  /** Returns the {@link UuidProvider} for this invocation. */
  public UuidProvider uuidProvider() {
    return uuidProvider;
  }

  /** Returns the current time from this invocation's {@link InstantSource}. */
  public Instant now() {
    return instantSource.instant();
  }

  /** Returns a new unique identifier from this invocation's {@link UuidProvider}. */
  public String newUuid() {
    return uuidProvider.newUuid();
  }

  /** Generates a new unique ID for an invocation context. */
  public static String newInvocationContextId() {
    return newInvocationContextId(UuidProvider.SYSTEM);
  }

  /** Generates a new unique ID for an invocation context using the given {@link UuidProvider}. */
  public static String newInvocationContextId(UuidProvider uuidProvider) {
    return "e-" + uuidProvider.newUuid();
  }

  /**
   * Increments the count of LLM calls made during this invocation and throws an exception if the
   * limit defined in {@link RunConfig} is exceeded. In a workflow node run it also counts a model
   * step of the node's agent, which its delegation rounds share.
   *
   * @throws LlmCallsLimitExceededException if the call limit is exceeded
   */
  public void incrementLlmCallsCount() throws LlmCallsLimitExceededException {
    this.invocationCostManager.incrementAndEnforceLlmCallsLimit(this.runConfig);
    countStep(agent);
  }

  /** Returns the events compaction configuration for the current agent run. */
  public Optional<EventsCompactionConfig> eventsCompactionConfig() {
    return Optional.ofNullable(eventsCompactionConfig);
  }

  /** Returns the context cache configuration for the current agent run. */
  public Optional<ContextCacheConfig> contextCacheConfig() {
    return Optional.ofNullable(contextCacheConfig);
  }

  /**
   * Returns the policy deciding which file URIs reach the model, {@link
   * FileUriPolicy#defaultPolicy()} unless the runner sets another; see {@link
   * com.google.adk.apps.App.Builder#fileUriPolicy}. Live connections are checked too.
   */
  @Experimental
  public FileUriPolicy fileUriPolicy() {
    return fileUriPolicy;
  }

  /** Returns whether the current invocation is resumable. */
  @Experimental
  public boolean isResumable() {
    return resumabilityConfig != null && resumabilityConfig.isResumable();
  }

  /**
   * Returns whether the invocation runs the legacy resumption flow: the behavior {@link
   * #isResumable()} had before durable checkpoints existed. It is a separate flow, not a weaker
   * {@link #isResumable()}, so a caller wanting either has to ask for both.
   *
   * @deprecated Reports the deprecated plain-text continuation shim and goes away with it; use
   *     {@link #isResumable()}.
   */
  @Deprecated
  @SuppressWarnings("deprecation") // The shim it reads is deprecated by design.
  public boolean isLegacyResumability() {
    return resumabilityConfig != null && resumabilityConfig.isPlainTextContinuationAutoResume();
  }

  /**
   * Returns an unmodifiable view of the per-agent resumability checkpoint states for this
   * invocation, keyed by agent name. The backing map is shared by reference across derived contexts
   * within the invocation; mutate it only through {@link #setAgentState}.
   */
  @Experimental
  public Map<String, Map<String, Object>> agentStates() {
    return Collections.unmodifiableMap(agentStates);
  }

  /**
   * Returns an unmodifiable view of the per-agent end-of-agent flags for this invocation, keyed by
   * agent name.
   */
  @Experimental
  public Map<String, Boolean> endOfAgents() {
    return Collections.unmodifiableMap(endOfAgents);
  }

  /**
   * Sets the checkpoint state of an agent explicitly. Does not implicitly initialize.
   *
   * @param agentName the agent whose state to set.
   * @param agentState the serialized agent state to store; ignored when {@code endOfAgent} is true.
   * @param endOfAgent when true, marks the agent finished and drops any stored state.
   */
  void setAgentState(
      String agentName, @Nullable Map<String, Object> agentState, boolean endOfAgent) {
    if (endOfAgent) {
      endOfAgents.put(agentName, true);
      agentStates.remove(agentName);
    } else if (agentState != null) {
      // LinkedHashMap, not ImmutableMap.copyOf: a deserialized agentState may carry a null value.
      agentStates.put(agentName, Collections.unmodifiableMap(new LinkedHashMap<>(agentState)));
      endOfAgents.put(agentName, false);
    } else {
      endOfAgents.remove(agentName);
      agentStates.remove(agentName);
    }
  }

  /** Recursively resets the checkpoint state of all sub-agents of the given agent. */
  void resetSubAgentStates(String agentName) {
    Optional<BaseAgent> target = agent.findAgent(agentName);
    if (target.isEmpty()) {
      return;
    }
    for (BaseAgent subAgent : target.get().subAgents()) {
      setAgentState(subAgent.name(), /* agentState= */ null, /* endOfAgent= */ false);
      resetSubAgentStates(subAgent.name());
    }
  }

  /**
   * Rehydrates {@link #agentStates()} and {@link #endOfAgents()} from the current invocation's
   * history when this invocation is resumable. For each event carrying agent-state information,
   * sets the authoring agent's checkpoint; for a non-workflow author that already produced content,
   * seeds an empty state so it is treated as mid-run.
   */
  @Experimental
  public void populateInvocationAgentStates() {
    if (!isResumable()) {
      return;
    }
    for (Event event : events(/* currentInvocation= */ true, /* currentBranch= */ false)) {
      String author = event.author();
      if (author == null) {
        continue;
      }
      Optional<Map<String, Object>> agentState = event.actions().agentState();
      // The deprecated setEndInvocation aliases endOfAgent, so only a content-less marker counts.
      if (event.actions().endOfAgent() && event.content().isEmpty()) {
        endOfAgents.put(author, true);
        agentStates.remove(author);
      } else if (agentState.isPresent()) {
        setAgentState(author, agentState.get(), /* endOfAgent= */ false);
      } else if (!author.equals(Role.USER)
          && event.content().isPresent()
          && !agentStates.containsKey(author)) {
        // Content after an end-of-agent marker reopens the agent, as in Python.
        agentStates.put(author, ImmutableMap.of());
        endOfAgents.put(author, false);
      }
    }
  }

  /**
   * Returns the current session's events, optionally filtered to the current invocation and/or the
   * current branch. Reads the in-memory {@link Session#events()} list, which {@link
   * BaseSessionService#appendEvent} keeps in sync. A {@code null}-branch event is visible on any
   * branch, and other workflow nodes' inputs never are.
   *
   * @param currentInvocation whether to filter to events from this invocation.
   * @param currentBranch whether to filter to events on this branch (or with no branch).
   */
  @Experimental
  public ImmutableList<Event> events(boolean currentInvocation, boolean currentBranch) {
    // eventsOnCurrentBranch owns branch filtering: author-asymmetric rule and cross-branch guard.
    List<Event> results;
    if (currentBranch) {
      results = new ArrayList<>(eventsOnCurrentBranch());
    } else {
      results = new ArrayList<>(session.immutableEvents());
      results.removeIf(this::isOtherNodeInput);
    }
    if (currentInvocation) {
      results.removeIf(event -> !invocationId.equals(event.invocationId()));
    }
    return ImmutableList.copyOf(results);
  }

  /**
   * Returns whether to pause the invocation right after this event: it is resumable and the event
   * carries a long-running function call, including a synthetic {@code adk_request_confirmation}
   * HITL request. Pausing, unlike ending, leaves the invocation resumable.
   */
  @Experimental
  public boolean shouldPauseInvocation(Event event) {
    return isResumable() && carriesLongRunningCall(event);
  }

  /**
   * Returns whether the event carries a long-running function call, independent of the mode. Shared
   * with the legacy flow's check so the two cannot drift apart.
   */
  private static boolean carriesLongRunningCall(Event event) {
    return Functions.hasPendingLongRunningCall(event);
  }

  /**
   * Returns whether a paused call on this branch or a descendant sub-branch in this invocation is
   * still unanswered. Inside a workflow node, limits matches to this node's path or descendants so
   * a paused sibling branch does not block a joined node.
   */
  boolean hasUnansweredLongRunningCallOnBranch() {
    return isResumable()
        && hasUnansweredLongRunningCall(
            events(/* currentInvocation= */ true, /* currentBranch= */ false),
            unused -> true,
            CallScanScope.RESUMABLE_TREE);
  }

  /**
   * Returns whether a paused call made anywhere inside {@code agent}'s subtree on this branch and
   * node path is still unanswered. Workflow agents use this to detect a sub-agent that paused
   * without emitting an event, including across nested {@link ParallelAgent} branches.
   */
  boolean hasUnansweredLongRunningCallIn(BaseAgent agent) {
    if (!isResumable()) {
      return false;
    }
    Set<String> scope = new HashSet<>();
    collectAgentNames(agent, scope);
    return hasUnansweredLongRunningCall(
        events(/* currentInvocation= */ true, /* currentBranch= */ false),
        scope::contains,
        CallScanScope.RESUMABLE_TREE);
  }

  /**
   * Returns whether a long-running call that {@code agent} made on this branch in this invocation
   * is unanswered, so a run on another branch does not count. A response that asks to confirm the
   * call is no answer to it.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public boolean hasUnansweredLongRunningCallBy(BaseAgent agent) {
    return hasUnansweredLongRunningCall(
        events(/* currentInvocation= */ true, /* currentBranch= */ true),
        agent.name()::equals,
        CallScanScope.OWN_BRANCH);
  }

  private static void collectAgentNames(BaseAgent agent, Set<String> names) {
    if (!names.add(agent.name())) {
      return;
    }
    for (BaseAgent subAgent : agent.subAgents()) {
      collectAgentNames(subAgent, names);
    }
  }

  private enum CallScanScope {
    /** Resumable branch/subtree check: includes sub-branches and inline calls. */
    RESUMABLE_TREE,
    /** Single-agent check on this branch: only long-running IDs. */
    OWN_BRANCH
  }

  private record AwaitedCall(String id, String branch, String nodePath, boolean inScope) {}

  /**
   * Whether any in-scope pausing call event in {@code events} still has an unanswered call. Tracks
   * out-of-scope pausing calls too so an unbranched response to one does not clear an in-scope call
   * sharing its id. Confirmation-request placeholder responses do not answer their calls.
   */
  private boolean hasUnansweredLongRunningCall(
      ImmutableList<Event> events, Predicate<String> authorFilter, CallScanScope scanScope) {
    if (events.isEmpty()) {
      return false;
    }
    boolean resumableTree = scanScope == CallScanScope.RESUMABLE_TREE;
    List<AwaitedCall> unanswered = new ArrayList<>();
    for (Event event : events) {
      if (!unanswered.isEmpty()) {
        Set<String> pendingConfirmations = event.actions().requestedToolConfirmations().keySet();
        for (FunctionResponse response : event.functionResponses()) {
          response
              .id()
              .filter(id -> !pendingConfirmations.contains(id))
              .ifPresent(id -> removeAnsweredCall(unanswered, event, id));
        }
      }
      if (!carriesLongRunningCall(event)) {
        continue;
      }
      boolean inScope =
          authorFilter.test(event.author())
              && (!resumableTree
                  || (isOnBranchOrDescendant(event.branch().orElse(null), branch)
                      && isOnNodePathOrDescendant(
                          event.nodeInfo().map(NodeInfo::path).orElse(null), nodePath)));
      String callBranch = event.branch().orElse("");
      String callNodePath = event.nodeInfo().map(NodeInfo::path).orElse("");
      Set<String> longRunningIds = event.longRunningToolIds().orElse(ImmutableSet.of());
      Set<String> awaitedIds = new HashSet<>();
      if (resumableTree) {
        // Match StepResume.pauseLeftCallsUnanswered: union calls and long-running ids.
        for (FunctionCall call : event.functionCalls()) {
          call.id().ifPresent(awaitedIds::add);
        }
        awaitedIds.addAll(longRunningIds);
      } else {
        for (FunctionCall call : event.functionCalls()) {
          call.id().filter(longRunningIds::contains).ifPresent(awaitedIds::add);
        }
      }
      for (String id : awaitedIds) {
        unanswered.add(new AwaitedCall(id, callBranch, callNodePath, inScope));
      }
    }
    return unanswered.stream().anyMatch(AwaitedCall::inScope);
  }

  /**
   * Returns whether {@code eventPath} belongs to {@code scopeNodePath} or a descendant workflow
   * node. Outside a workflow node ({@code scopeNodePath} null or empty), every path counts.
   */
  private static boolean isOnNodePathOrDescendant(
      @Nullable String eventPath, @Nullable String scopeNodePath) {
    if (isNullOrEmpty(scopeNodePath)) {
      return true;
    }
    return !isNullOrEmpty(eventPath)
        && (eventPath.equals(scopeNodePath) || eventPath.startsWith(scopeNodePath + "/"));
  }

  /**
   * Removes at most one awaited call from this invocation's pausing events; unlike {@code
   * Functions.markAnsweredCall}, all candidates share one invocation and no LRO tie-break applies.
   */
  private static void removeAnsweredCall(
      List<AwaitedCall> unanswered, Event responseEvent, String responseId) {
    String eventBranch = responseEvent.branch().orElse("");
    String eventPath = responseEvent.nodeInfo().map(NodeInfo::path).orElse("");
    boolean isUser = Objects.equals(responseEvent.author(), Role.USER);
    int bestIndex = -1;
    int bestRank = Integer.MAX_VALUE;
    for (int i = unanswered.size() - 1; i >= 0; i--) {
      AwaitedCall call = unanswered.get(i);
      if (!call.id().equals(responseId)) {
        continue;
      }
      boolean exactBranch = eventBranch.equals(call.branch());
      boolean exactPath = eventPath.equals(call.nodePath());
      if (!isUser) {
        if (exactBranch && exactPath) {
          unanswered.remove(i);
          return;
        }
        continue;
      }
      if ((!eventBranch.isEmpty() && !exactBranch) || (!eventPath.isEmpty() && !exactPath)) {
        continue;
      }
      int rank = exactBranch ? 0 : 1;
      if (rank < bestRank) {
        bestRank = rank;
        bestIndex = i;
        if (rank == 0) {
          break;
        }
      }
    }
    if (bestIndex >= 0) {
      unanswered.remove(bestIndex);
    }
  }

  /**
   * Finds the current-invocation event whose function call matches any function response id in
   * {@code functionResponseEvent}, preferring an unanswered long-running call on the response's
   * branch and node path. Matching any id (not just the first) keeps parallel function responses
   * resolvable when their calls interleave.
   */
  Optional<Event> findMatchingFunctionCall(Event functionResponseEvent) {
    if (functionResponseEvent.functionResponses().isEmpty()) {
      return Optional.empty();
    }
    ImmutableList<Event> events = events(/* currentInvocation= */ true, /* currentBranch= */ false);
    List<Event> searchEvents = new ArrayList<>(events.size() + 1);
    for (Event event : events) {
      // Only calls before the response can be answered by it.
      if (event.id().equals(functionResponseEvent.id())) {
        break;
      }
      searchEvents.add(event);
    }
    searchEvents.add(functionResponseEvent);
    return Functions.findMatchingFunctionCallEvent(searchEvents);
  }

  private static class InvocationCostManager {
    private final AtomicInteger numberOfLlmCalls = new AtomicInteger(0);

    void incrementAndEnforceLlmCallsLimit(RunConfig runConfig)
        throws LlmCallsLimitExceededException {
      int currentCount = this.numberOfLlmCalls.incrementAndGet();

      if (runConfig != null
          && runConfig.maxLlmCalls() > 0
          && currentCount > runConfig.maxLlmCalls()) {
        throw new LlmCallsLimitExceededException(
            "Max number of llm calls limit of " + runConfig.maxLlmCalls() + " exceeded");
      }
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (!(o instanceof InvocationCostManager that)) {
        return false;
      }
      return numberOfLlmCalls.get() == that.numberOfLlmCalls.get();
    }

    @Override
    public int hashCode() {
      return Integer.hashCode(numberOfLlmCalls.get());
    }
  }

  /**
   * The mode a workflow node runs its agent in, keyed to that agent so the sub-agents it reaches
   * run without it, and the model steps it took in the node run.
   */
  private record AgentModeOverride(BaseAgent agent, AgentMode mode, StepCounter steps) {}

  /**
   * The model steps an agent took in its node run, shared by the contexts copied from it. Equal by
   * value, as {@link InvocationCostManager} is, so it keeps {@link InvocationContext#equals}.
   */
  private static final class StepCounter {
    private final AtomicInteger count = new AtomicInteger();

    @Override
    public boolean equals(Object o) {
      return this == o || (o instanceof StepCounter that && count.get() == that.count.get());
    }

    @Override
    public int hashCode() {
      return Integer.hashCode(count.get());
    }
  }

  /** Builder for {@link InvocationContext}. */
  public static class Builder {

    private Builder() {}

    private Builder(InvocationContext context) {
      this.sessionService = context.sessionService;
      this.artifactService = context.artifactService;
      this.memoryService = context.memoryService;
      this.pluginManager = context.pluginManager;
      this.liveRequestQueue = context.liveRequestQueue;
      this.activeStreamingTools = new ConcurrentHashMap<>(context.activeStreamingTools);
      this.branch = context.branch;
      this.invocationId = context.invocationId;
      this.invocationIdSet = true;
      this.agent = context.agent;
      this.node = context.node;
      this.rootAgentNode = context.rootAgentNode;
      this.agentModeOverride = context.agentModeOverride;
      this.nodePath = context.nodePath;
      this.isolationScope = context.isolationScope;
      this.nodeContext = context.nodeContext;
      this.session = context.session;
      this.userContent = context.userContent;
      this.runConfig = context.runConfig;
      this.endInvocation = context.endInvocation;
      this.eventsCompactionConfig = context.eventsCompactionConfig;
      this.contextCacheConfig = context.contextCacheConfig;
      this.fileUriPolicy = context.fileUriPolicy;
      this.resumabilityConfig = context.resumabilityConfig;
      this.invocationCostManager = context.invocationCostManager;
      // Don't copy the callback context data.  This should be the same instance for the full
      // invocation invocation so that Plugins can access the same data it during the invocation
      // across all types of callbacks.
      this.callbackContextData = context.callbackContextData;
      // Shared by reference, not copied: the checkpoints belong to the invocation, not a context.
      this.agentStates = context.agentStates;
      this.endOfAgents = context.endOfAgents;
      this.nodeInputs = context.nodeInputs;
      this.scheduler = context.scheduler;
      this.instantSource = context.instantSource;
      this.uuidProvider = context.uuidProvider;
    }

    private BaseSessionService sessionService;
    private BaseArtifactService artifactService;
    private BaseMemoryService memoryService;
    private Plugin pluginManager = new PluginManager();
    @Nullable private LiveRequestQueue liveRequestQueue = null;
    private Map<String, ActiveStreamingTool> activeStreamingTools = new ConcurrentHashMap<>();
    @Nullable private String branch = null;
    private @Nullable String invocationId;
    // Distinguishes "never set" (an id is minted from the UuidProvider) from an explicit null.
    private boolean invocationIdSet;
    private BaseAgent agent;
    private @Nullable Node node;
    private @Nullable LlmAgent rootAgentNode;
    private @Nullable AgentModeOverride agentModeOverride;
    private @Nullable String nodePath;
    private @Nullable String isolationScope;
    private @Nullable Context nodeContext;
    private Session session;
    @Nullable private Content userContent = null;
    private RunConfig runConfig = RunConfig.builder().build();
    private boolean endInvocation = false;
    @Nullable private EventsCompactionConfig eventsCompactionConfig;
    @Nullable private ContextCacheConfig contextCacheConfig;
    private FileUriPolicy fileUriPolicy = FileUriPolicy.defaultPolicy();
    private @Nullable ResumabilityConfig resumabilityConfig;
    private InvocationCostManager invocationCostManager = new InvocationCostManager();
    private Map<String, Object> callbackContextData = new ConcurrentHashMap<>();
    private Map<String, Map<String, Object>> agentStates = new ConcurrentHashMap<>();
    private Map<String, Boolean> endOfAgents = new ConcurrentHashMap<>();
    private Set<Event> nodeInputs =
        Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
    @Nullable private Scheduler scheduler = null;
    private InstantSource instantSource = InstantSource.system();
    private UuidProvider uuidProvider = UuidProvider.SYSTEM;

    /**
     * Sets the session service for managing session state.
     *
     * @param sessionService the session service to use; required.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder sessionService(BaseSessionService sessionService) {
      this.sessionService = sessionService;
      return this;
    }

    /**
     * Sets the artifact service for persisting artifacts.
     *
     * @param artifactService the artifact service to use; required.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder artifactService(BaseArtifactService artifactService) {
      this.artifactService = artifactService;
      return this;
    }

    /**
     * Sets the memory service for accessing agent memory.
     *
     * @param memoryService the memory service to use.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder memoryService(BaseMemoryService memoryService) {
      this.memoryService = memoryService;
      return this;
    }

    /**
     * Sets the plugin manager for accessing tools and plugins.
     *
     * @param pluginManager the plugin manager to use.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder pluginManager(Plugin pluginManager) {
      this.pluginManager = pluginManager;
      return this;
    }

    /**
     * Sets the queue for managing live requests.
     *
     * @param liveRequestQueue the queue for managing live requests.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder liveRequestQueue(@Nullable LiveRequestQueue liveRequestQueue) {
      this.liveRequestQueue = liveRequestQueue;
      return this;
    }

    /**
     * Sets the branch ID for the invocation.
     *
     * @param branch the branch ID for the invocation.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder branch(@Nullable String branch) {
      this.branch = branch;
      return this;
    }

    /**
     * Sets the unique ID for the invocation.
     *
     * @param invocationId the unique ID for the invocation.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder invocationId(String invocationId) {
      this.invocationId = invocationId;
      this.invocationIdSet = true;
      return this;
    }

    /**
     * Sets the agent being invoked.
     *
     * @param agent the agent being invoked; required.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder agent(BaseAgent agent) {
      this.agent = agent;
      return this;
    }

    /**
     * Sets the workflow node the invocation runs, or null when it runs an agent. When the
     * invocation runs a node, its agent is a {@link NodeViewAgent} that stands in for the node.
     */
    @CanIgnoreReturnValue
    public Builder node(@Nullable Node node) {
      this.node = node;
      return this;
    }

    /**
     * Sets the {@link LlmAgent} passed as the app's root node, or null when the app has none.
     *
     * <p>This method is only for use by Agent Development Kit.
     */
    @CanIgnoreReturnValue
    public Builder rootAgentNode(@Nullable LlmAgent rootAgentNode) {
      this.rootAgentNode = rootAgentNode;
      return this;
    }

    /** Sets the path of the workflow node that the agent runs as. */
    @CanIgnoreReturnValue
    Builder nodePath(String nodePath) {
      this.nodePath = nodePath;
      return this;
    }

    /**
     * Sets the isolation scope the agent reads its history from; it does not put the scope on the
     * events the agent writes. A workflow node run replaces it with the node's own.
     *
     * <p>This method is only for use by Agent Development Kit.
     */
    @Experimental
    @CanIgnoreReturnValue
    public Builder isolationScope(@Nullable String isolationScope) {
      this.isolationScope = isolationScope;
      return this;
    }

    /** Sets the context of the workflow node that the agent runs as. */
    @CanIgnoreReturnValue
    Builder nodeContext(@Nullable Context nodeContext) {
      this.nodeContext = nodeContext;
      return this;
    }

    /** Sets the mode {@code agent} runs in as a workflow node, replacing any earlier one. */
    @CanIgnoreReturnValue
    Builder agentMode(BaseAgent agent, AgentMode mode) {
      this.agentModeOverride = new AgentModeOverride(agent, mode, new StepCounter());
      return this;
    }

    /**
     * Sets the session associated with this invocation.
     *
     * @param session the session associated with this invocation; required.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder session(Session session) {
      this.session = session;
      return this;
    }

    /**
     * Sets the user content that triggered this invocation.
     *
     * @param userContent the user content that triggered this invocation.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder userContent(@Nullable Content userContent) {
      this.userContent = userContent;
      return this;
    }

    /**
     * Sets the configuration for the current agent run.
     *
     * @param runConfig the configuration for the current agent run.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder runConfig(RunConfig runConfig) {
      this.runConfig = runConfig;
      return this;
    }

    /**
     * Sets whether this invocation should be ended.
     *
     * @param endInvocation whether this invocation should be ended.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder endInvocation(boolean endInvocation) {
      this.endInvocation = endInvocation;
      return this;
    }

    /**
     * Sets the events compaction configuration for the current agent run.
     *
     * @param eventsCompactionConfig the events compaction configuration.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder eventsCompactionConfig(@Nullable EventsCompactionConfig eventsCompactionConfig) {
      this.eventsCompactionConfig = eventsCompactionConfig;
      return this;
    }

    /**
     * Sets the context cache configuration for the current agent run.
     *
     * @param contextCacheConfig the context cache configuration.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder contextCacheConfig(@Nullable ContextCacheConfig contextCacheConfig) {
      this.contextCacheConfig = contextCacheConfig;
      return this;
    }

    /**
     * Sets the policy deciding which file URIs reach the model. {@code null} selects {@link
     * FileUriPolicy#defaultPolicy()}.
     */
    @Experimental
    @CanIgnoreReturnValue
    public Builder fileUriPolicy(@Nullable FileUriPolicy fileUriPolicy) {
      this.fileUriPolicy = fileUriPolicy != null ? fileUriPolicy : FileUriPolicy.defaultPolicy();
      return this;
    }

    /**
     * Sets the resumability configuration for the invocation.
     *
     * @param resumabilityConfig the resumability configuration.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder resumabilityConfig(@Nullable ResumabilityConfig resumabilityConfig) {
      this.resumabilityConfig = resumabilityConfig;
      return this;
    }

    /**
     * Sets the scheduler for the invocation's internal fan-out; see {@link
     * InvocationContext#scheduler()}. {@code null} (the default) selects {@link Schedulers#io()}.
     *
     * @param scheduler the scheduler, or {@code null} for the default.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder scheduler(@Nullable Scheduler scheduler) {
      this.scheduler = scheduler;
      return this;
    }

    /**
     * Sets the callback context data for the invocation.
     *
     * @param callbackContextData the callback context data.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder callbackContextData(Map<String, Object> callbackContextData) {
      this.callbackContextData = callbackContextData;
      return this;
    }

    /**
     * Sets the instant source for the invocation; {@code null} (the default) selects {@link
     * InstantSource#system()}.
     *
     * @param instantSource the source of the current time, or {@code null} for the default.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder instantSource(@Nullable InstantSource instantSource) {
      this.instantSource = instantSource != null ? instantSource : InstantSource.system();
      return this;
    }

    /**
     * Sets the UUID provider for the invocation; {@code null} (the default) selects {@link
     * UuidProvider#SYSTEM}.
     *
     * @param uuidProvider the provider for new unique identifiers, or {@code null} for the default.
     * @return this builder instance for chaining.
     */
    @CanIgnoreReturnValue
    public Builder uuidProvider(@Nullable UuidProvider uuidProvider) {
      this.uuidProvider = uuidProvider != null ? uuidProvider : UuidProvider.SYSTEM;
      return this;
    }

    /**
     * Returns the invocation id, minting one from the {@link UuidProvider} on first use so that
     * repeated builds from this builder share it.
     */
    private String resolveInvocationId() {
      if (!invocationIdSet) {
        invocationId = newInvocationContextId(uuidProvider);
        invocationIdSet = true;
      }
      return invocationId;
    }

    /**
     * Builds the {@link InvocationContext} instance.
     *
     * @throws IllegalStateException if any required parameters are missing.
     */
    public InvocationContext build() {
      validate(this);
      return new InvocationContext(this);
    }
  }

  /**
   * Validates the required parameters fields: invocationId, agent, session, and sessionService.
   *
   * @param builder the builder to validate.
   * @throws IllegalStateException if any required parameters are missing.
   */
  private static void validate(Builder builder) {
    // An unset id is minted from the UuidProvider; an explicitly empty one is a caller error.
    if (builder.invocationIdSet && isNullOrEmpty(builder.invocationId)) {
      throw new IllegalStateException("Invocation ID must be non-empty.");
    }
    if (builder.agent == null) {
      throw new IllegalStateException("Agent must be set.");
    }
    if (builder.agent instanceof NodeViewAgent && builder.node == null) {
      throw new IllegalStateException("A node view agent requires the node it stands in for.");
    }
    if (builder.session == null) {
      throw new IllegalStateException("Session must be set.");
    }
    if (builder.sessionService == null) {
      throw new IllegalStateException("Session service must be set.");
    }
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof InvocationContext that)) {
      return false;
    }
    return endInvocation == that.endInvocation
        && Objects.equals(sessionService, that.sessionService)
        && Objects.equals(artifactService, that.artifactService)
        && Objects.equals(memoryService, that.memoryService)
        && Objects.equals(pluginManager, that.pluginManager)
        && Objects.equals(liveRequestQueue, that.liveRequestQueue)
        && Objects.equals(activeStreamingTools, that.activeStreamingTools)
        && Objects.equals(branch, that.branch)
        && Objects.equals(invocationId, that.invocationId)
        && Objects.equals(agent, that.agent)
        && Objects.equals(node, that.node)
        && Objects.equals(rootAgentNode, that.rootAgentNode)
        && Objects.equals(agentModeOverride, that.agentModeOverride)
        && Objects.equals(nodePath, that.nodePath)
        && Objects.equals(isolationScope, that.isolationScope)
        && Objects.equals(nodeContext, that.nodeContext)
        && Objects.equals(session, that.session)
        && Objects.equals(userContent, that.userContent)
        && Objects.equals(runConfig, that.runConfig)
        && Objects.equals(eventsCompactionConfig, that.eventsCompactionConfig)
        && Objects.equals(contextCacheConfig, that.contextCacheConfig)
        && Objects.equals(fileUriPolicy, that.fileUriPolicy)
        && Objects.equals(resumabilityConfig, that.resumabilityConfig)
        && Objects.equals(invocationCostManager, that.invocationCostManager)
        && Objects.equals(callbackContextData, that.callbackContextData)
        && Objects.equals(scheduler, that.scheduler)
        && Objects.equals(instantSource, that.instantSource)
        && Objects.equals(uuidProvider, that.uuidProvider);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        sessionService,
        artifactService,
        memoryService,
        pluginManager,
        liveRequestQueue,
        activeStreamingTools,
        branch,
        invocationId,
        agent,
        node,
        rootAgentNode,
        agentModeOverride,
        nodePath,
        isolationScope,
        nodeContext,
        session,
        userContent,
        runConfig,
        endInvocation,
        eventsCompactionConfig,
        contextCacheConfig,
        fileUriPolicy,
        resumabilityConfig,
        invocationCostManager,
        callbackContextData,
        scheduler,
        instantSource,
        uuidProvider);
  }
}
