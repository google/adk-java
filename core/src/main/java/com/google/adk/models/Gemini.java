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

import com.google.adk.internal.http.HttpClientFactory;
import com.google.adk.utils.ModelNameUtils;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.Client;
import com.google.genai.ResponseStream;
import com.google.genai.types.Candidate;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.google.genai.types.LiveConnectConfig;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import okhttp3.OkHttpClient;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Represents the Gemini Generative AI model.
 *
 * <p>This class provides methods for interacting with the Gemini model, including standard
 * request-response generation and establishing persistent bidirectional connections. On the Gemini
 * API, requests use {@code v1beta} unless the client or the request sets an API version.
 */
public class Gemini extends BaseLlm {

  private static final Logger logger = LoggerFactory.getLogger(Gemini.class);

  /**
   * Gemini models that failed with tools at least once on Vertex AI when a request also carried a
   * response schema. Each id also matches its pinned versions, such as {@code
   * gemini-3.8-flash-001}.
   */
  private static final ImmutableSet<String>
      MODELS_REQUIRING_SCHEMA_SET_MODEL_RESPONSE_TOOL_FALLBACK =
          ImmutableSet.of(
              "gemini-3-flash-preview",
              "gemini-3.1-flash-lite",
              "gemini-3.1-pro-preview",
              "gemini-3.5-flash",
              "gemini-3.5-flash-lite",
              "gemini-3.6-flash",
              "gemini-3.7-flash",
              "gemini-3.8-flash",
              "gemini-4-hydrogen");

  private static final Pattern PINNED_VERSION_SUFFIX = Pattern.compile("-\\d+$");

  /**
   * The Gemini API version ADK requests when a client has none configured. The SDK's default,
   * {@code v1}, has no Live API, context caching, speech output or {@code -latest} model aliases.
   */
  private static final String GEMINI_API_VERSION = "v1beta";

  private static OkHttpClient prepareHttpClient(@Nullable ExecutorService executorService) {
    OkHttpClient client =
        executorService == null
            ? HttpClientFactory.getOrCreateSharedHttpClient("GeminiApiClient")
            : HttpClientFactory.createHttpClient(executorService);
    return client
        .newBuilder()
        .connectTimeout(Duration.ZERO)
        .readTimeout(Duration.ZERO)
        .writeTimeout(Duration.ZERO)
        .build();
  }

  // Every client ADK builds starts here, so each sends ADK's tracking tag.
  private static Client.Builder adkClientBuilder(
      @Nullable ExecutorService executorService, @Nullable HttpRetryOptions retryOptions) {
    return Client.builder()
        .httpOptions(buildHttpOptions(retryOptions))
        .clientOptions(
            ClientOptions.builder().customHttpClient(prepareHttpClient(executorService)).build());
  }

  private static Client buildApiKeyClient(
      String apiKey,
      @Nullable ExecutorService executorService,
      @Nullable HttpRetryOptions retryOptions) {
    return adkClientBuilder(executorService, retryOptions).apiKey(apiKey).build();
  }

  private static Client buildVertexClient(
      VertexCredentials vertexCredentials,
      @Nullable ExecutorService executorService,
      @Nullable HttpRetryOptions retryOptions) {
    Client.Builder apiClientBuilder = adkClientBuilder(executorService, retryOptions);
    vertexCredentials.project().ifPresent(apiClientBuilder::project);
    vertexCredentials.location().ifPresent(apiClientBuilder::location);
    vertexCredentials.credentials().ifPresent(apiClientBuilder::credentials);
    return apiClientBuilder.build();
  }

  private static Client buildDefaultClient(
      @Nullable ExecutorService executorService, @Nullable HttpRetryOptions retryOptions) {
    return adkClientBuilder(executorService, retryOptions).build();
  }

  private static HttpOptions buildHttpOptions(@Nullable HttpRetryOptions retryOptions) {
    HttpOptions.Builder httpOptionsBuilder =
        HttpOptions.builder()
            .headers(
                TrackingHeaders.genAiSdkHeaders(
                    TrackingHeaders.adkGenAiClientTargetsGoogleApis(System::getenv)));
    if (retryOptions != null) {
      httpOptionsBuilder.retryOptions(retryOptions);
    }
    return httpOptionsBuilder.build();
  }

  private final Client apiClient;
  // True when apiClient already sends ADK's tracking tag.
  private final boolean clientSendsTrackingHeaders;
  // The API version requested on calls that set none, or null to keep apiClient's own.
  private final @Nullable String requestApiVersion;

  private Gemini(Builder builder) {
    super(builder.modelName);
    if (builder.apiClient != null) {
      this.apiClient = builder.apiClient;
    } else if (builder.apiKey != null) {
      this.apiClient =
          buildApiKeyClient(builder.apiKey, builder.httpExecutorService, builder.retryOptions);
    } else if (builder.vertexCredentials != null) {
      this.apiClient =
          buildVertexClient(
              builder.vertexCredentials, builder.httpExecutorService, builder.retryOptions);
    } else {
      this.apiClient = buildDefaultClient(builder.httpExecutorService, builder.retryOptions);
    }
    this.clientSendsTrackingHeaders =
        builder.apiClient == null || builder.clientSendsTrackingHeaders;
    this.requestApiVersion =
        !apiClient.vertexAI() && apiClient.isDefaultApiVersion() ? GEMINI_API_VERSION : null;
  }

  /**
   * Constructs a new Gemini instance. Each generate request and live connection sent through {@code
   * apiClient} carries ADK's tracking tag, which the genai SDK appends to the client's tracking
   * headers. On Agent Engine, Cloud Run or Kubernetes the tag names that runtime unless a base URL
   * ADK can see, in the request config or the environment, points outside Google APIs; the client's
   * own base URL is not visible. If the client's own headers already carry an ADK tag, requests
   * send two because the SDK does not expose a client's headers.
   *
   * @param modelName The name of the Gemini model to use (e.g., "gemini-2.0-flash").
   * @param apiClient The genai {@link com.google.genai.Client} instance for making API calls.
   */
  public Gemini(String modelName, Client apiClient) {
    this(
        builder()
            .modelName(modelName)
            .apiClient(Objects.requireNonNull(apiClient, "apiClient cannot be null")));
  }

  Gemini(String modelName, Client apiClient, boolean clientSendsTrackingHeaders) {
    this(
        builder()
            .modelName(modelName)
            .apiClient(Objects.requireNonNull(apiClient, "apiClient cannot be null"))
            .clientSendsTrackingHeaders(clientSendsTrackingHeaders));
  }

  /**
   * Constructs a new Gemini instance with a Google Gemini API key.
   *
   * @param modelName The name of the Gemini model to use (e.g., "gemini-2.0-flash").
   * @param apiKey The Google Gemini API key.
   */
  public Gemini(String modelName, String apiKey) {
    this(
        builder()
            .modelName(modelName)
            .apiKey(Objects.requireNonNull(apiKey, "apiKey cannot be null")));
  }

  /**
   * Constructs a new Gemini instance with Vertex AI credentials.
   *
   * @param modelName The name of the Gemini model to use (e.g., "gemini-2.0-flash").
   * @param vertexCredentials The Vertex AI credentials to access the Gemini model.
   */
  public Gemini(String modelName, VertexCredentials vertexCredentials) {
    this(
        builder()
            .modelName(modelName)
            .vertexCredentials(
                Objects.requireNonNull(vertexCredentials, "vertexCredentials cannot be null")));
  }

  /**
   * Returns a builder for configuring Gemini. An explicit client takes precedence over an API key
   * or Vertex credentials. If none are supplied, the client uses its default configuration.
   *
   * @return A new {@link Builder}.
   */
  public static Builder builder() {
    return new Builder();
  }

  /** Builder for {@link Gemini}. */
  public static class Builder {
    private String modelName;
    private Client apiClient;
    private String apiKey;
    private VertexCredentials vertexCredentials;
    private ExecutorService httpExecutorService;
    private @Nullable HttpRetryOptions retryOptions;
    private boolean clientSendsTrackingHeaders;

    private Builder() {}

    private Builder clientSendsTrackingHeaders(boolean clientSendsTrackingHeaders) {
      this.clientSendsTrackingHeaders = clientSendsTrackingHeaders;
      return this;
    }

    /**
     * Sets the name of the Gemini model to use.
     *
     * @param modelName The model name (e.g., "gemini-2.0-flash").
     * @return This builder.
     */
    @CanIgnoreReturnValue
    public Builder modelName(String modelName) {
      this.modelName = modelName;
      return this;
    }

    /**
     * Sets the explicit {@link com.google.genai.Client} instance for making API calls. If this is
     * set, apiKey and vertexCredentials will be ignored.
     *
     * @param apiClient The client instance.
     * @return This builder.
     */
    @CanIgnoreReturnValue
    public Builder apiClient(Client apiClient) {
      this.apiClient = apiClient;
      return this;
    }

    /**
     * Sets the Google Gemini API key. If {@link #apiClient(Client)} is also set, the explicit
     * client will take precedence. If {@link #vertexCredentials(VertexCredentials)} is also set,
     * this apiKey will take precedence.
     *
     * @param apiKey The API key.
     * @return This builder.
     */
    @CanIgnoreReturnValue
    public Builder apiKey(String apiKey) {
      this.apiKey = apiKey;
      return this;
    }

    /**
     * Sets the Vertex AI credentials. If {@link #apiClient(Client)} or {@link #apiKey(String)} are
     * also set, they will take precedence over these credentials.
     *
     * @param vertexCredentials The Vertex AI credentials.
     * @return This builder.
     */
    @CanIgnoreReturnValue
    public Builder vertexCredentials(VertexCredentials vertexCredentials) {
      this.vertexCredentials = vertexCredentials;
      return this;
    }

    /**
     * Sets the executor for the shared HTTP client's dispatcher. Pass {@link
     * HttpClientFactory#daemonExecutor} so a standalone or CLI JVM can exit once work is done, or a
     * container-managed executor in a managed environment. Applies only when the client is built
     * from an API key, Vertex credentials, or the default; it is ignored when an explicit {@link
     * #apiClient} is supplied.
     *
     * @param httpExecutorService The executor for HTTP dispatcher threads.
     * @return This builder.
     */
    @CanIgnoreReturnValue
    public Builder httpExecutorService(ExecutorService httpExecutorService) {
      this.httpExecutorService = httpExecutorService;
      return this;
    }

    /**
     * Sets options for retrying transient HTTP failures through the Gemini client.
     *
     * <p>By default, the Java Gen AI SDK makes up to five attempts with exponential backoff for
     * HTTP status codes 408, 429, 500, 502, 503, and 504. To disable retries, pass {@code
     * HttpRetryOptions.builder().attempts(1).build()}.
     *
     * <p>When supplying a client via {@link #apiClient(Client)}, configure retries in that client's
     * {@link HttpOptions}. Setting both options causes {@link #build()} to throw an {@link
     * IllegalStateException}.
     *
     * @param retryOptions The retry options to pass to the Google Gen AI client, or {@code null} to
     *     use the SDK defaults.
     * @return This builder.
     */
    @CanIgnoreReturnValue
    public Builder retryOptions(@Nullable HttpRetryOptions retryOptions) {
      this.retryOptions = retryOptions;
      return this;
    }

    /**
     * Builds the {@link Gemini} instance.
     *
     * @return A new {@link Gemini} instance.
     * @throws NullPointerException if modelName is null.
     * @throws IllegalStateException if both apiClient and retryOptions are set.
     */
    public Gemini build() {
      Objects.requireNonNull(modelName, "modelName must be set.");
      if (apiClient != null && retryOptions != null) {
        throw new IllegalStateException(
            "retryOptions cannot be combined with apiClient; "
                + "set retry options in the Client's HttpOptions instead.");
      }
      return new Gemini(this);
    }
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    LlmRequest preparedRequest =
        GeminiUtil.prepareGenenerateContentRequest(
            llmRequest, !apiClient.vertexAI(), /* stripThoughts= */ false);
    if (apiClient.vertexAI()) {
      preparedRequest = GeminiUtil.withoutPartMetadata(preparedRequest);
    }
    String effectiveModelName = preparedRequest.model().orElse(model());
    if (preparedRequest.cacheConfig().isEmpty()) {
      return sendRequest(effectiveModelName, preparedRequest, stream, /* cacheMetadata= */ null);
    }
    return new GeminiContextCacheManager(apiClient, effectiveModelName, requestApiVersion)
        .handleContextCaching(preparedRequest)
        .flatMapPublisher(
            cached -> sendRequest(effectiveModelName, cached.request(), stream, cached.metadata()));
  }

  /** Sends the request, and puts {@code cacheMetadata}, if any, on the final response. */
  private Flowable<LlmResponse> sendRequest(
      String effectiveModelName,
      LlmRequest llmRequest,
      boolean stream,
      @Nullable CacheMetadata cacheMetadata) {
    GenerateContentConfig config = llmRequest.config().orElse(null);

    // Model input must not be logged, so only the request's shape is.
    logger.trace(
        "Request to {}: {} contents, config present: {}, {} function tools",
        effectiveModelName,
        llmRequest.contents().size(),
        config != null,
        llmRequest.tools().size());

    if (!clientSendsTrackingHeaders) {
      config = withTrackingHeaders(config, apiClient.vertexAI());
    }
    config = withRequestApiVersion(config);
    if (stream) {
      logger.debug("Sending streaming generateContent request to model {}", effectiveModelName);
      CompletableFuture<ResponseStream<GenerateContentResponse>> streamFuture =
          apiClient.async.models.generateContentStream(
              effectiveModelName, llmRequest.contents(), config);

      return aggregateStream(readStream(streamFuture), cacheMetadata);
    } else {
      logger.debug("Sending generateContent request to model {}", effectiveModelName);
      return Flowable.fromFuture(
              apiClient
                  .async
                  .models
                  .generateContent(effectiveModelName, llmRequest.contents(), config)
                  .thenApplyAsync(LlmResponse::create))
          .map(response -> withCacheMetadata(response, cacheMetadata));
    }
  }

  /**
   * Returns {@code config} with ADK's tracking tag merged into its request headers, which the genai
   * SDK appends to the client's own. The tag carries the runtime only toward a Google API.
   */
  private static GenerateContentConfig withTrackingHeaders(
      @Nullable GenerateContentConfig config, boolean vertexAi) {
    GenerateContentConfig base = config != null ? config : GenerateContentConfig.builder().build();
    return base.toBuilder().httpOptions(withTrackingHeaders(base.httpOptions(), vertexAi)).build();
  }

  /**
   * Returns {@code httpOptions}, or empty options, with ADK's tracking tag merged into its headers.
   * The tag carries the runtime only toward a Google API.
   */
  private static HttpOptions withTrackingHeaders(
      Optional<HttpOptions> httpOptions, boolean vertexAi) {
    HttpOptions base = httpOptions.orElseGet(() -> HttpOptions.builder().build());
    return base.toBuilder()
        .headers(
            TrackingHeaders.mergeIntoGenAiSdkHeaders(
                base.headers().orElse(ImmutableMap.of()),
                TrackingHeaders.genAiTargetsGoogleApis(
                    base.baseUrl().orElse(null), vertexAi, System::getenv)))
        .build();
  }

  /** Returns {@code config} with {@link #requestApiVersion} in its HTTP options, if one applies. */
  private @Nullable GenerateContentConfig withRequestApiVersion(
      @Nullable GenerateContentConfig config) {
    if (requestApiVersion == null) {
      return config;
    }
    GenerateContentConfig base = config != null ? config : GenerateContentConfig.builder().build();
    return base.toBuilder()
        .httpOptions(withApiVersion(base.httpOptions().orElse(null), requestApiVersion))
        .build();
  }

  /** Returns {@code httpOptions} with {@code apiVersion} set, unless they already set one. */
  static HttpOptions withApiVersion(@Nullable HttpOptions httpOptions, String apiVersion) {
    if (httpOptions == null) {
      return HttpOptions.builder().apiVersion(apiVersion).build();
    }
    return httpOptions.apiVersion().isPresent()
        ? httpOptions
        : httpOptions.toBuilder().apiVersion(apiVersion).build();
  }

  /**
   * Reads the stream and closes it on {@link Schedulers#io()} unless it was read to the end, so a
   * cancel or a read error doesn't leave the HTTP response open. The close waits for the stream to
   * open and can block behind a {@code readLine()} in progress. An iterator call that returns after
   * the cancel closes the stream again, covering a continuation request opened during that call.
   */
  @VisibleForTesting
  static <T, S extends Iterable<T> & AutoCloseable> Flowable<T> readStream(
      CompletableFuture<S> streamFuture) {
    return Flowable.defer(
        () -> {
          AtomicBoolean cancelled = new AtomicBoolean();
          AtomicBoolean completed = new AtomicBoolean();
          return Flowable.using(
              () -> streamFuture,
              future ->
                  Flowable.fromFuture(future)
                      .flatMapIterable(stream -> closingAfterCancel(stream, cancelled))
                      .doOnComplete(() -> completed.set(true)),
              future -> {
                if (!completed.get()) {
                  cancelled.set(true);
                  var unused = future.thenAccept(Gemini::closeAsync);
                }
              },
              /* eager= */ false);
        });
  }

  private static <T, S extends Iterable<T> & AutoCloseable> Iterable<T> closingAfterCancel(
      S stream, AtomicBoolean cancelled) {
    Iterator<T> delegate = stream.iterator();
    return () ->
        new Iterator<T>() {
          @Override
          public boolean hasNext() {
            try {
              return delegate.hasNext();
            } finally {
              closeIfCancelled();
            }
          }

          @Override
          public T next() {
            try {
              return delegate.next();
            } finally {
              closeIfCancelled();
            }
          }

          private void closeIfCancelled() {
            if (cancelled.get()) {
              closeAsync(stream);
            }
          }
        };
  }

  private static void closeAsync(AutoCloseable stream) {
    Schedulers.io().scheduleDirect(() -> closeQuietly(stream));
  }

  private static void closeQuietly(AutoCloseable stream) {
    try {
      stream.close();
    } catch (Exception e) {
      logger.debug("Failed to close the response stream", e);
    }
  }

  private static LlmResponse withCacheMetadata(
      LlmResponse response, @Nullable CacheMetadata cacheMetadata) {
    return cacheMetadata == null
        ? response
        : response.toBuilder().cacheMetadata(cacheMetadata).build();
  }

  @VisibleForTesting
  static Flowable<LlmResponse> processRawResponses(Flowable<GenerateContentResponse> rawResponses) {
    return aggregateStream(rawResponses, /* cacheMetadata= */ null);
  }

  /**
   * Turns a stream of raw responses into partial and aggregated {@link LlmResponse}s, and puts
   * {@code cacheMetadata}, if any, on the aggregated response.
   */
  private static Flowable<LlmResponse> aggregateStream(
      Flowable<GenerateContentResponse> rawResponses, @Nullable CacheMetadata cacheMetadata) {
    return Flowable.defer(() -> {
      StreamingResponseAggregator aggregator = new StreamingResponseAggregator();
      return rawResponses
          .concatMap(rawResponse -> processRawResponse(aggregator, rawResponse))
          .concatWith(
              Flowable.defer(() ->
                  Flowable.fromOptional(aggregator.aggregate())
                      .map(response -> withCacheMetadata(response, cacheMetadata))));
    });
  }

  private static Flowable<LlmResponse> processRawResponse(
      StreamingResponseAggregator aggregator, GenerateContentResponse rawResponse) {
    Optional<Candidate> candidate =
        rawResponse.candidates().flatMap(candidates -> candidates.stream().findFirst());
    // Model output and tool arguments must not be logged, so only the chunk's shape is.
    logger.trace(
        "Streaming chunk: {} parts, finish reason {}",
        candidate.flatMap(Candidate::content).flatMap(Content::parts).map(List::size).orElse(0),
        candidate.flatMap(Candidate::finishReason).map(Object::toString).orElse("none"));
    // A chunk without content emits nothing; aggregate() keeps its usage and finish reason.
    return Flowable.fromOptional(aggregator.processRawResponse(rawResponse));
  }

  /**
   * Reports {@link LlmCapabilities#outputSchemaAndTools()} as false on the Gemini API, as ADK
   * Python does. On Vertex AI, it is false for {@code gemini-2.*} and for the Gemini models that
   * failed with tools in JSON mode, such as {@code gemini-3.8-flash}, and true for any other model.
   */
  @Override
  public LlmCapabilities capabilities() {
    return LlmCapabilities.builder()
        .outputSchemaAndTools(apiClient.vertexAI() && takesOutputSchemaWithToolsOnVertexAi(model()))
        .build();
  }

  private static boolean takesOutputSchemaWithToolsOnVertexAi(@Nullable String modelName) {
    String name = Strings.nullToEmpty(modelName);
    String modelId = name.substring(name.lastIndexOf('/') + 1);
    return !ModelNameUtils.isGemini2Model(modelId)
        && !MODELS_REQUIRING_SCHEMA_SET_MODEL_RESPONSE_TOOL_FALLBACK.contains(
            PINNED_VERSION_SUFFIX.matcher(modelId).replaceFirst(""));
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    if (!apiClient.vertexAI()) {
      llmRequest = GeminiUtil.sanitizeRequestForGeminiApi(llmRequest);
    }
    logger.debug("Establishing Gemini connection.");
    LiveConnectConfig liveConnectConfig = liveConnectConfigFor(llmRequest);
    String effectiveModelName = llmRequest.model().orElse(model());

    logger.debug("Connecting to model {}", effectiveModelName);
    logger.trace(
        "Connection config: {} function tools, system instruction present: {}",
        llmRequest.tools().size(),
        liveConnectConfig.systemInstruction().isPresent());

    if (!clientSendsTrackingHeaders) {
      // The genai SDK appends these connection headers to the client's own.
      liveConnectConfig =
          liveConnectConfig.toBuilder()
              .httpOptions(
                  withTrackingHeaders(liveConnectConfig.httpOptions(), apiClient.vertexAI()))
              .build();
    }
    return new GeminiLlmConnection(
        effectiveModelName,
        connectLiveTransport(effectiveModelName, liveConnectConfig),
        apiClient.vertexAI());
  }

  /**
   * Returns the request's live config with tools and safety settings from its generate content
   * config, as in ADK Python's connect, and with {@link #requestApiVersion}, if one applies.
   * Built-in tools such as Google Search are added only to the generate content config and would
   * otherwise be lost.
   */
  private LiveConnectConfig liveConnectConfigFor(LlmRequest llmRequest) {
    LiveConnectConfig liveConnectConfig = llmRequest.liveConnectConfig();
    LiveConnectConfig.Builder builder = liveConnectConfig.toBuilder();
    if (requestApiVersion != null) {
      builder.httpOptions(
          withApiVersion(liveConnectConfig.httpOptions().orElse(null), requestApiVersion));
    }
    if (llmRequest.config().isEmpty()) {
      return builder.build();
    }
    GenerateContentConfig config = llmRequest.config().get();
    config.tools().ifPresent(builder::tools);
    // A safety setting on the live config takes precedence.
    if (liveConnectConfig.safetySettings().isEmpty()) {
      config.safetySettings().ifPresent(builder::safetySettings);
    }
    // Unlike ADK Python, do not copy the thinking config: Gemini 2.5 Live models reject it,
    // gemini-3.8-live accepts it only for allowlisted projects, and the Java genai SDK hangs on
    // rejection instead of failing the connection.
    return builder.build();
  }

  /**
   * Opens the live transport the connection drives. Overridable so a test can supply an in-process
   * {@link GeminiLiveTransport} double and exercise the real {@link GeminiLlmConnection} without a
   * network.
   */
  protected CompletableFuture<GeminiLiveTransport> connectLiveTransport(
      String modelName, LiveConnectConfig config) {
    return apiClient.async.live.connect(modelName, config).thenApply(GenAiLiveTransport::new);
  }
}
