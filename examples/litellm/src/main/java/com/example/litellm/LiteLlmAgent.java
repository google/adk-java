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

package com.example.litellm;

import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.models.chat.ChatCompletionsHttpClient;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.tools.FunctionTool;
import com.google.genai.types.Content;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** A tool-calling agent that uses a model alias configured on LiteLLM Proxy. */
public final class LiteLlmAgent {
  private LiteLlmAgent() {}

  static BaseLlm proxyModel(String alias, String baseUrl, @Nullable String apiKey) {
    HttpOptions.Builder options = HttpOptions.builder().baseUrl(baseUrl);
    if (apiKey != null && !apiKey.isBlank()) {
      options.headers(Map.of("Authorization", "Bearer " + apiKey));
    }
    var client = new ChatCompletionsHttpClient(options.build());
    return new BaseLlm(alias) {
      @Override
      public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
        return client.complete(request.toBuilder().model(model()).build(), stream);
      }

      @Override
      public BaseLlmConnection connect(LlmRequest request) {
        throw new UnsupportedOperationException("Chat Completions does not support Live sessions");
      }
    };
  }

  /** A local tool so the agent can answer without contacting an external data service. */
  public static Map<String, Object> lookupStock(String item) {
    return Map.of("quantity", "pencil".equalsIgnoreCase(item) ? 12 : 0);
  }

  static Flowable<String> run(BaseLlm model) {
    LlmAgent agent =
        LlmAgent.builder()
            .name("inventory")
            .model(model)
            .instruction("Always call lookupStock with the singular item name before answering.")
            .tools(FunctionTool.create(LiteLlmAgent.class, "lookupStock"))
            .build();
    var runner = new InMemoryRunner(agent);
    RunConfig config =
        RunConfig.builder().autoCreateSession(true).streamingMode(StreamingMode.SSE).build();
    Content question = Content.fromParts(Part.fromText("How many pencils are in stock?"));
    // The final event repeats the accumulated text. Print each delta only once.
    return runner
        .runAsync("user", "inventory-session", question, config)
        .doOnNext(
            event -> {
              if (event.errorMessage().isPresent()) {
                throw new IllegalStateException(event.errorMessage().get());
              }
            })
        .filter(event -> event.partial().orElse(false))
        .flatMapIterable(event -> event.content().flatMap(Content::parts).orElse(List.of()))
        .filter(part -> !part.thought().orElse(false) && part.text().isPresent())
        .map(part -> part.text().get());
  }

  public static void main(String[] args) {
    BaseLlm model =
        proxyModel(
            requiredSetting("LITELLM_MODEL"),
            requiredSetting("LITELLM_PROXY_API_BASE"),
            System.getenv("LITELLM_PROXY_API_KEY"));
    run(model).blockingForEach(System.out::print);
    System.out.println();
  }

  private static String requiredSetting(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("Set " + name + " before running this example");
    }
    return value;
  }
}
