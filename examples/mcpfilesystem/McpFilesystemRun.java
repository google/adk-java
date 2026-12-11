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

package com.example.mcpfilesystem;

import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.memory.InMemoryMemoryService;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.InMemorySessionService;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Console runner that exercises {@link McpFilesystemAgent}. */
public final class McpFilesystemRun {
  /** Google Cloud project billed for model calls. Replace with your own project ID. */
  private static final String PROJECT = "your-project-id";

  private final String userId;
  private final String sessionId;
  private final Runner runner;

  private McpFilesystemRun(LlmAgent agent) {
    String appName = "mcp-filesystem-app";
    this.userId = "mcp-filesystem-user";
    this.sessionId = UUID.randomUUID().toString();

    InMemorySessionService sessionService = new InMemorySessionService();
    this.runner =
        new Runner(
            agent,
            appName,
            new InMemoryArtifactService(),
            sessionService,
            new InMemoryMemoryService());

    ConcurrentMap<String, Object> initialState = new ConcurrentHashMap<>();
    var unused =
        sessionService.createSession(appName, userId, initialState, sessionId).blockingGet();
  }

  private void run(String prompt) {
    System.out.println("You> " + prompt);
    Content userMessage =
        Content.builder()
            .role("user")
            .parts(ImmutableList.of(Part.builder().text(prompt).build()))
            .build();
    RunConfig runConfig = RunConfig.builder().build();
    Flowable<Event> eventStream =
        this.runner.runAsync(this.userId, this.sessionId, userMessage, runConfig);
    List<Event> agentEvents = Lists.newArrayList(eventStream.blockingIterable());

    StringBuilder sb = new StringBuilder();
    sb.append("Agent> ");
    for (Event event : agentEvents) {
      sb.append(event.stringifyContent().stripTrailing());
    }
    System.out.println(sb);
  }

  /**
   * Entry point for the sample runner.
   *
   * @param args Optional command-line arguments. Pass {@code --run-extended} for additional
   *     prompts.
   */
  public static void main(String[] args) {
    try (Client client =
        Client.builder().enterprise(true).project(PROJECT).location("global").build()) {
      LlmAgent agent = McpFilesystemAgent.create(client);
      McpFilesystemRun runner = new McpFilesystemRun(agent);
      try {
        runner.run("List the files available in /tmp/mcp-demo");
        if (args.length > 0 && Objects.equals(args[0], "--run-extended")) {
          runner.run(
              "Create or overwrite /tmp/mcp-demo/notes.txt with the text 'MCP demo note generated"
                  + " by the sample.'");
          runner.run("Read /tmp/mcp-demo/notes.txt to confirm the contents.");
          runner.run("Search /tmp/mcp-demo for the phrase 'MCP demo note'.");
          runner.run(
              "Append the line 'Appended by the extended run.' to /tmp/mcp-demo/notes.txt and show"
                  + " the updated file.");
        }
      } finally {
        agent
            .toolsets()
            .forEach(toolset -> {
              try {
                toolset.close();
              } catch (Exception e) {
                System.err.println("Failed to close toolset: " + e.getMessage());
              }
            });
      }
    }
  }
}
