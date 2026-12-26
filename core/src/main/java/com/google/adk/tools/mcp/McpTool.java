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
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.jspecify.annotations.Nullable;

/**
 * Initializes a MCP tool.
 *
 * <p>This wraps a MCP Tool interface and an active MCP Session. It invokes the MCP Tool through
 * executing the tool from remote MCP Session.
 */
public final class McpTool extends AbstractMcpTool<McpSyncClient> {

  /**
   * Creates a new McpTool with the default ObjectMapper.
   *
   * @param mcpTool The MCP tool to wrap.
   * @param mcpSession The MCP session to use to call the tool.
   * @param mcpSessionManager The MCP session manager to use to create new sessions.
   * @throws IllegalArgumentException If mcpTool or mcpSession are null.
   */
  public McpTool(Tool mcpTool, McpSyncClient mcpSession, McpSessionManager mcpSessionManager) {
    this(mcpTool, mcpSession, mcpSessionManager, JsonBaseModel.getMapper());
  }

  /**
   * Creates a new McpTool with the default ObjectMapper.
   *
   * @param mcpTool The MCP tool to wrap.
   * @param mcpSession The MCP session to use to call the tool.
   * @param mcpSessionManager The MCP session manager to use to create new sessions.
   * @param objectMapper The ObjectMapper to use to convert JSON schemas.
   * @throws IllegalArgumentException If mcpTool or mcpSession are null.
   */
  public McpTool(
      Tool mcpTool,
      McpSyncClient mcpSession,
      McpSessionManager mcpSessionManager,
      ObjectMapper objectMapper) {
    this(mcpTool, mcpSession, mcpSessionManager, objectMapper, /* callToolResultMapper= */ null);
  }

  /** Creates a tool that maps call results with {@code callToolResultMapper} unless it is null. */
  McpTool(
      Tool mcpTool,
      McpSyncClient mcpSession,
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
  McpTool(
      Tool mcpTool,
      McpSessionHolder<McpSyncClient> sessionHolder,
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
   * Calls the tool, retrying once on a new session from {@link McpSessionManager} when the session
   * is lost. On a failed ping (including a sequential stdio server still busy with a timed-out
   * call), only read-only or idempotent tools retry immediately while others switch on the next
   * call; on Streamable HTTP session loss, an in-flight call can run twice. Only {@code callTool}
   * keeps caller {@link ThreadLocal}s; pings and session replacements run on {@code
   * Schedulers.io()} and carry context only through an installed {@link RxJavaPlugins} schedule
   * handler.
   */
  @Override
  public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
    return runWithSessionRecovery(args, new SyncSessionOps());
  }

  private final class SyncSessionOps implements SessionOps<McpSyncClient> {
    @Override
    public Single<Optional<CallToolResult>> callTool(
        McpSyncClient session, CallToolRequest request) {
      return Single.fromCallable(() -> Optional.ofNullable(session.callTool(request)));
    }

    @Override
    public boolean callBlocks() {
      return true;
    }

    @Override
    public boolean isStdio() {
      return mcpSessionManager.isStdio();
    }

    @Override
    public boolean isStateless() {
      return mcpSessionManager.isStateless();
    }

    @Override
    public @Nullable InitializeResult initialization(McpSyncClient session) {
      return session.getCurrentInitializationResult();
    }

    @Override
    public Completable ping(McpSyncClient session) {
      // Blocks on its own thread, which the probe's timeout interrupts.
      return Completable.create(emitter -> {
            try {
              session.ping();
            } catch (Exception e) {
              restoreInterrupt(e);
              emitter.tryOnError(e);
              return;
            }
            emitter.onComplete();
          })
          .subscribeOn(Schedulers.io());
    }

    @Override
    public CompletionStage<McpSyncClient> newSession(McpSyncClient failed) {
      return CompletableFuture.completedFuture(
          checkNotNull(
              mcpSessionManager.createSession(), "McpSessionManager returned a null session"));
    }

    @Override
    public void close(McpSyncClient session) {
      closeQuietly(session::close);
    }
  }
}
