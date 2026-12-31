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

import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestUtils.EchoTool;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.processors.PublishProcessor;
import io.reactivex.rxjava3.subjects.MaybeSubject;
import java.util.AbstractList;
import java.util.Base64;
import java.util.Collection;
import java.util.Iterator;
import java.util.Optional;
import java.util.Spliterator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/** Unit and integration tests for {@link Tracing} recording guards and lazy serialization. */
@RunWith(JUnit4.class)
public final class TracingTest {

  private static final String APP = "app";
  private static final String USER = "user";
  private static final String SESSION_ID = "session";
  private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
  private static final String PARENT_SPAN_ID = "00f067aa0ba902b7";
  private static final String CHILD_SPAN_ID = "00f067aa0ba902b8";
  private static final String SERIALIZATION_FAILED_JSON = "{\"error\": \"serialization failed\"}";
  private static final byte[] SECRET_BYTES = "secret-bytes".getBytes(UTF_8);
  private static final String SECRET_BASE64 = Base64.getEncoder().encodeToString(SECRET_BYTES);

  private static final AttributeKey<String> ADK_DATA =
      AttributeKey.stringKey("gcp.vertex.agent.data");
  private static final AttributeKey<String> ADK_EVENT_ID =
      AttributeKey.stringKey("gcp.vertex.agent.event_id");
  private static final AttributeKey<String> ADK_LLM_REQUEST =
      AttributeKey.stringKey("gcp.vertex.agent.llm_request");
  private static final AttributeKey<String> ADK_LLM_RESPONSE =
      AttributeKey.stringKey("gcp.vertex.agent.llm_response");
  private static final AttributeKey<String> ADK_TOOL_RESPONSE =
      AttributeKey.stringKey("gcp.vertex.agent.tool_response");
  private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
  private static final AttributeKey<String> GEN_AI_TOOL_NAME =
      AttributeKey.stringKey("gen_ai.tool.name");
  private static final AttributeKey<Long> GEN_AI_USAGE_INPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.input_tokens");
  private static final AttributeKey<Long> GEN_AI_USAGE_OUTPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.output_tokens");

  @Rule public final OpenTelemetryRule openTelemetryRule = OpenTelemetryRule.create();

  private Tracer originalTracer;
  private boolean originalCapture;
  private Meter originalMeter;
  private Tracer tracer;
  private LlmAgent testAgent;
  private InvocationContext invocationContext;

  @Before
  public void setUp() {
    originalTracer = Tracing.getTracer();
    originalCapture = Tracing.capturesMessageContent();
    originalMeter = GlobalOpenTelemetry.getMeter("gcp.vertex.agent");
    tracer = openTelemetryRule.getOpenTelemetry().getTracer("TracingTest");
    Tracing.setTracerForTesting(tracer);
    Tracing.setCaptureMessageContentForTesting(false);
    Metrics.setMeterForTesting(openTelemetryRule.getOpenTelemetry().getMeter("TracingTest"));
    testAgent = createTestAgentBuilder(createTestLlm(text("ok"))).name("test-agent").build();
    invocationContext = createInvocationContext(testAgent);
  }

  @After
  public void tearDown() {
    Tracing.setTracerForTesting(originalTracer);
    Tracing.setCaptureMessageContentForTesting(originalCapture);
    Metrics.setMeterForTesting(originalMeter);
  }

  @Test
  public void nonRecordingSpan_skipsAllTraceHelpersWithoutTouchingAttributesOrInputs() {
    Tracing.setCaptureMessageContentForTesting(true);
    Span span = mock(Span.class);
    when(span.isRecording()).thenReturn(false);
    ThrowingContentList throwingContents = new ThrowingContentList();
    LlmRequest request =
        LlmRequest.builder().model("test-model").contents(throwingContents).build();
    ThrowingBean throwingBean = new ThrowingBean();
    Event unserializableEvent =
        Event.builder()
            .id("e-merged")
            .content(
                Content.fromParts(
                    Part.fromFunctionResponse("tool", ImmutableMap.of("bad", throwingBean))))
            .build();
    IllegalStateException failure = new IllegalStateException("boom");

    Tracing.traceAgentInvocation(span, "test-agent", "desc", invocationContext);
    Tracing.traceToolExecution(
        span, "tool", "desc", "FunctionTool", ImmutableMap.of("k", "v"), null, failure);
    Tracing.traceToolExecution(
        span,
        "tool",
        "desc",
        "FunctionTool",
        ImmutableMap.of("k", "v"),
        unserializableEvent,
        failure,
        "test-agent");
    Tracing.traceCallLlm(span, invocationContext, "e1", request, text("ok"), failure);
    String cached =
        Tracing.traceCallLlm(span, invocationContext, "e2", request, text("ok"), failure, null);
    Tracing.traceSendData(span, invocationContext, "e3", throwingContents);
    Tracing.traceMergedToolCalls(span, "e4", unserializableEvent);

    assertThat(cached).isNull();
    assertThat(throwingBean.calls()).isEqualTo(0);
    verify(span, atLeastOnce()).isRecording();
    verifyNoMoreInteractions(span);

    Span propagated =
        Span.wrap(
            SpanContext.create(
                TRACE_ID, CHILD_SPAN_ID, TraceFlags.getDefault(), TraceState.getDefault()));
    assertThat(propagated.getSpanContext().isValid()).isTrue();
    assertThat(propagated.isRecording()).isFalse();
    Tracing.traceSendData(propagated, invocationContext, "e5", throwingContents);
  }

  @Test
  public void traceGenerateContent_nonRecordingSpan_skipsAttributesAndPreservesContextAndEnd() {
    verifyTraceGenerateContentNonRecording(/* emitError= */ false);
    verifyTraceGenerateContentNonRecording(/* emitError= */ true);
  }

  @Test
  public void nonRecordingSpan_instrumentationStillRecordsMetrics() {
    InMemorySpanExporter exporter = InMemorySpanExporter.create();
    try (SdkTracerProvider sampledOutProvider =
        SdkTracerProvider.builder()
            .setSampler(Sampler.alwaysOff())
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build()) {
      Tracing.setTracerForTesting(sampledOutProvider.get("TracingTest"));

      try (Instrumentation.AgentInvocation invocation =
          Instrumentation.recordAgentInvocation(invocationContext, testAgent, Context.current())) {
        assertThat(Span.fromContext(invocation.context().otelContext()).isRecording()).isFalse();
        invocation.setError(new IllegalArgumentException("agent boom"));
      }

      try (Instrumentation.ToolExecution execution =
          Instrumentation.recordToolExecution(
              new EchoTool(), testAgent, ImmutableMap.of("k", "v"), Context.current())) {
        assertThat(Span.fromContext(execution.context().otelContext()).isRecording()).isFalse();
      }
    }

    assertThat(exporter.getFinishedSpanItems()).isEmpty();
    assertThat(openTelemetryRule.getSpans()).isEmpty();

    HistogramPointData agentPoint = singleHistogramPoint("gen_ai.agent.invocation.duration");
    assertThat(agentPoint.getAttributes().get(ERROR_TYPE)).isEqualTo("IllegalArgumentException");

    HistogramPointData toolPoint = singleHistogramPoint("gen_ai.tool.execution.duration");
    assertThat(toolPoint.getAttributes().get(GEN_AI_TOOL_NAME)).isEqualTo("echo_tool");
  }

  @Test
  public void recordingSpan_captureDisabled_writesEmptyJsonWithoutEvaluatingLazyInputs() {
    Tracing.setCaptureMessageContentForTesting(false);
    CountingContentList countingContents =
        new CountingContentList(ImmutableList.of(userContentWithInlineData("hello")));
    LlmRequest request =
        LlmRequest.builder().model("test-model").contents(countingContents).build();
    Event emptyFunctionResponse =
        Event.builder()
            .id("e-tool")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionResponse(FunctionResponse.builder().name("tool").build())
                        .build()))
            .build();

    Span callSpan = tracer.spanBuilder("call_llm").startSpan();
    Tracing.traceCallLlm(callSpan, invocationContext, "e1", request, text("ok"), null);
    String cached =
        Tracing.traceCallLlm(
            callSpan, invocationContext, "e2", request, text("ok"), null, "stale-cached");
    callSpan.end();

    Span sendSpan = tracer.spanBuilder("send_data").startSpan();
    Tracing.traceSendData(sendSpan, invocationContext, "e3", countingContents);
    sendSpan.end();

    Span toolSpan = tracer.spanBuilder("execute_tool").startSpan();
    Tracing.traceToolExecution(
        toolSpan,
        "tool",
        "desc",
        "FunctionTool",
        ImmutableMap.of("k", "v"),
        emptyFunctionResponse,
        null);
    toolSpan.end();

    assertThat(cached).isNull();
    assertThat(countingContents.reads()).isEqualTo(0);
    assertThat(singleSpan("call_llm").getAttributes().get(ADK_LLM_REQUEST)).isEqualTo("{}");
    assertThat(singleSpan("send_data").getAttributes().get(ADK_DATA)).isEqualTo("{}");
    assertThat(singleSpan("execute_tool").getAttributes().get(ADK_TOOL_RESPONSE)).isEqualTo("{}");
  }

  @Test
  public void traceCallLlm_captureEnabled_reusesCachedRequestRespectsToggleAndSeparateRequests() {
    Tracing.setCaptureMessageContentForTesting(true);
    CountingContentList counts1 =
        new CountingContentList(ImmutableList.of(userContentWithInlineData("first-request")));
    CountingContentList counts2 =
        new CountingContentList(ImmutableList.of(userContentWithInlineData("second-request")));
    LlmRequest req1 = LlmRequest.builder().model("test-model").contents(counts1).build();
    LlmRequest req2 = LlmRequest.builder().model("test-model").contents(counts2).build();

    Span span = tracer.spanBuilder("call_llm").startSpan();
    String cached =
        Tracing.traceCallLlm(span, invocationContext, "e1", req1, text("r1"), null, null);
    assertThat(counts1.reads()).isEqualTo(1);
    assertThat(cached).contains("first-request");
    assertThat(cached).doesNotContain("inlineData");
    assertThat(cached).doesNotContain("inline_data");
    assertThat(cached).doesNotContain(SECRET_BASE64);

    String cachedAgain =
        Tracing.traceCallLlm(span, invocationContext, "e2", req1, text("r2"), null, cached);
    assertThat(cachedAgain).isEqualTo(cached);
    assertThat(counts1.reads()).isEqualTo(1);

    Tracing.setCaptureMessageContentForTesting(false);
    String disabled =
        Tracing.traceCallLlm(span, invocationContext, "e3", req1, text("r3"), null, cached);
    assertThat(disabled).isNull();
    assertThat(((ReadableSpan) span).getAttribute(ADK_LLM_REQUEST)).isEqualTo("{}");
    assertThat(counts1.reads()).isEqualTo(1);

    Tracing.setCaptureMessageContentForTesting(true);
    Tracing.traceCallLlm(span, invocationContext, "e4", req2, text("r4"), null);
    assertThat(counts2.reads()).isEqualTo(1);
    assertThat(counts1.reads()).isEqualTo(1);
    span.end();

    String finalRequest = singleSpan("call_llm").getAttributes().get(ADK_LLM_REQUEST);
    assertThat(finalRequest).contains("second-request");
    assertThat(finalRequest).doesNotContain("first-request");
  }

  @Test
  public void
      traceCallLlm_captureEnabled_builderExceptionPropagatesAndSerializationFailureFallsBack() {
    Tracing.setCaptureMessageContentForTesting(true);

    Span builderErrSpan = tracer.spanBuilder("call_llm_builder_err").startSpan();
    LlmRequest throwingReq =
        LlmRequest.builder().model("test-model").contents(new ThrowingContentList()).build();
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                Tracing.traceCallLlm(
                    builderErrSpan, invocationContext, "e1", throwingReq, text("ok"), null, null));
    builderErrSpan.end();
    assertThat(thrown).hasMessageThat().isEqualTo("contents boom");

    ThrowingBean badBean = new ThrowingBean();
    LlmRequest badSchemaReq =
        LlmRequest.builder()
            .model("test-model")
            .config(GenerateContentConfig.builder().responseJsonSchema(badBean).build())
            .build();
    assertThat(badBean.calls()).isEqualTo(0);

    Span serErrSpan = tracer.spanBuilder("call_llm_ser_err").startSpan();
    String fallback =
        Tracing.traceCallLlm(
            serErrSpan, invocationContext, "e2", badSchemaReq, text("ok"), null, null);
    String reusedFallback =
        Tracing.traceCallLlm(
            serErrSpan, invocationContext, "e3", badSchemaReq, text("ok"), null, fallback);
    serErrSpan.end();
    assertThat(fallback).isEqualTo(SERIALIZATION_FAILED_JSON);
    assertThat(reusedFallback).isEqualTo(SERIALIZATION_FAILED_JSON);
    assertThat(badBean.calls()).isEqualTo(1);
    assertThat(singleSpan("call_llm_ser_err").getAttributes().get(ADK_LLM_REQUEST))
        .isEqualTo(SERIALIZATION_FAILED_JSON);

    Span throwingSpan = mock(Span.class);
    when(throwingSpan.isRecording()).thenReturn(true);
    when(throwingSpan.setAttribute(eq(ADK_LLM_REQUEST), anyString()))
        .thenThrow(new RuntimeException("attr boom"))
        .thenReturn(throwingSpan);
    String attrFallback =
        Tracing.traceCallLlm(
            throwingSpan,
            invocationContext,
            "e4",
            LlmRequest.builder().model("test-model").build(),
            text("ok"),
            null,
            null);
    assertThat(attrFallback).isEqualTo(SERIALIZATION_FAILED_JSON);
    verify(throwingSpan).setAttribute(ADK_LLM_REQUEST, SERIALIZATION_FAILED_JSON);
  }

  @Test
  public void callLlm_streamingSse_serializesRequestOnceWhenCaptureEnabledAndZeroWhenDisabled() {
    runStreamingSse(/* capture= */ true);
    runStreamingSse(/* capture= */ false);
  }

  @Test
  public void withContext_propagatesContextOnErrorAndEmptyMaybeAndRestoresAfterThrow() {
    ContextKey<String> key = ContextKey.named("tracing-test-key");
    Context outer = Context.root().with(key, "outer");
    Context inner = outer.with(key, "inner");

    try (Scope scope = outer.makeCurrent()) {
      AtomicReference<String> onErrorValue = new AtomicReference<>();
      PublishProcessor<String> errorFlow = PublishProcessor.create();
      var errorTest =
          errorFlow
              .compose(Tracing.withContext(inner))
              .doOnError(e -> onErrorValue.set(Context.current().get(key)))
              .test();
      assertThat(Context.current().get(key)).isEqualTo("outer");
      errorFlow.onError(new IllegalStateException("fail"));
      errorTest.assertError(IllegalStateException.class);
      assertThat(onErrorValue.get()).isEqualTo("inner");
      assertThat(Context.current().get(key)).isEqualTo("outer");

      AtomicReference<String> emptyMaybeValue = new AtomicReference<>();
      MaybeSubject<String> emptyMaybe = MaybeSubject.create();
      var maybeTest =
          emptyMaybe
              .compose(Tracing.withContext(inner))
              .doOnComplete(() -> emptyMaybeValue.set(Context.current().get(key)))
              .test();
      assertThat(Context.current().get(key)).isEqualTo("outer");
      emptyMaybe.onComplete();
      maybeTest.assertComplete();
      assertThat(emptyMaybeValue.get()).isEqualTo("inner");
      assertThat(Context.current().get(key)).isEqualTo("outer");

      AtomicReference<String> onNextValue = new AtomicReference<>();
      AtomicReference<Subscriber<? super String>> upstreamSubscriber = new AtomicReference<>();
      Subscriber<String> throwingSubscriber =
          new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription s) {}

            @Override
            public void onNext(String item) {
              onNextValue.set(Context.current().get(key));
              throw new IllegalStateException("downstream boom");
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onComplete() {}
          };
      Flowable.<String>unsafeCreate(upstreamSubscriber::set)
          .compose(Tracing.withContext(inner))
          .subscribe(throwingSubscriber);
      upstreamSubscriber
          .get()
          .onSubscribe(
              new Subscription() {
                @Override
                public void request(long n) {}

                @Override
                public void cancel() {}
              });
      assertThat(Context.current().get(key)).isEqualTo("outer");

      IllegalStateException thrown =
          assertThrows(IllegalStateException.class, () -> upstreamSubscriber.get().onNext("item"));
      assertThat(thrown).hasMessageThat().isEqualTo("downstream boom");
      assertThat(onNextValue.get()).isEqualTo("inner");
      assertThat(Context.current().get(key)).isEqualTo("outer");
    }
  }

  private void verifyTraceGenerateContentNonRecording(boolean emitError) {
    Tracing.setCaptureMessageContentForTesting(true);
    SpanContext childContext =
        SpanContext.create(
            TRACE_ID, CHILD_SPAN_ID, TraceFlags.getDefault(), TraceState.getDefault());
    Span childSpan = mock(Span.class);
    when(childSpan.isRecording()).thenReturn(false);
    when(childSpan.getSpanContext()).thenReturn(childContext);
    when(childSpan.storeInContext(any())).thenCallRealMethod();

    Tracer mockTracer = mock(Tracer.class);
    SpanBuilder spanBuilder = mock(SpanBuilder.class);
    when(mockTracer.spanBuilder(anyString())).thenReturn(spanBuilder);
    when(spanBuilder.setParent(any())).thenReturn(spanBuilder);
    when(spanBuilder.startSpan()).thenReturn(childSpan);
    Tracing.setTracerForTesting(mockTracer);

    Span parentSpan =
        Span.wrap(
            SpanContext.create(
                TRACE_ID, PARENT_SPAN_ID, TraceFlags.getDefault(), TraceState.getDefault()));
    Context callLlmContext = Context.root().with(parentSpan);
    AtomicReference<String> upstreamSpanId = new AtomicReference<>();
    AtomicReference<String> downstreamSpanId = new AtomicReference<>();
    BaseLlm llm = createTestLlm(text("unused"));
    LlmRequest request = LlmRequest.builder().model("gemini-2.5-flash").build();

    if (emitError) {
      Flowable.<LlmResponse>defer(() -> {
            upstreamSpanId.set(Span.current().getSpanContext().getSpanId());
            return Flowable.error(new IllegalStateException("model boom"));
          })
          .compose(
              Tracing.traceGenerateContent(callLlmContext, llm, request, invocationContext, "e1"))
          .doOnError(e -> downstreamSpanId.set(Span.current().getSpanContext().getSpanId()))
          .test()
          .assertError(IllegalStateException.class);
    } else {
      Flowable.defer(() -> {
            upstreamSpanId.set(Span.current().getSpanContext().getSpanId());
            return Flowable.just(stop("done"));
          })
          .compose(
              Tracing.traceGenerateContent(callLlmContext, llm, request, invocationContext, "e1"))
          .doOnNext(r -> downstreamSpanId.set(Span.current().getSpanContext().getSpanId()))
          .test()
          .assertComplete();
    }

    assertThat(upstreamSpanId.get()).isEqualTo(CHILD_SPAN_ID);
    assertThat(downstreamSpanId.get()).isEqualTo(PARENT_SPAN_ID);
    verify(childSpan).end();
    verify(childSpan, atLeast(0)).isRecording();
    verify(childSpan, atLeast(0)).getSpanContext();
    verify(childSpan, atLeast(0)).storeInContext(any());
    verifyNoMoreInteractions(childSpan);
  }

  private void runStreamingSse(boolean capture) {
    openTelemetryRule.clearSpans();
    Tracing.setCaptureMessageContentForTesting(capture);
    CountingContentList countingContents =
        new CountingContentList(ImmutableList.of(userContentWithInlineData("sse-prompt")));
    LlmResponse partial = LlmResponse.builder().content(modelText("He")).partial(true).build();
    LlmResponse firstFinal =
        LlmResponse.builder()
            .content(modelText("Hello"))
            .partial(false)
            .finishReason(new FinishReason(FinishReason.Known.STOP))
            .usageMetadata(usage(10, 5))
            .build();
    LlmResponse secondFinal =
        LlmResponse.builder()
            .content(modelText("World"))
            .partial(false)
            .finishReason(new FinishReason(FinishReason.Known.STOP))
            .usageMetadata(usage(10, 8))
            .build();
    TestLlm llm = new TestLlm(() -> Flowable.just(partial, firstFinal, secondFinal));
    LlmAgent agent =
        createTestAgentBuilder(llm)
            .name("test-agent")
            .beforeModelCallback((ctx, request) -> {
              request.contents(countingContents);
              return Maybe.empty();
            })
            .build();

    Runner runner = Runner.builder().appName(APP).agent(agent).build();
    var unused =
        runner.sessionService().createSession(new SessionKey(APP, USER, SESSION_ID)).blockingGet();
    runner
        .runAsync(
            USER,
            SESSION_ID,
            Content.fromParts(Part.fromText("hi")),
            RunConfig.builder().streamingMode(StreamingMode.SSE).build(),
            null)
        .timeout(30, SECONDS)
        .blockingSubscribe();
    awaitSpan("invocation");

    Session session =
        runner.sessionService().getSession(APP, USER, SESSION_ID, Optional.empty()).blockingGet();
    ImmutableList<Event> agentEvents =
        session.immutableEvents().stream()
            .filter(e -> e.author().equals("test-agent"))
            .collect(toImmutableList());
    assertThat(agentEvents).hasSize(2);
    assertThat(agentEvents.get(1).id()).isNotEqualTo(agentEvents.get(0).id());

    SpanData callLlm = singleSpan("call_llm");
    assertThat(callLlm.getAttributes().get(ADK_EVENT_ID)).isEqualTo(agentEvents.get(1).id());
    assertThat(callLlm.getAttributes().get(GEN_AI_USAGE_INPUT_TOKENS)).isEqualTo(10L);
    assertThat(callLlm.getAttributes().get(GEN_AI_USAGE_OUTPUT_TOKENS)).isEqualTo(8L);
    if (capture) {
      assertThat(countingContents.reads()).isEqualTo(1);
      String requestJson = callLlm.getAttributes().get(ADK_LLM_REQUEST);
      assertThat(requestJson).contains("sse-prompt");
      assertThat(requestJson).doesNotContain("inlineData");
      assertThat(requestJson).doesNotContain("inline_data");
      assertThat(requestJson).doesNotContain(SECRET_BASE64);
      assertThat(callLlm.getAttributes().get(ADK_LLM_RESPONSE)).contains("World");
    } else {
      assertThat(countingContents.reads()).isEqualTo(0);
      assertThat(callLlm.getAttributes().get(ADK_LLM_REQUEST)).isEqualTo("{}");
      assertThat(callLlm.getAttributes().get(ADK_LLM_RESPONSE)).isEqualTo("{}");
    }
  }

  private HistogramPointData singleHistogramPoint(String metricName) {
    MetricData metric =
        openTelemetryRule.getMetrics().stream()
            .filter(m -> m.getName().equals(metricName))
            .collect(onlyElement());
    Collection<HistogramPointData> points = metric.getHistogramData().getPoints();
    assertThat(points).hasSize(1);
    return points.iterator().next();
  }

  @CanIgnoreReturnValue
  private SpanData awaitSpan(String name) {
    for (int i = 0; i < 100 && spansNamed(name).isEmpty(); i++) {
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
    assertWithMessage("span %s never ended", name).that(spansNamed(name)).isNotEmpty();
    return singleSpan(name);
  }

  private ImmutableList<SpanData> spansNamed(String name) {
    return openTelemetryRule.getSpans().stream()
        .filter(s -> s.getName().equals(name))
        .collect(toImmutableList());
  }

  private SpanData singleSpan(String name) {
    return spansNamed(name).stream().collect(onlyElement());
  }

  private static Content userContentWithInlineData(String text) {
    return Content.builder()
        .role("user")
        .parts(
            Part.fromText(text),
            Part.builder()
                .inlineData(
                    Blob.builder().data(SECRET_BYTES).mimeType("application/octet-stream").build())
                .build())
        .build();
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

  /** Jackson bean whose getter throws to trigger serialization fallback without global mutation. */
  public static final class ThrowingBean {
    private final AtomicInteger calls = new AtomicInteger();

    @SuppressWarnings("unused")
    public String getValue() {
      calls.incrementAndGet();
      throw new IllegalStateException("getter boom");
    }

    int calls() {
      return calls.get();
    }
  }

  private static final class ThrowingContentList extends AbstractList<Content> {
    @Override
    public Content get(int index) {
      throw new IllegalStateException("contents boom");
    }

    @Override
    public int size() {
      throw new IllegalStateException("contents boom");
    }

    @Override
    public Iterator<Content> iterator() {
      throw new IllegalStateException("contents boom");
    }

    @Override
    public Spliterator<Content> spliterator() {
      throw new IllegalStateException("contents boom");
    }
  }

  private static final class CountingContentList extends AbstractList<Content> {
    private final ImmutableList<Content> delegate;
    private final AtomicInteger reads = new AtomicInteger();

    CountingContentList(ImmutableList<Content> delegate) {
      this.delegate = delegate;
    }

    @Override
    public Content get(int index) {
      reads.incrementAndGet();
      return delegate.get(index);
    }

    @Override
    public int size() {
      return delegate.size();
    }

    int reads() {
      return reads.get();
    }
  }
}
