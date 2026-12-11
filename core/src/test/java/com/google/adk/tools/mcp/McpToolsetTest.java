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
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
import java.util.List;
import java.util.Map;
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

  @Test
  public void headerProvider_listsAndCallsToolsOnSessionForEachUsersHeaders() {
    McpSyncClient aliceSession = mock(McpSyncClient.class);
    McpSyncClient bobSession = mock(McpSyncClient.class);
    ImmutableMap<String, String> aliceHeaders = ImmutableMap.of("Authorization", "Bearer alice");
    ImmutableMap<String, String> bobHeaders = ImmutableMap.of("Authorization", "Bearer bob");
    McpSchema.ListToolsResult toolList =
        McpSchema.ListToolsResult.builder(
                ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
            .build();
    when(mockMcpSessionManager.supportsHeaders()).thenReturn(true);
    when(mockMcpSessionManager.createSession(aliceHeaders)).thenReturn(aliceSession);
    when(mockMcpSessionManager.createSession(bobHeaders)).thenReturn(bobSession);
    when(aliceSession.listTools()).thenReturn(toolList);
    when(bobSession.callTool(any())).thenReturn(textResult("{\"user\": \"bob\"}"));

    McpToolset toolset =
        McpToolset.builder()
            .mcpSessionManager(mockMcpSessionManager)
            .headerProvider(
                context -> ImmutableMap.of("Authorization", "Bearer " + context.userId()))
            .build();
    BaseTool tool =
        getOnlyElement(toolset.getTools(readonlyContextFor("alice")).toList().blockingGet());
    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), toolContextFor("bob")).blockingGet();

    // Tools listed for one user still call the server with the caller's own headers.
    assertThat(result)
        .containsExactly("text_output", ImmutableList.of(ImmutableMap.of("user", "bob")));
    verify(aliceSession).listTools();
    verify(aliceSession, never()).callTool(any());
    verify(bobSession).callTool(any());
    verify(mockMcpSessionManager, never()).createSession();
  }

  @Test
  public void headerProvider_reusesSessionForSameHeaders() {
    ImmutableMap<String, String> headers = ImmutableMap.of("Authorization", "Bearer alice");
    when(mockMcpSessionManager.supportsHeaders()).thenReturn(true);
    when(mockMcpSessionManager.createSession(headers)).thenReturn(mockMcpSyncClient);
    when(mockMcpSyncClient.listTools())
        .thenReturn(
            McpSchema.ListToolsResult.builder(
                    ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
                .build());
    when(mockMcpSyncClient.callTool(any())).thenReturn(textResult("ok"));
    McpToolset toolset =
        McpToolset.builder()
            .mcpSessionManager(mockMcpSessionManager)
            .headerProvider(context -> headers)
            .build();

    BaseTool tool =
        getOnlyElement(toolset.getTools(readonlyContextFor("alice")).toList().blockingGet());
    toolset.getTools(readonlyContextFor("alice")).toList().blockingGet();
    tool.runAsync(ImmutableMap.of(), toolContextFor("alice")).blockingGet();

    verify(mockMcpSessionManager).createSession(headers);
    verify(mockMcpSyncClient, times(2)).listTools();
    verify(mockMcpSyncClient).callTool(any());
  }

  @Test
  public void headerProvider_failedCallRetriesOnNewSessionWithSameHeaders() {
    ImmutableMap<String, String> headers = ImmutableMap.of("Authorization", "Bearer alice");
    McpSyncClient brokenSession = mock(McpSyncClient.class);
    McpSyncClient freshSession = mock(McpSyncClient.class);
    when(mockMcpSessionManager.supportsHeaders()).thenReturn(true);
    when(mockMcpSessionManager.createSession(headers)).thenReturn(brokenSession, freshSession);
    when(brokenSession.listTools())
        .thenReturn(
            McpSchema.ListToolsResult.builder(
                    ImmutableList.of(McpSchema.Tool.builder("tool1", jsonMapper, "{}").build()))
                .build());
    when(brokenSession.callTool(any())).thenThrow(new RuntimeException("connection reset"));
    when(freshSession.callTool(any())).thenReturn(textResult("ok"));
    McpToolset toolset =
        McpToolset.builder()
            .mcpSessionManager(mockMcpSessionManager)
            .headerProvider(context -> headers)
            .build();
    BaseTool tool =
        getOnlyElement(toolset.getTools(readonlyContextFor("alice")).toList().blockingGet());

    Map<String, Object> result =
        tool.runAsync(ImmutableMap.of(), toolContextFor("alice")).blockingGet();

    assertThat(result)
        .containsExactly("text_output", ImmutableList.of(ImmutableMap.of("text", "ok")));
    verify(brokenSession).close();
    verify(freshSession).callTool(any());
    verify(mockMcpSessionManager, never()).createSession();
  }

  @Test
  public void headerProvider_close_closesEveryUsersSession() {
    McpSyncClient aliceSession = mock(McpSyncClient.class);
    McpSyncClient bobSession = mock(McpSyncClient.class);
    McpSchema.ListToolsResult noTools =
        McpSchema.ListToolsResult.builder(ImmutableList.of()).build();
    when(mockMcpSessionManager.supportsHeaders()).thenReturn(true);
    when(mockMcpSessionManager.createSession(ImmutableMap.of("X-User", "alice")))
        .thenReturn(aliceSession);
    when(mockMcpSessionManager.createSession(ImmutableMap.of("X-User", "bob")))
        .thenReturn(bobSession);
    when(aliceSession.listTools()).thenReturn(noTools);
    when(bobSession.listTools()).thenReturn(noTools);
    McpToolset toolset =
        McpToolset.builder()
            .mcpSessionManager(mockMcpSessionManager)
            .headerProvider(context -> ImmutableMap.of("X-User", context.userId()))
            .build();
    toolset.getTools(readonlyContextFor("alice")).toList().blockingGet();
    toolset.getTools(readonlyContextFor("bob")).toList().blockingGet();

    toolset.close();

    verify(aliceSession).close();
    verify(bobSession).close();
  }

  @Test
  public void headerProvider_stdioConnection_usesOneSessionWithoutCallingProvider() {
    when(mockMcpSessionManager.supportsHeaders()).thenReturn(false);
    when(mockMcpSessionManager.createSession(ImmutableMap.of())).thenReturn(mockMcpSyncClient);
    when(mockMcpSyncClient.listTools())
        .thenReturn(McpSchema.ListToolsResult.builder(ImmutableList.of()).build());
    McpToolset toolset =
        McpToolset.builder()
            .mcpSessionManager(mockMcpSessionManager)
            .headerProvider(
                context -> {
                  throw new AssertionError("provider should not be called for stdio");
                })
            .build();

    toolset.getTools(readonlyContextFor("alice")).toList().blockingGet();
    toolset.getTools(readonlyContextFor("bob")).toList().blockingGet();

    verify(mockMcpSessionManager).createSession(ImmutableMap.of());
  }

  private static McpSchema.CallToolResult textResult(String text) {
    return McpSchema.CallToolResult.builder(
            ImmutableList.of(McpSchema.TextContent.builder(text).build()))
        .build();
  }

  private static ReadonlyContext readonlyContextFor(String userId) {
    ReadonlyContext context = mock(ReadonlyContext.class);
    when(context.userId()).thenReturn(userId);
    return context;
  }

  private static ToolContext toolContextFor(String userId) {
    ToolContext context = mock(ToolContext.class);
    when(context.userId()).thenReturn(userId);
    return context;
  }
}
