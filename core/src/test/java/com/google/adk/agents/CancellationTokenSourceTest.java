/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.agents;

import static com.google.common.truth.Truth.assertThat;

import io.reactivex.rxjava3.observers.TestObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class CancellationTokenSourceTest {

  @Test
  public void cancel_isVisibleThroughTokenAndIdempotent() {
    CancellationTokenSource source = new CancellationTokenSource();

    assertThat(source.isCancellationRequested()).isFalse();
    assertThat(source.token().isCancellationRequested()).isFalse();

    TestObserver<Void> observer = source.token().onCancellation().test();
    observer.assertNotComplete();

    source.cancel();
    source.cancel();

    assertThat(source.isCancellationRequested()).isTrue();
    assertThat(source.token().isCancellationRequested()).isTrue();
    observer.assertComplete().assertNoErrors();
  }

  @Test
  public void onCancellation_subscribedAfterCancel_completesImmediately() {
    CancellationTokenSource source = new CancellationTokenSource();
    source.cancel();

    source.token().onCancellation().test().assertComplete().assertNoErrors();
  }

  @Test
  public void close_requestsCancellation() {
    CancellationTokenSource source = new CancellationTokenSource();

    source.close();

    assertThat(source.token().isCancellationRequested()).isTrue();
    source.token().onCancellation().test().assertComplete().assertNoErrors();
  }

  @Test
  public void none_isNeverCancelled() {
    CancellationToken none = CancellationToken.none();

    assertThat(none.isCancellationRequested()).isFalse();
    TestObserver<Void> observer = none.onCancellation().test();
    observer.assertNotComplete().assertNoErrors();
    observer.dispose();
  }

  @Test
  public void cancel_isThreadSafeAndNotifiesObserversOnce() throws Exception {
    CancellationTokenSource source = new CancellationTokenSource();
    AtomicInteger notifications = new AtomicInteger();
    source.token().onCancellation().subscribe(notifications::incrementAndGet);

    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  source.cancel();
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(5, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(source.token().isCancellationRequested()).isTrue();
    assertThat(notifications.get()).isEqualTo(1);
  }
}
