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

package com.google.adk.models;

import com.google.genai.types.LiveSendClientContentParameters;
import com.google.genai.types.LiveSendRealtimeInputParameters;
import com.google.genai.types.LiveSendToolResponseParameters;
import com.google.genai.types.LiveServerMessage;
import com.google.genai.types.SessionResumptionConfig;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Replaces a Gemini Live transport on a server GoAway, keeping the caller's streams open. */
final class ResumableGeminiLiveTransport implements GeminiLiveTransport {
  // Match the reconnect budget used by ADK Python and Go.
  private static final int MAX_RECONNECTS_WITHOUT_NEW_CHECKPOINT = 5;

  private record Receiver(Consumer<LiveServerMessage> onMessage, Runnable onStreamEnd) {}

  private final SessionResumptionConfig config;
  private final Function<SessionResumptionConfig, CompletableFuture<GeminiLiveTransport>> connect;
  private final CompletableFuture<Void> receiveResult = new CompletableFuture<>();

  // Guarded by this. Sends select a transport in order, even while the next setup is pending.
  private CompletableFuture<GeminiLiveTransport> current;
  private CompletableFuture<Void> pendingSends = CompletableFuture.completedFuture(null);
  private @Nullable String latestHandle;
  private int reconnectsSinceCheckpoint;
  private boolean closed;

  ResumableGeminiLiveTransport(
      GeminiLiveTransport initial,
      SessionResumptionConfig config,
      Function<SessionResumptionConfig, CompletableFuture<GeminiLiveTransport>> connect) {
    this.current = CompletableFuture.completedFuture(initial);
    this.config = config;
    this.connect = connect;
    this.latestHandle = config.handle().filter(handle -> !handle.isEmpty()).orElse(null);
  }

  @Override
  public CompletableFuture<Void> sendClientContent(LiveSendClientContentParameters params) {
    return send(transport -> transport.sendClientContent(params));
  }

  @Override
  public CompletableFuture<Void> sendRealtimeInput(LiveSendRealtimeInputParameters params) {
    return send(transport -> transport.sendRealtimeInput(params));
  }

  @Override
  public CompletableFuture<Void> sendToolResponse(LiveSendToolResponseParameters params) {
    return send(transport -> transport.sendToolResponse(params));
  }

  private CompletableFuture<Void> send(
      Function<GeminiLiveTransport, CompletableFuture<Void>> operation) {
    CompletableFuture<GeminiLiveTransport> selected;
    CompletableFuture<Void> previous;
    CompletableFuture<Void> sent = new CompletableFuture<>();
    synchronized (this) {
      selected = current;
      previous = pendingSends;
      pendingSends = sent;
    }
    previous
        .thenCompose(unused -> selected)
        .thenCompose(transport -> isClosed() ? closedFuture() : operation.apply(transport))
        .whenComplete(
            (unused, failure) -> {
              if (failure == null) {
                sent.complete(null);
              } else {
                sent.completeExceptionally(failure);
              }
            });
    return sent;
  }

  @Override
  public CompletableFuture<Void> receive(
      Consumer<LiveServerMessage> onMessage, Runnable onStreamEnd) {
    CompletableFuture<GeminiLiveTransport> initial;
    synchronized (this) {
      initial = current;
    }
    Receiver receiver = new Receiver(onMessage, onStreamEnd);
    initial
        .thenCompose(transport -> registerReceiver(initial, transport, receiver))
        .whenComplete((unused, error) -> failReceive(initial, error));
    return receiveResult;
  }

  private CompletableFuture<Void> registerReceiver(
      CompletableFuture<GeminiLiveTransport> source,
      GeminiLiveTransport transport,
      Receiver receiver) {
    if (!isCurrent(source)) {
      return CompletableFuture.completedFuture(null);
    }
    try {
      return transport.receive(
          message -> onMessage(source, transport, receiver, message),
          () -> endStream(source, receiver));
    } catch (RuntimeException error) {
      return CompletableFuture.failedFuture(error);
    }
  }

  private void failReceive(
      CompletableFuture<GeminiLiveTransport> source, @Nullable Throwable error) {
    if (error != null && isCurrent(source)) {
      receiveResult.completeExceptionally(error);
    }
  }

  private void onMessage(
      CompletableFuture<GeminiLiveTransport> source,
      GeminiLiveTransport transport,
      Receiver receiver,
      LiveServerMessage message) {
    synchronized (this) {
      if (!isCurrent(source)) {
        return;
      }
      // A server update while the turn is in progress may have no resumable checkpoint.
      message
          .sessionResumptionUpdate()
          .filter(update -> update.resumable().orElse(true))
          .flatMap(update -> update.newHandle())
          .filter(handle -> !handle.isEmpty())
          .ifPresent(
              handle -> {
                latestHandle = handle;
                reconnectsSinceCheckpoint = 0;
              });
    }
    receiver.onMessage().accept(message);
    if (message.goAway().isPresent()) {
      resume(source, transport, receiver);
    }
  }

  private void resume(
      CompletableFuture<GeminiLiveTransport> source,
      GeminiLiveTransport transport,
      Receiver receiver) {
    CompletableFuture<GeminiLiveTransport> next = new CompletableFuture<>();
    CompletableFuture<Void> sendsOnOldConnection;
    String handle;
    String failureMessage;
    synchronized (this) {
      if (!isCurrent(source)) {
        return;
      }
      handle = latestHandle;
      sendsOnOldConnection = pendingSends;
      if (handle == null) {
        failureMessage = "Gemini Live sent GoAway without a usable resumption handle.";
      } else if (reconnectsSinceCheckpoint >= MAX_RECONNECTS_WITHOUT_NEW_CHECKPOINT) {
        failureMessage = "Gemini Live exceeded its reconnect limit without another checkpoint.";
      } else {
        failureMessage = null;
        current = next;
        reconnectsSinceCheckpoint++;
      }
    }
    if (failureMessage != null) {
      receiveResult.completeExceptionally(new IllegalStateException(failureMessage));
      return;
    }

    // Close the old transport even when a send fails. Only start the replacement after its
    // preceding sends have finished and the old socket has been told to close.
    sendsOnOldConnection
        .handle((unused, failure) -> failure)
        .thenCompose(
            failure ->
                transport
                    .close()
                    .thenCompose(
                        unused ->
                            failure == null
                                ? CompletableFuture.completedFuture(null)
                                : CompletableFuture.failedFuture(failure)))
        .thenCompose(
            unused ->
                isClosed()
                    ? closedFuture()
                    : connect.apply(config.toBuilder().handle(handle).build()))
        .whenComplete(
            (replacement, error) -> {
              if (error == null) {
                registerReceiver(next, replacement, receiver)
                    .whenComplete(
                        (unused, registrationFailure) -> {
                          failReceive(next, registrationFailure);
                          // Even a transport whose receiver failed must be available to close().
                          next.complete(replacement);
                        });
              } else {
                failReceive(next, error);
                next.completeExceptionally(error);
              }
            });
  }

  private void endStream(CompletableFuture<GeminiLiveTransport> source, Receiver receiver) {
    synchronized (this) {
      if (!isCurrent(source)) {
        return;
      }
      closed = true;
    }
    receiveResult.complete(null);
    receiver.onStreamEnd().run();
  }

  private synchronized boolean isCurrent(CompletableFuture<GeminiLiveTransport> source) {
    return !closed && current == source;
  }

  private synchronized boolean isClosed() {
    return closed;
  }

  private static <T> CompletableFuture<T> closedFuture() {
    return CompletableFuture.failedFuture(
        new CancellationException("Gemini Live transport closed"));
  }

  @Override
  public CompletableFuture<Void> close() {
    CompletableFuture<GeminiLiveTransport> selected;
    synchronized (this) {
      if (closed) {
        return CompletableFuture.completedFuture(null);
      }
      closed = true;
      selected = current;
    }
    receiveResult.complete(null);
    return selected
        .handle((transport, failure) -> transport)
        .thenCompose(
            transport ->
                transport == null ? CompletableFuture.completedFuture(null) : transport.close());
  }
}
