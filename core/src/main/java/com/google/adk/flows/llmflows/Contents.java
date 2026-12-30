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

package com.google.adk.flows.llmflows;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.adk.JsonBaseModel;
import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.Role;
import com.google.adk.events.Event;
import com.google.adk.events.EventCompaction;
import com.google.adk.models.LlmRequest;
import com.google.adk.workflow.NodeInfo;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import com.google.genai.types.Transcription;
import io.reactivex.rxjava3.core.Single;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** {@link RequestProcessor} that populates content in request for LLM flows. */
public final class Contents implements RequestProcessor {
  private static final String SINGLE_TURN_NUDGE =
      "Important: You will not receive any user replies or clarifications."
          + " Complete the task using only the information provided above.";

  public Contents() {}

  @Override
  @SuppressWarnings("deprecation") // Framework reads the opt-in workaround flag.
  public Single<RequestProcessor.RequestProcessingResult> processRequest(
      InvocationContext context, LlmRequest request) {
    if (!(context.agent() instanceof LlmAgent)) {
      return Single.just(
          RequestProcessor.RequestProcessingResult.create(
              request, context.session().immutableEvents()));
    }
    LlmAgent llmAgent = (LlmAgent) context.agent();

    String modelName;
    try {
      modelName = llmAgent.resolvedModel().modelName().orElse("");
    } catch (IllegalStateException e) {
      modelName = "";
    }
    // Explicit override applies to all models; when unset, group by default for Gemini 3.
    boolean groupFunctionResponses =
        context
            .runConfig()
            .groupFunctionResponsesInHistoryOverride()
            .orElse(modelName.contains("gemini-3"));

    @Nullable String nodePath = context.nodePath().orElse(null);
    @Nullable String isolationScope = context.isolationScope().orElse(null);
    // An agent sees a tool that ran a node on its own branch only through the tool's response.
    ImmutableList<Event> allSessionEvents = context.session().immutableEvents();
    ImmutableSet<String> recordedCallIds = null;
    ImmutableList.Builder<Event> sessionEventsBuilder =
        ImmutableList.builderWithExpectedSize(allSessionEvents.size());
    for (Event event : allSessionEvents) {
      if (!Objects.equals(event.isolationScope().orElse(null), isolationScope)
          || context.isOtherNodeInput(event)) {
        continue;
      }
      if (!Strings.isNullOrEmpty(event.branch().orElse(null))) {
        if (recordedCallIds == null) {
          recordedCallIds =
              allSessionEvents.stream().flatMap(e -> callIds(e).stream()).collect(toImmutableSet());
        }
        if (isOnToolBranch(
            event, context.branch().orElse(null), context.agent().name(), recordedCallIds)) {
          continue;
        }
      }
      sessionEventsBuilder.add(event);
    }
    ImmutableList<Event> sessionEvents = sessionEventsBuilder.build();
    LlmAgent.IncludeContents includeContents = includeContents(llmAgent, context);
    boolean singleTurn =
        context.agentMode(llmAgent).filter(AgentMode.SINGLE_TURN::equals).isPresent();
    if (nodePath != null && singleTurn) {
      boolean keepAncestors = includeContents != LlmAgent.IncludeContents.NONE;
      // Filtered by branch first, so an answer to another branch's call counts as orphaned.
      sessionEvents =
          withoutOrphanedFunctionResponses(
              sessionEvents.stream()
                  .filter(event -> isEventBelongsToBranch(context.branch().orElse(null), event))
                  .filter(event -> isOnNodePath(event, nodePath, keepAncestors))
                  .collect(toImmutableList()));
    }

    // Agents without a mode keep the history that Python builds, which drops such an answer.
    boolean keepEarlierAnswers = context.agentMode(llmAgent).isPresent();
    ImmutableList<Content> contents =
        includeContents == LlmAgent.IncludeContents.NONE
            ? getCurrentTurnContents(
                context.branch().orElse(null),
                sessionEvents,
                context.agent().name(),
                groupFunctionResponses,
                keepEarlierAnswers)
            : getContents(
                context.branch().orElse(null),
                sessionEvents,
                context.agent().name(),
                groupFunctionResponses,
                keepEarlierAnswers);
    boolean hasTurnInScope = !contents.isEmpty();
    if (isolationScope != null && !hasTurnInScope) {
      // With no turn in its scope, everything there is this agent's task, such as its own tool
      // calls and their responses.
      contents =
          getContents(
              context.branch().orElse(null),
              sessionEvents,
              context.agent().name(),
              groupFunctionResponses,
              keepEarlierAnswers);
    }
    if (isolationScope != null) {
      // Without history, a turn in the scope comes after the delegating call, so only an agent
      // with no turn there yet opens with that call's arguments.
      Optional<Content> task =
          taskInput(
              context,
              isolationScope,
              includeContents != LlmAgent.IncludeContents.NONE || !hasTurnInScope,
              singleTurn);
      if (task.isPresent()) {
        contents = ImmutableList.<Content>builder().add(task.get()).addAll(contents).build();
      }
    }

    return Single.just(
        RequestProcessor.RequestProcessingResult.create(
            request.toBuilder().contents(contents).build(), ImmutableList.of()));
  }

  /**
   * Returns {@code agent}'s history setting in {@code context}: {@link
   * LlmAgent.IncludeContents#NONE} for a single-turn workflow node unless {@code includeContents}
   * was set.
   */
  private static LlmAgent.IncludeContents includeContents(
      LlmAgent agent, InvocationContext context) {
    boolean singleTurnNode =
        context.agentMode(agent).filter(AgentMode.SINGLE_TURN::equals).isPresent();
    return singleTurnNode && !agent.includeContentsExplicit()
        ? LlmAgent.IncludeContents.NONE
        : agent.includeContents();
  }

  /**
   * Returns the task of an agent in {@code isolationScope} as a user turn, since the scope hides
   * the unscoped call that delegated it: with {@code searchCalls}, the arguments of the call whose
   * ID is the scope, else the user's message, except for a single-turn agent, whose input is
   * already in its scope. A single-turn agent is also told that no reply will come.
   */
  private static Optional<Content> taskInput(
      InvocationContext context, String isolationScope, boolean searchCalls, boolean singleTurn) {
    ImmutableList<Event> events =
        searchCalls ? context.session().immutableEvents() : ImmutableList.of();
    List<Part> task =
        events.stream()
            .flatMap(event -> event.functionCalls().stream())
            .filter(call -> call.id().filter(isolationScope::equals).isPresent())
            .flatMap(call -> call.args().filter(args -> !args.isEmpty()).stream())
            .findFirst()
            .<List<Part>>map(args -> ImmutableList.of(Part.fromText(argsText(args))))
            .or(() -> singleTurn ? Optional.empty() : taskRequest(context, isolationScope))
            .orElse(ImmutableList.of());
    if (task.isEmpty()) {
      return Optional.empty();
    }
    List<Part> parts = new ArrayList<>(task);
    if (singleTurn) {
      parts.add(Part.fromText(SINGLE_TURN_NUDGE));
    }
    return Optional.of(Content.builder().role(Role.USER).parts(parts).build());
  }

  /**
   * Returns the parts of the request of the task in {@code isolationScope} that no call delegated:
   * for a task root agent's scope, the message that started the invocation, which later replies
   * join; else the user content.
   */
  private static Optional<List<Part>> taskRequest(
      InvocationContext context, String isolationScope) {
    BaseAgent root = context.agent().rootAgent();
    boolean rootTaskScope =
        root instanceof LlmAgent rootAgent
            && rootAgent.hasMode(AgentMode.TASK)
            && isolationScope.startsWith(root.name() + "@")
            && isolationScope.indexOf('/') < 0;
    if (!rootTaskScope) {
      return context.userContent().flatMap(Content::parts);
    }
    return context.session().immutableEvents().stream()
        .filter(event -> context.invocationId().equals(event.invocationId()))
        .filter(event ->
            Objects.equals(event.author(), Role.USER) && event.functionResponses().isEmpty())
        .flatMap(event -> event.content().flatMap(Content::parts).stream())
        .filter(parts -> !parts.isEmpty())
        .findFirst();
  }

  /** Writes call arguments as JSON, or as their text when a value has no JSON form. */
  private static String argsText(Map<String, Object> args) {
    try {
      return JsonBaseModel.getMapper().writeValueAsString(args);
    } catch (JsonProcessingException e) {
      return args.toString();
    }
  }

  /**
   * Returns whether {@code event} sits below {@code currentBranch} on a {@code <tool>@<call id>}
   * branch for a call in {@code callIds}, as in Python ADK, since the caller sees only the tool's
   * response. A segment that names {@code agentName} is the agent's own branch when it runs as a
   * tool, so it does not count.
   */
  private static boolean isOnToolBranch(
      Event event, @Nullable String currentBranch, String agentName, Set<String> callIds) {
    return !callIds.isEmpty()
        && BranchSegments.below(event.branch().orElse(null), currentBranch).stream()
            .anyMatch(segment ->
                BranchSegments.runId(segment).filter(callIds::contains).isPresent()
                    && !BranchSegments.name(segment).filter(agentName::equals).isPresent());
  }

  /**
   * Returns whether a single-turn node at {@code nodePath} sees {@code event}: a root event, one of
   * its own path or below, or with {@code keepAncestors} one of its ancestors.
   */
  private static boolean isOnNodePath(Event event, String nodePath, boolean keepAncestors) {
    String path = event.nodeInfo().map(NodeInfo::path).orElse("");
    return path.isEmpty()
        || path.equals(nodePath)
        || path.startsWith(nodePath + "/")
        || (keepAncestors && nodePath.startsWith(path + "/"));
  }

  /**
   * Returns {@code events} without the function responses that answer no earlier call among them,
   * since the branch or path filter can hide a call and a response without its call fails the
   * request.
   */
  private static ImmutableList<Event> withoutOrphanedFunctionResponses(List<Event> events) {
    Set<String> earlierCallIds = new HashSet<>();
    ImmutableList.Builder<Event> kept = ImmutableList.builder();
    for (Event event : events) {
      List<Part> parts = event.content().flatMap(Content::parts).orElse(ImmutableList.of());
      ImmutableList<Part> keptParts =
          parts.stream()
              .filter(part ->
                  part.functionResponse()
                      .map(response -> response.id().filter(earlierCallIds::contains).isPresent())
                      .orElse(true))
              .collect(toImmutableList());
      if (keptParts.size() == parts.size()) {
        kept.add(event);
      } else if (!keptParts.isEmpty()) {
        Content content = event.content().get().toBuilder().parts(keptParts).build();
        kept.add(event.toBuilder().content(content).build());
      }
      earlierCallIds.addAll(callIds(event));
    }
    return kept.build();
  }

  /** Gets contents for the current turn only (no conversation history). */
  private ImmutableList<Content> getCurrentTurnContents(
      @Nullable String currentBranch,
      List<Event> events,
      String agentName,
      boolean groupFunctionResponses,
      boolean keepEarlierAnswers) {
    Set<String> visibleCallIds = new HashSet<>();
    for (Event event : events) {
      if (shouldIncludeEventInContext(currentBranch, event)) {
        visibleCallIds.addAll(callIds(event));
      }
    }
    // A user's answer to a visible call continues that call's turn instead of starting one.
    Set<String> unmatchedAnswerIds = new HashSet<>();
    // Find the latest event that starts the current turn and process from there.
    for (int i = events.size() - 1; i >= 0; i--) {
      Event event = events.get(i);
      if (shouldIncludeEventInContext(currentBranch, event)) {
        callIds(event).forEach(unmatchedAnswerIds::remove);
        if (event.author().equals(Role.USER)) {
          event.functionResponses().stream()
              .flatMap(response -> response.id().stream())
              .filter(visibleCallIds::contains)
              .forEach(unmatchedAnswerIds::add);
        }
      }
      if (!unmatchedAnswerIds.isEmpty()) {
        continue;
      }
      TranscriptionKind kind = transcriptionKind(event);
      int start = -1;
      if (kind != null) {
        start = spokenTurnStart(currentBranch, events, agentName, i, kind);
      } else if (shouldIncludeEventInContext(currentBranch, event)
          && (event.author().equals(Role.USER) || isOtherAgentReply(agentName, event))) {
        start = i;
      }
      if (start >= 0) {
        return getContents(
            currentBranch,
            events.subList(start, events.size()),
            agentName,
            groupFunctionResponses,
            keepEarlierAnswers);
      }
    }
    return ImmutableList.of();
  }

  /**
   * Returns where the spoken run ending at {@code end} starts, so the turn keeps the whole run
   * rather than its last chunk. Returns -1 when the run does not start a turn: the agent's own
   * speech, a chunk outside the context, or a blank run, which the merge drops.
   */
  private int spokenTurnStart(
      @Nullable String currentBranch,
      List<Event> events,
      String agentName,
      int end,
      TranscriptionKind kind) {
    Event event = events.get(end);
    boolean startsTurn = kind == TranscriptionKind.INPUT || isOtherAgentReply(agentName, event);
    if (!startsTurn || !shouldIncludeEventInContext(currentBranch, event)) {
      return -1;
    }
    int start = end;
    boolean blank = kind.text(event).isBlank();
    for (int i = end - 1; i >= 0; i--) {
      // Events left out of the context do not break the run.
      if (!shouldIncludeEventInContext(currentBranch, events.get(i))) {
        continue;
      }
      if (!continuesRun(kind, events.get(start), events.get(i))) {
        break;
      }
      start = i;
      blank &= kind.text(events.get(i)).isBlank();
    }
    return blank ? -1 : start;
  }

  private ImmutableList<Content> getContents(
      @Nullable String currentBranch,
      List<Event> events,
      String agentName,
      boolean groupFunctionResponses,
      boolean keepEarlierAnswers) {
    List<Event> filteredEvents = new ArrayList<>(events.size());
    boolean hasCompactEvent = false;

    for (Event event : events) {
      if (shouldIncludeEventInContext(currentBranch, event)) {
        hasCompactEvent |= event.actions().compaction().isPresent();
        filteredEvents.add(event);
      }
    }

    if (hasCompactEvent) {
      List<Event> compactedEvents = processCompactionEvent(filteredEvents, agentName);
      filteredEvents = recoverCompactedFunctionCalls(compactedEvents, filteredEvents);
    }

    // Merge after compaction, which may end mid-run, and before other agents are narrated.
    Set<String> narratedCallIds = new HashSet<>();
    List<Event> resultEvents = new ArrayList<>(filteredEvents.size());
    for (Event event : mergeTranscriptions(filteredEvents)) {
      // The user's answer to another agent's call is narrated with that call.
      if (isOtherAgentReply(agentName, event)
          || (!narratedCallIds.isEmpty() && respondsToAny(event, narratedCallIds))) {
        narratedCallIds.addAll(callIds(event));
        Event foreignEvent = convertForeignEvent(event);
        if (foreignEvent != null) {
          resultEvents.add(foreignEvent);
        }
      } else {
        // The agent's own call keeps its answer, even if it reuses another agent's call ID.
        if (!narratedCallIds.isEmpty()) {
          callIds(event).forEach(narratedCallIds::remove);
        }
        resultEvents.add(event);
      }
    }

    resultEvents = rearrangeEventsForLatestFunctionResponse(resultEvents, keepEarlierAnswers);
    resultEvents =
        rearrangeEventsForAsyncFunctionResponsesInHistory(resultEvents, groupFunctionResponses);

    ImmutableList.Builder<Content> contentsBuilder =
        ImmutableList.builderWithExpectedSize(resultEvents.size());
    for (Event event : resultEvents) {
      event.content().ifPresent(contentsBuilder::add);
    }
    return contentsBuilder.build();
  }

  /**
   * Whether {@code event} goes into the LLM context. Compaction events always do, so {@link
   * #processCompactionEvent} can apply them.
   */
  private boolean shouldIncludeEventInContext(@Nullable String currentBranch, Event event) {
    if (event.actions().compaction().isPresent()) {
      return true;
    }
    // TODO: Skip auth events.
    return !isEmptyContent(event)
        && isEventBelongsToBranch(currentBranch, event)
        && !isRequestConfirmationEvent(event);
  }

  /**
   * Check if an event has missing or empty content.
   *
   * <p>This can happen to the events that only changed session state. When the content is empty and
   * no transcription has text, the event will be considered as empty. The content is considered
   * empty if none of its parts contain text, inline data, file data, function call, function
   * response, server-side tool call, or server-side tool response. Parts with only thoughts are
   * also considered empty.
   *
   * @param event the event to check.
   * @return {@code true} if the event is considered to have empty content, {@code false} otherwise.
   */
  private boolean isEmptyContent(Event event) {
    return !hasVisibleContent(event) && transcriptionKind(event) == null;
  }

  /** Whether {@code event} has a role and at least one part that is visible in the LLM context. */
  private boolean hasVisibleContent(Event event) {
    Content content = event.content().orElse(null);
    if (content == null || content.role().orElse("").isEmpty()) {
      return false;
    }
    for (Part part : content.parts().orElse(ImmutableList.of())) {
      if (!isPartInvisible(part)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Merges each spoken run into one text event, so later invocations replay what was said: input as
   * a user turn, output as a model turn. A blank run is dropped.
   */
  private ImmutableList<Event> mergeTranscriptions(List<Event> events) {
    ImmutableList.Builder<Event> merged = ImmutableList.builder();
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < events.size(); i++) {
      Event event = events.get(i);
      TranscriptionKind kind = transcriptionKind(event);
      if (kind == null) {
        merged.add(event);
        continue;
      }
      text.append(kind.text(event));
      if (i + 1 < events.size() && continuesRun(kind, event, events.get(i + 1))) {
        continue;
      }
      // A blank run says nothing, while a space chunk inside a run still joins the words around it.
      String runText = text.toString();
      if (!runText.isBlank()) {
        merged.add(kind.toTextEvent(event, runText));
      }
      text.setLength(0);
    }
    return merged.build();
  }

  /**
   * Whether {@code other} belongs to the {@code kind} run that {@code event} is in. An output run
   * is one agent's speech; an input run is the user's even when stored under different agents.
   */
  private boolean continuesRun(TranscriptionKind kind, Event event, Event other) {
    return transcriptionKind(other) == kind
        && (kind == TranscriptionKind.INPUT || event.author().equals(other.author()));
  }

  /**
   * The kind of transcription {@code event} is merged as, or null if it has visible content or no
   * transcription text.
   */
  private @Nullable TranscriptionKind transcriptionKind(Event event) {
    if (event.inputTranscription().isEmpty() && event.outputTranscription().isEmpty()) {
      return null;
    }
    if (hasVisibleContent(event)) {
      return null;
    }
    if (!TranscriptionKind.INPUT.text(event).isEmpty()) {
      return TranscriptionKind.INPUT;
    }
    if (!TranscriptionKind.OUTPUT.text(event).isEmpty()) {
      return TranscriptionKind.OUTPUT;
    }
    return null;
  }

  /** Which side of a live conversation a transcription records. */
  private enum TranscriptionKind {
    INPUT,
    OUTPUT;

    String text(Event event) {
      Optional<Transcription> transcription =
          switch (this) {
            case INPUT -> event.inputTranscription();
            case OUTPUT -> event.outputTranscription();
          };
      return transcription.flatMap(Transcription::text).orElse("");
    }

    /** The run's last {@code event}, carrying the run's {@code text} instead of a transcription. */
    Event toTextEvent(Event event, String text) {
      return switch (this) {
        // A live run stores the user's speech under the listening agent's name.
        case INPUT ->
            event.toBuilder()
                .author(Role.USER)
                .content(Content.builder().role(Role.USER).parts(Part.fromText(text)).build())
                .inputTranscription(null)
                .build();
        case OUTPUT ->
            event.toBuilder()
                .content(Content.builder().role("model").parts(Part.fromText(text)).build())
                .outputTranscription(null)
                .build();
      };
    }
  }

  /**
   * Returns whether a part is invisible for LLM context.
   *
   * <p>A part is invisible if:
   *
   * <ul>
   *   <li>It has no meaningful content (text, inline_data, file_data, function_call,
   *       function_response, tool_call, tool_response, executable_code, or code_execution_result)
   *       and no thought_signature, OR
   *   <li>It is marked as a thought AND does not contain function_call, function_response,
   *       tool_call, tool_response or thought_signature
   * </ul>
   *
   * <p>Function calls and responses are never invisible, even if marked as thought, because they
   * represent actions that need to be executed or results that need to be processed. Parts carrying
   * a thought signature, and server-side tool calls and their responses, are never invisible
   * either, because the caller is required to echo them back on the next request.
   *
   * @param part the part to check.
   * @return {@code true} if the part is invisible, {@code false} otherwise.
   */
  private boolean isPartInvisible(Part part) {
    if (part.functionCall().isPresent() || part.functionResponse().isPresent()) {
      return false;
    }

    // A thought signature is opaque state to hand back verbatim, and it routinely arrives on a part
    // with nothing else in it, so it has to be checked before the emptiness test below.
    if (part.thoughtSignature().map(signature -> signature.length > 0).orElse(false)) {
      return false;
    }

    // Server-side tool calls/responses must be echoed back to the model.
    if (part.toolCall().isPresent() || part.toolResponse().isPresent()) {
      return false;
    }

    return part.thought().orElse(false)
        || !(part.text().isPresent()
            || part.inlineData().isPresent()
            || part.fileData().isPresent()
            || part.codeExecutionResult().isPresent()
            || part.executableCode().isPresent());
  }

  /**
   * Filters events that are covered by compaction events by identifying compacted ranges and
   * filters out events that are covered by compaction summaries. Also filters out redundant
   * compaction events (i.e., those fully covered by a later compaction event).
   *
   * <p>Compaction events are inserted into the stream relative to the events they cover.
   * Specifically, a compaction event is placed immediately before the first retained event that
   * follows the compaction range (or at the end of the covered range if no events are retained).
   * This ensures a logical flow of "Summary of History" -> "Recent/Retained Events".
   *
   * <p><b>Case 1: Sliding Window + Retention</b>
   *
   * <p>Compaction events have some overlap but do not fully cover each other. Therefore, all
   * compaction events are preserved, as well as the final retained events.
   *
   * <pre>
   * [
   *   event_1(timestamp=1),
   *   event_2(timestamp=2),
   *   compaction_1(event_1, event_2, timestamp=3, content=summary_1_2, startTime=1, endTime=2),
   *   event_3(timestamp=4),
   *   compaction_2(event_2, event_3, timestamp=5, content=summary_2_3, startTime=2, endTime=4),
   *   event_4(timestamp=6)
   * ]
   * </pre>
   *
   * Will result in the following events output
   *
   * <pre>
   * [
   *   compaction_1,
   *   compaction_2
   *   event_4
   * ]
   * </pre>
   *
   * <p><b>Case 2: Rolling Summary + Retention</b>
   *
   * <p>The newer compaction event fully covers the older one. Therefore, the older compaction event
   * is removed, leaving only the latest summary and the final retained events.
   *
   * <pre>
   * [
   *   event_1(timestamp=1),
   *   event_2(timestamp=2),
   *   event_3(timestamp=3),
   *   event_4(timestamp=4),
   *   compaction_1(event_1, timestamp=5, content=summary_1, startTime=1, endTime=1),
   *   event_6(timestamp=6),
   *   event_7(timestamp=7),
   *   compaction_2(compaction_1, event_2, event_3, timestamp=8, content=summary_1_3, startTime=1, endTime=3),
   *   event_9(timestamp=9)
   * ]
   * </pre>
   *
   * Will result in the following events output
   *
   * <pre>
   * [
   *   compaction_2,
   *   event_4,
   *   event_6,
   *   event_7,
   *   event_9
   * ]
   * </pre>
   *
   * @param events the list of event to filter.
   * @param agentName the current agent, which authors each summary.
   * @return a new list with compaction applied.
   */
  private List<Event> processCompactionEvent(List<Event> events, String agentName) {
    // Step 1: Split events into compaction events and regular events.
    List<Event> compactionEvents = new ArrayList<>();
    List<Event> regularEvents = new ArrayList<>();
    for (Event event : events) {
      if (event.actions().compaction().isPresent()) {
        compactionEvents.add(event);
      } else {
        regularEvents.add(event);
      }
    }

    // Step 2: Remove redundant compaction events (overlapping ones).
    compactionEvents = removeOverlappingCompactions(compactionEvents);

    // Step 3: Merge regular events and compaction events based on timestamps.
    // We iterate backwards from the latest to the earliest event.
    List<Event> result = new ArrayList<>();
    int c = compactionEvents.size() - 1;
    int e = regularEvents.size() - 1;
    while (e >= 0 && c >= 0) {
      Event event = regularEvents.get(e);
      EventCompaction compaction = compactionEvents.get(c).actions().compaction().get();

      if (event.timestamp() >= compaction.startTimestamp()
          && event.timestamp() <= compaction.endTimestamp()) {
        // If the event is covered by compaction, skip it.
        e--;
      } else if (event.timestamp() > compaction.endTimestamp()) {
        // If the event is after compaction, keep it.
        result.add(event);
        e--;
      } else {
        // Otherwise the event is before the compaction, let's move to the next compaction event;
        result.add(createCompactionEvent(compactionEvents.get(c), agentName));
        c--;
      }
    }
    // Flush any remaining compactions.
    while (c >= 0) {
      result.add(createCompactionEvent(compactionEvents.get(c), agentName));
      c--;
    }
    // Flush any remaining regular events.
    while (e >= 0) {
      result.add(regularEvents.get(e));
      e--;
    }
    return Lists.reverse(result);
  }

  private static List<Event> removeOverlappingCompactions(List<Event> events) {
    List<Event> result = new ArrayList<>();
    // Iterate backwards to prioritize later compactions
    for (int i = events.size() - 1; i >= 0; i--) {
      Event current = events.get(i);
      EventCompaction c = current.actions().compaction().get();

      // Check if this compaction is covered by the last compaction we've already kept.
      boolean covered = false;
      if (!result.isEmpty()) {
        EventCompaction lastKept = Iterables.getLast(result).actions().compaction().get();
        covered =
            c.startTimestamp() >= lastKept.startTimestamp()
                && c.endTimestamp() <= lastKept.endTimestamp();
      }

      if (!covered) {
        result.add(current);
      }
    }
    return Lists.reverse(result);
  }

  private static Event createCompactionEvent(Event event, String agentName) {
    EventCompaction compaction = event.actions().compaction().get();
    return event.toBuilder()
        .timestamp(compaction.endTimestamp())
        // Authored by this agent, so convertForeignEvent leaves the summary alone.
        .author(agentName.isEmpty() ? "model" : agentName)
        .content(compaction.compactedContent())
        .build();
  }

  /**
   * Re-injects function-call events from {@code sourceEvents} when compaction summarized away a
   * call whose response arrived later. Restores the full call event to preserve first-part thought
   * signatures on parallel calls, along with the latest compacted response for each sibling call so
   * siblings do not appear pending. Resolves call ownership in {@code sourceEvents} order by event
   * identity so reused call IDs bind to the latest preceding call.
   */
  private static List<Event> recoverCompactedFunctionCalls(
      List<Event> events, List<Event> sourceEvents) {
    Set<Event> presentEvents = Sets.newIdentityHashSet();
    presentEvents.addAll(events);

    Map<String, Event> latestCallById = new HashMap<>();
    IdentityHashMap<Event, List<Event>> callsByResponse = new IdentityHashMap<>();
    IdentityHashMap<Event, Map<String, Event>> responseByCall = new IdentityHashMap<>();
    IdentityHashMap<Event, Set<String>> survivingResponses = new IdentityHashMap<>();

    for (Event event : sourceEvents) {
      for (FunctionCall functionCall : event.functionCalls()) {
        functionCall
            .id()
            .filter(id -> !id.isEmpty())
            .ifPresent(id -> latestCallById.put(id, event));
      }
      for (FunctionResponse functionResponse : event.functionResponses()) {
        String responseId = functionResponse.id().orElse("");
        Event callEvent = latestCallById.get(responseId);
        if (callEvent == null) {
          continue;
        }
        callsByResponse.computeIfAbsent(event, k -> new ArrayList<>()).add(callEvent);
        if (presentEvents.contains(event)) {
          survivingResponses.computeIfAbsent(callEvent, k -> new HashSet<>()).add(responseId);
        }
        // Keep the latest update for this call; equal timestamps retain source order.
        Map<String, Event> responsesForCall =
            responseByCall.computeIfAbsent(callEvent, k -> new HashMap<>());
        Event existing = responsesForCall.get(responseId);
        if (existing == null || event.timestamp() >= existing.timestamp()) {
          responsesForCall.put(responseId, event);
        }
      }
    }

    List<Event> result = new ArrayList<>();
    Set<Event> reinjectedCalls = Sets.newIdentityHashSet();
    Set<Event> reinjectedResponses = Sets.newIdentityHashSet();
    for (Event event : events) {
      for (Event callEvent : callsByResponse.getOrDefault(event, ImmutableList.of())) {
        if (presentEvents.contains(callEvent) || !reinjectedCalls.add(callEvent)) {
          continue;
        }
        result.add(callEvent);
        Set<String> survivingForCall =
            survivingResponses.getOrDefault(callEvent, ImmutableSet.of());
        Map<String, Event> responsesForCall =
            responseByCall.getOrDefault(callEvent, ImmutableMap.of());
        Set<Event> siblingResponsesToAdd = Sets.newIdentityHashSet();
        for (FunctionCall siblingCall : callEvent.functionCalls()) {
          String siblingId = siblingCall.id().orElse("");
          if (!siblingId.isEmpty() && !survivingForCall.contains(siblingId)) {
            Event siblingResponse = responsesForCall.get(siblingId);
            if (siblingResponse != null && reinjectedResponses.add(siblingResponse)) {
              siblingResponsesToAdd.add(siblingResponse);
            }
          }
        }
        for (Event sourceEvent : sourceEvents) {
          if (siblingResponsesToAdd.contains(sourceEvent)) {
            result.add(sourceEvent);
          }
        }
      }
      result.add(event);
    }
    return result;
  }

  /** The non-empty IDs of {@code event}'s function calls. */
  private static ImmutableList<String> callIds(Event event) {
    return event.functionCalls().stream()
        .flatMap(call -> call.id().stream())
        .filter(id -> !id.isEmpty())
        .collect(toImmutableList());
  }

  /** Whether {@code event} has a function response whose ID is in {@code callIds}. */
  private static boolean respondsToAny(Event event, Set<String> callIds) {
    return event.functionResponses().stream()
        .anyMatch(response -> response.id().map(callIds::contains).orElse(false));
  }

  /** Whether the event is a reply from another agent. */
  private static boolean isOtherAgentReply(String agentName, Event event) {
    return !agentName.isEmpty()
        && !event.author().equals(agentName)
        && !event.author().equals(Role.USER);
  }

  /**
   * Converts an {@code event} authored by another agent to a 'contextual-only' event.
   *
   * <p>Returns {@code null} when nothing but the preamble survives the conversion, so the caller
   * drops the event instead of sending a preamble with no context after it.
   *
   * <p>The relayed text is attacker-reachable: whoever talks to the other agent steers what it
   * says, and its tool results carry whatever the tool read. Each relayed text payload is therefore
   * fenced (see {@link Fencing}), and the leading part states that fenced content is data, so a
   * payload has to be believed rather than merely obeyed.
   */
  private static @Nullable Event convertForeignEvent(Event event) {
    if (event.content().isEmpty()
        || event.content().get().parts().isEmpty()
        || event.content().get().parts().get().isEmpty()) {
      return event;
    }

    List<Part> parts = new ArrayList<>();
    parts.add(Part.fromText(Fencing.OTHER_AGENT_CONTEXT_PREAMBLE));

    String originalAuthor = event.author();

    for (Part part : event.content().get().parts().get()) {
      // Thoughts belong to the agent that produced them and are never narrated, whatever else the
      // part carries. ADK Python and ADK Kotlin both skip them before the branches below.
      if (part.thought().orElse(false)) {
        continue;
      }
      // Blank text is not narrated: such a part is a signature carrier, and a bare "said:" would
      // both pollute the prompt and keep the event alive on nothing.
      if (part.text().map(text -> !text.isBlank()).orElse(false)) {
        parts.add(
            Part.fromText(
                String.format(
                    "[%s] said:\n%s", originalAuthor, Fencing.quoteUntrusted(part.text().get()))));
      } else if (part.functionCall().isPresent()) {
        FunctionCall functionCall = part.functionCall().get();
        // The tool name is model-chosen too, so it is elided but left unfenced: it reads as
        // part of the sentence and a fence there would obscure which tool ran.
        parts.add(
            Part.fromText(
                String.format(
                    "[%s] called tool `%s` with parameters:\n%s",
                    originalAuthor,
                    Fencing.elideQuoteMarkers(functionCall.name().orElse("unknown_tool")),
                    Fencing.quoteUntrusted(
                        functionCall.args().map(Contents::convertMapToJson).orElse("{}")))));
      } else if (part.functionResponse().isPresent()) {
        FunctionResponse functionResponse = part.functionResponse().get();
        parts.add(
            Part.fromText(
                String.format(
                    "[%s] `%s` tool returned result:\n%s",
                    originalAuthor,
                    Fencing.elideQuoteMarkers(functionResponse.name().orElse("unknown_tool")),
                    Fencing.quoteUntrusted(
                        functionResponse
                            .response()
                            .map(Contents::convertMapToJson)
                            .orElse("{}")))));
      } else if (part.inlineData().isPresent()
          || part.fileData().isPresent()
          || part.executableCode().isPresent()
          || part.codeExecutionResult().isPresent()) {
        parts.add(part);
      }
      // Anything else - a bare signature, a server-side call - belongs to the model instance that
      // produced it, so claiming it for another agent would be wrong.
    }

    if (parts.size() == 1) {
      return null;
    }

    Content content = Content.builder().role(Role.USER).parts(parts).build();
    return event.toBuilder().author(Role.USER).content(content).build();
  }

  private static String convertMapToJson(Map<String, Object> struct) {
    try {
      return JsonBaseModel.getMapper().writeValueAsString(struct);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Failed to serialize the object to JSON.", e);
    }
  }

  private static boolean isEventBelongsToBranch(@Nullable String invocationBranch, Event event) {
    @Nullable String eventBranch = event.branch().orElse(null);

    // Branches are dot-joined agent names, so a raw prefix match would make "root.agent_10" belong
    // to the branch "root.agent_1". Require either an exact match, or a prefix that ends on a
    // segment boundary.
    return Strings.isNullOrEmpty(invocationBranch)
        || Strings.isNullOrEmpty(eventBranch)
        || invocationBranch.equals(eventBranch)
        || invocationBranch.startsWith(eventBranch + ".");
  }

  /**
   * Rearranges the events for the latest function response. If the latest function response is for
   * an async function call, all events between the initial function call and the latest function
   * response will be removed. With {@code keepEarlierAnswers}, an event that only answers earlier
   * calls stays.
   *
   * @param events The list of events.
   * @return A new list of events with the appropriate rearrangement.
   */
  private static List<Event> rearrangeEventsForLatestFunctionResponse(
      List<Event> events, boolean keepEarlierAnswers) {
    if (events.size() < 2) {
      // No need to process, since there is no function_call.
      return events;
    }

    if (events.isEmpty() || Iterables.getLast(events).functionResponses().isEmpty()) {
      // No need to process if the list is empty or the last event is not a function response
      return events;
    }

    Event latestEvent = Iterables.getLast(events);
    // Extract function response IDs from the latest event
    Set<String> functionResponseIds = new HashSet<>();
    latestEvent
        .content()
        .flatMap(Content::parts)
        .ifPresent(
            parts -> {
              for (Part part : parts) {
                part.functionResponse()
                    .flatMap(FunctionResponse::id)
                    .ifPresent(functionResponseIds::add);
              }
            });

    if (functionResponseIds.isEmpty()) {
      return events;
    }

    // Check if the second to last event contains the corresponding function call
    if (events.size() >= 2) {
      Event penultimateEvent = events.get(events.size() - 2);
      boolean matchFound =
          penultimateEvent
              .content()
              .flatMap(Content::parts)
              .map(
                  parts -> {
                    for (Part part : parts) {
                      if (part.functionCall()
                          .flatMap(FunctionCall::id)
                          .map(functionResponseIds::contains)
                          .orElse(false)) {
                        return true; // Found a matching function call ID
                      }
                    }
                    return false;
                  })
              .orElse(false);
      if (matchFound) {
        // The latest function response is already matched with the immediately preceding event
        return events;
      }
    }

    // Look for the corresponding function call event by iterating backwards
    int functionCallEventIndex = -1;
    for (int i = events.size() - 3; i >= 0; i--) { // Start from third-to-last
      Event event = events.get(i);
      Optional<List<Part>> partsOptional = event.content().flatMap(Content::parts);
      if (partsOptional.isPresent()) {
        List<Part> parts = partsOptional.get();
        for (Part part : parts) {
          Optional<String> callIdOpt = part.functionCall().flatMap(FunctionCall::id);
          if (callIdOpt.isPresent() && functionResponseIds.contains(callIdOpt.get())) {
            functionCallEventIndex = i;
            // Add all function call IDs from this event to the set
            parts.forEach(
                p ->
                    p.functionCall().flatMap(FunctionCall::id).ifPresent(functionResponseIds::add));
            break; // Found the matching event
          }
        }
      }
      if (functionCallEventIndex != -1) {
        break; // Exit outer loop once found
      }
    }

    if (functionCallEventIndex == -1) {
      if (!functionResponseIds.isEmpty()) {
        throw new IllegalStateException(
            "No function call event found for function response IDs: " + functionResponseIds);
      } else {
        return events; // No IDs to match, no rearrangement based on this logic.
      }
    }

    List<Event> resultEvents = new ArrayList<>(events.subList(0, functionCallEventIndex + 1));
    if (keepEarlierAnswers) {
      // An answer to an earlier call that came in meanwhile stays for the async step to pair.
      Set<String> earlierCallIds = new HashSet<>();
      events
          .subList(0, functionCallEventIndex)
          .forEach(event -> earlierCallIds.addAll(callIds(event)));
      for (Event event : events.subList(functionCallEventIndex + 1, events.size() - 1)) {
        // A call made later with a reused ID is the one its answer belongs to.
        earlierCallIds.removeAll(callIds(event));
        ImmutableList<FunctionResponse> responses = event.functionResponses();
        if (!responses.isEmpty()
            && responses.stream()
                .allMatch(r -> r.id().filter(earlierCallIds::contains).isPresent())) {
          resultEvents.add(event);
        }
      }
    }

    // Collect all function response events between the call and the latest response
    List<Event> functionResponseEventsToMerge = new ArrayList<>();
    for (int i = functionCallEventIndex + 1; i < events.size() - 1; i++) {
      Event intermediateEvent = events.get(i);
      boolean hasMatchingResponse =
          intermediateEvent
              .content()
              .flatMap(Content::parts)
              .map(
                  parts -> {
                    for (Part part : parts) {
                      if (part.functionResponse()
                          .flatMap(FunctionResponse::id)
                          .map(functionResponseIds::contains)
                          .orElse(false)) {
                        return true;
                      }
                    }
                    return false;
                  })
              .orElse(false);
      if (hasMatchingResponse) {
        functionResponseEventsToMerge.add(intermediateEvent);
      }
    }
    functionResponseEventsToMerge.add(latestEvent);

    if (!functionResponseEventsToMerge.isEmpty()) {
      resultEvents.add(mergeFunctionResponseEvents(functionResponseEventsToMerge));
    }

    return resultEvents;
  }

  @VisibleForTesting
  static List<Event> rearrangeEventsForAsyncFunctionResponsesInHistory(
      List<Event> events, boolean groupFunctionResponses) {
    if (isAlreadyArranged(events, groupFunctionResponses)) {
      return events;
    }
    return rearrangeEventsForAsyncFunctionResponsesInHistoryFull(events, groupFunctionResponses);
  }

  @VisibleForTesting
  static List<Event> rearrangeEventsForAsyncFunctionResponsesInHistoryFull(
      List<Event> events, boolean groupFunctionResponses) {
    // Pair each response with the latest preceding call of that ID, keeping the last update.
    Map<String, List<Integer>> callEventIndicesById = new HashMap<>();
    for (int i = 0; i < events.size(); i++) {
      Event event = events.get(i);
      if (!event.functionResponses().isEmpty()) {
        continue;
      }
      for (FunctionCall call : event.functionCalls()) {
        final int callIndex = i;
        call.id()
            .ifPresent(
                id ->
                    callEventIndicesById
                        .computeIfAbsent(id, k -> new ArrayList<>())
                        .add(callIndex));
      }
    }

    Map<Integer, Map<String, Integer>> responseEventIndexByCall = new HashMap<>();
    for (int i = 0; i < events.size(); i++) {
      final int responseIndex = i;
      Event event = events.get(responseIndex);
      for (FunctionResponse response : event.functionResponses()) {
        response
            .id()
            .ifPresent(
                functionCallId -> {
                  List<Integer> callIndices = callEventIndicesById.get(functionCallId);
                  if (callIndices == null || callIndices.isEmpty()) {
                    return;
                  }
                  int owningCallIndex = callIndices.get(0);
                  for (int callIdx : callIndices) {
                    if (callIdx < responseIndex) {
                      owningCallIndex = callIdx;
                    } else {
                      break;
                    }
                  }
                  responseEventIndexByCall
                      .computeIfAbsent(owningCallIndex, k -> new HashMap<>())
                      .put(functionCallId, responseIndex);
                });
      }
    }

    List<Event> resultEvents = new ArrayList<>();
    // Keep track of response events already added to avoid duplicates when merging
    Set<Integer> processedResponseIndices = new HashSet<>();
    // Buffers function responses so they can be emitted after their function calls (see below).
    List<Event> responseEventsBuffer = new ArrayList<>();

    // When opted in (RunConfig.groupFunctionResponsesInHistory), all function calls are grouped
    // first and only then all function responses (FC1, FC2, FR1, FR2); otherwise responses stay
    // paired with their call (FC1, FR1, FC2, FR2). Some model checkpoints require the grouped form.
    boolean shouldBufferResponseEvents = groupFunctionResponses;

    for (int i = 0; i < events.size(); i++) {
      Event event = events.get(i);

      if (!event.functionResponses().isEmpty()) {
        continue;
      }

      Optional<List<Part>> partsOptional = event.content().flatMap(Content::parts);
      boolean hasFunctionCalls =
          partsOptional
              .map(parts -> parts.stream().anyMatch(p -> p.functionCall().isPresent()))
              .orElse(false);

      if (hasFunctionCalls) {
        Map<String, Integer> responsesForCall =
            responseEventIndexByCall.getOrDefault(i, ImmutableMap.of());
        Set<Integer> responseEventIndices = new HashSet<>();
        // Iterate through parts again to get function call IDs
        partsOptional
            .get()
            .forEach(
                part ->
                    part.functionCall()
                        .ifPresent(
                            call ->
                                call.id()
                                    .ifPresent(
                                        functionCallId -> {
                                          Integer responseEventIndex =
                                              responsesForCall.get(functionCallId);
                                          if (responseEventIndex != null) {
                                            responseEventIndices.add(responseEventIndex);
                                          }
                                        })));

        resultEvents.add(event); // Add the function call event

        if (!responseEventIndices.isEmpty()) {
          List<Event> responseEventsToAdd = new ArrayList<>();
          List<Integer> sortedIndices = new ArrayList<>(responseEventIndices);
          Collections.sort(sortedIndices); // Process in chronological order

          for (int index : sortedIndices) {
            if (processedResponseIndices.add(index)) { // Add index and check if it was newly added
              responseEventsBuffer.add(events.get(index));
              responseEventsToAdd.add(events.get(index));
            }
          }

          // When grouping is enabled the responses stay buffered and are flushed together after the
          // run of function calls; otherwise they are emitted immediately, paired with their call.
          if (!shouldBufferResponseEvents) {
            if (responseEventsToAdd.size() == 1) {
              resultEvents.add(responseEventsToAdd.get(0));
            } else if (responseEventsToAdd.size() > 1) {
              resultEvents.add(mergeFunctionResponseEvents(responseEventsToAdd));
            }
          }
        }
      } else {
        // Flush buffered function responses before the next non-function-call event so that the
        // grouped calls are immediately followed by their grouped responses.
        if (shouldBufferResponseEvents) {
          flushResponseEventsBuffer(responseEventsBuffer, resultEvents);
        }
        resultEvents.add(event);
      }
    }

    // Flush any function responses buffered after the last function call.
    if (shouldBufferResponseEvents) {
      flushResponseEventsBuffer(responseEventsBuffer, resultEvents);
    }

    return resultEvents;
  }

  /** Returns true only when the full rearrangement pass would return {@code events} unchanged. */
  @VisibleForTesting
  static boolean isAlreadyArranged(List<Event> events, boolean groupFunctionResponses) {
    boolean prevHadResponses = false;
    for (int i = 0; i < events.size(); i++) {
      ImmutableList<FunctionResponse> responses = events.get(i).functionResponses();
      if (responses.isEmpty()) {
        prevHadResponses = false;
        continue;
      }
      if (i == 0 || prevHadResponses) {
        return false;
      }
      ImmutableList<FunctionCall> prevCalls = events.get(i - 1).functionCalls();
      for (FunctionResponse response : responses) {
        String id = response.id().orElse(null);
        if (id == null || !hasCallId(prevCalls, id)) {
          return false;
        }
      }
      if (groupFunctionResponses
          && i + 1 < events.size()
          && !events.get(i + 1).functionCalls().isEmpty()) {
        return false;
      }
      prevHadResponses = true;
    }
    return true;
  }

  private static boolean hasCallId(List<FunctionCall> calls, String id) {
    for (FunctionCall call : calls) {
      if (id.equals(call.id().orElse(null))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Flushes buffered function response events into {@code resultEvents}, merging them into a single
   * event when there is more than one. Used to group function responses after their function calls
   * for models that require it (Gemini 3).
   */
  private static void flushResponseEventsBuffer(
      List<Event> responseEventsBuffer, List<Event> resultEvents) {
    if (responseEventsBuffer.isEmpty()) {
      return;
    }
    if (responseEventsBuffer.size() == 1) {
      resultEvents.add(responseEventsBuffer.get(0));
    } else {
      resultEvents.add(mergeFunctionResponseEvents(responseEventsBuffer));
    }
    responseEventsBuffer.clear();
  }

  /**
   * Merges a list of function response events into one event.
   *
   * <p>The key goal is to ensure: 1. functionCall and functionResponse are always of the same
   * number. 2. The functionCall and functionResponse are consecutively in the content.
   *
   * @param functionResponseEvents A list of function response events. NOTE: functionResponseEvents
   *     must fulfill these requirements: 1. The list is in increasing order of timestamp; 2. the
   *     first event is the initial function response event; 3. all later events should contain at
   *     least one function response part that related to the function call event. Caveat: This
   *     implementation doesn't support when a parallel function call event contains async function
   *     call of the same name.
   * @return A merged event, that is 1. All later function_response will replace function response
   *     part in the initial function response event. 2. All non-function response parts will be
   *     appended to the part list of the initial function response event.
   */
  private static Event mergeFunctionResponseEvents(List<Event> functionResponseEvents) {
    checkArgument(
        !functionResponseEvents.isEmpty(), "At least one functionResponse event is required.");
    if (functionResponseEvents.size() == 1) {
      return functionResponseEvents.get(0);
    }

    Event baseEvent = functionResponseEvents.get(0);
    Content baseContent =
        baseEvent
            .content()
            .orElseThrow(() -> new IllegalArgumentException("Base event must have content."));
    List<Part> baseParts =
        baseContent
            .parts()
            .orElseThrow(() -> new IllegalArgumentException("Base event content must have parts."));

    checkArgument(
        !baseParts.isEmpty(),
        "There should be at least one functionResponse part in the base event.");
    List<Part> partsInMergedEvent = new ArrayList<>(baseParts);

    Map<String, Integer> partIndicesInMergedEvent = new HashMap<>();
    for (int i = 0; i < partsInMergedEvent.size(); i++) {
      final int index = i;
      Part part = partsInMergedEvent.get(i);
      if (part.functionResponse().isPresent()) {
        part.functionResponse()
            .get()
            .id()
            .ifPresent(functionCallId -> partIndicesInMergedEvent.put(functionCallId, index));
      }
    }

    for (Event event : functionResponseEvents.subList(1, functionResponseEvents.size())) {
      if (!hasContentWithNonEmptyParts(event)) {
        continue;
      }

      for (Part part : event.content().get().parts().get()) {
        if (part.functionResponse().isPresent()) {
          Optional<String> functionCallIdOpt = part.functionResponse().get().id();
          if (functionCallIdOpt.isPresent()) {
            String functionCallId = functionCallIdOpt.get();
            if (partIndicesInMergedEvent.containsKey(functionCallId)) {
              partsInMergedEvent.set(partIndicesInMergedEvent.get(functionCallId), part);
            } else {
              partsInMergedEvent.add(part);
              partIndicesInMergedEvent.put(functionCallId, partsInMergedEvent.size() - 1);
            }
          } else {
            partsInMergedEvent.add(part);
          }
        } else {
          partsInMergedEvent.add(part);
        }
      }
    }

    return baseEvent.toBuilder()
        .content(Content.builder().role(baseContent.role().get()).parts(partsInMergedEvent).build())
        .build();
  }

  private static boolean hasContentWithNonEmptyParts(Event event) {
    return event
        .content() // Optional<Content>
        .flatMap(Content::parts) // Optional<List<Part>>
        .map(list -> !list.isEmpty()) // Optional<Boolean>
        .orElse(false);
  }

  /** Checks if the event is a request confirmation event. */
  private static boolean isRequestConfirmationEvent(Event event) {
    for (Part part : event.content().flatMap(Content::parts).orElse(ImmutableList.of())) {
      if (Objects.equals(
              part.functionCall().flatMap(FunctionCall::name).orElse(null),
              Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
          || Objects.equals(
              part.functionResponse().flatMap(FunctionResponse::name).orElse(null),
              Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)) {
        return true;
      }
    }
    return false;
  }
}
