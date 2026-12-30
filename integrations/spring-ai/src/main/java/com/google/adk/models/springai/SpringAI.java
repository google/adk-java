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
package com.google.adk.models.springai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.models.springai.error.SpringAIErrorMapper;
import com.google.adk.models.springai.observability.SpringAIObservabilityHandler;
import com.google.adk.models.springai.properties.SpringAIProperties;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.StreamingChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * Spring AI implementation of BaseLlm that wraps Spring AI ChatModel and StreamingChatModel.
 *
 * <p>This adapter allows Spring AI models to be used within the ADK framework by converting between
 * ADK's LlmRequest/LlmResponse format and Spring AI's Prompt/ChatResponse format.
 *
 * <p>Streaming {@code reasoningContent} with OpenAI's {@code id}/{@code index} metadata is
 * cumulative per response and choice, even when the ID is empty. Without that pair, reasoning text
 * is treated as incremental.
 *
 * <p>For providers such as Groq that reject {@code reasoning_content} on prior assistant messages,
 * use {@code spring-ai-openai} 2.0.2 or later and configure the model's default options with {@code
 * OpenAiChatOptions.builder().replayReasoningContent(false)}.
 */
public class SpringAI extends BaseLlm {

  private final ChatModel chatModel;
  private final StreamingChatModel streamingChatModel;
  private final ObjectMapper objectMapper;
  private final MessageConverter messageConverter;
  private final SpringAIObservabilityHandler observabilityHandler;

  public SpringAI(ChatModel chatModel) {
    super(extractModelName(chatModel));
    this.chatModel = Objects.requireNonNull(chatModel, "chatModel cannot be null");
    this.streamingChatModel =
        (chatModel instanceof StreamingChatModel) ? (StreamingChatModel) chatModel : null;
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(createDefaultObservabilityConfig());
  }

  public SpringAI(ChatModel chatModel, String modelName) {
    super(Objects.requireNonNull(modelName, "model name cannot be null"));
    this.chatModel = Objects.requireNonNull(chatModel, "chatModel cannot be null");
    this.streamingChatModel =
        (chatModel instanceof StreamingChatModel) ? (StreamingChatModel) chatModel : null;
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(createDefaultObservabilityConfig());
  }

  public SpringAI(StreamingChatModel streamingChatModel) {
    super(extractModelName(streamingChatModel));
    this.chatModel =
        (streamingChatModel instanceof ChatModel) ? (ChatModel) streamingChatModel : null;
    this.streamingChatModel =
        Objects.requireNonNull(streamingChatModel, "streamingChatModel cannot be null");
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(createDefaultObservabilityConfig());
  }

  public SpringAI(StreamingChatModel streamingChatModel, String modelName) {
    super(Objects.requireNonNull(modelName, "model name cannot be null"));
    this.chatModel =
        (streamingChatModel instanceof ChatModel) ? (ChatModel) streamingChatModel : null;
    this.streamingChatModel =
        Objects.requireNonNull(streamingChatModel, "streamingChatModel cannot be null");
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(createDefaultObservabilityConfig());
  }

  public SpringAI(ChatModel chatModel, StreamingChatModel streamingChatModel, String modelName) {
    super(Objects.requireNonNull(modelName, "model name cannot be null"));
    this.chatModel = Objects.requireNonNull(chatModel, "chatModel cannot be null");
    this.streamingChatModel =
        Objects.requireNonNull(streamingChatModel, "streamingChatModel cannot be null");
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(createDefaultObservabilityConfig());
  }

  public SpringAI(
      ChatModel chatModel,
      StreamingChatModel streamingChatModel,
      String modelName,
      SpringAIProperties.Observability observabilityConfig) {
    super(Objects.requireNonNull(modelName, "model name cannot be null"));
    this.chatModel = Objects.requireNonNull(chatModel, "chatModel cannot be null");
    this.streamingChatModel =
        Objects.requireNonNull(streamingChatModel, "streamingChatModel cannot be null");
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(
            Objects.requireNonNull(observabilityConfig, "observabilityConfig cannot be null"));
  }

  public SpringAI(
      ChatModel chatModel, String modelName, SpringAIProperties.Observability observabilityConfig) {
    super(Objects.requireNonNull(modelName, "model name cannot be null"));
    this.chatModel = Objects.requireNonNull(chatModel, "chatModel cannot be null");
    this.streamingChatModel =
        (chatModel instanceof StreamingChatModel) ? (StreamingChatModel) chatModel : null;
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(
            Objects.requireNonNull(observabilityConfig, "observabilityConfig cannot be null"));
  }

  public SpringAI(
      StreamingChatModel streamingChatModel,
      String modelName,
      SpringAIProperties.Observability observabilityConfig) {
    super(Objects.requireNonNull(modelName, "model name cannot be null"));
    this.chatModel =
        (streamingChatModel instanceof ChatModel) ? (ChatModel) streamingChatModel : null;
    this.streamingChatModel =
        Objects.requireNonNull(streamingChatModel, "streamingChatModel cannot be null");
    this.objectMapper = new ObjectMapper();
    this.messageConverter = new MessageConverter(objectMapper);
    this.observabilityHandler =
        new SpringAIObservabilityHandler(
            Objects.requireNonNull(observabilityConfig, "observabilityConfig cannot be null"));
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    if (stream) {
      if (this.streamingChatModel == null) {
        return Flowable.error(new IllegalStateException("StreamingChatModel is not configured"));
      }

      return generateStreamingContent(llmRequest);
    } else {
      if (this.chatModel == null) {
        return Flowable.error(new IllegalStateException("ChatModel is not configured"));
      }

      return generateContent(llmRequest);
    }
  }

  private Flowable<LlmResponse> generateContent(LlmRequest llmRequest) {
    SpringAIObservabilityHandler.RequestContext context =
        observabilityHandler.startRequest(model(), "chat");

    try {
      Prompt prompt = messageConverter.toLlmPrompt(llmRequest, resolveDefaultOptions());
      observabilityHandler.logRequest(prompt.toString(), model());

      ChatResponse chatResponse = chatModel.call(prompt);
      LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

      observabilityHandler.logResponse(extractTextFromResponse(llmResponse), model());

      // Extract token counts if available
      int totalTokens = extractTokenCount(chatResponse);
      int inputTokens = extractInputTokenCount(chatResponse);
      int outputTokens = extractOutputTokenCount(chatResponse);

      observabilityHandler.recordSuccess(context, totalTokens, inputTokens, outputTokens);
      return Flowable.just(llmResponse);
    } catch (Exception e) {
      observabilityHandler.recordError(context, e);
      SpringAIErrorMapper.MappedError mappedError = SpringAIErrorMapper.mapError(e);

      return Flowable.error(new RuntimeException(mappedError.getNormalizedMessage(), e));
    }
  }

  private Flowable<LlmResponse> generateStreamingContent(LlmRequest llmRequest) {
    return Flowable.defer(
        () -> {
          SpringAIObservabilityHandler.RequestContext context =
              observabilityHandler.startRequest(model(), "streaming");
          // Deferred so a failure building the prompt also reaches onErrorResumeNext.
          return Flowable.defer(() -> streamResponses(llmRequest))
              .doOnComplete(() -> observabilityHandler.recordSuccess(context, 0, 0, 0))
              .onErrorResumeNext(
                  error -> {
                    observabilityHandler.recordError(context, error);
                    SpringAIErrorMapper.MappedError mappedError =
                        SpringAIErrorMapper.mapError(error);
                    return Flowable.error(
                        new RuntimeException(mappedError.getNormalizedMessage(), error));
                  });
        });
  }

  /**
   * Emits each chunk that has content as a partial response and, if the model streamed anything,
   * then one aggregated response, as {@code Gemini} does. ADK saves only the aggregated response to
   * the session and runs its function calls.
   */
  private Flowable<LlmResponse> streamResponses(LlmRequest llmRequest) {
    Prompt prompt = messageConverter.toLlmPrompt(llmRequest, resolveDefaultOptions());
    observabilityHandler.logRequest(prompt.toString(), model());
    StreamAggregation aggregation = new StreamAggregation();
    return Flowable.fromPublisher(streamingChatModel.stream(prompt))
        .concatMap(aggregation::processChunk)
        .concatWith(Flowable.defer(aggregation::aggregatedResponse));
  }

  /** The state of one stream: the shared aggregator and what Spring AI's final response adds. */
  private final class StreamAggregation {
    private final com.google.adk.models.StreamingResponseAggregator aggregator =
        new com.google.adk.models.StreamingResponseAggregator();
    private final Map<String, String> reasoning = new HashMap<>();
    // The shared aggregator merges adjacent thought text. Anthropic signs each block
    // separately, so keep the complete blocks for the final response.
    private final List<Part> anthropicThinking = new ArrayList<>();
    private @Nullable String modelVersion;

    private Flowable<LlmResponse> processChunk(ChatResponse chatResponse) {
      LlmResponse chunk =
          messageConverter.toLlmResponse(
              reasoningDelta(chatResponse), /* isStreaming= */ false, anthropicThinking);
      chunk.modelVersion().ifPresent(version -> modelVersion = version);
      // As in Gemini, only the aggregated response reports an error or completes the turn.
      return Flowable.fromOptional(
          aggregator
              .processResponse(chunk)
              .map(partial ->
                  partial.toBuilder()
                      .turnComplete(null)
                      .errorCode(null)
                      .errorMessage(null)
                      .build()));
    }

    /** Trims OpenAI cumulative reasoning metadata to the text not yet emitted for each choice. */
    private ChatResponse reasoningDelta(ChatResponse response) {
      List<Generation> generations = new ArrayList<>();
      for (Generation generation : response.getResults()) {
        AssistantMessage message = generation.getOutput();
        Map<String, Object> metadata = message == null ? null : message.getMetadata();
        if (metadata != null
            && metadata.get("id") instanceof String id
            && metadata.get("index") instanceof Number index
            && metadata.get(MessageConverter.REASONING_CONTENT_KEY) instanceof String current) {
          String key = id + ":" + index;
          String previous = reasoning.getOrDefault(key, "");
          String delta =
              current.startsWith(previous) ? current.substring(previous.length()) : current;
          reasoning.put(key, current);
          Map<String, Object> properties = new LinkedHashMap<>(metadata);
          properties.put(MessageConverter.REASONING_CONTENT_KEY, delta);
          generations.add(
              new Generation(
                  message.mutate().properties(properties).build(), generation.getMetadata()));
        } else {
          generations.add(generation);
        }
      }
      return new ChatResponse(generations, response.getMetadata());
    }

    private Flowable<LlmResponse> aggregatedResponse() {
      return Flowable.fromOptional(aggregator.aggregate().map(this::toFinalResponse));
    }

    private LlmResponse toFinalResponse(LlmResponse aggregated) {
      LlmResponse.Builder response =
          aggregated.toBuilder().partial(false).turnComplete(true).modelVersion(modelVersion);
      Content content = aggregated.content().orElse(null);
      List<Part> parts = content == null ? List.of() : content.parts().orElse(List.of());
      // The aggregator keeps a content without parts as a stream terminator; drop it.
      if (parts.isEmpty() && anthropicThinking.isEmpty()) {
        return response.content(null).build();
      }
      // Mutable, like the aggregator's own parts: callbacks may edit them.
      List<Part> finalParts = new ArrayList<>(anthropicThinking);
      parts.forEach(part -> finalParts.add(withoutThoughtFalse(part)));
      Content.Builder result =
          content == null ? Content.builder().role("model") : content.toBuilder();
      return response.content(result.parts(finalParts).build()).build();
    }
  }

  // As in ADK Python, plain text carries no thought flag; the aggregator sets it to false.
  private static Part withoutThoughtFalse(Part part) {
    return part.thought().equals(Optional.of(false))
        ? part.toBuilder().clearThought().build()
        : part;
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    throw new UnsupportedOperationException(
        "Live connection is not supported for Spring AI models.");
  }

  /**
   * Returns the underlying model's own default {@link ChatOptions}, or {@code null} if they cannot
   * be determined.
   *
   * <p>These are used as the base for the prompt options so provider-specific models (e.g. Spring
   * AI OpenAI) receive options of the concrete type they expect, avoiding a {@link
   * ClassCastException} when they cast {@code Prompt.getOptions()} to their provider-specific
   * options type.
   */
  private ChatOptions resolveDefaultOptions() {
    if (chatModel != null) {
      return chatModel.getOptions();
    }
    if (streamingChatModel instanceof ChatModel) {
      return ((ChatModel) streamingChatModel).getOptions();
    }
    return null;
  }

  private static String extractModelName(Object model) {
    // Spring AI models may not always have a straightforward way to get model name
    // This is a fallback that can be overridden by providing explicit model name
    String className = model.getClass().getSimpleName();
    return className.toLowerCase().replace("chatmodel", "").replace("model", "");
  }

  private SpringAIProperties.Observability createDefaultObservabilityConfig() {
    SpringAIProperties.Observability config = new SpringAIProperties.Observability();
    config.setEnabled(true);
    config.setMetricsEnabled(true);
    config.setIncludeContent(false);
    return config;
  }

  private int extractTokenCount(ChatResponse chatResponse) {
    // Spring AI may include usage metadata in the response
    // This is a simplified implementation - actual token counts depend on provider
    try {
      if (chatResponse.getMetadata() != null && chatResponse.getMetadata().getUsage() != null) {
        return chatResponse.getMetadata().getUsage().getTotalTokens();
      }
    } catch (Exception e) {
      // Ignore errors in token extraction
    }
    return 0;
  }

  private int extractInputTokenCount(ChatResponse chatResponse) {
    try {
      if (chatResponse.getMetadata() != null && chatResponse.getMetadata().getUsage() != null) {
        return chatResponse.getMetadata().getUsage().getPromptTokens();
      }
    } catch (Exception e) {
      // Ignore errors in token extraction
    }
    return 0;
  }

  private int extractOutputTokenCount(ChatResponse chatResponse) {
    try {
      if (chatResponse.getMetadata() != null && chatResponse.getMetadata().getUsage() != null) {
        return chatResponse.getMetadata().getUsage().getCompletionTokens();
      }
    } catch (Exception e) {
      // Ignore errors in token extraction
    }
    return 0;
  }

  private String extractTextFromResponse(LlmResponse response) {
    if (response.content().isPresent() && response.content().get().parts().isPresent()) {
      return response.content().get().parts().get().stream()
          .filter(part -> !part.thought().orElse(false))
          .map(part -> part.text().orElse(""))
          .filter(text -> text != null && !text.isEmpty())
          .findFirst()
          .orElse("");
    }
    return "";
  }
}
