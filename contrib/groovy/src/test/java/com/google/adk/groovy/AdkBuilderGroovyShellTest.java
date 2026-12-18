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

package com.google.adk.groovy;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.adk.agents.LlmAgent;
import groovy.lang.GroovyShell;
import groovy.lang.MissingMethodException;
import java.net.URL;
import org.junit.jupiter.api.Test;

class AdkBuilderGroovyShellTest {

  @Test
  void evaluatesDynamicScriptWithStarImports() {
    GroovyShell shell = new GroovyShell();
    Object result =
        shell.evaluate(
            """
            import com.google.adk.agents.*
            import com.google.genai.types.*

            LlmAgent {
              name 'shell_agent'
              model 'gemini-4-hydrogen'
              generateContentConfig {
                temperature = 0.3f
              }
            }
            """);

    assertThat(result).isInstanceOf(LlmAgent.class);
    LlmAgent agent = (LlmAgent) result;
    assertThat(agent.name()).isEqualTo("shell_agent");
    assertThat(agent.generateContentConfig()).isPresent();
    assertThat(agent.generateContentConfig().get().temperature()).hasValue(0.3f);
  }

  @Test
  void evaluatesCompileStaticScript() {
    GroovyShell shell = new GroovyShell();
    Object result =
        shell.evaluate(
            """
            import com.google.adk.agents.LlmAgent
            import com.google.adk.agents.RunConfig
            import groovy.transform.CompileStatic

            @CompileStatic
            String buildSummary() {
              LlmAgent agent = LlmAgent {
                name = 'static_shell_agent'
                model 'gemini-4-hydrogen'
              }
              RunConfig cfg = RunConfig {
                maxLlmCalls 7
              }
              return "${agent.name()}:${cfg.maxLlmCalls()}"
            }

            buildSummary()
            """);

    assertThat(result).isEqualTo("static_shell_agent:7");
  }

  @Test
  void doesNotTransformNonAdkClassesWithBuilderMethod() {
    GroovyShell shell = new GroovyShell();
    assertThrows(
        MissingMethodException.class,
        () ->
            shell.evaluate(
                """
                class ExternalWidget {
                  String label
                  static class Builder {
                    String label
                    Builder label(String label) { this.label = label; return this }
                    ExternalWidget build() { new ExternalWidget(label: label) }
                  }
                  static Builder builder() { new Builder() }
                }

                ExternalWidget {
                  label 'hello'
                }
                """));
  }

  @Test
  void bundlesServiceRegistrationAndGdslDescriptorOnClasspath() {
    ClassLoader cl = AdkBuilderGroovyShellTest.class.getClassLoader();
    URL serviceUrl =
        cl.getResource("META-INF/services/org.codehaus.groovy.transform.ASTTransformation");
    URL gdslUrl = cl.getResource("adk-builders.gdsl");

    assertThat(serviceUrl).isNotNull();
    assertThat(gdslUrl).isNotNull();
  }
}
