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
import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createSubAgent;
import static com.google.adk.testing.TestUtils.createTestAgentBuilder;
import static com.google.adk.testing.TestUtils.createTestLlm;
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
import com.google.adk.events.Event;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.Plugin;
import com.google.adk.plugins.PluginManager;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.testing.RecordingScheduler;
import com.google.adk.testing.TestBaseAgent;
import com.google.adk.testing.TestLlm;
import com.google.adk.utils.ComponentRegistry;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.ExecutableCode;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Language;
import com.google.genai.types.Outcome;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link AgentTool}. */
@RunWith(JUnit4.class)
public final class AgentToolTest {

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
                                .outcome(new Outcome(Outcome.Known.OUTCOME_OK))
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
                                .language(new Language(Language.Known.PYTHON))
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
                                .language(new Language(Language.Known.PYTHON))
                                .code("print(6 * 7)")
                                .build())
                        .build(),
                    Part.builder()
                        .codeExecutionResult(
                            CodeExecutionResult.builder()
                                .outcome(new Outcome(Outcome.Known.OUTCOME_OK))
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
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    return ToolContext.builder(
            InvocationContext.builder()
                .invocationId(InvocationContext.newInvocationContextId())
                .agent(agent)
                .session(session)
                .sessionService(sessionService)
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
