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

package com.google.adk.utils;

import com.google.common.base.Strings;
import com.google.common.primitives.Ints;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Utility class for model names. */
public final class ModelNameUtils {
  private static final String GEMINI_PREFIX = "gemini-";
  private static final Pattern GEMINI_2_PATTERN = Pattern.compile("^gemini-2\\..*");
  private static final Pattern GEMINI_VERSION_PATTERN =
      Pattern.compile("^gemini-[vV]?(\\d+)(?:\\.\\d+)*(?:-|$)[^/]*");
  private static final Pattern GEMINI_WITH_LOWERCASE_LETTER =
      Pattern.compile("^gemini-(?!v\\d)[a-z][^/]*");
  private static final Pattern PRE_GEMINI_3_UNNUMBERED_NAME =
      Pattern.compile("^gemini-(?:(?:pro|ultra)(?:-vision)?|exp-\\d+|robotics-er-1\\.5(?:-.*)?)$");
  private static final String GEMINI_CLASS = "com.google.adk.models.Gemini";
  private static final Pattern PATH_PATTERN =
      Pattern.compile("^projects/[^/]+/locations/[^/]+/publishers/[^/]+/models/([^/]+)$");
  private static final Pattern APIGEE_PATTERN =
      Pattern.compile("^apigee/(?:[^/]+/)?(?:[^/]+/)?([^/]+)$");

  public static boolean isGeminiModel(@Nullable String modelString) {
    String modelName = extractModelName(Strings.nullToEmpty(modelString));
    return modelName.startsWith(GEMINI_PREFIX) && modelName.indexOf('/') < 0;
  }

  public static boolean isGemini2Model(@Nullable String modelString) {
    return matchesModelPattern(modelString, GEMINI_2_PATTERN);
  }

  /**
   * Returns whether the model is Gemini 2.0 or later, including unnumbered current Gemini names
   * such as {@code gemini-flash-latest}.
   */
  public static boolean isGemini2OrAbove(@Nullable String modelString) {
    return isGeminiMajorOrAbove(modelString, 2);
  }

  /**
   * Returns whether the model is Gemini 3.0 or later, including unnumbered current Gemini names
   * such as {@code gemini-flash-latest}.
   */
  public static boolean isGemini3OrAbove(@Nullable String modelString) {
    return isGeminiMajorOrAbove(modelString, 3);
  }

  private static boolean isGeminiMajorOrAbove(@Nullable String modelString, int minMajor) {
    if (modelString == null) {
      return false;
    }
    String modelName = extractModelName(modelString);
    if (modelName.indexOf('/') >= 0) {
      return false;
    }
    Matcher matcher = GEMINI_VERSION_PATTERN.matcher(modelName);
    if (matcher.matches()) {
      Integer major = Ints.tryParse(matcher.group(1));
      return major != null && major >= minMajor;
    }
    // Some Live ids put the version after `live`, as in `gemini-live-2.5-flash-native-audio`.
    if (modelName.startsWith("gemini-live-")) {
      String liveVersionName = "gemini-" + modelName.substring("gemini-live-".length());
      Matcher liveMatcher = GEMINI_VERSION_PATTERN.matcher(liveVersionName);
      if (liveMatcher.matches()) {
        Integer major = Ints.tryParse(liveMatcher.group(1));
        return major != null && major >= 3 && major >= minMajor;
      }
      return GEMINI_WITH_LOWERCASE_LETTER.matcher(liveVersionName).matches();
    }
    return GEMINI_WITH_LOWERCASE_LETTER.matcher(modelName).matches()
        && !PRE_GEMINI_3_UNNUMBERED_NAME.matcher(modelName).matches();
  }

  private static boolean matchesModelPattern(@Nullable String modelString, Pattern pattern) {
    if (modelString == null) {
      return false;
    }
    String modelName = extractModelName(modelString);
    return modelName.indexOf('/') < 0 && pattern.matcher(modelName).matches();
  }

  /**
   * Checks whether an object is an instance of {@link com.google.adk.models.Gemini}, by searching
   * through its class hierarchy for a class whose name equals the hardcoded String name of Gemini
   * class.
   *
   * <p>This method can be used where the "real" instanceof check is not possible because the Gemini
   * type is not known at compile time.
   *
   * @param o The object to check.
   * @return true if object's class is {@link com.google.adk.models.Gemini}, false otherwise.
   */
  public static boolean isInstanceOfGemini(@Nullable Object o) {
    if (o == null) {
      return false;
    }
    for (Class<?> clazz = o.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
      if (Objects.equals(clazz.getName(), GEMINI_CLASS)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Checks if the model can use output schema together with tools.
   *
   * @deprecated Call {@link com.google.adk.models.BaseLlm#capabilities()} instead.
   */
  @Deprecated
  public static boolean canUseOutputSchemaWithTools(@Nullable String modelString) {
    return !isGemini2Model(modelString);
  }

  /**
   * Extract the actual model name from a simple, path-based, or provider-prefixed format.
   *
   * @param modelString Either a simple model name like "gemini-2.5-pro", a path-based model name
   *     like "projects/.../models/gemini-2.0-flash-001" or "models/gemini-flash-latest", or a
   *     provider-prefixed Gemini name like "gemini/gemini-2.5-flash"
   * @return The extracted model name (e.g., "gemini-2.5-pro")
   */
  private static String extractModelName(String modelString) {
    Matcher matcher = PATH_PATTERN.matcher(modelString);
    if (matcher.matches()) {
      return matcher.group(1);
    }
    Matcher apigeeMatcher = APIGEE_PATTERN.matcher(modelString);
    if (apigeeMatcher.matches()) {
      return apigeeMatcher.group(1);
    }
    if (modelString.startsWith("models/")) {
      return modelString.indexOf('/', "models/".length()) < 0
          ? modelString.substring("models/".length())
          : modelString;
    }
    // Keep malformed resource paths whole so their last segment is not read as a Gemini id.
    if (modelString.startsWith("projects/") || modelString.startsWith("apigee/")) {
      return modelString;
    }
    int lastSlash = modelString.lastIndexOf('/');
    if (lastSlash >= 0) {
      String lastSegment = modelString.substring(lastSlash + 1);
      if (lastSegment.startsWith(GEMINI_PREFIX)) {
        return lastSegment;
      }
    }
    return modelString;
  }

  private ModelNameUtils() {}
}
