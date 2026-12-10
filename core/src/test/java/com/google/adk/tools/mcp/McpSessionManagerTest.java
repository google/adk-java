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

package com.google.adk.tools.mcp;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableMap;
import io.modelcontextprotocol.client.transport.ServerParameters;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for the header handling of {@link McpSessionManager}. */
@RunWith(JUnit4.class)
public final class McpSessionManagerTest {

  @Test
  public void withHeaders_sseParams_mergesHeadersAndKeepsOtherSettings() {
    SseServerParameters params =
        SseServerParameters.builder()
            .url("http://localhost:1234")
            .sseEndpoint("events")
            .headers(ImmutableMap.of("authorization", "Bearer static", "X-Static", "s"))
            .timeout(Duration.ofSeconds(7))
            .sseReadTimeout(Duration.ofSeconds(9))
            .build();

    SseServerParameters merged =
        (SseServerParameters)
            McpSessionManager.withHeaders(
                params, ImmutableMap.of("Authorization", "Bearer user", "X-User", "alice"));

    assertThat(merged.headers())
        .containsExactly(
            "X-Static", "s",
            "Authorization", "Bearer user",
            "X-User", "alice");
    assertThat(merged.url()).isEqualTo("http://localhost:1234");
    assertThat(merged.sseEndpoint()).isEqualTo("events");
    assertThat(merged.timeout()).isEqualTo(Duration.ofSeconds(7));
    assertThat(merged.sseReadTimeout()).isEqualTo(Duration.ofSeconds(9));
  }

  @Test
  public void withHeaders_sseParamsWithoutHeadersOrEndpoint_usesProvidedHeaders() {
    SseServerParameters params = SseServerParameters.builder().url("http://localhost:1234").build();

    SseServerParameters merged =
        (SseServerParameters)
            McpSessionManager.withHeaders(params, ImmutableMap.of("Authorization", "Bearer user"));

    assertThat(merged.headers()).containsExactly("Authorization", "Bearer user");
    assertThat(merged.sseEndpoint()).isNull();
  }

  @Test
  public void withHeaders_streamableHttpParams_mergesHeadersAndKeepsOtherSettings() {
    StreamableHttpServerParameters params =
        StreamableHttpServerParameters.builder()
            .url("http://localhost:1234/mcp")
            .headers(ImmutableMap.of("AUTHORIZATION", "Bearer static", "X-Static", "s"))
            .timeout(Duration.ofSeconds(7))
            .readTimeout(Duration.ofSeconds(9))
            .terminateOnClose(false)
            .build();

    StreamableHttpServerParameters merged =
        (StreamableHttpServerParameters)
            McpSessionManager.withHeaders(params, ImmutableMap.of("Authorization", "Bearer user"));

    assertThat(merged.headers())
        .containsExactly("X-Static", "s", "Authorization", "Bearer user")
        .inOrder();
    assertThat(merged.url()).isEqualTo("http://localhost:1234/mcp");
    assertThat(merged.timeout()).isEqualTo(Duration.ofSeconds(7));
    assertThat(merged.readTimeout()).isEqualTo(Duration.ofSeconds(9));
    assertThat(merged.terminateOnClose()).isFalse();
    // The original parameters are left alone.
    assertThat(params.headers()).containsEntry("AUTHORIZATION", "Bearer static");
  }

  @Test
  public void withHeaders_emptyHeaders_returnsSameParams() {
    StreamableHttpServerParameters params =
        StreamableHttpServerParameters.builder().url("http://localhost:1234/mcp").build();

    assertThat(McpSessionManager.withHeaders(params, ImmutableMap.of())).isSameInstanceAs(params);
  }

  @Test
  public void withHeaders_stdioParams_returnsSameParams() {
    ServerParameters params = ServerParameters.builder("test-command").build();

    assertThat(McpSessionManager.withHeaders(params, ImmutableMap.of("Authorization", "x")))
        .isSameInstanceAs(params);
  }

  @Test
  public void supportsHeaders_onlyForHttpConnections() {
    assertThat(
            new McpSessionManager(SseServerParameters.builder().url("http://localhost").build())
                .supportsHeaders())
        .isTrue();
    assertThat(
            new McpSessionManager(
                    StreamableHttpServerParameters.builder().url("http://localhost").build())
                .supportsHeaders())
        .isTrue();
    assertThat(
            new McpSessionManager(ServerParameters.builder("test-command").build())
                .supportsHeaders())
        .isFalse();
  }
}
