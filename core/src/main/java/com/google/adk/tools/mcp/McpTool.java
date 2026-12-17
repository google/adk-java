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

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.tools.ToolContext;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.reactivex.rxjava3.core.Single;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Initializes a MCP tool.
 *
 * <p>This wraps a MCP Tool interface and an active MCP Session. It invokes the MCP Tool through
 * executing the tool from remote MCP Session.
 */
public final class McpTool extends AbstractMcpTool<McpSyncClient> {

  private static final Logger logger = LoggerFactory.getLogger(McpTool.class);

  private final @Nullable HeaderScopedMcpSessions headerSessions;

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
        mcpSession,
        mcpSessionManager,
        objectMapper,
        callToolResultMapper,
        /* headerSessions= */ null);
  }

  /**
   * Creates a tool that, when {@code headerSessions} is set, calls the server on the session for
   * the headers its toolset's header provider returns for each call's context.
   */
  McpTool(
      Tool mcpTool,
      McpSyncClient mcpSession,
      McpSessionManager mcpSessionManager,
      ObjectMapper objectMapper,
      @Nullable CallToolResultMapper callToolResultMapper,
      @Nullable HeaderScopedMcpSessions headerSessions) {
    super(mcpTool, mcpSession, mcpSessionManager, objectMapper, callToolResultMapper);
    this.headerSessions = headerSessions;
  }

  private void reinitializeSession() {
    if (headerSessions == null) {
      this.mcpSession = this.mcpSessionManager.createSession();
    }
  }

  private @Nullable CallToolResult callTool(CallToolRequest request, ToolContext toolContext) {
    if (headerSessions == null) {
      return mcpSession.callTool(request);
    }
    try (HeaderScopedMcpSessions.Lease lease =
        headerSessions.acquire(headerSessions.headersFor(toolContext))) {
      try {
        return lease.client().callTool(request);
      } catch (RuntimeException e) {
        // Let the retry open a new session for the same headers.
        lease.discard();
        throw e;
      }
    }
  }

  @Override
  public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
    return Single.<Optional<CallToolResult>>fromCallable(() ->
            Optional.ofNullable(
                callTool(
                    new CallToolRequest(
                        this.name(),
                        Collections.unmodifiableMap(new LinkedHashMap<>(args)),
                        /* meta= */ null),
                    toolContext)))
        .retryWhen(errors ->
            errors
                .delay(100, MILLISECONDS)
                .take(3)
                .doOnNext(error -> {
                  logger.error("Retrying callTool due to: {}", error.getMessage(), error);
                  reinitializeSession();
                }))
        // Mapped after the retry, so a failing mapper does not call the tool again.
        .map(callResult -> mapCallResult(callResult.orElse(null)));
  }
}
