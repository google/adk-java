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

import static com.google.common.base.Preconditions.checkState;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.tools.ToolContext;
import com.google.common.base.StandardSystemProperty;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.InitializeResult;
import io.modelcontextprotocol.spec.McpTransportSessionClosedException;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.observers.TestObserver;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import reactor.core.publisher.Mono;

/** Tests MCP tools recovering lost sessions with the MCP SDK and real loopback servers. */
@RunWith(JUnit4.class)
public final class McpSessionRecoveryTest {

  private static final McpSchema.Tool ECHO =
      McpSchema.Tool.builder("echo", ImmutableMap.of("type", "object")).build();
  private static final McpSchema.Tool READ_ONLY_ECHO =
      McpSchema.Tool.builder("echo", ImmutableMap.of("type", "object"))
          .annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(true).build())
          .build();
  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(2);
  // Also bounds initialize, so it must cover a child JVM starting on a busy machine.
  private static final Duration STDIO_REQUEST_TIMEOUT = Duration.ofSeconds(10);
  private static final String DISMISSED = "MCP session with server terminated";

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final List<Runnable> closers = Collections.synchronizedList(new ArrayList<>());

  @After
  public void closeClients() {
    new ArrayList<>(closers).forEach(AbstractMcpTool::closeQuietly);
  }

  @Test
  public void streamableHttp404_asyncToolRetriesTheCallOnNewClient() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);

      assertThat(call(tool)).isEqualTo(textOutput("ok"));

      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
      assertThat(server.callSessionIds()).hasSize(2);
      assertThat(server.callSessionIds().get(1)).isNotEqualTo("sess-1");
    }
  }

  @Test
  public void streamableHttp404_syncToolRetriesTheCallOnNewClient() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpSyncClient session = closeLater(manager.createSession());
      McpTool tool = new McpTool(ECHO, session, manager, objectMapper);

      assertThat(call(tool)).isEqualTo(textOutput("ok"));

      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
      assertThat(server.callSessionIds()).hasSize(2);
      assertThat(server.callSessionIds().get(1)).isNotEqualTo("sess-1");
    }
  }

  @Test
  public void streamableHttp400_asyncToolRetriesTheCallOnNewClient() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 400))) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);

      assertThat(call(tool)).isEqualTo(textOutput("ok"));

      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
      assertThat(server.callSessionIds()).hasSize(2);
    }
  }

  @Test
  public void streamableHttpRepeated404_failsAfterOneRetryAndReplacesSessionBeforeNextCall()
      throws Exception {
    AtomicBoolean reject = new AtomicBoolean(true);
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, sessionId -> reject.get() ? 404 : 200)) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncTool tool =
          new McpAsyncTool(ECHO, initializedAsyncClient(manager), manager, objectMapper);

      Throwable error = errorOf(tool);
      McpAsyncClient failedReplacement = closeLater(tool.getMcpSession());
      reject.set(false);
      Map<String, Object> result = call(tool);

      assertThat(error).hasMessageThat().isEqualTo(DISMISSED);
      assertThat(error.getSuppressed()).hasLength(1);
      assertThat(error.getSuppressed()[0]).hasMessageThat().isEqualTo(DISMISSED);
      assertThat(result).isEqualTo(textOutput("ok"));
      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(failedReplacement);
      assertThat(server.callSessionIds()).hasSize(3);
      assertThat(ImmutableSet.copyOf(server.callSessionIds())).hasSize(3);
    }
  }

  @Test
  public void streamableHttp503OnReinitialize_failsOnceAndNeverCallsWithoutSessionId()
      throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);
      server.rejectInitialize.set(true);

      Throwable error = errorOf(tool);
      McpAsyncClient afterFailure = tool.getMcpSession();
      server.rejectInitialize.set(false);
      Map<String, Object> result = call(tool);

      assertThat(error).isInstanceOf(McpToolException.class);
      assertThat(error).hasCauseThat().hasMessageThat().contains("Client failed to initialize");
      assertThat(error.getSuppressed()).hasLength(1);
      assertThat(error.getSuppressed()[0]).hasMessageThat().isEqualTo(DISMISSED);
      assertThat(afterFailure).isSameInstanceAs(session);
      assertThat(result).isEqualTo(textOutput("ok"));
      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
      assertThat(server.callSessionIds()).hasSize(2);
      assertThat(server.callSessionIds()).doesNotContain(null);
    }
  }

  @Test
  public void streamableHttpConcurrent404s_shareOneReplacement() throws Exception {
    CountDownLatch bothSent = new CountDownLatch(2);
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(
            objectMapper,
            sessionId -> {
              if (!Objects.equals(sessionId, "sess-1")) {
                return 200;
              }
              bothSent.countDown();
              checkState(bothSent.await(10, SECONDS));
              return 404;
            })) {
      AtomicInteger created = new AtomicInteger();
      McpSessionManager manager = managerFor(server.params(CALL_TIMEOUT), created);
      McpAsyncTool tool =
          new McpAsyncTool(ECHO, initializedAsyncClient(manager), manager, objectMapper);

      ImmutableList<Map<String, Object>> results =
          Single.zip(callOnIo(tool), callOnIo(tool), ImmutableList::of)
              .timeout(30, SECONDS)
              .blockingGet();

      assertThat(results).containsExactly(textOutput("ok"), textOutput("ok"));
      // The first session plus one shared replacement.
      assertThat(created.get()).isEqualTo(2);
      assertThat(server.callSessionIds()).hasSize(4);
    }
  }

  @Test
  public void streamableHttpConcurrentSync404s_shareOneReplacementWithoutDeadlock()
      throws Exception {
    CountDownLatch sess1Barrier = new CountDownLatch(2);
    CountDownLatch sess2Barrier = new CountDownLatch(2);
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(
            objectMapper,
            sessionId -> {
              if (Objects.equals(sessionId, "sess-1")) {
                sess1Barrier.countDown();
                checkState(sess1Barrier.await(10, SECONDS));
                return 404;
              }
              sess2Barrier.countDown();
              checkState(sess2Barrier.await(10, SECONDS));
              return 200;
            })) {
      AtomicInteger created = new AtomicInteger();
      McpSessionManager manager = managerFor(server.params(Duration.ofSeconds(10)), created);
      McpTool tool = new McpTool(ECHO, closeLater(manager.createSession()), manager, objectMapper);

      ImmutableList<Map<String, Object>> results =
          Single.zip(callOnIo(tool), callOnIo(tool), ImmutableList::of)
              .timeout(30, SECONDS)
              .blockingGet();

      assertThat(results).containsExactly(textOutput("ok"), textOutput("ok"));
      assertThat(created.get()).isEqualTo(2);
      assertThat(server.callSessionIds()).hasSize(4);
    }
  }

  @Test
  public void streamableHttpTimeoutOnLiveServer_asyncToolDoesNotRetry() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, stallingUntil(release))) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncTool tool =
          new McpAsyncTool(ECHO, initializedAsyncClient(manager), manager, objectMapper);

      Throwable error = errorOf(tool);

      assertThat(error).isInstanceOf(TimeoutException.class);
      assertThat(server.initializeCount.get()).isEqualTo(1);
      assertThat(server.pingCount.get()).isEqualTo(1);
      assertThat(server.callSessionIds()).hasSize(1);
    } finally {
      release.countDown();
    }
  }

  @Test
  public void streamableHttpTimeoutOnLiveServer_syncToolDoesNotRetry() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, stallingUntil(release))) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpTool tool = new McpTool(ECHO, closeLater(manager.createSession()), manager, objectMapper);

      Throwable error = errorOf(tool);

      assertThat(error).hasCauseThat().isInstanceOf(TimeoutException.class);
      assertThat(server.initializeCount.get()).isEqualTo(1);
      assertThat(server.pingCount.get()).isEqualTo(1);
      assertThat(server.callSessionIds()).hasSize(1);
    } finally {
      release.countDown();
    }
  }

  @Test
  public void streamableHttp401_asyncToolPropagatesWithoutPingOrNewSession() throws Exception {
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, sessionId -> 401)) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncTool tool =
          new McpAsyncTool(ECHO, initializedAsyncClient(manager), manager, objectMapper);

      Throwable error = errorOf(tool);

      assertThat(error).isInstanceOf(McpHttpClientTransportAuthorizationException.class);
      assertThat(server.pingCount.get()).isEqualTo(0);
      assertThat(server.initializeCount.get()).isEqualTo(1);
      assertThat(server.callSessionIds()).hasSize(1);
    }
  }

  @Test
  public void streamableHttp403_syncToolPropagatesWithoutPingOrNewSession() throws Exception {
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, sessionId -> 403)) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpTool tool = new McpTool(ECHO, closeLater(manager.createSession()), manager, objectMapper);

      Throwable error = errorOf(tool);

      assertThat(error).isInstanceOf(McpHttpClientTransportAuthorizationException.class);
      assertThat(server.pingCount.get()).isEqualTo(0);
      assertThat(server.initializeCount.get()).isEqualTo(1);
      assertThat(server.callSessionIds()).hasSize(1);
    }
  }

  @Test
  public void streamableHttpUnavailable_unannotatedToolSendsOnceThenUsesNewSession()
      throws Exception {
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, sessionId -> 200)) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);
      server.unavailable.set(true);

      Throwable error = errorOf(tool);
      McpAsyncClient afterFailure = tool.getMcpSession();
      server.unavailable.set(false);
      Map<String, Object> result = call(tool);

      assertThat(error).hasMessageThat().startsWith("Failed to send message");
      assertThat(afterFailure).isSameInstanceAs(session);
      assertThat(result).isEqualTo(textOutput("ok"));
      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
      // The call may have run, so it is not sent again; the next call uses a new session.
      assertThat(server.callSessionIds()).containsExactly("sess-1", "sess-2").inOrder();
      assertThat(server.initializeCount.get()).isEqualTo(2);
    }
  }

  @Test
  public void clientClosedBeforeCall_callRunsOnNewClient() throws Exception {
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, sessionId -> 200)) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);
      session.close();

      assertThat(call(tool)).isEqualTo(textOutput("ok"));

      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
      assertThat(server.initializeCount.get()).isEqualTo(2);
      assertThat(server.callSessionIds()).containsExactly("sess-2");
    }
  }

  @Test
  public void clientClosedDuringCall_callRunsAgainOnNewClient() throws Exception {
    CountDownLatch callArrived = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(
            objectMapper,
            sessionId -> {
              if (!Objects.equals(sessionId, "sess-1")) {
                return 200;
              }
              callArrived.countDown();
              release.await(30, SECONDS);
              return 500;
            })) {
      McpSessionManager manager = new McpSessionManager(server.params(Duration.ofSeconds(10)));
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);

      TestObserver<Map<String, Object>> observer =
          tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
      assertThat(callArrived.await(10, SECONDS)).isTrue();
      session.close();

      observer.awaitDone(30, SECONDS).assertValue(textOutput("ok"));
      closeLater(tool.getMcpSession());
      assertThat(server.initializeCount.get()).isEqualTo(2);
      assertThat(server.callSessionIds()).containsExactly("sess-1", "sess-2").inOrder();
    } finally {
      release.countDown();
    }
  }

  @Test
  public void syncCallerDisposedDuringReplacement_waitingCallerStillGetsTheNewSession()
      throws Exception {
    CountDownLatch creating = new CountDownLatch(1);
    CountDownLatch releaseCreate = new CountDownLatch(1);
    AtomicInteger created = new AtomicInteger();
    AtomicBoolean interrupted = new AtomicBoolean();
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      McpSessionManager manager =
          new McpSessionManager(server.params(CALL_TIMEOUT)) {
            @Override
            public McpSyncClient createSession() {
              if (created.incrementAndGet() > 1) {
                creating.countDown();
                try {
                  checkState(releaseCreate.await(30, SECONDS));
                } catch (InterruptedException e) {
                  interrupted.set(true);
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException(e);
                }
              }
              return closeLater(super.createSession());
            }
          };
      McpTool tool = new McpTool(ECHO, manager.createSession(), manager, objectMapper);

      TestObserver<Map<String, Object>> starter = callOnIo(tool).test();
      assertThat(creating.await(30, SECONDS)).isTrue();
      // Sync callers wait on their subscribing thread, so put the waiter on io too.
      CountDownLatch waiterStarted = new CountDownLatch(1);
      AtomicReference<Thread> waiterThread = new AtomicReference<>();
      TestObserver<Map<String, Object>> waiter =
          tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
              .doOnSubscribe(unused -> {
                waiterThread.set(Thread.currentThread());
                waiterStarted.countDown();
              })
              .subscribeOn(Schedulers.io())
              .test();
      assertThat(waiterStarted.await(10, SECONDS)).isTrue();
      awaitUntil(() -> waiterThread.get().getState() == Thread.State.WAITING);
      starter.dispose();
      releaseCreate.countDown();

      waiter.awaitDone(30, SECONDS).assertValue(textOutput("ok"));
      assertThat(interrupted.get()).isFalse();
      assertThat(created.get()).isEqualTo(2);
      assertThat(server.callSessionIds()).hasSize(2);
    } finally {
      releaseCreate.countDown();
    }
  }

  @Test
  public void asyncToolsetClosedDuringCall_callFailsWithoutNewSession() throws Exception {
    CountDownLatch callArrived = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, signalingThenStalling(callArrived, release))) {
      McpAsyncToolset toolset =
          McpAsyncToolset.builder()
              .mcpSessionManager(new McpSessionManager(server.params(Duration.ofSeconds(10))))
              .objectMapper(objectMapper)
              .build();
      BaseTool tool = toolset.getTools(mock(ReadonlyContext.class)).blockingFirst();

      TestObserver<Map<String, Object>> observer =
          tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
      assertThat(callArrived.await(10, SECONDS)).isTrue();
      toolset.close();

      observer
          .awaitDone(30, SECONDS)
          .assertError(error -> Objects.equals(error.getMessage(), DISMISSED));
      assertThat(server.initializeCount.get()).isEqualTo(1);
    } finally {
      release.countDown();
    }
  }

  @Test
  public void syncToolsetClosedDuringCall_callFailsWithoutNewSession() throws Exception {
    CountDownLatch callArrived = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, signalingThenStalling(callArrived, release))) {
      McpToolset toolset =
          McpToolset.builder()
              .mcpSessionManager(new McpSessionManager(server.params(Duration.ofSeconds(10))))
              .objectMapper(objectMapper)
              .build();
      BaseTool tool = toolset.getTools(mock(ReadonlyContext.class)).blockingFirst();

      TestObserver<Map<String, Object>> observer =
          tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
              .subscribeOn(Schedulers.io())
              .test();
      assertThat(callArrived.await(10, SECONDS)).isTrue();
      toolset.close();

      observer
          .awaitDone(30, SECONDS)
          .assertError(error -> Objects.equals(error.getMessage(), DISMISSED));
      assertThat(server.initializeCount.get()).isEqualTo(1);
    } finally {
      release.countDown();
    }
  }

  @Test
  public void asyncToolsetSessionLost_siblingToolUsesTheReplacement() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      AtomicInteger created = new AtomicInteger();
      List<BaseTool> tools =
          twoToolsOf(
              McpAsyncToolset.builder()
                  .mcpSessionManager(managerFor(server.params(CALL_TIMEOUT), created))
                  .objectMapper(objectMapper)
                  .build());

      assertThat(call(tools.get(0))).isEqualTo(textOutput("ok"));
      assertThat(call(tools.get(1))).isEqualTo(textOutput("ok"));

      // The sibling calls on the first tool's replacement, not on the session the SDK set up again.
      List<String> callSessionIds = server.callSessionIds();
      assertThat(callSessionIds).hasSize(3);
      assertThat(callSessionIds.get(2)).isEqualTo(callSessionIds.get(1));
      assertThat(created.get()).isEqualTo(2);
    }
  }

  @Test
  public void syncToolsetSessionLost_siblingToolUsesTheReplacement() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      AtomicInteger created = new AtomicInteger();
      List<BaseTool> tools =
          twoToolsOf(
              McpToolset.builder()
                  .mcpSessionManager(managerFor(server.params(CALL_TIMEOUT), created))
                  .objectMapper(objectMapper)
                  .build());

      assertThat(call(tools.get(0))).isEqualTo(textOutput("ok"));
      assertThat(call(tools.get(1))).isEqualTo(textOutput("ok"));

      List<String> callSessionIds = server.callSessionIds();
      assertThat(callSessionIds).hasSize(3);
      assertThat(callSessionIds.get(2)).isEqualTo(callSessionIds.get(1));
      assertThat(created.get()).isEqualTo(2);
    }
  }

  @Test
  public void asyncToolsetReinitializeRejected_siblingNeverCallsWithoutSessionId()
      throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      List<BaseTool> tools =
          twoToolsOf(
              McpAsyncToolset.builder()
                  .mcpSessionManager(managerFor(server.params(CALL_TIMEOUT), new AtomicInteger()))
                  .objectMapper(objectMapper)
                  .build());
      server.rejectInitialize.set(true);

      Throwable error = errorOf(tools.get(0));
      // Both the SDK's own re-initialization of the session and the replacement were rejected.
      awaitUntil(() -> server.rejectedInitializeCount.get() >= 2);
      server.rejectInitialize.set(false);
      Map<String, Object> result = call(tools.get(1));

      assertThat(error).isInstanceOf(McpToolException.class);
      assertThat(error).hasCauseThat().hasMessageThat().contains("Client failed to initialize");
      assertThat(result).isEqualTo(textOutput("ok"));
      // The sibling never calls on the session whose own re-initialization was rejected.
      assertThat(server.callSessionIds()).hasSize(2);
      assertThat(server.callSessionIds()).doesNotContain(null);
    }
  }

  @Test
  public void syncToolsetReinitializeRejected_siblingNeverCallsWithoutSessionId() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      List<BaseTool> tools =
          twoToolsOf(
              McpToolset.builder()
                  .mcpSessionManager(managerFor(server.params(CALL_TIMEOUT), new AtomicInteger()))
                  .objectMapper(objectMapper)
                  .build());
      server.rejectInitialize.set(true);

      Throwable error = errorOf(tools.get(0));
      awaitUntil(() -> server.rejectedInitializeCount.get() >= 2);
      server.rejectInitialize.set(false);
      Map<String, Object> result = call(tools.get(1));

      assertThat(error).isInstanceOf(McpToolException.class);
      assertThat(error).hasCauseThat().hasMessageThat().contains("Client failed to initialize");
      assertThat(result).isEqualTo(textOutput("ok"));
      assertThat(server.callSessionIds()).hasSize(2);
      assertThat(server.callSessionIds()).doesNotContain(null);
    }
  }

  @Test
  public void sseServerRestart_asyncToolFailsOnceThenUsesNewClient() throws Exception {
    try (TestSseServer server = TestSseServer.start(objectMapper)) {
      McpSessionManager manager = new McpSessionManager(server.params());
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);
      assertThat(call(tool)).isEqualTo(textOutput("sse-1"));

      server.restart();

      // The server refuses the ping too, but the call may have run, so only the next call moves on.
      Throwable error = errorOf(tool);
      McpAsyncClient afterFailure = tool.getMcpSession();
      assertThat(call(tool)).isEqualTo(textOutput("sse-2"));
      assertThat(error).hasMessageThat().contains("404");
      assertThat(afterFailure).isSameInstanceAs(session);
      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
    }
  }

  @Test
  public void sseServerRestart_syncToolFailsOnceThenUsesNewClient() throws Exception {
    try (TestSseServer server = TestSseServer.start(objectMapper)) {
      McpSessionManager manager = new McpSessionManager(server.params());
      McpSyncClient session = closeLater(manager.createSession());
      McpTool tool = new McpTool(ECHO, session, manager, objectMapper);
      assertThat(call(tool)).isEqualTo(textOutput("sse-1"));

      server.restart();

      Throwable error = errorOf(tool);
      assertThat(call(tool)).isEqualTo(textOutput("sse-2"));
      assertThat(error).hasMessageThat().contains("404");
      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
    }
  }

  @Test
  public void sseServerRestart_readOnlyToolRetriesTheCallOnNewClient() throws Exception {
    try (TestSseServer server = TestSseServer.start(objectMapper)) {
      McpSessionManager manager = new McpSessionManager(server.params());
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(READ_ONLY_ECHO, session, manager, objectMapper);
      assertThat(call(tool)).isEqualTo(textOutput("sse-1"));

      server.restart();

      assertThat(call(tool)).isEqualTo(textOutput("sse-2"));
      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(session);
    }
  }

  @Test
  public void stdioServerExit_unannotatedToolFailsOnceThenUsesNewProcess() throws Exception {
    Path pids = tmp.newFile().toPath();
    McpSessionManager manager = stdioManager(pids);
    McpAsyncClient session = initializedAsyncClient(manager);
    McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);
    String firstPid = Files.readAllLines(pids, UTF_8).get(0);
    assertThat(call(tool)).isEqualTo(textOutput("pid-" + firstPid));
    kill(firstPid);

    Throwable error = errorOf(tool);
    McpAsyncClient afterFailure = tool.getMcpSession();
    Map<String, Object> result = call(tool);

    // The SDK drops requests to an exited process, so the server looks hung.
    assertThat(error).isInstanceOf(TimeoutException.class);
    assertThat(afterFailure).isSameInstanceAs(session);
    List<String> started = Files.readAllLines(pids, UTF_8);
    assertThat(started).hasSize(2);
    assertThat(result).isEqualTo(textOutput("pid-" + started.get(1)));
  }

  @Test
  public void stdioServerExit_readOnlyToolRetriesTheCallOnNewProcess() throws Exception {
    Path pids = tmp.newFile().toPath();
    McpSessionManager manager = stdioManager(pids);
    McpAsyncClient session = initializedAsyncClient(manager);
    McpAsyncTool tool = new McpAsyncTool(READ_ONLY_ECHO, session, manager, objectMapper);
    String firstPid = Files.readAllLines(pids, UTF_8).get(0);
    assertThat(call(tool)).isEqualTo(textOutput("pid-" + firstPid));
    kill(firstPid);

    Map<String, Object> result = call(tool);

    List<String> started = Files.readAllLines(pids, UTF_8);
    assertThat(started).hasSize(2);
    assertThat(result).isEqualTo(textOutput("pid-" + started.get(1)));
    assertThat(tool.getMcpSession()).isNotSameInstanceAs(session);
  }

  @Test
  public void stdioClientClosedDuringConcurrentCalls_retriesTakeTurnsOnOneNewProcess()
      throws Exception {
    Path pids = tmp.newFile().toPath();
    McpSessionManager manager = stdioManager(pids, /* stallFirstProcessCalls= */ true);
    McpAsyncClient session = initializedAsyncClient(manager);
    McpAsyncTool tool = new McpAsyncTool(ECHO, session, manager, objectMapper);
    List<TestObserver<Map<String, Object>>> calls = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      calls.add(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test());
    }

    session.close();

    for (TestObserver<Map<String, Object>> call : calls) {
      call.awaitDone(30, SECONDS).assertComplete().assertNoErrors();
    }
    List<String> started = Files.readAllLines(pids, UTF_8);
    assertThat(started).hasSize(2);
    // The SDK's stdio transport fails concurrent sends, so this also checks the retries take turns.
    for (TestObserver<Map<String, Object>> call : calls) {
      assertThat(call.values()).containsExactly(textOutput("pid-" + started.get(1)));
    }
  }

  @Test
  public void stdioClientClosedDuringConcurrentSyncCalls_retriesTakeTurnsOnOneNewProcess()
      throws Exception {
    for (int round = 0; round < 3; round++) {
      Path pids = tmp.newFile().toPath();
      McpSessionManager manager = stdioManager(pids, /* stallFirstProcessCalls= */ true);
      McpSyncClient session = manager.createSession();
      McpTool tool = new McpTool(ECHO, session, manager, objectMapper);
      Path stalled = Path.of(pids + FakeMcpServer.STALLED_CALLS_SUFFIX);
      List<TestObserver<Map<String, Object>>> calls = new ArrayList<>();
      for (int i = 1; i <= 16; i++) {
        // Sends one call at a time, so only the retries can send concurrently.
        calls.add(callOnIo(tool).test());
        int sent = i;
        awaitUntil(() -> Files.exists(stalled) && Files.readAllLines(stalled).size() >= sent);
      }

      session.close();

      for (TestObserver<Map<String, Object>> call : calls) {
        call.awaitDone(60, SECONDS).assertComplete().assertNoErrors();
      }
      List<String> started = Files.readAllLines(pids, UTF_8);
      assertThat(started).hasSize(2);
      for (TestObserver<Map<String, Object>> call : calls) {
        assertThat(call.values()).containsExactly(textOutput("pid-" + started.get(1)));
      }
    }
  }

  @Test
  public void stdioServerExit_syncToolFailsOnceThenUsesNewProcess() throws Exception {
    Path pids = tmp.newFile().toPath();
    McpSessionManager manager = stdioManager(pids);
    McpSyncClient session = manager.createSession();
    McpTool tool = new McpTool(ECHO, session, manager, objectMapper);
    String firstPid = Files.readAllLines(pids, UTF_8).get(0);
    assertThat(call(tool)).isEqualTo(textOutput("pid-" + firstPid));
    kill(firstPid);

    Throwable error = errorOf(tool);
    Map<String, Object> result = call(tool);

    assertThat(error).hasCauseThat().isInstanceOf(TimeoutException.class);
    List<String> started = Files.readAllLines(pids, UTF_8);
    assertThat(started).hasSize(2);
    assertThat(result).isEqualTo(textOutput("pid-" + started.get(1)));
  }

  @Test
  public void streamableHttp404_closesOldClientWithoutWaitingForToolsetClose() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      McpSessionManager manager = new McpSessionManager(server.params(CALL_TIMEOUT));
      McpAsyncClient oldSession = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(ECHO, oldSession, manager, objectMapper);

      assertThat(call(tool)).isEqualTo(textOutput("ok"));

      assertThat(closeLater(tool.getMcpSession())).isNotSameInstanceAs(oldSession);
      // Old client's transport is closed on replacement without waiting for toolset.close().
      awaitUntil(() -> {
        try {
          oldSession.ping().block(Duration.ofSeconds(5));
          return false;
        } catch (RuntimeException e) {
          return Throwables.getCausalChain(e).stream()
              .anyMatch(McpTransportSessionClosedException.class::isInstance);
        }
      });
    }
  }

  @Test
  public void sse403_asyncToolPropagatesWithoutPingOrNewClient() throws Exception {
    try (TestSseServer server = TestSseServer.start(objectMapper)) {
      McpSessionManager manager = new McpSessionManager(server.params());
      McpAsyncClient session = initializedAsyncClient(manager);
      McpAsyncTool tool = new McpAsyncTool(READ_ONLY_ECHO, session, manager, objectMapper);
      assertThat(call(tool)).isEqualTo(textOutput("sse-1"));

      server.messageStatusOverride.set(403);

      Throwable error = errorOf(tool);

      assertThat(error).hasMessageThat().contains("403");
      assertThat(tool.getMcpSession()).isSameInstanceAs(session);
      assertThat(server.pingCount.get()).isEqualTo(0);
      assertThat(server.sessions.get()).isEqualTo(1);
    }
  }

  @Test
  public void stdioSlowToolOnSequentialServer_readOnlyToolRetriesOnNewProcessAndClosesOld()
      throws Exception {
    Path pids = tmp.newFile().toPath();
    McpSessionManager manager = stdioManager(pids, FakeMcpServer.SLOW_FIRST_PROCESS_CALLS);
    McpAsyncClient session = initializedAsyncClient(manager);
    McpAsyncTool tool =
        new McpAsyncTool(
            READ_ONLY_ECHO,
            new McpSessionHolder<>(session),
            manager,
            objectMapper,
            /* callToolResultMapper= */ null,
            Duration.ofSeconds(1));
    String firstPid = Files.readAllLines(pids, UTF_8).get(0);

    // Sequential stdio misses the ping while busy, so read-only moves on and closes it.
    Map<String, Object> result = call(tool);

    List<String> started = Files.readAllLines(pids, UTF_8);
    assertThat(started).hasSize(2);
    assertThat(result).isEqualTo(textOutput("pid-" + started.get(1)));
    assertThat(tool.getMcpSession()).isNotSameInstanceAs(session);
    awaitProcessExit(firstPid);
  }

  @Test
  public void stdioSlowToolOnSequentialServer_unannotatedToolFailsOnceThenMovesAndClosesOld()
      throws Exception {
    Path pids = tmp.newFile().toPath();
    McpSessionManager manager = stdioManager(pids, FakeMcpServer.SLOW_FIRST_PROCESS_CALLS);
    McpAsyncClient session = initializedAsyncClient(manager);
    McpAsyncTool tool =
        new McpAsyncTool(
            ECHO,
            new McpSessionHolder<>(session),
            manager,
            objectMapper,
            /* callToolResultMapper= */ null,
            Duration.ofSeconds(1));
    String firstPid = Files.readAllLines(pids, UTF_8).get(0);

    Throwable error = errorOf(tool);
    Map<String, Object> result = call(tool);

    assertThat(error).isInstanceOf(TimeoutException.class);
    List<String> started = Files.readAllLines(pids, UTF_8);
    assertThat(started).hasSize(2);
    assertThat(result).isEqualTo(textOutput("pid-" + started.get(1)));
    awaitProcessExit(firstPid);
  }

  // Session recovery depends on this SDK behavior.
  @Test
  public void sdkContract_sessionNotFoundResetsInitialization() throws Exception {
    try (TestMcpHttpServer server =
        TestMcpHttpServer.start(objectMapper, rejecting("sess-1", 404))) {
      McpAsyncClient client =
          initializedAsyncClient(new McpSessionManager(server.params(CALL_TIMEOUT)));
      InitializeResult before = client.getCurrentInitializationResult();
      AtomicReference<InitializeResult> afterError = new AtomicReference<>(before);

      client
          .callTool(new CallToolRequest("echo", ImmutableMap.of(), /* meta= */ null))
          .doOnError(error -> afterError.set(client.getCurrentInitializationResult()))
          .onErrorResume(error -> Mono.empty())
          .block(Duration.ofSeconds(10));

      assertThat(before).isNotNull();
      assertThat(afterError.get()).isNotSameInstanceAs(before);
    }
  }

  // Session recovery depends on this SDK behavior.
  @Test
  public void sdkContract_closeResetsInitialization() throws Exception {
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, sessionId -> 200)) {
      McpAsyncClient client =
          initializedAsyncClient(new McpSessionManager(server.params(CALL_TIMEOUT)));

      client.close();

      assertThat(client.getCurrentInitializationResult()).isNull();
    }
  }

  // Session recovery depends on this SDK behavior.
  @Test
  public void sdkContract_failedInitializeLeavesNoInitialization() throws Exception {
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, sessionId -> 200)) {
      server.rejectInitialize.set(true);
      McpAsyncClient client =
          closeLater(new McpSessionManager(server.params(CALL_TIMEOUT)).createAsyncSession());

      client.initialize().onErrorResume(error -> Mono.empty()).block(Duration.ofSeconds(10));

      assertThat(client.getCurrentInitializationResult()).isNull();
      client.close();
    }
  }

  // Session recovery depends on this SDK behavior.
  @Test
  public void sdkContract_pingOnInitializedSessionDoesNotReinitialize() throws Exception {
    try (TestMcpHttpServer server = TestMcpHttpServer.start(objectMapper, sessionId -> 200)) {
      McpAsyncClient client =
          initializedAsyncClient(new McpSessionManager(server.params(CALL_TIMEOUT)));
      InitializeResult before = client.getCurrentInitializationResult();

      client.ping().block(Duration.ofSeconds(10));

      assertThat(client.getCurrentInitializationResult()).isSameInstanceAs(before);
      assertThat(server.initializeCount.get()).isEqualTo(1);
      assertThat(server.pingCount.get()).isEqualTo(1);
    }
  }

  private McpAsyncClient initializedAsyncClient(McpSessionManager manager) {
    McpAsyncClient client = closeLater(manager.createAsyncSession());
    client.initialize().block(Duration.ofSeconds(30));
    return client;
  }

  @CanIgnoreReturnValue
  private McpAsyncClient closeLater(McpAsyncClient client) {
    closers.add(client::close);
    return client;
  }

  @CanIgnoreReturnValue
  private McpSyncClient closeLater(McpSyncClient client) {
    closers.add(client::close);
    return client;
  }

  /** Returns a manager that counts the clients it creates and closes them after the test. */
  private McpSessionManager managerFor(Object params, AtomicInteger created) {
    return new McpSessionManager(params) {
      @Override
      public McpAsyncClient createAsyncSession() {
        created.incrementAndGet();
        return closeLater(super.createAsyncSession());
      }

      @Override
      public McpSyncClient createSession() {
        created.incrementAndGet();
        return closeLater(super.createSession());
      }
    };
  }

  private static List<BaseTool> twoToolsOf(BaseToolset toolset) {
    List<BaseTool> tools = toolset.getTools(mock(ReadonlyContext.class)).toList().blockingGet();
    assertThat(tools).hasSize(2);
    return tools;
  }

  private static void awaitUntil(Callable<Boolean> condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.call()) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      Thread.sleep(10);
    }
  }

  private static void awaitProcessExit(String pid) throws Exception {
    ProcessHandle process = ProcessHandle.of(Long.parseLong(pid)).orElse(null);
    if (process != null) {
      process.onExit().get(10, SECONDS);
    }
  }

  /** Builds stdio clients with a short request timeout, like an app's own manager could. */
  private McpSessionManager stdioManager(Path pidFile) {
    return stdioManager(pidFile, /* serverMode= */ null);
  }

  private McpSessionManager stdioManager(Path pidFile, boolean stallFirstProcessCalls) {
    return stdioManager(
        pidFile, stallFirstProcessCalls ? FakeMcpServer.STALL_FIRST_PROCESS_CALLS : null);
  }

  private McpSessionManager stdioManager(Path pidFile, @Nullable String serverMode) {
    List<String> args =
        new ArrayList<>(
            ImmutableList.of(
                "-Xmx64m",
                "-XX:TieredStopAtLevel=1",
                "-cp",
                StandardSystemProperty.JAVA_CLASS_PATH.value(),
                FakeMcpServer.class.getName(),
                pidFile.toString()));
    if (serverMode != null) {
      args.add(serverMode);
    }
    ServerParameters params =
        ServerParameters.builder(ProcessHandle.current().info().command().orElseThrow())
            .args(args)
            .build();
    return new McpSessionManager(params) {
      @Override
      public McpAsyncClient createAsyncSession() {
        return closeLater(
            McpClient.async(new StdioClientTransport(params, McpJsonDefaults.getMapper()))
                .requestTimeout(STDIO_REQUEST_TIMEOUT)
                .initializationTimeout(Duration.ofSeconds(30))
                .build());
      }

      @Override
      public McpSyncClient createSession() {
        McpSyncClient client =
            closeLater(
                McpClient.sync(new StdioClientTransport(params, McpJsonDefaults.getMapper()))
                    .requestTimeout(STDIO_REQUEST_TIMEOUT)
                    .initializationTimeout(Duration.ofSeconds(30))
                    .build());
        client.initialize();
        return client;
      }
    };
  }

  private static void kill(String pid) throws Exception {
    ProcessHandle process = ProcessHandle.of(Long.parseLong(pid)).orElseThrow();
    process.destroyForcibly();
    process.onExit().get(10, SECONDS);
  }

  private static Map<String, Object> call(BaseTool tool) {
    return tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .timeout(60, SECONDS)
        .blockingGet();
  }

  private static Single<Map<String, Object>> callOnIo(BaseTool tool) {
    return tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).subscribeOn(Schedulers.io());
  }

  private static Throwable errorOf(BaseTool tool) {
    AtomicReference<Throwable> error = new AtomicReference<>();
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(60, SECONDS)
        .assertError(e -> {
          error.set(e);
          return true;
        });
    return error.get();
  }

  private static ImmutableMap<String, Object> textOutput(String text) {
    return ImmutableMap.of("text_output", ImmutableList.of(ImmutableMap.of("text", text)));
  }

  private static CallHandler rejecting(String sessionId, int status) {
    return callSessionId -> sessionId.equals(callSessionId) ? status : 200;
  }

  private static CallHandler stallingUntil(CountDownLatch release) {
    return sessionId -> {
      release.await(30, SECONDS);
      return 500;
    };
  }

  private static CallHandler signalingThenStalling(
      CountDownLatch callArrived, CountDownLatch release) {
    return sessionId -> {
      callArrived.countDown();
      release.await(30, SECONDS);
      return 500;
    };
  }

  /** Picks the HTTP status for a tools/call; 200 answers it. */
  @FunctionalInterface
  private interface CallHandler {
    int status(String sessionId) throws Exception;
  }

  /** A Streamable HTTP server on loopback that names its sessions sess-1, sess-2, and so on. */
  private static final class TestMcpHttpServer implements AutoCloseable {
    final AtomicInteger initializeCount = new AtomicInteger();
    final AtomicInteger pingCount = new AtomicInteger();
    final AtomicBoolean rejectInitialize = new AtomicBoolean();
    final AtomicInteger rejectedInitializeCount = new AtomicInteger();
    // Answers every POST with 503, as a server behind a failing proxy would.
    final AtomicBoolean unavailable = new AtomicBoolean();
    private final List<String> callSessionIds = Collections.synchronizedList(new ArrayList<>());
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpServer server;
    private final ObjectMapper objectMapper;
    private final CallHandler callHandler;

    static TestMcpHttpServer start(ObjectMapper objectMapper, CallHandler callHandler)
        throws IOException {
      HttpServer server =
          HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      return new TestMcpHttpServer(objectMapper, server, callHandler);
    }

    private TestMcpHttpServer(
        ObjectMapper objectMapper, HttpServer server, CallHandler callHandler) {
      this.objectMapper = objectMapper;
      this.server = server;
      this.callHandler = callHandler;
      server.setExecutor(executor);
      server.createContext("/mcp", this::handle);
      server.start();
    }

    StreamableHttpServerParameters params(Duration readTimeout) {
      return StreamableHttpServerParameters.builder()
          .url(baseUrl(server) + "/mcp")
          .timeout(Duration.ofSeconds(10))
          .readTimeout(readTimeout)
          .build();
    }

    List<String> callSessionIds() {
      synchronized (callSessionIds) {
        return new ArrayList<>(callSessionIds);
      }
    }

    private void handle(HttpExchange exchange) throws IOException {
      try (exchange) {
        switch (exchange.getRequestMethod()) {
          case "POST" -> handlePost(exchange);
          case "DELETE" -> exchange.sendResponseHeaders(200, -1);
          default -> exchange.sendResponseHeaders(405, -1);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (Exception e) {
        throw new IOException(e);
      }
    }

    private void handlePost(HttpExchange exchange) throws Exception {
      JsonNode request = objectMapper.readTree(exchange.getRequestBody().readAllBytes());
      String sessionId = exchange.getRequestHeaders().getFirst("mcp-session-id");
      if (unavailable.get()) {
        if (request.path("method").asText().equals("tools/call")) {
          callSessionIds.add(sessionId);
        }
        exchange.sendResponseHeaders(503, -1);
        return;
      }
      switch (request.path("method").asText()) {
        case "initialize" -> {
          if (rejectInitialize.get()) {
            rejectedInitializeCount.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            return;
          }
          exchange
              .getResponseHeaders()
              .add("mcp-session-id", "sess-" + initializeCount.incrementAndGet());
        }
        case "ping" -> pingCount.incrementAndGet();
        case "tools/call" -> {
          callSessionIds.add(sessionId);
          int status = callHandler.status(sessionId);
          if (status != 200) {
            exchange.sendResponseHeaders(status, -1);
            return;
          }
        }
        default -> {}
      }
      ImmutableMap<String, Object> response = FakeMcpServer.answer(request, "ok");
      if (response == null) {
        exchange.sendResponseHeaders(202, -1);
        return;
      }
      byte[] body = objectMapper.writeValueAsBytes(response);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
    }

    @Override
    public void close() {
      server.stop(0);
      executor.shutdownNow();
    }
  }

  /** A legacy SSE server on loopback whose {@link #restart} forgets every session. */
  private static final class TestSseServer implements AutoCloseable {
    final AtomicInteger sessions = new AtomicInteger();
    final AtomicInteger pingCount = new AtomicInteger();
    final AtomicInteger messageStatusOverride = new AtomicInteger();
    private final Map<String, SseStream> streams = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpServer server;
    private final ObjectMapper objectMapper;

    static TestSseServer start(ObjectMapper objectMapper) throws IOException {
      HttpServer server =
          HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      return new TestSseServer(objectMapper, server);
    }

    private TestSseServer(ObjectMapper objectMapper, HttpServer server) {
      this.objectMapper = objectMapper;
      this.server = server;
      server.setExecutor(executor);
      server.createContext("/sse", this::openStream);
      server.createContext("/message", this::handleMessage);
      server.start();
    }

    SseServerParameters params() {
      return SseServerParameters.builder()
          .url(baseUrl(server))
          .timeout(Duration.ofSeconds(10))
          .sseReadTimeout(Duration.ofSeconds(10))
          .build();
    }

    /** Ends every stream and rejects the old sessions, as a restarted server would. */
    void restart() {
      streams.values().forEach(SseStream::end);
      streams.clear();
    }

    private void openStream(HttpExchange exchange) throws IOException {
      String sessionId = "sse-" + sessions.incrementAndGet();
      SseStream stream = new SseStream(exchange);
      exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
      exchange.sendResponseHeaders(200, 0);
      streams.put(sessionId, stream);
      stream.send("endpoint", "/message?sessionId=" + sessionId);
      stream.awaitEnd();
    }

    private void handleMessage(HttpExchange exchange) throws IOException {
      try (exchange) {
        String sessionId = exchange.getRequestURI().getQuery().replace("sessionId=", "");
        SseStream stream = streams.get(sessionId);
        if (stream == null) {
          byte[] body = "Session not found".getBytes(UTF_8);
          exchange.sendResponseHeaders(404, body.length);
          exchange.getResponseBody().write(body);
          return;
        }
        JsonNode request = objectMapper.readTree(exchange.getRequestBody().readAllBytes());
        if (request.path("method").asText().equals("ping")) {
          pingCount.incrementAndGet();
        }
        int statusOverride = messageStatusOverride.get();
        if (statusOverride != 0) {
          byte[] body = "Forbidden".getBytes(UTF_8);
          exchange.sendResponseHeaders(statusOverride, body.length);
          exchange.getResponseBody().write(body);
          return;
        }
        exchange.sendResponseHeaders(202, -1);
        ImmutableMap<String, Object> response = FakeMcpServer.answer(request, sessionId);
        if (response != null) {
          stream.send("message", objectMapper.writeValueAsString(response));
        }
      }
    }

    @Override
    public void close() {
      restart();
      server.stop(0);
      executor.shutdownNow();
    }
  }

  /** An open SSE response. */
  private static final class SseStream {
    private final HttpExchange exchange;
    private final CountDownLatch ended = new CountDownLatch(1);

    SseStream(HttpExchange exchange) {
      this.exchange = exchange;
    }

    synchronized void send(String event, String data) throws IOException {
      OutputStream body = exchange.getResponseBody();
      body.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(UTF_8));
      body.flush();
    }

    void awaitEnd() {
      try {
        ended.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        exchange.close();
      }
    }

    void end() {
      ended.countDown();
    }
  }

  private static String baseUrl(HttpServer server) {
    String host = server.getAddress().getAddress().getHostAddress();
    if (host.contains(":")) {
      host = "[" + host + "]";
    }
    return "http://" + host + ":" + server.getAddress().getPort();
  }

  /** The MCP answers of every fake server here, and a stdio server that runs in its own process. */
  static final class FakeMcpServer {
    static final String STALL_FIRST_PROCESS_CALLS = "--stall-first-process-calls";
    static final String SLOW_FIRST_PROCESS_CALLS = "--slow-first-process-calls";
    static final String STALLED_CALLS_SUFFIX = ".stalled";

    /** Returns the JSON-RPC response to {@code request}, or null for a notification. */
    static @Nullable ImmutableMap<String, Object> answer(JsonNode request, String toolText) {
      JsonNode id = request.get("id");
      if (id == null) {
        return null;
      }
      Object result =
          switch (request.path("method").asText()) {
            case "initialize" ->
                ImmutableMap.of(
                    "protocolVersion",
                    request.path("params").path("protocolVersion").asText(),
                    "capabilities",
                    ImmutableMap.of("tools", ImmutableMap.of()),
                    "serverInfo",
                    ImmutableMap.of("name", "fake", "version", "1.0"));
            case "tools/list" ->
                ImmutableMap.of(
                    "tools",
                    ImmutableList.of(
                        ImmutableMap.of(
                            "name", "echo", "inputSchema", ImmutableMap.of("type", "object")),
                        ImmutableMap.of(
                            "name", "echo2", "inputSchema", ImmutableMap.of("type", "object"))));
            case "tools/call" ->
                ImmutableMap.of(
                    "content", ImmutableList.of(ImmutableMap.of("type", "text", "text", toolText)));
            default -> ImmutableMap.of();
          };
      return ImmutableMap.of("jsonrpc", "2.0", "id", id, "result", result);
    }

    /**
     * Serves stdio after appending its pid to the file {@code args[0]}; calls return the pid. With
     * {@link #STALL_FIRST_PROCESS_CALLS}, the first process never answers a tool call, and notes
     * each one in a file next to {@code args[0]}.
     */
    public static void main(String[] args) throws Exception {
      Path pidFile = Path.of(args[0]);
      boolean firstProcess = Files.size(pidFile) == 0;
      boolean stallCalls =
          firstProcess && args.length > 1 && args[1].equals(STALL_FIRST_PROCESS_CALLS);
      boolean slowCalls =
          firstProcess && args.length > 1 && args[1].equals(SLOW_FIRST_PROCESS_CALLS);
      String pid = Long.toString(ProcessHandle.current().pid());
      Files.writeString(pidFile, pid + "\n", UTF_8, StandardOpenOption.APPEND);
      ObjectMapper mapper = new ObjectMapper();
      BufferedReader in = new BufferedReader(new InputStreamReader(System.in, UTF_8));
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        JsonNode request = mapper.readTree(line);
        if (stallCalls && request.path("method").asText().equals("tools/call")) {
          Files.writeString(
              Path.of(args[0] + STALLED_CALLS_SUFFIX),
              "call\n",
              UTF_8,
              StandardOpenOption.CREATE,
              StandardOpenOption.APPEND);
          continue;
        }
        if (slowCalls && request.path("method").asText().equals("tools/call")) {
          // Blocks the single request loop so subsequent pings cannot be answered in time.
          Thread.sleep(60_000);
        }
        ImmutableMap<String, Object> response = answer(request, "pid-" + pid);
        if (response != null) {
          System.out.println(mapper.writeValueAsString(response));
          System.out.flush();
        }
      }
    }

    private FakeMcpServer() {}
  }
}
