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

import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.google.adk.JsonBaseModel;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Context;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.Role;
import com.google.adk.events.Event;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Schema;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Rebuilds the progress of workflow nodes from the session events of their invocation, and decides
 * how a node that already ran in an earlier turn resumes. {@link #scan} folds the event log into
 * {@link RecoveredNode}s; when a workflow or {@link Context#runNode} reaches a node, {@link
 * #intercept} decides whether it runs again or replays its earlier result through {@link
 * #replayContext}.
 */
final class ResumeScan {

  private static final String RESULT_KEY = "result";
  private static final ImmutableSet<String> MESSAGE_KEYS = ImmutableSet.of("role", "parts");

  private ResumeScan() {}

  /**
   * Reconstructs the direct children of the node at {@code basePath} from the session events of the
   * invocation of {@code context}, as {@link #scan(List, String, String)} does.
   */
  static ImmutableMap<String, RecoveredNode> scan(InvocationContext context, String basePath) {
    return scan(
        context.session().immutableEvents(),
        basePath,
        context.invocationId(),
        context.agent().rootAgent());
  }

  /**
   * Reconstructs the direct children of the node at {@code basePath} from the final events of
   * {@code invocationId} in one forward pass, keyed by their {@code name@runId} segment. An empty
   * base path reconstructs root nodes. A user event answers an interrupt, or, as a plain reply in a
   * task's scope, starts a new turn for the node running that task; any other event reports the
   * progress of the node that emitted it.
   */
  static ImmutableMap<String, RecoveredNode> scan(
      List<Event> events, String basePath, String invocationId) {
    return scan(events, basePath, invocationId, /* rootAgent= */ null);
  }

  /** As above; events of agents in {@code rootAgent}'s tree tell a node's own transfer apart. */
  private static ImmutableMap<String, RecoveredNode> scan(
      List<Event> events, String basePath, String invocationId, @Nullable BaseAgent rootAgent) {
    Reconstruction reconstruction = new Reconstruction(basePath, rootAgent);
    for (Event event : events) {
      if (!invocationId.equals(event.invocationId()) || event.partial().orElse(false)) {
        continue;
      }
      if (Objects.equals(event.author(), Role.USER)) {
        reconstruction.recordAnswers(event);
        reconstruction.recordReply(event);
      } else {
        reconstruction.recordNodeEvent(event);
      }
    }
    return ImmutableMap.copyOf(reconstruction.recovered);
  }

  /**
   * Returns the IDs in {@code ownCalls} that {@code event}'s function responses answer. A response
   * that asks to confirm its call leaves the call open for the confirmed run.
   */
  static ImmutableSet<String> answersToOwnCalls(Event event, Set<String> ownCalls) {
    return event.functionResponses().stream()
        .flatMap(response -> response.id().stream())
        .filter(ownCalls::contains)
        .filter(id -> !event.actions().requestedToolConfirmations().containsKey(id))
        .collect(toImmutableSet());
  }

  /**
   * Decides whether {@code node} runs again or replays its result from {@code recovered}. A node
   * with nothing recovered runs, and so does a workflow, which replays its own children. Otherwise
   * the first of these rules that applies decides:
   *
   * <ol>
   *   <li>A node with unanswered interrupts waits on them, unless it reruns on resume and has
   *       answers or a reply to one of its tasks: then it replays a handoff whose target alone
   *       still waits, and reruns otherwise, without waiting on a call its own tool answered. An
   *       agent left with no open call that ran since its last answer or reply goes on to the rules
   *       below instead.
   *   <li>A node that failed, in {@code recovered} or {@code failedThisTurn}, reruns.
   *   <li>A recorded output or route replays, and so does a recorded transfer, unless the node is
   *       single-turn or got a reply to one of its tasks after handing off inline.
   *   <li>A node {@code canceledMidRun} in this turn reruns.
   *   <li>An answered node that does not rerun on resume completes with its answers.
   *   <li>An {@link LlmAgent} that waits for an output and finished its turn stays done until an
   *       answer to its calls or a user reply meant for it or one of its tasks.
   *   <li>A {@code dynamic} node that waits for an output reruns.
   *   <li>A node that waits for an output or reruns on resume reruns unless it finished since its
   *       last answer or reply.
   *   <li>Any other node reruns when it is {@code dynamic}.
   * </ol>
   */
  static Interception intercept(
      Node node,
      @Nullable RecoveredNode recovered,
      boolean dynamic,
      boolean canceledMidRun,
      boolean failedThisTurn) {
    return intercept(node, recovered, dynamic, canceledMidRun, failedThisTurn, /* context= */ null);
  }

  /**
   * As above, where {@code node} runs in {@code context}, which may put its agent tree on nodes.
   */
  static Interception intercept(
      Node node,
      @Nullable RecoveredNode recovered,
      boolean dynamic,
      boolean canceledMidRun,
      boolean failedThisTurn,
      @Nullable InvocationContext context) {
    if (recovered == null) {
      return Interception.run(ImmutableMap.of());
    }
    Map<String, @Nullable Object> resolved = copyOf(recovered.resolvedResponses);
    if (node instanceof Workflow) {
      // A workflow replays its own children, so it always runs.
      return Interception.run(resolved);
    }
    // An agent in a mode tree or under a chat agent, such as a sequence, goes on after an answer.
    boolean handsOff = TransferTarget.handsOff(node, context);
    boolean rerunOnResume = node.rerunOnResume() || handsOff;
    // A single-turn agent ran its target itself, so it runs again to resume into that target.
    String transfer =
        node instanceof BaseAgent agent && TransferTarget.runsTargetInline(agent, context)
            ? null
            : recovered.transferToAgent;
    String branch = recovered.branch;
    ImmutableSet<String> unresolved = recovered.unresolved();

    if (!unresolved.isEmpty()) {
      // A reply to a task the node delegated reruns the node, so the task gets the reply; a
      // message in the node's own scope waits for its open calls, as in Kotlin.
      boolean progressed = !resolved.isEmpty() || recovered.repliedToNestedTask;
      if (rerunOnResume && progressed) {
        // As in Kotlin, a handoff whose target alone still waits replays, so the target resumes.
        if (transfer != null
            && handsOff
            && Collections.disjoint(unresolved, recovered.directInterruptIds)) {
          return Interception.replay(/* output= */ null, /* route= */ null, branch, transfer);
        }
        // A call the node's own tool answered is not open, as in Python's workflow rerun.
        ImmutableSet<String> open =
            Sets.difference(unresolved, recovered.answeredByNodeIds).immutableCopy();
        // An agent with no call open that ran since its answers goes on to the rules below.
        if (!open.isEmpty() || !recovered.ranSinceAnswers || !(node instanceof BaseAgent)) {
          // Agents wait on open calls; other nodes may proceed without them, as in Kotlin.
          return node instanceof BaseAgent
              ? Interception.run(
                  resolved,
                  open,
                  Sets.intersection(open, recovered.directInterruptIds).immutableCopy())
              : Interception.run(resolved);
        }
      } else {
        return Interception.waitOn(branch, unresolved, transfer);
      }
    }
    // A node that takes on a child's failure leaves no error event, so this turn records it.
    if (recovered.failed || failedThisTurn) {
      return Interception.run(resolved);
    }
    Object output = recovered.output;
    // A reply reruns a node that handed off inline; a handoff the workflow follows replays.
    boolean replaysTransfer = transfer != null && (!recovered.repliedTo || handsOff);
    if (output != null || recovered.route != null || replaysTransfer) {
      return Interception.replay(
          recovered.outputFromContent && output instanceof Content content
              ? processRehydratedOutput(node, content, recovered.outputDelegated)
              : output,
          recovered.route,
          branch,
          transfer);
    }
    // A node canceled mid-run in this turn left progress events but no result.
    if (canceledMidRun) {
      return Interception.run(resolved);
    }
    if (!recovered.interruptIds.isEmpty() && !rerunOnResume) {
      Object answers = resolved.size() == 1 ? resolved.values().iterator().next() : resolved;
      return Interception.replay(answers, /* route= */ null, branch, /* transferToAgent= */ null);
    }
    // An agent node that already replied in this invocation waits for the next turn, so a sibling's
    // resume does not call its model again.
    if (node instanceof LlmAgent && node.waitForOutput() && recovered.finishedAfterResume) {
      return Interception.replay(
          /* output= */ null, /* route= */ null, branch, /* transferToAgent= */ null);
    }
    // A dynamic node waiting for output reruns (as in Python): a canceled run looks finished.
    boolean shouldRun =
        (node.waitForOutput() && dynamic)
            || ((node.waitForOutput() || rerunOnResume) ? !recovered.finishedAfterResume : dynamic);
    return shouldRun
        ? Interception.run(resolved)
        : Interception.replay(
            /* output= */ null, /* route= */ null, branch, /* transferToAgent= */ null);
  }

  /**
   * Returns the context that {@code node} would have finished with, carrying the replayed result of
   * {@code interception} without running the node. The node replays on the branch it recorded, or
   * else on the branch of {@code scheduled}, and in the scope it recorded, if any.
   */
  static Context replayContext(
      Context parent,
      InvocationContext scheduled,
      Node node,
      String runId,
      boolean useAsOutput,
      @Nullable RecoveredNode recovered,
      Interception interception) {
    InvocationContext invocationContext =
        interception.branch() == null
            ? scheduled
            : scheduled.toBuilder().branch(interception.branch()).build();
    Context context =
        new Context(
            invocationContext,
            NodeExecutionState.builder()
                .node(node)
                .eventSink(parent.requireNodeState().eventSink())
                .parent(parent)
                .runId(runId)
                .useAsOutput(useAsOutput)
                .isolationScope(recovered == null ? null : recovered.isolationScope)
                .build());
    interception.replayOn(context);
    return context;
  }

  /**
   * Returns the output of a node whose content was its output: the content itself when the node has
   * no output schema, is not an {@link LlmAgent} and gave the message itself rather than through a
   * {@code delegated} child. Otherwise it is the content's text, read as JSON when the schema does
   * not accept a string, or as the enum value it quotes, and blank text is no output.
   *
   * @throws IllegalArgumentException if the schema needs JSON and the text is not JSON
   */
  static @Nullable Object processRehydratedOutput(Node node, Content content, boolean delegated) {
    Optional<Schema> schema = node.outputSchema();
    // An LlmAgent's output is its text, not the message, and a delegate may be an LlmAgent.
    if (schema.isEmpty() && !delegated && !(node instanceof LlmAgent)) {
      return content;
    }
    String text = MessageReader.textOf(content).trim();
    if (text.isEmpty()) {
      return null;
    }
    if (schema.isEmpty()) {
      return text;
    }
    // Model text is raw rather than JSON-quoted, so it stays text when the schema accepts strings,
    // unless it quotes one of the schema's enum values.
    if (MessageReader.acceptsString(schema.get())) {
      return MessageReader.enumValueOrText(schema.get(), text);
    }
    Object value = MessageReader.readJson(text);
    if (value == MessageReader.NOT_JSON) {
      throw new IllegalArgumentException(
          "Validation failed for rehydrated output against schema: value is not valid JSON.");
    }
    return value;
  }

  /**
   * Unwraps the answer {@code response} to interrupt {@code interruptId} and, given a {@code
   * schema}, returns it converted to the schema's types in the form a stored session reads back. A
   * {@code {"result": value}} envelope is unwrapped, and a string value inside it is read as JSON
   * unless {@code schema} accepts a string (where a JSON-quoted enum value still reads as the
   * value). An undeclared key is kept, except in the answer to a tool confirmation request, whose
   * schema is closed.
   *
   * @throws IllegalArgumentException if the answer does not match {@code schema}, or a confirmation
   *     answer has an undeclared key
   */
  static @Nullable Object validateAnswer(
      @Nullable Schema schema, @Nullable Object response, String interruptId) {
    Object answer = unwrapAnswer(schema, response);
    if (schema == null) {
      return answer;
    }
    boolean closed = interruptId.startsWith(ToolConfirmations.INTERRUPT_ID_PREFIX);
    try {
      return SchemaValues.check(answer, schema, "answer", closed);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "Validation failed for interrupt " + interruptId + ": " + e.getMessage(), e);
    }
  }

  private static @Nullable Object unwrapAnswer(@Nullable Schema schema, @Nullable Object response) {
    if (!(response instanceof Map<?, ?> map) || map.size() != 1 || !map.containsKey(RESULT_KEY)) {
      return response;
    }
    Object value = map.get(RESULT_KEY);
    if (!(value instanceof String text)) {
      return value;
    }
    if (schema != null && MessageReader.acceptsString(schema)) {
      return MessageReader.enumValueOrText(schema, text);
    }
    return MessageReader.jsonOrText(text);
  }

  /** Reads the response schema that an {@value RequestInput#FUNCTION_CALL_NAME} call carried. */
  private static @Nullable Schema readSchema(@Nullable Object value) {
    try {
      return JsonBaseModel.getMapper().convertValue(value, Schema.class);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static Map<String, @Nullable Object> copyOf(Map<String, @Nullable Object> map) {
    return Collections.unmodifiableMap(new LinkedHashMap<>(map));
  }

  /**
   * The execution state of a node reconstructed from an earlier turn of its invocation. Only the
   * scan that creates it updates it.
   */
  static final class RecoveredNode {
    @Nullable Object output;

    /** Whether {@link #output} is a message read from an event's content, not its output field. */
    boolean outputFromContent;

    /** Whether {@link #output} came from a descendant that delegated it to this node. */
    boolean outputDelegated;

    boolean failed;
    @Nullable ImmutableList<Route> route;
    @Nullable String branch;
    @Nullable String transferToAgent;

    /** The non-empty scope the node ran in, kept on a rerun as Python does, or null for none. */
    @Nullable String isolationScope;

    /** The scopes of the node's own events and its descendants', so a reply finds its node. */
    final Set<String> taskScopes = new HashSet<>();

    /**
     * The scopes of descendants' events, which may include the node's own scope through a
     * single-turn helper that shares it.
     */
    final Set<String> nestedTaskScopes = new HashSet<>();

    /**
     * Whether {@link #repliedTo} came from a reply in one of {@link #nestedTaskScopes} other than
     * the node's own scope, so a task the node delegated owns it.
     */
    boolean repliedToNestedTask;

    /**
     * Whether a plain reply in one of {@link #taskScopes} came after the latest event of the node
     * or its descendants.
     */
    boolean repliedTo;

    final Set<String> interruptIds = new LinkedHashSet<>();

    /** The interrupts that the node raised itself, not a descendant. */
    final Set<String> directInterruptIds = new HashSet<>();

    /** The node's own calls that its events answered, as a long-running tool that returned. */
    final Set<String> answeredByNodeIds = new HashSet<>();

    final Map<String, @Nullable Object> resolvedResponses = new LinkedHashMap<>();

    /** Whether the node's last direct event, since its last answer or reply, shows it finished. */
    boolean finishedAfterResume;

    /** Whether the node emitted an event of its own since its last answer or reply, if any. */
    boolean ranSinceAnswers = true;

    /** Returns the IDs of the interrupts the node raised that are not answered yet. */
    ImmutableSet<String> unresolved() {
      return Sets.difference(interruptIds, resolvedResponses.keySet()).immutableCopy();
    }

    /** Records {@code answer}; what the node emitted before it asked is not its result. */
    void recordAnswer(String interruptId, @Nullable Object answer) {
      output = null;
      finishedAfterResume = false;
      ranSinceAnswers = false;
      resolvedResponses.put(interruptId, answer);
    }
  }

  /**
   * How a node that already ran resumes: whether it runs again with {@code resumeInputs}, keyed by
   * interrupt ID, or replays its result on {@code branch}, where null keeps its scheduled branch.
   * When a node reruns, it keeps waiting on {@code interrupts} if it ends without a result, except
   * the ones in {@code directInterrupts}, its own calls, that the rerun answers itself.
   */
  record Interception(
      boolean shouldRun,
      @Nullable Object output,
      @Nullable ImmutableList<Route> route,
      @Nullable String branch,
      ImmutableSet<String> interrupts,
      ImmutableSet<String> directInterrupts,
      Map<String, @Nullable Object> resumeInputs,
      @Nullable String transferToAgent) {

    /** The node runs again and reads {@code resumeInputs}. */
    static Interception run(Map<String, @Nullable Object> resumeInputs) {
      return run(resumeInputs, ImmutableSet.of(), ImmutableSet.of());
    }

    /**
     * The node reruns, reads {@code resumeInputs}, and keeps waiting on {@code open}, of which
     * {@code directOpen} are its own calls.
     */
    static Interception run(
        Map<String, @Nullable Object> resumeInputs,
        ImmutableSet<String> open,
        ImmutableSet<String> directOpen) {
      return new Interception(
          /* shouldRun= */ true,
          /* output= */ null,
          /* route= */ null,
          /* branch= */ null,
          open,
          directOpen,
          resumeInputs,
          /* transferToAgent= */ null);
    }

    /** The node still waits on its unanswered {@code interrupts}. */
    static Interception waitOn(
        @Nullable String branch,
        ImmutableSet<String> interrupts,
        @Nullable String transferToAgent) {
      return new Interception(
          /* shouldRun= */ false,
          /* output= */ null,
          /* route= */ null,
          branch,
          interrupts,
          ImmutableSet.of(),
          ImmutableMap.of(),
          transferToAgent);
    }

    /** The node replays the result it recorded, without running. */
    static Interception replay(
        @Nullable Object output,
        @Nullable ImmutableList<Route> route,
        @Nullable String branch,
        @Nullable String transferToAgent) {
      return new Interception(
          /* shouldRun= */ false,
          output,
          route,
          branch,
          ImmutableSet.of(),
          ImmutableSet.of(),
          ImmutableMap.of(),
          transferToAgent);
    }

    /** Records the replayed result on {@code context} without sending it. */
    void replayOn(Context context) {
      NodeExecutionState state = context.requireNodeState();
      state.markReplay();
      if (output != null) {
        state.produceOutput(output);
      }
      if (route != null) {
        state.selectRoutes(route);
      }
      if (transferToAgent != null) {
        context.eventActions().setTransferToAgent(transferToAgent);
      }
      state.addInterruptIds(interrupts);
    }
  }

  // Approval records an existing call's start, not a second interrupt. A custom node can
  // still raise a new interrupt without any content.
  static boolean isPendingCallMarker(Event event, Set<String> knownCalls) {
    return event.content().isEmpty()
        && event.hasPendingLongRunningToolCall()
        && knownCalls.containsAll(event.longRunningToolIds().orElseThrow());
  }

  /**
   * One pass over an event log. An event belongs to the {@code name@runId} segment of the direct
   * child of {@code basePath} that it comes from.
   */
  private static final class Reconstruction {
    private final String basePath;
    private final String childPrefix;
    private final @Nullable BaseAgent rootAgent;

    /** Reconstructed nodes keyed by their owner, in the order they first appear. */
    final Map<String, RecoveredNode> recovered = new LinkedHashMap<>();

    /** The node that raised each interrupt, so a later answer finds its owner. */
    private final Map<String, RecoveredNode> interruptOwner = new HashMap<>();

    /** The response schema of each request for input, to validate its answer. */
    private final Map<String, Schema> schemas = new HashMap<>();

    Reconstruction(String basePath, @Nullable BaseAgent rootAgent) {
      this.basePath = basePath;
      this.rootAgent = rootAgent;
      this.childPrefix = basePath.isEmpty() ? "" : basePath + "/";
    }

    /** Attributes {@code event} to its owner and records what it says about that node. */
    void recordNodeEvent(Event event) {
      String eventPath = event.nodeInfo().map(NodeInfo::path).orElse("");
      String key = ownerKey(eventPath);
      if (key == null) {
        return;
      }
      String ownerPath = childPrefix + key;
      // False for an event that a descendant of the owner emitted.
      boolean isDirect = eventPath.equals(ownerPath);
      RecoveredNode node = recovered.computeIfAbsent(key, unused -> new RecoveredNode());
      if (isPendingCallMarker(event, node.interruptIds)) {
        return;
      }
      event.isolationScope().filter(scope -> !scope.isEmpty()).ifPresent(node.taskScopes::add);
      if (!isDirect) {
        event
            .isolationScope()
            .filter(scope -> !scope.isEmpty())
            .ifPresent(node.nestedTaskScopes::add);
      }
      // Any event of the node or a descendant after a reply shows the node already ran for it.
      node.repliedTo = false;
      node.repliedToNestedTask = false;
      if (isDirect) {
        event
            .isolationScope()
            .filter(scope -> !scope.isEmpty())
            .ifPresent(scope -> node.isolationScope = scope);
      }
      if (isDirect && !node.ranSinceAnswers) {
        // A rerun's results replace the route and transfer recorded before its answers.
        node.route = null;
        node.transferToAgent = null;
      }
      // The finish check below reads the failure and the interrupts that these record.
      int at = key.lastIndexOf('@');
      recordOutcome(event, isDirect, ownerPath, at < 0 ? key : key.substring(0, at), node);
      boolean raisedAny = recordRaisedInterrupts(event, isDirect, node);
      if (isDirect) {
        node.answeredByNodeIds.addAll(answersToOwnCalls(event, node.directInterruptIds));
      }
      if (isDirect && raisedAny && event.actions().transferToAgent().isEmpty()) {
        // A later interrupt means the run continued, so the earlier transfer is not its result.
        node.transferToAgent = null;
      }
      if (isDirect) {
        node.ranSinceAnswers = true;
        node.finishedAfterResume =
            !raisedAny
                && !node.failed
                && event.functionCalls().isEmpty()
                && event.functionResponses().isEmpty();
      }
    }

    /**
     * Records the user event {@code event} as a reply for the nodes whose task scopes hold its
     * scope, when it is a plain reply: one whose function responses, if any, carry no call ID.
     */
    void recordReply(Event event) {
      if (event.content().isEmpty()
          || event.functionResponses().stream()
              .anyMatch(response -> response.id().filter(id -> !id.isEmpty()).isPresent())) {
        return;
      }
      String scope = event.isolationScope().orElse(null);
      if (scope == null) {
        // Deliberately not tracked: unscoped replies only rarely reach a running invocation.
        return;
      }
      for (RecoveredNode node : recovered.values()) {
        if (node.taskScopes.contains(scope)) {
          node.finishedAfterResume = false;
          node.ranSinceAnswers = false;
          node.repliedTo = true;
          node.repliedToNestedTask |=
              node.nestedTaskScopes.contains(scope) && !scope.equals(node.isolationScope);
        }
      }
    }

    /**
     * Records the answers that the function responses of the user event {@code event} carry. A
     * response whose ID matches no interrupt can still answer an interrupt raised on a tool
     * sub-branch named after that interrupt, such as {@code wf@1.task@ask_1} for {@code ask_1}.
     */
    void recordAnswers(Event event) {
      for (FunctionResponse response : event.functionResponses()) {
        String id = response.id().orElse(null);
        if (id == null) {
          continue;
        }
        RecoveredNode owner = interruptOwner.get(id);
        ImmutableMap<String, RecoveredNode> targets =
            owner != null
                ? ImmutableMap.of(id, owner)
                : interruptsMatchingBranch(event.branch().orElse(null));
        if (targets.isEmpty()) {
          continue;
        }
        Object answer = validateAnswer(schemas.get(id), response.response().orElse(null), id);
        targets.forEach((interruptId, node) -> node.recordAnswer(interruptId, answer));
      }
    }

    /** Returns the raised interrupts whose IDs are run IDs of {@code branch}'s segments. */
    private ImmutableMap<String, RecoveredNode> interruptsMatchingBranch(@Nullable String branch) {
      if (isNullOrEmpty(branch)) {
        return ImmutableMap.of();
      }
      Set<String> branchRunIds = new HashSet<>();
      for (String segment : Splitter.on('.').split(branch)) {
        int at = segment.lastIndexOf('@');
        if (at >= 0 && at < segment.length() - 1) {
          branchRunIds.add(segment.substring(at + 1));
        }
      }
      Map<String, RecoveredNode> targets = new LinkedHashMap<>();
      for (RecoveredNode node : recovered.values()) {
        for (String interruptId : node.interruptIds) {
          if (branchRunIds.contains(interruptId)) {
            targets.put(interruptId, node);
          }
        }
      }
      return ImmutableMap.copyOf(targets);
    }

    /** Returns the key that owns an event at {@code eventPath}, or null if it is outside. */
    private @Nullable String ownerKey(String eventPath) {
      if (eventPath.equals(basePath) || !eventPath.startsWith(childPrefix)) {
        return null;
      }
      String rest = eventPath.substring(childPrefix.length());
      int slash = rest.indexOf('/');
      return slash < 0 ? rest : rest.substring(0, slash);
    }

    /**
     * Records the output, routes, transfer and failure that {@code event} shows for the node named
     * {@code nodeName} at {@code ownerPath}. A descendant's event counts only if the descendant's
     * output is also the owner's, as with {@code useAsOutput}.
     */
    private void recordOutcome(
        Event event, boolean isDirect, String ownerPath, String nodeName, RecoveredNode node) {
      Object eventOutput = event.output().orElse(null);
      boolean fromContent = false;
      if (event.nodeInfo().map(NodeInfo::messageAsOutput).orElse(false)) {
        if (eventOutput == null) {
          eventOutput = event.content().orElse(null);
          fromContent = eventOutput != null;
        } else {
          eventOutput = asMessage(eventOutput);
        }
      }
      boolean isDelegated =
          eventOutput != null
              && event.nodeInfo().map(info -> info.outputFor().contains(ownerPath)).orElse(false);
      if (!isDirect && !isDelegated) {
        return;
      }
      if (eventOutput != null) {
        node.output = eventOutput;
        node.outputFromContent = fromContent;
        node.outputDelegated = !isDirect;
        // A delegate's output event carries the delegate's branch, not this node's.
        if (isDirect && event.output().isPresent()) {
          node.branch = event.branch().orElse(null);
        }
      }
      Optional<ImmutableList<Route>> route = event.actions().route();
      Optional<String> transfer = event.actions().transferToAgent();
      // A classic agent inside the node, such as a step of a sequence, hands off within it.
      if (handsOffWithinNode(event)) {
        transfer = Optional.empty();
      }
      // Within the same node run, a sub-agent can return control to its agent node; that ends the
      // hand-off rather than recording a transfer.
      boolean handsOff = transfer.filter(agent -> !agent.equals(nodeName)).isPresent();
      route.ifPresent(routes -> node.route = routes);
      transfer.ifPresent(agent -> node.transferToAgent = handsOff ? agent : null);
      // A result or a later event without an error clears a failure; a failure drops the result.
      boolean hasResult = eventOutput != null || route.isPresent() || handsOff;
      if (hasResult || event.errorCode().isEmpty()) {
        node.failed = false;
      } else {
        node.output = null;
        node.route = null;
        node.transferToAgent = null;
        node.failed = true;
      }
    }

    /**
     * Returns whether a classic agent that runs inside the node that {@code event} records, such as
     * a step of a sequence, authored it, so its transfer is that agent's and not the node's.
     */
    private boolean handsOffWithinNode(Event event) {
      String nodeName = event.nodeInfo().flatMap(NodeInfo::name).orElse(null);
      String author = event.author();
      return nodeName != null
          && author != null
          && !author.equals(nodeName)
          && rootAgent != null
          && rootAgent.findAgent(nodeName).isPresent()
          && rootAgent.findAgent(author).isPresent();
    }

    /**
     * Returns {@code value} converted to a message if it is a message's JSON form, which is how a
     * stored session gives back a message output; returns any other value unchanged.
     */
    private static Object asMessage(Object value) {
      if (value instanceof Map<?, ?> map && MESSAGE_KEYS.containsAll(map.keySet())) {
        try {
          return JsonBaseModel.getMapper().convertValue(map, Content.class);
        } catch (IllegalArgumentException e) {
          return value;
        }
      }
      return value;
    }

    /**
     * Records the interrupts {@code event} raises for {@code node} (long-running calls and requests
     * for input, together with their response schemas) and returns whether it raised any.
     */
    private boolean recordRaisedInterrupts(Event event, boolean isDirect, RecoveredNode node) {
      Set<String> raised =
          new LinkedHashSet<>(event.longRunningToolIds().orElse(ImmutableSet.of()));
      for (FunctionCall call : event.functionCalls()) {
        if (call.id().isEmpty()
            || !call.name().orElse("").equals(RequestInput.FUNCTION_CALL_NAME)) {
          continue;
        }
        String id = call.id().get();
        raised.add(id);
        Schema schema =
            readSchema(
                call.args().map(args -> args.get(RequestInput.RESPONSE_SCHEMA_KEY)).orElse(null));
        if (schema != null) {
          schemas.put(id, schema);
        }
      }
      for (String id : raised) {
        // An interrupt raised again waits for a new answer, as in Python.
        node.resolvedResponses.remove(id);
        node.answeredByNodeIds.remove(id);
        node.interruptIds.add(id);
        if (isDirect) {
          node.directInterruptIds.add(id);
        }
        interruptOwner.put(id, node);
      }
      return !raised.isEmpty();
    }
  }
}
