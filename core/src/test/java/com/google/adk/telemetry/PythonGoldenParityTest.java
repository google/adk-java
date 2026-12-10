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

package com.google.adk.telemetry;

import static com.google.adk.testing.ResumabilityTestUtils.pendingFunctionTool;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Context;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.AgentTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.workflow.Edge;
import com.google.adk.workflow.FunctionNodes;
import com.google.adk.workflow.Node;
import com.google.adk.workflow.RequestInput;
import com.google.adk.workflow.Start;
import com.google.adk.workflow.Workflow;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.errors.ClientException;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Transcription;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.processors.PublishProcessor;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Compares the spans of Python ADK's functional telemetry scenarios, re-created in Java, with hand
 * copies of Python's schema v1 goldens in adk-python's {@code
 * tests/unittests/telemetry/functional_goldens/}: span names, nesting, attribute keys, pinned
 * values and status. {@link #DIVERGENCES} lists where Java differs on purpose.
 */
@RunWith(JUnit4.class)
public final class PythonGoldenParityTest {

  private static final String MODEL = "gemini-2.5-flash";
  private static final String ROOT_AGENT = "some_root_agent";
  private static final String ROOT_DESCRIPTION = "A sample root agent.";
  private static final String SPECIALIST_AGENT = "some_specialist_agent";
  private static final String SPECIALIST_DESCRIPTION = "A sample specialist agent.";
  private static final String DELEGATING_AGENT = "some_delegating_agent";
  private static final String DELEGATING_DESCRIPTION = "A sample agent that delegates.";
  private static final String DELEGATE_AGENT = "some_delegate_agent";
  private static final String DELEGATE_DESCRIPTION = "A sample delegate agent.";

  /** Matches any value, as the goldens' {@code "PRESENT"} does. */
  private static final Object PRESENT = new Object();

  // Python's `*_TURN_USAGE` values, then the attributes their spans report.
  private static final GenerateContentResponseUsageMetadata FIRST_TURN = usage(100, 40, 20, 5);
  private static final GenerateContentResponseUsageMetadata SECOND_TURN = usage(150, 60, 35, 15);
  private static final GenerateContentResponseUsageMetadata NESTED_TURN = usage(70, 30, 10, 3);
  private static final ImmutableMap<String, Object> FIRST_TURN_ATTRIBUTES =
      usageAttributes(100, 40, 25, 5);
  private static final ImmutableMap<String, Object> SECOND_TURN_ATTRIBUTES =
      usageAttributes(150, 60, 50, 15);
  private static final ImmutableMap<String, Object> NESTED_TURN_ATTRIBUTES =
      usageAttributes(70, 30, 13, 3);

  /**
   * Where Java differs from the goldens on purpose. Beyond these attributes, ADK Java runs a tool
   * under the {@code call_llm} that asked for it, as it traced it before the schema existed; the
   * expected trees encode that.
   */
  private static final ImmutableList<Divergence> DIVERGENCES =
      ImmutableList.of(
          new Divergence(
              "call_llm",
              "gen_ai.operation.name",
              "Kept from before the schema existed; dropping it could break existing dashboards."),
          new Divergence(
              "execute_tool",
              "gen_ai.tool_call.id",
              "ADK Java's name for the schema's gen_ai.tool.call.id, kept for existing consumers."),
          new Divergence("execute_tool", "gen_ai.tool.call.id", "Reported as gen_ai.tool_call.id."),
          new Divergence(
              "execute_tool some_tool",
              "gen_ai.tool.type",
              "The tool's own class: the scenario's tool subclasses BaseTool, not FunctionTool."));

  @Rule public final OpenTelemetryRule openTelemetryRule = OpenTelemetryRule.create();

  private Tracer originalTracer;
  private boolean originalCapture;

  @Before
  public void setUp() {
    originalTracer = Tracing.getTracer();
    originalCapture = Tracing.capturesMessageContent();
    Tracing.setTracerForTesting(openTelemetryRule.getOpenTelemetry().getTracer("test"));
    Tracing.setCaptureMessageContentForTesting(false);
  }

  @After
  public void tearDown() {
    Tracing.setTracerForTesting(originalTracer);
    Tracing.setCaptureMessageContentForTesting(originalCapture);
  }

  /** {@code agent/stable-no-capture-schema-v1.json}. */
  @Test
  public void agentScenario_matchesTheSchemaV1Golden() {
    run(rootAgent(toolCallingModel()));

    assertMatches(new Expected("invocation", ImmutableMap.of(), ImmutableList.of(agentSpan())));
  }

  /** {@code node/stable-no-capture-schema-v1.json}. */
  @Test
  public void workflowScenario_matchesTheSchemaV1Golden() {
    Node someNode =
        new Node() {
          @Override
          public String name() {
            return "some_node";
          }

          @Override
          public Flowable<?> runNode(Context context, @Nullable Object in) {
            return Flowable.just("some result");
          }
        };
    Workflow nested =
        Workflow.builder()
            .name("my_nested_workflow")
            .edges(new Edge(Start.INSTANCE, someNode))
            .build();
    BaseAgent agent = rootAgent(toolCallingModel());
    run(
        Workflow.builder()
            .name("my_workflow")
            .edges(new Edge(Start.INSTANCE, nested), new Edge(nested, agent))
            .build());

    assertMatches(
        new Expected(
            "invocation",
            ImmutableMap.of(),
            ImmutableList.of(
                new Expected(
                    "invoke_workflow my_workflow",
                    ImmutableMap.of(
                        "gcp.vertex.agent.invocation_id",
                        PRESENT,
                        "gen_ai.conversation.id",
                        PRESENT,
                        "gen_ai.operation.name",
                        "invoke_workflow",
                        "gen_ai.workflow.name",
                        "my_workflow"),
                    ImmutableList.of(
                        new Expected(
                            "invoke_workflow my_nested_workflow",
                            ImmutableMap.of(
                                "gcp.vertex.agent.invocation_id",
                                PRESENT,
                                "gen_ai.conversation.id",
                                PRESENT,
                                "gen_ai.operation.name",
                                "invoke_workflow",
                                "gen_ai.workflow.name",
                                "my_nested_workflow",
                                "gen_ai.workflow.nested",
                                true),
                            ImmutableList.of(
                                new Expected(
                                    "invoke_node some_node",
                                    ImmutableMap.of(
                                        "gcp.vertex.agent.associated_event_ids", PRESENT,
                                        "gcp.vertex.agent.invocation_id", PRESENT,
                                        "gen_ai.conversation.id", PRESENT,
                                        "gen_ai.operation.name", "invoke_node")))),
                        agentSpan())))));
  }

  /** {@code agent/inference-error-resource-exhausted-schema-v1.json}. */
  @Test
  public void modelFailureScenario_matchesTheSchemaV1Golden() {
    TestLlm failing =
        new TestLlm(
            () ->
                Flowable.error(
                    new ClientException(429, "RESOURCE_EXHAUSTED", "Resource exhausted.")),
            MODEL);
    runFailing(rootAgent(failing));

    ImmutableMap<String, Object> error = ImmutableMap.of("error.type", "429");
    assertMatches(
        new Expected(
            "invocation",
            error,
            ImmutableList.of(
                new Expected(
                    "invoke_agent " + ROOT_AGENT,
                    merge(error, agentAttributes(ROOT_AGENT, ROOT_DESCRIPTION)),
                    ImmutableList.of(
                        new Expected(
                            "call_llm",
                            error,
                            ImmutableList.of(
                                new Expected(
                                    "generate_content " + MODEL,
                                    merge(error, generateContentRequest(ROOT_AGENT)),
                                    ImmutableList.of(),
                                    StatusCode.ERROR)),
                            StatusCode.ERROR)),
                    StatusCode.ERROR)),
            StatusCode.ERROR),
        DIVERGENCES);
  }

  /** {@code multi_agent/no-experimental-telemetry-schema-v1.json}. */
  @Test
  public void multiAgentScenario_matchesTheSchemaV1Golden() {
    TestLlm model =
        new TestLlm(
            ImmutableList.of(
                response(
                    functionCall(
                        "transfer_to_agent", ImmutableMap.of("agent_name", SPECIALIST_AGENT)),
                    FIRST_TURN),
                response(text("text response"), SECOND_TURN)),
            MODEL);
    LlmAgent specialist = agent(SPECIALIST_AGENT, SPECIALIST_DESCRIPTION, model).build();
    run(agent(ROOT_AGENT, ROOT_DESCRIPTION, model).subAgents(ImmutableList.of(specialist)).build());

    Expected specialistSpan =
        new Expected(
            "invoke_agent " + SPECIALIST_AGENT,
            agentAttributes(SPECIALIST_AGENT, SPECIALIST_DESCRIPTION),
            ImmutableList.of(callLlm(SECOND_TURN_ATTRIBUTES, SPECIALIST_AGENT)));
    assertMatches(
        new Expected(
            "invocation",
            ImmutableMap.of(),
            ImmutableList.of(
                new Expected(
                    "invoke_agent " + ROOT_AGENT,
                    agentAttributes(ROOT_AGENT, ROOT_DESCRIPTION),
                    ImmutableList.of(
                        callLlm(
                            FIRST_TURN_ATTRIBUTES,
                            ROOT_AGENT,
                            // Java's transfer_to_agent tool has its own description and type.
                            ImmutableList.of(
                                toolSpan("transfer_to_agent", PRESENT, PRESENT, ROOT_AGENT))))),
                specialistSpan)));
  }

  /** {@code agent_tool/no-experimental-telemetry-schema-v1.json}. */
  @Test
  public void agentToolScenario_matchesTheSchemaV1Golden() {
    TestLlm model =
        new TestLlm(
            ImmutableList.of(
                response(
                    functionCall(DELEGATE_AGENT, ImmutableMap.of("request", "hello")), FIRST_TURN),
                response(text("some result"), NESTED_TURN),
                response(text("text response"), SECOND_TURN)),
            MODEL);
    LlmAgent delegate = agent(DELEGATE_AGENT, DELEGATE_DESCRIPTION, model).build();
    LlmAgent delegating =
        agent(DELEGATING_AGENT, DELEGATING_DESCRIPTION, model)
            .tools(AgentTool.create(delegate))
            .build();
    run(
        Workflow.builder()
            .name("my_agent_tool_workflow")
            .edges(new Edge(Start.INSTANCE, delegating))
            .build());

    Expected nestedInvocation =
        new Expected(
            "invocation",
            ImmutableMap.of(),
            ImmutableList.of(
                new Expected(
                    "invoke_agent " + DELEGATE_AGENT,
                    agentAttributes(DELEGATE_AGENT, DELEGATE_DESCRIPTION),
                    ImmutableList.of(callLlm(NESTED_TURN_ATTRIBUTES, DELEGATE_AGENT)))));
    Expected agentToolSpan =
        toolSpan(
            DELEGATE_AGENT,
            DELEGATE_DESCRIPTION,
            "AgentTool",
            DELEGATING_AGENT,
            ImmutableList.of(nestedInvocation));
    assertMatches(
        new Expected(
            "invocation",
            ImmutableMap.of(),
            ImmutableList.of(
                new Expected(
                    "invoke_workflow my_agent_tool_workflow",
                    ImmutableMap.of(
                        "gcp.vertex.agent.invocation_id",
                        PRESENT,
                        "gen_ai.conversation.id",
                        PRESENT,
                        "gen_ai.operation.name",
                        "invoke_workflow",
                        "gen_ai.workflow.name",
                        "my_agent_tool_workflow"),
                    ImmutableList.of(
                        new Expected(
                            "invoke_agent " + DELEGATING_AGENT,
                            agentAttributes(DELEGATING_AGENT, DELEGATING_DESCRIPTION),
                            ImmutableList.of(
                                callLlm(
                                    FIRST_TURN_ATTRIBUTES,
                                    DELEGATING_AGENT,
                                    ImmutableList.of(agentToolSpan)),
                                callLlm(SECOND_TURN_ATTRIBUTES, DELEGATING_AGENT))))))));
  }

  @Test
  public void failingTool_setsErrorTypeOnItsSpanButNotOnTheModelCall() {
    BaseTool failing =
        new SomeTool() {
          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext context) {
            return Single.error(new IllegalArgumentException("bad argument"));
          }
        };
    runFailing(
        agent(ROOT_AGENT, ROOT_DESCRIPTION, toolCallingModel()).tools(failing).build(),
        IllegalArgumentException.class);

    SpanData tool = spanNamed("execute_tool some_tool");
    assertWithMessage("error.type")
        .that(tool.getAttributes().get(AttributeKey.stringKey("error.type")))
        .isEqualTo("IllegalArgumentException");
    assertWithMessage("call_llm error.type")
        .that(
            spansNamed("call_llm").get(0).getAttributes().get(AttributeKey.stringKey("error.type")))
        .isNull();
    // Without content capture each failed span's status names only the error type.
    for (String name :
        ImmutableList.of("execute_tool some_tool", "invocation", "invoke_agent " + ROOT_AGENT)) {
      assertWithMessage(name)
          .that(spanNamed(name).getStatus().getDescription())
          .isEqualTo("IllegalArgumentException");
    }
    assertWithMessage("call_llm status")
        .that(spansNamed("call_llm").get(0).getStatus().getStatusCode())
        .isEqualTo(StatusCode.UNSET);
    assertWithMessage("gen_ai.agent.name")
        .that(tool.getAttributes().get(AttributeKey.stringKey("gen_ai.agent.name")))
        .isEqualTo(ROOT_AGENT);
  }

  @Test
  public void toolWhoseAsyncGenAiCallFails_reportsTheHttpCodeAsErrorType() {
    ClientException tooManyRequests = new ClientException(429, "RESOURCE_EXHAUSTED", "Slow down.");
    BaseTool failing =
        new SomeTool() {
          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext context) {
            return Single.error(new ExecutionException(tooManyRequests));
          }
        };
    runFailing(
        agent(ROOT_AGENT, ROOT_DESCRIPTION, toolCallingModel()).tools(failing).build(),
        RuntimeException.class);

    for (String name :
        ImmutableList.of("execute_tool some_tool", "invocation", "invoke_agent " + ROOT_AGENT)) {
      assertWithMessage("%s error.type", name)
          .that(spanNamed(name).getAttributes().get(AttributeKey.stringKey("error.type")))
          .isEqualTo("429");
    }
  }

  @Test
  public void failingToolWithoutContentCapture_keepsTheMessageOutOfEverySpan() {
    BaseTool failing =
        new SomeTool() {
          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext context) {
            return Single.error(new IllegalArgumentException("secret argument"));
          }
        };
    runFailing(
        agent(ROOT_AGENT, ROOT_DESCRIPTION, toolCallingModel()).tools(failing).build(),
        IllegalArgumentException.class);

    // As in ADK Kotlin, the exception event and its message need content capture.
    for (SpanData span : openTelemetryRule.getSpans()) {
      assertWithMessage(span.getName())
          .that(span.getStatus().getDescription())
          .doesNotContain("secret");
      assertWithMessage(span.getName()).that(span.getEvents()).isEmpty();
    }
    assertWithMessage("invocation status")
        .that(spanNamed("invocation").getStatus().getStatusCode())
        .isEqualTo(StatusCode.ERROR);
  }

  @Test
  public void failingToolWithContentCapture_describesEachFailedSpanByClassAndMessage() {
    Tracing.setCaptureMessageContentForTesting(true);
    BaseTool failing =
        new SomeTool() {
          @Override
          public Single<Map<String, Object>> runAsync(
              Map<String, Object> args, ToolContext context) {
            return Single.error(new IllegalArgumentException("bad argument"));
          }
        };
    runFailing(
        agent(ROOT_AGENT, ROOT_DESCRIPTION, toolCallingModel()).tools(failing).build(),
        IllegalArgumentException.class);

    // A raised tool error describes its span by class and message, as Python's use_span does.
    for (String name :
        ImmutableList.of("execute_tool some_tool", "invocation", "invoke_agent " + ROOT_AGENT)) {
      assertWithMessage(name)
          .that(spanNamed(name).getStatus().getDescription())
          .isEqualTo("IllegalArgumentException: bad argument");
    }
  }

  @Test
  public void liveConnectionThatFailsToSendHistory_describesSendDataAndTheInvocation() {
    Tracing.setCaptureMessageContentForTesting(true);
    LlmAgent agent = agent(ROOT_AGENT, ROOT_DESCRIPTION, new FailingLiveModel()).build();
    Runner runner =
        Runner.builder().app(App.builder().name("some_app").rootAgent(agent).build()).build();
    Session session =
        runner
            .sessionService()
            .createSession(new SessionKey("some_app", "some_user", "session"))
            .blockingGet();
    // A live run sends history only when the session has some.
    var unusedEvent =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id(Event.generateEventId())
                    .invocationId("earlier")
                    .author("user")
                    .content(Content.fromParts(Part.fromText("earlier turn")))
                    .build())
            .blockingGet();
    LiveRequestQueue queue = new LiveRequestQueue();

    var unused =
        runner
            .runLive(session, queue, RunConfig.builder().build())
            .timeout(30, SECONDS)
            .test()
            .awaitDone(30, SECONDS)
            .assertError(IllegalStateException.class);
    queue.close();
    awaitInvocationSpan();

    for (String name : ImmutableList.of("send_data", "invocation")) {
      assertWithMessage(name)
          .that(spanNamed(name).getStatus().getDescription())
          .isEqualTo("IllegalStateException: history rejected");
    }
  }

  @Test
  public void resumedWorkflowTurnThatFails_marksTheInvocation() {
    // Asks first; on resume, fails once the user's answer reaches it.
    Node asker =
        FunctionNodes.builder(Object.class, Object.class)
            .name("asker")
            .rerunOnResume(true)
            .body((ctx, in) -> {
              if (!ctx.resumeInputs().containsKey("ask_1")) {
                return FunctionNodes.requestInput("ask_1", "name?");
              }
              throw new IllegalStateException("secret resume failure");
            })
            .build();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name("some_app")
                    .rootNode(
                        Workflow.builder()
                            .name("my_workflow")
                            .edges(new Edge(Start.INSTANCE, asker))
                            .build())
                    .resumabilityConfig(ResumabilityConfig.builder().resumable(true).build())
                    .build())
            .build();
    var unusedSession =
        runner
            .sessionService()
            .createSession(new SessionKey("some_app", "some_user", "session"))
            .blockingGet();
    runner
        .runAsync("some_user", "session", Content.fromParts(Part.fromText("hello")))
        .timeout(30, SECONDS)
        .blockingSubscribe();
    awaitInvocationSpan();
    openTelemetryRule.clearSpans();
    Content answer =
        Content.builder()
            .role("user")
            .parts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("ask_1")
                            .name(RequestInput.FUNCTION_CALL_NAME)
                            .response(ImmutableMap.of("result", "Ada")))
                    .build())
            .build();

    var unused =
        runner
            .runAsync("some_user", "session", null, answer, RunConfig.builder().build(), null)
            .timeout(30, SECONDS)
            .test()
            .awaitDone(30, SECONDS)
            .assertError(IllegalStateException.class);
    awaitInvocationSpan();

    // The resumed turn's failure marks the invocation, not only the workflow's span.
    assertWithMessage("invocation status")
        .that(spanNamed("invocation").getStatus().getStatusCode())
        .isEqualTo(StatusCode.ERROR);
    assertWithMessage("invocation error.type")
        .that(spanNamed("invocation").getAttributes().get(AttributeKey.stringKey("error.type")))
        .isEqualTo("IllegalStateException");
    // Without content capture, a failed span's status names only the error type.
    assertWithMessage("invoke_workflow status")
        .that(spanNamed("invoke_workflow my_workflow").getStatus().getDescription())
        .isEqualTo("IllegalStateException");
  }

  @Test
  public void singleTurnSubAgentThatWaits_marksNoSpanFailed() {
    LlmAgent helper =
        agent(
                "helper",
                "A sub-agent that asks the user.",
                new TestLlm(
                    ImmutableList.of(
                        response(
                            functionCall("pendingTool", ImmutableMap.of("message", "?")),
                            FIRST_TURN)),
                    MODEL))
            .mode(AgentMode.SINGLE_TURN)
            .tools(pendingFunctionTool())
            .build();
    LlmAgent coordinator =
        agent(
                ROOT_AGENT,
                ROOT_DESCRIPTION,
                new TestLlm(
                    ImmutableList.of(
                        response(
                            functionCall("helper", ImmutableMap.of("request", "?")), FIRST_TURN)),
                    MODEL))
            .mode(AgentMode.CHAT)
            .subAgents(helper)
            .build();

    run(
        Workflow.builder()
            .name("my_workflow")
            .edges(new Edge(Start.INSTANCE, coordinator))
            .build());

    // A sub-agent waiting on the user pauses its callers rather than failing them.
    assertWithMessage("failed spans")
        .that(
            openTelemetryRule.getSpans().stream()
                .filter(s ->
                    s.getStatus().getStatusCode() == StatusCode.ERROR
                        || s.getAttributes().get(AttributeKey.stringKey("error.type")) != null)
                .map(SpanData::getName)
                .collect(toImmutableList()))
        .isEmpty();
  }

  @Test
  public void failingModelCallback_setsErrorTypeOnTheModelCall() {
    IllegalStateException failure = new IllegalStateException("callback boom");
    runFailing(
        agent(ROOT_AGENT, ROOT_DESCRIPTION, toolCallingModel())
            .beforeModelCallback((context, request) -> Maybe.error(failure))
            .build(),
        IllegalStateException.class);

    assertWithMessage("call_llm error.type")
        .that(spanNamed("call_llm").getAttributes().get(AttributeKey.stringKey("error.type")))
        .isEqualTo("IllegalStateException");
    assertWithMessage("call_llm status")
        .that(spanNamed("call_llm").getStatus().getDescription())
        .isEqualTo("IllegalStateException");
  }

  @Test
  public void failingAfterModelCallback_setsErrorTypeOnTheModelCall() {
    IllegalStateException failure = new IllegalStateException("after boom");
    runFailing(
        agent(ROOT_AGENT, ROOT_DESCRIPTION, toolCallingModel())
            .afterModelCallback((context, response) -> Maybe.error(failure))
            .build(),
        IllegalStateException.class);

    SpanData callLlm = spanNamed("call_llm");
    assertWithMessage("call_llm status")
        .that(callLlm.getStatus().getStatusCode())
        .isEqualTo(StatusCode.ERROR);
    assertWithMessage("call_llm error.type")
        .that(callLlm.getAttributes().get(AttributeKey.stringKey("error.type")))
        .isEqualTo("IllegalStateException");
  }

  @Test
  public void runAsyncOnAMissingSession_marksTheInvocation() {
    Runner runner = newRunner(rootAgent(toolCallingModel()));

    var unused =
        runner
            .runAsync("some_user", "no-such-session", Content.fromParts(Part.fromText("hello")))
            .timeout(30, SECONDS)
            .test()
            .awaitDone(30, SECONDS)
            .assertError(IllegalArgumentException.class);
    awaitInvocationSpan();

    // A failure before the agent starts still marks the invocation, as in Python ADK.
    SpanData invocation = spanNamed("invocation");
    assertWithMessage("invocation status")
        .that(invocation.getStatus().getStatusCode())
        .isEqualTo(StatusCode.ERROR);
    assertWithMessage("invocation error.type")
        .that(invocation.getAttributes().get(AttributeKey.stringKey("error.type")))
        .isEqualTo("IllegalArgumentException");
  }

  @Test
  public void liveRunWhoseAfterModelCallbackFails_marksTheModelCall() {
    // With capture on, the exception event shows the failure is recorded once.
    Tracing.setCaptureMessageContentForTesting(true);
    LlmAgent agent =
        agent(ROOT_AGENT, ROOT_DESCRIPTION, new SpeakingLiveModel())
            .afterModelCallback(
                (context, response) -> Maybe.error(new IllegalStateException("after boom")))
            .build();
    Runner runner =
        Runner.builder().app(App.builder().name("some_app").rootAgent(agent).build()).build();
    Session session =
        runner
            .sessionService()
            .createSession(new SessionKey("some_app", "some_user", "session"))
            .blockingGet();
    LiveRequestQueue queue = new LiveRequestQueue();

    var unused =
        runner
            .runLive(session, queue, RunConfig.builder().build())
            .timeout(30, SECONDS)
            .test()
            .awaitDone(30, SECONDS)
            .assertError(IllegalStateException.class);
    queue.close();
    awaitInvocationSpan();

    SpanData callLlm = spanNamed("call_llm");
    assertWithMessage("call_llm status")
        .that(callLlm.getStatus().getStatusCode())
        .isEqualTo(StatusCode.ERROR);
    assertWithMessage("call_llm error.type")
        .that(callLlm.getAttributes().get(AttributeKey.stringKey("error.type")))
        .isEqualTo("IllegalStateException");
    assertWithMessage("call_llm exception events")
        .that(callLlm.getEvents().stream().map(e -> e.getName()))
        .containsExactly("exception");
  }

  @Test
  public void liveRunThatFails_marksTheInvocation() {
    // With capture on, the exception event shows the failure is recorded once.
    Tracing.setCaptureMessageContentForTesting(true);
    LlmAgent agent = agent(ROOT_AGENT, ROOT_DESCRIPTION, new FailingLiveModel()).build();
    Runner runner =
        Runner.builder().app(App.builder().name("some_app").rootAgent(agent).build()).build();
    Session session =
        runner
            .sessionService()
            .createSession(new SessionKey("some_app", "some_user", "session"))
            .blockingGet();
    // A live run sends history only when the session has some.
    var unusedEvent =
        runner
            .sessionService()
            .appendEvent(
                session,
                Event.builder()
                    .id(Event.generateEventId())
                    .invocationId("earlier")
                    .author("user")
                    .content(Content.fromParts(Part.fromText("earlier turn")))
                    .build())
            .blockingGet();
    LiveRequestQueue queue = new LiveRequestQueue();

    var unused =
        runner
            .runLive(session, queue, RunConfig.builder().build())
            .timeout(30, SECONDS)
            .test()
            .awaitDone(30, SECONDS)
            .assertError(IllegalStateException.class);
    queue.close();
    awaitInvocationSpan();

    for (String name : ImmutableList.of("invocation", "call_llm", "send_data")) {
      SpanData span = spanNamed(name);
      assertWithMessage("%s status", name)
          .that(span.getStatus().getStatusCode())
          .isEqualTo(StatusCode.ERROR);
      assertWithMessage("%s error.type", name)
          .that(span.getAttributes().get(AttributeKey.stringKey("error.type")))
          .isEqualTo("IllegalStateException");
      assertWithMessage("%s exception events", name)
          .that(span.getEvents().stream().map(e -> e.getName()))
          .containsExactly("exception");
    }
    assertWithMessage("send_data operation")
        .that(
            spanNamed("send_data")
                .getAttributes()
                .get(AttributeKey.stringKey("gen_ai.operation.name")))
        .isEqualTo("send_data");
  }

  private ImmutableList<SpanData> spansNamed(String name) {
    return openTelemetryRule.getSpans().stream()
        .filter(s -> s.getName().equals(name))
        .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos))
        .collect(toImmutableList());
  }

  private SpanData spanNamed(String name) {
    return openTelemetryRule.getSpans().stream()
        .filter(s -> s.getName().equals(name))
        .collect(onlyElement());
  }

  private void run(Node root) {
    newRunner(root)
        .runAsync("some_user", "session", Content.fromParts(Part.fromText("hello")))
        .timeout(30, SECONDS)
        .blockingSubscribe();
    awaitInvocationSpan();
  }

  private void runFailing(Node root) {
    runFailing(root, ClientException.class);
  }

  private void runFailing(Node root, Class<? extends Throwable> expected) {
    var unused =
        newRunner(root)
            .runAsync("some_user", "session", Content.fromParts(Part.fromText("hello")))
            .timeout(30, SECONDS)
            .test()
            .awaitDone(30, SECONDS)
            .assertError(expected);
    awaitInvocationSpan();
  }

  private static Runner newRunner(Node root) {
    Runner runner =
        Runner.builder().app(App.builder().name("some_app").rootNode(root).build()).build();
    var unused =
        runner
            .sessionService()
            .createSession(new SessionKey("some_app", "some_user", "session"))
            .blockingGet();
    return runner;
  }

  /** Waits for the outermost {@code invocation} span, which ends after the run's last event. */
  private void awaitInvocationSpan() {
    for (int i = 0; i < 500 && roots().isEmpty(); i++) {
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
    assertWithMessage("ended invocation span").that(roots()).isNotEmpty();
  }

  private ImmutableList<SpanData> roots() {
    return openTelemetryRule.getSpans().stream()
        .filter(s -> !s.getParentSpanContext().isValid())
        .collect(toImmutableList());
  }

  private void assertMatches(Expected expected) {
    assertMatches(expected, DIVERGENCES);
  }

  private void assertMatches(Expected expected, List<Divergence> divergences) {
    Map<String, List<SpanData>> byParent = new HashMap<>();
    for (SpanData span : openTelemetryRule.getSpans()) {
      byParent.computeIfAbsent(span.getParentSpanId(), k -> new ArrayList<>()).add(span);
    }
    List<String> mismatches = new ArrayList<>();
    compare(expected, roots().stream().collect(onlyElement()), byParent, divergences, mismatches);
    assertWithMessage("Spans differing from the Python golden").that(mismatches).isEmpty();
  }

  private static void compare(
      Expected expected,
      SpanData actual,
      Map<String, List<SpanData>> byParent,
      List<Divergence> divergences,
      List<String> mismatches) {
    String name = actual.getName();
    Map<String, Object> attributes = new HashMap<>();
    actual.getAttributes().forEach((key, value) -> attributes.put(key.getKey(), value));
    ImmutableSet<String> allowed =
        divergences.stream()
            .filter(d -> name.startsWith(d.spanPrefix()))
            .map(Divergence::attribute)
            .collect(ImmutableSet.toImmutableSet());
    expected
        .attributes()
        .forEach((key, value) -> {
          if (allowed.contains(key)) {
            return;
          }
          Object actualValue = attributes.get(key);
          if (actualValue == null) {
            mismatches.add(name + ": missing " + key);
          } else if (value != PRESENT && !value.equals(actualValue)) {
            mismatches.add(name + ": " + key + " is " + actualValue + ", golden has " + value);
          }
        });
    for (String key : attributes.keySet()) {
      if (!expected.attributes().containsKey(key) && !allowed.contains(key)) {
        mismatches.add(name + ": extra " + key + "=" + attributes.get(key));
      }
    }
    StatusCode status = actual.getStatus().getStatusCode();
    if (status != expected.status()) {
      mismatches.add(name + ": status is " + status + ", golden has " + expected.status());
    }
    ImmutableList<SpanData> children =
        byParent.getOrDefault(actual.getSpanId(), ImmutableList.of()).stream()
            .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos))
            .collect(toImmutableList());
    ImmutableList<String> actualNames =
        children.stream().map(SpanData::getName).collect(toImmutableList());
    ImmutableList<String> expectedNames =
        expected.children().stream().map(Expected::name).collect(toImmutableList());
    if (!actualNames.equals(expectedNames)) {
      mismatches.add(name + ": children are " + actualNames + ", golden has " + expectedNames);
      return;
    }
    for (int i = 0; i < children.size(); i++) {
      compare(expected.children().get(i), children.get(i), byParent, divergences, mismatches);
    }
  }

  /** A span the golden expects, with the attributes it pins and its children in start order. */
  private record Expected(
      String name, Map<String, Object> attributes, List<Expected> children, StatusCode status) {
    Expected(String name, Map<String, Object> attributes) {
      this(name, attributes, ImmutableList.of(), StatusCode.UNSET);
    }

    Expected(String name, Map<String, Object> attributes, List<Expected> children) {
      this(name, attributes, children, StatusCode.UNSET);
    }
  }

  /** An attribute Java reports differently from Python's golden, on purpose. */
  private record Divergence(String spanPrefix, String attribute, String reason) {}

  /** Python's {@code some_tool}, which answers with {@code processed <arg1>}. */
  private static class SomeTool extends BaseTool {
    SomeTool() {
      super("some_tool", "A sample tool.");
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
      return Optional.of(
          FunctionDeclaration.builder().name(name()).description(description()).build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext context) {
      return Single.just(ImmutableMap.of("result", "processed " + args.get("arg1")));
    }
  }

  /** A live model that speaks once when connected, then stays open until closed. */
  private static final class SpeakingLiveModel extends BaseLlm {
    SpeakingLiveModel() {
      super(MODEL);
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
      return Flowable.error(new UnsupportedOperationException());
    }

    @Override
    public BaseLlmConnection connect(LlmRequest request) {
      PublishProcessor<LlmResponse> closed = PublishProcessor.create();
      LlmResponse spoken =
          LlmResponse.builder()
              .outputTranscription(Transcription.builder().text("hello").build())
              .build();
      return new BaseLlmConnection() {
        @Override
        public Completable sendHistory(List<Content> history) {
          return Completable.complete();
        }

        @Override
        public Completable sendContent(Content content) {
          return Completable.complete();
        }

        @Override
        public Completable sendRealtime(Blob blob) {
          return Completable.complete();
        }

        @Override
        public Flowable<LlmResponse> receive() {
          return Flowable.just(spoken).concatWith(closed);
        }

        @Override
        public void close() {
          closed.onComplete();
        }

        @Override
        public void close(Throwable throwable) {
          closed.onError(throwable);
        }
      };
    }
  }

  /** A model whose live connection rejects the history it is sent. */
  private static final class FailingLiveModel extends BaseLlm {
    FailingLiveModel() {
      super(MODEL);
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
      return Flowable.error(new UnsupportedOperationException());
    }

    @Override
    public BaseLlmConnection connect(LlmRequest request) {
      // A closed connection ends what it receives, with the error it closed on, as a real one does.
      PublishProcessor<LlmResponse> received = PublishProcessor.create();
      return new BaseLlmConnection() {
        @Override
        public Completable sendHistory(List<Content> history) {
          // Fails on another thread, as a real connection's transport does.
          return Completable.error(new IllegalStateException("history rejected"))
              .subscribeOn(Schedulers.io());
        }

        @Override
        public Completable sendContent(Content content) {
          return Completable.complete();
        }

        @Override
        public Completable sendRealtime(Blob blob) {
          return Completable.complete();
        }

        @Override
        public Flowable<LlmResponse> receive() {
          return received;
        }

        @Override
        public void close() {
          received.onComplete();
        }

        @Override
        public void close(Throwable throwable) {
          received.onError(throwable);
        }
      };
    }
  }

  private static LlmAgent.Builder agent(String name, String description, BaseLlm model) {
    return LlmAgent.builder()
        .name(name)
        .description(description)
        .instruction("you are helpful")
        .model(model);
  }

  private static LlmAgent rootAgent(TestLlm model) {
    return agent(ROOT_AGENT, ROOT_DESCRIPTION, model).tools(new SomeTool()).build();
  }

  /** The canned conversation of Python's {@code TOOL_CALLING_TURNS}. */
  private static TestLlm toolCallingModel() {
    return new TestLlm(
        ImmutableList.of(
            response(functionCall("some_tool", ImmutableMap.of("arg1", "val1")), FIRST_TURN),
            response(text("text response"), SECOND_TURN)),
        MODEL);
  }

  private static LlmResponse response(Content content, GenerateContentResponseUsageMetadata usage) {
    return LlmResponse.builder()
        .content(content)
        .finishReason(new FinishReason(FinishReason.Known.STOP))
        .usageMetadata(usage)
        .build();
  }

  private static Content text(String text) {
    return Content.builder().role("model").parts(Part.fromText(text)).build();
  }

  private static Content functionCall(String name, Map<String, Object> args) {
    return Content.builder()
        .role("model")
        .parts(Part.builder().functionCall(FunctionCall.builder().name(name).args(args)).build())
        .build();
  }

  private static GenerateContentResponseUsageMetadata usage(
      int prompt, int cached, int candidates, int thoughts) {
    return GenerateContentResponseUsageMetadata.builder()
        .promptTokenCount(prompt)
        .cachedContentTokenCount(cached)
        .candidatesTokenCount(candidates)
        .thoughtsTokenCount(thoughts)
        .totalTokenCount(prompt + candidates + thoughts)
        .build();
  }

  private static ImmutableMap<String, Object> agentAttributes(String name, String description) {
    return ImmutableMap.of(
        "gen_ai.agent.description", description,
        "gen_ai.agent.name", name,
        "gen_ai.conversation.id", PRESENT,
        "gen_ai.operation.name", "invoke_agent");
  }

  private static ImmutableMap<String, Object> generateContentRequest(String agentName) {
    return ImmutableMap.of(
        "gcp.vertex.agent.event_id", PRESENT,
        "gcp.vertex.agent.invocation_id", PRESENT,
        "gen_ai.agent.name", agentName,
        "gen_ai.conversation.id", PRESENT,
        "gen_ai.operation.name", "generate_content",
        "gen_ai.request.model", MODEL,
        "gen_ai.system", geminiSystem());
  }

  /** The Gemini backend the test's environment selects, as Python ADK reads it. */
  private static String geminiSystem() {
    String flag =
        Optional.ofNullable(System.getenv("GOOGLE_GENAI_USE_ENTERPRISE"))
            .orElse(System.getenv("GOOGLE_GENAI_USE_VERTEXAI"));
    return flag != null && (flag.equalsIgnoreCase("true") || flag.equals("1"))
        ? "vertex_ai"
        : "gemini";
  }

  private static ImmutableMap<String, Object> usageAttributes(
      long input, long cached, long output, long reasoning) {
    return ImmutableMap.of(
        "gen_ai.response.finish_reasons", ImmutableList.of("stop"),
        "gen_ai.usage.cache_read.input_tokens", cached,
        "gen_ai.usage.input_tokens", input,
        "gen_ai.usage.output_tokens", output,
        "gen_ai.usage.reasoning.output_tokens", reasoning);
  }

  private static Expected callLlm(Map<String, Object> usage, String agentName) {
    return callLlm(usage, agentName, ImmutableList.of());
  }

  /** A call_llm span; ADK Java runs the tools a model asks for under it, as {@code tools}. */
  private static Expected callLlm(
      Map<String, Object> usage, String agentName, List<Expected> tools) {
    return new Expected(
        "call_llm",
        merge(
            ImmutableMap.of(
                "gcp.vertex.agent.event_id", PRESENT,
                "gcp.vertex.agent.invocation_id", PRESENT,
                "gcp.vertex.agent.llm_request", "{}",
                "gcp.vertex.agent.llm_response", "{}",
                "gcp.vertex.agent.session_id", PRESENT,
                "gen_ai.request.model", MODEL,
                "gen_ai.response.model", MODEL,
                "gen_ai.system", "gcp.vertex.agent"),
            usage),
        ImmutableList.<Expected>builder()
            .add(
                new Expected(
                    "generate_content " + MODEL,
                    merge(
                        merge(generateContentRequest(agentName), usage),
                        ImmutableMap.of("gen_ai.response.model", MODEL))))
            .addAll(tools)
            .build());
  }

  private static Expected toolSpan(String name, Object description, Object type, String agentName) {
    return toolSpan(name, description, type, agentName, ImmutableList.of());
  }

  private static Expected toolSpan(
      String name, Object description, Object type, String agentName, List<Expected> children) {
    return new Expected(
        "execute_tool " + name,
        ImmutableMap.<String, Object>builder()
            .put("gcp.vertex.agent.event_id", PRESENT)
            .put("gcp.vertex.agent.llm_request", "{}")
            .put("gcp.vertex.agent.llm_response", "{}")
            .put("gcp.vertex.agent.tool_call_args", "{}")
            .put("gcp.vertex.agent.tool_response", "{}")
            .put("gen_ai.agent.name", agentName)
            .put("gen_ai.operation.name", "execute_tool")
            .put("gen_ai.tool.call.id", PRESENT)
            .put("gen_ai.tool.description", description)
            .put("gen_ai.tool.name", name)
            .put("gen_ai.tool.type", type)
            .buildOrThrow(),
        children);
  }

  private static Expected agentSpan() {
    return new Expected(
        "invoke_agent " + ROOT_AGENT,
        agentAttributes(ROOT_AGENT, ROOT_DESCRIPTION),
        ImmutableList.of(
            callLlm(
                FIRST_TURN_ATTRIBUTES,
                ROOT_AGENT,
                ImmutableList.of(
                    toolSpan("some_tool", "A sample tool.", "FunctionTool", ROOT_AGENT))),
            callLlm(SECOND_TURN_ATTRIBUTES, ROOT_AGENT)));
  }

  private static ImmutableMap<String, Object> merge(
      Map<String, Object> first, Map<String, Object> second) {
    return ImmutableMap.<String, Object>builder().putAll(first).putAll(second).buildKeepingLast();
  }
}
