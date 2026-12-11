//JAVA 17+
//PREVIEW
//REPOS enola=https://docs.enola.dev/maven-repo/,mavencentral,jitpack
//DEPS com.google.adk:google-adk-parent:1.16.0@pom
//DEPS com.google.adk:google-adk-dev:1.16.0
//
// All this ^^^ should not be removed because https://JBang.dev needs this...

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

import com.google.adk.agents.LlmAgent;
import com.google.adk.models.Gemini;
import com.google.adk.web.AdkWebServer;
import com.google.genai.Client;

// Google Cloud project billed for model calls. Replace with your own project ID.
static final String PROJECT = "your-project-id";

void main() {
  Gemini model =
      new Gemini(
          "gemini-4-hydrogen",
          Client.builder().enterprise(true).project(PROJECT).location("global").build());
  AdkWebServer.start(
      LlmAgent.builder().name("AI").model(model).instruction("Be very grumpy!").build());
}
