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

package com.google.adk.tools.computeruse;

import static java.lang.String.format;

import com.google.adk.events.ToolConfirmation;
import com.google.adk.models.LlmRequest;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.GenerateContentConfig;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Single;
import java.lang.reflect.Method;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A tool that wraps computer control functions for use with LLMs.
 *
 * <p>This tool automatically normalizes coordinates from a virtual coordinate space (by default
 * 1000x1000) to the actual screen size.
 */
public class ComputerUseTool extends FunctionTool {

  private static final Logger logger = LoggerFactory.getLogger(ComputerUseTool.class);

  private static final int DEFAULT_SCROLL_MAGNITUDE = 800;

  private final int[] screenSize;
  private final int[] coordinateSpace;
  private final boolean predefined;
  private final @Nullable ComputerActionQueue actionQueue;

  public ComputerUseTool(Object instance, Method func, int[] screenSize, int[] virtualScreenSize) {
    super(instance, func, /* isLongRunning= */ false);
    this.screenSize = screenSize;
    this.coordinateSpace = virtualScreenSize;
    this.predefined = false;
    this.actionQueue = null;
  }

  /**
   * Creates one of the model's built-in computer use actions on {@code computer}. It is sent
   * without a function declaration when the request configures computer use, and runs after the
   * actions already started on the same computer.
   */
  ComputerUseTool(
      Object instance,
      Method func,
      int[] screenSize,
      int[] virtualScreenSize,
      BaseComputer computer) {
    super(instance, func, /* isLongRunning= */ false);
    this.screenSize = screenSize;
    this.coordinateSpace = virtualScreenSize;
    this.predefined = true;
    this.actionQueue = ComputerActionQueue.forComputer(computer);
  }

  private int normalize(Object object, String coordinateName, int index) {
    if (!(object instanceof Number number)) {
      throw new IllegalArgumentException(format("%s coordinate must be numeric", coordinateName));
    }
    double coordinate = number.doubleValue();
    int normalized = (int) (coordinate / coordinateSpace[index] * screenSize[index]);
    // Clamp to screen bounds
    int clamped = Math.max(0, Math.min(normalized, screenSize[index] - 1));
    logger.atDebug().log(
        format(
            "%s: %.2f, normalized %s: %d, screen %s size: %d, coordinate-space %s size: %d, "
                + "clamped %s: %d",
            coordinateName,
            coordinate,
            coordinateName,
            normalized,
            coordinateName,
            screenSize[index],
            coordinateName,
            coordinateSpace[index],
            coordinateName,
            clamped));
    return clamped;
  }

  private int normalizeX(Object xObj) {
    return normalize(xObj, "x", 0);
  }

  private int normalizeY(Object yObj) {
    return normalize(yObj, "y", 1);
  }

  @Override
  public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
    Optional<ToolConfirmation> confirmation = toolContext.toolConfirmation();
    // As in Python, only a flagged action waits; other actions in the same response still run.
    if (confirmation.isEmpty()) {
      Optional<String> hint = confirmationHint(args);
      if (hint.isPresent()) {
        toolContext.requestConfirmation(hint.get());
        toolContext.eventActions().setSkipSummarization(true);
        return Single.just(
            ImmutableMap.of(
                "error", "This tool call requires confirmation, please approve or reject."));
      }
    } else if (!confirmation.get().confirmed()) {
      return Single.just(ImmutableMap.of("error", "This tool call is rejected."));
    }

    Map<String, Object> normalizedArgs = new HashMap<>(args);
    for (String xName : ImmutableList.of("x", "destination_x", "start_x", "end_x")) {
      if (normalizedArgs.containsKey(xName)) {
        normalizedArgs.put(xName, normalizeX(normalizedArgs.get(xName)));
      }
    }
    for (String yName : ImmutableList.of("y", "destination_y", "start_y", "end_y")) {
      if (normalizedArgs.containsKey(yName)) {
        normalizedArgs.put(yName, normalizeY(normalizedArgs.get(yName)));
      }
    }
    // Gemini 3.x drag_and_drop names its coordinates start_x/start_y and end_x/end_y.
    if (predefined && name().equals("drag_and_drop")) {
      moveArg(normalizedArgs, "start_x", "x");
      moveArg(normalizedArgs, "start_y", "y");
      moveArg(normalizedArgs, "end_x", "destination_x");
      moveArg(normalizedArgs, "end_y", "destination_y");
    }
    // The legacy computer use actions send key_combination keys as one "control+c" string and may
    // omit the scroll_at magnitude.
    if (predefined
        && name().equals("key_combination")
        && normalizedArgs.get("keys") instanceof String keys) {
      normalizedArgs.put("keys", Splitter.on('+').splitToList(keys));
    }
    if (predefined && name().equals("scroll_at")) {
      normalizedArgs.putIfAbsent("magnitude", DEFAULT_SCROLL_MAGNITUDE);
    }

    // Deferred so the computer method is called only once the queue lets the action run.
    Single<Map<String, Object>> action =
        Single.defer(() -> super.runAsync(normalizedArgs, toolContext));
    if (actionQueue != null) {
      action = actionQueue.enqueue(action);
    }
    return action
        .map(result -> withSafetyAcknowledgement(result, confirmation))
        .map(result -> {
          // If the underlying tool method returned a structure containing a "screenshot" field
          // (e.g., a ComputerState object), FunctionTool.runAsync will have converted it to a
          // Map. This post-processing step transforms the byte array "screenshot" field into
          // an "image" map with a mimetype and Base64 encoded data, as expected by some
          // consuming systems.
          if (result.containsKey("screenshot") && result.get("screenshot") instanceof byte[]) {
            byte[] screenshot = (byte[]) result.get("screenshot");
            ImmutableMap<String, Object> imageMap =
                ImmutableMap.of(
                    "mimetype",
                    "image/png",
                    "data",
                    Base64.getEncoder().encodeToString(screenshot));
            Map<String, Object> finalResult = new HashMap<>(result);
            finalResult.remove("screenshot");
            finalResult.put("image", imageMap);
            return finalResult;
          }
          return result;
        });
  }

  /** Returns the confirmation hint when the model's safety decision requires confirmation. */
  private static Optional<String> confirmationHint(Map<String, Object> args) {
    if (!(args.get("safety_decision") instanceof Map<?, ?> safetyDecision)
        || !Objects.equals(safetyDecision.get("decision"), "require_confirmation")) {
      return Optional.empty();
    }
    return Optional.of(
        safetyDecision.get("explanation") instanceof String explanation && !explanation.isEmpty()
            ? explanation
            : "This computer use action requires safety confirmation.");
  }

  /** Tells the model that the user confirmed the action it flagged for confirmation. */
  private static Map<String, Object> withSafetyAcknowledgement(
      Map<String, Object> result, Optional<ToolConfirmation> confirmation) {
    if (confirmation.isEmpty() || !confirmation.get().confirmed()) {
      return result;
    }
    Map<String, Object> acknowledged = new HashMap<>(result);
    acknowledged.put("safety_acknowledgement", "true");
    return acknowledged;
  }

  private static void moveArg(Map<String, Object> args, String from, String to) {
    if (args.containsKey(from) && !args.containsKey(to)) {
      args.put(to, args.remove(from));
    }
  }

  /**
   * Registers a predefined action without a function declaration when the request configures
   * computer use. Otherwise declares the tool as a function.
   */
  @Override
  public Completable processLlmRequest(
      LlmRequest.Builder llmRequestBuilder, ToolContext toolContext) {
    boolean computerUseConfigured =
        llmRequestBuilder
            .config()
            .flatMap(GenerateContentConfig::tools)
            .orElse(ImmutableList.of())
            .stream()
            .anyMatch(tool -> tool.computerUse().isPresent());
    if (!predefined || !computerUseConfigured) {
      return super.processLlmRequest(llmRequestBuilder, toolContext);
    }
    llmRequestBuilder.appendTools(ImmutableList.of(this));
    return Completable.complete();
  }
}
