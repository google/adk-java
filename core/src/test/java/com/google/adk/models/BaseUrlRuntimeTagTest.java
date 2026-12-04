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
import static com.google.adk.models.LocalModelServer.adkTags;
import static com.google.adk.models.LocalModelServer.headersSentToLocalServer;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assume.assumeNotNull;

import com.google.adk.models.FakeGeminiApi.Kind;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.genai.Client;
import com.google.genai.types.LiveConnectConfig;
import com.sun.net.httpserver.Headers;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Checks that Gemini leaves the runtime tag out when {@code GOOGLE_GEMINI_BASE_URL} points outside
 * Google APIs, with {@code K_SERVICE} set as on Cloud Run. The build sets both for this test.
 */
@RunWith(JUnit4.class)
public final class BaseUrlRuntimeTagTest {

  @Before
  public void setUp() {
    assumeNotNull(System.getenv("K_SERVICE"), System.getenv("GOOGLE_GEMINI_BASE_URL"));
  }

  @Test
  public void gemini_adkBuiltClient_sendsNoRuntimeTag() throws Exception {
    assertAdkTag(
        headersSentToLocalServer(
            url -> Gemini.builder().modelName("gemini-test").apiKey("test-api-key").build(),
            GENERATE_CONTENT_JSON));
  }

  @Test
  public void gemini_callerClientOnTheGeminiApi_sendsNoRuntimeTag() throws Exception {
    assertAdkTag(
        headersSentToLocalServer(
            url ->
                new Gemini(
                    "gemini-test", Client.builder().apiKey("test-api-key").vertexAI(false).build()),
            GENERATE_CONTENT_JSON));
  }

  @Test
  public void gemini_callerClientOnVertexAi_ignoresTheGeminiBaseUrl() throws Exception {
    Headers headers =
        headersSentToLocalServer(
            url ->
                new Gemini(
                    "gemini-test", Client.builder().apiKey("test-api-key").vertexAI(true).build()),
            GENERATE_CONTENT_JSON);

    for (String name : TrackingHeaders.HEADER_NAMES) {
      assertThat(adkTags(headers, name)).containsExactly(TrackingHeaders.ADK_TAG + "+cloud_run");
    }
  }

  @Test
  public void connect_callerClientOnTheGeminiApi_sendsNoRuntimeTag() {
    FakeGeminiApi api = new FakeGeminiApi();
    okhttp3.Headers headers =
        liveHandshakeHeaders(
            api, new Gemini("gemini-test", api.client()), LiveConnectConfig.builder().build());

    for (String name : TrackingHeaders.HEADER_NAMES) {
      assertThat(liveAdkTags(headers, name)).containsExactly(TrackingHeaders.ADK_TAG);
    }
  }

  @Test
  public void connect_callerClientOnVertexAi_ignoresTheGeminiBaseUrl() {
    FakeGeminiApi api = new FakeGeminiApi();
    okhttp3.Headers headers =
        liveHandshakeHeaders(
            api,
            new Gemini("gemini-test", api.vertexClient()),
            LiveConnectConfig.builder().build());

    for (String name : TrackingHeaders.HEADER_NAMES) {
      assertThat(liveAdkTags(headers, name))
          .containsExactly(TrackingHeaders.ADK_TAG + "+cloud_run");
    }
  }

  /** Asserts that both tracking headers carry exactly one ADK tag, without a runtime suffix. */
  private static void assertAdkTag(Headers headers) {
    for (String name : TrackingHeaders.HEADER_NAMES) {
      assertThat(adkTags(headers, name)).containsExactly(TrackingHeaders.ADK_TAG);
    }
  }

  /**
   * Connects {@code gemini} to {@code api} with {@code config} and returns the handshake headers.
   */
  private static okhttp3.Headers liveHandshakeHeaders(
      FakeGeminiApi api, Gemini gemini, LiveConnectConfig config) {
    BaseLlmConnection connection =
        gemini.connect(LlmRequest.builder().liveConnectConfig(config).build());
    connection.receive().test().awaitDone(5, SECONDS).assertError(Throwable.class);
    connection.close();
    ImmutableList<okhttp3.Headers> headers = api.headers(Kind.LIVE_CONNECT);
    assertThat(headers).hasSize(1);
    return headers.get(0);
  }

  private static ImmutableList<String> liveAdkTags(okhttp3.Headers headers, String name) {
    return Splitter.on(' ')
        .splitToStream(headers.get(name))
        .filter(tag -> tag.startsWith("google-adk/"))
        .collect(toImmutableList());
  }
}
