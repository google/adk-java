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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.mcp.McpToolException.McpToolDeclarationException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.FunctionDeclaration;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Content;
import io.modelcontextprotocol.spec.McpSchema.ErrorCodes;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.spec.McpTransportException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Base class for MCP tools.
 *
 * @param <T> The type of the MCP session client.
 */
public abstract class AbstractMcpTool<T> extends BaseTool {

  private static final Logger logger = LoggerFactory.getLogger(AbstractMcpTool.class);

  private static final int SESSION_TERMINATED_ERROR_CODE = 32600;
  private static final String SESSION_TERMINATED_MESSAGE = "Session terminated";
  private static final String SSE_NON_OK_HTTP_PREFIX =
      "Sending message failed with a non-OK HTTP code: ";
  private static final Pattern HTTP_STATUS_PATTERN =
      Pattern.compile(
          "(?i)(?:^|\\b)(?:(?:http(?:/[0-9.]+|\\s+code)?|status(?:\\s+code)?)(?:\\s*:\\s*|\\s+)(\\d{3})\\b"
              + "|received\\s+(\\d{3})(?:\\s+(?:error|unauthorized|forbidden)\\b|$))");
  // A live server answers a ping in milliseconds.
  static final Duration LIVENESS_PROBE_TIMEOUT = Duration.ofSeconds(5);

  protected final Tool mcpTool;
  protected final McpSessionManager mcpSessionManager;
  protected final ObjectMapper objectMapper;

  // Used directly by external subclasses; package tools read from sessionHolder instead.
  protected volatile T mcpSession;

  private final CallToolResultMapper callToolResultMapper;
  private final @Nullable McpSessionHolder<T> sessionHolder;
  private final Duration livenessProbeTimeout;

  protected AbstractMcpTool(
      Tool mcpTool, T mcpSession, McpSessionManager mcpSessionManager, ObjectMapper objectMapper) {
    this(
        mcpTool,
        requireNonNullSession(mcpSession),
        /* sessionHolder= */ null,
        mcpSessionManager,
        objectMapper,
        /* callToolResultMapper= */ null,
        LIVENESS_PROBE_TIMEOUT);
  }

  /**
   * Creates a tool that shares {@code sessionHolder} with the other tools of its toolset, and waits
   * up to {@code livenessProbeTimeout} for a ping that tells whether a failed session is gone.
   */
  AbstractMcpTool(
      Tool mcpTool,
      T mcpSession,
      @Nullable McpSessionHolder<T> sessionHolder,
      McpSessionManager mcpSessionManager,
      ObjectMapper objectMapper,
      @Nullable CallToolResultMapper callToolResultMapper,
      Duration livenessProbeTimeout) {
    super(
        mcpTool == null ? "" : mcpTool.name(),
        mcpTool == null ? "" : Strings.nullToEmpty(mcpTool.description()));

    checkArgument(mcpTool != null, "mcpTool cannot be null");
    checkArgument(mcpSessionManager != null, "mcpSessionManager cannot be null");
    checkArgument(objectMapper != null, "objectMapper cannot be null");
    this.mcpTool = mcpTool;
    this.sessionHolder = sessionHolder;
    this.mcpSession = sessionHolder == null ? mcpSession : null;
    this.mcpSessionManager = mcpSessionManager;
    this.objectMapper = objectMapper;
    this.callToolResultMapper =
        callToolResultMapper != null
            ? callToolResultMapper
            : CallToolResultMapper.textOutput(objectMapper);
    this.livenessProbeTimeout = checkNotNull(livenessProbeTimeout);
  }

  static <T> McpSessionHolder<T> holderOf(T mcpSession) {
    return McpSessionHolder.untracked(requireNonNullSession(mcpSession));
  }

  @CanIgnoreReturnValue
  private static <T> T requireNonNullSession(T mcpSession) {
    checkArgument(mcpSession != null, "mcpSession cannot be null");
    return mcpSession;
  }

  public ToolAnnotations annotations() {
    return mcpTool.annotations();
  }

  public Map<String, Object> meta() {
    return mcpTool.meta();
  }

  public T getMcpSession() {
    return sessionHolder != null ? sessionHolder.session() : mcpSession;
  }

  @Nullable McpSessionHolder<T> sessionHolder() {
    return sessionHolder;
  }

  @Override
  public Optional<FunctionDeclaration> declaration() {
    Map<String, Object> inputSchema = this.mcpTool.inputSchema();
    Map<String, Object> outputSchema = this.mcpTool.outputSchema();
    try {
      return Optional.ofNullable(inputSchema)
          .map(
              value -> {
                FunctionDeclaration.Builder builder =
                    FunctionDeclaration.builder()
                        .name(this.name())
                        .description(this.description())
                        .parametersJsonSchema(value);
                Optional.ofNullable(outputSchema).ifPresent(builder::responseJsonSchema);
                return builder.build();
              });
    } catch (RuntimeException e) {
      throw new McpToolDeclarationException(
          String.format(
              "MCP tool:%s failed to get declaration, inputSchema:%s. outputSchema:%s.",
              this.name(), inputSchema, outputSchema),
          e);
    }
  }

  private McpSessionHolder<T> holder() {
    return checkNotNull(sessionHolder);
  }

  /**
   * Calls the tool and maps the result. When the session is gone, the call runs once more on a new
   * session from the {@link McpSessionManager}, and a session that failed takes no further calls.
   */
  final Single<Map<String, Object>> runWithSessionRecovery(
      Map<String, Object> args, SessionOps<T> ops) {
    return Single.defer(() -> {
          CallToolRequest request = createCallToolRequest(args);
          Consumer<Runnable> inCallerContext =
              ops.callBlocks() ? Runnable::run : captureCallerContext();
          McpSessionHolder.CallClaim<T> claim = holder().claimCall();
          return switch (claim.state()) {
            case CLAIMED ->
                callWithRecovery(
                    claim.session(),
                    request,
                    ops,
                    /* inTurn= */ false,
                    /* claimed= */ true,
                    inCallerContext);
            case CLOSED_UNFAILED ->
                callWithRecovery(
                    claim.session(),
                    request,
                    ops,
                    /* inTurn= */ false,
                    /* claimed= */ false,
                    inCallerContext);
            case NEEDS_REPLACEMENT, CLOSED_FAILED ->
                replaceAndRun(
                    ops,
                    Function.identity(),
                    () -> new IllegalStateException("MCP toolset is closed"),
                    session ->
                        callWithRecovery(
                            session,
                            request,
                            ops,
                            shouldTakeTurn(ops),
                            /* claimed= */ true,
                            inCallerContext));
          };
        })
        // Mapped after the retry, so a failing mapper does not call the tool again.
        .map(result -> mapCallResult(result.orElse(null)));
  }

  private Single<Optional<CallToolResult>> replaceAndRun(
      SessionOps<T> ops,
      Function<Throwable, Throwable> mapReplaceError,
      Supplier<Throwable> closedError,
      Function<T, Single<Optional<CallToolResult>>> runClaimed) {
    return replaceSession(ops)
        .onErrorResumeNext(error -> Single.error(mapReplaceError.apply(error)))
        .flatMap(unused ->
            Single.defer(() -> {
              McpSessionHolder.CallClaim<T> claim = holder().claimCall();
              return switch (claim.state()) {
                case CLAIMED -> runClaimed.apply(claim.session());
                case CLOSED_UNFAILED, CLOSED_FAILED -> Single.error(closedError.get());
                case NEEDS_REPLACEMENT ->
                    replaceAndRun(ops, mapReplaceError, closedError, runClaimed);
              };
            }));
  }

  /** The operations on an MCP client that {@link #runWithSessionRecovery} uses. */
  interface SessionOps<C> extends McpSessionHolder.SessionFactory<C> {
    Single<Optional<CallToolResult>> callTool(C session, CallToolRequest request);

    /** Whether {@link #callTool} blocks its thread until the server answers. */
    boolean callBlocks();

    /** Whether concurrent blocking calls take turns after a session replacement. */
    boolean isStdio();

    /** Whether the transport has no server-side session state, skipping ping-based replacement. */
    boolean isStateless();

    @Nullable InitializeResult initialization(C session);

    Completable ping(C session);
  }

  private Single<Optional<CallToolResult>> callWithRecovery(
      T session,
      CallToolRequest request,
      SessionOps<T> ops,
      boolean inTurn,
      boolean claimed,
      Consumer<Runnable> inCallerContext) {
    AtomicReference<@Nullable InitializeResult> beforeRef = new AtomicReference<>();
    AtomicReference<@Nullable InitializeResult> afterRef = new AtomicReference<>();
    return callTool(session, request, ops, inTurn, claimed, beforeRef, afterRef)
        .onErrorResumeNext(error -> {
          InitializeResult before = beforeRef.get();
          InitializeResult after = afterRef.get();
          Single<Optional<CallToolResult>> recovered =
              Single.defer(() -> recover(session, before, after, request, error, ops));
          // Offloads async recovery from SDK threads while keeping caller RxJava context.
          return ops.callBlocks() ? recovered : subscribeOnIoInContext(recovered, inCallerContext);
        });
  }

  // Captures the subscribing thread's RxJava context so a later callback can restore it.
  private static Consumer<Runnable> captureCallerContext() {
    AtomicReference<@Nullable Runnable> action = new AtomicReference<>();
    Runnable wrapped = RxJavaPlugins.onSchedule(() -> checkNotNull(action.getAndSet(null)).run());
    return runnable -> {
      action.set(runnable);
      wrapped.run();
    };
  }

  private static <R> Single<R> subscribeOnIoInContext(
      Single<R> source, Consumer<Runnable> inCallerContext) {
    return Single.create(emitter -> {
      if (emitter.isDisposed()) {
        return;
      }
      inCallerContext.accept(() ->
          emitter.setDisposable(
              source
                  .subscribeOn(Schedulers.io())
                  .subscribe(
                      emitter::onSuccess,
                      err -> {
                        var unused = emitter.tryOnError(err);
                      })));
    });
  }

  private Single<Optional<CallToolResult>> callTool(
      T session,
      CallToolRequest request,
      SessionOps<T> ops,
      boolean inTurn,
      boolean claimed,
      AtomicReference<@Nullable InitializeResult> beforeRef,
      AtomicReference<@Nullable InitializeResult> afterRef) {
    Single<Optional<CallToolResult>> call =
        Single.defer(() -> {
              InitializeResult before = initializationOf(session, ops);
              beforeRef.set(before);
              afterRef.set(before);
              return ops.callTool(session, request);
            })
            // Read before endCall can close a retiring session and clear its init state.
            .doOnError(ignored -> afterRef.set(initializationOf(session, ops)));
    Single<Optional<CallToolResult>> sequenced = inTurn ? holder().inTurn(call) : call;
    return claimed ? holder().finishClaimedCall(session, sequenced) : sequenced;
  }

  private static <T> boolean shouldTakeTurn(SessionOps<T> ops) {
    return ops.callBlocks() && ops.isStdio();
  }

  private Single<Optional<CallToolResult>> recover(
      T session,
      @Nullable InitializeResult before,
      @Nullable InitializeResult after,
      CallToolRequest request,
      Throwable error,
      SessionOps<T> ops) {
    if (error instanceof Error
        || isCancellation(error)
        || holder().isClosed()
        || isAuthorizationError(error)) {
      return Single.error(error);
    }
    if (isSessionTerminatedError(error)) {
      return retryOnNewSession(
          session, request, error, "the server ended the session", /* terminated= */ true, ops);
    }
    if (anyCauseMatches(error, McpError.class::isInstance)) {
      return Single.error(error);
    }
    if (lostInitialization(before, after)) {
      // TODO: Retry only the rejected call once the MCP Java SDK reports a per-call session error.
      return retryOnNewSession(
          session, request, error, "the session was lost", /* terminated= */ true, ops);
    }
    if (ops.isStateless()) {
      return Single.error(error);
    }
    return probeLiveness(session, ops)
        .flatMap(liveness -> {
          if (liveness == Liveness.ALIVE) {
            return Single.error(error);
          }
          if (liveness == Liveness.REPLACED) {
            if (holder().isClosed() || !declaresSafeRetry()) {
              return Single.error(error);
            }
            return retryOnNewSession(
                session, request, error, liveness.reason, /* terminated= */ false, ops);
          }
          boolean pingTerminated = liveness == Liveness.ENDED;
          if (!declaresSafeRetry()) {
            // The call may have run on the server, so only later calls move on.
            if (pingTerminated) {
              holder().markTerminated(session);
            } else {
              holder().markFailed(session);
            }
            logger.info(
                "MCP tool {} failed and {}; its next call uses a new session ({}).",
                name(),
                liveness.reason,
                error.getClass().getSimpleName());
            return Single.error(error);
          }
          return retryOnNewSession(session, request, error, liveness.reason, pingTerminated, ops);
        });
  }

  private Single<Optional<CallToolResult>> retryOnNewSession(
      T failed,
      CallToolRequest request,
      Throwable original,
      String reason,
      boolean terminated,
      SessionOps<T> ops) {
    if (holder().isClosed()) {
      return Single.error(original);
    }
    if (terminated) {
      holder().markTerminated(failed);
    } else {
      holder().markFailed(failed);
    }
    logger.info(
        "Retrying MCP tool {} on a new session: {} ({}).",
        name(),
        reason,
        original.getClass().getSimpleName());
    return replaceAndRun(
        ops,
        error ->
            error instanceof Error
                ? error
                : holder().isClosed() ? original : withSuppressed(error, original),
        () -> original,
        target -> {
          AtomicReference<@Nullable InitializeResult> beforeRef = new AtomicReference<>();
          AtomicReference<@Nullable InitializeResult> afterRef = new AtomicReference<>();
          return callTool(
                  target,
                  request,
                  ops,
                  shouldTakeTurn(ops),
                  /* claimed= */ true,
                  beforeRef,
                  afterRef)
              .onErrorResumeNext(error -> {
                if (shouldMarkFreshFailed(error, beforeRef.get(), afterRef.get())) {
                  holder().markTerminated(target);
                }
                return Single.error(
                    error instanceof Error ? error : withSuppressed(error, original));
              });
        });
  }

  private static boolean shouldMarkFreshFailed(
      Throwable error, @Nullable InitializeResult before, @Nullable InitializeResult after) {
    if (error instanceof Error) {
      return false;
    }
    if (isSessionTerminatedError(error)) {
      return true;
    }
    return !isCancellation(error)
        && !isAuthorizationError(error)
        && !anyCauseMatches(error, McpError.class::isInstance)
        && lostInitialization(before, after);
  }

  /** Returns the session, first replacing it if it failed. */
  private Single<T> replaceSession(SessionOps<T> ops) {
    return holder().replace(ops, ops.callBlocks());
  }

  private Single<Liveness> probeLiveness(T session, SessionOps<T> ops) {
    Single<Liveness> probe =
        Single.using(
            () -> holder().beginCallIfCurrent(session),
            claimed ->
                !claimed
                    ? Single.just(Liveness.REPLACED)
                    : Completable.defer(() -> ops.ping(session))
                        .timeout(livenessProbeTimeout.toMillis(), MILLISECONDS)
                        .toSingleDefault(Liveness.ALIVE)
                        .onErrorResumeNext(error ->
                            error instanceof Error
                                ? Single.error(error)
                                : Single.just(classifyPingError(error))),
            claimed -> {
              if (claimed) {
                holder().endCall(session);
              }
            });
    if (!ops.callBlocks()) {
      // Restores the caller's RxJava context when an async ping completes on an SDK thread.
      return Single.defer(() -> {
        Consumer<Runnable> inCallerContext = captureCallerContext();
        return probe.flatMap(
            liveness -> subscribeOnIoInContext(Single.just(liveness), inCallerContext));
      });
    }
    // Keep blocking retries on the caller thread so ThreadLocals are preserved.
    return Single.fromCallable(() -> {
      CompletableFuture<Liveness> future = new CompletableFuture<>();
      var subscription = probe.subscribe(future::complete, future::completeExceptionally);
      try {
        return awaitFuture(future);
      } catch (InterruptedException e) {
        subscription.dispose();
        throw e;
      }
    });
  }

  private static <V> V awaitFuture(CompletableFuture<V> future) throws Exception {
    try {
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      if (cause instanceof Exception exception) {
        throw exception;
      }
      if (cause instanceof Error error) {
        throw error;
      }
      throw new IllegalStateException("Unexpected throwable", cause);
    }
  }

  private static Liveness classifyPingError(Throwable error) {
    if (isSessionTerminatedError(error)) {
      return Liveness.ENDED;
    }
    // Any JSON-RPC reply or HTTP auth rejection proves the server alive.
    if (anyCauseMatches(error, McpError.class::isInstance) || isAuthorizationError(error)) {
      return Liveness.ALIVE;
    }
    return isTimeout(error) ? Liveness.UNRESPONSIVE : Liveness.REFUSED;
  }

  /** What the server of a failed call did with an MCP ping. */
  private enum Liveness {
    ALIVE("the server answered a ping"),
    ENDED("the server ended the session"),
    REFUSED("the server refused a ping"),
    REPLACED("the session was already replaced"),
    UNRESPONSIVE("the server missed a ping");

    private final String reason;

    Liveness(String reason) {
      this.reason = reason;
    }
  }

  private boolean declaresSafeRetry() {
    ToolAnnotations annotations = mcpTool.annotations();
    return annotations != null
        && (Objects.equals(annotations.readOnlyHint(), true)
            || Objects.equals(annotations.idempotentHint(), true));
  }

  /** Closes a client, trying twice because a failed close can skip closing its transport. */
  static void closeQuietly(Runnable close) {
    for (int attempt = 0; attempt < 2; attempt++) {
      try {
        close.run();
        return;
      } catch (Exception e) {
        restoreInterrupt(e);
        logger.debug("Failed to close an MCP client ({}).", e.getClass().getSimpleName());
      }
    }
  }

  /** Restores the interrupt flag when a client sneakily threw an {@link InterruptedException}. */
  static void restoreInterrupt(Exception e) {
    if (e instanceof InterruptedException) {
      Thread.currentThread().interrupt();
    }
  }

  /** Builds a tool call request with an unmodifiable snapshot of {@code args}. */
  private CallToolRequest createCallToolRequest(Map<String, Object> args) {
    return new CallToolRequest(
        this.name(), Collections.unmodifiableMap(new LinkedHashMap<>(args)), /* meta= */ null);
  }

  /**
   * Returns whether {@code error} or its cause chain indicates the server terminated the session.
   */
  @VisibleForTesting
  static boolean isSessionTerminatedError(@Nullable Throwable error) {
    return anyCauseMatches(
        error,
        current ->
            current instanceof McpTransportSessionNotFoundException
                || (current instanceof McpError mcpError && reportsSessionTerminated(mcpError)));
  }

  @SuppressWarnings("ReferenceEquality") // Each initialization creates a new result.
  private static boolean lostInitialization(
      @Nullable InitializeResult before, @Nullable InitializeResult after) {
    return after == null || (before != null && after != before);
  }

  // A client that cannot report its initialization is treated as having none.
  private @Nullable InitializeResult initializationOf(T session, SessionOps<T> ops) {
    try {
      return ops.initialization(session);
    } catch (Exception e) {
      restoreInterrupt(e);
      return null;
    }
  }

  @CanIgnoreReturnValue
  @SuppressWarnings("ReferenceEquality") // Avoid self-suppression of the same Throwable instance.
  private static Throwable withSuppressed(Throwable error, Throwable original) {
    if (error != original && !Arrays.asList(error.getSuppressed()).contains(original)) {
      error.addSuppressed(original);
    }
    return error;
  }

  private static boolean isTimeout(Throwable error) {
    return anyCauseMatches(error, TimeoutException.class::isInstance);
  }

  private static boolean isCancellation(Throwable error) {
    return anyCauseMatches(
        error, e -> e instanceof InterruptedException || e instanceof CancellationException);
  }

  // A server that rejects the credentials rejects them on any session too.
  @VisibleForTesting
  static boolean isAuthorizationError(@Nullable Throwable error) {
    return anyCauseMatches(error, AbstractMcpTool::isSingleAuthorizationError);
  }

  private static boolean isSingleAuthorizationError(Throwable error) {
    if (error instanceof McpHttpClientTransportAuthorizationException) {
      return true;
    }
    String message = error.getMessage();
    if (Strings.isNullOrEmpty(message)) {
      return false;
    }
    if (error instanceof McpTransportException) {
      Matcher matcher = HTTP_STATUS_PATTERN.matcher(firstLine(message));
      if (!matcher.find()) {
        return false;
      }
      String status = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
      return Objects.equals(status, "401") || Objects.equals(status, "403");
    }
    if (error.getClass() == RuntimeException.class && message.startsWith(SSE_NON_OK_HTTP_PREFIX)) {
      String status = message.substring(SSE_NON_OK_HTTP_PREFIX.length());
      return hasStatusPrefix(status, "401") || hasStatusPrefix(status, "403");
    }
    return false;
  }

  private static String firstLine(String message) {
    int nl = message.indexOf('\n');
    int cr = message.indexOf('\r');
    int end = nl < 0 ? cr : (cr < 0 ? nl : Math.min(nl, cr));
    return end < 0 ? message : message.substring(0, end);
  }

  private static boolean hasStatusPrefix(String text, String code) {
    return text.startsWith(code)
        && (text.length() == code.length() || !Character.isDigit(text.charAt(code.length())));
  }

  private static boolean anyCauseMatches(
      @Nullable Throwable error, Predicate<Throwable> predicate) {
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Throwable current = error;
    while (current != null && seen.add(current)) {
      if (predicate.test(current)) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static boolean reportsSessionTerminated(McpError error) {
    JSONRPCError jsonRpcError = error.getJsonRpcError();
    if (jsonRpcError == null) {
      return false;
    }
    int code = jsonRpcError.code();
    return code == SESSION_TERMINATED_ERROR_CODE
        || (code == ErrorCodes.INVALID_REQUEST
            && Objects.equals(jsonRpcError.message(), SESSION_TERMINATED_MESSAGE));
  }

  /** Converts a call result into the tool response; a null result is reported as an error. */
  private Map<String, Object> mapCallResult(@Nullable CallToolResult callResult) {
    if (callResult == null) {
      return wrapCallResult(objectMapper, name(), null);
    }
    return checkNotNull(
        callToolResultMapper.map(mcpTool, callResult),
        "CallToolResultMapper returned null for tool %s",
        name());
  }

  @SuppressWarnings("PreferredInterfaceType") // BaseTool.runAsync() returns Map<String, Object>
  protected static Map<String, Object> wrapCallResult(
      ObjectMapper objectMapper, String mcpToolName, CallToolResult callResult) {
    if (callResult == null) {
      return ImmutableMap.of("error", "MCP framework error: CallToolResult was null");
    }
    List<Content> contents = callResult.content();
    Boolean isToolError = callResult.isError();

    if (isToolError != null && isToolError) {
      String errorMessage = "Tool execution failed.";
      if (contents != null
          && !contents.isEmpty()
          && contents.get(0) instanceof TextContent textContent) {
        if (textContent.text() != null && !textContent.text().isEmpty()) {
          errorMessage += " Details: " + textContent.text();
        }
      }
      return ImmutableMap.of("error", errorMessage);
    }

    if (contents == null || contents.isEmpty()) {
      return ImmutableMap.of();
    }

    List<String> textOutputs = new ArrayList<>();
    for (Content content : contents) {
      if (content instanceof TextContent textContent) {
        if (textContent.text() != null) {
          textOutputs.add(textContent.text());
        }
      }
    }

    if (textOutputs.isEmpty()) {
      return ImmutableMap.of(
          "error",
          "Tool '" + mcpToolName + "' returned content that is not TextContent.",
          "content_details",
          contents.toString());
    }

    List<Map<String, Object>> resultMaps = new ArrayList<>();
    for (String textOutput : textOutputs) {
      try {
        resultMaps.add(
            objectMapper.readValue(textOutput, new TypeReference<Map<String, Object>>() {}));
      } catch (JsonProcessingException e) {
        resultMaps.add(ImmutableMap.of("text", textOutput));
      }
    }
    return ImmutableMap.of("text_output", resultMaps);
  }
}
