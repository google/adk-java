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

package com.google.adk.runner;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.LlmAgent;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.memory.InMemoryMemoryService;
import com.google.adk.plugins.Plugin;
import com.google.adk.sessions.InMemorySessionService;
import com.google.common.collect.ImmutableList;
import java.util.List;

/** The class for the in-memory GenAi runner, using in-memory artifact and session services. */
public class InMemoryRunner extends Runner {

  /**
   * Creates an in-memory runner for {@code agent}.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   */
  public InMemoryRunner(BaseAgent agent) {
    this(agent, /* appName= */ agent.name(), ImmutableList.of());
  }

  /**
   * Creates an in-memory runner for {@code agent}.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   */
  public InMemoryRunner(BaseAgent agent, String appName) {
    this(agent, appName, ImmutableList.of());
  }

  /**
   * Creates an in-memory runner for {@code agent}.
   *
   * @throws IllegalArgumentException if any agent in {@code agent}'s tree sets a mode, which needs
   *     the root {@link LlmAgent} passed as an app's root node.
   */
  public InMemoryRunner(BaseAgent agent, String appName, List<? extends Plugin> plugins) {
    super(
        agent,
        appName,
        new InMemoryArtifactService(),
        new InMemorySessionService(),
        new InMemoryMemoryService(),
        plugins);
  }
}
