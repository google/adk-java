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

import static com.google.adk.testing.WorkflowTestNodes.dispatcher;
import static com.google.adk.testing.WorkflowTestNodes.emitter;
import static com.google.adk.workflow.WorkflowResumeTesting.AGE_SCHEMA;
import static com.google.adk.workflow.WorkflowResumeTesting.LONG_RUNNING_CALL;
import static com.google.adk.workflow.WorkflowResumeTesting.answer;
import static com.google.adk.workflow.WorkflowResumeTesting.callContent;
import static com.google.adk.workflow.WorkflowResumeTesting.modelText;
import static com.google.adk.workflow.WorkflowResumeTesting.newEvent;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.Context;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestNode;
import com.google.adk.testing.TestUtils;
import com.google.adk.workflow.ResumeScan.Interception;
import com.google.adk.workflow.ResumeScan.RecoveredNode;
import com.google.adk.workflow.WorkflowResumeTesting.MessageOutputNode;
import com.google.adk.workflow.WorkflowResumeTesting.WaitingNode;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ResumeScan}. */
@RunWith(JUnit4.class)
public final class ResumeScanTest {

  /** An object schema with an integer {@code count}. */
  private static final Schema COUNT_SCHEMA =
      Schema.builder()
          .type(Type.Known.OBJECT)
          .properties(ImmutableMap.of("count", Schema.builder().type(Type.Known.INTEGER).build()))
          .build();

  private static final Schema INTEGER_ARRAY_SCHEMA =
      Schema.builder()
          .type(Type.Known.ARRAY)
          .items(Schema.builder().type(Type.Known.INTEGER).build())
          .build();

  private static final Schema NULL_SCHEMA = Schema.builder().type(Type.Known.NULL).build();

  @Test
  public void intercept_unresolvedInterruptAndATaskReply_rerunsOnlyARerunNode() {
    RecoveredNode recovered = new RecoveredNode();
    recovered.interruptIds.add("a");
    recovered.repliedTo = true;
    recovered.repliedToNestedTask = true;
    Node rerunNode = dispatcher("rerun", (ctx, input) -> Flowable.empty());

    Interception rerun =
        ResumeScan.intercept(
            rerunNode,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception graph =
        ResumeScan.intercept(
            emitter("static", "out"),
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(rerun.shouldRun()).isTrue();
    assertThat(graph.shouldRun()).isFalse();
    assertThat(graph.interrupts()).containsExactly("a");
  }

  @Test
  public void
      intercept_recordedHandoffAndATaskReply_replaysTheHandoffUnlessTheNodeWaitsOnItsCall() {
    LlmAgent agent =
        LlmAgent.builder().name("first").model(TestLlm.create("ok")).mode(AgentMode.CHAT).build();
    RecoveredNode targetWaits = new RecoveredNode();
    targetWaits.transferToAgent = "child";
    targetWaits.interruptIds.add("a");
    targetWaits.repliedTo = true;
    targetWaits.repliedToNestedTask = true;
    RecoveredNode nodeWaits = new RecoveredNode();
    nodeWaits.transferToAgent = "child";
    nodeWaits.interruptIds.add("a");
    nodeWaits.directInterruptIds.add("a");
    nodeWaits.repliedTo = true;
    nodeWaits.repliedToNestedTask = true;

    Interception handoff =
        ResumeScan.intercept(
            agent,
            targetWaits,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception waiting =
        ResumeScan.intercept(
            agent,
            nodeWaits,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(handoff.shouldRun()).isFalse();
    assertThat(handoff.transferToAgent()).isEqualTo("child");
    assertThat(handoff.interrupts()).isEmpty();
    // The node still waits on its own call, so it reruns for the reply and keeps that call open.
    assertThat(waiting.shouldRun()).isTrue();
    assertThat(waiting.interrupts()).containsExactly("a");
  }

  @Test
  public void intercept_taskNodeWithAScopeAndAReplyToItsTaskWhileItsCallIsOpen_reruns() {
    LlmAgent task =
        LlmAgent.builder().name("task").model(TestLlm.create("ok")).mode(AgentMode.TASK).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/task@1")
                .isolationScope("wf@1/task@1")
                .content(callContent(LONG_RUNNING_CALL, "a1"))
                .longRunningToolIds(ImmutableSet.of("a1"))
                .build(),
            nodeEvent("wf@1/task@1/worker@t1")
                .isolationScope("t1")
                .content(modelText("Which one?"))
                .build(),
            replyEvent("t1"));
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("task@1");

    Interception interception =
        ResumeScan.intercept(
            task,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // The reply is in its task's scope, not the node's own, so the node reruns to pass it on.
    assertThat(recovered.repliedToNestedTask).isTrue();
    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.interrupts()).containsExactly("a1");
  }

  @Test
  public void scan_messageInANodesOwnScopeWhileItsCallIsOpen_isNoReplyToItsTask() {
    LlmAgent task =
        LlmAgent.builder().name("task").model(TestLlm.create("ok")).mode(AgentMode.TASK).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/task@1")
                .isolationScope("wf@1/task@1")
                .content(callContent(LONG_RUNNING_CALL, "a1"))
                .longRunningToolIds(ImmutableSet.of("a1"))
                .build(),
            nodeEvent("wf@1/task@1/helper@h1")
                .isolationScope("wf@1/task@1")
                .content(modelText("hint"))
                .build(),
            replyEvent("wf@1/task@1"));
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("task@1");

    Interception interception =
        ResumeScan.intercept(
            task,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // The message is for the task itself, as its helper shares its scope, and it waits on a1.
    assertThat(recovered.repliedToNestedTask).isFalse();
    assertThat(interception.shouldRun()).isFalse();
    assertThat(interception.interrupts()).containsExactly("a1");
  }

  @Test
  public void intercept_agentRerunWithACallItsToolAnsweredInTurn_doesNotKeepIt() {
    LlmAgent chat =
        LlmAgent.builder().name("chat").model(TestLlm.create("ok")).mode(AgentMode.CHAT).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/chat@1", "e1"),
            nodeEvent("wf@1/chat@1")
                .content(answer("e1", ImmutableMap.of("status", "done"), LONG_RUNNING_CALL))
                .build(),
            interruptEvent("wf@1/chat@1", "a1"),
            answerEvent("a1", ImmutableMap.of("v", 1)));
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    Interception interception =
        ResumeScan.intercept(
            chat,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // The tool's own response answered the call, so only the user's answer was awaited.
    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.interrupts()).isEmpty();
  }

  @Test
  public void intercept_agentRerunWaitingOnADescendantsCall_marksOnlyItsOwnCallsAsDirect() {
    LlmAgent chat =
        LlmAgent.builder().name("chat").model(TestLlm.create("ok")).mode(AgentMode.CHAT).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/chat@1", "c1"),
            interruptEvent("wf@1/chat@1/helper@1", "d1"),
            interruptEvent("wf@1/chat@1", "a1"),
            answerEvent("a1", ImmutableMap.of("v", 1)));
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    Interception interception =
        ResumeScan.intercept(
            chat,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // A rerun may answer only its own call; the descendant's stays open until it answers.
    assertThat(interception.interrupts()).containsExactly("c1", "d1");
    assertThat(interception.directInterrupts()).containsExactly("c1");
  }

  @Test
  public void scan_lateApprovedToolMarkerDoesNotReopenAnAnsweredCall() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/chat@1", "a1"),
            answerEvent("a1", ImmutableMap.of("v", 1)),
            nodeEvent("wf@1/chat@1").longRunningToolIds(ImmutableSet.of("a1")).build());
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");
    assertThat(recovered.resolvedResponses).containsKey("a1");
    assertThat(recovered.ranSinceAnswers).isFalse();
  }

  @Test
  public void scan_rerunAfterAnAnswer_dropsTheTransferRecordedBeforeIt() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/chat@1")
                .content(callContent(LONG_RUNNING_CALL, "a1"))
                .longRunningToolIds(ImmutableSet.of("a1"))
                .actions(EventActions.builder().transferToAgent("helper").build())
                .build(),
            answerEvent("a1", ImmutableMap.of("v", 1)),
            nodeEvent("wf@1/chat@1").content(modelText("Done.")).build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    // The rerun's own results replace the handoff it made before the answer.
    assertThat(recovered.transferToAgent).isNull();
    assertThat(recovered.ranSinceAnswers).isTrue();
  }

  @Test
  public void intercept_agentRerunWithACallWaitingForConfirmation_keepsIt() {
    LlmAgent chat =
        LlmAgent.builder().name("chat").model(TestLlm.create("ok")).mode(AgentMode.CHAT).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/chat@1", "e1"),
            nodeEvent("wf@1/chat@1")
                .content(
                    answer("e1", ImmutableMap.of("error", "needs confirmation"), LONG_RUNNING_CALL))
                .actions(
                    EventActions.builder()
                        .requestedToolConfirmations(
                            ImmutableMap.of("e1", ToolConfirmation.builder().build()))
                        .build())
                .build(),
            interruptEvent("wf@1/chat@1", "a1"),
            answerEvent("a1", ImmutableMap.of("v", 1)));
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    Interception interception =
        ResumeScan.intercept(
            chat,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // The tool asked for a confirmation, so the call waits for the confirmed run's response.
    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.interrupts()).containsExactly("e1");
  }

  @Test
  public void intercept_finishedAgentWithACallItsToolAnsweredInTurn_stillWaitsOnIt() {
    LlmAgent chat =
        LlmAgent.builder().name("chat").model(TestLlm.create("ok")).mode(AgentMode.CHAT).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/chat@1", "e1"),
            nodeEvent("wf@1/chat@1")
                .content(answer("e1", ImmutableMap.of("status", "done"), LONG_RUNNING_CALL))
                .build(),
            nodeEvent("wf@1/chat@1").content(modelText("done")).build());
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    Interception interception =
        ResumeScan.intercept(
            chat,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // Only a rerun leaves out a call its tool answered; as in Python, a finished agent still waits.
    assertThat(interception.shouldRun()).isFalse();
    assertThat(interception.interrupts()).containsExactly("e1");
  }

  @Test
  public void scan_ownResponseToADescendantsCall_isNoAnswerInTurn() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/chat@1/helper@1", "e1"),
            nodeEvent("wf@1/chat@1")
                .content(answer("e1", ImmutableMap.of("status", "done"), LONG_RUNNING_CALL))
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    // The call is a descendant's, so the node's own response to it doesn't count as its tool's.
    assertThat(recovered.interruptIds).containsExactly("e1");
    assertThat(recovered.answeredByNodeIds).isEmpty();
  }

  @Test
  public void scan_responseFromAnotherNodeWithTheSameId_leavesTheCallOpen() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/a@1", "e1"),
            nodeEvent("wf@1/b@1")
                .content(answer("e1", ImmutableMap.of("status", "done"), LONG_RUNNING_CALL))
                .build());

    ImmutableMap<String, RecoveredNode> recovered = ResumeScan.scan(events, "wf@1", "inv");

    assertThat(recovered.get("a@1").answeredByNodeIds).isEmpty();
  }

  @Test
  public void intercept_handoffBesideACallItsToolAnsweredInTurn_rerunsInsteadOfReplaying() {
    LlmAgent first =
        LlmAgent.builder().name("first").model(TestLlm.create("ok")).mode(AgentMode.CHAT).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/first@1", "e1"),
            nodeEvent("wf@1/first@1")
                .content(answer("e1", ImmutableMap.of("status", "done"), LONG_RUNNING_CALL))
                .actions(EventActions.builder().transferToAgent("child").build())
                .build(),
            interruptEvent("wf@1/first@1/child@1", "a1"),
            interruptEvent("wf@1/first@1/child@1", "a2"),
            answerEvent("a1", ImmutableMap.of("v", 1)));
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("first@1");

    Interception interception =
        ResumeScan.intercept(
            first,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false,
            /* context= */ null);

    // As in Python, Go and Kotlin, the handoff replays only once the node's own calls are answered.
    assertThat(recovered.unresolved()).containsExactly("e1", "a2");
    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.transferToAgent()).isNull();
  }

  @Test
  public void intercept_agentRerunWithACallRaisedAgainAfterItsToolAnswered_keepsIt() {
    LlmAgent chat =
        LlmAgent.builder().name("chat").model(TestLlm.create("ok")).mode(AgentMode.CHAT).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/chat@1", "e1"),
            nodeEvent("wf@1/chat@1")
                .content(answer("e1", ImmutableMap.of("status", "done"), LONG_RUNNING_CALL))
                .build(),
            interruptEvent("wf@1/chat@1", "e1"),
            interruptEvent("wf@1/chat@1", "a1"),
            answerEvent("a1", ImmutableMap.of("v", 1)));
    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    Interception interception =
        ResumeScan.intercept(
            chat,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // A call raised again waits for a new answer, as in Python.
    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.interrupts()).containsExactly("e1");
  }

  @Test
  public void scan_interruptRaisedBelowAChild_isAnsweredOnThatChild() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/d@1/c@c", "ask_1"), answerEvent("ask_1", ImmutableMap.of("v", 1)));

    ImmutableMap<String, RecoveredNode> recovered = ResumeScan.scan(events, "wf@1", "inv");

    assertThat(recovered.keySet()).containsExactly("d@1");
    assertThat(recovered.get("d@1").resolvedResponses)
        .containsExactly("ask_1", ImmutableMap.of("v", 1));
  }

  @Test
  public void scan_outputDelegatedByAChild_leavesTheOwnersBranchUnset() {
    Event delegated =
        nodeEvent("wf@1/d@1/c@c")
            .branch("d@1.c@c")
            .output("out")
            .nodeInfo(
                NodeInfo.builder()
                    .path("wf@1/d@1/c@c")
                    .outputFor(ImmutableList.of("wf@1/d@1/c@c", "wf@1/d@1"))
                    .build())
            .build();

    ImmutableMap<String, RecoveredNode> recovered =
        ResumeScan.scan(ImmutableList.of(delegated), "wf@1", "inv");

    assertThat(recovered.get("d@1").output).isEqualTo("out");
    assertThat(recovered.get("d@1").branch).isNull();
  }

  @Test
  public void replayContext_withoutARecordedBranch_replaysOnTheScheduledBranch() {
    Context parent = parentContext();
    InvocationContext scheduled = parent.invocationContext().toBuilder().branch("root.a@1").build();

    Context replayed =
        ResumeScan.replayContext(
            parent,
            scheduled,
            TestNode.of("a"),
            "1",
            /* useAsOutput= */ false,
            /* recovered= */ null,
            Interception.replay(
                "out", /* route= */ null, /* branch= */ null, /* transferToAgent= */ null));

    assertThat(replayed.invocationContext().branch()).hasValue("root.a@1");
  }

  @Test
  public void replayContext_withARecordedBranch_replaysOnThatBranch() {
    Context parent = parentContext();
    InvocationContext scheduled = parent.invocationContext().toBuilder().branch("root.a@1").build();

    Context replayed =
        ResumeScan.replayContext(
            parent,
            scheduled,
            TestNode.of("a"),
            "1",
            /* useAsOutput= */ false,
            /* recovered= */ null,
            Interception.replay("out", /* route= */ null, "recorded", /* transferToAgent= */ null));

    assertThat(replayed.invocationContext().branch()).hasValue("recorded");
  }

  @Test
  public void scan_requestForInputWithoutLongRunningToolIds_isAnInterrupt() {
    // Sessions recorded before requests carried long-running tool IDs hold only the call.
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/ask@1")
                .content(callContent(RequestInput.FUNCTION_CALL_NAME, "ask_1"))
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("ask@1");

    assertThat(recovered.unresolved()).containsExactly("ask_1");
  }

  @Test
  public void scan_replyInATasksScope_marksItsNodeRepliedTo() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/coordinator@1/worker@t1").isolationScope("t1").build(),
            replyEvent("t1"));

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("coordinator@1");

    assertThat(recovered.repliedTo).isTrue();
  }

  @Test
  public void scan_eventOfTheNodeAfterAReply_clearsRepliedTo() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/coordinator@1/worker@t1").isolationScope("t1").build(),
            replyEvent("t1"),
            // The task got the reply and asked again.
            nodeEvent("wf@1/coordinator@1/worker@t1").isolationScope("t1").build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("coordinator@1");

    assertThat(recovered.repliedTo).isFalse();
  }

  @Test
  public void scan_answerFromAnotherInvocation_resolvesNothing() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/ask@1", "ask_1"),
            answerEvent("ask_1", ImmutableMap.of("v", 1)).toBuilder()
                .invocationId("other")
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("ask@1");

    assertThat(recovered.unresolved()).containsExactly("ask_1");
  }

  @Test
  public void scan_interruptRaisedAgainAfterItsAnswer_waitsForANewAnswer() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/ask@1", "ask_1"),
            answerEvent("ask_1", ImmutableMap.of("v", 1)),
            interruptEvent("wf@1/ask@1", "ask_1"));

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("ask@1");

    assertThat(recovered.unresolved()).containsExactly("ask_1");
  }

  @Test
  public void scan_outputOnAnEventWithAnErrorCode_replaysTheOutput() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/chat@1")
                .output("cut short")
                .errorCode(new FinishReason("MAX_TOKENS"))
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");
    Interception interception =
        ResumeScan.intercept(
            emitter("chat", "fresh"),
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(recovered.failed).isFalse();
    assertThat(interception.shouldRun()).isFalse();
    assertThat(interception.output()).isEqualTo("cut short");
  }

  @Test
  public void scan_messageInTheOutputFieldOfAStoredEvent_isReadBackAsTheMessage() {
    Event resent =
        nodeEvent("wf@1/chat@1")
            .output(modelText("hi"))
            .nodeInfo(NodeInfo.builder().path("wf@1/chat@1").messageAsOutput(true).build())
            .build();
    Event stored = Event.fromJson(resent.toJson());

    RecoveredNode recovered =
        ResumeScan.scan(ImmutableList.of(stored), "wf@1", "inv").get("chat@1");

    assertThat(stored.output().orElseThrow()).isInstanceOf(Map.class);
    assertThat(recovered.output).isEqualTo(modelText("hi"));
  }

  @Test
  public void scan_eventWithContentAndMessageInOutputField_isReadBackAsTheMessage() {
    Event emitted =
        nodeEvent("wf@1/chat@1")
            .content(modelText("working"))
            .output(modelText("hi"))
            .nodeInfo(NodeInfo.builder().path("wf@1/chat@1").messageAsOutput(true).build())
            .build();
    Event stored = Event.fromJson(emitted.toJson());

    RecoveredNode recovered =
        ResumeScan.scan(ImmutableList.of(stored), "wf@1", "inv").get("chat@1");

    assertThat(stored.output().orElseThrow()).isInstanceOf(Map.class);
    assertThat(recovered.output).isEqualTo(modelText("hi"));
  }

  @Test
  public void scan_unmarkedMessageShapedMapOutput_keepsTheMap() {
    ImmutableMap<String, Object> map =
        ImmutableMap.of("role", "model", "parts", ImmutableList.of(ImmutableMap.of("text", "hi")));
    Event event =
        nodeEvent("wf@1/chat@1")
            .output(map)
            .nodeInfo(NodeInfo.builder().path("wf@1/chat@1").build())
            .build();

    RecoveredNode recovered = ResumeScan.scan(ImmutableList.of(event), "wf@1", "inv").get("chat@1");

    assertThat(recovered.output).isEqualTo(map);
  }

  @Test
  public void scan_eventMarkedAsAMessageWithAPlainOutput_keepsTheOutput() {
    Event event =
        nodeEvent("wf@1/chat@1")
            .output("hi")
            .nodeInfo(NodeInfo.builder().path("wf@1/chat@1").messageAsOutput(true).build())
            .build();

    RecoveredNode recovered = ResumeScan.scan(ImmutableList.of(event), "wf@1", "inv").get("chat@1");

    assertThat(recovered.output).isEqualTo("hi");
  }

  @Test
  public void scan_eventMarkedAsAMessageWithAMapOutput_keepsTheMap() {
    Event event =
        nodeEvent("wf@1/chat@1")
            .output(ImmutableMap.of("v", 1))
            .nodeInfo(NodeInfo.builder().path("wf@1/chat@1").messageAsOutput(true).build())
            .build();

    RecoveredNode recovered = ResumeScan.scan(ImmutableList.of(event), "wf@1", "inv").get("chat@1");

    assertThat(recovered.output).isEqualTo(ImmutableMap.of("v", 1));
  }

  @Test
  public void scan_eventMarkedAsAMessageWithAMapThatIsNotAMessage_keepsTheMap() {
    Event event =
        nodeEvent("wf@1/chat@1")
            .output(ImmutableMap.of("parts", "x"))
            .nodeInfo(NodeInfo.builder().path("wf@1/chat@1").messageAsOutput(true).build())
            .build();

    RecoveredNode recovered = ResumeScan.scan(ImmutableList.of(event), "wf@1", "inv").get("chat@1");

    assertThat(recovered.output).isEqualTo(ImmutableMap.of("parts", "x"));
  }

  @Test
  public void scan_partialEvent_isIgnored() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/chat@1").errorCode(new FinishReason("RuntimeError")).build(),
            nodeEvent("wf@1/chat@1")
                .partial(true)
                .content(Content.builder().role("model").parts(Part.fromText("partial")).build())
                .nodeInfo(NodeInfo.builder().path("wf@1/chat@1").messageAsOutput(true).build())
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    assertThat(recovered.output).isNull();
    assertThat(recovered.failed).isTrue();
    assertThat(recovered.finishedAfterResume).isFalse();
  }

  @Test
  public void scan_answerOwnedByAnotherInterrupt_doesNotResolveByTheBranchsRunId() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/a@1", "1"),
            interruptEvent("wf@1/b@1", "ask_b"),
            answerEvent("ask_b", ImmutableMap.of("result", "ok")).toBuilder()
                .branch("wf@1.b@1")
                .build());

    ImmutableMap<String, RecoveredNode> recovered = ResumeScan.scan(events, "wf@1", "inv");

    assertThat(recovered.get("a@1").resolvedResponses).isEmpty();
    assertThat(recovered.get("b@1").resolvedResponses).containsExactly("ask_b", "ok");
  }

  @Test
  public void scan_answerOnABranchNamedAfterAnInterrupt_resolvesThatInterrupt() {
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/ask@1", "ask_1"),
            answerEvent("call_9", ImmutableMap.of("result", "ok")).toBuilder()
                .branch("wf@1.task@ask_1")
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("ask@1");

    assertThat(recovered.resolvedResponses).containsExactly("ask_1", "ok");
  }

  @Test
  public void scan_failureAfterAnOutput_dropsTheOutput() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/n@1").output("stale").build(),
            nodeEvent("wf@1/n@1").errorCode(new FinishReason("IllegalStateException")).build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("n@1");

    assertThat(recovered.output).isNull();
    assertThat(recovered.failed).isTrue();
  }

  @Test
  public void scan_transferToAnotherAgent_isTheNodesTransfer() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("helper").build())
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("root@1");

    assertThat(recovered.transferToAgent).isEqualTo("helper");
  }

  @Test
  public void scan_transferBackToTheNode_clearsTheTransfer() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("helper").build())
                .build(),
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("root").build())
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("root@1");

    assertThat(recovered.transferToAgent).isNull();
  }

  @Test
  public void scan_transferBackToTheNodeBeforeAnInterrupt_rerunsTheAnsweredNode() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("helper").build())
                .build(),
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("root").build())
                .build(),
            interruptEvent("wf@1/root@1", "ask_1"),
            answerEvent("ask_1", ImmutableMap.of("v", 1)));
    LlmAgent agent =
        LlmAgent.builder()
            .name("root")
            .model(TestUtils.createTestLlm(TestUtils.createTextLlmResponse("unused")))
            .build();

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("root@1");
    Interception interception =
        ResumeScan.intercept(
            agent,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(recovered.transferToAgent).isNull();
    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.resumeInputs()).containsExactly("ask_1", ImmutableMap.of("v", 1));
  }

  @Test
  public void scan_transferBackToTheNodeBeforeADescendantsInterrupt_rerunsTheAnsweredNode() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("helper").build())
                .build(),
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("root").build())
                .build(),
            interruptEvent("wf@1/root@1/worker@d1", "ask_1"),
            answerEvent("ask_1", ImmutableMap.of("v", 1)));
    LlmAgent agent =
        LlmAgent.builder()
            .name("root")
            .model(TestUtils.createTestLlm(TestUtils.createTextLlmResponse("unused")))
            .build();

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("root@1");
    Interception interception =
        ResumeScan.intercept(
            agent,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(recovered.transferToAgent).isNull();
    assertThat(interception.shouldRun()).isTrue();
  }

  @Test
  public void scan_interruptAfterATransfer_rerunsTheAnsweredNode() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("helper").build())
                .build(),
            interruptEvent("wf@1/root@1", "ask_1"),
            answerEvent("ask_1", ImmutableMap.of("v", 1)));
    LlmAgent agent =
        LlmAgent.builder()
            .name("root")
            .model(TestUtils.createTestLlm(TestUtils.createTextLlmResponse("unused")))
            .build();

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("root@1");
    Interception interception =
        ResumeScan.intercept(
            agent,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(recovered.transferToAgent).isNull();
    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.resumeInputs()).containsExactly("ask_1", ImmutableMap.of("v", 1));
  }

  @Test
  public void scan_interruptOnTheTransferEvent_keepsTheTransfer() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/root@1")
                .content(callContent(LONG_RUNNING_CALL, "ask_1"))
                .longRunningToolIds(ImmutableSet.of("ask_1"))
                .actions(EventActions.builder().transferToAgent("helper").build())
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("root@1");

    assertThat(recovered.transferToAgent).isEqualTo("helper");
  }

  @Test
  public void scan_transferBackToTheNodeOnAnEventWithAnErrorCode_isAFailure() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/root@1").output("stale").build(),
            nodeEvent("wf@1/root@1")
                .actions(EventActions.builder().transferToAgent("root").build())
                .errorCode(new FinishReason("IllegalStateException"))
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("root@1");

    assertThat(recovered.failed).isTrue();
    assertThat(recovered.output).isNull();
  }

  @Test
  public void intercept_finishedGraphNodeThatWaitsForOutput_doesNotRunAgain() {
    Node node = new WaitingNode("n", (ctx, input) -> Flowable.empty());
    Node rerunNode =
        new WaitingNode("n", (ctx, input) -> Flowable.empty(), /* rerunOnResume= */ true);

    Interception plain =
        ResumeScan.intercept(
            node,
            finishedWaitingNode(),
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception rerun =
        ResumeScan.intercept(
            rerunNode,
            finishedAfterItsAnswer(),
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // Unlike Python, a node that also sets rerunOnResume does not run again either.
    assertThat(plain.shouldRun()).isFalse();
    assertThat(rerun.shouldRun()).isFalse();
  }

  @Test
  public void intercept_finishedDynamicNodeThatWaitsForOutput_runsAgain() {
    Node node = new WaitingNode("n", (ctx, input) -> Flowable.empty());
    Node rerunNode =
        new WaitingNode("n", (ctx, input) -> Flowable.empty(), /* rerunOnResume= */ true);

    Interception plain =
        ResumeScan.intercept(
            node,
            finishedWaitingNode(),
            /* dynamic= */ true,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception rerun =
        ResumeScan.intercept(
            rerunNode,
            finishedAfterItsAnswer(),
            /* dynamic= */ true,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // As in Python: a run canceled by its caller's pause looks finished.
    assertThat(plain.shouldRun()).isTrue();
    assertThat(rerun.shouldRun()).isTrue();
  }

  @Test
  public void intercept_finishedNodeThatWaitsForOutput_runsAgainForAReplyMeantForIt() {
    Node node = new WaitingNode("n", (ctx, input) -> Flowable.empty());
    Event question =
        nodeEvent("wf@1/n@1").isolationScope("s").content(modelText("which one?")).build();
    Event taskQuestion =
        nodeEvent("wf@1/n@1/task@t1").isolationScope("t1").content(modelText("when?")).build();
    RecoveredNode replied =
        ResumeScan.scan(ImmutableList.of(question, replyEvent("s")), "wf@1", "inv").get("n@1");
    RecoveredNode taskReplied =
        ResumeScan.scan(ImmutableList.of(question, taskQuestion, replyEvent("t1")), "wf@1", "inv")
            .get("n@1");

    Interception afterReply =
        ResumeScan.intercept(
            node,
            replied,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception afterTaskReply =
        ResumeScan.intercept(
            node,
            taskReplied,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(afterReply.shouldRun()).isTrue();
    assertThat(afterTaskReply.shouldRun()).isTrue();
  }

  @Test
  public void intercept_finishedAgentThatWaitsForOutput_rerunsOnlyForAReplyMeantForIt() {
    LlmAgent agent =
        LlmAgent.builder().name("task").model(TestLlm.create("ok")).mode(AgentMode.TASK).build();
    Event turn = nodeEvent("wf@1/task@1").isolationScope("wf@1/task@1").build();
    Event taskQuestion = nodeEvent("wf@1/task@1/worker@t1").isolationScope("t1").build();
    RecoveredNode finished = ResumeScan.scan(ImmutableList.of(turn), "wf@1", "inv").get("task@1");
    RecoveredNode replied =
        ResumeScan.scan(ImmutableList.of(turn, replyEvent("wf@1/task@1")), "wf@1", "inv")
            .get("task@1");
    RecoveredNode taskReplied =
        ResumeScan.scan(ImmutableList.of(turn, taskQuestion, replyEvent("t1")), "wf@1", "inv")
            .get("task@1");

    Interception withoutReply =
        ResumeScan.intercept(
            agent,
            finished,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception afterReply =
        ResumeScan.intercept(
            agent,
            replied,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception afterTaskReply =
        ResumeScan.intercept(
            agent,
            taskReplied,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    // Unlike Python, a finished turn does not run again until the user writes.
    assertThat(withoutReply.shouldRun()).isFalse();
    assertThat(afterReply.shouldRun()).isTrue();
    assertThat(afterTaskReply.shouldRun()).isTrue();
  }

  @Test
  public void scan_replyInTheScopeOfANodeAndItsHelper_marksTheNodeRepliedTo() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/t@1").isolationScope("wf@1/t@1").content(modelText("?")).build(),
            nodeEvent("wf@1/t@1/helper@h1")
                .isolationScope("wf@1/t@1")
                .content(modelText("hint"))
                .build(),
            replyEvent("wf@1/t@1"));

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("t@1");

    assertThat(recovered.repliedTo).isTrue();
    assertThat(recovered.finishedAfterResume).isFalse();
  }

  @Test
  public void scan_userEventWithoutContent_isNoReply() {
    ImmutableList<Event> events =
        ImmutableList.of(
            nodeEvent("wf@1/chat@1").isolationScope("wf@1/chat@1").build(),
            Event.builder()
                .id(Event.generateEventId())
                .author("user")
                .invocationId("inv")
                .isolationScope("wf@1/chat@1")
                .actions(EventActions.builder().stateDelta(new ConcurrentHashMap<>()).build())
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("chat@1");

    assertThat(recovered.repliedTo).isFalse();
    assertThat(recovered.finishedAfterResume).isTrue();
  }

  @Test
  public void scan_answerToARecordedCall_isNoReply() {
    // Both in the node's scope, so only the answer check keeps it from counting as a reply.
    ImmutableList<Event> events =
        ImmutableList.of(
            interruptEvent("wf@1/n@1", "ask_1").toBuilder().isolationScope("wf@1/n@1").build(),
            answerEvent("ask_1", ImmutableMap.of("v", 1)).toBuilder()
                .isolationScope("wf@1/n@1")
                .build());

    RecoveredNode recovered = ResumeScan.scan(events, "wf@1", "inv").get("n@1");

    assertThat(recovered.repliedTo).isFalse();
  }

  @Test
  public void intercept_nothingRecorded_runsADynamicNodeButSkipsAGraphNode() {
    Node node = emitter("n", "out");
    RecoveredNode recovered = new RecoveredNode();

    Interception dynamic =
        ResumeScan.intercept(
            node,
            recovered,
            /* dynamic= */ true,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception graph =
        ResumeScan.intercept(
            node,
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(dynamic.shouldRun()).isTrue();
    assertThat(graph.shouldRun()).isFalse();
  }

  @Test
  public void intercept_nodeCanceledMidRun_runsAgainAsAGraphNode() {
    RecoveredNode progressOnly = new RecoveredNode();

    Interception interception =
        ResumeScan.intercept(
            emitter("n", "out"),
            progressOnly,
            /* dynamic= */ false,
            /* canceledMidRun= */ true,
            /* failedThisTurn= */ false);

    assertThat(interception.shouldRun()).isTrue();
  }

  @Test
  public void intercept_nodeThatFailedThisTurn_runsAgainDespiteARecordedOutput() {
    RecoveredNode recovered = new RecoveredNode();
    recovered.output = "out";

    Interception interception =
        ResumeScan.intercept(
            emitter("n", "out"),
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ true);

    assertThat(interception.shouldRun()).isTrue();
  }

  @Test
  public void intercept_answeredNodeThatDoesNotRerun_completesWithAllAnswersAsAMap() {
    RecoveredNode recovered = new RecoveredNode();
    recovered.interruptIds.addAll(ImmutableList.of("a", "b"));
    recovered.resolvedResponses.put("a", 1);
    recovered.resolvedResponses.put("b", 2);

    Interception interception =
        ResumeScan.intercept(
            emitter("n", "out"),
            recovered,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(interception.shouldRun()).isFalse();
    assertThat(interception.output()).isEqualTo(ImmutableMap.of("a", 1, "b", 2));
  }

  @Test
  public void intercept_unresolvedInterruptWithPartialProgress_runsOnlyANodeThatRerunsOnResume() {
    RecoveredNode partialProgress = new RecoveredNode();
    partialProgress.interruptIds.addAll(ImmutableList.of("a", "b"));
    partialProgress.resolvedResponses.put("a", 1);
    RecoveredNode noProgress = new RecoveredNode();
    noProgress.interruptIds.addAll(ImmutableList.of("a", "b"));
    Node rerunNode = dispatcher("rerun", (ctx, input) -> Flowable.empty());
    Node graphNode = emitter("static", "out");

    Interception rerunWithProgress =
        ResumeScan.intercept(
            rerunNode,
            partialProgress,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception rerunWithoutProgress =
        ResumeScan.intercept(
            rerunNode,
            noProgress,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);
    Interception staticWithProgress =
        ResumeScan.intercept(
            graphNode,
            partialProgress,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(rerunWithProgress.shouldRun()).isTrue();
    assertThat(rerunWithProgress.resumeInputs()).containsExactly("a", 1);
    assertThat(rerunWithProgress.interrupts()).isEmpty();
    assertThat(rerunWithoutProgress.shouldRun()).isFalse();
    assertThat(rerunWithoutProgress.interrupts()).containsExactly("a", "b");
    assertThat(staticWithProgress.shouldRun()).isFalse();
    assertThat(staticWithProgress.interrupts()).containsExactly("b");
  }

  @Test
  public void intercept_agentWithPartialProgress_runsAndKeepsWaitingOnTheRest() {
    RecoveredNode partialProgress = new RecoveredNode();
    partialProgress.interruptIds.addAll(ImmutableList.of("a", "b"));
    partialProgress.resolvedResponses.put("a", 1);
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(TestUtils.createTestLlm(TestUtils.createTextLlmResponse("unused")))
            .build();

    Interception interception =
        ResumeScan.intercept(
            agent,
            partialProgress,
            /* dynamic= */ false,
            /* canceledMidRun= */ false,
            /* failedThisTurn= */ false);

    assertThat(interception.shouldRun()).isTrue();
    assertThat(interception.resumeInputs()).containsExactly("a", 1);
    assertThat(interception.interrupts()).containsExactly("b");
  }

  @Test
  public void processRehydratedOutput_outputNoLongerFitsTheSchema_resumesUnvalidated() {
    Schema schema =
        Schema.builder()
            .type(Type.Known.OBJECT)
            .properties(ImmutableMap.of("city", Schema.builder().type(Type.Known.STRING).build()))
            .required("city")
            .build();

    Object output =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", schema),
            modelText("{\"town\": \"Paris\"}"),
            /* delegated= */ false);

    assertThat(output).isEqualTo(ImmutableMap.of("town", "Paris"));
  }

  @Test
  public void processRehydratedOutput_textThatIsNotJsonForAnObjectSchema_fails() {
    Node node = new MessageOutputNode("chat", "", AGE_SCHEMA);
    Content notJsonText = modelText("not json");
    Content bareWordText = modelText("hello");

    IllegalArgumentException notJson =
        assertThrows(
            IllegalArgumentException.class,
            () -> ResumeScan.processRehydratedOutput(node, notJsonText, /* delegated= */ false));
    IllegalArgumentException bareWord =
        assertThrows(
            IllegalArgumentException.class,
            () -> ResumeScan.processRehydratedOutput(node, bareWordText, /* delegated= */ false));

    assertThat(notJson)
        .hasMessageThat()
        .contains("Validation failed for rehydrated output against schema");
    assertThat(bareWord)
        .hasMessageThat()
        .contains("Validation failed for rehydrated output against schema");
  }

  @Test
  public void processRehydratedOutput_blankText_isNoOutput() {
    Object output =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", COUNT_SCHEMA),
            modelText("  "),
            /* delegated= */ false);

    assertThat(output).isNull();
  }

  @Test
  public void processRehydratedOutput_blankTextWithoutSchema_keepsTheMessage() {
    Content blank = modelText("  ");

    Object output =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", /* schema= */ null), blank, /* delegated= */ false);

    assertThat(output).isEqualTo(blank);
  }

  @Test
  public void processRehydratedOutput_jsonNullForAnObjectSchema_isNoOutput() {
    Object output =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", AGE_SCHEMA),
            modelText("null"),
            /* delegated= */ false);

    assertThat(output).isNull();
  }

  @Test
  public void processRehydratedOutput_stringSchema_keepsTheText() {
    Node node = new MessageOutputNode("chat", "", Schema.builder().type(Type.Known.STRING).build());

    Object output =
        ResumeScan.processRehydratedOutput(node, modelText("42"), /* delegated= */ false);

    assertThat(output).isEqualTo("42");
  }

  @Test
  public void processRehydratedOutput_enumSchemaWithQuotedNonMember_keepsRawText() {
    // Arrange
    Schema status = Schema.builder().type(Type.Known.STRING).enum_("OPEN", "SHIPPED").build();
    Node node = new MessageOutputNode("chat", "", status);

    // Act
    Object unknown =
        ResumeScan.processRehydratedOutput(node, modelText("\"FOO\""), /* delegated= */ false);
    Object padded =
        ResumeScan.processRehydratedOutput(node, modelText("\" SHIPPED\""), /* delegated= */ false);

    // Assert
    assertThat(unknown).isEqualTo("\"FOO\"");
    assertThat(padded).isEqualTo("\" SHIPPED\"");
  }

  @Test
  public void processRehydratedOutput_inheritedUntypedIntersectedAndSharedAnyOfEnums_readsValues() {
    // Arrange
    Schema inherited =
        Schema.builder()
            .type(Type.Known.STRING)
            .anyOf(Schema.builder().enum_("OPEN", "SHIPPED").build())
            .build();
    Schema untypedParent =
        Schema.builder()
            .enum_("SHIPPED")
            .anyOf(Schema.builder().type(Type.Known.STRING).build())
            .build();
    Schema intersected =
        Schema.builder()
            .enum_("SHIPPED")
            .anyOf(Schema.builder().type(Type.Known.STRING).enum_("OPEN", "SHIPPED").build())
            .build();
    Schema sharedDag = Schema.builder().type(Type.Known.STRING).enum_("OPEN", "SHIPPED").build();
    for (int i = 0; i < 40; i++) {
      sharedDag = Schema.builder().anyOf(sharedDag, sharedDag).build();
    }

    // Act
    Object fromInherited =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", inherited),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);
    Object fromInheritedUnknown =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", inherited),
            modelText("\"FOO\""),
            /* delegated= */ false);
    Object fromUntypedParent =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", untypedParent),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);
    Object fromIntersected =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", intersected),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);
    Object excludedByParent =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", intersected),
            modelText("\"OPEN\""),
            /* delegated= */ false);
    Object fromSharedDag =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", sharedDag),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);

    // Assert
    assertThat(fromInherited).isEqualTo("SHIPPED");
    assertThat(fromInheritedUnknown).isEqualTo("\"FOO\"");
    assertThat(fromUntypedParent).isEqualTo("SHIPPED");
    assertThat(fromIntersected).isEqualTo("SHIPPED");
    assertThat(excludedByParent).isEqualTo("\"OPEN\"");
    assertThat(fromSharedDag).isEqualTo("SHIPPED");
  }

  @Test
  public void
      processRehydratedOutput_anyOfWithImpliedOrUnspecifiedTypeBranches_distinguishesOpen() {
    // Arrange
    Schema status = Schema.builder().type(Type.Known.STRING).enum_("OPEN", "SHIPPED").build();
    Schema enumOrEmpty = Schema.builder().anyOf(status, Schema.builder().build()).build();
    Schema enumOrUnspecified =
        Schema.builder()
            .anyOf(status, Schema.builder().type(Type.Known.TYPE_UNSPECIFIED).build())
            .build();
    Schema enumOrImpliedObject =
        Schema.builder()
            .anyOf(
                status,
                Schema.builder()
                    .properties(
                        ImmutableMap.of("id", Schema.builder().type(Type.Known.STRING).build()))
                    .build())
            .build();
    Schema enumOrImpliedArray =
        Schema.builder()
            .anyOf(
                status,
                Schema.builder().items(Schema.builder().type(Type.Known.STRING).build()).build())
            .build();
    Schema unspecifiedTypeEnum =
        Schema.builder()
            .type(Type.Known.TYPE_UNSPECIFIED)
            .enum_("SHIPPED")
            .anyOf(Schema.builder().type(Type.Known.STRING).build())
            .build();

    // Act
    Object fromEmptyBranch =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", enumOrEmpty),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);
    Object fromUnspecifiedBranch =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", enumOrUnspecified),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);
    Object fromObjectBranch =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", enumOrImpliedObject),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);
    Object fromArrayBranch =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", enumOrImpliedArray),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);
    Object fromUnspecifiedParent =
        ResumeScan.processRehydratedOutput(
            new MessageOutputNode("chat", "", unspecifiedTypeEnum),
            modelText("\"SHIPPED\""),
            /* delegated= */ false);

    // Assert
    assertThat(fromEmptyBranch).isEqualTo("\"SHIPPED\"");
    assertThat(fromUnspecifiedBranch).isEqualTo("\"SHIPPED\"");
    assertThat(fromObjectBranch).isEqualTo("SHIPPED");
    assertThat(fromArrayBranch).isEqualTo("SHIPPED");
    assertThat(fromUnspecifiedParent).isEqualTo("SHIPPED");
  }

  @Test
  public void validateAnswer_enumSchemaInResultEnvelope_readsNameWithOrWithoutJsonQuotes() {
    // Arrange
    Schema status = Schema.builder().type(Type.Known.STRING).enum_("OPEN", "SHIPPED").build();
    ImmutableMap<String, Object> unknownResponse = ImmutableMap.of("result", "\"FOO\"");

    // Act
    Object plain = ResumeScan.validateAnswer(status, ImmutableMap.of("result", "SHIPPED"), "ask_1");
    Object quoted =
        ResumeScan.validateAnswer(status, ImmutableMap.of("result", "\"SHIPPED\""), "ask_1");
    IllegalArgumentException unknown =
        assertThrows(
            IllegalArgumentException.class,
            () -> ResumeScan.validateAnswer(status, unknownResponse, "ask_1"));

    // Assert
    assertThat(plain).isEqualTo("SHIPPED");
    assertThat(quoted).isEqualTo("SHIPPED");
    assertThat(unknown).hasMessageThat().contains("Validation failed for interrupt ask_1");
    assertThat(unknown).hasMessageThat().contains("enum");
  }

  @Test
  public void validateAnswer_answerThatFits_isReturned() {
    Object answer = ResumeScan.validateAnswer(COUNT_SCHEMA, ImmutableMap.of("count", 1), "ask_1");

    assertThat(answer).isEqualTo(ImmutableMap.of("count", 1));
  }

  @Test
  public void validateAnswer_answerOmittingADefaultedProperty_isReturnedWithoutTheDefault() {
    Schema schema =
        Schema.builder()
            .type(Type.Known.OBJECT)
            .properties(
                ImmutableMap.of(
                    "count",
                    Schema.builder().type(Type.Known.INTEGER).build(),
                    "unit",
                    Schema.builder().type(Type.Known.STRING).default_("items").build()))
            .build();

    Object answer = ResumeScan.validateAnswer(schema, ImmutableMap.of("count", 1), "ask_1");

    assertThat(answer).isEqualTo(ImmutableMap.of("count", 1));
  }

  @Test
  public void validateAnswer_objectTheSchemaRejects_failsWithoutTheValue() {
    // Act
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ResumeScan.validateAnswer(
                    COUNT_SCHEMA, ImmutableMap.of("result", "{\"count\": \"1.5\"}"), "ask_1"));

    // Assert
    assertThat(error).hasMessageThat().contains("Validation failed for interrupt ask_1");
    assertThat(error).hasMessageThat().doesNotContain("1.5");
    assertThat(error).hasCauseThat().isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void validateAnswer_quotedIntegerInJsonText_isReadAsAnInteger() {
    // Act
    Object answer =
        ResumeScan.validateAnswer(
            COUNT_SCHEMA, ImmutableMap.of("result", "{\"count\": \"1\"}"), "ask_1");

    // Assert
    assertThat(answer).isEqualTo(ImmutableMap.of("count", 1));
  }

  @Test
  public void validateAnswer_textTheSchemaRejects_failsWithoutTheValue() {
    Schema booleanSchema = Schema.builder().type(Type.Known.BOOLEAN).build();

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> ResumeScan.validateAnswer(booleanSchema, ImmutableMap.of("result", "yes"), "a"));

    assertThat(error).hasMessageThat().contains("Validation failed for interrupt a");
    assertThat(error).hasMessageThat().doesNotContain("yes");
  }

  @Test
  public void validateAnswer_arrayOfMatchingItems_isReturned() {
    Object answer =
        ResumeScan.validateAnswer(
            INTEGER_ARRAY_SCHEMA, ImmutableMap.of("result", ImmutableList.of(1, 2)), "a");

    assertThat(answer).isEqualTo(ImmutableList.of(1, 2));
  }

  @Test
  public void validateAnswer_arrayWithAnItemOfAnotherType_fails() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ResumeScan.validateAnswer(
                INTEGER_ARRAY_SCHEMA, ImmutableMap.of("result", ImmutableList.of(1, "two")), "a"));
  }

  @Test
  public void validateAnswer_numberTextForANumberSchema_isReadAsANumber() {
    Schema numberSchema = Schema.builder().type(Type.Known.NUMBER).build();

    Object answer = ResumeScan.validateAnswer(numberSchema, ImmutableMap.of("result", "2.5"), "a");

    assertThat(answer).isEqualTo(2.5);
  }

  @Test
  public void validateAnswer_textForANumberSchema_fails() {
    Schema numberSchema = Schema.builder().type(Type.Known.NUMBER).build();

    assertThrows(
        IllegalArgumentException.class,
        () -> ResumeScan.validateAnswer(numberSchema, ImmutableMap.of("result", "many"), "a"));
  }

  @Test
  public void validateAnswer_nullForANullSchema_isNull() {
    Object answer =
        ResumeScan.validateAnswer(NULL_SCHEMA, Collections.singletonMap("result", null), "a");

    assertThat(answer).isNull();
  }

  @Test
  public void validateAnswer_valueForANullSchema_fails() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ResumeScan.validateAnswer(NULL_SCHEMA, ImmutableMap.of("result", 1), "a"));
  }

  @Test
  public void validateAnswer_nullForAnAnyOfThatAllowsNull_isNull() {
    Schema ageOrNull = Schema.builder().anyOf(AGE_SCHEMA, NULL_SCHEMA).build();

    Object answer =
        ResumeScan.validateAnswer(ageOrNull, Collections.singletonMap("result", null), "a");

    assertThat(answer).isNull();
  }

  @Test
  public void validateAnswer_objectThatMatchesOneAnyOfAlternative_isReturned() {
    Schema countOrAge = Schema.builder().anyOf(COUNT_SCHEMA, AGE_SCHEMA).build();

    Object answer = ResumeScan.validateAnswer(countOrAge, ImmutableMap.of("age", 3), "a");

    assertThat(answer).isEqualTo(ImmutableMap.of("age", 3));
  }

  @Test
  public void validateAnswer_objectThatMatchesNoAnyOfAlternative_fails() {
    Schema countOrAge = Schema.builder().anyOf(COUNT_SCHEMA, AGE_SCHEMA).build();

    assertThrows(
        IllegalArgumentException.class,
        () -> ResumeScan.validateAnswer(countOrAge, ImmutableMap.of("count", "many"), "a"));
  }

  private static RecoveredNode finishedWaitingNode() {
    return ResumeScan.scan(
            ImmutableList.of(nodeEvent("wf@1/n@1").content(modelText("hello")).build()),
            "wf@1",
            "inv")
        .get("n@1");
  }

  private static RecoveredNode finishedAfterItsAnswer() {
    return ResumeScan.scan(
            ImmutableList.of(
                interruptEvent("wf@1/n@1", "ask_1"),
                answerEvent("ask_1", ImmutableMap.of("v", 1)),
                nodeEvent("wf@1/n@1").content(modelText("thanks")).build()),
            "wf@1",
            "inv")
        .get("n@1");
  }

  /**
   * Returns an event in which the node at {@code path} waits on the long-running call {@code
   * interruptId}.
   */
  private static Event interruptEvent(String path, String interruptId) {
    return nodeEvent(path)
        .content(callContent(LONG_RUNNING_CALL, interruptId))
        .longRunningToolIds(ImmutableSet.of(interruptId))
        .build();
  }

  /** A user's answer event as a session holds it. */
  private static Event answerEvent(String interruptId, Map<String, ?> response) {
    return Event.builder()
        .id(Event.generateEventId())
        .author("user")
        .invocationId("inv")
        .content(answer(interruptId, response))
        .build();
  }

  /** A user's plain reply in {@code scope} as a session holds it. */
  private static Event replyEvent(String scope) {
    return Event.builder()
        .id(Event.generateEventId())
        .author("user")
        .invocationId("inv")
        .isolationScope(scope)
        .content(Content.fromParts(Part.fromText("Tuesday")))
        .build();
  }

  private static Event.Builder nodeEvent(String path) {
    return newEvent()
        .author("wf")
        .invocationId("inv")
        .nodeInfo(NodeInfo.builder().path(path).build());
  }

  /** Returns the context of a node named {@code root} that runs on the {@code root} branch. */
  private static Context parentContext() {
    return new Context(
        TestUtils.createInvocationContext(TestUtils.createRootAgent()).toBuilder()
            .branch("root")
            .build(),
        NodeExecutionState.builder()
            .node(TestNode.of("root"))
            .eventSink((event, nodeFailure) -> Completable.complete())
            .runId("1")
            .build());
  }
}
