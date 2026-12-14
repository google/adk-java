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

package com.google.adk.web.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.sessions.State;
import com.google.common.annotations.VisibleForTesting;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Keeps caller-sent state out of {@code app:} and {@code user:} state, which other sessions read.
 */
final class CallerState {

  /**
   * The answer to a run whose state delta would change shared state. It names the prefixes but not
   * the keys, since the keys are the caller's input.
   */
  static final String SHARED_STATE_DELTA_ERROR =
      "stateDelta may not change app- or user-scoped state";

  private CallerState() {}

  /** Whether {@code key} writes state that other sessions read. */
  private static boolean isSharedStateKey(String key) {
    return key.startsWith(State.APP_PREFIX) || key.startsWith(State.USER_PREFIX);
  }

  /** Whether {@code state} has a key that writes state other sessions read. */
  static boolean writesSharedState(@Nullable Map<String, ?> state) {
    return state != null && state.keySet().stream().anyMatch(CallerState::isSharedStateKey);
  }

  /**
   * {@code delta} without the shared keys whose value equals {@code stored}'s, the state of the
   * session it names: the dev UI's "Update state" dialog sends back the whole state a read
   * returned, shared keys included. A key absent from {@code stored} reads as removed, so the UI's
   * echo of a removed key ({@link State#REMOVED}) matches and is dropped too. Every other key is
   * kept, changed or not.
   */
  static Map<String, Object> withoutEchoedSharedKeys(
      Map<String, Object> delta, Map<String, Object> stored) {
    Map<String, Object> kept = new LinkedHashMap<>();
    delta.forEach((key, value) -> {
      Object storedValue = stored.containsKey(key) ? stored.get(key) : State.REMOVED;
      if (!(isSharedStateKey(key) && sameJson(storedValue, value))) {
        kept.put(key, value);
      }
    });
    return kept;
  }

  /**
   * Whether {@code stored} and {@code sent} are the same JSON value, as the server writes them on a
   * read. Numbers compare by value, since a browser sends a stored {@code 5.0} back as {@code 5}.
   */
  @VisibleForTesting
  static boolean sameJson(@Nullable Object stored, @Nullable Object sent) {
    try {
      return sameJson(toJson(stored), toJson(sent));
    } catch (IOException | RuntimeException e) {
      // A value with no JSON form is never an echo.
      return false;
    }
  }

  private static boolean sameJson(JsonNode a, JsonNode b) {
    if (a.isNumber() && b.isNumber()) {
      // The dev UI reads state as JSON, where a number above 2^53 loses precision, so its echo
      // comes back rounded. Count that as unchanged too, which drops the key: a drop is never
      // applied, so the stored shared value stands.
      return a.decimalValue().compareTo(b.decimalValue()) == 0
          || a.doubleValue() == b.doubleValue();
    }
    if (a.isObject() && b.isObject()) {
      if (a.size() != b.size()) {
        return false;
      }
      for (Map.Entry<String, JsonNode> field : a.properties()) {
        JsonNode other = b.get(field.getKey());
        if (other == null || !sameJson(field.getValue(), other)) {
          return false;
        }
      }
      return true;
    }
    if (a.isArray() && b.isArray()) {
      if (a.size() != b.size()) {
        return false;
      }
      for (int i = 0; i < a.size(); i++) {
        if (!sameJson(a.get(i), b.get(i))) {
          return false;
        }
      }
      return true;
    }
    return a.equals(b);
  }

  /** {@code value} as the JSON text a response carries, read back as a tree. */
  private static JsonNode toJson(@Nullable Object value) throws IOException {
    ObjectMapper mapper = JsonBaseModel.getMapper();
    return mapper.readTree(mapper.writeValueAsBytes(value));
  }
}
