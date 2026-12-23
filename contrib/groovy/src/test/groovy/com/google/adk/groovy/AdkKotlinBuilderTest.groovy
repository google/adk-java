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
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertTrue

import com.google.adk.kt.agents.ContextCacheConfig
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.SequentialAgent
import com.google.adk.kt.apps.App
import com.google.adk.kt.auth.AuthCredential
import com.google.adk.kt.interop.FunctionNodes
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Part
import groovy.transform.CompileStatic
import kotlinx.coroutines.flow.Flow
import org.junit.jupiter.api.Test

class AdkKotlinBuilderTest {

  private static class StubKotlinModel implements Model {
    @Override
    String getName() {
      return 'gemini-4-hydrogen'
    }

    @Override
    Flow<LlmResponse> generateContent(LlmRequest request, boolean stream) {
      return null
    }
  }

  private static Model stubModel() {
    return new StubKotlinModel()
  }

  @Test
  void dynamicAdkKotlinAgentsAndNestedPropertyClosures() {
    def agent = LlmAgent {
      name = 'kt_dyn_agent'
      model stubModel()
      description 'Built from Groovy via adk-kotlin'
      instruction 'Be concise.'
      generateContentConfig {
        temperature = 0.25f
        maxOutputTokens 512
        systemInstruction new Content('system', [Part { text = 'Helpful assistant' }])
      }
      nodeConfig {
        retryConfig {
          maxAttempts = 3
        }
      }
    }

    assertEquals('kt_dyn_agent', agent.name)
    assertEquals('Built from Groovy via adk-kotlin', agent.description)
    assertEquals(0.25f, agent.generateContentConfig.temperature)
    assertEquals(512, agent.generateContentConfig.maxOutputTokens)
    assertEquals('Helpful assistant', agent.generateContentConfig.systemInstruction.parts[0].text)
    assertEquals(3, agent.config.retryConfig.maxAttempts)

    def app = App {
      appName = 'kt_app'
      rootAgent SequentialAgent {
        name 'kt_seq'
        subAgents(agent)
      }
    }

    assertEquals('kt_app', app.appName)
    assertEquals('kt_seq', app.rootAgent.name)
  }

  @Test
  void dynamicAdkKotlinConfigsNestedTypesAndParameterizedFunctionNodes() {
    def runConfig = RunConfig {
      maxLlmCalls 20
      live {
        saveLiveBlob true
      }
    }

    assertEquals(20, runConfig.maxLlmCalls)
    assertTrue(runConfig.live.saveLiveBlob)

    def cacheConfig = ContextCacheConfig {
      cacheIntervals 5
      ttlMillis 60_000L
    }

    assertEquals(5, cacheConfig.cacheIntervals)
    assertEquals('60s', cacheConfig.ttlString)

    def oauth = AuthCredential.OAuth2 {
      clientId = 'cid-123'
      clientSecret 'csec-456'
    }

    assertEquals('cid-123', oauth.clientId)
    assertNotNull(oauth.clientSecret)

    def fnNode = FunctionNodes(String, Integer) {
      name 'kt_len'
      body { ctx, input -> input.length() }
    }

    assertEquals('kt_len', fnNode.name)
  }

  @Test
  @CompileStatic
  void compileStaticAdkKotlinBuilders() {
    LlmAgent agent = LlmAgent {
      name = 'kt_static_agent'
      model = stubModel()
      instruction 'Static Groovy + ADK Kotlin!'
      generateContentConfig {
        temperature = 0.1f
        maxOutputTokens = 256
        systemInstruction new Content('system', [Part { text = 'Static system prompt' }])
      }
      nodeConfig {
        retryConfig {
          maxAttempts = 4
        }
      }
    }

    assertEquals('kt_static_agent', agent.name)
    assertEquals(0.1f, agent.generateContentConfig.temperature)
    assertEquals(256, agent.generateContentConfig.maxOutputTokens)
    assertEquals('Static system prompt', agent.generateContentConfig.systemInstruction.parts[0].text)
    assertEquals(4, agent.config.retryConfig.maxAttempts)

    RunConfig runConfig = RunConfig {
      maxLlmCalls = 12
      live {
        saveLiveBlob = true
      }
    }

    assertEquals(12, runConfig.maxLlmCalls)
    assertTrue(runConfig.live.saveLiveBlob)

    AuthCredential.OAuth2 oauth = AuthCredential.OAuth2 {
      clientId = 'static-cid'
      clientSecret 'static-secret'
    }
    assertEquals('static-cid', oauth.clientId)

    App app = App {
      appName = 'kt_static_app'
      rootAgent SequentialAgent {
        name 'kt_static_seq'
        subAgents(agent)
      }
    }

    assertEquals('kt_static_app', app.appName)
    assertEquals('kt_static_seq', app.rootAgent.name)
  }
}
