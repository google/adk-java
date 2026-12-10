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

import static com.google.common.truth.Truth.assertThat;

import com.google.adk.agents.ContextCacheConfig;
import com.google.adk.agents.LlmAgent;
import com.google.adk.events.Event;
import com.google.adk.models.FakeGeminiApi.Kind;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.genai.types.Content;
import com.google.genai.types.LiveConnectConfig;
import com.google.genai.types.LiveSendClientContentParameters;
import com.google.genai.types.LiveSendRealtimeInputParameters;
import com.google.genai.types.LiveSendToolResponseParameters;
import com.google.genai.types.LiveServerMessage;
import com.google.genai.types.Part;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests that part metadata, which the GenAI SDK rejects for Vertex AI, is not sent there. */
@RunWith(JUnit4.class)
public final class GeminiPartMetadataTest {

  private final FakeGeminiApi api = new FakeGeminiApi();

  @Test
  public void generateContent_vertexClient_sendsPartsWithoutPartMetadata() {
    generate(new Gemini("gemini-test", api.vertexClient()), /* stream= */ false);

    assertThat(api.bodies(Kind.GENERATE)).hasSize(1);
    assertThat(api.bodies(Kind.GENERATE).get(0).at("/contents/0/parts/0/text").asText())
        .isEqualTo("hello");
    assertThat(
            api.bodies(Kind.GENERATE).get(0).at("/contents/0/parts/0/partMetadata").isMissingNode())
        .isTrue();
  }

  @Test
  public void generateContentStream_vertexClient_sendsPartsWithoutPartMetadata() {
    generate(new Gemini("gemini-test", api.vertexClient()), /* stream= */ true);

    assertThat(api.bodies(Kind.GENERATE)).hasSize(1);
    assertThat(
            api.bodies(Kind.GENERATE).get(0).at("/contents/0/parts/0/partMetadata").isMissingNode())
        .isTrue();
  }

  @Test
  public void generateContent_geminiApiClient_keepsPartMetadata() {
    generate(new Gemini("gemini-test", api.client()), /* stream= */ false);

    assertThat(
            api.bodies(Kind.GENERATE)
                .get(0)
                .at("/contents/0/parts/0/partMetadata/adk_type")
                .asText())
        .isEqualTo("function_call");
  }

  @Test
  public void connect_vertexClient_sendsContentWithoutPartMetadata() {
    RecordingTransport transport = new RecordingTransport();
    Gemini gemini =
        new Gemini("gemini-live-test", api.vertexClient()) {
          @Override
          protected CompletableFuture<GeminiLiveTransport> connectLiveTransport(
              String modelName, LiveConnectConfig config) {
            return CompletableFuture.completedFuture(transport);
          }
        };

    BaseLlmConnection connection = gemini.connect(LlmRequest.builder().build());
    connection.sendContent(userContent("hello")).blockingAwait();

    Part sent = transport.clientContents.get(0).turns().get().get(0).parts().get().get(0);
    assertThat(sent.text()).hasValue("hello");
    assertThat(sent.partMetadata()).isEmpty();
  }

  @Test
  public void runner_vertexClient_answersAndKeepsPartMetadataOnStoredEvent() {
    api.queueAnswers("42");
    LlmAgent agent =
        LlmAgent.builder()
            .name("assistant")
            .model(new Gemini("gemini-test", api.vertexClient()))
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    List<Event> events =
        runner.runAsync("user", session.id(), userContent("6 times 7?")).toList().blockingGet();

    assertThat(Iterables.getLast(events).stringifyContent()).contains("42");
    assertThat(
            api.bodies(Kind.GENERATE).get(0).at("/contents/0/parts/0/partMetadata").isMissingNode())
        .isTrue();
    Event stored =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet()
            .events()
            .get(0);
    assertThat(stored.content().get().parts().get().get(0).partMetadata())
        .hasValue(ImmutableMap.of("adk_type", "function_call"));
  }

  @Test
  public void generateContent_vertexClientWithContextCache_createsCacheWithoutPartMetadata() {
    Gemini gemini = new Gemini("gemini-test", api.vertexClient());
    ContextCacheConfig cacheConfig =
        new ContextCacheConfig(
            /* cacheIntervals= */ 10, Duration.ofMinutes(30), /* minTokens= */ 0);
    api.queueAnswers("ok", "ok");
    // The first turn's metadata names an expired cache, so the second turn creates a new one.
    CacheMetadata firstTurn =
        gemini
            .generateContent(
                LlmRequest.builder()
                    .model("gemini-test")
                    .contents(ImmutableList.of(userContent("first")))
                    .cacheConfig(cacheConfig)
                    .cacheMetadata(
                        CacheMetadata.builder()
                            .fingerprint("unused")
                            .contentsCount(1)
                            .cacheName("cachedContents/old")
                            .expireTime(Instant.EPOCH)
                            .invocationsUsed(1)
                            .createdAt(Instant.EPOCH)
                            .build())
                    .build(),
                /* stream= */ false)
            .blockingLast()
            .cacheMetadata()
            .get();
    api.queueCacheNames("cachedContents/new");

    var unused =
        gemini
            .generateContent(
                LlmRequest.builder()
                    .model("gemini-test")
                    .contents(
                        ImmutableList.of(
                            userContent("first"), modelContent(), userContent("second")))
                    .cacheConfig(cacheConfig)
                    .cacheMetadata(firstTurn)
                    .cacheableContentsTokenCount(5000)
                    .build(),
                /* stream= */ false)
            .toList()
            .blockingGet();

    assertThat(api.bodies(Kind.CREATE_CACHE)).hasSize(1);
    assertThat(api.bodies(Kind.CREATE_CACHE).get(0).at("/contents/0/parts/0/text").asText())
        .isEqualTo("first");
    assertThat(
            api.bodies(Kind.CREATE_CACHE)
                .get(0)
                .at("/contents/0/parts/0/partMetadata")
                .isMissingNode())
        .isTrue();
  }

  /** A live transport that records the client content sent and never answers. */
  private static final class RecordingTransport implements GeminiLiveTransport {
    final List<LiveSendClientContentParameters> clientContents = new CopyOnWriteArrayList<>();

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
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> receive(
        Consumer<LiveServerMessage> onMessage, Runnable onStreamEnd) {
      return new CompletableFuture<>();
    }

    @Override
    public CompletableFuture<Void> close() {
      return CompletableFuture.completedFuture(null);
    }
  }

  private void generate(Gemini gemini, boolean stream) {
    api.queueAnswers("ok");

    assertThat(gemini.generateContent(request(), stream).toList().blockingGet()).isNotEmpty();
  }

  private static LlmRequest request() {
    return LlmRequest.builder().contents(ImmutableList.of(userContent("hello"))).build();
  }

  private static Content userContent(String text) {
    return Content.builder()
        .role("user")
        .parts(
            Part.fromText(text).toBuilder()
                .partMetadata(ImmutableMap.of("adk_type", "function_call"))
                .build())
        .build();
  }

  private static Content modelContent() {
    return Content.builder().role("model").parts(Part.fromText("ok")).build();
  }
}
