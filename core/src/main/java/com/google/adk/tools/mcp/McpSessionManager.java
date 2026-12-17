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
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.ClientCapabilities;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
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

  private final Object connectionParams; // ServerParameters or SseServerParameters
  private final McpTransportBuilder transportBuilder;
  private static final Logger logger = LoggerFactory.getLogger(McpSessionManager.class);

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

  /**
   * Creates a session whose requests carry {@code headers} on top of the connection's own headers.
   * A header given here replaces a connection header of the same name, ignoring case. Stdio
   * connections have no headers, so for them this is the same as {@link #createSession()}.
   *
   * @param headers Headers to add to every request of the new session.
   */
  public McpSyncClient createSession(Map<String, String> headers) {
    return initializeSession(withHeaders(this.connectionParams, headers), this.transportBuilder);
  }

  /** Whether the connection sends HTTP headers, so {@link #createSession(Map)} can use them. */
  boolean supportsHeaders() {
    return connectionParams instanceof SseServerParameters
        || connectionParams instanceof StreamableHttpServerParameters;
  }

  /**
   * Returns a copy of {@code connectionParams} with {@code headers} merged over its own headers, or
   * {@code connectionParams} itself if there is nothing to add or it has no headers.
   */
  @VisibleForTesting
  static Object withHeaders(Object connectionParams, Map<String, String> headers) {
    if (headers.isEmpty()) {
      return connectionParams;
    }
    if (connectionParams instanceof SseServerParameters sseParams) {
      SseServerParameters.Builder builder =
          SseServerParameters.builder()
              .url(sseParams.url())
              .headers(mergeHeaders(sseParams.headers(), headers))
              .timeout(sseParams.timeout())
              .sseReadTimeout(sseParams.sseReadTimeout());
      if (sseParams.sseEndpoint() != null) {
        builder.sseEndpoint(sseParams.sseEndpoint());
      }
      return builder.build();
    }
    if (connectionParams instanceof StreamableHttpServerParameters streamableParams) {
      return new StreamableHttpServerParameters(
          streamableParams.url(),
          mergeHeaders(streamableParams.headers(), headers),
          streamableParams.timeout(),
          streamableParams.readTimeout(),
          streamableParams.terminateOnClose());
    }
    return connectionParams;
  }

  private static <V> Map<String, V> mergeHeaders(
      @Nullable Map<String, ? extends V> base, Map<String, ? extends V> overrides) {
    Map<String, V> merged = new LinkedHashMap<>();
    if (base != null) {
      base.forEach(
          (name, value) -> {
            if (overrides.keySet().stream().noneMatch(name::equalsIgnoreCase)) {
              merged.put(name, value);
            }
          });
    }
    merged.putAll(overrides);
    return Collections.unmodifiableMap(merged);
  }

  public static McpSyncClient initializeSession(Object connectionParams) {
    return initializeSession(connectionParams, new DefaultMcpTransportBuilder());
  }

  public static McpSyncClient initializeSession(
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

    McpSyncClient client =
        McpClient.sync(transport)
            .initializationTimeout(
                Optional.ofNullable(initializationTimeout).orElseGet(() -> Duration.ofMinutes(5)))
            .requestTimeout(
                Optional.ofNullable(requestTimeout).orElseGet(() -> Duration.ofMinutes(5)))
            .loggingConsumer(new McpServerLogConsumer())
            .capabilities(ClientCapabilities.builder().build())
            .build();
    InitializeResult initResult = client.initialize();
    logger.debug("Initialize Client Result: {}", initResult);
    return client;
  }

  public McpAsyncClient createAsyncSession() {
    return initializeAsyncSession(this.connectionParams);
  }

  public static McpAsyncClient initializeAsyncSession(Object connectionParams) {
    return initializeAsyncSession(connectionParams, new DefaultMcpTransportBuilder());
  }

  public static McpAsyncClient initializeAsyncSession(
      Object connectionParams, McpTransportBuilder transportBuilder) {
    Duration initializationTimeout = null;
    Duration requestTimeout = null;
    McpClientTransport transport = transportBuilder.build(connectionParams);
    if (connectionParams instanceof SseServerParameters sseServerParams) {
      initializationTimeout = sseServerParams.timeout();
      requestTimeout = sseServerParams.sseReadTimeout();
    } else if (connectionParams instanceof StreamableHttpServerParameters streamableParams) {
      initializationTimeout = streamableParams.timeout();
      requestTimeout = streamableParams.readTimeout();
    }
    return McpClient.async(transport)
        .initializationTimeout(
            initializationTimeout == null ? Duration.ofMinutes(5) : initializationTimeout)
        .requestTimeout(requestTimeout == null ? Duration.ofMinutes(5) : requestTimeout)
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
