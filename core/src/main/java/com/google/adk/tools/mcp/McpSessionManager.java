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

package com.google.adk.tools.mcp;

import com.google.common.annotations.VisibleForTesting;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.ClientCapabilities;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Manages MCP client sessions.
 *
 * <p>This class provides methods for creating and initializing MCP client sessions, handling
 * different connection parameters and transport builders.
 */
public class McpSessionManager {

  private static final Logger logger = LoggerFactory.getLogger(McpSessionManager.class);
  private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

  private final Object connectionParams; // ServerParameters or SseServerParameters
  private final McpTransportBuilder transportBuilder;

  public McpSessionManager(Object connectionParams) {
    this(connectionParams, new DefaultMcpTransportBuilder());
  }

  public McpSessionManager(Object connectionParams, McpTransportBuilder transportBuilder) {
    this.connectionParams = connectionParams;
    this.transportBuilder = transportBuilder;
  }

  public McpSyncClient createSession() {
    return initializeSession(this.connectionParams, this.transportBuilder);
  }

  @VisibleForTesting
  record TransportConfig(
      McpClientTransport transport, Duration initializationTimeout, Duration requestTimeout) {}

  @VisibleForTesting
  static TransportConfig resolveTransportConfig(
      Object connectionParams, McpTransportBuilder transportBuilder) {
    Duration initializationTimeout = null;
    Duration requestTimeout = null;
    Object transportBuilderParams = connectionParams;
    if (connectionParams instanceof StdioConnectionParameters stdioConnectionParameters) {
      transportBuilderParams = stdioConnectionParameters.serverParams().toServerParameters();
      requestTimeout = stdioConnectionParameters.timeoutDuration();
    } else if (connectionParams instanceof SseServerParameters sseServerParams) {
      initializationTimeout = sseServerParams.timeout();
      requestTimeout = sseServerParams.sseReadTimeout();
    } else if (connectionParams instanceof StreamableHttpServerParameters streamableParams) {
      initializationTimeout = streamableParams.timeout();
      requestTimeout = streamableParams.readTimeout();
    }
    McpClientTransport transport = transportBuilder.build(transportBuilderParams);
    return new TransportConfig(
        transport,
        Optional.ofNullable(initializationTimeout).orElse(DEFAULT_TIMEOUT),
        Optional.ofNullable(requestTimeout).orElse(DEFAULT_TIMEOUT));
  }

  public static McpSyncClient initializeSession(Object connectionParams) {
    return initializeSession(connectionParams, new DefaultMcpTransportBuilder());
  }

  public static McpSyncClient initializeSession(
      Object connectionParams, McpTransportBuilder transportBuilder) {
    TransportConfig config = resolveTransportConfig(connectionParams, transportBuilder);

    McpSyncClient client =
        McpClient.sync(config.transport())
            .initializationTimeout(config.initializationTimeout())
            .requestTimeout(config.requestTimeout())
            .loggingConsumer(new McpServerLogConsumer())
            .capabilities(ClientCapabilities.builder().build())
            .build();
    try {
      InitializeResult initResult = client.initialize();
      logger.debug("Initialize Client Result: {}", initResult);
      return client;
    } catch (Throwable e) {
      AbstractMcpTool.closeQuietly(client::close);
      throw e;
    }
  }

  public McpAsyncClient createAsyncSession() {
    return initializeAsyncSession(this.connectionParams, this.transportBuilder);
  }

  boolean isStdio() {
    return connectionParams instanceof ServerParameters
        || connectionParams instanceof StdioConnectionParameters
        || connectionParams instanceof StdioServerParameters;
  }

  /**
   * Returns whether this manager's transport has no server-side session state, so tools skip
   * ping-based session replacement.
   */
  public boolean isStateless() {
    return transportBuilder != null && transportBuilder.isStateless();
  }

  public static McpAsyncClient initializeAsyncSession(Object connectionParams) {
    return initializeAsyncSession(connectionParams, new DefaultMcpTransportBuilder());
  }

  public static McpAsyncClient initializeAsyncSession(
      Object connectionParams, McpTransportBuilder transportBuilder) {
    TransportConfig config = resolveTransportConfig(connectionParams, transportBuilder);
    return McpClient.async(config.transport())
        .initializationTimeout(config.initializationTimeout())
        .requestTimeout(config.requestTimeout())
        .capabilities(ClientCapabilities.builder().build())
        .loggingConsumer(asyncMcpServerLogConsumer())
        .build();
  }

  private static Function<McpSchema.LoggingMessageNotification, Mono<Void>>
      asyncMcpServerLogConsumer() {
    var syncConsumer = new McpServerLogConsumer();
    return message -> {
      syncConsumer.accept(message);
      return Mono.empty();
    };
  }
}
