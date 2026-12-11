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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.events.Event;
import com.google.adk.sessions.ApiResponse;
import com.google.adk.sessions.HttpApiClient;
import com.google.adk.sessions.Session;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.Part;
import java.time.Instant;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;

/** Tests for {@link VertexAiMemoryBankService}. */
@RunWith(JUnit4.class)
public final class VertexAiMemoryBankServiceTest {

  private static final ObjectMapper objectMapper = JsonBaseModel.getMapper();
  private static final String APP_NAME = "my-app";
  private static final String USER_ID = "user-1";
  private static final String ENGINE_ID = "456";

  private HttpApiClient apiClient;
  private VertexAiMemoryBankService service;

  @Before
  public void setUp() {
    apiClient = mock(HttpApiClient.class);
    service = new VertexAiMemoryBankService(ENGINE_ID, apiClient);
  }

  @Test
  public void addSessionToMemory_sendsEventsToIngestEvents() throws Exception {
    respondWith(200, "{\"name\": \"operations/1\"}");
    Event event =
        Event.builder()
            .id("event-1")
            .author("user")
            .timestamp(1_700_000_000_000L)
            .content(Content.builder().role("user").parts(Part.fromText("I like tea")).build())
            .build();

    service.addSessionToMemory(sessionWith(event)).blockingAwait();

    JsonNode request = capturedRequest("reasoningEngines/456/memories:ingestEvents");
    assertThat(request.at("/scope/app_name").asText()).isEqualTo(APP_NAME);
    assertThat(request.at("/scope/user_id").asText()).isEqualTo(USER_ID);
    JsonNode events = request.at("/directContentsSource/events");
    assertThat(events.size()).isEqualTo(1);
    assertThat(events.get(0).at("/content/parts/0/text").asText()).isEqualTo("I like tea");
    assertThat(events.get(0).at("/content/role").asText()).isEqualTo("user");
    assertThat(events.get(0).get("eventId").asText()).isEqualTo("event-1");
    assertThat(events.get(0).get("eventTime").asText())
        .isEqualTo(Instant.ofEpochMilli(1_700_000_000_000L).toString());
  }

  @Test
  public void addSessionToMemory_dropsThoughtsEmptyAndAuthEvents() throws Exception {
    respondWith(200, "{}");
    Part thought = Part.builder().text("thinking...").thought(true).build();
    Part signedText =
        Part.builder().text("Sure, noted.").thoughtSignature(new byte[] {1, 2}).build();
    Part authCall =
        Part.builder()
            .functionCall(FunctionCall.builder().name("adk_request_credential").build())
            .build();

    service
        .addSessionToMemory(
            sessionWith(
                agentEvent(thought),
                agentEvent(Part.fromText("")),
                agentEvent(authCall),
                Event.builder().author("agent").build(),
                agentEvent(thought, signedText)))
        .blockingAwait();

    JsonNode events =
        capturedRequest("reasoningEngines/456/memories:ingestEvents")
            .at("/directContentsSource/events");
    assertThat(events.size()).isEqualTo(1);
    JsonNode parts = events.get(0).at("/content/parts");
    assertThat(parts.size()).isEqualTo(1);
    assertThat(parts.get(0).get("text").asText()).isEqualTo("Sure, noted.");
    assertThat(parts.get(0).has("thought")).isFalse();
    assertThat(parts.get(0).has("thoughtSignature")).isFalse();
  }

  @Test
  public void addSessionToMemory_noUsableEvents_sendsNothing() {
    service.addSessionToMemory(sessionWith(agentEvent(Part.fromText("")))).blockingAwait();

    verify(apiClient, never()).request(anyString(), anyString(), anyString());
  }

  @Test
  public void addSessionToMemory_httpError_fails() {
    respondWith(400, "{\"error\": \"bad request\"}");

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                service
                    .addSessionToMemory(sessionWith(agentEvent(Part.fromText("hello"))))
                    .blockingAwait());

    assertThat(e).hasMessageThat().contains("400");
    assertThat(e).hasMessageThat().contains("bad request");
  }

  @Test
  public void searchMemory_sendsScopedSimilaritySearch() throws Exception {
    respondWith(200, "{}");

    service.searchMemory(APP_NAME, USER_ID, "favorite drink").blockingGet();

    JsonNode request = capturedRequest("reasoningEngines/456/memories:retrieve");
    assertThat(request.at("/scope/app_name").asText()).isEqualTo(APP_NAME);
    assertThat(request.at("/scope/user_id").asText()).isEqualTo(USER_ID);
    assertThat(request.at("/similaritySearchParams/searchQuery").asText())
        .isEqualTo("favorite drink");
  }

  @Test
  public void searchMemory_mapsRetrievedMemoriesToEntries() {
    respondWith(
        200,
        "{\"retrievedMemories\": ["
            + "{\"memory\": {\"fact\": \"The user likes tea.\","
            + " \"updateTime\": \"2026-01-02T03:04:05Z\"}, \"distance\": 0.1},"
            + "{\"memory\": {\"fact\": \"\"}},"
            + "{\"distance\": 0.5},"
            + "{\"memory\": {\"fact\": \"The user lives in Frankfurt.\"}}"
            + "]}");

    SearchMemoryResponse response = service.searchMemory(APP_NAME, USER_ID, "user").blockingGet();

    assertThat(response.memories()).hasSize(2);
    MemoryEntry first = response.memories().get(0);
    assertThat(first.author()).isEqualTo("user");
    assertThat(first.content().role()).hasValue("user");
    assertThat(first.content().text()).isEqualTo("The user likes tea.");
    assertThat(first.timestamp()).isEqualTo("2026-01-02T03:04:05Z");
    MemoryEntry second = response.memories().get(1);
    assertThat(second.content().text()).isEqualTo("The user lives in Frankfurt.");
    assertThat(second.timestamp()).isNull();
  }

  @Test
  public void searchMemory_noMemories_returnsEmptyResponse() {
    respondWith(200, "");

    SearchMemoryResponse response =
        service.searchMemory(APP_NAME, USER_ID, "anything").blockingGet();

    assertThat(response.memories()).isEmpty();
  }

  @Test
  public void searchMemory_httpError_fails() {
    respondWith(403, "permission denied");

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> service.searchMemory(APP_NAME, USER_ID, "anything").blockingGet());

    assertThat(e).hasMessageThat().contains("memories:retrieve");
    assertThat(e).hasMessageThat().contains("403");
  }

  @Test
  public void constructor_emptyAgentEngineId_throws() {
    assertThrows(
        IllegalArgumentException.class, () -> new VertexAiMemoryBankService("", apiClient));
  }

  private void respondWith(int statusCode, String body) {
    when(apiClient.request(anyString(), anyString(), anyString()))
        .thenAnswer(invocation -> new FakeApiResponse(statusCode, body));
  }

  private JsonNode capturedRequest(String expectedPath) throws Exception {
    ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
    verify(apiClient).request(eq("POST"), eq(expectedPath), body.capture());
    return objectMapper.readTree(body.getValue());
  }

  private static Event agentEvent(Part... parts) {
    return Event.builder().author("agent").content(Content.fromParts(parts)).build();
  }

  private static Session sessionWith(Event... events) {
    return Session.builder("session-1")
        .appName(APP_NAME)
        .userId(USER_ID)
        .events(ImmutableList.copyOf(events))
        .build();
  }

  private static final class FakeApiResponse extends ApiResponse {
    private final int statusCode;
    private final ResponseBody body;

    FakeApiResponse(int statusCode, String body) {
      this.statusCode = statusCode;
      this.body = ResponseBody.create(body, MediaType.parse("application/json"));
    }

    @Override
    public ResponseBody getResponseBody() {
      return body;
    }

    @Override
    public int getStatusCode() {
      return statusCode;
    }

    @Override
    public void close() {
      body.close();
    }
  }
}
