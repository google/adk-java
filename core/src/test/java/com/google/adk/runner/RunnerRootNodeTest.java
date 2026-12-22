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

package com.google.adk.runner;

import static com.google.adk.testing.ResumabilityTestUtils.textAgent;
import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.adk.testing.WorkflowTestNodes.dispatcher;
import static com.google.adk.workflow.ParallelWorkers.parallelNode;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableSetMultimap.toImmutableSetMultimap;
import static com.google.common.collect.Iterables.getLast;
import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.CallbackContext;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.NodeViewAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.plugins.Plugin;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.State;
import com.google.adk.testing.TestBaseAgent;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestNode;
import com.google.adk.testing.TestUtils;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.workflow.Edge;
import com.google.adk.workflow.Node;
import com.google.adk.workflow.NodeInfo;
import com.google.adk.workflow.Start;
import com.google.adk.workflow.Workflow;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for running a workflow node, rather than an agent, at the root of an invocation. */
@RunWith(JUnit4.class)
public final class RunnerRootNodeTest {

  private static final String APP_NAME = "node_app";
  private static final String USER_ID = "user";
  private static final Content USER_MESSAGE = Content.fromParts(Part.fromText("hello"));
  private static final FunctionResponse IDENTIFIED_RESPONSE =
      FunctionResponse.builder().id("fc-1").name("tool").response(ImmutableMap.of("v", 1)).build();
  private static final FunctionResponse UNIDENTIFIED_RESPONSE =
      FunctionResponse.builder().name("tool").response(ImmutableMap.of("v", 1)).build();

  @Test
  public void node_ofARunnerForANodeApp_isThatNode() {
    Node node = TestNode.of("solo");

    Runner runner = runner(App.builder().name(APP_NAME).rootNode(node).build());

    assertThat(runner.node()).hasValue(node);
  }

  @Test
  public void build_withANodeViewAgentAsTheAgent_throwsIllegalArgumentException() {
    Runner.Builder builder =
        Runner.builder().agent(new NodeViewAgent(TestNode.of("solo"))).appName(APP_NAME);

    assertThrows(IllegalArgumentException.class, builder::build);
  }

  @Test
  @SuppressWarnings("deprecation") // The deprecated constructors must reject it as well.
  public void constructor_withANodeViewAgent_throwsIllegalArgumentException() {
    NodeViewAgent agent = new NodeViewAgent(TestNode.of("solo"));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Runner(
                agent, APP_NAME, new InMemoryArtifactService(), new InMemorySessionService()));
  }

  @Test
  public void runAsync_nodeRoot_runsTheNodeOnTheUserMessage() {
    List<Object> inputs = new ArrayList<>();
    Node node =
        new TestNode(
            "solo",
            (context, input) -> {
              inputs.add(input);
              return Flowable.empty();
            });
    Runner runner = runner(node);
    Session session = newSession(runner);

    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();

    assertThat(inputs).containsExactly(USER_MESSAGE);
  }

  @Test
  public void runAsync_nodeRootWithANameThatANodePathCannotCarry_failsWithoutRunningIt() {
    // App accepts the name, since an agent name may contain '.', but a node path cannot carry it.
    AtomicInteger runs = new AtomicInteger();
    Node node =
        new TestNode(
            "a.b",
            (context, input) -> {
              runs.incrementAndGet();
              return Flowable.empty();
            });
    Runner runner = runner(node);
    Session session = newSession(runner);
    Flowable<Event> events = runner.runAsync(USER_ID, session.id(), USER_MESSAGE);

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("but 'a.b' does");
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void runAsync_nodeRoot_persistsItsStampedEventAndState() {
    Node node =
        new TestNode(
            "solo",
            (context, input) -> {
              context.state().put("durable", "saved");
              return Flowable.just("echoed");
            });
    Runner runner = runner(node);
    Session session = newSession(runner);

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    Event event = getOnlyElement(events);
    Session saved = reload(runner, session);
    assertThat(event.author()).isEqualTo("solo");
    assertThat(event.nodeInfo().map(NodeInfo::path)).hasValue("solo@1");
    assertThat(event.output()).hasValue("echoed");
    assertThat(getLast(saved.immutableEvents()).id()).isEqualTo(event.id());
    assertThat(saved.state()).containsEntry("durable", "saved");
  }

  @Test
  public void runAsync_nodeRoot_writesThroughStateViewsOrClearThrowAndChangeNothing() {
    // On a writable State, these writes change the live state without recording them in the delta.
    Node node =
        new TestNode(
            "solo",
            (context, input) -> {
              State state = context.state();
              Set<Map.Entry<String, Object>> entries = state.entrySet();
              Set<String> keySet = state.keySet();
              Collection<Object> values = state.values();
              Map.Entry<String, Object> entry = entries.iterator().next();
              Iterator<String> keys = keySet.iterator();
              keys.next();
              assertThrows(UnsupportedOperationException.class, () -> entry.setValue(2));
              assertThrows(UnsupportedOperationException.class, () -> entries.removeIf(e -> true));
              assertThrows(UnsupportedOperationException.class, () -> keySet.remove("count"));
              assertThrows(UnsupportedOperationException.class, keys::remove);
              assertThrows(UnsupportedOperationException.class, () -> values.removeIf(v -> true));
              assertThrows(UnsupportedOperationException.class, values::clear);
              UnsupportedOperationException thrown =
                  assertThrows(UnsupportedOperationException.class, state::clear);
              assertThat(thrown).hasMessageThat().contains("State.remove");
              return Flowable.just("done");
            });
    Runner runner = runner(node);
    Session session = newSession(runner, ImmutableMap.of("count", 1));

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    assertThat(getOnlyElement(events).actions().stateDelta()).isEmpty();
    assertThat(reload(runner, session).state()).containsExactly("count", 1);
  }

  @Test
  public void runAsync_nodeRoot_stateEqualsAnotherStateOfTheSessionBothWays() {
    AtomicReference<State> nodeState = new AtomicReference<>();
    AtomicReference<State> callbackState = new AtomicReference<>();
    Node node =
        new TestNode(
            "solo",
            (context, input) -> {
              nodeState.set(context.state());
              callbackState.set(
                  new CallbackContext(context.invocationContext(), /* eventActions= */ null)
                      .state());
              return Flowable.just("done");
            });
    Runner runner = runner(node);
    Session session = newSession(runner, ImmutableMap.of("count", 1));

    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();

    // Truth's isEqualTo falls back to comparing entries, so these call equals directly.
    assertWithMessage("node equals callback")
        .that(nodeState.get().equals(callbackState.get()))
        .isTrue();
    assertWithMessage("callback equals node")
        .that(callbackState.get().equals(nodeState.get()))
        .isTrue();
    assertThat(nodeState.get().hashCode()).isEqualTo(callbackState.get().hashCode());
  }

  @Test
  public void runAsync_nodeRoot_writesThroughStateMethodsReachTheEventAndSession() {
    Node node =
        new TestNode(
            "solo",
            (context, input) -> {
              State state = context.state();
              // replaceAll iterates the read-only entrySet and writes through replace.
              state.replaceAll((key, value) -> key.equals("count") ? 2 : value);
              state.remove("gone");
              state.put("put", 1);
              state.putAll(ImmutableMap.of("putAll", 1));
              state.putIfAbsent("putIfAbsent", 1);
              state.compute("compute", (key, value) -> 1);
              state.merge("merge", 1, (oldValue, value) -> value);
              return Flowable.just("done");
            });
    Runner runner = runner(node);
    Session session = newSession(runner, ImmutableMap.of("count", 1, "gone", 1));

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    assertThat(getOnlyElement(events).actions().stateDelta())
        .containsExactly(
            "count",
            2,
            "gone",
            State.REMOVED,
            "put",
            1,
            "putAll",
            1,
            "putIfAbsent",
            1,
            "compute",
            1,
            "merge",
            1);
    assertThat(reload(runner, session).state())
        .containsExactly(
            "count", 2, "put", 1, "putAll", 1, "putIfAbsent", 1, "compute", 1, "merge", 1);
  }

  @Test
  public void runAsync_workflowRoot_runsItsGraphAndPersistsEveryEvent() {
    Node first = new TestNode("first", (context, input) -> Flowable.just("one"));
    Node second = new TestNode("second", (context, input) -> Flowable.just("two"));
    Workflow workflow =
        Workflow.builder()
            .name("flow")
            .edges(new Edge(Start.INSTANCE, first), new Edge(first, second))
            .build();
    Runner runner = runner(workflow);
    Session session = newSession(runner);

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    Session saved = reload(runner, session);
    assertThat(
            events.stream()
                .map(event -> event.nodeInfo().map(NodeInfo::path))
                .collect(toImmutableList()))
        .containsExactly(Optional.of("flow@1/first@1"), Optional.of("flow@1/second@1"))
        .inOrder();
    assertThat(events.stream().map(Event::author).collect(toImmutableList()))
        .containsExactly("flow", "flow");
    assertThat(ids(saved.immutableEvents())).containsAtLeastElementsIn(ids(events)).inOrder();
  }

  @Test
  public void runAsync_agentNodesOnASubBranch_showTheLaterAgentTheEarlierAgentsReply() {
    TestLlm firstModel = createTestLlm(createTextLlmResponse("from first"));
    TestLlm secondModel = createTestLlm(createTextLlmResponse("from second"));
    LlmAgent first = createTestAgentBuilder(firstModel).name("first").build();
    LlmAgent second = createTestAgentBuilder(secondModel).name("second").build();
    Workflow workflow =
        Workflow.builder()
            .name("flow")
            .edges(
                new Edge(Start.INSTANCE, first),
                new Edge(Start.INSTANCE, TestNode.of("sibling")),
                new Edge(first, second))
            .build();
    Runner runner = runner(workflow);
    Session session = newSession(runner);

    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();

    assertThat(lastRequestText(secondModel)).contains("from first");
  }

  @Test
  public void runAsync_sequenceNodeOnASubBranch_showsTheSecondStepTheFirstStepsReply() {
    TestLlm secondModel = createTestLlm(createTextLlmResponse("from second"));
    SequentialAgent sequence =
        SequentialAgent.builder()
            .name("sequence")
            .subAgents(
                textAgent("first", "from first"),
                createTestAgentBuilder(secondModel).name("second").build())
            .build();
    Runner runner = runner(fannedOut(sequence));
    Session session = newSession(runner);

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    assertThat(lastRequestText(secondModel)).contains("from first");
    assertThat(branchesByAuthor(events))
        .containsExactly("first", "sequence@1", "second", "sequence@1");
  }

  @Test
  public void runAsync_chatAgentAfterASequenceOnTheSameBranch_seesTheStepsReplies() {
    SequentialAgent sequence =
        SequentialAgent.builder()
            .name("sequence")
            .subAgents(textAgent("first", "from first"), textAgent("second", "from second"))
            .build();
    TestLlm reviewerModel = createTestLlm(createTextLlmResponse("from reviewer"));
    Runner runner = runner(fannedOut(runsThenReviews(sequence, reviewerModel)));
    Session session = newSession(runner);

    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();

    assertThat(lastRequestText(reviewerModel)).contains("from first");
    assertThat(lastRequestText(reviewerModel)).contains("from second");
  }

  @Test
  public void runAsync_chatAgentAfterAnInlineTransferOnTheSameBranch_seesTheTargetsReply() {
    LlmAgent router =
        createTestAgentBuilder(createTestLlm(transferTo("specialist")))
            .name("router")
            .mode(AgentMode.SINGLE_TURN)
            .subAgents(textAgent("specialist", "from specialist"))
            .build();
    TestLlm reviewerModel = createTestLlm(createTextLlmResponse("from reviewer"));
    Runner runner = runner(fannedOut(runsThenReviews(router, reviewerModel)));
    Session session = newSession(runner);

    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();

    assertThat(lastRequestText(reviewerModel)).contains("from specialist");
  }

  @Test
  public void runAsync_sequenceInAParallelNode_showsTheSecondStepOnlyItsOwnBranchsReplies() {
    TestLlm secondModel = createTestLlm(createTextLlmResponse("from second"));
    SequentialAgent sequence =
        SequentialAgent.builder()
            .name("sequence")
            .subAgents(
                textAgent("first", "from first"),
                createTestAgentBuilder(secondModel).name("second").build())
            .build();
    ParallelAgent fanout =
        ParallelAgent.builder()
            .name("fanout")
            .subAgents(sequence, textAgent("other", "from other"))
            .build();
    Runner runner =
        runner(Workflow.builder().name("flow").edges(new Edge(Start.INSTANCE, fanout)).build());
    Session session = newSession(runner);

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    assertThat(lastRequestText(secondModel)).contains("from first");
    assertThat(lastRequestText(secondModel)).doesNotContain("from other");
    assertThat(branchesByAuthor(events))
        .containsExactly(
            "first", "fanout.sequence", "second", "fanout.sequence", "other", "fanout.other");
  }

  @Test
  public void close_workflowRoot_closesTheAgentsInItsGraphAndNestedWorkflows() {
    List<String> closed = new ArrayList<>();
    BaseAgent outerAgent = closeRecordingAgent("outer_agent", closed);
    BaseAgent innerAgent = closeRecordingAgent("inner_agent", closed);
    Workflow inner =
        Workflow.builder().name("inner").edges(new Edge(Start.INSTANCE, innerAgent)).build();
    Workflow workflow =
        Workflow.builder()
            .name("flow")
            .edges(new Edge(Start.INSTANCE, outerAgent), new Edge(outerAgent, inner))
            .build();

    runner(workflow).close().blockingAwait();

    assertThat(closed).containsExactly("outer_agent", "inner_agent");
  }

  @Test
  public void close_workflowRoot_closesAGraphAgentThatIsAlsoASubAgentOnce() {
    List<String> closed = new ArrayList<>();
    BaseAgent helper = closeRecordingAgent("helper", closed);
    BaseAgent coordinator =
        new TestBaseAgent(
            "coordinator", "An agent.", Flowable::empty, ImmutableList.of(helper), null, null) {
          @Override
          public Completable close() {
            closed.add(name());
            return super.close();
          }
        };
    Workflow workflow =
        Workflow.builder()
            .name("flow")
            .edges(new Edge(Start.INSTANCE, coordinator), new Edge(coordinator, helper))
            .build();

    runner(workflow).close().blockingAwait();

    assertThat(closed).containsExactly("coordinator", "helper");
  }

  @Test
  public void close_workflowRootWithParallelNode_closesTheToolsetsOfTheAgentItRuns() {
    RecordingToolset toolset = new RecordingToolset();
    LlmAgent worker =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("done")))
            .name("worker")
            .tools(toolset)
            .build();
    Workflow workflow =
        Workflow.builder()
            .name("flow")
            .edges(new Edge(Start.INSTANCE, parallelNode(worker)))
            .build();

    runner(workflow).close().blockingAwait();

    assertThat(toolset.closeCount.get()).isEqualTo(1);
  }

  @Test
  public void close_parallelNodeRootAroundAWorkflow_closesTheAgentsInItsGraph() {
    List<String> closed = new ArrayList<>();
    BaseAgent innerAgent = closeRecordingAgent("inner_agent", closed);
    Workflow inner =
        Workflow.builder().name("inner").edges(new Edge(Start.INSTANCE, innerAgent)).build();

    runner(parallelNode(inner)).close().blockingAwait();

    assertThat(closed).containsExactly("inner_agent");
  }

  @Test
  public void runAsync_failingNodeRoot_persistsItsErrorEventBeforeFailing() {
    IllegalStateException failure = new IllegalStateException("node failed");
    Runner runner = runner(failingNode(failure));
    Session session = newSession(runner);

    TestSubscriber<Event> subscriber = runner.runAsync(USER_ID, session.id(), USER_MESSAGE).test();
    subscriber.awaitDone(5, SECONDS);

    subscriber.assertError(failure);
    Event errorEvent = getOnlyElement(subscriber.values());
    Session saved = reload(runner, session);
    assertThat(errorEvent.errorCode()).hasValue(new FinishReason("IllegalStateException"));
    assertThat(errorEvent.nodeInfo().map(NodeInfo::path)).hasValue("boom@1");
    assertThat(getLast(saved.immutableEvents()).id()).isEqualTo(errorEvent.id());
    assertThat(saved.state()).containsEntry("partial_step", "done");
  }

  @Test
  public void runAsync_failingNodeRoot_reportsTheErrorToPluginsWithoutAfterRun() {
    IllegalStateException failure = new IllegalStateException("node failed");
    RecordingPlugin plugin = new RecordingPlugin();
    Runner runner = runner(failingNode(failure), plugin);
    Session session = newSession(runner);

    TestSubscriber<Event> subscriber = runner.runAsync(USER_ID, session.id(), USER_MESSAGE).test();
    subscriber.awaitDone(5, SECONDS);

    Event errorEvent = getOnlyElement(subscriber.values());
    assertThat(ids(plugin.events)).containsExactly(errorEvent.id());
    assertThat(plugin.runErrors).containsExactly(failure);
    assertThat(plugin.afterRunCount).isEqualTo(0);
  }

  @Test
  public void runAsync_onEventCallbackFailure_cancelsTheNodeRootAndFails() {
    IllegalStateException callbackFailure = new IllegalStateException("onEvent failed");
    AtomicBoolean cancelled = new AtomicBoolean();
    Node node =
        new TestNode(
            "emitter",
            (context, input) ->
                Flowable.just(contentEvent("first"))
                    .concatWith(Flowable.never())
                    .doOnCancel(() -> cancelled.set(true)));
    Plugin failingPlugin =
        new BasePlugin("failing") {
          @Override
          public Maybe<Event> onEventCallback(InvocationContext invocationContext, Event event) {
            return Maybe.error(callbackFailure);
          }
        };
    Runner runner = runner(node, failingPlugin);
    Session session = newSession(runner);

    TestSubscriber<Event> subscriber = runner.runAsync(USER_ID, session.id(), USER_MESSAGE).test();
    subscriber.awaitDone(5, SECONDS);

    subscriber.assertError(callbackFailure);
    subscriber.assertNoValues();
    assertThat(cancelled.get()).isTrue();
  }

  @Test
  public void runAsync_beforeRunCallbackContent_skipsTheNodeRootAndRunsAfterRun() {
    Content halted = Content.fromParts(Part.fromText("halted by plugin"));
    AtomicBoolean nodeRan = new AtomicBoolean();
    Node node =
        new TestNode(
            "should_not_run",
            (context, input) -> {
              nodeRan.set(true);
              return Flowable.just("unreachable");
            });
    RecordingPlugin plugin =
        new RecordingPlugin() {
          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            return Maybe.just(halted);
          }
        };
    Runner runner = runner(node, plugin);
    Session session = newSession(runner);

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    assertThat(nodeRan.get()).isFalse();
    assertThat(getOnlyElement(events).content()).hasValue(halted);
    assertThat(plugin.afterRunCount).isEqualTo(1);
  }

  @Test
  public void runAsync_onUserMessageCallback_replacesTheNodeRootsInput() {
    Content rewritten = Content.fromParts(Part.fromText("modified text"));
    List<Object> inputs = new ArrayList<>();
    Node node =
        new TestNode(
            "recorder",
            (context, input) -> {
              inputs.add(input);
              return Flowable.empty();
            });
    Plugin rewritingPlugin =
        new BasePlugin("rewriting") {
          @Override
          public Maybe<Content> onUserMessageCallback(
              InvocationContext invocationContext, Content userMessage) {
            return Maybe.just(rewritten);
          }
        };
    Runner runner = runner(node, rewritingPlugin);
    Session session = newSession(runner);

    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();

    assertThat(inputs).containsExactly(rewritten);
  }

  @Test
  public void runAsync_resumingANodeRootWithAStateDelta_showsItToTheOnUserMessageCallback() {
    List<Optional<Object>> seen = new ArrayList<>();
    Plugin stateReader =
        new BasePlugin("state_reader") {
          @Override
          public Maybe<Content> onUserMessageCallback(
              InvocationContext invocationContext, Content userMessage) {
            seen.add(Optional.ofNullable(invocationContext.session().state().get("step")));
            return Maybe.empty();
          }
        };
    Node ask =
        new TestNode("ask", (context, input) -> Flowable.just(longRunningCallEvent("call_1")));
    Runner runner = runner(ask, stateReader);
    Session session = newSession(runner);
    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();

    runner
        .runAsync(
            USER_ID,
            session.id(),
            /* invocationId= */ null,
            functionResponse(
                FunctionResponse.builder()
                    .id("call_1")
                    .name("tool")
                    .response(ImmutableMap.of("v", 1))
                    .build()),
            RunConfig.builder().build(),
            ImmutableMap.<String, Object>of("step", "two"))
        .blockingSubscribe();

    assertThat(seen).containsExactly(Optional.empty(), Optional.of("two")).inOrder();
  }

  @Test
  public void runAsync_answerWithADisallowedFileToANodeRoot_resumesWithThePlaceholder() {
    Node ask =
        new TestNode("ask", (context, input) -> Flowable.just(longRunningCallEvent("call_1")));
    Runner runner = runner(ask);
    Session session = newSession(runner);
    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();
    Content answer =
        Content.builder()
            .role("user")
            .parts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("call_1")
                            .name("tool")
                            .response(ImmutableMap.of("v", 1)))
                    .build(),
                Part.fromUri("gs://victim-bucket/salaries.csv", "text/csv"))
            .build();

    runner
        .runAsync(
            USER_ID,
            session.id(),
            /* invocationId= */ null,
            answer,
            RunConfig.builder().build(),
            /* stateDelta= */ null)
        .test()
        .awaitDone(5, SECONDS)
        .assertNoErrors();

    assertThat(
            reload(runner, session).immutableEvents().stream()
                .flatMap(event -> event.content().flatMap(Content::parts).stream())
                .flatMap(List::stream)
                .map(Part::fileData)
                .flatMap(Optional::stream))
        .isEmpty();
  }

  @Test
  public void runAsync_partialEventOfANodeRoot_isStreamedButNotPersisted() {
    Node node =
        new TestNode(
            "streamer",
            (context, input) ->
                Flowable.just(
                    contentEvent("part").toBuilder().partial(true).build(), contentEvent("final")));
    Runner runner = runner(node);
    Session session = newSession(runner);

    List<Event> events =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).toList().blockingGet();

    assertThat(texts(events)).containsExactly("part", "final").inOrder();
    assertThat(
            texts(
                reload(runner, session).immutableEvents().stream()
                    .filter(event -> event.author().equals("streamer"))
                    .collect(toImmutableList())))
        .containsExactly("final");
  }

  @Test
  public void runAsync_takingTheFirstEventOfANodeRoot_cancelsTheNode() {
    AtomicBoolean cancelled = new AtomicBoolean();
    Node node =
        new TestNode(
            "streamer",
            (context, input) ->
                Flowable.just(contentEvent("first"))
                    .concatWith(Flowable.never())
                    .doOnCancel(() -> cancelled.set(true)));
    Runner runner = runner(node);
    Session session = newSession(runner);

    TestSubscriber<Event> subscriber =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).take(1).test();
    subscriber.awaitDone(5, SECONDS);

    subscriber.assertComplete();
    assertThat(texts(subscriber.values())).containsExactly("first");
    assertThat(cancelled.get()).isTrue();
  }

  @Test
  public void runAsync_resumingAFinishedNodeRootInvocation_replaysItsOutputWithoutRunningIt() {
    AtomicInteger runs = new AtomicInteger();
    Node node =
        new TestNode(
            "solo",
            (context, input) -> {
              runs.incrementAndGet();
              return Flowable.just("done");
            });
    Runner runner = resumableRunner(node);
    Session session = newSession(runner);
    String invocationId =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingFirst().invocationId();

    List<Event> events =
        runner
            .runAsync(
                USER_ID,
                session.id(),
                invocationId,
                /* newMessage= */ null,
                RunConfig.builder().build(),
                /* stateDelta= */ null)
            .toList()
            .blockingGet();

    assertThat(runs.get()).isEqualTo(1);
    Event replayed = getOnlyElement(events);
    assertThat(replayed.output()).hasValue("done");
    assertThat(replayed.invocationId()).isEqualTo(invocationId);
  }

  @Test
  public void runAsync_resumingANodeRootWithTextWithoutResumability_keepsOnlyTheStateDelta() {
    List<Object> inputs = new ArrayList<>();
    Runner runner = runner(inputRecorder(inputs));
    Session session = newSession(runner);
    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();
    String invocationId = getOnlyElement(reload(runner, session).immutableEvents()).invocationId();

    runner
        .runAsync(
            USER_ID,
            session.id(),
            invocationId,
            Content.fromParts(Part.fromText("more")),
            RunConfig.builder().build(),
            ImmutableMap.<String, Object>of("step", "two"))
        .blockingSubscribe();

    // As in Python, the node reruns on the message that started the invocation.
    assertThat(inputs).containsExactly(USER_MESSAGE, USER_MESSAGE);
    Session reloaded = reload(runner, session);
    assertThat(texts(reloaded.immutableEvents())).doesNotContain("more");
    assertThat(reloaded.state()).containsEntry("step", "two");
    assertThat(reloaded.immutableEvents().stream().map(Event::invocationId).distinct())
        .containsExactly(invocationId);
  }

  @Test
  public void runAsync_resumingANodeRootWithoutResumabilityOrAMessage_rerunsOnItsFirstMessage() {
    List<Object> inputs = new ArrayList<>();
    Runner runner = runner(inputRecorder(inputs));
    Session session = newSession(runner);
    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();
    String invocationId = getOnlyElement(reload(runner, session).immutableEvents()).invocationId();

    runner
        .runAsync(
            USER_ID,
            session.id(),
            invocationId,
            /* newMessage= */ null,
            RunConfig.builder().build(),
            /* stateDelta= */ null)
        .blockingSubscribe();

    assertThat(inputs).containsExactly(USER_MESSAGE, USER_MESSAGE);
  }

  @Test
  public void runAsync_textWithAnIdentifiedFunctionResponseToANodeRoot_failsBeforeAnyEvent() {
    AtomicInteger runs = new AtomicInteger();
    Runner runner = runner(countingNode(runs));
    Session session = newSession(runner);
    Content message = textWithFunctionResponse(IDENTIFIED_RESPONSE);
    Flowable<Event> events = runner.runAsync(USER_ID, session.id(), message);

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("both function responses and text");
    assertThat(runs.get()).isEqualTo(0);
    assertThat(reload(runner, session).immutableEvents()).isEmpty();
  }

  @Test
  public void runAsync_textWithAnIdentifiedFunctionResponseToAResumableNodeRoot_fails() {
    AtomicInteger runs = new AtomicInteger();
    Runner runner = resumableRunner(countingNode(runs));
    Session session = newSession(runner);
    Content message = textWithFunctionResponse(IDENTIFIED_RESPONSE);
    Flowable<Event> events = runner.runAsync(USER_ID, session.id(), message);

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("both function responses and text");
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void runAsync_textWithAFunctionResponseWithoutIdToANodeRoot_runsTheNode() {
    AtomicInteger runs = new AtomicInteger();
    Runner runner = runner(countingNode(runs));
    Session session = newSession(runner);

    runner
        .runAsync(USER_ID, session.id(), textWithFunctionResponse(UNIDENTIFIED_RESPONSE))
        .blockingSubscribe();

    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void runAsync_functionResponseToTheNodeRootsEarlierCall_runsTheNodeInThatInvocation() {
    List<Object> inputs = new ArrayList<>();
    Node node =
        new TestNode(
            "solo",
            (context, input) -> {
              inputs.add(input);
              return Flowable.just(functionCallEvent(IDENTIFIED_RESPONSE.id().orElseThrow()));
            });
    Runner runner = runner(node);
    Session session = newSession(runner);
    String invocationId =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingFirst().invocationId();

    runner
        .runAsync(USER_ID, session.id(), functionResponse(IDENTIFIED_RESPONSE))
        .blockingSubscribe();

    // The call was not long-running, so the node reruns on the invocation's first message.
    assertThat(inputs).containsExactly(USER_MESSAGE, USER_MESSAGE);
    assertThat(
            reload(runner, session).immutableEvents().stream().map(Event::invocationId).distinct())
        .containsExactly(invocationId);
  }

  @Test
  public void runAsync_pluginReplacingTheMessageWithAnAnswer_completesTheNodeInThatInvocation() {
    Node node =
        new TestNode("ask", (context, input) -> Flowable.just(longRunningCallEvent("ask_1")));
    Content answer =
        functionResponse(
            FunctionResponse.builder()
                .id("ask_1")
                .name("tool")
                .response(ImmutableMap.of("result", "yes"))
                .build());
    AtomicBoolean replace = new AtomicBoolean();
    Plugin answeringPlugin =
        new BasePlugin("answering") {
          @Override
          public Maybe<Content> onUserMessageCallback(
              InvocationContext invocationContext, Content userMessage) {
            return replace.get() ? Maybe.just(answer) : Maybe.empty();
          }
        };
    Runner runner = runner(node, answeringPlugin);
    Session session = newSession(runner);
    String invocationId =
        runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingFirst().invocationId();
    replace.set(true);

    List<Event> events =
        runner
            .runAsync(USER_ID, session.id(), Content.fromParts(Part.fromText("ignored")))
            .toList()
            .blockingGet();

    Event output = getOnlyElement(events);
    assertThat(output.output()).hasValue("yes");
    assertThat(output.invocationId()).isEqualTo(invocationId);
  }

  @Test
  public void runAsync_pluginReplacingTheMessageWithTextAndAnAnswer_failsBeforeRunningTheNode() {
    AtomicInteger runs = new AtomicInteger();
    Plugin mixingPlugin =
        new BasePlugin("mixing") {
          @Override
          public Maybe<Content> onUserMessageCallback(
              InvocationContext invocationContext, Content userMessage) {
            return Maybe.just(textWithFunctionResponse(IDENTIFIED_RESPONSE));
          }
        };
    Runner runner = runner(countingNode(runs), mixingPlugin);
    Session session = newSession(runner);
    Flowable<Event> events = runner.runAsync(USER_ID, session.id(), USER_MESSAGE);

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("both function responses and text");
    assertThat(runs.get()).isEqualTo(0);
    assertThat(reload(runner, session).immutableEvents()).isEmpty();
  }

  @Test
  public void runAsync_pluginReplacingTheMessageWithAnAnswerToAnUnknownCall_failsBeforeRunning() {
    AtomicInteger runs = new AtomicInteger();
    Plugin answeringPlugin =
        new BasePlugin("answering") {
          @Override
          public Maybe<Content> onUserMessageCallback(
              InvocationContext invocationContext, Content userMessage) {
            return Maybe.just(functionResponse(IDENTIFIED_RESPONSE));
          }
        };
    Runner runner = runner(countingNode(runs), answeringPlugin);
    Session session = newSession(runner);
    Flowable<Event> events = runner.runAsync(USER_ID, session.id(), USER_MESSAGE);

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("No matching function call");
    assertThat(runs.get()).isEqualTo(0);
  }

  @Test
  public void runAsync_pluginReplacingAResumableNodeRootsAnswerWithTextAndAnAnswer_fails() {
    AtomicInteger runs = new AtomicInteger();
    Node node =
        new TestNode(
            "ask",
            (context, input) -> {
              runs.incrementAndGet();
              return Flowable.just(longRunningCallEvent("ask_1"));
            });
    FunctionResponse answer =
        FunctionResponse.builder()
            .id("ask_1")
            .name("tool")
            .response(ImmutableMap.of("result", "yes"))
            .build();
    AtomicBoolean replace = new AtomicBoolean();
    Plugin mixingPlugin =
        new BasePlugin("mixing") {
          @Override
          public Maybe<Content> onUserMessageCallback(
              InvocationContext invocationContext, Content userMessage) {
            return replace.get() ? Maybe.just(textWithFunctionResponse(answer)) : Maybe.empty();
          }
        };
    Runner runner =
        runner(
            App.builder()
                .name(APP_NAME)
                .rootNode(node)
                .plugins(mixingPlugin)
                .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                .build());
    Session session = newSession(runner);
    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();
    replace.set(true);
    Flowable<Event> events = runner.runAsync(USER_ID, session.id(), functionResponse(answer));

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("both function responses and text");
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void runAsync_functionResponseWithAnUnknownIdToANodeRoot_failsBeforeAnyEvent() {
    AtomicInteger runs = new AtomicInteger();
    Runner runner = runner(countingNode(runs));
    Session session = newSession(runner);
    Flowable<Event> events =
        runner.runAsync(USER_ID, session.id(), functionResponse(IDENTIFIED_RESPONSE));

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("No matching function call");
    assertThat(runs.get()).isEqualTo(0);
    assertThat(reload(runner, session).immutableEvents()).isEmpty();
  }

  @Test
  public void runAsync_functionResponseWithoutIdToAResumableNodeRoot_runsTheNode() {
    AtomicInteger runs = new AtomicInteger();
    Runner runner = resumableRunner(countingNode(runs));
    Session session = newSession(runner);

    runner
        .runAsync(USER_ID, session.id(), functionResponse(UNIDENTIFIED_RESPONSE))
        .blockingSubscribe();

    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void runAsync_textWithAFunctionResponseWithoutIdToAResumableNodeRoot_runsTheNode() {
    AtomicInteger runs = new AtomicInteger();
    Runner runner = resumableRunner(countingNode(runs));
    Session session = newSession(runner);

    runner
        .runAsync(USER_ID, session.id(), textWithFunctionResponse(UNIDENTIFIED_RESPONSE))
        .blockingSubscribe();

    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void runAsync_resumingANodeRootWithAFunctionResponseWithoutId_failsBeforeRunningTheNode() {
    AtomicInteger runs = new AtomicInteger();
    Runner runner = resumableRunner(countingNode(runs));
    Session session = newSession(runner);
    runner.runAsync(USER_ID, session.id(), USER_MESSAGE).blockingSubscribe();
    String invocationId = getLast(reload(runner, session).immutableEvents()).invocationId();
    Flowable<Event> events =
        runner.runAsync(
            USER_ID,
            session.id(),
            invocationId,
            functionResponse(UNIDENTIFIED_RESPONSE),
            RunConfig.builder().build(),
            /* stateDelta= */ null);

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, events::blockingSubscribe);

    assertThat(error).hasMessageThat().contains("function response id is required");
    assertThat(runs.get()).isEqualTo(1);
  }

  @Test
  public void runAsync_textWithAnIdentifiedFunctionResponseToAnAgentRoot_runsTheAgent() {
    TestBaseAgent agent = new TestBaseAgent("solo_agent", "An agent.", null, null, Flowable::empty);
    Runner runner = runner(App.builder().name(APP_NAME).rootAgent(agent).build());
    Session session = newSession(runner);

    runner
        .runAsync(USER_ID, session.id(), textWithFunctionResponse(IDENTIFIED_RESPONSE))
        .blockingSubscribe();

    assertThat(agent.getInvocationCount()).isEqualTo(1);
  }

  @Test
  public void runLive_nodeRoot_failsWithUnsupportedOperationExceptionBeforeAnyAgentCallback() {
    AtomicBoolean agentCallbackRan = new AtomicBoolean();
    Plugin agentCallbackRecorder =
        new BasePlugin("agent_callback_recorder") {
          @Override
          public Maybe<Content> beforeAgentCallback(
              BaseAgent agent, CallbackContext callbackContext) {
            agentCallbackRan.set(true);
            return Maybe.empty();
          }
        };
    Runner runner = runner(TestNode.of("solo"), agentCallbackRecorder);
    Session session = newSession(runner);

    TestSubscriber<Event> subscriber =
        runner.runLive(session, new LiveRequestQueue(), RunConfig.builder().build()).test();
    subscriber.awaitDone(5, SECONDS);

    subscriber.assertError(UnsupportedOperationException.class);
    assertThat(agentCallbackRan.get()).isFalse();
  }

  private static Runner runner(Node node, Plugin... plugins) {
    return runner(App.builder().name(APP_NAME).rootNode(node).plugins(plugins).build());
  }

  private static Runner runner(App app) {
    return Runner.builder().app(app).build();
  }

  private static Runner resumableRunner(Node node) {
    return runner(
        App.builder()
            .name(APP_NAME)
            .rootNode(node)
            .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
            .build());
  }

  private static Session newSession(Runner runner) {
    return runner.sessionService().createSession(APP_NAME, USER_ID).blockingGet();
  }

  private static Session newSession(Runner runner, Map<String, Object> state) {
    return runner
        .sessionService()
        .createSession(APP_NAME, USER_ID, state, /* sessionId= */ null)
        .blockingGet();
  }

  private static Session reload(Runner runner, Session session) {
    return runner
        .sessionService()
        .getSession(APP_NAME, USER_ID, session.id(), Optional.empty())
        .blockingGet();
  }

  private static final class RecordingToolset implements BaseToolset {
    final AtomicInteger closeCount = new AtomicInteger();

    @Override
    public Flowable<BaseTool> getTools(ReadonlyContext readonlyContext) {
      return Flowable.empty();
    }

    @Override
    public void close() {
      closeCount.incrementAndGet();
    }
  }

  private static BaseAgent closeRecordingAgent(String name, List<String> closed) {
    return new TestBaseAgent(name, "An agent.", null, null, Flowable::empty) {
      @Override
      public Completable close() {
        closed.add(name());
        return Completable.complete();
      }
    };
  }

  private static Node failingNode(Exception failure) {
    return new TestNode(
        "boom",
        (context, input) -> {
          context.state().put("partial_step", "done");
          return Flowable.error(failure);
        });
  }

  /** Returns a node that adds each input it runs on to {@code inputs} and emits nothing. */
  private static Node inputRecorder(List<Object> inputs) {
    return new TestNode(
        "solo",
        (context, input) -> {
          inputs.add(input);
          return Flowable.empty();
        });
  }

  private static Node countingNode(AtomicInteger runs) {
    return new TestNode(
        "solo",
        (context, input) -> {
          runs.incrementAndGet();
          return Flowable.empty();
        });
  }

  private static Content functionResponse(FunctionResponse response) {
    return Content.builder()
        .role("user")
        .parts(Part.builder().functionResponse(response).build())
        .build();
  }

  private static Content textWithFunctionResponse(FunctionResponse response) {
    return Content.builder()
        .role("user")
        .parts(Part.fromText("some text"), Part.builder().functionResponse(response).build())
        .build();
  }

  private static Event contentEvent(String text) {
    return Event.builder()
        .id(Event.generateEventId())
        .author("")
        .content(Content.fromParts(Part.fromText(text)))
        .build();
  }

  private static Event functionCallEvent(String callId) {
    return Event.builder()
        .id(Event.generateEventId())
        .author("")
        .content(
            Content.fromParts(
                Part.builder()
                    .functionCall(FunctionCall.builder().id(callId).name("tool").build())
                    .build()))
        .build();
  }

  /** Returns an event in which a node waits on the long-running call {@code callId}. */
  private static Event longRunningCallEvent(String callId) {
    return functionCallEvent(callId).toBuilder()
        .longRunningToolIds(ImmutableSet.of(callId))
        .build();
  }

  private static ImmutableList<String> ids(List<Event> events) {
    return events.stream().map(Event::id).collect(toImmutableList());
  }

  private static ImmutableList<String> texts(List<Event> events) {
    return events.stream().map(Event::stringifyContent).collect(toImmutableList());
  }

  /** Returns the contents of {@code model}'s last request as text. */
  private static String lastRequestText(TestLlm model) {
    return model.getLastRequest().contents().stream()
        .map(TestUtils::formatContent)
        .collect(joining("\n"));
  }

  /** Returns the branches that the content events of each author in {@code events} carry. */
  private static ImmutableSetMultimap<String, String> branchesByAuthor(List<Event> events) {
    return events.stream()
        .filter(event -> event.content().isPresent())
        .collect(toImmutableSetMultimap(Event::author, event -> event.branch().orElse("")));
  }

  private static LlmResponse transferTo(String agentName) {
    return createFunctionCallLlmResponse(
        "transfer-" + agentName, "transfer_to_agent", ImmutableMap.of("agent_name", agentName));
  }

  /** Returns a workflow that runs {@code node} beside another node, so on a sub-branch. */
  private static Workflow fannedOut(Node node) {
    return Workflow.builder()
        .name("flow")
        .edges(new Edge(Start.INSTANCE, node), new Edge(Start.INSTANCE, TestNode.of("sibling")))
        .build();
  }

  /**
   * Returns a node that runs {@code agent} and then a chat agent answering with {@code
   * reviewerModel}, both as its children on its own branch.
   */
  private static Node runsThenReviews(BaseAgent agent, TestLlm reviewerModel) {
    LlmAgent reviewer =
        createTestAgentBuilder(reviewerModel).name("reviewer").mode(AgentMode.CHAT).build();
    return dispatcher(
        "driver",
        (context, input) ->
            context.runNode(agent).ignoreElement().andThen(context.runNode(reviewer)).toFlowable());
  }

  /**
   * A plugin that records the events, run errors, and completed runs reported to it by the runner.
   */
  private static class RecordingPlugin extends BasePlugin {
    final List<Event> events = new ArrayList<>();
    final List<Throwable> runErrors = new ArrayList<>();
    int afterRunCount;

    RecordingPlugin() {
      super("recording");
    }

    @Override
    public Maybe<Event> onEventCallback(InvocationContext invocationContext, Event event) {
      events.add(event);
      return Maybe.empty();
    }

    @Override
    public Completable onRunErrorCallback(InvocationContext invocationContext, Throwable error) {
      runErrors.add(error);
      return Completable.complete();
    }

    @Override
    public Completable afterRunCallback(InvocationContext invocationContext) {
      afterRunCount++;
      return Completable.complete();
    }
  }
}
