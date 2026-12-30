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

package com.google.adk.groovy

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertTrue

import com.google.adk.a2a.executor.AgentExecutor
import com.google.adk.a2a.executor.AgentExecutorConfig
import com.google.adk.agents.Instruction
import com.google.adk.agents.LlmAgent
import com.google.adk.agents.LlmAgent as AliasedAgent
import com.google.adk.agents.RunConfig
import com.google.adk.agents.SequentialAgent
import com.google.adk.apps.App
import com.google.adk.apps.ResumabilityConfig
import com.google.adk.artifacts.InMemoryArtifactService
import com.google.adk.classifiers.Question
import com.google.adk.classifiers.Question.Choice
import com.google.adk.events.Event
import com.google.adk.events.EventActions
import com.google.adk.models.LlmRequest
import com.google.adk.models.Model
import com.google.adk.plugins.agentanalytics.BigQueryLoggerConfig
import com.google.adk.runner.Runner
import com.google.adk.sessions.InMemorySessionService
import com.google.adk.sessions.Session
import com.google.adk.workflow.FunctionNodes
import com.google.adk.workflow.NodeConfig
import com.google.genai.types.Content
import com.google.genai.types.GenerateContentConfig
import com.google.genai.types.Part
import com.google.genai.types.ThinkingConfig
import java.time.Duration
import org.junit.jupiter.api.Test

class AdkBuilderDynamicTest {

  static class LocalShadowedHelper {
    String captured

    static class Builder {
      String value

      Builder value(String v) {
        this.value = v
        return this
      }

      LocalShadowedHelper build() {
        return new LocalShadowedHelper(captured: value)
      }
    }

    static Builder builder() {
      return new Builder()
    }
  }

  // Shadows any builder transform by declaring a method with the same name on the enclosing class.
  String LlmAgent(Closure<?> body) {
    return 'shadowed-method'
  }

  @Test
  void manualAdkBuildersWithCommandExpressions() {
    def agent = AliasedAgent {
      name 'weather_agent'
      description 'Answers weather questions'
      model 'gemini-4-hydrogen'
      instruction 'Be concise.'
    }

    assertEquals('weather_agent', agent.name())
    assertEquals('Answers weather questions', agent.description())
    assertEquals('gemini-4-hydrogen', agent.model().get().modelName().get())
    assertEquals('Be concise.', ((Instruction.Static) agent.instruction()).instruction())

    def seq = SequentialAgent {
      name 'pipeline'
      subAgents(
          AliasedAgent {
            name 'step_one'
            model 'gemini-4-hydrogen'
          },
          AliasedAgent {
            name 'step_two'
            model 'gemini-4-hydrogen'
          }
      )
    }

    assertEquals('pipeline', seq.name())
    assertEquals(2, seq.subAgents().size())
    assertEquals('step_one', seq.subAgents()[0].name())
    assertEquals('step_two', seq.subAgents()[1].name())
  }

  @Test
  void autoValueAdkBuilders() {
    def runConfig = RunConfig {
      maxLlmCalls 42
      streamingMode RunConfig.StreamingMode.SSE
      saveInputBlobsAsArtifacts true
    }

    assertEquals(42, runConfig.maxLlmCalls())
    assertEquals(RunConfig.StreamingMode.SSE, runConfig.streamingMode())
    assertTrue(runConfig.saveInputBlobsAsArtifacts())

    def resumability = ResumabilityConfig {
      resumable true
    }
    assertTrue(resumability.isResumable())

    def builtModel = Model {
      modelName 'gemini-4-neon'
    }
    assertEquals('gemini-4-neon', builtModel.modelName().get())

    def nodeConfig = NodeConfig {
      timeout Duration.ofSeconds(10)
    }
    assertEquals(Duration.ofSeconds(10), nodeConfig.timeout().get())

    def llmRequest = LlmRequest {
      model 'gemini-4-hydrogen'
      contents([Content { role 'user'; parts([Part { text 'hello' }]) }])
    }
    assertEquals('gemini-4-hydrogen', llmRequest.model().get())
    assertEquals(1, llmRequest.contents().size())
  }

  @Test
  void googleGenAiBuilders() {
    def config = GenerateContentConfig {
      temperature 0.25f
      maxOutputTokens 1024
      thinkingConfig ThinkingConfig {
        includeThoughts true
        thinkingBudget 512
      }
      systemInstruction Content {
        role 'system'
        parts([Part { text 'Act as an assistant.' }])
      }
    }

    assertEquals(0.25f, config.temperature().get())
    assertEquals(1024, config.maxOutputTokens().get())
    assertTrue(config.thinkingConfig().get().includeThoughts().get())
    assertEquals(512, config.thinkingConfig().get().thinkingBudget().get())
    assertEquals('Act as an assistant.', config.systemInstruction().get().text())
  }

  @Test
  void parameterizedBuilders() {
    def session = Session('sess-123') {
      appName 'demo-app'
      userId 'user-1'
    }

    assertEquals('sess-123', session.id())
    assertEquals('demo-app', session.appName())
    assertEquals('user-1', session.userId())

    def baseConfig = RunConfig {
      maxLlmCalls 10
      autoCreateSession true
    }
    def derivedConfig = RunConfig(baseConfig) {
      maxLlmCalls 99
    }

    assertEquals(99, derivedConfig.maxLlmCalls())
    assertTrue(derivedConfig.autoCreateSession())

    def fnNode = FunctionNodes(String, Integer) {
      name 'length_node'
      body { ctx, input -> input.length() }
    }
    assertEquals('length_node', fnNode.name())
  }

  @Test
  void nestedInnerClassesAndFullyQualifiedCalls() {
    def qualifiedChoice = Question.Choice {
      instructions 'Pick a tier'
      criterion 'fast', 'Low latency'
      criterion 'smart', 'High accuracy'
    }
    assertEquals(2, qualifiedChoice.criteria().size())

    def importedChoice = Choice {
      instructions 'Pick a color'
      criterion 'red', 'Warm'
      criterion 'blue', 'Cool'
    }
    assertEquals(2, importedChoice.criteria().size())

    def retryConfig = BigQueryLoggerConfig.RetryConfig {
      maxRetries 5
      initialDelay Duration.ofSeconds(2)
    }
    assertEquals(5, retryConfig.maxRetries())
    assertEquals(Duration.ofSeconds(2), retryConfig.initialDelay())

    def fqAgent = com.google.adk.agents.LlmAgent {
      name 'fq_agent'
      model 'gemini-4-hydrogen'
    }
    assertEquals('fq_agent', fqAgent.name())
  }

  @Test
  void agentExecutorFallbackWithoutStaticBuilderMethod() {
    def executor = AgentExecutor {
      agent AliasedAgent {
        name 'a2a_agent'
        model 'gemini-4-hydrogen'
      }
      appName 'a2a-app'
      artifactService new InMemoryArtifactService()
      sessionService new InMemorySessionService()
      agentExecutorConfig AgentExecutorConfig {
        outputMode AgentExecutorConfig.OutputMode.ARTIFACT_PER_EVENT
      }
    }
    assertNotNull(executor)
  }

  @Test
  void propertyAssignmentSugarAndLocalVariablePreservation() {
    def localVar = 'initial'
    def modelName = 'gemini-4-hydrogen'

    def agent = AliasedAgent {
      localVar = 'updated-local'
      def innerLocal = 'inner-agent'
      name = innerLocal
      model = modelName
      description = localVar
    }

    assertEquals('updated-local', localVar)
    assertEquals('inner-agent', agent.name())
    assertEquals('gemini-4-hydrogen', agent.model().get().modelName().get())
    assertEquals('updated-local', agent.description())

    def app = App {
      name = 'assigned_app'
      rootAgent = AliasedAgent {
        name = 'root'
        model = 'gemini-4-hydrogen'
      }
    }
    assertEquals('assigned_app', app.name())
    assertEquals('root', app.rootAgent().name())
  }

  @Test
  void nestedPropertyClosureSugar() {
    def agent = AliasedAgent {
      name 'nested_sugar_agent'
      model 'gemini-4-hydrogen'
      generateContentConfig {
        temperature = 0.15f
        thinkingConfig {
          includeThoughts true
          thinkingBudget = 2048
        }
      }
      nodeConfig {
        timeout Duration.ofSeconds(30)
      }
    }

    assertTrue(agent.generateContentConfig().isPresent())
    def gcc = agent.generateContentConfig().get()
    assertEquals(0.15f, gcc.temperature().get())
    assertTrue(gcc.thinkingConfig().get().includeThoughts().get())
    assertEquals(2048, gcc.thinkingConfig().get().thinkingBudget().get())
    assertEquals(Duration.ofSeconds(30), agent.config().timeout().get())

    def app = App {
      name 'resumable_app'
      rootAgent agent
      resumabilityConfig {
        resumable true
      }
    }
    assertNotNull(app.resumabilityConfig())
    assertTrue(app.resumabilityConfig().isResumable())
  }

  @Test
  void buildersInsideArbitraryClosuresAndRunnerAndEvents() {
    def agents = [1, 2].collect { i ->
      AliasedAgent {
        name "worker_$i"
        model 'gemini-4-hydrogen'
      }
    }
    assertEquals(['worker_1', 'worker_2'], agents*.name())

    def runner = Runner {
      agent agents[0]
      appName 'runner-app'
      artifactService new InMemoryArtifactService()
      sessionService new InMemorySessionService()
    }
    assertEquals('runner-app', runner.appName())

    def event = Event {
      id 'evt-1'
      author 'user'
      actions EventActions {
        stateDelta([key: 'value'])
      }
    }
    assertEquals('evt-1', event.id())
    assertEquals('value', event.actions().stateDelta()['key'])
  }

  @Test
  void nonInterferenceWithSamCallbacksClassicBuilderShadowingAndExternalClasses() {
    // SAM callback closure must NOT be treated as a nested builder.
    def agentWithCallback = AliasedAgent {
      name 'callback_agent'
      model 'gemini-4-hydrogen'
      beforeModelCallbackSync { ctx, req -> Optional.empty() }
    }
    assertFalse(agentWithCallback.beforeModelCallback().isEmpty())

    // Classic Java builder syntax continues to work untouched.
    def classic = LlmAgent.builder().name('classic').model('gemini-4-hydrogen').build()
    assertEquals('classic', classic.name())

    // Enclosing class method shadows the AST transform for `LlmAgent { ... }`.
    assertEquals('shadowed-method', LlmAgent { name 'ignored' })

    // Non-ADK/non-GenAI class with builder() is NOT rewritten by the global transform.
    boolean threwMissingMethod = false
    try {
      LocalShadowedHelper { value 'nope' }
    } catch (MissingMethodException expected) {
      threwMissingMethod = true
    }
    assertTrue(threwMissingMethod)
  }
}
