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

package com.google.adk.summarizer;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.joining;

import com.google.adk.JsonBaseModel;
import com.google.adk.agents.Role;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.EventCompaction;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.platform.UuidProvider;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Maybe;
import java.time.InstantSource;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** An LLM-based event summarizer for sliding window compaction. */
public final class LlmEventSummarizer implements BaseEventSummarizer {

  private static final Logger logger = LoggerFactory.getLogger(LlmEventSummarizer.class);

  // Compare values: knownEnum() also maps unknown reasons to FINISH_REASON_UNSPECIFIED.
  private static final ImmutableSet<FinishReason> COMPLETE_FINISH_REASONS =
      ImmutableSet.of(
          new FinishReason(FinishReason.Known.STOP),
          new FinishReason(FinishReason.Known.FINISH_REASON_UNSPECIFIED));

  private static final String DEFAULT_PROMPT_TEMPLATE =
      """
      The following is a conversation history between a user and an AI \
      agent. Please summarize the conversation, focusing on key \
      information and decisions made, as well as any unresolved \
      questions or tasks. The summary should be concise and capture the \
      essence of the interaction.

      {conversation_history}
      """;

  // Tool call arguments and responses can be large, such as search results. Cap how much of each
  // the prompt carries, so compaction does not inflate the context it exists to shrink.
  private static final int DEFAULT_MAX_TOOL_CONTENT_CHARS = 2000;

  private final BaseLlm baseLlm;
  private final String promptTemplate;
  private final InstantSource instantSource;
  private final UuidProvider uuidProvider;
  private final int maxToolContentChars;

  public LlmEventSummarizer(BaseLlm baseLlm) {
    this(baseLlm, DEFAULT_PROMPT_TEMPLATE);
  }

  /**
   * Creates a summarizer with the given prompt template; {@code null} selects the default template.
   */
  public LlmEventSummarizer(BaseLlm baseLlm, @Nullable String promptTemplate) {
    this(
        baseLlm,
        promptTemplate,
        InstantSource.system(),
        UuidProvider.SYSTEM,
        DEFAULT_MAX_TOOL_CONTENT_CHARS);
  }

  /**
   * Creates a summarizer that keeps at most {@code maxToolContentChars} code points of each tool
   * call's arguments and each tool response in the prompt (other constructors keep 2,000); a
   * negative value keeps them whole, and a {@code null} {@code promptTemplate} selects the default.
   * To also set the id and timestamp sources, use {@link #builder(BaseLlm)}.
   *
   * @throws IllegalArgumentException if {@code maxToolContentChars} is 0
   */
  public LlmEventSummarizer(
      BaseLlm baseLlm, @Nullable String promptTemplate, int maxToolContentChars) {
    this(baseLlm, promptTemplate, InstantSource.system(), UuidProvider.SYSTEM, maxToolContentChars);
  }

  /**
   * Creates a summarizer whose compaction events draw their id, invocation id, and timestamp from
   * the given sources. Passing {@code null} as {@code promptTemplate} selects the default template.
   * To also set the tool content limit, use {@link #builder(BaseLlm)}.
   */
  public LlmEventSummarizer(
      BaseLlm baseLlm,
      @Nullable String promptTemplate,
      InstantSource instantSource,
      UuidProvider uuidProvider) {
    this(baseLlm, promptTemplate, instantSource, uuidProvider, DEFAULT_MAX_TOOL_CONTENT_CHARS);
  }

  private LlmEventSummarizer(
      BaseLlm baseLlm,
      @Nullable String promptTemplate,
      InstantSource instantSource,
      UuidProvider uuidProvider,
      int maxToolContentChars) {
    checkToolContentLimit(maxToolContentChars);
    this.baseLlm = baseLlm;
    this.promptTemplate = promptTemplate != null ? promptTemplate : DEFAULT_PROMPT_TEMPLATE;
    this.instantSource = Objects.requireNonNull(instantSource, "instantSource cannot be null");
    this.uuidProvider = Objects.requireNonNull(uuidProvider, "uuidProvider cannot be null");
    this.maxToolContentChars = maxToolContentChars;
  }

  private static void checkToolContentLimit(int maxToolContentChars) {
    checkArgument(
        maxToolContentChars != 0,
        "maxToolContentChars must be positive, or negative to keep tool content whole");
  }

  /**
   * Returns a builder for a summarizer that calls {@code baseLlm}. Settings left unset keep the
   * defaults the constructors use.
   */
  public static Builder builder(BaseLlm baseLlm) {
    return new Builder(baseLlm);
  }

  /** Builder for {@link LlmEventSummarizer}. */
  public static final class Builder {
    private final BaseLlm baseLlm;
    private @Nullable String promptTemplate;
    private InstantSource instantSource = InstantSource.system();
    private UuidProvider uuidProvider = UuidProvider.SYSTEM;
    private int maxToolContentChars = DEFAULT_MAX_TOOL_CONTENT_CHARS;

    private Builder(BaseLlm baseLlm) {
      this.baseLlm = Objects.requireNonNull(baseLlm, "baseLlm cannot be null");
    }

    /** Sets the prompt template; {@code null}, the initial value, selects the built-in one. */
    @CanIgnoreReturnValue
    public Builder promptTemplate(@Nullable String promptTemplate) {
      this.promptTemplate = promptTemplate;
      return this;
    }

    /**
     * Sets the source of compaction event timestamps; defaults to {@link InstantSource#system()}.
     */
    @CanIgnoreReturnValue
    public Builder instantSource(InstantSource instantSource) {
      this.instantSource = Objects.requireNonNull(instantSource, "instantSource cannot be null");
      return this;
    }

    /**
     * Sets the source of compaction event ids and invocation ids; defaults to {@link
     * UuidProvider#SYSTEM}.
     */
    @CanIgnoreReturnValue
    public Builder uuidProvider(UuidProvider uuidProvider) {
      this.uuidProvider = Objects.requireNonNull(uuidProvider, "uuidProvider cannot be null");
      return this;
    }

    /**
     * Sets how many code points of each tool call's arguments and each tool response the prompt
     * keeps; a negative value keeps them whole. Defaults to 2,000.
     *
     * @throws IllegalArgumentException if {@code maxToolContentChars} is 0
     */
    @CanIgnoreReturnValue
    public Builder maxToolContentChars(int maxToolContentChars) {
      checkToolContentLimit(maxToolContentChars);
      this.maxToolContentChars = maxToolContentChars;
      return this;
    }

    /** Builds the summarizer. */
    public LlmEventSummarizer build() {
      return new LlmEventSummarizer(
          baseLlm, promptTemplate, instantSource, uuidProvider, maxToolContentChars);
    }
  }

  @Override
  public Maybe<Event> summarizeEvents(List<Event> events) {
    if (events.isEmpty()) {
      return Maybe.empty();
    }

    String conversationHistory = formatEventsForPrompt(events);
    String prompt = promptTemplate.replace("{conversation_history}", conversationHistory);

    LlmRequest llmRequest =
        LlmRequest.builder()
            .model(baseLlm.model())
            .contents(
                ImmutableList.of(
                    Content.builder()
                        .role(Role.USER)
                        .parts(ImmutableList.of(Part.fromText(prompt)))
                        .build()))
            .build();

    return baseLlm
        .generateContent(llmRequest, false)
        .firstElement()
        .filter(LlmEventSummarizer::isComplete)
        .flatMap(llmResponse ->
            Maybe.fromOptional(
                llmResponse
                    .content()
                    .filter(LlmEventSummarizer::isUsableSummary)
                    .map(content -> content.toBuilder().role("model").build())
                    .map(summaryContent ->
                        EventCompaction.builder()
                            .startTimestamp(events.get(0).timestamp())
                            .endTimestamp(events.get(events.size() - 1).timestamp())
                            .compactedContent(summaryContent)
                            .build())
                    .map(compaction ->
                        Event.builder()
                            .id(uuidProvider.newUuid())
                            .timestamp(instantSource.instant().toEpochMilli())
                            .author(Role.USER)
                            .actions(EventActions.builder().compaction(compaction).build())
                            .invocationId(uuidProvider.newUuid())
                            .build())));
  }

  /**
   * Rejects explicit failure reasons, while allowing custom models that omit the reason. A response
   * without content is rejected too. Logs why, never the model content.
   */
  private static boolean isComplete(LlmResponse response) {
    Optional<FinishReason> finishReason = response.finishReason();
    if (finishReason.isPresent() && !COMPLETE_FINISH_REASONS.contains(finishReason.get())) {
      logger.warn("Skipping compaction: summary finished with reason {}", finishReason.get());
      return false;
    }
    if (response.content().isEmpty()) {
      logger.warn("Skipping compaction: summary response has no content");
      return false;
    }
    return true;
  }

  private static boolean isUsableSummary(Content content) {
    if (!hasSummaryText(content)) {
      logger.warn("Skipping compaction: summary has no text");
      return false;
    }
    return true;
  }

  private static boolean hasSummaryText(Content content) {
    // An unusable summary must not hide the history it was meant to replace.
    return content.parts().orElse(ImmutableList.of()).stream()
        .anyMatch(part ->
            !part.thought().orElse(false)
                && part.text().filter(text -> !text.isBlank()).isPresent());
  }

  private String formatEventsForPrompt(List<Event> events) {
    return events.stream()
        .flatMap(
            event ->
                event.content().flatMap(Content::parts).stream()
                    .flatMap(List::stream)
                    .map(
                        part ->
                            formatPartForPrompt(
                                event.content().flatMap(Content::role).orElse(event.author()),
                                part))
                    .flatMap(Optional::stream))
        .collect(joining("\n"));
  }

  private String toJson(Object object) {
    try {
      return JsonBaseModel.getMapper().writeValueAsString(object);
    } catch (Exception e) {
      return String.valueOf(object);
    }
  }

  private Optional<String> formatPartForPrompt(String role, Part part) {
    return part.text()
        .filter(not(String::isEmpty))
        .map(t -> role + ": " + t)
        .or(() -> part.functionCall().map(f -> formatFunctionCallToString(role, f)))
        .or(() -> part.functionResponse().map(f -> formatFunctionResponseToString(role, f)));
  }

  private String formatFunctionCallToString(String role, FunctionCall f) {
    return String.format(
        "%s: [FUNCTION_CALL: %s(%s)]",
        role, f.name().orElse("unknown"), truncate(toJson(f.args().orElse(ImmutableMap.of()))));
  }

  private String formatFunctionResponseToString(String role, FunctionResponse f) {
    return String.format(
        "%s: [FUNCTION_RESPONSE: %s -> %s]",
        role, f.name().orElse("unknown"), truncate(toJson(f.response().orElse(ImmutableMap.of()))));
  }

  /** Caps {@code text} at the tool content limit, in code points, noting how many it drops. */
  private String truncate(String text) {
    if (maxToolContentChars < 0) {
      return text;
    }
    int length = text.codePointCount(0, text.length());
    if (length <= maxToolContentChars) {
      return text;
    }
    return text.substring(0, text.offsetByCodePoints(0, maxToolContentChars))
        + "... [truncated "
        + (length - maxToolContentChars)
        + " chars]";
  }
}
