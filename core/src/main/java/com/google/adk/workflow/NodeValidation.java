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

package com.google.adk.workflow;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.collect.ImmutableSortedSet.toImmutableSortedSet;
import static java.util.Comparator.naturalOrder;

import com.google.adk.agents.BaseAgent;
import com.google.adk.annotations.Experimental;
import com.google.common.collect.ImmutableSortedSet;
import java.util.ArrayList;
import java.util.List;

/**
 * Checks that agents can run as workflow nodes, for code that runs an agent tree as nodes outside a
 * graph, such as a runner or a tool.
 *
 * <p>This class is only for use by Agent Development Kit.
 */
@Experimental
public final class NodeValidation {

  private NodeValidation() {}

  /**
   * Throws {@link IllegalArgumentException} if a name of {@code agent}, its ancestors or an agent
   * below it can't be a node name, as {@code agent} runs as a node under its ancestors' paths.
   */
  public static void validateAgentNames(BaseAgent agent) {
    List<BaseAgent> agents = new ArrayList<>();
    addTree(agent, agents);
    for (BaseAgent ancestor = agent.parentAgent();
        ancestor != null;
        ancestor = ancestor.parentAgent()) {
      agents.add(ancestor);
    }
    ImmutableSortedSet<String> invalidNames =
        agents.stream()
            .map(BaseAgent::name)
            // A mock agent's name stays null.
            .filter(name -> name != null && !NodeNames.isValid(name))
            .collect(toImmutableSortedSet(naturalOrder()));
    checkArgument(
        invalidNames.isEmpty(),
        "Agents %s run as workflow nodes, so their names must not contain '.'.",
        invalidNames);
  }

  private static void addTree(BaseAgent agent, List<BaseAgent> agents) {
    agents.add(agent);
    if (agent.subAgents() != null) {
      agent.subAgents().forEach(subAgent -> addTree(subAgent, agents));
    }
  }
}
