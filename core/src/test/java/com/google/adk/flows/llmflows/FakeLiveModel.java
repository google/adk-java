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

package com.google.adk.flows.llmflows;

import static com.google.common.truth.Truth.assertThat;

import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.Gemini;
import com.google.adk.models.GeminiLiveTransport;
import com.google.adk.models.LlmRequest;
import com.google.genai.types.LiveConnectConfig;
import com.google.genai.types.LiveSendClientContentParameters;
import com.google.genai.types.LiveSendRealtimeInputParameters;
import com.google.genai.types.LiveSendToolResponseParameters;
import com.google.genai.types.LiveServerMessage;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** A {@link Gemini} whose live connections run over in-process transports, for live flow tests. */
final class FakeLiveModel extends Gemini {
  final List<FakeLiveTransport> transports = new CopyOnWriteArrayList<>();
  final List<LlmRequest> connectRequests = new CopyOnWriteArrayList<>();

  FakeLiveModel() {
    super("gemini-live-2.5-flash", "test-api-key");
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    connectRequests.add(llmRequest);
    return super.connect(llmRequest);
  }

  @Override
  protected CompletableFuture<GeminiLiveTransport> connectLiveTransport(
      String modelName, LiveConnectConfig config) {
    FakeLiveTransport transport = new FakeLiveTransport();
    transports.add(transport);
    return CompletableFuture.completedFuture(transport);
  }

  FakeLiveTransport awaitConnection(int index) throws InterruptedException {
    await(() -> transports.size() > index && transports.get(index).receiver.isDone());
    return transports.get(index);
  }

  /** Waits up to five seconds for {@code condition}, then asserts it holds. */
  static void await(BooleanSupplier condition) throws InterruptedException {
    for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) {
      Thread.sleep(50);
    }
    assertThat(condition.getAsBoolean()).isTrue();
  }

  /** Records what a connection sends and lets the test push server messages. */
  static final class FakeLiveTransport implements GeminiLiveTransport {
    final List<LiveSendClientContentParameters> clientContents = new CopyOnWriteArrayList<>();
    final List<LiveSendToolResponseParameters> toolResponses = new CopyOnWriteArrayList<>();
    final AtomicInteger closeCount = new AtomicInteger();
    final CompletableFuture<Consumer<LiveServerMessage>> receiver = new CompletableFuture<>();

    void push(LiveServerMessage message) {
      receiver.join().accept(message);
    }

    @Override
    public CompletableFuture<Void> sendClientContent(LiveSendClientContentParameters params) {
      clientContents.add(params);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> sendRealtimeInput(LiveSendRealtimeInputParameters params) {
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> sendToolResponse(LiveSendToolResponseParameters params) {
      toolResponses.add(params);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> receive(
        Consumer<LiveServerMessage> onMessage, Runnable onStreamEnd) {
      receiver.complete(onMessage);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> close() {
      closeCount.incrementAndGet();
      return CompletableFuture.completedFuture(null);
    }
  }
}
