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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.utils.Constants;
import com.google.api.core.ApiFutures;
import com.google.api.gax.grpc.GrpcStatusCode;
import com.google.api.gax.rpc.AlreadyExistsException;
import com.google.api.gax.rpc.PermissionDeniedException;
import com.google.api.gax.rpc.UnavailableException;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Query;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.firestore.QuerySnapshot;
import com.google.cloud.firestore.SetOptions;
import com.google.cloud.firestore.WriteBatch;
import com.google.cloud.firestore.WriteResult;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.FieldPath;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.grpc.Status;
import io.reactivex.rxjava3.observers.TestObserver;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Test class for {@link FirestoreSessionService}. */
@ExtendWith(MockitoExtension.class)
public class FirestoreSessionServiceTest {

  // Constants for easier testing
  private static final String APP_NAME = "test-app";
  private static final String USER_ID = "test-user-id";
  private static final String SESSION_ID = "test-session-id";
  private static final String EVENT_ID = "test-event-id";
  private static final Instant NOW = Instant.now();

  @Mock private Firestore mockDb;
  @Mock private CollectionReference mockRootCollection;
  @Mock private CollectionReference mockSessionsCollection;
  @Mock private CollectionReference mockEventsCollection;
  @Mock private CollectionReference mockAppStateCollection;
  @Mock private CollectionReference mockUserStateRootCollection;
  @Mock private CollectionReference mockUserStateUsersCollection;
  @Mock private DocumentReference mockUserDocRef;
  @Mock private DocumentReference mockSessionDocRef;
  @Mock private DocumentReference mockEventDocRef;
  @Mock private DocumentReference mockAppStateDocRef;
  @Mock private DocumentReference mockUserStateAppDocRef;
  @Mock private DocumentReference mockUserStateUserDocRef;
  @Mock private DocumentSnapshot mockSessionSnapshot;
  @Mock private DocumentSnapshot mockAppStateSnapshot;
  @Mock private DocumentSnapshot mockUserStateSnapshot;
  @Mock private QueryDocumentSnapshot mockEventSnapshot;
  @Mock private Query mockQuery;
  @Mock private QuerySnapshot mockQuerySnapshot;
  @Mock private WriteResult mockWriteResult;
  @Mock private WriteBatch mockWriteBatch;
  @Captor private ArgumentCaptor<Map<String, Object>> sessionDataCaptor;

  private FirestoreSessionService sessionService;

  /** Sets up the FirestoreSessionService and common mock behaviors before each test. */
  @BeforeEach
  public void setup() {
    sessionService = new FirestoreSessionService(mockDb);

    // Mock the chain of calls for session and event retrieval
    lenient()
        .when(mockDb.collection(Constants.ROOT_COLLECTION_NAME))
        .thenReturn(mockRootCollection);
    lenient().when(mockRootCollection.document(USER_ID)).thenReturn(mockUserDocRef);
    lenient()
        .when(mockUserDocRef.collection(Constants.SESSION_COLLECTION_NAME))
        .thenReturn(mockSessionsCollection);
    lenient()
        .when(mockSessionDocRef.collection(Constants.EVENTS_SUBCOLLECTION_NAME))
        .thenReturn(mockEventsCollection);
    lenient().when(mockEventsCollection.orderBy(Constants.KEY_TIMESTAMP)).thenReturn(mockQuery);

    // Mock state collections with distinct mocks for each collection
    lenient()
        .when(mockDb.collection(Constants.APP_STATE_COLLECTION))
        .thenReturn(mockAppStateCollection);
    lenient().when(mockAppStateCollection.document(anyString())).thenReturn(mockAppStateDocRef);
    lenient()
        .when(mockAppStateDocRef.get())
        .thenReturn(ApiFutures.immediateFuture(mockAppStateSnapshot));
    lenient().when(mockAppStateSnapshot.exists()).thenReturn(false);

    lenient()
        .when(mockDb.collection(Constants.USER_STATE_COLLECTION))
        .thenReturn(mockUserStateRootCollection);
    lenient()
        .when(mockUserStateRootCollection.document(anyString()))
        .thenReturn(mockUserStateAppDocRef);
    lenient()
        .when(mockUserStateAppDocRef.collection(anyString()))
        .thenReturn(mockUserStateUsersCollection);
    lenient()
        .when(mockUserStateUsersCollection.document(anyString()))
        .thenReturn(mockUserStateUserDocRef);
    lenient()
        .when(mockUserStateUserDocRef.get())
        .thenReturn(ApiFutures.immediateFuture(mockUserStateSnapshot));
    lenient().when(mockUserStateSnapshot.exists()).thenReturn(false);
    // Default mock for writes
    lenient()
        .when(mockSessionDocRef.create(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    lenient()
        .when(mockSessionDocRef.update(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    lenient()
        .when(mockSessionDocRef.update(anyString(), any()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    lenient()
        .when(mockSessionDocRef.delete())
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    lenient()
        .when(mockEventDocRef.set(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    lenient()
        .when(mockAppStateDocRef.set(anyMap(), any(SetOptions.class)))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    lenient()
        .when(mockUserStateUserDocRef.set(anyMap(), any(SetOptions.class)))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    // Mock for batch operations in deleteSession
    lenient().when(mockDb.batch()).thenReturn(mockWriteBatch);
    lenient()
        .when(mockWriteBatch.commit())
        .thenReturn(ApiFutures.immediateFuture(ImmutableList.of(mockWriteResult)));
  }

  /** Tests that getSession returns the expected Session when it exists in Firestore. */
  @Test
  void getSession_sessionExists_returnsSession() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id",
                SESSION_ID,
                "appName",
                APP_NAME,
                "userId",
                USER_ID,
                "updateTime",
                NOW.toString(),
                "state",
                Collections.emptyMap()));
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(Collections.emptyList());

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertNoErrors();
    testObserver.assertValue(
        session -> {
          assertThat(session.id()).isEqualTo(SESSION_ID);
          assertThat(session.userId()).isEqualTo(USER_ID);
          return true;
        });
  }

  /** Tests that getSession emits an error when the session does not exist. */
  @Test
  void getSession_sessionDoesNotExist_emitsError() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(false);

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();

    // Assert
    testObserver.assertError(SessionNotFoundException.class);
  }

  /** Tests that getSession returns Maybe.empty() when the session exists but has null data. */
  @Test
  void getSession_sessionExistsWithNullData_returnsEmpty() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getData()).thenReturn(null);

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();

    // Assert
    testObserver.assertNoErrors();
    testObserver.assertComplete();
    testObserver.assertNoValues();
  }

  /** Tests that getSession returns Maybe.empty() when the session exists but has empty data. */
  @Test
  void getSession_withNumRecentEvents_appliesLimitToQuery() {
    // Arrange
    int numEvents = 5;
    GetSessionConfig config = GetSessionConfig.builder().numRecentEvents(numEvents).build();

    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id", SESSION_ID,
                "appName", APP_NAME,
                "userId", USER_ID,
                "updateTime", NOW.toString(),
                "state", Collections.emptyMap()));
    when(mockQuery.limitToLast(numEvents)).thenReturn(mockQuery); // Mock the limit call
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(Collections.emptyList());

    // Act
    sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.of(config)).test();

    // Assert
    verify(mockQuery).limitToLast(numEvents);
  }

  /** Tests that getSession queries from the same second for a whole-second afterTimestamp. */
  @Test
  void getSession_withAfterTimestampOnWholeSecond_queriesFromThatSecond() {
    assertAfterTimestampQueriesFrom(
        Instant.parse("2026-10-10T05:00:05Z"), "2026-10-10T05:00:05.000Z");
  }

  /** Tests that getSession queries from the same millisecond for a whole-millisecond cursor. */
  @Test
  void getSession_withAfterTimestampOnMillisecond_queriesFromThatMillisecond() {
    assertAfterTimestampQueriesFrom(
        Instant.parse("2026-10-10T05:00:05.200Z"), "2026-10-10T05:00:05.200Z");
  }

  /** Tests that getSession rounds a sub-millisecond afterTimestamp up to the next millisecond. */
  @Test
  void getSession_withAfterTimestampWithinMillisecond_queriesFromNextMillisecond() {
    assertAfterTimestampQueriesFrom(
        Instant.parse("2026-10-10T05:00:05.200300Z"), "2026-10-10T05:00:05.201Z");
  }

  /** Tests that getSession still queries events at the latest timestamp an event can have. */
  @Test
  void getSession_withAfterTimestampAtLatestEventTimestamp_queriesEvents() {
    // Arrange
    stubSessionDocument();
    stubEventsQuery();
    GetSessionConfig config =
        GetSessionConfig.builder().afterTimestamp(Instant.ofEpochMilli(Long.MAX_VALUE)).build();

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.of(config)).test();

    // Assert
    testObserver.assertNoErrors();
    testObserver.assertComplete();
    verify(mockQuery).get();
  }

  /** Tests that getSession returns no events for an afterTimestamp later than any event. */
  @Test
  void getSession_withAfterTimestampPastLatestEventTimestamp_returnsSessionWithoutEvents() {
    assertAfterTimestampReturnsNoEvents(Instant.ofEpochMilli(Long.MAX_VALUE).plusNanos(1));
  }

  /** Tests that getSession returns no events, like InMemorySessionService, for Instant.MAX. */
  @Test
  void getSession_withAfterTimestampAtInstantMax_returnsSessionWithoutEvents() {
    assertAfterTimestampReturnsNoEvents(Instant.MAX);
  }

  private void assertAfterTimestampQueriesFrom(Instant afterTimestamp, String storedCursor) {
    // Arrange
    stubSessionDocument();
    stubEventsQuery();
    GetSessionConfig config = GetSessionConfig.builder().afterTimestamp(afterTimestamp).build();

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.of(config)).test();

    // Assert
    testObserver.assertNoErrors();
    testObserver.assertComplete();
    testObserver.assertValue(session -> session.id().equals(SESSION_ID));
    verify(mockQuery).whereGreaterThanOrEqualTo(Constants.KEY_TIMESTAMP, storedCursor);
  }

  private void assertAfterTimestampReturnsNoEvents(Instant afterTimestamp) {
    // Arrange
    stubSessionDocument();
    GetSessionConfig config = GetSessionConfig.builder().afterTimestamp(afterTimestamp).build();

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.of(config)).test();

    // Assert
    testObserver.assertNoErrors();
    testObserver.assertComplete();
    testObserver.assertValue(
        session -> session.id().equals(SESSION_ID) && session.events().isEmpty());
    verify(mockQuery, never()).get();
  }

  private void stubSessionDocument() {
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id", SESSION_ID,
                "appName", APP_NAME,
                "userId", USER_ID,
                "updateTime", NOW.toString(),
                "state", Collections.emptyMap()));
  }

  private void stubEventsQuery() {
    when(mockQuery.whereGreaterThanOrEqualTo(eq(Constants.KEY_TIMESTAMP), anyString()))
        .thenReturn(mockQuery);
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(Collections.emptyList());
  }

  /** Tests that getSession returns events in time order even if they were stored out of order. */
  @Test
  void getSession_eventsStoredOutOfOrder_returnsEventsInTimeOrder() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id", SESSION_ID,
                "appName", APP_NAME,
                "userId", USER_ID,
                "updateTime", NOW.toString(),
                "state", Collections.emptyMap()));
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    // Timestamps written before they had fixed millisecond digits, in Firestore's text order.
    ImmutableList<QueryDocumentSnapshot> eventDocs =
        ImmutableList.of(
            eventSnapshot("2026-10-10T05:00:05.400Z"), eventSnapshot("2026-10-10T05:00:05Z"));
    when(mockQuerySnapshot.getDocuments()).thenReturn(eventDocs);

    // Act
    Session session =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).blockingGet();

    // Assert
    assertThat(session.events().stream().map(Event::timestamp).toList())
        .containsExactly(
            Instant.parse("2026-10-10T05:00:05Z").toEpochMilli(),
            Instant.parse("2026-10-10T05:00:05.400Z").toEpochMilli())
        .inOrder();
  }

  // --- createSession Tests ---

  /** Tests that createSession creates a new session with the specified session ID. */
  @Test
  void createSession_withSessionId_returnsNewSession() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    // Act
    TestObserver<Session> testObserver =
        sessionService
            .createSession(APP_NAME, USER_ID, new ConcurrentHashMap<>(), SESSION_ID)
            .test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(
        session -> {
          assertThat(session.id()).isEqualTo(SESSION_ID);
          return true;
        });
    verify(mockSessionDocRef).create(anyMap());
  }

  /** Tests that createSession draws the generated session ID and update time from the providers. */
  @Test
  void createSession_withInjectedProviders_usesProvidersForIdAndUpdateTime() {
    // Arrange
    FirestoreSessionService providerService =
        new FirestoreSessionService(
            mockDb, () -> Instant.ofEpochMilli(1234L), () -> "fixed-session-id");
    when(mockSessionsCollection.document("fixed-session-id")).thenReturn(mockSessionDocRef);

    // Act
    TestObserver<Session> testObserver =
        providerService.createSession(APP_NAME, USER_ID, new ConcurrentHashMap<>(), null).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(
        session -> {
          assertThat(session.id()).isEqualTo("fixed-session-id");
          assertThat(session.lastUpdateTime()).isEqualTo(Instant.ofEpochMilli(1234L));
          return true;
        });
    verify(mockSessionDocRef).create(sessionDataCaptor.capture());
    assertThat(sessionDataCaptor.getValue())
        .containsEntry(Constants.KEY_UPDATE_TIME, Instant.ofEpochMilli(1234L).toString());
  }

  /** Tests that createSession creates a new session with a generated session ID. */
  @Test
  void createSession_withNullSessionId_generatesNewId() {
    // Arrange
    // Capture the dynamically generated session ID
    ArgumentCaptor<String> sessionIdCaptor = ArgumentCaptor.forClass(String.class);
    when(mockSessionsCollection.document(sessionIdCaptor.capture())).thenReturn(mockSessionDocRef);

    // Act
    TestObserver<Session> testObserver =
        sessionService.createSession(APP_NAME, USER_ID, new ConcurrentHashMap<>(), null).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(
        session -> {
          // Check that the returned session has the same ID that was generated
          assertThat(session.id()).isEqualTo(sessionIdCaptor.getValue());
          // Check that the generated ID looks like a UUID
          assertThat(session.id()).isNotNull();
          assertThat(session.id()).isNotEmpty();
          return true;
        });
    verify(mockSessionDocRef).create(anyMap());
  }

  /** Tests that createSession creates a new session with an empty session ID. */
  @Test
  void createSession_withEmptySessionId_generatesNewId() {
    // Arrange
    ArgumentCaptor<String> sessionIdCaptor = ArgumentCaptor.forClass(String.class);
    when(mockSessionsCollection.document(sessionIdCaptor.capture())).thenReturn(mockSessionDocRef);

    // Act
    TestObserver<Session> testObserver =
        sessionService.createSession(APP_NAME, USER_ID, new ConcurrentHashMap<>(), "  ").test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(
        session -> {
          assertThat(session.id()).isNotNull();
          assertThat(session.id()).isNotEmpty();
          assertThat(session.id()).isNotEqualTo("  ");
          return true;
        });
    verify(mockSessionDocRef).create(anyMap());
  }

  /** Tests that createSession creates a new session with an empty state when null state is */
  @Test
  void createSession_withNullState_createsSessionWithEmptyState() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);

    // Act
    TestObserver<Session> testObserver =
        sessionService.createSession(APP_NAME, USER_ID, null, SESSION_ID).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(
        session -> {
          assertThat(session.state()).isNotNull();
          assertThat(session.state()).isEmpty();
          return true;
        });
  }

  /** Tests that createSession throws NullPointerException when appName is null. */
  @Test
  void createSession_withNullAppName_throwsNullPointerException() {
    sessionService
        .createSession(null, USER_ID, null, SESSION_ID)
        .test()
        .assertError(NullPointerException.class);
  }

  /** Tests that createSession rejects a session ID that is already taken. */
  @Test
  void createSession_withSessionIdAlreadyTaken_failsWithSessionException() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.create(anyMap()))
        .thenReturn(ApiFutures.immediateFailedFuture(alreadyExists()));
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    // Another caller's session, or one written before sessions carried a token.
    when(mockSessionSnapshot.getString(FirestoreSessionService.CREATE_TOKEN_KEY)).thenReturn(null);

    // Act
    TestObserver<Session> testObserver =
        sessionService.createSession(APP_NAME, USER_ID, null, SESSION_ID).test();

    // Assert
    testObserver.assertError(
        e -> {
          assertThat(e).isInstanceOf(SessionException.class);
          assertThat(e).hasMessageThat().isEqualTo(SessionException.SESSION_ALREADY_EXISTS);
          assertThat(e).hasCauseThat().isInstanceOf(AlreadyExistsException.class);
          return true;
        });
  }

  /** Tests that createSession succeeds when a client retry fails on the session's own write. */
  @Test
  void createSession_whenRetryHitsItsOwnWrite_returnsSession() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.create(sessionDataCaptor.capture()))
        .thenReturn(ApiFutures.immediateFailedFuture(alreadyExists()));
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.getString(FirestoreSessionService.CREATE_TOKEN_KEY))
        .thenAnswer(
            unused -> sessionDataCaptor.getValue().get(FirestoreSessionService.CREATE_TOKEN_KEY));

    // Act
    TestObserver<Session> testObserver =
        sessionService.createSession(APP_NAME, USER_ID, null, SESSION_ID).test();

    // Assert
    testObserver.assertComplete();
    testObserver.assertValue(session -> session.id().equals(SESSION_ID));
  }

  /**
   * Tests that a failed read-back after a duplicate is propagated, since it cannot tell whose
   * session exists.
   */
  @Test
  void createSession_whenReadBackFails_propagatesFailure() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.create(anyMap()))
        .thenReturn(ApiFutures.immediateFailedFuture(alreadyExists()));
    when(mockSessionDocRef.get())
        .thenReturn(
            ApiFutures.immediateFailedFuture(
                new UnavailableException(
                    "Service unavailable",
                    /* cause= */ null,
                    GrpcStatusCode.of(Status.Code.UNAVAILABLE),
                    /* retryable= */ true)));

    // Act
    TestObserver<Session> testObserver =
        sessionService.createSession(APP_NAME, USER_ID, null, SESSION_ID).test();

    // Assert
    testObserver.assertError(
        e -> {
          assertThat(e).isInstanceOf(ExecutionException.class);
          assertThat(e).hasCauseThat().isInstanceOf(UnavailableException.class);
          return true;
        });
  }

  /**
   * Tests that a write failure unrelated to a duplicate session ID is propagated rather than
   * reported as one.
   */
  @Test
  void createSession_whenWriteFailsForAnotherReason_propagatesFailure() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.create(anyMap()))
        .thenReturn(
            ApiFutures.immediateFailedFuture(
                new PermissionDeniedException(
                    "Missing or insufficient permissions",
                    /* cause= */ null,
                    GrpcStatusCode.of(Status.Code.PERMISSION_DENIED),
                    /* retryable= */ false)));

    // Act
    TestObserver<Session> testObserver =
        sessionService.createSession(APP_NAME, USER_ID, null, SESSION_ID).test();

    // Assert
    testObserver.assertError(
        e -> {
          assertThat(e).isInstanceOf(ExecutionException.class);
          assertThat(e).hasCauseThat().isInstanceOf(PermissionDeniedException.class);
          return true;
        });
  }

  // --- appendEvent Tests ---
  /** Tests that appendEvent persists the event and updates the session's updateTime. */
  @Test
  @SuppressWarnings("unchecked")
  void appendEvent_persistsEventAndUpdatesSession() {
    // Arrange
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();
    Event event =
        Event.builder()
            .author(Constants.KEY_USER)
            .content(Content.builder().parts(List.of(Part.fromText("hello world"))).build())
            .build();
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    // Add the missing mock for the final session update call
    when(mockSessionDocRef.update(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    // Act
    TestObserver<Event> testObserver = sessionService.appendEvent(session, event).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(event);

    ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockEventDocRef).set(eventCaptor.capture());
    assertThat(eventCaptor.getValue()).containsEntry(Constants.KEY_AUTHOR, USER_ID);
    List<String> keywords = (List<String>) eventCaptor.getValue().get("keywords");
    assertThat(keywords).containsExactly("hello", "world");
  }

  /** Tests that appendEvent writes three fraction digits, so stored timestamps sort as text. */
  @Test
  @SuppressWarnings("unchecked")
  void appendEvent_storesTimestampsWithThreeFractionDigits() {
    // Arrange
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);

    // Act
    for (String time :
        List.of("2026-10-10T05:00:05Z", "2026-10-10T05:00:05.400Z", "2026-10-10T05:00:06Z")) {
      Event event =
          Event.builder().author("agent").timestamp(Instant.parse(time).toEpochMilli()).build();
      sessionService.appendEvent(session, event).blockingGet();
    }

    // Assert
    ArgumentCaptor<Map<String, Object>> eventCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockEventDocRef, times(3)).set(eventCaptor.capture());
    List<String> storedTimestamps =
        eventCaptor.getAllValues().stream()
            .map(data -> (String) data.get(Constants.KEY_TIMESTAMP))
            .toList();
    assertThat(storedTimestamps)
        .containsExactly(
            "2026-10-10T05:00:05.000Z", "2026-10-10T05:00:05.400Z", "2026-10-10T05:00:06.000Z")
        .inOrder();
  }

  /** Tests that appendAndGet correctly serializes and deserializes events with all part types. */
  @Test
  void appendAndGet_withAllPartTypes_serializesAndDeserializesCorrectly() {
    // ARRANGE (Serialization part)
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();

    Event complexEvent =
        Event.builder()
            .author("model")
            .content(
                Content.builder()
                    .parts(
                        ImmutableList.of(
                            Part.fromText("Here are the results."),
                            Part.fromFunctionCall("search_tool", ImmutableMap.of("query", "genai")),
                            Part.fromFunctionResponse(
                                "search_tool", ImmutableMap.of("result", "Google AI")),
                            Part.fromUri("gs://bucket/file.png", "image/png")))
                    .build())
            .build();

    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    when(mockSessionDocRef.update(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    // ACT (Serialization part)
    sessionService.appendEvent(session, complexEvent).test().assertComplete();

    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id", SESSION_ID,
                "appName", APP_NAME,
                "userId", USER_ID,
                "updateTime", NOW.toString(),
                "state", session.state())); // Use the session's state after appendEvent

    // ARRANGE (Deserialization part)
    ArgumentCaptor<Map<String, Object>> eventDataCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockEventDocRef).set(eventDataCaptor.capture());
    // Read back as an event stored before rawEvent, from the other fields.
    Map<String, Object> savedEventData = new HashMap<>(eventDataCaptor.getValue());
    savedEventData.remove(FirestoreSessionService.RAW_EVENT_KEY);

    QueryDocumentSnapshot mockComplexEventSnapshot = mock(QueryDocumentSnapshot.class);
    when(mockComplexEventSnapshot.getData()).thenReturn(savedEventData);

    // Set up mocks for the getSession call right before it's used.
    when(mockQuerySnapshot.getDocuments()).thenReturn(ImmutableList.of(mockComplexEventSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true); // This was the missing mock
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef); // This is the fix
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockEventsCollection.orderBy(Constants.KEY_TIMESTAMP)).thenReturn(mockQuery);
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));

    // ACT & ASSERT (Deserialization part)
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();
    testObserver.awaitCount(1);
    testObserver.assertNoErrors();
    testObserver.assertValue(
        retrievedSession -> {
          assertThat(retrievedSession.events()).hasSize(1);
          Event retrievedEvent = retrievedSession.events().get(0);

          assertThat(retrievedEvent.content().get().parts().get().get(0).text().get())
              .isEqualTo("Here are the results.");
          assertThat(
                  retrievedEvent.content().get().parts().get().get(1).functionCall().get().name())
              .hasValue("search_tool");
          assertThat(
                  retrievedEvent
                      .content()
                      .get()
                      .parts()
                      .get()
                      .get(2)
                      .functionResponse()
                      .get()
                      .name())
              .hasValue("search_tool");
          assertThat(retrievedEvent.content().get().parts().get().get(3).fileData().get().fileUri())
              .hasValue("gs://bucket/file.png");
          assertThat(
                  retrievedEvent.content().get().parts().get().get(3).fileData().get().mimeType())
              .hasValue("image/png");
          return true;
        });
  }

  /** Tests that getSession returns appended events with all their fields. */
  @Test
  @SuppressWarnings("unchecked")
  void appendAndGet_returnsEventsAsAppended() {
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();
    Event question =
        Event.builder()
            .id("event-1")
            .invocationId("invocation-1")
            .author(Constants.KEY_USER)
            .timestamp(1_000L)
            .content(Content.fromParts(Part.fromText("What's the weather in Seoul?")))
            .build();
    Event call =
        Event.builder()
            .id("event-2")
            .invocationId("invocation-1")
            .author("weather_agent")
            .branch("weather_agent")
            .timestamp(2_000L)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        Part.builder()
                            .text("The user wants the weather.")
                            .thought(true)
                            .thoughtSignature(new byte[] {1, 2, 3})
                            .build(),
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder()
                                    .id("call-1")
                                    .name("get_weather")
                                    .args(ImmutableMap.of("city", "Seoul"))
                                    .build())
                            .thoughtSignature(new byte[] {4, 5, 6})
                            .build())
                    .build())
            .build();
    Event result =
        Event.builder()
            .id("event-3")
            .invocationId("invocation-1")
            .author("weather_agent")
            .timestamp(3_000L)
            .content(
                Content.builder()
                    .role("user")
                    .parts(
                        Part.builder()
                            .functionResponse(
                                FunctionResponse.builder()
                                    .id("call-1")
                                    .name("get_weather")
                                    .response(ImmutableMap.of("temp_c", 21))
                                    .build())
                            .build())
                    .build())
            .actions(EventActions.builder().skipSummarization(true).build())
            .build();
    ImmutableList<Event> appended = ImmutableList.of(question, call, result);
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    for (Event event : appended) {
      sessionService.appendEvent(session, event).test().assertComplete();
    }

    // Serve the stored event documents back to getSession.
    ArgumentCaptor<Map<String, Object>> eventDataCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockEventDocRef, times(3)).set(eventDataCaptor.capture());
    List<QueryDocumentSnapshot> eventDocs = new ArrayList<>();
    for (Map<String, Object> eventData : eventDataCaptor.getAllValues()) {
      QueryDocumentSnapshot eventDoc = mock(QueryDocumentSnapshot.class);
      when(eventDoc.getData()).thenReturn(eventData);
      eventDocs.add(eventDoc);
    }
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id",
                SESSION_ID,
                "appName",
                APP_NAME,
                "userId",
                USER_ID,
                "updateTime",
                NOW.toString(),
                "state",
                Collections.emptyMap()));
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(eventDocs);

    List<Event> reloaded =
        sessionService
            .getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty())
            .blockingGet()
            .events();

    // Compared as JSON because Part.equals compares thought signatures by reference.
    assertThat(reloaded.stream().map(Event::toJson).toList())
        .containsExactlyElementsIn(appended.stream().map(Event::toJson).toList())
        .inOrder();
  }

  /** Tests that a tool confirmation request is stored with plain values in its args. */
  @Test
  @SuppressWarnings("unchecked")
  void appendEvent_withToolConfirmationRequest_storesArgsAsPlainValues() {
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();
    FunctionCall toolCall =
        FunctionCall.builder()
            .id("call-1")
            .name("get_weather")
            .args(ImmutableMap.of("city", "Seoul"))
            .build();
    // Shaped like the event Functions.generateRequestConfirmationEvent creates.
    Event confirmationRequest =
        Event.builder()
            .author("weather_agent")
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("call-2")
                                .name("adk_request_confirmation")
                                .args(
                                    ImmutableMap.of(
                                        "originalFunctionCall",
                                        toolCall,
                                        "toolConfirmation",
                                        ToolConfirmation.builder().hint("Approve?").build()))
                                .build())
                        .build()))
            .build();
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);

    sessionService.appendEvent(session, confirmationRequest).test().assertComplete();

    // Firestore cannot encode FunctionCall or ToolConfirmation objects.
    ArgumentCaptor<Map<String, Object>> eventDataCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockEventDocRef).set(eventDataCaptor.capture());
    Map<String, Object> content = (Map<String, Object>) eventDataCaptor.getValue().get("content");
    Map<String, Object> part = ((List<Map<String, Object>>) content.get("parts")).get(0);
    Map<String, Object> args =
        (Map<String, Object>) ((Map<String, Object>) part.get("functionCall")).get("args");
    assertThat(args.get("originalFunctionCall"))
        .isEqualTo(
            ImmutableMap.of(
                "id", "call-1", "name", "get_weather", "args", ImmutableMap.of("city", "Seoul")));
    assertThat((Map<String, Object>) args.get("toolConfirmation"))
        .containsEntry("hint", "Approve?");
  }

  /** A tool return value that Firestore cannot encode, because of its Optional. */
  record Alert(String city, Optional<String> warning) {}

  /** Tests that objects in a tool result are stored as plain values. */
  @Test
  @SuppressWarnings("unchecked")
  void appendEvent_withObjectsInToolResult_storesResultAsPlainValues() {
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();
    // FunctionTool returns {"result": value} for a value it cannot convert to a map, like a list.
    Event toolResult =
        Event.builder()
            .author("weather_agent")
            .content(
                Content.fromParts(
                    Part.fromFunctionResponse(
                        "get_alerts",
                        ImmutableMap.of(
                            "result",
                            ImmutableList.of(new Alert("Seoul", Optional.of("Heavy rain")))))))
            .build();
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);

    sessionService.appendEvent(session, toolResult).test().assertComplete();

    ArgumentCaptor<Map<String, Object>> eventDataCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockEventDocRef).set(eventDataCaptor.capture());
    Map<String, Object> content = (Map<String, Object>) eventDataCaptor.getValue().get("content");
    Map<String, Object> part = ((List<Map<String, Object>>) content.get("parts")).get(0);
    assertThat(((Map<String, Object>) part.get("functionResponse")).get("response"))
        .isEqualTo(
            ImmutableMap.of(
                "result",
                ImmutableList.of(ImmutableMap.of("city", "Seoul", "warning", "Heavy rain"))));
  }

  /** Tests that appendEvent with only app state deltas updates the correct stores. */
  @Test
  void appendEvent_withAppOnlyStateDeltas_updatesCorrectStores() {
    // Arrange
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();

    EventActions actions =
        EventActions.builder()
            .stateDelta(
                new ConcurrentHashMap<>(
                    ImmutableMap.of("app:appKey", "appValue"))) // Corrected type and key
            .build();

    Event event =
        Event.builder()
            .author("model")
            .content(Content.builder().parts(List.of(Part.fromText("..."))).build())
            .actions(actions)
            .build();

    // Mock Firestore interactions for appendEvent
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    when(mockSessionDocRef.update(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    // Act
    sessionService.appendEvent(session, event).test().assertComplete();

    // Assert
    // Make sure only the app state is updated
    ArgumentCaptor<Map<String, Object>> appStateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockAppStateDocRef).set(appStateCaptor.capture(), any(SetOptions.class));
    assertThat(appStateCaptor.getValue()).containsEntry("appKey", "appValue");

    // Verify that session state and user state are not updated
    verify(mockUserStateUsersCollection, never()).document(anyString());
    ArgumentCaptor<Map<String, Object>> sessionUpdateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockSessionDocRef).update(sessionUpdateCaptor.capture());
    assertThat(sessionUpdateCaptor.getValue()).doesNotContainKey(Constants.KEY_STATE);
  }

  /** Tests that appendEvent with only user state deltas updates the correct stores. */
  @Test
  void appendEvent_withUserOnlyStateDeltas_updatesCorrectStores() {
    // Arrange
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();

    EventActions actions =
        EventActions.builder()
            .stateDelta(new ConcurrentHashMap<>(ImmutableMap.of("user:userKey", "userValue")))
            .build();

    Event event =
        Event.builder()
            .author("model")
            .content(Content.builder().parts(List.of(Part.fromText("..."))).build())
            .actions(actions)
            .build();

    // Mock Firestore interactions for appendEvent
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    when(mockSessionDocRef.update(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    // Act
    sessionService.appendEvent(session, event).test().assertComplete();

    // Assert
    // Make sure only the user state is updated
    ArgumentCaptor<Map<String, Object>> userStateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockUserStateUserDocRef).set(userStateCaptor.capture(), any(SetOptions.class));
    assertThat(userStateCaptor.getValue()).containsEntry("userKey", "userValue");

    // Verify that app state and session state are not updated
    verify(mockAppStateDocRef, never()).set(anyMap(), any(SetOptions.class));
    verify(mockSessionDocRef, never()).update(eq(Constants.KEY_STATE), any());
  }

  /** Tests that appendEvent ignores temp: state keys and never writes them to any store. */
  @Test
  void appendEvent_withTempOnlyStateDeltas_doesNotPersistTempState() {
    Session session =
        Session.builder(SESSION_ID)
            .appName(APP_NAME)
            .userId(USER_ID)
            .state(new ConcurrentHashMap<>())
            .build();

    EventActions actions =
        EventActions.builder()
            .stateDelta(
                new ConcurrentHashMap<>(
                    ImmutableMap.of(
                        State.TEMP_PREFIX + "scratchKey",
                        "tempValue",
                        State.TEMP_PREFIX + "counter",
                        10)))
            .build();

    Event event =
        Event.builder()
            .author("model")
            .content(Content.builder().parts(List.of(Part.fromText("..."))).build())
            .actions(actions)
            .build();

    // Mock Firestore interactions for appendEvent
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    when(mockSessionDocRef.update(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    // Act
    sessionService.appendEvent(session, event).test().assertComplete();

    // Assert
    // Ephemeral temp keys must never be added to session state
    assertThat(session.state()).doesNotContainKey(State.TEMP_PREFIX + "scratchKey");
    assertThat(session.state()).doesNotContainKey(State.TEMP_PREFIX + "counter");

    // Scoped stores and session state update must never be invoked
    verify(mockAppStateDocRef, never()).set(anyMap(), any(SetOptions.class));
    verify(mockUserStateUsersCollection, never()).document(anyString());
    verify(mockSessionDocRef, never()).update(eq(Constants.KEY_STATE), any());
  }

  /** Tests that appendEvent with State.REMOVED deletes keys from app, user, and session stores. */
  @Test
  @SuppressWarnings("unchecked")
  void appendEvent_withStateRemovedSentinel_deletesKeysAcrossStores() {
    // Arrange
    ConcurrentHashMap<String, Object> sessionState = new ConcurrentHashMap<>();
    sessionState.put("sessionKey", "initialValue");

    Session session =
        Session.builder(SESSION_ID).appName(APP_NAME).userId(USER_ID).state(sessionState).build();

    EventActions actions =
        EventActions.builder()
            .stateDelta(
                new ConcurrentHashMap<>(
                    ImmutableMap.of(
                        State.APP_PREFIX + "appKey",
                        State.REMOVED,
                        State.USER_PREFIX + "userKey",
                        State.REMOVED,
                        "sessionKey",
                        State.REMOVED)))
            .build();

    Event event =
        Event.builder()
            .author("model")
            .content(Content.builder().parts(List.of(Part.fromText("..."))).build())
            .actions(actions)
            .build();

    // Mock Firestore interactions for appendEvent
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    when(mockSessionDocRef.update(anyMap()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    when(mockSessionDocRef.update(eq(Constants.KEY_STATE), any()))
        .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    // Act
    sessionService.appendEvent(session, event).test().assertComplete();

    // Assert
    // Verify app state uses FieldValue.delete()
    ArgumentCaptor<Map<String, Object>> appStateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockAppStateDocRef).set(appStateCaptor.capture(), any(SetOptions.class));
    assertThat(appStateCaptor.getValue()).containsEntry("appKey", FieldValue.delete());

    // Verify user state uses FieldValue.delete()
    ArgumentCaptor<Map<String, Object>> userStateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockUserStateUserDocRef).set(userStateCaptor.capture(), any(SetOptions.class));
    assertThat(userStateCaptor.getValue()).containsEntry("userKey", FieldValue.delete());

    // Verify session state entry was removed from in-memory session object
    assertThat(session.state()).doesNotContainKey("sessionKey");
    verify(mockSessionDocRef).update(eq(Constants.KEY_STATE), any());
  }

  /**
   * Tests that appendEvent excludes app:, user:, and temp: keys when persisting session state to
   * the session document.
   */
  @Test
  @SuppressWarnings("unchecked")
  void appendEvent_withMixedStateDeltas_excludesScopedKeysFromSessionDocument() {
    ConcurrentHashMap<String, Object> sessionState = new ConcurrentHashMap<>();
    sessionState.put("sessionKey", "v1");
    sessionState.put(State.APP_PREFIX + "theme", "light");
    sessionState.put(State.USER_PREFIX + "name", "Alice");

    Session session =
            Session.builder(SESSION_ID).appName(APP_NAME).userId(USER_ID).state(sessionState).build();

    EventActions actions =
            EventActions.builder()
                    .stateDelta(
                            new ConcurrentHashMap<>(
                                    ImmutableMap.of(
                                            "sessionKey",
                                            "v2",
                                            State.APP_PREFIX + "theme",
                                            "dark",
                                            State.USER_PREFIX + "name",
                                            "Bob",
                                            State.TEMP_PREFIX + "scratch",
                                            "ignored")))
                    .build();

    Event event =
            Event.builder()
                    .author("model")
                    .content(Content.builder().parts(List.of(Part.fromText("..."))).build())
                    .actions(actions)
                    .build();

    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    when(mockSessionDocRef.update(anyMap()))
            .thenReturn(ApiFutures.immediateFuture(mockWriteResult));
    when(mockSessionDocRef.update(eq(Constants.KEY_STATE), any()))
            .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    sessionService.appendEvent(session, event).test().assertComplete();

    ArgumentCaptor<Map<String, Object>> persistedStateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockSessionDocRef).update(eq(Constants.KEY_STATE), persistedStateCaptor.capture());
    assertThat(persistedStateCaptor.getValue()).containsExactly("sessionKey", "v2");

    assertThat(session.state()).containsEntry("sessionKey", "v2");
    assertThat(session.state()).containsEntry(State.APP_PREFIX + "theme", "dark");
    assertThat(session.state()).containsEntry(State.USER_PREFIX + "name", "Bob");
    assertThat(session.state()).doesNotContainKey(State.TEMP_PREFIX + "scratch");
  }

  /** Tests that appendEvent skips bare prefix keys (app: / user:) and still stores the event. */
  @Test
  void appendEvent_withBarePrefixKeys_skipsEmptySuffixAndStillStoresEvent() {
    Session session =
            Session.builder(SESSION_ID)
                    .appName(APP_NAME)
                    .userId(USER_ID)
                    .state(new ConcurrentHashMap<>())
                    .build();

    EventActions actions =
            EventActions.builder()
                    .stateDelta(
                            new ConcurrentHashMap<>(
                                    ImmutableMap.of(State.APP_PREFIX, "val", State.USER_PREFIX, "val")))
                    .build();

    Event event =
            Event.builder()
                    .author("model")
                    .content(Content.builder().parts(List.of(Part.fromText("..."))).build())
                    .actions(actions)
                    .build();

    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockEventsCollection.document()).thenReturn(mockEventDocRef);
    when(mockEventDocRef.getId()).thenReturn(EVENT_ID);
    when(mockEventsCollection.document(EVENT_ID)).thenReturn(mockEventDocRef);
    when(mockSessionDocRef.update(anyMap()))
            .thenReturn(ApiFutures.immediateFuture(mockWriteResult));

    sessionService.appendEvent(session, event).test().assertComplete();

    verify(mockEventDocRef).set(anyMap());
    verify(mockAppStateDocRef, never()).set(anyMap(), any(SetOptions.class));
    verify(mockUserStateUserDocRef, never()).set(anyMap(), any(SetOptions.class));
    verify(mockSessionDocRef, never()).update(eq(Constants.KEY_STATE), any());
  }

  /**
   * Tests that createSession persists initial app:/user: state to shared documents and excludes
   * app:, user:, and temp: keys from the session document.
   */
  @Test
  @SuppressWarnings("unchecked")
  void createSession_withInitialScopedState_persistsToSharedDocsAndExcludesFromSessionDoc() {
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockAppStateSnapshot.exists()).thenReturn(true);
    when(mockAppStateSnapshot.getData()).thenReturn(ImmutableMap.of("theme", "dark"));

    TestObserver<Session> testObserver =
            sessionService
                    .createSession(
                            APP_NAME,
                            USER_ID,
                            new ConcurrentHashMap<>(
                                    ImmutableMap.of(
                                            "initial",
                                            "val",
                                            State.APP_PREFIX + "theme",
                                            "light",
                                            State.USER_PREFIX + "name",
                                            "Bob",
                                            State.TEMP_PREFIX + "scratch",
                                            "ignored")),
                            SESSION_ID)
                    .test();

    testObserver.assertComplete();
    testObserver.assertValue(
            s -> {
              assertThat(s.state()).containsEntry("initial", "val");
              assertThat(s.state()).containsEntry(State.APP_PREFIX + "theme", "light");
              assertThat(s.state()).containsEntry(State.USER_PREFIX + "name", "Bob");
              assertThat(s.state()).doesNotContainKey(State.TEMP_PREFIX + "scratch");
              return true;
            });

    ArgumentCaptor<Map<String, Object>> sessionDataCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockSessionDocRef).create(sessionDataCaptor.capture());
    assertThat((Map<String, Object>) sessionDataCaptor.getValue().get(Constants.KEY_STATE))
            .containsExactly("initial", "val");

    ArgumentCaptor<Map<String, Object>> appStateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockAppStateDocRef)
            .set(
                    appStateCaptor.capture(),
                    eq(SetOptions.mergeFieldPaths(List.of(FieldPath.of("theme")))));
    assertThat(appStateCaptor.getValue()).containsExactly("theme", "light");

    ArgumentCaptor<Map<String, Object>> userStateCaptor = ArgumentCaptor.forClass(Map.class);
    verify(mockUserStateUserDocRef)
            .set(
                    userStateCaptor.capture(),
                    eq(SetOptions.mergeFieldPaths(List.of(FieldPath.of("name")))));
    assertThat(userStateCaptor.getValue()).containsExactly("name", "Bob");
  }

  /**
   * Tests that createSession reads shared state before calling create(), so a failed shared state
   * read does not leave an orphaned session document.
   */
  @Test
  void createSession_whenGlobalStateReadFails_doesNotCreateSessionDocument() {
    when(mockAppStateDocRef.get())
            .thenReturn(
                    ApiFutures.immediateFailedFuture(
                            new RuntimeException("Simulated global state read failure")));

    sessionService
            .createSession(APP_NAME, USER_ID, null, SESSION_ID)
            .test()
            .assertError(RuntimeException.class);

    verify(mockSessionDocRef, never()).create(anyMap());
  }

  /** Tests that getSession skips malformed events and returns only the well-formed ones. */
  @Test
  @SuppressWarnings("unchecked")
  void getSession_withMalformedEvent_skipsEventAndReturnsOthers() {
    // Arrange
    // A valid event document
    QueryDocumentSnapshot mockValidEventSnapshot = mock(QueryDocumentSnapshot.class);
    Map<String, Object> validEventData =
        ImmutableMap.of(
            Constants.KEY_AUTHOR,
            USER_ID,
            "timestamp",
            NOW.toString(),
            "content",
            ImmutableMap.of("parts", ImmutableList.of(ImmutableMap.of("text", "a valid event"))));
    when(mockValidEventSnapshot.getData()).thenReturn(validEventData);

    // A malformed event document (missing timestamp)
    QueryDocumentSnapshot mockMalformedEventSnapshot = mock(QueryDocumentSnapshot.class);
    Map<String, Object> malformedEventData =
        ImmutableMap.of(Constants.KEY_AUTHOR, USER_ID, "content", Map.of());
    when(mockMalformedEventSnapshot.getData()).thenReturn(malformedEventData);

    // Mock the session document itself
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    // FIX: Provide a complete session data map to avoid NPEs in the Session.builder()
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id", SESSION_ID,
                "appName", APP_NAME,
                "userId", USER_ID,
                "updateTime", NOW.toString(),
                "state", Collections.emptyMap()));

    // Mock the query for events to return both the valid and malformed documents
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments())
        .thenReturn(ImmutableList.of(mockMalformedEventSnapshot, mockValidEventSnapshot));

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertNoErrors();
    testObserver.assertValue(
        session -> {
          assertThat(session.events()).hasSize(1); // Only the valid event should be present
          assertThat(session.events().get(0).content().get().parts().get().get(0).text().get())
              .isEqualTo("a valid event");
          return true;
        });
  }

  /***
   * Tests that getSession skips events with null data.
   */
  @Test
  void getSession_withNullEventData_skipsEvent() {
    // Arrange
    // This test covers the `if (data == null)` branch in eventFromMap.
    QueryDocumentSnapshot mockNullDataEventSnapshot = mock(QueryDocumentSnapshot.class);
    when(mockNullDataEventSnapshot.getData()).thenReturn(null); // The specific condition to test

    // Mock the session document itself
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id", SESSION_ID,
                "appName", APP_NAME,
                "userId", USER_ID,
                "updateTime", NOW.toString(),
                "state", Collections.emptyMap()));

    // Mock the query for events to return the document with null data
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(ImmutableList.of(mockNullDataEventSnapshot));

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertNoErrors();
    testObserver.assertValue(
        session -> {
          assertThat(session.events()).isEmpty(); // Assert that the null-data event was skipped
          return true;
        });
  }

  /** Tests that getSession skips events with unparseable timestamps. */
  @Test
  void getSession_withUnparseableEvent_triggersCatchBlockAndSkipsEvent() {
    // Arrange
    // This test covers the `catch (Exception e)` block in eventFromMap.
    QueryDocumentSnapshot mockBadTimestampEvent = mock(QueryDocumentSnapshot.class);
    Map<String, Object> badData =
        ImmutableMap.of(
            Constants.KEY_AUTHOR,
            USER_ID,
            "timestamp",
            "not-a-valid-timestamp", // This will cause Instant.parse() to fail
            "content",
            ImmutableMap.of("parts", Collections.emptyList()));
    when(mockBadTimestampEvent.getData()).thenReturn(badData);

    // Mock session and event query setup (similar to other tests)
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id",
                SESSION_ID,
                "appName",
                APP_NAME,
                "userId",
                USER_ID,
                "updateTime",
                NOW.toString(),
                "state",
                Collections.emptyMap()));
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.collection(Constants.EVENTS_SUBCOLLECTION_NAME))
        .thenReturn(mockEventsCollection);
    when(mockEventsCollection.orderBy(Constants.KEY_TIMESTAMP)).thenReturn(mockQuery);
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(ImmutableList.of(mockBadTimestampEvent));

    // Act & Assert
    sessionService
        .getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty())
        .test()
        .assertNoErrors() // The error should be caught and logged, not propagated
        .assertValue(session -> session.events().isEmpty()); // The bad event should be skipped
  }

  /** Tests that an event whose rawEvent cannot be read is loaded from its other fields. */
  @Test
  void getSession_withUnreadableRawEvent_loadsEventFromOtherFields() {
    QueryDocumentSnapshot eventDoc = mock(QueryDocumentSnapshot.class);
    when(eventDoc.getData())
        .thenReturn(
            ImmutableMap.of(
                Constants.KEY_AUTHOR,
                "weather_agent",
                Constants.KEY_TIMESTAMP,
                Instant.ofEpochMilli(1_000L).toString(),
                "content",
                ImmutableMap.of("parts", ImmutableList.of(ImmutableMap.of("text", "It is sunny."))),
                FirestoreSessionService.RAW_EVENT_KEY,
                "{"));
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id",
                SESSION_ID,
                "appName",
                APP_NAME,
                "userId",
                USER_ID,
                "updateTime",
                NOW.toString(),
                "state",
                Collections.emptyMap()));
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(ImmutableList.of(eventDoc));

    List<Event> events =
        sessionService
            .getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty())
            .blockingGet()
            .events();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).author()).isEqualTo("weather_agent");
    assertThat(events.get(0).content().get().parts().get().get(0).text()).hasValue("It is sunny.");
  }

  // --- listEvents Tests ---

  /** Tests that listEvents returns the expected events when the session exists. */
  @Test
  void listEvents_sessionExists_returnsEvents() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.get(Constants.KEY_APP_NAME)).thenReturn(APP_NAME);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    Map<String, Object> eventData =
        ImmutableMap.of(
            Constants.KEY_AUTHOR,
            USER_ID,
            "timestamp",
            NOW.toString(),
            "content",
            ImmutableMap.of("parts", ImmutableList.of(ImmutableMap.of("text", "an event"))));
    when(mockEventSnapshot.getData()).thenReturn(eventData);
    when(mockQuerySnapshot.getDocuments()).thenReturn(ImmutableList.of(mockEventSnapshot));

    // Act
    TestObserver<ListEventsResponse> testObserver =
        sessionService.listEvents(APP_NAME, USER_ID, SESSION_ID).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(
        response -> {
          assertThat(response.events()).hasSize(1);
          assertThat(response.events().get(0).author()).isEqualTo(USER_ID);
          return true;
        });
  }

  /** Tests that listEvents returns events in time order even if they were stored out of order. */
  @Test
  void listEvents_eventsStoredOutOfOrder_returnsEventsInTimeOrder() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.get(Constants.KEY_APP_NAME)).thenReturn(APP_NAME);
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    // Timestamps written before they had fixed millisecond digits, in Firestore's text order.
    ImmutableList<QueryDocumentSnapshot> eventDocs =
        ImmutableList.of(
            eventSnapshot("2026-10-10T05:00:05.400Z"), eventSnapshot("2026-10-10T05:00:05Z"));
    when(mockQuerySnapshot.getDocuments()).thenReturn(eventDocs);

    // Act
    ListEventsResponse response =
        sessionService.listEvents(APP_NAME, USER_ID, SESSION_ID).blockingGet();

    // Assert
    assertThat(response.events().stream().map(Event::timestamp).toList())
        .containsExactly(
            Instant.parse("2026-10-10T05:00:05Z").toEpochMilli(),
            Instant.parse("2026-10-10T05:00:05.400Z").toEpochMilli())
        .inOrder();
  }

  /** Tests that listEvents throws SessionNotFoundException when the session does not exist. */
  @Test
  void listEvents_sessionDoesNotExist_throwsException() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(false);

    // Act
    TestObserver<ListEventsResponse> testObserver =
        sessionService.listEvents(APP_NAME, USER_ID, SESSION_ID).test();

    // Assert
    testObserver.assertError(SessionNotFoundException.class);
  }

  // --- deleteSession Tests ---
  /** Tests that deleteSession deletes all events and the session itself. */
  @Test
  void deleteSession_deletesEventsAndSession() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    // The ownership check fetches the session document first.
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.get(Constants.KEY_APP_NAME)).thenReturn(APP_NAME);
    when(mockSessionDocRef.collection(Constants.EVENTS_SUBCOLLECTION_NAME))
        .thenReturn(mockEventsCollection);
    when(mockEventsCollection.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));

    // Mock an event document to be deleted
    QueryDocumentSnapshot mockEventDoc = mock(QueryDocumentSnapshot.class);
    DocumentReference mockEventDocRefToDelete = mock(DocumentReference.class);
    when(mockEventDoc.getReference()).thenReturn(mockEventDocRefToDelete);
    when(mockQuerySnapshot.getDocuments()).thenReturn(ImmutableList.of(mockEventDoc));

    // Act
    sessionService.deleteSession(APP_NAME, USER_ID, SESSION_ID).test().assertComplete();

    // Assert
    verify(mockWriteBatch, times(1)).delete(mockEventDocRefToDelete); // Verify batch delete
    verify(mockWriteBatch, times(1)).commit();
    verify(mockSessionDocRef, times(1)).delete();
  }

  // --- listSessions Tests ---
  /** Tests that listSessions returns a list of sessions for the specified app and user. */
  @Test
  void listSessions_returnsListOfSessions() {
    // Arrange
    when(mockSessionsCollection.whereEqualTo(Constants.KEY_APP_NAME, APP_NAME))
        .thenReturn(mockQuery);
    // Mock the query for listSessions
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));

    // Mock the documents returned by the query
    QueryDocumentSnapshot mockDoc1 = mock(QueryDocumentSnapshot.class);
    Map<String, Object> doc1Data =
        ImmutableMap.of(
            "id",
            "session-1",
            "appName",
            APP_NAME,
            "userId",
            USER_ID,
            "updateTime",
            NOW.toString());
    when(mockDoc1.getData()).thenReturn(doc1Data);

    QueryDocumentSnapshot mockDoc2 = mock(QueryDocumentSnapshot.class);
    Map<String, Object> doc2Data =
        ImmutableMap.of(
            "id",
            "session-2",
            "appName",
            APP_NAME,
            "userId",
            USER_ID,
            "updateTime",
            NOW.plusSeconds(10).toString());
    when(mockDoc2.getData()).thenReturn(doc2Data);

    when(mockQuerySnapshot.getDocuments()).thenReturn(ImmutableList.of(mockDoc1, mockDoc2));

    // Act
    TestObserver<ListSessionsResponse> testObserver =
        sessionService.listSessions(APP_NAME, USER_ID).test();

    // Assert
    testObserver.awaitCount(1);
    testObserver.assertComplete();
    testObserver.assertValue(
        response -> {
          assertThat(response.sessions()).hasSize(2);
          assertThat(response.sessions().get(0).id()).isEqualTo("session-1");
          assertThat(response.sessions().get(1).id()).isEqualTo("session-2");
          return true;
        });
  }

  // --- appName scope enforcement tests ---
  // Sessions are keyed by (userId, sessionId) only, so getSession, deleteSession and listEvents
  // must reject a request whose appName does not match the stored session's appName; otherwise one
  // application could read, list the events of, or delete another application's session for the
  // same user.

  /** Tests that getSession emits an error when the stored appName does not match the request. */
  @Test
  void getSession_appNameMismatch_emitsError() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                "id",
                SESSION_ID,
                Constants.KEY_APP_NAME,
                "other-app",
                "userId",
                USER_ID,
                "updateTime",
                NOW.toString(),
                "state",
                Collections.emptyMap()));

    // Act
    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();

    // Assert
    testObserver.assertError(SessionNotFoundException.class);
  }

  /** Tests that listEvents emits an error when the stored appName does not match the request. */
  @Test
  void listEvents_appNameMismatch_emitsError() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.get(Constants.KEY_APP_NAME)).thenReturn("other-app");

    // Act
    TestObserver<ListEventsResponse> testObserver =
        sessionService.listEvents(APP_NAME, USER_ID, SESSION_ID).test();

    // Assert
    testObserver.assertError(SessionNotFoundException.class);
  }

  /**
   * Tests that deleteSession does not delete when the stored appName does not match the request.
   */
  @Test
  void deleteSession_appNameMismatch_doesNotDelete() {
    // Arrange
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.get(Constants.KEY_APP_NAME)).thenReturn("other-app");

    // Act
    sessionService.deleteSession(APP_NAME, USER_ID, SESSION_ID).test().assertComplete();

    // Assert: the session (belonging to another app) must be left intact.
    verify(mockSessionDocRef, never()).delete();
    verify(mockWriteBatch, never()).commit();
  }

  /** Tests that getSession merges app and user state with proper prefixes. */
  @Test
  void getSession_mergesGlobalAppStateAndUserState() {
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockSessionDocRef.get()).thenReturn(ApiFutures.immediateFuture(mockSessionSnapshot));
    when(mockSessionSnapshot.exists()).thenReturn(true);
    when(mockSessionSnapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                Constants.KEY_ID, SESSION_ID,
                Constants.KEY_APP_NAME, APP_NAME,
                Constants.KEY_USER_ID, USER_ID,
                Constants.KEY_UPDATE_TIME, NOW.toString(),
                Constants.KEY_STATE, ImmutableMap.of("sessionKey", "sessionValue")));
    when(mockSessionSnapshot.getReference()).thenReturn(mockSessionDocRef);
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    when(mockQuerySnapshot.getDocuments()).thenReturn(Collections.emptyList());

    when(mockAppStateSnapshot.exists()).thenReturn(true);
    when(mockAppStateSnapshot.getData()).thenReturn(ImmutableMap.of("theme", "dark"));
    when(mockUserStateSnapshot.exists()).thenReturn(true);
    when(mockUserStateSnapshot.getData()).thenReturn(ImmutableMap.of("name", "Jae"));

    TestObserver<Session> testObserver =
        sessionService.getSession(APP_NAME, USER_ID, SESSION_ID, Optional.empty()).test();

    testObserver.assertComplete();
    testObserver.assertValue(
        s -> {
          assertThat(s.state()).containsEntry("sessionKey", "sessionValue");
          assertThat(s.state()).containsEntry("app:theme", "dark");
          assertThat(s.state()).containsEntry("user:name", "Jae");
          return true;
        });
  }

  /** Tests that createSession merges existing global app and user state into the new session. */
  @Test
  void createSession_mergesGlobalAppStateAndUserState() {
    when(mockSessionsCollection.document(SESSION_ID)).thenReturn(mockSessionDocRef);
    when(mockAppStateSnapshot.exists()).thenReturn(true);
    when(mockAppStateSnapshot.getData()).thenReturn(ImmutableMap.of("theme", "dark"));
    when(mockUserStateSnapshot.exists()).thenReturn(true);
    when(mockUserStateSnapshot.getData()).thenReturn(ImmutableMap.of("name", "Jae"));

    TestObserver<Session> testObserver =
        sessionService
            .createSession(
                APP_NAME,
                USER_ID,
                new ConcurrentHashMap<>(ImmutableMap.of("initial", "val")),
                SESSION_ID)
            .test();

    testObserver.assertComplete();
    testObserver.assertValue(
        s -> {
          assertThat(s.state()).containsEntry("initial", "val");
          assertThat(s.state()).containsEntry("app:theme", "dark");
          assertThat(s.state()).containsEntry("user:name", "Jae");
          return true;
        });
  }

  /** Tests that listSessions merges existing global app and user state into listed sessions. */
  @Test
  void listSessions_mergesGlobalAppStateAndUserState() {
    when(mockSessionsCollection.whereEqualTo(Constants.KEY_APP_NAME, APP_NAME))
        .thenReturn(mockQuery);
    when(mockQuery.get()).thenReturn(ApiFutures.immediateFuture(mockQuerySnapshot));
    QueryDocumentSnapshot mockDoc = mock(QueryDocumentSnapshot.class);
    when(mockQuerySnapshot.getDocuments()).thenReturn(List.of(mockDoc));
    when(mockDoc.getData())
        .thenReturn(
            ImmutableMap.of(
                Constants.KEY_ID, SESSION_ID,
                Constants.KEY_APP_NAME, APP_NAME,
                Constants.KEY_USER_ID, USER_ID,
                Constants.KEY_UPDATE_TIME, NOW.toString()));

    when(mockAppStateSnapshot.exists()).thenReturn(true);
    when(mockAppStateSnapshot.getData()).thenReturn(ImmutableMap.of("theme", "dark"));
    when(mockUserStateSnapshot.exists()).thenReturn(true);
    when(mockUserStateSnapshot.getData()).thenReturn(ImmutableMap.of("name", "Jae"));

    TestObserver<ListSessionsResponse> testObserver =
        sessionService.listSessions(APP_NAME, USER_ID).test();

    testObserver.assertComplete();
    testObserver.assertValue(
        response -> {
          assertThat(response.sessions()).hasSize(1);
          Session s = response.sessions().get(0);
          assertThat(s.state()).containsEntry("app:theme", "dark");
          assertThat(s.state()).containsEntry("user:name", "Jae");
          return true;
        });
  }

  private static AlreadyExistsException alreadyExists() {
    return new AlreadyExistsException(
        "Document already exists",
        /* cause= */ null,
        GrpcStatusCode.of(Status.Code.ALREADY_EXISTS),
        /* retryable= */ false);
  }

  /** Returns a stored event document with the given timestamp and no content parts. */
  private static QueryDocumentSnapshot eventSnapshot(String timestamp) {
    QueryDocumentSnapshot snapshot = mock(QueryDocumentSnapshot.class);
    when(snapshot.getData())
        .thenReturn(
            ImmutableMap.of(
                Constants.KEY_AUTHOR,
                "agent",
                Constants.KEY_TIMESTAMP,
                timestamp,
                "content",
                ImmutableMap.of("parts", ImmutableList.of())));
    return snapshot;
  }
}
