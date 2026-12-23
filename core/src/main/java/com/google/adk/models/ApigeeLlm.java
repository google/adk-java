/*
 * Copyright 2025 Google LLC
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

import static com.google.common.base.Strings.isNullOrEmpty;

import com.google.adk.config.AdkConfiguration;
import com.google.adk.models.chat.ChatCompletionsClient;
import com.google.adk.models.chat.ChatCompletionsHttpClient;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.Client;
import com.google.genai.types.HttpOptions;
import io.reactivex.rxjava3.core.Flowable;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link BaseLlm} implementation for calling an Apigee proxy.
 *
 * <p>This class allows requests to be routed through an Apigee proxy. The model string format
 * allows for specifying the provider (Gemini or Vertex AI), API version, and model ID.
 */
public class ApigeeLlm extends BaseLlm {
  private static final Logger logger = LoggerFactory.getLogger(ApigeeLlm.class);
  private static final String GOOGLE_GENAI_USE_VERTEXAI_ENV_VARIABLE_NAME =
      "GOOGLE_GENAI_USE_VERTEXAI";
  private static final String APIGEE_PROXY_URL_ENV_VARIABLE_NAME = "APIGEE_PROXY_URL";

  /** Defines the type of API to be used by the Apigee proxy. */
  public enum ApiType {
    UNKNOWN,
    CHAT_COMPLETIONS,
    GENAI
  }

  private final Gemini geminiDelegate;
  private final ChatCompletionsClient chatCompletionsClient;
  private final Client apiClient;
  private final HttpOptions httpOptions;
  private final ApiType apiType;

  /**
   * Constructs a new ApigeeLlm instance.
   *
   * @param modelName The name of the Apigee model to use.
   * @param proxyUrl The URL of the Apigee proxy.
   * @param customHeaders A map of custom headers to be sent with the request.
   */
  private ApigeeLlm(
      String modelName, String proxyUrl, Map<String, String> customHeaders, ApiType apiType) {
    super(modelName);

    if (!validateModelString(modelName)) {
      throw new IllegalArgumentException(
          "Invalid model string, expected apigee/[<provider>/][<version>/]<model_id>: "
              + modelName);
    }

    if (apiType == ApiType.UNKNOWN) {
      if (modelName.startsWith("apigee/openai/")) {
        this.apiType = ApiType.CHAT_COMPLETIONS;
      } else {
        this.apiType = ApiType.GENAI;
      }
    } else {
      this.apiType = apiType;
    }

    String effectiveProxyUrl = proxyUrl;
    if (isNullOrEmpty(effectiveProxyUrl)) {
      effectiveProxyUrl = AdkConfiguration.get(APIGEE_PROXY_URL_ENV_VARIABLE_NAME).orElse(null);
    }
    if (isNullOrEmpty(effectiveProxyUrl)) {
      throw new IllegalArgumentException(
          "Apigee proxy URL is not set and not found in the environment variable"
              + " APIGEE_PROXY_URL.");
    }

    // Build the Client
    Map<String, String> callerHeaders = customHeaders != null ? customHeaders : ImmutableMap.of();
    HttpOptions.Builder httpOptionsBuilder =
        HttpOptions.builder()
            .baseUrl(effectiveProxyUrl)
            // Chat completions clients send no language tag, so they get both tags; the genai SDK
            // adds its own gl-java tag.
            .headers(
                this.apiType == ApiType.CHAT_COMPLETIONS
                    ? TrackingHeaders.mergeInto(callerHeaders, /* includeRuntimeTag= */ false)
                    : TrackingHeaders.mergeIntoGenAiSdkHeaders(
                        callerHeaders, /* includeRuntimeTag= */ false));
    String apiVersion = identifyApiVersion(modelName);
    if (!apiVersion.isEmpty()) {
      httpOptionsBuilder.apiVersion(apiVersion);
    }
    this.httpOptions = httpOptionsBuilder.build();

    if (this.apiType == ApiType.CHAT_COMPLETIONS) {
      this.apiClient = null;
      this.geminiDelegate = null;
      this.chatCompletionsClient = new ChatCompletionsHttpClient(this.httpOptions);
    } else {
      Client.Builder apiClientBuilder = Client.builder().httpOptions(this.httpOptions);
      if (isVertexAiModel(modelName)) {
        apiClientBuilder.vertexAI(true);
      } else if (modelName.startsWith("apigee/gemini/")) {
        // Otherwise the client picks Vertex AI when the environment selects it.
        apiClientBuilder.vertexAI(false);
      }
      this.apiClient = apiClientBuilder.build();
      this.geminiDelegate =
          new Gemini(modelName, apiClient, /* clientSendsTrackingHeaders= */ true);
      this.chatCompletionsClient = null;
    }

    logger.trace(
        "ApigeeLlm constructed: modelName={} apiType={} effectiveProxyUrl={}",
        modelName,
        this.apiType,
        effectiveProxyUrl);
  }

  /**
   * Constructs a new ApigeeLlm instance for testing purposes.
   *
   * @param modelName The name of the Apigee model to use.
   * @param geminiDelegate The Gemini delegate to use for making API calls.
   */
  @VisibleForTesting
  ApigeeLlm(String modelName, Gemini geminiDelegate) {
    this(modelName, geminiDelegate, null);
  }

  /**
   * Constructs a new ApigeeLlm instance for testing purposes.
   *
   * @param modelName The name of the Apigee model to use.
   * @param geminiDelegate The Gemini delegate to use for making API calls.
   * @param chatCompletionsClient The ChatCompletionsClient to use for making API calls.
   */
  @VisibleForTesting
  ApigeeLlm(
      String modelName,
      Gemini geminiDelegate,
      @Nullable ChatCompletionsClient chatCompletionsClient) {
    super(modelName);
    this.apiClient = null;
    this.httpOptions = null;
    this.geminiDelegate = geminiDelegate;
    this.chatCompletionsClient = chatCompletionsClient;
    if (chatCompletionsClient != null) {
      this.apiType = ApiType.CHAT_COMPLETIONS;
    } else {
      this.apiType = ApiType.GENAI;
    }
  }

  /**
   * Returns the genai {@link com.google.genai.Client} instance for making API calls for testing
   * purposes.
   *
   * @return the genai {@link com.google.genai.Client} instance.
   */
  Client getApiClient() {
    return this.apiClient;
  }

  /**
   * Returns the {@link HttpOptions} instance for making API calls for testing purposes.
   *
   * @return the {@link HttpOptions} instance.
   */
  @VisibleForTesting
  HttpOptions getHttpOptions() {
    return this.httpOptions;
  }

  private static boolean isVertexAiModel(String model) {
    // If the model starts with "apigee/gemini/", it is not Vertex AI.
    // Otherwise, it is Vertex AI if either the user has explicitly set the model string to be
    // "apigee/vertex_ai/" or the GOOGLE_GENAI_USE_VERTEXAI environment variable is set.
    return !model.startsWith("apigee/gemini/")
        && (model.startsWith("apigee/vertex_ai/")
            || isEnvEnabled(GOOGLE_GENAI_USE_VERTEXAI_ENV_VARIABLE_NAME));
  }

  private static String identifyApiVersion(String model) {
    String modelPart = model.substring("apigee/".length());
    String[] components = modelPart.split("/", -1);
    if (components.length == 3) {
      return components[1];
    }
    if (components.length == 2) {
      if (!components[0].equals("vertex_ai")
          && !components[0].equals("gemini")
          && components[0].startsWith("v")) {
        return components[0];
      }
    }
    return "";
  }

  /**
   * Returns a new Builder for constructing {@link ApigeeLlm} instances.
   *
   * @return a new {@link Builder}
   */
  public static Builder builder() {
    return new Builder();
  }

  /** Builder for {@link ApigeeLlm}. */
  public static class Builder {
    private String modelName;
    private String proxyUrl;
    private Map<String, String> customHeaders = new HashMap<>();
    private ApiType apiType = ApiType.UNKNOWN;

    protected Builder() {}

    /**
     * Sets the model string. The model string specifies the LLM provider (e.g., Vertex AI, Gemini),
     * API version, and the model ID.
     *
     * <p><b>Format:</b> {@code apigee/[<provider>/][<version>/]<model_id>}
     *
     * <p><b>Components:</b>
     *
     * <ul>
     *   <li><b>{@code provider}</b> (optional): {@code vertex_ai} always uses Vertex AI and {@code
     *       gemini} always uses the Gemini API. If omitted, Vertex AI is used when {@code
     *       GOOGLE_GENAI_USE_VERTEXAI} is {@code true} or {@code 1}; otherwise the genai client
     *       picks the backend from the environment, as for {@link Gemini}.
     *   <li><b>{@code version}</b> (optional): The API version (e.g., {@code v1}, {@code v1beta}).
     *       If omitted, {@code GOOGLE_GENAI_API_VERSION} is used when set; otherwise {@code gemini}
     *       requests use {@code v1beta} and {@code vertex_ai} the SDK's {@code v1beta1}.
     *   <li><b>{@code model_id}</b> (required): The model identifier (e.g., {@code
     *       gemini-2.5-flash}).
     * </ul>
     *
     * <p><b>Examples:</b>
     *
     * <ul>
     *   <li>{@code apigee/gemini-2.5-flash}
     *   <li>{@code apigee/v1/gemini-2.5-flash}
     *   <li>{@code apigee/vertex_ai/gemini-2.5-flash}
     *   <li>{@code apigee/gemini/v1/gemini-2.5-flash}
     *   <li>{@code apigee/vertex_ai/v1beta/gemini-2.5-flash}
     * </ul>
     *
     * @param modelName the model string.
     * @return this builder.
     */
    @CanIgnoreReturnValue
    public Builder modelName(String modelName) {
      this.modelName = modelName;
      return this;
    }

    /**
     * Sets the URL of the Apigee proxy. If not set, it will be read from the {@code
     * APIGEE_PROXY_URL} environment variable.
     *
     * @param proxyUrl the Apigee proxy URL.
     * @return this builder.
     */
    @CanIgnoreReturnValue
    public Builder proxyUrl(String proxyUrl) {
      this.proxyUrl = proxyUrl;
      return this;
    }

    /**
     * Sets a dictionary of headers to be sent with the request. A {@code user-agent} or {@code
     * x-goog-api-client} value, matched case-insensitively, is kept and extended with the ADK
     * tracking tags it lacks.
     *
     * @param customHeaders the custom headers.
     * @return this builder.
     */
    @CanIgnoreReturnValue
    public Builder customHeaders(Map<String, String> customHeaders) {
      this.customHeaders = customHeaders;
      return this;
    }

    /**
     * Sets the explicit {@link ApiType} to use (e.g., CHAT_COMPLETIONS or GENAI).
     *
     * @param apiType the type of API.
     * @return this builder.
     * @throws NullPointerException if {@code apiType} is null.
     */
    @CanIgnoreReturnValue
    public Builder apiType(ApiType apiType) {
      this.apiType = Preconditions.checkNotNull(apiType);
      return this;
    }

    /**
     * Builds the {@link ApigeeLlm} instance.
     *
     * @return a new {@link ApigeeLlm} instance.
     * @throws NullPointerException if modelName is null.
     * @throws IllegalArgumentException if the model string is invalid.
     */
    public ApigeeLlm build() {
      if (!validateModelString(modelName)) {
        throw new IllegalArgumentException("Invalid model string: " + modelName);
      }

      return new ApigeeLlm(modelName, proxyUrl, customHeaders, apiType);
    }
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    String modelToUse = llmRequest.model().orElse(model());
    String modelId = getModelId(modelToUse);
    LlmRequest newLlmRequest = llmRequest.toBuilder().model(modelId).build();

    logger.debug("ApigeeLlm.generateContent routing through {} for model {}", apiType, modelId);

    if (apiType == ApiType.CHAT_COMPLETIONS) {
      return chatCompletionsClient.complete(newLlmRequest, stream);
    }

    return geminiDelegate.generateContent(newLlmRequest, stream);
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    if (apiType == ApiType.CHAT_COMPLETIONS) {
      throw new UnsupportedOperationException(
          "Streaming connections are not supported for chat completions.");
    }

    String modelToUse = llmRequest.model().orElse(model());
    String modelId = getModelId(modelToUse);
    LlmRequest newLlmRequest = llmRequest.toBuilder().model(modelId).build();
    return geminiDelegate.connect(newLlmRequest);
  }

  /**
   * Returns the Gemini delegate's capabilities, which depend on its backend, or the default for a
   * chat completions endpoint.
   */
  @Override
  public LlmCapabilities capabilities() {
    return apiType == ApiType.GENAI ? geminiDelegate.capabilities() : super.capabilities();
  }

  private static boolean validateModelString(String model) {
    if (!model.startsWith("apigee/")) {
      return false;
    }
    String modelPart = model.substring("apigee/".length());
    if (modelPart.isEmpty()) {
      return false;
    }
    String[] components = modelPart.split("/", -1);
    if (components[components.length - 1].isEmpty()) {
      return false;
    }
    if (components.length == 1) {
      return true;
    }
    if (components.length == 3) {
      if (!components[0].equals("vertex_ai") && !components[0].equals("gemini")) {
        return false;
      }
      return components[1].startsWith("v");
    }
    if (components.length == 2) {
      if (components[0].equals("vertex_ai")
          || components[0].equals("gemini")
          || components[0].equals("openai")) {
        return true;
      }
      return components[0].startsWith("v");
    }
    return false;
  }

  private static boolean isEnvEnabled(String envVarName) {
    String value = AdkConfiguration.get(envVarName).orElse(null);
    return Boolean.parseBoolean(value) || Objects.equals(value, "1");
  }

  private static String getModelId(String model) {
    if (!validateModelString(model)) {
      throw new IllegalArgumentException(
          "Invalid model string, expected apigee/[<provider>/][<version>/]<model_id>: " + model);
    }
    String modelPart = model.substring("apigee/".length());
    String[] components = modelPart.split("/", -1);
    return components[components.length - 1];
  }
}
