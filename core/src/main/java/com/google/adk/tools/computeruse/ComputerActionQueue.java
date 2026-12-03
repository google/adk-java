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

import com.google.common.collect.MapMaker;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Runs the actions on one computer one at a time, in the order they are subscribed.
 *
 * <p>A model response can hold several actions, and tools run concurrently by default.
 */
final class ComputerActionQueue {

  private static final ConcurrentMap<BaseComputer, ComputerActionQueue> QUEUES =
      new MapMaker().weakKeys().makeMap();

  private final AtomicReference<Completable> tail = new AtomicReference<>(Completable.complete());

  private ComputerActionQueue() {}

  /** Returns the queue shared by every action on {@code computer}. */
  static ComputerActionQueue forComputer(BaseComputer computer) {
    return QUEUES.computeIfAbsent(computer, unused -> new ComputerActionQueue());
  }

  /**
   * Returns {@code action} delayed until every action subscribed before it has finished. The action
   * must not start any work before it is subscribed.
   *
   * <p>The next action starts once this one succeeds, fails or is disposed while running. Disposing
   * this one while it waits does not let the next one start before the earlier ones finish.
   */
  <T> Single<T> enqueue(Single<T> action) {
    return Single.create(emitter -> {
      CompletableSubject done = CompletableSubject.create();
      Completable previous = tail.getAndSet(done);
      Slot slot = new Slot(done);
      Disposable waiting =
          previous.subscribe(() -> {
            if (!slot.start()) {
              return;
            }
            // Released before the result moves on, so the code handling it can start
            // another action on the same computer without waiting for itself.
            slot.running(
                action.subscribe(
                    result -> {
                      slot.release();
                      emitter.onSuccess(result);
                    },
                    error -> {
                      slot.release();
                      emitter.tryOnError(error);
                    }));
          });
      emitter.setCancellable(() -> {
        if (slot.cancelWhileWaiting()) {
          // The earlier actions release the next one when they finish.
          waiting.dispose();
          var unused = previous.subscribe(slot::release);
        }
      });
    });
  }

  /** One action's place in the queue. */
  private static final class Slot {
    private final CompletableSubject done;
    private boolean started;
    private boolean cancelled;
    private boolean released;
    private @Nullable Disposable running;

    Slot(CompletableSubject done) {
      this.done = done;
    }

    /** Returns whether the action may start, or releases the slot if it was cancelled first. */
    boolean start() {
      synchronized (this) {
        if (!cancelled) {
          started = true;
          return true;
        }
      }
      release();
      return false;
    }

    void running(Disposable disposable) {
      boolean dispose;
      synchronized (this) {
        running = disposable;
        dispose = cancelled;
      }
      if (dispose) {
        disposable.dispose();
      }
    }

    /**
     * Cancels the action. Returns true if it had not started, so the slot must wait for the earlier
     * actions before releasing; otherwise disposes the action and releases the slot.
     */
    boolean cancelWhileWaiting() {
      Disposable toDispose;
      synchronized (this) {
        cancelled = true;
        if (!started) {
          return true;
        }
        toDispose = running;
      }
      if (toDispose != null) {
        toDispose.dispose();
      }
      release();
      return false;
    }

    void release() {
      synchronized (this) {
        if (released) {
          return;
        }
        released = true;
      }
      done.onComplete();
    }
  }
}
