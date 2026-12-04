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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.adk.models.chat.ChatCompletionsClient;
import com.google.adk.models.chat.ChatCompletionsHttpClient;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.HttpOptions;
import io.reactivex.rxjava3.core.Flowable;
import org.jspecify.annotations.Nullable;

/**
 * A {@link BaseLlm} for endpoints implementing the OpenAI Chat Completions API format, e.g. Groq or
 * OpenRouter.
 *
 * <p>HTTP transport and JSON mapping are delegated entirely to ADK's native {@link
 * ChatCompletionsHttpClient}. Instances are immutable: the underlying client (including its {@code
 * Authorization} header) is built once at construction.
 *
 * <p>Instances are constructed with the <em>bare</em> model identifier, which is what the backend
 * receives as the wire-format {@code "model"} field — any routing prefix such as {@code "groq/"}
 * must be stripped by the caller before construction (as {@link ModelProviderRegistry} does). A
 * model set on the {@link LlmRequest} takes precedence.
 *
 * <p>Example, together with the {@link ModelProvider} SPI:
 *
 * <pre>{@code
 * public final class GroqModelProvider implements ModelProvider {
 *   @Override
 *   public String prefix() {
 *     return "groq";
 *   }
 *
 *   @Override
 *   public BaseLlm createFromBareModelName(String bareModelName) {
 *     return OpenAiCompatibleLlm.builder()
 *         .modelName(bareModelName)
 *         .baseUrl("https://api.groq.com/openai/v1")
 *         .apiKey(System.getenv("GROQ_API_KEY"))
 *         .build();
 *   }
 * }
 * }</pre>
 *
 * <p>Live bidirectional connections are not supported; the Chat Completions API does not provide
 * this capability.
 */
public class OpenAiCompatibleLlm extends BaseLlm {

  private final ChatCompletionsClient client;

  @VisibleForTesting
  OpenAiCompatibleLlm(String modelName, ChatCompletionsClient client) {
    super(requireNotBlank(modelName, "modelName cannot be blank"));
    this.client = checkNotNull(client, "client");
  }

  /** Returns a new {@link Builder} for constructing {@link OpenAiCompatibleLlm} instances. */
  public static Builder builder() {
    return new Builder();
  }

  /** Builder for {@link OpenAiCompatibleLlm}. */
  public static final class Builder {
    private String modelName;
    private String baseUrl;
    private @Nullable String apiKey;

    private Builder() {}

    /** Sets the bare model name, sent to the backend as the {@code "model"} field. Required. */
    @CanIgnoreReturnValue
    public Builder modelName(String modelName) {
      this.modelName = modelName;
      return this;
    }

    /**
     * Sets the base URL of the API, e.g. {@code "https://api.groq.com/openai/v1"}. Required. The
     * client appends {@code /chat/completions} to it.
     */
    @CanIgnoreReturnValue
    public Builder baseUrl(String baseUrl) {
      this.baseUrl = baseUrl;
      return this;
    }

    /** Sets the API key. If {@code null} or blank, no {@code Authorization} header is sent. */
    @CanIgnoreReturnValue
    public Builder apiKey(@Nullable String apiKey) {
      this.apiKey = apiKey;
      return this;
    }

    /**
     * Builds the {@link OpenAiCompatibleLlm} instance.
     *
     * @throws IllegalArgumentException if the model name is blank, or the base URL is blank or not
     *     a valid HTTP(S) URL
     */
    public OpenAiCompatibleLlm build() {
      return new OpenAiCompatibleLlm(modelName, new ChatCompletionsHttpClient(createHttpOptions()));
    }

    @VisibleForTesting
    HttpOptions createHttpOptions() {
      requireNotBlank(baseUrl, "baseUrl cannot be blank");
      HttpOptions.Builder options = HttpOptions.builder().baseUrl(baseUrl);
      if (!Strings.nullToEmpty(apiKey).isBlank()) {
        options.headers(ImmutableMap.of("Authorization", "Bearer " + apiKey));
      }
      return options.build();
    }
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    String modelToUse = llmRequest.model().orElse(model());
    return client.complete(llmRequest.toBuilder().model(modelToUse).build(), stream);
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    throw new UnsupportedOperationException(
        "OpenAiCompatibleLlm does not support live bidirectional connections.");
  }

  private static String requireNotBlank(String s, String errorMessage) {
    checkArgument(!Strings.nullToEmpty(s).isBlank(), errorMessage);
    return s;
  }
}
