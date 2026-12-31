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

import static com.google.adk.testing.ResumabilityTestUtils.approveConfirmation;
import static com.google.adk.testing.ResumabilityTestUtils.confirmingEchoFunctionTool;
import static com.google.adk.testing.ResumabilityTestUtils.functionResponseContent;
import static com.google.adk.testing.ResumabilityTestUtils.newSession;
import static com.google.adk.testing.ResumabilityTestUtils.reloadSession;
import static com.google.adk.testing.ResumabilityTestUtils.runTurn;
import static com.google.adk.testing.ResumabilityTestUtils.runTurnAskingConfirmation;
import static com.google.adk.testing.ResumabilityTestUtils.textAgent;
import static com.google.adk.testing.TestUtils.createEvent;
import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createSubAgent;
import static com.google.adk.testing.TestUtils.createTestAgent;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.adk.testing.TestUtils.simplifyEvents;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.stream;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Callbacks;
import com.google.adk.agents.Callbacks.AfterModelCallback;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequest;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.LoopAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.platform.UuidProvider;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.GetSessionConfig;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.ListEventsResponse;
import com.google.adk.sessions.ListSessionsResponse;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.sessions.State;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.adk.telemetry.Tracing;
import com.google.adk.testing.RecordingScheduler;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestUtils;
import com.google.adk.testing.TestUtils.EchoTool;
import com.google.adk.testing.TestUtils.FailingEchoTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.SetModelResponseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.truth.Correspondence;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.PartialArg;
import com.google.genai.types.Schema;
import com.google.genai.types.Transcription;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.functions.Consumer;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.processors.PublishProcessor;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import io.reactivex.rxjava3.subjects.MaybeSubject;
import io.reactivex.rxjava3.subjects.PublishSubject;
import io.reactivex.rxjava3.subjects.ReplaySubject;
import io.reactivex.rxjava3.subjects.Subject;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

@RunWith(JUnit4.class)
public final class RunnerTest {
  @Rule public final OpenTelemetryRule openTelemetryRule = OpenTelemetryRule.create();

  private final BasePlugin plugin = mockPlugin("test");

  private final Content pluginContent = createContent("from plugin");

  private final TestLlm testLlm = createTestLlm(createLlmResponse(createContent("from llm")));

  private final LlmAgent agent = createTestAgentBuilder(testLlm).build();

  private Runner runner;

  private Session session;

  private Tracer originalTracer;

  private final FailingEchoTool failingEchoTool = new FailingEchoTool();

  private final EchoTool echoTool = new EchoTool();

  private final TestLlm testLlmWithFunctionCall =
      createTestLlm(
          createLlmResponse(
              Content.builder()
                  .role("model")
                  .parts(
                      Part.builder()
                          .functionCall(
                              FunctionCall.builder()
                                  // Note: echoTool and failingEchoTool have the same name name
                                  .name(echoTool.name())
                                  .args(ImmutableMap.of("args_name", "args_value"))
                                  .build())
                          .build())
                  .build()),
          createLlmResponse(createContent("done")));

  private BasePlugin mockPlugin(String name) {
    // Need CALLS_REAL_METHODS to avoid NPE. The default implementation is only returning
    // Maybe.empty()
    BasePlugin plugin = mock(BasePlugin.class, CALLS_REAL_METHODS);
    when(plugin.getName()).thenReturn(name);
    return plugin;
  }

  @Before
  public void setUp() {
    this.originalTracer = Tracing.getTracer();
    Tracing.setTracerForTesting(openTelemetryRule.getOpenTelemetry().getTracer("RunnerTest"));
    this.runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    this.session = runner.sessionService().createSession("test", "user").blockingGet();
  }

  @After
  public void tearDown() {
    Tracing.setTracerForTesting(originalTracer);
  }

  @Test
  public void build_rootWithAMockLlmAgentSubAgent_keepsTheClassicFlow() {
    // A mock agent's fields stay null, as when a test mocks a subclass of LlmAgent.
    LlmAgent mockSubAgent = mock(LlmAgent.class);
    LlmAgent root =
        LlmAgent.builder()
            .name("root")
            .model(createTestLlm(createLlmResponse(createContent("hi"))))
            .subAgents(mockSubAgent)
            .build();

    Runner unused =
        Runner.builder().app(App.builder().name("test").rootAgent(root).build()).build();
  }

  @Test
  public void eventsCompaction_enabled() {
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(createContent("llm 1")),
            createLlmResponse(createContent("summary 1")),
            createLlmResponse(createContent("llm 2")),
            createLlmResponse(createContent("summary 2")));
    LlmAgent agent = createTestAgent(testLlm);

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(this.runner.appName())
                    .rootAgent(agent)
                    .eventsCompactionConfig(new EventsCompactionConfig(1, 0))
                    .build())
            .sessionService(this.runner.sessionService())
            .build();
    var events =
        runner.runAsync("user", session.id(), createContent("user 1")).toList().blockingGet();
    assertThat(simplifyEvents(events)).containsExactly("test agent: llm 1");

    events = runner.runAsync("user", session.id(), createContent("user 2")).toList().blockingGet();
    assertThat(simplifyEvents(events)).containsExactly("test agent: llm 2");

    Session updatedSession =
        runner
            .sessionService()
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(simplifyEvents(updatedSession.events()))
        .containsExactly(
            "user: user 1",
            "test agent: llm 1",
            "user: summary 1",
            "user: user 2",
            "test agent: llm 2",
            "user: summary 2");
  }

  @Test
  public void eventsCompaction_withNullOverlap_doesNotCompact() {
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(createContent("llm 1")), createLlmResponse(createContent("llm 2")));
    LlmAgent agent = createTestAgent(testLlm);

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(this.runner.appName())
                    .rootAgent(agent)
                    .eventsCompactionConfig(new EventsCompactionConfig(1, null, null, null, null))
                    .build())
            .sessionService(this.runner.sessionService())
            .build();

    var unused1 =
        runner.runAsync("user", session.id(), createContent("user 1")).toList().blockingGet();
    var unused2 =
        runner.runAsync("user", session.id(), createContent("user 2")).toList().blockingGet();

    Session updatedSession =
        runner
            .sessionService()
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(simplifyEvents(updatedSession.events()))
        .containsExactly("user: user 1", "test agent: llm 1", "user: user 2", "test agent: llm 2");
  }

  @Test
  public void eventsCompaction_withNullInterval_doesNotCompact() {
    TestLlm testLlm =
        createTestLlm(
            createLlmResponse(createContent("llm 1")), createLlmResponse(createContent("llm 2")));
    LlmAgent agent = createTestAgent(testLlm);

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(this.runner.appName())
                    .rootAgent(agent)
                    .eventsCompactionConfig(new EventsCompactionConfig(null, 0, null, null, null))
                    .build())
            .sessionService(this.runner.sessionService())
            .build();

    var unused1 =
        runner.runAsync("user", session.id(), createContent("user 1")).toList().blockingGet();
    var unused2 =
        runner.runAsync("user", session.id(), createContent("user 2")).toList().blockingGet();

    Session updatedSession =
        runner
            .sessionService()
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(simplifyEvents(updatedSession.events()))
        .containsExactly("user: user 1", "test agent: llm 1", "user: user 2", "test agent: llm 2");
  }

  @Test
  public void pluginDoesNothing() {
    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");
  }

  @Test
  public void beforeRunCallback_success() {
    when(plugin.beforeRunCallback(any())).thenReturn(Maybe.just(pluginContent));

    var events =
        runner
            .runAsync("user", session.id(), createContent("will not be processed"))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("model: from plugin");
  }

  @Test
  public void beforeRunCallback_error() {
    Exception exception = new Exception("test");
    when(plugin.beforeRunCallback(any())).thenReturn(Maybe.error(exception));

    runner
        .runAsync("user", session.id(), createContent("will not be processed"))
        .test()
        .assertError(exception);
  }

  @Test
  public void beforeRunCallback_multiplePluginsFirstOnly() {
    BasePlugin plugin1 = mockPlugin("test1");
    when(plugin1.beforeRunCallback(any())).thenReturn(Maybe.just(pluginContent));
    BasePlugin plugin2 = mockPlugin("test2");
    when(plugin2.beforeRunCallback(any())).thenReturn(Maybe.empty());

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin1, plugin2))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    var events =
        runner
            .runAsync("user", session.id(), createContent("will not be processed"))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("model: from plugin");
    verify(plugin2, never()).beforeRunCallback(any());
  }

  @Test
  public void beforeRunCallback_earlyExit_passesThroughOnEventThenPersists() {
    when(plugin.beforeRunCallback(any())).thenReturn(Maybe.just(pluginContent));
    when(plugin.onEventCallback(any(), any()))
        .thenAnswer(invocation -> {
          Event event = invocation.getArgument(1);
          return Maybe.just(
              event.toBuilder().author("plugin").content(createContent("from onEvent")).build());
        });

    List<Event> events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();
    Session persisted =
        runner
            .sessionService()
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("plugin: from onEvent");
    assertThat(simplifyEvents(persisted.events()))
        .containsExactly("user: from user", "plugin: from onEvent")
        .inOrder();
    assertThat(events).containsExactly(Iterables.getLast(persisted.events()));
    ArgumentCaptor<Event> eventCaptor = ArgumentCaptor.forClass(Event.class);
    verify(plugin).onEventCallback(any(), eventCaptor.capture());
    assertThat(eventCaptor.getValue().content()).hasValue(pluginContent);
  }

  @Test
  public void beforeRunCallback_earlyExit_onEventReplacementKeepsOriginalIdentity() {
    when(plugin.beforeRunCallback(any())).thenReturn(Maybe.just(pluginContent));
    // Built from scratch: no id, invocation id or author, and a wall-clock timestamp.
    when(plugin.onEventCallback(any(), any()))
        .thenReturn(Maybe.just(Event.builder().content(createContent("from onEvent")).build()));
    Runner deterministicRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .build();
    Session deterministicSession =
        deterministicRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        deterministicRunner
            .runAsync("user", deterministicSession.id(), createContent("from user"))
            .toList()
            .blockingGet();
    Event persisted =
        Iterables.getLast(
            deterministicRunner
                .sessionService()
                .listEvents("test", "user", deterministicSession.id())
                .blockingGet()
                .events());

    ArgumentCaptor<Event> eventCaptor = ArgumentCaptor.forClass(Event.class);
    verify(plugin).onEventCallback(any(), eventCaptor.capture());
    Event original = eventCaptor.getValue();
    assertThat(simplifyEvents(events)).containsExactly("model: from onEvent");
    assertThat(events).containsExactly(persisted);
    assertThat(persisted.id()).isEqualTo(original.id());
    assertThat(persisted.invocationId()).isEqualTo(original.invocationId());
    assertThat(persisted.timestamp()).isEqualTo(1234L);
  }

  @Test
  public void afterRunCallback_success() {
    when(plugin.afterRunCallback(any())).thenReturn(Completable.complete());

    var events =
        runner
            .runAsync("user", session.id(), createContent("will not be processed"))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");
    verify(plugin).afterRunCallback(any());
  }

  @Test
  public void afterRunCallback_error() {
    Exception exception = new Exception("test");

    when(plugin.afterRunCallback(any())).thenReturn(Completable.error(exception));

    runner
        .runAsync("user", session.id(), createContent("will not be processed"))
        .test()
        .assertError(exception);

    verify(plugin).afterRunCallback(any());
  }

  @Test
  public void onRunErrorCallback_isCalled() {
    Exception exception = new Exception("test run error");
    TestLlm failingTestLlm = createTestLlm(Flowable.error(exception));
    LlmAgent failingAgent = createTestAgentBuilder(failingTestLlm).build();

    Runner failingRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(failingAgent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .sessionService(this.runner.sessionService())
            .build();

    when(plugin.onRunErrorCallback(any(), any())).thenReturn(Completable.complete());

    failingRunner
        .runAsync("user", session.id(), createContent("from user"))
        .test()
        .assertError(exception);

    verify(plugin).onRunErrorCallback(any(), eq(exception));
  }

  @Test
  public void onUserMessageCallback_success() {
    when(plugin.onUserMessageCallback(any(), any())).thenReturn(Maybe.just(pluginContent));

    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");
    ArgumentCaptor<Content> contentCaptor = ArgumentCaptor.forClass(Content.class);
    verify(plugin).onUserMessageCallback(any(), contentCaptor.capture());
    assertThat(contentCaptor.getValue().parts().get().get(0).text()).hasValue("from user");
  }

  @Test
  public void beforeAgentCallback_success() {
    when(plugin.beforeAgentCallback(any(), any())).thenReturn(Maybe.just(pluginContent));

    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from plugin");
    verify(plugin).beforeAgentCallback(any(), any());
  }

  @Test
  public void afterAgentCallback_success() {
    when(plugin.afterAgentCallback(any(), any())).thenReturn(Maybe.just(pluginContent));

    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events))
        .containsExactly("test agent: from llm", "test agent: from plugin");
    verify(plugin).afterAgentCallback(any(), any());
  }

  @Test
  public void beforeModelCallback_success() {
    LlmResponse pluginResponse = createLlmResponse(createContent("from plugin"));

    when(plugin.beforeModelCallback(any(), any())).thenReturn(Maybe.just(pluginResponse));

    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from plugin");
    verify(plugin).beforeModelCallback(any(), any());
  }

  @Test
  public void afterModelCallback_success() {
    LlmResponse pluginResponse = createLlmResponse(createContent("from plugin"));

    when(plugin.afterModelCallback(any(), any())).thenReturn(Maybe.just(pluginResponse));

    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from plugin");
    verify(plugin).afterModelCallback(any(), any());
  }

  @Test
  public void onModelErrorCallback_success() {
    Exception exception = new Exception("test");
    LlmResponse pluginResponse = createLlmResponse(createContent("from plugin"));

    when(plugin.onModelErrorCallback(any(), any(), any())).thenReturn(Maybe.just(pluginResponse));

    TestLlm failingTestLlm = createTestLlm(Flowable.error(exception));
    LlmAgent agent = createTestAgentBuilder(failingTestLlm).build();

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from plugin");
    verify(plugin).onModelErrorCallback(any(), any(), any());
  }

  @Test
  public void onModelErrorCallback_error() {
    Exception exception = new Exception("test");

    when(plugin.onModelErrorCallback(any(), any(), any())).thenReturn(Maybe.empty());

    TestLlm failingTestLlm = createTestLlm(Flowable.error(exception));
    LlmAgent agent = createTestAgentBuilder(failingTestLlm).build();

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    runner.runAsync("user", session.id(), createContent("from user")).test().assertError(exception);

    verify(plugin).onModelErrorCallback(any(), any(), any());
  }

  @Test
  public void beforeToolCallback_success() {
    ImmutableMap<String, Object> pluginResponse = ImmutableMap.of("result", "from plugin");

    when(plugin.beforeToolCallback(any(), any(), any())).thenReturn(Maybe.just(pluginResponse));

    LlmAgent agent =
        createTestAgentBuilder(testLlmWithFunctionCall)
            .tools(ImmutableList.of(failingEchoTool))
            .build();

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events))
        .containsExactly(
            "test agent: FunctionCall(name=echo_tool, args={args_name=args_value})",
            "test agent: FunctionResponse(name=echo_tool, response={result=from plugin})",
            "test agent: done");
    verify(plugin).beforeToolCallback(any(), any(), any());
  }

  @Test
  public void afterToolCallback_success() {
    ImmutableMap<String, Object> pluginResponse = ImmutableMap.of("result", "from plugin");

    when(plugin.afterToolCallback(any(), any(), any(), any()))
        .thenReturn(Maybe.just(pluginResponse));

    LlmAgent agent =
        createTestAgentBuilder(testLlmWithFunctionCall).tools(ImmutableList.of(echoTool)).build();

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events))
        .containsExactly(
            "test agent: FunctionCall(name=echo_tool, args={args_name=args_value})",
            "test agent: FunctionResponse(name=echo_tool, response={result=from plugin})",
            "test agent: done");
    verify(plugin).afterToolCallback(any(), any(), any(), any());
  }

  @Test
  public void onToolErrorCallback_success() {
    ImmutableMap<String, Object> pluginResponse = ImmutableMap.of("result", "from plugin");

    when(plugin.onToolErrorCallback(any(), any(), any(), any()))
        .thenReturn(Maybe.just(pluginResponse));

    LlmAgent agent =
        createTestAgentBuilder(testLlmWithFunctionCall)
            .tools(ImmutableList.of(failingEchoTool))
            .build();

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    var events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events))
        .containsExactly(
            "test agent: FunctionCall(name=echo_tool, args={args_name=args_value})",
            "test agent: FunctionResponse(name=echo_tool, response={result=from plugin})",
            "test agent: done");
    verify(plugin).onToolErrorCallback(any(), any(), any(), any());
  }

  /**
   * Reproduces the real Vertex streaming (SSE) behavior for parallel function calls: the model
   * emits one partial event per tool as each call streams in, then a single final aggregated event
   * that carries all of the calls (reusing the same function-call IDs). Each tool must execute
   * exactly once -- the partial events are surfaced to consumers but skipped for execution (see the
   * {@code partial()} guard in {@code BaseLlmFlow}).
   */
  @Test
  public void runAsync_streamingPartialParallelFunctionCalls_executesEachToolExactlyOnce() {
    Part temperaturePart =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .id("adk-temperature-id")
                    .name("getTemperature")
                    .args(ImmutableMap.of("city", "London"))
                    .build())
            .build();
    Part conditionPart =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .id("adk-condition-id")
                    .name("getCondition")
                    .args(ImmutableMap.of("city", "London"))
                    .build())
            .build();

    // Turn 1 mirrors the real Vertex stream: a partial event for getTemperature, a partial event
    // for getCondition, then one aggregated (non-partial) event carrying both calls. Turn 2 is the
    // final text produced after both tools run.
    LlmResponse partialTemperature =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(temperaturePart).build())
            .partial(true)
            .build();
    LlmResponse partialCondition =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(conditionPart).build())
            .partial(true)
            .build();
    LlmResponse aggregated =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(temperaturePart, conditionPart).build())
            .partial(false)
            .build();
    TestLlm streamingTestLlm =
        createTestLlm(
            Flowable.just(partialTemperature, partialCondition, aggregated),
            Flowable.just(createTextLlmResponse("done")));

    CountingTool temperatureTool = new CountingTool("getTemperature");
    CountingTool conditionTool = new CountingTool("getCondition");
    LlmAgent agent =
        createTestAgentBuilder(streamingTestLlm)
            .tools(ImmutableList.of(temperatureTool, conditionTool))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                createContent("weather in London?"),
                RunConfig.builder().setStreamingMode(RunConfig.StreamingMode.SSE).build())
            .toList()
            .blockingGet();

    long partialFunctionCallEvents =
        events.stream()
            .filter(e -> !e.functionCalls().isEmpty() && e.partial().orElse(false))
            .count();
    long partialFunctionCalls =
        events.stream()
            .filter(e -> e.partial().orElse(false))
            .mapToLong(e -> e.functionCalls().size())
            .sum();
    long aggregatedFunctionCallEvents =
        events.stream()
            .filter(e -> !e.functionCalls().isEmpty() && !e.partial().orElse(false))
            .count();
    Event aggregatedEvent =
        events.stream()
            .filter(e -> !e.functionCalls().isEmpty() && !e.partial().orElse(false))
            .findFirst()
            .orElseThrow();
    List<String> aggregatedCallIds = new ArrayList<>();
    for (FunctionCall fc : aggregatedEvent.functionCalls()) {
      aggregatedCallIds.add(fc.id().orElseThrow());
    }
    long functionResponses = events.stream().mapToLong(e -> e.functionResponses().size()).sum();

    // Two partial function-call events (one per tool) are surfaced to consumers ...
    assertThat(partialFunctionCallEvents).isEqualTo(2);
    assertThat(partialFunctionCalls).isEqualTo(2);
    // ... followed by exactly one final aggregated event that carries BOTH calls ...
    assertThat(aggregatedFunctionCallEvents).isEqualTo(1);
    assertThat(aggregatedEvent.functionCalls()).hasSize(2);
    // ... whose function-call IDs match the ones streamed in the partial events ...
    assertThat(aggregatedCallIds).containsExactly("adk-temperature-id", "adk-condition-id");
    // ... but each tool is executed exactly once (partial events are skipped) ...
    assertThat(temperatureTool.callCount.get()).isEqualTo(1);
    assertThat(conditionTool.callCount.get()).isEqualTo(1);
    // ... producing exactly two function responses (one per call).
    assertThat(functionResponses).isEqualTo(2);
  }

  /** A tool that records how many times it is actually executed. */
  private static final class CountingTool extends BaseTool {
    final AtomicInteger callCount = new AtomicInteger(0);

    CountingTool(String name) {
      super(name, "counts invocations");
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
      return Optional.of(FunctionDeclaration.builder().name(name()).build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      callCount.incrementAndGet();
      return Single.just(ImmutableMap.of("forecast", "sunny"));
    }
  }

  @Test
  public void onToolErrorCallback_error() {
    when(plugin.onToolErrorCallback(any(), any(), any(), any())).thenReturn(Maybe.empty());

    LlmAgent agent =
        createTestAgentBuilder(testLlmWithFunctionCall)
            .tools(ImmutableList.of(failingEchoTool))
            .build();

    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    runner
        .runAsync("user", session.id(), createContent("from user"))
        .test()
        .assertError(RuntimeException.class);

    verify(plugin).onToolErrorCallback(any(), any(), any(), any());
  }

  @Test
  public void onEventCallback_success() {
    when(plugin.onEventCallback(any(), any()))
        .thenReturn(Maybe.just(TestUtils.createEvent("form plugin")));

    List<Event> events =
        runner.runAsync("user", session.id(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("author: content for event form plugin");

    verify(plugin).onEventCallback(any(), any());
  }

  @Test
  public void callbackContextData_preservedAcrossInvocation() {
    String testKey = "testKey";
    String testValue = "testValue";

    when(plugin.onUserMessageCallback(any(), any()))
        .thenAnswer(
            invocation -> {
              InvocationContext context = invocation.getArgument(0);
              context.callbackContextData().put(testKey, testValue);
              return Maybe.empty();
            });

    ArgumentCaptor<InvocationContext> contextCaptor =
        ArgumentCaptor.forClass(InvocationContext.class);
    when(plugin.afterRunCallback(contextCaptor.capture())).thenReturn(Completable.complete());

    var unused =
        runner.runAsync("user", session.id(), createContent("test")).toList().blockingGet();

    assertThat(contextCaptor.getValue().callbackContextData()).containsEntry(testKey, testValue);
  }

  @Test
  public void runAsync_agentCopiesCallbackContextData_toolCallingSubAgentCompletes() {
    LlmAgent worker =
        createTestAgentBuilder(testLlmWithFunctionCall).tools(ImmutableList.of(echoTool)).build();
    // Copies before the Runner has persisted any event, like an agent isolating per-shard data.
    BaseAgent copier =
        new BaseAgent(
            "copier",
            "runs the worker on a copy of callbackContextData",
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of()) {
          @Override
          protected Flowable<Event> runAsyncImpl(InvocationContext context) {
            InvocationContext copy =
                context.toBuilder()
                    .callbackContextData(new ConcurrentHashMap<>(context.callbackContextData()))
                    .build();
            return worker.runAsync(copy);
          }

          @Override
          protected Flowable<Event> runLiveImpl(InvocationContext context) {
            return runAsyncImpl(context);
          }
        };
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(copier).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), createContent("from user"))
            // Fail fast if the worker's await never sees the Runner's marks, instead of hanging.
            .timeout(10, SECONDS)
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events))
        .containsExactly(
            "test agent: FunctionCall(name=echo_tool, args={args_name=args_value})",
            "test agent: FunctionResponse(name=echo_tool,"
                + " response={result={args_name=args_value}})",
            "test agent: done");
  }

  @Test
  public void runAsync_passesSessionSnapshotToPersistenceService() {
    BaseSessionService mockSessionService = mock(BaseSessionService.class);
    Event agentEvent = Event.builder().id("agent-event").author("agent").build();

    // Mock agent to return one event
    BaseAgent mockAgent = mock(BaseAgent.class);
    when(mockAgent.runAsync(any())).thenReturn(Flowable.just(agentEvent));

    // Mock session service
    Session testSession = Session.builder("session-id").appName("test").userId("user").build();
    when(mockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenReturn(Maybe.just(testSession));
    when(mockSessionService.appendEvent(any(), any())).thenReturn(Single.just(agentEvent));

    Runner runnerWithMockService =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(mockAgent).build())
            .sessionService(mockSessionService)
            .build();

    var unused =
        runnerWithMockService
            .runAsync("user", "session-id", createContent("start"))
            .toList()
            .blockingGet();

    ArgumentCaptor<Session> sessionCaptor = ArgumentCaptor.forClass(Session.class);
    ArgumentCaptor<Event> eventCaptor = ArgumentCaptor.forClass(Event.class);

    // We expect 2 calls to appendEvent: one for user message, one for agent response.
    verify(mockSessionService, times(2))
        .appendEvent(sessionCaptor.capture(), eventCaptor.capture());

    List<Session> capturedSessions = sessionCaptor.getAllValues();

    // The second call should be for the agent response
    Session sessionForAgentEvent = capturedSessions.get(1);

    assertThat(sessionForAgentEvent.id()).isEqualTo("session-id");

    // Verify it is a snapshot (does not contain the agent event itself)
    assertThat(sessionForAgentEvent.events()).doesNotContain(agentEvent);
  }

  @Test
  public void runAsync_multiEventExecution_lastUpdateTimeProgresses() throws Exception {
    BaseSessionService mockSessionService = mock(BaseSessionService.class);

    Event event1 = Event.builder().id("event-1").author("agent").timestamp(200).build();
    Event event2 = Event.builder().id("event-2").author("agent").timestamp(300).build();

    BaseAgent mockAgent = mock(BaseAgent.class);
    when(mockAgent.runAsync(any())).thenReturn(Flowable.just(event1, event2));

    // Initial session with timestamp 100
    Session testSession =
        Session.builder("session-id")
            .appName("test")
            .userId("user")
            .lastUpdateTime(Instant.ofEpochMilli(100))
            .build();

    when(mockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenReturn(Maybe.just(testSession));

    // Mock appendEvent to return the event passed to it and capture timestamps
    List<Instant> capturedTimestamps = new ArrayList<>();
    when(mockSessionService.appendEvent(any(), any()))
        .thenAnswer(
            invocation -> {
              Session s = invocation.getArgument(0);
              Event e = invocation.getArgument(1);
              capturedTimestamps.add(s.lastUpdateTime());
              if (!Objects.equals(e.author(), "user")) {
                s.lastUpdateTime(Instant.ofEpochMilli(e.timestamp()));
              }
              return Single.just(e);
            });

    Runner runnerWithMockService =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(mockAgent).build())
            .sessionService(mockSessionService)
            .build();

    var unused =
        runnerWithMockService
            .runAsync("user", "session-id", createContent("start"))
            .toList()
            .blockingGet();

    ArgumentCaptor<Session> sessionCaptor = ArgumentCaptor.forClass(Session.class);
    ArgumentCaptor<Event> eventCaptor = ArgumentCaptor.forClass(Event.class);

    // We expect 3 calls to appendEvent:
    // 1 for user message
    // 2 for agent events (event1, event2)
    verify(mockSessionService, times(3))
        .appendEvent(sessionCaptor.capture(), eventCaptor.capture());

    // Verify timestamp for event1 call is the initial timestamp (100)
    assertThat(capturedTimestamps.get(1)).isEqualTo(Instant.ofEpochMilli(100));

    // Verify timestamp for event2 call is the timestamp of event1 (200)
    assertThat(capturedTimestamps.get(2)).isEqualTo(Instant.ofEpochMilli(200));
  }

  @Test
  public void runAsync_releasesLongCancelledQueueWithoutRecursion() {
    PublishProcessor<LlmResponse> firstResponse = PublishProcessor.create();
    AtomicInteger calls = new AtomicInteger();
    TestLlm model =
        new TestLlm(() ->
            calls.getAndIncrement() == 0
                ? firstResponse
                : Flowable.just(createTextLlmResponse("last done")));
    runner =
        Runner.builder()
            .agent(createTestAgent(model))
            .appName("test")
            .sessionService(runner.sessionService())
            .build();
    TestSubscriber<Event> first =
        runner
            .runAsync("user", session.id(), createContent("first").toBuilder().role("user").build())
            .test();
    TestSubscriber<Event> last = new TestSubscriber<>();
    try {
      for (int i = 0; i < 10_000; i++) {
        runner
            .runAsync(
                "user", session.id(), createContent("cancelled").toBuilder().role("user").build())
            .test()
            .cancel();
        assertThat(model.getRequests()).hasSize(1);
      }
      runner
          .runAsync("user", session.id(), createContent("last").toBuilder().role("user").build())
          .subscribe(last);
      assertThat(model.getRequests()).hasSize(1);
      firstResponse.onNext(createTextLlmResponse("first done"));
      firstResponse.onComplete();
      first.assertComplete().assertNoErrors();
      last.awaitDone(10, SECONDS).assertComplete().assertNoErrors();
      assertThat(model.getRequests()).hasSize(2);
      assertThat(
              model.getRequests().get(1).contents().stream()
                  .flatMap(content -> content.parts().stream().flatMap(List::stream))
                  .flatMap(part -> part.text().stream())
                  .toList())
          .containsExactly("first", "first done", "last")
          .inOrder();
    } finally {
      first.cancel();
      last.cancel();
    }
  }

  @Test
  public void runAsync_cancelledQueuedRun_canBlockOnFollowUp() throws Exception {
    assertCancelledQueuedRunCanBlockOnFollowUp(false);
  }

  @Test
  public void runAsync_cancelledQueuedRunWithSuccessor_canBlockOnFollowUp() throws Exception {
    assertCancelledQueuedRunCanBlockOnFollowUp(true);
  }

  private void assertCancelledQueuedRunCanBlockOnFollowUp(boolean queueSuccessor) throws Exception {
    PublishProcessor<LlmResponse> firstResponse = PublishProcessor.create();
    AtomicInteger calls = new AtomicInteger();
    TestLlm model =
        new TestLlm(() ->
            calls.getAndIncrement() == 0
                ? firstResponse
                : Flowable.just(createTextLlmResponse("done")));
    runner =
        Runner.builder()
            .agent(createTestAgent(model))
            .appName("test")
            .sessionService(runner.sessionService())
            .build();
    TestSubscriber<Event> first = runner.runAsync("user", session.id(), createContent("A")).test();
    CountDownLatch finished = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Disposable second =
        runner
            .runAsync("user", session.id(), createContent("B"))
            .firstElement()
            .subscribe(
                event -> {
                  try {
                    List<Event> followUp =
                        runner
                            .runAsync("user", session.id(), createContent("C"))
                            .timeout(2, SECONDS)
                            .toList()
                            .blockingGet();
                    assertThat(followUp).isNotEmpty();
                  } catch (Throwable error) {
                    failure.set(error);
                  } finally {
                    finished.countDown();
                  }
                },
                error -> {
                  failure.set(error);
                  finished.countDown();
                });
    TestSubscriber<Event> successor =
        queueSuccessor
            ? runner.runAsync("user", session.id(), createContent("queued")).test()
            : null;
    Thread release = new Thread(firstResponse::onComplete);
    release.setDaemon(true);
    try {
      release.start();
      assertThat(finished.await(5, SECONDS)).isTrue();
      assertThat(failure.get()).isNull();
      if (successor != null) {
        successor.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
      }
    } finally {
      first.cancel();
      second.dispose();
      if (successor != null) {
        successor.cancel();
      }
      release.join(5000);
    }
  }

  @Test
  public void runAsync_cancelActiveRun_releasesSuccessorWhileCallbackIsBlocked() throws Exception {
    assertCancellingBlockedRunReleasesSuccessor(false);
    assertCancellingBlockedRunReleasesSuccessor(true);
  }

  private void assertCancellingBlockedRunReleasesSuccessor(boolean queued) throws Exception {
    PublishProcessor<LlmResponse> firstResponse = PublishProcessor.create();
    AtomicInteger calls = new AtomicInteger();
    TestLlm model =
        new TestLlm(() ->
            queued && calls.getAndIncrement() == 0
                ? firstResponse
                : Flowable.just(createTextLlmResponse("done")));
    Runner local =
        Runner.builder()
            .agent(createTestAgent(model))
            .appName("test")
            .sessionService(runner.sessionService())
            .build();
    TestSubscriber<Event> first =
        queued ? local.runAsync("user", session.id(), createContent("A")).test() : null;
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch unblock = new CountDownLatch(1);
    TestSubscriber<Event> blocked = new TestSubscriber<>();
    Flowable<Event> work =
        local
            .runAsync("user", session.id(), createContent("B"))
            .doOnNext(event -> {
              entered.countDown();
              assertThat(unblock.await(10, SECONDS)).isTrue();
            });
    Thread start =
        new Thread(() -> {
          if (queued) {
            firstResponse.onComplete();
          } else {
            work.subscribe(blocked);
          }
        });
    start.setDaemon(true);
    if (queued) {
      work.subscribe(blocked);
    }
    TestSubscriber<Event> successor = new TestSubscriber<>();
    try {
      start.start();
      assertThat(entered.await(5, SECONDS)).isTrue();
      local.runAsync("user", session.id(), createContent("C")).subscribe(successor);
      blocked.cancel();
      successor.awaitDone(2, SECONDS).assertComplete().assertNoErrors();
    } finally {
      unblock.countDown();
      blocked.cancel();
      successor.cancel();
      if (first != null) {
        first.cancel();
      }
      start.join(5000);
    }
  }

  @Test
  public void runAsync_releasesSynchronousQueuedRunsInOrderWithoutRecursion() {
    CompletableSubject release = CompletableSubject.create();
    AtomicInteger calls = new AtomicInteger();
    BaseAgent ordered =
        new BaseAgent(
            "ordered",
            "checks run order",
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of()) {
          @Override
          protected Flowable<Event> runAsyncImpl(InvocationContext context) {
            String message =
                context
                    .userContent()
                    .orElseThrow()
                    .parts()
                    .orElseThrow()
                    .get(0)
                    .text()
                    .orElseThrow();
            Flowable<Event> execution =
                Flowable.defer(() -> {
                  assertThat(message).isEqualTo(Integer.toString(calls.getAndIncrement()));
                  return Flowable.empty();
                });
            return message.equals("0") ? release.andThen(execution) : execution;
          }

          @Override
          protected Flowable<Event> runLiveImpl(InvocationContext context) {
            return runAsyncImpl(context);
          }
        };
    runner =
        Runner.builder()
            .agent(ordered)
            .appName("test")
            .sessionService(runner.sessionService())
            .build();
    List<TestSubscriber<Event>> runs = new ArrayList<>();
    try {
      for (int i = 0; i < 10_000; i++) {
        runs.add(runner.runAsync("user", session.id(), createContent(Integer.toString(i))).test());
      }
      assertThat(calls.get()).isEqualTo(0);
      release.onComplete();
      for (TestSubscriber<Event> run : runs) {
        run.awaitDone(10, SECONDS).assertComplete().assertNoErrors();
      }
      assertThat(calls.get()).isEqualTo(runs.size());
    } finally {
      for (TestSubscriber<Event> run : runs) {
        run.cancel();
      }
    }
  }

  @Test
  public void runAsync_concurrentCalls_staleRead() {
    // The second run starts on another thread, so a replayed append also releases its saves.
    assertSecondConcurrentCallReadsFirstMessage(ReplaySubject.createWithSize(1), 1, null);
  }

  @Test
  public void runAsync_concurrentCallsWithTrampolineScheduler_staleRead() {
    // Each release completes one save in order: two for the first run, then two for the second.
    assertSecondConcurrentCallReadsFirstMessage(
        PublishSubject.create(), 4, Schedulers.trampoline());
  }

  private void assertSecondConcurrentCallReadsFirstMessage(
      Subject<Event> appendSubject, int releases, @Nullable Scheduler scheduler) {
    BaseSessionService mockSessionService = mock(BaseSessionService.class);
    Event agentEvent = Event.builder().id("agent-event").author("agent").build();

    BaseAgent mockAgent = mock(BaseAgent.class);
    when(mockAgent.runAsync(any())).thenReturn(Flowable.just(agentEvent));

    Session initialSession = Session.builder("session-id").appName("test").userId("user").build();
    AtomicReference<Session> dbSession = new AtomicReference<>(initialSession);

    when(mockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenAnswer(invocation -> Maybe.just(dbSession.get()));

    when(mockSessionService.appendEvent(any(), any()))
        .thenAnswer(
            invocation -> {
              Session s = invocation.getArgument(0);
              Event e = invocation.getArgument(1);
              return appendSubject
                  .firstOrError()
                  .doOnSuccess(
                      event -> {
                        s.addEvent(e);
                        if (e.actions() != null && e.actions().stateDelta() != null) {
                          s.state().putAll(e.actions().stateDelta());
                        }
                        List<Event> newEvents = new ArrayList<>(s.immutableEvents());
                        Session updated =
                            Session.builder(s.id())
                                .appName(s.appName())
                                .userId(s.userId())
                                .state(s.state())
                                .events(newEvents)
                                .build();
                        dbSession.set(updated);
                      });
            });

    Runner runnerWithMockService =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(mockAgent).build())
            .sessionService(mockSessionService)
            .scheduler(scheduler)
            .build();

    TestSubscriber<Event> subscriber1 = new TestSubscriber<>();
    runnerWithMockService
        .runAsync("user", "session-id", createContent("message 1"))
        .subscribe(subscriber1);

    TestSubscriber<Event> subscriber2 = new TestSubscriber<>();
    runnerWithMockService
        .runAsync("user", "session-id", createContent("message 2"))
        .subscribe(subscriber2);

    for (int i = 0; i < releases; i++) {
      appendSubject.onNext(agentEvent);
    }

    subscriber1.awaitDone(5, SECONDS);
    subscriber2.awaitDone(5, SECONDS);

    ArgumentCaptor<InvocationContext> contextCaptor =
        ArgumentCaptor.forClass(InvocationContext.class);
    verify(mockAgent, times(2)).runAsync(contextCaptor.capture());

    List<InvocationContext> capturedContexts = contextCaptor.getAllValues();
    InvocationContext context2 = capturedContexts.get(1);

    assertThat(simplifyEvents(context2.session().events())).contains("user: message 1");
  }

  @Test
  public void runAsync_concurrentCalls_firstFails_secondSucceeds() throws Exception {
    BaseSessionService mockSessionService = mock(BaseSessionService.class);
    Event agentEvent = Event.builder().id("agent-event").author("agent").build();

    BaseAgent mockAgent = mock(BaseAgent.class);
    when(mockAgent.runAsync(any()))
        .thenReturn(Flowable.error(new RuntimeException("Agent failed")))
        .thenReturn(Flowable.just(agentEvent));

    Session initialSession = Session.builder("session-id").appName("test").userId("user").build();
    AtomicReference<Session> dbSession = new AtomicReference<>(initialSession);

    when(mockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenAnswer(invocation -> Maybe.just(dbSession.get()));

    when(mockSessionService.appendEvent(any(), any()))
        .thenAnswer(
            invocation -> {
              Session s = invocation.getArgument(0);
              Event e = invocation.getArgument(1);
              List<Event> newEvents = new ArrayList<>(s.events());
              newEvents.add(e);
              Session updated =
                  Session.builder(s.id())
                      .appName(s.appName())
                      .userId(s.userId())
                      .state(s.state())
                      .events(newEvents)
                      .build();
              dbSession.set(updated);
              return Single.just(e);
            });

    Runner runnerWithMockService =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(mockAgent).build())
            .sessionService(mockSessionService)
            .build();

    TestSubscriber<Event> subscriber1 = new TestSubscriber<>();
    runnerWithMockService
        .runAsync("user", "session-id", createContent("message 1"))
        .subscribe(subscriber1);

    TestSubscriber<Event> subscriber2 = new TestSubscriber<>();
    runnerWithMockService
        .runAsync("user", "session-id", createContent("message 2"))
        .subscribe(subscriber2);

    subscriber1.awaitDone(5, SECONDS);
    subscriber2.awaitDone(5, SECONDS);

    subscriber1.assertError(RuntimeException.class);
    subscriber2.assertComplete();
    subscriber2.assertValue(agentEvent);
  }

  /**
   * A slow appendEvent must not let the next LLM step start with a stale session missing the
   * previous step's function-response event.
   */
  @Test
  public void runAsync_slowAppendEvent_doesNotCauseStaleSessionInNextStep() throws Exception {
    TestLlm raceTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse("call_1", echoTool.name(), ImmutableMap.of("arg", "v1")),
            createTextLlmResponse("done"));

    LlmAgent agentForRace =
        createTestAgentBuilder(raceTestLlm).tools(ImmutableList.of(echoTool)).build();

    BaseSessionService delayedSessionService =
        new AppendDelayingSessionService(new InMemorySessionService(), 50);

    Runner runnerForRace =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agentForRace).build())
            .sessionService(delayedSessionService)
            .build();
    Session raceSession =
        runnerForRace.sessionService().createSession("test", "user").blockingGet();

    var unused =
        runnerForRace
            .runAsync("user", raceSession.id(), createContent("start"))
            .toList()
            .blockingGet();

    ImmutableList<LlmRequest> requests = raceTestLlm.getRequests();
    assertThat(requests).hasSize(2);

    // Second LLM request must see the function response from step 1.
    boolean foundToolResponse =
        requests.get(1).contents().stream()
            .flatMap(c -> c.parts().stream().flatMap(List::stream))
            .anyMatch(part -> part.functionResponse().isPresent());
    assertThat(foundToolResponse).isTrue();
  }

  /**
   * Ensures a slow appendEvent does not let a transfer target build its request from a stale
   * session, in either direction: the sub-agent must see the root's transfer, and after the
   * transfer back the root must see its own transfer response.
   */
  @Test
  public void runAsync_slowAppendEvent_doesNotCauseStaleSessionInTransferTarget() throws Exception {
    TestLlm subTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call_sub", "transfer_to_agent", ImmutableMap.of("agent_name", "test agent")));
    LlmAgent subAgent = createTestAgentBuilder(subTestLlm).name("sub_agent").build();

    TestLlm rootTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call_root", "transfer_to_agent", ImmutableMap.of("agent_name", "sub_agent")),
            createTextLlmResponse("done"));

    LlmAgent rootAgent = createTestAgentBuilder(rootTestLlm).subAgents(subAgent).build();

    Runner runnerForRace =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(rootAgent).build())
            .sessionService(new AppendDelayingSessionService(new InMemorySessionService(), 50))
            .build();
    Session raceSession =
        runnerForRace.sessionService().createSession("test", "user").blockingGet();

    var unused =
        runnerForRace
            .runAsync("user", raceSession.id(), createContent("start"))
            .toList()
            .blockingGet();

    // The root's transfer reaches the sub-agent as relayed text, since another agent authored it.
    ImmutableList<LlmRequest> subRequests = subTestLlm.getRequests();
    assertThat(subRequests).hasSize(1);
    assertThat(
            subRequests.get(0).contents().stream()
                .flatMap(c -> c.parts().stream().flatMap(List::stream))
                .flatMap(part -> part.text().stream())
                .collect(toImmutableList()))
        .comparingElementsUsing(
            Correspondence.<String, String>from(String::startsWith, "starts with"))
        .contains("[test agent] `transfer_to_agent` tool returned result:");

    // After the transfer back, the root must see its own transfer response.
    ImmutableList<LlmRequest> rootRequests = rootTestLlm.getRequests();
    assertThat(rootRequests).hasSize(2);
    assertThat(
            rootRequests.get(1).contents().stream()
                .flatMap(c -> c.parts().stream().flatMap(List::stream))
                .flatMap(part -> part.functionResponse().flatMap(FunctionResponse::id).stream())
                .collect(toImmutableList()))
        .contains("call_root");
    assertThat(Iterables.getLast(rootRequests.get(1).contents()).role()).hasValue("user");
  }

  /**
   * A streamed reply's partial chunks share the id of its complete event but are never appended, so
   * they must not release the wait on that event: a transfer it carries must still reach a target
   * that sees the reply.
   */
  @Test
  public void runAsync_slowAppendEvent_streamedReplyTransfer_targetSeesTheReply() {
    TestLlm subTestLlm = createTestLlm(createTextLlmResponse("sub response"));
    LlmAgent subAgent = createTestAgentBuilder(subTestLlm).name("sub_agent").build();
    LlmResponse partialReply =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(Part.fromText("Handing")).build())
            .partial(true)
            .build();
    LlmResponse completeReply = createTextLlmResponse("Handing off");
    AfterModelCallback transferOnCompleteReply =
        (ctx, response) -> {
          if (!response.partial().orElse(false)) {
            ctx.eventActions().setTransferToAgent(subAgent.name());
          }
          return Maybe.empty();
        };
    LlmAgent rootAgent =
        createTestAgentBuilder(createTestLlm(Flowable.just(partialReply, completeReply)))
            .subAgents(subAgent)
            .afterModelCallback(ImmutableList.of(transferOnCompleteReply))
            .build();
    Runner runnerForRace =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(rootAgent).build())
            .sessionService(new AppendDelayingSessionService(new InMemorySessionService(), 50))
            .build();
    Session raceSession =
        runnerForRace.sessionService().createSession("test", "user").blockingGet();

    var unused =
        runnerForRace
            .runAsync(
                "user",
                raceSession.id(),
                createContent("start"),
                RunConfig.builder().streamingMode(RunConfig.StreamingMode.SSE).build())
            .toList()
            .blockingGet();

    ImmutableList<LlmRequest> subRequests = subTestLlm.getRequests();
    assertThat(subRequests).hasSize(1);
    assertThat(
            subRequests.get(0).contents().stream()
                .flatMap(c -> c.parts().stream().flatMap(List::stream))
                .flatMap(part -> part.text().stream())
                .collect(toImmutableList()))
        .comparingElementsUsing(Correspondence.<String, String>from(String::contains, "contains"))
        .contains("Handing off");
  }

  /** A transfer set before the model call rides every chunk of the reply, but runs only once. */
  @Test
  public void runAsync_transferSetBeforeModelCall_streamedReply_runsTheTargetOnce() {
    TestLlm subTestLlm = createTestLlm(createTextLlmResponse("sub response"));
    LlmAgent subAgent = createTestAgentBuilder(subTestLlm).name("sub_agent").build();
    Callbacks.BeforeModelCallback transferBeforeModelCall =
        (ctx, request) -> {
          ctx.eventActions().setTransferToAgent(subAgent.name());
          return Maybe.empty();
        };
    LlmAgent rootAgent =
        createTestAgentBuilder(
                createTestLlm(
                    Flowable.just(
                        partialTextResponse("Hand"),
                        partialTextResponse("ing"),
                        createTextLlmResponse("Handing off"))))
            .subAgents(subAgent)
            .beforeModelCallback(ImmutableList.of(transferBeforeModelCall))
            .build();
    Runner transferRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session transferSession =
        transferRunner.sessionService().createSession("test", "user").blockingGet();

    var unused =
        transferRunner
            .runAsync(
                "user",
                transferSession.id(),
                createContent("start"),
                RunConfig.builder().streamingMode(RunConfig.StreamingMode.SSE).build())
            .toList()
            .blockingGet();

    assertThat(subTestLlm.getRequests()).hasSize(1);
  }

  /**
   * Two complete replies of one call carry the same transfer, which must leave the target owning
   * the next turn and the session with its state.
   */
  @Test
  public void runAsync_transferSetBeforeModelCall_twoRepliesInOneCall_targetOwnsTheNextTurn() {
    TestLlm subTestLlm =
        createTestLlm(
            Flowable.just(createTextLlmResponse("sub response 1")),
            Flowable.just(createTextLlmResponse("sub response 2")),
            Flowable.just(createTextLlmResponse("sub response 3")));
    LlmAgent subAgent =
        createTestAgentBuilder(subTestLlm)
            .name("sub_agent")
            .beforeModelCallback((ctx, request) -> {
              ctx.state().put("phase", "handled_by_sub");
              return Maybe.empty();
            })
            .build();
    // The aggregated text, then a final response with no parts, as ChatCompletions streams.
    LlmResponse finalResponse =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(ImmutableList.of()).build())
            .finishReason(new FinishReason(FinishReason.Known.STOP))
            .build();
    TestLlm rootTestLlm =
        createTestLlm(
            Flowable.just(
                partialTextResponse("Hand"), createTextLlmResponse("Handing off"), finalResponse),
            Flowable.just(createTextLlmResponse("root response")));
    LlmAgent rootAgent =
        createTestAgentBuilder(rootTestLlm)
            .name("root_agent")
            .subAgents(subAgent)
            .beforeModelCallback((ctx, request) -> {
              ctx.state().put("phase", "routing");
              ctx.eventActions().setTransferToAgent(subAgent.name());
              return Maybe.empty();
            })
            .build();
    Runner transferRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session transferSession =
        transferRunner.sessionService().createSession("test", "user").blockingGet();
    RunConfig sse = RunConfig.builder().streamingMode(RunConfig.StreamingMode.SSE).build();

    var unused =
        transferRunner
            .runAsync("user", transferSession.id(), createContent("start"), sse)
            .toList()
            .blockingGet();
    Session afterFirstTurn =
        transferRunner
            .sessionService()
            .getSession("test", "user", transferSession.id(), Optional.empty())
            .blockingGet();
    List<Event> secondTurn =
        transferRunner
            .runAsync("user", transferSession.id(), createContent("follow up"), sse)
            .toList()
            .blockingGet();

    assertThat(afterFirstTurn.state()).containsEntry("phase", "handled_by_sub");
    assertThat(secondTurn.get(0).author()).isEqualTo("sub_agent");
    assertThat(rootTestLlm.getRequests()).hasSize(1);
  }

  /**
   * Each streamed reply carries its own id, which the call_llm span records for the call's last
   * reply, and a tool response the id its execute_tool span records.
   */
  @Test
  public void runAsync_streamedToolCallAndReply_carryTheEventIdsOfTheirSpans() {
    LlmResponse toolCall =
        createLlmResponse(
            Content.builder()
                .role("model")
                .parts(Part.fromFunctionCall(echoTool.name(), ImmutableMap.of("arg", "v")))
                .build());
    // The first call streams text, completes it, then completes a tool call, as ChatCompletions
    // does when a reply has both.
    TestLlm streamingLlm =
        createTestLlm(
            Flowable.just(
                partialTextResponse("Checking"), createTextLlmResponse("Checking"), toolCall),
            Flowable.just(partialTextResponse("Do"), createTextLlmResponse("Done")));
    LlmAgent streamingAgent =
        createTestAgentBuilder(streamingLlm).tools(ImmutableList.of(echoTool)).build();
    Runner streamingRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(streamingAgent).build()).build();
    Session streamingSession =
        streamingRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        streamingRunner
            .runAsync(
                "user",
                streamingSession.id(),
                createContent("hi"),
                RunConfig.builder().streamingMode(RunConfig.StreamingMode.SSE).build())
            .toList()
            .blockingGet();

    // Checking (partial), Checking, the tool call, the tool response, Do (partial), Done.
    assertThat(events).hasSize(6);
    String textId = events.get(1).id();
    String toolCallId = events.get(2).id();
    String toolResponseId = events.get(3).id();
    String answerId = events.get(5).id();
    assertThat(events.get(0).id()).isEqualTo(textId);
    assertThat(toolCallId).isNotEqualTo(textId);
    assertThat(events.get(4).id()).isEqualTo(answerId);
    assertThat(eventIdsOfSpans("call_llm")).containsExactly(toolCallId, answerId);
    assertThat(eventIdsOfSpans("execute_tool " + echoTool.name())).containsExactly(toolResponseId);
    Session stored =
        streamingRunner
            .sessionService()
            .getSession("test", "user", streamingSession.id(), Optional.empty())
            .blockingGet();
    assertThat(ids(stored.immutableEvents())).containsNoDuplicates();
  }

  /** A usage-only chunk after a reply carries no event, so the span keeps the reply's id. */
  @Test
  public void runAsync_usageOnlyChunkAfterReply_callLlmSpanKeepsTheReplyId() {
    LlmResponse usageOnlyResponse =
        LlmResponse.builder()
            .usageMetadata(
                GenerateContentResponseUsageMetadata.builder().totalTokenCount(7).build())
            .partial(true)
            .build();
    TestLlm streamingLlm =
        createTestLlm(
            Flowable.just(
                partialTextResponse("Do"), createTextLlmResponse("Done"), usageOnlyResponse));
    Runner streamingRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(createTestAgentBuilder(streamingLlm).build())
                    .build())
            .build();
    Session streamingSession =
        streamingRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        streamingRunner
            .runAsync(
                "user",
                streamingSession.id(),
                createContent("hi"),
                RunConfig.builder().streamingMode(RunConfig.StreamingMode.SSE).build())
            .toList()
            .blockingGet();

    assertThat(events).hasSize(2);
    assertThat(eventIdsOfSpans("call_llm")).containsExactly(events.get(1).id());
  }

  private static LlmResponse partialTextResponse(String text) {
    return LlmResponse.builder()
        .content(Content.builder().role("model").parts(Part.fromText(text)).build())
        .partial(true)
        .build();
  }

  private ImmutableList<String> eventIdsOfSpans(String spanName) {
    return openTelemetryRule.getSpans().stream()
        .filter(span -> span.getName().equals(spanName))
        .map(span -> span.getAttributes().get(AttributeKey.stringKey("gcp.vertex.agent.event_id")))
        .collect(toImmutableList());
  }

  /**
   * With a slow appendEvent, the transfer target starts on another thread; the target's {@code
   * invoke_agent} span must still be a child of the transferring agent's, not start a new trace.
   */
  @Test
  public void runAsync_slowAppendEvent_transferTargetSpanIsChildOfParentAgentSpan() {
    LlmAgent subAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("sub response")))
            .name("sub_agent")
            .build();
    LlmAgent rootAgent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "call_root",
                        "transfer_to_agent",
                        ImmutableMap.of("agent_name", "sub_agent"))))
            .subAgents(subAgent)
            .build();
    Runner runnerForRace =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(rootAgent).build())
            .sessionService(new AppendDelayingSessionService(new InMemorySessionService(), 50))
            .build();
    Session raceSession =
        runnerForRace.sessionService().createSession("test", "user").blockingGet();

    var unused =
        runnerForRace
            .runAsync("user", raceSession.id(), createContent("start"))
            .toList()
            .blockingGet();

    List<SpanData> spans = openTelemetryRule.getSpans();
    Optional<SpanData> parentSpan =
        spans.stream().filter(s -> s.getName().equals("invoke_agent test agent")).findFirst();
    Optional<SpanData> targetSpan =
        spans.stream().filter(s -> s.getName().equals("invoke_agent sub_agent")).findFirst();
    assertThat(parentSpan).isPresent();
    assertThat(targetSpan).isPresent();
    assertThat(targetSpan.get().getParentSpanContext().getSpanId())
        .isEqualTo(parentSpan.get().getSpanContext().getSpanId());
  }

  /**
   * When an LlmAgent transfers to a sub-LlmAgent, the sub-agent's events flow back up through the
   * parent's flow and must each be appended to the session exactly once.
   */
  @Test
  public void runAsync_transferToSubAgent_eventsAppendedOnce() throws Exception {
    LlmAgent subAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("sub response")))
            .name("sub-agent")
            .build();

    // Force a transfer to sub-agent using an afterModelCallback.
    AfterModelCallback transferCallback =
        (ctx, response) -> {
          ctx.eventActions().setTransferToAgent(subAgent.name());
          return Maybe.empty();
        };

    TestLlm rootTestLlm = createTestLlm(createTextLlmResponse("initial"));
    LlmAgent rootAgent =
        createTestAgentBuilder(rootTestLlm)
            .subAgents(subAgent)
            .afterModelCallback(ImmutableList.of(transferCallback))
            .build();

    Runner transferRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session transferSession =
        transferRunner.sessionService().createSession("test", "user").blockingGet();

    var unused =
        transferRunner
            .runAsync("user", transferSession.id(), createContent("start"))
            .toList()
            .blockingGet();

    Session finalSession =
        transferRunner
            .sessionService()
            .getSession(
                transferSession.appName(),
                transferSession.userId(),
                transferSession.id(),
                Optional.empty())
            .blockingGet();

    // Each event id should appear at most once in the session.
    List<String> eventIds = finalSession.events().stream().map(Event::id).toList();
    assertThat(eventIds).containsNoDuplicates();
  }

  /** {@link BaseSessionService} that delays {@link #appendEvent} to surface ordering bugs. */
  private static final class AppendDelayingSessionService implements BaseSessionService {
    private final BaseSessionService delegate;
    private final long appendDelayMs;

    AppendDelayingSessionService(BaseSessionService delegate, long appendDelayMs) {
      this.delegate = delegate;
      this.appendDelayMs = appendDelayMs;
    }

    // Wrapper must preserve the deprecated overload's signature.
    @SuppressWarnings("deprecation")
    @Override
    public Single<Session> createSession(
        String appName, String userId, ConcurrentMap<String, Object> state, String sessionId) {
      return delegate.createSession(appName, userId, state, sessionId);
    }

    @Override
    public Maybe<Session> getSession(
        String appName, String userId, String sessionId, Optional<GetSessionConfig> config) {
      return delegate.getSession(appName, userId, sessionId, config);
    }

    @Override
    public Single<ListSessionsResponse> listSessions(String appName, String userId) {
      return delegate.listSessions(appName, userId);
    }

    @Override
    public Completable deleteSession(String appName, String userId, String sessionId) {
      return delegate.deleteSession(appName, userId, sessionId);
    }

    @Override
    public Single<ListEventsResponse> listEvents(String appName, String userId, String sessionId) {
      return delegate.listEvents(appName, userId, sessionId);
    }

    @Override
    public Single<Event> appendEvent(Session session, Event event) {
      // Delay the mutation itself so session.events() lags behind the flow's emissions.
      return Single.timer(appendDelayMs, MILLISECONDS)
          .flatMap(unused -> delegate.appendEvent(session, event));
    }
  }

  /**
   * Regression test for a {@link SequentialAgent} streaming over SSE: the next sub-agent must read
   * the previous one's {@code outputKey}, and every event must reach the caller and the session.
   */
  @Test
  public void runAsync_sseSequentialAgent_nextSubAgentReadsPreviousOutput() {
    TestLlm editorLlm = createTestLlm(createTextLlmResponse("edited"));
    SequentialAgent pipeline =
        SequentialAgent.builder()
            .name("pipeline")
            .subAgents(streamingWriter(), editor(editorLlm))
            .build();

    SseRun run = runSse(App.builder().name("test").rootAgent(pipeline).build());

    assertThat(run.error()).isNull();
    assertThat(editorInstruction(editorLlm)).contains("Polish the draft: written draft");
    assertThat(finalTexts(run.events())).containsExactly("written draft", "edited").inOrder();
    assertThat(finalTexts(run.session().events())).containsExactly("written draft", "edited");
    assertThat(run.session().state()).containsEntry("draft", "written draft");
  }

  /** The same race through every way a workflow agent can run its sub-agents. */
  @Test
  @SuppressWarnings("deprecation") // The plain-text continuation shim is deprecated by design.
  public void runAsync_sseWorkflowAgents_nextSubAgentReadsPreviousOutput() {
    ResumabilityConfig resumable = ResumabilityConfig.builder().resumable(true).build();
    ResumabilityConfig legacy =
        ResumabilityConfig.builder().plainTextContinuationAutoResume(true).build();
    Map<String, Function<TestLlm, App>> cases = new LinkedHashMap<>();
    cases.put("loop", editorLlm -> app(writerEditorLoop(editorLlm), null));
    cases.put("resumable sequence", editorLlm -> app(writerEditorSequence(editorLlm), resumable));
    cases.put("resumable loop", editorLlm -> app(writerEditorLoop(editorLlm), resumable));
    cases.put("legacy sequence", editorLlm -> app(writerEditorSequence(editorLlm), legacy));
    cases.put("legacy loop", editorLlm -> app(writerEditorLoop(editorLlm), legacy));
    cases.put(
        "transfer to sequence",
        editorLlm ->
            app(
                createTestAgentBuilder(createTestLlm(createTransferToAgentResponse("pipeline")))
                    .name("router")
                    .subAgents(writerEditorSequence(editorLlm))
                    .build(),
                null));

    cases.forEach((name, appFor) -> {
      TestLlm editorLlm = createTestLlm(createTextLlmResponse("edited"));
      SseRun run = runSse(appFor.apply(editorLlm));
      assertWithMessage(name).that(run.error()).isNull();
      assertWithMessage(name)
          .that(editorInstruction(editorLlm))
          .contains("Polish the draft: written draft");
    });
  }

  /** A slow {@code appendEvent} opens the same race without streaming. */
  @Test
  public void runAsync_sequentialAgentWithSlowAppendEvent_nextSubAgentReadsPreviousOutput() {
    TestLlm editorLlm = createTestLlm(createTextLlmResponse("edited"));
    LlmAgent writer =
        LlmAgent.builder()
            .name("writer")
            .model(createTestLlm(createTextLlmResponse("written draft")))
            .instruction("Write a draft.")
            .outputKey("draft")
            .build();
    SequentialAgent pipeline =
        SequentialAgent.builder().name("pipeline").subAgents(writer, editor(editorLlm)).build();
    BaseSessionService sessionService =
        new AppendDelayingSessionService(new InMemorySessionService(), 50);
    Runner slowRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(pipeline).build())
            .sessionService(sessionService)
            .build();
    Session slowSession = sessionService.createSession("test", "user").blockingGet();

    var unused =
        slowRunner
            .runAsync("user", slowSession.id(), createContent("start"))
            .timeout(10, SECONDS)
            .toList()
            .blockingGet();

    assertThat(editorInstruction(editorLlm)).contains("Polish the draft: written draft");
  }

  /**
   * With a slow appendEvent, the next sub-agent starts on another thread; its {@code invoke_agent}
   * span must still be a child of the {@link SequentialAgent}'s, not a new trace.
   */
  @Test
  public void runAsync_sequentialAgentWithSlowAppendEvent_nextSubAgentSpanIsChildOfWorkflowSpan() {
    SequentialAgent pipeline =
        SequentialAgent.builder()
            .name("pipeline")
            .subAgents(
                createTestAgentBuilder(createTestLlm(createTextLlmResponse("first")))
                    .name("first")
                    .build(),
                createTestAgentBuilder(createTestLlm(createTextLlmResponse("second")))
                    .name("second")
                    .build())
            .build();
    Runner slowRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(pipeline).build())
            .sessionService(new AppendDelayingSessionService(new InMemorySessionService(), 50))
            .build();
    Session slowSession = slowRunner.sessionService().createSession("test", "user").blockingGet();

    var unused =
        slowRunner
            .runAsync("user", slowSession.id(), createContent("start"))
            .timeout(10, SECONDS)
            .toList()
            .blockingGet();

    List<SpanData> spans = openTelemetryRule.getSpans();
    SpanData pipelineSpan =
        spans.stream()
            .filter(s -> s.getName().equals("invoke_agent pipeline"))
            .findFirst()
            .orElseThrow();
    SpanData secondSpan =
        spans.stream()
            .filter(s -> s.getName().equals("invoke_agent second"))
            .findFirst()
            .orElseThrow();
    assertThat(secondSpan.getParentSpanContext().getSpanId())
        .isEqualTo(pipelineSpan.getSpanContext().getSpanId());
  }

  /** A failed append of a sub-agent's last event fails the run once and starts no next agent. */
  @Test
  public void runAsync_sequentialAgentWithFailedAppend_failsOnceWithoutStartingNextSubAgent() {
    List<Throwable> undeliverable = Collections.synchronizedList(new ArrayList<>());
    Consumer<? super Throwable> previousHandler = RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);
    try {
      TestLlm editorLlm = createTestLlm(createTextLlmResponse("edited"));
      RuntimeException appendError = new RuntimeException("append failed");

      SseRun run =
          runSse(
              App.builder().name("test").rootAgent(writerEditorSequence(editorLlm)).build(),
              new FailingAppendSessionService(new InMemorySessionService(), appendError));

      assertThat(run.error()).isSameInstanceAs(appendError);
      assertThat(editorLlm.getRequests()).isEmpty();
      assertThat(undeliverable).isEmpty();
    } finally {
      RxJavaPlugins.setErrorHandler(previousHandler);
    }
  }

  /** {@link BaseSessionService} whose {@link #appendEvent} fails for every agent event. */
  private static final class FailingAppendSessionService implements BaseSessionService {
    private final BaseSessionService delegate;
    private final RuntimeException error;

    FailingAppendSessionService(BaseSessionService delegate, RuntimeException error) {
      this.delegate = delegate;
      this.error = error;
    }

    // Wrapper must preserve the deprecated overload's signature.
    @SuppressWarnings("deprecation")
    @Override
    public Single<Session> createSession(
        String appName, String userId, ConcurrentMap<String, Object> state, String sessionId) {
      return delegate.createSession(appName, userId, state, sessionId);
    }

    @Override
    public Maybe<Session> getSession(
        String appName, String userId, String sessionId, Optional<GetSessionConfig> config) {
      return delegate.getSession(appName, userId, sessionId, config);
    }

    @Override
    public Single<ListSessionsResponse> listSessions(String appName, String userId) {
      return delegate.listSessions(appName, userId);
    }

    @Override
    public Completable deleteSession(String appName, String userId, String sessionId) {
      return delegate.deleteSession(appName, userId, sessionId);
    }

    @Override
    public Single<ListEventsResponse> listEvents(String appName, String userId, String sessionId) {
      return delegate.listEvents(appName, userId, sessionId);
    }

    @Override
    public Single<Event> appendEvent(Session session, Event event) {
      // The user message goes through so the agents run.
      return event.author().equals("user")
          ? delegate.appendEvent(session, event)
          : Single.error(error);
    }
  }

  @Test
  public void runAsync_loopAgentWithManyIterations_doesNotOverflowStack() {
    int iterations = 10_000;
    AtomicInteger eventCount = new AtomicInteger();
    LoopAgent loop =
        LoopAgent.builder()
            .name("loop")
            .subAgents(
                createSubAgent(
                    "step",
                    () -> Flowable.just(createEvent("event-" + eventCount.getAndIncrement()))))
            .maxIterations(iterations)
            .build();

    SseRun run = runSse(App.builder().name("test").rootAgent(loop).build());

    assertThat(run.error()).isNull();
    assertThat(run.events()).hasSize(iterations);
  }

  /**
   * With appends that complete on another thread, the caller gets the writer's final event while
   * the editor's model call is still running, not after it returns.
   */
  @Test
  public void runAsync_sequentialAgentWithAsyncAppends_callerGetsEventBeforeNextModelCallEnds() {
    CountDownLatch received = new CountDownLatch(1);

    List<Event> events =
        runWithAsyncAppends(
            app(writerEditorSequence(createTestLlm(() -> blockingResponse(received))), null),
            event -> event.author().equals("writer") && !event.partial().orElse(false),
            received);

    assertThat(Iterables.getLast(events).stringifyContent()).isEqualTo("received");
  }

  @Test
  public void runAsync_loopAgentWithAsyncAppends_callerGetsEventBeforeNextModelCallEnds() {
    CountDownLatch received = new CountDownLatch(1);

    List<Event> events =
        runWithAsyncAppends(
            app(writerEditorLoop(createTestLlm(() -> blockingResponse(received))), null),
            event -> event.author().equals("writer") && !event.partial().orElse(false),
            received);

    assertThat(Iterables.getLast(events).stringifyContent()).isEqualTo("received");
  }

  @Test
  public void runAsync_transferWithAsyncAppends_callerGetsEventBeforeTargetModelCallEnds() {
    CountDownLatch received = new CountDownLatch(1);
    LlmAgent target =
        LlmAgent.builder()
            .name("target")
            .model(createTestLlm(() -> blockingResponse(received)))
            .build();
    LlmAgent router =
        createTestAgentBuilder(createTestLlm(createTransferToAgentResponse("target")))
            .name("router")
            .subAgents(target)
            .build();

    List<Event> events =
        runWithAsyncAppends(
            app(router, null), event -> event.actions().transferToAgent().isPresent(), received);

    assertThat(Iterables.getLast(events).stringifyContent()).isEqualTo("received");
  }

  @Test
  public void runAsync_toolCallWithAsyncAppends_callerGetsResponseBeforeNextModelCallEnds() {
    CountDownLatch received = new CountDownLatch(1);
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(
                    Flowable.just(
                        createFunctionCallLlmResponse(
                            "call-1", echoTool.name(), ImmutableMap.of("message", "hi"))),
                    blockingResponse(received)))
            .tools(ImmutableList.of(echoTool))
            .build();

    List<Event> events =
        runWithAsyncAppends(
            app(agent, null), event -> !event.functionResponses().isEmpty(), received);

    assertThat(Iterables.getLast(events).stringifyContent()).isEqualTo("received");
  }

  /**
   * Model response that blocks its subscriber, as a real model call does, until {@code received}
   * opens or 5 seconds pass; its text says which.
   */
  private static Flowable<LlmResponse> blockingResponse(CountDownLatch received) {
    return Flowable.fromCallable(
        () -> createTextLlmResponse(received.await(5, SECONDS) ? "received" : "timed out"));
  }

  /**
   * Runs {@code app} with appends that complete on another thread, and opens {@code received} once
   * the caller gets an event matching {@code awaited}. Returns the events the caller got.
   */
  private List<Event> runWithAsyncAppends(
      App app, Predicate<Event> awaited, CountDownLatch received) {
    BaseSessionService sessionService =
        new AppendDelayingSessionService(new InMemorySessionService(), 50);
    Runner asyncRunner = Runner.builder().app(app).sessionService(sessionService).build();
    Session asyncSession = sessionService.createSession("test", "user").blockingGet();
    List<Event> events = new ArrayList<>();

    asyncRunner
        .runAsync("user", asyncSession.id(), createContent("start"))
        .timeout(10, SECONDS)
        .blockingForEach(event -> {
          events.add(event);
          if (awaited.test(event)) {
            received.countDown();
          }
        });
    return events;
  }

  /** Writer streaming partial chunks before its final response, saved under {@code draft}. */
  private static LlmAgent streamingWriter() {
    TestLlm writerLlm =
        createTestLlm(() ->
            Flowable.just(
                partialTextResponse("written "),
                partialTextResponse("draft"),
                createTextLlmResponse("written draft")));
    return LlmAgent.builder()
        .name("writer")
        .model(writerLlm)
        .instruction("Write a draft.")
        .outputKey("draft")
        .build();
  }

  private static LlmAgent editor(TestLlm editorLlm) {
    return LlmAgent.builder()
        .name("editor")
        .model(editorLlm)
        .instruction("Polish the draft: {draft}")
        .build();
  }

  private static SequentialAgent writerEditorSequence(TestLlm editorLlm) {
    return SequentialAgent.builder()
        .name("pipeline")
        .subAgents(streamingWriter(), editor(editorLlm))
        .build();
  }

  private static LoopAgent writerEditorLoop(TestLlm editorLlm) {
    return LoopAgent.builder()
        .name("loop")
        .subAgents(streamingWriter(), editor(editorLlm))
        .maxIterations(1)
        .build();
  }

  private static App app(BaseAgent rootAgent, @Nullable ResumabilityConfig resumabilityConfig) {
    App.Builder builder = App.builder().name("test").rootAgent(rootAgent);
    if (resumabilityConfig != null) {
      builder.resumabilityConfig(resumabilityConfig);
    }
    return builder.build();
  }

  private static String editorInstruction(TestLlm editorLlm) {
    return String.join("\n", editorLlm.getLastRequest().getSystemInstructions());
  }

  /** Texts of the non-partial model events, in order. */
  private static ImmutableList<String> finalTexts(List<Event> events) {
    return events.stream()
        .filter(event -> !event.partial().orElse(false) && event.content().isPresent())
        .filter(event -> !event.author().equals("user"))
        .map(event -> event.content().get().text())
        .collect(toImmutableList());
  }

  private record SseRun(List<Event> events, @Nullable Throwable error, Session session) {}

  private SseRun runSse(App app) {
    return runSse(app, new InMemorySessionService());
  }

  /** Runs {@code app} in SSE mode and consumes it with {@code blockingSubscribe}, as callers do. */
  private SseRun runSse(App app, BaseSessionService sessionService) {
    Runner sseRunner = Runner.builder().app(app).sessionService(sessionService).build();
    Session sseSession = sessionService.createSession("test", "user").blockingGet();
    List<Event> events = new ArrayList<>();
    AtomicReference<Throwable> error = new AtomicReference<>();

    sseRunner
        .runAsync(
            "user",
            sseSession.id(),
            createContent("start"),
            RunConfig.builder().setStreamingMode(RunConfig.StreamingMode.SSE).build())
        // A stalled run fails the test instead of hanging it.
        .timeout(10, SECONDS)
        .blockingSubscribe(events::add, error::set);

    Session persisted =
        sessionService.getSession("test", "user", sseSession.id(), Optional.empty()).blockingGet();
    return new SseRun(events, error.get(), persisted);
  }

  /**
   * Regression test: {@code outputKey} state delta must reach {@code session.state()}. {@code
   * LlmAgent} applies {@code maybeSaveOutputToState} to the event before the Runner persists it.
   */
  @Test
  public void runAsync_llmAgentWithOutputKey_writesValueToSessionState() {
    Content modelContent = Content.fromParts(Part.fromText("Saved output"));
    TestLlm outputKeyTestLlm = createTestLlm(createLlmResponse(modelContent));
    LlmAgent outputKeyAgent =
        createTestAgentBuilder(outputKeyTestLlm).outputKey("myOutput").build();

    Runner outputKeyRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(outputKeyAgent).build()).build();
    Session outputKeySession =
        outputKeyRunner.sessionService().createSession("test", "user").blockingGet();

    var unused =
        outputKeyRunner
            .runAsync("user", outputKeySession.id(), createContent("hi"))
            .toList()
            .blockingGet();

    Session persistedSession =
        outputKeyRunner
            .sessionService()
            .getSession("test", "user", outputKeySession.id(), Optional.empty())
            .blockingGet();
    assertThat(persistedSession.state()).containsEntry("myOutput", "Saved output");
  }

  /**
   * Regression test: the Runner is the sole event persister, so each LlmAgent event reaches {@code
   * BaseSessionService.appendEvent} exactly once -- a single-step run appends 2 (user msg + agent
   * event). A second writer would regress this to 3.
   */
  @Test
  public void runAsync_serviceAppendEventCalledOncePerEvent() {
    TestLlm idempotencyTestLlm = createTestLlm(createLlmResponse(createContent("from agent")));
    LlmAgent llmAgent = createTestAgentBuilder(idempotencyTestLlm).build();

    InMemorySessionService realSessionService = new InMemorySessionService();
    BaseSessionService mockSessionService = mock(BaseSessionService.class);
    Session realSession = realSessionService.createSession("test", "user").blockingGet();
    when(mockSessionService.createSession(anyString(), anyString()))
        .thenReturn(Single.just(realSession));
    when(mockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenAnswer(invocation -> Maybe.just(realSession));
    when(mockSessionService.appendEvent(any(), any()))
        .thenAnswer(
            invocation ->
                realSessionService.appendEvent(
                    invocation.getArgument(0), invocation.getArgument(1)));

    Runner countingRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(llmAgent).build())
            .sessionService(mockSessionService)
            .build();

    var unused =
        countingRunner
            .runAsync("user", realSession.id(), createContent("user message"))
            .toList()
            .blockingGet();

    // Two calls only: user message + agent response. A second writer would push this to 3.
    verify(mockSessionService, times(2)).appendEvent(any(), any());
  }

  /**
   * Regression test: an {@code afterAgentCallback} that mutates state emits a state-delta event
   * authored by the agent; the Runner must persist it like any other agent event (3 events total).
   * Exercised through the Runner, unlike {@code CallbacksTest}.
   */
  @Test
  public void runAsync_afterAgentCallbackWritesState_callbackEventIsPersisted() {
    TestLlm callbackTestLlm = createTestLlm(createLlmResponse(createContent("from agent")));
    Callbacks.AfterAgentCallback writeState =
        callbackContext -> {
          var unused = callbackContext.state().put("after_agent_callback_state_key", "value1");
          return Maybe.empty();
        };
    LlmAgent callbackAgent =
        createTestAgentBuilder(callbackTestLlm).afterAgentCallback(writeState).build();

    Runner callbackRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(callbackAgent).build()).build();
    Session session = callbackRunner.sessionService().createSession("test", "user").blockingGet();

    var unused =
        callbackRunner.runAsync("user", session.id(), createContent("hi")).toList().blockingGet();

    Session persisted =
        callbackRunner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();

    // user message + model response + after-agent-callback state-delta event.
    assertThat(persisted.events()).hasSize(3);
    Event callbackEvent = persisted.events().get(2);
    assertThat(callbackEvent.author()).isEqualTo(callbackAgent.name());
    assertThat(callbackEvent.actions().stateDelta())
        .containsEntry("after_agent_callback_state_key", "value1");
    assertThat(persisted.state()).containsEntry("after_agent_callback_state_key", "value1");
  }

  /**
   * Pure-mock {@link BaseSessionService} returning a sentinel from {@code appendEvent}; verifies
   * the Runner calls it exactly 2 times (user msg + agent event).
   */
  @Test
  public void runAsync_pureMockSessionService_appendEventCalledOncePerLlmAgentEvent() {
    Event sentinelEvent =
        Event.builder()
            .id("sentinel")
            .author("test agent")
            .content(createContent("sentinel response"))
            .build();
    BaseSessionService pureMockSessionService = mock(BaseSessionService.class);
    Session backingSession = Session.builder("session-id").appName("test").userId("user").build();
    when(pureMockSessionService.createSession(anyString(), anyString()))
        .thenReturn(Single.just(backingSession));
    when(pureMockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenAnswer(invocation -> Maybe.just(backingSession));
    when(pureMockSessionService.appendEvent(any(), any())).thenReturn(Single.just(sentinelEvent));

    TestLlm pureMockLlm = createTestLlm(createLlmResponse(createContent("from agent")));
    LlmAgent pureMockLlmAgent = createTestAgentBuilder(pureMockLlm).build();
    Runner pureMockRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(pureMockLlmAgent).build())
            .sessionService(pureMockSessionService)
            .build();

    var unused =
        pureMockRunner
            .runAsync("user", backingSession.id(), createContent("user message"))
            .toList()
            .blockingGet();

    // Exactly 2: user message + agent event. A second writer would make it 3.
    verify(pureMockSessionService, times(2)).appendEvent(any(), any());
  }

  /**
   * Multi-step variant: tool call + final response. The append count is 1 (user msg) + N (agent
   * events), never 1 + 2N.
   */
  @Test
  public void runAsync_pureMockSessionService_multiStepLlmAgent_appendsExactlyOncePerEvent() {
    Event sentinelEvent = Event.builder().id("sentinel").author("test agent").build();
    BaseSessionService pureMockSessionService = mock(BaseSessionService.class);
    Session backingSession = Session.builder("session-id").appName("test").userId("user").build();
    when(pureMockSessionService.createSession(anyString(), anyString()))
        .thenReturn(Single.just(backingSession));
    when(pureMockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenAnswer(invocation -> Maybe.just(backingSession));
    when(pureMockSessionService.appendEvent(any(), any())).thenReturn(Single.just(sentinelEvent));

    // Function call, then function-response triggers a second LLM call returning the final text.
    TestLlm twoStepLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call_1", new EchoTool().name(), ImmutableMap.of("arg", "v1")),
            createTextLlmResponse("final answer"));
    LlmAgent twoStepLlmAgent =
        createTestAgentBuilder(twoStepLlm).tools(ImmutableList.of(new EchoTool())).build();
    Runner twoStepRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(twoStepLlmAgent).build())
            .sessionService(pureMockSessionService)
            .build();

    var emittedEvents =
        twoStepRunner
            .runAsync("user", backingSession.id(), createContent("start"))
            .toList()
            .blockingGet();

    // 1 (user msg) + N (agent events); a second writer would make it 1 + 2N.
    int expectedAppendCount = 1 + emittedEvents.size();
    verify(pureMockSessionService, times(expectedAppendCount)).appendEvent(any(), any());
  }

  @Test
  public void runAsync_bypassesRedundantGetSession() {
    BaseSessionService mockSessionService = mock(BaseSessionService.class);
    Session backingSession = Session.builder("session-id").appName("test").userId("user").build();

    when(mockSessionService.getSession(anyString(), anyString(), anyString(), any()))
        .thenReturn(Maybe.just(backingSession));
    when(mockSessionService.appendEvent(any(), any()))
        .thenReturn(Single.just(Event.builder().id("sentinel").author("user").build()));

    BaseAgent mockAgent = mock(BaseAgent.class);
    when(mockAgent.runAsync(any()))
        .thenReturn(Flowable.just(Event.builder().id("agent-event").author("agent").build()));

    Runner spyRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(mockAgent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .sessionService(mockSessionService)
            .build();

    List<Event> unused =
        spyRunner
            .runAsync("user", backingSession.id(), createContent("from user"))
            .toList()
            .blockingGet();

    // Verify getSession was only called once (at the start of runAsync)
    verify(mockSessionService, times(1)).getSession(anyString(), anyString(), anyString(), any());
  }

  @Test
  public void runAsync_withSessionKey_success() {
    var events =
        runner.runAsync(session.sessionKey(), createContent("from user")).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");
  }

  // Runner-level regression for streamed function-call arguments: a multi-arg call whose args
  // arrive
  // across partial events (nameless continuation chunks, with one value split across chunks) must
  // not crash and must execute the tool exactly once with the reassembled args.
  @Test
  public void runAsync_streamedFunctionCallArgs_reassembledAndToolExecuted() {
    // Turn 1: SSE stream mimicking the post-aggregator shape - a named chunk with willContinue,
    // then
    // nameless continuation chunks carrying partialArgs (origin split across two), then the
    // aggregated complete call.
    LlmResponse namedChunk =
        partialFcResponse(
            FunctionCall.builder().id("fc-1").name(echoTool.name()).willContinue(true).build());
    LlmResponse originChunk1 =
        partialFcResponse(
            FunctionCall.builder()
                .partialArgs(PartialArg.builder().jsonPath("$.origin").stringValue("Krak").build())
                .willContinue(true)
                .build());
    LlmResponse originChunk2 =
        partialFcResponse(
            FunctionCall.builder()
                .partialArgs(PartialArg.builder().jsonPath("$.origin").stringValue("ow").build())
                .willContinue(true)
                .build());
    LlmResponse destinationChunk =
        partialFcResponse(
            FunctionCall.builder()
                .partialArgs(
                    PartialArg.builder().jsonPath("$.destination").stringValue("Warsaw").build())
                .willContinue(true)
                .build());
    LlmResponse aggregatedCall =
        createFunctionCallLlmResponse(
            "fc-1", echoTool.name(), ImmutableMap.of("origin", "Krakow", "destination", "Warsaw"));

    TestLlm streamingLlm =
        createTestLlm(
            Flowable.just(namedChunk, originChunk1, originChunk2, destinationChunk, aggregatedCall),
            Flowable.just(createTextLlmResponse("done")));
    LlmAgent streamingAgent =
        createTestAgentBuilder(streamingLlm).tools(ImmutableList.of(new EchoTool())).build();
    Runner streamingRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(streamingAgent).build()).build();
    Session streamingSession =
        streamingRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        streamingRunner
            .runAsync(
                "user",
                streamingSession.id(),
                createContent("book a flight"),
                RunConfig.builder().setStreamingMode(RunConfig.StreamingMode.SSE).build())
            .toList()
            .blockingGet();

    int toolResponses = 0;
    boolean sawPartialFcChunk = false;
    boolean sawFinalText = false;
    Map<String, Object> executedArgs = null;
    for (Event e : events) {
      toolResponses += e.functionResponses().size();
      if (e.partial().orElse(false) && !e.functionCalls().isEmpty()) {
        sawPartialFcChunk = true;
      }
      if (!e.partial().orElse(false) && !e.functionCalls().isEmpty()) {
        executedArgs = e.functionCalls().get(0).args().orElse(ImmutableMap.of());
      }
      boolean hasDone =
          e.content()
              .flatMap(Content::parts)
              .map(
                  parts ->
                      parts.stream()
                          .anyMatch(p -> p.text().map(t -> t.contains("done")).orElse(false)))
              .orElse(false);
      sawFinalText |= hasDone;
    }

    // The streamed (incl. nameless) chunks flowed through the runner without crashing; the tool ran
    // exactly once (only the aggregated non-partial call triggers execution) with both reassembled
    // args; and the final text was produced.
    assertThat(sawPartialFcChunk).isTrue();
    assertThat(toolResponses).isEqualTo(1);
    assertThat(executedArgs).containsExactly("origin", "Krakow", "destination", "Warsaw");
    assertThat(sawFinalText).isTrue();
  }

  private static LlmResponse partialFcResponse(FunctionCall fc) {
    return LlmResponse.builder()
        .content(
            Content.builder().role("model").parts(Part.builder().functionCall(fc).build()).build())
        .partial(true)
        .build();
  }

  @Test
  public void runAsync_withStateDelta_mergesStateIntoSession() {
    ImmutableMap<String, Object> stateDelta = ImmutableMap.of("key1", "value1", "key2", 42);

    var events =
        runner
            .runAsync(
                "user",
                session.id(),
                createContent("test message"),
                RunConfig.builder().build(),
                stateDelta)
            .toList()
            .blockingGet();

    // Verify agent runs successfully
    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");

    // Verify state was merged into session
    Session finalSession =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(finalSession.state()).containsAtLeastEntriesIn(stateDelta);
  }

  @Test
  public void runAsync_withSessionKeyAndStateDelta_mergesStateIntoSession() {
    ImmutableMap<String, Object> stateDelta = ImmutableMap.of("key1", "value1", "key2", 42);

    var events =
        runner
            .runAsync(
                session.sessionKey(),
                createContent("test message"),
                RunConfig.builder().build(),
                stateDelta)
            .toList()
            .blockingGet();

    // Verify agent runs successfully
    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");

    // Verify state was merged into session
    Session finalSession =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(finalSession.state()).containsAtLeastEntriesIn(stateDelta);
  }

  @Test
  public void runAsync_withEmptyStateDelta_doesNotModifySession() {
    ImmutableMap<String, Object> emptyStateDelta = ImmutableMap.of();

    var events =
        runner
            .runAsync(
                "user",
                session.id(),
                createContent("test message"),
                RunConfig.builder().build(),
                emptyStateDelta)
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");

    // Verify no state events were emitted for empty delta
    Session finalSession =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(finalSession.state()).isEmpty();
  }

  @Test
  public void runAsync_withNullStateDelta_doesNotModifySession() {
    var events =
        runner
            .runAsync(
                "user",
                session.id(),
                createContent("test message"),
                RunConfig.builder().build(),
                null)
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");

    Session finalSession =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    assertThat(finalSession.state()).isEmpty();
  }

  @Test
  public void runAsync_withStateDelta_attachesStateToUserMessageEvent() {
    var unused =
        runner
            .runAsync(
                "user",
                session.id(),
                createContent("test message"),
                RunConfig.builder().build(),
                ImmutableMap.of("testKey", "testValue"))
            .toList()
            .blockingGet();

    Session finalSession =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();

    // Verify state delta is attached to the user message event, not a separate event
    Event userEvent =
        finalSession.events().stream()
            .filter(
                e ->
                    e.author().equals("user")
                        && e.content().isPresent()
                        && e.content().get().parts().get().get(0).text().isPresent()
                        && e.content()
                            .get()
                            .parts()
                            .get()
                            .get(0)
                            .text()
                            .get()
                            .equals("test message"))
            .findFirst()
            .orElseThrow();

    assertThat(userEvent.actions()).isNotNull();
    assertThat(userEvent.actions().stateDelta()).containsEntry("testKey", "testValue");

    // Verify there is no separate state-only event
    long stateOnlyEvents =
        finalSession.events().stream()
            .filter(
                e ->
                    e.author().equals("user")
                        && e.content().isEmpty()
                        && e.actions() != null
                        && !e.actions().stateDelta().isEmpty())
            .count();
    assertThat(stateOnlyEvents).isEqualTo(0);
  }

  @Test
  public void runAsync_withStateDelta_mergesWithExistingState() {
    // Create a new session with initial state
    ConcurrentHashMap<String, Object> initialState = new ConcurrentHashMap<>();
    initialState.put("existing_key", "existing_value");
    Session sessionWithState =
        runner.sessionService().createSession("test", "user", initialState, null).blockingGet();

    // Add new state via stateDelta
    ImmutableMap<String, Object> newDelta = ImmutableMap.of("new_key", "new_value");
    var unused =
        runner
            .runAsync(
                "user",
                sessionWithState.id(),
                createContent("test message"),
                RunConfig.builder().build(),
                newDelta)
            .toList()
            .blockingGet();

    // Verify both old and new states are present (merged, not replaced)
    Session finalSession =
        runner
            .sessionService()
            .getSession("test", "user", sessionWithState.id(), Optional.empty())
            .blockingGet();
    assertThat(finalSession.state()).containsEntry("existing_key", "existing_value");
    assertThat(finalSession.state()).containsEntry("new_key", "new_value");
  }

  @Test
  public void runAsync_noStateWrites_leavesSessionStateDeltaEmpty() {
    ImmutableMap<String, Object> initialState = ImmutableMap.of("k1", "v1", "k2", "v2");
    TestLlm streamingLlm =
        createTestLlm(Flowable.just(partialTextResponse("part"), createTextLlmResponse("final")));
    Runner streamingRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(createTestAgent(streamingLlm))
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .sessionService(new InMemorySessionService())
            .build();
    Session createdSession =
        streamingRunner
            .sessionService()
            .createSession("test", "user", initialState, null)
            .blockingGet();

    List<Boolean> observedHasDelta = Collections.synchronizedList(new ArrayList<>());
    List<Boolean> observedPartial = Collections.synchronizedList(new ArrayList<>());
    AtomicReference<Session> capturedSession = new AtomicReference<>();
    when(plugin.onEventCallback(any(), any()))
        .thenAnswer(invocation -> {
          InvocationContext context = invocation.getArgument(0);
          Event event = invocation.getArgument(1);
          capturedSession.set(context.session());
          observedHasDelta.add(((State) context.session().state()).hasDelta());
          observedPartial.add(event.partial().orElse(false));
          return Maybe.empty();
        });

    List<Event> events =
        streamingRunner
            .runAsync("user", createdSession.id(), createContent("hi"))
            .toList()
            .blockingGet();

    assertThat(events).hasSize(2);
    assertThat(observedPartial).containsExactly(true, false).inOrder();
    assertThat(observedHasDelta).containsExactly(false, false);
    assertThat(capturedSession.get()).isNotNull();
    assertThat(((State) capturedSession.get().state()).hasDelta()).isFalse();
    assertThat(capturedSession.get().state()).containsExactlyEntriesIn(initialState);
  }

  @Test
  public void runAsync_beforeRunCallbackEarlyExit_leavesSessionStateDeltaEmpty() {
    ImmutableMap<String, Object> initialState = ImmutableMap.of("k1", "v1", "k2", "v2");
    Session createdSession =
        runner.sessionService().createSession("test", "user", initialState, null).blockingGet();

    AtomicReference<Session> capturedSession = new AtomicReference<>();
    when(plugin.beforeRunCallback(any()))
        .thenAnswer(invocation -> {
          InvocationContext context = invocation.getArgument(0);
          capturedSession.set(context.session());
          return Maybe.just(pluginContent);
        });

    List<Event> events =
        runner.runAsync("user", createdSession.id(), createContent("hi")).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(capturedSession.get()).isNotNull();
    assertThat(((State) capturedSession.get().state()).hasDelta()).isFalse();
    assertThat(capturedSession.get().state()).containsExactlyEntriesIn(initialState);
  }

  @Test
  public void beforeRunCallback_seesUserMessageInSession() {
    ArgumentCaptor<InvocationContext> contextCaptor =
        ArgumentCaptor.forClass(InvocationContext.class);
    when(plugin.beforeRunCallback(contextCaptor.capture())).thenReturn(Maybe.empty());

    var unused =
        runner
            .runAsync("user", session.id(), createContent("user message for callback"))
            .toList()
            .blockingGet();

    // Verify beforeRunCallback was called
    verify(plugin).beforeRunCallback(any());

    // Verify the context passed to beforeRunCallback contains the session with user message
    InvocationContext capturedContext = contextCaptor.getValue();
    Session sessionInCallback = capturedContext.session();

    // Check that the user message is in the session history
    boolean userMessageFound =
        sessionInCallback.events().stream()
            .anyMatch(
                e ->
                    e.author().equals("user")
                        && e.content().isPresent()
                        && e.content().get().parts().get().get(0).text().isPresent()
                        && e.content()
                            .get()
                            .parts()
                            .get()
                            .get(0)
                            .text()
                            .get()
                            .contains("user message for callback"));

    assertThat(userMessageFound).isTrue();
  }

  @Test
  public void beforeRunCallback_withStateDelta_seesMergedState() {
    ArgumentCaptor<InvocationContext> contextCaptor =
        ArgumentCaptor.forClass(InvocationContext.class);
    when(plugin.beforeRunCallback(contextCaptor.capture())).thenReturn(Maybe.empty());

    ImmutableMap<String, Object> stateDelta =
        ImmutableMap.of("callback_key", "callback_value", "number", 123);

    var unused =
        runner
            .runAsync(
                "user",
                session.id(),
                createContent("test with state"),
                RunConfig.builder().build(),
                stateDelta)
            .toList()
            .blockingGet();

    // Verify the context passed to beforeRunCallback has the merged state
    InvocationContext capturedContext = contextCaptor.getValue();
    Session sessionInCallback = capturedContext.session();

    // Verify state delta was merged before beforeRunCallback was invoked
    assertThat(sessionInCallback.state()).containsEntry("callback_key", "callback_value");
    assertThat(sessionInCallback.state()).containsEntry("number", 123);
  }

  @Test
  public void onUserMessageCallback_withStateDelta_seesMergedState() {
    // Snapshot the session state *inside* the callback, otherwise the assertion would
    // observe the post-runAsync state which is mutated by appendEvent regardless of whether
    // the pre-merge in Runner is applied.
    AtomicReference<ConcurrentHashMap<String, Object>> stateInCallback = new AtomicReference<>();
    when(plugin.onUserMessageCallback(any(), any()))
        .thenAnswer(
            invocation -> {
              InvocationContext ctx = invocation.getArgument(0);
              stateInCallback.set(new ConcurrentHashMap<>(ctx.session().state()));
              return Maybe.empty();
            });

    ImmutableMap<String, Object> stateDelta =
        ImmutableMap.of("callback_key", "callback_value", "number", 123);

    var unused =
        runner
            .runAsync(
                "user",
                session.id(),
                createContent("test with state"),
                RunConfig.builder().build(),
                stateDelta)
            .toList()
            .blockingGet();

    // Verify onUserMessageCallback was called
    verify(plugin).onUserMessageCallback(any(), any());

    // Verify state delta was merged before onUserMessageCallback was invoked
    assertThat(stateInCallback.get()).containsEntry("callback_key", "callback_value");
    assertThat(stateInCallback.get()).containsEntry("number", 123);
  }

  @Test
  public void runAsync_ensureEventsAreAppendedInOrder() throws Exception {
    Event event1 = TestUtils.createEvent("1");
    Event event2 = TestUtils.createEvent("2");
    BaseAgent mockAgent = TestUtils.createSubAgent("test agent", event1, event2);

    BaseSessionService mockSessionService = mock(BaseSessionService.class);

    when(mockSessionService.getSession(any(), any(), any(), any())).thenReturn(Maybe.just(session));
    when(mockSessionService.appendEvent(any(), any()))
        .thenAnswer(
            invocation -> {
              Event eventArg = invocation.getArgument(1);
              Single<Event> result = Single.just(eventArg);
              if (eventArg.id().equals("1")) {
                // Artificially delay the first event to ensure it is appended first.
                return result.delay(100, MILLISECONDS);
              }
              return result;
            });

    Runner mockRunner =
        Runner.builder()
            .agent(mockAgent)
            .appName("test")
            .sessionService(mockSessionService)
            .build();

    List<Event> results =
        mockRunner
            .runAsync("user", session.id(), createContent("user message"))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(results))
        .containsExactly("author: content for event 1", "author: content for event 2")
        .inOrder();
  }

  @Test
  public void runAsync_parallelAgent_usesRunnerScheduler() {
    RecordingScheduler recordingScheduler = new RecordingScheduler(Schedulers.trampoline());
    Runner schedulerRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(parallelAgentWithTwoSubAgents()).build())
            .scheduler(recordingScheduler)
            .build();
    Session schedulerSession =
        schedulerRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        schedulerRunner
            .runAsync("user", schedulerSession.id(), createContent("hi"))
            .toList()
            .blockingGet();

    assertThat(events).hasSize(2);
    assertThat(recordingScheduler.workersCreated()).isEqualTo(2);
  }

  @Test
  public void builder_scheduler_null_usesDefaultScheduler() {
    RecordingScheduler recordingScheduler = new RecordingScheduler(Schedulers.trampoline());
    Runner schedulerRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(parallelAgentWithTwoSubAgents()).build())
            .scheduler(recordingScheduler)
            .scheduler(null)
            .build();
    Session schedulerSession =
        schedulerRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        schedulerRunner
            .runAsync("user", schedulerSession.id(), createContent("hi"))
            .toList()
            .blockingGet();

    assertThat(events).hasSize(2);
    assertThat(recordingScheduler.workersCreated()).isEqualTo(0);
  }

  @Test
  public void runLive_usesRunnerScheduler() throws Exception {
    RecordingScheduler recordingScheduler = new RecordingScheduler(Schedulers.trampoline());
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm liveTestLlm = createOpenLiveTestLlm(modelDone);
    LlmAgent liveAgent = createTestAgentBuilder(liveTestLlm).build();
    Runner schedulerRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(liveAgent).build())
            .scheduler(recordingScheduler)
            .build();
    Session liveSession =
        schedulerRunner.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        schedulerRunner.runLive(liveSession, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    assertThat(liveTestLlm.waitForLiveContentText("from user", Duration.ofSeconds(5))).isTrue();
    liveRequestQueue.close();
    modelDone.onComplete();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
    // One worker starts the live send loop and another screens the queued request,
    // both on the runner's scheduler.
    assertThat(recordingScheduler.workersCreated()).isEqualTo(2);
  }

  @Test
  public void runLive_agentExecutorTakesPrecedenceOverRunnerScheduler() throws Exception {
    RecordingScheduler recordingScheduler = new RecordingScheduler(Schedulers.trampoline());
    CompletableSubject modelDone = CompletableSubject.create();
    TestLlm liveTestLlm = createOpenLiveTestLlm(modelDone);
    LlmAgent agentWithExecutor =
        createTestAgentBuilder(liveTestLlm).executor(Runnable::run).build();
    Runner schedulerRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agentWithExecutor).build())
            .scheduler(recordingScheduler)
            .build();
    Session liveSession =
        schedulerRunner.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        schedulerRunner.runLive(liveSession, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    assertThat(liveTestLlm.waitForLiveContentText("from user", Duration.ofSeconds(5))).isTrue();
    liveRequestQueue.close();
    modelDone.onComplete();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
    assertThat(recordingScheduler.workersCreated()).isEqualTo(0);
  }

  private static ParallelAgent parallelAgentWithTwoSubAgents() {
    return ParallelAgent.builder()
        .name("parallel")
        .subAgents(createSubAgent("a", createEvent("ea")), createSubAgent("b", createEvent("eb")))
        .build();
  }

  /** Returns the text of each content request that the live connection of {@code llm} received. */
  private static ImmutableList<String> liveRequestTexts(TestLlm llm) {
    return llm.getLiveRequestHistory().stream()
        .map(request -> request.content().map(Content::text))
        .flatMap(Optional::stream)
        .collect(toImmutableList());
  }

  /** Returns a live model that sends "from llm" and keeps its stream open until {@code done}. */
  private TestLlm createOpenLiveTestLlm(CompletableSubject done) {
    return createTestLlm(() ->
        Flowable.just(createLlmResponse(createContent("from llm"))).concatWith(done.toFlowable()));
  }

  private Content createContent(String text) {
    return Content.builder().parts(Part.builder().text(text).build()).build();
  }

  private static Content createInlineDataContent(byte[]... data) {
    return Content.builder()
        .parts(
            stream(data)
                .map(dataBytes -> Part.fromBytes(dataBytes, "example/octet-stream"))
                .toArray(Part[]::new))
        .build();
  }

  private static Content createInlineDataContent(String... data) {
    return createInlineDataContent(stream(data).map(d -> d.getBytes(UTF_8)).toArray(byte[][]::new));
  }

  @Test
  public void runAsync_createsInvocationSpan() {
    var unused =
        runner.runAsync("user", session.id(), createContent("test message")).toList().blockingGet();

    List<SpanData> spans = openTelemetryRule.getSpans();
    assertThat(spans).isNotEmpty();

    Optional<SpanData> invocationSpan =
        spans.stream().filter(span -> Objects.equals(span.getName(), "invocation")).findFirst();

    assertThat(invocationSpan).isPresent();
    assertThat(invocationSpan.get().hasEnded()).isTrue();
  }

  @Test
  public void runLive_success() throws Exception {
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
  }

  @Test
  public void runLive_runsBeforeRunAndAfterRunCallbacks() throws Exception {
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    InOrder inOrder = Mockito.inOrder(plugin);
    inOrder.verify(plugin).beforeRunCallback(any());
    inOrder.verify(plugin, atLeastOnce()).onEventCallback(any(), any());
    inOrder.verify(plugin).afterRunCallback(any());
  }

  @Test
  public void runLive_callerCancels_runsAfterRunCallback() throws Exception {
    // The model stream stays open, so only caller cancellation ends the run.
    TestLlm liveLlm = createTestLlm(Flowable::never);
    LlmAgent liveAgent = createTestAgentBuilder(liveLlm).build();
    Runner liveRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(liveAgent)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();
    Session liveSession = liveRunner.sessionService().createSession("test", "user").blockingGet();
    AtomicBoolean closedBeforeAfterRun = new AtomicBoolean();
    when(plugin.afterRunCallback(any()))
        .thenAnswer(invocation -> {
          closedBeforeAfterRun.set(
              liveLlm.getLiveRequestHistory().stream().anyMatch(LiveRequest::shouldClose));
          return Completable.complete();
        });
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        liveRunner.runLive(liveSession, liveRequestQueue, RunConfig.builder().build()).test();
    liveRequestQueue.content(createContent("from user"));
    verify(plugin, never()).afterRunCallback(any());

    testSubscriber.cancel();

    verify(plugin).afterRunCallback(any());
    // As in ADK Python, afterRun runs only after the agent stops and closes its connection.
    assertThat(closedBeforeAfterRun.get()).isTrue();
  }

  @Test
  public void runLive_callerCancelsDuringAfterRun_doesNotAbandonIt() throws Exception {
    CompletableSubject afterRun = CompletableSubject.create();
    when(plugin.afterRunCallback(any())).thenReturn(afterRun);
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();
    verify(plugin, timeout(5000)).afterRunCallback(any());

    testSubscriber.cancel();

    assertThat(afterRun.hasObservers()).isTrue();
    verify(plugin).afterRunCallback(any());
  }

  @Test
  public void runLive_callerCancels_runsAfterRunCallbackInCallerContext() throws Exception {
    ContextKey<String> testKey = ContextKey.named("test-key");
    AtomicReference<String> beforeRunValue = new AtomicReference<>();
    AtomicReference<String> afterRunValue = new AtomicReference<>();
    when(plugin.beforeRunCallback(any()))
        .thenAnswer(invocation -> {
          beforeRunValue.set(Context.current().get(testKey));
          return Maybe.empty();
        });
    when(plugin.afterRunCallback(any()))
        .thenAnswer(invocation -> {
          afterRunValue.set(Context.current().get(testKey));
          return Completable.complete();
        });
    Runner liveRunner = runnerWithOpenModelStream();
    Session liveSession = liveRunner.sessionService().createSession("test", "user").blockingGet();
    TestSubscriber<Event> testSubscriber;
    try (Scope scope = Context.current().with(testKey, "test-value").makeCurrent()) {
      testSubscriber =
          liveRunner
              .runLive(liveSession, new LiveRequestQueue(), RunConfig.builder().build())
              .test();
    }

    testSubscriber.cancel();

    verify(plugin).afterRunCallback(any());
    assertThat(beforeRunValue.get()).isEqualTo("test-value");
    assertThat(afterRunValue.get()).isEqualTo(beforeRunValue.get());
  }

  @Test
  public void runLive_callerCancelsDuringBeforeRun_skipsAfterRun() throws Exception {
    MaybeSubject<Content> beforeRun = MaybeSubject.create();
    when(plugin.beforeRunCallback(any())).thenReturn(beforeRun);
    Runner liveRunner = runnerWithOpenModelStream();
    Session liveSession = liveRunner.sessionService().createSession("test", "user").blockingGet();
    TestSubscriber<Event> testSubscriber =
        liveRunner.runLive(liveSession, new LiveRequestQueue(), RunConfig.builder().build()).test();
    verify(plugin).beforeRunCallback(any());

    testSubscriber.cancel();

    assertThat(beforeRun.hasObservers()).isFalse();
    verify(plugin, never()).afterRunCallback(any());
  }

  @Test
  public void runLive_callerCancelsAndAfterRunFails_callsOnRunError() throws Exception {
    Exception exception = new Exception("test");
    when(plugin.afterRunCallback(any())).thenReturn(Completable.error(exception));
    when(plugin.onRunErrorCallback(any(), any())).thenReturn(Completable.complete());
    Runner liveRunner = runnerWithOpenModelStream();
    Session liveSession = liveRunner.sessionService().createSession("test", "user").blockingGet();
    TestSubscriber<Event> testSubscriber =
        liveRunner.runLive(liveSession, new LiveRequestQueue(), RunConfig.builder().build()).test();

    testSubscriber.cancel();

    verify(plugin).afterRunCallback(any());
    verify(plugin).onRunErrorCallback(any(), eq(exception));
  }

  /** Returns a runner with {@code plugin}; its model stream stays open until the caller cancels. */
  private Runner runnerWithOpenModelStream() {
    LlmAgent liveAgent = createTestAgentBuilder(createTestLlm(Flowable::never)).build();
    return Runner.builder()
        .app(
            App.builder()
                .name("test")
                .rootAgent(liveAgent)
                .plugins(ImmutableList.of(plugin))
                .build())
        .build();
  }

  @Test
  public void runLive_beforeRunCallbackError_callsOnRunErrorAndSkipsAfterRun() throws Exception {
    Exception exception = new Exception("test");
    when(plugin.beforeRunCallback(any())).thenReturn(Maybe.error(exception));
    when(plugin.onRunErrorCallback(any(), any())).thenReturn(Completable.complete());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertError(exception);
    verify(plugin).onRunErrorCallback(any(), eq(exception));
    verify(plugin, never()).afterRunCallback(any());
  }

  @Test
  public void runLive_beforeRunCallbackContent_skipsAgent() throws Exception {
    when(plugin.beforeRunCallback(any())).thenReturn(Maybe.just(pluginContent));
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("will not be processed"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("model: from plugin");
    assertThat(liveRequestTexts(testLlm)).isEmpty();
    verify(plugin).afterRunCallback(any());
  }

  @Test
  public void runLive_beforeRunCallbackContent_passesThroughOnEventThenPersists() throws Exception {
    when(plugin.beforeRunCallback(any())).thenReturn(Maybe.just(pluginContent));
    when(plugin.onEventCallback(any(), any()))
        .thenAnswer(invocation -> {
          Event event = invocation.getArgument(1);
          return Maybe.just(event.toBuilder().content(createContent("from onEvent")).build());
        });
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    ImmutableList<Event> history =
        runner.sessionService().listEvents("test", "user", session.id()).blockingGet().events();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("model: from onEvent");
    assertThat(testSubscriber.values()).containsExactlyElementsIn(history);
  }

  @Test
  public void runLive_onEventCallback_replacesEmittedEvent() throws Exception {
    when(plugin.onEventCallback(any(), any()))
        .thenReturn(Maybe.just(TestUtils.createEvent("from plugin")));
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values()))
        .containsExactly("author: content for event from plugin");
  }

  // Each runLive opens a new connection and sends it the session's stored history.
  @Test
  public void runLive_newConnection_sendsStoredTranscriptionsAsHistory() throws Exception {
    TestLlm liveLlm =
        createTestLlm(
            heardResponse("My name "),
            heardResponse("is Ada."),
            spokenResponse("Nice to meet you, "),
            spokenResponse("Ada."));
    Runner liveRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(createTestAgentBuilder(liveLlm).build())
                    .build())
            .build();
    Session liveSession = liveRunner.sessionService().createSession("test", "user").blockingGet();

    runLiveToCompletion(liveRunner, liveSession.sessionKey());
    runLiveToCompletion(liveRunner, liveSession.sessionKey());

    LlmRequest secondConnection = liveLlm.getRequests().get(1);
    assertThat(secondConnection.contents())
        .containsExactly(
            Content.builder().role("user").parts(Part.fromText("My name is Ada.")).build(),
            Content.builder().role("model").parts(Part.fromText("Nice to meet you, Ada.")).build())
        .inOrder();
  }

  private static void runLiveToCompletion(Runner runner, SessionKey sessionKey) throws Exception {
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(sessionKey, liveRequestQueue, RunConfig.builder().build()).test();
    liveRequestQueue.close();
    testSubscriber.await();
    testSubscriber.assertComplete();
  }

  private static LlmResponse heardResponse(String text) {
    return LlmResponse.builder()
        .inputTranscription(Transcription.builder().text(text).build())
        .build();
  }

  private static LlmResponse spokenResponse(String text) {
    return LlmResponse.builder()
        .outputTranscription(Transcription.builder().text(text).build())
        .build();
  }

  @Test
  public void runLive_asyncSessionService_persistsEvents() throws Exception {
    BaseSessionService asyncSessionService =
        new AppendDelayingSessionService(new InMemorySessionService(), 10);
    Runner runnerWithAsyncSession =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .sessionService(asyncSessionService)
            .build();
    Session asyncSession =
        runnerWithAsyncSession.sessionService().createSession("test", "user").blockingGet();

    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runnerWithAsyncSession
            .runLive(asyncSession, liveRequestQueue, RunConfig.builder().build())
            .test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");

    // Verify that the events are successfully persisted to session history.
    ImmutableList<Event> history =
        runnerWithAsyncSession
            .sessionService()
            .listEvents("test", "user", asyncSession.id())
            .blockingGet()
            .events();
    assertThat(history.stream().filter(event -> event.author().equals("test agent")).count())
        .isEqualTo(1);
  }

  @Test
  public void runLive_userContentWithFunctionCall_failsRunWithoutSavingOrSending()
      throws Exception {
    TestLlm liveLlm = createTestLlm(Flowable::never);
    Runner liveRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(
                        createTestAgentBuilder(closingWithErrorEndsResponses(liveLlm)).build())
                    .build())
            .build();
    Session liveSession = liveRunner.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        liveRunner.runLive(liveSession, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(
        Content.builder()
            .role("user")
            .parts(Part.fromText("hi"), Part.fromFunctionCall("echo_tool", ImmutableMap.of()))
            .build());

    assertThat(testSubscriber.await(5, SECONDS)).isTrue();
    testSubscriber.assertError(error ->
        error instanceof IllegalArgumentException
            && error.getMessage().equals("User message cannot contain function calls."));
    assertThat(
            liveRunner
                .sessionService()
                .listEvents("test", "user", liveSession.id())
                .blockingGet()
                .events())
        .isEmpty();
    assertThat(liveLlm.getLiveRequestHistory().stream().anyMatch(r -> r.content().isPresent()))
        .isFalse();
  }

  /**
   * Wraps {@code llm} so that closing a connection with an error ends its responses with that
   * error, matching {@code GeminiLlmConnection}.
   */
  private static BaseLlm closingWithErrorEndsResponses(TestLlm llm) {
    return new BaseLlm("test-model") {
      @Override
      public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
        return llm.generateContent(llmRequest, stream);
      }

      @Override
      public BaseLlmConnection connect(LlmRequest llmRequest) {
        BaseLlmConnection connection = llm.connect(llmRequest);
        CompletableSubject closedWithError = CompletableSubject.create();
        return new BaseLlmConnection() {
          @Override
          public Completable sendHistory(List<Content> history) {
            return connection.sendHistory(history);
          }

          @Override
          public Completable sendContent(Content content) {
            return connection.sendContent(content);
          }

          @Override
          public Completable sendContent(Content content, boolean partial) {
            return connection.sendContent(content, partial);
          }

          @Override
          public Completable sendRealtime(Blob blob) {
            return connection.sendRealtime(blob);
          }

          @Override
          public Flowable<LlmResponse> receive() {
            return connection.receive().mergeWith(closedWithError);
          }

          @Override
          public void close() {
            connection.close();
          }

          @Override
          public void close(Throwable throwable) {
            connection.close(throwable);
            closedWithError.onError(throwable);
          }
        };
      }
    };
  }

  @Test
  public void runLive_userContent_savedToSessionBeforeSendUnlessPartial() throws Exception {
    TestLlm liveLlm = createTestLlm(Flowable::never);
    BaseSessionService delayingSessionService =
        new AppendDelayingSessionService(new InMemorySessionService(), 50);
    Runner liveRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(createTestAgentBuilder(liveLlm).executor(Runnable::run).build())
                    .build())
            .sessionService(delayingSessionService)
            .build();
    Session liveSession = delayingSessionService.createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        liveRunner.runLive(liveSession, liveRequestQueue, RunConfig.builder().build()).test();

    try {
      liveRequestQueue.content(createContent("partial"), /* partial= */ true);
      liveRequestQueue.content(createContent("whole"));
      assertThat(
              liveLlm.waitForLiveRequests(
                  request -> request.content().isPresent(), 2, Duration.ofSeconds(5)))
          .isTrue();

      // Read as soon as the model got the content: the session must already hold it.
      ImmutableList<Event> history =
          delayingSessionService
              .listEvents("test", "user", liveSession.id())
              .blockingGet()
              .events();
      Content partial = Content.builder().role("user").parts(Part.fromText("partial")).build();
      Content whole = Content.builder().role("user").parts(Part.fromText("whole")).build();
      assertThat(liveLlm.getLiveRequestHistory().get(0).content()).hasValue(partial);
      assertThat(liveLlm.getLiveRequestHistory().get(1).content()).hasValue(whole);
      assertThat(history.stream().map(event -> event.author())).containsExactly("user");
      assertThat(history.get(0).content()).hasValue(whole);
      testSubscriber.assertNoErrors();
    } finally {
      liveRequestQueue.close();
      testSubscriber.cancel();
    }
  }

  @Test
  public void runLive_withSessionKey_success() throws Exception {
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session.sessionKey(), liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
  }

  @Test
  public void runLive_withToolExecution() throws Exception {
    LlmAgent agentWithTool =
        createTestAgentBuilder(testLlmWithFunctionCall).tools(ImmutableList.of(echoTool)).build();
    Runner runnerWithTool =
        Runner.builder().app(App.builder().name("test").rootAgent(agentWithTool).build()).build();
    Session sessionWithTool =
        runnerWithTool.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runnerWithTool
            .runLive(sessionWithTool, liveRequestQueue, RunConfig.builder().build())
            .test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values()))
        .containsExactly(
            "test agent: FunctionCall(name=echo_tool, args={args_name=args_value})",
            "test agent: FunctionResponse(name=echo_tool,"
                + " response={result={args_name=args_value}})",
            "test agent: done");
  }

  @Test
  public void runLive_llmError() throws Exception {
    Exception exception = new Exception("LLM test error");
    TestLlm failingTestLlm = createTestLlm(Flowable.error(exception));
    LlmAgent agent = createTestAgentBuilder(failingTestLlm).build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    // No liveRequestQueue.close() here as the LLM throws an error

    testSubscriber.await();
    testSubscriber.assertError(exception);
  }

  @Test
  public void runLive_toolError() throws Exception {
    LlmAgent agentWithFailingTool =
        createTestAgentBuilder(testLlmWithFunctionCall)
            .tools(ImmutableList.of(failingEchoTool))
            .build();
    Runner runnerWithFailingTool =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agentWithFailingTool).build())
            .build();
    Session sessionWithFailingTool =
        runnerWithFailingTool.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        runnerWithFailingTool
            .runLive(sessionWithFailingTool, liveRequestQueue, RunConfig.builder().build())
            .test();

    liveRequestQueue.content(createContent("from user"));
    // No liveRequestQueue.close() here as the tool throws an error

    testSubscriber.await();
    testSubscriber.assertError(RuntimeException.class);
    assertThat(simplifyEvents(testSubscriber.values()))
        .containsExactly("test agent: FunctionCall(name=echo_tool, args={args_name=args_value})");
  }

  @Test
  public void runLive_createsInvocationSpan() {
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    var unused = runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();

    List<SpanData> spans = openTelemetryRule.getSpans();
    assertThat(spans).isNotEmpty();

    Optional<SpanData> invocationSpan =
        spans.stream().filter(span -> Objects.equals(span.getName(), "invocation")).findFirst();

    assertThat(invocationSpan).isPresent();
    assertThat(invocationSpan.get().hasEnded()).isTrue();
  }

  @Test
  public void runAsync_createsToolSpansWithCorrectParent() {
    LlmAgent agentWithTool =
        createTestAgentBuilder(testLlmWithFunctionCall).tools(ImmutableList.of(echoTool)).build();
    Runner runnerWithTool =
        Runner.builder().app(App.builder().name("test").rootAgent(agentWithTool).build()).build();
    Session sessionWithTool =
        runnerWithTool.sessionService().createSession("test", "user").blockingGet();

    var unused =
        runnerWithTool
            .runAsync(
                sessionWithTool.sessionKey(),
                createContent("from user"),
                RunConfig.builder().build())
            .toList()
            .blockingGet();

    List<SpanData> spans = openTelemetryRule.getSpans();
    List<SpanData> llmSpans = spans.stream().filter(s -> s.getName().equals("call_llm")).toList();
    List<SpanData> toolSpans =
        spans.stream().filter(s -> s.getName().equals("execute_tool echo_tool")).toList();

    assertThat(llmSpans).hasSize(2);
    assertThat(toolSpans).hasSize(1);

    List<String> llmSpanIds = llmSpans.stream().map(s -> s.getSpanContext().getSpanId()).toList();
    String toolParentId = toolSpans.get(0).getParentSpanContext().getSpanId();

    assertThat(llmSpanIds).contains(toolParentId);
  }

  @Test
  public void runLive_createsToolSpansWithCorrectParent() throws Exception {
    LlmAgent agentWithTool =
        createTestAgentBuilder(testLlmWithFunctionCall).tools(ImmutableList.of(echoTool)).build();
    Runner runnerWithTool =
        Runner.builder().app(App.builder().name("test").rootAgent(agentWithTool).build()).build();
    Session sessionWithTool =
        runnerWithTool.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runnerWithTool
            .runLive(sessionWithTool.sessionKey(), liveRequestQueue, RunConfig.builder().build())
            .test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();

    List<SpanData> spans = openTelemetryRule.getSpans();
    List<SpanData> llmSpans = spans.stream().filter(s -> s.getName().equals("call_llm")).toList();
    List<SpanData> toolSpans =
        spans.stream().filter(s -> s.getName().equals("execute_tool echo_tool")).toList();

    // In runLive, there is one call_llm span for the execution
    assertThat(llmSpans).hasSize(1);
    assertThat(toolSpans).hasSize(1);

    List<String> llmSpanIds = llmSpans.stream().map(s -> s.getSpanContext().getSpanId()).toList();
    String toolParentId = toolSpans.get(0).getParentSpanContext().getSpanId();

    assertThat(llmSpanIds).contains(toolParentId);
  }

  @Test
  public void runAsync_withoutSessionAndAutoCreateSessionTrue_createsSession() {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(true).build();
    String newSessionId = UUID.randomUUID().toString();

    var events =
        runner
            .runAsync("user", newSessionId, createContent("from user"), runConfig)
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");
    assertThat(
            runner
                .sessionService()
                .getSession("test", "user", newSessionId, Optional.empty())
                .blockingGet())
        .isNotNull();
  }

  @Test
  public void runAsync_withoutSessionAndAutoCreateSessionTrue_withSessionKey_createsSession() {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(true).build();
    SessionKey sessionKey = new SessionKey("test", "user", UUID.randomUUID().toString());

    var events =
        runner.runAsync(sessionKey, createContent("from user"), runConfig).toList().blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");
    assertThat(runner.sessionService().getSession(sessionKey, null).blockingGet()).isNotNull();
  }

  @Test
  public void runAsync_withoutSessionAndAutoCreateSessionFalse_throwsException() {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(false).build();
    String newSessionId = UUID.randomUUID().toString();

    runner
        .runAsync("user", newSessionId, createContent("from user"), runConfig)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  @Test
  public void runAsync_withoutSessionAndAutoCreateSessionFalse_withSessionKey_throwsException() {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(false).build();
    SessionKey sessionKey = new SessionKey("test", "user", UUID.randomUUID().toString());

    runner
        .runAsync(sessionKey, createContent("from user"), runConfig)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  @Test
  public void runLive_withoutSessionAndAutoCreateSessionTrue_createsSession() throws Exception {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(true).build();
    String newSessionId = UUID.randomUUID().toString();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner.runLive("user", newSessionId, liveRequestQueue, runConfig).test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
    assertThat(
            runner
                .sessionService()
                .getSession("test", "user", newSessionId, Optional.empty())
                .blockingGet())
        .isNotNull();
  }

  @Test
  public void runLive_withoutSessionAndAutoCreateSessionTrue_withSessionKey_createsSession()
      throws Exception {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(true).build();
    SessionKey sessionKey = new SessionKey("test", "user", UUID.randomUUID().toString());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner.runLive(sessionKey, liveRequestQueue, runConfig).test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
    assertThat(runner.sessionService().getSession(sessionKey, null).blockingGet()).isNotNull();
  }

  @Test
  public void runLive_withoutSessionAndAutoCreateSessionFalse_throwsException() {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(false).build();
    String newSessionId = UUID.randomUUID().toString();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    runner
        .runLive("user", newSessionId, liveRequestQueue, runConfig)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  @Test
  public void runLive_withoutSessionAndAutoCreateSessionFalse_withSessionKey_throwsException() {
    RunConfig runConfig = RunConfig.builder().setAutoCreateSession(false).build();
    SessionKey sessionKey = new SessionKey("test", "user", UUID.randomUUID().toString());
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    runner
        .runLive(sessionKey, liveRequestQueue, runConfig)
        .test()
        .assertError(IllegalArgumentException.class);
  }

  @Test
  public void runAsync_withToolConfirmation() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("Response after observing tool needs confirmation."),
            createTextLlmResponse("Response after user confirmed."));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .tools(FunctionTool.create(Tools.class, "echoTool", /* requireConfirmation= */ true))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> eventsBeforeConfirmation =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("from user")))
            .toList()
            .blockingGet();
    FunctionCall askUserConfirmationFunctionCall =
        Iterables.getOnlyElement(
            eventsBeforeConfirmation.stream()
                .map(Functions::getAskUserConfirmationFunctionCalls)
                .filter(functionCalls -> !functionCalls.isEmpty())
                .findFirst()
                .get());
    List<Event> eventsAfterConfirmation =
        runner
            .runAsync(
                "user",
                session.id(),
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id(askUserConfirmationFunctionCall.id().get())
                                .name(askUserConfirmationFunctionCall.name().get())
                                .response(ImmutableMap.of("confirmed", true)))
                        .build()))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(eventsBeforeConfirmation))
        .containsExactly(
            "test agent: FunctionCall(name=echoTool, args={message=hello})",
            "test agent: FunctionCall(name=adk_request_confirmation,"
                + " args={originalFunctionCall=FunctionCall{id=Optional[tool_call_id],"
                + " args=Optional[{message=hello}], name=Optional[echoTool],"
                + " partialArgs=Optional.empty, willContinue=Optional.empty},"
                + " toolConfirmation=ToolConfirmation{hint=Please approve or reject the tool call"
                + " echoTool() by responding with a FunctionResponse with an expected"
                + " ToolConfirmation payload., confirmed=false, payload=null}})",
            "test agent: FunctionResponse(name=echoTool, response={error=This tool call requires"
                + " confirmation, please approve or reject.})",
            "test agent: Response after observing tool needs confirmation.")
        .inOrder();
    assertThat(simplifyEvents(eventsAfterConfirmation))
        .containsExactly(
            "test agent: FunctionResponse(name=echoTool, response={message=hello})",
            "test agent: Response after user confirmed.")
        .inOrder();
    assertThat(testLlm.getLastRequest().contents().stream().map(TestUtils::formatContent))
        .containsExactly(
            "from user",
            "FunctionCall(name=echoTool, args={message=hello})",
            "FunctionResponse(name=echoTool, response={message=hello})")
        .inOrder();
  }

  // HITL tool confirmation must resume the originating sub-agent even when wrapped inside a
  // non-LlmAgent workflow agent (e.g. SequentialAgent).
  @Test
  public void runAsync_withToolConfirmation_inSequentialAgentSubAgent_resumesSubAgent() {
    TestLlm childTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("Response after observing tool needs confirmation."),
            createTextLlmResponse("Response after user confirmed."));
    LlmAgent childAgent =
        createTestAgentBuilder(childTestLlm)
            .name("child_agent")
            .tools(FunctionTool.create(Tools.class, "echoTool", /* requireConfirmation= */ true))
            .build();
    SequentialAgent workflowAgent =
        SequentialAgent.builder()
            .name("workflow_agent")
            .subAgents(ImmutableList.of(childAgent))
            .build();
    // Root transfers to workflow_agent to mirror the bug report's control flow.
    TestLlm rootTestLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(
                    Part.fromFunctionCall(
                        "transfer_to_agent", ImmutableMap.of("agent_name", "workflow_agent")))));
    LlmAgent rootAgent =
        createTestAgentBuilder(rootTestLlm)
            .name("root_agent")
            .subAgents(ImmutableList.of(workflowAgent))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> eventsBeforeConfirmation =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("from user")))
            .toList()
            .blockingGet();
    FunctionCall askUserConfirmationFunctionCall =
        Iterables.getOnlyElement(
            eventsBeforeConfirmation.stream()
                .map(Functions::getAskUserConfirmationFunctionCalls)
                .filter(functionCalls -> !functionCalls.isEmpty())
                .findFirst()
                .get());
    List<Event> eventsAfterConfirmation =
        runner
            .runAsync(
                "user",
                session.id(),
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id(askUserConfirmationFunctionCall.id().get())
                                .name(askUserConfirmationFunctionCall.name().get())
                                .response(ImmutableMap.of("confirmed", true)))
                        .build()))
            .toList()
            .blockingGet();

    // The originating child agent (not the root agent) must execute the tool.
    assertThat(simplifyEvents(eventsAfterConfirmation))
        .containsExactly(
            "child_agent: FunctionResponse(name=echoTool, response={message=hello})",
            "child_agent: Response after user confirmed.")
        .inOrder();
  }

  // The approval's new invocation must run the child on its parallel branch, where its request is.
  @Test
  public void runAsync_withToolConfirmation_inParallelAgentSubAgent_callsOriginalFunction() {
    TestLlm childTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("Response after observing tool needs confirmation."),
            createTextLlmResponse("Response after user confirmed."));
    LlmAgent childAgent =
        createTestAgentBuilder(childTestLlm)
            .name("child_agent")
            .tools(confirmingEchoFunctionTool())
            .build();
    ParallelAgent rootAgent =
        ParallelAgent.builder()
            .name("parallel_agent")
            .subAgents(ImmutableList.of(childAgent, textAgent("sibling_agent", "Sibling done.")))
            .build();

    ImmutableList<Event> eventsAfterConfirmation = approveToolConfirmation(rootAgent, "from user");

    assertThat(simplifyEvents(eventsAfterConfirmation))
        .containsExactly(
            "child_agent: FunctionResponse(name=echoTool, response={message=hello})",
            "child_agent: Response after user confirmed.")
        .inOrder();
    assertThat(eventsAfterConfirmation.stream().map(event -> event.branch().orElse(null)))
        .containsExactly("parallel_agent.child_agent", "parallel_agent.child_agent");
    // As on the first turn, the sibling branch stays out of the child's prompt.
    assertThat(childTestLlm.getLastRequest().contents().stream().map(TestUtils::formatContent))
        .containsExactly(
            "from user",
            "FunctionCall(name=echoTool, args={message=hello})",
            "FunctionResponse(name=echoTool, response={message=hello})")
        .inOrder();
  }

  // A SequentialAgent between the ParallelAgent and the child makes the restored branch deeper.
  @Test
  public void runAsync_withToolConfirmation_inNestedParallelBranch_callsOriginalFunction() {
    LlmAgent childAgent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
                    createTextLlmResponse("Response after observing tool needs confirmation."),
                    createTextLlmResponse("Response after user confirmed.")))
            .name("child_agent")
            .tools(confirmingEchoFunctionTool())
            .build();
    SequentialAgent sequentialAgent =
        SequentialAgent.builder()
            .name("sequential_agent")
            .subAgents(ImmutableList.of(childAgent))
            .build();
    ParallelAgent rootAgent =
        ParallelAgent.builder()
            .name("parallel_agent")
            .subAgents(
                ImmutableList.of(sequentialAgent, textAgent("sibling_agent", "Sibling done.")))
            .build();

    ImmutableList<Event> eventsAfterConfirmation = approveToolConfirmation(rootAgent, "from user");

    assertThat(simplifyEvents(eventsAfterConfirmation))
        .containsExactly(
            "child_agent: FunctionResponse(name=echoTool, response={message=hello})",
            "child_agent: Response after user confirmed.")
        .inOrder();
    assertThat(eventsAfterConfirmation.stream().map(event -> event.branch().orElse(null)))
        .containsExactly(
            "parallel_agent.sequential_agent.child_agent",
            "parallel_agent.sequential_agent.child_agent");
  }

  // The approval must restore the branch of the call it answers, not the agent's latest branch.
  @Test
  public void runAsync_withToolConfirmation_afterAgentRanOnAnotherBranch_callsOriginalFunction() {
    LlmAgent agentB =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
                    createTextLlmResponse("Response after observing tool needs confirmation."),
                    createTextLlmResponse("Response to the second message."),
                    createTextLlmResponse("Response after user confirmed.")))
            .name("agent_b")
            .tools(confirmingEchoFunctionTool())
            .build();
    LlmAgent agentA =
        createTestAgentBuilder(createTestLlm(createTransferToAgentResponse("agent_b")))
            .name("agent_a")
            .build();
    LlmAgent leadAgent =
        createTestAgentBuilder(
                createTestLlm(
                    createTransferToAgentResponse("agent_a"),
                    createTransferToAgentResponse("agent_b")))
            .name("lead_agent")
            .subAgents(ImmutableList.of(agentA, agentB))
            .build();
    ParallelAgent rootAgent =
        ParallelAgent.builder()
            .name("parallel_agent")
            .subAgents(
                ImmutableList.of(
                    leadAgent, textAgent("sibling_agent", "Sibling done.", "Sibling done again.")))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session session = newSession(runner);
    // agent_b asks for confirmation after a transfer from its peer agent_a.
    FunctionCall askUserConfirmationFunctionCall =
        runTurnAskingConfirmation(runner, session, "from user");
    // lead_agent then transfers to agent_b directly, which runs it on a shorter branch.
    var unused = runTurn(runner, session, "second message");

    ImmutableList<Event> eventsAfterConfirmation =
        approveConfirmation(runner, session, askUserConfirmationFunctionCall);

    assertThat(simplifyEvents(eventsAfterConfirmation))
        .containsExactly(
            "agent_b: FunctionResponse(name=echoTool, response={message=hello})",
            "agent_b: Response after user confirmed.")
        .inOrder();
    assertThat(eventsAfterConfirmation.stream().map(event -> event.branch().orElse(null)))
        .containsExactly(
            "parallel_agent.lead_agent.agent_a.agent_b",
            "parallel_agent.lead_agent.agent_a.agent_b");
  }

  private static LlmResponse createTransferToAgentResponse(String agentName) {
    return createLlmResponse(
        Content.fromParts(
            Part.fromFunctionCall("transfer_to_agent", ImmutableMap.of("agent_name", agentName))));
  }

  // runLive restores the child's branch too, so an approval already in the session is honored.
  @Test
  public void runLive_withToolConfirmationApproved_inParallelAgentSubAgent_callsOriginalFunction()
      throws Exception {
    LlmAgent childAgent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
                    createTextLlmResponse("Response after observing tool needs confirmation.")))
            .name("child_agent")
            .tools(confirmingEchoFunctionTool())
            .build();
    ParallelAgent rootAgent =
        ParallelAgent.builder()
            .name("parallel_agent")
            .subAgents(ImmutableList.of(childAgent, textAgent("sibling_agent", "Sibling done.")))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session session = newSession(runner);
    FunctionCall askUserConfirmationFunctionCall =
        runTurnAskingConfirmation(runner, session, "from user");
    Session updatedSession = reloadSession(runner, session);
    var unused =
        runner
            .sessionService()
            .appendEvent(
                updatedSession,
                Event.builder()
                    .id(Event.generateEventId())
                    .invocationId(InvocationContext.newInvocationContextId())
                    .author("user")
                    .content(
                        functionResponseContent(
                            askUserConfirmationFunctionCall.id().orElseThrow(),
                            askUserConfirmationFunctionCall.name().orElseThrow(),
                            ImmutableMap.of("confirmed", true)))
                    .build())
            .blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner.runLive(updatedSession, liveRequestQueue, RunConfig.builder().build()).test();
    liveRequestQueue.close();
    testSubscriber.await();

    Event firstEvent = testSubscriber.values().get(0);
    assertThat(simplifyEvents(ImmutableList.of(firstEvent)))
        .containsExactly("child_agent: FunctionResponse(name=echoTool, response={message=hello})");
    assertThat(firstEvent.branch()).hasValue("parallel_agent.child_agent");
  }

  /** Approves, on a default runner, the confirmation a first turn of {@code text} asks for. */
  private static ImmutableList<Event> approveToolConfirmation(BaseAgent rootAgent, String text) {
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session session = newSession(runner);
    return approveConfirmation(runner, session, runTurnAskingConfirmation(runner, session, text));
  }

  // Gating: with resumability OFF (default) the flow does NOT pause on a long-running call; it
  // keeps
  // calling the model as before. Pairs with the resumable test above.
  @Test
  public void runAsync_withLongRunningCall_resumabilityDisabled_doesNotPause() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("after pending call"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("agent")
            .tools(
                FunctionTool.create(
                    Tools.class,
                    "echoTool",
                    /* requireConfirmation= */ false,
                    /* isLongRunning= */ true))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("from user")))
            .toList()
            .blockingGet();

    // No pause: the flow made a second model call and surfaced its response.
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(simplifyEvents(events)).contains("agent: after pending call");
  }

  // A long-running tool awaiting an external result (real HITL, e.g. human input) returns nothing
  // yet. The invocation must end after the single model call rather than re-invoking the model with
  // a placeholder response and looping until the call limit. Matches Python ADK v1: the function
  // response is skipped and the long-running call event is treated as final.
  @Test
  public void runAsync_withLongRunningCall_noImmediateResult_endsAfterSingleModelCall() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")),
            // Extra response the flow must NOT consume; reaching it means it looped.
            createTextLlmResponse("should not be reached"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("agent")
            .tools(
                FunctionTool.create(
                    Tools.class,
                    "pendingTool",
                    /* requireConfirmation= */ false,
                    /* isLongRunning= */ true))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("from user")))
            .toList()
            .blockingGet();

    // Ended after the single long-running call: no function response, no second model call.
    assertThat(testLlm.getRequests()).hasSize(1);
    assertThat(simplifyEvents(events)).doesNotContain("agent: should not be reached");
  }

  // The long-running call event is now a final response, but it carries no text. An agent with an
  // outputKey must not overwrite that key with an empty string. Matches ADK Python's output_key
  // guard, which skips final events that have no text part.
  @Test
  public void runAsync_withLongRunningCall_andOutputKey_doesNotWriteEmptyOutput() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingTool", ImmutableMap.of("message", "hello")));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("agent")
            .outputKey("result")
            .tools(
                FunctionTool.create(
                    Tools.class,
                    "pendingTool",
                    /* requireConfirmation= */ false,
                    /* isLongRunning= */ true))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("from user")))
            .toList()
            .blockingGet();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).actions().stateDelta()).doesNotContainKey("result");
  }

  // Mirrors ADK Python's test_functions_long_running.test_async_function: a long-running tool that
  // reports a non-empty "pending" status drives a multi-turn lifecycle. The initial pending result
  // is summarized, then the caller injects progress/result function responses over later turns,
  // each summarized by the model, and the tool executes exactly once across the whole lifecycle.
  @Test
  public void runAsync_longRunningCall_multiTurnLifecycle_executesToolOnce() {
    Tools.pendingProgressToolCalls.set(0);
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "lro_call_id", "pendingProgressTool", ImmutableMap.of("message", "hi")),
            createTextLlmResponse("response1"),
            createTextLlmResponse("response2"),
            createTextLlmResponse("response3"),
            createTextLlmResponse("response4"));
    LlmAgent agent =
        createTestAgentBuilder(testLlm)
            .name("agent")
            .tools(
                FunctionTool.create(
                    Tools.class,
                    "pendingProgressTool",
                    /* requireConfirmation= */ false,
                    /* isLongRunning= */ true))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    // Turn 1: the model calls the long-running tool; the pending result is summarized.
    List<Event> turn1 =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("test1")))
            .toList()
            .blockingGet();
    assertThat(testLlm.getRequests()).hasSize(2);
    assertThat(turn1.get(0).longRunningToolIds().get())
        .contains(turn1.get(0).functionCalls().get(0).id().get());
    assertThat(simplifyEvents(turn1))
        .containsExactly(
            "agent: FunctionCall(name=pendingProgressTool, args={message=hi})",
            "agent: FunctionResponse(name=pendingProgressTool, response={status=pending})",
            "agent: response1")
        .inOrder();
    assertThat(Tools.pendingProgressToolCalls.get()).isEqualTo(1);

    // Turn 2: the caller injects a progress update; the model summarizes, tool not re-run.
    assertThat(simplifyEvents(resumeWithStatus(runner, session, "still waiting")))
        .containsExactly("agent: response2");
    assertThat(testLlm.getRequests()).hasSize(3);

    // Turn 3: the caller injects the result.
    assertThat(simplifyEvents(resumeWithStatus(runner, session, "done")))
        .containsExactly("agent: response3");
    assertThat(testLlm.getRequests()).hasSize(4);

    // Turn 4: a further result is still accepted and summarized.
    assertThat(simplifyEvents(resumeWithStatus(runner, session, "done again")))
        .containsExactly("agent: response4");
    assertThat(testLlm.getRequests()).hasSize(5);

    // The tool executed exactly once across the whole lifecycle.
    assertThat(Tools.pendingProgressToolCalls.get()).isEqualTo(1);
  }

  private static List<Event> resumeWithStatus(Runner runner, Session session, String status) {
    return runner
        .runAsync(
            "user",
            session.id(),
            Content.fromParts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("lro_call_id")
                            .name("pendingProgressTool")
                            .response(ImmutableMap.of("status", status)))
                    .build()))
        .toList()
        .blockingGet();
  }

  // Resumability disabled (default): a SequentialAgent(A, B, C) does not pause on B's HITL call, so
  // all sub-agents run in the same turn — matching Python ADK v1 with resumability disabled.
  @Test
  public void
      runAsync_withToolConfirmation_inSequentialAgent_resumabilityDisabled_runsAllSubAgents() {
    LlmAgent agentA =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("agent A done")))
            .name("a_agent")
            .build();
    TestLlm bTestLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "tool_call_id", "echoTool", ImmutableMap.of("message", "hello")),
            createTextLlmResponse("Response after observing tool needs confirmation."));
    LlmAgent agentB =
        createTestAgentBuilder(bTestLlm)
            .name("b_agent")
            .tools(FunctionTool.create(Tools.class, "echoTool", /* requireConfirmation= */ true))
            .build();
    LlmAgent agentC =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("agent C done")))
            .name("c_agent")
            .build();
    SequentialAgent workflowAgent =
        SequentialAgent.builder()
            .name("workflow_agent")
            .subAgents(ImmutableList.of(agentA, agentB, agentC))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(workflowAgent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("from user")))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).contains("a_agent: agent A done");
    assertThat(simplifyEvents(events)).contains("c_agent: agent C done");
  }

  // ResumabilityConfig is off by default and reflects the configured value.
  @Test
  public void resumabilityConfig_defaultsToNotResumable() {
    assertThat(ResumabilityConfig.builder().build().isResumable()).isFalse();
    assertThat(ResumabilityConfig.builder().resumable(true).build().isResumable()).isTrue();
  }

  // Orphan function responses (id not matching any prior call) should fall back to the root agent.
  @Test
  public void runAsync_withFunctionResponseNotMatchingAnyCall_fallsBackToRootAgent() {
    TestLlm rootLlm = createTestLlm(createTextLlmResponse("after function response"));
    LlmAgent rootAgent = createTestAgentBuilder(rootLlm).name("root_agent").build();
    Runner runner =
        Runner.builder().app(App.builder().name("test").rootAgent(rootAgent).build()).build();
    Session session = runner.sessionService().createSession("test", "user").blockingGet();

    // Function response with id that does not match any prior function call.
    List<Event> events =
        runner
            .runAsync(
                "user",
                session.id(),
                Content.fromParts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("non_existent_id")
                                .name("orphanFn")
                                .response(ImmutableMap.of("x", 1)))
                        .build()))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("root_agent: after function response");
  }

  @Test
  public void close_closesPluginsAndCodeExecutors() {
    BasePlugin plugin = mockPlugin("close_test_plugin");
    when(plugin.close()).thenReturn(Completable.complete());
    LlmAgent agentWithCodeExecutor = createTestAgentBuilder(testLlm).build();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agentWithCodeExecutor)
                    .plugins(ImmutableList.of(plugin))
                    .build())
            .build();

    runner.close().blockingAwait();

    verify(plugin).close();
  }

  @Test
  public void runAsync_contextPropagation() {
    ContextKey<String> testKey = ContextKey.named("test-key");
    Context testContext = Context.current().with(testKey, "test-value");

    List<Event> events;
    try (Scope scope = testContext.makeCurrent()) {
      events =
          runner
              .runAsync("user", session.id(), createContent("test message"))
              .doOnNext(
                  event -> {
                    assertThat(Context.current().get(testKey)).isEqualTo("test-value");
                  })
              .toList()
              .blockingGet();
    }

    assertThat(simplifyEvents(events)).containsExactly("test agent: from llm");
  }

  @Test
  public void runAsync_queuedRun_preservesCallerContext() {
    PublishProcessor<LlmResponse> firstResponse = PublishProcessor.create();
    AtomicInteger calls = new AtomicInteger();
    TestLlm model =
        new TestLlm(() ->
            calls.getAndIncrement() == 0
                ? firstResponse
                : Flowable.just(createTextLlmResponse("queued done")));
    runner =
        Runner.builder()
            .agent(createTestAgent(model))
            .appName("test")
            .sessionService(runner.sessionService())
            .build();
    TestSubscriber<Event> first = new TestSubscriber<>();
    TestSubscriber<Event> queued = new TestSubscriber<>();
    ContextKey<String> testKey = ContextKey.named("queued-caller");
    try (Scope scope = Context.current().with(testKey, "caller-value").makeCurrent()) {
      runner.runAsync("user", session.id(), createContent("A")).subscribe(first);
      runner
          .runAsync("user", session.id(), createContent("B"))
          .doOnNext(event -> {
            assertThat(Context.current().get(testKey)).isEqualTo("caller-value");
          })
          .subscribe(queued);
      firstResponse.onNext(createTextLlmResponse("first done"));
      firstResponse.onComplete();
      first.assertComplete().assertNoErrors();
      queued.awaitDone(10, SECONDS).assertComplete().assertNoErrors().assertValueCount(1);
    } finally {
      first.cancel();
      queued.cancel();
    }
  }

  @Test
  public void runAsync_queuedRunWithTrampolineScheduler_startsOnFinishingThread() {
    PublishProcessor<LlmResponse> firstResponse = PublishProcessor.create();
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<Thread> queuedThread = new AtomicReference<>();
    TestLlm model =
        new TestLlm(() ->
            calls.getAndIncrement() == 0
                ? firstResponse
                : Flowable.defer(() -> {
                  queuedThread.set(Thread.currentThread());
                  return Flowable.just(createTextLlmResponse("queued done"));
                }));
    runner =
        Runner.builder()
            .agent(createTestAgent(model))
            .appName("test")
            .sessionService(runner.sessionService())
            .scheduler(Schedulers.trampoline())
            .build();
    TestSubscriber<Event> first = runner.runAsync("user", session.id(), createContent("A")).test();
    TestSubscriber<Event> queued = runner.runAsync("user", session.id(), createContent("B")).test();
    try {
      firstResponse.onNext(createTextLlmResponse("first done"));
      firstResponse.onComplete();

      // Trampoline runs the queued run inline, before the call that finished A returns.
      first.assertComplete().assertNoErrors();
      queued.assertComplete().assertNoErrors().assertValueCount(1);
      assertThat(queuedThread.get()).isSameInstanceAs(Thread.currentThread());
    } finally {
      first.cancel();
      queued.cancel();
    }
  }

  @Test
  public void runLive_contextPropagation() throws Exception {
    ContextKey<String> testKey = ContextKey.named("test-key");
    Context testContext = Context.current().with(testKey, "test-value");
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber;
    try (Scope scope = testContext.makeCurrent()) {
      testSubscriber =
          runner
              .runLive(session, liveRequestQueue, RunConfig.builder().build())
              .doOnNext(
                  event -> {
                    assertThat(Context.current().get(testKey)).isEqualTo("test-value");
                  })
              .test();
    }

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
  }

  @Test
  public void buildRunnerWithPlugins_success() {
    BasePlugin plugin1 = mockPlugin("test1");
    BasePlugin plugin2 = mockPlugin("test2");
    Runner runner = Runner.builder().agent(agent).appName("test").plugins(plugin1, plugin2).build();
    assertThat(runner.pluginManager().getPlugins()).containsExactly(plugin1, plugin2);
  }

  public static class Tools {
    private Tools() {}

    public static ImmutableMap<String, Object> echoTool(String message) {
      return ImmutableMap.of("message", message);
    }

    // A long-running tool awaiting an external result has nothing to return yet; FunctionTool
    // coerces the absent return into an empty response.
    @SuppressWarnings("unused") // Invoked reflectively by FunctionTool.
    public static @Nullable ImmutableMap<String, Object> pendingTool(String message) {
      return null;
    }

    static final AtomicInteger pendingProgressToolCalls = new AtomicInteger(0);

    // A long-running tool that reports progress: it returns a non-empty "pending" status on the
    // initial call. Counts executions so a test can assert it runs exactly once across turns.
    @SuppressWarnings("unused") // Invoked reflectively by FunctionTool.
    public static ImmutableMap<String, Object> pendingProgressTool(String message) {
      pendingProgressToolCalls.incrementAndGet();
      return ImmutableMap.of("status", "pending");
    }
  }

  @Test
  public void runner_executesSaveArtifactFlow() {
    // arrange
    final AtomicInteger artifactsSavedCounter = new AtomicInteger();
    BaseArtifactService mockArtifactService = Mockito.mock(BaseArtifactService.class);
    when(mockArtifactService.saveArtifact(any(), any(), any(), any(), any()))
        .thenReturn(
            Single.defer(
                () -> {
                  // we want to assert not only that the saveArtifact method was
                  // called, but also that the flow that it returned was run, so
                  // we need to record the call in a counter
                  artifactsSavedCounter.incrementAndGet();
                  return Single.just(42);
                }));
    Runner runner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .artifactService(mockArtifactService)
            .build();
    session = runner.sessionService().createSession("test", "user").blockingGet();
    // each inline data will be saved using our mock artifact service
    Content content = createInlineDataContent("test data", "test data 2");
    RunConfig runConfig = RunConfig.builder().setSaveInputBlobsAsArtifacts(true).build();

    // act
    var events = runner.runAsync("user", session.id(), content, runConfig).test();

    // assert
    events.assertComplete();
    // artifacts were saved
    assertThat(artifactsSavedCounter.get()).isEqualTo(2);
    // agent was run
    assertThat(simplifyEvents(events.values())).containsExactly("test agent: from llm");
  }

  private static final String BLOB_MIME_TYPE = "example/octet-stream";

  private static final String BLOB_PAYLOAD = "blob payload";

  private static final String PLACEHOLDER_FORMAT =
      "Uploaded file: %s. It has been saved to the artifacts";

  private static Part blobPart() {
    return Part.fromBytes(BLOB_PAYLOAD.getBytes(UTF_8), BLOB_MIME_TYPE);
  }

  /** The text the runner substitutes for the blob it offloaded to {@code fileName}. */
  private static String placeholderFor(String fileName) {
    return PLACEHOLDER_FORMAT.formatted(fileName);
  }

  /**
   * A message whose parts list is immutable: {@code Content.Builder.parts(List)} stores the
   * caller's list without copying it.
   */
  private static Content immutablePartsMessage() {
    return Content.builder()
        .role("user")
        .parts(ImmutableList.of(Part.fromText("hello"), blobPart()))
        .build();
  }

  /** A message whose parts list genai itself collected into an {@code ImmutableList}. */
  private static Content partBuilderPartsMessage() {
    return Content.builder()
        .role("user")
        .parts(Part.fromText("hello").toBuilder(), blobPart().toBuilder())
        .build();
  }

  /**
   * A message whose parts list accepts {@code set}. Used where the assertion is that the runner
   * leaves the caller's message alone: with an immutable list the runner could not have modified it
   * either way, so only a mutable one distinguishes copying from rewriting in place.
   */
  private static Content mutablePartsMessage() {
    return Content.builder()
        .role("user")
        .parts(new ArrayList<>(ImmutableList.of(Part.fromText("hello"), blobPart())))
        .build();
  }

  /**
   * A message carrying two blobs, at part indices 1 and 2. The runner names each artifact after the
   * index of the part it came from, so only a message with more than one blob distinguishes that
   * from a running counter.
   */
  private static Content twoBlobsMessage() {
    return Content.builder()
        .role("user")
        .parts(ImmutableList.of(Part.fromText("hello"), blobPart(), blobPart()))
        .build();
  }

  private static RunConfig saveInputBlobs(boolean enabled) {
    return RunConfig.builder().saveInputBlobsAsArtifacts(enabled).build();
  }

  /**
   * Points {@link #runner} at a runner backed by a fresh {@link InMemoryArtifactService}, with a
   * fresh {@link #session} on it. What the service stored is read back with {@link #artifactNames}
   * and {@link Runner#artifactService()}.
   */
  private void useRunnerWithArtifactService() {
    this.runner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .artifactService(new InMemoryArtifactService())
            .build();
    this.session = this.runner.sessionService().createSession("test", "user").blockingGet();
  }

  /** The names of the artifacts saved for {@link #session}. */
  private ImmutableList<String> artifactNames() {
    return ImmutableList.copyOf(
        runner
            .artifactService()
            .listArtifactKeys("test", "user", session.id())
            .blockingGet()
            .filenames());
  }

  /** The name of the single saved artifact whose file name ends in {@code suffix}. */
  private String artifactNameEndingIn(String suffix) {
    ImmutableList<String> matches =
        artifactNames().stream().filter(name -> name.endsWith(suffix)).collect(toImmutableList());
    assertThat(matches).hasSize(1);
    return matches.get(0);
  }

  /** The user message that was actually appended to the session. */
  private Content appendedUserMessage() {
    Session stored =
        runner
            .sessionService()
            .getSession("test", "user", session.id(), Optional.empty())
            .blockingGet();
    return stored.events().stream()
        .filter(event -> event.author().equals("user"))
        .findFirst()
        .flatMap(Event::content)
        .orElseThrow(() -> new AssertionError("No user message was appended to the session."));
  }

  /** The parts of the user message that was actually appended to the session. */
  private List<Part> appendedUserParts() {
    return appendedUserMessage()
        .parts()
        .orElseThrow(() -> new AssertionError("The appended user message has no parts."));
  }

  /** Asserts the run reached the model and emitted the agent's reply. */
  private static void assertAgentReplied(TestSubscriber<Event> events) {
    events.assertComplete();
    assertThat(simplifyEvents(events.values())).containsExactly("test agent: from llm");
  }

  @Test
  public void saveInputBlobsAsArtifacts_immutablePartsList_savesArtifactAndCompletes() {
    useRunnerWithArtifactService();

    var events =
        runner.runAsync("user", session.id(), immutablePartsMessage(), saveInputBlobs(true)).test();

    assertAgentReplied(events);
    assertThat(artifactNames()).hasSize(1);
  }

  @Test
  public void saveInputBlobsAsArtifacts_partBuilderPartsList_savesArtifactAndCompletes() {
    useRunnerWithArtifactService();

    var events =
        runner
            .runAsync("user", session.id(), partBuilderPartsMessage(), saveInputBlobs(true))
            .test();

    assertAgentReplied(events);
    assertThat(artifactNames()).hasSize(1);
  }

  @Test
  public void saveInputBlobsAsArtifacts_doesNotModifyCallerMessage() {
    useRunnerWithArtifactService();
    Content callerMessage = mutablePartsMessage();

    var events = runner.runAsync("user", session.id(), callerMessage, saveInputBlobs(true)).test();

    assertAgentReplied(events);
    assertThat(artifactNames()).hasSize(1);
    assertThat(callerMessage.parts().get().get(1).inlineData()).isPresent();
    assertThat(callerMessage.parts().get().get(1).text()).isEmpty();
  }

  @Test
  public void saveInputBlobsAsArtifacts_appendedEventReplacesBlobWithPlaceholder() {
    useRunnerWithArtifactService();

    var events =
        runner.runAsync("user", session.id(), immutablePartsMessage(), saveInputBlobs(true)).test();

    assertAgentReplied(events);
    // The appended message is a copy of the caller's, so the role has to survive the copy.
    assertThat(appendedUserMessage().role()).hasValue("user");
    List<Part> appended = appendedUserParts();
    assertThat(appended).hasSize(2);
    assertThat(appended.get(0).text()).hasValue("hello");
    assertThat(appended.get(1).inlineData()).isEmpty();
    assertThat(appended.get(1).text()).hasValue(placeholderFor(artifactNames().get(0)));
  }

  @Test
  public void saveInputBlobsAsArtifacts_twoBlobs_namesEachArtifactAfterItsPartIndex() {
    useRunnerWithArtifactService();

    var events =
        runner.runAsync("user", session.id(), twoBlobsMessage(), saveInputBlobs(true)).test();

    assertAgentReplied(events);
    assertThat(artifactNames()).hasSize(2);
    List<Part> appended = appendedUserParts();
    assertThat(appended).hasSize(3);
    assertThat(appended.get(1).text()).hasValue(placeholderFor(artifactNameEndingIn("_1")));
    assertThat(appended.get(2).text()).hasValue(placeholderFor(artifactNameEndingIn("_2")));
  }

  @Test
  public void saveInputBlobsAsArtifacts_storesBlobVerbatim() {
    useRunnerWithArtifactService();

    var events =
        runner.runAsync("user", session.id(), immutablePartsMessage(), saveInputBlobs(true)).test();

    assertAgentReplied(events);
    assertThat(artifactNames()).hasSize(1);
    Part stored =
        runner
            .artifactService()
            .loadArtifact("test", "user", session.id(), artifactNames().get(0))
            .blockingGet();
    assertThat(new String(stored.inlineData().get().data().get(), UTF_8)).isEqualTo(BLOB_PAYLOAD);
    assertThat(stored.inlineData().get().mimeType()).hasValue(BLOB_MIME_TYPE);
  }

  @Test
  public void saveInputBlobsAsArtifacts_textOnlyMessage_passesThroughUnchanged() {
    useRunnerWithArtifactService();
    Content callerMessage = Content.fromParts(Part.fromText("hello"));

    var events = runner.runAsync("user", session.id(), callerMessage, saveInputBlobs(true)).test();

    assertAgentReplied(events);
    assertThat(artifactNames()).isEmpty();
    List<Part> appended = appendedUserParts();
    assertThat(appended).hasSize(1);
    assertThat(appended.get(0).text()).hasValue("hello");
    assertThat(callerMessage.parts().get().get(0).text()).hasValue("hello");
  }

  @Test
  public void saveInputBlobsAsArtifacts_disabledWithTextOnlyMessage_passesThroughUnchanged() {
    // The default path for every ordinary agent call: no blob, and the option at its default false.
    // The runner must not touch the message at all.
    useRunnerWithArtifactService();
    Content callerMessage = Content.fromParts(Part.fromText("hello"));

    var events = runner.runAsync("user", session.id(), callerMessage, saveInputBlobs(false)).test();

    assertAgentReplied(events);
    assertThat(artifactNames()).isEmpty();
    List<Part> appended = appendedUserParts();
    assertThat(appended).hasSize(1);
    assertThat(appended.get(0).text()).hasValue("hello");
    assertThat(callerMessage.parts().get().get(0).text()).hasValue("hello");
  }

  @Test
  public void saveInputBlobsAsArtifacts_disabled_keepsBlobAndSavesNothing() {
    useRunnerWithArtifactService();

    var events =
        runner
            .runAsync("user", session.id(), immutablePartsMessage(), saveInputBlobs(false))
            .test();

    assertAgentReplied(events);
    assertThat(artifactNames()).isEmpty();
    assertThat(appendedUserParts().get(1).inlineData()).isPresent();
  }

  @Test
  public void saveInputBlobsAsArtifacts_fromPartsConstruction_savesArtifactAndCompletes() {
    useRunnerWithArtifactService();
    Content fromPartsMessage = Content.fromParts(Part.fromText("hello"), blobPart());

    var events =
        runner.runAsync("user", session.id(), fromPartsMessage, saveInputBlobs(true)).test();

    assertAgentReplied(events);
    assertThat(artifactNames()).hasSize(1);
    List<Part> appended = appendedUserParts();
    assertThat(appended).hasSize(2);
    assertThat(appended.get(1).inlineData()).isEmpty();
    assertThat(appended.get(1).text()).hasValue(placeholderFor(artifactNames().get(0)));
  }

  @Test
  public void runAsync_partialEvent_streamedButNotPassedToSessionService() {
    // The model streams a partial event followed by the final aggregated event in one turn.
    LlmResponse partialResponse =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(Part.fromText("partial")).build())
            .partial(true)
            .build();
    LlmResponse finalResponse =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(Part.fromText("final")).build())
            .build();
    TestLlm testLlm = new TestLlm(() -> Flowable.just(partialResponse, finalResponse));
    LlmAgent agent = createTestAgent(testLlm);
    RecordingSessionService sessionService = new RecordingSessionService();
    Runner runner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .sessionService(sessionService)
            .build();
    Session session = sessionService.createSession("test", "user").blockingGet();

    List<Event> events =
        runner.runAsync("user", session.id(), createContent("hi")).toList().blockingGet();

    // The partial event is still streamed to the caller.
    assertThat(events.stream().anyMatch(event -> event.partial().orElse(false))).isTrue();
    // Mirroring ADK Python's Runner, partial events are never handed to the session service, so
    // managed services (e.g. VertexAiSessionService) cannot persist duplicates.
    assertThat(sessionService.appendedEvents.stream().anyMatch(e -> e.partial().orElse(false)))
        .isFalse();
  }

  @Test
  public void runLive_partialEvent_streamedButNotPassedToSessionService() throws Exception {
    // The live model streams a partial text chunk followed by the full text.
    LlmResponse partialResponse =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(Part.fromText("partial")).build())
            .partial(true)
            .build();
    LlmResponse finalResponse =
        LlmResponse.builder()
            .content(Content.builder().role("model").parts(Part.fromText("final")).build())
            .build();
    TestLlm testLlm = new TestLlm(() -> Flowable.just(partialResponse, finalResponse));
    RecordingSessionService sessionService = new RecordingSessionService();
    Runner runner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(createTestAgent(testLlm)).build())
            .sessionService(sessionService)
            .build();
    Session session = sessionService.createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();

    TestSubscriber<Event> testSubscriber =
        runner.runLive(session, liveRequestQueue, RunConfig.builder().build()).test();
    liveRequestQueue.content(createContent("hi"));
    liveRequestQueue.close();
    testSubscriber.await();

    testSubscriber.assertComplete();
    // The partial event is still streamed to the caller.
    assertThat(testSubscriber.values().stream().anyMatch(event -> event.partial().orElse(false)))
        .isTrue();
    // As in runAsync, only the final model event is handed to the session service.
    assertThat(
            sessionService.appendedEvents.stream()
                .filter(e -> !e.author().equals("user"))
                .map(e -> e.content().get().text())
                .toList())
        .containsExactly("final");
  }

  /** A session service that records every event passed to {@code appendEvent} for assertions. */
  private static final class RecordingSessionService implements BaseSessionService {
    private final InMemorySessionService delegate = new InMemorySessionService();
    final List<Event> appendedEvents = Collections.synchronizedList(new ArrayList<>());

    @Override
    public Single<Event> appendEvent(Session session, Event event) {
      appendedEvents.add(event);
      return delegate.appendEvent(session, event);
    }

    // BaseSessionService's only abstract createSession overload is deprecated, so implementing and
    // delegating to it is unavoidable.
    @SuppressWarnings("deprecation")
    @Override
    public Single<Session> createSession(
        String appName,
        String userId,
        @Nullable ConcurrentMap<String, Object> state,
        @Nullable String sessionId) {
      return delegate.createSession(appName, userId, state, sessionId);
    }

    @Override
    public Maybe<Session> getSession(
        String appName, String userId, String sessionId, Optional<GetSessionConfig> config) {
      return delegate.getSession(appName, userId, sessionId, config);
    }

    @Override
    public Single<ListSessionsResponse> listSessions(String appName, String userId) {
      return delegate.listSessions(appName, userId);
    }

    @Override
    public Completable deleteSession(String appName, String userId, String sessionId) {
      return delegate.deleteSession(appName, userId, sessionId);
    }

    @Override
    public Single<ListEventsResponse> listEvents(String appName, String userId, String sessionId) {
      return delegate.listEvents(appName, userId, sessionId);
    }
  }

  /**
   * Verification of custom time/UUID provider behavior: running identical input twice with the same
   * deterministic clock and UUID provider yields byte-identical event ids, timestamps, and
   * invocation ids.
   */
  @Test
  public void runAsync_withDeterministicProviders_producesIdenticalEvents() {
    List<Event> firstRun = runWithDeterministicProviders();
    List<Event> secondRun = runWithDeterministicProviders();

    assertThat(firstRun).isNotEmpty();

    List<String> firstIds = firstRun.stream().map(Event::id).toList();
    List<String> secondIds = secondRun.stream().map(Event::id).toList();
    assertThat(firstIds).isEqualTo(secondIds);

    List<Long> firstTimestamps = firstRun.stream().map(Event::timestamp).toList();
    List<Long> secondTimestamps = secondRun.stream().map(Event::timestamp).toList();
    assertThat(firstTimestamps).isEqualTo(secondTimestamps);

    List<String> firstInvocationIds = firstRun.stream().map(Event::invocationId).toList();
    List<String> secondInvocationIds = secondRun.stream().map(Event::invocationId).toList();
    assertThat(firstInvocationIds).isEqualTo(secondInvocationIds);

    // The injected clock seam is actually used: every event carries the fixed timestamp.
    assertThat(firstTimestamps.stream().distinct().toList()).containsExactly(1234L);
    // The invocation id is minted from the injected UUID provider.
    assertThat(firstInvocationIds.stream().distinct().toList()).containsExactly("e-uuid-0000");
  }

  @Test
  public void build_defaultSessionService_isSharedByRunnersFromTheSameBuilder() {
    Runner.Builder builder =
        Runner.builder().app(App.builder().name("test").rootAgent(agent).build());

    Runner first = builder.build();
    Runner second = builder.build();
    Session created =
        first.sessionService().createSession("test", "user", null, "shared-session").blockingGet();

    assertThat(second.sessionService()).isSameInstanceAs(first.sessionService());
    assertThat(
            second
                .sessionService()
                .getSession("test", "user", created.id(), Optional.empty())
                .blockingGet())
        .isNotNull();
  }

  @Test
  public void build_explicitSessionService_isUsedAsIs() {
    BaseSessionService explicitSessionService = new InMemorySessionService();

    Runner built =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .sessionService(explicitSessionService)
            .build();

    assertThat(built.sessionService()).isSameInstanceAs(explicitSessionService);
  }

  @Test
  public void build_withNullSessionService_throws() {
    Runner.Builder builder =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .sessionService(null);

    IllegalStateException exception = assertThrows(IllegalStateException.class, builder::build);

    assertThat(exception).hasMessageThat().isEqualTo("Session service must be provided.");
  }

  @Test
  public void build_withNullThenSessionService_usesTheSessionService() {
    BaseSessionService explicitSessionService = new InMemorySessionService();

    Runner built =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .sessionService(null)
            .sessionService(explicitSessionService)
            .build();

    assertThat(built.sessionService()).isSameInstanceAs(explicitSessionService);
  }

  @Test
  public void builder_nullProviders_selectTheSystemDefaults() {
    Runner nullProviderRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .instantSource(InstantSource.fixed(Instant.EPOCH))
            .uuidProvider(() -> "fixed-uuid")
            .instantSource(null)
            .uuidProvider(null)
            .build();

    Session created =
        nullProviderRunner.sessionService().createSession("test", "user").blockingGet();

    assertThat(created.id()).isNotEqualTo("fixed-uuid");
    assertThat(created.lastUpdateTime()).isGreaterThan(Instant.EPOCH);
  }

  @Test
  public void build_defaultSessionService_usesRunnerProviders() {
    InstantSource fixedClock = () -> Instant.ofEpochMilli(1234L);
    UuidProvider fixedUuids = () -> "session-uuid";
    Runner deterministicRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .instantSource(fixedClock)
            .uuidProvider(fixedUuids)
            .build();

    Session createdSession =
        deterministicRunner.sessionService().createSession("test", "user").blockingGet();

    assertThat(createdSession.id()).isEqualTo("session-uuid");
    assertThat(createdSession.lastUpdateTime()).isEqualTo(Instant.ofEpochMilli(1234L));
  }

  @Test
  public void beforeRunCallback_eventUsesRunnerProviders() {
    BasePlugin providerPlugin = mockPlugin("provider-plugin");
    when(providerPlugin.beforeRunCallback(any())).thenReturn(Maybe.just(pluginContent));
    Runner deterministicRunner =
        Runner.builder()
            .app(
                App.builder()
                    .name("test")
                    .rootAgent(agent)
                    .plugins(ImmutableList.of(providerPlugin))
                    .build())
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> "plugin-event-uuid")
            .build();
    Session deterministicSession =
        deterministicRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        deterministicRunner
            .runAsync("user", deterministicSession.id(), createContent("will not be processed"))
            .toList()
            .blockingGet();

    assertThat(simplifyEvents(events)).containsExactly("model: from plugin");
    assertThat(events.get(0).id()).isEqualTo("plugin-event-uuid");
    assertThat(events.get(0).timestamp()).isEqualTo(1234L);
  }

  @Test
  public void runLive_withProviders_eventsUseRunnerProviders() throws Exception {
    AtomicInteger counter = new AtomicInteger();
    Runner liveRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> String.format("uuid-%04d", counter.getAndIncrement()))
            .build();
    Session liveSession = liveRunner.sessionService().createSession("test", "user").blockingGet();
    LiveRequestQueue liveRequestQueue = new LiveRequestQueue();
    TestSubscriber<Event> testSubscriber =
        liveRunner.runLive(liveSession, liveRequestQueue, RunConfig.builder().build()).test();

    liveRequestQueue.content(createContent("from user"));
    liveRequestQueue.close();

    testSubscriber.await();
    testSubscriber.assertComplete();
    assertThat(simplifyEvents(testSubscriber.values())).containsExactly("test agent: from llm");
    assertThat(liveSession.id()).isEqualTo("uuid-0000");
    for (Event event : testSubscriber.values()) {
      assertThat(event.id()).startsWith("uuid-");
      assertThat(event.invocationId()).startsWith("e-uuid-");
      assertThat(event.timestamp()).isEqualTo(1234L);
    }
  }

  // A clock fixed at the epoch exposes every event a run builds or rebuilds without the
  // invocation's providers: a wall-clock stamp is never 0, and any id not drawn from the counter
  // breaks the "uuid-NNNN" pattern.

  @Test
  public void runAsync_toolCallTurn_withEpochClock_everyEventFollowsTheProviders() {
    DeterministicRun first = runWithEpochClock(toolCallAgent());
    DeterministicRun second = runWithEpochClock(toolCallAgent());

    // Two parallel calls, their merged responses, and the final text.
    assertThat(first.emitted()).hasSize(3);
    assertThat(first.emitted().get(0).functionCalls()).hasSize(2);
    assertThat(first.emitted().get(1).functionResponses()).hasSize(2);
    assertThat(first.emitted().get(2).content().get().text()).isEqualTo("done");
    assertThat(first.persisted()).hasSize(4);
    assertEventsFollowProviders(first);
    assertIdenticalRuns(first, second);
  }

  @Test
  public void runAsync_agentCallbacks_withEpochClock_everyEventFollowsTheProviders() {
    DeterministicRun first = runWithEpochClock(callbackAgent());
    DeterministicRun second = runWithEpochClock(callbackAgent());

    // The before-callback's state delta, the model response, and the after-callback's content.
    assertThat(first.emitted()).hasSize(3);
    assertThat(first.emitted().get(0).actions().stateDelta()).containsEntry("before_key", "v");
    assertThat(first.emitted().get(1).content().get().text()).isEqualTo("from llm");
    assertThat(first.emitted().get(2).content().get().text()).isEqualTo("from callback");
    assertThat(first.persisted()).hasSize(4);
    assertEventsFollowProviders(first);
    assertIdenticalRuns(first, second);
  }

  @Test
  public void runAsync_outputSchemaAgent_withEpochClock_everyEventFollowsTheProviders() {
    DeterministicRun first = runWithEpochClock(outputSchemaAgent());
    DeterministicRun second = runWithEpochClock(outputSchemaAgent());

    // The set_model_response call, its response, and the final structured response.
    assertThat(first.emitted()).hasSize(3);
    assertThat(first.emitted().get(0).functionCalls().get(0).name())
        .hasValue(SetModelResponseTool.NAME);
    assertThat(first.emitted().get(2).content().get().text()).isEqualTo("{\"field1\":\"value1\"}");
    assertThat(first.persisted()).hasSize(4);
    assertEventsFollowProviders(first);
    assertIdenticalRuns(first, second);
  }

  @Test
  public void runAsync_emptyLongRunningToolWithStateDelta_keepsEmptyToolResponseSpan() {
    BaseTool pendingTool = longRunningStateTool("pending_tool", "tracked", true);
    TestLlm llm =
        createTestLlm(createFunctionCallLlmResponse("lro_1", "pending_tool", ImmutableMap.of()));
    LlmAgent lroAgent =
        createTestAgentBuilder(llm).name("root_agent").tools(ImmutableList.of(pendingTool)).build();
    Runner lroRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(lroAgent).build()).build();
    Session lroSession = lroRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        lroRunner.runAsync("user", lroSession.id(), createContent("start")).toList().blockingGet();

    assertThat(events).hasSize(2);
    assertThat(events.get(1).content()).isEmpty();
    assertThat(events.get(1).actions().stateDelta()).containsEntry("tracked", true);
    SpanData toolSpan =
        openTelemetryRule.getSpans().stream()
            .filter(span -> span.getName().equals("execute_tool pending_tool"))
            .findFirst()
            .orElseThrow();
    assertThat(
            toolSpan.getAttributes().get(AttributeKey.stringKey("gcp.vertex.agent.tool_response")))
        .isEqualTo("{}");
    assertThat(toolSpan.getAttributes().get(AttributeKey.stringKey("gcp.vertex.agent.event_id")))
        .isNull();
  }

  @Test
  public void runAsync_parallelEmptyLongRunningToolsWithStateDeltas_omitsMergedToolSpan() {
    BaseTool lro1 = longRunningStateTool("lro_1", "k1", "v1");
    BaseTool lro2 = longRunningStateTool("lro_2", "k2", "v2");
    LlmResponse twoCalls =
        createLlmResponse(
            Content.builder()
                .role("model")
                .parts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("c1")
                                .name("lro_1")
                                .args(ImmutableMap.of())
                                .build())
                        .build(),
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("c2")
                                .name("lro_2")
                                .args(ImmutableMap.of())
                                .build())
                        .build())
                .build());
    LlmAgent lroAgent =
        createTestAgentBuilder(createTestLlm(twoCalls))
            .name("root_agent")
            .tools(ImmutableList.of(lro1, lro2))
            .build();
    Runner lroRunner =
        Runner.builder().app(App.builder().name("test").rootAgent(lroAgent).build()).build();
    Session lroSession = lroRunner.sessionService().createSession("test", "user").blockingGet();

    List<Event> events =
        lroRunner.runAsync("user", lroSession.id(), createContent("start")).toList().blockingGet();

    assertThat(events).hasSize(2);
    assertThat(events.get(1).content()).isEmpty();
    assertThat(events.get(1).actions().stateDelta()).containsExactly("k1", "v1", "k2", "v2");
    assertThat(
            openTelemetryRule.getSpans().stream()
                .filter(span -> span.getName().equals("execute_tool (merged)"))
                .collect(toImmutableList()))
        .isEmpty();
  }

  /** The events one run emitted and the events it left in the session. */
  private record DeterministicRun(ImmutableList<Event> emitted, ImmutableList<Event> persisted) {}

  /** Runs {@code agent} once on a fresh runner with an epoch clock and counter-minted ids. */
  private DeterministicRun runWithEpochClock(LlmAgent agent) {
    AtomicInteger counter = new AtomicInteger();
    Runner epochRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(agent).build())
            .instantSource(InstantSource.fixed(Instant.EPOCH))
            .uuidProvider(() -> String.format("uuid-%04d", counter.getAndIncrement()))
            .build();
    Session epochSession =
        epochRunner
            .sessionService()
            .createSession("test", "user", null, "fixed-session")
            .blockingGet();
    ImmutableList<Event> emitted =
        ImmutableList.copyOf(
            epochRunner
                .runAsync("user", epochSession.id(), createContent("hi"))
                .toList()
                .blockingGet());
    ImmutableList<Event> persisted =
        ImmutableList.copyOf(
            epochRunner
                .sessionService()
                .getSession("test", "user", epochSession.id(), Optional.empty())
                .blockingGet()
                .events());
    return new DeterministicRun(emitted, persisted);
  }

  /** An agent whose model issues two id-less {@code echo_tool} calls and then answers in text. */
  private LlmAgent toolCallAgent() {
    Part idlessCall =
        Part.builder()
            .functionCall(
                FunctionCall.builder()
                    .name(echoTool.name())
                    .args(ImmutableMap.of("args_name", "args_value"))
                    .build())
            .build();
    Content parallelCalls =
        Content.builder().role("model").parts(ImmutableList.of(idlessCall, idlessCall)).build();
    return createTestAgentBuilder(
            createTestLlm(createLlmResponse(parallelCalls), createTextLlmResponse("done")))
        .tools(echoTool)
        .build();
  }

  /**
   * An agent whose before-agent callback only writes state and whose after-agent callback replies.
   */
  private LlmAgent callbackAgent() {
    Callbacks.BeforeAgentCallback writeState =
        callbackContext -> {
          var unused = callbackContext.state().put("before_key", "v");
          return Maybe.empty();
        };
    Callbacks.AfterAgentCallback reply =
        callbackContext -> Maybe.just(createContent("from callback"));
    return createTestAgentBuilder(createTestLlm(createTextLlmResponse("from llm")))
        .beforeAgentCallback(writeState)
        .afterAgentCallback(reply)
        .build();
  }

  /**
   * An agent with an output schema and a tool under a gemini-2 model name, so the flow routes the
   * answer through {@code set_model_response} and builds the final structured response event.
   */
  private LlmAgent outputSchemaAgent() {
    TestLlm scriptedLlm =
        createTestLlm(
            createLlmResponse(
                Content.fromParts(
                    Part.fromFunctionCall(
                        SetModelResponseTool.NAME, ImmutableMap.of("field1", "value1")))));
    BaseLlm gemini2NamedLlm =
        new BaseLlm("gemini-2.0-flash") {
          @Override
          public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
            return scriptedLlm.generateContent(llmRequest, stream);
          }

          @Override
          public BaseLlmConnection connect(LlmRequest llmRequest) {
            return scriptedLlm.connect(llmRequest);
          }
        };
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("field1", Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("field1"))
            .build();
    return LlmAgent.builder()
        .name("test agent")
        .model(gemini2NamedLlm)
        .outputSchema(outputSchema)
        .tools(echoTool)
        .build();
  }

  /**
   * Asserts that every emitted and persisted event carries the epoch timestamp, a counter id, a
   * counter-derived invocation id, and ADK-prefixed function-call ids, with no id used twice.
   */
  private static void assertEventsFollowProviders(DeterministicRun run) {
    for (Event event : Iterables.concat(run.emitted(), run.persisted())) {
      assertWithMessage("timestamp of event %s", event.id()).that(event.timestamp()).isEqualTo(0L);
      assertThat(event.id()).matches("uuid-\\d{4}");
      assertThat(event.invocationId()).matches("e-uuid-\\d{4}");
      for (FunctionCall functionCall : event.functionCalls()) {
        assertThat(functionCall.id().get()).startsWith("adk-uuid-");
      }
      for (FunctionResponse functionResponse : event.functionResponses()) {
        assertThat(functionResponse.id().get()).startsWith("adk-uuid-");
      }
    }
    assertThat(ids(run.emitted())).containsNoDuplicates();
    assertThat(ids(run.persisted())).containsNoDuplicates();
  }

  /** Asserts that {@code second} reproduced the ids, timestamps, and call ids of {@code first}. */
  private static void assertIdenticalRuns(DeterministicRun first, DeterministicRun second) {
    assertThat(ids(second.emitted())).isEqualTo(ids(first.emitted()));
    assertThat(ids(second.persisted())).isEqualTo(ids(first.persisted()));
    assertThat(second.persisted().stream().map(Event::timestamp).collect(toImmutableList()))
        .isEqualTo(first.persisted().stream().map(Event::timestamp).collect(toImmutableList()));
    assertThat(functionCallIds(second.persisted())).isEqualTo(functionCallIds(first.persisted()));
  }

  private static ImmutableList<String> ids(List<Event> events) {
    return events.stream().map(Event::id).collect(toImmutableList());
  }

  private static ImmutableList<String> functionCallIds(List<Event> events) {
    return events.stream()
        .flatMap(event -> event.functionCalls().stream())
        .map(functionCall -> functionCall.id().get())
        .collect(toImmutableList());
  }

  private List<Event> runWithDeterministicProviders() {
    InstantSource fixedClock = () -> Instant.ofEpochMilli(1234L);
    UuidProvider sequentialUuids =
        new UuidProvider() {
          private final AtomicInteger counter = new AtomicInteger();

          @Override
          public String newUuid() {
            return String.format("uuid-%04d", counter.getAndIncrement());
          }
        };
    LlmAgent deterministicAgent =
        createTestAgentBuilder(createTestLlm(createLlmResponse(createContent("from llm")))).build();
    Runner deterministicRunner =
        Runner.builder()
            .app(App.builder().name("test").rootAgent(deterministicAgent).build())
            .instantSource(fixedClock)
            .uuidProvider(sequentialUuids)
            .build();
    Session deterministicSession =
        deterministicRunner
            .sessionService()
            .createSession("test", "user", new ConcurrentHashMap<String, Object>(), "fixed-session")
            .blockingGet();
    return deterministicRunner
        .runAsync("user", deterministicSession.id(), createContent("hi"))
        .toList()
        .blockingGet();
  }

  private static BaseTool longRunningStateTool(String name, String stateKey, Object stateValue) {
    return new BaseTool(name, "Long-running tool.", /* isLongRunning= */ true) {
      @Override
      public Optional<FunctionDeclaration> declaration() {
        return Optional.of(FunctionDeclaration.builder().name(name()).build());
      }

      @Override
      public Single<Map<String, Object>> runAsync(
          Map<String, Object> args, ToolContext toolContext) {
        toolContext.state().put(stateKey, stateValue);
        return Single.just(ImmutableMap.of());
      }
    };
  }
}
