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

package com.google.adk.runner;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Strings.emptyToNull;
import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.util.stream.Collectors.toCollection;

import com.google.adk.agents.ActiveStreamingTool;
import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.ContextCacheConfig;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.LoopAgent;
import com.google.adk.agents.NodeViewAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.Role;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.annotations.Experimental;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.flows.llmflows.FileUris;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.flows.llmflows.PersistBarrier;
import com.google.adk.memory.BaseMemoryService;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.models.Model;
import com.google.adk.platform.UuidProvider;
import com.google.adk.plugins.Plugin;
import com.google.adk.plugins.PluginManager;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.adk.summarizer.LlmEventSummarizer;
import com.google.adk.summarizer.SlidingWindowEventCompactor;
import com.google.adk.telemetry.Tracing;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.utils.CollectionUtils;
import com.google.adk.workflow.Edge;
import com.google.adk.workflow.Node;
import com.google.adk.workflow.NodeInfo;
import com.google.adk.workflow.NodeRunner;
import com.google.adk.workflow.NodeTracing;
import com.google.adk.workflow.NodeValidation;
import com.google.adk.workflow.Workflow;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.MapMaker;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.AudioTranscriptionConfig;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Modality;
import com.google.genai.types.Part;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The main class for the GenAI Agents runner. */
public class Runner {
  private static final Logger logger = LoggerFactory.getLogger(Runner.class);

  private final BaseAgent agent;
  private final @Nullable Node node;
  // The LlmAgent passed as the app's root node, whose agent tree runs on the node path, or null.
  private final @Nullable LlmAgent rootLlmAgent;
  private final boolean rootOnNodePath;
  private final String appName;
  private final BaseArtifactService artifactService;
  private final BaseSessionService sessionService;
  @Nullable private final BaseMemoryService memoryService;
  private final PluginManager pluginManager;
  @Nullable private final EventsCompactionConfig eventsCompactionConfig;
  @Nullable private final ContextCacheConfig contextCacheConfig;
  private final @Nullable ResumabilityConfig resumabilityConfig;
  private final FileUriPolicy fileUriPolicy;
  @Nullable private final Scheduler scheduler;
  private final InstantSource instantSource;
  private final UuidProvider uuidProvider;
  // Tail of each session's run queue, including runs waiting to start.
  private final ConcurrentMap<String, SessionRun> activeSessionRuns =
      new MapMaker().weakValues().makeMap();

  /** Builder for {@link Runner}. */
  public static class Builder {
    private App app;
    private BaseAgent agent;
    private String appName;
    private BaseArtifactService artifactService = new InMemoryArtifactService();
    private @Nullable BaseSessionService sessionService = null;
    // Distinguishes "never set" (a shared in-memory default is created) from an explicit null.
    private boolean sessionServiceSet;
    @Nullable private BaseMemoryService memoryService = null;
    private List<? extends Plugin> plugins = ImmutableList.of();
    @Nullable private Scheduler scheduler = null;
    private InstantSource instantSource = InstantSource.system();
    private UuidProvider uuidProvider = UuidProvider.SYSTEM;
    private @Nullable FileUriPolicy fileUriPolicy;

    @CanIgnoreReturnValue
    public Builder app(App app) {
      Preconditions.checkState(this.agent == null, "app() cannot be called when agent() is set.");
      this.app = app;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder agent(BaseAgent agent) {
      Preconditions.checkState(this.app == null, "agent() cannot be called when app is set.");
      this.agent = agent;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder appName(String appName) {
      Preconditions.checkState(this.app == null, "appName() cannot be called when app is set.");
      this.appName = appName;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder artifactService(BaseArtifactService artifactService) {
      this.artifactService = artifactService;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder sessionService(BaseSessionService sessionService) {
      this.sessionService = sessionService;
      this.sessionServiceSet = true;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder memoryService(BaseMemoryService memoryService) {
      this.memoryService = memoryService;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder plugins(List<? extends Plugin> plugins) {
      Preconditions.checkState(this.app == null, "plugins() cannot be called when app is set.");
      this.plugins = plugins;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder plugins(Plugin... plugins) {
      Preconditions.checkState(this.app == null, "plugins() cannot be called when app is set.");
      this.plugins = ImmutableList.copyOf(plugins);
      return this;
    }

    /**
     * Sets the {@link Scheduler} for the work ADK hands off to worker threads in this runner's
     * invocations: the sub-agents of a {@code ParallelAgent}, tool calls in {@link
     * RunConfig.ToolExecutionMode#PARALLEL_SUBSCRIBE} mode, the nodes of a workflow graph and the
     * items of a {@code parallelNode}, workflow node retries and attempts with a timeout, the hop
     * that starts the live send loop, the hop that starts a run queued behind another run of the
     * same session, and the work that resumes after a wait for this runner to save events. A
     * workflow {@code FunctionNode} decodes its input and runs its confirmation predicate and body
     * on it, unless {@code FunctionNode.Builder#scheduler} sets another; then only the hand-back
     * after them runs on it. The runs that an {@code AgentTool} nests inherit it. An agent-level
     * {@code ParallelAgent.Builder#scheduler} or {@code LlmAgent.Builder#executor} takes
     * precedence. {@code null} (the default) selects {@code Schedulers.io()}.
     *
     * <p>Only these hand-offs are affected; work that completes asynchronously elsewhere (model
     * clients, session services, MCP, plugins) stays on its own threads. {@code
     * Schedulers.trampoline()} runs these hand-offs inline, so sub-agents, tools, and graph nodes
     * are subscribed sequentially, though anything they start asynchronously can still overlap;
     * similarly, a bounded scheduler limits how many thread-blocking graph nodes run at once, and
     * deadlocks once every thread holds a node blocked on {@code runNode(...).blockingGet()} for a
     * child, such as a nested workflow or a {@code FunctionNode}, that also needs a thread. With
     * {@code Schedulers.trampoline()}, a queued run starts on the thread that finished the run
     * before it, so cancelling it while one of its event callbacks blocks does not start the runs
     * of that session waiting behind it until the callback returns; a callback that waits for one
     * of those runs deadlocks.
     *
     * <p>When a workflow node's attempt has to wait for work it started, such as a child its body
     * left running or a body that ignores its interrupt, the rest of the attempt, including its
     * final or error event and the session append and plugin callbacks for it, continues on a
     * {@code Schedulers.io()} thread whatever this scheduler is.
     */
    @CanIgnoreReturnValue
    public Builder scheduler(@Nullable Scheduler scheduler) {
      this.scheduler = scheduler;
      return this;
    }

    /**
     * Sets the {@link InstantSource} that supplies every timestamp this runner generates: event
     * timestamps, and the {@code lastUpdateTime} of sessions created by the default in-memory
     * session service, which is created on the first {@code build()}. {@code null} (the default)
     * selects {@link InstantSource#system()}.
     */
    @CanIgnoreReturnValue
    public Builder instantSource(@Nullable InstantSource instantSource) {
      this.instantSource = instantSource != null ? instantSource : InstantSource.system();
      return this;
    }

    /**
     * Sets the {@link UuidProvider} that supplies every identifier this runner generates: event,
     * invocation, and client function-call ids, and the ids of sessions created by the default
     * in-memory session service, which is created on the first {@code build()}. {@code null} (the
     * default) selects {@link UuidProvider#SYSTEM}.
     */
    @CanIgnoreReturnValue
    public Builder uuidProvider(@Nullable UuidProvider uuidProvider) {
      this.uuidProvider = uuidProvider != null ? uuidProvider : UuidProvider.SYSTEM;
      return this;
    }

    /**
     * Sets the policy deciding which file URIs reach the model, in place of {@link
     * App#fileUriPolicy()}; see {@link App.Builder#fileUriPolicy}. {@code null} (the default) keeps
     * the app's policy, or {@link FileUriPolicy#defaultPolicy()}. Own artifacts stay admitted as
     * {@link App.Builder#fileUriPolicy} says. Live connections are checked too.
     */
    @Experimental
    @CanIgnoreReturnValue
    public Builder fileUriPolicy(@Nullable FileUriPolicy fileUriPolicy) {
      this.fileUriPolicy = fileUriPolicy;
      return this;
    }

    /**
     * Builds the runner.
     *
     * @throws IllegalArgumentException if the root runs on the classic flow, as any agent other
     *     than an {@link LlmAgent} root node does, and any agent in its tree sets a mode.
     */
    // OVERWRITE is the documented default of new InMemorySessionService() until callers migrate.
    @SuppressWarnings("deprecation")
    public Runner build() {
      BaseAgent buildAgent;
      Node buildNode;
      String buildAppName;
      List<? extends Plugin> buildPlugins;
      EventsCompactionConfig buildEventsCompactionConfig;
      ContextCacheConfig buildContextCacheConfig;
      ResumabilityConfig buildResumabilityConfig;
      FileUriPolicy buildFileUriPolicy;

      if (this.app != null) {
        if (this.agent != null) {
          throw new IllegalStateException("agent() cannot be called when app() is called.");
        }
        if (!this.plugins.isEmpty()) {
          throw new IllegalStateException("plugins() cannot be called when app() is called.");
        }
        buildAgent = this.app.rootAgent();
        buildNode = this.app.rootNode().orElse(null);
        buildPlugins = this.app.plugins();
        buildAppName = this.appName == null ? this.app.name() : this.appName;
        buildEventsCompactionConfig = this.app.eventsCompactionConfig();
        buildContextCacheConfig = this.app.contextCacheConfig();
        buildResumabilityConfig = this.app.resumabilityConfig();
        buildFileUriPolicy =
            this.fileUriPolicy != null ? this.fileUriPolicy : this.app.fileUriPolicy();
      } else {
        buildAgent = this.agent;
        buildNode = null;
        buildAppName = this.appName;
        buildPlugins = this.plugins;
        buildEventsCompactionConfig = null;
        buildContextCacheConfig = null;
        buildResumabilityConfig = null;
        buildFileUriPolicy = this.fileUriPolicy;
      }

      if (buildAgent == null) {
        throw new IllegalStateException("Agent must be provided via app() or agent().");
      }
      if (buildAppName == null) {
        throw new IllegalStateException("App name must be provided via app() or appName().");
      }
      if (artifactService == null) {
        throw new IllegalStateException("Artifact service must be provided.");
      }
      if (sessionService == null) {
        if (sessionServiceSet) {
          throw new IllegalStateException("Session service must be provided.");
        }
        // Created once per builder, so every runner built from it shares the same sessions.
        sessionService =
            new InMemorySessionService(
                InMemorySessionService.DuplicateSessionIdBehavior.OVERWRITE,
                instantSource,
                uuidProvider);
      }
      return new Runner(
          buildAgent,
          buildNode,
          buildAppName,
          artifactService,
          sessionService,
          memoryService,
          buildPlugins,
          buildEventsCompactionConfig,
          buildContextCacheConfig,
          buildResumabilityConfig,
          buildFileUriPolicy,
          scheduler,
          instantSource,
          uuidProvider);
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Creates a new {@code Runner}.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   * @deprecated Use {@link Runner.Builder} instead.
   */
  @Deprecated
  public Runner(
      BaseAgent agent,
      String appName,
      BaseArtifactService artifactService,
      BaseSessionService sessionService,
      @Nullable BaseMemoryService memoryService) {
    this(agent, appName, artifactService, sessionService, memoryService, ImmutableList.of());
  }

  /**
   * Creates a new {@code Runner} with a list of plugins.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   * @deprecated Use {@link Runner.Builder} instead.
   */
  @Deprecated
  public Runner(
      BaseAgent agent,
      String appName,
      BaseArtifactService artifactService,
      BaseSessionService sessionService,
      @Nullable BaseMemoryService memoryService,
      List<? extends Plugin> plugins) {
    this(agent, appName, artifactService, sessionService, memoryService, plugins, null, null);
  }

  /**
   * Creates a new {@code Runner} with a list of plugins.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   * @deprecated Use {@link Runner.Builder} instead.
   */
  @Deprecated
  protected Runner(
      BaseAgent agent,
      String appName,
      BaseArtifactService artifactService,
      BaseSessionService sessionService,
      @Nullable BaseMemoryService memoryService,
      List<? extends Plugin> plugins,
      @Nullable EventsCompactionConfig eventsCompactionConfig,
      @Nullable ContextCacheConfig contextCacheConfig) {
    this(
        agent,
        appName,
        artifactService,
        sessionService,
        memoryService,
        plugins,
        eventsCompactionConfig,
        contextCacheConfig,
        /* resumabilityConfig= */ null);
  }

  /**
   * Creates a new {@code Runner} with a resumability config.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   * @deprecated Use {@link Runner.Builder} instead.
   */
  @Deprecated
  protected Runner(
      BaseAgent agent,
      String appName,
      BaseArtifactService artifactService,
      BaseSessionService sessionService,
      @Nullable BaseMemoryService memoryService,
      List<? extends Plugin> plugins,
      @Nullable EventsCompactionConfig eventsCompactionConfig,
      @Nullable ContextCacheConfig contextCacheConfig,
      @Nullable ResumabilityConfig resumabilityConfig) {
    this(
        agent,
        appName,
        artifactService,
        sessionService,
        memoryService,
        plugins,
        eventsCompactionConfig,
        contextCacheConfig,
        resumabilityConfig,
        /* fileUriPolicy= */ null);
  }

  /**
   * Creates a new {@code Runner} with a file URI policy, for a subclass that cannot use {@link
   * Runner.Builder}; see {@link Builder#fileUriPolicy}. {@code null} selects {@link
   * FileUriPolicy#defaultPolicy()}.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   */
  @Experimental
  protected Runner(
      BaseAgent agent,
      String appName,
      BaseArtifactService artifactService,
      BaseSessionService sessionService,
      @Nullable BaseMemoryService memoryService,
      List<? extends Plugin> plugins,
      @Nullable EventsCompactionConfig eventsCompactionConfig,
      @Nullable ContextCacheConfig contextCacheConfig,
      @Nullable ResumabilityConfig resumabilityConfig,
      @Nullable FileUriPolicy fileUriPolicy) {
    this(
        agent,
        /* node= */ null,
        appName,
        artifactService,
        sessionService,
        memoryService,
        plugins,
        eventsCompactionConfig,
        contextCacheConfig,
        resumabilityConfig,
        fileUriPolicy,
        /* scheduler= */ null,
        InstantSource.system(),
        UuidProvider.SYSTEM);
  }

  private Runner(
      BaseAgent agent,
      @Nullable Node node,
      String appName,
      BaseArtifactService artifactService,
      BaseSessionService sessionService,
      @Nullable BaseMemoryService memoryService,
      List<? extends Plugin> plugins,
      @Nullable EventsCompactionConfig eventsCompactionConfig,
      @Nullable ContextCacheConfig contextCacheConfig,
      @Nullable ResumabilityConfig resumabilityConfig,
      @Nullable FileUriPolicy fileUriPolicy,
      @Nullable Scheduler scheduler,
      InstantSource instantSource,
      UuidProvider uuidProvider) {
    checkArgument(
        !(agent instanceof NodeViewAgent) || node != null,
        "A node view agent cannot run on its own; run its node through an app's root node.");
    this.agent = agent;
    this.node = node;
    this.rootLlmAgent = node instanceof LlmAgent llmAgent ? llmAgent : null;
    this.rootOnNodePath = rootLlmAgent != null;
    if (rootLlmAgent != null) {
      checkArgument(
          !rootLlmAgent.hasMode(AgentMode.SINGLE_TURN),
          "LlmAgent as root agent must have mode='chat' or 'task', but got mode='single_turn'.");
      NodeValidation.validateAgentNames(rootLlmAgent);
    } else if (node == null || node instanceof BaseAgent) {
      // An agent root keeps the classic flow, so, as in ADK Kotlin, its tree sets no mode.
      List<String> agentsWithMode = new ArrayList<>();
      addAgentsWithMode(node instanceof BaseAgent nodeAgent ? nodeAgent : agent, agentsWithMode);
      checkArgument(
          agentsWithMode.isEmpty(),
          "Agents %s set a mode, which needs the root LlmAgent passed as a node, such as with"
              + " App.builder().rootNode(...).",
          agentsWithMode);
    }
    this.appName = appName;
    this.artifactService = artifactService;
    this.sessionService = sessionService;
    this.memoryService = memoryService;
    this.pluginManager = new PluginManager(plugins);
    // A root LlmAgent node lends its model to the default summarizer, as a root agent does.
    this.eventsCompactionConfig =
        createEventsCompactionConfig(
            routingRoot(), eventsCompactionConfig, instantSource, uuidProvider);
    this.contextCacheConfig = contextCacheConfig;
    this.resumabilityConfig = resumabilityConfig;
    this.fileUriPolicy =
        withOwnArtifacts(
            fileUriPolicy != null ? fileUriPolicy : FileUriPolicy.defaultPolicy(), artifactService);
    this.scheduler = scheduler;
    this.instantSource = instantSource;
    this.uuidProvider = uuidProvider;
  }

  /**
   * Creates a new {@code Runner}.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   * @deprecated Use {@link Runner.Builder} instead.
   */
  @Deprecated
  public Runner(
      BaseAgent agent,
      String appName,
      BaseArtifactService artifactService,
      BaseSessionService sessionService) {
    this(agent, appName, artifactService, sessionService, null);
  }

  public BaseAgent agent() {
    return this.agent;
  }

  /**
   * Returns the workflow node this runner runs, or empty when it runs an agent tree. When it runs a
   * node, {@link #agent()} returns a {@link NodeViewAgent} that stands in for it.
   */
  public Optional<Node> node() {
    return Optional.ofNullable(node);
  }

  public String appName() {
    return this.appName;
  }

  public BaseArtifactService artifactService() {
    return this.artifactService;
  }

  /**
   * Returns the policy this runner checks file URIs against, including the session's own GCS
   * artifacts when its artifact service reports a bucket; see {@link Builder#fileUriPolicy}.
   */
  @Experimental
  public FileUriPolicy fileUriPolicy() {
    return this.fileUriPolicy;
  }

  public BaseSessionService sessionService() {
    return this.sessionService;
  }

  @Nullable
  public BaseMemoryService memoryService() {
    return this.memoryService;
  }

  public PluginManager pluginManager() {
    return this.pluginManager;
  }

  /** Closes all plugins, code executors, and releases any resources. */
  public Completable close() {
    List<Completable> completables = new ArrayList<>();
    completables.add(agent.close());
    if (node != null) {
      Set<BaseAgent> nodeAgents = new LinkedHashSet<>();
      collectAgents(node, nodeAgents);
      // Closing an agent closes its sub-agents, so skip agents whose ancestor is closed here.
      nodeAgents.stream()
          .filter(nodeAgent -> !hasAncestorIn(nodeAgent, nodeAgents))
          .forEach(nodeAgent -> completables.add(nodeAgent.close()));
    }
    completables.add(this.pluginManager.close());
    return Completable.mergeDelayError(completables);
  }

  /** Adds the agents that {@code node} runs, through its own graph and nested workflows. */
  private static void collectAgents(Node node, Set<BaseAgent> agents) {
    if (node instanceof BaseAgent agent) {
      agents.add(agent);
    } else if (node instanceof Workflow workflow) {
      for (Edge edge : workflow.edges()) {
        collectAgents(edge.from(), agents);
        collectAgents(edge.to(), agents);
      }
    }
  }

  /** Returns whether {@code agents} contains an ancestor of {@code agent}. */
  private static boolean hasAncestorIn(BaseAgent agent, Set<BaseAgent> agents) {
    for (BaseAgent ancestor = agent.parentAgent();
        ancestor != null;
        ancestor = ancestor.parentAgent()) {
      if (agents.contains(ancestor)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Prepares and creates the user-authored {@link Event}, saving any input blobs as artifacts and
   * attaching state deltas if configured.
   *
   * <p>{@code newMessage} is never modified; when inline blobs are saved as artifacts, the returned
   * event carries a copy in which the blob data is replaced by placeholders.
   *
   * @throws IllegalArgumentException if message has no parts
   */
  private Single<Event> createUserMessageEvent(
      Session session,
      Content newMessage,
      InvocationContext invocationContext,
      boolean saveInputBlobsAsArtifacts,
      @Nullable Map<String, Object> stateDelta,
      @Nullable String taskScope) {
    checkArgument(newMessage.parts().isPresent(), "No parts in the new_message.");
    // As in Python, the call that the first answer matches gives the branch and scope.
    Event answeredCall = callAnsweredFirst(session, newMessage).orElse(null);
    Content messageToAppend = newMessage;
    Completable saveArtifactsFlow = Completable.complete();
    if (this.artifactService != null && saveInputBlobsAsArtifacts) {
      // The runner directly saves the artifacts (if applicable) in the user message and replaces
      // the artifact data with a file name placeholder. The rewrite happens on a copy of the parts
      // list: the caller's list may be immutable, and the caller does not expect the message it
      // passed to runAsync to be modified.
      List<Part> parts = new ArrayList<>(messageToAppend.parts().get());
      for (int i = 0; i < parts.size(); i++) {
        Part part = parts.get(i);
        if (part.inlineData().isEmpty()) {
          continue;
        }
        String fileName = "artifact_" + invocationContext.invocationId() + "_" + i;
        saveArtifactsFlow =
            saveArtifactsFlow.andThen(
                this.artifactService
                    .saveArtifact(this.appName, session.userId(), session.id(), fileName, part)
                    .ignoreElement());

        parts.set(
            i,
            Part.fromText("Uploaded file: " + fileName + ". It has been saved to the artifacts"));
      }
      messageToAppend = messageToAppend.toBuilder().parts(ImmutableList.copyOf(parts)).build();
    }
    Event.Builder eventBuilder =
        Event.builder()
            .id(invocationContext.newUuid())
            .timestamp(invocationContext.now().toEpochMilli())
            .invocationId(invocationContext.invocationId())
            .author(Role.USER)
            .content(messageToAppend);
    if (answeredCall != null) {
      // A function response takes the branch and scope of the call it answers.
      eventBuilder
          .branch(answeredCall.branch().orElse(null))
          .isolationScope(answeredCall.isolationScope().orElse(null));
    } else {
      eventBuilder.isolationScope(taskScope);
    }

    // Add state delta if provided
    if (stateDelta != null && !stateDelta.isEmpty()) {
      eventBuilder.actions(
          EventActions.builder().stateDelta(new ConcurrentHashMap<>(stateDelta)).build());
    }
    return saveArtifactsFlow.andThen(Single.just(eventBuilder.build()));
  }

  /** See {@link #runAsync(String, String, Content, RunConfig, Map)}. */
  public Flowable<Event> runAsync(
      String userId, String sessionId, Content newMessage, RunConfig runConfig) {
    return runAsync(userId, sessionId, newMessage, runConfig, /* stateDelta= */ null);
  }

  /**
   * Runs the agent with an invocation-based mode.
   *
   * <p>TODO: make this the main implementation.
   *
   * @param userId The ID of the user for the session.
   * @param sessionId The ID of the session to run the agent in.
   * @param newMessage The new message from the user to process.
   * @param runConfig Configuration for the agent run.
   * @param stateDelta Optional map of state updates to merge into the session for this run.
   * @return A Flowable stream of {@link Event} objects generated by the agent during execution.
   */
  public Flowable<Event> runAsync(
      String userId,
      String sessionId,
      Content newMessage,
      RunConfig runConfig,
      @Nullable Map<String, Object> stateDelta) {
    Flowable<Event> result =
        Flowable.defer(() -> {
              // A session service may load the session on another thread.
              Context invocationSpanContext = Context.current();
              return this.sessionService
                  .getSession(appName, userId, sessionId, Optional.empty())
                  .switchIfEmpty(
                      Single.defer(() -> {
                        if (runConfig.autoCreateSession()) {
                          return this.sessionService.createSession(
                              appName, userId, (Map<String, Object>) null, sessionId);
                        }
                        return Single.error(
                            new IllegalArgumentException(
                                String.format(
                                    "Session not found: %s for user %s", sessionId, userId)));
                      }))
                  .flatMapPublisher(session ->
                      // A no-op unless the root is a workflow, as in Python ADK.
                      NodeTracing.traceTurn(
                              node,
                              session.id(),
                              this.runAsyncImpl(session, newMessage, runConfig, stateDelta))
                          .compose(Tracing.<Event>withContext(invocationSpanContext)));
            })
            .compose(traceInvocation());

    return serializePerSession(sessionId, result);
  }

  /**
   * Returns a transformer that runs a turn in an {@code invocation} span, which records any error
   * the turn ends with, as Python ADK's {@code record_invocation} does.
   */
  private static <T> Tracing.TracerProvider<T> traceInvocation() {
    return Tracing.<T>trace("invocation")
        .onError((span, error) -> {
          // A node waiting on the user pauses the turn rather than failing it.
          if (!NodeRunner.isWaitSignal(error)) {
            Tracing.recordFailure(span, error, Tracing.failureDescription(error));
          }
        });
  }

  /** See {@link #runAsync(String, String, Content, RunConfig, Map)}. */
  public Flowable<Event> runAsync(
      SessionKey sessionKey,
      Content newMessage,
      RunConfig runConfig,
      @Nullable Map<String, Object> stateDelta) {
    return runAsync(sessionKey.userId(), sessionKey.id(), newMessage, runConfig, stateDelta);
  }

  /** See {@link #runAsync(String, String, Content, RunConfig, Map)}. */
  public Flowable<Event> runAsync(SessionKey sessionKey, Content newMessage, RunConfig runConfig) {
    return runAsync(sessionKey, newMessage, runConfig, /* stateDelta= */ null);
  }

  /** See {@link #runAsync(String, String, Content, RunConfig, Map)}. */
  public Flowable<Event> runAsync(SessionKey sessionKey, Content newMessage) {
    return runAsync(sessionKey, newMessage, RunConfig.builder().build());
  }

  /** See {@link #runAsync(String, String, Content, RunConfig, Map)}. */
  public Flowable<Event> runAsync(String userId, String sessionId, Content newMessage) {
    return runAsync(userId, sessionId, newMessage, RunConfig.builder().build());
  }

  /**
   * Runs the agent, resuming an existing invocation instead of starting a new one. The invocation
   * is resolved from {@code invocationId}, or from a function response carried by {@code
   * newMessage}; for a workflow node root, a plain message instead joins the invocation of a scoped
   * run that waits on the user. Agent checkpoints are rehydrated from history and an invocation
   * whose active agent already finished resolves to a no-op, while a workflow node root, or an
   * {@link LlmAgent} passed as the app's root node, rebuilds its progress from the invocation's
   * events even when the app is not resumable.
   *
   * @param userId the user id of the session.
   * @param sessionId the session id.
   * @param invocationId the invocation to resume; may be {@code null} when it can be inferred from
   *     {@code newMessage}.
   * @param newMessage an optional message (typically a function response) to append before running.
   * @param runConfig the run configuration.
   * @param stateDelta optional state updates to merge into the session for this run.
   * @return the events generated while resuming, or an empty stream when there is nothing to
   *     resume.
   * @throws IllegalStateException if the app is not resumable and its root is an agent rather than
   *     a node.
   * @throws IllegalArgumentException if the invocation cannot be resolved.
   */
  @Experimental
  public Flowable<Event> runAsync(
      String userId,
      String sessionId,
      @Nullable String invocationId,
      @Nullable Content newMessage,
      RunConfig runConfig,
      @Nullable Map<String, Object> stateDelta) {
    checkState(
        isResumable() || runsOnNodePath(),
        "Resuming an invocation requires an App configured with a resumable ResumabilityConfig.");
    Flowable<Event> result =
        Flowable.defer(() -> {
              // A session service may load the session on another thread.
              Context invocationSpanContext = Context.current();
              return this.sessionService
                  .getSession(appName, userId, sessionId, Optional.empty())
                  .switchIfEmpty(
                      Single.defer(() -> {
                        // Same get-or-create as a new run, as in Python.
                        if (runConfig.autoCreateSession()) {
                          return this.sessionService.createSession(
                              appName, userId, (Map<String, Object>) null, sessionId);
                        }
                        return Single.error(
                            new IllegalArgumentException(
                                String.format(
                                    "Session not found: %s for user %s", sessionId, userId)));
                      }))
                  .flatMapPublisher(session ->
                      // A no-op unless the root is a workflow, as in Python ADK.
                      NodeTracing.traceTurn(
                              node,
                              session.id(),
                              runResumableFromSession(
                                  session, invocationId, newMessage, runConfig, stateDelta))
                          .compose(Tracing.<Event>withContext(invocationSpanContext)));
            })
            .compose(traceInvocation());

    // Resuming reads session events around an append, so it shares the new run's per-session turn.
    return serializePerSession(sessionId, result);
  }

  /** Returns {@code content} with the user role applied when it carries none, as Python does. */
  private static @Nullable Content withUserRole(@Nullable Content content) {
    if (content == null || content.role().filter(role -> !role.isEmpty()).isPresent()) {
      return content;
    }
    return content.toBuilder().role(Role.USER).build();
  }

  /**
   * Chains {@code result} behind any run already in flight for {@code sessionId}, so two runs never
   * read and append the session's events concurrently. A null session id runs unsequenced.
   */
  private Flowable<Event> serializePerSession(@Nullable String sessionId, Flowable<Event> result) {
    return Flowable.defer(() -> {
      if (sessionId == null) {
        return result;
      }

      SessionRun request =
          activeSessionRuns.compute(sessionId, (key, previous) -> new SessionRun(previous));
      Completable ready = request.predecessor;
      if (request.queued) {
        Context callerContext = Context.current();
        Scheduler hop = scheduler != null ? scheduler : Schedulers.io();
        ready =
            ready.andThen(
                Completable.create(emitter -> {
                  // The task owns its worker until callbacks return, even if the run is cancelled.
                  Disposable unused = hop.scheduleDirect(callerContext.wrap(emitter::onComplete));
                }));
      }
      return ready
          .andThen(result)
          .doFinally(() -> {
            // A cancelled run waits for its predecessor; the release queue keeps long queues off
            // the stack.
            Disposable unused =
                request.predecessor.subscribe(() -> {
                  if (activeSessionRuns.remove(sessionId, request)) {
                    request.completed.onComplete();
                  } else {
                    request.releases.run(request.completed::onComplete);
                  }
                });
          });
    });
  }

  private static final class SessionRun {
    final CompletableSubject completed = CompletableSubject.create();
    final Completable predecessor;
    final ReleaseQueue releases;
    final boolean queued;

    SessionRun(@Nullable SessionRun previous) {
      queued = previous != null;
      predecessor = previous == null ? Completable.complete() : previous.completed;
      releases = previous == null ? new ReleaseQueue() : previous.releases;
    }
  }

  /**
   * Runs a session's releases one at a time, on the calling thread when none is running. A release
   * submitted while another runs, including one that release triggers, waits in the queue rather
   * than nesting on the stack. Uses no threads or executors, so it is safe in servers that ban
   * them.
   */
  private static final class ReleaseQueue {
    private final Queue<Runnable> pending = new ArrayDeque<>();
    private boolean draining;

    void run(Runnable release) {
      synchronized (pending) {
        pending.add(release);
        if (draining) {
          return;
        }
        draining = true;
      }
      try {
        while (true) {
          Runnable next;
          synchronized (pending) {
            next = pending.poll();
            if (next == null) {
              draining = false;
              return;
            }
          }
          try {
            next.run();
          } catch (RuntimeException e) {
            // As in Guava's SequentialExecutor: a failed release must not strand the ones after it.
            logger.error("A session release failed.", e);
          }
        }
      } catch (Throwable t) {
        // After an Error the next submission drains again, as SequentialExecutor does.
        synchronized (pending) {
          draining = false;
        }
        throw t;
      }
    }
  }

  /**
   * Runs the agent asynchronously using a provided Session object.
   *
   * @param session The session to run the agent in.
   * @param newMessage The new message from the user to process.
   * @param runConfig Configuration for the agent run.
   * @param stateDelta Optional map of state updates to merge into the session for this run.
   * @return A Flowable stream of {@link Event} objects generated by the agent during execution.
   */
  protected Flowable<Event> runAsyncImpl(
      Session session,
      Content newMessage,
      RunConfig runConfig,
      @Nullable Map<String, Object> stateDelta) {
    Preconditions.checkNotNull(session, "session cannot be null");
    Preconditions.checkNotNull(newMessage, "newMessage cannot be null");
    Preconditions.checkNotNull(runConfig, "runConfig cannot be null");
    // A node root rebuilds its progress from its invocation's events, so it resumes on any app.
    if (isResumable() || runsOnNodePath()) {
      return runResumableFromSession(
          session, /* providedInvocationId= */ null, newMessage, runConfig, stateDelta);
    }
    return runUserTurn(session, newMessage, runConfig, stateDelta, /* waitingRun= */ null);
  }

  /**
   * Runs a user turn for {@code newMessage} in a new invocation; a node root joins the one a
   * plugin's answers resolve to. When {@code waitingRun}, the latest event of a waiting scoped run,
   * is set, the message instead joins that run's invocation and scope as its next user turn.
   */
  private Flowable<Event> runUserTurn(
      Session session,
      Content newMessage,
      RunConfig runConfig,
      @Nullable Map<String, Object> stateDelta,
      @Nullable Event waitingRun) {
    return Flowable.defer(() -> {
      Context capturedContext = Context.current();
      BaseAgent rootAgent = routingRoot();
      String invocationId =
          waitingRun != null
              ? waitingRun.invocationId()
              : InvocationContext.newInvocationContextId(this.uuidProvider);

      InvocationContext policyContext =
          newInvocationContextBuilder(session).invocationId(invocationId).build();
      Content callerMessage = checkCallerMessage(policyContext, newMessage);

      // Eagerly merge stateDelta into session state so onUserMessageCallback() can see it.
      // Safe: this in-memory update is ahead of time; canonical persistence still happens
      // when userEvent is appended in runAgentForUserEvent().
      if (stateDelta != null && !stateDelta.isEmpty()) {
        stateDelta.forEach((key, value) -> session.state().put(key, value));
      }

      // Create initial context
      InvocationContext initialContext =
          policyContext.toBuilder().runConfig(runConfig).userContent(callerMessage).build();

      return this.pluginManager
          .onUserMessageCallback(initialContext, callerMessage)
          .compose(Tracing.<Content>withContext(capturedContext))
          .defaultIfEmpty(callerMessage)
          .flatMapPublisher(content -> {
            InvocationContext context = resolveNodeRootContext(session, initialContext, content);
            NodeTracing.setTurnInvocationId(context);
            return createUserMessageEvent(
                    session,
                    content,
                    context,
                    runConfig.saveInputBlobsAsArtifacts(),
                    stateDelta,
                    waitingRun == null ? null : waitingRun.isolationScope().orElse(null))
                .flatMapPublisher(userEvent ->
                    runAgentForUserEvent(context, session, userEvent, rootAgent, capturedContext)
                        .compose(Tracing.<Event>withContext(capturedContext)));
          })
          .doOnError(throwable -> runOnRunError(initialContext, throwable));
    });
  }

  /**
   * Persists the user message event to the session and executes the agent.
   *
   * <p>The initial {@code userEvent} is persisted to {@code session} to update session history and
   * state, and is used to override the {@code userContent} in the {@link InvocationContext}. The
   * returned {@link Flowable} yields <b>only</b> model/agent events (or the event produced by
   * {@code beforeRunCallback}); the user event itself is not emitted into the output stream.
   *
   * @param initialContext the context from the start of the invocation, used to preserve metadata
   *     and callback data.
   * @param session the session to append the user message to and execute within.
   * @param userEvent the unpersisted user message event.
   * @param rootAgent the agent to be executed.
   * @param turnContext the turn's trace context, which an async append's thread does not carry.
   * @return a stream of events generated during execution by the model/agent and plugins.
   */
  private Flowable<Event> runAgentForUserEvent(
      InvocationContext initialContext,
      Session session,
      Event userEvent,
      BaseAgent rootAgent,
      Context turnContext) {
    return this.sessionService
        .appendEvent(session, userEvent)
        .flatMapPublisher(unusedPersistedEvent -> {
          try (Scope scope = turnContext.makeCurrent()) {
            return runAgentWithUpdatedSession(
                initialContext, session, userEvent, rootAgent, turnContext);
          }
        });
  }

  /**
   * Runs the agent with the updated session state.
   *
   * <p>This method is called after the user message has been persistent in the session. It creates
   * a final {@link InvocationContext} that inherits state from the {@code initialContext} but uses
   * the {@code updatedSession} to ensure the agent can access the latest conversation history.
   *
   * @param initialContext the context from the start of the invocation, used to preserve metadata
   *     and callback data.
   * @param updatedSession the session object containing the latest message.
   * @param event the event representing the user message that was just appended.
   * @param rootAgent the agent to be executed.
   * @param capturedContext the turn's trace context, which the run restores.
   * @return a stream of events from the agent execution and subsequent plugin callbacks.
   */
  private Flowable<Event> runAgentWithUpdatedSession(
      InvocationContext initialContext,
      Session updatedSession,
      Event event,
      BaseAgent rootAgent,
      Context capturedContext) {
    BaseAgent agentToRun = this.findAgentToRun(updatedSession, rootAgent);
    // Create context with updated session for beforeRunCallback
    InvocationContext contextWithUpdatedSession =
        initialContext.toBuilder()
            .session(updatedSession)
            .agent(agentToRun)
            .userContent(
                userContentFor(
                    updatedSession,
                    initialContext.invocationId(),
                    event.content().orElseGet(Content::fromParts)))
            .branch(routedAgentParentBranch(updatedSession, agentToRun, rootAgent, rootOnNodePath))
            .build();

    // If beforeRunCallback returns content, emit it and skip agent.
    Maybe<Event> beforeRunEvent = beforeRunEventFor(contextWithUpdatedSession);
    return executeAgentPipeline(
            contextWithUpdatedSession,
            updatedSession,
            beforeRunEvent,
            // TODO: remove this hack after deprecating runAsync with Session.
            () -> copySessionStates(updatedSession, initialContext.session()))
        .compose(Tracing.withContext(capturedContext));
  }

  /**
   * Runs the root of {@code context} and drives the persist / plugin-callback pipeline shared by
   * both invocation paths, through the after-run and compaction brackets. A {@code beforeRunEvent}
   * short-circuits the run; {@code onEachPersisted} runs after each persisted event.
   */
  private Flowable<Event> executeAgentPipeline(
      InvocationContext context,
      Session sessionToPersist,
      Maybe<Event> beforeRunEvent,
      @Nullable Runnable onEachPersisted) {
    // Let BaseLlmFlow block each step until this Runner has persisted the prior step's events.
    PersistBarrier.enable(context);
    // The last append may finish on another thread, so the work after the root keeps the turn's.
    Context turnContext = Context.current();

    return beforeRunEvent
        .flatMapSingle(
            event -> persistBeforeRunEvent(context, sessionToPersist, onEachPersisted, event))
        .toFlowable()
        .switchIfEmpty(
            runRoot(
                context, event -> processEvent(context, sessionToPersist, onEachPersisted, event)))
        .concatWith(
            Completable.defer(() -> pluginManager.afterRunCallback(context))
                .compose(Tracing.withContext(turnContext)))
        .concatWith(
            Completable.defer(() -> compactEvents(sessionToPersist))
                .compose(Tracing.withContext(turnContext)));
  }

  /**
   * Persists {@code event} unless it is partial, runs {@code onEachPersisted} and the plugins'
   * event callbacks, and returns the event to emit.
   */
  private Single<Event> processEvent(
      InvocationContext context,
      Session sessionToPersist,
      @Nullable Runnable onEachPersisted,
      Event event) {
    // Mirror ADK Python (runners.py): partial events are streamed to the caller but
    // never persisted, so managed session services (e.g. VertexAiSessionService) do
    // not store a duplicate of the function call/text that the final aggregated event
    // already carries. A partial shares its complete event's id, so it leaves the barrier alone.
    Single<Event> persistStep =
        event.partial().orElse(false)
            ? Single.just(event)
            : this.sessionService
                .appendEvent(sessionToPersist, event)
                // Release (or fail) BaseLlmFlow's wait for this step (see PersistBarrier).
                .doOnSuccess(unusedEvent -> PersistBarrier.markPersisted(context, event.id()))
                .doOnError(error -> PersistBarrier.markFailed(context, event.id(), error))
                // The append may finish on another thread; the callbacks keep the event's context.
                .compose(Tracing.<Event>withContext(Context.current()));
    return persistStep.flatMap(registeredEvent -> {
      if (onEachPersisted != null) {
        onEachPersisted.run();
      }
      return context
          .pluginManager()
          .onEventCallback(context, registeredEvent)
          .defaultIfEmpty(registeredEvent);
    });
  }

  /**
   * Runs the root through NodeRunner when it runs on the node path, and otherwise runs the root
   * agent through its own lifecycle. On the node path, an agent root is the agent picked for this
   * turn from the root agent's tree.
   */
  private Flowable<Event> runRoot(
      InvocationContext context, Function<Event, Single<Event>> processEvent) {
    // Deferred, so the turn's span is current when the root starts, not when the chain is built.
    return Flowable.defer(() -> {
      NodeTracing.setTurnInvocationId(context);
      Node root = context.node().orElse(context.agent());
      if (root instanceof BaseAgent agent && !rootOnNodePath) {
        return agent.runAsync(context).concatMapSingle(processEvent::apply);
      }
      return NodeRunner.runRoot(root, context, processEvent);
    });
  }

  /** Adds the names of the agents in {@code agent}'s tree that set a mode to {@code names}. */
  private static void addAgentsWithMode(BaseAgent agent, List<String> names) {
    // Reads mode() and subAgents(), so a mock agent, whose fields are null, is safe.
    if (agent instanceof LlmAgent llmAgent
        && llmAgent.mode() != null
        && llmAgent.mode().isPresent()) {
      names.add(agent.name());
    }
    if (agent.subAgents() != null) {
      agent.subAgents().forEach(subAgent -> addAgentsWithMode(subAgent, names));
    }
  }

  /**
   * Whether the root runs through NodeRunner: a workflow or other node does, and so does an {@link
   * LlmAgent} passed as the app's root node.
   */
  private boolean runsOnNodePath() {
    return node != null;
  }

  /**
   * Whether an event whose author is its node's name comes from an agent node. Under a workflow or
   * {@link LlmAgent} root, other nodes write as their workflow or agent; under another node root,
   * they write as themselves.
   */
  private boolean authorMarksAgents() {
    return node instanceof Workflow || rootLlmAgent != null;
  }

  /** Returns the agent whose tree routes each turn: the root LlmAgent node, else the root agent. */
  private BaseAgent routingRoot() {
    return rootLlmAgent != null ? rootLlmAgent : agent;
  }

  private Completable compactEvents(Session session) {
    return Optional.ofNullable(eventsCompactionConfig)
        .filter(EventsCompactionConfig::hasSlidingWindowCompactionConfig)
        .map(SlidingWindowEventCompactor::new)
        .map(c -> c.compact(session, sessionService))
        .orElseGet(Completable::complete);
  }

  /** Wraps before-run callback content as a model event that short-circuits the agent run. */
  private Maybe<Event> beforeRunEventFor(InvocationContext context) {
    return this.pluginManager
        .beforeRunCallback(context)
        .map(content ->
            Event.builder()
                .id(context.newUuid())
                .timestamp(context.now().toEpochMilli())
                .invocationId(context.invocationId())
                .author("model")
                .content(content)
                .build());
  }

  /**
   * Runs the on-event callbacks on a before-run event, then persists and returns their result. As
   * in Python, on-event runs first so the session stores what the caller gets, and a replacement
   * keeps the original's id, invocation id and timestamp, and its author when it sets none.
   */
  private Single<Event> persistBeforeRunEvent(
      InvocationContext context,
      Session sessionToPersist,
      @Nullable Runnable onEachPersisted,
      Event event) {
    return context
        .pluginManager()
        .onEventCallback(context, event)
        .map(replacement ->
            replacement.toBuilder()
                .id(event.id())
                .invocationId(event.invocationId())
                .timestamp(event.timestamp())
                .author(Objects.requireNonNullElse(replacement.author(), event.author()))
                .build())
        .defaultIfEmpty(event)
        // No PersistBarrier mark: the agent never runs, so no flow step awaits it.
        .flatMap(outputEvent -> sessionService.appendEvent(sessionToPersist, outputEvent))
        .doOnSuccess(unusedEvent -> {
          if (onEachPersisted != null) {
            onEachPersisted.run();
          }
        });
  }

  /** Fires the on-run-error plugin callback; the run paths share this error handler. */
  private void runOnRunError(InvocationContext context, Throwable throwable) {
    this.pluginManager.runOnRunErrorCallback(context, throwable).onErrorComplete().subscribe();
  }

  /**
   * Resumes an existing invocation when one resolves from {@code providedInvocationId} or a
   * function response in {@code rawMessage}; otherwise a plain message to a workflow node root
   * joins a waiting scoped run's invocation, or a new invocation starts. Requires resumability or a
   * root on the node path.
   */
  private Flowable<Event> runResumableFromSession(
      Session session,
      @Nullable String providedInvocationId,
      @Nullable Content rawMessage,
      RunConfig runConfig,
      @Nullable Map<String, Object> stateDelta) {
    // As in Python, a role-less message is a user turn; otherwise the request drops it.
    Content newMessage = withUserRole(rawMessage);
    return Flowable.defer(() -> {
      // Rejected before the invocation-id fallback; defer turns the throw into an error signal.
      if (runsOnNodePath()) {
        checkNoTextWithFunctionResponses(newMessage);
      }
      if (newMessage != null) {
        validateResumeMessage(
            session,
            newMessage,
            /* requireFirstId= */ !runsOnNodePath() || providedInvocationId != null);
      }
      String resolvedInvocationId = resolveInvocationId(session, newMessage, providedInvocationId);
      // A plain reply joins the scoped run that waits on the user, as in Python ADK.
      Event waitingRun =
          newMessage != null
                  && runsOnNodePath()
                  && functionResponseIds(newMessage).stream().allMatch(String::isEmpty)
              ? waitingScopedRunEvent(session.immutableEvents(), authorMarksAgents()).orElse(null)
              : null;
      if (resolvedInvocationId == null) {
        if (newMessage == null) {
          return Flowable.<Event>error(
              new IllegalArgumentException(
                  "No new message provided and no resumable invocation to resume."));
        }
        return runUserTurn(session, newMessage, runConfig, stateDelta, waitingRun);
      }
      if (waitingRun != null && waitingRun.invocationId().equals(resolvedInvocationId)) {
        // A reply that names the waiting run's invocation joins the run too.
        return runUserTurn(session, newMessage, runConfig, stateDelta, waitingRun);
      }
      if (session.immutableEvents().isEmpty()) {
        // Only a wholly empty session is rejected; Python does not reject an unmatched id.
        return Flowable.<Event>error(
            new IllegalArgumentException("Session has no events to resume."));
      }
      return resumeCore(session, resolvedInvocationId, newMessage, runConfig, stateDelta);
    });
  }

  /**
   * Runs an existing invocation on the given session: optionally appends {@code newMessage},
   * rehydrates agent checkpoints, skips a completed invocation, and runs the resolved agent under
   * the resumed invocation id.
   */
  private Flowable<Event> resumeCore(
      Session session,
      String resolvedInvocationId,
      @Nullable Content newMessage,
      RunConfig runConfig,
      @Nullable Map<String, Object> stateDelta) {
    return Flowable.defer(() -> {
      Context capturedContext = Context.current();

      // Not new input: Python drops newMessage, and outside the node path stateDelta too.
      boolean supersededByOriginalMessage =
          newMessage != null
              && !carriesFunctionResponse(newMessage)
              && findOriginalUserMessage(session, resolvedInvocationId).isPresent();
      InvocationContext policyContext =
          newInvocationContextBuilder(session).invocationId(resolvedInvocationId).build();
      Content message =
          supersededByOriginalMessage || newMessage == null
              ? null
              : checkCallerMessage(policyContext, newMessage);
      Map<String, Object> delta =
          supersededByOriginalMessage && !runsOnNodePath() ? null : stateDelta;

      // Merged eagerly so the on-user-message callback sees it.
      if (delta != null && !delta.isEmpty()) {
        delta.forEach((key, value) -> session.state().put(key, value));
      }

      // For the pre-run plugin callbacks; the agent is resolved later, in runResumedAgent.
      InvocationContext initialContext =
          policyContext.toBuilder()
              .runConfig(runConfig)
              .userContent(userContentFor(session, resolvedInvocationId, message))
              .build();
      NodeTracing.setTurnInvocationId(initialContext);

      Flowable<Event> events;
      if (message != null) {
        events =
            this.pluginManager
                .onUserMessageCallback(initialContext, message)
                .compose(Tracing.<Content>withContext(capturedContext))
                .defaultIfEmpty(message)
                .flatMap(content -> {
                  // A plugin's replacement must not mix answers and text; the caller's was checked.
                  if (runsOnNodePath() && !content.equals(message)) {
                    checkNoTextWithFunctionResponses(content);
                  }
                  // A plugin's answers must still resume the invocation this run resumes.
                  validateResumeMessage(session, content, /* requireFirstId= */ false);
                  String answered = resolveInvocationId(session, content, /* invocationId= */ null);
                  checkArgument(
                      answered == null || answered.equals(resolvedInvocationId),
                      "The on-user-message callback replaced the message with answers to another"
                          + " invocation's calls.");
                  // Built from the plugin's message, as in Python, so a replaced answer takes the
                  // branch and scope of the call it now answers.
                  return createUserMessageEvent(
                      session,
                      content,
                      initialContext,
                      runConfig.saveInputBlobsAsArtifacts(),
                      delta,
                      /* taskScope= */ null);
                })
                // Persist first: an unpersisted response leaves the call looking unanswered.
                .flatMap(userEvent -> this.sessionService.appendEvent(session, userEvent))
                // Runs in the turn's context, which an async append's thread does not carry.
                .flatMapPublisher(userEvent ->
                    runResumedAgent(initialContext, userEvent.content().orElse(null))
                        .compose(Tracing.<Event>withContext(capturedContext)));
      } else if (delta != null && !delta.isEmpty()) {
        // No message to carry the delta, so persist a content-less event, as Python does.
        Event stateDeltaEvent =
            Event.builder()
                .id(initialContext.newUuid())
                .timestamp(initialContext.now().toEpochMilli())
                .invocationId(resolvedInvocationId)
                .author(Role.USER)
                .actions(EventActions.builder().stateDelta(new ConcurrentHashMap<>(delta)).build())
                .build();
        events =
            this.sessionService
                .appendEvent(session, stateDeltaEvent)
                .ignoreElement()
                .andThen(
                    runResumedAgent(initialContext, /* userContent= */ null)
                        .compose(Tracing.<Event>withContext(capturedContext)));
      } else {
        events = runResumedAgent(initialContext, /* userContent= */ null);
      }

      return events
          .doOnError(throwable -> runOnRunError(initialContext, throwable))
          .compose(Tracing.<Event>withContext(capturedContext));
    });
  }

  /**
   * Runs the resolved agent for a resumed invocation with the same before-run / after-run plugin
   * bracket as the new-invocation path. Rehydrates checkpoints, skips a completed invocation, and
   * persists each event.
   *
   * @param initialContext the context created for the resumed invocation's pre-run callbacks, used
   *     to preserve metadata and callback data.
   */
  private Flowable<Event> runResumedAgent(
      InvocationContext initialContext, @Nullable Content userContent) {
    return Flowable.defer(() -> {
      Session session = initialContext.session();
      BaseAgent rootAgent = routingRoot();
      InvocationContext rootContext =
          initialContext.toBuilder()
              .agent(rootAgent)
              .userContent(userContentFor(session, initialContext.invocationId(), userContent))
              .build();
      // Rehydrate before routing, as Python does, so a root that checkpointed re-enters itself.
      rootContext.populateInvocationAgentStates();
      // A root agent on the node path routes an answer to the agent it answers, as on a new
      // invocation, even when the root checkpointed.
      BaseAgent resumeAgent =
          !rootOnNodePath && rootContext.endOfAgents().containsKey(rootAgent.name())
              ? rootAgent
              : findAgentToRun(session, rootAgent);
      InvocationContext context =
          resumeAgent.equals(rootAgent)
              ? rootContext
              : rootContext.toBuilder()
                  .agent(resumeAgent)
                  .branch(
                      resumeParentBranch(
                          session, initialContext.invocationId(), resumeAgent, rootOnNodePath))
                  .build();

      // No-op guard: a finished invocation is not re-run; a node-path task is done when it ends.
      if (isFinished(session, context)) {
        return Flowable.<Event>empty();
      }

      // before_run may short-circuit the run with a model event, as on the new-invocation path.
      Maybe<Event> beforeRunEvent = beforeRunEventFor(context);

      return executeAgentPipeline(context, session, beforeRunEvent, /* onEachPersisted= */ null);
    });
  }

  /**
   * Branch to seed a new invocation with so a routed sub-agent runs where it ran before, or {@code
   * null} when {@code agentToRun} is the root. A function response restores the branch of the call
   * it answers, since a Java agent's branch depends on the transfer path that reached it; other
   * routing restores the agent's latest branch, as Python does. With {@code keepsOwnBranch}, the
   * agent runs as a node, which adds no segment of its own, so its own segment stays.
   */
  private static @Nullable String routedAgentParentBranch(
      Session session, BaseAgent agentToRun, BaseAgent rootAgent, boolean keepsOwnBranch) {
    if (agentToRun.equals(rootAgent)) {
      return null;
    }
    Optional<Event> answeredCall =
        Functions.findMatchingFunctionCallEvent(session.immutableEvents());
    if (answeredCall.isPresent()) {
      String ownSuffix = sequentialBranchSuffix(agentToRun, answeredCall.get().author());
      if (ownSuffix != null) {
        return seedBranch(
            answeredCall.get().branch().orElse(null), ownSuffix, agentToRun, keepsOwnBranch);
      }
    }
    return resumeParentBranch(session, /* invocationId= */ null, agentToRun, keepsOwnBranch);
  }

  /**
   * Branch to seed a context with so {@code resumeAgent} runs under the branch it last ran on: the
   * parent branch of the newest event by {@code resumeAgent}, or by an agent it reaches through
   * SequentialAgents, with a non-empty branch. A non-null {@code invocationId} limits the search to
   * that invocation; {@code null} is returned for the root branch. With {@code keepsOwnBranch}, the
   * agent's own segment stays, as in {@link #routedAgentParentBranch}.
   */
  private static @Nullable String resumeParentBranch(
      Session session,
      @Nullable String invocationId,
      BaseAgent resumeAgent,
      boolean keepsOwnBranch) {
    ImmutableList<Event> events = session.immutableEvents();
    for (int i = events.size() - 1; i >= 0; i--) {
      Event event = events.get(i);
      if ((invocationId == null || invocationId.equals(event.invocationId()))
          && event.branch().filter(branch -> !branch.isEmpty()).isPresent()) {
        String ownSuffix = sequentialBranchSuffix(resumeAgent, event.author());
        if (ownSuffix != null) {
          return seedBranch(event.branch().get(), ownSuffix, resumeAgent, keepsOwnBranch);
        }
      }
    }
    return null;
  }

  /**
   * Returns the branch to seed {@code agent} with from {@code branch}, the branch of an event that
   * {@code agent} or a step it reaches through SequentialAgents wrote, where {@code ownSuffix} is
   * the agent's segment and the steps' segments. Only {@code keepsOwnBranch} keeps the agent's own.
   */
  private static @Nullable String seedBranch(
      @Nullable String branch, String ownSuffix, BaseAgent agent, boolean keepsOwnBranch) {
    if (!keepsOwnBranch) {
      return parentBranch(branch, ownSuffix);
    }
    if (ownSuffix.equals(agent.name())) {
      return emptyToNull(branch);
    }
    return parentBranch(branch, ownSuffix.substring(agent.name().length() + 1));
  }

  /**
   * Returns {@code branch} minus the trailing {@code ownSuffix} that {@link BaseAgent#runAsync}
   * re-appends, or {@code null} for the root branch.
   */
  private static @Nullable String parentBranch(@Nullable String branch, String ownSuffix) {
    if (branch == null || branch.isEmpty() || branch.equals(ownSuffix)) {
      return null;
    }
    if (branch.endsWith("." + ownSuffix)) {
      String parent = branch.substring(0, branch.length() - ownSuffix.length() - 1);
      return parent.isEmpty() ? null : parent;
    }
    return branch;
  }

  /**
   * Returns the dot-joined names from {@code agent} down to the agent named {@code author} when
   * that agent is {@code agent} or below it through SequentialAgents, else {@code null}. The legacy
   * flow resumes such an ancestor, which records no events of its own.
   */
  private static @Nullable String sequentialBranchSuffix(BaseAgent agent, @Nullable String author) {
    if (agent.name().equals(author)) {
      return agent.name();
    }
    if (agent instanceof SequentialAgent) {
      for (BaseAgent subAgent : agent.subAgents()) {
        String suffix = sequentialBranchSuffix(subAgent, author);
        if (suffix != null) {
          return agent.name() + "." + suffix;
        }
      }
    }
    return null;
  }

  /**
   * Resolves which invocation a request targets: the invocation that issued the function call
   * matching {@code newMessage}'s function response, else the caller-supplied {@code invocationId}.
   * Returns {@code null} when neither applies: the message joins a waiting scoped run's invocation,
   * if a run waits under a node root, or else starts a new invocation.
   */
  private static @Nullable String resolveInvocationId(
      Session session, @Nullable Content newMessage, @Nullable String invocationId) {
    if (newMessage != null) {
      return matchingFunctionCallEvent(session, newMessage)
          .map(Event::invocationId)
          .orElse(invocationId);
    }
    return invocationId;
  }

  /**
   * Returns the latest event of a scoped run that waits on the user and did not end since, as in
   * Python ADK. A run ends with its successful {@code finish_task}, an answer to its delegating
   * call, a result that no later content of the run follows, or, unlike Python and also for a task,
   * a later result of a node above it. Unlike Python, a run outside a task's scope waits only while
   * its latest event does ({@link #waitsOnUser}).
   */
  private static Optional<Event> waitingScopedRunEvent(
      List<Event> events, boolean authorMarksAgents) {
    // A delegated task's scope is its call's ID, and its run is in the call's invocation.
    Map<String, String> callInvocations = new HashMap<>();
    Set<ScopedRun> finished = new HashSet<>();
    Set<ScopedRun> endedWithResult = new HashSet<>();
    for (Event event : events) {
      if (event.actions().compaction().isPresent()) {
        continue;
      }
      // A delegated task whose call is answered ended, such as after a handoff to a chat agent.
      event.functionResponses().stream()
          .flatMap(response -> response.id().stream())
          .filter(callInvocations::containsKey)
          .forEach(id -> finished.add(new ScopedRun(id, callInvocations.get(id))));
      event
          .functionCalls()
          .forEach(
              call -> call.id().ifPresent(id -> callInvocations.put(id, event.invocationId())));
      Optional<String> scope = event.isolationScope().filter(s -> !s.isEmpty());
      if (scope.isEmpty()) {
        continue;
      }
      ScopedRun run = new ScopedRun(scope.get(), event.invocationId());
      if (LlmAgent.finishesTask(event)) {
        finished.add(run);
      } else if (endsRunWithResult(event)) {
        endedWithResult.add(run);
      } else if (continuesRun(event)) {
        // The run went on after its result, as after a retry.
        endedWithResult.remove(run);
      }
    }
    // By invocation and node path, whether the node's latest event after the current one ends it.
    Map<String, Map<String, Boolean>> nodesEnded = new HashMap<>();
    Set<ScopedRun> notWaiting = new HashSet<>();
    for (int i = events.size() - 1; i >= 0; i--) {
      Event event = events.get(i);
      // An event outside any invocation, such as one a caller stored, belongs to no run to join.
      if (event.actions().compaction().isPresent() || isNullOrEmpty(event.invocationId())) {
        continue;
      }
      String path = event.nodeInfo().map(NodeInfo::path).orElse("");
      Map<String, Boolean> ended =
          nodesEnded.computeIfAbsent(event.invocationId(), id -> new HashMap<>());
      Optional<String> scope = event.isolationScope().filter(s -> !s.isEmpty());
      // Only the run's own content, waits and results show whether it still waits.
      if (scope.isPresent()
          && !Objects.equals(event.author(), Role.USER)
          && (continuesRun(event) || endsRunWithResult(event))) {
        ScopedRun run = new ScopedRun(scope.get(), event.invocationId());
        if (!finished.contains(run)
            && !endedWithResult.contains(run)
            && !notWaiting.contains(run)
            && !endedAbove(path, ended)) {
          if (isTaskScope(event, scope.get(), callInvocations.keySet())
              || waitsOnUser(event, authorMarksAgents)) {
            return Optional.of(event);
          }
          notWaiting.add(run);
        }
      }
      if (!path.isEmpty() && !ended.containsKey(path)) {
        // A node's error leaves the runs under it open, since a retry or a resume runs it again.
        if (endsRunWithResult(event) && !LlmAgent.endsTaskWithError(event)) {
          ended.put(path, true);
        } else if (continuesRun(event)) {
          ended.put(path, false);
        }
      }
    }
    return Optional.empty();
  }

  /** A scoped run: the events of one isolation scope in one invocation. */
  private record ScopedRun(String scope, @Nullable String invocationId) {}

  /**
   * Returns whether {@code scope} is that of a task run {@code event} belongs to: a task node's
   * scope is its node path, and a delegated task's is the ID of the delegating call, among {@code
   * callIds}, which is also the task's run ID.
   */
  private static boolean isTaskScope(Event event, String scope, Set<String> callIds) {
    if (event.nodeInfo().map(NodeInfo::path).filter(scope::equals).isPresent()) {
      return true;
    }
    return callIds.contains(scope)
        && event.nodeInfo().flatMap(NodeInfo::runId).filter(scope::equals).isPresent();
  }

  /**
   * Returns whether {@code event} leaves its run waiting on the user: a long-running call, or, when
   * {@code authorMarksAgents}, a reply from an agent node, which writes as itself where other nodes
   * write as their workflow or agent.
   */
  private static boolean waitsOnUser(Event event, boolean authorMarksAgents) {
    if (event.hasPendingLongRunningToolCall()) {
      return true;
    }
    return authorMarksAgents
        && event.content().isPresent()
        && !event.partial().orElse(false)
        && event.functionCalls().isEmpty()
        && event.functionResponses().isEmpty()
        && event
            .nodeInfo()
            .flatMap(NodeInfo::name)
            .filter(n -> n.equals(event.author()))
            .isPresent();
  }

  /** Returns whether a node above the one at {@code path} has ended, as {@code nodesEnded} says. */
  private static boolean endedAbove(String path, Map<String, Boolean> nodesEnded) {
    for (int slash = path.lastIndexOf('/'); slash > 0; slash = path.lastIndexOf('/', slash - 1)) {
      if (nodesEnded.getOrDefault(path.substring(0, slash), false)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns whether {@code event} shows its node still running: new content, a wait or an error.
   */
  private static boolean continuesRun(Event event) {
    return (event.content().isPresent() && !event.partial().orElse(false))
        || event.hasPendingLongRunningToolCall()
        || event.errorCode().isPresent();
  }

  /**
   * Returns whether {@code event} ends its scoped run with a result, as in Python ADK: an output, a
   * route, a message used as output, or an execution error, but not a wait on the user.
   */
  private static boolean endsRunWithResult(Event event) {
    if (event.partial().orElse(false) || event.hasPendingLongRunningToolCall()) {
      return false;
    }
    return event.output().isPresent()
        || event.actions().route().isPresent()
        || (event.content().isPresent()
            && event.nodeInfo().map(NodeInfo::messageAsOutput).orElse(false))
        || LlmAgent.endsTaskWithError(event);
  }

  /**
   * Returns the newest session event with a call that a function response in {@code newMessage}
   * answers, which gives the invocation the message resumes.
   */
  private static Optional<Event> matchingFunctionCallEvent(Session session, Content newMessage) {
    return newestCallEvent(session, functionResponseIds(newMessage));
  }

  /**
   * Returns the newest event whose function call the first function response in {@code message}
   * answers, as Python's {@code find_matching_function_call} does; the answer event takes its
   * branch and isolation scope.
   */
  private static Optional<Event> callAnsweredFirst(Session session, Content message) {
    return message.parts().stream()
        .flatMap(List::stream)
        .map(Part::functionResponse)
        .flatMap(Optional::stream)
        .findFirst()
        .flatMap(FunctionResponse::id)
        .filter(id -> !id.isEmpty())
        .flatMap(id -> newestCallEvent(session, ImmutableSet.of(id)));
  }

  /** Returns the newest session event with a function call whose ID is in {@code callIds}. */
  private static Optional<Event> newestCallEvent(Session session, Set<String> callIds) {
    if (callIds.isEmpty()) {
      return Optional.empty();
    }
    ImmutableList<Event> events = session.immutableEvents();
    for (int i = events.size() - 1; i >= 0; i--) {
      Event event = events.get(i);
      if (event.functionCalls().stream()
          .anyMatch(call -> call.id().filter(callIds::contains).isPresent())) {
        return Optional.of(event);
      }
    }
    return Optional.empty();
  }

  /**
   * Rejects a message for a root on the node path if it mixes text with function responses that
   * carry an id: the responses resume an existing invocation, while the text starts a new one.
   * Python's node path rejects such a message too; its agent path accepts it.
   *
   * @throws IllegalArgumentException if {@code message} mixes them.
   */
  private static void checkNoTextWithFunctionResponses(@Nullable Content message) {
    if (message == null || functionResponseIds(message).stream().allMatch(String::isEmpty)) {
      return;
    }
    boolean hasText =
        message.parts().stream()
            .flatMap(List::stream)
            .map(Part::text)
            .flatMap(Optional::stream)
            .anyMatch(text -> !text.isEmpty());
    checkArgument(
        !hasText,
        "Message cannot contain both function responses and text. Function responses resume an"
            + " existing invocation while text starts a new one.");
  }

  /**
   * Returns {@code context} moved to the invocation whose calls {@code message} answers when the
   * root is a workflow node, or unchanged otherwise. A plugin may replace the user's message with
   * {@code message}, so it is checked again.
   *
   * @throws IllegalArgumentException if {@code message} mixes answers and text, or its answers do
   *     not resolve to one invocation.
   */
  private InvocationContext resolveNodeRootContext(
      Session session, InvocationContext context, Content message) {
    if (!runsOnNodePath()) {
      return context;
    }
    checkNoTextWithFunctionResponses(message);
    validateResumeMessage(session, message, /* requireFirstId= */ false);
    String answeredInvocationId = resolveInvocationId(session, message, /* invocationId= */ null);
    return answeredInvocationId == null
        ? context
        : context.toBuilder().invocationId(answeredInvocationId).build();
  }

  /**
   * Rejects a resume message no invocation can be resumed from: one whose first function response
   * carries no id when {@code requireFirstId} is set, one whose response ids match no call in
   * session history (it would feed the model an orphan response), and one whose responses span more
   * than one invocation or isolation scope. Counts rather than ids are reported, since the ids come
   * from the caller. Text alongside a function response is accepted, as on Python's agent path.
   *
   * @throws IllegalArgumentException if {@code newMessage} is not resumable.
   */
  private static void validateResumeMessage(
      Session session, Content newMessage, boolean requireFirstId) {
    ImmutableList<FunctionResponse> responses =
        newMessage.parts().stream()
            .flatMap(List::stream)
            .map(Part::functionResponse)
            .flatMap(Optional::stream)
            .collect(toImmutableList());
    if (responses.isEmpty()) {
      return;
    }
    // Python checks the first response only, and raises rather than opening a new invocation that
    // would carry an orphan response.
    checkArgument(
        !requireFirstId || responses.get(0).id().isPresent(),
        "A function response id is required to resume an invocation.");
    Set<String> unmatched = functionResponseIds(newMessage);
    Set<String> invocationIds = new HashSet<>();
    Set<Optional<String>> scopes = new HashSet<>();
    ImmutableList<Event> events = session.immutableEvents();
    for (int i = events.size() - 1; i >= 0 && !unmatched.isEmpty(); i--) {
      Event event = events.get(i);
      for (FunctionCall call : event.functionCalls()) {
        if (call.id().filter(unmatched::remove).isPresent()) {
          invocationIds.add(event.invocationId());
          scopes.add(event.isolationScope());
        }
      }
    }
    checkArgument(
        unmatched.isEmpty(),
        "No matching function call for %s of the resume message's function responses.",
        unmatched.size());
    checkArgument(
        invocationIds.size() <= 1,
        "The resume message's function responses span %s invocations; all of them must answer the"
            + " same one.",
        invocationIds.size());
    // The answer event takes one scope, so answers to calls in other scopes would be hidden.
    checkArgument(
        scopes.size() <= 1,
        "The resume message's function responses span %s isolation scopes; all of them must answer"
            + " calls in the same one.",
        scopes.size());
  }

  private static Set<String> functionResponseIds(Content message) {
    return message.parts().stream()
        .flatMap(List::stream)
        .map(Part::functionResponse)
        .flatMap(Optional::stream)
        .map(FunctionResponse::id)
        .flatMap(Optional::stream)
        .collect(toCollection(HashSet::new));
  }

  /**
   * Returns the user message that started {@code invocationId}, so a resume that carries no message
   * of its own still shows plugins, callbacks and the model the original prompt instead of empty
   * content. A function-response message does not qualify: it answers an invocation rather than
   * starting one.
   *
   * @throws IllegalArgumentException if the invocation has no such message, as in Python ADK.
   */
  private static Content originalUserMessage(Session session, String invocationId) {
    return findOriginalUserMessage(session, invocationId)
        .orElseThrow(() ->
            new IllegalArgumentException(
                "No user message to resume the requested invocation from."));
  }

  /**
   * Returns the caller's {@code message} as the file URI policy admits it. Checked before the
   * user-message plugins and storage, as A2A input is, so what a plugin adds is app content and a
   * refused URI never enters the session.
   */
  private static Content checkCallerMessage(InvocationContext context, Content message) {
    return FileUris.filterCallerContent(context, message)
        .orElseThrow(() ->
            new IllegalArgumentException(
                "The new message has no parts left once disallowed file URIs are dropped."));
  }

  /**
   * Returns the user content for a run of {@code invocationId}: {@code message}, or the message
   * that started the invocation when there is none. As in Python, a root on the node path also gets
   * that message when {@code message} answers calls.
   *
   * @throws IllegalArgumentException if there is no message and the invocation has no user message
   */
  private Content userContentFor(Session session, String invocationId, @Nullable Content message) {
    if (message == null) {
      return originalUserMessage(session, invocationId);
    }
    if (runsOnNodePath() && carriesFunctionResponse(message)) {
      return findOriginalUserMessage(session, invocationId).orElse(message);
    }
    return message;
  }

  private static boolean carriesFunctionResponse(Content message) {
    return message.parts().stream()
        .flatMap(List::stream)
        .anyMatch(part -> part.functionResponse().isPresent());
  }

  /** The user message that started {@code invocationId}, or empty when it has none. */
  private static Optional<Content> findOriginalUserMessage(Session session, String invocationId) {
    return session.immutableEvents().stream()
        .filter(event -> invocationId.equals(event.invocationId()))
        .filter(event -> Objects.equals(event.author(), Role.USER))
        .map(event -> event.content().orElse(null))
        .filter(Objects::nonNull)
        .filter(content -> content.parts().stream().flatMap(List::stream).findAny().isPresent())
        .filter(content ->
            content.parts().stream()
                .flatMap(List::stream)
                .noneMatch(part -> part.functionResponse().isPresent()))
        .findFirst();
  }

  private void copySessionStates(Session source, Session target) {
    // TODO: remove this hack when deprecating all runAsync with Session.
    target.state().putAll(source.state());
  }

  /**
   * Creates an {@link InvocationContext} for a live (streaming) run.
   *
   * @return invocation context configured for a live run.
   */
  private InvocationContext newInvocationContextForLive(
      Session session, @Nullable LiveRequestQueue liveRequestQueue, RunConfig runConfig) {
    RunConfig.Builder runConfigBuilder = RunConfig.builder(runConfig);
    if (liveRequestQueue != null) {
      // Default to AUDIO modality if not specified.
      if (CollectionUtils.isNullOrEmpty(runConfig.responseModalities())) {
        runConfigBuilder.responseModalities(ImmutableList.of(new Modality(Modality.Known.AUDIO)));
        if (runConfig.outputAudioTranscription() == null) {
          runConfigBuilder.outputAudioTranscription(AudioTranscriptionConfig.builder().build());
        }
      } else if (!runConfig.responseModalities().contains(new Modality(Modality.Known.TEXT))) {
        if (runConfig.outputAudioTranscription() == null) {
          runConfigBuilder.outputAudioTranscription(AudioTranscriptionConfig.builder().build());
        }
      }
      // Need input transcription for agent transferring in live mode.
      if (runConfig.inputAudioTranscription() == null) {
        runConfigBuilder.inputAudioTranscription(AudioTranscriptionConfig.builder().build());
      }
    }
    // A live run takes the classic flow, so it routes as that flow does.
    BaseAgent agentToRun = findAgentToRun(session, this.agent, /* asNode= */ false);
    InvocationContext.Builder builder =
        newInvocationContextBuilder(session, agentToRun)
            .runConfig(runConfigBuilder.build())
            .userContent(Content.fromParts())
            .liveRequestQueue(liveRequestQueue)
            .branch(
                routedAgentParentBranch(
                    session, agentToRun, this.agent, /* keepsOwnBranch= */ false));

    return builder.build();
  }

  private InvocationContext.Builder newInvocationContextBuilder(Session session) {
    return newInvocationContextBuilder(session, this.findAgentToRun(session, routingRoot()));
  }

  /** Overload for callers that already resolved the agent, so the walk is not repeated. */
  private InvocationContext.Builder newInvocationContextBuilder(Session session, BaseAgent agent) {
    return InvocationContext.builder()
        .sessionService(this.sessionService)
        .artifactService(this.artifactService)
        .memoryService(this.memoryService)
        .pluginManager(this.pluginManager)
        .session(session)
        .eventsCompactionConfig(this.eventsCompactionConfig)
        .contextCacheConfig(this.contextCacheConfig)
        .fileUriPolicy(this.fileUriPolicy)
        .resumabilityConfig(this.resumabilityConfig)
        .scheduler(this.scheduler)
        .instantSource(this.instantSource)
        .uuidProvider(this.uuidProvider)
        .agent(agent)
        // Under a root LlmAgent node, the agent picked from its tree runs in place of the node.
        .node(rootOnNodePath ? null : node)
        .rootAgentNode(rootLlmAgent);
  }

  /**
   * Runs the agent in live mode.
   *
   * <p>Canceling the returned stream still runs plugin afterRun callbacks once the agent has
   * stopped. They run on the canceling thread, and cancellation does not wait for an asynchronous
   * afterRun to finish.
   *
   * @return stream of events from the agent.
   */
  public Flowable<Event> runLive(
      Session session, LiveRequestQueue liveRequestQueue, RunConfig runConfig) {
    return runLiveImpl(session, liveRequestQueue, runConfig).compose(traceInvocation());
  }

  /**
   * Retrieves the session and runs the agent in live mode.
   *
   * <p>Canceling the returned stream still runs plugin afterRun callbacks once the agent has
   * stopped. They run on the canceling thread, and cancellation does not wait for an asynchronous
   * afterRun to finish.
   *
   * @return stream of events from the agent.
   * @throws IllegalArgumentException if the session is not found.
   */
  public Flowable<Event> runLive(
      String userId, String sessionId, LiveRequestQueue liveRequestQueue, RunConfig runConfig) {
    return Flowable.defer(() ->
            this.sessionService
                .getSession(appName, userId, sessionId, Optional.empty())
                .switchIfEmpty(
                    Single.defer(() -> {
                      if (runConfig.autoCreateSession()) {
                        return this.sessionService.createSession(
                            appName, userId, (Map<String, Object>) null, sessionId);
                      }
                      return Single.error(
                          new IllegalArgumentException(
                              String.format(
                                  "Session not found: %s for user %s", sessionId, userId)));
                    }))
                .flatMapPublisher(
                    session -> this.runLiveImpl(session, liveRequestQueue, runConfig)))
        .compose(traceInvocation());
  }

  /**
   * Retrieves the session and runs the agent in live mode.
   *
   * <p>Canceling the returned stream still runs plugin afterRun callbacks once the agent has
   * stopped. They run on the canceling thread, and cancellation does not wait for an asynchronous
   * afterRun to finish.
   *
   * @return stream of events from the agent.
   * @throws IllegalArgumentException if the session is not found.
   */
  public Flowable<Event> runLive(
      SessionKey sessionKey, LiveRequestQueue liveRequestQueue, RunConfig runConfig) {
    return runLive(sessionKey.userId(), sessionKey.id(), liveRequestQueue, runConfig);
  }

  /**
   * Runs the agent in live mode, appending generated events to the session.
   *
   * @return stream of events from the agent.
   */
  protected Flowable<Event> runLiveImpl(
      Session session, @Nullable LiveRequestQueue liveRequestQueue, RunConfig runConfig) {
    return Flowable.defer(() -> {
      if (node != null) {
        return Flowable.<Event>error(
            new UnsupportedOperationException(
                "Live runs of a workflow node root are not supported."));
      }
      Context capturedContext = Context.current();
      InvocationContext invocationContext =
          newInvocationContextForLive(session, liveRequestQueue, runConfig);

      Single<InvocationContext> invocationContextSingle;
      if (invocationContext.agent() instanceof LlmAgent agent) {
        invocationContextSingle =
            agent
                .tools()
                .map(tools -> {
                  this.addActiveStreamingTools(invocationContext, tools);
                  return invocationContext;
                });
      } else {
        invocationContextSingle = Single.just(invocationContext);
      }
      // Allow the flow to wait until an event is saved before replaying history.
      PersistBarrier.enable(invocationContext);
      return invocationContextSingle
          .flatMapPublisher(context -> runLiveWithPluginCallbacks(context, capturedContext))
          .doOnError(throwable -> runOnRunError(invocationContext, throwable))
          .compose(Tracing.<Event>withContext(capturedContext));
    });
  }

  /**
   * Runs the agent live between the before-run and after-run plugin callbacks, persisting and
   * passing each event to the on-event callbacks as runAsync does.
   */
  private Flowable<Event> runLiveWithPluginCallbacks(
      InvocationContext context, Context capturedContext) {
    // Cached so a cancel during an afterRun that already started keeps it running and joins it,
    // instead of abandoning it.
    Completable afterRun = Completable.defer(() -> pluginManager.afterRunCallback(context)).cache();
    // As in ADK Python, canceling before beforeRun finishes cancels normally without invoking
    // afterRun.
    AtomicBoolean started = new AtomicBoolean();
    AtomicBoolean cancelled = new AtomicBoolean();
    return beforeRunEventFor(context)
        .doOnSuccess(unused -> started.set(true))
        .doOnComplete(() -> started.set(true))
        .flatMapSingle(event ->
            persistBeforeRunEvent(context, context.session(), /* onEachPersisted= */ null, event))
        .toFlowable()
        .switchIfEmpty(
            Flowable.defer(() ->
                context
                    .agent()
                    .runLive(context)
                    .concatMapSingle(event ->
                        processEvent(
                            context, context.session(), /* onEachPersisted= */ null, event))))
        // The agent's span is still current when it ends, so afterRun restores invocation's.
        .concatWith(afterRun.compose(Tracing.withContext(capturedContext)))
        .doOnCancel(() -> cancelled.set(true))
        // Live runs usually end when the caller cancels the stream. As in ADK Python,
        // afterRun still runs on cancellation, after the agent has stopped.
        .doFinally(() -> {
          if (cancelled.get() && started.get()) {
            // Cancellation arrives on the caller's thread without the run's trace context.
            Disposable unused =
                afterRun
                    .compose(Tracing.withContext(capturedContext))
                    .subscribe(
                        () -> {},
                        error -> {
                          logger.warn("An afterRun callback failed.", error);
                          runOnRunError(context, error);
                        });
          }
        });
  }

  /** Returns whether {@code event} records an error and carries no content. */
  private static boolean isContentlessError(Event event) {
    return event.errorCode().isPresent()
        && event.content().flatMap(Content::parts).map(List::isEmpty).orElse(true);
  }

  /**
   * Returns the agent that {@code event} transfers to if it is a transfer target of the event's
   * author and can be routed to. This ensures a transfer the workflow rejected routes nowhere.
   */
  private Optional<BaseAgent> transferTargetOf(Event event, BaseAgent rootAgent) {
    Optional<String> targetName = event.actions().transferToAgent();
    if (targetName.isEmpty()) {
      return Optional.empty();
    }
    return rootAgent
        .findAgent(event.author())
        .filter(LlmAgent.class::isInstance)
        .flatMap(source ->
            ((LlmAgent) source)
                .transferTargets().stream()
                    .filter(target -> target.name().equals(targetName.get()))
                    .findFirst())
        .filter(this::isTransferableAcrossAgentTree);
  }

  /**
   * Checks if the agent and its parent chain allow transfer up the tree.
   *
   * @return true if transferable, false otherwise.
   */
  private boolean isTransferableAcrossAgentTree(BaseAgent agentToRun) {
    BaseAgent current = agentToRun;
    while (current != null) {
      // Agents eligible to transfer must have an LLM-based agent parent.
      if (!(current instanceof LlmAgent)) {
        return false;
      }
      // If any agent can't transfer to its parent, the chain is broken.
      LlmAgent agent = (LlmAgent) current;
      if (agent.disallowTransferToParent()) {
        return false;
      }
      current = current.parentAgent();
    }
    return true;
  }

  /** Returns whether resumability is enabled for this runner's app. */
  private boolean isResumable() {
    return resumabilityConfig != null && resumabilityConfig.isResumable();
  }

  /**
   * Returns whether this runner's app runs the legacy resumption flow. A separate flow from {@link
   * #isResumable()}, so a caller wanting either has to ask for both.
   */
  @SuppressWarnings("deprecation") // The shim it reads is deprecated by design.
  private boolean isLegacyResumability() {
    return resumabilityConfig != null && resumabilityConfig.isPlainTextContinuationAutoResume();
  }

  /** Returns whether {@code agent} is a task agent under a root agent that runs as a node. */
  private boolean isTaskOnNodePath(BaseAgent agent) {
    return rootOnNodePath && agent instanceof LlmAgent llmAgent && llmAgent.hasMode(AgentMode.TASK);
  }

  /**
   * Returns whether {@code context}'s invocation is done: a task on the node path once it ends, any
   * other root on the node path never, as it rebuilds its progress, and other agents once they end.
   */
  private boolean isFinished(Session session, InvocationContext context) {
    if (isTaskOnNodePath(context.agent())) {
      return taskFinishedOrFailed(session, context.invocationId(), context.agent());
    }
    return !rootOnNodePath && context.endOfAgents().getOrDefault(context.agent().name(), false);
  }

  /**
   * Returns whether {@code agent}'s task in {@code invocationId} finished with a successful {@code
   * finish_task} or failed with an execution error that no later content of its run follows.
   */
  private static boolean taskFinishedOrFailed(
      Session session, String invocationId, BaseAgent agent) {
    // Without a finish_task, the task failed only if its latest content is an execution error.
    boolean endedWithError = false;
    for (Event event : session.immutableEvents()) {
      if (!agent.name().equals(event.author()) || !invocationId.equals(event.invocationId())) {
        continue;
      }
      if (LlmAgent.finishesTask(event)) {
        return true;
      }
      if (LlmAgent.endsTaskWithError(event)) {
        endedWithError = true;
      } else if (event.content().isPresent() && !event.partial().orElse(false)) {
        // The run went on after the error, as after a retry.
        endedWithError = false;
      }
    }
    return endedWithError;
  }

  /**
   * Returns the agent that called the outermost task or single-turn agent that {@code agent} runs
   * inside, or {@code agent} when there is none. That caller resumes the run, as in Python's {@code
   * _resolve_task_delegator}.
   */
  private static BaseAgent taskDelegator(BaseAgent agent, BaseAgent rootAgent) {
    BaseAgent delegator = agent;
    for (BaseAgent current = agent;
        !current.equals(rootAgent) && current.parentAgent() != null;
        current = current.parentAgent()) {
      if (LlmAgent.runsAsTool(current)) {
        delegator = current.parentAgent();
      }
    }
    return delegator;
  }

  /** Returns the agent that should handle the next request based on session history. */
  private BaseAgent findAgentToRun(Session session, BaseAgent rootAgent) {
    return findAgentToRun(session, rootAgent, rootOnNodePath);
  }

  /** As above, routing as a root agent that runs as a node does when {@code asNode}. */
  private BaseAgent findAgentToRun(Session session, BaseAgent rootAgent, boolean asNode) {
    if (node != null && !rootOnNodePath) {
      // A node root has no agent tree to pick a sub-agent from, so it always runs itself.
      return rootAgent;
    }
    // Route a function response to its call's author, as Python's _agent_router does. An enclosing
    // workflow advances by re-entering the root, which holds its own checkpoint, not from here.
    ImmutableList<Event> sessionEvents = session.immutableEvents();
    Optional<BaseAgent> functionCallAuthor =
        Functions.findMatchingFunctionCallEvent(sessionEvents)
            .filter(event -> event.author() != null)
            .flatMap(event -> rootAgent.findAgent(event.author()));
    if (functionCallAuthor.isPresent()) {
      BaseAgent author = functionCallAuthor.get();
      if (asNode) {
        BaseAgent delegator = taskDelegator(author, rootAgent);
        // A resumable workflow agent, or a legacy sequence, stopped before its later steps, so it
        // takes the answer; a non-resumable one ran them, so only the delegator goes on.
        if (isResumable()) {
          return topmostWorkflowAgentAncestor(delegator);
        }
        return isLegacyResumability() ? topmostSequentialAncestor(delegator) : delegator;
      }
      if (isLegacyResumability()) {
        return topmostSequentialAncestor(author);
      }
      return author;
    }

    ImmutableList<Event> events = sessionEvents.reverse();

    for (Event event : events) {
      String author = event.author();
      if (author == null) {
        continue;
      }
      if (author.equals(Role.USER)) {
        continue;
      }

      // Markers carry no model turn; resumable-only, since endOfAgent shares endInvocation's field.
      if (isResumable()
          && (event.actions().endOfAgent() || event.actions().agentState().isPresent())) {
        continue;
      }

      if (asNode) {
        // A failed node's error event is not a reply and may carry its parent's author.
        if (isContentlessError(event)) {
          continue;
        }
        // The target of a transfer owns the turn until it replies, as in Python.
        Optional<BaseAgent> target = transferTargetOf(event, rootAgent);
        if (target.isPresent()) {
          return target.get();
        }
      }

      if (author.equals(rootAgent.name())) {
        return rootAgent;
      }

      Optional<BaseAgent> agent = rootAgent.findSubAgent(author);

      if (agent.isEmpty()) {
        continue;
      }

      if (this.isTransferableAcrossAgentTree(agent.get())) {
        return asNode ? taskDelegator(agent.get(), rootAgent) : agent.get();
      }
    }

    return rootAgent;
  }

  /**
   * Returns the outermost workflow agent ({@link SequentialAgent}, {@link LoopAgent} or {@link
   * ParallelAgent}) above {@code agent}, also past {@link LlmAgent} steps that handed off to it, or
   * {@code agent} if there is none below the root.
   */
  private static BaseAgent topmostWorkflowAgentAncestor(BaseAgent agent) {
    BaseAgent result = agent;
    for (BaseAgent parent = agent.parentAgent();
        parent != null && parent.parentAgent() != null;
        parent = parent.parentAgent()) {
      if (parent instanceof SequentialAgent
          || parent instanceof LoopAgent
          || parent instanceof ParallelAgent) {
        result = parent;
      }
    }
    return result;
  }

  /**
   * Returns the top-most ancestor reachable from {@code agent} through {@link SequentialAgent}
   * parents, or {@code agent} itself otherwise. Used by the deprecated legacy flow, whose only
   * resume-aware workflow agent is SequentialAgent.
   */
  private static BaseAgent topmostSequentialAncestor(BaseAgent agent) {
    BaseAgent result = agent;
    BaseAgent parent = agent.parentAgent();
    while (parent instanceof SequentialAgent) {
      result = parent;
      parent = parent.parentAgent();
    }
    return result;
  }

  private void addActiveStreamingTools(InvocationContext invocationContext, List<BaseTool> tools) {
    tools.stream()
        .filter(FunctionTool.class::isInstance)
        .map(FunctionTool.class::cast)
        .filter(this::hasLiveRequestQueueParameter)
        .forEach(tool ->
            invocationContext
                .activeStreamingTools()
                .put(tool.name(), new ActiveStreamingTool(new LiveRequestQueue())));
  }

  private boolean hasLiveRequestQueueParameter(FunctionTool functionTool) {
    return Arrays.stream(functionTool.func().getParameters())
        .anyMatch(parameter -> parameter.getType().equals(LiveRequestQueue.class));
  }

  @Nullable
  private static EventsCompactionConfig createEventsCompactionConfig(
      BaseAgent agent,
      @Nullable EventsCompactionConfig config,
      InstantSource instantSource,
      UuidProvider uuidProvider) {
    if (config == null || config.summarizer() != null) {
      return config;
    }
    LlmEventSummarizer summarizer =
        Optional.of(agent)
            .filter(LlmAgent.class::isInstance)
            .map(LlmAgent.class::cast)
            .flatMap(LlmAgent::model)
            .flatMap(Model::model)
            .map(baseLlm ->
                new LlmEventSummarizer(
                    baseLlm, /* promptTemplate= */ null, instantSource, uuidProvider))
            .orElseThrow(() ->
                new IllegalArgumentException("No BaseLlm model available for event compaction"));
    return new EventsCompactionConfig(
        config.compactionInterval(),
        config.overlapSize(),
        summarizer,
        config.tokenThreshold(),
        config.eventRetentionSize());
  }

  /**
   * Returns {@code policy} also admitting each session's own artifacts when {@code artifactService}
   * stores them in a GCS bucket, where the model reads them back.
   */
  private static FileUriPolicy withOwnArtifacts(
      FileUriPolicy policy, @Nullable BaseArtifactService artifactService) {
    Optional<String> bucket =
        artifactService == null ? Optional.empty() : artifactService.gcsBucketName();
    if (bucket.isEmpty()) {
      return policy;
    }
    try {
      return policy.withOwnArtifacts(bucket.get());
    } catch (IllegalArgumentException e) {
      // Not a bucket name the policy can match, so no artifact is admitted through it.
      logger.warn("The artifact service's GCS bucket name is not valid; admitting no artifacts.");
      return policy;
    }
  }

  // TODO: run statelessly
}
