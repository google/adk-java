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

import static com.google.adk.models.LocalModelServer.GENERATE_CONTENT_JSON;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.net.InetAddresses;
import com.google.genai.Client;
import com.google.genai.errors.ApiException;
import com.google.genai.types.Content;
import com.google.genai.types.HttpRetryOptions;
import com.google.genai.types.Part;
import com.sun.net.httpserver.HttpServer;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests Gemini builder validation and retry behavior against a local HTTP endpoint. */
@RunWith(JUnit4.class)
public final class GeminiBuilderTest {

  private static final String MODEL = "gemini-test-model";
  private static final String UNAVAILABLE_JSON =
      "{\"error\":{\"code\":503,\"message\":\"Temporarily"
          + " unavailable\",\"status\":\"UNAVAILABLE\"}}";

  @Test
  public void generateContent_withRetries_retriesServiceUnavailable() throws IOException {
    generateWithRetryOptions(3, 2).assertComplete().assertNoErrors().assertValueCount(1);
  }

  @Test
  public void generateContent_withOneAttempt_propagatesServiceUnavailable() throws IOException {
    generateWithRetryOptions(1, 1)
        .assertError(
            error -> {
              Throwable cause = error instanceof ExecutionException ? error.getCause() : error;
              return cause instanceof ApiException apiError && apiError.code() == 503;
            })
        .assertNoValues();
  }

  @Test
  public void builder_withExplicitClientAndRetryOptions_rejectsConflictingOptions() {
    try (Client client = Client.builder().vertexAI(false).apiKey("test-api-key").build()) {
      Gemini.Builder builder =
          Gemini.builder()
              .modelName(MODEL)
              .apiClient(client)
              .retryOptions(HttpRetryOptions.builder().attempts(1).build());

      IllegalStateException exception = assertThrows(IllegalStateException.class, builder::build);

      assertThat(exception)
          .hasMessageThat()
          .contains("set retry options in the Client's HttpOptions instead.");
      assertThat(builder.retryOptions(null).build().model()).isEqualTo(MODEL);
    }
  }

  @Test
  public void constructors_withNullArguments_rejectInsteadOfUsingDefaultClient() {
    assertThrows(NullPointerException.class, () -> new Gemini(MODEL, (Client) null));
    assertThrows(NullPointerException.class, () -> new Gemini(MODEL, (String) null));
    assertThrows(NullPointerException.class, () -> new Gemini(MODEL, (VertexCredentials) null));
  }

  @Test
  public void builder_withoutModelName_rejectsMissingModelName() {
    assertThrows(NullPointerException.class, () -> Gemini.builder().apiKey("test-api-key").build());
  }

  private static TestSubscriber<LlmResponse> generateWithRetryOptions(
      int attempts, int expectedRequests) throws IOException {
    AtomicInteger receivedRequests = new AtomicInteger();
    HttpServer server =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            exchange.getRequestBody().readAllBytes();
            boolean firstRequest = receivedRequests.incrementAndGet() == 1;
            byte[] body = (firstRequest ? UNAVAILABLE_JSON : GENERATE_CONTENT_JSON).getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(firstRequest ? 503 : 200, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    server.start();
    Optional<String> baseUrl =
        Optional.of(
            "http://"
                + InetAddresses.toUriString(server.getAddress().getAddress())
                + ":"
                + server.getAddress().getPort());
    Client.setDefaultBaseUrls(baseUrl, baseUrl);
    try {
      Gemini gemini =
          Gemini.builder()
              .modelName(MODEL)
              .apiKey("test-api-key")
              .retryOptions(
                  HttpRetryOptions.builder()
                      .attempts(attempts)
                      .initialDelay(0.01)
                      .jitter(0.0)
                      .build())
              .build();
      LlmRequest request =
          LlmRequest.builder()
              .contents(
                  ImmutableList.of(
                      Content.builder().role("user").parts(Part.fromText("hello")).build()))
              .build();
      TestSubscriber<LlmResponse> response =
          gemini
              .generateContent(request, /* stream= */ false)
              .subscribeOn(Schedulers.io())
              .test()
              .awaitDone(10, TimeUnit.SECONDS);
      assertThat(receivedRequests.get()).isEqualTo(expectedRequests);
      return response;
    } finally {
      Client.setDefaultBaseUrls(Optional.empty(), Optional.empty());
      server.stop(0);
    }
  }
}
