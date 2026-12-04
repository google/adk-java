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
import static com.google.adk.models.LocalModelServer.pathSentToLocalServer;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeNotNull;
import static org.junit.Assume.assumeTrue;

import com.google.adk.agents.ContextCacheConfig;
import com.google.adk.models.FakeGeminiApi.Kind;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.LiveConnectConfig;
import com.google.genai.types.Part;
import java.time.Duration;
import java.time.Instant;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests the API version of requests sent through {@link Gemini} and {@link ApigeeLlm}, read from
 * the request path the genai SDK builds.
 */
@RunWith(JUnit4.class)
public final class GeminiApiVersionTest {

  private static final String MODEL = "gemini-test";
  private static final ContextCacheConfig CACHE_CONFIG =
      new ContextCacheConfig(/* cacheIntervals= */ 10, Duration.ofMinutes(30), /* minTokens= */ 0);

  private static final Content USER_1 = text("user", "Hello");
  private static final Content MODEL_1 = text("model", "Hi, how can I help?");
  private static final Content USER_2 = text("user", "Tell me more");

  private final FakeGeminiApi api = new FakeGeminiApi();

  @Test
  public void generateContent_callerClientOnDefaultVersion_requestsV1beta() {
    assumeApiVersionUnset();

    generate(new Gemini(MODEL, api.client()), /* stream= */ false);

    assertThat(api.paths(Kind.GENERATE))
        .containsExactly("/v1beta/models/gemini-test:generateContent");
  }

  @Test
  public void generateContent_streamingOnDefaultVersion_requestsV1beta() {
    assumeApiVersionUnset();

    generate(new Gemini(MODEL, api.client()), /* stream= */ true);

    assertThat(api.paths(Kind.GENERATE))
        .containsExactly("/v1beta/models/gemini-test:streamGenerateContent");
  }

  @Test
  public void generateContent_adkBuiltClientOnDefaultVersion_requestsV1beta() throws Exception {
    assumeApiVersionUnset();
    assumeGeminiApiFromEnvironment();

    assertThat(
            pathSentToLocalServer(url -> new Gemini(MODEL, "test-api-key"), GENERATE_CONTENT_JSON))
        .isEqualTo("/v1beta/models/gemini-test:generateContent");
  }

  @Test
  public void generateContent_clientWithApiVersion_keepsItsVersion() {
    generate(
        new Gemini(MODEL, api.client(HttpOptions.builder().apiVersion("v1").build())),
        /* stream= */ false);

    assertThat(api.paths(Kind.GENERATE)).containsExactly("/v1/models/gemini-test:generateContent");
  }

  @Test
  public void generateContent_requestWithApiVersion_keepsItsVersion() {
    assumeApiVersionUnset();
    LlmRequest request =
        request().toBuilder()
            .config(
                GenerateContentConfig.builder()
                    .httpOptions(HttpOptions.builder().apiVersion("v1alpha").build())
                    .build())
            .build();

    var unused =
        new Gemini(MODEL, api.client())
            .generateContent(request, /* stream= */ false)
            .toList()
            .blockingGet();

    assertThat(api.paths(Kind.GENERATE))
        .containsExactly("/v1alpha/models/gemini-test:generateContent");
  }

  @Test
  public void generateContent_apiVersionFromEnvironment_isKept() {
    String apiVersion = System.getenv("GOOGLE_GENAI_API_VERSION");
    // The SDK maps "beta" to v1beta, so only a literal version appears as is in the path.
    assumeTrue(apiVersion != null && apiVersion.startsWith("v"));

    generate(new Gemini(MODEL, api.client()), /* stream= */ false);

    assertThat(api.paths(Kind.GENERATE))
        .containsExactly("/" + apiVersion + "/models/gemini-test:generateContent");
  }

  @Test
  public void generateContent_vertexClient_keepsSdkDefaultVersion() {
    assumeApiVersionUnset();

    generate(new Gemini(MODEL, api.vertexClient()), /* stream= */ false);

    assertThat(api.paths(Kind.GENERATE)).hasSize(1);
    assertThat(api.paths(Kind.GENERATE).get(0)).startsWith("/v1beta1/");
  }

  @Test
  public void contextCaching_defaultVersion_requestsV1betaOnEveryCall() {
    assumeApiVersionUnset();
    Gemini gemini = new Gemini(MODEL, api.client());
    CacheMetadata firstTurn =
        cachedResponse(gemini, cachedRequest(USER_1).cacheMetadata(expiredCache()).build());
    api.queueCacheNames("cachedContents/new");

    var unused =
        cachedResponse(
            gemini,
            cachedRequest(USER_1, MODEL_1, USER_2)
                .cacheMetadata(firstTurn)
                .cacheableContentsTokenCount(5000)
                .build());

    assertThat(api.paths(Kind.DELETE_CACHE)).containsExactly("/v1beta/cachedContents/old");
    assertThat(api.paths(Kind.CREATE_CACHE)).containsExactly("/v1beta/cachedContents");
    assertThat(api.paths(Kind.GENERATE))
        .containsExactly(
            "/v1beta/models/gemini-test:generateContent",
            "/v1beta/models/gemini-test:generateContent");
    assertThat(api.bodies(Kind.GENERATE).get(1).path("cachedContent").asText())
        .isEqualTo("cachedContents/new");
  }

  @Test
  public void contextCaching_createHttpOptionsWithApiVersion_keepsThatVersionForCreate() {
    assumeApiVersionUnset();
    ContextCacheConfig v1alphaCreate =
        new ContextCacheConfig(
            /* cacheIntervals= */ 10,
            Duration.ofMinutes(30),
            /* minTokens= */ 0,
            HttpOptions.builder().apiVersion("v1alpha").build());
    Gemini gemini = new Gemini(MODEL, api.client());
    CacheMetadata firstTurn =
        cachedResponse(gemini, cachedRequest(USER_1).cacheConfig(v1alphaCreate).build());

    var unused =
        cachedResponse(
            gemini,
            cachedRequest(USER_1, MODEL_1, USER_2)
                .cacheConfig(v1alphaCreate)
                .cacheMetadata(firstTurn)
                .cacheableContentsTokenCount(5000)
                .build());

    assertThat(api.paths(Kind.CREATE_CACHE)).containsExactly("/v1alpha/cachedContents");
  }

  @Test
  public void contextCaching_createHttpOptionsWithoutApiVersion_requestsV1betaAndKeepsThem() {
    assumeApiVersionUnset();
    ContextCacheConfig createHeader =
        new ContextCacheConfig(
            /* cacheIntervals= */ 10,
            Duration.ofMinutes(30),
            /* minTokens= */ 0,
            HttpOptions.builder().headers(ImmutableMap.of("x-adk-test", "create")).build());
    Gemini gemini = new Gemini(MODEL, api.client());
    CacheMetadata firstTurn =
        cachedResponse(gemini, cachedRequest(USER_1).cacheConfig(createHeader).build());

    var unused =
        cachedResponse(
            gemini,
            cachedRequest(USER_1, MODEL_1, USER_2)
                .cacheConfig(createHeader)
                .cacheMetadata(firstTurn)
                .cacheableContentsTokenCount(5000)
                .build());

    assertThat(api.paths(Kind.CREATE_CACHE)).containsExactly("/v1beta/cachedContents");
    assertThat(api.headers(Kind.CREATE_CACHE).get(0).get("x-adk-test")).isEqualTo("create");
  }

  @Test
  public void contextCaching_clientWithApiVersion_keepsItsVersion() {
    Gemini gemini =
        new Gemini(MODEL, api.client(HttpOptions.builder().apiVersion("v1alpha").build()));
    CacheMetadata firstTurn =
        cachedResponse(gemini, cachedRequest(USER_1).cacheMetadata(expiredCache()).build());

    var unused =
        cachedResponse(
            gemini,
            cachedRequest(USER_1, MODEL_1, USER_2)
                .cacheMetadata(firstTurn)
                .cacheableContentsTokenCount(5000)
                .build());

    assertThat(api.paths(Kind.DELETE_CACHE)).containsExactly("/v1alpha/cachedContents/old");
    assertThat(api.paths(Kind.CREATE_CACHE)).containsExactly("/v1alpha/cachedContents");
    assertThat(api.paths(Kind.GENERATE))
        .containsExactly(
            "/v1alpha/models/gemini-test:generateContent",
            "/v1alpha/models/gemini-test:generateContent");
  }

  @Test
  public void connect_callerClientOnDefaultVersion_requestsV1beta() {
    assumeApiVersionUnset();

    connect(new Gemini(MODEL, api.client()), LiveConnectConfig.builder().build());

    assertThat(api.paths(Kind.LIVE_CONNECT))
        .containsExactly(
            "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent");
  }

  @Test
  public void connect_requestWithoutGenerateConfig_requestsV1beta() {
    assumeApiVersionUnset();

    connect(
        new Gemini(MODEL, api.client()),
        LlmRequest.builder().liveConnectConfig(LiveConnectConfig.builder().build()).build());

    assertThat(api.paths(Kind.LIVE_CONNECT))
        .containsExactly(
            "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent");
  }

  @Test
  public void connect_liveConfigWithoutApiVersion_requestsV1betaAndKeepsHeaders() {
    assumeApiVersionUnset();
    LiveConnectConfig withHeader =
        LiveConnectConfig.builder()
            .httpOptions(
                HttpOptions.builder().headers(ImmutableMap.of("x-adk-test", "live")).build())
            .build();

    connect(new Gemini(MODEL, api.client()), withHeader);

    assertThat(api.paths(Kind.LIVE_CONNECT))
        .containsExactly(
            "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent");
    assertThat(api.headers(Kind.LIVE_CONNECT).get(0).get("x-adk-test")).isEqualTo("live");
  }

  @Test
  public void connect_liveConfigWithApiVersion_keepsItsVersion() {
    assumeApiVersionUnset();
    LiveConnectConfig withVersion =
        LiveConnectConfig.builder()
            .httpOptions(HttpOptions.builder().apiVersion("v1alpha").build())
            .build();

    connect(new Gemini(MODEL, api.client()), withVersion);

    assertThat(api.paths(Kind.LIVE_CONNECT))
        .containsExactly(
            "/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent");
  }

  @Test
  public void connect_clientWithApiVersion_keepsItsVersion() {
    connect(
        new Gemini(MODEL, api.client(HttpOptions.builder().apiVersion("v1").build())),
        LiveConnectConfig.builder().build());

    assertThat(api.paths(Kind.LIVE_CONNECT))
        .containsExactly(
            "/ws/google.ai.generativelanguage.v1.GenerativeService.BidiGenerateContent");
  }

  @Test
  public void connect_vertexClient_keepsSdkDefaultVersion() {
    assumeApiVersionUnset();

    connect(new Gemini(MODEL, api.vertexClient()), LiveConnectConfig.builder().build());

    assertThat(api.paths(Kind.LIVE_CONNECT)).hasSize(1);
    assertThat(api.paths(Kind.LIVE_CONNECT).get(0)).contains(".v1beta1.");
  }

  @Test
  public void generateContent_apigeeGeminiModelWithoutVersion_requestsV1beta() throws Exception {
    assumeNotNull(System.getenv("GOOGLE_API_KEY"));
    assumeApiVersionUnset();

    assertThat(apigeePath("apigee/gemini/gemini-test"))
        .isEqualTo("/v1beta/models/gemini-test:generateContent");
  }

  @Test
  public void generateContent_apigeeGeminiModelWithVersion_keepsItsVersion() throws Exception {
    assumeNotNull(System.getenv("GOOGLE_API_KEY"));

    assertThat(apigeePath("apigee/gemini/v1/gemini-test"))
        .isEqualTo("/v1/models/gemini-test:generateContent");
  }

  @Test
  public void generateContent_apigeeVertexModelWithoutVersion_keepsSdkDefaultVersion()
      throws Exception {
    assumeNotNull(System.getenv("GOOGLE_API_KEY"));
    assumeApiVersionUnset();

    assertThat(apigeePath("apigee/vertex_ai/gemini-test")).startsWith("/v1beta1/");
  }

  private static void assumeApiVersionUnset() {
    String apiVersion = System.getenv("GOOGLE_GENAI_API_VERSION");
    assumeTrue(apiVersion == null || apiVersion.isEmpty());
  }

  /** Skips unless clients built from the environment target the Gemini API, not Vertex AI. */
  private static void assumeGeminiApiFromEnvironment() {
    try (Client client = Client.builder().apiKey("test-api-key").build()) {
      assumeFalse(client.vertexAI());
    }
  }

  private static void generate(Gemini gemini, boolean stream) {
    assertThat(gemini.generateContent(request(), stream).toList().blockingGet()).isNotEmpty();
  }

  private static LlmRequest request() {
    return LlmRequest.builder().contents(ImmutableList.of(USER_1)).build();
  }

  private static LlmRequest.Builder cachedRequest(Content... contents) {
    return LlmRequest.builder()
        .model(MODEL)
        .contents(ImmutableList.copyOf(contents))
        .cacheConfig(CACHE_CONFIG);
  }

  /** Returns metadata of an expired cache named {@code cachedContents/old}, which ADK deletes. */
  private static CacheMetadata expiredCache() {
    return CacheMetadata.builder()
        .fingerprint("unused")
        .contentsCount(1)
        .cacheName("cachedContents/old")
        .expireTime(Instant.EPOCH)
        .invocationsUsed(1)
        .createdAt(Instant.EPOCH)
        .build();
  }

  /** Sends {@code request} and returns the cache metadata of its final response. */
  private static CacheMetadata cachedResponse(Gemini gemini, LlmRequest request) {
    return gemini
        .generateContent(request, /* stream= */ false)
        .blockingLast()
        .cacheMetadata()
        .get();
  }

  /** Connects {@code gemini} with {@code config} and a generate config, as runLive does. */
  private static void connect(Gemini gemini, LiveConnectConfig config) {
    connect(
        gemini,
        LlmRequest.builder()
            .config(GenerateContentConfig.builder().build())
            .liveConnectConfig(config)
            .build());
  }

  /** Connects {@code gemini} with {@code request} and waits for the fake to refuse it. */
  private static void connect(Gemini gemini, LlmRequest request) {
    BaseLlmConnection connection = gemini.connect(request);
    connection.receive().test().awaitDone(5, SECONDS).assertError(Throwable.class);
    connection.close();
  }

  /** Returns the path an {@link ApigeeLlm} for {@code model} sends to a local proxy. */
  private static String apigeePath(String model) throws Exception {
    return pathSentToLocalServer(
        url -> ApigeeLlm.builder().modelName(model).proxyUrl(url).build(), GENERATE_CONTENT_JSON);
  }

  private static Content text(String role, String text) {
    return Content.builder().role(role).parts(Part.fromText(text)).build();
  }
}
