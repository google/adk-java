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

import com.google.adk.agents.ConfigAgentUtils.ConfigurationException;
import com.google.adk.events.Event;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Scheduler;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A shell agent that runs its sub-agents in parallel in isolated manner.
 *
 * <p>This approach is beneficial for scenarios requiring multiple perspectives or attempts on a
 * single task, such as running different algorithms simultaneously or generating multiple responses
 * for review by a subsequent evaluation agent.
 *
 * <p><b>Composition with {@link LlmAgent}s:</b> a {@code ParallelAgent} does not transfer control
 * back to a parent {@link LlmAgent}. To follow a fan-out with an aggregation step, wrap both in a
 * {@link SequentialAgent} (used as the root or transferred-to agent). Each parallel sub-agent
 * publishes via {@code outputKey} and the aggregator reads via {@code {key}} placeholders in its
 * instruction:
 *
 * <pre>{@code
 * var contacts =
 *     LlmAgent.builder()
 *         .name("contacts")
 *         .model("gemini-flash-latest")
 *         .instruction("List contacts.")
 *         .outputKey("contacts")
 *         .build();
 * var schedule =
 *     LlmAgent.builder()
 *         .name("schedule")
 *         .model("gemini-flash-latest")
 *         .instruction("List schedule.")
 *         .outputKey("schedule")
 *         .build();
 * var writer =
 *     LlmAgent.builder()
 *         .name("writer")
 *         .model("gemini-flash-latest")
 *         .instruction("Write: contacts={contacts}, schedule={schedule}")
 *         .build();
 * var gather =
 *     ParallelAgent.builder().name("gather").subAgents(contacts, schedule).build();
 * var root = SequentialAgent.builder().name("root").subAgents(gather, writer).build();
 * }</pre>
 */
public class ParallelAgent extends BaseAgent {

  private static final Logger logger = LoggerFactory.getLogger(ParallelAgent.class);
  @Nullable private final Scheduler scheduler;

  /**
   * Constructor for ParallelAgent.
   *
   * @param name The agent's name.
   * @param description The agent's description.
   * @param subAgents The list of sub-agents to run in parallel.
   * @param beforeAgentCallback Optional callback before the agent runs.
   * @param afterAgentCallback Optional callback after the agent runs.
   * @param scheduler The scheduler to use for parallel execution, or {@code null} to use the
   *     invocation's scheduler.
   */
  private ParallelAgent(
      String name,
      String description,
      List<? extends BaseAgent> subAgents,
      List<Callbacks.BeforeAgentCallback> beforeAgentCallback,
      List<Callbacks.AfterAgentCallback> afterAgentCallback,
      @Nullable Scheduler scheduler) {

    super(name, description, subAgents, beforeAgentCallback, afterAgentCallback);
    this.scheduler = scheduler;
  }

  /** Returns the agent's own scheduler when configured, otherwise the invocation's. */
  private Scheduler schedulerFor(InvocationContext invocationContext) {
    return scheduler != null ? scheduler : invocationContext.scheduler();
  }

  /** Builder for {@link ParallelAgent}. */
  public static class Builder extends BaseAgent.Builder<Builder> {

    @Nullable private Scheduler scheduler = null;

    /**
     * Sets the scheduler the sub-agents are subscribed on, or {@code null} (the default) to inherit
     * the invocation's scheduler ({@link InvocationContext#scheduler()}: {@code Schedulers.io()}
     * unless the {@code Runner} is configured with another one).
     */
    @CanIgnoreReturnValue
    public Builder scheduler(@Nullable Scheduler scheduler) {
      this.scheduler = scheduler;
      return this;
    }

    @Override
    public ParallelAgent build() {
      return new ParallelAgent(
          name, description, subAgents, beforeAgentCallback, afterAgentCallback, scheduler);
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Creates a ParallelAgent from configuration.
   *
   * @param config the agent configuration
   * @param configAbsPath The absolute path to the agent config file.
   * @return the configured ParallelAgent
   * @throws ConfigurationException if the configuration is invalid
   */
  public static ParallelAgent fromConfig(ParallelAgentConfig config, String configAbsPath)
      throws ConfigurationException {
    logger.debug("Creating ParallelAgent from config: {}", config.name());

    Builder builder = ParallelAgent.builder();
    ConfigAgentUtils.resolveAndSetCommonAgentFields(builder, config, configAbsPath);

    // Build and return the agent
    ParallelAgent agent = builder.build();
    logger.info(
        "Successfully created ParallelAgent: {} with {} subagents",
        agent.name(),
        agent.subAgents() != null ? agent.subAgents().size() : 0);

    return agent;
  }

  /**
   * Sets the branch for the current agent in the invocation context.
   *
   * <p>Appends the agent name to the current branch, or sets it if undefined.
   *
   * @param currentAgent Current agent.
   * @param invocationContext Invocation context to update.
   * @return A new invocation context with branch set.
   */
  private static InvocationContext setBranchForCurrentAgent(
      BaseAgent currentAgent, InvocationContext invocationContext) {
    String branch = invocationContext.branch().orElse(null);
    if (isNullOrEmpty(branch)) {
      return invocationContext.toBuilder().branch(currentAgent.name()).build();
    } else {
      return invocationContext.toBuilder().branch(branch + "." + currentAgent.name()).build();
    }
  }

  /**
   * Runs sub-agents in parallel and emits their events.
   *
   * <p>Sets the branch and merges event streams from all sub-agents.
   *
   * @param invocationContext Invocation context.
   * @return Flowable emitting events from all sub-agents.
   */
  @Override
  protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
    List<? extends BaseAgent> currentSubAgents = subAgents();
    if (currentSubAgents == null || currentSubAgents.isEmpty()) {
      return Flowable.empty();
    }

    ImmutableSet<String> directSubAgentNames =
        currentSubAgents.stream()
            .map(BaseAgent::name)
            .filter(Objects::nonNull)
            .collect(ImmutableSet.toImmutableSet());

    Scheduler fanOutScheduler = schedulerFor(invocationContext);
    if (!invocationContext.isResumable()) {
      return Flowable.defer(
          () -> {
            if (invocationContext.isCancellationRequested()) {
              return Flowable.empty();
            }
            var updatedInvocationContext = setBranchForCurrentAgent(this, invocationContext);
            List<Flowable<Event>> agentFlowables = new ArrayList<>();
            for (BaseAgent subAgent : currentSubAgents) {
              agentFlowables.add(
                  subAgent.runAsync(updatedInvocationContext).subscribeOn(fanOutScheduler));
            }
            return Flowable.merge(agentFlowables)
                .takeUntil((Event event) -> asksThisAgentToExit(event, directSubAgentNames));
          });
    }

    // Resumable: skip finished branches, checkpoint the start, pause instead of ending.
    return Flowable.defer(
        () -> {
          if (invocationContext.isCancellationRequested()) {
            return Flowable.empty();
          }
          List<BaseAgent> activeSubAgents = new ArrayList<>();
          for (BaseAgent subAgent : currentSubAgents) {
            if (!invocationContext.endOfAgents().getOrDefault(subAgent.name(), false)) {
              activeSubAgents.add(subAgent);
            }
          }

          Flowable<Event> initialCheckpoint = Flowable.empty();
          if (!invocationContext.agentStates().containsKey(name())) {
            initialCheckpoint = checkpointAndRecord(invocationContext, ImmutableMap.of());
          }

          var updatedInvocationContext = setBranchForCurrentAgent(this, invocationContext);
          AtomicBoolean paused = new AtomicBoolean(false);
          AtomicBoolean escalated = new AtomicBoolean(false);
          List<Flowable<Event>> agentFlowables = new ArrayList<>();
          for (BaseAgent subAgent : activeSubAgents) {
            agentFlowables.add(
                subAgent
                    .runAsync(updatedInvocationContext)
                    .subscribeOn(fanOutScheduler)
                    .doOnNext(
                        event -> {
                          if (invocationContext.shouldPauseInvocation(event)) {
                            paused.set(true);
                          }
                          if (asksThisAgentToExit(event, directSubAgentNames)) {
                            escalated.set(true);
                          }
                        }));
          }
          Flowable<Event> merged =
              Flowable.merge(agentFlowables)
                  .takeUntil((Event event) -> asksThisAgentToExit(event, directSubAgentNames));

          return initialCheckpoint
              .concatWith(merged)
              .concatWith(
                  Flowable.defer(
                      () -> {
                        if (paused.get() || invocationContext.isCancellationRequested()) {
                          return Flowable.<Event>empty();
                        }
                        // A sub-agent that never records endOfAgent keeps this agent from ending.
                        boolean allEnded =
                            activeSubAgents.stream()
                                .allMatch(
                                    a ->
                                        invocationContext
                                            .endOfAgents()
                                            .getOrDefault(a.name(), false));
                        if (escalated.get() || allEnded) {
                          return endOfAgentAndRecord(invocationContext);
                        }
                        return Flowable.empty();
                      }));
        });
  }

  /**
   * Not supported for ParallelAgent.
   *
   * @param invocationContext Invocation context.
   * @return Flowable that always throws UnsupportedOperationException.
   */
  @Override
  protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
    return Flowable.error(
        new UnsupportedOperationException("runLive is not defined for ParallelAgent yet."));
  }

  /**
   * Returns true if this ParallelAgent should stop remaining sibling branches.
   *
   * <p>Only escalate events from a direct sub-agent count. Escalate from a nested agent (for
   * example inside a LoopAgent) must not cancel sibling branches.
   */
  private static boolean asksThisAgentToExit(Event event, Set<String> directSubAgentNames) {
    return event.actions().escalate().orElse(false) && directSubAgentNames.contains(event.author());
  }
}
