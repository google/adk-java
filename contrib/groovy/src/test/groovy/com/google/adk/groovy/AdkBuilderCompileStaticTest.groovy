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
import com.google.adk.agents.LlmAgent
import com.google.adk.agents.RunConfig
import com.google.adk.agents.SequentialAgent
import com.google.adk.apps.App
import com.google.adk.apps.ResumabilityConfig
import com.google.adk.artifacts.InMemoryArtifactService
import com.google.adk.classifiers.Question
import com.google.adk.sessions.InMemorySessionService
import com.google.adk.sessions.Session
import com.google.genai.types.Content
import com.google.genai.types.GenerateContentConfig
import com.google.genai.types.Part
import groovy.transform.CompileStatic
import org.junit.jupiter.api.Test

@CompileStatic
class AdkBuilderCompileStaticTest {

  @Test
  void staticManualAndNestedPropertyClosures() {
    LlmAgent agent = LlmAgent {
      name = 'static_agent'
      description = 'Compiled statically'
      model 'gemini-4-hydrogen'
      instruction 'Respond succinctly.'
      generateContentConfig {
        temperature = 0.2f
        maxOutputTokens 512
        thinkingConfig {
          includeThoughts true
          thinkingBudget = 512
        }
      }
      beforeModelCallbackSync { ctx, req -> Optional.empty() }
    }

    assertEquals('static_agent', agent.name())
    assertEquals('Compiled statically', agent.description())
    assertTrue(agent.generateContentConfig().isPresent())
    GenerateContentConfig gcc = agent.generateContentConfig().get()
    assertEquals(0.2f, gcc.temperature().get())
    assertEquals(512, gcc.thinkingConfig().get().thinkingBudget().get())
    assertFalse(agent.beforeModelCallback().isEmpty())

    SequentialAgent seq = SequentialAgent {
      name 'static_seq'
      subAgents([agent])
    }
    assertEquals('static_seq', seq.name())
    assertEquals(1, seq.subAgents().size())
  }

  @Test
  void staticAutoValueAndGenAiBuilders() {
    RunConfig runConfig = RunConfig {
      maxLlmCalls = 15
      streamingMode RunConfig.StreamingMode.NONE
    }
    assertEquals(15, runConfig.maxLlmCalls())

    ResumabilityConfig resumability = ResumabilityConfig {
      resumable = true
    }
    assertTrue(resumability.isResumable())

    Content content = Content {
      role 'user'
      parts([Part { text = 'Hello from static Groovy' }])
    }
    assertEquals('Hello from static Groovy', content.text())

    App app = App {
      name 'static_app'
      rootAgent LlmAgent {
        name 'root_static'
        model 'gemini-4-hydrogen'
      }
      resumabilityConfig {
        resumable true
      }
    }
    assertEquals('static_app', app.name())
    assertNotNull(app.resumabilityConfig())
    assertTrue(app.resumabilityConfig().isResumable())
  }

  @Test
  void staticParameterizedInnerAndAgentExecutorBuilders() {
    Session session = Session('static-session') {
      appName = 'static-app'
      userId 'static-user'
    }
    assertEquals('static-session', session.id())
    assertEquals('static-app', session.appName())
    assertEquals('static-user', session.userId())

    Question.Choice choice = Question.Choice {
      instructions 'Choose one'
      criterion 'yes', 'Affirmative'
      criterion 'no', 'Negative'
    }
    assertEquals(2, choice.criteria().size())

    AgentExecutor executor = AgentExecutor {
      agent LlmAgent {
        name 'static_a2a'
        model 'gemini-4-hydrogen'
      }
      appName 'static-a2a-app'
      artifactService new InMemoryArtifactService()
      sessionService new InMemorySessionService()
      agentExecutorConfig AgentExecutorConfig {
        outputMode AgentExecutorConfig.OutputMode.ARTIFACT_PER_RUN
      }
    }
    assertNotNull(executor)
  }
}
