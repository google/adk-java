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

package com.google.adk.sessions;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Single;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeoutException;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

/** Unit tests for {@link VertexAiSessionService}. */
@RunWith(JUnit4.class)
public class VertexAiSessionServiceTest {

  private static final ObjectMapper mapper = JsonBaseModel.getMapper();
  private static final String MOCK_SESSION_STRING_1 =
      """
      {
        "name" : "projects/test-project/locations/test-location/reasoningEngines/123/sessions/1",
        "createTime" : "2024-12-12T12:12:12.123456Z",
        "userId" : "user",
        "updateTime" : "2024-12-12T12:12:12.123456Z",
        "sessionState" : {
          "key" : {
            "value" : "testValue"
          }
        }
      }\
      """;

  private static final String MOCK_SESSION_STRING_2 =
      """
      {
        "name" : "projects/test-project/locations/test-location/reasoningEngines/123/sessions/2",
        "userId" : "user",
        "updateTime" : "2024-12-13T12:12:12.123456Z"
      }\
      """;

  private static final String MOCK_SESSION_STRING_3 =
      """
      {
        "name" : "projects/test-project/locations/test-location/reasoningEngines/123/sessions/3",
        "updateTime" : "2024-12-14T12:12:12.123456Z",
        "userId" : "user2"
      }\
      """;

  private static final String MOCK_EVENT_STRING =
      """
      [
        {
          "name" : "projects/test-project/locations/test-location/reasoningEngines/123/sessions/1/events/123",
          "invocationId" : "123",
          "author" : "user",
          "timestamp" : "2024-12-12T12:12:12.123456Z",
          "content" : {
            "role" : "user",
            "parts" : [
              { "text" : "testContent" }
            ]
          },
          "actions" : {
            "stateDelta" : {
              "key" : {
                "value" : "testValue"
              }
            },
            "transferAgent" : "agent"
          },
          "eventMetadata" : {
            "partial" : false,
            "turnComplete" : true,
            "interrupted" : false,
            "branch" : "",
            "longRunningToolIds" : [ "tool1" ]
          }
        }
      ]
      """;

  @SuppressWarnings("unchecked")
  private static Session getMockSession() throws Exception {
    Map<String, Object> sessionJson =
        mapper.readValue(MOCK_SESSION_STRING_1, new TypeReference<Map<String, Object>>() {});
    Map<String, Object> eventJson =
        mapper
            .readValue(MOCK_EVENT_STRING, new TypeReference<List<Map<String, Object>>>() {})
            .get(0);
    Map<String, Object> sessionState = (Map<String, Object>) sessionJson.get("sessionState");
    return Session.builder("1")
        .appName("123")
        .userId("user")
        .state(sessionState == null ? null : new ConcurrentHashMap<>(sessionState))
        .lastUpdateTime(Instant.parse((String) sessionJson.get("updateTime")))
        .events(
            Arrays.asList(
                Event.builder()
                    .id("123")
                    .invocationId("123")
                    .author("user")
                    .timestamp(Instant.parse((String) eventJson.get("timestamp")).toEpochMilli())
                    .content(Content.fromParts(Part.fromText("testContent")))
                    .actions(
                        EventActions.builder()
                            .transferToAgent("agent")
                            .stateDelta(
                                sessionState == null ? null : new ConcurrentHashMap<>(sessionState))
                            .build())
                    .partial(false)
                    .turnComplete(true)
                    .interrupted(false)
                    .branch("")
                    .longRunningToolIds(ImmutableSet.of("tool1"))
                    .build()))
        .build();
  }

  /** Mock for HttpApiClient to mock the http calls to Vertex AI API. */
  @Mock private HttpApiClient mockApiClient;

  private VertexAiSessionService vertexAiSessionService;
  private Map<String, String> sessionMap = null;
  private Map<String, String> eventMap = null;

  @Before
  public void setUp() throws Exception {
    sessionMap =
        new HashMap<>(
            ImmutableMap.of(
                "1", MOCK_SESSION_STRING_1,
                "2", MOCK_SESSION_STRING_2,
                "3", MOCK_SESSION_STRING_3));
    eventMap = new HashMap<>(ImmutableMap.of("1", MOCK_EVENT_STRING));

    MockitoAnnotations.openMocks(this);
    vertexAiSessionService =
        new VertexAiSessionService("test-project", "test-location", mockApiClient);
    when(mockApiClient.request(anyString(), anyString(), anyString()))
        .thenAnswer(new MockApiAnswer(sessionMap, eventMap));
  }

  @Test
  public void createSession_success() throws Exception {
    Map<String, Object> sessionStateMap = new HashMap<>(ImmutableMap.of("new_key", "new_value"));
    Single<Session> sessionSingle =
        vertexAiSessionService.createSession("123", "test_user", sessionStateMap, null);
    Session createdSession = sessionSingle.blockingGet();

    // Assert that the session was created and its properties are correct
    assertThat(createdSession.userId()).isEqualTo("test_user");
    assertThat(createdSession.appName()).isEqualTo("123");
    assertThat(createdSession.state()).isEqualTo(sessionStateMap); // Check the generated IDss
    assertThat(createdSession.id()).isEqualTo("4"); // Check the generated ID

    // Verify that the session is now in the sessionMap
    assertThat(sessionMap).containsKey("4");
    String newSessionJson = sessionMap.get("4");
    Map<String, Object> newSessionMap =
        mapper.readValue(newSessionJson, new TypeReference<Map<String, Object>>() {});
    assertThat(newSessionMap.get("userId")).isEqualTo("test_user");
    assertThat(newSessionMap.get("sessionState")).isEqualTo(sessionStateMap);
  }

  @Test
  public void createSession_sessionId_createsSessionUnderThatId() throws Exception {
    Session createdSession =
        vertexAiSessionService
            .createSession("123", "test_user", (Map<String, Object>) null, "my-session")
            .blockingGet();

    // The id reaches the fake only through the request query string.
    assertThat(createdSession.id()).isEqualTo("my-session");
    assertThat(sessionMap).containsKey("my-session");
  }

  @Test
  public void createSession_backendChoosesDifferentId_returnsBackendId() throws Exception {
    Session createdSession =
        vertexAiSessionService
            .createSession(
                "123", "test_user", (Map<String, Object>) null, MockApiAnswer.OVERRIDDEN_REQUEST_ID)
            .blockingGet();

    // The backend is authoritative: its id wins over the one the caller asked for.
    assertThat(createdSession.id()).isEqualTo(MockApiAnswer.BACKEND_CHOSEN_ID);
  }

  @Test
  public void createSession_sessionIdWithReservedCharacters_escapedIntoQuery() throws Exception {
    // VertexAiClient is reachable without the service's validation, so it must escape the id.
    ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
    Object unused =
        new VertexAiClient("test-project", "test-location", mockApiClient)
            .createSession("123", "user", null, "a b&c=d")
            .blockingGet();

    verify(mockApiClient).request(eq("POST"), path.capture(), anyString());
    assertThat(path.getValue()).isEqualTo("reasoningEngines/123/sessions?sessionId=a+b%26c%3Dd");
  }

  @Test
  public void createSession_emptySessionId_usesBackendGeneratedId() throws Exception {
    // The interface contract treats an empty id the same way as a null one.
    Session createdSession =
        vertexAiSessionService
            .createSession("123", "test_user", (Map<String, Object>) null, "")
            .blockingGet();

    assertThat(createdSession.id()).isEqualTo(MockApiAnswer.GENERATED_SESSION_ID);
  }

  @Test
  public void createSession_invalidSessionId_throwsWithoutCallingBackend() throws Exception {
    // Whitespace is not empty, so it reaches the allowlist and is rejected there.
    for (String bad : ImmutableList.of("bad/id", "   ")) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              vertexAiSessionService.createSession(
                  "123", "test_user", (Map<String, Object>) null, bad));
    }

    verify(mockApiClient, never()).request(anyString(), anyString(), anyString());
  }

  @Test
  public void createSession_backendRejectsSessionId_propagatesAsError() {
    // The local allowlist is looser than the backend's, so a locally valid id can still be refused.
    when(mockApiClient.request(
            eq("POST"), eq("reasoningEngines/123/sessions?sessionId=My_Session_ID"), anyString()))
        .thenReturn(MockApiAnswer.responseWithStatus(400, "{\"error\": \"invalid session_id\"}"));

    // The id clears local validation, so nothing throws until the call is subscribed.
    Single<Session> session =
        vertexAiSessionService.createSession(
            "123", "test_user", (Map<String, Object>) null, "My_Session_ID");

    VertexAiApiException exception =
        assertThrows(VertexAiApiException.class, () -> session.blockingGet());
    assertThat(exception.statusCode()).isEqualTo(400);
  }

  @Test
  public void createSession_getSession_success() throws Exception {
    Map<String, Object> sessionStateMap = new HashMap<>(ImmutableMap.of("new_key", "new_value"));
    Single<Session> sessionSingle =
        vertexAiSessionService.createSession("789", "test_user", sessionStateMap, null);
    Session createdSession = sessionSingle.blockingGet();
    Session session =
        vertexAiSessionService
            .getSession("456", "test_user", createdSession.id(), Optional.empty())
            .blockingGet();

    // Verify that the session is now in the sessionMap
    assertThat(sessionMap).containsKey("4");
    assertThat(session.userId()).isEqualTo("test_user");
    assertThat(session.events()).isEmpty();
  }

  @Test
  public void createSession_noState_success() throws Exception {
    Single<Session> sessionSingle = vertexAiSessionService.createSession("123", "test_user");
    Session createdSession = sessionSingle.blockingGet();

    // Assert that the session was created and its properties are correct
    assertThat(createdSession.state()).isEmpty();

    // Verify that the session is now in the sessionMap
    assertThat(sessionMap).containsKey("4");
    String newSessionJson = sessionMap.get("4");
    Map<String, Object> newSessionMap =
        mapper.readValue(newSessionJson, new TypeReference<Map<String, Object>>() {});
    assertThat(newSessionMap.get("sessionState")).isNull();
  }

  @Test
  public void getEmptySession_returnsNull() {
    Session session =
        vertexAiSessionService.getSession("123", "user", "0", Optional.empty()).blockingGet();
    assertThat(session).isNull();
  }

  @Test
  public void getAndDeleteSession_success() throws Exception {
    Session session =
        vertexAiSessionService.getSession("123", "user", "1", Optional.empty()).blockingGet();
    assertThat(session.toJson()).isEqualTo(getMockSession().toJson());
    vertexAiSessionService.deleteSession("123", "user", "1").blockingAwait();
    Session sessionAfterDelete =
        vertexAiSessionService.getSession("123", "user", "1", Optional.empty()).blockingGet();
    assertThat(sessionAfterDelete).isNull();
  }

  @Test
  public void getSession_permissionDenied_propagatesAsError() {
    when(mockApiClient.request(eq("GET"), eq("reasoningEngines/123/sessions/1"), eq("")))
        .thenReturn(
            MockApiAnswer.responseWithStatus(
                403, "{\"userId\": \"user\", \"error\": \"permission denied\"}"));

    VertexAiApiException exception =
        assertThrows(
            VertexAiApiException.class,
            () ->
                vertexAiSessionService
                    .getSession("123", "user", "1", Optional.empty())
                    .blockingGet());
    assertThat(exception.statusCode()).isEqualTo(403);
  }

  @Test
  public void getSession_serverError_propagatesAsError() {
    when(mockApiClient.request(eq("GET"), eq("reasoningEngines/123/sessions/1"), eq("")))
        .thenReturn(MockApiAnswer.responseWithStatus(500, "{\"error\": \"internal\"}"));

    VertexAiApiException exception =
        assertThrows(
            VertexAiApiException.class,
            () ->
                vertexAiSessionService
                    .getSession("123", "user", "1", Optional.empty())
                    .blockingGet());
    assertThat(exception.statusCode()).isEqualTo(500);
  }

  @Test
  public void createSessionAndGetSession_success() throws Exception {
    Map<String, Object> sessionStateMap = new HashMap<>(ImmutableMap.of("key", "value"));
    Single<Session> sessionSingle =
        vertexAiSessionService.createSession("123", "user", sessionStateMap, null);
    Session createdSession = sessionSingle.blockingGet();

    assertThat(createdSession.state()).isEqualTo(sessionStateMap);
    assertThat(createdSession.appName()).isEqualTo("123");
    assertThat(createdSession.userId()).isEqualTo("user");
    assertThat(createdSession.lastUpdateTime()).isNotNull();

    String sessionId = createdSession.id();
    Session retrievedSession =
        vertexAiSessionService.getSession("123", "user", sessionId, Optional.empty()).blockingGet();
    assertThat(retrievedSession.toJson()).isEqualTo(createdSession.toJson());
  }

  @Test
  public void listSessions_success() {
    Single<ListSessionsResponse> sessionsSingle =
        vertexAiSessionService.listSessions("123", "user");
    ListSessionsResponse sessions = sessionsSingle.blockingGet();
    ImmutableList<Session> sessionsList = sessions.sessions();
    assertThat(sessionsList).hasSize(2);
    ImmutableList<String> ids = sessionsList.stream().map(Session::id).collect(toImmutableList());
    assertThat(ids).containsExactly("1", "2");
    ImmutableList<String> userIds =
        sessionsList.stream().map(Session::userId).collect(toImmutableList());
    assertThat(userIds).containsExactly("user", "user");
  }

  @Test
  public void listSessions_usesResponseUserId() throws Exception {
    when(mockApiClient.request(
            "GET", "reasoningEngines/123/sessions?filter=user_id%3D%22user1%22", ""))
        .thenAnswer(
            new MockApiAnswer(
                """
                {
                  "sessions": [
                    {
                      "name": "projects/test-project/locations/test-location/reasoningEngines/123/sessions/3",
                      "userId": "user2",
                      "updateTime": "2024-12-14T12:12:12.123456Z"
                    }
                  ]
                }\
                """));

    ListSessionsResponse sessions =
        vertexAiSessionService.listSessions("123", "user1").blockingGet();

    assertThat(sessions.sessions()).hasSize(1);
    assertThat(sessions.sessions().get(0).userId()).isEqualTo("user2");
  }

  @Test
  public void listEvents_success() {
    Single<ListEventsResponse> eventsSingle = vertexAiSessionService.listEvents("123", "user", "1");
    ListEventsResponse events = eventsSingle.blockingGet();
    assertThat(events.events()).hasSize(1);
    assertThat(events.events().get(0).id()).isEqualTo("123");
  }

  @Test
  public void appendEvent_success() {
    String userId = "userA";
    Session session = vertexAiSessionService.createSession("987", userId, null, null).blockingGet();
    Event event =
        Event.builder()
            .invocationId("456")
            .author(userId)
            .timestamp(Instant.parse("2024-12-12T12:12:12.123456Z").toEpochMilli())
            .content(Content.fromParts(Part.fromText("appendEvent_success")))
            .build();
    var unused = vertexAiSessionService.appendEvent(session, event).blockingGet();
    ImmutableList<Event> events =
        vertexAiSessionService
            .listEvents(session.appName(), session.userId(), session.id())
            .blockingGet()
            .events();
    assertThat(events).hasSize(1);

    Event retrievedEvent = events.get(0);
    assertThat(retrievedEvent.author()).isEqualTo(userId);
    assertThat(retrievedEvent.content().get().text()).isEqualTo("appendEvent_success");
    assertThat(retrievedEvent.content().get().role()).hasValue("user");
    assertThat(retrievedEvent.invocationId()).isEqualTo("456");
    assertThat(retrievedEvent.timestamp())
        .isEqualTo(Instant.parse("2024-12-12T12:12:12.123456Z").toEpochMilli());
  }

  @Test
  public void appendEvent_thenListEvents_keepsEventFields() {
    Session session = vertexAiSessionService.createSession("987", "userA").blockingGet();
    Event event =
        Event.builder()
            .id("client-event-id")
            .invocationId("inv-1")
            .author("agent")
            .timestamp(Instant.parse("2024-12-12T12:12:12.123Z").toEpochMilli())
            .usageMetadata(
                GenerateContentResponseUsageMetadata.builder().totalTokenCount(12).build())
            .customMetadata(
                ImmutableList.of(CustomMetadata.builder().key("k").stringValue("v").build()))
            .actions(
                EventActions.builder()
                    .transferToAgent("other")
                    .requestedToolConfirmations(
                        new ConcurrentHashMap<>(
                            ImmutableMap.of(
                                "call-1", ToolConfirmation.builder().hint("ok?").build())))
                    .endOfAgent(true)
                    .agentState(ImmutableMap.of("step", "2"))
                    .build())
            .build();
    var unused = vertexAiSessionService.appendEvent(session, event).blockingGet();

    Event reloaded =
        vertexAiSessionService
            .listEvents(session.appName(), session.userId(), session.id())
            .blockingGet()
            .events()
            .get(0);

    assertThat(reloaded.id()).isEqualTo("client-event-id");
    assertThat(reloaded.usageMetadata().get().totalTokenCount()).hasValue(12);
    assertThat(reloaded.customMetadata().get())
        .containsExactly(CustomMetadata.builder().key("k").stringValue("v").build());
    assertThat(reloaded.actions().transferToAgent()).hasValue("other");
    assertThat(reloaded.actions().requestedToolConfirmations().get("call-1").hint())
        .isEqualTo("ok?");
    assertThat(reloaded.actions().endOfAgent()).isTrue();
    assertThat(reloaded.actions().agentState().get()).containsEntry("step", "2");
  }

  @Test
  public void listSessions_empty() {
    assertThat(vertexAiSessionService.listSessions("789", "user1").blockingGet().sessions())
        .isEmpty();
  }

  @Test
  public void listSessions_missingSessionsField_returnsEmpty() {
    when(mockApiClient.request(
            "GET", "reasoningEngines/123/sessions?filter=user_id%3D%22userX%22", ""))
        .thenAnswer(new MockApiAnswer("{}"));

    assertThat(vertexAiSessionService.listSessions("123", "userX").blockingGet().sessions())
        .isEmpty();
  }

  @Test
  public void listSessions_nullSessionsField_returnsEmpty() {
    when(mockApiClient.request(
            "GET", "reasoningEngines/123/sessions?filter=user_id%3D%22userY%22", ""))
        .thenAnswer(new MockApiAnswer("{\"sessions\": null}"));

    assertThat(vertexAiSessionService.listSessions("123", "userY").blockingGet().sessions())
        .isEmpty();
  }

  @Test
  public void listSessions_maliciousUserId_isNeutralized() {
    // AIP-160 filter-injection payload.
    String payload = "\" OR user_id=~\"user";

    ListSessionsResponse response =
        vertexAiSessionService.listSessions("123", payload).blockingGet();

    // Treated as a single literal user id that matches nobody: no other user's
    // sessions leak.
    assertThat(response.sessions()).isEmpty();

    ArgumentCaptor<String> pathCaptor = ArgumentCaptor.forClass(String.class);
    verify(mockApiClient, atLeastOnce()).request(eq("GET"), pathCaptor.capture(), eq(""));
    String listPath =
        pathCaptor.getAllValues().stream()
            .filter(p -> p.contains("/sessions?filter="))
            .findFirst()
            .orElseThrow(() -> new AssertionError("No list-sessions request was made"));
    // The value is sent as a quoted, URL-escaped literal (= -> %3D, " -> %22);
    // no raw quotes reach the query string.
    assertThat(listPath).contains("filter=user_id%3D%22");
    assertThat(listPath).doesNotContain("\"");
  }

  @Test
  public void getSession_wrongUser_returnsEmpty() {
    // Session "1" belongs to "user"; a different user must not be able to read it.
    assertThat(
            vertexAiSessionService
                .getSession("123", "attacker", "1", Optional.empty())
                .blockingGet())
        .isNull();
  }

  @Test
  public void listEvents_wrongUser_returnsEmpty() {
    // Session "1" belongs to "user" and has an event in eventMap (MOCK_EVENT_STRING).
    // A different user must not be able to read those events - mirrors
    // getSession_wrongUser_returnsEmpty above, applied to listEvents.
    ListEventsResponse response =
        vertexAiSessionService.listEvents("123", "attacker", "1").blockingGet();

    assertThat(response.events()).isEmpty();
  }

  @Test
  public void deleteSession_wrongUser_deniedAndSessionKept() {
    sessionMap.put("victim-session", mockSessionJson("victim-session", "2024-12-12T12:12:12Z"));
    // The ownership error surfaces on subscription, so hoist the Completable out.
    Completable deletion =
        vertexAiSessionService.deleteSession("123", "attacker", "victim-session");
    SecurityException exception = assertThrows(SecurityException.class, deletion::blockingAwait);
    assertThat(exception).hasMessageThat().doesNotContain("attacker");
    assertThat(exception).hasMessageThat().doesNotContain("victim-session");
    // The session is still readable by its real owner, i.e. it was not deleted.
    assertThat(
            vertexAiSessionService
                .getSession("123", "user", "victim-session", Optional.empty())
                .blockingGet())
        .isNotNull();
  }

  // Session id validation is synchronous, so each call below throws before returning a stream.
  @Test
  public void getSession_invalidSessionId_throws() {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> vertexAiSessionService.getSession("123", "user", "1/../2", Optional.empty()));
    assertThat(exception).hasMessageThat().doesNotContain("1/../2");
  }

  @Test
  public void deleteSession_invalidSessionId_throws() {
    assertThrows(
        IllegalArgumentException.class,
        () -> vertexAiSessionService.deleteSession("123", "user", "1\" OR 1"));
  }

  @Test
  public void listEvents_invalidSessionId_throws() {
    assertThrows(
        IllegalArgumentException.class,
        () -> vertexAiSessionService.listEvents("123", "user", "a?b"));
  }

  @Test
  public void appendEvent_invalidSessionId_throws() {
    Session session = Session.builder("bad/id").appName("123").userId("user").build();
    Event event = Event.builder().author("user").build();
    assertThrows(
        IllegalArgumentException.class, () -> vertexAiSessionService.appendEvent(session, event));
  }

  @Test
  public void getSession_invalidAppName_throws() {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> vertexAiSessionService.getSession("customer-app", "user", "1", Optional.empty()));
    assertThat(exception).hasMessageThat().doesNotContain("customer-app");
  }

  @Test
  public void listEvents_empty() {
    assertThat(vertexAiSessionService.listEvents("789", "user1", "3").blockingGet().events())
        .isEmpty();
  }

  @Test
  public void listEmptySession_success() {
    // Session "3" belongs to "user2"; request as the owner so the events list is
    // exercised (a non-owner is now denied).
    assertThat(
            vertexAiSessionService
                .getSession("789", "user2", "3", Optional.empty())
                .blockingGet()
                .events())
        .isEmpty();
  }

  @Test
  public void appendEvent_withStateRemoved_updatesSessionState() {
    String userId = "userB";
    Map<String, Object> initialState =
        new HashMap<>(ImmutableMap.of("key1", "value1", "key2", "value2"));
    Session session =
        vertexAiSessionService.createSession("987", userId, initialState, null).blockingGet();

    ConcurrentMap<String, Object> stateDelta =
        new ConcurrentHashMap<>(ImmutableMap.of("key2", State.REMOVED));
    Event event =
        Event.builder()
            .invocationId("456")
            .author(userId)
            .timestamp(Instant.parse("2024-12-12T12:12:12.123456Z").toEpochMilli())
            .actions(EventActions.builder().stateDelta(stateDelta).build())
            .build();
    var unused = vertexAiSessionService.appendEvent(session, event).blockingGet();

    Session updatedSession =
        vertexAiSessionService
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();

    assertThat(updatedSession.state()).containsExactly("key1", "value1");
    assertThat(updatedSession.state()).doesNotContainKey("key2");
  }

  @Test
  public void getSession_eventTimestampAfterUpdateTime_doesNotDropEvent() {
    // Regression test: event timestamps are assigned client-side while the
    // session updateTime is assigned server-side, so clock skew can make the
    // latest event newer than updateTime. Such events must not be dropped by
    // getSession().
    sessionMap.put("5", mockSessionJson("5", "2024-12-12T12:12:12.000000Z"));
    eventMap.put(
        "5",
        mockEventsJson(
            mockEventJson("before", "2024-12-12T12:12:11.000000Z"),
            mockEventJson("after", "2024-12-12T12:12:12.500000Z")));

    Session session =
        vertexAiSessionService.getSession("123", "user", "5", Optional.empty()).blockingGet();

    assertThat(session.events().stream().map(Event::id))
        .containsExactly("before", "after")
        .inOrder();
  }

  @Test
  public void getSession_afterTimestampConfig_keepsEventsAtOrAfterThreshold() {
    sessionMap.put("6", mockSessionJson("6", "2024-12-12T12:00:30.000000Z"));
    eventMap.put(
        "6",
        mockEventsJson(
            mockEventJson("e1", "2024-12-12T12:00:05.000000Z"),
            mockEventJson("e2", "2024-12-12T12:00:10.000000Z"),
            mockEventJson("e3", "2024-12-12T12:00:15.000000Z")));
    GetSessionConfig config =
        GetSessionConfig.builder()
            .afterTimestamp(Instant.parse("2024-12-12T12:00:10.000000Z"))
            .build();

    Session session =
        vertexAiSessionService.getSession("123", "user", "6", Optional.of(config)).blockingGet();

    // The threshold is inclusive: e2 (== afterTimestamp) and e3 are kept, e1 is
    // dropped.
    assertThat(session.events().stream().map(Event::id)).containsExactly("e2", "e3").inOrder();
  }

  @Test
  public void getSession_afterTimestampBetweenEvents_dropsEventsBeforeThreshold() {
    sessionMap.put("8", mockSessionJson("8", "2024-12-12T12:00:30.000000Z"));
    eventMap.put(
        "8",
        mockEventsJson(
            mockEventJson("e1", "2024-12-12T12:00:05.000000Z"),
            mockEventJson("e2", "2024-12-12T12:00:10.000000Z"),
            mockEventJson("e3", "2024-12-12T12:00:15.000000Z")));
    GetSessionConfig config =
        GetSessionConfig.builder()
            .afterTimestamp(Instant.parse("2024-12-12T12:00:12.000000Z"))
            .build();

    Session session =
        vertexAiSessionService.getSession("123", "user", "8", Optional.of(config)).blockingGet();

    // afterTimestamp falls strictly between e2 and e3, so only e3 is kept.
    assertThat(session.events().stream().map(Event::id)).containsExactly("e3");
  }

  @Test
  public void getSession_afterTimestampConfig_urlEscapesFilterInRequest() {
    sessionMap.put("9", mockSessionJson("9", "2024-12-12T12:00:30.000000Z"));
    eventMap.put("9", mockEventsJson(mockEventJson("e1", "2024-12-12T12:00:15.000000Z")));
    GetSessionConfig config =
        GetSessionConfig.builder()
            .afterTimestamp(Instant.parse("2024-12-12T12:00:10.000000Z"))
            .build();

    Object unused =
        vertexAiSessionService.getSession("123", "user", "9", Optional.of(config)).blockingGet();

    ArgumentCaptor<String> pathCaptor = ArgumentCaptor.forClass(String.class);
    verify(mockApiClient, atLeastOnce()).request(eq("GET"), pathCaptor.capture(), eq(""));
    String eventsPath =
        pathCaptor.getAllValues().stream()
            .filter(path -> path.contains("/events"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("No list-events request was made"));
    // The filter operator and quotes are URL-escaped (>= -> %3E%3D, " -> %22),
    // not sent raw.
    assertThat(eventsPath).contains("filter=timestamp%3E%3D%22");
    assertThat(eventsPath).doesNotContain("timestamp>=");
  }

  @Test
  public void getSession_numRecentEventsConfig_returnsMostRecentEvents() {
    sessionMap.put("7", mockSessionJson("7", "2024-12-12T12:00:30.000000Z"));
    eventMap.put(
        "7",
        mockEventsJson(
            mockEventJson("e1", "2024-12-12T12:00:05.000000Z"),
            mockEventJson("e2", "2024-12-12T12:00:10.000000Z"),
            mockEventJson("e3", "2024-12-12T12:00:15.000000Z")));
    GetSessionConfig config = GetSessionConfig.builder().numRecentEvents(2).build();

    Session session =
        vertexAiSessionService.getSession("123", "user", "7", Optional.of(config)).blockingGet();

    assertThat(session.events().stream().map(Event::id)).containsExactly("e2", "e3").inOrder();
  }

  @Test
  public void getSession_afterTimestampNarrowerThanNumRecentEvents_appliesBothFilters() {
    sessionMap.put("10", mockSessionJson("10", "2024-12-12T12:00:30.000000Z"));
    eventMap.put(
        "10",
        mockEventsJson(
            mockEventJson("e1", "2024-12-12T12:00:05.000000Z"),
            mockEventJson("e2", "2024-12-12T12:00:10.000000Z"),
            mockEventJson("e3", "2024-12-12T12:00:15.000000Z"),
            mockEventJson("e4", "2024-12-12T12:00:20.000000Z")));
    GetSessionConfig config =
        GetSessionConfig.builder()
            .afterTimestamp(Instant.parse("2024-12-12T12:00:15.000000Z"))
            .numRecentEvents(3)
            .build();

    Session session =
        vertexAiSessionService.getSession("123", "user", "10", Optional.of(config)).blockingGet();

    // afterTimestamp must be applied: without it, numRecentEvents(3) would keep e2, e3, e4.
    assertThat(session.events().stream().map(Event::id)).containsExactly("e3", "e4").inOrder();
  }

  @Test
  public void getSession_numRecentEventsNarrowerThanAfterTimestamp_appliesBothFilters() {
    sessionMap.put("11", mockSessionJson("11", "2024-12-12T12:00:30.000000Z"));
    eventMap.put(
        "11",
        mockEventsJson(
            mockEventJson("e1", "2024-12-12T12:00:05.000000Z"),
            mockEventJson("e2", "2024-12-12T12:00:10.000000Z"),
            mockEventJson("e3", "2024-12-12T12:00:15.000000Z"),
            mockEventJson("e4", "2024-12-12T12:00:20.000000Z")));
    GetSessionConfig config =
        GetSessionConfig.builder()
            .afterTimestamp(Instant.parse("2024-12-12T12:00:10.000000Z"))
            .numRecentEvents(2)
            .build();

    Session session =
        vertexAiSessionService.getSession("123", "user", "11", Optional.of(config)).blockingGet();

    // afterTimestamp keeps e2, e3, e4; numRecentEvents must then trim to the 2 most recent.
    assertThat(session.events().stream().map(Event::id)).containsExactly("e3", "e4").inOrder();
  }

  private static String mockSessionJson(String sessionId, String updateTime) {
    return String.format(
        """
        {
          "name" : "reasoningEngines/123/sessions/%s",
          "userId" : "user",
          "updateTime" : "%s"
        }\
        """,
        sessionId, updateTime);
  }

  private static String mockEventJson(String eventId, String timestamp) {
    return String.format(
        """
        {
          "name" : "reasoningEngines/123/sessions/x/events/%s",
          "invocationId" : "%s",
          "author" : "agent",
          "timestamp" : "%s",
          "content" : { "role" : "model", "parts" : [ { "text" : "%s" } ] }
        }\
        """,
        eventId, eventId, timestamp, eventId);
  }

  private static String mockEventsJson(String... events) {
    return "[" + String.join(",", events) + "]";
  }

  private static ApiResponse mockApiResponse(int statusCode, String body) {
    ApiResponse response = mock(ApiResponse.class);
    when(response.getStatusCode()).thenReturn(statusCode);
    when(response.getResponseBody())
        .thenReturn(ResponseBody.create(body, MediaType.get("application/json")));
    return response;
  }

  @Test
  public void createSession_whenOperationInitiallyReturnsDoneFalse_pollsUntilDoneTrue() {
    ApiResponse postResp =
        mockApiResponse(
            200,
            "{\"name\":\"projects/p/locations/l/reasoningEngines/123/sessions/s1/"
                + "operations/op1\"}");
    ApiResponse opPending = mockApiResponse(200, "{\"name\":\"operations/op1\",\"done\":false}");
    ApiResponse opDone = mockApiResponse(200, "{\"name\":\"operations/op1\",\"done\":true}");
    ApiResponse sess200 =
        mockApiResponse(200, mockSessionJson("s1", "2024-12-12T12:12:12.123456Z"));

    when(mockApiClient.request(
            eq("POST"),
            eq("reasoningEngines/123/sessions?sessionId=s1"),
            eq("{\"userId\":\"user\"}")))
        .thenReturn(postResp);
    when(mockApiClient.request(eq("GET"), eq("operations/op1"), eq("")))
        .thenReturn(opPending)
        .thenReturn(opDone);
    when(mockApiClient.request(eq("GET"), eq("reasoningEngines/123/sessions/s1"), eq("")))
        .thenReturn(sess200);

    Session createdSession =
        vertexAiSessionService.createSession("123", "user", (Map<String, Object>) null, "s1")
            .blockingGet();

    assertThat(createdSession.id()).isEqualTo("s1");
    verify(mockApiClient, times(2)).request(eq("GET"), eq("operations/op1"), eq(""));
  }

  @Test
  public void createSession_whenOperationOmitsDoneField_pollsUntilDoneTrue() {
    ApiResponse postResp =
        mockApiResponse(
            200,
            "{\"name\":\"projects/p/locations/l/reasoningEngines/123/sessions/s2/"
                + "operations/op2\"}");
    ApiResponse opMissingDone = mockApiResponse(200, "{\"name\":\"operations/op2\"}");
    ApiResponse opDone = mockApiResponse(200, "{\"name\":\"operations/op2\",\"done\":true}");
    ApiResponse sess200 =
        mockApiResponse(200, mockSessionJson("s2", "2024-12-12T12:12:12.123456Z"));

    when(mockApiClient.request(
            eq("POST"),
            eq("reasoningEngines/123/sessions?sessionId=s2"),
            eq("{\"userId\":\"user\"}")))
        .thenReturn(postResp);
    when(mockApiClient.request(eq("GET"), eq("operations/op2"), eq("")))
        .thenReturn(opMissingDone)
        .thenReturn(opDone);
    when(mockApiClient.request(eq("GET"), eq("reasoningEngines/123/sessions/s2"), eq("")))
        .thenReturn(sess200);

    Session createdSession =
        vertexAiSessionService.createSession("123", "user", (Map<String, Object>) null, "s2")
            .blockingGet();

    assertThat(createdSession.id()).isEqualTo("s2");
    verify(mockApiClient, times(2)).request(eq("GET"), eq("operations/op2"), eq(""));
  }

  @Test
  public void createSession_whenOperationNeverCompletes_throwsTimeoutException()
      throws InterruptedException {
    ApiResponse postResp =
        mockApiResponse(
            200,
            "{\"name\":\"projects/p/locations/l/reasoningEngines/123/sessions/s3/"
                + "operations/op3\"}");
    when(mockApiClient.request(
            eq("POST"),
            eq("reasoningEngines/123/sessions?sessionId=s3"),
            eq("{\"userId\":\"user\"}")))
        .thenReturn(postResp);
    when(mockApiClient.request(eq("GET"), eq("operations/op3"), eq("")))
        .thenAnswer(inv -> mockApiResponse(200, "{\"name\":\"operations/op3\",\"done\":false}"));

    vertexAiSessionService
        .createSession("123", "user", (Map<String, Object>) null, "s3")
        .test()
        .await()
        .assertError(TimeoutException.class);

    verify(mockApiClient, times(5)).request(eq("GET"), eq("operations/op3"), eq(""));
  }
}
