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
import static org.junit.Assert.assertThrows;

import com.google.adk.models.chat.ChatCompletionsClient;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.HttpOptions;
import com.sun.net.httpserver.Headers;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link OpenAiCompatibleLlm}. */
@RunWith(JUnit4.class)
public final class OpenAiCompatibleLlmTest {

  /** Records what it is asked to send and answers with one fixed response. */
  private static final class RecordingClient implements ChatCompletionsClient {
    private final LlmResponse response = LlmResponse.builder().build();
    private final List<LlmRequest> requests = new ArrayList<>();
    private boolean stream;

    @Override
    public Flowable<LlmResponse> complete(LlmRequest llmRequest, boolean stream) {
      this.requests.add(llmRequest);
      this.stream = stream;
      return Flowable.just(response);
    }
  }

  @Test
  public void build_sendsApiKeyToBaseUrl() throws IOException {
    Headers headers =
        LocalModelServer.headersSentToLocalServer(
            OpenAiCompatibleLlmTest::llmWithApiKey, LocalModelServer.CHAT_COMPLETION_JSON);

    assertThat(headers.getFirst("Authorization")).isEqualTo("Bearer some-key");
  }

  private static BaseLlm llmWithApiKey(String baseUrl) {
    return OpenAiCompatibleLlm.builder()
        .modelName("some-model")
        .baseUrl(baseUrl)
        .apiKey("some-key")
        .build();
  }

  @Test
  public void createHttpOptions_withApiKey_setsBaseUrlAndBearerHeader() {
    HttpOptions options =
        OpenAiCompatibleLlm.builder()
            .baseUrl("http://host/v1")
            .apiKey("some-key")
            .createHttpOptions();

    assertThat(options.baseUrl()).hasValue("http://host/v1");
    assertThat(options.headers()).hasValue(ImmutableMap.of("Authorization", "Bearer some-key"));
  }

  @Test
  public void createHttpOptions_withoutApiKey_setsNoHeaders() {
    HttpOptions options =
        OpenAiCompatibleLlm.builder().baseUrl("http://host/v1").createHttpOptions();

    assertThat(options.baseUrl()).hasValue("http://host/v1");
    assertThat(options.headers()).isEmpty();
  }

  @Test
  public void createHttpOptions_blankApiKey_setsNoHeaders() {
    HttpOptions options =
        OpenAiCompatibleLlm.builder().baseUrl("http://host/v1").apiKey(" ").createHttpOptions();

    assertThat(options.headers()).isEmpty();
  }

  @Test
  public void build_blankBaseUrl_throws() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> OpenAiCompatibleLlm.builder().modelName("some-model").baseUrl(" ").build());

    assertThat(e).hasMessageThat().isEqualTo("baseUrl cannot be blank");
  }

  @Test
  public void build_baseUrlWithoutScheme_throws() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                OpenAiCompatibleLlm.builder()
                    .modelName("some-model")
                    .baseUrl("localhost:11434/v1")
                    .build());

    assertThat(e).hasMessageThat().contains("localhost:11434/v1");
  }

  @Test
  public void generateContent_delegatesToClient() {
    RecordingClient client = new RecordingClient();
    OpenAiCompatibleLlm llm = new OpenAiCompatibleLlm("some-model", client);
    LlmRequest request = LlmRequest.builder().model("other-model").build();

    llm.generateContent(request, true).test().assertResult(client.response);

    assertThat(client.requests).containsExactly(request);
    assertThat(client.stream).isTrue();
  }

  @Test
  public void generateContent_requestWithoutModel_sendsConstructedModel() {
    RecordingClient client = new RecordingClient();
    OpenAiCompatibleLlm llm = new OpenAiCompatibleLlm("some-model", client);

    llm.generateContent(LlmRequest.builder().build(), false).test().assertResult(client.response);

    assertThat(client.requests).containsExactly(LlmRequest.builder().model("some-model").build());
    assertThat(client.stream).isFalse();
  }

  @Test
  public void build_setsModelName() {
    OpenAiCompatibleLlm llm =
        OpenAiCompatibleLlm.builder().modelName("some-model").baseUrl("http://host/v1").build();

    assertThat(llm.model()).isEqualTo("some-model");
  }

  @Test
  public void build_blankModelName_throws() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> OpenAiCompatibleLlm.builder().modelName(" ").baseUrl("http://host/v1").build());

    assertThat(e).hasMessageThat().isEqualTo("modelName cannot be blank");
  }

  @Test
  public void connect_isUnsupported() {
    OpenAiCompatibleLlm llm = new OpenAiCompatibleLlm("some-model", new RecordingClient());

    assertThrows(
        UnsupportedOperationException.class, () -> llm.connect(LlmRequest.builder().build()));
  }
}
