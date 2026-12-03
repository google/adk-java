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

import com.google.adk.tools.Annotations.Schema;
import com.google.common.collect.ImmutableList;
import io.reactivex.rxjava3.core.Single;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Backs the Gemini 3.x computer use actions, and {@code wait_5_seconds}, with {@link BaseComputer}
 * methods.
 */
final class ComputerActions {

  /** Default scroll distance of the Gemini 3.x {@code scroll} action, in pixels. */
  private static final int DEFAULT_SCROLL_PIXELS = 300;

  /** The tool methods of this class, made accessible for invocation from another package. */
  static final ImmutableList<Method> METHODS = toolMethods();

  private final BaseComputer computer;

  ComputerActions(BaseComputer computer) {
    this.computer = computer;
  }

  @Schema(name = "click")
  public Single<ComputerState> click(@Schema(name = "x") int x, @Schema(name = "y") int y) {
    return computer.clickAt(x, y);
  }

  @Schema(name = "move")
  public Single<ComputerState> move(@Schema(name = "x") int x, @Schema(name = "y") int y) {
    return computer.hoverAt(x, y);
  }

  @Schema(name = "type")
  public Single<ComputerState> type(
      @Schema(name = "text") String text,
      @Schema(name = "press_enter", optional = true) @Nullable Boolean pressEnter) {
    return computer.typeText(text, pressEnter != null && pressEnter);
  }

  @Schema(name = "scroll")
  public Single<ComputerState> scroll(
      @Schema(name = "x") int x,
      @Schema(name = "y") int y,
      @Schema(name = "direction", optional = true) @Nullable String direction,
      @Schema(name = "magnitude_in_pixels", optional = true) @Nullable Integer magnitudeInPixels) {
    return computer.scrollAt(
        x,
        y,
        direction != null ? direction : "down",
        magnitudeInPixels != null ? magnitudeInPixels : DEFAULT_SCROLL_PIXELS);
  }

  @Schema(name = "take_screenshot")
  public Single<ComputerState> takeScreenshot() {
    return computer.currentState();
  }

  @Schema(name = "press_key")
  public Single<ComputerState> pressKey(@Schema(name = "key") String key) {
    return computer.keyCombination(ImmutableList.of(key));
  }

  @Schema(name = "hotkey")
  public Single<ComputerState> hotkey(@Schema(name = "keys") List<String> keys) {
    return computer.keyCombination(keys);
  }

  @Schema(name = "wait")
  public Single<ComputerState> waitSeconds(
      @Schema(name = "seconds", optional = true) @Nullable Double seconds) {
    long wholeSeconds = seconds != null ? Math.max(0, (long) Math.ceil(seconds)) : 1;
    return computer.wait(Duration.ofSeconds(wholeSeconds));
  }

  @Schema(name = "wait_5_seconds")
  public Single<ComputerState> waitFiveSeconds() {
    return computer.wait(Duration.ofSeconds(5));
  }

  private static ImmutableList<Method> toolMethods() {
    ImmutableList<Method> methods =
        Arrays.stream(ComputerActions.class.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(Schema.class))
            .sorted(Comparator.comparing(Method::getName))
            .collect(ImmutableList.toImmutableList());
    // FunctionTool invokes these from another package, and this class is not public.
    methods.forEach(method -> method.setAccessible(true));
    return methods;
  }
}
