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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.sessions.InMemorySessionService.DuplicateSessionIdBehavior;
import io.reactivex.rxjava3.core.Single;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link InMemorySessionService}. */
@RunWith(JUnit4.class)
public final class InMemorySessionServiceTest {

  @Test
  public void lifecycle_noSession() {
    InMemorySessionService sessionService = new InMemorySessionService();

    assertThat(
            sessionService
                .getSession("app-name", "user-id", "session-id", Optional.empty())
                .blockingGet())
        .isNull();

    assertThat(sessionService.listSessions("app-name", "user-id").blockingGet().sessions())
        .isEmpty();

    assertThat(
            sessionService.listEvents("app-name", "user-id", "session-id").blockingGet().events())
        .isEmpty();
  }

  @Test
  public void readMisses_doNotAllocateInternalMaps() throws Exception {
    InMemorySessionService service = new InMemorySessionService();

    Object unused = service.getSession("app", "user", "missing", Optional.empty()).blockingGet();
    unused = service.listSessions("app", "user").blockingGet();
    unused = service.listEvents("app", "user", "missing").blockingGet();

    assertThat(getInternalMap(service, "sessions")).isEmpty();
    assertThat(getInternalMap(service, "appState")).isEmpty();
    assertThat(getInternalMap(service, "userState")).isEmpty();

    Session session = service.createSession("app", "user-1").blockingGet();
    unused = service.getSession("app", "user-2", "missing", Optional.empty()).blockingGet();
    unused = service.listSessions("app", "user-2").blockingGet();
    unused = service.listEvents("app", "user-2", "missing").blockingGet();
    unused = service.getSession("app", "user-1", "missing", Optional.empty()).blockingGet();
    unused = service.listEvents("app", "user-1", "missing").blockingGet();

    Map<?, ?> users = (Map<?, ?>) getInternalMap(service, "sessions").get("app");
    assertThat(users.keySet()).containsExactly("user-1");
    assertThat(((Map<?, ?>) users.get("user-1")).keySet()).containsExactly(session.id());
    assertThat(getInternalMap(service, "appState")).isEmpty();
    assertThat(getInternalMap(service, "userState")).isEmpty();
  }

  @Test
  public void sessionLifecycleWithoutGlobalState_doesNotAllocateStateMaps() throws Exception {
    InMemorySessionService service = new InMemorySessionService();
    Session session = service.createSession("app", "user").blockingGet();
    Object unused =
        service.appendEvent(session, stateEvent(Map.of("local", "value"))).blockingGet();
    unused = service.getSession("app", "user", session.id(), Optional.empty()).blockingGet();
    unused = service.listSessions("app", "user").blockingGet();
    unused = service.listEvents("app", "user", session.id()).blockingGet();
    service.deleteSession("app", "user", session.id()).blockingAwait();
    unused = service.getSession("app", "user", session.id(), Optional.empty()).blockingGet();

    assertThat(getInternalMap(service, "sessions")).isEmpty();
    assertThat(getInternalMap(service, "appState")).isEmpty();
    assertThat(getInternalMap(service, "userState")).isEmpty();
  }

  @Test
  public void appendEvent_removeAbsentGlobalState_doesNotAllocateStateMaps() throws Exception {
    InMemorySessionService service = new InMemorySessionService();
    Session first = service.createSession("app", "user-1").blockingGet();
    var unused =
        service
            .appendEvent(
                first,
                stateEvent(
                    Map.of(
                        State.APP_PREFIX + "missing",
                        State.REMOVED,
                        State.USER_PREFIX + "missing",
                        State.REMOVED)))
            .blockingGet();

    assertThat(getInternalMap(service, "appState")).isEmpty();
    assertThat(getInternalMap(service, "userState")).isEmpty();

    unused =
        service
            .appendEvent(
                first,
                stateEvent(
                    Map.of(State.APP_PREFIX + "k", "shared", State.USER_PREFIX + "k", "private")))
            .blockingGet();
    Session second = service.createSession("app", "user-2").blockingGet();
    unused =
        service
            .appendEvent(second, stateEvent(Map.of(State.USER_PREFIX + "missing", State.REMOVED)))
            .blockingGet();

    Map<?, ?> users = (Map<?, ?>) getInternalMap(service, "userState").get("app");
    assertThat(users).containsExactly("user-1", Map.of("k", "private"));
    assertThat(second.state()).containsExactly(State.APP_PREFIX + "k", "shared");
  }

  @Test
  public void appendEvent_removeExistingGlobalState_removesKeyWithoutAffectingSiblings() {
    InMemorySessionService service = new InMemorySessionService();
    Session session = service.createSession("app", "user").blockingGet();
    String app1 = State.APP_PREFIX + "k1";
    String app2 = State.APP_PREFIX + "k2";
    String user1 = State.USER_PREFIX + "k1";
    String user2 = State.USER_PREFIX + "k2";
    var unused =
        service
            .appendEvent(
                session, stateEvent(Map.of(app1, "a1", app2, "a2", user1, "u1", user2, "u2")))
            .blockingGet();
    unused =
        service
            .appendEvent(session, stateEvent(Map.of(app1, State.REMOVED, user1, State.REMOVED)))
            .blockingGet();

    Session retrieved =
        service.getSession("app", "user", session.id(), Optional.empty()).blockingGet();
    assertThat(retrieved.state()).containsExactly(app2, "a2", user2, "u2");
    Session fresh = service.createSession("app", "user").blockingGet();
    assertThat(fresh.state()).containsExactly(app2, "a2", user2, "u2");

    unused =
        service
            .appendEvent(session, stateEvent(Map.of(app2, State.REMOVED, user2, State.REMOVED)))
            .blockingGet();
    assertThat(service.createSession("app", "user").blockingGet().state()).isEmpty();
  }

  private static Event stateEvent(Map<String, Object> delta) {
    return Event.builder().actions(EventActions.builder().stateDelta(delta).build()).build();
  }

  private static Map<?, ?> getInternalMap(InMemorySessionService service, String name)
      throws ReflectiveOperationException {
    Field field = InMemorySessionService.class.getDeclaredField(name);
    field.setAccessible(true);
    return (Map<?, ?>) field.get(service);
  }

  @Test
  public void lifecycle_createSession() {
    InMemorySessionService sessionService = new InMemorySessionService();

    Single<Session> sessionSingle = sessionService.createSession("app-name", "user-id");

    Session session = sessionSingle.blockingGet();

    assertThat(session.id()).isNotNull();
    assertThat(session.appName()).isEqualTo("app-name");
    assertThat(session.userId()).isEqualTo("user-id");
    assertThat(session.state()).isEmpty();
  }

  @Test
  public void createSession_withDuplicateBehaviorAndProviders_usesBoth() {
    InMemorySessionService sessionService =
        new InMemorySessionService(
            DuplicateSessionIdBehavior.REJECT,
            () -> Instant.ofEpochMilli(1234L),
            () -> "fixed-session-id");

    Session session = sessionService.createSession("app-name", "user-id").blockingGet();
    Single<Session> duplicate = sessionService.createSession("app-name", "user-id");

    assertThat(session.id()).isEqualTo("fixed-session-id");
    assertThat(session.lastUpdateTime()).isEqualTo(Instant.ofEpochMilli(1234L));
    SessionException exception = assertThrows(SessionException.class, duplicate::blockingGet);
    assertThat(exception).hasMessageThat().isEqualTo(SessionException.SESSION_ALREADY_EXISTS);
  }

  @Test
  public void lifecycle_getSession() {
    InMemorySessionService sessionService = new InMemorySessionService();

    Session session = sessionService.createSession("app-name", "user-id").blockingGet();

    Session retrievedSession =
        sessionService
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();

    assertThat(retrievedSession).isNotNull();
    assertThat(retrievedSession.id()).isEqualTo(session.id());
  }

  @Test
  public void lifecycle_listSessions() {
    InMemorySessionService sessionService = new InMemorySessionService();

    Session session =
        sessionService
            .createSession("app-name", "user-id", new HashMap<>(), "session-1")
            .blockingGet();

    ConcurrentMap<String, Object> stateDelta = new ConcurrentHashMap<>();
    stateDelta.put("sessionKey", "sessionValue");
    stateDelta.put("_app_appKey", "appValue");
    stateDelta.put("_user_userKey", "userValue");
    stateDelta.put("temp:tempKey", "tempValue");

    Event event =
        Event.builder().actions(EventActions.builder().stateDelta(stateDelta).build()).build();

    var unused = sessionService.appendEvent(session, event).blockingGet();

    ListSessionsResponse response =
        sessionService.listSessions(session.appName(), session.userId()).blockingGet();
    Session listedSession = response.sessions().get(0);

    assertThat(response.sessions()).hasSize(1);
    assertThat(listedSession.id()).isEqualTo(session.id());
    assertThat(listedSession.events()).isEmpty();
    assertThat(listedSession.state()).containsEntry("sessionKey", "sessionValue");
    assertThat(listedSession.state()).containsEntry("_app_appKey", "appValue");
    assertThat(listedSession.state()).containsEntry("_user_userKey", "userValue");
    assertThat(listedSession.state()).containsEntry("temp:tempKey", "tempValue");
  }

  @Test
  public void lifecycle_deleteSession() {
    InMemorySessionService sessionService = new InMemorySessionService();

    Session session = sessionService.createSession("app-name", "user-id").blockingGet();

    sessionService.deleteSession(session.appName(), session.userId(), session.id()).blockingAwait();

    assertThat(
            sessionService
                .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
                .blockingGet())
        .isNull();
  }

  @Test
  public void appendEvent_updatesSessionState() {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();

    ConcurrentMap<String, Object> stateDelta = new ConcurrentHashMap<>();
    stateDelta.put("sessionKey", "sessionValue");
    stateDelta.put("_app_appKey", "appValue");
    stateDelta.put("_user_userKey", "userValue");
    stateDelta.put("temp:tempKey", "tempValue");

    Event event =
        Event.builder().actions(EventActions.builder().stateDelta(stateDelta).build()).build();

    var unused = sessionService.appendEvent(session, event).blockingGet();

    // After appendEvent, session state in memory should contain session-specific state from delta
    // and merged global state.
    assertThat(session.state()).containsEntry("sessionKey", "sessionValue");
    assertThat(session.state()).containsEntry("_app_appKey", "appValue");
    assertThat(session.state()).containsEntry("_user_userKey", "userValue");
    assertThat(session.state()).containsEntry("temp:tempKey", "tempValue");

    // getSession should return session with merged state.
    Session retrievedSession =
        sessionService
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(retrievedSession.state()).containsEntry("sessionKey", "sessionValue");
    assertThat(retrievedSession.state()).containsEntry("_app_appKey", "appValue");
    assertThat(retrievedSession.state()).containsEntry("_user_userKey", "userValue");
    assertThat(retrievedSession.state()).containsEntry("temp:tempKey", "tempValue");
  }

  @Test
  public void appendEvent_removesState() {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();

    ConcurrentMap<String, Object> stateDeltaAdd = new ConcurrentHashMap<>();
    stateDeltaAdd.put("sessionKey", "sessionValue");
    stateDeltaAdd.put("_app_appKey", "appValue");
    stateDeltaAdd.put("_user_userKey", "userValue");
    stateDeltaAdd.put("temp:tempKey", "tempValue");

    Event eventAdd =
        Event.builder().actions(EventActions.builder().stateDelta(stateDeltaAdd).build()).build();

    var unused = sessionService.appendEvent(session, eventAdd).blockingGet();

    // Verify state is added
    Session retrievedSessionAdd =
        sessionService
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(retrievedSessionAdd.state()).containsEntry("sessionKey", "sessionValue");
    assertThat(retrievedSessionAdd.state()).containsEntry("_app_appKey", "appValue");
    assertThat(retrievedSessionAdd.state()).containsEntry("_user_userKey", "userValue");
    assertThat(retrievedSessionAdd.state()).containsEntry("temp:tempKey", "tempValue");

    // Prepare and append event to remove state
    ConcurrentMap<String, Object> stateDeltaRemove = new ConcurrentHashMap<>();
    stateDeltaRemove.put("sessionKey", State.REMOVED);
    stateDeltaRemove.put("_app_appKey", State.REMOVED);
    stateDeltaRemove.put("_user_userKey", State.REMOVED);
    stateDeltaRemove.put("temp:tempKey", State.REMOVED);

    Event eventRemove =
        Event.builder()
            .actions(EventActions.builder().stateDelta(stateDeltaRemove).build())
            .build();

    unused = sessionService.appendEvent(session, eventRemove).blockingGet();

    // Verify state is removed
    Session retrievedSessionRemove =
        sessionService
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(retrievedSessionRemove.state()).doesNotContainKey("sessionKey");
    assertThat(retrievedSessionRemove.state()).doesNotContainKey("_app_appKey");
    assertThat(retrievedSessionRemove.state()).doesNotContainKey("_user_userKey");
    assertThat(retrievedSessionRemove.state()).doesNotContainKey("temp:tempKey");
  }

  @Test
  public void appendEvent_updatesSessionTimestampWithFractionalSeconds() {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();

    // Add an event with a timestamp that contains a fractional second
    Event eventAdd = Event.builder().timestamp(5500).build();
    var unused = sessionService.appendEvent(session, eventAdd).blockingGet();

    // Verify the last modified timestamp contains a fractional second
    Session retrievedSession =
        sessionService
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(retrievedSession.lastUpdateTime()).isEqualTo(Instant.ofEpochSecond(5, 500000000L));
  }

  @Test
  public void sequentialAgents_shareTempState() {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();

    // Agent 1 writes to temp state
    ConcurrentMap<String, Object> stateDelta1 = new ConcurrentHashMap<>();
    stateDelta1.put("temp:agent1_output", "data");
    Event event1 =
        Event.builder().actions(EventActions.builder().stateDelta(stateDelta1).build()).build();
    var unused = sessionService.appendEvent(session, event1).blockingGet();

    // Verify agent 1 output is in session state
    assertThat(session.state()).containsEntry("temp:agent1_output", "data");

    // Agent 2 reads "agent1_output", processes it, writes "agent2_output", and removes
    // "agent1_output"
    ConcurrentMap<String, Object> stateDelta2 = new ConcurrentHashMap<>();
    stateDelta2.put("temp:agent2_output", "processed_data");
    stateDelta2.put("temp:agent1_output", State.REMOVED);
    Event event2 =
        Event.builder().actions(EventActions.builder().stateDelta(stateDelta2).build()).build();
    unused = sessionService.appendEvent(session, event2).blockingGet();

    // Verify final state after agent 2 processing
    Session retrievedSession =
        sessionService
            .getSession(session.appName(), session.userId(), session.id(), Optional.empty())
            .blockingGet();
    assertThat(retrievedSession.state()).doesNotContainKey("temp:agent1_output");
    assertThat(retrievedSession.state()).containsEntry("temp:agent2_output", "processed_data");
  }

  @Test
  public void deleteSession_cleansUpEmptyParentMaps() throws Exception {
    InMemorySessionService sessionService = new InMemorySessionService();

    Session session = sessionService.createSession("app-name", "user-id").blockingGet();

    sessionService.deleteSession(session.appName(), session.userId(), session.id()).blockingAwait();

    // Use reflection to access the private 'sessions' field
    Field field = InMemorySessionService.class.getDeclaredField("sessions");
    field.setAccessible(true);
    ConcurrentMap<?, ?> sessions = (ConcurrentMap<?, ?>) field.get(sessionService);

    // After deleting the only session for "user-id" under "app-name",
    // both the userId map and the appName map should have been removed
    assertThat(sessions).isEmpty();
  }

  @Test
  public void deleteSession_doesNotRemoveUserMapWhenOtherSessionsExist() throws Exception {
    InMemorySessionService sessionService = new InMemorySessionService();

    Session session1 = sessionService.createSession("app-name", "user-id").blockingGet();
    Session session2 = sessionService.createSession("app-name", "user-id").blockingGet();

    // Delete only one of the two sessions
    sessionService
        .deleteSession(session1.appName(), session1.userId(), session1.id())
        .blockingAwait();

    // session2 should still be retrievable
    assertThat(
            sessionService
                .getSession(session2.appName(), session2.userId(), session2.id(), Optional.empty())
                .blockingGet())
        .isNotNull();

    // The userId entry should still exist (not pruned) because session2 remains
    Field field = InMemorySessionService.class.getDeclaredField("sessions");
    field.setAccessible(true);
    @SuppressWarnings("unchecked")
    ConcurrentMap<String, ConcurrentMap<String, ConcurrentMap<String, ?>>> sessions =
        (ConcurrentMap<String, ConcurrentMap<String, ConcurrentMap<String, ?>>>)
            field.get(sessionService);

    assertThat(sessions.get("app-name")).isNotNull();
    assertThat(sessions.get("app-name").get("user-id")).isNotNull();
    assertThat(sessions.get("app-name").get("user-id")).hasSize(1);
  }

  @Test
  public void getSession_numRecentEventsAndAfterTimestamp_appliesBothFilters() {
    InMemorySessionService sessionService = new InMemorySessionService();
    Session session = sessionService.createSession("app", "user").blockingGet();
    for (long ts : new long[] {100, 200, 300, 400, 500}) {
      var unused =
          sessionService.appendEvent(session, Event.builder().timestamp(ts).build()).blockingGet();
    }
    GetSessionConfig config =
        GetSessionConfig.builder()
            .numRecentEvents(4)
            .afterTimestamp(Instant.ofEpochMilli(300))
            .build();

    Session retrieved =
        sessionService.getSession("app", "user", session.id(), Optional.of(config)).blockingGet();

    // numRecentEvents keeps 200..500, then afterTimestamp drops 200; the pre-fix code kept 200.
    assertThat(retrieved.events().stream().map(Event::timestamp))
        .containsExactly(300L, 400L, 500L)
        .inOrder();
  }

  @Test
  public void createSession_duplicateSessionId_byDefaultReplacesExistingSession() {
    InMemorySessionService sessionService = new InMemorySessionService();
    Map<String, Object> state = new HashMap<>();
    state.put("sessionKey", "sessionValue");
    Session session = sessionService.createSession("app", "user", state, "session1").blockingGet();
    var unused =
        sessionService.appendEvent(session, Event.builder().timestamp(100).build()).blockingGet();

    Session replacement =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();

    assertThat(replacement.events()).isEmpty();
    assertThat(replacement.state()).doesNotContainKey("sessionKey");
    Session retrieved =
        sessionService.getSession("app", "user", "session1", Optional.empty()).blockingGet();
    assertThat(retrieved.events()).isEmpty();
    assertThat(retrieved.state()).doesNotContainKey("sessionKey");
  }

  @Test
  public void createSession_duplicateSessionId_whenRejecting_errorsAndKeepsExistingSession() {
    InMemorySessionService sessionService =
        new InMemorySessionService(DuplicateSessionIdBehavior.REJECT);
    Map<String, Object> state = new HashMap<>();
    state.put("sessionKey", "sessionValue");
    Session session = sessionService.createSession("app", "user", state, "session1").blockingGet();
    var unused =
        sessionService.appendEvent(session, Event.builder().timestamp(100).build()).blockingGet();

    Single<Session> duplicate =
        sessionService.createSession("app", "user", new HashMap<>(), "session1");

    SessionException exception = assertThrows(SessionException.class, duplicate::blockingGet);
    assertThat(exception).hasMessageThat().isEqualTo(SessionException.SESSION_ALREADY_EXISTS);
    Session retrieved =
        sessionService.getSession("app", "user", "session1", Optional.empty()).blockingGet();
    assertThat(retrieved.events().stream().map(Event::timestamp)).containsExactly(100L);
    assertThat(retrieved.state()).containsEntry("sessionKey", "sessionValue");
  }

  @Test
  public void createSession_distinctSessionIds_whenRejecting_createsBoth() {
    InMemorySessionService sessionService =
        new InMemorySessionService(DuplicateSessionIdBehavior.REJECT);

    Session first =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();
    Session second =
        sessionService.createSession("app", "user", new HashMap<>(), "session2").blockingGet();

    assertThat(first.id()).isEqualTo("session1");
    assertThat(second.id()).isEqualTo("session2");
    assertThat(sessionService.listSessions("app", "user").blockingGet().sessions()).hasSize(2);
  }

  @Test
  public void createSession_afterDelete_whenRejecting_reusesTheSameId() {
    InMemorySessionService sessionService =
        new InMemorySessionService(DuplicateSessionIdBehavior.REJECT);
    var unused =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();
    sessionService.deleteSession("app", "user", "session1").blockingAwait();

    Session recreated =
        sessionService.createSession("app", "user", new HashMap<>(), "session1").blockingGet();

    assertThat(recreated.id()).isEqualTo("session1");
  }

  @Test
  public void createSession_sameSessionIdDifferentUser_whenRejecting_isAllowed() {
    InMemorySessionService sessionService =
        new InMemorySessionService(DuplicateSessionIdBehavior.REJECT);
    var unused =
        sessionService.createSession("app", "user-a", new HashMap<>(), "session1").blockingGet();

    Session other =
        sessionService.createSession("app", "user-b", new HashMap<>(), "session1").blockingGet();

    assertThat(other.id()).isEqualTo("session1");
    assertThat(other.userId()).isEqualTo("user-b");
  }
}
