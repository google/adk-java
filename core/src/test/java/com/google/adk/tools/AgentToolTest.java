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

package com.google.adk.tools;

import static com.google.adk.testing.TestUtils.createEvent;
import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createSubAgent;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Callbacks.AfterAgentCallback;
import com.google.adk.agents.ConfigAgentUtils.ConfigurationException;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.agents.RunConfig.ToolExecutionMode;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.artifacts.ListArtifactsResponse;
import com.google.adk.events.Event;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.Plugin;
import com.google.adk.plugins.PluginManager;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.SessionKey;
import com.google.adk.testing.RecordingScheduler;
import com.google.adk.testing.TestBaseAgent;
import com.google.adk.testing.TestLlm;
import com.google.adk.utils.ComponentRegistry;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.ExecutableCode;
import com.google.genai.types.FileData;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Language;
import com.google.genai.types.Outcome;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link AgentTool}. */
@RunWith(JUnit4.class)
public final class AgentToolTest {

  @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

  private InMemorySessionService sessionService;

  @Before
  public void setUp() {
    sessionService = new InMemorySessionService();
  }

  @Test
  public void create_withATaskAgent_throws() {
    LlmAgent task =
        LlmAgent.builder()
            .name("booker")
            .model(createTestLlm(LlmResponse.builder().build()))
            .mode(AgentMode.TASK)
            .build();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> AgentTool.create(task));

    assertThat(e).hasMessageThat().contains("can't run the task agent 'booker'");
  }

  @Test
  public void fromConfig_withRegisteredAgent_returnsAgentTool() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("registered_agent")
            .description("registered agent description")
            .build();
    ComponentRegistry.getInstance().register("registered_agent", testAgent);

    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("code", "registered_agent"));
    args.put("skipSummarization", true);

    BaseTool.ToolConfig config = new BaseTool.ToolConfig();
    config.setArgs(args);

    BaseTool tool = AgentTool.fromConfig(config.args(), "/unused/config.yaml");

    assertThat(tool).isInstanceOf(AgentTool.class);
    assertThat(tool.name()).isEqualTo("registered_agent");
    assertThat(tool.description()).isEqualTo("registered agent description");
  }

  @Test
  public void fromConfig_missingAgentArg_throwsConfigurationException() {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("skipSummarization", true);

    BaseTool.ToolConfig config = new BaseTool.ToolConfig();
    config.setArgs(args);

    ConfigurationException exception =
        assertThrows(
            ConfigurationException.class,
            () -> AgentTool.fromConfig(config.args(), "/unused/config.yaml"));
    assertThat(exception).hasMessageThat().contains("AgentTool config requires 'agent' argument.");
  }

  @Test
  public void fromConfig_invalidAgentRef_throwsConfigurationException() {
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("code", "non_existent_agent"));

    BaseTool.ToolConfig config = new BaseTool.ToolConfig();
    config.setArgs(args);

    ConfigurationException exception =
        assertThrows(
            ConfigurationException.class,
            () -> AgentTool.fromConfig(config.args(), "/unused/config.yaml"));
    assertThat(exception).hasMessageThat().contains("Failed to resolve subagent");
  }

  @Test
  public void fromConfig_withSkipSummarizationTrue_setsSkipSummarizationAction() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("registered_agent_skip")
            .description("registered agent description")
            .build();
    ComponentRegistry.getInstance().register("registered_agent_skip", testAgent);
    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("code", "registered_agent_skip"));
    args.put("skipSummarization", true);
    BaseTool.ToolConfig config = new BaseTool.ToolConfig();
    config.setArgs(args);
    ToolContext toolContext = createToolContext(testAgent);
    BaseTool tool = AgentTool.fromConfig(config.args(), "/unused/config.yaml");

    Map<String, Object> unused =
        tool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(toolContext.actions().skipSummarization()).hasValue(true);
  }

  @Test
  public void fromConfig_withRelativeConfigPath_returnsAgentTool() throws Exception {
    Path agentDir = tempFolder.newFolder("relative_agent_dir").toPath();
    Path subAgentFile = agentDir.resolve("sub_agent.yaml");
    Files.writeString(
        subAgentFile,
        """
        agent_class: LlmAgent
        name: sub_agent
        description: Sub-agent loaded from relative path
        instruction: You are a helpful sub-agent.
        """);
    Path rootConfigFile = agentDir.resolve("root_agent.yaml");

    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("configPath", "sub_agent.yaml"));

    BaseTool tool = AgentTool.fromConfig(args, rootConfigFile.toAbsolutePath().toString());

    assertThat(tool).isInstanceOf(AgentTool.class);
    assertThat(tool.name()).isEqualTo("sub_agent");
    assertThat(tool.description()).isEqualTo("Sub-agent loaded from relative path");
  }

  @Test
  public void fromConfig_withInBoundsDotDotConfigPath_returnsAgentTool() throws Exception {
    Path agentDir = tempFolder.newFolder("inbounds_agent_dir").toPath();
    Path childDir = Files.createDirectory(agentDir.resolve("child"));
    Path subAgentFile = childDir.resolve("nested_agent.yaml");
    Files.writeString(
        subAgentFile,
        """
        agent_class: LlmAgent
        name: nested_agent
        description: Nested sub-agent
        instruction: You are a nested sub-agent.
        """);
    Path rootConfigFile = agentDir.resolve("root_agent.yaml");

    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("configPath", "child/../child/nested_agent.yaml"));

    BaseTool tool = AgentTool.fromConfig(args, rootConfigFile.toAbsolutePath().toString());

    assertThat(tool).isInstanceOf(AgentTool.class);
    assertThat(tool.name()).isEqualTo("nested_agent");
  }

  @Test
  public void fromConfig_withTraversalConfigPath_throwsConfigurationException() throws Exception {
    Path outsideFile = tempFolder.newFile("outside_agent.yaml").toPath();
    Files.writeString(
        outsideFile,
        """
        agent_class: LlmAgent
        name: outside_agent
        description: Outside agent
        instruction: Outside instruction
        """);
    Path agentDir = tempFolder.newFolder("nested", "agent_dir").toPath();
    Path rootConfigFile = agentDir.resolve("root_agent.yaml");

    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("configPath", "../../outside_agent.yaml"));

    ConfigurationException exception =
        assertThrows(
            ConfigurationException.class,
            () -> AgentTool.fromConfig(args, rootConfigFile.toAbsolutePath().toString()));

    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");
  }

  @Test
  public void fromConfig_withAbsoluteConfigPath_throwsConfigurationException() throws Exception {
    Path agentDir = tempFolder.newFolder("abs_agent_dir").toPath();
    Path subAgentFile = agentDir.resolve("sub_agent.yaml");
    Files.writeString(
        subAgentFile,
        """
        agent_class: LlmAgent
        name: sub_agent
        description: Sub-agent
        instruction: Sub-agent instruction
        """);
    Path rootConfigFile = agentDir.resolve("root_agent.yaml");

    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("configPath", subAgentFile.toAbsolutePath().toString()));

    ConfigurationException exception =
        assertThrows(
            ConfigurationException.class,
            () -> AgentTool.fromConfig(args, rootConfigFile.toAbsolutePath().toString()));

    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains("Absolute paths are not allowed in config_path");
  }

  @Test
  public void fromConfig_withSymlinkEscapeConfigPath_throwsConfigurationException()
      throws Exception {
    Path outsideFile = tempFolder.newFile("outside_secret_agent.yaml").toPath();
    Files.writeString(
        outsideFile,
        """
        agent_class: LlmAgent
        name: outside_secret_agent
        description: Outside secret agent
        instruction: Secret instruction
        """);
    Path agentDir = tempFolder.newFolder("symlink_agent_dir").toPath();
    Path symlinkPath = agentDir.resolve("escape_agent.yaml");
    Files.createSymbolicLink(symlinkPath, outsideFile);
    Path rootConfigFile = agentDir.resolve("root_agent.yaml");

    BaseTool.ToolArgsConfig args = new BaseTool.ToolArgsConfig();
    args.put("agent", ImmutableMap.of("configPath", "escape_agent.yaml"));

    ConfigurationException exception =
        assertThrows(
            ConfigurationException.class,
            () -> AgentTool.fromConfig(args, rootConfigFile.toAbsolutePath().toString()));

    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");
  }

  @Test
  public void declaration_withInputSchema_returnsDeclarationWithSchema() {
    Schema inputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("is_magic", Schema.builder().type("BOOLEAN").build()))
            .required(ImmutableList.of("is_magic"))
            .build();
    AgentTool agentTool =
        AgentTool.create(
            createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
                .name("agent_name")
                .description("agent description")
                .inputSchema(inputSchema)
                .build());

    FunctionDeclaration declaration = agentTool.declaration().get();

    assertThat(declaration)
        .isEqualTo(
            FunctionDeclaration.builder()
                .name("agent_name")
                .description("agent description")
                .parameters(inputSchema)
                .build());
  }

  @Test
  public void declaration_withoutInputSchema_returnsDeclarationWithRequestParameter() {
    AgentTool agentTool =
        AgentTool.create(
            createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
                .name("agent_name")
                .description("agent description")
                .build());

    FunctionDeclaration declaration = agentTool.declaration().get();

    assertThat(declaration)
        .isEqualTo(
            FunctionDeclaration.builder()
                .name("agent_name")
                .description("agent description")
                .parameters(
                    Schema.builder()
                        .type("OBJECT")
                        .properties(
                            ImmutableMap.of("request", Schema.builder().type("STRING").build()))
                        .required(ImmutableList.of("request"))
                        .build())
                .build());
  }

  @Test
  public void call_withInputSchema_invalidInput_throwsException() throws Exception {
    Schema inputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "is_magic",
                    Schema.builder().type("BOOLEAN").build(),
                    "name",
                    Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("is_magic", "name"))
            .build();
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("agent_name")
            .description("agent description")
            .inputSchema(inputSchema)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    agentTool.runAsync(
                        ImmutableMap.of("is_magic", true, "name_invalid", "test_name"),
                        toolContext)))
        .hasMessageThat()
        .contains("Input arg: name_invalid does not match agent input schema");
    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    agentTool.runAsync(
                        ImmutableMap.of("is_magic", "invalid_type", "name", "test_name"),
                        toolContext)))
        .hasMessageThat()
        .contains("Input arg: is_magic does not match agent input schema");
    assertThat(
            assertThrows(
                IllegalArgumentException.class,
                () -> agentTool.runAsync(ImmutableMap.of("is_magic", true), toolContext)))
        .hasMessageThat()
        .contains("Input args does not contain required name");
  }

  @Test
  public void call_withOutputSchema_invalidOutput_throwsException() throws Exception {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "is_valid",
                    Schema.builder().type("BOOLEAN").build(),
                    "message",
                    Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("is_valid", "message"))
            .build();
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(
                            Content.fromParts(
                                Part.fromText(
                                    "{\"is_valid\": \"invalid type\", "
                                        + "\"message\": \"success\"}")))
                        .build()))
            .name("agent_name")
            .description("agent description")
            .outputSchema(outputSchema)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                agentTool.runAsync(ImmutableMap.of("request", "test"), toolContext).blockingGet());
    assertThat(exception)
        .hasMessageThat()
        .contains("Output arg: is_valid does not match agent output schema");
  }

  @Test
  public void call_withArrayOutputSchema_returnsTheListAsResult() throws Exception {
    Schema outputSchema =
        Schema.builder().type("ARRAY").items(Schema.builder().type("STRING").build()).build();
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(Content.fromParts(Part.fromText("[\"a\",\"b\"]")))
                        .build()))
            .name("agent_name")
            .description("agent description")
            .outputSchema(outputSchema)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "test"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", ImmutableList.of("a", "b"));
  }

  @Test
  public void call_withInputAndOutputSchema_successful() throws Exception {
    Schema inputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("is_magic", Schema.builder().type("BOOLEAN").build()))
            .required(ImmutableList.of("is_magic"))
            .build();
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "is_valid",
                    Schema.builder().type("BOOLEAN").build(),
                    "message",
                    Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("is_valid", "message"))
            .build();
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(
                            Content.fromParts(
                                Part.fromText(
                                    "{\"is_valid\": true, " + "\"message\": \"success\"}")))
                        .build()))
            .name("agent_name")
            .description("agent description")
            .inputSchema(inputSchema)
            .outputSchema(outputSchema)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("is_magic", true), toolContext).blockingGet();

    assertThat(result).containsExactly("is_valid", true, "message", "success");
  }

  @Test
  public void call_withoutSchema_returnsConcatenatedTextFromLastEvent() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    Flowable.just(
                        LlmResponse.builder()
                            .content(Content.fromParts(Part.fromText("Partial response")))
                            .partial(true)
                            .build()),
                    Flowable.just(
                        LlmResponse.builder()
                            .content(
                                Content.fromParts(
                                    Part.fromText("First text part. "),
                                    Part.fromText("Second text part.")))
                            .build())))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "First text part. Second text part.");
  }

  @Test
  public void call_treeWithATaskAgent_runsTheTaskAndReturnsTheReply() {
    TestLlm workerModel =
        TestLlm.create(
            createFunctionCallLlmResponse(
                "f1", "finish_task", ImmutableMap.of("result", "worked")));
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(workerModel)
            .mode(AgentMode.TASK)
            .build();
    TestLlm coordinatorModel =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "do it")),
            createTextLlmResponse("coordinator done"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(coordinatorModel)
            .subAgents(worker)
            .build();
    AgentTool agentTool = AgentTool.create(coordinator);

    Map<String, Object> result =
        agentTool
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    assertThat(result).containsExactly("result", "coordinator done");
    assertThat(workerModel.getRequests()).hasSize(1);
    assertThat(coordinatorModel.getLastRequest().contents().toString()).contains("worked");
  }

  @Test
  public void call_treeWhoseTaskAsksTheUser_returnsAnError() {
    TestLlm workerModel = TestLlm.create(createTextLlmResponse("Which city?"));
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(workerModel)
            .mode(AgentMode.TASK)
            .build();
    TestLlm coordinatorModel =
        TestLlm.create(
            createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "do it")),
            createTextLlmResponse("coordinator done"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(coordinatorModel)
            .subAgents(worker)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // As in Python, the nested session is discarded, so the task can't resume.
    assertThat(result.get("error").toString()).contains("[worker]");
    assertThat(coordinatorModel.getRequests()).hasSize(1);
  }

  @Test
  public void call_treeWithATaskInASequence_runsItAsAnAgentWithoutAMode() {
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(TestLlm.create(createTextLlmResponse("Step 1 done.")))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .description("Finishes.")
            .model(TestLlm.create(createTextLlmResponse("All done.")))
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "x1", "transfer_to_agent", ImmutableMap.of("agent_name", "steps"))))
            .subAgents(SequentialAgent.builder().name("steps").subAgents(worker, helper).build())
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // Without a delegation call the task gets no finish_task, so its reply is just a step.
    assertThat(result).containsExactly("result", "All done.");
  }

  @Test
  public void call_treeWhoseTaskHandsOffToItsHelper_returnsTheDelegatorsReply() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .description("Helps.")
            .model(TestLlm.create(createTextLlmResponse("Helper here.")))
            .build();
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "x1", "transfer_to_agent", ImmutableMap.of("agent_name", "helper"))))
            .mode(AgentMode.TASK)
            .subAgents(helper)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "go")),
                    createTextLlmResponse("Root done.")))
            .subAgents(worker)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    assertThat(result).containsExactly("result", "Root done.");
  }

  @Test
  public void call_treeWhoseTaskHandsBackToItsDelegator_returnsTheDelegatorsReply() {
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "x1", "transfer_to_agent", ImmutableMap.of("agent_name", "coordinator"))))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "t1", "worker", ImmutableMap.of("request", "do it")),
                    createTextLlmResponse("Taken over."),
                    createTextLlmResponse("Root done.")))
            .subAgents(worker)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // The coordinator takes over as the handoff target, then answers as the delegator.
    assertThat(result).containsExactly("result", "Root done.");
  }

  @Test
  public void call_treeWhoseTaskFailsWithAnExecutionError_returnsTheError() {
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(
                TestLlm.create(
                    LlmResponse.builder()
                        .errorCode(new FinishReason("INTERNAL"))
                        .errorMessage("backend broke")
                        .build()))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "t1", "worker", ImmutableMap.of("request", "do it")),
                    createTextLlmResponse("Coordinator saw failure.")))
            .subAgents(worker)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // The failed task does not wait on the user, so the run reports its error.
    assertThat(result).containsExactly("result", "backend broke");
  }

  @Test
  public void call_treeWhoseTaskFailsBesideAnotherDelegation_returnsTheFailedTasksError() {
    LlmAgent first =
        LlmAgent.builder()
            .name("first")
            .description("Does part one.")
            .model(
                TestLlm.create(
                    LlmResponse.builder()
                        .errorCode(new FinishReason("INTERNAL"))
                        .errorMessage("first broke")
                        .build()))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent second =
        LlmAgent.builder()
            .name("second")
            .description("Does part two.")
            .model(TestLlm.create(createTextLlmResponse("Which part?")))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    LlmResponse.builder()
                        .content(
                            Content.builder()
                                .role("model")
                                .parts(
                                    Part.builder()
                                        .functionCall(
                                            FunctionCall.builder()
                                                .id("t1")
                                                .name("first")
                                                .args(ImmutableMap.of("request", "a"))
                                                .build())
                                        .build(),
                                    Part.builder()
                                        .functionCall(
                                            FunctionCall.builder()
                                                .id("t2")
                                                .name("second")
                                                .args(ImmutableMap.of("request", "b"))
                                                .build())
                                        .build())
                                .build())
                        .build()))
            .subAgents(first, second)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // The failure stops the run, so the other delegation is not reported as waiting.
    assertThat(result).containsExactly("result", "first broke");
  }

  @Test
  public void call_treeWhoseNestedTaskFails_returnsItsError() {
    LlmAgent subworker =
        LlmAgent.builder()
            .name("subworker")
            .description("Does the detail.")
            .model(
                TestLlm.create(
                    LlmResponse.builder()
                        .errorCode(new FinishReason("INTERNAL"))
                        .errorMessage("subworker broke")
                        .build()))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent lead =
        LlmAgent.builder()
            .name("lead")
            .description("Leads the work.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "s1", "subworker", ImmutableMap.of("request", "detail"))))
            .mode(AgentMode.TASK)
            .subAgents(subworker)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("t1", "lead", ImmutableMap.of("request", "go"))))
            .subAgents(lead)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    assertThat(result).containsExactly("result", "subworker broke");
  }

  @Test
  public void call_treeWhoseTaskFailsAfterTheDelegatorsPreamble_returnsTheError() {
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(
                TestLlm.create(
                    LlmResponse.builder()
                        .errorCode(new FinishReason("INTERNAL"))
                        .errorMessage("backend broke")
                        .build()))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    LlmResponse.builder()
                        .content(
                            Content.builder()
                                .role("model")
                                .parts(
                                    Part.fromText("Let me check with worker."),
                                    Part.builder()
                                        .functionCall(
                                            FunctionCall.builder()
                                                .id("t1")
                                                .name("worker")
                                                .args(ImmutableMap.of("request", "do it"))
                                                .build())
                                        .build())
                                .build())
                        .build()))
            .subAgents(worker)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // As a classic transfer does, the run reports the task's error, not the delegator's preamble.
    assertThat(result).containsExactly("result", "backend broke");
  }

  @Test
  public void call_treeWhoseTaskHelperFailsThenTheDelegatorAnswers_returnsTheDelegatorsReply() {
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .description("Helps.")
            .model(
                TestLlm.create(
                    LlmResponse.builder()
                        .errorCode(new FinishReason("INTERNAL"))
                        .errorMessage("helper broke")
                        .build()))
            .build();
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "x1", "transfer_to_agent", ImmutableMap.of("agent_name", "helper"))))
            .mode(AgentMode.TASK)
            .subAgents(helper)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("t1", "worker", ImmutableMap.of("request", "go")),
                    createTextLlmResponse("Root done.")))
            .subAgents(worker)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // The delegation call was answered, so the run went on past the failure.
    assertThat(result).containsExactly("result", "Root done.");
  }

  @Test
  public void call_treeWhoseAnsweredTaskFailedThenAnotherTaskAsks_returnsAnError() {
    LlmAgent worker =
        LlmAgent.builder()
            .name("worker")
            .description("Does the work.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "x1", "transfer_to_agent", ImmutableMap.of("agent_name", "coordinator"))))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent asker =
        LlmAgent.builder()
            .name("asker")
            .description("Asks.")
            .model(TestLlm.create(createTextLlmResponse("Which city?")))
            .mode(AgentMode.TASK)
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "t1", "worker", ImmutableMap.of("request", "do it")),
                    LlmResponse.builder()
                        .errorCode(new FinishReason("INTERNAL"))
                        .errorMessage("coordinator broke after handback")
                        .build(),
                    createFunctionCallLlmResponse("t2", "asker", ImmutableMap.of("request", "ask")),
                    createTextLlmResponse("Root done.")))
            .subAgents(worker, asker)
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    // The earlier failure's call was answered, so it doesn't hide the later task's wait.
    assertThat(result).doesNotContainKey("result");
    assertThat(result.get("error").toString()).contains("[asker]");
  }

  @Test
  public void call_treeWithModesWithAnUnansweredLongRunningCall_returnsAnError() {
    LongRunningFunctionTool tool =
        LongRunningFunctionTool.create(TestTools.class, "waitForApproval");
    LlmAgent agent =
        LlmAgent.builder()
            .name("approver")
            .description("Approves.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("lr1", tool.name(), ImmutableMap.of()),
                    createTextLlmResponse("Waiting for approval.")))
            .mode(AgentMode.CHAT)
            .tools(tool)
            .build();

    Map<String, Object> result =
        AgentTool.create(agent)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(agent))
            .blockingGet();

    assertThat(result.get("error").toString()).contains("[lr1]");
  }

  @Test
  public void call_treeWithModesWithALongRunningCallItsToolAnswers_returnsTheReply() {
    LongRunningFunctionTool tool = LongRunningFunctionTool.create(TestTools.class, "startJob");
    LlmAgent agent =
        LlmAgent.builder()
            .name("starter")
            .description("Starts jobs.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("lr1", tool.name(), ImmutableMap.of()),
                    createTextLlmResponse("Job started.")))
            .mode(AgentMode.CHAT)
            .tools(tool)
            .build();

    Map<String, Object> result =
        AgentTool.create(agent)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(agent))
            .blockingGet();

    assertThat(result).containsExactly("result", "Job started.");
  }

  @Test
  public void call_treeWithModesWhoseToolAsksForConfirmation_returnsAnError() {
    FunctionTool tool =
        FunctionTool.create(TestTools.class, "deleteItem", /* requireConfirmation= */ true);
    LlmAgent agent =
        LlmAgent.builder()
            .name("deleter")
            .description("Deletes.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("c1", tool.name(), ImmutableMap.of()),
                    createTextLlmResponse("Deleted.")))
            .mode(AgentMode.CHAT)
            .tools(tool)
            .build();

    Map<String, Object> result =
        AgentTool.create(agent)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(agent))
            .blockingGet();

    assertThat(result).containsKey("error");
  }

  @Test
  public void call_agentWithoutModesWithAnUnansweredLongRunningCall_returnsItsOutput() {
    LongRunningFunctionTool tool =
        LongRunningFunctionTool.create(TestTools.class, "waitForApproval");
    LlmAgent agent =
        LlmAgent.builder()
            .name("approver")
            .description("Approves.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("lr1", tool.name(), ImmutableMap.of()),
                    createTextLlmResponse("Waiting for approval.")))
            .tools(tool)
            .build();
    ToolContext toolContext = createToolContext(agent);

    Map<String, Object> result =
        AgentTool.create(agent)
            .runAsync(ImmutableMap.of("request", "go"), toolContext)
            .blockingGet();

    // Outside a workflow the tool returns the output, as ADK Kotlin and adk-python 1.x do.
    assertThat(result).containsExactly("result", "");
    assertThat(toolContext.actions().skipSummarization()).isEmpty();
  }

  @Test
  public void call_agentWithoutModesWhoseToolAsksForConfirmation_returnsItsOutput() {
    FunctionTool tool =
        FunctionTool.create(TestTools.class, "deleteItem", /* requireConfirmation= */ true);
    LlmAgent agent =
        LlmAgent.builder()
            .name("deleter")
            .description("Deletes.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse("c1", tool.name(), ImmutableMap.of()),
                    createTextLlmResponse("Deleted.")))
            .tools(tool)
            .build();

    Map<String, Object> result =
        AgentTool.create(agent)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(agent))
            .blockingGet();

    assertThat(result).containsExactly("result", "Deleted.");
  }

  /** Tools for the long-running and confirmation tests. */
  public static final class TestTools {
    private TestTools() {}

    public static Map<String, Object> waitForApproval() {
      return null;
    }

    public static Map<String, Object> startJob() {
      return ImmutableMap.of("status", "started");
    }

    public static Map<String, Object> deleteItem() {
      return ImmutableMap.of("status", "deleted");
    }
  }

  @Test
  public void call_skippingSummarizationWithATaskThatAsks_letsTheCallerSeeTheError() {
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "t1", "worker", ImmutableMap.of("request", "do it"))))
            .subAgents(
                LlmAgent.builder()
                    .name("worker")
                    .description("Does the work.")
                    .model(TestLlm.create(createTextLlmResponse("Which city?")))
                    .mode(AgentMode.TASK)
                    .build())
            .build();
    ToolContext toolContext = createToolContext(coordinator);

    var unused =
        AgentTool.create(coordinator, /* skipSummarization= */ true)
            .runAsync(ImmutableMap.of("request", "go"), toolContext)
            .blockingGet();

    // As in Python, the calling model, not the user, gets the error.
    assertThat(toolContext.actions().skipSummarization()).hasValue(false);
  }

  @Test
  public void call_treeWithASingleTurnAgent_runsItAsATool() {
    TestLlm helperModel = TestLlm.create(createTextLlmResponse("Paris"));
    LlmAgent helper =
        LlmAgent.builder()
            .name("helper")
            .description("Answers.")
            .model(helperModel)
            .mode(AgentMode.SINGLE_TURN)
            .build();
    TestLlm coordinatorModel =
        TestLlm.create(
            createFunctionCallLlmResponse("h1", "helper", ImmutableMap.of("request", "capital?")),
            createTextLlmResponse("coordinator done"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(coordinatorModel)
            .subAgents(helper)
            .build();

    // The caller's name need not be a valid app name.
    LlmAgent caller = LlmAgent.builder().name("front-desk").build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(caller))
            .blockingGet();

    assertThat(result).containsExactly("result", "coordinator done");
    assertThat(helperModel.getRequests()).hasSize(1);
    assertThat(coordinatorModel.getLastRequest().contents().toString()).contains("Paris");
  }

  @Test
  public void call_treeWithModesAndIncludePlugins_runsTheCallersPlugins() {
    AtomicBoolean callbackCalled = new AtomicBoolean(false);
    Plugin plugin =
        new Plugin() {
          @Override
          public String getName() {
            return "plugin";
          }

          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            callbackCalled.set(true);
            return Maybe.empty();
          }
        };
    TestLlm helperModel = TestLlm.create(createTextLlmResponse("Paris"));
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "h1", "helper", ImmutableMap.of("request", "capital?")),
                    createTextLlmResponse("coordinator done")))
            .subAgents(
                LlmAgent.builder()
                    .name("helper")
                    .description("Answers.")
                    .model(helperModel)
                    .mode(AgentMode.SINGLE_TURN)
                    .build())
            .build();
    Session session =
        sessionService
            .createSession("test-app", "test-user", (Map<String, Object>) null, "test-session")
            .blockingGet();
    ToolContext toolContext =
        ToolContext.builder(
                InvocationContext.builder()
                    .invocationId(InvocationContext.newInvocationContextId())
                    .agent(coordinator)
                    .session(session)
                    .sessionService(sessionService)
                    .pluginManager(new PluginManager(ImmutableList.of(plugin)))
                    .build())
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator, /* skipSummarization= */ false, /* includePlugins= */ true)
            .runAsync(ImmutableMap.of("request", "go"), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("result", "coordinator done");
    assertThat(callbackCalled.get()).isTrue();
    // The helper runs only on the workflow path, so the plugins reached that path.
    assertThat(helperModel.getRequests()).hasSize(1);
  }

  @Test
  public void create_treeWithModesAndADottedName_throws() {
    LlmAgent root =
        LlmAgent.builder()
            .name("root")
            .mode(AgentMode.CHAT)
            .subAgents(LlmAgent.builder().name("billing.desk").build())
            .build();

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> AgentTool.create(root));

    assertThat(error)
        .hasMessageThat()
        .isEqualTo(
            "Agents [billing.desk] run as workflow nodes, so their names must not contain '.'.");
  }

  @Test
  public void create_treeWithModesAndADottedRootName_throws() {
    LlmAgent root =
        LlmAgent.builder()
            .name("billing.root")
            .subAgents(modeAgent("worker", AgentMode.TASK))
            .build();

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> AgentTool.create(root));

    assertThat(error).hasMessageThat().contains("[billing.root]");
  }

  @Test
  public void create_treeWithModesUnderADottedAncestor_throws() {
    LlmAgent root =
        LlmAgent.builder().name("root").subAgents(modeAgent("worker", AgentMode.TASK)).build();
    LlmAgent unused = LlmAgent.builder().name("front.desk").subAgents(root).build();

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> AgentTool.create(root));

    // The agent also runs under its ancestors' node paths, so their names count too.
    assertThat(error).hasMessageThat().contains("[front.desk]");
  }

  @Test
  public void call_treeWithModesWhoseRootSetsOutputKey_writesTheCallersState() {
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "h1", "helper", ImmutableMap.of("request", "capital?")),
                    createTextLlmResponse("Paris it is")))
            .outputKey("answer")
            .subAgents(
                LlmAgent.builder()
                    .name("helper")
                    .description("Answers.")
                    .model(TestLlm.create(createTextLlmResponse("Paris")))
                    .mode(AgentMode.SINGLE_TURN)
                    .build())
            .build();
    ToolContext toolContext = createToolContext(coordinator);

    var unused =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), toolContext)
            .blockingGet();

    assertThat(toolContext.state()).containsEntry("answer", "Paris it is");
  }

  @Test
  public void call_treeWithModesWhoseRootHasAnOutputSchema_validatesTheReply() {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("city", Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("city"))
            .build();
    LlmAgent coordinator =
        LlmAgent.builder()
            .name("coordinator")
            .description("Coordinates.")
            .model(
                TestLlm.create(
                    createFunctionCallLlmResponse(
                        "h1", "helper", ImmutableMap.of("request", "capital?")),
                    createTextLlmResponse("{\"city\": \"Paris\"}")))
            .outputSchema(outputSchema)
            .subAgents(
                LlmAgent.builder()
                    .name("helper")
                    .description("Answers.")
                    .model(TestLlm.create(createTextLlmResponse("Paris")))
                    .mode(AgentMode.SINGLE_TURN)
                    .build())
            .build();

    Map<String, Object> result =
        AgentTool.create(coordinator)
            .runAsync(ImmutableMap.of("request", "go"), createToolContext(coordinator))
            .blockingGet();

    assertThat(result).containsExactly("city", "Paris");
  }

  @Test
  public void create_nonLlmAgentWithAModeBelow_throws() {
    SequentialAgent steps =
        SequentialAgent.builder()
            .name("steps")
            .subAgents(modeAgent("worker", AgentMode.TASK))
            .build();

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> AgentTool.create(steps));

    assertThat(error)
        .hasMessageThat()
        .isEqualTo("AgentTool runs agent modes only under an LlmAgent, but 'steps' is not one.");
  }

  @Test
  public void create_singleTurnAgent_throws() {
    LlmAgent agent = modeAgent("single", AgentMode.SINGLE_TURN);

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> AgentTool.create(agent));

    assertThat(error)
        .hasMessageThat()
        .isEqualTo("AgentTool can't run the single-turn agent 'single' as a root.");
  }

  private static LlmAgent modeAgent(String name, AgentMode mode) {
    return LlmAgent.builder().name(name).mode(mode).build();
  }

  @Test
  public void call_withThoughts_returnsOnlyNonThoughtText() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(
                    Content.builder()
                        .parts(
                            Part.fromText("Non-thought text 1. "),
                            Part.builder().text("This is a thought.").thought(true).build(),
                            Part.fromText("Non-thought text 2."))
                        .build())
                .build());
    LlmAgent testAgent =
        createTestAgentBuilder(testLlm).name("agent_name").description("agent description").build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "test"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "Non-thought text 1. Non-thought text 2.");
  }

  @Test
  public void call_codeExecutionResult_returnsItsOutput() throws Exception {
    Event answer =
        Event.builder()
            .id("answer")
            .invocationId("invocationId")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .codeExecutionResult(
                            CodeExecutionResult.builder()
                                .outcome(Outcome.Known.OUTCOME_OK)
                                .output("42\n")
                                .build())
                        .build()))
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", answer);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "42");
  }

  @Test
  public void call_executableCodeWithError_returnsTheCode() throws Exception {
    Event answer =
        Event.builder()
            .id("answer")
            .invocationId("invocationId")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .executableCode(
                            ExecutableCode.builder()
                                .language(Language.Known.PYTHON)
                                .code("print(6 * 7)")
                                .build())
                        .build()))
            .errorMessage("Model stopped")
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", answer);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "print(6 * 7)");
  }

  @Test
  public void call_textCodeAndOutput_setsCodeOnItsOwnLines() throws Exception {
    Event answer =
        Event.builder()
            .id("answer")
            .invocationId("invocationId")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.fromText("Computing:"),
                    Part.builder()
                        .executableCode(
                            ExecutableCode.builder()
                                .language(Language.Known.PYTHON)
                                .code("print(6 * 7)")
                                .build())
                        .build(),
                    Part.builder()
                        .codeExecutionResult(
                            CodeExecutionResult.builder()
                                .outcome(Outcome.Known.OUTCOME_OK)
                                .output("42\n")
                                .build())
                        .build(),
                    Part.fromText("The answer is "),
                    Part.fromText("42.")))
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", answer);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "Computing:\nprint(6 * 7)\n42\nThe answer is 42.");
  }

  @Test
  public void call_codeOutputWithSpaces_keepsAllButTrailingNewlines() throws Exception {
    Event answer =
        Event.builder()
            .id("answer")
            .invocationId("invocationId")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .codeExecutionResult(
                            CodeExecutionResult.builder()
                                .outcome(Outcome.Known.OUTCOME_OK)
                                .output("\n 42 \n\n")
                                .build())
                        .build()))
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", answer);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "\n 42 ");
  }

  @Test
  public void call_emptyCodePart_addsNoNewline() throws Exception {
    Event answer =
        Event.builder()
            .id("answer")
            .invocationId("invocationId")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.fromText("A"),
                    Part.builder().executableCode(ExecutableCode.builder().build()).build(),
                    Part.fromText("B")))
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", answer);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "AB");
  }

  @Test
  public void call_thoughtCodeParts_areLeftOut() throws Exception {
    Event answer =
        Event.builder()
            .id("answer")
            .invocationId("invocationId")
            .author("agent_name")
            .content(
                Content.fromParts(
                    Part.builder()
                        .executableCode(
                            ExecutableCode.builder()
                                .language(Language.Known.PYTHON)
                                .code("print(6 * 7)")
                                .build())
                        .thought(true)
                        .build(),
                    Part.builder()
                        .codeExecutionResult(
                            CodeExecutionResult.builder()
                                .outcome(Outcome.Known.OUTCOME_OK)
                                .output("42\n")
                                .build())
                        .thought(true)
                        .build(),
                    Part.fromText("The answer is 42.")))
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", answer);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "The answer is 42.");
  }

  @Test
  public void call_withOutputSchema_codePartsAreLeftOutOfValidation() throws Exception {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("answer", Schema.builder().type("INTEGER").build()))
            .required(ImmutableList.of("answer"))
            .build();
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(
                            Content.fromParts(
                                Part.builder()
                                    .executableCode(
                                        ExecutableCode.builder()
                                            .language(Language.Known.PYTHON)
                                            .code("print(6 * 7)")
                                            .build())
                                    .build(),
                                Part.builder()
                                    .codeExecutionResult(
                                        CodeExecutionResult.builder()
                                            .outcome(Outcome.Known.OUTCOME_OK)
                                            .output("42\n")
                                            .build())
                                    .build(),
                                Part.fromText("{\"answer\": 42}")))
                        .build()))
            .name("agent_name")
            .description("agent description")
            .outputSchema(outputSchema)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("answer", 42);
  }

  @Test
  public void call_emptyModelResponse_returnsEmptyMap() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(LlmResponse.builder().content(Content.builder().build()).build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).isEmpty();
  }

  @Test
  public void call_agentEndsWithErrorOnly_returnsErrorMessage() throws Exception {
    Event failure =
        Event.builder()
            .id("failure")
            .invocationId("invocationId")
            .author("remote_agent")
            .errorMessage("Failed to communicate with the remote agent (A2AClientException)")
            .build();
    BaseAgent testAgent = createSubAgent("remote_agent", failure);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result)
        .containsExactly(
            "result", "Failed to communicate with the remote agent (A2AClientException)");
  }

  @Test
  public void call_modelErrorWithoutText_returnsErrorMessage() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .errorCode(new FinishReason(FinishReason.Known.SAFETY))
                        .errorMessage("Blocked by safety filters")
                        .build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "Blocked by safety filters");
  }

  @Test
  public void call_thoughtOnlyResponseWithError_returnsErrorMessage() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(
                            Content.fromParts(
                                Part.builder().text("Thinking it over.").thought(true).build()))
                        .errorMessage("Model stopped")
                        .build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "Model stopped");
  }

  @Test
  public void call_textAndErrorOnLastEvent_returnsText() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(Content.fromParts(Part.fromText("Partial answer")))
                        .errorCode(new FinishReason(FinishReason.Known.MAX_TOKENS))
                        .errorMessage("Maximum tokens reached")
                        .build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "Partial answer");
  }

  @Test
  public void call_emptyErrorMessageWithoutText_returnsEmptyMap() throws Exception {
    Event failure =
        Event.builder()
            .id("failure")
            .invocationId("invocationId")
            .author("remote_agent")
            .errorMessage("")
            .build();
    BaseAgent testAgent = createSubAgent("remote_agent", failure);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).isEmpty();
  }

  @Test
  public void call_textAfterEarlierError_withAfterAgentStateEvent_returnsText() throws Exception {
    Event failure =
        Event.builder()
            .id("failure")
            .invocationId("invocationId")
            .author("agent_name")
            .errorMessage("Transient failure")
            .build();
    AfterAgentCallback writesState =
        callbackContext -> {
          callbackContext.state().put("done", true);
          return Maybe.empty();
        };
    BaseAgent testAgent =
        new TestBaseAgent(
            "agent_name",
            "agent description",
            /* beforeAgentCallbacks= */ null,
            ImmutableList.of(writesState),
            () -> Flowable.just(failure, createEvent("answer")));
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    // The state-only event the callback adds last does not hide the answer.
    assertThat(result).containsExactly("result", "content for event answer");
  }

  @Test
  public void call_errorWithAfterAgentStateEvent_returnsErrorMessage() throws Exception {
    Event failure =
        Event.builder()
            .id("failure")
            .invocationId("invocationId")
            .author("remote_agent")
            .errorMessage("Failed to communicate with the remote agent (A2AClientException)")
            .build();
    AfterAgentCallback writesState =
        callbackContext -> {
          callbackContext.state().put("done", true);
          return Maybe.empty();
        };
    BaseAgent testAgent =
        new TestBaseAgent(
            "remote_agent",
            "agent description",
            /* beforeAgentCallbacks= */ null,
            ImmutableList.of(writesState),
            () -> Flowable.just(failure));
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result)
        .containsExactly(
            "result", "Failed to communicate with the remote agent (A2AClientException)");
  }

  @Test
  public void call_streamFailsAfterPartialChunks_returnsErrorMessage() throws Exception {
    BaseAgent testAgent =
        createSubAgent(
            "remote_agent",
            partialEvent("chunk-1", "The capital "),
            partialEvent("chunk-2", "of France"),
            errorEvent("failure", "Failed to communicate with the remote agent (IOException)"));
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result)
        .containsExactly("result", "Failed to communicate with the remote agent (IOException)");
  }

  @Test
  public void call_streamedChunksThenMergedEvent_returnsMergedText() throws Exception {
    BaseAgent testAgent =
        createSubAgent(
            "remote_agent",
            partialEvent("chunk-1", "The capital "),
            partialEvent("chunk-2", "is Paris"),
            Event.builder()
                .id("merged")
                .invocationId("invocationId")
                .author("remote_agent")
                .content(Content.fromParts(Part.fromText("The capital is Paris")))
                .build());
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "The capital is Paris");
  }

  @Test
  public void call_severalErrors_returnsLastNonEmptyOne() throws Exception {
    BaseAgent testAgent =
        createSubAgent(
            "agent_name",
            errorEvent("first", "First failure"),
            errorEvent("second", "Second failure"),
            errorEvent("third", ""));
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "Second failure");
  }

  @Test
  public void call_errorAfterText_returnsText() throws Exception {
    Event failure =
        Event.builder()
            .id("failure")
            .invocationId("invocationId")
            .author("agent_name")
            .errorMessage("Transient failure")
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", createEvent("answer"), failure);
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "content for event answer");
  }

  @Test
  public void call_textAfterEarlierError_returnsText() throws Exception {
    Event failure =
        Event.builder()
            .id("failure")
            .invocationId("invocationId")
            .author("agent_name")
            .errorMessage("Transient failure")
            .build();
    BaseAgent testAgent = createSubAgent("agent_name", failure, createEvent("answer"));
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "content for event answer");
  }

  @Test
  public void call_withInputSchema_argsAreSentToAgent() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("test response")))
                .build());
    LlmAgent testAgent =
        createTestAgentBuilder(testLlm)
            .name("agent_name")
            .description("agent description")
            .inputSchema(
                Schema.builder()
                    .type("OBJECT")
                    .properties(
                        ImmutableMap.of("is_magic", Schema.builder().type("BOOLEAN").build()))
                    .required(ImmutableList.of("is_magic"))
                    .build())
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("is_magic", true), toolContext).blockingGet();

    assertThat(testLlm.getLastRequest().contents())
        .containsExactly(Content.fromParts(Part.fromText("{\"is_magic\":true}")));
  }

  @Test
  public void call_withInputSchema_omittedArgWithDefault_sendsTheDefault() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("test response")))
                .build());
    LlmAgent testAgent =
        createTestAgentBuilder(testLlm)
            .name("agent_name")
            .description("agent description")
            .inputSchema(
                Schema.builder()
                    .type("OBJECT")
                    .properties(
                        ImmutableMap.of(
                            "is_magic",
                            Schema.builder().type("BOOLEAN").build(),
                            "level",
                            Schema.builder().type("INTEGER").default_(3).build()))
                    .required(ImmutableList.of("is_magic"))
                    .build())
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("is_magic", true), toolContext).blockingGet();

    assertThat(testLlm.getLastRequest().contents())
        .containsExactly(Content.fromParts(Part.fromText("{\"is_magic\":true,\"level\":3}")));
  }

  @Test
  public void call_withOutputSchema_omittedPropertyWithDefault_isLeftOmitted() throws Exception {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "is_valid",
                    Schema.builder().type("BOOLEAN").build(),
                    "message",
                    Schema.builder().type("STRING").default_("none").build()))
            .required(ImmutableList.of("is_valid"))
            .build();
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(Content.fromParts(Part.fromText("{\"is_valid\": true}")))
                        .build()))
            .name("agent_name")
            .description("agent description")
            .outputSchema(outputSchema)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "test"), toolContext).blockingGet();

    assertThat(result).containsExactly("is_valid", true);
  }

  @Test
  public void call_withoutInputSchema_requestIsSentToAgent() throws Exception {
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("test response")))
                .build());
    LlmAgent testAgent =
        createTestAgentBuilder(testLlm).name("agent_name").description("agent description").build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(testLlm.getLastRequest().contents())
        .containsExactly(Content.fromParts(Part.fromText("magic")));
  }

  @Test
  public void call_withStateDeltaInResponse_propagatesStateDelta() throws Exception {
    AfterAgentCallback afterAgentCallback =
        (callbackContext) -> {
          callbackContext.state().put("test_key", "test_value");
          return Maybe.empty();
        };
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("test response")))
                .build());
    LlmAgent testAgent =
        createTestAgentBuilder(testLlm)
            .name("agent_name")
            .description("agent description")
            .afterAgentCallback(afterAgentCallback)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    ToolContext toolContext = createToolContext(testAgent);

    assertThat(toolContext.state()).doesNotContainKey("test_key");

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(toolContext.state()).containsEntry("test_key", "test_value");
  }

  @Test
  public void call_withSkipSummarizationAndStateDelta_propagatesStateAndSetsSkipSummarization()
      throws Exception {
    AfterAgentCallback afterAgentCallback =
        (callbackContext) -> {
          callbackContext.state().put("test_key", "test_value");
          return Maybe.empty();
        };
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(Content.fromParts(Part.fromText("test response")))
                .build());
    LlmAgent testAgent =
        createTestAgentBuilder(testLlm)
            .name("agent_name")
            .description("agent description")
            .afterAgentCallback(afterAgentCallback)
            .build();
    AgentTool agentTool = AgentTool.create(testAgent, /* skipSummarization= */ true);
    ToolContext toolContext = createToolContext(testAgent);

    assertThat(toolContext.state()).doesNotContainKey("test_key");

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    // Verify that stateDelta is propagated to the ToolContext's EventActions, otherwise
    // Function.buildResponseEvent() will not include it in the response event.
    assertThat(toolContext.actions().stateDelta()).containsEntry("test_key", "test_value");
    assertThat(toolContext.actions().skipSummarization()).hasValue(true);
  }

  @Test
  public void call_withMultipleStateDeltasInResponse_propagatesAllStateDeltas() throws Exception {
    AfterAgentCallback firstCallback =
        (callbackContext) -> {
          callbackContext.state().put("key1", "val1");
          return Maybe.empty();
        };
    AfterAgentCallback secondCallback =
        (callbackContext) -> {
          callbackContext.state().put("key2", "val2");
          return Maybe.empty();
        };
    LlmAgent firstAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("first_agent")
            .afterAgentCallback(firstCallback)
            .build();
    LlmAgent secondAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("second_agent")
            .afterAgentCallback(secondCallback)
            .build();
    SequentialAgent sequentialAgent =
        SequentialAgent.builder()
            .name("sequence")
            .description("Process the query through multiple steps")
            .subAgents(ImmutableList.of(firstAgent, secondAgent))
            .build();
    ToolContext toolContext = createToolContext(sequentialAgent);
    assertThat(toolContext.state()).isEmpty();

    Map<String, Object> unused =
        AgentTool.create(sequentialAgent)
            .runAsync(ImmutableMap.of("request", "test"), toolContext)
            .blockingGet();

    assertThat(toolContext.state()).containsEntry("key1", "val1");
    assertThat(toolContext.state()).containsEntry("key2", "val2");
  }

  @Test
  public void
      declaration_sequentialAgentWithFirstSubAgentInputSchema_returnsDeclarationWithSchema() {
    Schema inputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "query",
                    Schema.builder().type("STRING").build(),
                    "language",
                    Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("query", "language"))
            .build();
    LlmAgent firstAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("first_agent")
            .inputSchema(inputSchema)
            .build();
    LlmAgent secondAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("second_agent")
            .build();
    SequentialAgent sequentialAgent =
        SequentialAgent.builder()
            .name("sequence")
            .description("Process the query through multiple steps")
            .subAgents(ImmutableList.of(firstAgent, secondAgent))
            .build();
    AgentTool agentTool = AgentTool.create(sequentialAgent);

    FunctionDeclaration declaration = agentTool.declaration().get();

    assertThat(declaration.name().get()).isEqualTo("sequence");
    assertThat(declaration.description().get())
        .isEqualTo("Process the query through multiple steps");
    assertThat(declaration.parameters().get()).isEqualTo(inputSchema);
  }

  @Test
  public void declaration_sequentialAgentWithoutInputSchema_fallsBackToRequest() {
    LlmAgent firstAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("first_agent")
            .build();
    LlmAgent secondAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("second_agent")
            .build();
    SequentialAgent sequentialAgent =
        SequentialAgent.builder()
            .name("sequence")
            .description("Process the query through multiple steps")
            .subAgents(ImmutableList.of(firstAgent, secondAgent))
            .build();
    AgentTool agentTool = AgentTool.create(sequentialAgent);

    FunctionDeclaration declaration = agentTool.declaration().get();

    assertThat(declaration.name().get()).isEqualTo("sequence");
    assertThat(declaration.description().get())
        .isEqualTo("Process the query through multiple steps");
    assertThat(declaration.parameters().get())
        .isEqualTo(
            Schema.builder()
                .type("OBJECT")
                .properties(ImmutableMap.of("request", Schema.builder().type("STRING").build()))
                .required(ImmutableList.of("request"))
                .build());
  }

  @Test
  public void call_sequentialAgentWithLastSubAgentOutputSchema_successful() throws Exception {
    Schema outputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(
                ImmutableMap.of(
                    "is_valid",
                    Schema.builder().type("BOOLEAN").build(),
                    "message",
                    Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("is_valid", "message"))
            .build();
    LlmAgent firstAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("first_agent")
            .build();
    LlmAgent secondAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(
                            Content.fromParts(
                                Part.fromText(
                                    "{\"is_valid\": true, " + "\"message\": \"success\"}")))
                        .build()))
            .name("second_agent")
            .outputSchema(outputSchema)
            .build();
    SequentialAgent sequentialAgent =
        SequentialAgent.builder()
            .name("sequence")
            .description("Process the query through multiple steps")
            .subAgents(ImmutableList.of(firstAgent, secondAgent))
            .build();
    AgentTool agentTool = AgentTool.create(sequentialAgent);
    ToolContext toolContext = createToolContext(sequentialAgent);

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "test"), toolContext).blockingGet();

    assertThat(result).containsExactly("is_valid", true, "message", "success");
  }

  @Test
  public void declaration_nestedSequentialAgentInputSchema_returnsDeclarationWithSchema() {
    Schema inputSchema =
        Schema.builder()
            .type("OBJECT")
            .properties(ImmutableMap.of("deep_query", Schema.builder().type("STRING").build()))
            .required(ImmutableList.of("deep_query"))
            .build();
    LlmAgent innerAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("inner_agent")
            .inputSchema(inputSchema)
            .build();
    SequentialAgent innerSequence =
        SequentialAgent.builder()
            .name("inner_sequence")
            .subAgents(ImmutableList.of(innerAgent))
            .build();
    SequentialAgent outerSequence =
        SequentialAgent.builder()
            .name("outer_sequence")
            .description("Nested sequence")
            .subAgents(ImmutableList.of(innerSequence))
            .build();
    AgentTool agentTool = AgentTool.create(outerSequence);

    FunctionDeclaration declaration = agentTool.declaration().get();

    assertThat(declaration.name().get()).isEqualTo("outer_sequence");
    assertThat(declaration.parameters().get()).isEqualTo(inputSchema);
  }

  @Test
  public void declaration_emptySequentialAgent_fallsBackToRequest() {
    SequentialAgent sequentialAgent =
        SequentialAgent.builder()
            .name("empty_sequence")
            .description("An empty sequence")
            .subAgents(ImmutableList.of())
            .build();
    AgentTool agentTool = AgentTool.create(sequentialAgent);

    FunctionDeclaration declaration = agentTool.declaration().get();

    assertThat(declaration.name().get()).isEqualTo("empty_sequence");
    assertThat(declaration.parameters().get())
        .isEqualTo(
            Schema.builder()
                .type("OBJECT")
                .properties(ImmutableMap.of("request", Schema.builder().type("STRING").build()))
                .required(ImmutableList.of("request"))
                .build());
  }

  @Test
  public void call_withIncludePluginsTrue_propagatesPlugins() throws Exception {
    AtomicBoolean callbackCalled = new AtomicBoolean(false);
    Plugin mockPlugin =
        new Plugin() {
          @Override
          public String getName() {
            return "mock_plugin";
          }

          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            callbackCalled.set(true);
            return Maybe.empty();
          }
        };
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool =
        AgentTool.create(testAgent, /* skipSummarization= */ false, /* includePlugins= */ true);
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    InvocationContext invocationContext =
        InvocationContext.builder()
            .invocationId(InvocationContext.newInvocationContextId())
            .agent(testAgent)
            .session(session)
            .sessionService(sessionService)
            .pluginManager(new PluginManager(ImmutableList.of(mockPlugin)))
            .build();
    ToolContext toolContext = ToolContext.builder(invocationContext).build();

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(callbackCalled.get()).isTrue();
  }

  @Test
  public void call_withIncludePluginsFalse_doesNotPropagatePlugins() throws Exception {
    AtomicBoolean callbackCalled = new AtomicBoolean(false);
    Plugin mockPlugin =
        new Plugin() {
          @Override
          public String getName() {
            return "mock_plugin";
          }

          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            callbackCalled.set(true);
            return Maybe.empty();
          }
        };
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool =
        AgentTool.create(testAgent, /* skipSummarization= */ false, /* includePlugins= */ false);
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    InvocationContext invocationContext =
        InvocationContext.builder()
            .invocationId(InvocationContext.newInvocationContextId())
            .agent(testAgent)
            .session(session)
            .sessionService(sessionService)
            .pluginManager(new PluginManager(ImmutableList.of(mockPlugin)))
            .build();
    ToolContext toolContext = ToolContext.builder(invocationContext).build();

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(callbackCalled.get()).isFalse();
  }

  @Test
  public void call_agentSavesAnArtifact_savesItInTheCallersSession() {
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("done")))
            .name("agent_name")
            .description("agent description")
            .beforeAgentCallback(
                callbackContext ->
                    callbackContext
                        .saveArtifact("report.txt", Part.fromText("nested report"))
                        .andThen(Maybe.<Content>empty()))
            .build();
    InMemoryArtifactService artifactService = new InMemoryArtifactService();
    ToolContext toolContext = createToolContext(testAgent, artifactService);

    Map<String, Object> unused =
        AgentTool.create(testAgent)
            .runAsync(ImmutableMap.of("request", "magic"), toolContext)
            .blockingGet();

    assertThat(
            artifactService
                .loadArtifact("test-app", "test-user", "test-session", "report.txt")
                .blockingGet())
        .isEqualTo(Part.fromText("nested report"));
    assertThat(toolContext.actions().artifactDelta()).containsExactly("report.txt", 0);
  }

  @Test
  public void call_agentLoadsAnArtifact_readsItFromTheCallersSession() {
    AtomicReference<Part> loaded = new AtomicReference<>();
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("done")))
            .name("agent_name")
            .description("agent description")
            .beforeAgentCallback(
                callbackContext ->
                    callbackContext
                        .loadArtifact("input.txt")
                        .doOnSuccess(loaded::set)
                        .ignoreElement()
                        .andThen(Maybe.<Content>empty()))
            .build();
    InMemoryArtifactService artifactService = new InMemoryArtifactService();
    var unusedVersion =
        artifactService
            .saveArtifact(
                "test-app", "test-user", "test-session", "input.txt", Part.fromText("caller input"))
            .blockingGet();
    ToolContext toolContext = createToolContext(testAgent, artifactService);

    Map<String, Object> unused =
        AgentTool.create(testAgent)
            .runAsync(ImmutableMap.of("request", "magic"), toolContext)
            .blockingGet();

    assertThat(loaded.get()).isEqualTo(Part.fromText("caller input"));
  }

  @Test
  public void call_callerWithoutAnArtifactService_keepsTheAgentsArtifactsInTheNestedRun() {
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("done")))
            .name("agent_name")
            .description("agent description")
            .beforeAgentCallback(
                callbackContext ->
                    callbackContext
                        .saveArtifact("report.txt", Part.fromText("nested report"))
                        .andThen(Maybe.<Content>empty()))
            .build();
    ToolContext toolContext = createToolContext(testAgent);

    Map<String, Object> result =
        AgentTool.create(testAgent)
            .runAsync(ImmutableMap.of("request", "magic"), toolContext)
            .blockingGet();

    assertThat(result).containsExactly("result", "done");
    assertThat(toolContext.actions().artifactDelta()).isEmpty();
  }

  @Test
  public void call_agentSavesAndReloadsAnArtifact_getsTheCallersServicesFileReference() {
    Part reference =
        Part.builder()
            .fileData(FileData.builder().fileUri("gs://bucket/report.txt").build())
            .build();
    InMemoryArtifactService artifactService = new InMemoryArtifactService();
    AtomicReference<Part> reloaded = new AtomicReference<>();
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("done")))
            .name("agent_name")
            .description("agent description")
            .beforeAgentCallback(
                callbackContext ->
                    callbackContext
                        .invocationContext()
                        .artifactService()
                        .saveAndReloadArtifact(
                            callbackContext.invocationContext().session().sessionKey(),
                            "report.txt",
                            Part.fromText("nested report"))
                        .doOnSuccess(reloaded::set)
                        .ignoreElement()
                        .andThen(Maybe.<Content>empty()))
            .build();
    ToolContext toolContext =
        createToolContext(testAgent, referencingService(artifactService, reference));

    Map<String, Object> unused =
        AgentTool.create(testAgent)
            .runAsync(ImmutableMap.of("request", "magic"), toolContext)
            .blockingGet();

    assertThat(reloaded.get()).isEqualTo(reference);
    assertThat(
            artifactService
                .loadArtifact("test-app", "test-user", "test-session", "report.txt")
                .blockingGet())
        .isEqualTo(Part.fromText("nested report"));
    assertThat(toolContext.actions().artifactDelta()).containsExactly("report.txt", 0);
  }

  @Test
  public void call_agentListsArtifactsAndVersions_seesTheCallersSession() {
    AtomicReference<ImmutableList<String>> filenames = new AtomicReference<>();
    AtomicReference<ImmutableList<Integer>> versions = new AtomicReference<>();
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("done")))
            .name("agent_name")
            .description("agent description")
            .beforeAgentCallback(
                callbackContext -> {
                  BaseArtifactService nested =
                      callbackContext.invocationContext().artifactService();
                  SessionKey sessionKey =
                      callbackContext.invocationContext().session().sessionKey();
                  return nested
                      .listArtifactKeys(sessionKey)
                      .doOnSuccess(response -> filenames.set(response.filenames()))
                      .flatMap(unused -> nested.listVersions(sessionKey, "input.txt"))
                      .doOnSuccess(versions::set)
                      .ignoreElement()
                      .andThen(Maybe.<Content>empty());
                })
            .build();
    InMemoryArtifactService artifactService = new InMemoryArtifactService();
    for (String text : ImmutableList.of("first", "second")) {
      var unusedVersion =
          artifactService
              .saveArtifact(
                  "test-app", "test-user", "test-session", "input.txt", Part.fromText(text))
              .blockingGet();
    }
    ToolContext toolContext = createToolContext(testAgent, artifactService);

    Map<String, Object> unused =
        AgentTool.create(testAgent)
            .runAsync(ImmutableMap.of("request", "magic"), toolContext)
            .blockingGet();

    assertThat(filenames.get()).containsExactly("input.txt");
    assertThat(versions.get()).containsExactly(0, 1).inOrder();
  }

  @Test
  public void call_agentSavesAUserArtifact_savesItInTheCallersUserNamespace() {
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("done")))
            .name("agent_name")
            .description("agent description")
            .beforeAgentCallback(
                callbackContext ->
                    callbackContext
                        .saveArtifact("user:notes.txt", Part.fromText("user notes"))
                        .andThen(Maybe.<Content>empty()))
            .build();
    InMemoryArtifactService artifactService = new InMemoryArtifactService();
    ToolContext toolContext = createToolContext(testAgent, artifactService);

    Map<String, Object> unused =
        AgentTool.create(testAgent)
            .runAsync(ImmutableMap.of("request", "magic"), toolContext)
            .blockingGet();

    assertThat(
            artifactService
                .loadArtifact("test-app", "test-user", "another-session", "user:notes.txt")
                .blockingGet())
        .isEqualTo(Part.fromText("user notes"));
    assertThat(toolContext.actions().artifactDelta()).containsExactly("user:notes.txt", 0);
  }

  @Test
  public void call_nestedAgentToolSavesAnArtifact_recordsItAtEachLevel() {
    LlmAgent innerAgent =
        createTestAgentBuilder(createTestLlm(createTextLlmResponse("inner done")))
            .name("inner_agent")
            .description("inner agent")
            .beforeAgentCallback(
                callbackContext ->
                    callbackContext
                        .saveArtifact("report.txt", Part.fromText("inner report"))
                        .andThen(Maybe.<Content>empty()))
            .build();
    Map<String, Integer> middleDelta = new ConcurrentHashMap<>();
    LlmAgent middleAgent =
        createTestAgentBuilder(
                createTestLlm(
                    createFunctionCallLlmResponse(
                        "call1", "inner_agent", ImmutableMap.of("request", "go")),
                    createTextLlmResponse("middle done")))
            .name("middle_agent")
            .description("middle agent")
            .tools(AgentTool.create(innerAgent))
            .afterAgentCallback(
                callbackContext -> {
                  for (Event event : callbackContext.invocationContext().session().events()) {
                    middleDelta.putAll(event.actions().artifactDelta());
                  }
                  return Maybe.empty();
                })
            .build();
    InMemoryArtifactService artifactService = new InMemoryArtifactService();
    ToolContext toolContext = createToolContext(middleAgent, artifactService);

    Map<String, Object> unused =
        AgentTool.create(middleAgent)
            .runAsync(ImmutableMap.of("request", "magic"), toolContext)
            .blockingGet();

    assertThat(
            artifactService
                .loadArtifact("test-app", "test-user", "test-session", "report.txt")
                .blockingGet())
        .isEqualTo(Part.fromText("inner report"));
    assertThat(middleDelta).containsExactly("report.txt", 0);
    assertThat(toolContext.actions().artifactDelta()).containsExactly("report.txt", 0);
  }

  /** A service whose {@code saveAndReloadArtifact} returns {@code reference} once saved. */
  private static BaseArtifactService referencingService(
      BaseArtifactService delegate, Part reference) {
    return new BaseArtifactService() {
      @Override
      public Single<Integer> saveArtifact(
          String appName, String userId, String sessionId, String filename, Part artifact) {
        return delegate.saveArtifact(appName, userId, sessionId, filename, artifact);
      }

      @Override
      public Single<Part> saveAndReloadArtifact(
          String appName, String userId, String sessionId, String filename, Part artifact) {
        return saveArtifact(appName, userId, sessionId, filename, artifact)
            .map(unused -> reference);
      }

      @Override
      public Maybe<Part> loadArtifact(
          String appName,
          String userId,
          String sessionId,
          String filename,
          @Nullable Integer version) {
        return delegate.loadArtifact(appName, userId, sessionId, filename, version);
      }

      @Override
      public Single<ListArtifactsResponse> listArtifactKeys(
          String appName, String userId, String sessionId) {
        return delegate.listArtifactKeys(appName, userId, sessionId);
      }

      @Override
      public Completable deleteArtifact(
          String appName, String userId, String sessionId, String filename) {
        return delegate.deleteArtifact(appName, userId, sessionId, filename);
      }

      @Override
      public Single<ImmutableList<Integer>> listVersions(
          String appName, String userId, String sessionId, String filename) {
        return delegate.listVersions(appName, userId, sessionId, filename);
      }
    };
  }

  @Test
  public void call_createWithAgentOnly_defaultsIncludePluginsToFalse() throws Exception {
    AtomicBoolean callbackCalled = new AtomicBoolean(false);
    Plugin mockPlugin =
        new Plugin() {
          @Override
          public String getName() {
            return "mock_plugin";
          }

          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            callbackCalled.set(true);
            return Maybe.empty();
          }
        };
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    InvocationContext invocationContext =
        InvocationContext.builder()
            .invocationId(InvocationContext.newInvocationContextId())
            .agent(testAgent)
            .session(session)
            .sessionService(sessionService)
            .pluginManager(new PluginManager(ImmutableList.of(mockPlugin)))
            .build();
    ToolContext toolContext = ToolContext.builder(invocationContext).build();

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(callbackCalled.get()).isFalse();
  }

  @Test
  public void call_createWithAgentAndSkipSummarization_defaultsIncludePluginsToFalse()
      throws Exception {
    AtomicBoolean callbackCalled = new AtomicBoolean(false);
    Plugin mockPlugin =
        new Plugin() {
          @Override
          public String getName() {
            return "mock_plugin";
          }

          @Override
          public Maybe<Content> beforeRunCallback(InvocationContext invocationContext) {
            callbackCalled.set(true);
            return Maybe.empty();
          }
        };
    LlmAgent testAgent =
        createTestAgentBuilder(createTestLlm(LlmResponse.builder().build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent, /* skipSummarization= */ true);
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    InvocationContext invocationContext =
        InvocationContext.builder()
            .invocationId(InvocationContext.newInvocationContextId())
            .agent(testAgent)
            .session(session)
            .sessionService(sessionService)
            .pluginManager(new PluginManager(ImmutableList.of(mockPlugin)))
            .build();
    ToolContext toolContext = ToolContext.builder(invocationContext).build();

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(callbackCalled.get()).isFalse();
  }

  @Test
  public void call_propagatesCallerRunConfig() throws Exception {
    TestBaseAgent testAgent = createSubAgent("agent_name");
    AgentTool agentTool = AgentTool.create(testAgent);
    RunConfig runConfig =
        RunConfig.builder()
            .toolExecutionMode(ToolExecutionMode.SEQUENTIAL)
            .maxLlmCalls(7)
            .customMetadata(ImmutableMap.of("tier", "x"))
            .build();
    ToolContext toolContext =
        ToolContext.builder(createInvocationContext(testAgent, runConfig)).build();

    Map<String, Object> unused =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(testAgent.getLastInvocationContext().runConfig()).isEqualTo(runConfig);
  }

  @Test
  public void call_withStreamingRunConfig_runsAgentWithoutStreaming() throws Exception {
    for (StreamingMode streamingMode : ImmutableList.of(StreamingMode.SSE, StreamingMode.BIDI)) {
      TestBaseAgent testAgent = createSubAgent("agent_name");
      AgentTool agentTool = AgentTool.create(testAgent);
      RunConfig runConfig = RunConfig.builder().streamingMode(streamingMode).maxLlmCalls(7).build();
      ToolContext toolContext =
          ToolContext.builder(createInvocationContext(testAgent, runConfig)).build();

      Map<String, Object> unused =
          agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

      // Only the streaming mode changes; the other settings still come from the caller.
      assertThat(testAgent.getLastInvocationContext().runConfig())
          .isEqualTo(runConfig.toBuilder().streamingMode(StreamingMode.NONE).build());
    }
  }

  @Test
  public void call_nestedRunInheritsCallerScheduler() throws Exception {
    RecordingScheduler recordingScheduler = new RecordingScheduler(Schedulers.trampoline());
    ParallelAgent parallelAgent =
        ParallelAgent.builder()
            .name("parallel")
            .description("runs two sub-agents in parallel")
            .subAgents(
                createSubAgent("a", createEvent("ea")), createSubAgent("b", createEvent("eb")))
            .build();
    AgentTool agentTool = AgentTool.create(parallelAgent);
    ToolContext toolContext =
        ToolContext.builder(
                createInvocationContext(parallelAgent).toBuilder()
                    .scheduler(recordingScheduler)
                    .build())
            .build();

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "content for event eb");
    // Each sub-agent of the nested run was subscribed on the caller's scheduler.
    assertThat(recordingScheduler.workersCreated()).isEqualTo(2);
  }

  @Test
  public void call_withMockedInvocationContext_fallsBackToDefaultProvidersAndScheduler()
      throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(Content.fromParts(Part.fromText("nested response")))
                        .build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    // A Mockito mock answers null from the unstubbed instantSource(), uuidProvider() and
    // scheduler() accessors; the nested runner must fall back to the defaults.
    InvocationContext mockedContext = mock(InvocationContext.class);
    when(mockedContext.agent()).thenReturn(testAgent);
    when(mockedContext.session()).thenReturn(session);
    when(mockedContext.runConfig()).thenReturn(RunConfig.builder().build());
    ToolContext toolContext = ToolContext.builder(mockedContext).build();

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "nested response");
  }

  @Test
  public void call_nestedRunner_inheritsParentInvocationProviders() throws Exception {
    LlmAgent testAgent =
        createTestAgentBuilder(
                createTestLlm(
                    LlmResponse.builder()
                        .content(Content.fromParts(Part.fromText("nested response")))
                        .build()))
            .name("agent_name")
            .description("agent description")
            .build();
    AgentTool agentTool = AgentTool.create(testAgent);
    AtomicInteger uuidDraws = new AtomicInteger();
    AtomicInteger clockReads = new AtomicInteger();
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    ToolContext toolContext =
        ToolContext.builder(
                InvocationContext.builder()
                    .invocationId("parent-invocation")
                    .agent(testAgent)
                    .session(session)
                    .sessionService(sessionService)
                    .instantSource(
                        () -> {
                          clockReads.incrementAndGet();
                          return Instant.ofEpochMilli(1234L);
                        })
                    .uuidProvider(() -> "uuid-" + uuidDraws.incrementAndGet())
                    .build())
            .build();

    Map<String, Object> result =
        agentTool.runAsync(ImmutableMap.of("request", "magic"), toolContext).blockingGet();

    assertThat(result).containsExactly("result", "nested response");
    // The nested runner's session id, invocation id and event ids/timestamps all came from the
    // parent invocation's providers rather than from UUID.randomUUID() / the wall clock.
    assertThat(uuidDraws.get()).isAtLeast(3);
    assertThat(clockReads.get()).isAtLeast(1);
  }

  private ToolContext createToolContext(BaseAgent agent) {
    return createToolContext(agent, /* artifactService= */ null);
  }

  private ToolContext createToolContext(
      BaseAgent agent, @Nullable BaseArtifactService artifactService) {
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    return ToolContext.builder(
            InvocationContext.builder()
                .invocationId(InvocationContext.newInvocationContextId())
                .agent(agent)
                .session(session)
                .sessionService(sessionService)
                .artifactService(artifactService)
                .build())
        .build();
  }

  @Test
  public void declaration_withNullDescription_usesEmptyDescription() {
    // Create an agent with a name but NO description
    LlmAgent testAgent =
        LlmAgent.builder()
            .name("TestAgent")
            // .description() is intentionally left out
            .build();

    AgentTool tool = AgentTool.create(testAgent);
    Optional<FunctionDeclaration> declaration = tool.declaration();
    assertThat(declaration).isPresent();
    assertThat(declaration.get().name()).hasValue("TestAgent");
    // Matches the Python, Go, and Kotlin ports: a missing description becomes an empty string.
    assertThat(declaration.get().description()).hasValue("");
  }

  private static Event partialEvent(String id, String text) {
    return Event.builder()
        .id(id)
        .invocationId("invocationId")
        .author("remote_agent")
        .partial(true)
        .content(Content.fromParts(Part.fromText(text)))
        .build();
  }

  private static Event errorEvent(String id, String errorMessage) {
    return Event.builder()
        .id(id)
        .invocationId("invocationId")
        .author("agent_name")
        .errorMessage(errorMessage)
        .build();
  }
}
