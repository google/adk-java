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
package com.example.workflows;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.Context;
import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.Gemini;
import com.google.adk.runner.Runner;
import com.google.adk.workflow.FunctionNodes;
import com.google.adk.workflow.Node;
import com.google.adk.workflow.Route;
import com.google.adk.workflow.Workflow;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;

/**
 * A port of adk-python's {@code route} workflow sample: an agent classifies the user's input as a
 * question, a statement, or something else, and a node routes it to the agent or node that handles
 * that category.
 */
public final class RouteWorkflow {

  /** Google Cloud project billed for model calls. Replace with your own project ID. */
  private static final String PROJECT = "your-project-id";

  private static final String USER_ID = "user";

  /** Builds the workflow, with every agent on {@code model}. */
  public static Workflow create(BaseLlm model) {
    Node processInput =
        FunctionNodes.of("process_input", String.class, Void.class, RouteWorkflow::processInput);
    Node routeOnCategory =
        FunctionNodes.of(
            "route_on_category", InputCategory.class, Void.class, RouteWorkflow::routeOnCategory);
    Node handleOther =
        FunctionNodes.of("handle_other", Void.class, Event.class, RouteWorkflow::handleOther);
    return Workflow.builder()
        .name("route")
        .edges(g ->
            g.fromStart()
                .chain(processInput, classifyInputAgent(model), routeOnCategory)
                .route(r -> {
                  r.on("question").then(answerQuestionAgent(model));
                  r.on("statement").then(commentOnStatementAgent(model));
                  r.on("other").then(handleOther);
                }))
        .build();
  }

  /**
   * Runs the workflow on a question, a statement, and a request, each in its own session, and
   * prints each reply. It calls Gemini, so it needs the credentials the README describes.
   */
  public static void main(String[] args) {
    try (Client client =
        Client.builder().enterprise(true).project(PROJECT).location("global").build()) {
      Gemini model = new Gemini("gemini-4-hydrogen", client);
      App app = App.builder().name("route").rootNode(create(model)).build();
      Runner runner = Runner.builder().app(app).build();
      ImmutableList<String> inputs =
          ImmutableList.of(
              "What is the capital of France?",
              "The weather is very nice today.",
              "Translate bonjour to english");
      for (String input : inputs) {
        System.out.println("\n=== " + input);
        String sessionId =
            runner.sessionService().createSession(app.name(), USER_ID).blockingGet().id();
        runner
            .runAsync(USER_ID, sessionId, Content.fromParts(Part.fromText(input)))
            .blockingForEach(event -> {
              String text = event.stringifyContent();
              if (!text.isBlank()) {
                System.out.println("[" + event.author() + "] " + text);
              }
            });
      }
    }
  }

  /** Stores the user's input in state, where the agents' instructions read it. */
  private static Void processInput(Context context, String input) {
    context.state().put("input", input);
    return null;
  }

  /** Routes on the classifier's category. */
  private static Void routeOnCategory(Context context, InputCategory category) {
    context.routes(ImmutableList.of(new Route.Tag(category.category())));
    return null;
  }

  private static Event handleOther(Context context, Void unused) {
    String reply = "Sorry I can only answer questions or comment on statements.";
    return Event.builder()
        .id(context.invocationContext().newUuid())
        .content(Content.builder().role("model").parts(Part.fromText(reply)).build())
        .build();
  }

  /** The classifier's structured answer, with the field of adk-python's {@code InputCategory}. */
  private record InputCategory(String category) {}

  /** The schema of {@link InputCategory}, which the classifier's answer must match. */
  private static final Schema INPUT_CATEGORY_SCHEMA =
      Schema.builder()
          .type(Type.Known.OBJECT)
          .properties(
              ImmutableMap.of(
                  "category",
                  Schema.builder()
                      .type(Type.Known.STRING)
                      .enum_("question", "statement", "other")
                      .build()))
          .required("category")
          .build();

  private static LlmAgent classifyInputAgent(BaseLlm model) {
    return LlmAgent.builder()
        .name("classify_input")
        .model(model)
        // Takes the user's message as its user turn and outputs the parsed category.
        .mode(AgentMode.SINGLE_TURN)
        .instruction("Based on this input, decide which category it belongs to: {input}")
        .outputSchema(INPUT_CATEGORY_SCHEMA)
        .outputKey("category")
        .build();
  }

  private static LlmAgent answerQuestionAgent(BaseLlm model) {
    return LlmAgent.builder()
        .name("answer_question")
        .model(model)
        // Takes the user's message as its user turn and outputs its reply.
        .mode(AgentMode.SINGLE_TURN)
        .instruction("Answer the question: {input}")
        .build();
  }

  private static LlmAgent commentOnStatementAgent(BaseLlm model) {
    return LlmAgent.builder()
        .name("comment_on_statement")
        .model(model)
        // Takes the user's message as its user turn and outputs its reply.
        .mode(AgentMode.SINGLE_TURN)
        .instruction("Comment on the statement: {input}")
        .build();
  }

  private RouteWorkflow() {}
}
