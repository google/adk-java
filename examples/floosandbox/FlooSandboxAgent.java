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
package com.example.floosandbox;

import com.google.adk.agents.LlmAgent;
import com.google.adk.codeexecutors.FlooCodeExecutor;

/** An agent that runs the code it writes in an isolated Floo sandbox. */
public class FlooSandboxAgent {
  public static final LlmAgent ROOT_AGENT =
      LlmAgent.builder()
          .name("floo_sandbox_agent")
          .description("Agent that executes Python code in a Floo sandbox.")
          .model("gemini-2.0-flash")
          .instruction(
              """
              You are a data analysis agent. When a question needs computation,
              write Python code and run it with the code execution tool. The code
              runs in an isolated Floo sandbox with Python 3.12; print the result
              so you can read it back and answer from it.
              """)
          .codeExecutor(new FlooCodeExecutor())
          .build();

  private FlooSandboxAgent() {}
}
