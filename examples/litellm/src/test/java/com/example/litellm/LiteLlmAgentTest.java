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

package com.example.litellm;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.chat.ChatCompletionsHttpException;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class LiteLlmAgentTest {
  private record Request(String authorization, JsonNode body) {}

  private final ObjectMapper mapper = new ObjectMapper();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private String baseUrl;

  @BeforeEach
  void startProxy() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
  }

  @AfterEach
  void stopProxy() {
    server.stop(0);
  }

  private void respondWith(String contentType, String... replies) {
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          try (exchange) {
            int turn = requests.size();
            requests.add(
                new Request(
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    mapper.readTree(exchange.getRequestBody())));
            if (turn >= replies.length) {
              exchange.sendResponseHeaders(400, -1);
              return;
            }
            byte[] response = replies[turn].getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
          }
        });
    server.start();
  }

  @Test
  void streamingAgentSendsToolResultBackToProxy() throws Exception {
    respondWith(
        "text/event-stream",
        """
        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"lookupStock","arguments":"{\\"item\\":"}}]}}]}

        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"pencil\\"}"}}]}}]}

        data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

        data: [DONE]
        """,
        """
        data: {"choices":[{"delta":{"content":"12 "}}]}

        data: {"choices":[{"delta":{"content":"pencils."}}]}

        data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

        data: [DONE]
        """);

    var model = LiteLlmAgent.proxyModel("team/inventory", baseUrl, "test-key");
    assertEquals(List.of("12 ", "pencils."), LiteLlmAgent.run(model).toList().blockingGet());

    assertEquals(2, requests.size());
    for (Request request : requests) {
      assertEquals("Bearer test-key", request.authorization());
      assertEquals("team/inventory", request.body().path("model").asText());
      assertTrue(request.body().path("stream").asBoolean());
    }
    assertEquals("lookupStock", requests.get(0).body().at("/tools/0/function/name").asText());
    JsonNode messages = requests.get(1).body().get("messages");
    assertEquals("call_1", messages.get(messages.size() - 2).at("/tool_calls/0/id").asText());
    JsonNode result = messages.get(messages.size() - 1);
    assertEquals("tool", result.path("role").asText());
    assertEquals("call_1", result.path("tool_call_id").asText());
    assertEquals(12, mapper.readTree(result.path("content").asText()).path("quantity").asInt());
  }

  @Test
  void proxyErrorReachesTheCaller() {
    respondWith("application/json");
    var model = LiteLlmAgent.proxyModel("unknown", baseUrl, null);
    LiteLlmAgent.run(model)
        .test()
        .awaitDone(10, TimeUnit.SECONDS)
        .assertNoValues()
        .assertError(
            error -> error instanceof ChatCompletionsHttpException e && e.statusCode() == 400);
  }

  @Test
  void nonStreamingRequestWorksWithoutProxyKey() {
    respondWith(
        "application/json",
        """
        {"choices":[{"message":{"role":"assistant","content":"Hello"},"finish_reason":"stop"}]}
        """);
    var model = LiteLlmAgent.proxyModel("local", baseUrl + "/", null);
    LlmRequest request =
        LlmRequest.builder().contents(List.of(Content.fromParts(Part.fromText("Hi")))).build();
    var response = model.generateContent(request, false).blockingSingle();
    assertEquals("Hello", response.content().get().parts().get().get(0).text().get());
    assertNull(requests.get(0).authorization());
    assertFalse(requests.get(0).body().get("stream").asBoolean());
    assertEquals("local", requests.get(0).body().path("model").asText());
  }
}
