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

import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.JsonBaseModel;
import com.google.adk.agents.ConfigAgentUtils.ConfigurationException;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.tools.mcp.McpToolset.McpToolsetConfig;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.TestScheduler;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

@RunWith(JUnit4.class)
public class McpToolsetTest {
  @Rule public final MockitoRule mocks = MockitoJUnit.rule();

  @Mock private McpSessionManager mockMcpSessionManager;
  @Mock private McpSyncClient mockMcpSyncClient;
  @Mock private ReadonlyContext mockReadonlyContext;

  @After
  public void restoreConfigStdioDefault() {
    McpToolset.setAllowConfigStdioServers(true);
  }

  private static final McpJsonMapper jsonMapper = McpJsonDefaults.getMapper();

  private static final ImmutableMap<String, Object> STDIO_SERVER_PARAMS =
      ImmutableMap.of(
          "command", "test-command",
          "args", ImmutableList.of("arg1", "arg2"),
          "env", ImmutableMap.of("KEY1", "value1"));

  @Test
  public void testMcpToolsetConfig_withStdioServerParams_parsesCorrectly() {
    McpToolsetConfig mcpConfig = new McpToolsetConfig();
    StdioServerParameters stdioParams =
        StdioServerParameters.builder()
            .command("my-command")
            .args(ImmutableList.of("--foo", "bar"))
            .build();
    mcpConfig.setStdioServerParams(stdioParams);

    assertThat(mcpConfig.stdioServerParams()).isNotNull();
    assertThat(mcpConfig.sseServerParams()).isNull();
    assertThat(mcpConfig.stdioServerParams().command()).isEqualTo("my-command");
    assertThat(mcpConfig.stdioServerParams().args()).containsExactly("--foo", "bar").inOrder();
  }

  @Test
  public void testMcpToolsetConfig_withSseServerParams_parsesCorrectly() {
    McpToolsetConfig mcpConfig = new McpToolsetConfig();
    SseServerParameters sseParams =
        SseServerParameters.builder().url("http://localhost:8080").build();
    mcpConfig.setSseServerParams(sseParams);

    assertThat(mcpConfig.sseServerParams()).isNotNull();
    assertThat(mcpConfig.stdioServerParams()).isNull();
    assertThat(mcpConfig.sseServerParams().url()).isEqualTo("http://localhost:8080");
  }

  @Test
  public void testMcpToolsetConfig_withToolFilter_parsesCorrectly() {
    McpToolsetConfig mcpConfig = new McpToolsetConfig();
    StdioServerParameters stdioParams =
        StdioServerParameters.builder().command("my-command").build();
    mcpConfig.setStdioServerParams(stdioParams);
    mcpConfig.setToolFilter(ImmutableList.of("my-tool"));

    assertThat(mcpConfig.stdioServerParams()).isNotNull();
    assertThat(mcpConfig.sseServerParams()).isNull();
    assertThat(mcpConfig.toolFilter()).isNotNull();
    assertThat(mcpConfig.toolFilter()).containsExactly("my-tool");
    assertThat(mcpConfig.stdioServerParams().command()).isEqualTo("my-command");
  }

  @Test
  public void testFromConfig_nullArgs_throwsConfigurationException() {
    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", null);
    String configPath = "/path/to/config.yaml";

    ConfigurationException exception =
        assertThrows(ConfigurationException.class, () -> McpToolset.fromConfig(config, configPath));

    assertThat(exception).hasMessageThat().contains("Tool args is null for McpToolset");
  }

  @Test
  public void testFromConfig_bothStdioAndSseParams_throwsConfigurationException() {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put(
        "stdioServerParams",
        ImmutableMap.of("command", "test-command", "args", ImmutableList.of("arg1", "arg2")));
    args.put("sseServerParams", ImmutableMap.of("url", "http://localhost:8080"));
    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    ConfigurationException exception =
        assertThrows(ConfigurationException.class, () -> McpToolset.fromConfig(config, configPath));

    assertThat(exception).hasMessageThat().containsMatch("Exactly one of .* must be set");
  }

  @Test
  public void testFromConfig_bothStdioConnectionParamsAndSseParams_throwsConfigurationException() {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put(
        "stdioConnectionParams",
        ImmutableMap.of(
            "serverParams",
            ImmutableMap.of("command", "test-command", "args", ImmutableList.of("arg1", "arg2"))));
    args.put("sseServerParams", ImmutableMap.of("url", "http://localhost:8080"));
    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    ConfigurationException exception =
        assertThrows(ConfigurationException.class, () -> McpToolset.fromConfig(config, configPath));

    assertThat(exception).hasMessageThat().containsMatch("Exactly one of .* must be set");
  }

  @Test
  public void testFromConfig_neitherStdioNorSseParams_throwsConfigurationException() {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("toolFilter", ImmutableList.of("tool1", "tool2"));
    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    ConfigurationException exception =
        assertThrows(ConfigurationException.class, () -> McpToolset.fromConfig(config, configPath));

    assertThat(exception).hasMessageThat().containsMatch("Exactly one of .* must be set");
  }

  @Test
  public void testFromConfig_validStdioParams_createsToolset() throws ConfigurationException {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("stdioServerParams", STDIO_SERVER_PARAMS);
    args.put("toolFilter", ImmutableList.of("tool1", "tool2"));

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
  }

  @Test
  public void testFromConfig_validSseParams_createsToolset() throws ConfigurationException {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put(
        "sseServerParams",
        ImmutableMap.of(
            "url",
            "http://localhost:8080",
            "headers",
            ImmutableMap.of("Authorization", "Bearer token")));

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
    // The toolset should be created successfully with SSE parameters
  }

  @Test
  public void testFromConfig_validStdioConnectionParams_createsToolset()
      throws ConfigurationException {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put(
        "stdioConnectionParams",
        ImmutableMap.of("timeout", 10f, "serverParams", STDIO_SERVER_PARAMS));

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
  }

  @Test
  public void testFromConfig_stdioServerParams_rejectedWhenDisallowed() {
    McpToolset.setAllowConfigStdioServers(false);
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("stdioServerParams", STDIO_SERVER_PARAMS);

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    ConfigurationException exception =
        assertThrows(ConfigurationException.class, () -> McpToolset.fromConfig(config, configPath));

    assertThat(exception)
        .hasMessageThat()
        .contains("Refusing to start a local MCP server declared in an agent config");
  }

  @Test
  public void testFromConfig_stdioConnectionParams_rejectedWhenDisallowed() {
    McpToolset.setAllowConfigStdioServers(false);
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put(
        "stdioConnectionParams",
        ImmutableMap.of("timeout", 10f, "serverParams", STDIO_SERVER_PARAMS));

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    ConfigurationException exception =
        assertThrows(ConfigurationException.class, () -> McpToolset.fromConfig(config, configPath));

    assertThat(exception)
        .hasMessageThat()
        .contains("Refusing to start a local MCP server declared in an agent config");
  }

  @Test
  public void testFromConfig_stdioServerParams_allowedByDefault() throws ConfigurationException {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("stdioServerParams", STDIO_SERVER_PARAMS);

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
  }

  @Test
  public void testFromConfig_sseParams_unaffectedByStdioRejection() throws ConfigurationException {
    McpToolset.setAllowConfigStdioServers(false);
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("sseServerParams", ImmutableMap.of("url", "http://localhost:8080"));

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
  }

  @Test
  public void testFromConfig_onlySseParams_doesNotUseStdioBranch() throws ConfigurationException {
    // This test ensures that when only SSE params are provided, the SSE branch is taken
    // If line 328 is mutated to if(true), this test should fail because it would try to
    // call stdioServerParams().toServerParameters() on null, causing a NullPointerException
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("sseServerParams", ImmutableMap.of("url", "http://localhost:8080"));
    // Explicitly NOT setting stdio_server_params

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    // This should succeed and use the SSE constructor
    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
    // If the mutation changes line 328 to if(true), it would try to call
    // stdioServerParams().toServerParameters() which would throw NullPointerException
    // because stdioServerParams() is null
  }

  @Test
  public void testFromConfig_onlyStdioParams_doesNotUseSseBranch() throws ConfigurationException {
    // This test ensures that when only stdio params are provided, the stdio branch is taken
    // It protects against mutations that might force the else branch
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("stdioServerParams", ImmutableMap.of("command", "test-command"));
    // Explicitly NOT setting sse_server_params

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    // This should succeed and use the stdio constructor
    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
    // If a mutation forced the else branch (line 332), it would try to use
    // sseServerParams() which is null, causing issues
  }

  @Test
  public void testFromConfig_invalidArgsFormat_throwsConfigurationException() {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    // Put invalid data that can't be converted to McpToolsetConfig
    args.put("stdioServerParams", "invalid_string_instead_of_map");

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    ConfigurationException exception =
        assertThrows(ConfigurationException.class, () -> McpToolset.fromConfig(config, configPath));
    assertThat(exception)
        .hasMessageThat()
        .contains("Failed to parse McpToolsetConfig from ToolArgsConfig");
  }

  @Test
  public void testFromConfig_stdioParamsNoToolFilter_createsToolset()
      throws ConfigurationException {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("stdioServerParams", ImmutableMap.of("command", "test-command"));

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
    // The toolset should be created successfully without tool filter
  }

  @Test
  public void testFromConfig_emptyToolFilter_createsToolset() throws ConfigurationException {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("stdioServerParams", ImmutableMap.of("command", "test-command"));
    args.put("toolFilter", ImmutableList.of());

    BaseTool.ToolConfig config = new BaseTool.ToolConfig("mcp_toolset", args);
    String configPath = "/path/to/config.yaml";

    McpToolset toolset = McpToolset.fromConfig(config, configPath);

    assertThat(toolset).isNotNull();
    // The toolset should be created successfully with empty tool filter
  }

  @Test
  public void getTools_withToolFilter_returnsFilteredTools() {
    ImmutableList<String> toolFilter = ImmutableList.of("tool1", "tool3");
    McpSchema.Tool mockTool1 =
        McpSchema.Tool.builder("tool1", jsonMapper, "{}").description("desc1").build();
    McpSchema.Tool mockTool2 =
        McpSchema.Tool.builder("tool2", jsonMapper, "{}").description("desc2").build();
    McpSchema.Tool mockTool3 =
        McpSchema.Tool.builder("tool3", jsonMapper, "{}").description("desc3").build();
    McpSchema.ListToolsResult mockResult =
        McpSchema.ListToolsResult.builder(ImmutableList.of(mockTool1, mockTool2, mockTool3))
            .build();

    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient);
    when(mockMcpSyncClient.listTools()).thenReturn(mockResult);

    McpToolset toolset =
        new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper(), toolFilter);

    List<BaseTool> tools = toolset.getTools(mockReadonlyContext).toList().blockingGet();

    assertThat(tools.stream().map(BaseTool::name).collect(ImmutableList.toImmutableList()))
        .containsExactly("tool1", "tool3")
        .inOrder();
    verify(mockMcpSessionManager).createSession();
    verify(mockMcpSyncClient).listTools();
  }

  @Test
  public void getTools_retriesAndFailsAfterMaxRetries() {
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient);
    when(mockMcpSyncClient.listTools()).thenThrow(new RuntimeException("Test Exception"));

    McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper());

    toolset
        .getTools(mockReadonlyContext)
        .test()
        .awaitDone(5, SECONDS)
        .assertError(McpToolsetException.McpToolLoadingException.class);

    verify(mockMcpSessionManager, times(3)).createSession();
    verify(mockMcpSyncClient, times(3)).listTools();
  }

  @Test
  public void getTools_succeedsOnLastRetryAttempt() {
    McpSchema.ListToolsResult mockResult =
        McpSchema.ListToolsResult.builder(ImmutableList.of()).build();
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient);
    when(mockMcpSyncClient.listTools())
        .thenThrow(new RuntimeException("Attempt 1 failed"))
        .thenThrow(new RuntimeException("Attempt 2 failed"))
        .thenReturn(mockResult);

    McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper());

    List<BaseTool> tools = toolset.getTools(mockReadonlyContext).toList().blockingGet();

    assertThat(tools).isEmpty();
    verify(mockMcpSessionManager, times(3)).createSession();
    verify(mockMcpSyncClient, times(3)).listTools();
  }

  @Test
  public void builder_withCallToolResultMapper_filteredToolsReturnMapperResponse() {
    McpSchema.Tool tool1 = McpSchema.Tool.builder("tool1", jsonMapper, "{}").build();
    McpSchema.Tool tool2 = McpSchema.Tool.builder("tool2", jsonMapper, "{}").build();
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient);
    when(mockMcpSyncClient.listTools())
        .thenReturn(McpSchema.ListToolsResult.builder(ImmutableList.of(tool1, tool2)).build());
    when(mockMcpSyncClient.callTool(any()))
        .thenReturn(
            McpSchema.CallToolResult.builder(
                    ImmutableList.of(McpSchema.TextContent.builder("{\"count\": 2}").build()))
                .structuredContent(ImmutableMap.of("count", 2))
                .build());

    McpToolset toolset =
        McpToolset.builder()
            .mcpSessionManager(mockMcpSessionManager)
            .toolFilter(ImmutableList.of("tool1"))
            .callToolResultMapper(
                (mcpTool, callResult) ->
                    ImmutableMap.of("structured", callResult.structuredContent()))
            .build();
    BaseTool tool = getOnlyElement(toolset.getTools(mockReadonlyContext).toList().blockingGet());
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet();

    assertThat(tool.name()).isEqualTo("tool1");
    assertThat(result).containsExactly("structured", ImmutableMap.of("count", 2));
  }

  @Test
  public void close_stopsToolsReplacingTheirSession() {
    McpSchema.Tool tool1 = McpSchema.Tool.builder("tool1", jsonMapper, "{}").build();
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient);
    when(mockMcpSyncClient.listTools())
        .thenReturn(McpSchema.ListToolsResult.builder(ImmutableList.of(tool1)).build());
    RuntimeException dismissal = new RuntimeException("MCP session with server terminated");
    when(mockMcpSyncClient.callTool(any())).thenThrow(dismissal);
    McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper());
    BaseTool tool = getOnlyElement(toolset.getTools(mockReadonlyContext).toList().blockingGet());

    toolset.close();

    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(dismissal);
    verify(mockMcpSessionManager).createSession();
  }

  @Test
  public void getTools_toolsOfOneSession_shareItsReplacementAndCloseRetiredImmediately() {
    McpSyncClient replacement = mock(McpSyncClient.class);
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient, replacement);
    when(mockMcpSyncClient.listTools())
        .thenReturn(
            McpSchema.ListToolsResult.builder(
                    ImmutableList.of(
                        McpSchema.Tool.builder("tool1", jsonMapper, "{}").build(),
                        McpSchema.Tool.builder("tool2", jsonMapper, "{}").build()))
                .build());
    when(mockMcpSyncClient.callTool(any()))
        .thenThrow(new McpTransportSessionNotFoundException("sess-1"));
    when(replacement.callTool(any()))
        .thenReturn(
            McpSchema.CallToolResult.builder(ImmutableList.of(new McpSchema.TextContent("ok")))
                .build());
    try (McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper())) {
      List<BaseTool> tools = toolset.getTools(mockReadonlyContext).toList().blockingGet();

      assertThat(tools.get(0).runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
      // The retired session closes right away without waiting for toolset.close().
      verify(mockMcpSyncClient, timeout(5_000)).close();
      verify(replacement, never()).close();
      assertThat(tools.get(1).runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
    }

    verify(mockMcpSessionManager, times(2)).createSession();
    verify(mockMcpSyncClient).callTool(any());
    verify(replacement, times(2)).callTool(any());
    verify(mockMcpSyncClient, timeout(5_000)).close();
    verify(replacement).close();
  }

  @Test
  public void getTools_afterToolReplacedSession_listsOnReplacementSession() {
    McpSyncClient replacement = mock(McpSyncClient.class);
    McpSchema.ListToolsResult toolsResult =
        McpSchema.ListToolsResult.builder(
                ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
            .build();
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient, replacement);
    when(mockMcpSyncClient.listTools()).thenReturn(toolsResult);
    when(mockMcpSyncClient.callTool(any()))
        .thenThrow(new McpTransportSessionNotFoundException("sess-1"));
    when(replacement.callTool(any()))
        .thenReturn(
            McpSchema.CallToolResult.builder(ImmutableList.of(new McpSchema.TextContent("ok")))
                .build());
    when(replacement.listTools()).thenReturn(toolsResult);
    try (McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper())) {
      BaseTool tool = getOnlyElement(toolset.getTools(mockReadonlyContext).toList().blockingGet());
      assertThat(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");

      List<BaseTool> nextTurnTools = toolset.getTools(mockReadonlyContext).toList().blockingGet();

      assertThat(nextTurnTools).hasSize(1);
    }

    verify(mockMcpSessionManager, times(2)).createSession();
    verify(mockMcpSyncClient).listTools();
    verify(replacement).listTools();
    verify(mockMcpSyncClient, timeout(5_000)).close();
    verify(replacement).close();
  }

  @Test
  public void getTools_afterUnannotatedToolMarkedFailed_replacesSessionBeforeListing() {
    McpSyncClient replacement = mock(McpSyncClient.class);
    McpSchema.InitializeResult initResult =
        McpSchema.InitializeResult.builder(
                "2025-06-18",
                McpSchema.ServerCapabilities.builder().build(),
                McpSchema.Implementation.builder("server", "1.0").build())
            .build();
    McpSchema.ListToolsResult toolsResult =
        McpSchema.ListToolsResult.builder(
                ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
            .build();
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient, replacement);
    when(mockMcpSyncClient.getCurrentInitializationResult()).thenReturn(initResult);
    when(mockMcpSyncClient.listTools()).thenReturn(toolsResult);
    when(mockMcpSyncClient.callTool(any())).thenThrow(new IllegalStateException("HTTP 404"));
    when(mockMcpSyncClient.ping()).thenThrow(new IllegalStateException("HTTP 404"));
    when(replacement.listTools()).thenReturn(toolsResult);
    try (McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper())) {
      BaseTool tool = getOnlyElement(toolset.getTools(mockReadonlyContext).toList().blockingGet());
      tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
          .test()
          .awaitDone(5, SECONDS)
          .assertError(IllegalStateException.class);
      verify(mockMcpSessionManager).createSession();

      List<BaseTool> nextTurnTools = toolset.getTools(mockReadonlyContext).toList().blockingGet();

      assertThat(nextTurnTools).hasSize(1);
      verify(mockMcpSyncClient, timeout(5_000)).close();
    }

    verify(mockMcpSessionManager, times(2)).createSession();
    verify(mockMcpSyncClient).listTools();
    verify(replacement).listTools();
    verify(replacement).close();
  }

  @Test
  public void close_afterListToolsRebuiltSession_reusesSingleHolderAndStopsOldTools() {
    McpSyncClient rebuiltClient = mock(McpSyncClient.class);
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient, rebuiltClient);
    McpSchema.ListToolsResult toolsResult =
        McpSchema.ListToolsResult.builder(
                ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
            .build();
    when(mockMcpSyncClient.listTools())
        .thenReturn(toolsResult)
        .thenThrow(new IllegalStateException("connection lost"));
    when(rebuiltClient.listTools()).thenReturn(toolsResult);
    RuntimeException dismissal = new RuntimeException("MCP session with server terminated");
    when(rebuiltClient.callTool(any())).thenThrow(dismissal);
    McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper());
    BaseTool oldTool = getOnlyElement(toolset.getTools(mockReadonlyContext).toList().blockingGet());
    var unused = toolset.getTools(mockReadonlyContext).toList().blockingGet();

    verify(mockMcpSyncClient, timeout(5_000)).close();
    toolset.close();

    oldTool
        .runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(dismissal);
    verify(mockMcpSessionManager, times(2)).createSession();
    verify(mockMcpSyncClient).close();
    verify(rebuiltClient).close();
  }

  @Test
  public void close_afterMultipleReplacements_closesEverySession() {
    McpSyncClient client1 = mock(McpSyncClient.class);
    McpSyncClient client2 = mock(McpSyncClient.class);
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient, client1, client2);
    when(mockMcpSyncClient.listTools())
        .thenReturn(
            McpSchema.ListToolsResult.builder(
                    ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
                .build());
    when(mockMcpSyncClient.callTool(any()))
        .thenThrow(new McpTransportSessionNotFoundException("sess-0"));
    when(client1.callTool(any()))
        .thenReturn(
            McpSchema.CallToolResult.builder(ImmutableList.of(new McpSchema.TextContent("s1")))
                .build())
        .thenThrow(new McpTransportSessionNotFoundException("sess-1"));
    when(client2.callTool(any()))
        .thenReturn(
            McpSchema.CallToolResult.builder(ImmutableList.of(new McpSchema.TextContent("s2")))
                .build());
    try (McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper())) {
      BaseTool tool = getOnlyElement(toolset.getTools(mockReadonlyContext).toList().blockingGet());

      assertThat(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
      verify(mockMcpSyncClient, timeout(5_000)).close();
      assertThat(tool.runAsync(ImmutableMap.of(), mock(ToolContext.class)).blockingGet())
          .containsKey("text_output");
      verify(client1, timeout(5_000)).close();
      verify(client2, never()).close();
    }

    verify(mockMcpSessionManager, times(3)).createSession();
    verify(mockMcpSyncClient).close();
    verify(client1).close();
    verify(client2).close();
  }

  @Test
  public void getTools_replacementThrowsIllegalArgumentException_failsFastWithoutRetrying() {
    IllegalArgumentException invalid = new IllegalArgumentException("bad connection params");
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient).thenThrow(invalid);
    when(mockMcpSyncClient.listTools()).thenThrow(new IllegalStateException("connection lost"));

    try (McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper())) {
      AtomicReference<Throwable> thrown = new AtomicReference<>();
      toolset
          .getTools(mockReadonlyContext)
          .test()
          .awaitDone(5, SECONDS)
          .assertError(error -> {
            thrown.set(error);
            return error instanceof McpToolsetException.McpToolLoadingException;
          });
      assertThat(thrown.get()).hasMessageThat().contains("Invalid argument");
      assertThat(thrown.get()).hasCauseThat().isSameInstanceAs(invalid);
    }

    verify(mockMcpSessionManager, times(2)).createSession();
  }

  @Test
  public void getTools_replacementFailure_preservesDirectCauseInLoadingException() {
    IllegalStateException serverDown = new IllegalStateException("server down");
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient).thenThrow(serverDown);
    when(mockMcpSyncClient.listTools()).thenThrow(new IllegalStateException("connection lost"));

    try (McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper())) {
      AtomicReference<Throwable> thrown = new AtomicReference<>();
      toolset
          .getTools(mockReadonlyContext)
          .test()
          .awaitDone(5, SECONDS)
          .assertError(error -> {
            thrown.set(error);
            return error instanceof McpToolsetException.McpToolLoadingException;
          });
      assertThat(thrown.get()).hasCauseThat().isSameInstanceAs(serverDown);
    }

    verify(mockMcpSessionManager, times(3)).createSession();
  }

  @Test
  public void getTools_closedDuringRetryBackoff_doesNotReopenNewSession() throws Exception {
    TestScheduler testScheduler = new TestScheduler();
    CountDownLatch backoffScheduled = new CountDownLatch(1);
    Scheduler spyScheduler =
        new Scheduler() {
          @Override
          public Worker createWorker() {
            Worker delegate = testScheduler.createWorker();
            return new Worker() {
              @Override
              public Disposable schedule(Runnable run, long delay, TimeUnit unit) {
                Disposable disposable = delegate.schedule(run, delay, unit);
                if (delay > 0) {
                  backoffScheduled.countDown();
                }
                return disposable;
              }

              @Override
              public void dispose() {
                delegate.dispose();
              }

              @Override
              public boolean isDisposed() {
                return delegate.isDisposed();
              }
            };
          }
        };
    var previousHandler = RxJavaPlugins.getComputationSchedulerHandler();
    RxJavaPlugins.setComputationSchedulerHandler(ignored -> spyScheduler);
    McpSyncClient leakedClient = mock(McpSyncClient.class);
    when(mockMcpSessionManager.createSession()).thenReturn(mockMcpSyncClient, leakedClient);
    when(mockMcpSyncClient.listTools()).thenThrow(new IllegalStateException("connection lost"));

    McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper());
    try {
      var observer = toolset.getTools(mockReadonlyContext).test();
      assertThat(backoffScheduled.await(5, SECONDS)).isTrue();
      // Close deterministically while the 100ms retry timer is pending.
      toolset.close();
      testScheduler.advanceTimeBy(100, MILLISECONDS);

      observer
          .awaitDone(5, SECONDS)
          .assertError(error ->
              error instanceof IllegalStateException
                  && error.getMessage().contains("MCP toolset is closed"));
      verify(mockMcpSessionManager).createSession();
      verify(leakedClient, never()).listTools();
    } finally {
      RxJavaPlugins.setComputationSchedulerHandler(previousHandler);
    }
  }

  @Test
  public void getTools_closedDuringReplacement_doesNotReopenNewSession() throws Exception {
    CountDownLatch replaceStarted = new CountDownLatch(1);
    CountDownLatch releaseReplace = new CountDownLatch(1);
    McpSyncClient lateReplacement = mock(McpSyncClient.class);
    when(mockMcpSessionManager.createSession())
        .thenReturn(mockMcpSyncClient)
        .thenAnswer(inv -> {
          replaceStarted.countDown();
          assertThat(releaseReplace.await(5, SECONDS)).isTrue();
          return lateReplacement;
        });
    McpSchema.ListToolsResult toolsResult =
        McpSchema.ListToolsResult.builder(
                ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
            .build();
    when(mockMcpSyncClient.listTools()).thenReturn(toolsResult);
    McpSchema.InitializeResult initResult =
        McpSchema.InitializeResult.builder(
                "2025-06-18",
                McpSchema.ServerCapabilities.builder().build(),
                McpSchema.Implementation.builder("server", "1.0").build())
            .build();
    when(mockMcpSyncClient.getCurrentInitializationResult()).thenReturn(initResult);
    when(mockMcpSyncClient.callTool(any())).thenThrow(new IllegalStateException("HTTP 404"));
    when(mockMcpSyncClient.ping()).thenThrow(new IllegalStateException("HTTP 404"));

    McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper());
    BaseTool tool = getOnlyElement(toolset.getTools(mockReadonlyContext).toList().blockingGet());
    tool.runAsync(ImmutableMap.of(), mock(ToolContext.class))
        .test()
        .awaitDone(5, SECONDS)
        .assertError(IllegalStateException.class);

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<Throwable> loadError =
          executor.submit(() -> {
            try {
              var unused = toolset.getTools(mockReadonlyContext).toList().blockingGet();
              return null;
            } catch (Throwable t) {
              return t;
            }
          });
      assertThat(replaceStarted.await(5, SECONDS)).isTrue();
      toolset.close();
      releaseReplace.countDown();

      Throwable thrown = loadError.get(5, SECONDS);
      assertThat(thrown).isNotNull();
      verify(lateReplacement, timeout(5_000)).close();
      // Closing during replacement stops retries so no third session is opened.
      verify(mockMcpSessionManager, times(2)).createSession();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void getTools_concurrentInitWithSharedClient_doesNotCloseSharedClient() throws Exception {
    CountDownLatch bothEntered = new CountDownLatch(2);
    McpSchema.ListToolsResult toolsResult =
        McpSchema.ListToolsResult.builder(
                ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
            .build();
    when(mockMcpSessionManager.createSession())
        .thenAnswer(inv -> {
          bothEntered.countDown();
          assertThat(bothEntered.await(5, SECONDS)).isTrue();
          return mockMcpSyncClient;
        });
    when(mockMcpSyncClient.listTools()).thenReturn(toolsResult);

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try (McpToolset toolset = new McpToolset(mockMcpSessionManager, JsonBaseModel.getMapper())) {
      Future<List<BaseTool>> first =
          executor.submit(() -> toolset.getTools(mockReadonlyContext).toList().blockingGet());
      Future<List<BaseTool>> second =
          executor.submit(() -> toolset.getTools(mockReadonlyContext).toList().blockingGet());

      assertThat(first.get(5, SECONDS)).hasSize(1);
      assertThat(second.get(5, SECONDS)).hasSize(1);
      verify(mockMcpSyncClient, never()).close();
    } finally {
      executor.shutdownNow();
    }
    verify(mockMcpSyncClient).close();
  }

  @Test
  public void builder_nullConnectionParams_throwsNullPointerException() {
    McpToolset.Builder builder = McpToolset.builder();

    assertThrows(
        NullPointerException.class,
        () -> builder.connectionParams((StreamableHttpServerParameters) null));
  }

  @Test
  public void builder_withoutConnectionParams_throwsNullPointerException() {
    McpToolset.Builder builder = McpToolset.builder();

    NullPointerException exception = assertThrows(NullPointerException.class, builder::build);

    assertThat(exception).hasMessageThat().contains("Connection params must be set");
  }

  @Test
  public void resolveConnectionParameters_stdioServerParams_convertsToSdkServerParameters() {
    McpToolsetConfig config = new McpToolsetConfig();
    config.setStdioServerParams(StdioServerParameters.builder().command("my-command").build());

    Object resolved = McpToolset.resolveConnectionParameters(config);

    // Regression, Finding 1: this branch used to resolve to null (stdioServerParams was never
    // consulted), deferring the failure to an NPE in DefaultMcpTransportBuilder.build(null).
    assertThat(resolved).isInstanceOf(ServerParameters.class);
  }

  @Test
  public void resolveConnectionParameters_sseServerParams_passesThrough() {
    McpToolsetConfig config = new McpToolsetConfig();
    SseServerParameters sseParams =
        SseServerParameters.builder().url("http://localhost:8080").build();
    config.setSseServerParams(sseParams);

    assertThat(McpToolset.resolveConnectionParameters(config)).isSameInstanceAs(sseParams);
  }

  @Test
  public void resolveConnectionParameters_stdioConnectionParams_passesThrough() {
    McpToolsetConfig config = new McpToolsetConfig();
    StdioConnectionParameters connectionParams =
        StdioConnectionParameters.builder()
            .serverParams(StdioServerParameters.builder().command("my-command").build())
            .build();
    config.setStdioConnectionParams(connectionParams);

    assertThat(McpToolset.resolveConnectionParameters(config)).isSameInstanceAs(connectionParams);
  }

  @Test
  public void resolveConnectionParameters_nothingSet_throwsIllegalStateException() {
    assertThrows(
        IllegalStateException.class,
        () -> McpToolset.resolveConnectionParameters(new McpToolsetConfig()));
  }
}
