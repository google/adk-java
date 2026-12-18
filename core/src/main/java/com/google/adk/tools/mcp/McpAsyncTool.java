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

import static com.google.common.base.Preconditions.checkNotNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.tools.ToolContext;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

/**
 * Initializes a MCP tool.
 *
 * <p>This wraps a MCP Tool interface and an active MCP Session. It invokes the MCP Tool through
 * executing the tool from remote MCP Session.
 */
public final class McpAsyncTool extends AbstractMcpTool<McpAsyncClient> {

  /**
   * Creates a new McpAsyncTool with the default ObjectMapper.
   *
   * @param mcpTool The MCP tool to wrap.
   * @param mcpSession The MCP session to use to call the tool.
   * @param mcpSessionManager The MCP session manager to use to create new sessions.
   * @throws IllegalArgumentException If mcpTool or mcpSession are null.
   */
  public McpAsyncTool(
      Tool mcpTool, McpAsyncClient mcpSession, McpSessionManager mcpSessionManager) {
    this(mcpTool, mcpSession, mcpSessionManager, JsonBaseModel.getMapper());
  }

  /**
   * Creates a new McpAsyncTool
   *
   * @param mcpTool The MCP tool to wrap.
   * @param mcpSession The MCP session to use to call the tool.
   * @param mcpSessionManager The MCP session manager to use to create new sessions.
   * @param objectMapper The ObjectMapper to use to convert JSON schemas.
   * @throws IllegalArgumentException If mcpTool or mcpSession are null.
   */
  public McpAsyncTool(
      Tool mcpTool,
      McpAsyncClient mcpSession,
      McpSessionManager mcpSessionManager,
      ObjectMapper objectMapper) {
    this(mcpTool, mcpSession, mcpSessionManager, objectMapper, /* callToolResultMapper= */ null);
  }

  /** Creates a tool that maps call results with {@code callToolResultMapper} unless it is null. */
  McpAsyncTool(
      Tool mcpTool,
      McpAsyncClient mcpSession,
      McpSessionManager mcpSessionManager,
      ObjectMapper objectMapper,
      @Nullable CallToolResultMapper callToolResultMapper) {
    this(
        mcpTool,
        holderOf(mcpSession),
        mcpSessionManager,
        objectMapper,
        callToolResultMapper,
        LIVENESS_PROBE_TIMEOUT);
  }

  /** Creates a tool that shares {@code sessionHolder} with the other tools of its toolset. */
  McpAsyncTool(
      Tool mcpTool,
      McpSessionHolder<McpAsyncClient> sessionHolder,
      McpSessionManager mcpSessionManager,
      ObjectMapper objectMapper,
      @Nullable CallToolResultMapper callToolResultMapper,
      Duration livenessProbeTimeout) {
    super(
        mcpTool,
        checkNotNull(sessionHolder).session(),
        sessionHolder,
        mcpSessionManager,
        objectMapper,
        callToolResultMapper,
        livenessProbeTimeout);
  }

  /**
   * Calls the tool. When the server ends or drops its session, the call runs once more on a new
   * session from the {@link McpSessionManager}, so a call already running on the server can run
   * twice. When the session only seems gone because the server fails a ping, just a read-only or
   * idempotent tool runs again, and other tools move to a new session on their next call.
   */
  @Override
  public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
    return runWithSessionRecovery(args, new AsyncSessionOps());
  }

  private final class AsyncSessionOps implements SessionOps<McpAsyncClient> {
    @Override
    public Single<Optional<CallToolResult>> callTool(
        McpAsyncClient session, CallToolRequest request) {
      return Maybe.fromPublisher(session.callTool(request))
          .map(Optional::of)
          .defaultIfEmpty(Optional.empty());
    }

    @Override
    public boolean callBlocks() {
      return false;
    }

    @Override
    public boolean isStdio() {
      return false;
    }

    @Override
    public @Nullable InitializeResult initialization(McpAsyncClient session) {
      return session.getCurrentInitializationResult();
    }

    @Override
    public Completable ping(McpAsyncClient session) {
      Mono<Object> ping = session.ping();
      // Only a mock returns null; treat it as an answer, like a mocked McpSyncClient.
      return ping == null ? Completable.complete() : Completable.fromPublisher(ping);
    }

    @Override
    public CompletionStage<McpAsyncClient> newSession(McpAsyncClient failed) {
      McpAsyncClient client =
          checkNotNull(
              mcpSessionManager.createAsyncSession(), "McpSessionManager returned a null session");
      CompletableFuture<McpAsyncClient> initialized = new CompletableFuture<>();
      try {
        // Subscribes now, so the SDK has set up the session before anything closes the client.
        var unused =
            client
                .initialize()
                .toFuture()
                .whenComplete((result, error) -> {
                  if (error == null) {
                    initialized.complete(client);
                    return;
                  }
                  try {
                    closeUnlessShared(client, failed);
                  } finally {
                    initialized.completeExceptionally(error);
                  }
                });
      } catch (Throwable e) {
        closeUnlessShared(client, failed);
        throw e;
      }
      return initialized;
    }

    @Override
    public void close(McpAsyncClient session) {
      closeQuietly(session::close);
    }
  }

  // A manager may hand out one client to many callers; keep one that someone else set up.
  @SuppressWarnings("ReferenceEquality") // Compare MCP clients by identity.
  private static void closeUnlessShared(McpAsyncClient client, McpAsyncClient failed) {
    if (client != failed && !isInitializedQuietly(client)) {
      closeQuietly(client::close);
    }
  }

  private static boolean isInitializedQuietly(McpAsyncClient client) {
    try {
      return client.isInitialized();
    } catch (Exception e) {
      restoreInterrupt(e);
      return false;
    }
  }
}
