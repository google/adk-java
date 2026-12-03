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

package com.google.adk.tools.computeruse;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;

import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.observers.TestObserver;
import io.reactivex.rxjava3.subjects.SingleSubject;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class ComputerActionQueueTest {

  private final ComputerActionQueue queue =
      ComputerActionQueue.forComputer(mock(BaseComputer.class));
  private final List<String> started = new ArrayList<>();

  @Test
  public void enqueue_secondAction_startsAfterFirstSucceeds() {
    SingleSubject<String> first = SingleSubject.create();

    TestObserver<String> firstResult = queue.enqueue(action("first", first)).test();
    TestObserver<String> secondResult = queue.enqueue(action("second", Single.just("2"))).test();

    assertThat(started).containsExactly("first");
    first.onSuccess("1");
    assertThat(started).containsExactly("first", "second").inOrder();
    firstResult.assertValue("1");
    secondResult.assertValue("2");
  }

  @Test
  public void enqueue_firstActionFails_secondStillRuns() {
    SingleSubject<String> first = SingleSubject.create();

    TestObserver<String> firstResult = queue.enqueue(action("first", first)).test();
    TestObserver<String> secondResult = queue.enqueue(action("second", Single.just("2"))).test();
    first.onError(new IllegalStateException("boom"));

    firstResult.assertError(IllegalStateException.class);
    secondResult.assertValue("2");
  }

  @Test
  public void enqueue_waitingActionDisposed_nextWaitsForTheRunningOne() {
    SingleSubject<String> first = SingleSubject.create();

    TestObserver<String> unused = queue.enqueue(action("first", first)).test();
    TestObserver<String> second = queue.enqueue(action("second", Single.just("2"))).test();
    TestObserver<String> third = queue.enqueue(action("third", Single.just("3"))).test();
    second.dispose();

    assertThat(started).containsExactly("first");
    first.onSuccess("1");
    assertThat(started).containsExactly("first", "third").inOrder();
    third.assertValue("3");
  }

  @Test
  public void enqueue_runningActionDisposed_releasesNext() {
    SingleSubject<String> first = SingleSubject.create();

    TestObserver<String> firstResult = queue.enqueue(action("first", first)).test();
    TestObserver<String> secondResult = queue.enqueue(action("second", Single.just("2"))).test();
    firstResult.dispose();

    assertThat(first.hasObservers()).isFalse();
    secondResult.assertValue("2");
  }

  @Test
  public void enqueue_resultHandlerStartsAnotherAction_runsItBeforeReturning() {
    List<String> secondResultsDuringHandler = new ArrayList<>();

    TestObserver<String> unused =
        queue
            .enqueue(action("first", Single.just("1")))
            .doOnSuccess(first ->
                secondResultsDuringHandler.addAll(
                    queue.enqueue(action("second", Single.just("2"))).test().values()))
            .test();

    assertThat(secondResultsDuringHandler).containsExactly("2");
  }

  @Test
  public void enqueue_errorHandlerStartsAnotherAction_runsItBeforeReturning() {
    List<String> secondResultsDuringHandler = new ArrayList<>();

    TestObserver<String> unused =
        queue
            .enqueue(action("first", Single.<String>error(new IllegalStateException("boom"))))
            .doOnError(error ->
                secondResultsDuringHandler.addAll(
                    queue.enqueue(action("second", Single.just("2"))).test().values()))
            .test();

    assertThat(secondResultsDuringHandler).containsExactly("2");
  }

  private Single<String> action(String name, Single<String> result) {
    return Single.defer(() -> {
      started.add(name);
      return result;
    });
  }
}
