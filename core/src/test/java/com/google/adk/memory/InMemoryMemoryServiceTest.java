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

package com.google.adk.memory;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;

import com.google.adk.events.Event;
import com.google.adk.sessions.Session;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link InMemoryMemoryService}. */
@RunWith(JUnit4.class)
public final class InMemoryMemoryServiceTest {

  private static final String APP_NAME = "app";
  private static final String USER_ID = "user";

  // Fixed, so equal matches tie; Event.Builder would otherwise read the wall clock.
  private static Event event(Part... parts) {
    return eventAt(1L, parts);
  }

  private static Event eventAt(long timestamp, Part... parts) {
    return Event.builder()
        .author("agent")
        .timestamp(timestamp)
        .content(Content.fromParts(parts))
        .build();
  }

  private static Session sessionWith(Event... events) {
    return session("session", events);
  }

  private static Session session(String id, Event... events) {
    return Session.builder(id)
        .appName(APP_NAME)
        .userId(USER_ID)
        .events(ImmutableList.copyOf(events))
        .build();
  }

  private static ImmutableList<String> texts(SearchMemoryResponse response) {
    return response.memories().stream()
        .map(memory -> memory.content().parts().get().get(0).text().get())
        .collect(toImmutableList());
  }

  @Test
  public void searchMemory_functionCallPart_skipsPartInsteadOfThrowing() {
    Part functionCall =
        Part.builder().functionCall(FunctionCall.builder().name("loadMemory").build()).build();
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(
            sessionWith(event(Part.fromText("weather in Seoul")), event(functionCall)))
        .blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "weather").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }

  @Test
  public void searchMemory_functionResponsePart_skipsPartInsteadOfThrowing() {
    Part functionResponse =
        Part.builder()
            .functionResponse(
                FunctionResponse.builder()
                    .name("loadMemory")
                    .response(Map.of("result", "ok"))
                    .build())
            .build();
    InMemoryMemoryService service = new InMemoryMemoryService();
    service.addSessionToMemory(sessionWith(event(functionResponse))).blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "weather").blockingGet();

    assertThat(response.memories()).isEmpty();
  }

  @Test
  public void searchMemory_inlineDataPart_skipsPartInsteadOfThrowing() {
    Part inlineData = Part.fromBytes(new byte[] {1, 2, 3}, "image/png");
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(
            sessionWith(event(Part.fromText("weather in Seoul")), event(inlineData)))
        .blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "weather").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }

  @Test
  public void searchMemory_fileDataPart_skipsPartInsteadOfThrowing() {
    Part fileData =
        Part.builder()
            .fileData(
                FileData.builder()
                    .mimeType("application/pdf")
                    .fileUri("gs://bucket/file.pdf")
                    .build())
            .build();
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("weather in Seoul")), event(fileData)))
        .blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "weather").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }

  @Test
  public void searchMemory_textAndFunctionCallInOneEvent_stillMatchesOnTheText() {
    Part functionCall =
        Part.builder().functionCall(FunctionCall.builder().name("loadMemory").build()).build();
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("weather in Seoul"), functionCall)))
        .blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "weather").blockingGet();

    assertThat(response.memories()).hasSize(1);
    assertThat(response.memories().get(0).content())
        .isEqualTo(Content.fromParts(Part.fromText("weather in Seoul"), functionCall));
  }

  @Test
  public void searchMemory_queryWithPunctuation_matchesWord() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("weather in Seoul"))))
        .blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "weather?").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }

  @Test
  public void searchMemory_returnsTheTenBestMatchesInOrder() {
    Event[] events = new Event[12];
    for (int i = 0; i < 11; i++) {
      events[i] = event(Part.fromText("coffee note " + i));
    }
    events[11] = event(Part.fromText("coffee order"));
    InMemoryMemoryService service = new InMemoryMemoryService();
    service.addSessionToMemory(sessionWith(events)).blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "coffee order").blockingGet();

    ImmutableList.Builder<String> expected = ImmutableList.<String>builder().add("coffee order");
    // The rest tie and share a timestamp, so they keep the order they were added in.
    for (int i = 0; i < 9; i++) {
      expected.add("coffee note " + i);
    }
    assertThat(texts(response)).containsExactlyElementsIn(expected.build()).inOrder();
  }

  @Test
  public void searchMemory_equallyGoodMatches_keepsTheNewest() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    for (int day = 1; day <= 12; day++) {
      service
          .addSessionToMemory(
              session(
                  "session-day-" + day,
                  eventAt(day, Part.fromText("Blood pressure on day " + day + "."))))
          .blockingAwait();
    }

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "What is my latest blood pressure?").blockingGet();

    ImmutableList.Builder<String> expected = ImmutableList.builder();
    for (int day = 12; day > 2; day--) {
      expected.add("Blood pressure on day " + day + ".");
    }
    assertThat(texts(response)).containsExactlyElementsIn(expected.build()).inOrder();
  }

  @Test
  public void searchMemory_equallyGoodMatches_rankByEventTimeNotIngestionOrder() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(
            session("session-a", eventAt(2000, Part.fromText("The address from day 2."))))
        .blockingAwait();
    service
        .addSessionToMemory(
            session("session-b", eventAt(1000, Part.fromText("The address from day 1."))))
        .blockingAwait();
    service
        .addSessionToMemory(
            session("session-c", eventAt(3000, Part.fromText("The address from day 3."))))
        .blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "address").blockingGet();

    assertThat(texts(response))
        .containsExactly(
            "The address from day 3.", "The address from day 2.", "The address from day 1.")
        .inOrder();
  }

  @Test
  public void searchMemory_betterMatch_ranksAboveANewerOne() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(
            sessionWith(
                eventAt(2000, Part.fromText("The deploy is done.")),
                eventAt(1000, Part.fromText("The deploy key is rotated."))))
        .blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "deploy key").blockingGet();

    assertThat(texts(response))
        .containsExactly("The deploy key is rotated.", "The deploy is done.")
        .inOrder();
  }

  @Test
  public void searchMemory_thoughtParts_areNeitherMatchedNorReturned() {
    Part thought = Part.builder().text("private draft").thought(true).build();
    Part answer = Part.fromText("public answer");
    Part attachment = Part.fromUri("gs://example/answer.txt", "text/plain");
    InMemoryMemoryService service = new InMemoryMemoryService();
    service.addSessionToMemory(sessionWith(event(thought, answer, attachment))).blockingAwait();

    assertThat(service.searchMemory(APP_NAME, USER_ID, "private").blockingGet().memories())
        .isEmpty();
    SearchMemoryResponse response = service.searchMemory(APP_NAME, USER_ID, "public").blockingGet();
    assertThat(response.memories()).hasSize(1);
    assertThat(response.memories().get(0).content())
        .isEqualTo(Content.fromParts(answer, attachment));
  }

  @Test
  public void searchMemory_thoughtWords_doNotRaiseTheScore() {
    Part draftThought = Part.builder().text("draft").thought(true).build();
    Event thoughtAndAnswer = event(draftThought, Part.fromText("receipt"));
    Event visibleOnly = event(Part.fromText("draft receipt"));
    InMemoryMemoryService service = new InMemoryMemoryService();
    service.addSessionToMemory(sessionWith(thoughtAndAnswer, visibleOnly)).blockingAwait();

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "draft receipt").blockingGet();

    assertThat(response.memories().get(0).content())
        .isEqualTo(Content.fromParts(Part.fromText("draft receipt")));
  }

  @Test
  public void searchMemory_nonAsciiWord_matchesWholeWord() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("Meet me at the café"))))
        .blockingAwait();

    SearchMemoryResponse response = service.searchMemory(APP_NAME, USER_ID, "café").blockingGet();

    assertThat(response.memories()).hasSize(1);
    assertThat(service.searchMemory(APP_NAME, USER_ID, "caf").blockingGet().memories()).isEmpty();
  }

  @Test
  public void searchMemory_decomposedText_matchesPrecomposedQuery() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("Meet me at the café"))))
        .blockingAwait();

    SearchMemoryResponse response = service.searchMemory(APP_NAME, USER_ID, "café").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }

  @Test
  public void searchMemory_decomposedQuery_matchesPrecomposedText() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("Meet me at the café"))))
        .blockingAwait();

    SearchMemoryResponse response = service.searchMemory(APP_NAME, USER_ID, "café").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }

  @Test
  public void searchMemory_emojiVariationSelectorAndJoiner_areNotWords() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(
            sessionWith(
                event(Part.fromText("⚠️ disk full")), event(Part.fromText("👩‍🔬 lab notes"))))
        .blockingAwait();

    assertThat(service.searchMemory(APP_NAME, USER_ID, "thanks ❤️").blockingGet().memories())
        .isEmpty();
    assertThat(service.searchMemory(APP_NAME, USER_ID, "👨‍💻 coding").blockingGet().memories())
        .isEmpty();
  }

  @Test
  public void searchMemory_superscriptDigit_isPartOfWord() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service.addSessionToMemory(sessionWith(event(Part.fromText("Area is x²")))).blockingAwait();

    assertThat(service.searchMemory(APP_NAME, USER_ID, "x²").blockingGet().memories()).hasSize(1);
  }

  @Test
  public void searchMemory_latinWordInUnspacedScript_matchesWholeWord() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("私はPythonでADKを使っています"))))
        .blockingAwait();

    assertThat(service.searchMemory(APP_NAME, USER_ID, "python").blockingGet().memories())
        .hasSize(1);
    assertThat(service.searchMemory(APP_NAME, USER_ID, "adk").blockingGet().memories()).hasSize(1);
    assertThat(service.searchMemory(APP_NAME, USER_ID, "thon").blockingGet().memories()).isEmpty();
    assertThat(service.searchMemory(APP_NAME, USER_ID, "java").blockingGet().memories()).isEmpty();
  }

  @Test
  public void searchMemory_digits_matchWord() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(sessionWith(event(Part.fromText("Order 12345 shipped"))))
        .blockingAwait();

    SearchMemoryResponse response = service.searchMemory(APP_NAME, USER_ID, "12345").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }

  @Test
  public void searchMemory_nonAsciiQueryWord_matchesInsideUnspacedText() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service
        .addSessionToMemory(
            sessionWith(
                event(Part.fromText("私の名前は太郎です")),
                event(Part.fromText("我喜欢机器学习")),
                event(Part.fromText("私はPythonでADKを使っています"))))
        .blockingAwait();

    assertThat(service.searchMemory(APP_NAME, USER_ID, "太郎").blockingGet().memories()).hasSize(1);
    assertThat(service.searchMemory(APP_NAME, USER_ID, "天気").blockingGet().memories()).isEmpty();
    assertThat(service.searchMemory(APP_NAME, USER_ID, "机器学习").blockingGet().memories()).hasSize(1);
    assertThat(service.searchMemory(APP_NAME, USER_ID, "天气预报").blockingGet().memories()).isEmpty();
    assertThat(service.searchMemory(APP_NAME, USER_ID, "使って").blockingGet().memories()).hasSize(1);
  }

  @Test
  public void searchMemory_ordinalIndicatorBeforeDigits_matchesDigits() {
    InMemoryMemoryService service = new InMemoryMemoryService();
    service.addSessionToMemory(sessionWith(event(Part.fromText("Pedido nº12345")))).blockingAwait();

    SearchMemoryResponse response = service.searchMemory(APP_NAME, USER_ID, "12345").blockingGet();

    assertThat(response.memories()).hasSize(1);
  }
}
