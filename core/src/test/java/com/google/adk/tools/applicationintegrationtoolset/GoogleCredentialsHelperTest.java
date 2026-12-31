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

package com.google.adk.tools.applicationintegrationtoolset;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.common.collect.ImmutableList;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class GoogleCredentialsHelperTest {

  private static final String CLOUD_PLATFORM_SCOPE =
      "https://www.googleapis.com/auth/cloud-platform";
  private static final long TIMEOUT_SECONDS = 5;

  @Test
  public void getGoogleCredentials_explicitJson_cachesScopedInstanceAndRefreshesWhenExpired()
      throws Exception {
    String json = "{\"type\":\"service_account\",\"client_email\":\"a@example.com\"}";
    String equalCopy = new String(json.getBytes(UTF_8), UTF_8);
    AtomicInteger loadCalls = new AtomicInteger();
    AtomicInteger tokenIndex = new AtomicInteger();
    FakeCredentials unscoped =
        new FakeCredentials(() ->
            tokenIndex.getAndIncrement() == 0 ? expiredToken("token-1") : freshToken("token-2"));
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          assertThat(key).isEqualTo(json);
          loadCalls.incrementAndGet();
          return unscoped;
        });

    FakeCredentials first = (FakeCredentials) helper.getGoogleCredentials(json);
    assertThat(first).isNotSameInstanceAs(unscoped);
    assertThat(first.getAccessToken().getTokenValue()).isEqualTo("token-1");
    assertThat(first.refreshCalls.get()).isEqualTo(1);

    GoogleCredentials second = helper.getGoogleCredentials(json);
    assertThat(second).isSameInstanceAs(first);
    assertThat(second.getAccessToken().getTokenValue()).isEqualTo("token-2");
    assertThat(first.refreshCalls.get()).isEqualTo(2);

    GoogleCredentials third = helper.getGoogleCredentials(equalCopy);
    assertThat(third).isSameInstanceAs(first);
    assertThat(first.refreshCalls.get()).isEqualTo(2);
    assertThat(loadCalls.get()).isEqualTo(1);
    assertThat(unscoped.createScopedCalls.get()).isEqualTo(1);
    assertThat(unscoped.lastScopes.get()).containsExactly(CLOUD_PLATFORM_SCOPE);
    assertThat(unscoped.refreshCalls.get()).isEqualTo(0);
  }

  @Test
  public void getGoogleCredentials_nullAndBlank_normalizedToNullAndCached() throws Exception {
    List<@Nullable String> seenKeys = new ArrayList<>();
    FakeCredentials unscoped = new FakeCredentials(() -> freshToken("adc-token"));
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          seenKeys.add(key);
          return unscoped;
        });

    GoogleCredentials fromNull = helper.getGoogleCredentials(null);
    GoogleCredentials fromEmpty = helper.getGoogleCredentials("");
    GoogleCredentials fromWhitespace = helper.getGoogleCredentials(" \t\n ");

    assertThat(fromEmpty).isSameInstanceAs(fromNull);
    assertThat(fromWhitespace).isSameInstanceAs(fromNull);
    assertThat(seenKeys).hasSize(1);
    assertThat(seenKeys.get(0)).isNull();
    assertThat(unscoped.createScopedCalls.get()).isEqualTo(1);
  }

  @Test
  public void getGoogleCredentials_keyChange_replacesSingleCachedEntry() throws Exception {
    String jsonA = "{\"id\":\"a\"}";
    String jsonB = "{\"id\":\"b\"}";
    List<@Nullable String> seenKeys = new ArrayList<>();
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          seenKeys.add(key);
          return new FakeCredentials(() -> freshToken("token"));
        });

    GoogleCredentials firstA = helper.getGoogleCredentials(jsonA);
    GoogleCredentials firstB = helper.getGoogleCredentials(jsonB);
    GoogleCredentials secondA = helper.getGoogleCredentials(jsonA);
    GoogleCredentials adc = helper.getGoogleCredentials(null);

    assertThat(firstB).isNotSameInstanceAs(firstA);
    assertThat(secondA).isNotSameInstanceAs(firstA);
    assertThat(adc).isNotSameInstanceAs(secondA);
    assertThat(seenKeys).containsExactly(jsonA, jsonB, jsonA, null).inOrder();
  }

  @Test
  public void getGoogleCredentials_separateHelpers_doNotShareCache() throws Exception {
    String json = "{\"id\":\"shared\"}";
    AtomicInteger loadCalls = new AtomicInteger();
    GoogleCredentialsHelper.CredentialsLoader loader =
        key -> {
          loadCalls.incrementAndGet();
          return new FakeCredentials(() -> freshToken("token"));
        };
    GoogleCredentialsHelper firstHelper = new GoogleCredentialsHelper(loader);
    GoogleCredentialsHelper secondHelper = new GoogleCredentialsHelper(loader);

    GoogleCredentials first = firstHelper.getGoogleCredentials(json);
    GoogleCredentials second = secondHelper.getGoogleCredentials(json);
    assertThat(firstHelper.getGoogleCredentials(json)).isSameInstanceAs(first);

    assertThat(loadCalls.get()).isEqualTo(2);
    assertThat(second).isNotSameInstanceAs(first);
  }

  @Test
  public void getGoogleCredentials_loadFailureOnColdMiss_notCached() throws Exception {
    String json = "{\"id\":\"a\"}";
    AtomicInteger loadCalls = new AtomicInteger();
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          if (loadCalls.getAndIncrement() == 0) {
            throw new IOException("load failed");
          }
          return new FakeCredentials(() -> freshToken("token"));
        });

    assertThrows(IOException.class, () -> helper.getGoogleCredentials(json));

    GoogleCredentials credentials = helper.getGoogleCredentials(json);
    assertThat(credentials.getAccessToken().getTokenValue()).isEqualTo("token");
    assertThat(loadCalls.get()).isEqualTo(2);
  }

  @Test
  public void getGoogleCredentials_loadFailureOnKeySwitch_preservesPreviousEntry()
      throws Exception {
    String jsonA = "{\"id\":\"a\"}";
    String jsonB = "{\"id\":\"b\"}";
    AtomicInteger loadCalls = new AtomicInteger();
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          loadCalls.incrementAndGet();
          if (jsonB.equals(key)) {
            throw new IOException("load failed");
          }
          return new FakeCredentials(() -> freshToken("token-a"));
        });

    GoogleCredentials credA = helper.getGoogleCredentials(jsonA);
    assertThrows(IOException.class, () -> helper.getGoogleCredentials(jsonB));

    assertThat(helper.getGoogleCredentials(jsonA)).isSameInstanceAs(credA);
    assertThat(loadCalls.get()).isEqualTo(2);
  }

  @Test
  public void getGoogleCredentials_createScopedFailure_notCached() throws Exception {
    String json = "{\"id\":\"a\"}";
    AtomicInteger loadCalls = new AtomicInteger();
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          if (loadCalls.getAndIncrement() == 0) {
            return new FakeCredentials(() -> freshToken("unused")) {
              @Override
              public GoogleCredentials createScoped(Collection<String> scopes) {
                throw new IllegalStateException("scope failed");
              }
            };
          }
          return new FakeCredentials(() -> freshToken("token"));
        });

    assertThrows(IllegalStateException.class, () -> helper.getGoogleCredentials(json));

    GoogleCredentials credentials = helper.getGoogleCredentials(json);
    assertThat(credentials.getAccessToken().getTokenValue()).isEqualTo("token");
    assertThat(loadCalls.get()).isEqualTo(2);
  }

  @Test
  public void getGoogleCredentials_refreshFailureOnFirstLoad_retriesWithoutReloading()
      throws Exception {
    String json = "{\"id\":\"a\"}";
    AtomicInteger loadCalls = new AtomicInteger();
    AtomicInteger refreshCalls = new AtomicInteger();
    FakeCredentials unscoped =
        new FakeCredentials(() -> {
          if (refreshCalls.getAndIncrement() == 0) {
            throw new IOException("refresh failed");
          }
          return freshToken("recovered-token");
        });
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          loadCalls.incrementAndGet();
          return unscoped;
        });

    assertThrows(IOException.class, () -> helper.getGoogleCredentials(json));

    GoogleCredentials credentials = helper.getGoogleCredentials(json);
    assertThat(credentials.getAccessToken().getTokenValue()).isEqualTo("recovered-token");
    assertThat(loadCalls.get()).isEqualTo(1);
    assertThat(unscoped.createScopedCalls.get()).isEqualTo(1);
    assertThat(refreshCalls.get()).isEqualTo(2);
  }

  @Test
  public void getGoogleCredentials_concurrentColdStart_loadsAndScopesOnce() throws Exception {
    String json = "{\"id\":\"concurrent\"}";
    int threadCount = 8;
    AtomicInteger loadCalls = new AtomicInteger();
    FakeCredentials unscoped = new FakeCredentials(() -> freshToken("token"));
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          loadCalls.incrementAndGet();
          return unscoped;
        });
    CyclicBarrier startBarrier = new CyclicBarrier(threadCount);
    ExecutorService executor = Executors.newFixedThreadPool(threadCount);
    try {
      List<Future<GoogleCredentials>> futures = new ArrayList<>(threadCount);
      for (int i = 0; i < threadCount; i++) {
        futures.add(
            executor.submit(() -> {
              startBarrier.await(TIMEOUT_SECONDS, SECONDS);
              return helper.getGoogleCredentials(json);
            }));
      }
      GoogleCredentials first = futures.get(0).get(TIMEOUT_SECONDS, SECONDS);
      for (Future<GoogleCredentials> future : futures) {
        assertThat(future.get(TIMEOUT_SECONDS, SECONDS)).isSameInstanceAs(first);
      }
    } finally {
      executor.shutdownNow();
      executor.awaitTermination(TIMEOUT_SECONDS, SECONDS);
    }

    assertThat(loadCalls.get()).isEqualTo(1);
    assertThat(unscoped.createScopedCalls.get()).isEqualTo(1);
  }

  @Test
  public void getGoogleCredentials_blockingRefresh_doesNotBlockDifferentKey() throws Exception {
    String keyA = "{\"id\":\"a\"}";
    String keyB = "{\"id\":\"b\"}";
    CountDownLatch refreshStarted = new CountDownLatch(1);
    CountDownLatch allowRefreshFinish = new CountDownLatch(1);
    GoogleCredentialsHelper helper =
        new GoogleCredentialsHelper(key -> {
          if (keyA.equals(key)) {
            return new FakeCredentials(() -> {
              refreshStarted.countDown();
              try {
                if (!allowRefreshFinish.await(TIMEOUT_SECONDS, SECONDS)) {
                  throw new IOException("timed out waiting to finish refresh");
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted during refresh", e);
              }
              return freshToken("token-a");
            });
          }
          return new FakeCredentials(() -> freshToken("token-b"));
        });
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<GoogleCredentials> futureA = executor.submit(() -> helper.getGoogleCredentials(keyA));
      assertThat(refreshStarted.await(TIMEOUT_SECONDS, SECONDS)).isTrue();

      GoogleCredentials credB = helper.getGoogleCredentials(keyB);
      assertThat(futureA.isDone()).isFalse();

      allowRefreshFinish.countDown();
      GoogleCredentials credA = futureA.get(TIMEOUT_SECONDS, SECONDS);

      assertThat(credA).isNotSameInstanceAs(credB);
      assertThat(credA.getAccessToken().getTokenValue()).isEqualTo("token-a");
      assertThat(credB.getAccessToken().getTokenValue()).isEqualTo("token-b");
    } finally {
      allowRefreshFinish.countDown();
      executor.shutdownNow();
      executor.awaitTermination(TIMEOUT_SECONDS, SECONDS);
    }
  }

  private static AccessToken freshToken(String value) {
    return new AccessToken(value, Date.from(Instant.now().plus(Duration.ofHours(1))));
  }

  private static AccessToken expiredToken(String value) {
    return new AccessToken(value, Date.from(Instant.now().minus(Duration.ofHours(1))));
  }

  @FunctionalInterface
  private interface TokenSupplier {
    AccessToken get() throws IOException;
  }

  private static class FakeCredentials extends GoogleCredentials {
    private final TokenSupplier tokenSupplier;
    final AtomicInteger createScopedCalls;
    final AtomicReference<Collection<String>> lastScopes;
    final AtomicInteger refreshCalls = new AtomicInteger();

    FakeCredentials(TokenSupplier tokenSupplier) {
      this(tokenSupplier, new AtomicInteger(), new AtomicReference<>());
    }

    private FakeCredentials(
        TokenSupplier tokenSupplier,
        AtomicInteger createScopedCalls,
        AtomicReference<Collection<String>> lastScopes) {
      this.tokenSupplier = tokenSupplier;
      this.createScopedCalls = createScopedCalls;
      this.lastScopes = lastScopes;
    }

    @Override
    public GoogleCredentials createScoped(Collection<String> scopes) {
      createScopedCalls.incrementAndGet();
      lastScopes.set(ImmutableList.copyOf(scopes));
      return new FakeCredentials(tokenSupplier, createScopedCalls, lastScopes);
    }

    @Override
    public AccessToken refreshAccessToken() throws IOException {
      refreshCalls.incrementAndGet();
      return tokenSupplier.get();
    }
  }
}
