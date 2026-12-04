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

import static com.google.common.base.Preconditions.checkArgument;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.google.adk.JsonBaseModel;
import com.google.adk.SchemaUtils;
import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.BaseAgentConfig;
import com.google.adk.agents.ConfigAgentUtils;
import com.google.adk.agents.ConfigAgentUtils.ConfigurationException;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.events.Event;
import com.google.adk.memory.InMemoryMemoryService;
import com.google.adk.plugins.Plugin;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.State;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.ExecutableCode;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Single;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** AgentTool implements a tool that allows an agent to call another agent. */
public class AgentTool extends BaseTool {

  private final BaseAgent agent;
  private final boolean skipSummarization;
  private final boolean includePlugins;

  public static BaseTool fromConfig(ToolArgsConfig args, String configAbsPath)
      throws ConfigurationException {
    var agentRef = args.getOrEmpty("agent", new TypeReference<BaseAgentConfig.AgentRefConfig>() {});
    if (agentRef.isEmpty()) {
      throw new ConfigurationException("AgentTool config requires 'agent' argument.");
    }

    ImmutableList<BaseAgent> resolvedAgents =
        ConfigAgentUtils.resolveSubAgents(ImmutableList.of(agentRef.get()), configAbsPath);

    if (resolvedAgents.isEmpty()) {
      throw new ConfigurationException("Failed to resolve agent.");
    }

    BaseAgent agent = resolvedAgents.get(0);
    return AgentTool.create(
        agent,
        args.getOrDefault("skipSummarization", false).booleanValue(),
        args.getOrDefault("includePlugins", false).booleanValue());
  }

  public static AgentTool create(
      BaseAgent agent, boolean skipSummarization, boolean includePlugins) {
    return new AgentTool(agent, skipSummarization, includePlugins);
  }

  public static AgentTool create(BaseAgent agent, boolean skipSummarization) {
    return new AgentTool(agent, skipSummarization, /* includePlugins= */ false);
  }

  public static AgentTool create(BaseAgent agent) {
    return new AgentTool(agent, /* skipSummarization= */ false, /* includePlugins= */ false);
  }

  protected AgentTool(BaseAgent agent, boolean skipSummarization) {
    this(agent, skipSummarization, /* includePlugins= */ false);
  }

  protected AgentTool(BaseAgent agent, boolean skipSummarization, boolean includePlugins) {
    super(agent.name(), agent.description());
    // As in Kotlin: a task run as a workflow node ends in a finish_task response with no text, so
    // the tool would lose its output; a chat agent delegates to it instead.
    checkArgument(
        !(agent instanceof LlmAgent llmAgent && llmAgent.hasMode(AgentMode.TASK)),
        "AgentTool can't run the task agent '%s'; add it to a chat agent's subAgents.",
        agent.name());
    this.agent = agent;
    this.skipSummarization = skipSummarization;
    this.includePlugins = includePlugins;
  }

  @VisibleForTesting
  public BaseAgent getAgent() {
    return agent;
  }

  private Optional<Schema> getInputSchema(BaseAgent agent) {
    BaseAgent currentAgent = agent;
    while (true) {
      if (currentAgent instanceof LlmAgent llmAgent) {
        return llmAgent.inputSchema();
      }
      List<? extends BaseAgent> subAgents = currentAgent.subAgents();
      if (subAgents == null || subAgents.isEmpty()) {
        return Optional.empty();
      }
      // For composite agents, check the first sub-agent.
      currentAgent = subAgents.get(0);
    }
  }

  private Optional<Schema> getOutputSchema(BaseAgent agent) {
    BaseAgent currentAgent = agent;
    while (true) {
      if (currentAgent instanceof LlmAgent llmAgent) {
        return llmAgent.outputSchema();
      }
      List<? extends BaseAgent> subAgents = currentAgent.subAgents();
      if (subAgents == null || subAgents.isEmpty()) {
        return Optional.empty();
      }
      // For composite agents, check the last sub-agent.
      currentAgent = subAgents.get(subAgents.size() - 1);
    }
  }

  @Override
  public Optional<FunctionDeclaration> declaration() {

    // The genai FunctionDeclaration builder uses Optional.of() internally, which NPEs on a null
    // description. Coerce null to an empty string. This matches the Python, Go, and Kotlin ports,
    // which send an empty description when the agent has none.
    String desc = Strings.nullToEmpty(this.description());

    FunctionDeclaration.Builder builder =
        FunctionDeclaration.builder().description(desc).name(this.name());

    Optional<Schema> agentInputSchema = getInputSchema(agent);

    if (agentInputSchema.isPresent()) {
      builder.parameters(agentInputSchema.get());
    } else {
      builder.parameters(
          Schema.builder()
              .type("OBJECT")
              .properties(ImmutableMap.of("request", Schema.builder().type("STRING").build()))
              .required(ImmutableList.of("request"))
              .build());
    }
    return Optional.of(builder.build());
  }

  @Override
  public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {

    if (this.skipSummarization) {
      // Mutate EventActions in-place to ensure object references are maintained.
      toolContext.actions().setSkipSummarization(true);
    }

    Optional<Schema> agentInputSchema = getInputSchema(agent);

    final Content content;
    if (agentInputSchema.isPresent()) {
      SchemaUtils.validateMapOnSchema(args, agentInputSchema.get(), true);
      Map<String, Object> input = SchemaUtils.withDefaults(args, agentInputSchema.get());
      try {
        content =
            Content.fromParts(Part.fromText(JsonBaseModel.getMapper().writeValueAsString(input)));
      } catch (JsonProcessingException e) {
        return Single.error(new RuntimeException("Error serializing tool arguments to JSON", e));
      }
    } else {
      Object input = args.get("request");
      content = Content.fromParts(Part.fromText(input.toString()));
    }

    InvocationContext parentContext = toolContext.invocationContext();
    ImmutableList<Plugin> plugins =
        this.includePlugins ? ImmutableList.of(parentContext.pluginManager()) : ImmutableList.of();
    // The nested run inherits the caller's scheduler, clock, and id provider.
    Runner runner =
        Runner.builder()
            .agent(this.agent)
            .appName(toolContext.agentName())
            .plugins(plugins)
            .memoryService(new InMemoryMemoryService())
            .scheduler(parentContext.scheduler())
            .instantSource(parentContext.instantSource())
            .uuidProvider(parentContext.uuidProvider())
            .build();
    // Follow the caller's RunConfig but run unary, so the result is not read from partial chunks.
    RunConfig callerRunConfig = parentContext.runConfig();
    RunConfig runConfig =
        callerRunConfig.streamingMode() == StreamingMode.NONE
            ? callerRunConfig
            : callerRunConfig.toBuilder().streamingMode(StreamingMode.NONE).build();
    return runner
        .sessionService()
        .createSession(toolContext.agentName(), "tmp-user", toolContext.state(), null)
        .flatMapPublisher(
            session -> runner.runAsync(session.userId(), session.id(), content, runConfig))
        .doOnNext(event -> {
          if (event.actions() != null
              && event.actions().stateDelta() != null
              && !event.actions().stateDelta().isEmpty()) {
            updateState(event.actions().stateDelta(), toolContext.state());
          }
        })
        .reduce(RunOutcome.EMPTY, RunOutcome::with)
        .map(outcome -> {
          Optional<String> outputText = outcome.lastContent().flatMap(AgentTool::visibleText);

          // A run that ends without text reports its last error, as in ADK Python, so the model
          // sees the failure instead of an empty result.
          if (outputText.orElse("").isEmpty() && !outcome.lastErrorMessage().isEmpty()) {
            return ImmutableMap.of("result", outcome.lastErrorMessage());
          }
          if (outputText.isEmpty()) {
            return ImmutableMap.of();
          }
          String output = outputText.get();

          Optional<Schema> agentOutputSchema = getOutputSchema(agent);

          if (agentOutputSchema.isPresent()) {
            Schema schema = agentOutputSchema.get();
            if (SchemaUtils.describesObject(schema)) {
              return SchemaUtils.validateOutputSchema(output, schema);
            }
            // Like a function tool's non-map result; the value may be null.
            return Collections.singletonMap("result", SchemaUtils.validateOutput(output, schema));
          } else {
            return ImmutableMap.of("result", output);
          }
        });
  }

  /**
   * Returns the text a user sees in {@code content}: each non-thought part's text, code execution
   * output or code, as ADK Python and Kotlin read it. Text parts are concatenated as {@link
   * Content#text()} does, so a text answer is unchanged; a code or output part is set on its own
   * line, as ADK Python and Kotlin join every part with a newline. Returns empty if the content has
   * no parts.
   */
  private static Optional<String> visibleText(Content content) {
    List<Part> parts = content.parts().orElse(ImmutableList.of());
    if (parts.isEmpty()) {
      return Optional.empty();
    }
    StringBuilder text = new StringBuilder();
    boolean lastWasCode = false;
    for (Part part : parts) {
      if (part.thought().orElse(false)) {
        continue;
      }
      String partText = part.text().orElse("");
      boolean isCode = partText.isEmpty();
      if (isCode) {
        partText = codeText(part);
      }
      if (partText.isEmpty()) {
        continue;
      }
      if (text.length() > 0 && (isCode || lastWasCode)) {
        text.append('\n');
      }
      text.append(partText);
      lastWasCode = isCode;
    }
    return Optional.of(text.toString());
  }

  /** Returns a part's code execution output without trailing newlines, or else its code. */
  private static String codeText(Part part) {
    String output =
        CharMatcher.is('\n')
            .trimTrailingFrom(
                part.codeExecutionResult().flatMap(CodeExecutionResult::output).orElse(""));
    if (!output.isEmpty()) {
      return output;
    }
    return part.executableCode().flatMap(ExecutableCode::code).orElse("");
  }

  /**
   * The content of the run's last non-partial event that has content, and the run's last non-empty
   * error message. As in ADK Python and Kotlin, a later event without content, such as a state-only
   * event from an after-agent callback, does not hide them.
   */
  private record RunOutcome(Optional<Content> lastContent, String lastErrorMessage) {
    static final RunOutcome EMPTY = new RunOutcome(Optional.empty(), "");

    RunOutcome with(Event event) {
      // A partial chunk is not the answer: a streamed answer ends with its merged event, and a
      // stream that fails part way ends with an error event instead.
      Optional<Content> content =
          event.partial().orElse(false) ? Optional.empty() : event.content();
      return new RunOutcome(
          content.or(() -> lastContent),
          event.errorMessage().filter(message -> !message.isEmpty()).orElse(lastErrorMessage));
    }
  }

  /**
   * Updates the given state map with the state delta.
   *
   * <p>If a value in the delta is {@link State#REMOVED}, the key is removed from the state map.
   * Otherwise, the key-value pair is put into the state map. This method does not distinguish
   * between session, app, and user state based on key prefixes.
   *
   * @param state The state map to update.
   */
  private void updateState(Map<String, Object> stateDelta, Map<String, Object> state) {
    stateDelta.forEach(
        (key, value) -> {
          if (value == State.REMOVED) {
            state.remove(key);
          } else {
            state.put(key, value);
          }
        });
  }
}
