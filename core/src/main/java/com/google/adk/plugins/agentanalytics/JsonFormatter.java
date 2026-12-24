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

package com.google.adk.plugins.agentanalytics;

import static java.util.Collections.newSetFromMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.auto.value.AutoValue;
import com.google.common.base.Utf8;
import com.google.common.collect.ImmutableSet;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import org.jspecify.annotations.Nullable;

/** Utility for parsing, formatting and truncating content for BigQuery logging. */
final class JsonFormatter {
  private static final Logger logger = Logger.getLogger(JsonFormatter.class.getName());
  static final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
  static final String TRUNCATION_SUFFIX = "...[truncated]";
  static final String CYCLE_DETECTED_MESSAGE = "[cycle detected]";
  static final String MAX_DEPTH_MESSAGE = "[max depth exceeded]";
  static final String REDACTED_MESSAGE = "[REDACTED]";
  static final String UNSERIALIZABLE_MESSAGE = "[UNSERIALIZABLE]";
  static final char REPLACEMENT_CHARACTER = '\uFFFD';
  // Guard against unbounded recursion on deeply nested (non-cyclic) payloads.
  static final int MAX_TRUNCATE_DEPTH = 200;

  // Keys whose values are redacted before logging. Mirrors the Python BQAA plugin's
  // _SENSITIVE_KEYS (OAuth tokens / secrets); matching is case-insensitive, plus any
  // key prefixed with "temp:" (ADK temporary session state).
  private static final ImmutableSet<String> SENSITIVE_KEYS =
      ImmutableSet.of(
          "client_secret", "access_token", "refresh_token", "id_token", "api_key", "password");
  private static final String TEMP_KEY_PREFIX = "temp:";

  private static boolean isSensitiveKey(String key) {
    String lower = key.toLowerCase(Locale.ROOT);
    return SENSITIVE_KEYS.contains(lower) || lower.startsWith(TEMP_KEY_PREFIX);
  }

  @AutoValue
  abstract static class TruncationResult {
    abstract JsonNode node();

    abstract boolean isTruncated();

    static TruncationResult create(JsonNode node, boolean isTruncated) {
      return new AutoValue_JsonFormatter_TruncationResult(node, isTruncated);
    }
  }

  /** Recursively truncates long strings inside an object and returns a TruncationResult. */
  static TruncationResult smartTruncate(Object obj, int maxLength) {
    if (obj == null) {
      return TruncationResult.create(mapper.nullNode(), false);
    }
    try {
      if (obj instanceof JsonNode jsonNode) {
        return recursiveSmartTruncate(
            jsonNode, maxLength, newSetFromMap(new IdentityHashMap<>()), 0);
      }
      return recursiveSmartTruncate(
          mapper.valueToTree(obj), maxLength, newSetFromMap(new IdentityHashMap<>()), 0);
    } catch (IllegalArgumentException e) {
      // Fallback for types that mapper can't handle directly as a tree.
      logger.fine("smartTruncate falling back to string conversion: " + e.getMessage());
      return truncateWithStatus(safeToString(obj), maxLength);
    }
  }

  /**
   * Redacts sensitive keys across an attributes tree, failing closed on unserializable values.
   *
   * <p>Unlike {@link #smartTruncate}, which converts the whole object to JSON first (so one
   * unsupported value routes the ENTIRE tree through the textual {@code safeToString} fallback,
   * exposing sibling secrets as plain text), this walks raw Java containers natively: keys are
   * redacted before any Jackson conversion, and only leaf values are converted individually. A leaf
   * that cannot be converted becomes {@value #UNSERIALIZABLE_MESSAGE} without affecting its
   * siblings. No length truncation is applied.
   */
  static JsonNode redactTree(Object obj) {
    return redactTreeInternal(obj, newSetFromMap(new IdentityHashMap<>()), 0);
  }

  private static JsonNode redactTreeInternal(Object obj, Set<Object> visited, int depth) {
    if (obj == null) {
      return mapper.nullNode();
    }
    if (depth > MAX_TRUNCATE_DEPTH) {
      return mapper.valueToTree(MAX_DEPTH_MESSAGE);
    }
    // JsonNode must be handled before the Iterable branch: ObjectNode implements
    // Iterable<JsonNode> over its VALUES, so the generic Iterable walk would flatten a JSON
    // object into an array and lose its keys.
    if (obj instanceof JsonNode jsonNode) {
      return recursiveSmartTruncate(
              jsonNode, Integer.MAX_VALUE, newSetFromMap(new IdentityHashMap<>()), depth)
          .node();
    }
    if (obj instanceof Map<?, ?> map) {
      if (!visited.add(obj)) {
        return mapper.valueToTree(CYCLE_DETECTED_MESSAGE);
      }
      try {
        ObjectNode node = mapper.createObjectNode();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          String key = replaceUnpairedSurrogates(String.valueOf(entry.getKey()));
          if (isSensitiveKey(key)) {
            node.set(key, mapper.valueToTree(REDACTED_MESSAGE));
            continue;
          }
          node.set(key, redactTreeInternal(entry.getValue(), visited, depth + 1));
        }
        return node;
      } finally {
        visited.remove(obj);
      }
    }
    if (obj instanceof Iterable<?> iterable) {
      if (!visited.add(obj)) {
        return mapper.valueToTree(CYCLE_DETECTED_MESSAGE);
      }
      try {
        ArrayNode node = mapper.createArrayNode();
        for (Object element : iterable) {
          node.add(redactTreeInternal(element, visited, depth + 1));
        }
        return node;
      } finally {
        visited.remove(obj);
      }
    }
    try {
      // A converted leaf may itself be a container (e.g. a POJO serialized to an object): run the
      // JSON-level redacting walk over it with truncation disabled.
      return recursiveSmartTruncate(
              mapper.valueToTree(obj),
              Integer.MAX_VALUE,
              newSetFromMap(new IdentityHashMap<>()),
              depth)
          .node();
    } catch (IllegalArgumentException e) {
      logger.fine("redactTree replacing unserializable value: " + e.getMessage());
      return mapper.valueToTree(UNSERIALIZABLE_MESSAGE);
    }
  }

  static JsonNode convertToJsonNode(Object obj) {
    if (obj == null) {
      return mapper.nullNode();
    }
    try {
      return mapper.valueToTree(obj);
    } catch (IllegalArgumentException e) {
      // Fallback for types that mapper can't handle directly as a tree.
      return mapper.valueToTree(safeToString(obj));
    }
  }

  static String safeToString(Object obj) {
    try {
      return String.valueOf(obj);
    } catch (RuntimeException e) {
      logger.warning("RuntimeException when converting object to string");
      return "[ERROR CONVERTING TO STRING]";
    }
  }

  private static TruncationResult recursiveSmartTruncate(
      JsonNode node, int maxLength, Set<JsonNode> visited, int depth) {
    if (depth > MAX_TRUNCATE_DEPTH) {
      return TruncationResult.create(mapper.valueToTree(MAX_DEPTH_MESSAGE), true);
    }
    if (node.isContainerNode()) {
      if (visited.contains(node)) {
        return TruncationResult.create(mapper.valueToTree(CYCLE_DETECTED_MESSAGE), true);
      }
      visited.add(node);
    }
    try {
      boolean isTruncated = false;
      if (node.isTextual()) {
        String text = node.asText();
        String safeText = replaceUnpairedSurrogates(text);
        if (Utf8.encodedLength(safeText) > maxLength) {
          return TruncationResult.create(mapper.valueToTree(truncate(safeText, maxLength)), true);
        }
        return TruncationResult.create(
            safeText.equals(text) ? node : mapper.valueToTree(safeText), false);
      } else if (node.isObject()) {
        ObjectNode newNode = mapper.createObjectNode();
        Set<Map.Entry<String, JsonNode>> properties = node.properties();
        for (Map.Entry<String, JsonNode> entry : properties) {
          String key = replaceUnpairedSurrogates(entry.getKey());
          // Redact sensitive values without descending into them. Per parity with the
          // Python plugin, redaction does not set the is_truncated flag.
          if (isSensitiveKey(key)) {
            newNode.set(key, mapper.valueToTree(REDACTED_MESSAGE));
            continue;
          }
          TruncationResult res =
              recursiveSmartTruncate(entry.getValue(), maxLength, visited, depth + 1);
          newNode.set(key, res.node());
          isTruncated = isTruncated || res.isTruncated();
        }
        return TruncationResult.create(newNode, isTruncated);
      } else if (node.isArray()) {
        ArrayNode newNode = mapper.createArrayNode();
        for (JsonNode element : node) {
          TruncationResult res = recursiveSmartTruncate(element, maxLength, visited, depth + 1);
          newNode.add(res.node());
          isTruncated = isTruncated || res.isTruncated();
        }
        return TruncationResult.create(newNode, isTruncated);
      }
      return TruncationResult.create(node, false);
    } finally {
      if (node.isContainerNode()) {
        visited.remove(node);
      }
    }
  }

  static TruncationResult truncateWithStatus(String s, int maxLength) {
    if (s == null) {
      return TruncationResult.create(mapper.nullNode(), false);
    }
    s = replaceUnpairedSurrogates(s);
    if (Utf8.encodedLength(s) <= maxLength) {
      return TruncationResult.create(mapper.valueToTree(s), false);
    }
    return TruncationResult.create(mapper.valueToTree(truncate(s, maxLength)), true);
  }

  static @Nullable String truncate(String s, int budget) {
    return truncateAndAddSuffix(s, budget, TRUNCATION_SUFFIX);
  }

  static @Nullable String truncateAndAddSuffix(String s, int budget, String suffix) {
    if (s == null) {
      return null;
    }
    s = replaceUnpairedSurrogates(s);
    if (Utf8.encodedLength(s) <= budget) {
      return s;
    }
    int suffixBytes = Utf8.encodedLength(suffix);
    int effectiveBudget = Math.max(0, budget - suffixBytes);
    // Fallback in case the budget is too small
    if (effectiveBudget == 0) {
      return suffix.substring(0, budget);
    }

    int byteCount = 0;
    int charIndex = 0;
    for (int i = 0; i < s.length(); ) {
      int codePoint = s.codePointAt(i);
      int codePointLen = Character.charCount(codePoint);
      int codePointBytes;
      if (codePoint < 0x80) {
        codePointBytes = 1;
      } else if (codePoint < 0x800) {
        codePointBytes = 2;
      } else if (codePoint < 0x10000) {
        codePointBytes = 3;
      } else {
        codePointBytes = 4;
      }

      if (byteCount + codePointBytes > effectiveBudget) {
        break;
      }
      byteCount += codePointBytes;
      charIndex += codePointLen;
      i += codePointLen;
    }

    return s.substring(0, charIndex) + suffix;
  }

  /**
   * Replaces each unpaired UTF-16 surrogate with U+FFFD.
   *
   * <p>Text from models, tools or users can contain a lone surrogate. Such a string is not valid
   * UTF-8, and {@link Utf8#encodedLength} throws {@link IllegalArgumentException} on it. Valid
   * surrogate pairs are kept. Returns the same instance when nothing needs to change.
   */
  static @Nullable String replaceUnpairedSurrogates(@Nullable String s) {
    if (s == null) {
      return null;
    }
    StringBuilder sb = null;
    int length = s.length();
    for (int i = 0; i < length; i++) {
      char c = s.charAt(i);
      if (Character.isHighSurrogate(c)
          && i + 1 < length
          && Character.isLowSurrogate(s.charAt(i + 1))) {
        if (sb != null) {
          sb.append(c).append(s.charAt(i + 1));
        }
        i++;
      } else if (Character.isSurrogate(c)) {
        if (sb == null) {
          sb = new StringBuilder(length).append(s, 0, i);
        }
        sb.append(REPLACEMENT_CHARACTER);
      } else if (sb != null) {
        sb.append(c);
      }
    }
    return sb == null ? s : sb.toString();
  }

  /** Converts a JsonNode to a standard Java object (Map, List, etc.). */
  public static @Nullable Object toJavaObject(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    return mapper.convertValue(node, Object.class);
  }

  private JsonFormatter() {}
}
