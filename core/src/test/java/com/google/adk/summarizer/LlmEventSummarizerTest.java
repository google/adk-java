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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

@RunWith(JUnit4.class)
public class LlmEventSummarizerTest {

  @Rule public final MockitoRule mockito = MockitoJUnit.rule();
  @Mock private BaseLlm mockLlm;
  private LlmEventSummarizer summarizer;
  @Captor private ArgumentCaptor<LlmRequest> llmRequestCaptor;

  private static final String DEFAULT_PROMPT_TEMPLATE =
      """
      The following is a conversation history between a user and an AI \
      agent. Please summarize the conversation, focusing on key \
      information and decisions made, as well as any unresolved \
      questions or tasks. The summary should be concise and capture the \
      essence of the interaction.

      {conversation_history}
      """;

  private static final String UUID_PATTERN =
      "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$";

  @Before
  public void setUp() {
    summarizer = new LlmEventSummarizer(mockLlm);
    when(mockLlm.model()).thenReturn("test-model");
  }

  @Test
  public void summarizeEvents_success() {
    ImmutableList<Event> events =
        ImmutableList.of(createEvent(1L, "Hello", "user"), createEvent(2L, "Hi there!", "model"));
    String expectedConversationHistory = "user: Hello\nmodel: Hi there!";
    String expectedPrompt =
        DEFAULT_PROMPT_TEMPLATE.replace("{conversation_history}", expectedConversationHistory);
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();

    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    Event compactedEvent = summarizer.summarizeEvents(events).blockingGet();

    assertThat(compactedEvent).isNotNull();
    assertThat(
            compactedEvent
                .actions()
                .compaction()
                .get()
                .compactedContent()
                .parts()
                .get()
                .get(0)
                .text())
        .hasValue("Summary");
    assertThat(compactedEvent.id()).isNotNull();
    assertThat(compactedEvent.id()).isNotEmpty();
    assertThat(compactedEvent.author()).isEqualTo("user");
    assertThat(compactedEvent.actions()).isNotNull();
    assertThat(compactedEvent.actions().compaction()).isPresent();
    assertThat(compactedEvent.actions().compaction().get().startTimestamp()).isEqualTo(1L);
    assertThat(compactedEvent.actions().compaction().get().endTimestamp()).isEqualTo(2L);

    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    LlmRequest llmRequest = llmRequestCaptor.getValue();
    assertThat(llmRequest).isNotNull();
    assertThat(llmRequest.model()).hasValue("test-model");
    assertThat(llmRequest.contents().get(0).role()).hasValue("user");
    assertThat(llmRequest.contents().get(0).parts().get().get(0).text()).hasValue(expectedPrompt);
  }

  @Test
  public void summarizeEvents_usesInjectedProviders() {
    AtomicInteger counter = new AtomicInteger();
    LlmEventSummarizer providerSummarizer =
        new LlmEventSummarizer(
            mockLlm,
            /* promptTemplate= */ null,
            () -> Instant.ofEpochMilli(1234L),
            () -> String.format("uuid-%04d", counter.getAndIncrement()));
    ImmutableList<Event> events =
        ImmutableList.of(createEvent(1L, "Hello", "user"), createEvent(2L, "Hi there!", "model"));
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();
    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    Event compactedEvent = providerSummarizer.summarizeEvents(events).blockingGet();

    // The event id is drawn before the invocation id.
    assertThat(compactedEvent.id()).isEqualTo("uuid-0000");
    assertThat(compactedEvent.invocationId()).isEqualTo("uuid-0001");
    assertThat(compactedEvent.timestamp()).isEqualTo(1234L);
    // A null prompt template selects the default one.
    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    assertThat(llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text())
        .hasValue(
            DEFAULT_PROMPT_TEMPLATE.replace(
                "{conversation_history}", "user: Hello\nmodel: Hi there!"));
  }

  @Test
  public void summarizeEvents_emptyLlmResponse() {
    ImmutableList<Event> events = ImmutableList.of(createEvent(1L, "Hello", "user"));
    LlmResponse mockLlmResponse = LlmResponse.builder().build(); // No content

    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    summarizer.summarizeEvents(events).test().assertNoValues();
  }

  @Test
  public void summarizeEvents_emptyInput() {
    summarizer.summarizeEvents(ImmutableList.of()).test().assertNoValues();
    verifyNoInteractions(mockLlm);
  }

  @Test
  public void summarizeEvents_formatsEventsForPromptCorrectly() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createEvent(1L, "User says...", "user"),
            createEvent(2L, "Model replies...", "model"),
            createEvent(3L, "Another user input", "user"),
            createEvent(4L, "More model text", "model"),
            // Event with no content
            Event.builder().timestamp(5L).author("user").invocationId("id1").build(),
            // Event with empty content part
            Event.builder()
                .timestamp(6L)
                .author("model")
                .content(Content.builder().parts(ImmutableList.of(Part.fromText(""))).build())
                .invocationId("id2")
                .build(),
            // Event with function call
            createFunctionCallEvent(7L, "id3", "tool", ImmutableMap.of("key", "value")),
            // Event with function response
            createFunctionResponseEvent(8L, "id4", "tool", ImmutableMap.of("status", "ok")),
            // Event with function call (add)
            createFunctionCallEvent(9L, "id5", "add", ImmutableMap.of("a", 20, "b", 22)),
            // Event with primitive function response
            createFunctionResponseEvent(10L, "id6", "add", ImmutableMap.of("result", 42)));

    String expectedFormattedHistory =
        """
        user: User says...
        model: Model replies...
        user: Another user input
        model: More model text
        model: [FUNCTION_CALL: tool({"key":"value"})]
        model: [FUNCTION_RESPONSE: tool -> {"status":"ok"}]
        model: [FUNCTION_CALL: add({"a":20,"b":22})]
        model: [FUNCTION_RESPONSE: add -> {"result":42}]\
        """;
    String expectedPrompt =
        DEFAULT_PROMPT_TEMPLATE.replace("{conversation_history}", expectedFormattedHistory);

    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();

    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    var unused = summarizer.summarizeEvents(events).blockingGet();

    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    LlmRequest llmRequest = llmRequestCaptor.getValue();
    assertThat(llmRequest.contents().get(0).parts().get().get(0).text()).hasValue(expectedPrompt);
  }

  @Test
  public void summarizeEvents_customToolContentLimit_capsAtThatLimit() {
    LlmEventSummarizer summarizer =
        LlmEventSummarizer.builder(mockLlm).maxToolContentChars(4000).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            createFunctionCallEvent(1L, "id1", "search", ImmutableMap.of("q", "x".repeat(4000))));
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();
    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    var unused = summarizer.summarizeEvents(events).blockingGet();

    // The JSON is 4,008 code points long: its first 4,000 are kept.
    String expectedHistory =
        "model: [FUNCTION_CALL: search({\"q\":\"" + "x".repeat(3994) + "... [truncated 8 chars])]";
    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    assertThat(llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text())
        .hasValue(DEFAULT_PROMPT_TEMPLATE.replace("{conversation_history}", expectedHistory));
  }

  @Test
  public void summarizeEvents_negativeToolContentLimit_keepsToolContentWhole() {
    LlmEventSummarizer summarizer =
        LlmEventSummarizer.builder(mockLlm).maxToolContentChars(-1).build();
    String large = "x".repeat(10_000);
    ImmutableList<Event> events =
        ImmutableList.of(createFunctionCallEvent(1L, "id1", "search", ImmutableMap.of("q", large)));
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();
    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    var unused = summarizer.summarizeEvents(events).blockingGet();

    String expectedHistory = "model: [FUNCTION_CALL: search({\"q\":\"" + large + "\"})]";
    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    assertThat(llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text())
        .hasValue(DEFAULT_PROMPT_TEMPLATE.replace("{conversation_history}", expectedHistory));
  }

  @Test
  public void builder_customLimitWithInjectedSources_appliesAll() {
    AtomicInteger counter = new AtomicInteger();
    LlmEventSummarizer summarizer =
        LlmEventSummarizer.builder(mockLlm)
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> String.format("uuid-%04d", counter.getAndIncrement()))
            .maxToolContentChars(10)
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(
            createFunctionCallEvent(1L, "id1", "search", ImmutableMap.of("q", "x".repeat(20))));
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();
    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    Event compactedEvent = summarizer.summarizeEvents(events).blockingGet();

    assertThat(compactedEvent.id()).isEqualTo("uuid-0000");
    assertThat(compactedEvent.invocationId()).isEqualTo("uuid-0001");
    assertThat(compactedEvent.timestamp()).isEqualTo(1234L);
    // The JSON is 28 code points long: its first 10 are kept.
    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    assertThat(llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text())
        .hasValue(promptWithSearchArgs("{\"q\":\"xxxx... [truncated 18 chars]"));
  }

  @Test
  public void builder_unsetSettings_keepsConstructorDefaults() {
    summarizer = LlmEventSummarizer.builder(mockLlm).build();

    Event compactedEvent = summarizeSearchCallEvent("x".repeat(2000));

    // The default template, and the JSON's first 2,000 of 2,008 code points.
    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    assertThat(llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text())
        .hasValue(promptWithSearchArgs("{\"q\":\"" + "x".repeat(1994) + "... [truncated 8 chars]"));
    // The system sources: two random UUIDs and the wall clock.
    assertThat(compactedEvent.id()).matches(UUID_PATTERN);
    assertThat(compactedEvent.invocationId()).matches(UUID_PATTERN);
    assertThat(compactedEvent.id()).isNotEqualTo(compactedEvent.invocationId());
    assertThat(compactedEvent.timestamp()).isGreaterThan(0L);
  }

  @Test
  public void builder_promptTemplate_replacesTheDefault() {
    LlmEventSummarizer summarizer =
        LlmEventSummarizer.builder(mockLlm)
            .promptTemplate("Summarize:\n{conversation_history}")
            .build();
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();
    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    var unused =
        summarizer
            .summarizeEvents(ImmutableList.of(createEvent(1L, "Hello", "user")))
            .blockingGet();

    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    assertThat(llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text())
        .hasValue("Summarize:\nuser: Hello");
  }

  @Test
  public void builder_nullPromptTemplate_selectsTheDefault() {
    summarizer =
        LlmEventSummarizer.builder(mockLlm).promptTemplate("Custom").promptTemplate(null).build();

    assertThat(summarizeSearchCall("x")).isEqualTo(promptWithSearchArgs("{\"q\":\"x\"}"));
  }

  @Test
  public void builder_zeroToolContentLimit_throws() {
    LlmEventSummarizer.Builder builder = LlmEventSummarizer.builder(mockLlm);

    assertThrows(IllegalArgumentException.class, () -> builder.maxToolContentChars(0));
  }

  @Test
  public void builder_nullArguments_throw() {
    LlmEventSummarizer.Builder builder = LlmEventSummarizer.builder(mockLlm);

    assertThrows(NullPointerException.class, () -> LlmEventSummarizer.builder(null));
    assertThrows(NullPointerException.class, () -> builder.instantSource(null));
    assertThrows(NullPointerException.class, () -> builder.uuidProvider(null));
  }

  @Test
  public void summarizeEvents_truncatesLargeToolContentInPrompt() {
    String large = "x".repeat(3000);
    ImmutableList<Event> events =
        ImmutableList.of(
            createFunctionCallEvent(1L, "id1", "search", ImmutableMap.of("q", large)),
            createFunctionResponseEvent(2L, "id2", "search", ImmutableMap.of("r", large)));
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();
    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    var unused = summarizer.summarizeEvents(events).blockingGet();

    // Each JSON value is 3,008 characters long: its first 2,000 are kept.
    String kept = "x".repeat(2000 - "{\"q\":\"".length());
    String expectedHistory =
        "model: [FUNCTION_CALL: search({\"q\":\""
            + kept
            + "... [truncated 1008 chars])]\n"
            + "model: [FUNCTION_RESPONSE: search -> {\"r\":\""
            + kept
            + "... [truncated 1008 chars]]";
    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    assertThat(llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text())
        .hasValue(DEFAULT_PROMPT_TEMPLATE.replace("{conversation_history}", expectedHistory));
  }

  @Test
  public void summarizeEvents_truncationKeepsSurrogatePairsWhole() {
    // With the 6-character {"q":" prefix, the emoji is the 2,000th code point.
    String prompt = summarizeSearchCall("x".repeat(1993) + "😀" + "y".repeat(10));

    // The cap counts code points, so the emoji is kept whole and the ten y's plus "} are dropped.
    assertThat(prompt)
        .isEqualTo(
            promptWithSearchArgs("{\"q\":\"" + "x".repeat(1993) + "😀... [truncated 12 chars]"));
  }

  @Test
  public void summarizeEvents_contentAtLimitInCodePointsIsNotTruncated() {
    // 2,000 code points but 2,001 UTF-16 units: the emoji is the last code point of the value.
    String q = "x".repeat(1991) + "😀";

    String prompt = summarizeSearchCall(q);

    assertThat(prompt).isEqualTo(promptWithSearchArgs("{\"q\":\"" + q + "\"}"));
  }

  @Test
  public void summarizeEvents_truncationCountsDroppedCodePoints() {
    // The first 2,000 code points are ASCII; the five dropped emojis are ten UTF-16 units.
    String prompt = summarizeSearchCall("x".repeat(1994) + "😀".repeat(5));

    // Five emojis plus "} are seven code points.
    assertThat(prompt)
        .isEqualTo(
            promptWithSearchArgs("{\"q\":\"" + "x".repeat(1994) + "... [truncated 7 chars]"));
  }

  @Test
  public void summarizeEvents_truncationKeepsFirstCodePoints() {
    // Ten leading emojis take 20 UTF-16 units but count as ten code points toward the cap.
    String prompt = summarizeSearchCall("😀".repeat(10) + "x".repeat(1994));

    // Kept: the prefix, ten emojis and 1,984 x's; dropped: ten x's plus "}.
    assertThat(prompt)
        .isEqualTo(
            promptWithSearchArgs(
                "{\"q\":\"" + "😀".repeat(10) + "x".repeat(1984) + "... [truncated 12 chars]"));
  }

  /** Summarizes one {@code search} call with argument {@code q} and returns the prompt sent. */
  private String summarizeSearchCall(String q) {
    var unused = summarizeSearchCallEvent(q);

    verify(mockLlm).generateContent(llmRequestCaptor.capture(), eq(false));
    return llmRequestCaptor.getValue().contents().get(0).parts().get().get(0).text().get();
  }

  /**
   * Summarizes one {@code search} call with argument {@code q} and returns the compaction event.
   */
  private Event summarizeSearchCallEvent(String q) {
    LlmResponse mockLlmResponse =
        LlmResponse.builder()
            .content(Content.builder().parts(ImmutableList.of(Part.fromText("Summary"))).build())
            .build();
    when(mockLlm.generateContent(any(LlmRequest.class), eq(false)))
        .thenReturn(Flowable.just(mockLlmResponse));

    return summarizer
        .summarizeEvents(
            ImmutableList.of(createFunctionCallEvent(1L, "id1", "search", ImmutableMap.of("q", q))))
        .blockingGet();
  }

  /** Returns the default prompt for one {@code search} call rendered with {@code renderedArgs}. */
  private static String promptWithSearchArgs(String renderedArgs) {
    return DEFAULT_PROMPT_TEMPLATE.replace(
        "{conversation_history}", "model: [FUNCTION_CALL: search(" + renderedArgs + ")]");
  }

  private Event createEvent(long timestamp, String text, String author) {
    return Event.builder()
        .timestamp(timestamp)
        .author(author)
        .content(Content.builder().parts(ImmutableList.of(Part.fromText(text))).build())
        .invocationId(Event.generateEventId())
        .build();
  }

  private Event createFunctionCallEvent(
      long timestamp, String invocationId, String name, Map<String, Object> args) {
    return Event.builder()
        .timestamp(timestamp)
        .author("model")
        .content(
            Content.builder()
                .parts(
                    ImmutableList.of(
                        Part.builder()
                            .functionCall(FunctionCall.builder().name(name).args(args).build())
                            .build()))
                .build())
        .invocationId(invocationId)
        .build();
  }

  private Event createFunctionResponseEvent(
      long timestamp, String invocationId, String name, Map<String, Object> response) {
    return Event.builder()
        .timestamp(timestamp)
        .author("model")
        .content(
            Content.builder()
                .parts(
                    ImmutableList.of(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder().name(name).response(response).build())
                            .build()))
                .build())
        .invocationId(invocationId)
        .build();
  }
}
