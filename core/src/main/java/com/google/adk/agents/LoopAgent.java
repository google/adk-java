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
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import io.reactivex.rxjava3.core.Flowable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An agent that runs its sub-agents sequentially in a loop.
 *
 * <p>The loop continues until a sub-agent escalates, or until the maximum number of iterations is
 * reached (if specified).
 *
 * <p><b>Composition with {@link LlmAgent}s:</b> a {@code LoopAgent} does not transfer control back
 * to a parent {@link LlmAgent}. To react to loop results, place the {@code LoopAgent} and the
 * follow-up {@link LlmAgent} as siblings inside a {@link SequentialAgent}. Loop sub-agents publish
 * via {@code outputKey} and the follow-up reads via {@code {key}} placeholders in its instruction:
 *
 * <pre>{@code
 * var refiner =
 *     LlmAgent.builder()
 *         .name("refiner")
 *         .model("gemini-flash-latest")
 *         .instruction("Refine: {draft?}")
 *         .outputKey("draft")
 *         .build();
 * var publisher =
 *     LlmAgent.builder()
 *         .name("publisher")
 *         .model("gemini-flash-latest")
 *         .instruction("Publish: {draft}")
 *         .build();
 * var loop =
 *     LoopAgent.builder().name("loop").subAgents(refiner).maxIterations(3).build();
 * var root = SequentialAgent.builder().name("root").subAgents(loop, publisher).build();
 * }</pre>
 *
 * <p><b>Persistence:</b> in {@link #runAsync}, each sub-agent starts only after the {@code Runner}
 * has saved the previous sub-agent's events to the session, so it sees their state changes. An
 * agent that wraps this one and drops, holds back, buffers or changes the id of those events can
 * make this agent wait forever; to use its output inside your own agent, run this agent with a
 * separate {@code Runner} and session.
 */
public class LoopAgent extends BaseAgent {
  private static final Logger logger = LoggerFactory.getLogger(LoopAgent.class);

  private final @Nullable Integer maxIterations;

  /**
   * Constructor for LoopAgent.
   *
   * @param name The agent's name.
   * @param description The agent's description.
   * @param subAgents The list of sub-agents to run in the loop.
   * @param maxIterations Optional termination condition: maximum number of loop iterations.
   * @param beforeAgentCallback Optional callback before the agent runs.
   * @param afterAgentCallback Optional callback after the agent runs.
   */
  private LoopAgent(
      String name,
      String description,
      List<? extends BaseAgent> subAgents,
      @Nullable Integer maxIterations,
      List<Callbacks.BeforeAgentCallback> beforeAgentCallback,
      List<Callbacks.AfterAgentCallback> afterAgentCallback) {

    super(name, description, subAgents, beforeAgentCallback, afterAgentCallback);
    this.maxIterations = maxIterations;
  }

  /** Builder for {@link LoopAgent}. */
  public static class Builder extends BaseAgent.Builder<Builder> {
    private @Nullable Integer maxIterations;

    /**
     * Sets the maximum number of loop iterations. If not set, the loop runs until a sub-agent
     * escalates. A value of zero or less runs the sub-agents no times at all.
     */
    @CanIgnoreReturnValue
    public Builder maxIterations(@Nullable Integer maxIterations) {
      this.maxIterations = maxIterations;
      return this;
    }

    @Override
    public LoopAgent build() {
      return new LoopAgent(
          name, description, subAgents, maxIterations, beforeAgentCallback, afterAgentCallback);
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Creates a LoopAgent from configuration.
   *
   * @param config The agent configuration.
   * @param configAbsPath The absolute path to the agent config file.
   * @return the configured LoopAgent
   * @throws ConfigurationException if the configuration is invalid
   */
  public static LoopAgent fromConfig(LoopAgentConfig config, String configAbsPath)
      throws ConfigurationException {
    logger.debug("Creating LoopAgent from config: {}", config.name());

    Builder builder = builder();
    ConfigAgentUtils.resolveAndSetCommonAgentFields(builder, config, configAbsPath);

    if (config.maxIterations() != null) {
      builder.maxIterations(config.maxIterations());
    }

    // Build and return the agent
    LoopAgent agent = builder.build();
    logger.info(
        "Successfully created LoopAgent: {} with {} subagents",
        agent.name(),
        agent.subAgents() != null ? agent.subAgents().size() : 0);

    return agent;
  }

  @Override
  @SuppressWarnings("deprecation") // The shim it dispatches on is deprecated by design.
  protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
    List<? extends BaseAgent> subAgents = subAgents();
    if (subAgents == null || subAgents.isEmpty()) {
      return Flowable.empty();
    }

    // Flowable.repeat rejects a negative count, and the legacy flow checks the cap only after a
    // pass. The resumable path checks it first and records end-of-agent, so it is left to it.
    if (!invocationContext.isResumable() && maxIterations != null && maxIterations <= 0) {
      return Flowable.empty();
    }

    if (invocationContext.isLegacyResumability()) {
      return runAsyncLegacyResumption(invocationContext, subAgents);
    }

    if (!invocationContext.isResumable()) {
      return Flowable.defer(
          () -> {
            AtomicInteger timesLooped = new AtomicInteger(0);
            return Flowable.fromIterable(subAgents)
                .concatMap(subAgent ->
                    Flowable.defer(
                        () ->
                            invocationContext.isCancellationRequested()
                                ? Flowable.<Event>empty()
                                : subAgent
                                    .runAsync(invocationContext)
                                    .compose(completeAfterPersisted(invocationContext))))
                .repeatUntil(
                    () ->
                        invocationContext.isCancellationRequested()
                            || (maxIterations != null
                                && timesLooped.incrementAndGet() >= maxIterations))
                .takeUntil(LoopAgent::hasEscalateAction);
          });
    }

    // Resumable: checkpoint before each sub-agent, pause (not end) on a long-running call.
    return Flowable.defer(
        () -> {
          Map<String, Object> state = invocationContext.agentStates().get(name());
          int startTimesLooped = WorkflowAgentStates.timesLooped(state);
          // Unlike a sequence, a loop has no finished state to restore into, so it restarts at 0.
          int resumeIndex = WorkflowAgentStates.resumeIndex(state, subAgents, logger);
          int startIndex = resumeIndex == WorkflowAgentStates.NO_SUB_AGENT_NAMED ? 0 : resumeIndex;
          LoopState loopState = new LoopState(state != null, startTimesLooped);
          return runLoopIteration(invocationContext, subAgents, startIndex, loopState);
        });
  }

  /**
   * Runs the loop under the deprecated legacy resumption flow. Frozen copy of the behavior
   * resumability had before durable checkpoints: stop looping once a sub-agent emits a pending
   * long-running call, with no state read or written, so a resume cannot re-enter that iteration.
   */
  private Flowable<Event> runAsyncLegacyResumption(
      InvocationContext invocationContext, List<? extends BaseAgent> subAgents) {
    AtomicBoolean paused = new AtomicBoolean(false);
    AtomicInteger timesLooped = new AtomicInteger(0);
    return Flowable.fromIterable(subAgents)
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
                            .compose(completeAfterPersisted(invocationContext))))
        .repeatUntil(() ->
            paused.get()
                || invocationContext.isCancellationRequested()
                || (maxIterations != null && timesLooped.incrementAndGet() >= maxIterations))
        .takeUntil(LoopAgent::hasEscalateAction);
  }

  /** Mutable state shared across the iterations of one resumable {@link LoopAgent} run. */
  private static final class LoopState {
    /** True until the sub-agent being resumed into has run; that sub-agent skips its checkpoint. */
    final AtomicBoolean resuming;

    final AtomicInteger timesLooped;
    final AtomicBoolean shouldExit = new AtomicBoolean(false);
    final AtomicBoolean paused = new AtomicBoolean(false);

    /** Set once the loop must stop repeating, whether it closed, escalated or paused. */
    final AtomicBoolean finished = new AtomicBoolean(false);

    LoopState(boolean resuming, int timesLooped) {
      this.resuming = new AtomicBoolean(resuming);
      this.timesLooped = new AtomicInteger(timesLooped);
    }
  }

  /**
   * Runs one loop iteration over the sub-agents from {@code startIndex}, then either recurses for
   * the next iteration or terminates (emitting end-of-agent unless paused).
   *
   * <p>Only the previous sub-agent is checked for a silent pause, which under a {@link
   * ParallelAgent} sits on a branch this agent cannot see: a call still unanswered inside the
   * sub-agent about to run is what the resume is for, and must not stall it. The first sub-agent
   * this run enters is re-entered unchecked, so one that pauses without emitting an event must be
   * idempotent on re-entry.
   */
  private Flowable<Event> runLoopIteration(
      InvocationContext context,
      List<? extends BaseAgent> subAgents,
      int startIndex,
      LoopState state) {
    AtomicInteger nextStart = new AtomicInteger(startIndex);
    // Repeated rather than recursive: recursion nested one operator layer per iteration, which is
    // unbounded when maxIterations is.
    return Flowable.defer(() -> oneIteration(context, subAgents, nextStart.getAndSet(0), state))
        .repeatUntil(state.finished::get);
  }

  /**
   * Runs the sub-agents once from {@code startIndex}, marking {@code state} finished at the end.
   */
  private Flowable<Event> oneIteration(
      InvocationContext context,
      List<? extends BaseAgent> subAgents,
      int startIndex,
      LoopState state) {
    return Flowable.defer(() -> {
      if (context.isCancellationRequested()) {
        state.finished.set(true);
        return Flowable.<Event>empty();
      }
      // Checked here so a resume already at the cap stops, not just a completed iteration.
      if (maxIterations != null && state.timesLooped.get() >= maxIterations) {
        state.finished.set(true);
        return endOfAgentAndRecord(context);
      }
      AtomicReference<BaseAgent> ranLast = new AtomicReference<>(null);
      Flowable<Event> iteration =
          Flowable.fromIterable(subAgents.subList(startIndex, subAgents.size()))
              .concatMap(subAgent ->
                  Flowable.defer(() -> {
                    if (state.shouldExit.get()
                        || state.paused.get()
                        || context.isCancellationRequested()) {
                      return Flowable.<Event>empty();
                    }
                    // Catches a silent pause by the previous sub-agent.
                    BaseAgent previous = ranLast.get();
                    if (previous != null && context.hasUnansweredLongRunningCallIn(previous)) {
                      state.paused.set(true);
                      return Flowable.<Event>empty();
                    }
                    ranLast.set(subAgent);
                    Flowable<Event> checkpoint = Flowable.empty();
                    if (!state.resuming.getAndSet(false)) {
                      ImmutableMap<String, Object> subState =
                          ImmutableMap.of(
                              WorkflowAgentStates.CURRENT_SUB_AGENT, subAgent.name(),
                              WorkflowAgentStates.TIMES_LOOPED, state.timesLooped.get());
                      checkpoint = checkpointAndRecord(context, subState);
                    }
                    Flowable<Event> run =
                        subAgent
                            .runAsync(context)
                            .doOnNext(event -> {
                              if (hasEscalateAction(event)) {
                                state.shouldExit.set(true);
                              }
                              if (context.shouldPauseInvocation(event)) {
                                state.paused.set(true);
                              }
                            });
                    return checkpoint.concatWith(run).compose(completeAfterPersisted(context));
                  }));
      return iteration.concatWith(
          Flowable.defer(() -> {
            if (context.isCancellationRequested()) {
              state.finished.set(true);
              return Flowable.<Event>empty();
            }
            // An escalation exit still closes the loop, as in Python.
            if (state.paused.get()
                || (!state.shouldExit.get() && context.hasUnansweredLongRunningCallIn(this))) {
              state.finished.set(true);
              return Flowable.<Event>empty();
            }
            // Anything but a pause completes the iteration, so count and clear state.
            state.timesLooped.incrementAndGet();
            context.resetSubAgentStates(name());
            if (state.shouldExit.get()) {
              state.finished.set(true);
              return endOfAgentAndRecord(context);
            }
            // resuming is already false here, so the next iteration checkpoints normally.
            return Flowable.<Event>empty();
          }));
    });
  }

  @Override
  protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
    return Flowable.error(
        new UnsupportedOperationException("runLive is not defined for LoopAgent yet."));
  }

  private static boolean hasEscalateAction(Event event) {
    return event.actions().escalate().orElse(false);
  }

  public @Nullable Integer maxIterations() {
    return maxIterations;
  }
}
