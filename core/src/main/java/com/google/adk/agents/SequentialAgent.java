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

import com.google.adk.agents.ConfigAgentUtils.ConfigurationException;
import com.google.adk.events.Event;
import com.google.common.collect.ImmutableMap;
import io.reactivex.rxjava3.core.Flowable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An agent that runs its sub-agents sequentially.
 *
 * <p><b>Composition with {@link LlmAgent}s:</b> a {@code SequentialAgent} does not transfer control
 * back to a parent {@link LlmAgent}. Use it as the root or transferred-to agent and place any
 * follow-up {@link LlmAgent} as the next sibling. Upstream publishes via {@code outputKey} and
 * downstream reads via {@code {key}} placeholders in its instruction:
 *
 * <pre>{@code
 * var draft =
 *     LlmAgent.builder()
 *         .name("draft")
 *         .model("gemini-flash-latest")
 *         .instruction("Draft a summary.")
 *         .outputKey("draft")
 *         .build();
 * var reviewer =
 *     LlmAgent.builder()
 *         .name("reviewer")
 *         .model("gemini-flash-latest")
 *         .instruction("Polish the draft: {draft}")
 *         .build();
 * var pipeline =
 *     SequentialAgent.builder().name("pipeline").subAgents(draft, reviewer).build();
 * }</pre>
 *
 * <p><b>Persistence:</b> in {@link #runAsync}, each sub-agent starts only after the {@code Runner}
 * has saved the previous sub-agent's events to the session, so it sees their state changes. An
 * agent that wraps this one and drops, holds back, buffers or changes the id of those events can
 * make this agent wait forever; to use its output inside your own agent, run this agent with a
 * separate {@code Runner} and session.
 */
public class SequentialAgent extends BaseAgent {

  private static final Logger logger = LoggerFactory.getLogger(SequentialAgent.class);

  /**
   * Constructor for SequentialAgent.
   *
   * @param name The agent's name.
   * @param description The agent's description.
   * @param subAgents The list of sub-agents to run sequentially.
   * @param beforeAgentCallback Optional callback before the agent runs.
   * @param afterAgentCallback Optional callback after the agent runs.
   */
  private SequentialAgent(
      String name,
      String description,
      List<? extends BaseAgent> subAgents,
      List<Callbacks.BeforeAgentCallback> beforeAgentCallback,
      List<Callbacks.AfterAgentCallback> afterAgentCallback) {

    super(name, description, subAgents, beforeAgentCallback, afterAgentCallback);
  }

  /** Builder for {@link SequentialAgent}. */
  public static class Builder extends BaseAgent.Builder<Builder> {

    @Override
    public SequentialAgent build() {
      return new SequentialAgent(
          name, description, subAgents, beforeAgentCallback, afterAgentCallback);
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Runs sub-agents sequentially.
   *
   * <p>Three modes: with resumability on, a resume fast-forwards to the checkpointed sub-agent and
   * pauses on a long-running call; with the deprecated shim on, the same happens but the resume
   * point is reconstructed from history and nothing is checkpointed; with neither, sub-agents just
   * run in order.
   *
   * @param invocationContext Invocation context.
   * @return Flowable emitting events from sub-agents.
   */
  @Override
  @SuppressWarnings("deprecation") // The shim it dispatches on is deprecated by design.
  protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
    List<? extends BaseAgent> subAgents = subAgents();
    if (subAgents.isEmpty()) {
      return Flowable.empty();
    }
    if (invocationContext.isResumable()) {
      return runAsyncResumable(invocationContext, subAgents);
    }
    if (invocationContext.isLegacyResumability()) {
      return runAsyncLegacyResumption(invocationContext, subAgents);
    }
    return Flowable.fromIterable(subAgents)
        .concatMap(subAgent ->
            Flowable.defer(
                () ->
                    invocationContext.isCancellationRequested()
                        ? Flowable.<Event>empty()
                        : subAgent
                            .runAsync(invocationContext)
                            .compose(completeAfterPersisted(invocationContext))));
  }

  /**
   * Runs sub-agents under the deprecated legacy resumption flow, reconstructing the resume point
   * from session events. Frozen copy of the behavior resumability had before durable checkpoints:
   * no state is read or written, so only history decides where the sequence restarts.
   */
  private Flowable<Event> runAsyncLegacyResumption(
      InvocationContext invocationContext, List<? extends BaseAgent> subAgents) {
    int startIndex =
        WorkflowAgentResumption.resumeSubAgentIndex(invocationContext, subAgents).orElse(0);
    AtomicBoolean paused = new AtomicBoolean(false);
    return Flowable.fromIterable(subAgents.subList(startIndex, subAgents.size()))
        .concatMap(subAgent ->
            Flowable.defer(
                () ->
                    paused.get() || invocationContext.isCancellationRequested()
                        ? Flowable.<Event>empty()
                        : subAgent
                            .runAsync(invocationContext)
                            .doOnNext(event -> {
                              if (WorkflowAgentResumption.hasPendingLongRunningCall(event)) {
                                paused.set(true);
                              }
                            })
                            .compose(completeAfterPersisted(invocationContext))));
  }

  /**
   * Runs sub-agents under durable resumability, matching Python ADK: checkpoint each sub-agent
   * before it runs, fast-forward to the checkpoint on resume, and pause (without ending) on a
   * long-running call.
   *
   * <p>Only the previous sub-agent is checked for a silent pause: a call still unanswered inside
   * the sub-agent about to run is what the resume is for, and must not stall it. The first
   * sub-agent this run enters is re-entered unchecked, so one that pauses without emitting an event
   * must be idempotent on re-entry.
   */
  private Flowable<Event> runAsyncResumable(
      InvocationContext invocationContext, List<? extends BaseAgent> subAgents) {
    // Deferred so each subscription reads the checkpoint and builds its own mutable state.
    return Flowable.defer(() -> {
      Map<String, Object> state = invocationContext.agentStates().get(name());
      int resumeIndex = WorkflowAgentStates.resumeIndex(state, subAgents, logger);
      // A checkpoint naming no sub-agent means the sequence already finished.
      int startIndex =
          resumeIndex == WorkflowAgentStates.NO_SUB_AGENT_NAMED ? subAgents.size() : resumeIndex;
      AtomicBoolean paused = new AtomicBoolean(false);
      AtomicBoolean resuming = new AtomicBoolean(state != null);
      AtomicReference<BaseAgent> ranLast = new AtomicReference<>(null);
      return Flowable.fromIterable(subAgents.subList(startIndex, subAgents.size()))
          .concatMap(subAgent ->
              Flowable.defer(() -> {
                // Catches a previous sub-agent that paused without emitting an event.
                BaseAgent previous = ranLast.get();
                if (paused.get()
                    || invocationContext.isCancellationRequested()
                    || (previous != null
                        && invocationContext.hasUnansweredLongRunningCallIn(previous))) {
                  if (paused.get()
                      || (previous != null
                          && invocationContext.hasUnansweredLongRunningCallIn(previous))) {
                    paused.set(true);
                  }
                  return Flowable.<Event>empty();
                }
                ranLast.set(subAgent);
                Flowable<Event> checkpoint = Flowable.empty();
                if (!resuming.getAndSet(false)) {
                  ImmutableMap<String, Object> subState =
                      ImmutableMap.of(WorkflowAgentStates.CURRENT_SUB_AGENT, subAgent.name());
                  checkpoint = checkpointAndRecord(invocationContext, subState);
                }
                Flowable<Event> run =
                    subAgent
                        .runAsync(invocationContext)
                        .doOnNext(event -> {
                          if (invocationContext.shouldPauseInvocation(event)) {
                            paused.set(true);
                          }
                        });
                return checkpoint
                    .concatWith(run)
                    .compose(completeAfterPersisted(invocationContext));
              }))
          .concatWith(
              Flowable.defer(() -> {
                if (paused.get()
                    || invocationContext.isCancellationRequested()
                    || invocationContext.hasUnansweredLongRunningCallIn(this)) {
                  return Flowable.<Event>empty();
                }
                return endOfAgentAndRecord(invocationContext);
              }));
    });
  }

  /**
   * Runs sub-agents sequentially in live mode.
   *
   * @param invocationContext Invocation context.
   * @return Flowable emitting events from sub-agents in live mode.
   */
  @Override
  protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
    return Flowable.fromIterable(subAgents())
        .concatMap(subAgent ->
            Flowable.defer(
                () ->
                    invocationContext.isCancellationRequested()
                        ? Flowable.empty()
                        : subAgent.runLive(invocationContext)));
  }

  /**
   * Creates a SequentialAgent from configuration.
   *
   * @param config the agent configuration
   * @param configAbsPath The absolute path to the agent config file.
   * @return the configured SequentialAgent
   * @throws ConfigurationException if the configuration is invalid
   */
  public static SequentialAgent fromConfig(SequentialAgentConfig config, String configAbsPath)
      throws ConfigurationException {
    logger.debug("Creating SequentialAgent from config: {}", config.name());

    Builder builder = SequentialAgent.builder();
    ConfigAgentUtils.resolveAndSetCommonAgentFields(builder, config, configAbsPath);

    // Build and return the agent
    SequentialAgent agent = builder.build();
    logger.info(
        "Successfully created SequentialAgent: {} with {} subagents",
        agent.name(),
        agent.subAgents() != null ? agent.subAgents().size() : 0);

    return agent;
  }
}
