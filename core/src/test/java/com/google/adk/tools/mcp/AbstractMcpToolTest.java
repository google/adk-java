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

import static com.google.adk.testing.TestUtils.createEvent;
import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.agents.InvocationContext;
import com.google.adk.events.Event;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.models.LlmResponse;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.Part;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.spec.McpTransportException;
import io.modelcontextprotocol.spec.McpTransportSessionClosedException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

@RunWith(JUnit4.class)
public final class AbstractMcpToolTest {

  private static final McpSchema.Tool MY_TOOL =
      McpSchema.Tool.builder("my_tool", ImmutableMap.of("type", "object")).build();

  private static final McpSchema.Tool NULLABLE_TOOL =
      McpSchema.Tool.builder(
              "set_value",
              ImmutableMap.of(
                  "type",
                  "object",
                  "properties",
                  ImmutableMap.of(
                      "value", ImmutableMap.of("type", ImmutableList.of("string", "null")))))
          .build();

  private static final CallToolResult TEXT_AND_IMAGE_RESULT =
      CallToolResult.builder(
              ImmutableList.of(
                  TextContent.builder("{\"count\": 2}").build(),
                  ImageContent.builder("aW1hZ2U=", "image/png").build()))
          .structuredContent(ImmutableMap.of("count", 2))
          .build();

  private static final CallToolResultMapper THROWING_MAPPER =
      (mcpTool, callResult) -> {
        throw new IllegalStateException("mapper failed");
      };

  private static final McpSchema.InitializeResult INITIALIZE_RESULT =
      McpSchema.InitializeResult.builder(
              "2025-06-18",
              McpSchema.ServerCapabilities.builder().build(),
              McpSchema.Implementation.builder("server", "1.0").build())
          .build();
  // Keeps the tests that wait out a missed ping fast.
  private static final Duration FAST_PROBE = Duration.ofMillis(50);

  private ObjectMapper objectMapper;

  @Before
  public void setUp() {
    objectMapper = new ObjectMapper();
  }

  @Test
  public void testWrapCallResult_success() {
    CallToolResult result =
        CallToolResult.builder()
            .content(ImmutableList.of(TextContent.builder("success").build()))
            .isError(false)
            .build();

    Map<String, Object> map = AbstractMcpTool.wrapCallResult(objectMapper, "my_tool", result);

    assertThat(map).containsKey("text_output");
    List<?> content = (List<?>) map.get("text_output");
    assertThat(content).hasSize(1);

    Map<?, ?> contentItem = (Map<?, ?>) content.get(0);
    assertThat(contentItem).containsEntry("text", "success");
  }

  @Test
  public void instantiateWithToolBuilder_nullDescription_succeeds() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpSchema.Tool schemaTool =
        McpSchema.Tool.builder("realTool", ImmutableMap.of("type", "object")).build();

    McpTool tool = new McpTool(schemaTool, sessionMock, managerMock, objectMapper);

    assertEquals("", tool.description());
    assertEquals("realTool", tool.name());
  }

  @Test
  public void mcpToolRunAsync_sendsNameAndArgumentsWithoutMeta() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any()))
        .thenReturn(
            CallToolResult.builder(ImmutableList.of(TextContent.builder("ok").build())).build());
    McpSchema.Tool schemaTool =
        McpSchema.Tool.builder("my_tool", ImmutableMap.of("type", "object")).build();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpTool tool = new McpTool(schemaTool, sessionMock, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("query", "shoes"), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsKey("text_output");
    ArgumentCaptor<CallToolRequest> request = ArgumentCaptor.forClass(CallToolRequest.class);
    verify(sessionMock).callTool(request.capture());
    assertThat(request.getValue().name()).isEqualTo("my_tool");
    assertThat(request.getValue().arguments()).containsExactly("query", "shoes");
    assertThat(request.getValue().meta()).isNull();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_sendsNameAndArgumentsWithoutMeta() {
    McpAsyncClient sessionMock = mock(McpAsyncClient.class);
    when(sessionMock.callTool(any()))
        .thenReturn(
            Mono.just(
                CallToolResult.builder(ImmutableList.of(TextContent.builder("ok").build()))
                    .build()));
    McpSchema.Tool schemaTool =
        McpSchema.Tool.builder("my_tool", ImmutableMap.of("type", "object")).build();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool = new McpAsyncTool(schemaTool, sessionMock, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of("query", "shoes"), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsKey("text_output");
    ArgumentCaptor<CallToolRequest> request = ArgumentCaptor.forClass(CallToolRequest.class);
    verify(sessionMock).callTool(request.capture());
    assertThat(request.getValue().name()).isEqualTo("my_tool");
    assertThat(request.getValue().arguments()).containsExactly("query", "shoes");
    assertThat(request.getValue().meta()).isNull();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpToolRunAsync_withoutMapper_returnsOnlyTextOutput() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpTool tool = new McpTool(MY_TOOL, sessionMock, mock(McpSessionManager.class), objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result)
        .containsExactly("text_output", ImmutableList.of(ImmutableMap.of("count", 2)));
  }

  @Test
  public void mcpAsyncToolRunAsync_withoutMapper_returnsOnlyTextOutput() {
    McpAsyncClient sessionMock = mock(McpAsyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    McpAsyncTool tool =
        new McpAsyncTool(MY_TOOL, sessionMock, mock(McpSessionManager.class), objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result)
        .containsExactly("text_output", ImmutableList.of(ImmutableMap.of("count", 2)));
  }

  @Test
  public void mcpToolRunAsync_withCallToolResultMapper_returnsMapperResponseForRawResult() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    List<CallToolResult> mappedResults = new ArrayList<>();
    McpTool tool =
        new McpTool(
            MY_TOOL,
            sessionMock,
            mock(McpSessionManager.class),
            objectMapper,
            recordingMapper(mappedResults));

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result)
        .containsExactly(
            "tool", "my_tool", "structured", ImmutableMap.of("count", 2), "contentItems", 2);
    assertThat(mappedResults).hasSize(1);
    assertThat(mappedResults.get(0)).isSameInstanceAs(TEXT_AND_IMAGE_RESULT);
  }

  @Test
  public void mcpAsyncToolRunAsync_withCallToolResultMapper_returnsMapperResponseForRawResult() {
    McpAsyncClient sessionMock = mock(McpAsyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    List<CallToolResult> mappedResults = new ArrayList<>();
    McpAsyncTool tool =
        new McpAsyncTool(
            MY_TOOL,
            sessionMock,
            mock(McpSessionManager.class),
            objectMapper,
            recordingMapper(mappedResults));

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result)
        .containsExactly(
            "tool", "my_tool", "structured", ImmutableMap.of("count", 2), "contentItems", 2);
    assertThat(mappedResults).hasSize(1);
    assertThat(mappedResults.get(0)).isSameInstanceAs(TEXT_AND_IMAGE_RESULT);
  }

  @Test
  public void mcpToolRunAsync_withCallToolResultMapper_mapsErrorResults() {
    CallToolResult errorResult =
        CallToolResult.builder(ImmutableList.of(TextContent.builder("quota exceeded").build()))
            .isError(true)
            .build();
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(errorResult);
    McpTool tool =
        new McpTool(
            MY_TOOL,
            sessionMock,
            mock(McpSessionManager.class),
            objectMapper,
            (mcpTool, callResult) -> ImmutableMap.of("isError", callResult.isError()));

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsExactly("isError", true);
  }

  @Test
  public void mcpToolRunAsync_mapperThrows_failsWithoutCallingToolAgain() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpTool tool = new McpTool(MY_TOOL, sessionMock, managerMock, objectMapper, THROWING_MAPPER);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(IllegalStateException.class);

    verify(sessionMock).callTool(any());
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_mapperThrows_failsWithoutCallingToolAgain() {
    McpAsyncClient sessionMock = mock(McpAsyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(MY_TOOL, sessionMock, managerMock, objectMapper, THROWING_MAPPER);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(IllegalStateException.class);

    verify(sessionMock).callTool(any());
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpToolRunAsync_mapperBuildingOnTextOutput_keepsTextOutputAndAddsStructuredContent() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    CallToolResultMapper textOutput = CallToolResultMapper.textOutput(objectMapper);
    McpTool tool =
        new McpTool(
            MY_TOOL,
            sessionMock,
            mock(McpSessionManager.class),
            objectMapper,
            (mcpTool, callResult) ->
                ImmutableMap.<String, Object>builder()
                    .putAll(textOutput.map(mcpTool, callResult))
                    .put("structuredContent", callResult.structuredContent())
                    .buildOrThrow());

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result)
        .containsExactly(
            "text_output",
            ImmutableList.of(ImmutableMap.of("count", 2)),
            "structuredContent",
            ImmutableMap.of("count", 2));
  }

  @Test
  public void mcpToolRunAsync_withFullResultMapper_returnsWholeResult() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpTool tool =
        new McpTool(
            MY_TOOL,
            sessionMock,
            mock(McpSessionManager.class),
            objectMapper,
            CallToolResultMapper.fullResult());

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result)
        .containsExactly(
            "content",
            ImmutableList.of(
                ImmutableMap.of("type", "text", "text", "{\"count\": 2}"),
                ImmutableMap.of("type", "image", "data", "aW1hZ2U=", "mimeType", "image/png")),
            "isError",
            false,
            "structuredContent",
            ImmutableMap.of("count", 2));
  }

  @Test
  public void fullResultMapper_withAfterToolCallback_callbackReshapesWholeResult() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpTool tool =
        new McpTool(
            MY_TOOL,
            sessionMock,
            mock(McpSessionManager.class),
            objectMapper,
            CallToolResultMapper.fullResult());
    InvocationContext invocationContext =
        createInvocationContext(
            createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
                .afterToolCallbackSync(
                    (unusedInvocationContext,
                        unusedTool,
                        unusedArgs,
                        unusedToolContext,
                        response) -> {
                      Map<?, ?> result = (Map<?, ?>) response;
                      Object structured = result.get("structuredContent");
                      if (structured == null || Boolean.TRUE.equals(result.get("isError"))) {
                        return Optional.empty();
                      }
                      return Optional.of(ImmutableMap.of("result", structured));
                    })
                .build());
    Event event =
        createEvent("event").toBuilder()
            .content(
                Content.fromParts(
                    Part.builder()
                        .functionCall(
                            FunctionCall.builder()
                                .id("call_id")
                                .name("my_tool")
                                .args(ImmutableMap.of())
                                .build())
                        .build()))
            .build();

    Event functionResponseEvent =
        Functions.handleFunctionCalls(invocationContext, event, ImmutableMap.of("my_tool", tool))
            .blockingGet();

    assertThat(getOnlyElement(functionResponseEvent.functionResponses()).response())
        .hasValue(ImmutableMap.of("result", ImmutableMap.of("count", 2)));
  }

  @Test
  public void mcpToolRunAsync_mapperReturnsNull_failsWithMapperMessage() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpTool tool =
        new McpTool(
            MY_TOOL,
            sessionMock,
            mock(McpSessionManager.class),
            objectMapper,
            (mcpTool, callResult) -> null);

    NullPointerException exception =
        assertThrows(
            NullPointerException.class,
            () -> tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet());

    assertThat(exception).hasMessageThat().contains("CallToolResultMapper returned null");
    verify(sessionMock).callTool(any());
  }

  @Test
  public void mcpToolRunAsync_nullResult_returnsErrorWithoutCallingMapper() {
    McpSyncClient sessionMock = mock(McpSyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(null);
    McpTool tool =
        new McpTool(
            MY_TOOL, sessionMock, mock(McpSessionManager.class), objectMapper, THROWING_MAPPER);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsExactly("error", "MCP framework error: CallToolResult was null");
  }

  @Test
  public void mcpAsyncToolRunAsync_emptyResult_returnsErrorWithoutCallingMapper() {
    McpAsyncClient sessionMock = mock(McpAsyncClient.class);
    when(sessionMock.callTool(any())).thenReturn(Mono.empty());
    McpAsyncTool tool =
        new McpAsyncTool(
            MY_TOOL, sessionMock, mock(McpSessionManager.class), objectMapper, THROWING_MAPPER);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsExactly("error", "MCP framework error: CallToolResult was null");
  }

  @Test
  public void isSessionTerminatedError_recognizesServerSessionTerminationSignals() {
    assertThat(
            AbstractMcpTool.isSessionTerminatedError(
                new McpTransportSessionNotFoundException("sess-1")))
        .isTrue();
    assertThat(AbstractMcpTool.isSessionTerminatedError(sessionTerminatedMcpError(32600))).isTrue();
    assertThat(
            AbstractMcpTool.isSessionTerminatedError(
                new McpError(new JSONRPCError(32600, "any message", null))))
        .isTrue();
    assertThat(AbstractMcpTool.isSessionTerminatedError(sessionTerminatedMcpError(-32600)))
        .isTrue();
    assertThat(
            AbstractMcpTool.isSessionTerminatedError(
                new CompletionException(sessionTerminatedMcpError(-32600))))
        .isTrue();
    assertThat(
            AbstractMcpTool.isSessionTerminatedError(
                new RuntimeException(
                    "wrapper", new McpTransportSessionNotFoundException("sess-1"))))
        .isTrue();
  }

  @Test
  public void isSessionTerminatedError_rejectsNonSessionTerminationErrors() {
    assertThat(AbstractMcpTool.isSessionTerminatedError(null)).isFalse();
    assertThat(AbstractMcpTool.isSessionTerminatedError(new IllegalStateException("broken pipe")))
        .isFalse();
    assertThat(AbstractMcpTool.isSessionTerminatedError(new TimeoutException("deadline exceeded")))
        .isFalse();
    assertThat(AbstractMcpTool.isSessionTerminatedError(new McpTransportSessionClosedException()))
        .isFalse();
    assertThat(
            AbstractMcpTool.isSessionTerminatedError(
                new McpError(new JSONRPCError(-32600, "Unexpected content type", null))))
        .isFalse();
    assertThat(
            AbstractMcpTool.isSessionTerminatedError(
                new McpError(new JSONRPCError(-32603, "invalid arguments", null))))
        .isFalse();
    assertThat(AbstractMcpTool.isSessionTerminatedError(mock(McpError.class))).isFalse();

    RuntimeException withSuppressed = new RuntimeException("timeout");
    withSuppressed.addSuppressed(sessionTerminatedMcpError(32600));
    assertThat(AbstractMcpTool.isSessionTerminatedError(withSuppressed)).isFalse();

    // Cause cycle must terminate cleanly.
    Throwable[] cycle = new Throwable[2];
    cycle[0] =
        new RuntimeException("first") {
          @Override
          public synchronized Throwable getCause() {
            return cycle[1];
          }
        };
    cycle[1] =
        new RuntimeException("second") {
          @Override
          public synchronized Throwable getCause() {
            return cycle[0];
          }
        };
    assertThat(AbstractMcpTool.isSessionTerminatedError(cycle[0])).isFalse();
  }

  @Test
  public void mcpToolRunAsync_sessionTerminated_retriesOnceWithNewSessionAndMapsResult() {
    McpSyncClient failingSession = mock(McpSyncClient.class);
    when(failingSession.callTool(any())).thenThrow(sessionTerminatedMcpError(32600));
    McpSyncClient newSession = mock(McpSyncClient.class);
    when(newSession.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(newSession);
    List<CallToolResult> mappedResults = new ArrayList<>();
    McpTool tool =
        new McpTool(
            MY_TOOL, failingSession, managerMock, objectMapper, recordingMapper(mappedResults));

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsEntry("tool", "my_tool");
    assertThat(mappedResults).hasSize(1);
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(failingSession).callTool(any());
    verify(managerMock).createSession();
    verify(newSession).callTool(any());
  }

  @Test
  public void mcpToolRunAsync_sessionTerminatedTwice_propagatesSecondError() {
    McpSyncClient failingSession = mock(McpSyncClient.class);
    McpTransportSessionNotFoundException firstError =
        new McpTransportSessionNotFoundException("sess-1");
    when(failingSession.callTool(any())).thenThrow(firstError);
    McpSyncClient secondFailingSession = mock(McpSyncClient.class);
    McpError secondError = sessionTerminatedMcpError(-32600);
    when(secondFailingSession.callTool(any())).thenThrow(secondError);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(secondFailingSession);
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(secondError);

    assertThat(secondError.getSuppressed()).asList().containsExactly(firstError);
    verify(failingSession).callTool(any());
    verify(managerMock).createSession();
    verify(secondFailingSession).callTool(any());
  }

  @Test
  public void mcpToolRunAsync_reinitializeFails_attachesOriginalError() {
    McpSyncClient failingSession = mock(McpSyncClient.class);
    McpError originalError = sessionTerminatedMcpError(32600);
    when(failingSession.callTool(any())).thenThrow(originalError);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    IllegalStateException initFailure = new IllegalStateException("handshake failed");
    when(managerMock.createSession()).thenThrow(initFailure);
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);

    AtomicReference<Throwable> thrown = new AtomicReference<>();
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          thrown.set(error);
          return error instanceof McpToolException;
        });

    assertThat(thrown.get()).hasCauseThat().isSameInstanceAs(initFailure);
    assertThat(thrown.get().getSuppressed()).asList().containsExactly(originalError);
    assertThat(initFailure.getSuppressed()).isEmpty();
    assertThat(tool.getMcpSession()).isSameInstanceAs(failingSession);
  }

  @Test
  public void mcpToolRunAsync_reinitializeReturnsNull_propagatesNullPointerAndPreservesSession() {
    McpSyncClient failingSession = mock(McpSyncClient.class);
    McpError originalError = sessionTerminatedMcpError(32600);
    when(failingSession.callTool(any())).thenThrow(originalError);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(null);
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(error ->
            error instanceof McpToolException
                && error.getCause() instanceof NullPointerException
                && Objects.equals(
                    error.getCause().getMessage(), "McpSessionManager returned a null session")
                && Arrays.asList(error.getSuppressed()).contains(originalError));

    assertThat(tool.getMcpSession()).isSameInstanceAs(failingSession);
  }

  @Test
  public void mcpToolRunAsync_sessionWithoutInitializationFails_retriesOnNewSession() {
    // An unstubbed mock reports no initialization, like a closed client.
    McpSyncClient closedSession = mock(McpSyncClient.class);
    when(closedSession.callTool(any()))
        .thenThrow(new IllegalStateException("Client failed to initialize calling tool"));
    McpSyncClient newSession = mock(McpSyncClient.class);
    when(newSession.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(newSession);
    McpTool tool = new McpTool(MY_TOOL, closedSession, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(closedSession, never()).ping();
    verify(closedSession, timeout(5_000)).close();
  }

  @Test
  public void mcpToolRunAsync_failureOnLiveSession_propagatesWithoutRetrying() {
    McpSyncClient liveSession = liveSyncSession();
    IllegalStateException failure = new IllegalStateException("connection lost");
    when(liveSession.callTool(any())).thenThrow(failure);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpTool tool = new McpTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(failure);

    verify(liveSession).callTool(any());
    verify(liveSession).ping();
    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void mcpToolRunAsync_serverAnswersWithJsonRpcError_propagatesWithoutPingOrRetry() {
    McpSyncClient liveSession = liveSyncSession();
    McpError toolError = new McpError(new JSONRPCError(-32603, "internal error", null));
    when(liveSession.callTool(any())).thenThrow(toolError);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpTool tool = new McpTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(toolError);

    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpToolRunAsync_interruptedCall_propagatesWithoutPingOrRetry() {
    McpSyncClient liveSession = liveSyncSession();
    RuntimeException interrupted = new RuntimeException(new InterruptedException());
    when(liveSession.callTool(any())).thenThrow(interrupted);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpTool tool = new McpTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(interrupted);

    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpToolRunAsync_pingRefusedAfterFailure_failsThenReplacesSessionForNextCall() {
    McpSyncClient liveSession = liveSyncSession();
    IllegalStateException failure = new IllegalStateException("HTTP 404");
    when(liveSession.callTool(any())).thenThrow(failure);
    when(liveSession.ping()).thenThrow(new IllegalStateException("HTTP 404"));
    McpSyncClient newSession = mock(McpSyncClient.class);
    when(newSession.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(newSession);
    McpTool tool = new McpTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(failure);
    verifyNoSessionCreated(managerMock);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(liveSession).callTool(any());
  }

  @Test
  public void mcpToolRunAsync_timeoutAndMissedPing_interruptsPingAndReplacesSessionForNextCall()
      throws Exception {
    McpSyncClient hungSession = liveSyncSession();
    RuntimeException timeout = new RuntimeException(new TimeoutException("deadline exceeded"));
    when(hungSession.callTool(any())).thenThrow(timeout);
    CountDownLatch pingInterrupted = new CountDownLatch(1);
    when(hungSession.ping()).thenAnswer(blockUntilInterrupted(pingInterrupted));
    McpSyncClient newSession = mock(McpSyncClient.class);
    when(newSession.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(newSession);
    McpTool tool = fastProbeTool(MY_TOOL, hungSession, managerMock);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(timeout);
    assertThat(pingInterrupted.await(5, SECONDS)).isTrue();
    verifyNoSessionCreated(managerMock);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(hungSession).callTool(any());
    verify(hungSession, timeout(5_000)).close();
  }

  @Test
  public void mcpToolRunAsync_idempotentToolTimesOutAndMissesPing_retriesOnNewSession() {
    McpSyncClient hungSession = liveSyncSession();
    when(hungSession.callTool(any()))
        .thenThrow(new RuntimeException(new TimeoutException("deadline exceeded")));
    when(hungSession.ping()).thenAnswer(blockUntilInterrupted(new CountDownLatch(1)));
    McpSyncClient newSession = mock(McpSyncClient.class);
    when(newSession.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(newSession);
    McpTool tool =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().idempotentHint(true).build()),
            hungSession,
            managerMock);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
  }

  @Test
  public void mcpToolRunAsync_newSessionFailsWithSameError_doesNotSuppressErrorInItself() {
    McpSyncClient session = mock(McpSyncClient.class);
    RuntimeException refusal = new RuntimeException(new IOException("refused"));
    when(session.callTool(any())).thenThrow(refusal);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(session);
    McpTool tool = new McpTool(MY_TOOL, session, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(refusal);

    assertThat(refusal.getSuppressed()).isEmpty();
    verify(managerMock).createSession();
    verify(session, times(2)).callTool(any());
    verify(session, never()).close();
  }

  @Test
  public void mcpToolRunAsync_concurrentSessionLoss_sharesOneReplacement() {
    CountDownLatch bothCalling = new CountDownLatch(2);
    McpSyncClient failingSession = mock(McpSyncClient.class);
    when(failingSession.callTool(any()))
        .thenAnswer(invocation -> {
          bothCalling.countDown();
          checkState(bothCalling.await(5, SECONDS));
          throw sessionTerminatedMcpError(32600);
        });
    McpSyncClient replacement = mock(McpSyncClient.class);
    when(replacement.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(replacement);
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);

    ImmutableList<Map<String, Object>> results =
        Single.zip(runOnIo(tool), runOnIo(tool), ImmutableList::of)
            .timeout(10, SECONDS)
            .blockingGet();

    assertThat(results).hasSize(2);
    assertThat(tool.getMcpSession()).isSameInstanceAs(replacement);
    verify(managerMock).createSession();
    verify(replacement, times(2)).callTool(any());
    verify(replacement, never()).close();
  }

  @Test
  public void mcpToolRunAsync_sessionAlreadyReplacedBeforeError_reusesReplacementSession()
      throws Exception {
    CountDownLatch bothCalling = new CountDownLatch(2);
    CountDownLatch firstRetried = new CountDownLatch(1);
    CountDownLatch releaseSecondError = new CountDownLatch(1);
    AtomicInteger failCalls = new AtomicInteger();
    McpSyncClient failingSession = mock(McpSyncClient.class);
    when(failingSession.callTool(any()))
        .thenAnswer(inv -> {
          int call = failCalls.incrementAndGet();
          bothCalling.countDown();
          checkState(bothCalling.await(5, SECONDS));
          if (call == 2) {
            checkState(releaseSecondError.await(5, SECONDS));
          }
          throw sessionTerminatedMcpError(32600);
        });
    McpSyncClient replacementSession = mock(McpSyncClient.class);
    when(replacementSession.callTool(any()))
        .thenAnswer(inv -> {
          firstRetried.countDown();
          return TEXT_AND_IMAGE_RESULT;
        });
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(replacementSession);
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Map<String, Object>> first =
          pool.submit(
              () -> tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet());
      Future<Map<String, Object>> second =
          pool.submit(
              () -> tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet());
      assertThat(firstRetried.await(5, SECONDS)).isTrue();
      releaseSecondError.countDown();
      assertThat(first.get(5, SECONDS)).containsKey("text_output");
      assertThat(second.get(5, SECONDS)).containsKey("text_output");
    } finally {
      releaseSecondError.countDown();
      pool.shutdownNow();
    }

    assertThat(tool.getMcpSession()).isSameInstanceAs(replacementSession);
    verify(failingSession, times(2)).callTool(any());
    verify(managerMock).createSession();
  }

  @Test
  public void mcpAsyncToolRunAsync_sessionTerminated_retriesOnceWithNewSessionAndMapsResult() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(-32600)));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    List<CallToolResult> mappedResults = new ArrayList<>();
    McpAsyncTool tool =
        new McpAsyncTool(
            MY_TOOL, failingSession, managerMock, objectMapper, recordingMapper(mappedResults));

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result).containsEntry("tool", "my_tool");
    assertThat(mappedResults).hasSize(1);
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(failingSession).callTool(any());
    verify(managerMock).createAsyncSession();
    verify(newSession).callTool(any());
    verify(newSession, never()).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_sessionTerminatedWithEmptyInitialize_retriesOnce() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any()))
        .thenReturn(Mono.error(new McpTransportSessionNotFoundException("sess-1")));
    McpAsyncClient newSession = mock(McpAsyncClient.class);
    when(newSession.initialize()).thenReturn(Mono.empty());
    when(newSession.callTool(any())).thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(result)
        .containsExactly("text_output", ImmutableList.of(ImmutableMap.of("count", 2)));
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(managerMock).createAsyncSession();
  }

  @Test
  public void mcpAsyncToolRunAsync_sessionTerminatedTwice_propagatesSecondError() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient secondFailingSession = mock(McpAsyncClient.class);
    when(secondFailingSession.initialize()).thenReturn(Mono.empty());
    McpError secondError = sessionTerminatedMcpError(-32600);
    when(secondFailingSession.callTool(any())).thenReturn(Mono.error(secondError));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(secondFailingSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(secondError);

    verify(failingSession).callTool(any());
    verify(managerMock).createAsyncSession();
    verify(secondFailingSession).callTool(any());
  }

  @Test
  public void mcpAsyncToolRunAsync_initializationResetDuringCall_retriesOnNewSession() {
    McpAsyncClient session = mock(McpAsyncClient.class);
    when(session.getCurrentInitializationResult())
        .thenReturn(INITIALIZE_RESULT, (McpSchema.InitializeResult) null);
    when(session.callTool(any()))
        .thenReturn(Mono.error(new RuntimeException("MCP session with server terminated")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, session, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(session, never()).ping();
  }

  @Test
  public void mcpAsyncToolRunAsync_sessionReinitializedDuringCall_retriesOnNewSession() {
    McpSchema.InitializeResult reinitialized =
        McpSchema.InitializeResult.builder(
                INITIALIZE_RESULT.protocolVersion(),
                INITIALIZE_RESULT.capabilities(),
                INITIALIZE_RESULT.serverInfo())
            .build();
    McpAsyncClient session = mock(McpAsyncClient.class);
    when(session.getCurrentInitializationResult()).thenReturn(INITIALIZE_RESULT, reinitialized);
    when(session.callTool(any()))
        .thenReturn(Mono.error(new RuntimeException("MCP session with server terminated")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, session, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    // Only identity tells a new initialization from the old one.
    assertThat(reinitialized).isEqualTo(INITIALIZE_RESULT);
    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(session, never()).ping();
  }

  @Test
  public void mcpAsyncToolRunAsync_timeoutOnLiveSession_propagatesWithoutRetrying() {
    McpAsyncClient liveSession = liveAsyncSession();
    TimeoutException timeout = new TimeoutException("deadline exceeded");
    when(liveSession.callTool(any())).thenReturn(Mono.error(timeout));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(timeout);

    verify(liveSession).callTool(any());
    verify(liveSession).ping();
    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_serverAnswersWithJsonRpcError_propagatesWithoutPingOrRetry() {
    McpAsyncClient liveSession = liveAsyncSession();
    McpError toolError = new McpError(new JSONRPCError(-32602, "invalid params", null));
    when(liveSession.callTool(any())).thenReturn(Mono.error(toolError));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(toolError);

    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_pingAnsweredWithError_propagatesWithoutRetrying() {
    McpAsyncClient liveSession = liveAsyncSession();
    IllegalStateException failure = new IllegalStateException("broken pipe");
    when(liveSession.callTool(any())).thenReturn(Mono.error(failure));
    when(liveSession.ping())
        .thenReturn(Mono.error(new McpError(new JSONRPCError(-32601, "no ping", null))));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(failure);

    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_pingNotStubbed_treatsServerAsAliveLikeMcpTool() {
    McpAsyncClient session = mock(McpAsyncClient.class);
    when(session.getCurrentInitializationResult()).thenReturn(INITIALIZE_RESULT);
    IllegalStateException failure = new IllegalStateException("broken pipe");
    when(session.callTool(any())).thenReturn(Mono.error(failure));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, session, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(failure);

    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_pingRefusedAfterFailure_failsThenReplacesSessionForNextCall() {
    McpAsyncClient liveSession = liveAsyncSession();
    IllegalStateException failure = new IllegalStateException("HTTP 404");
    when(liveSession.callTool(any())).thenReturn(Mono.error(failure));
    when(liveSession.ping()).thenReturn(Mono.error(new IllegalStateException("HTTP 404")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(failure);
    verifyNoSessionCreated(managerMock);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(liveSession).callTool(any());
  }

  @Test
  public void mcpAsyncToolRunAsync_readOnlyToolPingRefused_retriesOnNewSession() {
    McpAsyncClient liveSession = liveAsyncSession();
    when(liveSession.callTool(any()))
        .thenReturn(Mono.error(new IllegalStateException("connection reset")));
    when(liveSession.ping()).thenReturn(Mono.error(new IllegalStateException("refused")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
  }

  @Test
  public void mcpAsyncToolRunAsync_timeoutAndMissedPing_failsThenReplacesSessionForNextCall() {
    McpAsyncClient hungSession = liveAsyncSession();
    TimeoutException timeout = new TimeoutException("deadline exceeded");
    when(hungSession.callTool(any())).thenReturn(Mono.error(timeout));
    when(hungSession.ping()).thenReturn(Mono.never());
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool = fastProbeTool(MY_TOOL, hungSession, managerMock);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(timeout);
    assertThat(tool.getMcpSession()).isSameInstanceAs(hungSession);
    verifyNoSessionCreated(managerMock);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(hungSession).callTool(any());
    verify(hungSession, timeout(5_000)).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_readOnlyToolTimesOutAndMissesPing_retriesOnNewSession() {
    McpAsyncClient hungSession = liveAsyncSession();
    when(hungSession.callTool(any()))
        .thenReturn(Mono.error(new TimeoutException("deadline exceeded")));
    when(hungSession.ping()).thenReturn(Mono.never());
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            hungSession,
            managerMock);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
  }

  @Test
  public void mcpAsyncToolRunAsync_toolsetClosed_propagatesWithoutNewSession() {
    // An unstubbed mock reports no initialization, like a client its toolset closed.
    McpAsyncClient closedSession = mock(McpAsyncClient.class);
    RuntimeException dismissal = new RuntimeException("MCP session with server terminated");
    when(closedSession.callTool(any())).thenReturn(Mono.error(dismissal));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(closedSession);
    var unused = holder.close();
    McpAsyncTool tool = fastProbeTool(MY_TOOL, holder, managerMock);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(dismissal);

    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_toolsetClosedDuringPing_propagatesWithoutNewSession() {
    McpAsyncClient liveSession = liveAsyncSession();
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(liveSession);
    IllegalStateException failure = new IllegalStateException("connection reset");
    when(liveSession.callTool(any())).thenReturn(Mono.error(failure));
    when(liveSession.ping())
        .thenAnswer(invocation -> {
          var unused = holder.close();
          return Mono.error(new IllegalStateException("refused"));
        });
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            holder,
            managerMock);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(failure);

    assertThat(failure.getSuppressed()).isEmpty();
    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void
      mcpAsyncToolRunAsync_toolsetClosedDuringReplacement_closesReplacementWithoutUsingIt() {
    McpError original = sessionTerminatedMcpError(32600);
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(original));
    McpAsyncClient replacement = mock(McpAsyncClient.class);
    Sinks.One<McpSchema.InitializeResult> initialized = Sinks.one();
    when(replacement.initialize()).thenReturn(initialized.asMono());
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(replacement);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(failingSession);
    McpAsyncTool tool = fastProbeTool(MY_TOOL, holder, managerMock);

    var call = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    verify(replacement, timeout(5_000)).initialize();
    // The toolset closes what it holds; the replacement is not installed, so it is not among them.
    assertThat(holder.close()).containsExactly(failingSession);
    initialized.tryEmitValue(INITIALIZE_RESULT);

    call.awaitDone(5, SECONDS).assertError(original);
    assertThat(tool.getMcpSession()).isSameInstanceAs(failingSession);
    verify(replacement, timeout(5_000)).close();
    verify(replacement, never()).callTool(any());
    verify(failingSession, never()).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_toolsSharingSession_shareItsReplacement() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(failingSession);
    McpAsyncTool first = fastProbeTool(MY_TOOL, holder, managerMock);
    McpAsyncTool sibling = fastProbeTool(NULLABLE_TOOL, holder, managerMock);

    assertThat(
            first
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");
    Map<String, Object> result =
        sibling
            .runAsync(ImmutableMap.of(), mock(ToolContext.class))
            .timeout(5, SECONDS)
            .blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(sibling.getMcpSession()).isSameInstanceAs(newSession);
    verify(managerMock).createAsyncSession();
    verify(failingSession).callTool(any());
    verify(newSession, times(2)).callTool(any());
  }

  @Test
  public void mcpAsyncToolRunAsync_authorizationError_propagatesWithoutPingOrNewSession() {
    McpAsyncClient liveSession = liveAsyncSession();
    McpHttpClientTransportAuthorizationException unauthorized =
        new McpHttpClientTransportAuthorizationException("unauthorized", null, null);
    when(liveSession.callTool(any())).thenReturn(Mono.error(unauthorized));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(unauthorized);
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(unauthorized);

    verify(liveSession, times(2)).callTool(any());
    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpToolRunAsync_authorizationError_propagatesWithoutPingOrNewSession() {
    McpSyncClient liveSession = liveSyncSession();
    McpHttpClientTransportAuthorizationException forbidden =
        new McpHttpClientTransportAuthorizationException("forbidden", null, null);
    when(liveSession.callTool(any())).thenThrow(forbidden);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpTool tool = new McpTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(forbidden);

    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_pingEndsSession_failsThenReplacesSessionForNextCall() {
    McpAsyncClient liveSession = liveAsyncSession();
    IllegalStateException failure = new IllegalStateException("connection reset");
    when(liveSession.callTool(any())).thenReturn(Mono.error(failure));
    when(liveSession.ping()).thenReturn(Mono.error(sessionTerminatedMcpError(-32600)));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, liveSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(failure);
    verifyNoSessionCreated(managerMock);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
  }

  @Test
  public void mcpToolRunAsync_readOnlyToolPingEndsSession_retriesOnNewSession() {
    McpSyncClient liveSession = liveSyncSession();
    when(liveSession.callTool(any())).thenThrow(new IllegalStateException("connection reset"));
    when(liveSession.ping()).thenThrow(sessionTerminatedMcpError(32600));
    McpSyncClient newSession = mock(McpSyncClient.class);
    when(newSession.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(newSession);
    McpTool tool =
        new McpTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
  }

  @Test
  public void mcpAsyncToolRunAsync_sdkInitializesAgainBeforeRecovery_stillRetriesOnNewSession() {
    Thread caller = Thread.currentThread();
    McpAsyncClient session = mock(McpAsyncClient.class);
    // The SDK sets the session up again right after rejecting the call, so later reads see it.
    when(session.getCurrentInitializationResult())
        .thenAnswer(invocation -> Thread.currentThread() == caller ? null : INITIALIZE_RESULT);
    when(session.callTool(any()))
        .thenReturn(Mono.error(new RuntimeException("MCP session with server terminated")));
    when(session.ping()).thenReturn(Mono.<Object>just(ImmutableMap.of()));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, session, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(session, never()).ping();
  }

  @Test
  public void mcpAsyncToolRunAsync_sharedReplacementFails_callersDoNotShareSuppressedErrors() {
    McpError original = sessionTerminatedMcpError(32600);
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(original));
    McpAsyncClient brokenNewSession = mock(McpAsyncClient.class);
    Sinks.One<McpSchema.InitializeResult> initialized = Sinks.one();
    when(brokenNewSession.initialize()).thenReturn(initialized.asMono());
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(brokenNewSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    var retryingCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    verify(brokenNewSession, timeout(5_000)).initialize();
    // This call finds the session failed, so it waits for the same replacement.
    var waitingCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    IllegalStateException initFailure = new IllegalStateException("handshake failed");
    initialized.tryEmitError(initFailure);

    AtomicReference<Throwable> retryingError = new AtomicReference<>();
    retryingCall
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          retryingError.set(error);
          return error instanceof McpToolException;
        });
    assertThat(retryingError.get()).hasCauseThat().isSameInstanceAs(initFailure);
    assertThat(retryingError.get().getSuppressed()).asList().containsExactly(original);
    AtomicReference<Throwable> waitingError = new AtomicReference<>();
    waitingCall
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          waitingError.set(error);
          return error instanceof McpToolException;
        });
    assertThat(waitingError.get()).hasCauseThat().isSameInstanceAs(initFailure);
    assertThat(waitingError.get().getSuppressed()).isEmpty();
    assertThat(initFailure.getSuppressed()).isEmpty();
    verify(managerMock).createAsyncSession();
  }

  @Test
  public void mcpAsyncToolRunAsync_replacementSetUpBySomeoneElse_keepsItOpen() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient sharedClient = mock(McpAsyncClient.class);
    IllegalStateException initFailure = new IllegalStateException("handshake failed");
    when(sharedClient.initialize()).thenReturn(Mono.error(initFailure));
    // Another user of the manager's shared client already initialized it.
    when(sharedClient.isInitialized()).thenReturn(true);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(sharedClient);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    Throwable thrown = awaitError(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)));
    assertThat(thrown).isInstanceOf(McpToolException.class);
    assertThat(thrown).hasCauseThat().isSameInstanceAs(initFailure);

    verify(sharedClient, never()).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_cancelledCall_propagatesWithoutPingOrRetry() {
    McpAsyncClient liveSession = liveAsyncSession();
    CancellationException cancelled = new CancellationException("cancelled");
    when(liveSession.callTool(any())).thenReturn(Mono.error(cancelled));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(cancelled);

    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpToolRunAsync_starterDisposedDuringReplacement_waitingCallerStillGetsIt()
      throws Exception {
    McpSyncClient failingSession = mock(McpSyncClient.class);
    when(failingSession.callTool(any())).thenThrow(sessionTerminatedMcpError(32600));
    McpSyncClient replacement = mock(McpSyncClient.class);
    when(replacement.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    CountDownLatch creating = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession())
        .thenAnswer(invocation -> {
          creating.countDown();
          try {
            checkState(release.await(5, SECONDS));
          } catch (InterruptedException e) {
            interrupted.set(true);
            throw e;
          }
          return replacement;
        });
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);

    var starter = runOnIo(tool).test();
    assertThat(creating.await(5, SECONDS)).isTrue();
    var waiter = runOnIo(tool).test();
    starter.dispose();
    release.countDown();

    waiter.awaitDone(5, SECONDS).assertValue(result -> result.containsKey("text_output"));
    assertThat(interrupted.get()).isFalse();
    assertThat(tool.getMcpSession()).isSameInstanceAs(replacement);
    verify(managerMock).createSession();
  }

  @Test
  public void mcpToolRunAsync_callersWaitingForReplacement_callItOneAtATime() {
    int callers = 4;
    CountDownLatch allCalling = new CountDownLatch(callers);
    McpSyncClient failingSession = mock(McpSyncClient.class);
    when(failingSession.callTool(any()))
        .thenAnswer(invocation -> {
          allCalling.countDown();
          checkState(allCalling.await(5, SECONDS));
          throw sessionTerminatedMcpError(32600);
        });
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger maxInFlight = new AtomicInteger();
    McpSyncClient replacement = mock(McpSyncClient.class);
    when(replacement.callTool(any()))
        .thenAnswer(invocation -> {
          maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
          Thread.sleep(50);
          inFlight.decrementAndGet();
          return TEXT_AND_IMAGE_RESULT;
        });
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.isStdio()).thenReturn(true);
    when(managerMock.createSession()).thenReturn(replacement);
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);

    List<Map<String, Object>> results =
        Flowable.range(0, callers)
            .flatMapSingle(unused -> runOnIo(tool))
            .toList()
            .timeout(10, SECONDS)
            .blockingGet();

    assertThat(results).hasSize(callers);
    // The SDK's stdio transport rejects concurrent sends, so these calls take turns.
    assertThat(maxInFlight.get()).isEqualTo(1);
    verify(managerMock).createSession();
  }

  @Test
  public void mcpAsyncToolRunAsync_reinitializeFails_closesNewClientAndAttachesOriginalError() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    McpError originalError = sessionTerminatedMcpError(32600);
    when(failingSession.callTool(any())).thenReturn(Mono.error(originalError));
    McpAsyncClient brokenNewSession = mock(McpAsyncClient.class);
    IllegalStateException initFailure = new IllegalStateException("handshake failed");
    when(brokenNewSession.initialize()).thenReturn(Mono.error(initFailure));
    doThrow(new RuntimeException("close failed")).when(brokenNewSession).close();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(brokenNewSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    AtomicReference<Throwable> thrown = new AtomicReference<>();
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          thrown.set(error);
          return error instanceof McpToolException;
        });

    assertThat(thrown.get()).hasCauseThat().isSameInstanceAs(initFailure);
    assertThat(thrown.get().getSuppressed()).asList().containsExactly(originalError);
    assertThat(initFailure.getSuppressed()).isEmpty();
    assertThat(tool.getMcpSession()).isSameInstanceAs(failingSession);
    // A failed close() can skip the transport, so it is tried once more.
    verify(brokenNewSession, timeout(5_000).times(2)).close();
    verify(failingSession, never()).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_reinitializeThrowsSynchronously_closesNewClient() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient brokenNewSession = mock(McpAsyncClient.class);
    IllegalStateException syncInitFailure = new IllegalStateException("sync init error");
    when(brokenNewSession.initialize()).thenThrow(syncInitFailure);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(brokenNewSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    Throwable thrown = awaitError(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)));
    assertThat(thrown).isInstanceOf(McpToolException.class);
    assertThat(thrown).hasCauseThat().isSameInstanceAs(syncInitFailure);

    assertThat(tool.getMcpSession()).isSameInstanceAs(failingSession);
    verify(brokenNewSession, timeout(5_000)).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_reinitializeFailsWithCompletionException_propagatesItsCause() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient brokenNewSession = mock(McpAsyncClient.class);
    IllegalStateException cause = new IllegalStateException("handshake failed");
    when(brokenNewSession.initialize()).thenReturn(Mono.error(new CompletionException(cause)));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(brokenNewSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    Throwable thrown = awaitError(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)));
    assertThat(thrown).isInstanceOf(McpToolException.class);
    assertThat(thrown).hasCauseThat().isSameInstanceAs(cause);
  }

  @Test
  public void mcpAsyncToolRunAsync_replacementFails_nextCallTriesNewReplacement() {
    McpError original = sessionTerminatedMcpError(32600);
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(original));
    McpAsyncClient brokenNewSession = mock(McpAsyncClient.class);
    IllegalStateException initFailure = new IllegalStateException("handshake failed");
    when(brokenNewSession.initialize()).thenReturn(Mono.error(initFailure));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(brokenNewSession, newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    Throwable thrown = awaitError(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)));
    assertThat(thrown).isInstanceOf(McpToolException.class);
    assertThat(thrown).hasCauseThat().isSameInstanceAs(initFailure);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    // The session that failed takes no further calls.
    verify(failingSession).callTool(any());
    verify(failingSession, timeout(5_000)).close();
    verify(managerMock, times(2)).createAsyncSession();
  }

  @Test
  public void mcpAsyncToolRunAsync_managerThrowsError_laterCallStillReplacesSession() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient newSession = workingAsyncSession();
    AssertionError managerBug = new AssertionError("manager bug");
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenThrow(managerBug).thenReturn(newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(managerBug);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
  }

  @Test
  public void mcpAsyncToolRunAsync_sessionThatThrowsEverywhere_retriesAndPropagatesStartFailure() {
    IllegalStateException outage = new IllegalStateException("unavailable");
    McpAsyncClient failingSession =
        mock(
            McpAsyncClient.class,
            invocation -> {
              throw outage;
            });
    RuntimeException refusal = new RuntimeException(new IOException("refused"));
    McpAsyncClient refusingSession =
        mock(
            McpAsyncClient.class,
            invocation -> {
              throw refusal;
            });
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(refusingSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    AtomicReference<Throwable> thrown = new AtomicReference<>();
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          thrown.set(error);
          return error instanceof McpToolException;
        });

    assertThat(thrown.get()).hasCauseThat().isSameInstanceAs(refusal);
    assertThat(thrown.get().getSuppressed()).asList().containsExactly(outage);
    assertThat(tool.getMcpSession()).isSameInstanceAs(failingSession);
  }

  @Test
  public void mcpAsyncToolRunAsync_managerReturnsFailedSession_retriesOnItWithoutClosingIt() {
    McpAsyncClient session = mock(McpAsyncClient.class);
    when(session.callTool(any()))
        .thenReturn(Mono.error(new McpTransportSessionNotFoundException("sess-1")))
        .thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    when(session.initialize()).thenReturn(Mono.just(INITIALIZE_RESULT));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(session);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, session, managerMock, objectMapper);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(session);
    verify(session, times(2)).callTool(any());
    verify(session, never()).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_concurrentSessionLoss_sharesOneReplacement() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any()))
        .thenReturn(Mono.error(new McpTransportSessionNotFoundException("sess-1")));
    McpAsyncClient replacement = mock(McpAsyncClient.class);
    Sinks.One<McpSchema.InitializeResult> initialized = Sinks.one();
    when(replacement.initialize()).thenReturn(initialized.asMono());
    when(replacement.callTool(any())).thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(replacement);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    var firstCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    var secondCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    verify(replacement, timeout(5_000)).initialize();
    initialized.tryEmitValue(INITIALIZE_RESULT);

    firstCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
    secondCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
    assertThat(tool.getMcpSession()).isSameInstanceAs(replacement);
    verify(managerMock).createAsyncSession();
    verify(replacement).initialize();
    verify(replacement, never()).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_callerDisposedDuringReplacement_nextCallUsesReplacement() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient replacement = mock(McpAsyncClient.class);
    Sinks.One<McpSchema.InitializeResult> initialized = Sinks.one();
    when(replacement.initialize()).thenReturn(initialized.asMono());
    when(replacement.callTool(any())).thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(replacement);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    var firstCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    verify(replacement, timeout(5_000)).initialize();
    firstCall.dispose();
    initialized.tryEmitValue(INITIALIZE_RESULT);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(replacement);
    verify(managerMock).createAsyncSession();
    verify(replacement, never()).close();
    verify(failingSession).callTool(any());
  }

  @Test
  public void mcpAsyncToolRunAsync_sessionAlreadyReplacedBeforeError_reusesReplacementSession() {
    Sinks.One<CallToolResult> firstCallSink = Sinks.one();
    Sinks.One<CallToolResult> secondCallSink = Sinks.one();
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any()))
        .thenReturn(firstCallSink.asMono())
        .thenReturn(secondCallSink.asMono());
    McpAsyncClient replacementSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(replacementSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    var firstCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    var secondCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();

    firstCallSink.tryEmitError(sessionTerminatedMcpError(32600));
    firstCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();

    secondCallSink.tryEmitError(sessionTerminatedMcpError(32600));
    secondCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();

    assertThat(tool.getMcpSession()).isSameInstanceAs(replacementSession);
    verify(failingSession, times(2)).callTool(any());
    verify(managerMock).createAsyncSession();
  }

  @Test
  public void mcpAsyncToolRunAsync_lateFailureAfterReplacementFailed_retriesOnAnotherSession() {
    Sinks.One<CallToolResult> slowCallSink = Sinks.one();
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any()))
        .thenReturn(slowCallSink.asMono())
        .thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient failedReplacement = mock(McpAsyncClient.class);
    when(failedReplacement.initialize()).thenReturn(Mono.just(INITIALIZE_RESULT));
    McpError replacementError = sessionTerminatedMcpError(-32600);
    when(failedReplacement.callTool(any())).thenReturn(Mono.error(replacementError));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(failedReplacement, newSession);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    var slowCall = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(replacementError);
    slowCallSink.tryEmitError(sessionTerminatedMcpError(32600));

    slowCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(failedReplacement).callTool(any());
  }

  @Test
  public void
      mcpAsyncToolRunAsync_reinitializeReturnsNull_propagatesNullPointerAndPreservesSession() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    McpError originalError = sessionTerminatedMcpError(32600);
    when(failingSession.callTool(any())).thenReturn(Mono.error(originalError));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(null);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(error ->
            error instanceof McpToolException
                && error.getCause() instanceof NullPointerException
                && Objects.equals(
                    error.getCause().getMessage(), "McpSessionManager returned a null session")
                && Arrays.asList(error.getSuppressed()).contains(originalError));

    assertThat(tool.getMcpSession()).isSameInstanceAs(failingSession);
  }

  @Test
  public void externalSubclassUpdatingMcpSessionField_seesUpdatedSession() {
    McpSessionManager managerMock = mock(McpSessionManager.class);
    ObjectMapper mapper = this.objectMapper;
    class CustomMcpTool extends AbstractMcpTool<String> {
      CustomMcpTool() {
        super(MY_TOOL, "initial", managerMock, mapper);
      }

      void swapSession(String next) {
        this.mcpSession = next;
      }

      @Override
      public Single<Map<String, Object>> runAsync(
          Map<String, Object> args, ToolContext toolContext) {
        return Single.just(ImmutableMap.of());
      }
    }
    CustomMcpTool tool = new CustomMcpTool();
    assertThat(tool.getMcpSession()).isEqualTo("initial");

    tool.swapSession("updated");

    assertThat(tool.getMcpSession()).isEqualTo("updated");
  }

  @Test
  public void mcpSessionHolder_replaceAfterMarkFailedAndClose_failsWithoutFactory() {
    McpSyncClient failedSession = mock(McpSyncClient.class);
    McpSessionHolder<McpSyncClient> holder = new McpSessionHolder<>(failedSession);
    holder.markFailed(failedSession);
    assertThat(holder.close()).containsExactly(failedSession);
    @SuppressWarnings("unchecked") // Mockito creates a raw SessionFactory mock.
    McpSessionHolder.SessionFactory<McpSyncClient> factory =
        mock(McpSessionHolder.SessionFactory.class);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpTool tool =
        new McpTool(
            MY_TOOL,
            holder,
            managerMock,
            objectMapper,
            /* callToolResultMapper= */ null,
            FAST_PROBE);

    holder
        .replace(factory, /* blocks= */ false)
        .test()
        .awaitDone(5, SECONDS)
        .assertError(IllegalStateException.class);
    holder
        .replace(factory, /* blocks= */ true)
        .test()
        .awaitDone(5, SECONDS)
        .assertError(IllegalStateException.class);
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(IllegalStateException.class);

    verifyNoInteractions(factory);
    verifyNoInteractions(managerMock);
    verifyNoInteractions(failedSession);
  }

  @Test
  public void mcpAsyncToolRunAsync_pingReturnsAuthorizationError_propagatesWithoutRetry() {
    McpAsyncClient liveSession = liveAsyncSession();
    TimeoutException timeout = new TimeoutException("deadline exceeded");
    when(liveSession.callTool(any())).thenReturn(Mono.error(timeout));
    when(liveSession.ping())
        .thenReturn(
            Mono.error(new McpHttpClientTransportAuthorizationException("401", null, null)));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(timeout);
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(timeout);

    verify(liveSession, times(2)).callTool(any());
    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_retryFailsWithToolMcpErrorOnNullInitClient_keepsFreshSession() {
    McpAsyncClient failingSession = mock(McpAsyncClient.class);
    when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient fresh = mock(McpAsyncClient.class);
    when(fresh.initialize()).thenReturn(Mono.just(INITIALIZE_RESULT));
    McpError toolError = new McpError(new JSONRPCError(-32602, "invalid params", null));
    when(fresh.callTool(any()))
        .thenReturn(Mono.error(toolError))
        .thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(fresh);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(toolError);
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(fresh);
    verify(managerMock).createAsyncSession();
    verify(fresh, times(2)).callTool(any());
  }

  @Test
  public void mcpToolRunAsync_scheduleDirectThrows_doesNotWedgeNextReplacement() {
    McpSyncClient failingSession = mock(McpSyncClient.class);
    McpError original = sessionTerminatedMcpError(32600);
    when(failingSession.callTool(any())).thenThrow(original);
    McpSyncClient replacement = mock(McpSyncClient.class);
    when(replacement.callTool(any())).thenReturn(TEXT_AND_IMAGE_RESULT);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession()).thenReturn(replacement);
    McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);
    AtomicBoolean rejectSchedule = new AtomicBoolean(true);
    var previousHandler = RxJavaPlugins.getScheduleHandler();
    RxJavaPlugins.setScheduleHandler(runnable -> {
      if (rejectSchedule.compareAndSet(true, false)) {
        throw new IllegalStateException("schedule rejected");
      }
      return previousHandler != null ? previousHandler.apply(runnable) : runnable;
    });
    try {
      tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
          .test()
          .awaitDone(5, SECONDS)
          .assertError(error ->
              error instanceof McpToolException
                  && error.getCause() instanceof IllegalStateException
                  && Objects.equals(error.getCause().getMessage(), "schedule rejected")
                  && Arrays.asList(error.getSuppressed()).equals(ImmutableList.of(original)));
    } finally {
      RxJavaPlugins.setScheduleHandler(previousHandler);
    }

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(replacement);
    verify(managerMock).createSession();
  }

  @Test
  public void mcpAsyncToolRunAsync_concurrentCallersSharingReplacement_isolateRxJavaContext()
      throws Exception {
    ThreadLocal<String> context = new ThreadLocal<>();
    Map<Object, String> seenContext = new ConcurrentHashMap<>();
    var previousHandler = RxJavaPlugins.getScheduleHandler();
    RxJavaPlugins.setScheduleHandler(runnable -> {
      String captured = context.get();
      if (captured == null) {
        return runnable;
      }
      return () -> {
        String prev = context.get();
        context.set(captured);
        try {
          runnable.run();
        } finally {
          if (prev == null) {
            context.remove();
          } else {
            context.set(prev);
          }
        }
      };
    });
    try {
      CountDownLatch initStarted = new CountDownLatch(1);
      CountDownLatch releaseInit = new CountDownLatch(1);
      McpAsyncClient failingSession = mock(McpAsyncClient.class);
      when(failingSession.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
      McpAsyncClient replacement = mock(McpAsyncClient.class);
      when(replacement.initialize())
          .thenReturn(
              Mono.fromCallable(() -> {
                initStarted.countDown();
                checkState(releaseInit.await(5, SECONDS));
                return INITIALIZE_RESULT;
              }));
      when(replacement.callTool(any()))
          .thenAnswer(inv -> {
            CallToolRequest req = inv.getArgument(0);
            seenContext.put(req.arguments().get("caller"), String.valueOf(context.get()));
            return Mono.just(TEXT_AND_IMAGE_RESULT);
          });
      McpSessionManager managerMock = mock(McpSessionManager.class);
      when(managerMock.createAsyncSession()).thenReturn(replacement);
      McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

      context.set("ALICE");
      var aliceCall =
          tool.runAsync(ImmutableMap.of("caller", "alice"), mock(ToolContext.class)).test();
      context.remove();
      assertThat(initStarted.await(5, SECONDS)).isTrue();
      context.set("BOB");
      var bobCall = tool.runAsync(ImmutableMap.of("caller", "bob"), mock(ToolContext.class)).test();
      context.remove();

      releaseInit.countDown();
      aliceCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
      bobCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();

      assertThat(seenContext).containsExactly("alice", "ALICE", "bob", "BOB");
    } finally {
      RxJavaPlugins.setScheduleHandler(previousHandler);
      context.remove();
    }
  }

  @Test
  public void mcpAsyncToolRunAsync_errorOnBackgroundThread_preservesCallerRxJavaContext()
      throws Exception {
    ThreadLocal<String> context = new ThreadLocal<>();
    var previousHandler = RxJavaPlugins.getScheduleHandler();
    RxJavaPlugins.setScheduleHandler(runnable -> {
      String captured = context.get();
      if (captured == null) {
        return runnable;
      }
      return () -> {
        String prev = context.get();
        context.set(captured);
        try {
          runnable.run();
        } finally {
          if (prev == null) {
            context.remove();
          } else {
            context.set(prev);
          }
        }
      };
    });
    ExecutorService sdkExecutor = Executors.newSingleThreadExecutor();
    try {
      AtomicReference<String> createContext = new AtomicReference<>();
      AtomicReference<String> initContext = new AtomicReference<>();
      AtomicReference<String> retryContext = new AtomicReference<>();
      AtomicReference<String> sdkContextAfterEmit = new AtomicReference<>();
      Sinks.One<CallToolResult> firstCall = Sinks.one();
      McpAsyncClient failingSession = mock(McpAsyncClient.class);
      when(failingSession.callTool(any())).thenReturn(firstCall.asMono());
      McpAsyncClient replacement = mock(McpAsyncClient.class);
      when(replacement.initialize())
          .thenReturn(
              Mono.fromCallable(() -> {
                initContext.set(context.get());
                return INITIALIZE_RESULT;
              }));
      when(replacement.callTool(any()))
          .thenReturn(
              Mono.fromCallable(() -> {
                retryContext.set(context.get());
                return TEXT_AND_IMAGE_RESULT;
              }));
      McpSessionManager managerMock = mock(McpSessionManager.class);
      when(managerMock.createAsyncSession())
          .thenAnswer(inv -> {
            createContext.set(context.get());
            return replacement;
          });
      McpAsyncTool tool = new McpAsyncTool(MY_TOOL, failingSession, managerMock, objectMapper);

      context.set("ALICE");
      var call = tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
      context.remove();

      Future<?> emit =
          sdkExecutor.submit(() -> {
            context.set("SDK_THREAD");
            try {
              var unused = firstCall.tryEmitError(sessionTerminatedMcpError(32600));
              sdkContextAfterEmit.set(context.get());
            } finally {
              context.remove();
            }
          });
      emit.get(5, SECONDS);

      call.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
      assertThat(createContext.get()).isEqualTo("ALICE");
      assertThat(initContext.get()).isEqualTo("ALICE");
      assertThat(retryContext.get()).isEqualTo("ALICE");
      assertThat(sdkContextAfterEmit.get()).isEqualTo("SDK_THREAD");
    } finally {
      sdkExecutor.shutdownNow();
      RxJavaPlugins.setScheduleHandler(previousHandler);
      context.remove();
    }
  }

  @Test
  public void mcpToolRunAsync_concurrentCallersSharingReplacement_isolateRxJavaContext()
      throws Exception {
    ThreadLocal<String> context = new ThreadLocal<>();
    Map<Object, String> seenContext = new ConcurrentHashMap<>();
    var previousHandler = RxJavaPlugins.getScheduleHandler();
    RxJavaPlugins.setScheduleHandler(runnable -> {
      String captured = context.get();
      if (captured == null) {
        return runnable;
      }
      return () -> {
        String prev = context.get();
        context.set(captured);
        try {
          runnable.run();
        } finally {
          if (prev == null) {
            context.remove();
          } else {
            context.set(prev);
          }
        }
      };
    });
    try {
      CountDownLatch creating = new CountDownLatch(1);
      CountDownLatch releaseCreate = new CountDownLatch(1);
      McpSyncClient failingSession = mock(McpSyncClient.class);
      when(failingSession.callTool(any())).thenThrow(sessionTerminatedMcpError(32600));
      McpSyncClient replacement = mock(McpSyncClient.class);
      when(replacement.callTool(any()))
          .thenAnswer(inv -> {
            CallToolRequest req = inv.getArgument(0);
            seenContext.put(req.arguments().get("caller"), String.valueOf(context.get()));
            return TEXT_AND_IMAGE_RESULT;
          });
      McpSessionManager managerMock = mock(McpSessionManager.class);
      when(managerMock.createSession())
          .thenAnswer(inv -> {
            creating.countDown();
            checkState(releaseCreate.await(5, SECONDS));
            return replacement;
          });
      McpTool tool = new McpTool(MY_TOOL, failingSession, managerMock, objectMapper);

      context.set("ALICE");
      var aliceCall =
          tool.runAsync(ImmutableMap.of("caller", "alice"), mock(ToolContext.class))
              .subscribeOn(Schedulers.io())
              .test();
      context.remove();
      assertThat(creating.await(5, SECONDS)).isTrue();
      CountDownLatch bobSubscribed = new CountDownLatch(1);
      AtomicReference<Thread> bobThread = new AtomicReference<>();
      context.set("BOB");
      var bobCall =
          tool.runAsync(ImmutableMap.of("caller", "bob"), mock(ToolContext.class))
              .doOnSubscribe(unused -> {
                bobThread.set(Thread.currentThread());
                bobSubscribed.countDown();
              })
              .subscribeOn(Schedulers.io())
              .test();
      context.remove();
      assertThat(bobSubscribed.await(5, SECONDS)).isTrue();
      long deadlineNanos = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (bobThread.get().getState() != Thread.State.WAITING
          && deadlineNanos - System.nanoTime() > 0) {
        Thread.sleep(10);
      }
      assertThat(bobThread.get().getState()).isEqualTo(Thread.State.WAITING);

      releaseCreate.countDown();
      aliceCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
      bobCall.awaitDone(5, SECONDS).assertComplete().assertNoErrors();

      assertThat(seenContext).containsExactly("alice", "ALICE", "bob", "BOB");
    } finally {
      RxJavaPlugins.setScheduleHandler(previousHandler);
      context.remove();
    }
  }

  @Test
  public void mcpToolRunAsync_replacementAndProbeRetry_preserveCallerThreadLocal() {
    ThreadLocal<String> callerLocal = new ThreadLocal<>();
    Thread expectedThread = Thread.currentThread();
    AtomicReference<Thread> observedThread = new AtomicReference<>();
    AtomicReference<String> observedLocal = new AtomicReference<>();

    // Case 1: previous call marked session failed; next call replaces and invokes on caller thread.
    McpSyncClient deadSession = liveSyncSession();
    when(deadSession.callTool(any())).thenThrow(new IllegalStateException("refused"));
    when(deadSession.ping()).thenThrow(new IllegalStateException("refused"));
    McpSyncClient firstReplacement = liveSyncSession();
    when(firstReplacement.callTool(any()))
        .thenAnswer(inv -> {
          observedThread.set(Thread.currentThread());
          observedLocal.set(callerLocal.get());
          return TEXT_AND_IMAGE_RESULT;
        });
    // Case 2: read-only tool probes ping (on io), then retries on caller thread.
    McpSyncClient hungSession = liveSyncSession();
    when(hungSession.callTool(any())).thenThrow(new RuntimeException(new IOException("reset")));
    when(hungSession.ping()).thenAnswer(blockUntilInterrupted(new CountDownLatch(1)));
    McpSyncClient secondReplacement = liveSyncSession();
    when(secondReplacement.callTool(any()))
        .thenAnswer(inv -> {
          observedThread.set(Thread.currentThread());
          observedLocal.set(callerLocal.get());
          return TEXT_AND_IMAGE_RESULT;
        });

    McpSessionManager manager1 = mock(McpSessionManager.class);
    when(manager1.createSession()).thenReturn(firstReplacement);
    McpTool failedNextTool = fastProbeTool(MY_TOOL, deadSession, manager1);
    failedNextTool
        .runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(IllegalStateException.class);

    callerLocal.set("ctx-next");
    try {
      Map<String, Object> result =
          failedNextTool
              .runAsync(ImmutableMap.of(), mock(ToolContext.class))
              .timeout(5, SECONDS)
              .blockingGet();
      assertThat(result).containsKey("text_output");
      assertThat(observedThread.get()).isSameInstanceAs(expectedThread);
      assertThat(observedLocal.get()).isEqualTo("ctx-next");
    } finally {
      callerLocal.remove();
    }

    McpSessionManager manager2 = mock(McpSessionManager.class);
    when(manager2.createSession()).thenReturn(secondReplacement);
    McpTool readOnlyTool =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            hungSession,
            manager2);
    callerLocal.set("ctx-probe");
    try {
      Map<String, Object> result =
          readOnlyTool
              .runAsync(ImmutableMap.of(), mock(ToolContext.class))
              .timeout(5, SECONDS)
              .blockingGet();
      assertThat(result).containsKey("text_output");
      assertThat(observedThread.get()).isSameInstanceAs(expectedThread);
      assertThat(observedLocal.get()).isEqualTo("ctx-probe");
    } finally {
      callerLocal.remove();
    }
  }

  @Test
  public void standaloneTool_afterMultipleReplacements_doesNotRetainOldSessions() {
    McpAsyncClient s0 = mock(McpAsyncClient.class);
    when(s0.callTool(any())).thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient s1 = mock(McpAsyncClient.class);
    when(s1.initialize()).thenReturn(Mono.just(INITIALIZE_RESULT));
    when(s1.callTool(any()))
        .thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT))
        .thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient s2 = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(s1, s2);
    McpAsyncTool tool = new McpAsyncTool(MY_TOOL, s0, managerMock, objectMapper);

    assertThat(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
        .containsKey("text_output");
    assertThat(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
        .containsKey("text_output");

    assertThat(tool.mcpSession).isNull();
    assertThat(tool.getMcpSession()).isSameInstanceAs(s2);
    verify(s0, timeout(5_000)).close();
    verify(s1, timeout(5_000)).close();
    verify(s2, never()).close();
    assertThat(tool.sessionHolder().close()).isEmpty();
  }

  @Test
  public void isAuthorizationError_recognizesTransportAuthStatusWithoutFalsePositives() {
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpHttpClientTransportAuthorizationException("401", null, null)))
        .isTrue();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpTransportException(
                    "Received 401 error from server. Response headers:\n...\nResponse body:\n")))
        .isTrue();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpTransportException(
                    "Received 403 error from server. Response headers:\n...\nResponse body:\n")))
        .isTrue();
    assertThat(
            AbstractMcpTool.isAuthorizationError(new McpTransportException("HTTP 403 Forbidden")))
        .isTrue();
    assertThat(AbstractMcpTool.isAuthorizationError(new McpTransportException("Status code:403")))
        .isTrue();
    assertThat(AbstractMcpTool.isAuthorizationError(new McpTransportException("Status code: 401")))
        .isTrue();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpTransportException("HTTP/1.1 403 Forbidden")))
        .isTrue();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new RuntimeException(
                    "Sending message failed with a non-OK HTTP code: 401 - Unauthorized")))
        .isTrue();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new RuntimeException(
                    "Sending message failed with a non-OK HTTP code: 403 - Forbidden")))
        .isTrue();

    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpTransportException(
                    "Received 500 error from server.\nResponse body:\nHTTP 403")))
        .isFalse();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpTransportException(
                    "Sending request failed: HTTP 500. Body: upstream HTTP 403")))
        .isFalse();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpTransportException("Received 403 bytes before EOF")))
        .isFalse();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new McpTransportException("Received 404 NOT FOUND error from server.")))
        .isFalse();
    assertThat(
            AbstractMcpTool.isAuthorizationError(new McpTransportException("Received 4030 bytes")))
        .isFalse();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new RuntimeException(
                    "Sending message failed with a non-OK HTTP code: 404 - Session not found")))
        .isFalse();
    assertThat(
            AbstractMcpTool.isAuthorizationError(
                new RuntimeException(
                    "Sending message failed with a non-OK HTTP code: 4030 - other")))
        .isFalse();
  }

  @Test
  public void mcpAsyncToolRunAsync_mcpTransportException403_propagatesWithoutPingOrReplacement() {
    McpAsyncClient liveSession = liveAsyncSession();
    McpTransportException forbidden =
        new McpTransportException(
            "Received 403 error from server. Response headers:\n...\nResponse body:\ndenied");
    when(liveSession.callTool(any())).thenReturn(Mono.error(forbidden));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(forbidden);
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(forbidden);

    verify(liveSession, times(2)).callTool(any());
    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_pingReturnsMcpTransportException403_propagatesWithoutReplace() {
    McpAsyncClient liveSession = liveAsyncSession();
    TimeoutException timeout = new TimeoutException("deadline exceeded");
    when(liveSession.callTool(any())).thenReturn(Mono.error(timeout));
    when(liveSession.ping())
        .thenReturn(
            Mono.error(new McpTransportException("Received 403 error from server.\nBody:\n")));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(timeout);
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(timeout);

    verify(liveSession, times(2)).callTool(any());
    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_sseRuntimeException403_propagatesWithoutPingOrReplacement() {
    McpAsyncClient liveSession = liveAsyncSession();
    RuntimeException forbidden =
        new RuntimeException("Sending message failed with a non-OK HTTP code: 403 - Forbidden");
    when(liveSession.callTool(any())).thenReturn(Mono.error(forbidden));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(forbidden);

    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_statelessManager_skipsPingAndReplacementOnLiveError() {
    McpAsyncClient liveSession = liveAsyncSession();
    IOException outage = new IOException("Stream failed: UNAVAILABLE");
    when(liveSession.callTool(any())).thenReturn(Mono.error(outage));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.isStateless()).thenReturn(true);
    McpAsyncTool readOnly =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    readOnly
        .runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(outage);
    readOnly
        .runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(outage);

    verify(liveSession, times(2)).callTool(any());
    verify(liveSession, never()).ping();
    verify(managerMock, never()).createAsyncSession();
    assertThat(readOnly.sessionHolder().needsReplacement()).isFalse();
  }

  @Test
  public void mcpToolRunAsync_statelessManager_skipsPingAndReplacementOnLiveError() {
    McpSyncClient liveSession = liveSyncSession();
    IllegalStateException unavailable = new IllegalStateException("HTTP 503");
    when(liveSession.callTool(any())).thenThrow(unavailable);
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.isStateless()).thenReturn(true);
    McpTool tool =
        new McpTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(unavailable);

    verify(liveSession).callTool(any());
    verify(liveSession, never()).ping();
    verify(managerMock, never()).createSession();
    assertThat(tool.sessionHolder().needsReplacement()).isFalse();
  }

  @Test
  public void mcpAsyncToolRunAsync_pingFailedReplacement_waitsForInFlightSiblingBeforeClosingOld() {
    Sinks.One<CallToolResult> siblingCall = Sinks.one();
    McpAsyncClient oldSession = liveAsyncSession();
    when(oldSession.callTool(any()))
        .thenReturn(siblingCall.asMono())
        .thenReturn(Mono.error(new IllegalStateException("connection reset")));
    when(oldSession.ping()).thenReturn(Mono.error(new IllegalStateException("refused")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(oldSession);
    McpAsyncTool sibling = fastProbeTool(MY_TOOL, holder, managerMock);
    McpAsyncTool readOnly =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            holder,
            managerMock);

    var siblingObserver = sibling.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    assertThat(
            readOnly
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");

    // Sibling is still in flight on oldSession, so oldSession stays open until it completes.
    verify(oldSession, never()).close();
    siblingCall.tryEmitValue(TEXT_AND_IMAGE_RESULT);
    siblingObserver.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
    verify(oldSession, timeout(5_000)).close();
    assertThat(holder.close()).containsExactly(newSession);
  }

  @Test
  public void
      mcpAsyncToolRunAsync_retiringSessionClosedOnInFlightFailure_doesNotRetryUnannotated() {
    Sinks.One<CallToolResult> siblingCall = Sinks.one();
    McpAsyncClient oldSession = mock(McpAsyncClient.class);
    AtomicReference<McpSchema.InitializeResult> oldInit = new AtomicReference<>(INITIALIZE_RESULT);
    when(oldSession.getCurrentInitializationResult()).thenAnswer(inv -> oldInit.get());
    doAnswer(inv -> {
          oldInit.set(null);
          return null;
        })
        .when(oldSession)
        .close();
    when(oldSession.callTool(any()))
        .thenReturn(siblingCall.asMono())
        .thenReturn(Mono.error(new IllegalStateException("connection reset")));
    when(oldSession.ping()).thenReturn(Mono.error(new IllegalStateException("refused")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(oldSession);
    McpAsyncTool unannotatedSibling = fastProbeTool(MY_TOOL, holder, managerMock);
    McpAsyncTool readOnly =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            holder,
            managerMock);

    var siblingObserver =
        unannotatedSibling.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    assertThat(
            readOnly
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");

    // Closing oldSession clears initialization; sibling's error must not falsely trigger a retry.
    TimeoutException timeout = new TimeoutException("deadline exceeded");
    siblingCall.tryEmitError(timeout);
    siblingObserver.awaitDone(5, SECONDS).assertError(timeout);

    verify(oldSession, timeout(5_000)).close();
    // Already-replaced retiring session is never pinged again (only readOnly's initial ping ran).
    verify(oldSession).ping();
    // Only the read-only tool's retry ran on newSession; unannotatedSibling was never retried.
    verify(newSession).callTool(any());
  }

  @Test
  public void
      mcpAsyncToolRunAsync_unannotatedPausedInInitCheckDuringPingReplacement_doesNotCloseOrRetry()
          throws Exception {
    CountDownLatch inInitCheck = new CountDownLatch(1);
    CountDownLatch releaseInitCheck = new CountDownLatch(1);
    Sinks.One<CallToolResult> mutatingCall = Sinks.one();
    McpAsyncClient oldSession = mock(McpAsyncClient.class);
    AtomicReference<McpSchema.InitializeResult> oldInit = new AtomicReference<>(INITIALIZE_RESULT);
    when(oldSession.getCurrentInitializationResult())
        .thenAnswer(inv -> {
          if (inInitCheck.getCount() > 0) {
            inInitCheck.countDown();
            assertThat(releaseInitCheck.await(5, SECONDS)).isTrue();
          }
          return oldInit.get();
        });
    doAnswer(inv -> {
          oldInit.set(null);
          return null;
        })
        .when(oldSession)
        .close();
    when(oldSession.callTool(any()))
        .thenAnswer(inv -> {
          CallToolRequest req = inv.getArgument(0);
          return req.name().equals("my_tool")
              ? mutatingCall.asMono()
              : Mono.error(new IllegalStateException("connection reset"));
        });
    when(oldSession.ping()).thenReturn(Mono.error(new IllegalStateException("refused")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(oldSession);
    McpAsyncTool mutating = fastProbeTool(MY_TOOL, holder, managerMock);
    McpAsyncTool readOnly =
        fastProbeTool(
            McpSchema.Tool.builder("read_only", ImmutableMap.of("type", "object"))
                .annotations(ToolAnnotations.builder().readOnlyHint(true).build())
                .build(),
            holder,
            managerMock);

    var mutatingObserver = runOnIo(mutating).test();
    assertThat(inInitCheck.await(5, SECONDS)).isTrue();
    // Read-only sibling fails ping and installs newSession while mutating is paused in init check.
    assertThat(
            readOnly
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");
    // Atomic claimCall kept oldSession open while mutating was claimed.
    verify(oldSession, never()).close();

    releaseInitCheck.countDown();
    TimeoutException timeout = new TimeoutException("deadline exceeded");
    mutatingCall.tryEmitError(timeout);
    mutatingObserver.awaitDone(5, SECONDS).assertError(timeout);

    verify(oldSession, timeout(5_000)).close();
    verify(oldSession).ping();
    verify(newSession).callTool(any());
  }

  @Test
  public void mcpAsyncToolRunAsync_readOnlySiblingOnRetiringSession_retriesWithoutPingingOld() {
    Sinks.One<CallToolResult> siblingCall = Sinks.one();
    McpAsyncClient oldSession = liveAsyncSession();
    when(oldSession.callTool(any()))
        .thenReturn(siblingCall.asMono())
        .thenReturn(Mono.error(new IllegalStateException("connection reset")));
    when(oldSession.ping()).thenReturn(Mono.error(new IllegalStateException("refused")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(oldSession);
    McpAsyncTool firstReadOnly =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            holder,
            managerMock);
    McpAsyncTool secondReadOnly =
        fastProbeTool(
            McpSchema.Tool.builder("read_only_2", ImmutableMap.of("type", "object"))
                .annotations(ToolAnnotations.builder().readOnlyHint(true).build())
                .build(),
            holder,
            managerMock);

    var firstObserver = firstReadOnly.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    assertThat(
            secondReadOnly
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");

    // Failing on retiring oldSession skips ping (Liveness.REPLACED) and retries on newSession.
    siblingCall.tryEmitError(new TimeoutException("deadline exceeded"));
    firstObserver
        .awaitDone(5, SECONDS)
        .assertValue(result -> result.containsKey("text_output"))
        .assertNoErrors();

    verify(oldSession, timeout(5_000)).close();
    verify(oldSession).ping();
    verify(managerMock).createAsyncSession();
    verify(newSession, times(2)).callTool(any());
  }

  @Test
  public void mcpAsyncToolRunAsync_pingThrowsSynchronously_classifiesAsRefusedAndRetriesReadOnly() {
    McpAsyncClient oldSession = liveAsyncSession();
    when(oldSession.callTool(any()))
        .thenReturn(Mono.error(new IllegalStateException("connection reset")));
    when(oldSession.ping()).thenThrow(new IllegalStateException("sync ping throw"));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpAsyncTool tool =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            oldSession,
            managerMock);

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();

    assertThat(result).containsKey("text_output");
    assertThat(tool.getMcpSession()).isSameInstanceAs(newSession);
    verify(oldSession, timeout(5_000)).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_retiringSessionClose_runsOffTransportCallbackThread()
      throws Exception {
    Sinks.One<CallToolResult> siblingCall = Sinks.one();
    AtomicReference<Thread> closeThread = new AtomicReference<>();
    CountDownLatch closed = new CountDownLatch(1);
    McpAsyncClient oldSession = liveAsyncSession();
    doAnswer(inv -> {
          closeThread.set(Thread.currentThread());
          closed.countDown();
          return null;
        })
        .when(oldSession)
        .close();
    when(oldSession.callTool(any()))
        .thenReturn(siblingCall.asMono())
        .thenReturn(Mono.error(new IllegalStateException("connection reset")));
    when(oldSession.ping()).thenReturn(Mono.error(new IllegalStateException("refused")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(oldSession);
    McpAsyncTool sibling = fastProbeTool(MY_TOOL, holder, managerMock);
    McpAsyncTool readOnly =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            holder,
            managerMock);

    var siblingObserver = sibling.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    assertThat(
            readOnly
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");

    Thread callbackThread = Thread.currentThread();
    siblingCall.tryEmitValue(TEXT_AND_IMAGE_RESULT);
    siblingObserver.awaitDone(5, SECONDS).assertComplete().assertNoErrors();

    assertThat(closed.await(5, SECONDS)).isTrue();
    assertThat(closeThread.get()).isNotSameInstanceAs(callbackThread);
  }

  @Test
  public void mcpAsyncToolRunAsync_retiringSessionTerminatedBySibling_closesImmediatelyOnce() {
    Sinks.One<CallToolResult> siblingOne = Sinks.one();
    Sinks.One<CallToolResult> siblingTwo = Sinks.one();
    McpAsyncClient oldSession = liveAsyncSession();
    when(oldSession.callTool(any()))
        .thenReturn(siblingOne.asMono())
        .thenReturn(siblingTwo.asMono())
        .thenReturn(Mono.error(new IllegalStateException("connection reset")));
    when(oldSession.ping()).thenReturn(Mono.error(new IllegalStateException("refused")));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(oldSession);
    McpAsyncTool first = fastProbeTool(MY_TOOL, holder, managerMock);
    McpAsyncTool second = fastProbeTool(NULLABLE_TOOL, holder, managerMock);
    McpAsyncTool readOnly =
        fastProbeTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            holder,
            managerMock);

    var firstObserver = first.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    var secondObserver = second.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    assertThat(
            readOnly
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");
    verify(oldSession, never()).close();

    // First sibling sees server termination while second is still open -> oldSession closes now.
    siblingOne.tryEmitError(sessionTerminatedMcpError(32600));
    firstObserver.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
    verify(oldSession, timeout(5_000)).close();

    // Completing the remaining sibling must not double-close oldSession.
    siblingTwo.tryEmitValue(TEXT_AND_IMAGE_RESULT);
    secondObserver.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
    verify(oldSession).close();
  }

  @Test
  public void mcpAsyncToolRunAsync_assertionError_propagatesWithoutPingOrRetry() {
    McpAsyncClient liveSession = liveAsyncSession();
    AssertionError error = new AssertionError("bug in client");
    when(liveSession.callTool(any())).thenReturn(Mono.error(error));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(error);

    verify(liveSession, never()).ping();
    verifyNoInteractions(managerMock);
  }

  @Test
  public void mcpAsyncToolRunAsync_pingThrowsAssertionError_propagatesDirectly() {
    McpAsyncClient liveSession = liveAsyncSession();
    AssertionError pingError = new AssertionError("ping bug");
    when(liveSession.callTool(any())).thenReturn(Mono.error(new IllegalStateException("reset")));
    when(liveSession.ping()).thenReturn(Mono.error(pingError));
    McpSessionManager managerMock = mock(McpSessionManager.class);
    McpAsyncTool tool =
        new McpAsyncTool(
            annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
            liveSession,
            managerMock,
            objectMapper);

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(pingError);

    verifyNoSessionCreated(managerMock);
  }

  @Test
  public void mcpToolRunAsync_sharedReplacementFailsWithInterruptedException_wrapsPerCaller()
      throws Exception {
    McpSyncClient failingSession = mock(McpSyncClient.class);
    McpError firstOriginal = sessionTerminatedMcpError(32600);
    McpError secondOriginal = sessionTerminatedMcpError(32600);
    CountDownLatch bothCalled = new CountDownLatch(2);
    when(failingSession.callTool(any()))
        .thenAnswer(inv -> {
          bothCalled.countDown();
          assertThat(bothCalled.await(5, SECONDS)).isTrue();
          CallToolRequest req = inv.getArgument(0);
          throw req.name().equals("my_tool") ? firstOriginal : secondOriginal;
        });
    CountDownLatch createStarted = new CountDownLatch(1);
    CountDownLatch releaseCreate = new CountDownLatch(1);
    InterruptedException replacementInterrupted = new InterruptedException("worker interrupted");
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createSession())
        .thenAnswer(inv -> {
          createStarted.countDown();
          assertThat(releaseCreate.await(5, SECONDS)).isTrue();
          throw replacementInterrupted;
        });
    McpSessionHolder<McpSyncClient> holder = new McpSessionHolder<>(failingSession);
    McpTool first =
        new McpTool(
            MY_TOOL,
            holder,
            managerMock,
            objectMapper,
            /* callToolResultMapper= */ null,
            FAST_PROBE);
    McpTool second =
        new McpTool(
            NULLABLE_TOOL,
            holder,
            managerMock,
            objectMapper,
            /* callToolResultMapper= */ null,
            FAST_PROBE);

    AtomicReference<Thread> firstThread = new AtomicReference<>();
    AtomicReference<Thread> secondThread = new AtomicReference<>();
    var firstObserver =
        first
            .runAsync(ImmutableMap.of(), mock(ToolContext.class))
            .doOnSubscribe(unused -> firstThread.set(Thread.currentThread()))
            .subscribeOn(Schedulers.io())
            .test();
    var secondObserver =
        second
            .runAsync(ImmutableMap.of(), mock(ToolContext.class))
            .doOnSubscribe(unused -> secondThread.set(Thread.currentThread()))
            .subscribeOn(Schedulers.io())
            .test();
    assertThat(createStarted.await(5, SECONDS)).isTrue();
    long deadlineNanos = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while ((firstThread.get() == null
            || firstThread.get().getState() != Thread.State.WAITING
            || secondThread.get() == null
            || secondThread.get().getState() != Thread.State.WAITING)
        && deadlineNanos - System.nanoTime() > 0) {
      Thread.sleep(10);
    }
    assertThat(firstThread.get().getState()).isEqualTo(Thread.State.WAITING);
    assertThat(secondThread.get().getState()).isEqualTo(Thread.State.WAITING);
    releaseCreate.countDown();

    AtomicReference<Throwable> firstThrown = new AtomicReference<>();
    AtomicReference<Throwable> secondThrown = new AtomicReference<>();
    firstObserver
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          firstThrown.set(error);
          return error instanceof McpToolException;
        });
    secondObserver
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          secondThrown.set(error);
          return error instanceof McpToolException;
        });

    verify(managerMock).createSession();
    assertThat(firstThrown.get()).isNotSameInstanceAs(secondThrown.get());
    assertThat(firstThrown.get()).hasCauseThat().isSameInstanceAs(replacementInterrupted);
    assertThat(secondThrown.get()).hasCauseThat().isSameInstanceAs(replacementInterrupted);
    assertThat(firstThrown.get().getSuppressed()).asList().containsExactly(firstOriginal);
    assertThat(secondThrown.get().getSuppressed()).asList().containsExactly(secondOriginal);
    assertThat(replacementInterrupted.getSuppressed()).isEmpty();
  }

  @Test
  public void mcpAsyncToolRunAsync_terminatedReplacement_closesOldSessionImmediatelyWithSibling() {
    Sinks.One<CallToolResult> siblingCall = Sinks.one();
    McpAsyncClient oldSession = mock(McpAsyncClient.class);
    when(oldSession.callTool(any()))
        .thenReturn(siblingCall.asMono())
        .thenReturn(Mono.error(sessionTerminatedMcpError(32600)));
    McpAsyncClient newSession = workingAsyncSession();
    McpSessionManager managerMock = mock(McpSessionManager.class);
    when(managerMock.createAsyncSession()).thenReturn(newSession);
    McpSessionHolder<McpAsyncClient> holder = new McpSessionHolder<>(oldSession);
    McpAsyncTool sibling = fastProbeTool(MY_TOOL, holder, managerMock);
    McpAsyncTool caller = fastProbeTool(NULLABLE_TOOL, holder, managerMock);

    var siblingObserver = sibling.runAsync(ImmutableMap.of(), mock(ToolContext.class)).test();
    assertThat(
            caller
                .runAsync(ImmutableMap.of(), mock(ToolContext.class))
                .timeout(5, SECONDS)
                .blockingGet())
        .containsKey("text_output");

    // Server dropped oldSession, so replacement closes it right away even while sibling is open.
    verify(oldSession, timeout(5_000)).close();
    siblingCall.tryEmitError(sessionTerminatedMcpError(32600));
    siblingObserver.awaitDone(5, SECONDS).assertComplete().assertNoErrors();
    // Completing sibling does not double-close oldSession.
    verify(oldSession).close();
    assertThat(holder.close()).containsExactly(newSession);
  }

  @Test
  public void mcpToolRunAsync_rxJavaScheduleHandler_propagatesContextToPingAndReplacement() {
    ThreadLocal<String> context = new ThreadLocal<>();
    var previousHandler = RxJavaPlugins.getScheduleHandler();
    RxJavaPlugins.setScheduleHandler(runnable -> {
      String captured = context.get();
      if (captured == null) {
        return runnable;
      }
      return () -> {
        String prev = context.get();
        context.set(captured);
        try {
          runnable.run();
        } finally {
          if (prev == null) {
            context.remove();
          } else {
            context.set(prev);
          }
        }
      };
    });
    try {
      AtomicReference<String> pingContext = new AtomicReference<>();
      AtomicReference<String> createContext = new AtomicReference<>();
      AtomicReference<String> retryContext = new AtomicReference<>();
      McpSyncClient oldSession = liveSyncSession();
      when(oldSession.callTool(any())).thenThrow(new IllegalStateException("reset"));
      when(oldSession.ping())
          .thenAnswer(inv -> {
            pingContext.set(context.get());
            throw new IllegalStateException("refused");
          });
      McpSyncClient replacement = liveSyncSession();
      when(replacement.callTool(any()))
          .thenAnswer(inv -> {
            retryContext.set(context.get());
            return TEXT_AND_IMAGE_RESULT;
          });
      McpSessionManager managerMock = mock(McpSessionManager.class);
      when(managerMock.createSession())
          .thenAnswer(inv -> {
            createContext.set(context.get());
            return replacement;
          });
      McpTool tool =
          fastProbeTool(
              annotatedTool(ToolAnnotations.builder().readOnlyHint(true).build()),
              oldSession,
              managerMock);

      context.set("CALLER_CTX");
      Map<String, Object> result =
          tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
              .timeout(5, SECONDS)
              .blockingGet();

      assertThat(result).containsKey("text_output");
      assertThat(pingContext.get()).isEqualTo("CALLER_CTX");
      assertThat(createContext.get()).isEqualTo("CALLER_CTX");
      assertThat(retryContext.get()).isEqualTo("CALLER_CTX");
    } finally {
      RxJavaPlugins.setScheduleHandler(previousHandler);
      context.remove();
    }
  }

  @Test
  public void mcpToolRunAsync_preservesExplicitNull() throws Exception {
    explicitNullReachesTheMcpClient(false);
  }

  @Test
  public void mcpAsyncToolRunAsync_preservesExplicitNull() throws Exception {
    explicitNullReachesTheMcpClient(true);
  }

  @Test
  public void mcpToolRunAsync_preservesOmittedArgument() {
    omittedArgumentRemainsOmitted(false);
  }

  @Test
  public void mcpAsyncToolRunAsync_preservesOmittedArgument() {
    omittedArgumentRemainsOmitted(true);
  }

  @Test
  public void mcpToolRunAsync_keepsUnmodifiableArgumentSnapshot() {
    requestArgumentsRemainAnUnmodifiableSnapshot(false);
  }

  @Test
  public void mcpAsyncToolRunAsync_keepsUnmodifiableArgumentSnapshot() {
    requestArgumentsRemainAnUnmodifiableSnapshot(true);
  }

  @Test
  public void mcpToolRunAsync_preservesNestedNull() {
    nestedNullIsAlreadyPreserved(false);
  }

  @Test
  public void mcpAsyncToolRunAsync_preservesNestedNull() {
    nestedNullIsAlreadyPreserved(true);
  }

  @Test
  public void mcpToolRunAsync_functionDispatchPreservesExplicitNull() {
    functionDispatchPreservesExplicitNull(false);
  }

  @Test
  public void mcpAsyncToolRunAsync_functionDispatchPreservesExplicitNull() {
    functionDispatchPreservesExplicitNull(true);
  }

  private void explicitNullReachesTheMcpClient(boolean async) throws Exception {
    NullableArgumentsFixture fixture = new NullableArgumentsFixture(async);
    Map<String, Object> arguments = nullableArguments();

    CallToolRequest request = fixture.invoke(arguments);

    assertThat(request.arguments()).containsExactly("value", null);
    assertThat(McpJsonDefaults.getMapper().writeValueAsString(request)).contains("\"value\":null");
    assertThat(arguments).containsExactly("value", null);
    verifyNoInteractions(fixture.manager);
  }

  private void omittedArgumentRemainsOmitted(boolean async) {
    NullableArgumentsFixture fixture = new NullableArgumentsFixture(async);
    CallToolRequest request = fixture.invoke(ImmutableMap.of());

    assertThat(request.arguments()).isEmpty();
    verifyNoInteractions(fixture.manager);
  }

  private void requestArgumentsRemainAnUnmodifiableSnapshot(boolean async) {
    NullableArgumentsFixture fixture = new NullableArgumentsFixture(async);
    Map<String, Object> arguments = nullableArguments();
    CallToolRequest request = fixture.invoke(arguments);

    arguments.put("value", "changed");
    arguments.put("extra", "added");

    Map<String, Object> capturedArgs = request.arguments();
    assertThat(capturedArgs).containsExactly("value", null);
    assertThrows(UnsupportedOperationException.class, () -> capturedArgs.put("value", "changed"));
    verifyNoInteractions(fixture.manager);
  }

  private void nestedNullIsAlreadyPreserved(boolean async) {
    NullableArgumentsFixture fixture = new NullableArgumentsFixture(async);
    CallToolRequest request = fixture.invoke(ImmutableMap.of("nested", nullableArguments()));

    assertThat((Map<?, ?>) request.arguments().get("nested")).containsExactly("value", null);
    verifyNoInteractions(fixture.manager);
  }

  private void functionDispatchPreservesExplicitNull(boolean async) {
    NullableArgumentsFixture fixture = new NullableArgumentsFixture(async);
    InvocationContext context =
        createInvocationContext(
            createTestAgentBuilder(createTestLlm(LlmResponse.builder().build())).build());
    Event call =
        createEvent("call").toBuilder()
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("call-1")
                                        .name("set_value")
                                        .args(nullableArguments())
                                        .build())
                                .build()))
                    .build())
            .build();

    Event response =
        Functions.handleFunctionCalls(
                context, call, ImmutableMap.of(fixture.tool.name(), fixture.tool))
            .timeout(5, SECONDS)
            .blockingGet();

    assertThat(response.functionResponses()).hasSize(1);
    assertThat(response.functionResponses().get(0).id()).hasValue("call-1");
    assertThat(fixture.capturedRequest().arguments()).containsExactly("value", null);
    verifyNoInteractions(fixture.manager);
  }

  private static final class NullableArgumentsFixture {
    private final boolean async;
    private final McpSyncClient syncClient = mock(McpSyncClient.class);
    private final McpAsyncClient asyncClient = mock(McpAsyncClient.class);
    private final McpSessionManager manager = mock(McpSessionManager.class);
    private final BaseTool tool;

    NullableArgumentsFixture(boolean async) {
      this.async = async;
      CallToolResult result =
          CallToolResult.builder(ImmutableList.of(TextContent.builder("ok").build())).build();
      // Keep retries deterministic if the adapter fails before reaching the SDK.
      if (async) {
        when(asyncClient.callTool(any())).thenReturn(Mono.just(result));
        when(manager.createAsyncSession()).thenReturn(asyncClient);
        when(asyncClient.initialize())
            .thenReturn(
                Mono.just(
                    McpSchema.InitializeResult.builder(
                            "2025-06-18",
                            McpSchema.ServerCapabilities.builder().build(),
                            McpSchema.Implementation.builder("server", "1.0").build())
                        .build()));
        tool = new McpAsyncTool(NULLABLE_TOOL, asyncClient, manager);
      } else {
        when(syncClient.callTool(any())).thenReturn(result);
        when(manager.createSession()).thenReturn(syncClient);
        tool = new McpTool(NULLABLE_TOOL, syncClient, manager);
      }
    }

    private CallToolRequest invoke(Map<String, Object> arguments) {
      Map<String, Object> result =
          tool.runAsync(arguments, mock(ToolContext.class)).timeout(5, SECONDS).blockingGet();
      assertThat(result).containsKey("text_output");
      return capturedRequest();
    }

    private CallToolRequest capturedRequest() {
      ArgumentCaptor<CallToolRequest> request = ArgumentCaptor.forClass(CallToolRequest.class);
      if (async) {
        verify(asyncClient).callTool(request.capture());
      } else {
        verify(syncClient).callTool(request.capture());
      }
      return request.getValue();
    }
  }

  private static Map<String, Object> nullableArguments() {
    Map<String, Object> arguments = new LinkedHashMap<>();
    arguments.put("value", null);
    return arguments;
  }

  private static McpError sessionTerminatedMcpError(int code) {
    return new McpError(new JSONRPCError(code, "Session terminated", null));
  }

  /** Returns a sync session whose initialization stays intact; its unstubbed ping answers. */
  private static McpSyncClient liveSyncSession() {
    McpSyncClient session = mock(McpSyncClient.class);
    when(session.getCurrentInitializationResult()).thenReturn(INITIALIZE_RESULT);
    return session;
  }

  /** Returns an async session whose initialization stays intact and whose server answers pings. */
  private static McpAsyncClient liveAsyncSession() {
    McpAsyncClient session = mock(McpAsyncClient.class);
    when(session.getCurrentInitializationResult()).thenReturn(INITIALIZE_RESULT);
    when(session.ping()).thenReturn(Mono.<Object>just(ImmutableMap.of()));
    return session;
  }

  /** Returns an async session that initializes and answers every call. */
  private static McpAsyncClient workingAsyncSession() {
    McpAsyncClient session = mock(McpAsyncClient.class);
    when(session.initialize()).thenReturn(Mono.just(INITIALIZE_RESULT));
    when(session.callTool(any())).thenReturn(Mono.just(TEXT_AND_IMAGE_RESULT));
    return session;
  }

  private McpTool fastProbeTool(
      McpSchema.Tool tool, McpSyncClient session, McpSessionManager manager) {
    return new McpTool(
        tool,
        new McpSessionHolder<>(session),
        manager,
        objectMapper,
        /* callToolResultMapper= */ null,
        FAST_PROBE);
  }

  private McpAsyncTool fastProbeTool(
      McpSchema.Tool tool, McpAsyncClient session, McpSessionManager manager) {
    return fastProbeTool(tool, new McpSessionHolder<>(session), manager);
  }

  private McpAsyncTool fastProbeTool(
      McpSchema.Tool tool, McpSessionHolder<McpAsyncClient> holder, McpSessionManager manager) {
    return new McpAsyncTool(
        tool, holder, manager, objectMapper, /* callToolResultMapper= */ null, FAST_PROBE);
  }

  private static McpSchema.Tool annotatedTool(ToolAnnotations annotations) {
    return McpSchema.Tool.builder("my_tool", ImmutableMap.of("type", "object"))
        .annotations(annotations)
        .build();
  }

  /** Blocks the calling thread until it is interrupted, then counts down {@code interrupted}. */
  private static Answer<Object> blockUntilInterrupted(CountDownLatch interrupted) {
    return invocation -> {
      try {
        new CountDownLatch(1).await();
      } catch (InterruptedException e) {
        interrupted.countDown();
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
      return null;
    };
  }

  private static Throwable awaitError(Single<?> single) {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    single
        .test()
        .awaitDone(5, SECONDS)
        .assertError(error -> {
          thrown.set(error);
          return true;
        });
    return thrown.get();
  }

  private static Single<Map<String, Object>> runOnIo(BaseTool tool) {
    return tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).subscribeOn(Schedulers.io());
  }

  private static void verifyNoSessionCreated(McpSessionManager manager) {
    verify(manager, never()).createSession();
    verify(manager, never()).createAsyncSession();
  }

  private static CallToolResultMapper recordingMapper(List<CallToolResult> mappedResults) {
    return (mcpTool, callResult) -> {
      mappedResults.add(callResult);
      return ImmutableMap.of(
          "tool",
          mcpTool.name(),
          "structured",
          callResult.structuredContent(),
          "contentItems",
          callResult.content().size());
    };
  }
}
