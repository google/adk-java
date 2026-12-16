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

import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.agents.ReadonlyContext;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ListToolsResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import reactor.core.publisher.Mono;

@RunWith(JUnit4.class)
public final class McpAsyncToolsetTest {

  @Test
  public void builder_withCallToolResultMapper_toolsReturnMapperResponse() {
    McpSessionManager manager = mock(McpSessionManager.class);
    McpAsyncClient client = mock(McpAsyncClient.class);
    when(manager.createAsyncSession()).thenReturn(client);
    when(client.initialize()).thenReturn(Mono.empty());
    when(client.listTools())
        .thenReturn(
            Mono.just(
                ListToolsResult.builder(
                        ImmutableList.of(
                            Tool.builder("tool1", McpJsonDefaults.getMapper(), "{}").build()))
                    .build()));
    when(client.callTool(any()))
        .thenReturn(
            Mono.just(
                CallToolResult.builder(
                        ImmutableList.of(TextContent.builder("{\"count\": 2}").build()))
                    .structuredContent(ImmutableMap.of("count", 2))
                    .build()));

    McpAsyncToolset toolset =
        McpAsyncToolset.builder()
            .mcpSessionManager(manager)
            .callToolResultMapper(
                (mcpTool, callResult) ->
                    ImmutableMap.of("structured", callResult.structuredContent()))
            .build();
    BaseTool tool =
        getOnlyElement(toolset.getTools(mock(ReadonlyContext.class)).toList().blockingGet());
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(tool.name()).isEqualTo("tool1");
    assertThat(result).containsExactly("structured", ImmutableMap.of("count", 2));
  }

  @Test
  public void close_stopsToolsReplacingTheirSession() {
    McpSessionManager manager = mock(McpSessionManager.class);
    McpAsyncClient client = mock(McpAsyncClient.class);
    when(manager.createAsyncSession()).thenReturn(client);
    when(client.initialize()).thenReturn(Mono.empty());
    when(client.listTools())
        .thenReturn(
            Mono.just(
                ListToolsResult.builder(
                        ImmutableList.of(
                            Tool.builder("tool1", McpJsonDefaults.getMapper(), "{}").build()))
                    .build()));
    when(client.closeGracefully()).thenReturn(Mono.empty());
    RuntimeException dismissal = new RuntimeException("MCP session with server terminated");
    when(client.callTool(any())).thenReturn(Mono.error(dismissal));
    McpAsyncToolset toolset = McpAsyncToolset.builder().mcpSessionManager(manager).build();
    BaseTool tool =
        getOnlyElement(toolset.getTools(mock(ReadonlyContext.class)).toList().blockingGet());

    toolset.close();

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(dismissal);
    verify(manager).createAsyncSession();
  }

  @Test
  public void getTools_toolsOfOneSession_shareItsReplacementAndCloseRetiredImmediately() {
    McpSessionManager manager = mock(McpSessionManager.class);
    McpAsyncClient client = mock(McpAsyncClient.class);
    McpAsyncClient replacement = mock(McpAsyncClient.class);
    when(manager.createAsyncSession()).thenReturn(client, replacement);
    when(client.initialize()).thenReturn(Mono.empty());
    when(client.listTools())
        .thenReturn(
            Mono.just(
                ListToolsResult.builder(
                        ImmutableList.of(
                            Tool.builder("tool1", McpJsonDefaults.getMapper(), "{}").build(),
                            Tool.builder("tool2", McpJsonDefaults.getMapper(), "{}").build()))
                    .build()));
    when(client.callTool(any()))
        .thenReturn(Mono.error(new McpTransportSessionNotFoundException("sess-1")));
    when(replacement.initialize()).thenReturn(Mono.empty());
    when(replacement.callTool(any()))
        .thenReturn(
            Mono.just(CallToolResult.builder(ImmutableList.of(new TextContent("ok"))).build()));
    when(replacement.closeGracefully()).thenReturn(Mono.empty());
    try (McpAsyncToolset toolset = McpAsyncToolset.builder().mcpSessionManager(manager).build()) {
      List<BaseTool> tools = toolset.getTools(mock(ReadonlyContext.class)).toList().blockingGet();

      assertThat(tools.get(0).runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
      // The retired session closes right away without waiting for toolset.close().
      verify(client, timeout(5_000)).close();
      verify(replacement, never()).close();
      verify(replacement, never()).closeGracefully();
      assertThat(tools.get(1).runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
    }

    verify(manager, times(2)).createAsyncSession();
    verify(client).callTool(any());
    verify(replacement, times(2)).callTool(any());
    verify(client, never()).closeGracefully();
    verify(replacement, timeout(5_000)).closeGracefully();
  }

  @Test
  public void close_afterMultipleReplacements_closesEverySession() {
    McpSessionManager manager = mock(McpSessionManager.class);
    McpAsyncClient client0 = mock(McpAsyncClient.class);
    McpAsyncClient client1 = mock(McpAsyncClient.class);
    McpAsyncClient client2 = mock(McpAsyncClient.class);
    when(manager.createAsyncSession()).thenReturn(client0, client1, client2);
    when(client0.initialize()).thenReturn(Mono.empty());
    when(client0.listTools())
        .thenReturn(
            Mono.just(
                ListToolsResult.builder(
                        ImmutableList.of(
                            Tool.builder("tool1", McpJsonDefaults.getMapper(), "{}").build()))
                    .build()));
    when(client0.callTool(any()))
        .thenReturn(Mono.error(new McpTransportSessionNotFoundException("sess-0")));
    when(client1.initialize()).thenReturn(Mono.empty());
    when(client1.callTool(any()))
        .thenReturn(
            Mono.just(CallToolResult.builder(ImmutableList.of(new TextContent("s1"))).build()))
        .thenReturn(Mono.error(new McpTransportSessionNotFoundException("sess-1")));
    when(client2.initialize()).thenReturn(Mono.empty());
    when(client2.callTool(any()))
        .thenReturn(
            Mono.just(CallToolResult.builder(ImmutableList.of(new TextContent("s2"))).build()));
    when(client2.closeGracefully()).thenReturn(Mono.empty());
    try (McpAsyncToolset toolset = McpAsyncToolset.builder().mcpSessionManager(manager).build()) {
      BaseTool tool =
          getOnlyElement(toolset.getTools(mock(ReadonlyContext.class)).toList().blockingGet());

      assertThat(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
      verify(client0, timeout(5_000)).close();
      assertThat(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
      verify(client1, timeout(5_000)).close();
      verify(client2, never()).close();
    }

    verify(manager, times(3)).createAsyncSession();
    verify(client0, never()).closeGracefully();
    verify(client1, never()).closeGracefully();
    verify(client2, timeout(5_000)).closeGracefully();
  }

  @Test
  public void builder_nullConnectionParams_throwsNullPointerException() {
    McpAsyncToolset.Builder builder = McpAsyncToolset.builder();

    assertThrows(
        NullPointerException.class, () -> builder.connectionParams((SseServerParameters) null));
  }
}
