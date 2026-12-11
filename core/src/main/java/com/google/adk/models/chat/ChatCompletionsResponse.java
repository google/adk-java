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

package com.google.adk.models.chat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.LlmResponse;
import com.google.adk.models.StreamingResponseAggregator;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FinishReason.Known;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Data Transfer Objects for Chat Completion and Chat Completion Chunk API responses.
 *
 * <p>See https://developers.openai.com/api/reference/resources/chat
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class ChatCompletionsResponse {

  private ChatCompletionsResponse() {}

  static @Nullable FinishReason mapFinishReason(@Nullable String reason) {
    if (reason == null) {
      return null;
    }
    return switch (reason) {
      case "stop", "tool_calls" -> new FinishReason(Known.STOP.toString());
      case "length" -> new FinishReason(Known.MAX_TOKENS.toString());
      case "content_filter" -> new FinishReason(Known.SAFETY.toString());
      default -> new FinishReason(Known.OTHER.toString());
    };
  }

  static @Nullable GenerateContentResponseUsageMetadata mapUsage(@Nullable Usage usage) {
    if (usage == null) {
      return null;
    }
    GenerateContentResponseUsageMetadata.Builder builder =
        GenerateContentResponseUsageMetadata.builder();
    if (usage.promptTokens != null) {
      builder.promptTokenCount(usage.promptTokens);
    }
    if (usage.completionTokens != null) {
      builder.candidatesTokenCount(usage.completionTokens);
    }
    if (usage.totalTokens != null) {
      builder.totalTokenCount(usage.totalTokens);
    }
    if (usage.thoughtsTokenCount != null) {
      builder.thoughtsTokenCount(usage.thoughtsTokenCount);
    } else if (usage.completionTokensDetails != null
        && usage.completionTokensDetails.reasoningTokens != null) {
      builder.thoughtsTokenCount(usage.completionTokensDetails.reasoningTokens);
    }
    if (usage.promptTokensDetails != null && usage.promptTokensDetails.cachedTokens != null) {
      builder.cachedContentTokenCount(usage.promptTokensDetails.cachedTokens);
    }
    return builder.build();
  }

  /**
   * Maps the chat role string to the model role string.
   *
   * @param role the chat role string, or {@code null}.
   * @return the model role string, or the input role if it doesn't match the assistant role.
   */
  static @Nullable String mapRole(@Nullable String role) {
    if (role == null) {
      return null;
    }
    return role.equals(ChatCompletionsCommon.ROLE_ASSISTANT)
        ? ChatCompletionsCommon.ROLE_MODEL
        : role;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class ChatCompletion {
    /** See class definition for more details. */
    public String id;

    /** See class definition for more details. */
    public List<Choice> choices;

    /** See class definition for more details. */
    public Long created;

    /** See class definition for more details. */
    public String model;

    /** See class definition for more details. */
    public String object;

    /** See class definition for more details. */
    @JsonProperty("service_tier")
    public String serviceTier;

    /** Deprecated. See class definition for more details. */
    @JsonProperty("system_fingerprint")
    public String systemFingerprint;

    /** See class definition for more details. */
    public Usage usage;

    /**
     * Converts this chat completion to a {@link LlmResponse}.
     *
     * @return the {@link LlmResponse} object.
     */
    public LlmResponse toLlmResponse() {
      Choice choice = (choices != null && !choices.isEmpty()) ? choices.get(0) : null;
      Content content = mapChoiceToContent(choice);

      LlmResponse.Builder builder = LlmResponse.builder().content(content);

      if (choice != null) {
        builder.finishReason(mapFinishReason(choice.finishReason));
      }

      if (model != null) {
        builder.modelVersion(model);
      }

      if (usage != null) {
        builder.usageMetadata(mapUsage(usage));
      }

      ImmutableList<CustomMetadata> customMetadataList = buildCustomMetadata();
      return builder.customMetadata(customMetadataList).build();
    }

    /**
     * Maps the chosen completion to a {@link Content} object.
     *
     * @param choice the completion choice to map, or {@code null}.
     * @return the {@link Content} object, which will be empty if the choice or its message is null.
     */
    private Content mapChoiceToContent(@Nullable Choice choice) {
      Content.Builder contentBuilder = Content.builder();
      if (choice != null && choice.message != null) {
        contentBuilder.role(mapRole(choice.message.role)).parts(mapMessageToParts(choice.message));
      }
      return contentBuilder.build();
    }

    private ImmutableList<Part> mapMessageToParts(Message message) {
      ImmutableList.Builder<Part> parts = ImmutableList.builder();
      if (message.content != null) {
        parts.add(Part.fromText(message.content));
      }
      if (message.refusal != null) {
        parts.add(Part.fromText(ChatCompletionsCommon.REFUSAL_PREFIX + message.refusal));
      }
      if (message.toolCalls != null) {
        parts.addAll(mapToolCallsToParts(message.toolCalls));
      }
      return parts.build();
    }

    /**
     * Maps a list of tool calls to a list of {@link Part} objects.
     *
     * @param toolCalls the list of tool calls to map (non-null).
     * @return a list of parts containing converted tool calls.
     */
    private ImmutableList<Part> mapToolCallsToParts(
        List<ChatCompletionsCommon.ToolCall> toolCalls) {

      ImmutableList.Builder<Part> parts = ImmutableList.builder();
      for (ChatCompletionsCommon.ToolCall toolCall : toolCalls) {
        Part part = toolCall.toPart();
        if (part != null) {
          parts.add(part);
        }
      }
      return parts.build();
    }

    /**
     * Builds the list of custom metadata from the chat completion fields.
     *
     * @return a list of {@link CustomMetadata}, which will be empty if no relevant fields are set.
     */
    private ImmutableList<CustomMetadata> buildCustomMetadata() {
      ImmutableList.Builder<CustomMetadata> customMetadataList = ImmutableList.builder();
      if (id != null) {
        customMetadataList.add(
            CustomMetadata.builder()
                .key(ChatCompletionsCommon.METADATA_KEY_ID)
                .stringValue(id)
                .build());
      }
      if (created != null) {
        customMetadataList.add(
            CustomMetadata.builder()
                .key(ChatCompletionsCommon.METADATA_KEY_CREATED)
                .stringValue(created.toString())
                .build());
      }
      if (object != null) {
        customMetadataList.add(
            CustomMetadata.builder()
                .key(ChatCompletionsCommon.METADATA_KEY_OBJECT)
                .stringValue(object)
                .build());
      }
      if (systemFingerprint != null) {
        customMetadataList.add(
            CustomMetadata.builder()
                .key(ChatCompletionsCommon.METADATA_KEY_SYSTEM_FINGERPRINT)
                .stringValue(systemFingerprint)
                .build());
      }
      if (serviceTier != null) {
        customMetadataList.add(
            CustomMetadata.builder()
                .key(ChatCompletionsCommon.METADATA_KEY_SERVICE_TIER)
                .stringValue(serviceTier)
                .build());
      }
      return customMetadataList.build();
    }
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion%20%3E%20(schema)%20%3E%20(property)%20choices
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class Choice {
    /** See class definition for more details. */
    @JsonProperty("finish_reason")
    public String finishReason;

    /** See class definition for more details. */
    public Integer index;

    /** See class definition for more details. */
    public Logprobs logprobs;

    /** See class definition for more details. */
    public Message message;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_chunk%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class ChatCompletionChunk {
    /** See class definition for more details. */
    public String id;

    /** See class definition for more details. */
    public List<ChunkChoice> choices;

    /** See class definition for more details. */
    public Long created;

    /** See class definition for more details. */
    public String model;

    /** See class definition for more details. */
    public String object;

    /** See class definition for more details. */
    @JsonProperty("service_tier")
    public String serviceTier;

    /** Deprecated. See class definition for more details. */
    @JsonProperty("system_fingerprint")
    public String systemFingerprint;

    /** See class definition for more details. */
    public Usage usage;
  }

  /**
   * Used for streaming responses. See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_chunk%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class ChunkChoice {
    /** See class definition for more details. */
    @JsonProperty("finish_reason")
    public String finishReason;

    /** See class definition for more details. */
    public Integer index;

    /** See class definition for more details. */
    public Logprobs logprobs;

    /** See class definition for more details. */
    public Message delta;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_message%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class Message {
    /** See class definition for more details. */
    public String content;

    /** See class definition for more details. */
    public String refusal;

    /** See class definition for more details. */
    public String role;

    /** See class definition for more details. */
    @JsonProperty("tool_calls")
    public List<ChatCompletionsCommon.ToolCall> toolCalls;

    /** Deprecated. Use tool_calls instead. See class definition for more details. */
    @JsonProperty("function_call")
    public ChatCompletionsCommon.Function functionCall;

    /** See class definition for more details. */
    public List<Annotation> annotations;

    /** See class definition for more details. */
    public Audio audio;

    /**
     * Message-level additional parameters used by some providers. For example, Google Gemini's
     * OpenAI-compatible {@code /chat/completions} endpoint emits {@code
     * extra_content.google.thought_signature} on the assistant message (separately from any
     * tool_call signatures) when the response is plain text; the signature must be echoed back on
     * subsequent turns or Gemini may retry or loop.
     */
    @JsonProperty("extra_content")
    public Map<String, Object> extraContent;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_logprobs%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class Logprobs {
    /** See class definition for more details. */
    public List<TokenLogprob> content;

    /** See class definition for more details. */
    public List<TokenLogprob> refusal;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_token_logprob%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  @JsonInclude(JsonInclude.Include.NON_NULL)
  static class TokenLogprob {
    /** See class definition for more details. */
    public String token;

    /** See class definition for more details. */
    public List<Integer> bytes;

    /** See class definition for more details. */
    public Double logprob;

    /** See class definition for more details. */
    @JsonProperty("top_logprobs")
    public List<TokenLogprob> topLogprobs;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/completions#(resource)%20completions%20%3E%20(model)%20completion_usage%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class Usage {
    /** See class definition for more details. */
    @JsonProperty("completion_tokens")
    public Integer completionTokens;

    /** See class definition for more details. */
    @JsonProperty("prompt_tokens")
    public Integer promptTokens;

    /** See class definition for more details. */
    @JsonProperty("total_tokens")
    public Integer totalTokens;

    /** See class definition for more details. */
    @JsonProperty("thoughts_token_count")
    public Integer thoughtsTokenCount;

    /** See class definition for more details. */
    @JsonProperty("completion_tokens_details")
    public CompletionTokensDetails completionTokensDetails;

    /** See class definition for more details. */
    @JsonProperty("prompt_tokens_details")
    public PromptTokensDetails promptTokensDetails;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/completions#(resource)%20completions%20%3E%20(model)%20completion_usage%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class CompletionTokensDetails {
    /** See class definition for more details. */
    @JsonProperty("accepted_prediction_tokens")
    public Integer acceptedPredictionTokens;

    /** See class definition for more details. */
    @JsonProperty("audio_tokens")
    public Integer audioTokens;

    /** See class definition for more details. */
    @JsonProperty("reasoning_tokens")
    public Integer reasoningTokens;

    /** See class definition for more details. */
    @JsonProperty("rejected_prediction_tokens")
    public Integer rejectedPredictionTokens;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/completions#(resource)%20completions%20%3E%20(model)%20completion_usage%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class PromptTokensDetails {
    /** See class definition for more details. */
    @JsonProperty("audio_tokens")
    public Integer audioTokens;

    /** See class definition for more details. */
    @JsonProperty("cached_tokens")
    public Integer cachedTokens;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_message%20%3E%20(schema)%20%3E%20(property)%20annotations
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class Annotation {
    /** See class definition for more details. */
    public String type;

    /** See class definition for more details. */
    @JsonProperty("url_citation")
    public UrlCitation urlCitation;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_message%20%3E%20(schema)%20%3E%20(property)%20annotations%20%3E%20(items)%20%3E%20(property)%20url_citation
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class UrlCitation {
    /** See class definition for more details. */
    @JsonProperty("end_index")
    public Integer endIndex;

    /** See class definition for more details. */
    @JsonProperty("start_index")
    public Integer startIndex;

    /** See class definition for more details. */
    public String title;

    /** See class definition for more details. */
    public String url;
  }

  /**
   * See
   * https://developers.openai.com/api/reference/resources/chat#(resource)%20chat.completions%20%3E%20(model)%20chat_completion_audio%20%3E%20(schema)
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  static class Audio {
    /** See class definition for more details. */
    public String id;

    /** See class definition for more details. */
    public String data;

    /** See class definition for more details. */
    @JsonProperty("expires_at")
    public Long expiresAt;

    /** See class definition for more details. */
    public String transcript;
  }

  /** Accumulates chunks into a final response. */
  static class ChatCompletionChunkCollection {
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final Logger logger =
        LoggerFactory.getLogger(ChatCompletionChunkCollection.class);

    // Keeps every call: calls are keyed by index, so two calls sharing an ID are two calls.
    private final StreamingResponseAggregator aggregator =
        StreamingResponseAggregator.keepingRepeatedModelIds();
    // Whether text or a refusal came, so a later refusal starts on a new line.
    private boolean hasText;
    private final Map<Integer, Part> toolCallParts = new TreeMap<>();
    private final Map<Integer, StringBuilder> toolCallArgsAccumulator = new HashMap<>();
    private boolean toolCallsFlushed;
    // The IDs the model sent; any other call ID in the final is the aggregator's.
    private final Set<String> modelCallIds = new HashSet<>();
    private String role = "";
    private String model = "";
    private Usage usage;
    private final Map<String, String> customMetadataMap = new HashMap<>();

    /**
     * Base64-encoded thought_signature attached at the message level for the assistant text
     * response, captured from any chunk that carries {@code
     * delta.extra_content.google.thought_signature}. Gemini's OpenAI-compatible endpoint emits this
     * on a dedicated chunk (alongside finish_reason=stop) for plain-text turns; if not
     * round-tripped, Gemini may retry or loop on subsequent turns.
     */
    private byte[] accumulatedTextThoughtSignature;

    private ImmutableList<CustomMetadata> getCustomMetadataList() {
      ImmutableList.Builder<CustomMetadata> list = ImmutableList.builder();
      for (Entry<String, String> entry : customMetadataMap.entrySet()) {
        list.add(
            CustomMetadata.builder().key(entry.getKey()).stringValue(entry.getValue()).build());
      }
      return list.build();
    }

    /**
     * Processes a single chunk of a chat completion response.
     *
     * @param chunk the chunk to process, or {@code null}.
     * @return the partial responses for this chunk; the final response comes from {@link #finish}.
     */
    public ImmutableList<LlmResponse> processChunk(ChatCompletionChunk chunk) {
      if (chunk == null) {
        return ImmutableList.of();
      }

      updateState(chunk);

      ImmutableList.Builder<LlmResponse> responses = ImmutableList.builder();
      if (chunk.choices == null || chunk.choices.isEmpty()) {
        addGenericResponseIfSet(responses);
        accumulate(ImmutableList.of(), null);
        return responses.build();
      }

      // The ADK only supports n=1 choices. If more than 1 choice is returned, all choices
      // after the first will be dropped.
      if (chunk.choices.size() > 1) {
        logger.error(
            "Multiple choices found in streaming response but only the first one will be used.");
      }
      ChunkChoice choice = chunk.choices.get(0);

      // The aggregator gets the appended text, which joins a refusal to earlier text with "\n".
      StringBuilder appendedText = new StringBuilder();
      ImmutableList<Part> chunkParts = mapDeltaToParts(choice, appendedText);
      if (!chunkParts.isEmpty()) {
        responses.add(buildPartialResponse(chunkParts));
      }
      accumulate(
          appendedText.isEmpty()
              ? ImmutableList.of()
              : ImmutableList.of(Part.fromText(appendedText.toString())),
          null);

      if (choice.finishReason != null && !choice.finishReason.isEmpty()) {
        flushToolCalls(ChatCompletionsResponse.mapFinishReason(choice.finishReason));
      }

      return responses.build();
    }

    /**
     * Returns the final response of the stream: the accumulated text and tool calls with the latest
     * usage and finish reason, or empty if the stream brought none of these. Tool calls run only
     * after a finish reason, as in ADK Python's ApigeeLlm; unlike ApigeeLlm, a stream cut off
     * before one still ends with its text and usage.
     */
    Optional<LlmResponse> finish() {
      return aggregator
          .aggregate()
          // Nothing to report: the runner would save an empty final as an empty model event.
          .filter(aggregated ->
              aggregated.content().isPresent()
                  || aggregated.finishReason().isPresent()
                  || aggregated.usageMetadata().isPresent())
          .map(this::toFinalResponse);
    }

    /** Passes the chunk's state, with {@code parts} as its content, to the aggregator. */
    private void accumulate(List<Part> parts, @Nullable FinishReason finishReason) {
      LlmResponse.Builder response =
          LlmResponse.builder()
              .modelVersion(this.model)
              .usageMetadata(mapUsage(this.usage))
              .customMetadata(getCustomMetadataList());
      if (!parts.isEmpty()) {
        response.content(Content.builder().role("model").parts(parts).build());
      }
      if (finishReason != null) {
        response.finishReason(finishReason);
      }
      var unused = aggregator.processResponse(response.build());
    }

    /**
     * Passes the tool calls, at the first finish reason only, and {@code finishReason} to the
     * aggregator.
     */
    private void flushToolCalls(@Nullable FinishReason finishReason) {
      List<Part> parts = toolCallsFlushed ? ImmutableList.of() : getFinalToolCallParts();
      toolCallsFlushed = true;
      parts.forEach(part ->
          part.functionCall()
              .flatMap(FunctionCall::id)
              .filter(id -> !id.isEmpty())
              .ifPresent(modelCallIds::add));
      accumulate(parts, finishReason);
    }

    private LlmResponse toFinalResponse(LlmResponse aggregated) {
      // Mutable, like the aggregator's own parts: callbacks may edit them.
      List<Part> parts = new ArrayList<>();
      aggregated
          .content()
          .flatMap(Content::parts)
          .orElse(ImmutableList.of())
          .forEach(part ->
              parts.add(withoutClientCallId(withMessageSignature(withoutThoughtFalse(part)))));
      // Kept even without parts: BaseLlmFlow drops a final without content, and its usage too.
      return aggregated.toBuilder()
          .content(Content.builder().role("model").parts(parts).build())
          // The aggregator makes a finish reason other than STOP an error code; as in ADK Python's
          // ApigeeLlm, Chat Completions keeps it a finish reason only.
          .errorCode(null)
          .build();
    }

    // As in ADK Python, plain text carries no thought flag; the aggregator sets it to false.
    private static Part withoutThoughtFalse(Part part) {
      return part.thought().equals(Optional.of(false))
          ? part.toBuilder().clearThought().build()
          : part;
    }

    // Partials carry no calls, so a call the model sent without an ID needs none until the runner
    // names it from its UuidProvider; the aggregator's ID would ignore that provider.
    private Part withoutClientCallId(Part part) {
      return part.functionCall()
          .filter(fc -> fc.id().filter(id -> !modelCallIds.contains(id)).isPresent())
          .map(fc -> part.toBuilder().functionCall(fc.toBuilder().clearId().build()).build())
          .orElse(part);
    }

    /** Puts the message-level signature on text, which Gemini may send in a text-less chunk. */
    private Part withMessageSignature(Part part) {
      if (accumulatedTextThoughtSignature == null
          || part.text().isEmpty()
          || part.thoughtSignature().isPresent()) {
        return part;
      }
      return part.toBuilder().thoughtSignature(accumulatedTextThoughtSignature).build();
    }

    /**
     * Updates the internal state (model, usage, metadata) from the chunk.
     *
     * @param chunk the chunk to read from.
     */
    private void updateState(ChatCompletionChunk chunk) {
      if (chunk.model != null) {
        this.model = chunk.model;
      }
      if (chunk.usage != null) {
        this.usage = chunk.usage;
      }

      if (chunk.id != null) {
        customMetadataMap.put(ChatCompletionsCommon.METADATA_KEY_ID, chunk.id);
      }
      if (chunk.created != null) {
        customMetadataMap.put(ChatCompletionsCommon.METADATA_KEY_CREATED, chunk.created.toString());
      }
      if (chunk.object != null) {
        customMetadataMap.put(ChatCompletionsCommon.METADATA_KEY_OBJECT, chunk.object);
      }
      if (chunk.systemFingerprint != null) {
        customMetadataMap.put(
            ChatCompletionsCommon.METADATA_KEY_SYSTEM_FINGERPRINT, chunk.systemFingerprint);
      }
      if (chunk.serviceTier != null) {
        customMetadataMap.put(ChatCompletionsCommon.METADATA_KEY_SERVICE_TIER, chunk.serviceTier);
      }
    }

    /**
     * Adds a generic response to the list if usage or metadata is set but choices are empty.
     *
     * @param responses the list to add to.
     */
    private void addGenericResponseIfSet(ImmutableList.Builder<LlmResponse> responses) {
      if (this.usage != null || !customMetadataMap.isEmpty()) {
        responses.add(
            LlmResponse.builder()
                .partial(true)
                .modelVersion(this.model)
                .usageMetadata(mapUsage(this.usage))
                .customMetadata(getCustomMetadataList())
                .build());
      }
    }

    /**
     * Maps the choice's delta to a list of parts and updates state.
     *
     * @param choice the choice to map.
     * @param appendedText receives the chunk's text and refusal, as the final response joins them.
     * @return a list of {@link Part}s for this chunk.
     */
    private ImmutableList<Part> mapDeltaToParts(ChunkChoice choice, StringBuilder appendedText) {
      ImmutableList.Builder<Part> chunkParts = ImmutableList.builder();
      if (choice.delta != null) {
        updateRole(choice.delta.role);
        captureMessageThoughtSignature(choice.delta.extraContent);
        appendContent(choice.delta.content, chunkParts, appendedText);
        appendRefusal(choice.delta.refusal, chunkParts, appendedText);
        accumulateToolCalls(choice.delta.toolCalls);
      }
      return chunkParts.build();
    }

    /**
     * Reads the message-level {@code extra_content.google.thought_signature} (if present) from a
     * streaming delta and stores it for later attachment to the accumulated text Part. Gemini's
     * OpenAI-compatible endpoint emits this signature on a final chunk that may carry no other
     * content; without round-tripping it on the next turn, Gemini may retry the response.
     */
    private void captureMessageThoughtSignature(@Nullable Map<String, Object> extraContent) {
      if (extraContent == null || !extraContent.containsKey("google")) {
        return;
      }
      Object googleObj = extraContent.get("google");
      if (!(googleObj instanceof Map<?, ?> googleMap)) {
        return;
      }
      Object sigObj = googleMap.get("thought_signature");
      if (sigObj instanceof String sig) {
        accumulatedTextThoughtSignature = Base64.getDecoder().decode(sig);
      }
    }

    /**
     * Updates the accumulated role if the delta contains a valid role.
     *
     * @param deltaRole the role string from the delta, or {@code null}.
     */
    private void updateRole(@Nullable String deltaRole) {
      if (deltaRole != null && !deltaRole.isEmpty()) {
        String mapped = ChatCompletionsResponse.mapRole(deltaRole);
        if (mapped != null) {
          this.role = mapped;
        }
      }
    }

    /**
     * Adds content to the chunk parts and to the chunk's appended text.
     *
     * @param content the content string, or {@code null}.
     * @param chunkParts the list of parts for this chunk.
     * @param appendedText the chunk's text for the final response.
     */
    private void appendContent(
        @Nullable String content,
        ImmutableList.Builder<Part> chunkParts,
        StringBuilder appendedText) {
      if (content != null && !content.isEmpty()) {
        hasText = true;
        appendedText.append(content);
        chunkParts.add(Part.fromText(content));
      }
    }

    /**
     * Adds a refusal to the chunk parts and to the chunk's appended text, after a newline if text
     * came before it.
     *
     * @param refusal the refusal string, or {@code null}.
     * @param chunkParts the list of parts for this chunk.
     * @param appendedText the chunk's text for the final response.
     */
    private void appendRefusal(
        @Nullable String refusal,
        ImmutableList.Builder<Part> chunkParts,
        StringBuilder appendedText) {
      if (refusal != null && !refusal.isEmpty()) {
        if (hasText) {
          appendedText.append("\n");
        }
        hasText = true;
        appendedText.append(refusal);
        chunkParts.add(Part.fromText(refusal));
      }
    }

    /**
     * Accumulates streaming tool calls across multiple chunks. To prevent downstream flows from
     * dispatching the same tool multiple times, partial tool calls are NOT emitted. The
     * fully-accumulated tool call reaches only the final response, at the first finish reason
     * ({@link #flushToolCalls}).
     *
     * @param toolCalls the list of tool calls, or {@code null}.
     */
    private void accumulateToolCalls(@Nullable List<ChatCompletionsCommon.ToolCall> toolCalls) {
      if (toolCalls != null) {
        for (ChatCompletionsCommon.ToolCall toolCall : toolCalls) {
          upsertToolCall(toolCall);
        }
      }
    }

    /**
     * Builds a partial {@link LlmResponse} for the current chunk parts.
     *
     * @param chunkParts the parts for this chunk.
     * @return the partial response.
     */
    private LlmResponse buildPartialResponse(List<Part> chunkParts) {
      return LlmResponse.builder()
          .partial(true)
          .content(Content.builder().role(this.role).parts(chunkParts).build())
          .modelVersion(this.model)
          .usageMetadata(mapUsage(this.usage))
          .customMetadata(getCustomMetadataList())
          .build();
    }

    /**
     * Returns the accumulated tool_call Parts, which {@link #flushToolCalls} passes to the
     * aggregator after the text.
     *
     * <p>If a server emits non-contiguous tool_call indices (e.g. keys 0 and 2 but not 1), the
     * present keys are iterated in sorted order and squashed into dense list positions (0 and 1) in
     * the returned list.
     *
     * <p>Tool-call Parts carry their own per-tool-call thought_signature (attached via {@link
     * ChatCompletionsCommon.ToolCall#applyThoughtSignature}). If a Part lacks one, the
     * message-level {@code accumulatedTextThoughtSignature} (if any) is backfilled so the assistant
     * turn round-trips with a signature. An existing per-tool-call signature is never overwritten.
     */
    private ImmutableList<Part> getFinalToolCallParts() {
      ImmutableList.Builder<Part> parts = ImmutableList.builder();
      ImmutableList<Integer> sortedKeys = ImmutableList.sortedCopyOf(toolCallParts.keySet());
      for (int index : sortedKeys) {
        Part part = toolCallParts.get(index);
        if (part != null && part.functionCall().isPresent()) {
          FunctionCall fc = part.functionCall().get();
          StringBuilder argsSb = toolCallArgsAccumulator.get(index);
          if (argsSb != null && argsSb.length() > 0) {
            try {
              Map<String, Object> args =
                  ChatCompletionsCommon.parseToolCallArguments(argsSb.toString(), objectMapper);
              fc = fc.toBuilder().args(args).build();
              part = part.toBuilder().functionCall(fc).build();
            } catch (JsonProcessingException unused) {
              // Names the tool only: the arguments are model output.
              throw new IllegalArgumentException(
                  "Failed to parse the streamed arguments of tool call "
                      + fc.name().filter(name -> !name.isEmpty()).orElse("<unnamed>"));
            }
          }
        }
        if (part != null
            && accumulatedTextThoughtSignature != null
            && part.thoughtSignature().isEmpty()) {
          part = part.toBuilder().thoughtSignature(accumulatedTextThoughtSignature).build();
        }
        parts.add(part);
      }
      return parts.build();
    }

    /**
     * Upserts a tool call from a chunk into the accumulated state. Partial tool calls are NOT
     * emitted per chunk (see {@link #accumulateToolCalls} for the rationale -- the
     * fully-accumulated tool call reaches only the final response, from {@link #finish}).
     *
     * @param toolCall the tool call from the chunk.
     */
    private void upsertToolCall(ChatCompletionsCommon.ToolCall toolCall) {
      int index = toolCall.index != null ? toolCall.index : toolCallParts.size();

      initializeToolCallState(index);
      updateAccumulatedToolCall(index, toolCall);
    }

    /**
     * Initializes the state for a new tool call index if it doesn't exist.
     *
     * @param index the index of the tool call.
     */
    private void initializeToolCallState(int index) {
      if (!toolCallParts.containsKey(index)) {
        toolCallParts.put(
            index, Part.builder().functionCall(FunctionCall.builder().build()).build());
        toolCallArgsAccumulator.put(index, new StringBuilder());
      }
    }

    /**
     * Updates the accumulated tool call state with data from the chunk.
     *
     * @param index the index of the tool call.
     * @param toolCall the tool call from the chunk.
     */
    private void updateAccumulatedToolCall(int index, ChatCompletionsCommon.ToolCall toolCall) {
      Part part = toolCallParts.get(index);
      FunctionCall.Builder fcBuilder =
          part.functionCall().isPresent()
              ? part.functionCall().get().toBuilder()
              : FunctionCall.builder();

      if (toolCall.id != null) {
        fcBuilder.id(toolCall.id);
      }

      appendFunctionDetails(fcBuilder, toolCall.function, index);

      part = toolCall.applyThoughtSignature(part);
      Part updatedPart = part.toBuilder().functionCall(fcBuilder.build()).build();
      toolCallParts.put(index, updatedPart);
    }

    private void appendFunctionDetails(
        FunctionCall.Builder fcBuilder, ChatCompletionsCommon.Function function, int index) {
      if (function == null) {
        return;
      }
      if (function.name != null) {
        fcBuilder.name(function.name);
      }
      if (function.arguments != null) {
        toolCallArgsAccumulator.get(index).append(function.arguments);
      }
    }
  }
}
