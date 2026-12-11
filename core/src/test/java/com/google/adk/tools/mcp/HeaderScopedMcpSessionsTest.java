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

package com.google.adk.tools.mcp;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.agents.ReadonlyContext;
import com.google.common.collect.ImmutableMap;
import io.modelcontextprotocol.client.McpSyncClient;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/** Unit tests for {@link HeaderScopedMcpSessions}. */
@RunWith(JUnit4.class)
public final class HeaderScopedMcpSessionsTest {
  @Rule public final MockitoRule mocks = MockitoJUnit.rule();

  private static final ImmutableMap<String, String> ALICE =
      ImmutableMap.of("Authorization", "Bearer alice");
  private static final ImmutableMap<String, String> BOB =
      ImmutableMap.of("Authorization", "Bearer bob");
  private static final Duration TTL = Duration.ofMinutes(15);

  @Mock private McpSessionManager sessionManager;
  @Mock private McpSyncClient aliceClient;
  @Mock private McpSyncClient bobClient;

  private final AtomicLong nanos = new AtomicLong();
  private HeaderScopedMcpSessions sessions;

  @Before
  public void setUp() {
    when(sessionManager.supportsHeaders()).thenReturn(true);
    when(sessionManager.createSession(ALICE)).thenReturn(aliceClient);
    when(sessionManager.createSession(BOB)).thenReturn(bobClient);
    sessions =
        new HeaderScopedMcpSessions(
            sessionManager,
            context -> ImmutableMap.of("Authorization", "Bearer " + context.userId()),
            TTL,
            nanos::get);
  }

  @Test
  public void headersFor_callsProviderWithContext() {
    assertThat(sessions.headersFor(contextFor("alice"))).isEqualTo(ALICE);
  }

  @Test
  public void headersFor_nullContext_returnsNoHeaders() {
    assertThat(sessions.headersFor(null)).isEmpty();
  }

  @Test
  public void headersFor_providerReturnsNull_returnsNoHeaders() {
    HeaderScopedMcpSessions nullProvider =
        new HeaderScopedMcpSessions(sessionManager, context -> null);

    assertThat(nullProvider.headersFor(contextFor("alice"))).isEmpty();
  }

  @Test
  public void headersFor_connectionWithoutHeaders_skipsProvider() {
    when(sessionManager.supportsHeaders()).thenReturn(false);

    assertThat(sessions.headersFor(contextFor("alice"))).isEmpty();
  }

  @Test
  public void acquire_sameHeaders_reusesSession() {
    try (HeaderScopedMcpSessions.Lease first = sessions.acquire(ALICE)) {
      assertThat(first.client()).isSameInstanceAs(aliceClient);
    }
    try (HeaderScopedMcpSessions.Lease second = sessions.acquire(ALICE)) {
      assertThat(second.client()).isSameInstanceAs(aliceClient);
    }

    verify(sessionManager).createSession(ALICE);
    assertThat(sessions.size()).isEqualTo(1);
  }

  @Test
  public void acquire_differentHeaders_opensSeparateSessions() {
    try (HeaderScopedMcpSessions.Lease alice = sessions.acquire(ALICE);
        HeaderScopedMcpSessions.Lease bob = sessions.acquire(BOB)) {
      assertThat(alice.client()).isSameInstanceAs(aliceClient);
      assertThat(bob.client()).isSameInstanceAs(bobClient);
    }

    assertThat(sessions.size()).isEqualTo(2);
  }

  @Test
  public void acquire_closesSessionsIdlePastTtl() {
    sessions.acquire(ALICE).close();
    nanos.addAndGet(TTL.toNanos());

    sessions.acquire(BOB).close();

    verify(aliceClient).close();
    verify(bobClient, never()).close();
    assertThat(sessions.size()).isEqualTo(1);
  }

  @Test
  public void acquire_keepsSessionsUsedWithinTtl() {
    sessions.acquire(ALICE).close();
    nanos.addAndGet(TTL.toNanos() - 1);

    sessions.acquire(BOB).close();

    verify(aliceClient, never()).close();
    assertThat(sessions.size()).isEqualTo(2);
  }

  @Test
  public void acquire_neverClosesSessionWithCallInFlight() {
    HeaderScopedMcpSessions.Lease aliceLease = sessions.acquire(ALICE);
    nanos.addAndGet(TTL.toNanos() * 2);

    sessions.acquire(BOB).close();

    verify(aliceClient, never()).close();
    aliceLease.close();
    verify(aliceClient, never()).close();
  }

  @Test
  public void discard_nextAcquireOpensNewSessionAndOldOneClosesOnRelease() {
    McpSyncClient replacement = mock(McpSyncClient.class);
    when(sessionManager.createSession(ALICE)).thenReturn(aliceClient, replacement);

    HeaderScopedMcpSessions.Lease failed = sessions.acquire(ALICE);
    failed.discard();
    verify(aliceClient, never()).close();
    failed.close();
    verify(aliceClient).close();

    try (HeaderScopedMcpSessions.Lease retry = sessions.acquire(ALICE)) {
      assertThat(retry.client()).isSameInstanceAs(replacement);
    }
  }

  @Test
  public void discard_doesNotDropNewerSessionForSameHeaders() {
    McpSyncClient replacement = mock(McpSyncClient.class);
    when(sessionManager.createSession(ALICE)).thenReturn(aliceClient, replacement);
    HeaderScopedMcpSessions.Lease stale = sessions.acquire(ALICE);
    stale.discard();
    HeaderScopedMcpSessions.Lease fresh = sessions.acquire(ALICE);

    stale.discard();
    stale.close();
    fresh.close();

    try (HeaderScopedMcpSessions.Lease again = sessions.acquire(ALICE)) {
      assertThat(again.client()).isSameInstanceAs(replacement);
    }
    verify(replacement, never()).close();
  }

  @Test
  public void leaseClose_isIdempotent() {
    HeaderScopedMcpSessions.Lease lease = sessions.acquire(ALICE);
    lease.close();
    lease.close();
    nanos.addAndGet(TTL.toNanos());

    sessions.acquire(BOB).close();

    // A second close would have driven the in-flight count negative and kept Alice's session.
    verify(aliceClient).close();
  }

  @Test
  public void close_closesIdleSessionsNowAndBusyOnesWhenReleased() {
    sessions.acquire(ALICE).close();
    HeaderScopedMcpSessions.Lease bobLease = sessions.acquire(BOB);

    sessions.close();

    verify(aliceClient).close();
    verify(bobClient, never()).close();
    bobLease.close();
    verify(bobClient).close();
    assertThat(sessions.size()).isEqualTo(0);
  }

  @Test
  public void close_closeFailureIsIgnored() {
    doThrow(new RuntimeException("boom")).when(aliceClient).close();
    sessions.acquire(ALICE).close();

    sessions.close();

    verify(aliceClient).close();
    assertThat(sessions.size()).isEqualTo(0);
  }

  @Test
  public void close_duringSessionCreation_closesNewSessionWhenReleased() {
    // close() runs while the session is being opened outside the lock.
    when(sessionManager.createSession(ALICE))
        .thenAnswer(
            invocation -> {
              sessions.close();
              return aliceClient;
            });

    HeaderScopedMcpSessions.Lease lease = sessions.acquire(ALICE);

    assertThat(lease.client()).isSameInstanceAs(aliceClient);
    assertThat(sessions.size()).isEqualTo(0);
    verify(aliceClient, never()).close();

    lease.close();

    verify(aliceClient).close();
    assertThat(sessions.size()).isEqualTo(0);
  }

  @Test
  public void close_duringSessionCreation_laterAcquireOpensFreshSession() {
    McpSyncClient freshClient = mock(McpSyncClient.class);
    when(sessionManager.createSession(ALICE))
        .thenAnswer(
            invocation -> {
              sessions.close();
              return aliceClient;
            })
        .thenReturn(freshClient);

    sessions.acquire(ALICE).close();
    try (HeaderScopedMcpSessions.Lease lease = sessions.acquire(ALICE)) {
      assertThat(lease.client()).isSameInstanceAs(freshClient);
    }

    verify(aliceClient).close();
    verify(freshClient, never()).close();
    assertThat(sessions.size()).isEqualTo(1);
  }

  private static ReadonlyContext contextFor(String userId) {
    ReadonlyContext context = mock(ReadonlyContext.class);
    when(context.userId()).thenReturn(userId);
    return context;
  }
}
