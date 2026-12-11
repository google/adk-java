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

package com.google.adk.models.chat;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.platform.UuidProvider;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.mcp.McpSessionManager;
import com.google.adk.tools.mcp.McpTool;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.Part;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

@RunWith(JUnit4.class)
public final class ChatCompletionsHttpClientTest {
  private static final ObjectMapper objectMapper = JsonBaseModel.getMapper();
  private static final MediaType JSON = MediaType.get("application/json");
  private static final MediaType EVENT_STREAM = MediaType.get("text/event-stream");

  /**
   * Bounded wait for {@link TestSubscriber#await} so a buggy callback wiring cannot hang the test
   * JVM. The mock callbacks fire synchronously in the same thread, so this value is intentionally
   * short -- on a successful run the await returns in microseconds, and on a hung run we fail fast
   * instead of stalling the test suite.
   */
  private static final Duration AWAIT_TIMEOUT = Duration.ofMillis(500);

  @Rule public final MockitoRule mocks = MockitoJUnit.rule();

  @Mock private OkHttpClient mockHttpClient;
  @Mock private Call mockCall;

  private ChatCompletionsHttpClient client;

  @Before
  public void setUp() {
    when(mockHttpClient.newCall(any())).thenReturn(mockCall);
    client =
        ChatCompletionsHttpClient.forTesting(
            HttpOptions.builder().baseUrl("https://example.com/").build(), mockHttpClient);
  }

  /**
   * Wires the per-test mock {@link OkHttpClient} into a fresh {@link ChatCompletionsHttpClient}
   * built from the supplied options. Used by tests that need a non-default {@link HttpOptions}
   * (e.g. custom headers, baseUrl variants) but still want callbacks captured by the mock.
   */
  private ChatCompletionsHttpClient newClientWithMock(HttpOptions options) {
    when(mockHttpClient.newCall(any())).thenReturn(mockCall);
    return ChatCompletionsHttpClient.forTesting(options, mockHttpClient);
  }

  private Response createMockResponse(String body, MediaType mediaType) {
    return createMockResponse(body, mediaType, 200, "OK");
  }

  private Response createMockResponse(String body, MediaType mediaType, int code, String message) {
    Response.Builder builder =
        new Response.Builder()
            .request(new Request.Builder().url("https://example.com/chat/completions").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(message);
    // OkHttp's Response.Builder rejects a null body via its Kotlin @NotNull contract; omit
    // the body() call entirely to model an empty/null response body.
    if (body != null) {
      builder.body(ResponseBody.create(body, mediaType));
    }
    return builder.build();
  }

  /** Returns a minimal {@link LlmRequest} suitable for tests that don't care about the payload. */
  private static LlmRequest minimalRequest() {
    return LlmRequest.builder()
        .model("gpt-4")
        .contents(ImmutableList.of(Content.builder().parts(Part.fromText("hello")).build()))
        .build();
  }

  private Throwable captureError(
      Flowable<LlmResponse> flowable,
      ArgumentCaptor<Callback> callbackCaptor,
      Response mockResponse)
      throws InterruptedException, IOException {
    AtomicReference<Throwable> errorRef = new AtomicReference<>();
    CountDownLatch latch = new CountDownLatch(1);
    var unused =
        flowable.subscribe(
            resp -> {},
            err -> {
              errorRef.set(err);
              latch.countDown();
            },
            latch::countDown);
    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    latch.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);
    return errorRef.get();
  }

  @Test
  public void complete_nonStreaming_sendsCorrectPayload() throws Exception {
    String responseBody =
        """
        {
          "choices": [
            {
              "message": {
                "role": "assistant",
                "content": "Hi"
              },
              "finish_reason": "stop"
            }
          ]
        }
        """;

    Response mockResponse = createMockResponse(responseBody, JSON);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), false).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    LlmResponse response = testSubscriber.values().get(0);

    ArgumentCaptor<Request> requestCaptor = ArgumentCaptor.forClass(Request.class);
    verify(mockHttpClient).newCall(requestCaptor.capture());
    Request capturedRequest = requestCaptor.getValue();
    assertThat(capturedRequest.url().encodedPath()).isEqualTo("/chat/completions");

    Buffer buffer = new Buffer();
    capturedRequest.body().writeTo(buffer);
    JsonNode requestBodyJson = objectMapper.readTree(buffer.readUtf8());
    assertThat(requestBodyJson.get("model").asText()).isEqualTo("gpt-4");
    assertThat(requestBodyJson.get("messages").get(0).get("role").asText()).isEqualTo("user");
    assertThat(requestBodyJson.get("messages").get(0).get("content").asText()).isEqualTo("hello");

    LlmResponse expectedResponse =
        LlmResponse.builder()
            .content(
                Content.builder()
                    .role("model")
                    .parts(ImmutableList.of(Part.fromText("Hi")))
                    .build())
            .finishReason(new FinishReason(FinishReason.Known.STOP.toString()))
            .customMetadata(ImmutableList.of())
            .build();

    assertThat(response).isEqualTo(expectedResponse);
  }

  @Test
  public void complete_mcpToolRunThroughAgent_sendsInputSchemaAsParameters() throws Exception {
    ImmutableMap<String, Object> inputSchema =
        ImmutableMap.of(
            "type", "object",
            "properties", ImmutableMap.of("jobId", ImmutableMap.of("type", "string")),
            "required", ImmutableList.of("jobId"));
    McpTool mcpTool =
        new McpTool(
            McpSchema.Tool.builder("analyze_job", inputSchema).build(),
            mock(McpSyncClient.class),
            mock(McpSessionManager.class));
    BaseLlm model =
        new BaseLlm("test-model") {
          @Override
          public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
            return client.complete(llmRequest, stream);
          }

          @Override
          public BaseLlmConnection connect(LlmRequest llmRequest) {
            throw new UnsupportedOperationException();
          }
        };
    String responseBody =
        """
        {"choices": [{"message": {"role": "assistant", "content": "Done"}, "finish_reason": "stop"}]}
        """;
    doAnswer(
            invocation -> {
              invocation
                  .<Callback>getArgument(0)
                  .onResponse(mockCall, createMockResponse(responseBody, JSON));
              return null;
            })
        .when(mockCall)
        .enqueue(any());
    InMemoryRunner runner =
        new InMemoryRunner(LlmAgent.builder().name("agent").model(model).tools(mcpTool).build());
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    // `var _` needs Java 22, and ADK Java still compiles for Java 17.
    @SuppressWarnings("UnnamedVariable")
    var unused =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("Analyze job 42")))
            .toList()
            .blockingGet();

    ArgumentCaptor<Request> requestCaptor = ArgumentCaptor.forClass(Request.class);
    verify(mockHttpClient).newCall(requestCaptor.capture());
    Buffer buffer = new Buffer();
    requestCaptor.getValue().body().writeTo(buffer);
    JsonNode function = objectMapper.readTree(buffer.readUtf8()).at("/tools/0/function");
    assertThat(function.get("name").asText()).isEqualTo("analyze_job");
    assertThat(function.get("parameters")).isEqualTo(objectMapper.valueToTree(inputSchema));
  }

  @Test
  public void complete_streaming_parsesChunks() throws Exception {
    String responseBody =
        """
        data: {"choices":[{"delta":{"content":"Chunk"},"index":0}]}

        data: [DONE]
        """;

    Response mockResponse = createMockResponse(responseBody, EVENT_STREAM);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), true).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    LlmResponse response = testSubscriber.values().get(0);

    LlmResponse expectedResponse =
        LlmResponse.builder()
            .content(
                Content.builder().role("").parts(ImmutableList.of(Part.fromText("Chunk"))).build())
            .partial(true)
            .modelVersion("")
            .customMetadata(ImmutableList.of())
            .build();

    assertThat(response).isEqualTo(expectedResponse);
  }

  @Test
  public void complete_nonStreaming_propagateFailure() throws Exception {
    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), false).test();

    callbackCaptor.getValue().onFailure(mockCall, new IOException("Network Error"));
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertError(IOException.class);
  }

  @Test
  public void complete_streaming_propagateFailure() throws Exception {
    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), true).test();

    callbackCaptor.getValue().onFailure(mockCall, new IOException("Network Error"));
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertError(IOException.class);
  }

  // -- Streaming-specific tests. ---------------------------------------------------------

  /**
   * Verifies that an HTTP error status (e.g. 500) on a streaming request propagates as a stream
   * error rather than producing zero values silently. Mirror of the non-streaming variant for
   * symmetric coverage, since the streaming and non-streaming Flowables have separate error-path
   * code.
   */
  @Test
  public void complete_streaming_propagatesHttpErrorStatus() throws Exception {
    Response mockResponse =
        createMockResponse("{\"error\":\"server exploded\"}", JSON, 500, "Internal Server Error");

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), true).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertNoValues();
    testSubscriber.assertError(
        e ->
            e instanceof IOException
                && e.getMessage().contains("HTTP request failed with status:")
                && e.getMessage().contains("server exploded"));
  }

  /**
   * Verifies that a single malformed JSON chunk in the middle of a stream does NOT abort the
   * stream. The good chunks before AND after the malformed chunk must still be emitted.
   */
  @Test
  public void complete_streaming_continuesOnMalformedChunk() throws Exception {
    String responseBody =
        """
        data: {"choices":[{"delta":{"content":"Good1"},"index":0}]}

        data: {this is not valid json}

        data: {"choices":[{"delta":{"content":"Good2"},"index":0}]}

        data: [DONE]
        """;

    Response mockResponse = createMockResponse(responseBody, EVENT_STREAM);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), true).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertNoErrors();
    // Two partials, then the final response with both texts.
    testSubscriber.assertValueCount(3);
    assertThat(testSubscriber.values().get(0).content().get().parts().get().get(0).text())
        .hasValue("Good1");
    assertThat(testSubscriber.values().get(1).content().get().parts().get().get(0).text())
        .hasValue("Good2");
    assertThat(testSubscriber.values().get(2).content().get().text()).isEqualTo("Good1Good2");
  }

  /**
   * Verifies that SSE chunks which omit the trailing space after {@code data:} are still parsed.
   * Some upstream providers send {@code data:{json}} (no space), and the SSE spec allows it; a
   * strict {@code "data: "} match would silently drop these lines.
   */
  @Test
  public void complete_streaming_acceptsDataPrefixWithoutSpace() throws Exception {
    // Note: NO space after "data:" on the data line.
    String responseBody =
        """
        data:{"choices":[{"delta":{"content":"NoSpace"},"index":0}]}

        data:[DONE]
        """;

    Response mockResponse = createMockResponse(responseBody, EVENT_STREAM);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), true).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertNoErrors();
    // The partial, then the final response.
    testSubscriber.assertValueCount(2);
    assertThat(testSubscriber.values().get(0).content().get().parts().get().get(0).text())
        .hasValue("NoSpace");
  }

  // -- Header, error-propagation, and timeout coverage. ----------------------------------

  /**
   * Verifies that an HTTP error status (e.g. 500) propagates as a stream error and that the error
   * message includes the response body so callers can debug. Covers the {@code
   * !response.isSuccessful()} branch of the non-streaming path; the streaming counterpart is tested
   * above in the streaming-specific section.
   */
  @Test
  public void complete_nonStreaming_propagatesHttpErrorStatus() throws Exception {
    Response mockResponse =
        createMockResponse("{\"error\":\"server exploded\"}", JSON, 500, "Internal Server Error");

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    Throwable error =
        captureError(client.complete(minimalRequest(), false), callbackCaptor, mockResponse);

    assertThat(error).isInstanceOf(ChatCompletionsHttpException.class);
    ChatCompletionsHttpException exception = (ChatCompletionsHttpException) error;
    assertThat(exception.getMessage()).contains("HTTP request failed with status:");
    assertThat(exception.getMessage()).contains("server exploded");
    assertThat(exception.responseBody()).contains("server exploded");
  }

  /**
   * Verifies that an empty response body propagates as a stream error rather than silently emitting
   * an empty value. The exact exception class depends on OkHttp's behavior:
   *
   * <ul>
   *   <li>If OkHttp produces a {@code null} body, our code surfaces an {@link IOException} with the
   *       message {@code "Empty response body"}.
   *   <li>If OkHttp produces an empty (non-null) body, Jackson surfaces a {@link
   *       com.fasterxml.jackson.databind.exc.MismatchedInputException} ("No content to map").
   * </ul>
   *
   * Both outcomes satisfy the contract: empty body must NOT silently produce a successful empty
   * {@link LlmResponse}.
   */
  @Test
  public void complete_nonStreaming_propagatesEmptyBody() throws Exception {
    Response mockResponse = createMockResponse(null, JSON);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), false).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertNoValues();
    testSubscriber.assertError(Throwable.class);
  }

  @Test
  public void complete_nonStreaming_429_emitsTypedExceptionWithStatusCode() throws Exception {
    Response mockResponse =
        createMockResponse("{\"error\":\"rate limited\"}", JSON, 429, "Too Many Requests");

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    Throwable error =
        captureError(client.complete(minimalRequest(), false), callbackCaptor, mockResponse);

    assertThat(error).isInstanceOf(ChatCompletionsHttpException.class);
    ChatCompletionsHttpException exception = (ChatCompletionsHttpException) error;
    assertThat(exception.statusCode()).isEqualTo(429);
    assertThat(exception.responseBody()).contains("rate limited");
  }

  @Test
  public void complete_nonStreaming_401_emitsSameTypeWithDistinctStatusCode() throws Exception {
    Response mockResponse =
        createMockResponse("{\"error\":\"unauthorized\"}", JSON, 401, "Unauthorized");

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    Throwable error =
        captureError(client.complete(minimalRequest(), false), callbackCaptor, mockResponse);

    assertThat(error).isInstanceOf(ChatCompletionsHttpException.class);
    ChatCompletionsHttpException exception = (ChatCompletionsHttpException) error;
    assertThat(exception.statusCode()).isEqualTo(401);
  }

  @Test
  public void complete_streaming_429_emitsTypedExceptionWithStatusCode() throws Exception {
    Response mockResponse =
        createMockResponse("{\"error\":\"rate limited\"}", JSON, 429, "Too Many Requests");

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    Throwable error =
        captureError(client.complete(minimalRequest(), true), callbackCaptor, mockResponse);

    assertThat(error).isInstanceOf(ChatCompletionsHttpException.class);
    assertThat(((ChatCompletionsHttpException) error).statusCode()).isEqualTo(429);
  }

  @Test
  public void complete_nonStreaming_connectionFailure_remainsPlainIOException() throws Exception {
    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    AtomicReference<Throwable> errorRef = new AtomicReference<>();
    CountDownLatch latch = new CountDownLatch(1);
    var unused =
        client
            .complete(minimalRequest(), false)
            .subscribe(
                resp -> {},
                err -> {
                  errorRef.set(err);
                  latch.countDown();
                },
                latch::countDown);

    callbackCaptor.getValue().onFailure(mockCall, new IOException("Connection reset"));
    latch.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    Throwable error = errorRef.get();
    assertThat(error).isInstanceOf(IOException.class);
    assertThat(error).isNotInstanceOf(ChatCompletionsHttpException.class);
  }

  @Test
  public void complete_nonStreaming_bodyContainingCodeText_doesNotAffectExposedStatus()
      throws Exception {
    Response mockResponse =
        createMockResponse(
            "{\"error\":{\"code\":429,\"message\":\"unrelated\"}}",
            JSON,
            500,
            "Internal Server Error");

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    Throwable error =
        captureError(client.complete(minimalRequest(), false), callbackCaptor, mockResponse);

    ChatCompletionsHttpException exception = (ChatCompletionsHttpException) error;
    assertThat(exception.statusCode()).isEqualTo(500);
    assertThat(exception.responseBody()).contains("\"code\":429");
  }

  /**
   * Verifies that caller-supplied headers reach the wire on the captured {@link Request}. This is
   * the most common production failure mode (missing or wrong Authorization header), so it gets its
   * own test rather than being implicit in other tests.
   */
  @Test
  public void complete_sendsCustomHeaders() throws Exception {
    ChatCompletionsHttpClient clientWithHeaders =
        newClientWithMock(
            HttpOptions.builder()
                .baseUrl("https://example.com/")
                .headers(ImmutableMap.of("Authorization", "Bearer test-token", "X-Custom", "value"))
                .build());

    String responseBody =
        """
        {"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}]}
        """;
    Response mockResponse = createMockResponse(responseBody, JSON);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber =
        clientWithHeaders.complete(minimalRequest(), false).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    ArgumentCaptor<Request> requestCaptor = ArgumentCaptor.forClass(Request.class);
    verify(mockHttpClient).newCall(requestCaptor.capture());
    Request capturedRequest = requestCaptor.getValue();
    assertThat(capturedRequest.header("Authorization")).isEqualTo("Bearer test-token");
    assertThat(capturedRequest.header("X-Custom")).isEqualTo("value");
    // Content-Type is forced to application/json regardless of caller input.
    assertThat(capturedRequest.header("Content-Type")).contains("application/json");
  }

  /**
   * Verifies that even when a caller passes a conflicting {@code Content-Type} header, the client
   * overrides it with {@code application/json} so the upstream API does not reject the request as a
   * malformed payload.
   */
  @Test
  public void complete_overridesCallerContentType() throws Exception {
    ChatCompletionsHttpClient clientWithBadHeader =
        newClientWithMock(
            HttpOptions.builder()
                .baseUrl("https://example.com/")
                .headers(ImmutableMap.of("Content-Type", "text/plain"))
                .build());

    String responseBody =
        """
        {"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}]}
        """;
    Response mockResponse = createMockResponse(responseBody, JSON);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber =
        clientWithBadHeader.complete(minimalRequest(), false).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    ArgumentCaptor<Request> requestCaptor = ArgumentCaptor.forClass(Request.class);
    verify(mockHttpClient).newCall(requestCaptor.capture());
    Request capturedRequest = requestCaptor.getValue();
    // Should be exactly one Content-Type header, not two.
    assertThat(capturedRequest.headers("Content-Type")).hasSize(1);
    assertThat(capturedRequest.header("Content-Type")).contains("application/json");
  }

  /**
   * Verifies that a {@code baseUrl} without a trailing slash still produces the correct {@code
   * /chat/completions} path. {@link okhttp3.HttpUrl#newBuilder()} normalizes path segments
   * regardless of the trailing-slash state of the base URL.
   */
  @Test
  public void complete_handlesBaseUrlWithoutTrailingSlash() throws Exception {
    ChatCompletionsHttpClient clientNoSlash =
        newClientWithMock(HttpOptions.builder().baseUrl("https://example.com").build());

    String responseBody =
        """
        {"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}]}
        """;
    Response mockResponse = createMockResponse(responseBody, JSON);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber =
        clientNoSlash.complete(minimalRequest(), false).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    ArgumentCaptor<Request> requestCaptor = ArgumentCaptor.forClass(Request.class);
    verify(mockHttpClient).newCall(requestCaptor.capture());
    assertThat(requestCaptor.getValue().url().encodedPath()).isEqualTo("/chat/completions");
  }

  /**
   * Verifies that omitting {@code headers} on the supplied {@link HttpOptions} is treated as no
   * extra headers, not as an NPE.
   */
  @Test
  public void constructor_missingHeaders_isTreatedAsEmpty() throws Exception {
    ChatCompletionsHttpClient clientWithoutHeaders =
        newClientWithMock(HttpOptions.builder().baseUrl("https://example.com/").build());

    String responseBody =
        """
        {"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}]}
        """;
    Response mockResponse = createMockResponse(responseBody, JSON);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber =
        clientWithoutHeaders.complete(minimalRequest(), false).test();

    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertNoErrors();
    testSubscriber.assertValueCount(1);
  }

  /** Verifies that a {@code null} {@link HttpOptions} is rejected at construction time. */
  @Test
  public void constructor_nullHttpOptions_throws() {
    assertThrows(NullPointerException.class, () -> new ChatCompletionsHttpClient(null));
  }

  /**
   * Verifies that an {@link HttpOptions} without a {@code baseUrl} is rejected at construction time
   * as bad configuration. {@link IllegalArgumentException} (not NPE) is the conventional signal for
   * missing required configuration.
   */
  @Test
  public void constructor_missingBaseUrl_throws() {
    HttpOptions noBaseUrl = HttpOptions.builder().build();
    assertThrows(IllegalArgumentException.class, () -> new ChatCompletionsHttpClient(noBaseUrl));
  }

  /**
   * Verifies that an {@link HttpOptions} with a malformed (non-HTTP(S)) {@code baseUrl} is rejected
   * at construction time, rather than failing later at the first {@code complete()} call with a
   * confusing NPE from {@link okhttp3.HttpUrl#parse}.
   */
  @Test
  public void constructor_malformedBaseUrl_throws() {
    HttpOptions malformed = HttpOptions.builder().baseUrl("not a url").build();
    assertThrows(IllegalArgumentException.class, () -> new ChatCompletionsHttpClient(malformed));
  }

  // -- Tri-state timeout policy. ----------------------------------------------------------

  /**
   * Verifies that when {@code httpOptions} omits {@code timeout()}, the client applies the 5-minute
   * default call timeout to prevent indefinite hangs in callers that did not explicitly configure a
   * timeout.
   */
  @Test
  public void constructor_missingTimeout_appliesDefaultFiveMinuteTimeout() {
    ChatCompletionsHttpClient defaultClient =
        new ChatCompletionsHttpClient(
            HttpOptions.builder().baseUrl("https://example.com/").build());

    OkHttpClient internal = readInternalClient(defaultClient);
    assertThat(internal.callTimeoutMillis())
        .isEqualTo((int) Duration.ofMinutes(5).toMillis()); // 300_000
  }

  /**
   * Verifies that when the caller explicitly sets {@code httpOptions.timeout() == 0}, the client
   * respects this as the explicit opt-in to infinite hang. This is the migration path for
   * long-running streams or batch jobs that need no timeout.
   */
  @Test
  public void constructor_zeroTimeout_respectsInfiniteHang() {
    HttpOptions zeroTimeout =
        HttpOptions.builder().baseUrl("https://example.com/").timeout(0).build();
    ChatCompletionsHttpClient infiniteClient = new ChatCompletionsHttpClient(zeroTimeout);

    OkHttpClient internal = readInternalClient(infiniteClient);
    assertThat(internal.callTimeoutMillis()).isEqualTo(0); // OkHttp: 0 = no timeout
  }

  /**
   * Verifies that when the caller sets a positive timeout, that value (in milliseconds) is used as
   * the call timeout.
   */
  @Test
  public void constructor_explicitTimeout_appliesIt() {
    HttpOptions tenSeconds =
        HttpOptions.builder().baseUrl("https://example.com/").timeout(10_000).build();
    ChatCompletionsHttpClient timedClient = new ChatCompletionsHttpClient(tenSeconds);

    OkHttpClient internal = readInternalClient(timedClient);
    assertThat(internal.callTimeoutMillis()).isEqualTo(10_000);
  }

  /** Reflectively reads the internal {@link OkHttpClient} to inspect the resolved timeout. */
  private static OkHttpClient readInternalClient(ChatCompletionsHttpClient target) {
    try {
      Field clientField = ChatCompletionsHttpClient.class.getDeclaredField("client");
      clientField.setAccessible(true);
      return (OkHttpClient) clientField.get(target);
    } catch (ReflectiveOperationException e) {
      throw new LinkageError("Failed to read internal client", e);
    }
  }

  // -- thought_signature end-to-end through the HTTP layer. ------------------------------
  //
  // A single round-trip test that covers the request encoder, the HTTP body writer, the
  // response decoder, and the ToolCall.applyThoughtSignature site in one shot. Wider
  // request- and response-side coverage lives in the unit tests in
  // ChatCompletionsRequestTest and ChatCompletionsResponseTest.

  private static final byte[] httpSigBytes = {0x21, 0x22, 0x23, 0x24};
  private static final String HTTP_SIG_B64 = Base64.getEncoder().encodeToString(httpSigBytes);

  /**
   * Round-trip: a {@link Part} with a {@code thoughtSignature} sent on the request must decode
   * bytewise-equal on the response when the mock server echoes the same base64 string back. This is
   * the strongest single regression guard for the thought_signature pipeline because it covers the
   * request encoder, the HTTP body writer, the response decoder, and the {@link
   * ChatCompletionsCommon.ToolCall#applyThoughtSignature} site in a single test.
   */
  @Test
  public void complete_nonStreaming_thoughtSignatureRoundTrip() throws Exception {
    // Send a request with a function-call Part carrying httpSigBytes, then mock a response
    // whose tool_call carries the same base64 signature, and assert the decoded bytes match.
    LlmRequest llmRequest =
        LlmRequest.builder()
            .model("gemini-1.5-pro")
            .contents(
                ImmutableList.of(
                    Content.builder()
                        .role("model")
                        .parts(
                            ImmutableList.of(
                                Part.builder()
                                    .functionCall(
                                        FunctionCall.builder().id("call_rt").name("ping").build())
                                    .thoughtSignature(httpSigBytes)
                                    .build()))
                        .build()))
            .build();

    String responseBody =
        String.format(
            """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "tool_calls": [{
                    "id": "call_rt",
                    "type": "function",
                    "function": { "name": "ping", "arguments": "{}" },
                    "extra_content": {
                      "google": { "thought_signature": "%s" }
                    }
                  }]
                },
                "finish_reason": "tool_calls"
              }]
            }
            """,
            HTTP_SIG_B64);
    Response mockResponse = createMockResponse(responseBody, JSON);

    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(llmRequest, false).test();
    callbackCaptor.getValue().onResponse(mockCall, mockResponse);
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertNoErrors();
    LlmResponse response = testSubscriber.values().get(0);
    Part decodedToolPart = response.content().get().parts().get().get(0);
    assertThat(decodedToolPart.functionCall().get().id()).hasValue("call_rt");
    assertThat(decodedToolPart.thoughtSignature().get()).isEqualTo(httpSigBytes);
  }

  // -- One final response per streamed turn. ---------------------------------------------

  @Test
  public void complete_streamingText_emitsPartialsThenOneFinalWithTextAndStop() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"Hello "}}]}

            data: {"choices":[{"delta":{"content":"World!"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

            data: [DONE]
            """);

    assertThat(responses.stream().map(r -> r.partial().orElse(false)))
        .containsExactly(true, true, false)
        .inOrder();
    LlmResponse finalResponse = responses.get(2);
    assertThat(finalResponse.content().get().parts().get())
        .containsExactly(Part.fromText("Hello World!"));
    assertThat(finalResponse.finishReason().get().knownEnum()).isEqualTo(FinishReason.Known.STOP);
    assertThat(finalResponse.errorCode()).isEmpty();
  }

  @Test
  public void complete_streamingTwoToolCalls_emitsOneFinalWithBothCalls() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"getWeather","arguments":"{\\"city\\":"}}]}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"Paris\\"}"}}]}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"getWeather","arguments":"{\\"city\\":\\"Rome\\"}"}}]}}]}

            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getOnlyElement(responses);
    assertThat(finalResponse.partial().orElse(false)).isFalse();
    assertThat(
            finalResponse.content().get().parts().get().stream()
                .map(part -> part.functionCall().get()))
        .containsExactly(
            FunctionCall.builder()
                .id("call_a")
                .name("getWeather")
                .args(ImmutableMap.of("city", "Paris"))
                .build(),
            FunctionCall.builder()
                .id("call_b")
                .name("getWeather")
                .args(ImmutableMap.of("city", "Rome"))
                .build())
        .inOrder();
    assertThat(finalResponse.finishReason().get().knownEnum()).isEqualTo(FinishReason.Known.STOP);
  }

  @Test
  public void complete_streamingTextThenToolCall_emitsOneFinalWithTextBeforeTheCall()
      throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"Checking."}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"getWeather","arguments":"{}"}}]}}]}

            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    assertThat(responses).hasSize(2);
    List<Part> parts = responses.get(1).content().get().parts().get();
    assertThat(parts).hasSize(2);
    assertThat(parts.get(0).text()).hasValue("Checking.");
    assertThat(parts.get(1).functionCall().get().id()).hasValue("call_a");
  }

  @Test
  public void complete_streamingUsageAfterFinishReason_putsTheUsageOnTheFinal() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"Hi"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

            data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":4,"total_tokens":11}}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.partial().orElse(false)).isFalse();
    assertThat(finalResponse.usageMetadata().get().totalTokenCount()).hasValue(11);
    assertThat(responses.stream().filter(r -> !r.partial().orElse(false))).hasSize(1);
  }

  @Test
  public void complete_streamingLength_finalHasTheFinishReasonButNoError() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"Cut sho"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"length"}]}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.finishReason())
        .hasValue(new FinishReason(FinishReason.Known.MAX_TOKENS));
    assertThat(finalResponse.errorCode()).isEmpty();
    assertThat(finalResponse.errorMessage()).isEmpty();
    assertThat(finalResponse.content().get().parts().get())
        .containsExactly(Part.fromText("Cut sho"));
  }

  @Test
  public void complete_streamingContentFilter_finalHasTheFinishReasonButNoError() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"Hm"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"content_filter"}]}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.finishReason()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(finalResponse.errorCode()).isEmpty();
    assertThat(finalResponse.errorMessage()).isEmpty();
  }

  @Test
  public void complete_streamCutOffWithACall_endsWithoutAFinal() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_5","type":"function","function":{"name":"ping","arguments":"{}"}}]}}]}
            """);

    assertThat(responses).isEmpty();
  }

  @Test
  public void complete_streamingCallWithoutAnId_finalLeavesTheIdToTheRunner() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","function":{"name":"first","arguments":"{}"}},{"index":1,"id":"call_b","type":"function","function":{"name":"second","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    assertThat(
            Iterables.getLast(responses).content().get().parts().get().stream()
                .map(part -> part.functionCall().get().id().orElse("<none>")))
        .containsExactly("<none>", "call_b")
        .inOrder();
  }

  @Test
  public void complete_streamingCallWithAModelIdInTheAdkFormat_keepsIt() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"adk-from-the-model","type":"function","function":{"name":"first","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    assertThat(
            Iterables.getLast(responses)
                .content()
                .get()
                .parts()
                .get()
                .get(0)
                .functionCall()
                .get()
                .id())
        .hasValue("adk-from-the-model");
  }

  @Test
  public void complete_streamingCallsRepeatingAProviderId_finalKeepsBoth() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_x","type":"function","function":{"name":"first","arguments":"{}"}},{"index":1,"id":"call_x","type":"function","function":{"name":"second","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    assertThat(
            Iterables.getLast(responses).content().get().parts().get().stream()
                .map(part -> part.functionCall().get().name().get()))
        .containsExactly("first", "second")
        .inOrder();
  }

  @Test
  public void complete_streamingCallWithoutName_isLeftOutOfTheFinal() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_y","type":"function","function":{"arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.partial().orElse(false)).isFalse();
    assertThat(finalResponse.content().get().parts().get()).isEmpty();
  }

  @Test
  public void complete_streamingCallWithAnEmptyName_isLeftOutOfTheFinal() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_y","type":"function","function":{"name":"","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.partial().orElse(false)).isFalse();
    assertThat(finalResponse.content().get().parts().get()).isEmpty();
  }

  @Test
  public void complete_streamingCallAfterTheFinishReason_isLeftOutOfTheFinal() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"first","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"second","arguments":"{}"}}]}}]}

            data: [DONE]
            """);

    assertThat(
            Iterables.getLast(responses).content().get().parts().get().stream()
                .map(part -> part.functionCall().get().name().get()))
        .containsExactly("first");
  }

  @Test
  public void complete_streamCutOffWithInvalidArgs_endsWithoutAFinalOrAnError() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"do_thing","arguments":"not json at all"}}]}}]}
            """);

    assertThat(responses).isEmpty();
  }

  @Test
  public void complete_streamingStopWithoutContent_finalKeepsAnEmptyContentAndTheUsage()
      throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":0,"total_tokens":3}}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.partial().orElse(false)).isFalse();
    assertThat(finalResponse.content().get().parts().get()).isEmpty();
    assertThat(finalResponse.finishReason().get().knownEnum()).isEqualTo(FinishReason.Known.STOP);
    assertThat(finalResponse.usageMetadata().get().totalTokenCount()).hasValue(3);
  }

  @Test
  public void complete_streamingToolCallWithInvalidArgs_failsWithoutTheArgsInTheMessage()
      throws Exception {
    Throwable error =
        streamError(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"do_thing","arguments":"not json at all"}}]}}]}

            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    assertThat(error).isInstanceOf(IllegalArgumentException.class);
    assertThat(error).hasMessageThat().contains("do_thing");
    assertThat(error).hasMessageThat().doesNotContain("not json at all");
    // Jackson's message quotes the arguments too.
    assertThat(error).hasCauseThat().isNull();
  }

  @Test
  public void complete_streamingToolCallWithAnEmptyNameAndInvalidArgs_failsNamingItUnnamed()
      throws Exception {
    Throwable error =
        streamError(
            """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"","arguments":"not json"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
            """);

    assertThat(error).hasMessageThat().endsWith("tool call <unnamed>");
  }

  @Test
  public void complete_streamingEmptyFinishReason_isIgnoredUntilTheRealOne() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"A"},"finish_reason":""}]}

            data: {"choices":[{"delta":{"content":"B"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

            data: [DONE]
            """);

    assertThat(responses.stream().filter(r -> !r.partial().orElse(false))).hasSize(1);
    assertThat(Iterables.getLast(responses).content().get().text()).isEqualTo("AB");
  }

  @Test
  public void complete_streamEndingOnAnEmptyFinishReason_finalHasNoFinishReasonOrError()
      throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"A"},"finish_reason":""}]}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.partial().orElse(false)).isFalse();
    assertThat(finalResponse.finishReason()).isEmpty();
    assertThat(finalResponse.errorCode()).isEmpty();
  }

  @Test
  public void complete_streaming_finalPartsAreMutable() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[{"delta":{"role":"assistant","content":"Hello"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

            data: [DONE]
            """);

    List<Part> parts = Iterables.getLast(responses).content().get().parts().get();
    parts.add(Part.fromText(" there"));
    assertThat(parts).hasSize(2);
  }

  @Test
  public void runner_streamedTextTurn_savesOneModelEvent() throws Exception {
    String sse =
        """
        data: {"choices":[{"delta":{"role":"assistant","content":"Hello "}}]}

        data: {"choices":[{"delta":{"content":"World!"}}]}

        data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

        data: [DONE]
        """;

    Session session = runStreamedTurn(sse);

    Event modelEvent =
        Iterables.getOnlyElement(
            session.immutableEvents().stream()
                .filter(event -> event.author().equals("agent"))
                .toList());
    assertThat(modelEvent.content().get().text()).isEqualTo("Hello World!");
    assertThat(modelEvent.finishReason().get().knownEnum()).isEqualTo(FinishReason.Known.STOP);
  }

  @Test
  public void runner_streamedStopWithoutContent_savesTheEventWithItsUsage() throws Exception {
    String sse =
        """
        data: {"choices":[{"delta":{"role":"assistant"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":0,"total_tokens":3}}

        data: [DONE]
        """;

    Session session = runStreamedTurn(sse);

    assertThat(
            session.immutableEvents().stream()
                .filter(event -> event.author().equals("agent"))
                .map(event -> event.usageMetadata().get().totalTokenCount().get()))
        .containsExactly(3);
  }

  @Test
  public void runner_streamedTurnWithNothingToReport_savesNoModelEvent() throws Exception {
    String sse =
        """
        data: {"choices":[{"delta":{"role":"assistant"}}]}

        data: [DONE]
        """;

    Session session = runStreamedTurn(sse);

    assertThat(session.immutableEvents().stream().filter(event -> event.author().equals("agent")))
        .isEmpty();
  }

  @Test
  public void runner_streamedCallsRepeatingAProviderId_runsBothTools() throws Exception {
    RecordingTools tools = new RecordingTools();
    String sse =
        """
        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_x","type":"function","function":{"name":"first","arguments":"{}"}},{"index":1,"id":"call_x","type":"function","function":{"name":"second","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

        data: [DONE]
        """;

    Session unused =
        runStreamedTurn(
            sse, FunctionTool.create(tools, "first"), FunctionTool.create(tools, "second"));

    assertThat(tools.calls).containsExactly("first", "second");
  }

  @Test
  public void runner_streamedCallWithoutAnId_isNamedByTheRunnersUuidProvider() throws Exception {
    RecordingTools tools = new RecordingTools();
    String sse =
        """
        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","function":{"name":"first","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

        data: [DONE]
        """;

    Session session =
        runStreamedTurnWithUuids(sse, () -> "fixed", FunctionTool.create(tools, "first"));

    ImmutableList<Event> events = session.immutableEvents();
    assertThat(
            events.stream()
                .flatMap(event -> event.functionCalls().stream())
                .map(call -> call.id().get()))
        .containsExactly("adk-fixed");
    assertThat(
            events.stream()
                .flatMap(event -> event.functionResponses().stream())
                .map(response -> response.id().get()))
        .containsExactly("adk-fixed");
  }

  @Test
  public void runner_streamCutOffWithTextAndACall_savesTheTextAndRunsNoTool() throws Exception {
    RecordingTools tools = new RecordingTools();
    String sse =
        """
        data: {"choices":[{"delta":{"role":"assistant","content":"Checking."}}]}

        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"first","arguments":"{}"}}]}}]}
        """;

    Session session = runStreamedTurn(sse, FunctionTool.create(tools, "first"));

    assertThat(tools.calls).isEmpty();
    assertThat(
            session.immutableEvents().stream()
                .filter(event -> event.author().equals("agent"))
                .map(event ->
                    event.content().get().parts().get().stream()
                        .map(part -> part.text().orElse("<call>"))
                        .collect(toImmutableList())))
        .containsExactly(ImmutableList.of("Checking."));
  }

  @Test
  public void complete_streamingMetadataOnly_endsWithoutAFinal() throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"id":"chatcmpl-1","choices":[]}

            data: [DONE]
            """);

    assertThat(responses.stream().filter(r -> !r.partial().orElse(false))).isEmpty();
  }

  @Test
  public void complete_streamingUsageWithoutAFinishReason_endsWithAFinalWithTheUsage()
      throws Exception {
    ImmutableList<LlmResponse> responses =
        stream(
            """
            data: {"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":0,"total_tokens":3}}

            data: [DONE]
            """);

    LlmResponse finalResponse = Iterables.getLast(responses);
    assertThat(finalResponse.partial().orElse(false)).isFalse();
    assertThat(finalResponse.usageMetadata().get().totalTokenCount()).hasValue(3);
  }

  /** Streams {@code sse} through {@link #client} and returns every response it emits. */
  private ImmutableList<LlmResponse> stream(String sse) throws Exception {
    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());

    TestSubscriber<LlmResponse> testSubscriber = client.complete(minimalRequest(), true).test();
    callbackCaptor.getValue().onResponse(mockCall, createMockResponse(sse, EVENT_STREAM));
    testSubscriber.await(AWAIT_TIMEOUT.toMillis(), MILLISECONDS);

    testSubscriber.assertComplete();
    testSubscriber.assertNoErrors();
    return ImmutableList.copyOf(testSubscriber.values());
  }

  /** Streams {@code sse} through {@link #client} and returns the error it ends with. */
  private Throwable streamError(String sse) throws Exception {
    ArgumentCaptor<Callback> callbackCaptor = ArgumentCaptor.forClass(Callback.class);
    doNothing().when(mockCall).enqueue(callbackCaptor.capture());
    return captureError(
        client.complete(minimalRequest(), true),
        callbackCaptor,
        createMockResponse(sse, EVENT_STREAM));
  }

  /**
   * Runs one SSE turn of an agent with {@code tools} on {@link #client}: its model streams {@code
   * sse}, then answers "done" to every later request. Returns the saved session.
   */
  private Session runStreamedTurn(String sse, BaseTool... tools) {
    return runStreamedTurnWithUuids(sse, UuidProvider.SYSTEM, tools);
  }

  /** As {@link #runStreamedTurn}, on a runner that names calls from {@code uuidProvider}. */
  private Session runStreamedTurnWithUuids(
      String sse, UuidProvider uuidProvider, BaseTool... tools) {
    BaseLlm model =
        new BaseLlm("test-model") {
          @Override
          public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
            return client.complete(llmRequest, stream);
          }

          @Override
          public BaseLlmConnection connect(LlmRequest llmRequest) {
            throw new UnsupportedOperationException();
          }
        };
    AtomicInteger requests = new AtomicInteger();
    doAnswer(invocation -> {
          String body =
              requests.getAndIncrement() == 0
                  ? sse
                  : """
                  data: {"choices":[{"delta":{"role":"assistant","content":"done"},"finish_reason":"stop"}]}

                  data: [DONE]
                  """;
          invocation
              .<Callback>getArgument(0)
              .onResponse(mockCall, createMockResponse(body, EVENT_STREAM));
          return null;
        })
        .when(mockCall)
        .enqueue(any());
    Runner runner =
        Runner.builder()
            .agent(
                LlmAgent.builder()
                    .name("agent")
                    .model(model)
                    .tools(ImmutableList.copyOf(tools))
                    .build())
            .appName("app")
            .uuidProvider(uuidProvider)
            .build();
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    runner
        .runAsync(
            "user",
            session.id(),
            Content.fromParts(Part.fromText("hi")),
            RunConfig.builder().streamingMode(RunConfig.StreamingMode.SSE).build())
        .ignoreElements()
        .blockingAwait();
    return runner
        .sessionService()
        .getSession(runner.appName(), "user", session.id(), Optional.empty())
        .blockingGet();
  }

  /** The tools of one runner test turn; records each call. */
  public static final class RecordingTools {
    private final List<String> calls = new CopyOnWriteArrayList<>();

    public ImmutableMap<String, Object> first() {
      calls.add("first");
      return ImmutableMap.of();
    }

    public ImmutableMap<String, Object> second() {
      calls.add("second");
      return ImmutableMap.of();
    }
  }
}
