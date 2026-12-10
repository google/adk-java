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

import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.events.Event;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestUtils.EchoTool;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.errors.ClientException;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** The {@code generate_content} span a model call emits, after Python ADK's schema v1. */
@RunWith(JUnit4.class)
public final class GenerateContentTracingTest {

  private static final String APP = "app";
  private static final String USER = "user";
  private static final String SESSION_ID = "session";
  private static final String SPAN_NAME = "generate_content test-llm";
  private static final AttributeKey<List<String>> FINISH_REASONS =
      AttributeKey.stringArrayKey("gen_ai.response.finish_reasons");
  private static final AttributeKey<Long> INPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.input_tokens");
  private static final AttributeKey<Long> OUTPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.output_tokens");
  private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
  private static final AttributeKey<String> EVENT_ID =
      AttributeKey.stringKey("gcp.vertex.agent.event_id");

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

  @Test
  public void runAsync_generateContent_nestsUnderCallLlmWithSchemaV1Attributes() {
    LlmResponse response =
        LlmResponse.builder()
            .content(modelText("Hello"))
            .finishReason(new FinishReason(FinishReason.Known.STOP))
            .usageMetadata(
                GenerateContentResponseUsageMetadata.builder()
                    .promptTokenCount(100)
                    .candidatesTokenCount(20)
                    .thoughtsTokenCount(5)
                    .cachedContentTokenCount(40)
                    .build())
            .build();
    LlmAgent agent = createTestAgentBuilder(createTestLlm(response)).name("test_agent").build();

    Session session = run(agent, RunConfig.builder().build());

    SpanData span = span(SPAN_NAME);
    SpanData callLlm = span("call_llm");
    assertThat(span.getParentSpanId()).isEqualTo(callLlm.getSpanId());
    Event modelEvent =
        session.immutableEvents().stream()
            .filter(e -> e.author().equals("test_agent"))
            .collect(onlyElement());
    assertThat(span.getAttributes().asMap())
        .containsExactly(
            AttributeKey.stringKey("gen_ai.system"),
            Tracing.genAiSystemName("test-llm"),
            AttributeKey.stringKey("gen_ai.response.model"),
            "test-llm",
            AttributeKey.stringKey("gen_ai.operation.name"),
            "generate_content",
            AttributeKey.stringKey("gen_ai.request.model"),
            "test-llm",
            AttributeKey.stringKey("gen_ai.agent.name"),
            "test_agent",
            AttributeKey.stringKey("gen_ai.conversation.id"),
            SESSION_ID,
            EVENT_ID,
            modelEvent.id(),
            AttributeKey.stringKey("gcp.vertex.agent.invocation_id"),
            modelEvent.invocationId(),
            FINISH_REASONS,
            ImmutableList.of("stop"),
            INPUT_TOKENS,
            100L,
            OUTPUT_TOKENS,
            25L,
            AttributeKey.longKey("gen_ai.usage.cache_read.input_tokens"),
            40L,
            AttributeKey.longKey("gen_ai.usage.reasoning.output_tokens"),
            5L);
  }

  @Test
  public void runAsync_generateContent_setsRequestConfigAttributes() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(text("Hello")))
            .generateContentConfig(
                GenerateContentConfig.builder().topP(0.95f).maxOutputTokens(1024).build())
            .build();

    run(agent, RunConfig.builder().build());

    for (SpanData span : ImmutableList.of(span(SPAN_NAME), span("call_llm"))) {
      assertWithMessage(span.getName())
          .that(span.getAttributes().get(AttributeKey.doubleKey("gen_ai.request.top_p")))
          .isEqualTo(0.95);
      assertWithMessage(span.getName())
          .that(span.getAttributes().get(AttributeKey.longKey("gen_ai.request.max_tokens")))
          .isEqualTo(1024L);
    }
  }

  @Test
  public void runAsync_generateContent_endsAtFinishReasonBeforeTheToolRuns() {
    LlmResponse call =
        createFunctionCallLlmResponse("call_1", "echo_tool", ImmutableMap.of()).toBuilder()
            .finishReason(new FinishReason(FinishReason.Known.STOP))
            .build();
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(call, stop("Done"))).tools(new EchoTool()).build();

    run(agent, RunConfig.builder().build());

    SpanData first = spansNamed(SPAN_NAME).get(0);
    assertThat(first.getEndEpochNanos())
        .isAtMost(span("execute_tool echo_tool").getStartEpochNanos());
    assertThat(first.getAttributes().get(EVENT_ID))
        .isEqualTo(spansNamed("call_llm").get(0).getAttributes().get(EVENT_ID));
  }

  @Test
  public void runAsync_generateContentStreamed_recordsOnlyTheCompleteResponse() {
    TestLlm llm =
        createTestLlm(() ->
            Flowable.just(
                // A chunk that carries a finish reason must not end the span early.
                stop("Hel").toBuilder().partial(true).usageMetadata(usage(1, 1)).build(),
                LlmResponse.builder()
                    .content(modelText("Hello"))
                    .finishReason(new FinishReason(FinishReason.Known.MAX_TOKENS))
                    .usageMetadata(usage(10, 2))
                    .build()));
    LlmAgent agent = createTestAgentBuilder(llm).build();

    run(agent, RunConfig.builder().streamingMode(StreamingMode.SSE).build());

    SpanData span = span(SPAN_NAME);
    assertThat(span.getAttributes().get(FINISH_REASONS)).containsExactly("max_tokens");
    assertThat(span.getAttributes().get(INPUT_TOKENS)).isEqualTo(10L);
    assertThat(span.getAttributes().get(OUTPUT_TOKENS)).isEqualTo(2L);
  }

  @Test
  public void runAsync_reasonTheSdkDoesNotKnow_isRecordedOnBothModelSpans() {
    LlmResponse response =
        text("Hello").toBuilder().finishReason(new FinishReason("NEW_REASON")).build();

    run(createTestAgentBuilder(createTestLlm(response)).build(), RunConfig.builder().build());

    assertThat(span(SPAN_NAME).getAttributes().get(FINISH_REASONS)).containsExactly("new_reason");
    assertThat(span("call_llm").getAttributes().get(FINISH_REASONS)).containsExactly("new_reason");
  }

  @Test
  public void runAsync_unspecifiedFinishReason_isOmittedFromBothModelSpans() {
    LlmResponse response =
        text("Hello").toBuilder()
            .finishReason(new FinishReason(FinishReason.Known.FINISH_REASON_UNSPECIFIED))
            .build();

    run(createTestAgentBuilder(createTestLlm(response)).build(), RunConfig.builder().build());

    assertThat(span(SPAN_NAME).getAttributes().get(FINISH_REASONS)).isNull();
    assertThat(span("call_llm").getAttributes().get(FINISH_REASONS)).isNull();
  }

  @Test
  public void runAsync_generateContentWithoutFinishReason_staysOpenUntilTheFinishReason() {
    TestLlm llm =
        createTestLlm(() ->
            Flowable.just(text("I"), stop("am").toBuilder().usageMetadata(usage(3, 4)).build()));

    run(createTestAgentBuilder(llm).build(), RunConfig.builder().build());

    SpanData span = span(SPAN_NAME);
    assertThat(span.getAttributes().get(FINISH_REASONS)).containsExactly("stop");
    assertThat(span.getAttributes().get(INPUT_TOKENS)).isEqualTo(3L);
  }

  @Test
  public void runAsync_modelFailureRecoveredByCallback_isRecordedOnGenerateContent() {
    IllegalStateException failure = new IllegalStateException("model boom");
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(() -> Flowable.error(failure)))
            .onModelErrorCallback((ctx, request, error) -> Maybe.just(stop("Recovered")))
            .build();

    run(agent, RunConfig.builder().build());

    SpanData span = span(SPAN_NAME);
    assertThat(span.getAttributes().get(ERROR_TYPE)).isEqualTo("IllegalStateException");
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    // As in ADK Kotlin, the exception and its message need content capture.
    assertThat(span.getEvents()).isEmpty();
    assertThat(span.getStatus().getDescription()).isEqualTo("IllegalStateException");
    // The recovered response is the callback's, not the model's.
    assertThat(span.getAttributes().get(FINISH_REASONS)).isNull();
  }

  @Test
  public void runAsync_modelFailureWithContentCapture_recordsTheExceptionAndItsMessage() {
    Tracing.setCaptureMessageContentForTesting(true);
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(() -> Flowable.error(new IllegalStateException("model boom"))))
            .onModelErrorCallback((ctx, request, error) -> Maybe.just(stop("Recovered")))
            .build();

    run(agent, RunConfig.builder().build());

    SpanData span = span(SPAN_NAME);
    assertThat(span.getStatus().getDescription()).isEqualTo("IllegalStateException: model boom");
    assertThat(span.getEvents().stream().map(e -> e.getName())).containsExactly("exception");
  }

  @Test
  public void traceCallLlm_failedCall_recordsTheExceptionAndMessageOnlyWithContentCapture() {
    InvocationContext context =
        createInvocationContext(createTestAgentBuilder(createTestLlm(text("x"))).build());
    LlmRequest request = LlmRequest.builder().model("test-llm").build();
    ExecutionException failure =
        new ExecutionException(new ClientException(404, "NOT_FOUND", "No such model."));

    Span withoutCapture = Tracing.getTracer().spanBuilder("a").startSpan();
    Tracing.traceCallLlm(withoutCapture, context, "event", request, text("x"), failure);
    withoutCapture.end();
    Tracing.setCaptureMessageContentForTesting(true);
    Span withCapture = Tracing.getTracer().spanBuilder("b").startSpan();
    Tracing.traceCallLlm(withCapture, context, "event", request, text("x"), failure);
    withCapture.end();

    assertThat(span("a").getStatus().getDescription()).isEqualTo("404");
    assertThat(span("a").getEvents()).isEmpty();
    assertThat(span("b").getStatus().getDescription())
        .isEqualTo("ClientException: " + failure.getCause().getMessage());
    assertThat(span("b").getEvents().stream().map(e -> e.getName())).containsExactly("exception");
    assertThat(span("b").getAttributes().get(ERROR_TYPE)).isEqualTo("404");
  }

  @Test
  public void runAsync_beforeModelCallbackShortCircuits_recordsNoGenerateContent() {
    LlmAgent agent =
        createTestAgentBuilder(createTestLlm(text("unused")))
            .beforeModelCallback((ctx, request) -> Maybe.just(text("Cached")))
            .build();

    run(agent, RunConfig.builder().build());

    assertThat(spanNames().stream().filter(name -> name.startsWith("generate_content"))).isEmpty();
  }

  @Test
  public void runAsync_generateContent_ignoresWhatFollowsTheFinishReason() {
    TestLlm llm =
        createTestLlm(() ->
            Flowable.just(
                    stop("Hello").toBuilder().usageMetadata(usage(10, 2)).build(),
                    LlmResponse.builder()
                        .content(modelText("More"))
                        .finishReason(new FinishReason(FinishReason.Known.MAX_TOKENS))
                        .usageMetadata(usage(99, 99))
                        .build())
                .concatWith(Flowable.error(new IllegalStateException("late failure"))));
    LlmAgent agent =
        createTestAgentBuilder(llm)
            .onModelErrorCallback((ctx, request, error) -> Maybe.just(text("Recovered")))
            .build();

    run(agent, RunConfig.builder().build());

    SpanData span = span(SPAN_NAME);
    assertThat(span.getAttributes().get(FINISH_REASONS)).containsExactly("stop");
    assertThat(span.getAttributes().get(INPUT_TOKENS)).isEqualTo(10L);
    assertThat(span.getAttributes().get(OUTPUT_TOKENS)).isEqualTo(2L);
    assertThat(span.getAttributes().get(ERROR_TYPE)).isNull();
    assertThat(span.getEvents()).isEmpty();
  }

  @Test
  public void runAsync_callerCollecting_keepsItsOwnSpanCurrent() {
    Span host =
        openTelemetryRule.getOpenTelemetry().getTracer("host").spanBuilder("host").startSpan();
    List<String> seen = new CopyOnWriteArrayList<>();
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse("c1", "echo_tool", ImmutableMap.of()),
                    stop("done")))
            .tools(new EchoTool())
            .build();
    Runner runner = Runner.builder().appName(APP).agent(agent).build();
    var unused =
        runner.sessionService().createSession(new SessionKey(APP, USER, SESSION_ID)).blockingGet();

    try (Scope scope = host.makeCurrent()) {
      runner
          .runAsync(USER, SESSION_ID, Content.fromParts(Part.fromText("hi")))
          .timeout(30, SECONDS)
          .blockingSubscribe(event -> seen.add(Span.current().getSpanContext().getSpanId()));
    }
    host.end();

    assertThat(seen).isNotEmpty();
    assertThat(ImmutableSet.copyOf(seen)).containsExactly(host.getSpanContext().getSpanId());
  }

  @Test
  public void genAiSystemName_reportsTheProviderTheModelIdNames() {
    assertThat(Tracing.genAiSystemName("claude-sonnet-4-5", "gemini")).isEqualTo("anthropic");
    assertThat(Tracing.genAiSystemName("apigee/claude-sonnet-4-5", "gemini"))
        .isEqualTo("anthropic");
    assertThat(Tracing.genAiSystemName("openai/gpt-4o", "gemini")).isEqualTo("openai");
    assertThat(Tracing.genAiSystemName("gemini-2.5-flash", "vertex_ai")).isEqualTo("vertex_ai");
    assertThat(Tracing.genAiSystemName("apigee/vertex_ai/v1/gpt-4o", "gemini")).isEqualTo("gemini");
    assertThat(Tracing.genAiSystemName("openrouter/google/gemini-2.5-pro", "gemini"))
        .isEqualTo("gemini");
    assertThat(Tracing.genAiSystemName("projects/p/locations/l/endpoints/e", "gemini"))
        .isEqualTo("gemini");
  }

  @Test
  public void geminiSystemName_followsTheGenAiSdksBackendVariables() {
    assertThat(Tracing.geminiSystemName(ImmutableMap.<String, String>of()::get))
        .isEqualTo("gemini");
    assertThat(Tracing.geminiSystemName(ImmutableMap.of("GOOGLE_GENAI_USE_VERTEXAI", "true")::get))
        .isEqualTo("vertex_ai");
    assertThat(Tracing.geminiSystemName(ImmutableMap.of("GOOGLE_GENAI_USE_VERTEXAI", "1")::get))
        .isEqualTo("vertex_ai");
    // The enterprise variable wins over the Vertex AI one, as in Python ADK.
    assertThat(
            Tracing.geminiSystemName(
                ImmutableMap.of(
                        "GOOGLE_GENAI_USE_ENTERPRISE", "false", "GOOGLE_GENAI_USE_VERTEXAI", "true")
                    ::get))
        .isEqualTo("gemini");
  }

  @Test
  public void runAsync_generateContent_runsTheModelInItsSpan() {
    AtomicReference<String> modelSpan = new AtomicReference<>();
    TestLlm llm =
        createTestLlm(() -> {
          modelSpan.set(Span.current().getSpanContext().getSpanId());
          return Flowable.just(stop("Hello"));
        });

    run(createTestAgentBuilder(llm).build(), RunConfig.builder().build());

    assertThat(modelSpan.get()).isEqualTo(span(SPAN_NAME).getSpanId());
  }

  @Test
  public void runAsync_generateContentNamingItsModel_recordsTheResponseModel() {
    LlmResponse response = stop("Hello").toBuilder().modelVersion("gemini-2.5-flash-001").build();

    run(createTestAgentBuilder(createTestLlm(response)).build(), RunConfig.builder().build());

    for (SpanData span : ImmutableList.of(span(SPAN_NAME), span("call_llm"))) {
      assertWithMessage(span.getName())
          .that(span.getAttributes().get(AttributeKey.stringKey("gen_ai.response.model")))
          .isEqualTo("gemini-2.5-flash-001");
    }
  }

  @Test
  public void runAsync_modelFailingWithAGenAiError_recordsItsHttpStatusCode() {
    LlmAgent agent =
        createTestAgentBuilder(
                createTestLlm(() ->
                    Flowable.error(
                        new ExecutionException(
                            new ClientException(429, "RESOURCE_EXHAUSTED", "slow")))))
            .onModelErrorCallback((ctx, request, error) -> Maybe.just(stop("Recovered")))
            .build();

    run(agent, RunConfig.builder().build());

    assertThat(span(SPAN_NAME).getAttributes().get(ERROR_TYPE)).isEqualTo("429");
  }

  @Test
  public void generateContent_canceled_endsTheSpanWithoutAnError() {
    TestLlm llm = createTestLlm(() -> Flowable.<LlmResponse>never());
    var subscriber =
        Runner.builder()
            .appName(APP)
            .agent(createTestAgentBuilder(llm).build())
            .build()
            .runAsync(
                USER,
                "cancel",
                Content.fromParts(Part.fromText("hi")),
                RunConfig.builder().autoCreateSession(true).build(),
                /* stateDelta= */ null)
            .test();
    for (int i = 0; i < 100 && llm.getRequests().isEmpty(); i++) {
      sleep(10);
    }

    subscriber.cancel();

    SpanData span = awaitSpan(SPAN_NAME);
    assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    assertThat(span.getAttributes().get(ERROR_TYPE)).isNull();
  }

  @Test
  public void errorType_genAiError_isItsHttpStatusCodeEvenWhenWrapped() {
    ClientException notFound = new ClientException(404, "NOT_FOUND", "No such model.");

    assertThat(Tracing.errorType(notFound)).isEqualTo("404");
    // The async GenAI client wraps its errors in an ExecutionException.
    assertThat(Tracing.errorType(new ExecutionException(notFound))).isEqualTo("404");
    assertThat(Tracing.errorType(new IllegalStateException("boom")))
        .isEqualTo("IllegalStateException");
    assertThat(Tracing.errorType(new ExecutionException(new IllegalStateException("boom"))))
        .isEqualTo("IllegalStateException");
    // A plain RuntimeException only wraps, such as a tool's checked exception; a subclass does not.
    assertThat(Tracing.errorType(new RuntimeException(notFound))).isEqualTo("404");
    assertThat(Tracing.errorType(new IllegalStateException(notFound)))
        .isEqualTo("IllegalStateException");
  }

  @Test
  public void failureDescription_genAiErrorWrappedByTheAsyncClient_describesTheGenAiError() {
    ClientException notFound = new ClientException(404, "NOT_FOUND", "No such model.");

    assertThat(Tracing.failureDescription(new ExecutionException(notFound)))
        .isEqualTo("ClientException: " + notFound.getMessage());
    assertThat(Tracing.failureDescription(new IllegalStateException((String) null)))
        .isEqualTo("IllegalStateException: ");
  }

  @CanIgnoreReturnValue
  private Session run(LlmAgent agent, RunConfig runConfig) {
    Runner runner = Runner.builder().appName(APP).agent(agent).build();
    var unused =
        runner.sessionService().createSession(new SessionKey(APP, USER, SESSION_ID)).blockingGet();
    runner
        .runAsync(USER, SESSION_ID, Content.fromParts(Part.fromText("hi")), runConfig, null)
        .timeout(30, SECONDS)
        .blockingSubscribe();
    var unusedInvocation = awaitSpan("invocation");
    return runner
        .sessionService()
        .getSession(APP, USER, SESSION_ID, Optional.empty())
        .blockingGet();
  }

  /** Returns the ended span named {@code name}, failing if it does not end within a second. */
  private SpanData awaitSpan(String name) {
    for (int i = 0; i < 100 && spansNamed(name).isEmpty(); i++) {
      sleep(10);
    }
    assertWithMessage("span %s never ended", name).that(spansNamed(name)).isNotEmpty();
    return span(name);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private ImmutableList<SpanData> spansNamed(String name) {
    return openTelemetryRule.getSpans().stream()
        .filter(s -> s.getName().equals(name))
        .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos))
        .collect(toImmutableList());
  }

  private SpanData span(String name) {
    return spansNamed(name).stream().collect(onlyElement());
  }

  private ImmutableList<String> spanNames() {
    return openTelemetryRule.getSpans().stream().map(SpanData::getName).collect(toImmutableList());
  }

  private static Content modelText(String text) {
    return Content.builder().role("model").parts(Part.fromText(text)).build();
  }

  private static LlmResponse text(String text) {
    return LlmResponse.builder().content(modelText(text)).build();
  }

  private static LlmResponse stop(String text) {
    return text(text).toBuilder().finishReason(new FinishReason(FinishReason.Known.STOP)).build();
  }

  private static GenerateContentResponseUsageMetadata usage(int prompt, int candidates) {
    return GenerateContentResponseUsageMetadata.builder()
        .promptTokenCount(prompt)
        .candidatesTokenCount(candidates)
        .build();
  }
}
