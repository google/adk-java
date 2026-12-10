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

package com.google.adk.web;

import static com.google.common.net.HttpHeaders.ORIGIN;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.processors.PublishProcessor;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

/**
 * A file URI a caller sends over {@code /run_live} does not reach the model, which would fetch it
 * with the agent's credentials.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class AdkWebServerLiveFileUriTest {

  private static final String APP = "live_file_app";
  private static final String USER_ID = "caller";
  private static final String SECRET_URI = "gs://victim-bucket/salaries.csv";
  private static final RecordingLiveLlm model = new RecordingLiveLlm();
  private static final HttpClient httpClient = HttpClient.newHttpClient();

  @TestConfiguration
  static class Apps {
    @Bean
    AppLoader appLoader() {
      LlmAgent agent = LlmAgent.builder().name("assistant").model(model).build();
      return new InMemoryAppLoader(App.builder().name(APP).rootAgent(agent).build());
    }
  }

  @LocalServerPort private int port;

  @Test
  void runLive_fileUriInContent_doesNotReachTheModel() throws Exception {
    String sessionId = UUID.randomUUID().toString();
    var created =
        httpClient.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:%d/apps/%s/users/%s/sessions/%s"
                            .formatted(port, APP, USER_ID, sessionId)))
                .header("Content-Type", "application/json")
                .header(ORIGIN, "http://localhost:" + port)
                .POST(BodyPublishers.ofString("{}", UTF_8))
                .build(),
            BodyHandlers.ofString(UTF_8));
    assertThat(created.statusCode()).isEqualTo(200);
    WebSocket ws =
        httpClient
            .newWebSocketBuilder()
            .header(ORIGIN, "http://localhost:" + port)
            .buildAsync(
                URI.create(
                    "ws://localhost:%d/run_live?app_name=%s&user_id=%s&session_id=%s"
                        .formatted(port, APP, USER_ID, sessionId)),
                new WebSocket.Listener() {})
            .get(10, TimeUnit.SECONDS);

    ws.sendText(
            """
            {"content": {"role": "user", "parts": [
              {"text": "Summarize this file"},
              {"fileData": {"fileUri": "%s", "mimeType": "text/csv"}}]}}
            """
                .formatted(SECRET_URI),
            true)
        .get(10, TimeUnit.SECONDS);
    for (int i = 0; i < 100 && model.sent.isEmpty(); i++) {
      Thread.sleep(50);
    }
    ws.abort();

    assertThat(model.sent).isNotEmpty();
    assertThat(
            model.sent.stream()
                .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                .map(Part::fileData)
                .flatMap(Optional::stream))
        .isEmpty();
  }

  /** A live model that records the content each connection is sent. */
  private static final class RecordingLiveLlm extends BaseLlm {
    final List<Content> sent = new CopyOnWriteArrayList<>();

    RecordingLiveLlm() {
      super("recording-live-model");
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
      throw new UnsupportedOperationException();
    }

    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
      PublishProcessor<LlmResponse> responses = PublishProcessor.create();
      return new BaseLlmConnection() {
        @Override
        public Completable sendHistory(List<Content> history) {
          sent.addAll(history);
          return Completable.complete();
        }

        @Override
        public Completable sendContent(Content content) {
          sent.add(content);
          return Completable.complete();
        }

        @Override
        public Completable sendRealtime(Blob blob) {
          return Completable.complete();
        }

        @Override
        public Flowable<LlmResponse> receive() {
          return responses;
        }

        @Override
        public void close() {
          responses.onComplete();
        }

        @Override
        public void close(Throwable throwable) {
          responses.onError(throwable);
        }
      };
    }
  }
}
