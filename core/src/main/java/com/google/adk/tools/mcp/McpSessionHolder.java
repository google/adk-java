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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.ThreadSafe;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/** The MCP session that the tools of one toolset share, and its replacement once it fails. */
@ThreadSafe
final class McpSessionHolder<T> {

  /** Creates the sessions that replace a failed one. */
  interface SessionFactory<T> {
    /** Creates an initialized session to replace {@code failed}, closing it if it cannot start. */
    CompletionStage<T> newSession(T failed);

    void close(T session);
  }

  // Blocking stdio calls after a replacement take turns, since stdio rejects concurrent sends.
  private final Semaphore turn = new Semaphore(1, /* fair= */ true);
  private final boolean trackInstalled;

  @GuardedBy("this")
  private T session;

  @GuardedBy("this")
  private final List<T> installedSessions = new ArrayList<>();

  @GuardedBy("this")
  private boolean failed;

  @GuardedBy("this")
  private boolean closed;

  @GuardedBy("this")
  private @Nullable Replacement<T> replacement;

  static <T> McpSessionHolder<T> untracked(T session) {
    return new McpSessionHolder<>(session, /* trackInstalled= */ false);
  }

  McpSessionHolder(T session) {
    this(session, /* trackInstalled= */ true);
  }

  private McpSessionHolder(T session, boolean trackInstalled) {
    this.session = checkNotNull(session);
    this.trackInstalled = trackInstalled;
    if (trackInstalled) {
      this.installedSessions.add(session);
    }
  }

  synchronized T session() {
    return session;
  }

  synchronized boolean isClosed() {
    return closed;
  }

  /** Whether the session failed, so the next call must replace it first. */
  synchronized boolean needsReplacement() {
    return failed;
  }

  /** Marks {@code failedSession} for replacement unless the tools already moved on from it. */
  @SuppressWarnings("ReferenceEquality") // Compare session instances by identity.
  synchronized void markFailed(T failedSession) {
    if (session == failedSession) {
      failed = true;
    }
  }

  /**
   * Returns the session, first replacing it if it failed. One replacement runs at a time, on a
   * thread no caller owns, so a caller that goes away leaves it running for the others.
   */
  Single<T> replace(SessionFactory<T> factory, boolean blocks) {
    return Single.defer(() -> {
      Replacement<T> pending;
      boolean start = false;
      synchronized (this) {
        if (closed) {
          return Single.error(new IllegalStateException("MCP toolset is closed"));
        }
        if (!failed) {
          return Single.just(session);
        }
        if (replacement == null) {
          replacement = new Replacement<>(session);
          start = true;
        }
        pending = replacement;
        pending.callers.incrementAndGet();
      }
      if (start) {
        try {
          var unused = Schedulers.io().scheduleDirect(() -> start(pending, factory));
        } catch (Throwable e) {
          finish(pending, null, e, factory);
          if (e instanceof Error error) {
            throw error;
          }
        }
      }
      return blocks ? awaitSync(pending) : awaitAsync(pending);
    });
  }

  private Single<T> awaitSync(Replacement<T> pending) {
    return Single.fromCallable(() -> awaitFuture(pending.future))
        .onErrorResumeNext(
            e -> Single.error(e instanceof InterruptedException ? e : wrapIfShared(pending, e)));
  }

  static <V> V awaitFuture(CompletableFuture<V> future) throws Exception {
    try {
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      if (cause instanceof Exception exception) {
        throw exception;
      }
      if (cause instanceof Error error) {
        throw error;
      }
      throw new IllegalStateException("Unexpected throwable", cause);
    }
  }

  private Single<T> awaitAsync(Replacement<T> pending) {
    return Single.create(emitter -> {
      AtomicReference<@Nullable T> value = new AtomicReference<>();
      AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
      // Capture the caller's context before registering on a shared future.
      Runnable deliver =
          RxJavaPlugins.onSchedule(() -> {
            if (emitter.isDisposed()) {
              return;
            }
            Throwable error = failure.get();
            if (error != null) {
              var unused = emitter.tryOnError(wrapIfShared(pending, error));
            } else {
              emitter.onSuccess(checkNotNull(value.get()));
            }
          });
      var unused =
          pending.future.whenComplete((fresh, error) -> {
            if (error != null) {
              failure.set(unwrapCompletion(error));
            } else {
              value.set(fresh);
            }
            deliver.run();
          });
    });
  }

  private Throwable wrapIfShared(Replacement<T> pending, Throwable error) {
    // Each caller adds its own error to the failure, so a shared one is wrapped.
    return pending.callers.get() > 1
        ? new McpToolException("Failed to replace the MCP session", error)
        : error;
  }

  private static Throwable unwrapCompletion(Throwable error) {
    return error instanceof CompletionException && error.getCause() != null
        ? error.getCause()
        : error;
  }

  /** Runs a blocking {@code call} once the blocking calls that started before it finished. */
  <R> Single<R> inTurn(Single<R> call) {
    return Single.using(
        () -> {
          try {
            turn.acquire();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
          }
          return turn;
        },
        unused -> call,
        Semaphore::release);
  }

  /** Stops replacements and returns every session this holder started with or installed. */
  synchronized ImmutableList<T> close() {
    closed = true;
    ImmutableList<T> sessions = ImmutableList.copyOf(installedSessions);
    installedSessions.clear();
    return sessions;
  }

  private void start(Replacement<T> pending, SessionFactory<T> factory) {
    try {
      CompletionStage<T> created =
          checkNotNull(
              factory.newSession(pending.failed), "SessionFactory returned a null CompletionStage");
      var unused = created.whenComplete((fresh, error) -> finish(pending, fresh, error, factory));
    } catch (Throwable e) {
      finish(pending, null, e, factory);
      if (e instanceof Error error) {
        throw error;
      }
    }
  }

  @SuppressWarnings("ReferenceEquality") // Compare session instances by identity.
  private void finish(
      Replacement<T> pending,
      @Nullable T fresh,
      @Nullable Throwable error,
      SessionFactory<T> factory) {
    if (error == null && fresh == null) {
      error = new NullPointerException("SessionFactory returned a null session");
    }
    boolean installed = false;
    synchronized (this) {
      if (replacement == pending) {
        replacement = null;
      }
      if (error == null && !closed) {
        session = fresh;
        failed = false;
        installed = true;
        if (trackInstalled && installedSessions.stream().noneMatch(existing -> existing == fresh)) {
          installedSessions.add(fresh);
        }
      }
    }
    if (error != null) {
      pending.future.completeExceptionally(unwrapCompletion(error));
    } else if (installed) {
      pending.future.complete(fresh);
    } else {
      try {
        if (fresh != pending.failed) {
          factory.close(fresh);
        }
      } finally {
        pending.future.completeExceptionally(
            new IllegalStateException("MCP toolset closed during session replacement"));
      }
    }
  }

  /** A replacement in progress, and the callers waiting for it. */
  private static final class Replacement<T> {
    private final T failed;
    private final CompletableFuture<T> future = new CompletableFuture<>();
    private final AtomicInteger callers = new AtomicInteger();

    private Replacement(T failed) {
      this.failed = failed;
    }
  }
}
