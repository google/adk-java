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

package com.google.adk.telemetry;

import static com.google.common.base.Strings.nullToEmpty;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.adk.JsonBaseModel;
import com.google.adk.agents.InvocationContext;
import com.google.adk.annotations.Experimental;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.ThinkingConfig;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.CompletableObserver;
import io.reactivex.rxjava3.core.CompletableSource;
import io.reactivex.rxjava3.core.CompletableTransformer;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.FlowableTransformer;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.MaybeObserver;
import io.reactivex.rxjava3.core.MaybeSource;
import io.reactivex.rxjava3.core.MaybeTransformer;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.core.SingleObserver;
import io.reactivex.rxjava3.core.SingleSource;
import io.reactivex.rxjava3.core.SingleTransformer;
import io.reactivex.rxjava3.disposables.Disposable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Utility class for capturing and reporting telemetry data within the ADK. This class provides
 * methods to trace various aspects of the agent's execution, including tool calls, tool responses,
 * LLM interactions, and data handling. It leverages OpenTelemetry for tracing and logging for
 * detailed information. These traces can then be exported through the ADK Dev Server UI.
 */
public class Tracing {

  private static final Logger log = LoggerFactory.getLogger(Tracing.class);

  private static final String INVOKE_AGENT_OPERATION = "invoke_agent";
  private static final String EXECUTE_TOOL_OPERATION = "execute_tool";
  private static final String SEND_DATA_OPERATION = "send_data";
  private static final String CALL_LLM_OPERATION = "call_llm";
  private static final String GENERATE_CONTENT_OPERATION = "generate_content";
  private static final ImmutableList<Pattern> MODEL_PATHS =
      ImmutableList.of(
          Pattern.compile("^projects/[^/]+/locations/[^/]+/publishers/[^/]+/models/(.+)$"),
          Pattern.compile("^apigee/(?:[^/]+/)?(?:[^/]+/)?(.+)$"));
  private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
  private static final Pattern CLAUDE_MODEL =
      Pattern.compile("^claude[-.]", Pattern.CASE_INSENSITIVE);
  private static final ImmutableSet<String> RESOURCE_COLLECTION_SEGMENTS =
      ImmutableSet.of("endpoints", "locations", "models", "projects", "publishers", "tunedmodels");

  private static final AttributeKey<String> GEN_AI_RESPONSE_MODEL =
      AttributeKey.stringKey("gen_ai.response.model");
  private static final AttributeKey<List<String>> GEN_AI_RESPONSE_FINISH_REASONS =
      AttributeKey.stringArrayKey("gen_ai.response.finish_reasons");

  private static final AttributeKey<String> GEN_AI_OPERATION_NAME =
      AttributeKey.stringKey("gen_ai.operation.name");
  private static final AttributeKey<String> GEN_AI_AGENT_DESCRIPTION =
      AttributeKey.stringKey("gen_ai.agent.description");
  private static final AttributeKey<String> GEN_AI_AGENT_NAME =
      AttributeKey.stringKey("gen_ai.agent.name");
  private static final AttributeKey<String> GEN_AI_CONVERSATION_ID =
      AttributeKey.stringKey("gen_ai.conversation.id");
  private static final AttributeKey<String> GEN_AI_SYSTEM = AttributeKey.stringKey("gen_ai.system");
  private static final AttributeKey<String> GEN_AI_TOOL_CALL_ID =
      AttributeKey.stringKey("gen_ai.tool_call.id");
  private static final AttributeKey<String> GEN_AI_TOOL_DESCRIPTION =
      AttributeKey.stringKey("gen_ai.tool.description");
  private static final AttributeKey<String> GEN_AI_TOOL_NAME =
      AttributeKey.stringKey("gen_ai.tool.name");
  private static final AttributeKey<String> GEN_AI_TOOL_TYPE =
      AttributeKey.stringKey("gen_ai.tool.type");
  private static final AttributeKey<String> GEN_AI_REQUEST_MODEL =
      AttributeKey.stringKey("gen_ai.request.model");
  private static final AttributeKey<Double> GEN_AI_REQUEST_TOP_P =
      AttributeKey.doubleKey("gen_ai.request.top_p");
  private static final AttributeKey<Long> GEN_AI_REQUEST_MAX_TOKENS =
      AttributeKey.longKey("gen_ai.request.max_tokens");
  private static final AttributeKey<String> GEN_AI_REQUEST_REASONING_LEVEL =
      AttributeKey.stringKey("gen_ai.request.reasoning.level");
  private static final AttributeKey<Long> GEN_AI_USAGE_INPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.input_tokens");
  private static final AttributeKey<Long> GEN_AI_USAGE_OUTPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.output_tokens");
  private static final AttributeKey<Long> GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.cache_read.input_tokens");
  private static final AttributeKey<Long> GEN_AI_USAGE_REASONING_OUTPUT_TOKENS =
      AttributeKey.longKey("gen_ai.usage.reasoning.output_tokens");
  private static final AttributeKey<Long> GEN_AI_USAGE_REASONING_TOKENS_LIMIT =
      AttributeKey.longKey("gen_ai.usage.experimental.reasoning_tokens_limit");

  private static final AttributeKey<String> ADK_TOOL_CALL_ARGS =
      AttributeKey.stringKey("gcp.vertex.agent.tool_call_args");
  private static final AttributeKey<String> ADK_LLM_REQUEST =
      AttributeKey.stringKey("gcp.vertex.agent.llm_request");
  private static final AttributeKey<String> ADK_LLM_RESPONSE =
      AttributeKey.stringKey("gcp.vertex.agent.llm_response");
  private static final AttributeKey<String> ADK_INVOCATION_ID =
      AttributeKey.stringKey("gcp.vertex.agent.invocation_id");
  private static final AttributeKey<String> ADK_EVENT_ID =
      AttributeKey.stringKey("gcp.vertex.agent.event_id");
  private static final AttributeKey<String> ADK_TOOL_RESPONSE =
      AttributeKey.stringKey("gcp.vertex.agent.tool_response");
  private static final AttributeKey<String> ADK_SESSION_ID =
      AttributeKey.stringKey("gcp.vertex.agent.session_id");
  private static final AttributeKey<String> ADK_DATA =
      AttributeKey.stringKey("gcp.vertex.agent.data");

  @SuppressWarnings("NonFinalStaticField")
  private static Tracer tracer = GlobalOpenTelemetry.getTracer("gcp.vertex.agent");

  @SuppressWarnings("NonFinalStaticField")
  private static volatile boolean captureMessageContentInSpans =
      Boolean.parseBoolean(
          System.getenv().getOrDefault("ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS", "false"));

  private static final String GENAI_API_EXCEPTION = "com.google.genai.errors.ApiException";

  private Tracing() {}

  /** Returns whether spans may record message content. */
  static boolean capturesMessageContent() {
    return captureMessageContentInSpans;
  }

  /**
   * Describes {@code error} for an ERROR status as OpenTelemetry does: class name and message. For
   * internal ADK use only.
   */
  @Experimental
  public static String failureDescription(Throwable error) {
    return className(unwrapFailure(error)) + ": " + failureMessage(error);
  }

  /**
   * Returns the message of {@code error}, or of the error it only wraps. For internal ADK use only.
   */
  @Experimental
  public static String failureMessage(Throwable error) {
    return nullToEmpty(unwrapFailure(error).getMessage());
  }

  /**
   * Records {@code error}'s {@code error.type} and an ERROR status on {@code span}. As in ADK
   * Kotlin, the exception event and {@code description}, which can carry user data, need content
   * capture; otherwise the status names the error type. For internal ADK use only.
   */
  @Experimental
  public static void recordFailure(Span span, Throwable error, @Nullable String description) {
    String type = errorType(error);
    span.setAttribute(ERROR_TYPE, type);
    if (captureMessageContentInSpans) {
      span.recordException(error);
      span.setStatus(StatusCode.ERROR, nullToEmpty(description));
    } else {
      span.setStatus(StatusCode.ERROR, type);
    }
  }

  /**
   * Returns the {@code error.type} for {@code error}: the HTTP status code of a GenAI API error,
   * since the SDK raises one class for every 4xx, else the class name.
   */
  static String errorType(Throwable error) {
    Throwable described = unwrapFailure(error);
    Integer code = genAiErrorCode(described);
    if (code != null) {
      return String.valueOf(code);
    }
    return className(described);
  }

  private static String className(Throwable error) {
    String name = error.getClass().getSimpleName();
    return name.isEmpty() ? "Exception" : name;
  }

  /**
   * Returns the error {@code error} only wraps, such as a failure of the async GenAI client or a
   * tool's checked exception in a plain {@link RuntimeException}, else {@code error} itself.
   */
  private static Throwable unwrapFailure(Throwable error) {
    Throwable unwrapped = error;
    // Bounded, since a cause chain can loop.
    for (int i = 0; i < 2 && isWrapper(unwrapped); i++) {
      unwrapped = unwrapped.getCause();
    }
    return unwrapped;
  }

  private static boolean isWrapper(Throwable error) {
    return error.getCause() != null
        && (error instanceof ExecutionException || error.getClass() == RuntimeException.class);
  }

  /**
   * Returns the HTTP status code of {@code error} if it is a GenAI API error, else null. Found by
   * name because the Android build of the GenAI SDK has no error classes.
   */
  private static @Nullable Integer genAiErrorCode(Throwable error) {
    for (Class<?> type = error.getClass(); type != null; type = type.getSuperclass()) {
      if (type.getName().equals(GENAI_API_EXCEPTION)) {
        try {
          return (Integer) type.getMethod("code").invoke(error);
        } catch (ReflectiveOperationException | ClassCastException e) {
          return null;
        }
      }
    }
    return null;
  }

  private static void setInvocationAttributes(
      Span span, InvocationContext invocationContext, String eventId) {
    span.setAttribute(ADK_INVOCATION_ID, invocationContext.invocationId());
    if (eventId != null && !eventId.isEmpty()) {
      span.setAttribute(ADK_EVENT_ID, eventId);
    }

    if (invocationContext.session() != null && invocationContext.session().id() != null) {
      span.setAttribute(ADK_SESSION_ID, invocationContext.session().id());
    } else {
      log.trace(
          "InvocationContext session or session ID is null, cannot set {}",
          ADK_SESSION_ID.getKey());
    }
  }

  @CanIgnoreReturnValue
  private static String writeJsonAttribute(Span span, AttributeKey<String> key, Object value) {
    try {
      String json =
          (value instanceof String stringValue)
              ? stringValue
              : JsonBaseModel.getMapper().writeValueAsString(value);
      span.setAttribute(key, json);
      return json;
    } catch (JsonProcessingException | RuntimeException e) {
      log.warn("Failed to serialize {} to JSON", key.getKey(), e);
      String fallback = "{\"error\": \"serialization failed\"}";
      span.setAttribute(key, fallback);
      return fallback;
    }
  }

  private static void setJsonAttribute(Span span, AttributeKey<String> key, Object value) {
    if (!captureMessageContentInSpans) {
      span.setAttribute(key, "{}");
      return;
    }
    writeJsonAttribute(span, key, value);
  }

  private static void setJsonAttribute(
      Span span, AttributeKey<String> key, Supplier<Object> valueSupplier) {
    if (!captureMessageContentInSpans) {
      span.setAttribute(key, "{}");
      return;
    }
    writeJsonAttribute(span, key, valueSupplier.get());
  }

  private static @Nullable String setLlmRequestAttribute(
      Span span, LlmRequest llmRequest, @Nullable String cachedSerializedRequest) {
    if (!captureMessageContentInSpans) {
      span.setAttribute(ADK_LLM_REQUEST, "{}");
      return null;
    }
    Object value =
        cachedSerializedRequest != null
            ? cachedSerializedRequest
            : buildLlmRequestForTrace(llmRequest);
    return writeJsonAttribute(span, ADK_LLM_REQUEST, value);
  }

  /** Sets the OpenTelemetry instance to be used for tracing. This is for testing purposes only. */
  public static void setTracerForTesting(Tracer tracer) {
    Tracing.tracer = tracer;
  }

  /** Sets whether spans record message content. This is for testing purposes only. */
  public static void setCaptureMessageContentForTesting(boolean capture) {
    captureMessageContentInSpans = capture;
  }

  /**
   * Sets span attributes immediately available on agent invocation according to OTEL semconv
   * version 1.37.
   *
   * @param span Span on which attributes are set.
   * @param agentName Agent name from which attributes are gathered.
   * @param agentDescription Agent description from which attributes are gathered.
   * @param invocationContext InvocationContext from which attributes are gathered.
   */
  public static void traceAgentInvocation(
      Span span, String agentName, String agentDescription, InvocationContext invocationContext) {
    if (!span.isRecording()) {
      return;
    }
    span.setAttribute(GEN_AI_OPERATION_NAME, INVOKE_AGENT_OPERATION);
    span.setAttribute(GEN_AI_AGENT_DESCRIPTION, agentDescription);
    span.setAttribute(GEN_AI_AGENT_NAME, agentName);
    if (invocationContext.session() != null && invocationContext.session().id() != null) {
      span.setAttribute(GEN_AI_CONVERSATION_ID, invocationContext.session().id());
    }
  }

  /**
   * Traces a tool execution, including its arguments, response, and any potential error.
   *
   * @param span The span representing the tool execution.
   * @param toolName The name of the tool.
   * @param toolDescription The tool's description.
   * @param toolType The tool's type (e.g., "FunctionTool").
   * @param args The arguments passed to the tool.
   * @param functionResponseEvent The event containing the tool's response, if successful.
   * @param error The exception thrown during execution, if any.
   */
  public static void traceToolExecution(
      Span span,
      String toolName,
      String toolDescription,
      String toolType,
      Map<String, Object> args,
      @Nullable Event functionResponseEvent,
      @Nullable Throwable error) {
    traceToolExecution(
        span, toolName, toolDescription, toolType, args, functionResponseEvent, error, null);
  }

  /**
   * Traces a tool execution as {@link #traceToolExecution(Span, String, String, String, Map, Event,
   * Throwable)} does, and names {@code agentName} as the agent that called the tool.
   */
  static void traceToolExecution(
      Span span,
      String toolName,
      String toolDescription,
      String toolType,
      Map<String, Object> args,
      @Nullable Event functionResponseEvent,
      @Nullable Throwable error,
      @Nullable String agentName) {
    if (!span.isRecording()) {
      return;
    }
    span.setAttribute(GEN_AI_OPERATION_NAME, EXECUTE_TOOL_OPERATION);
    if (agentName != null) {
      span.setAttribute(GEN_AI_AGENT_NAME, agentName);
    }
    span.setAttribute(GEN_AI_TOOL_NAME, toolName);
    span.setAttribute(GEN_AI_TOOL_DESCRIPTION, toolDescription);
    span.setAttribute(GEN_AI_TOOL_TYPE, toolType);

    setJsonAttribute(span, ADK_TOOL_CALL_ARGS, args);

    if (functionResponseEvent != null) {
      span.setAttribute(ADK_EVENT_ID, functionResponseEvent.id());
      FunctionResponse functionResponse =
          functionResponseEvent.functionResponses().stream().findFirst().orElse(null);

      String toolCallId = "<not specified>";
      Object toolResponse = "<not specified>";
      if (functionResponse != null) {
        toolCallId = functionResponse.id().orElse(toolCallId);
        if (functionResponse.response().isPresent()) {
          toolResponse = functionResponse.response().get();
        }
      }
      span.setAttribute(GEN_AI_TOOL_CALL_ID, toolCallId);
      if (toolResponse instanceof Map) {
        setJsonAttribute(span, ADK_TOOL_RESPONSE, toolResponse);
      } else {
        Object responseValue = toolResponse;
        setJsonAttribute(span, ADK_TOOL_RESPONSE, () -> ImmutableMap.of("result", responseValue));
      }
    } else {
      // Set placeholder if no response event is available (e.g., due to an error)
      span.setAttribute(GEN_AI_TOOL_CALL_ID, "<not specified>");
      setJsonAttribute(span, ADK_TOOL_RESPONSE, "{}");
    }

    // Also set empty LLM attributes for UI compatibility, like in traceToolResponse
    span.setAttribute(ADK_LLM_REQUEST, "{}");
    span.setAttribute(ADK_LLM_RESPONSE, "{}");

    if (error != null) {
      recordFailure(span, error, failureDescription(error));
    }
  }

  /**
   * Builds a dictionary representation of the LLM request for tracing. {@code GenerationConfig} is
   * included as a whole. For other fields like {@code Content}, parts that cannot be easily
   * serialized or are not needed for the trace (e.g., inlineData) are excluded.
   *
   * @param llmRequest The LlmRequest object.
   * @return A Map representation of the LLM request for tracing.
   */
  private static Map<String, Object> buildLlmRequestForTrace(LlmRequest llmRequest) {
    Map<String, Object> result = new HashMap<>();
    result.put("model", llmRequest.model().orElse(null));
    llmRequest.config().ifPresent(config -> result.put("config", config));

    List<Content> contentsList = new ArrayList<>();
    for (Content content : llmRequest.contents()) {
      ImmutableList<Part> filteredParts =
          content.parts().orElse(ImmutableList.of()).stream()
              .filter(part -> part.inlineData().isEmpty())
              .collect(toImmutableList());

      Content.Builder contentBuilder = Content.builder();
      content.role().ifPresent(contentBuilder::role);
      contentBuilder.parts(filteredParts);
      contentsList.add(contentBuilder.build());
    }
    result.put("contents", contentsList);
    return result;
  }

  /**
   * Traces a call to the LLM.
   *
   * @param invocationContext The invocation context.
   * @param eventId The ID of the event associated with this LLM call/response.
   * @param llmRequest The LLM request object.
   * @param llmResponse The LLM response object.
   */
  public static void traceCallLlm(
      Span span,
      InvocationContext invocationContext,
      String eventId,
      LlmRequest llmRequest,
      LlmResponse llmResponse,
      @Nullable Exception error) {
    traceCallLlm(span, invocationContext, eventId, llmRequest, llmResponse, error, null);
  }

  /**
   * Traces a call to the LLM, reusing {@code cachedSerializedRequest} when non-null and message
   * content capture is enabled. For internal ADK use only.
   *
   * @param span Span on which attributes are set.
   * @param invocationContext The invocation context.
   * @param eventId The ID of the event associated with this LLM call/response.
   * @param llmRequest The LLM request object.
   * @param llmResponse The LLM response object.
   * @param error The exception thrown during the call, if any.
   * @param cachedSerializedRequest Serialized JSON for {@code llmRequest} from an earlier call on
   *     the same span, or {@code null} to serialize on demand.
   * @return The serialized request JSON when {@code span} is recording and content capture is
   *     enabled, or {@code null} otherwise.
   */
  @Experimental
  @CanIgnoreReturnValue
  public static @Nullable String traceCallLlm(
      Span span,
      InvocationContext invocationContext,
      String eventId,
      LlmRequest llmRequest,
      LlmResponse llmResponse,
      @Nullable Exception error,
      @Nullable String cachedSerializedRequest) {
    if (!span.isRecording()) {
      return null;
    }
    span.setAttribute(GEN_AI_SYSTEM, "gcp.vertex.agent");
    span.setAttribute(GEN_AI_OPERATION_NAME, CALL_LLM_OPERATION);
    llmRequest.model().ifPresent(modelName -> span.setAttribute(GEN_AI_REQUEST_MODEL, modelName));

    setInvocationAttributes(span, invocationContext, eventId);

    String serializedRequest = setLlmRequestAttribute(span, llmRequest, cachedSerializedRequest);
    setJsonAttribute(span, ADK_LLM_RESPONSE, llmResponse);

    if (error != null) {
      recordFailure(span, error, failureDescription(error));
    }

    llmRequest
        .config()
        .ifPresent(config -> {
          config
              .topP()
              .ifPresent(topP -> span.setAttribute(GEN_AI_REQUEST_TOP_P, exactDouble(topP)));
          config
              .maxOutputTokens()
              .ifPresent(
                  maxTokens -> span.setAttribute(GEN_AI_REQUEST_MAX_TOKENS, maxTokens.longValue()));
          config
              .thinkingConfig()
              .flatMap(ThinkingConfig::thinkingBudget)
              .ifPresent(budget ->
                  span.setAttribute(GEN_AI_USAGE_REASONING_TOKENS_LIMIT, budget.longValue()));
          // OTel wants the exact string sent to the provider, which toString() returns.
          config
              .thinkingConfig()
              .flatMap(ThinkingConfig::thinkingLevel)
              .ifPresent(
                  level -> span.setAttribute(GEN_AI_REQUEST_REASONING_LEVEL, level.toString()));
        });
    llmResponse.usageMetadata().ifPresent(usage -> recordTokenUsage(span, usage));
    // The model the response names, else the requested one, as in Python ADK's schema v1.
    llmResponse
        .modelVersion()
        .or(llmRequest::model)
        .ifPresent(model -> span.setAttribute(GEN_AI_RESPONSE_MODEL, model));
    reportedFinishReason(llmResponse)
        .ifPresent(
            reason -> span.setAttribute(GEN_AI_RESPONSE_FINISH_REASONS, ImmutableList.of(reason)));
    return serializedRequest;
  }

  /**
   * Records token usage as OpenTelemetry's GenAI conventions name it: input tokens sum prompt and
   * tool-use tokens, and output tokens sum candidate and reasoning tokens.
   */
  private static void recordTokenUsage(Span span, GenerateContentResponseUsageMetadata usage) {
    if (usage.promptTokenCount().isPresent() || usage.toolUsePromptTokenCount().isPresent()) {
      span.setAttribute(
          GEN_AI_USAGE_INPUT_TOKENS,
          (long) usage.promptTokenCount().orElse(0) + usage.toolUsePromptTokenCount().orElse(0));
    }
    Optional<Integer> candidates = usage.candidatesTokenCount();
    Optional<Integer> thoughts = usage.thoughtsTokenCount();
    if (candidates.isPresent() || thoughts.isPresent()) {
      span.setAttribute(
          GEN_AI_USAGE_OUTPUT_TOKENS, (long) candidates.orElse(0) + thoughts.orElse(0));
    }
    thoughts.ifPresent(
        tokens -> span.setAttribute(GEN_AI_USAGE_REASONING_OUTPUT_TOKENS, (long) tokens));
    usage
        .cachedContentTokenCount()
        .ifPresent(
            tokens -> span.setAttribute(GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS, (long) tokens));
  }

  /**
   * Returns a transformer that runs a model's response stream in a {@code generate_content <model>}
   * span under {@code callLlmContext}, as Python ADK's schema v1 does. The span ends at the first
   * complete response with a finish reason, else when the stream ends, and records a failure even
   * one a callback recovers. For internal ADK use only.
   */
  @Experimental
  public static FlowableTransformer<LlmResponse, LlmResponse> traceGenerateContent(
      Context callLlmContext,
      BaseLlm llm,
      LlmRequest llmRequest,
      InvocationContext invocationContext,
      String eventId) {
    return upstream ->
        Flowable.defer(() -> {
          String model = llmRequest.model().orElse(llm.model());
          Span span =
              tracer
                  .spanBuilder((GENERATE_CONTENT_OPERATION + " " + model).trim())
                  .setParent(callLlmContext)
                  .startSpan();
          if (span.isRecording()) {
            span.setAttribute(GEN_AI_SYSTEM, genAiSystemName(model));
            span.setAttribute(GEN_AI_OPERATION_NAME, GENERATE_CONTENT_OPERATION);
            span.setAttribute(GEN_AI_REQUEST_MODEL, model);
            llmRequest
                .config()
                .ifPresent(config -> {
                  config
                      .topP()
                      .ifPresent(
                          topP -> span.setAttribute(GEN_AI_REQUEST_TOP_P, exactDouble(topP)));
                  config
                      .maxOutputTokens()
                      .ifPresent(
                          tokens -> span.setAttribute(GEN_AI_REQUEST_MAX_TOKENS, (long) tokens));
                });
            span.setAttribute(GEN_AI_AGENT_NAME, invocationContext.agent().name());
            if (invocationContext.session() != null) {
              span.setAttribute(GEN_AI_CONVERSATION_ID, invocationContext.session().id());
            }
            span.setAttribute(ADK_EVENT_ID, eventId);
            span.setAttribute(ADK_INVOCATION_ID, invocationContext.invocationId());
          }
          AtomicBoolean ended = new AtomicBoolean();
          Runnable end =
              () -> {
                if (ended.compareAndSet(false, true)) {
                  span.end();
                }
              };
          // The model's stream runs in the span; callbacks downstream keep call_llm's context.
          return upstream
              .compose(withContext(callLlmContext.with(span)))
              .compose(withContext(callLlmContext))
              .doOnNext(response -> {
                // A streamed chunk is not recorded: the complete response after it is.
                if (ended.get() || response.partial().orElse(false)) {
                  return;
                }
                boolean recording = span.isRecording();
                if (recording) {
                  response.usageMetadata().ifPresent(usage -> recordTokenUsage(span, usage));
                  // The model the response names, else the requested one, as in Python ADK.
                  span.setAttribute(GEN_AI_RESPONSE_MODEL, response.modelVersion().orElse(model));
                }
                reportedFinishReason(response)
                    .ifPresent(reason -> {
                      if (recording) {
                        span.setAttribute(GEN_AI_RESPONSE_FINISH_REASONS, ImmutableList.of(reason));
                      }
                      end.run();
                    });
              })
              .doOnError(error -> {
                if (!ended.get() && span.isRecording()) {
                  recordFailure(span, error, failureDescription(error));
                }
                end.run();
              })
              .doOnComplete(end::run)
              // After a cancel has reached the model's stream, so the span never ends first.
              .doFinally(end::run);
        });
  }

  /**
   * Returns the finish reason {@code response} reports, as Python ADK does; an unset one is none.
   */
  private static Optional<String> reportedFinishReason(LlmResponse response) {
    return response
        .finishReason()
        .map(FinishReason::toString)
        .filter(
            reason -> !reason.isEmpty() && !reason.equalsIgnoreCase("FINISH_REASON_UNSPECIFIED"))
        .map(reason -> reason.toLowerCase(Locale.ROOT));
  }

  /** Returns {@code value} as the double its decimal form names, so 0.95f records 0.95. */
  private static double exactDouble(float value) {
    return Double.parseDouble(Float.toString(value));
  }

  /**
   * Returns the {@code gen_ai.system} for {@code model}, after Python ADK: a Gemini model reports
   * the backend the environment selects, a Claude model {@code anthropic}, a {@code
   * <provider>/<model>} id its provider, and anything else the Gemini backend.
   */
  static String genAiSystemName(String model) {
    return genAiSystemName(model, geminiSystemName(System::getenv));
  }

  /**
   * Returns the {@code gen_ai.system} for {@code model} when the Gemini backend is {@code gemini}.
   */
  static String genAiSystemName(String model, String gemini) {
    String name = extractModelName(model);
    if (name.startsWith("gemini-")) {
      return gemini;
    }
    if (CLAUDE_MODEL.matcher(name).find()) {
      return "anthropic";
    }
    int slash = name.indexOf('/');
    String provider = slash < 0 ? "" : name.substring(0, slash).toLowerCase(Locale.ROOT);
    if (!provider.isEmpty() && !RESOURCE_COLLECTION_SEGMENTS.contains(provider)) {
      return provider;
    }
    return gemini;
  }

  /** Returns the bare model name in {@code model}, as Python ADK's {@code extract_model_name}. */
  private static String extractModelName(String model) {
    for (Pattern path : MODEL_PATHS) {
      Matcher matcher = path.matcher(model);
      if (matcher.matches()) {
        return matcher.group(1);
      }
    }
    if (model.startsWith("models/")) {
      return model.substring("models/".length());
    }
    if (model.startsWith("projects/")) {
      return model;
    }
    String last = model.substring(model.lastIndexOf('/') + 1);
    return last.startsWith("gemini-") ? last : model;
  }

  /**
   * Returns {@code vertex_ai} when {@code env} selects the GenAI SDK's enterprise mode, else {@code
   * gemini}.
   */
  static String geminiSystemName(Function<String, @Nullable String> env) {
    String enterprise = env.apply("GOOGLE_GENAI_USE_ENTERPRISE");
    String flag = enterprise != null ? enterprise : env.apply("GOOGLE_GENAI_USE_VERTEXAI");
    return flag != null && (flag.equalsIgnoreCase("true") || flag.equals("1"))
        ? "vertex_ai"
        : "gemini";
  }

  /**
   * Traces the sending of data (history or new content) to the agent/model.
   *
   * @param invocationContext The invocation context.
   * @param eventId The ID of the event, if applicable.
   * @param data A list of content objects being sent.
   */
  public static void traceSendData(
      Span span, InvocationContext invocationContext, String eventId, List<Content> data) {
    if (!span.isRecording()) {
      return;
    }
    if (!span.getSpanContext().isValid()) {
      log.trace("traceSendData: No valid span in current context.");
      return;
    }
    setInvocationAttributes(span, invocationContext, eventId);
    span.setAttribute(GEN_AI_OPERATION_NAME, SEND_DATA_OPERATION);

    setJsonAttribute(
        span,
        ADK_DATA,
        () ->
            Optional.ofNullable(data).orElse(ImmutableList.of()).stream()
                .filter(Objects::nonNull)
                .collect(toImmutableList()));
  }

  /**
   * Traces merged tool call events.
   *
   * <p>Calling this function is not needed for telemetry purposes. This is provided for preventing
   * /debug/trace requests (typically sent by web UI).
   *
   * @param responseEventId The ID of the response event.
   * @param functionResponseEvent The merged response event.
   */
  public static void traceMergedToolCalls(
      Span span, String responseEventId, Event functionResponseEvent) {
    if (!span.isRecording()) {
      return;
    }
    if (!span.getSpanContext().isValid()) {
      log.trace("traceMergedToolCalls: No valid span in current context.");
      return;
    }
    span.setAttribute(GEN_AI_OPERATION_NAME, EXECUTE_TOOL_OPERATION);
    span.setAttribute(GEN_AI_TOOL_NAME, "(merged tools)");
    span.setAttribute(GEN_AI_TOOL_DESCRIPTION, "(merged tools)");
    span.setAttribute(GEN_AI_TOOL_CALL_ID, responseEventId);
    span.setAttribute(ADK_TOOL_CALL_ARGS, "N/A");
    span.setAttribute(ADK_EVENT_ID, responseEventId);
    setJsonAttribute(span, ADK_TOOL_RESPONSE, functionResponseEvent);
    span.setAttribute(ADK_LLM_REQUEST, "{}");
    span.setAttribute(ADK_LLM_RESPONSE, "{}");
  }

  /**
   * Gets the tracer.
   *
   * @return The tracer.
   */
  public static Tracer getTracer() {
    return tracer;
  }

  /**
   * Executes a {@link Flowable} supplier within {@code spanContext} and propagates that context
   * across subscription and stream emissions via {@link #withContext(Context)}. Ends {@code span}
   * when the stream terminates or is cancelled.
   *
   * @param spanContext The context containing the span to activate
   * @param span The span to end when the stream completes
   * @param flowableSupplier Supplier that creates the Flowable to execute with active scope
   * @param <T> The type of items emitted by the Flowable
   * @return Flowable with OpenTelemetry context propagation and span lifecycle management
   */
  public static <T> Flowable<T> traceFlowable(
      Context spanContext, Span span, Supplier<Flowable<T>> flowableSupplier) {
    final Flowable<T> upstream;
    try (Scope scope = spanContext.makeCurrent()) {
      upstream = flowableSupplier.get();
    }
    return upstream.compose(withContext(spanContext)).doFinally(span::end);
  }

  /**
   * Returns a transformer that traces the execution of an RxJava stream.
   *
   * @param spanName The name of the span to create.
   * @param <T> The type of the stream.
   * @return A TracerProvider that can be used with .compose().
   */
  public static <T> TracerProvider<T> trace(String spanName) {
    return new TracerProvider<>(spanName);
  }

  /**
   * Returns a transformer that traces an agent invocation.
   *
   * @param spanName The name of the span to create.
   * @param agentName The name of the agent.
   * @param agentDescription The description of the agent.
   * @param invocationContext The invocation context.
   * @param <T> The type of the stream.
   * @return A TracerProvider configured for agent invocation.
   */
  @Deprecated // Use trace() instead and configure the span manually.
  public static <T> TracerProvider<T> traceAgent(
      String spanName,
      String agentName,
      String agentDescription,
      InvocationContext invocationContext) {
    return new TracerProvider<T>(spanName)
        .configure(
            span -> traceAgentInvocation(span, agentName, agentDescription, invocationContext));
  }

  /**
   * A transformer that manages an OpenTelemetry span and scope for RxJava streams.
   *
   * @param <T> The type of the stream.
   */
  public static final class TracerProvider<T>
      implements FlowableTransformer<T, T>,
          SingleTransformer<T, T>,
          MaybeTransformer<T, T>,
          CompletableTransformer {
    private final String spanName;
    private Context explicitParentContext;
    private final List<Consumer<Span>> spanConfigurers = new ArrayList<>();
    private BiConsumer<Span, T> onSuccessConsumer;
    private @Nullable BiConsumer<Span, Throwable> onErrorConsumer;

    private TracerProvider(String spanName) {
      this.spanName = spanName;
    }

    /**
     * Records an error the traced stream ends with on its span, with {@code consumer}. For internal
     * ADK use only.
     */
    @Experimental
    @CanIgnoreReturnValue
    public TracerProvider<T> onError(BiConsumer<Span, Throwable> consumer) {
      this.onErrorConsumer = consumer;
      return this;
    }

    /** Configures the span created by this transformer. */
    @CanIgnoreReturnValue
    public TracerProvider<T> configure(Consumer<Span> configurer) {
      spanConfigurers.add(configurer);
      return this;
    }

    /** Sets an explicit parent context for the span created by this transformer. */
    @CanIgnoreReturnValue
    public TracerProvider<T> setParent(Context parentContext) {
      this.explicitParentContext = parentContext;
      return this;
    }

    /**
     * Registers a callback to be executed with the span and the result item when the stream emits a
     * success value.
     */
    @CanIgnoreReturnValue
    public TracerProvider<T> onSuccess(BiConsumer<Span, T> consumer) {
      this.onSuccessConsumer = consumer;
      return this;
    }

    private Context getParentContext() {
      return explicitParentContext != null ? explicitParentContext : Context.current();
    }

    private final class TracingLifecycle {
      private Span span;
      private Context spanContext;

      void start() {
        Context parentContext = getParentContext();
        span = tracer.spanBuilder(spanName).setParent(parentContext).startSpan();
        spanConfigurers.forEach(c -> c.accept(span));
        spanContext = parentContext.with(span);
      }

      void end() {
        if (span != null) {
          span.end();
        }
      }
    }

    /**
     * Applies tracing to a {@link Flowable} stream.
     *
     * @param upstream The upstream Flowable.
     * @return A Publisher with tracing lifecycle management.
     */
    @Override
    public Publisher<T> apply(Flowable<T> upstream) {
      return Flowable.defer(() -> {
        TracingLifecycle lifecycle = new TracingLifecycle();
        lifecycle.start();
        Flowable<T> pipeline = upstream.compose(withContext(lifecycle.spanContext));
        if (onSuccessConsumer != null) {
          pipeline = pipeline.doOnNext(t -> onSuccessConsumer.accept(lifecycle.span, t));
        }
        if (onErrorConsumer != null) {
          pipeline = pipeline.doOnError(e -> onErrorConsumer.accept(lifecycle.span, e));
        }
        return pipeline.doFinally(lifecycle::end);
      });
    }

    /**
     * Applies tracing to a {@link Single} stream.
     *
     * @param upstream The upstream Single.
     * @return A SingleSource with tracing lifecycle management.
     */
    @Override
    public SingleSource<T> apply(Single<T> upstream) {
      return Single.defer(() -> {
        TracingLifecycle lifecycle = new TracingLifecycle();
        lifecycle.start();
        Single<T> pipeline = upstream.compose(withContext(lifecycle.spanContext));
        if (onSuccessConsumer != null) {
          pipeline = pipeline.doOnSuccess(t -> onSuccessConsumer.accept(lifecycle.span, t));
        }
        if (onErrorConsumer != null) {
          pipeline = pipeline.doOnError(e -> onErrorConsumer.accept(lifecycle.span, e));
        }
        return pipeline.doFinally(lifecycle::end);
      });
    }

    /**
     * Applies tracing to a {@link Maybe} stream.
     *
     * @param upstream The upstream Maybe.
     * @return A MaybeSource with tracing lifecycle management.
     */
    @Override
    public MaybeSource<T> apply(Maybe<T> upstream) {
      return Maybe.defer(() -> {
        TracingLifecycle lifecycle = new TracingLifecycle();
        lifecycle.start();
        Maybe<T> pipeline = upstream.compose(withContext(lifecycle.spanContext));
        if (onSuccessConsumer != null) {
          pipeline = pipeline.doOnSuccess(t -> onSuccessConsumer.accept(lifecycle.span, t));
        }
        if (onErrorConsumer != null) {
          pipeline = pipeline.doOnError(e -> onErrorConsumer.accept(lifecycle.span, e));
        }
        return pipeline.doFinally(lifecycle::end);
      });
    }

    /**
     * Applies tracing to a {@link Completable} stream.
     *
     * @param upstream The upstream Completable.
     * @return A CompletableSource with tracing lifecycle management.
     */
    @Override
    public CompletableSource apply(Completable upstream) {
      return Completable.defer(() -> {
        TracingLifecycle lifecycle = new TracingLifecycle();
        lifecycle.start();
        Completable pipeline = upstream.compose(withContext(lifecycle.spanContext));
        if (onErrorConsumer != null) {
          pipeline = pipeline.doOnError(e -> onErrorConsumer.accept(lifecycle.span, e));
        }
        return pipeline.doFinally(lifecycle::end);
      });
    }
  }

  /**
   * Returns a transformer that re-activates a given context for the duration of the stream's
   * subscription.
   *
   * @param context The context to re-activate.
   * @param <T> The type of the stream.
   * @return A transformer that re-activates the context.
   */
  public static <T> ContextTransformer<T> withContext(Context context) {
    return new ContextTransformer<>(context);
  }

  /**
   * A transformer that re-activates a given context for the duration of the stream's subscription.
   *
   * @param <T> The type of the stream.
   */
  public static final class ContextTransformer<T>
      implements FlowableTransformer<T, T>,
          SingleTransformer<T, T>,
          MaybeTransformer<T, T>,
          CompletableTransformer {
    private final Context context;

    private ContextTransformer(Context context) {
      this.context = context;
    }

    /**
     * Applies context re-activation to a {@link Flowable} stream.
     *
     * @param upstream The upstream Flowable.
     * @return A Publisher wrapped with context re-activation.
     */
    @Override
    public Publisher<T> apply(Flowable<T> upstream) {
      return new Flowable<T>() {
        @Override
        protected void subscribeActual(Subscriber<? super T> subscriber) {
          try (Scope scope = context.makeCurrent()) {
            upstream.subscribe(TracingObserver.wrap(context, subscriber));
          }
        }
      };
    }

    /**
     * Applies context re-activation to a {@link Single} stream.
     *
     * @param upstream The upstream Single.
     * @return A SingleSource wrapped with context re-activation.
     */
    @Override
    public SingleSource<T> apply(Single<T> upstream) {
      return new Single<T>() {
        @Override
        protected void subscribeActual(SingleObserver<? super T> observer) {
          try (Scope scope = context.makeCurrent()) {
            upstream.subscribe(TracingObserver.wrap(context, observer));
          }
        }
      };
    }

    /**
     * Applies context re-activation to a {@link Maybe} stream.
     *
     * @param upstream The upstream Maybe.
     * @return A MaybeSource wrapped with context re-activation.
     */
    @Override
    public MaybeSource<T> apply(Maybe<T> upstream) {
      return new Maybe<T>() {
        @Override
        protected void subscribeActual(MaybeObserver<? super T> observer) {
          try (Scope scope = context.makeCurrent()) {
            upstream.subscribe(TracingObserver.wrap(context, observer));
          }
        }
      };
    }

    /**
     * Applies context re-activation to a {@link Completable} stream.
     *
     * @param upstream The upstream Completable.
     * @return A CompletableSource wrapped with context re-activation.
     */
    @Override
    public CompletableSource apply(Completable upstream) {
      return new Completable() {
        @Override
        protected void subscribeActual(CompletableObserver observer) {
          try (Scope scope = context.makeCurrent()) {
            upstream.subscribe(TracingObserver.wrap(context, observer));
          }
        }
      };
    }
  }

  /**
   * Observer wrapper that activates an OpenTelemetry {@link Context} during downstream callbacks
   * ({@code onSubscribe}, {@code onNext}, {@code onSuccess}, {@code onError}, {@code onComplete}).
   * Upstream flow-control signals ({@code request}, {@code cancel}, {@code dispose}) are not
   * wrapped.
   *
   * @param <T> The type of the items emitted by the stream.
   */
  private static final class TracingObserver<T>
      implements Subscriber<T>, SingleObserver<T>, MaybeObserver<T>, CompletableObserver {
    private final Context context;
    private final @Nullable Subscriber<? super T> subscriber;
    private final @Nullable SingleObserver<? super T> singleObserver;
    private final @Nullable MaybeObserver<? super T> maybeObserver;
    private final @Nullable CompletableObserver completableObserver;

    private TracingObserver(
        Context context,
        @Nullable Subscriber<? super T> subscriber,
        @Nullable SingleObserver<? super T> singleObserver,
        @Nullable MaybeObserver<? super T> maybeObserver,
        @Nullable CompletableObserver completableObserver) {
      this.context = context;
      this.subscriber = subscriber;
      this.singleObserver = singleObserver;
      this.maybeObserver = maybeObserver;
      this.completableObserver = completableObserver;
    }

    static <T> TracingObserver<T> wrap(Context context, Subscriber<? super T> subscriber) {
      return new TracingObserver<>(context, subscriber, null, null, null);
    }

    static <T> TracingObserver<T> wrap(Context context, SingleObserver<? super T> observer) {
      return new TracingObserver<>(context, null, observer, null, null);
    }

    static <T> TracingObserver<T> wrap(Context context, MaybeObserver<? super T> observer) {
      return new TracingObserver<>(context, null, null, observer, null);
    }

    static <T> TracingObserver<T> wrap(Context context, CompletableObserver observer) {
      return new TracingObserver<>(context, null, null, null, observer);
    }

    @Override
    public void onSubscribe(Subscription s) {
      try (Scope scope = context.makeCurrent()) {
        if (subscriber != null) {
          subscriber.onSubscribe(s);
        }
      }
    }

    @Override
    public void onSubscribe(Disposable d) {
      try (Scope scope = context.makeCurrent()) {
        if (singleObserver != null) {
          singleObserver.onSubscribe(d);
        } else if (maybeObserver != null) {
          maybeObserver.onSubscribe(d);
        } else if (completableObserver != null) {
          completableObserver.onSubscribe(d);
        }
      }
    }

    @Override
    public void onNext(T t) {
      try (Scope scope = context.makeCurrent()) {
        if (subscriber != null) {
          subscriber.onNext(t);
        }
      }
    }

    @Override
    public void onSuccess(T t) {
      try (Scope scope = context.makeCurrent()) {
        if (singleObserver != null) {
          singleObserver.onSuccess(t);
        } else if (maybeObserver != null) {
          maybeObserver.onSuccess(t);
        }
      }
    }

    @Override
    public void onError(Throwable t) {
      try (Scope scope = context.makeCurrent()) {
        if (subscriber != null) {
          subscriber.onError(t);
        } else if (singleObserver != null) {
          singleObserver.onError(t);
        } else if (maybeObserver != null) {
          maybeObserver.onError(t);
        } else if (completableObserver != null) {
          completableObserver.onError(t);
        }
      }
    }

    @Override
    public void onComplete() {
      try (Scope scope = context.makeCurrent()) {
        if (subscriber != null) {
          subscriber.onComplete();
        } else if (maybeObserver != null) {
          maybeObserver.onComplete();
        } else if (completableObserver != null) {
          completableObserver.onComplete();
        }
      }
    }
  }
}
