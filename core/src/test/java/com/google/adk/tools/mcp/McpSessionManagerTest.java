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
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.spec.McpClientTransport;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

@RunWith(JUnit4.class)
public final class McpSessionManagerTest {

  @Test
  public void initializeAsyncSession_withStdioConnectionParameters_succeeds() {
    StdioServerParameters serverParams = StdioServerParameters.builder().command("echo").build();
    StdioConnectionParameters connectionParams =
        StdioConnectionParameters.builder().serverParams(serverParams).timeout(10.0f).build();

    McpAsyncClient client = McpSessionManager.initializeAsyncSession(connectionParams);
    try {
      assertThat(client).isNotNull();
    } finally {
      var unused = client.closeGracefully().block();
    }
  }

  @Test
  public void initializeAsyncSession_withStdioConnectionParameters_unwrapsServerParameters() {
    StdioServerParameters serverParams =
        StdioServerParameters.builder()
            .command("npx")
            .args(ImmutableList.of("-y", "some-server"))
            .build();
    StdioConnectionParameters connectionParams =
        StdioConnectionParameters.builder().serverParams(serverParams).timeout(10.0f).build();

    McpTransportBuilder transportBuilder = mock(McpTransportBuilder.class);
    McpClientTransport transport = mockTransport();
    when(transportBuilder.build(any())).thenReturn(transport);

    McpAsyncClient client =
        McpSessionManager.initializeAsyncSession(connectionParams, transportBuilder);
    try {
      assertThat(client).isNotNull();
      ArgumentCaptor<Object> paramsCaptor = ArgumentCaptor.forClass(Object.class);
      verify(transportBuilder).build(paramsCaptor.capture());
      assertThat(paramsCaptor.getValue()).isInstanceOf(ServerParameters.class);
      ServerParameters captured = (ServerParameters) paramsCaptor.getValue();
      assertThat(captured.getCommand()).isEqualTo("npx");
      assertThat(captured.getArgs()).containsExactly("-y", "some-server").inOrder();
    } finally {
      var unused = client.closeGracefully().block();
    }
  }

  @Test
  public void resolveTransportConfig_withStdioConnectionParameters_preservesRequestTimeout() {
    StdioServerParameters serverParams = StdioServerParameters.builder().command("echo").build();
    StdioConnectionParameters connectionParams =
        StdioConnectionParameters.builder().serverParams(serverParams).timeout(12.5f).build();

    McpTransportBuilder transportBuilder = mock(McpTransportBuilder.class);
    McpClientTransport transport = mockTransport();
    when(transportBuilder.build(any())).thenReturn(transport);

    McpSessionManager.TransportConfig config =
        McpSessionManager.resolveTransportConfig(connectionParams, transportBuilder);

    assertThat(config.transport()).isSameInstanceAs(transport);
    assertThat(config.initializationTimeout()).isEqualTo(Duration.ofMinutes(5));
    assertThat(config.requestTimeout()).isEqualTo(Duration.ofMillis(12500));
  }

  @Test
  public void resolveTransportConfig_withSseAndStreamableParams_preservesTimeouts() {
    McpTransportBuilder transportBuilder = mock(McpTransportBuilder.class);
    McpClientTransport transport = mockTransport();
    when(transportBuilder.build(any())).thenReturn(transport);

    SseServerParameters sseParams =
        SseServerParameters.builder()
            .url("http://localhost:8080/sse")
            .timeout(Duration.ofSeconds(15))
            .sseReadTimeout(Duration.ofSeconds(45))
            .build();
    McpSessionManager.TransportConfig sseConfig =
        McpSessionManager.resolveTransportConfig(sseParams, transportBuilder);
    assertThat(sseConfig.initializationTimeout()).isEqualTo(Duration.ofSeconds(15));
    assertThat(sseConfig.requestTimeout()).isEqualTo(Duration.ofSeconds(45));

    StreamableHttpServerParameters streamableParams =
        StreamableHttpServerParameters.builder()
            .url("http://localhost:8080/mcp")
            .timeout(Duration.ofSeconds(20))
            .readTimeout(Duration.ofSeconds(60))
            .build();
    McpSessionManager.TransportConfig streamableConfig =
        McpSessionManager.resolveTransportConfig(streamableParams, transportBuilder);
    assertThat(streamableConfig.initializationTimeout()).isEqualTo(Duration.ofSeconds(20));
    assertThat(streamableConfig.requestTimeout()).isEqualTo(Duration.ofSeconds(60));
  }

  @Test
  public void createAsyncSession_withInjectedTransportBuilder_usesCustomBuilder() {
    StdioServerParameters serverParams = StdioServerParameters.builder().command("echo").build();
    StdioConnectionParameters connectionParams =
        StdioConnectionParameters.builder().serverParams(serverParams).timeout(15.0f).build();

    McpTransportBuilder transportBuilder = mock(McpTransportBuilder.class);
    McpClientTransport transport = mockTransport();
    when(transportBuilder.build(any())).thenReturn(transport);

    McpSessionManager sessionManager = new McpSessionManager(connectionParams, transportBuilder);
    McpAsyncClient client = sessionManager.createAsyncSession();
    try {
      assertThat(client).isNotNull();
      ArgumentCaptor<Object> paramsCaptor = ArgumentCaptor.forClass(Object.class);
      verify(transportBuilder).build(paramsCaptor.capture());
      assertThat(paramsCaptor.getValue()).isInstanceOf(ServerParameters.class);
    } finally {
      var unused = client.closeGracefully().block();
    }
  }

  private static McpClientTransport mockTransport() {
    McpClientTransport transport = mock(McpClientTransport.class);
    when(transport.protocolVersions()).thenReturn(ImmutableList.of("2024-11-05"));
    when(transport.closeGracefully()).thenReturn(Mono.empty());
    return transport;
  }

  @Test
  public void initializeAsyncSession_withUnsupportedParams_throwsIllegalArgumentException() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> McpSessionManager.initializeAsyncSession("unsupported-params"));

    assertThat(thrown)
        .hasMessageThat()
        .contains(
            "DefaultMcpTransportBuilder supports only ServerParameters, SseServerParameters, or"
                + " StreamableHttpServerParameters");
  }

  @Test
  public void initializeSession_initializeThrows_closesTransport() {
    McpTransportBuilder transportBuilder = mock(McpTransportBuilder.class);
    McpClientTransport transport = mockTransport();
    when(transport.connect(any())).thenReturn(Mono.error(new RuntimeException("handshake failed")));
    when(transportBuilder.build(any())).thenReturn(transport);
    StdioConnectionParameters connectionParams =
        StdioConnectionParameters.builder()
            .serverParams(StdioServerParameters.builder().command("echo").build())
            .timeout(5.0f)
            .build();

    assertThrows(
        RuntimeException.class,
        () -> McpSessionManager.initializeSession(connectionParams, transportBuilder));

    verify(transport).close();
  }

  @Test
  public void isStateless_defaultsFalseAndDelegatesToTransportBuilder() {
    StdioServerParameters params = StdioServerParameters.builder().command("echo").build();
    McpTransportBuilder statelessBuilder =
        new McpTransportBuilder() {
          @Override
          public McpClientTransport build(Object connectionParams) {
            return mockTransport();
          }

          @Override
          public boolean isStateless() {
            return true;
          }
        };

    assertThat(new McpSessionManager(params).isStateless()).isFalse();
    assertThat(new McpSessionManager(params, statelessBuilder).isStateless()).isTrue();
  }
}
