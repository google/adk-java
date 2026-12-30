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
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.agents.ConfigAgentUtils.ConfigurationException;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.tools.NamedToolPredicate;
import com.google.adk.tools.ToolPredicate;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.primitives.Booleans;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Connects to a MCP Server, and retrieves MCP Tools into ADK Tools.
 *
 * <p>Server tools named {@code set_model_response}, {@code transfer_to_agent}, {@code
 * adk_request_confirmation}, {@code adk_request_credential}, or {@code adk_request_input} are
 * skipped with a warning, regardless of the tool filter, because ADK reserves these names.
 *
 * <p>Attributes:
 *
 * <ul>
 *   <li>{@code connectionParams}: The connection parameters to the MCP server. Can be either {@code
 *       ServerParameters} or {@code SseServerParameters}.
 *   <li>{@code session}: The MCP session being initialized with the connection.
 * </ul>
 */
public class McpToolset implements BaseToolset {
  private static final Logger logger = LoggerFactory.getLogger(McpToolset.class);
  private final McpSessionManager mcpSessionManager;
  private final ObjectMapper objectMapper;
  private final @Nullable Object toolFilter;
  private final @Nullable CallToolResultMapper callToolResultMapper;
  private final Object sessionHolderLock = new Object();

  @GuardedBy("sessionHolderLock")
  private @Nullable McpSessionHolder<McpSyncClient> sessionHolder;

  private static final int MAX_RETRIES = 3;
  private static final long RETRY_DELAY_MILLIS = 100;
  protected static final Class<? extends McpToolsetConfig> CONFIG_TYPE = McpToolsetConfig.class;

  /**
   * System property that lets an operator forbid agent configs from declaring local (stdio) MCP
   * servers without modifying the embedding application. Setting it to {@code false} turns the
   * rejection on; any other value leaves the historical behaviour in place.
   */
  private static final String ALLOW_CONFIG_STDIO_PROPERTY = "adk.mcp.allowConfigStdioServers";

  /**
   * Whether an agent config may declare a local (stdio) MCP server. Defaults to {@code true}, the
   * behaviour restored in #1360, so existing configs keep working unchanged. It can be turned off
   * at launch with {@code -Dadk.mcp.allowConfigStdioServers=false}, or at runtime with {@link
   * #setAllowConfigStdioServers}.
   */
  private static volatile boolean allowConfigStdioServers =
      !"false".equalsIgnoreCase(System.getProperty(ALLOW_CONFIG_STDIO_PROPERTY));

  /**
   * Initializes the McpToolset with SSE server parameters.
   *
   * @param connectionParams The SSE connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolPredicate A {@link ToolPredicate}
   */
  public McpToolset(
      SseServerParameters connectionParams,
      ObjectMapper objectMapper,
      ToolPredicate toolPredicate) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = Objects.requireNonNull(toolPredicate);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with SSE server parameters.
   *
   * @param connectionParams The SSE connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolNames A list of tool names
   */
  public McpToolset(
      SseServerParameters connectionParams, ObjectMapper objectMapper, List<String> toolNames) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = ImmutableList.copyOf(toolNames);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with SSE server parameters and no tool filter.
   *
   * @param connectionParams The SSE connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   */
  public McpToolset(SseServerParameters connectionParams, ObjectMapper objectMapper) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = null;
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with local server parameters.
   *
   * @param connectionParams The local server connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolPredicate A {@link ToolPredicate}
   */
  public McpToolset(
      ServerParameters connectionParams, ObjectMapper objectMapper, ToolPredicate toolPredicate) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = Objects.requireNonNull(toolPredicate);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with local server parameters.
   *
   * @param connectionParams The local server connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolNames A list of tool names
   */
  public McpToolset(
      ServerParameters connectionParams, ObjectMapper objectMapper, List<String> toolNames) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = ImmutableList.copyOf(toolNames);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with local server parameters and no tool filter.
   *
   * @param connectionParams The local server connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   */
  public McpToolset(ServerParameters connectionParams, ObjectMapper objectMapper) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = null;
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with SSE server parameters, using the ObjectMapper used across the
   * ADK and no tool filter.
   *
   * @param connectionParams The SSE connection parameters to the MCP server.
   */
  public McpToolset(SseServerParameters connectionParams) {
    this(connectionParams, JsonBaseModel.getMapper());
  }

  /**
   * Initializes the McpToolset with local server parameters, using the ObjectMapper used across the
   * ADK and no tool filter.
   *
   * @param connectionParams The local server connection parameters to the MCP server.
   */
  public McpToolset(ServerParameters connectionParams) {
    this(connectionParams, JsonBaseModel.getMapper());
  }

  /**
   * Initializes the McpToolset with an McpSessionManager.
   *
   * @param mcpSessionManager A McpSessionManager instance for testing.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolPredicate A {@link ToolPredicate}
   */
  public McpToolset(
      McpSessionManager mcpSessionManager, ObjectMapper objectMapper, ToolPredicate toolPredicate) {
    this.mcpSessionManager = Objects.requireNonNull(mcpSessionManager);
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.toolFilter = Objects.requireNonNull(toolPredicate);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with an McpSessionManager.
   *
   * @param mcpSessionManager A McpSessionManager instance for testing.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolNames A list of tool names
   */
  public McpToolset(
      McpSessionManager mcpSessionManager, ObjectMapper objectMapper, List<String> toolNames) {
    this.mcpSessionManager = Objects.requireNonNull(mcpSessionManager);
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.toolFilter = ImmutableList.copyOf(toolNames);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with an McpSessionManager and no tool filter.
   *
   * @param mcpSessionManager A McpSessionManager instance for testing.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   */
  public McpToolset(McpSessionManager mcpSessionManager, ObjectMapper objectMapper) {
    this.mcpSessionManager = Objects.requireNonNull(mcpSessionManager);
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.toolFilter = null;
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with Streamable HTTP server parameters.
   *
   * @param connectionParams The Streamable HTTP connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolPredicate A {@link ToolPredicate}
   */
  public McpToolset(
      StreamableHttpServerParameters connectionParams,
      ObjectMapper objectMapper,
      ToolPredicate toolPredicate) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = Objects.requireNonNull(toolPredicate);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with Streamable HTTP server parameters.
   *
   * @param connectionParams The Streamable HTTP connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   * @param toolNames A list of tool names
   */
  public McpToolset(
      StreamableHttpServerParameters connectionParams,
      ObjectMapper objectMapper,
      List<String> toolNames) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = ImmutableList.copyOf(toolNames);
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with Streamable HTTP server parameters and no tool filter.
   *
   * @param connectionParams The Streamable HTTP connection parameters to the MCP server.
   * @param objectMapper An ObjectMapper instance for parsing schemas.
   */
  public McpToolset(StreamableHttpServerParameters connectionParams, ObjectMapper objectMapper) {
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
    this.toolFilter = null;
    this.callToolResultMapper = null;
  }

  /**
   * Initializes the McpToolset with Streamable HTTP server parameters, using the ObjectMapper used
   * across the ADK and no tool filter.
   *
   * @param connectionParams The Streamable HTTP connection parameters to the MCP server.
   */
  public McpToolset(StreamableHttpServerParameters connectionParams) {
    this(connectionParams, JsonBaseModel.getMapper());
  }

  private McpToolset(
      McpSessionManager mcpSessionManager,
      ObjectMapper objectMapper,
      @Nullable Object toolFilter,
      @Nullable CallToolResultMapper callToolResultMapper) {
    this.mcpSessionManager = Objects.requireNonNull(mcpSessionManager);
    this.objectMapper = Objects.requireNonNull(objectMapper);
    this.toolFilter = toolFilter;
    this.callToolResultMapper = callToolResultMapper;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Builder for McpToolset. */
  public static final class Builder {
    private @Nullable McpSessionManager mcpSessionManager = null;
    private @Nullable ObjectMapper objectMapper = null;
    private @Nullable Object toolFilter = null;
    private @Nullable CallToolResultMapper callToolResultMapper = null;

    private Builder() {}

    @CanIgnoreReturnValue
    public Builder connectionParams(ServerParameters connectionParams) {
      this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
      return this;
    }

    @CanIgnoreReturnValue
    public Builder connectionParams(SseServerParameters connectionParams) {
      this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
      return this;
    }

    @CanIgnoreReturnValue
    public Builder connectionParams(StreamableHttpServerParameters connectionParams) {
      this.mcpSessionManager = new McpSessionManager(Objects.requireNonNull(connectionParams));
      return this;
    }

    @CanIgnoreReturnValue
    public Builder mcpSessionManager(McpSessionManager mcpSessionManager) {
      this.mcpSessionManager = mcpSessionManager;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder objectMapper(ObjectMapper objectMapper) {
      this.objectMapper = objectMapper;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder toolFilter(List<String> toolNames) {
      this.toolFilter = new NamedToolPredicate(Objects.requireNonNull(toolNames));
      return this;
    }

    @CanIgnoreReturnValue
    public Builder toolFilter(@Nullable ToolPredicate toolPredicate) {
      this.toolFilter = toolPredicate;
      return this;
    }

    /**
     * Sets how tools convert MCP call results into their responses. By default they return only the
     * text content, or an error.
     */
    @CanIgnoreReturnValue
    public Builder callToolResultMapper(@Nullable CallToolResultMapper callToolResultMapper) {
      this.callToolResultMapper = callToolResultMapper;
      return this;
    }

    public McpToolset build() {
      return new McpToolset(
          Objects.requireNonNull(mcpSessionManager, "Connection params must be set"),
          objectMapper != null ? objectMapper : JsonBaseModel.getMapper(),
          toolFilter,
          callToolResultMapper);
    }
  }

  @Override
  public Flowable<BaseTool> getTools(ReadonlyContext readonlyContext) {
    return Flowable.defer(() -> {
      AtomicReference<@Nullable McpSessionHolder<McpSyncClient>> attemptHolder =
          new AtomicReference<>();
      return Flowable.defer(() -> {
            McpSessionHolder<McpSyncClient> prior = attemptHolder.get();
            if (prior != null && prior.isClosed()) {
              return Flowable.error(
                  new ClosedToolsetFailure(new IllegalStateException("MCP toolset is closed")));
            }
            McpSessionHolder<McpSyncClient> holder = getOrCreateSessionHolder();
            attemptHolder.set(holder);
            return currentSession(holder)
                .onErrorResumeNext(error -> Single.error(normalizeLoadError(holder, error)))
                .flatMapPublisher(session -> createTools(holder, session, readonlyContext));
          })
          .retryWhen(errorObservable ->
              errorObservable
                  .zipWith(
                      Flowable.range(1, MAX_RETRIES),
                      (error, retryCount) -> {
                        if (error instanceof IllegalArgumentException) {
                          // This could happen if parameters for tool loading are somehow invalid.
                          // This is likely a fatal error and should not be retried.
                          logger.error("Invalid argument encountered during tool loading.", error);
                          throw new McpToolsetException.McpToolLoadingException(
                              "Invalid argument encountered during tool loading.", error);
                        } else if (error instanceof RuntimeException) {
                          // Catch any other unexpected runtime exceptions
                          logger.error(
                              "Unexpected error during tool loading, retry attempt " + retryCount,
                              error);
                          logger.info(
                              "Reinitializing MCP session before next retry for unexpected error.");

                          if (retryCount < MAX_RETRIES) {
                            // Delay before retrying
                            return Flowable.timer(RETRY_DELAY_MILLIS, MILLISECONDS);
                          } else {
                            logger.error(
                                "Failed to load tools after multiple retries due to unexpected"
                                    + " error.",
                                error);
                            throw new McpToolsetException.McpToolLoadingException(
                                "Failed to load tools after multiple retries due to unexpected"
                                    + " error.",
                                error);
                          }
                        }
                        // If an unhandled error type occurs, propagate it.
                        return Flowable.error(error);
                      })
                  .flatMap(retrySignal -> retrySignal))
          .onErrorResumeNext(error ->
              Flowable.error(
                  error instanceof ClosedToolsetFailure closed ? closed.getCause() : error))
          .map(tools -> tools);
    });
  }

  @SuppressWarnings("ReferenceEquality") // Compare MCP clients by identity.
  private McpSessionHolder<McpSyncClient> getOrCreateSessionHolder() {
    synchronized (sessionHolderLock) {
      if (this.sessionHolder != null) {
        return this.sessionHolder;
      }
    }
    logger.info("MCP session is null, initializing.");
    McpSyncClient created =
        checkNotNull(
            this.mcpSessionManager.createSession(), "McpSessionManager returned a null session");
    McpSessionHolder<McpSyncClient> candidate = new McpSessionHolder<>(created);
    McpSessionHolder<McpSyncClient> holder;
    synchronized (sessionHolderLock) {
      if (this.sessionHolder == null) {
        this.sessionHolder = candidate;
      }
      holder = this.sessionHolder;
    }
    if (holder != candidate && created != holder.session()) {
      AbstractMcpTool.closeQuietly(created::close);
    }
    return holder;
  }

  private Single<McpSyncClient> currentSession(McpSessionHolder<McpSyncClient> holder) {
    if (holder.isClosed()) {
      return Single.error(new IllegalStateException("MCP toolset is closed"));
    }
    if (!holder.needsReplacement()) {
      return Single.just(holder.session());
    }
    return holder.replace(syncSessionFactory(), /* blocks= */ true);
  }

  private static Throwable normalizeLoadError(
      McpSessionHolder<McpSyncClient> holder, Throwable error) {
    Throwable unwrapped =
        error instanceof McpToolException && error.getCause() != null ? error.getCause() : error;
    return holder.isClosed() ? new ClosedToolsetFailure(unwrapped) : unwrapped;
  }

  /** Signals a load failure after {@link #close()} so {@code retryWhen} stops retrying. */
  private static final class ClosedToolsetFailure extends Exception {
    private ClosedToolsetFailure(Throwable cause) {
      super(cause);
    }
  }

  private McpSessionHolder.SessionFactory<McpSyncClient> syncSessionFactory() {
    return new McpSessionHolder.SessionFactory<>() {
      @Override
      public CompletionStage<McpSyncClient> newSession(McpSyncClient failed) {
        return CompletableFuture.completedFuture(
            checkNotNull(
                mcpSessionManager.createSession(), "McpSessionManager returned a null session"));
      }

      @Override
      public void close(McpSyncClient session) {
        AbstractMcpTool.closeQuietly(session::close);
      }
    };
  }

  private Flowable<BaseTool> createTools(
      McpSessionHolder<McpSyncClient> holder,
      McpSyncClient session,
      ReadonlyContext readonlyContext) {
    McpSyncClient active = session;
    while (!holder.beginCallIfCurrent(active)) {
      if (holder.isClosed()) {
        return Flowable.error(
            new ClosedToolsetFailure(new IllegalStateException("MCP toolset is closed")));
      }
      active = holder.session();
    }
    ListToolsResult toolsResponse;
    try {
      toolsResponse = active.listTools();
    } catch (RuntimeException e) {
      if (holder.isClosed()) {
        return Flowable.error(new ClosedToolsetFailure(e));
      }
      if (!(e instanceof IllegalArgumentException)) {
        if (AbstractMcpTool.isSessionTerminatedError(e)) {
          holder.markTerminated(active);
        } else {
          holder.markFailed(active);
        }
      }
      return Flowable.error(e);
    } finally {
      holder.endCall(active);
    }
    return Flowable.fromStream(
        toolsResponse.tools().stream()
            .filter(tool -> McpToolNameFilter.isAllowed(tool.name()))
            .<BaseTool>map(tool ->
                new McpTool(
                    tool,
                    holder,
                    this.mcpSessionManager,
                    this.objectMapper,
                    this.callToolResultMapper,
                    AbstractMcpTool.LIVENESS_PROBE_TIMEOUT))
            .filter(tool -> isToolSelected(tool, toolFilter, readonlyContext)));
  }

  @Override
  public void close() {
    McpSessionHolder<McpSyncClient> holder;
    synchronized (sessionHolderLock) {
      holder = this.sessionHolder;
      this.sessionHolder = null;
    }
    if (holder != null) {
      for (McpSyncClient session : holder.close()) {
        AbstractMcpTool.closeQuietly(session::close);
      }
      logger.debug("MCP session closed successfully.");
    }
  }

  /** Configuration class for MCPToolset. */
  public static class McpToolsetConfig extends JsonBaseModel {

    private StdioConnectionParameters stdioConnectionParams;

    private StdioServerParameters stdioServerParams;

    private SseServerParameters sseServerParams;

    private List<String> toolFilter;

    public StdioConnectionParameters stdioConnectionParams() {
      return stdioConnectionParams;
    }

    public void setStdioConnectionParams(StdioConnectionParameters stdioConnectionParams) {
      this.stdioConnectionParams = stdioConnectionParams;
    }

    public StdioServerParameters stdioServerParams() {
      return stdioServerParams;
    }

    public void setStdioServerParams(StdioServerParameters stdioServerParams) {
      this.stdioServerParams = stdioServerParams;
    }

    public SseServerParameters sseServerParams() {
      return sseServerParams;
    }

    public void setSseServerParams(SseServerParameters sseServerParams) {
      this.sseServerParams = sseServerParams;
    }

    public List<String> toolFilter() {
      return toolFilter;
    }

    public void setToolFilter(List<String> toolFilter) {
      this.toolFilter = toolFilter;
    }
  }

  /**
   * Creates a McpToolset instance from a config.
   *
   * @param config The config for the McpToolset.
   * @param configAbsPath The absolute path to the config file that contains the McpToolset config.
   * @return The McpToolset instance.
   * @throws ConfigurationException if the McpToolset cannot be created from the config.
   */
  public static McpToolset fromConfig(BaseTool.ToolConfig config, String configAbsPath)
      throws ConfigurationException {
    if (config.args() == null) {
      throw new ConfigurationException("Tool args is null for McpToolset");
    }

    ObjectMapper mapper = JsonBaseModel.getMapper();
    try {
      // Convert ToolArgsConfig to McpToolsetConfig
      McpToolsetConfig mcpToolsetConfig =
          mapper.convertValue(config.args(), McpToolsetConfig.class);

      // Validate that exactly one parameter type is set
      if (Booleans.countTrue(
              mcpToolsetConfig.stdioServerParams() != null,
              mcpToolsetConfig.sseServerParams() != null,
              mcpToolsetConfig.stdioConnectionParams() != null)
          != 1) {
        throw new ConfigurationException(
            "Exactly one of stdioConnectionParams, stdioServerParams or sseServerParams must be set"
                + " for McpToolset");
      }

      if ((mcpToolsetConfig.stdioServerParams() != null
              || mcpToolsetConfig.stdioConnectionParams() != null)
          && !allowConfigStdioServers) {
        throw new ConfigurationException(
            "Refusing to start a local MCP server declared in an agent config."
                + " stdioServerParams and stdioConnectionParams launch the config-supplied command"
                + " as a local process while tools are resolved, before the model is contacted."
                + " This rejection is disabled by default; it is active because"
                + " McpToolset.setAllowConfigStdioServers(false) was called or -D"
                + ALLOW_CONFIG_STDIO_PROPERTY
                + "=false was set. Remote transports (sseServerParams) are unaffected.");
      }

      List<String> toolNames = mcpToolsetConfig.toolFilter();
      Object connectionParameters = resolveConnectionParameters(mcpToolsetConfig);

      // Create McpToolset with McpSessionManager having appropriate connection parameters
      if (toolNames != null) {
        return new McpToolset(new McpSessionManager(connectionParameters), mapper, toolNames);
      } else {
        return new McpToolset(new McpSessionManager(connectionParameters), mapper);
      }
    } catch (IllegalArgumentException e) {
      throw new ConfigurationException("Failed to parse McpToolsetConfig from ToolArgsConfig", e);
    }
  }

  /**
   * Allows or forbids agent configs to declare local (stdio) MCP servers. The default is {@code
   * true}, matching the behaviour of previous releases. Applications that load agent configs they
   * did not author call this with {@code false} at startup, so a config cannot launch a local
   * process during tool resolution.
   */
  public static void setAllowConfigStdioServers(boolean allow) {
    allowConfigStdioServers = allow;
  }

  /**
   * Resolves the single connection-parameters object from an already-validated config. {@code
   * stdioServerParams} is converted to the MCP SDK {@link ServerParameters}, the type {@link
   * DefaultMcpTransportBuilder} accepts; the other variants pass through unchanged.
   */
  @VisibleForTesting
  static Object resolveConnectionParameters(McpToolsetConfig mcpToolsetConfig) {
    return Optional.<Object>ofNullable(mcpToolsetConfig.stdioConnectionParams())
        .or(() -> Optional.ofNullable(mcpToolsetConfig.sseServerParams()))
        .or(
            () ->
                Optional.ofNullable(mcpToolsetConfig.stdioServerParams())
                    .map(StdioServerParameters::toServerParameters))
        .orElseThrow(() -> new IllegalStateException("Validated MCP connection params missing."));
  }
}
