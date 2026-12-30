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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
  private final IdentityHashMap<T, Integer> inFlightCalls = new IdentityHashMap<>();

  // Replaced sessions waiting for their in-flight calls to finish before closing.
  @GuardedBy("this")
  private final IdentityHashMap<T, Consumer<T>> retiringSessions = new IdentityHashMap<>();

  @GuardedBy("this")
  private boolean failed;

  @GuardedBy("this")
  private boolean terminated;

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

  /**
   * Marks {@code failedSession} as dropped by the server so replacement closes it right away rather
   * than waiting for sibling calls still on the dead session.
   */
  void markTerminated(T failedSession) {
    markFailed(failedSession, /* closeImmediately= */ true);
  }

  /** Marks {@code failedSession} for replacement unless the tools already moved on from it. */
  void markFailed(T failedSession) {
    markFailed(failedSession, /* closeImmediately= */ false);
  }

  @SuppressWarnings("ReferenceEquality") // Compare session instances by identity.
  private void markFailed(T failedSession, boolean closeImmediately) {
    Consumer<T> closeNow = null;
    synchronized (this) {
      if (session == failedSession) {
        failed = true;
        terminated |= closeImmediately;
      } else if (closeImmediately) {
        closeNow = retiringSessions.remove(failedSession);
        if (closeNow != null) {
          removeInstalled(failedSession);
        }
      }
    }
    if (closeNow != null) {
      closeNow.accept(failedSession);
    }
  }

  /** Result of atomically claiming a call on the current session. */
  enum ClaimState {
    CLAIMED,
    NEEDS_REPLACEMENT,
    CLOSED_UNFAILED,
    CLOSED_FAILED
  }

  /** Atomic snapshot returned by {@link #claimCall()}. */
  record CallClaim<T>(T session, ClaimState state) {}

  /** Atomically claims an in-flight call on the current session or reports why it could not. */
  synchronized CallClaim<T> claimCall() {
    if (closed) {
      return new CallClaim<>(
          session, failed ? ClaimState.CLOSED_FAILED : ClaimState.CLOSED_UNFAILED);
    }
    if (failed) {
      return new CallClaim<>(session, ClaimState.NEEDS_REPLACEMENT);
    }
    inFlightCalls.merge(session, 1, Integer::sum);
    return new CallClaim<>(session, ClaimState.CLAIMED);
  }

  /** Claims an in-flight call on {@code activeSession} if it is still the open current session. */
  @SuppressWarnings("ReferenceEquality") // Compare session instances by identity.
  synchronized boolean beginCallIfCurrent(T activeSession) {
    if (closed || session != activeSession) {
      return false;
    }
    inFlightCalls.merge(activeSession, 1, Integer::sum);
    return true;
  }

  void endCall(T activeSession) {
    Consumer<T> closeNow = null;
    synchronized (this) {
      Integer count = inFlightCalls.get(activeSession);
      if (count == null || count <= 1) {
        inFlightCalls.remove(activeSession);
        closeNow = retiringSessions.remove(activeSession);
        if (closeNow != null) {
          removeInstalled(activeSession);
        }
      } else {
        inFlightCalls.put(activeSession, count - 1);
      }
    }
    if (closeNow != null) {
      closeNow.accept(activeSession);
    }
  }

  /** Releases a call already claimed via {@link #claimCall}. */
  <R> Single<R> finishClaimedCall(T activeSession, Single<R> call) {
    return Single.using(() -> activeSession, unused -> call, this::endCall);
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
    return Single.fromCallable(() -> {
      try {
        return pending.future.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw e;
      } catch (ExecutionException e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        if (cause instanceof Error error) {
          throw error;
        }
        throw new McpToolException("Failed to replace the MCP session", cause);
      }
    });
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
              var unused = emitter.tryOnError(wrapReplacementFailure(error));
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

  private static Throwable wrapReplacementFailure(Throwable error) {
    // Each caller attaches its own suppressed error, so give every caller a fresh wrapper.
    return error instanceof Error
        ? error
        : new McpToolException("Failed to replace the MCP session", error);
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

  /** Stops replacements and returns every open session this holder tracks or is retiring. */
  synchronized ImmutableList<T> close() {
    closed = true;
    List<T> sessions = new ArrayList<>(installedSessions);
    for (T retiring : retiringSessions.keySet()) {
      if (!containsSession(sessions, retiring)) {
        sessions.add(retiring);
      }
    }
    installedSessions.clear();
    retiringSessions.clear();
    return ImmutableList.copyOf(sessions);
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
    @Nullable T sessionToClose = null;
    synchronized (this) {
      if (replacement == pending) {
        replacement = null;
      }
      if (error == null && !closed) {
        T previous = session;
        boolean closeNow = terminated;
        session = fresh;
        failed = false;
        terminated = false;
        installed = true;
        retiringSessions.remove(fresh);
        if (trackInstalled && !containsSession(installedSessions, fresh)) {
          installedSessions.add(fresh);
        }
        if (previous != fresh) {
          if (closeNow || !inFlightCalls.containsKey(previous)) {
            removeInstalled(previous);
            retiringSessions.remove(previous);
            sessionToClose = previous;
          } else {
            retiringSessions.put(previous, factory::close);
          }
        }
      }
    }
    if (error != null) {
      pending.future.completeExceptionally(unwrapCompletion(error));
    } else if (installed) {
      try {
        pending.future.complete(fresh);
      } finally {
        if (sessionToClose != null) {
          factory.close(sessionToClose);
        }
      }
    } else {
      try {
        pending.future.completeExceptionally(
            new IllegalStateException("MCP toolset closed during session replacement"));
      } finally {
        if (fresh != pending.failed) {
          factory.close(fresh);
        }
      }
    }
  }

  @SuppressWarnings("ReferenceEquality") // Compare session instances by identity.
  private static <T> boolean containsSession(List<T> sessions, T target) {
    for (T existing : sessions) {
      if (existing == target) {
        return true;
      }
    }
    return false;
  }

  @SuppressWarnings("ReferenceEquality") // Compare session instances by identity.
  @GuardedBy("this")
  private void removeInstalled(T target) {
    installedSessions.removeIf(existing -> existing == target);
  }

  /** A replacement in progress. */
  private static final class Replacement<T> {
    private final T failed;
    private final CompletableFuture<T> future = new CompletableFuture<>();

    private Replacement(T failed) {
      this.failed = failed;
    }
  }
}
