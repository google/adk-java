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

package com.google.adk.workflow;

import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.exceptions.Exceptions;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The work started by one activation of a workflow node, that is one attempt at running it: its
 * body, its tool call, the child runs it started and the attempts of the nodes it runs. Closing the
 * scope cancels the body, the tool call and the child runs, and completes once all of that work has
 * stopped, so a retry, the caller and the successors never overlap it. The scope only waits for the
 * attempts of the nodes it runs: whoever runs a node cancels its attempt.
 */
final class ActivationScope {
  private final @Nullable ActivationScope parent;
  private final CompletableSubject stopped = CompletableSubject.create();

  @GuardedBy("this")
  private final Set<Work> running = new LinkedHashSet<>();

  @GuardedBy("this")
  private boolean closed;

  @GuardedBy("this")
  private @Nullable Completable closing;

  /** Creates the scope of an attempt run under the attempt that owns {@code parent}, if any. */
  ActivationScope(@Nullable ActivationScope parent) {
    this.parent = parent;
  }

  /**
   * Starts the attempt in its parent's scope, which then waits for this scope to close but does not
   * cancel the attempt. Canceling the attempt's run closes it.
   *
   * @return false if the parent's scope is closed, so the attempt must not start
   */
  boolean open() {
    return parent == null || parent.add(Disposable.empty(), stopped);
  }

  /**
   * Records work this attempt started, unless the scope is closed. Closing the scope disposes
   * {@code cancel} and waits for {@code stopped}, which must not fail.
   *
   * @return false if the scope is closed, so the work must not start
   */
  boolean add(Disposable cancel, Completable stopped) {
    Work work = new Work(cancel, stopped);
    synchronized (this) {
      if (closed) {
        return false;
      }
      running.add(work);
    }
    // Removed as it stops, so a close that comes later does not wait for it.
    var unused = stopped.subscribe(() -> remove(work));
    return true;
  }

  private synchronized void remove(Work work) {
    running.remove(work);
  }

  /** Returns whether the scope rejects new work, after {@link #cancel} or {@link #close}. */
  synchronized boolean isClosed() {
    return closed;
  }

  /**
   * Returns what {@code supplier} gives while no cancel or close can start, or empty if the scope
   * is closed.
   */
  synchronized <T> Optional<T> ifOpen(Supplier<T> supplier) {
    return closed ? Optional.empty() : Optional.of(supplier.get());
  }

  /**
   * Rejects new work and cancels the work still running, newest first, without waiting for it. A
   * {@link FunctionNode}'s cancel calls it, so the child runs of its body, which registered first,
   * see their cancel before the body sees its interrupt.
   */
  void cancel() {
    ImmutableList<Work> toCancel;
    synchronized (this) {
      closed = true;
      toCancel = ImmutableList.copyOf(running).reverse();
    }
    toCancel.forEach(work -> disposeReporting(work.cancel()));
  }

  /**
   * Rejects new work, cancels the work still running, newest first, and returns a {@link
   * Completable} that completes once that work has stopped: on the subscribing thread if it already
   * has, else on an io thread. Calls after the first return the same {@code Completable}.
   */
  Completable close() {
    ImmutableList<Work> toStop;
    CompletableSubject allStopped = CompletableSubject.create();
    Completable done;
    synchronized (this) {
      closed = true;
      if (closing != null) {
        return closing;
      }
      toStop = ImmutableList.copyOf(running).reverse();
      done =
          Completable.defer(() ->
              allStopped.hasComplete()
                  // Stays on the current thread, so an inline Runner keeps the caller's thread.
                  ? Completable.complete()
                  // Off the thread of the work that stops last, which may be an interrupted
                  // body's, onto an io thread that a cancel cannot interrupt. Not the Runner's
                  // scheduler: a bounded one could hold the end behind the work holding its
                  // threads, and an inline one would run it on that interrupted thread.
                  : allStopped.observeOn(Schedulers.from(Schedulers.io()::scheduleDirect)));
      closing = done;
    }
    toStop.forEach(work -> disposeReporting(work.cancel()));
    Completable.merge(toStop.stream().map(Work::stopped).collect(toImmutableList()))
        .subscribe(allStopped);
    var unused = allStopped.subscribe(stopped::onComplete);
    return done;
  }

  /**
   * Disposes {@code disposable} and sends an exception it throws to {@link RxJavaPlugins}, so a
   * cancel that throws, such as a tool's cleanup, does not stop the cancels and waits after it.
   */
  static void disposeReporting(Disposable disposable) {
    try {
      disposable.dispose();
    } catch (Throwable e) {
      Exceptions.throwIfFatal(e);
      RxJavaPlugins.onError(e);
    }
  }

  /**
   * One piece of work: {@code cancel} asks it to stop, and {@code stopped} completes once it has.
   */
  private record Work(Disposable cancel, Completable stopped) {}
}
