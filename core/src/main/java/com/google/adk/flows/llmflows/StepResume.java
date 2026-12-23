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

package com.google.adk.flows.llmflows;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.Role;
import com.google.adk.events.Event;
import com.google.adk.tools.BaseTool;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.HashMultiset;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multiset;
import com.google.common.collect.SetMultimap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Decides how a resumable flow's next step continues: carry on to the model, stop because a call is
 * still unanswered, or run calls a previous run never executed.
 *
 * <p>Ports Python ADK's resume decision, except that inside a workflow node a step waits for an
 * unanswered call (other than a delegation) only if that call is on an event that paused the
 * invocation (as in ADK Kotlin), and, unlike both, a response that only requests tool confirmation
 * does not answer its call. Of the sub-branch cases Python recognizes, only a user's answer on the
 * branch a single-turn agent tool opened is handled, as in ADK Kotlin.
 */
final class StepResume {

  /** What the flow should do with the events it resumed from. */
  enum Action {
    /** Nothing outstanding; proceed to the model call. */
    CONTINUE,
    /** A call is still unanswered; stop without emitting anything. */
    PAUSE,
    /** A call was never executed; run the calls on {@link Decision#event}. */
    REPLAY_CALLS
  }

  /** The action to take, and the event it applies to. */
  static final class Decision {
    final Action action;
    private final @Nullable Event event;

    private Decision(Action action, @Nullable Event event) {
      this.action = action;
      this.event = event;
    }

    /** The event whose calls to run; only a {@code REPLAY_CALLS} decision carries one. */
    Event replayEvent() {
      if (event == null) {
        throw new IllegalStateException(action + " decision carries no event to replay");
      }
      return event;
    }
  }

  private static final Decision CONTINUE = new Decision(Action.CONTINUE, null);
  private static final Decision PAUSE = new Decision(Action.PAUSE, null);

  /**
   * Decides how the next step resumes. The branch's last event decides the case: content means the
   * normal flow carries on, while a call that was never executed has to run first.
   */
  static Decision decide(InvocationContext context, Map<String, BaseTool> tools) {
    // A delegation answers when its task ends, so the step pauses until the delegation round
    // answers it, rather than calling the model or running the call again.
    if (Functions.leftADelegationUnanswered(context, tools)) {
      return PAUSE;
    }
    // Only branches that agent tools open are resumed here.
    boolean hasAgentTools = context.agent().subAgents().stream().anyMatch(LlmAgent::runsAsTool);
    ImmutableList<Event> events =
        hasAgentTools || context.isResumable() || context.nodePath().isPresent()
            ? context.events(/* currentInvocation= */ true, /* currentBranch= */ true)
            : ImmutableList.of();
    // An answer on an agent tool's branch resumes that tool first, whatever else is still open.
    if (hasAgentTools) {
      Optional<Event> subBranchCall = callThatOpenedBranchOfLatestAnswer(context, events);
      if (subBranchCall.isPresent()) {
        return new Decision(Action.REPLAY_CALLS, subBranchCall.get());
      }
    }
    // A delegating mode agent's own open call holds its step, even without resumability.
    if (context.agentMode(context.agent()).isPresent()
        && tools.values().stream().anyMatch(LlmAgent::delegatesTask)
        && context.hasUnansweredLongRunningCallBy(context.agent())) {
      return PAUSE;
    }
    // A workflow can resume by invocation ID even without legacy resumability. While an
    // approved tool is pending, a message-less resume must not ask the model to run it again.
    if (!context.isResumable()
        && context.nodePath().isPresent()
        && events.stream()
            .anyMatch(
                e ->
                    context.agent().name().equals(e.author())
                        && e.content().isEmpty()
                        && e.hasPendingLongRunningToolCall())
        && context.hasUnansweredLongRunningCallBy(context.agent())) {
      return PAUSE;
    }
    if (!context.isResumable() || events.isEmpty()) {
      return CONTINUE;
    }
    if (events.size() > 1) {
      Decision decision = decideFromBranch(context, events, tools);
      if (decision.action != Action.CONTINUE) {
        return decision;
      }
    }
    // Calls on the last event are unanswered by construction -- nothing follows them to answer.
    Event last = events.get(events.size() - 1);
    if (!last.partial().orElse(false)
        && !last.functionCalls().isEmpty()
        // A caller-supplied event would otherwise run a tool with no model turn behind it.
        && context.agent().name().equals(last.author())) {
      return new Decision(Action.REPLAY_CALLS, last);
    }
    return CONTINUE;
  }



  /**
   * Returns the agent's call event to replay when a user's answer came back on the {@code
   * <agent>@<call id>} branch that one of the agent's calls opened for a single-turn agent tool,
   * keeping only the calls nothing answered since. For example, a coordinator calls {@code helper}
   * (id {@code c1}), the helper pauses on a long-running call, and the user answers on branch
   * {@code helper@c1}: the coordinator runs the helper call again, which resumes the helper. Other
   * events, such as the answer to a task delegated in the same step, can follow that answer.
   */
  private static Optional<Event> callThatOpenedBranchOfLatestAnswer(
      InvocationContext context, List<Event> events) {
    String agentName = context.agent().name();
    @Nullable String agentBranch = context.branch().orElse(null);
    for (int last = events.size() - 1; last >= 0; last--) {
      Event answer = events.get(last);
      // The agent's own later step means the answer was already taken up.
      if (agentName.equals(answer.author()) && answer.content().isPresent()) {
        return Optional.empty();
      }
      if (!Objects.equals(answer.author(), Role.USER) || answer.functionResponses().isEmpty()) {
        continue;
      }
      // Only segments below the agent's own branch name the calls it made.
      ImmutableSet<String> runIds =
          BranchSegments.below(answer.branch().orElse(null), agentBranch).stream()
              .flatMap(segment -> BranchSegments.runId(segment).stream())
              .collect(toImmutableSet());
      if (runIds.isEmpty()) {
        continue;
      }
      for (int i = last - 1; i >= 0; i--) {
        Event callEvent = events.get(i);
        // A task's branch resumes through its delegation, not by replaying the agent's calls.
        boolean opensBranch =
            agentName.equals(callEvent.author())
                && callEvent.functionCalls().stream()
                    .anyMatch(call ->
                        call.id().filter(runIds::contains).isPresent()
                            && call.name()
                                .filter(name -> isSingleTurnTool(context, name))
                                .isPresent());
        if (opensBranch) {
          // A long-running call still waits for its own answer, so it does not run again here.
          return Optional.ofNullable(
                  unexecutedCalls(callEvent, events.subList(i + 1, events.size())))
              .map(unexecuted ->
                  withoutCalls(
                      unexecuted, callEvent.longRunningToolIds().orElse(ImmutableSet.of())));
        }
      }
    }
    return Optional.empty();
  }

  /** Returns whether {@code name} is one of the agent's single-turn agent tools. */
  private static boolean isSingleTurnTool(InvocationContext context, String name) {
    return context.agent().subAgents().stream()
        .anyMatch(subAgent ->
            subAgent.name().equals(name)
                && subAgent instanceof LlmAgent llmAgent
                && llmAgent.hasMode(AgentMode.SINGLE_TURN));
  }

  /** The multi-event core: pause on an unanswered call, else replay an unexecuted one. */
  private static Decision decideFromBranch(
      InvocationContext context, List<Event> events, Map<String, BaseTool> tools) {
    Event last = events.get(events.size() - 1);
    boolean pausedByLast = context.shouldPauseInvocation(last);
    if (!pausedByLast && pauseLeftCallsUnanswered(context, events)) {
      return PAUSE;
    }

    int callIdx = findTargetCallEventIndex(context, events, tools);
    if (callIdx < 0) {
      return pausedByLast ? PAUSE : CONTINUE;
    }
    Event callEvent = events.get(callIdx);
    Set<String> callNames = new HashSet<>();
    Set<String> callIds = new HashSet<>();
    // An id-less call can never be answered, so it pauses; Python keeps a None in its id set.
    boolean hasIdlessCall = false;
    for (FunctionCall call : callEvent.functionCalls()) {
      call.name().ifPresent(callNames::add);
      call.id().ifPresent(callIds::add);
      hasIdlessCall |= call.id().isEmpty();
    }
    Set<String> longRunningIds = new HashSet<>();
    for (int i = callIdx; i < events.size(); i++) {
      longRunningIds.addAll(events.get(i).longRunningToolIds().orElse(ImmutableSet.of()));
    }
    callIds.addAll(longRunningIds);

    Set<String> answeredIds = new HashSet<>();
    for (int i = callIdx + 1; i < events.size(); i++) {
      forEachSettledResponseId(events.get(i), answeredIds::add);
    }
    ImmutableList<FunctionResponse> answers = answerEvent(events, callIdx, callIds, callNames);

    boolean lroUnanswered = !longRunningIds.isEmpty() && disjoint(longRunningIds, answeredIds);
    boolean callUnanswered =
        (!callIds.isEmpty() || hasIdlessCall)
            && disjoint(callIds, answeredIds)
            && answers.stream()
                .noneMatch(response -> response.name().map(callNames::contains).orElse(false));
    if (lroUnanswered || callUnanswered) {
      // Match ADK Kotlin: in a workflow node, wait only if the last event paused the invocation.
      return pausedByLast || context.nodePath().isEmpty() ? PAUSE : CONTINUE;
    }
    if (needsCallReplay(callNames, answers)) {
      Event unexecuted = unexecutedCalls(callEvent, events.subList(callIdx + 1, events.size()));
      if (unexecuted != null) {
        return new Decision(Action.REPLAY_CALLS, unexecuted);
      }
    }
    return pausedByLast ? PAUSE : CONTINUE;
  }

  /**
   * {@code callEvent} filtered to the calls that no response in {@code laterEvents} answers, or
   * null when every call ran. A response with an id answers the call with that id and name; one
   * without an id answers the next call of its name, as in Python's {@code
   * _unexecuted_calls_event}.
   */
  private static @Nullable Event unexecutedCalls(Event callEvent, List<Event> laterEvents) {
    SetMultimap<String, String> answeredNamesById = HashMultimap.create();
    Multiset<String> answeredNames = HashMultiset.create();
    for (Event event : laterEvents) {
      for (FunctionResponse response : event.functionResponses()) {
        String name = response.name().orElse("");
        if (response.id().isPresent()) {
          answeredNamesById.put(response.id().get(), name);
        } else {
          answeredNames.add(name);
        }
      }
    }
    List<Part> parts = callEvent.content().flatMap(Content::parts).orElse(ImmutableList.of());
    ImmutableList.Builder<Part> kept = ImmutableList.builder();
    boolean hasUnexecutedCall = false;
    for (Part part : parts) {
      if (part.functionCall().isEmpty()) {
        kept.add(part);
        continue;
      }
      FunctionCall call = part.functionCall().get();
      String name = call.name().orElse("");
      // An id match takes precedence, leaving name-only responses for other calls.
      boolean answeredById =
          call.id().map(id -> answeredNamesById.containsEntry(id, name)).orElse(false);
      if (!answeredById && !answeredNames.remove(name)) {
        kept.add(part);
        hasUnexecutedCall = true;
      }
    }
    if (!hasUnexecutedCall) {
      return null;
    }
    ImmutableList<Part> keptParts = kept.build();
    if (keptParts.size() == parts.size()) {
      return callEvent;
    }
    return callEvent.toBuilder()
        .content(callEvent.content().get().toBuilder().parts(keptParts).build())
        .build();
  }

  /** {@code event} without the calls whose IDs are in {@code ids}, or null when none is left. */
  private static @Nullable Event withoutCalls(Event event, Set<String> ids) {
    List<Part> parts = event.content().flatMap(Content::parts).orElse(ImmutableList.of());
    ImmutableList<Part> kept =
        parts.stream()
            .filter(part ->
                part.functionCall().flatMap(FunctionCall::id).filter(ids::contains).isEmpty())
            .collect(toImmutableList());
    if (kept.stream().noneMatch(part -> part.functionCall().isPresent())) {
      return null;
    }
    if (kept.size() == parts.size()) {
      return event;
    }
    return event.toBuilder().content(event.content().get().toBuilder().parts(kept).build()).build();
  }

  /**
   * Whether a pause earlier in {@code events} is still waiting. {@code events} comes from {@link
   * InvocationContext#eventsOnCurrentBranch()}, and responses match by call id (as in {@code
   * decideFromBranch}) across the full branch history.
   */
  private static boolean pauseLeftCallsUnanswered(InvocationContext context, List<Event> events) {
    Set<String> unanswered = new HashSet<>();
    for (int i = 0; i < events.size(); i++) {
      Event event = events.get(i);
      if (!unanswered.isEmpty()) {
        forEachSettledResponseId(event, unanswered::remove);
      }
      if (i < events.size() - 1 && context.shouldPauseInvocation(event)) {
        // Union, as in Python: every call on a pausing event plus its long-running ids. A different
        // rule from shouldPauseInvocation's, which intersects the two.
        for (FunctionCall call : event.functionCalls()) {
          call.id().ifPresent(unanswered::add);
        }
        unanswered.addAll(event.longRunningToolIds().orElse(ImmutableSet.of()));
      }
    }
    // A partially answered pause keeps waiting.
    return !unanswered.isEmpty();
  }

  /**
   * Passes each response ID in {@code event} that is not a confirmation-request placeholder to
   * {@code consumer}.
   */
  private static void forEachSettledResponseId(Event event, Consumer<String> consumer) {
    Set<String> pendingConfirmations = event.actions().requestedToolConfirmations().keySet();
    for (FunctionResponse response : event.functionResponses()) {
      response.id().filter(id -> !pendingConfirmations.contains(id)).ifPresent(consumer);
    }
  }

  /**
   * Index of the most recent event before the last that calls a tool this flow owns and the current
   * agent authored, or -1 when there is none.
   */
  private static int findTargetCallEventIndex(
      InvocationContext context, List<Event> events, Map<String, BaseTool> tools) {
    String agentName = context.agent().name();
    for (int i = events.size() - 2; i >= 0; i--) {
      Event event = events.get(i);
      if (!agentName.equals(event.author())) {
        continue;
      }
      boolean callsOwnedTool =
          event.functionCalls().stream()
              .anyMatch(call -> call.name().map(tools::containsKey).orElse(false));
      if (callsOwnedTool) {
        return i;
      }
    }
    return -1;
  }

  /** The responses of the event answering the call, or of the last event when none does. */
  private static ImmutableList<FunctionResponse> answerEvent(
      List<Event> events, int callIdx, Set<String> callIds, Set<String> callNames) {
    for (int i = events.size() - 1; i > callIdx; i--) {
      for (FunctionResponse response : events.get(i).functionResponses()) {
        boolean matchesId = response.id().map(callIds::contains).orElse(false);
        boolean matchesName =
            response.id().isEmpty() && response.name().map(callNames::contains).orElse(false);
        if (matchesId || matchesName) {
          return events.get(i).functionResponses();
        }
      }
    }
    return events.get(events.size() - 1).functionResponses();
  }

  /** Whether the calls still need running: nothing answered them, or something else did. */
  private static boolean needsCallReplay(Set<String> callNames, List<FunctionResponse> answers) {
    if (callNames.isEmpty()) {
      return false;
    }
    return answers.isEmpty()
        || answers.stream()
            .anyMatch(response -> !response.name().map(callNames::contains).orElse(false));
  }

  private static boolean disjoint(Set<String> left, Set<String> right) {
    return left.stream().noneMatch(right::contains);
  }

  private StepResume() {}
}
