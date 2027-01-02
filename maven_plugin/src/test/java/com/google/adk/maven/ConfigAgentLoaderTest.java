/*
 * Copyright 2027 Google LLC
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

package com.google.adk.maven;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.adk.agents.LlmAgent;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.memory.InMemoryMemoryService;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.web.service.RunnerService;
import com.google.common.collect.ImmutableList;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ConfigAgentLoaderTest {

  @TempDir Path tempDir;

  @Test
  void hotReload_whenYamlUpdated_invalidatesRunnerServiceCache() throws Exception {
    Path agentDir = tempDir.resolve("my_agent");
    Files.createDirectories(agentDir);
    Path yamlPath = agentDir.resolve("root_agent.yaml");
    Files.writeString(
        yamlPath, "name: my_agent\nmodel: gemini-2.5-flash\ninstruction: Version 1\n");

    ConfigAgentLoader loader = new ConfigAgentLoader(tempDir.toString(), true);
    try {
      RunnerService runnerService =
          new RunnerService(
              loader,
              new InMemoryArtifactService(),
              new InMemorySessionService(),
              new InMemoryMemoryService(),
              ImmutableList.of());

      Runner initialRunner = runnerService.getRunner("my_agent");
      assertThat(((LlmAgent) initialRunner.agent()).instruction().toString()).contains("Version 1");

      CountDownLatch updatedLatch = new CountDownLatch(1);
      loader.addAgentUpdateListener(
          agentName -> {
            if ("my_agent".equals(agentName)) {
              updatedLatch.countDown();
            }
          });

      Files.writeString(
          yamlPath, "name: my_agent\nmodel: gemini-2.5-flash\ninstruction: Version 2\n");

      assertThat(updatedLatch.await(10, TimeUnit.SECONDS)).isTrue();

      Runner refreshedRunner = runnerService.getRunner("my_agent");
      assertThat(refreshedRunner).isNotSameInstanceAs(initialRunner);
      assertThat(((LlmAgent) refreshedRunner.agent()).instruction().toString())
          .contains("Version 2");
    } finally {
      loader.stop();
    }
  }

  @Test
  void hotReload_whenYamlDeleted_evictsRunnerFromRunnerServiceCache() throws Exception {
    Path agentDir = tempDir.resolve("my_agent");
    Files.createDirectories(agentDir);
    Path yamlPath = agentDir.resolve("root_agent.yaml");
    Files.writeString(
        yamlPath, "name: my_agent\nmodel: gemini-2.5-flash\ninstruction: Version 1\n");

    ConfigAgentLoader loader = new ConfigAgentLoader(tempDir.toString(), true);
    try {
      RunnerService runnerService =
          new RunnerService(
              loader,
              new InMemoryArtifactService(),
              new InMemorySessionService(),
              new InMemoryMemoryService(),
              ImmutableList.of());

      assertThat(runnerService.getRunner("my_agent")).isNotNull();

      CountDownLatch deletedLatch = new CountDownLatch(1);
      loader.addAgentUpdateListener(
          agentName -> {
            if ("my_agent".equals(agentName)) {
              deletedLatch.countDown();
            }
          });

      Files.delete(yamlPath);

      assertThat(deletedLatch.await(10, TimeUnit.SECONDS)).isTrue();

      ResponseStatusException thrown =
          assertThrows(ResponseStatusException.class, () -> runnerService.getRunner("my_agent"));
      assertThat(thrown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    } finally {
      loader.stop();
    }
  }

  @Test
  void hotReload_whenOneListenerThrows_notifiesRemainingListeners() throws Exception {
    Path agentDir = tempDir.resolve("my_agent");
    Files.createDirectories(agentDir);
    Path yamlPath = agentDir.resolve("root_agent.yaml");
    Files.writeString(
        yamlPath, "name: my_agent\nmodel: gemini-2.5-flash\ninstruction: Version 1\n");

    ConfigAgentLoader loader = new ConfigAgentLoader(tempDir.toString(), true);
    try {
      CountDownLatch latch = new CountDownLatch(1);
      AtomicReference<String> notifiedAgent = new AtomicReference<>();
      loader.addAgentUpdateListener(
          agentName -> {
            throw new IllegalStateException("Simulated listener failure");
          });
      loader.addAgentUpdateListener(
          agentName -> {
            notifiedAgent.set(agentName);
            latch.countDown();
          });

      Files.writeString(
          yamlPath, "name: my_agent\nmodel: gemini-2.5-flash\ninstruction: Version 2\n");

      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(notifiedAgent.get()).isEqualTo("my_agent");
    } finally {
      loader.stop();
    }
  }
}
