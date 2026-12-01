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

package com.google.adk.models;

import com.google.adk.agents.InvocationContext;
import com.google.adk.utils.ModelNameUtils;
import io.reactivex.rxjava3.core.Flowable;

/**
 * Abstract base class for Large Language Models (LLMs).
 *
 * <p>Provides a common interface for interacting with different LLMs.
 */
public abstract class BaseLlm {

  /** The name of the LLM model, e.g. gemini-1.5-flash or gemini-1.5-flash-001. */
  private final String model;

  public BaseLlm(String model) {
    this.model = model;
  }

  /**
   * Returns the name of the LLM model.
   *
   * @return The name of the LLM model.
   */
  public String model() {
    return model;
  }

  /**
   * Generates one content from the given LLM request and tools.
   *
   * @param llmRequest The LLM request containing the input prompt and parameters.
   * @param stream A boolean flag indicating whether to stream the response.
   * @return A Flowable of LlmResponses. For non-streaming calls, it will only yield one
   *     LlmResponse. For streaming calls, it may yield more than one LlmResponse, but all yielded
   *     LlmResponses should be treated as one content by merging their parts.
   */
  public abstract Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream);

  /**
   * Generates content with invocation identity when supported by the model.
   *
   * <p>The default delegates to the existing two-argument API so providers need not implement
   * context-aware generation. Decorators can override this method for session-aware behavior.
   */
  public Flowable<LlmResponse> generateContent(
      LlmRequest llmRequest, boolean stream, InvocationContext context) {
    return generateContent(llmRequest, stream);
  }

  /** Creates a live connection to the LLM. */
  public abstract BaseLlmConnection connect(LlmRequest llmRequest);

  /**
   * Returns what this model supports. By default, {@link LlmCapabilities#outputSchemaAndTools()} is
   * false when {@link ModelNameUtils#isGemini2Model} accepts the {@link #model()} name and true
   * otherwise. Override it to report what the model itself supports.
   */
  public LlmCapabilities capabilities() {
    return LlmCapabilities.builder()
        .outputSchemaAndTools(!ModelNameUtils.isGemini2Model(model()))
        .build();
  }
}
