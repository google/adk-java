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

package com.google.adk.web.service;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores exported spans for the Development UI's trace views. It keeps the attributes of event
 * spans ({@code call_llm}, {@code send_data}, tool spans) by their event ID, and each session's
 * distinct trace IDs, taken from any span that carries the session ID.
 */
public class ApiServerSpanExporter implements SpanExporter {
  private static final Logger exporterLog = LoggerFactory.getLogger(ApiServerSpanExporter.class);
  private static final AttributeKey<String> SESSION_ID =
      AttributeKey.stringKey("gcp.vertex.agent.session_id");
  private static final AttributeKey<String> CONVERSATION_ID =
      AttributeKey.stringKey("gen_ai.conversation.id");

  private final ApiServerSpanExporterConfig config;

  private final Map<String, Integer> eventIdRefCount = new HashMap<>();
  private final Map<String, Map<String, Object>> eventIdTraceStorage = new HashMap<>();

  // Session ID -> the trace IDs of its spans, each counted once per span that links it.
  private final Map<String, Map<String, Integer>> sessionToTraceIdsMap = new HashMap<>();

  private final Deque<SpanData> allExportedSpans = new ArrayDeque<>();

  public ApiServerSpanExporter() {
    this(ApiServerSpanExporterConfig.builder().build());
  }

  public ApiServerSpanExporter(ApiServerSpanExporterConfig config) {
    this.config = config;
  }

  public Map<String, Object> getEventTraceAttributes(String eventId) {
    synchronized (allExportedSpans) {
      return this.eventIdTraceStorage.get(eventId);
    }
  }

  public Map<String, List<String>> getSessionToTraceIdsMap() {
    synchronized (allExportedSpans) {
      Map<String, List<String>> copy = new HashMap<>();
      sessionToTraceIdsMap.forEach(
          (sessionId, traceIds) -> copy.put(sessionId, new ArrayList<>(traceIds.keySet())));
      return copy;
    }
  }

  public List<SpanData> getAllExportedSpans() {
    synchronized (allExportedSpans) {
      return new ArrayList<>(this.allExportedSpans);
    }
  }

  @Override
  public CompletableResultCode export(Collection<SpanData> spans) {
    exporterLog.debug("ApiServerSpanExporter received {} spans to export.", spans.size());

    synchronized (allExportedSpans) {
      for (SpanData span : spans) {
        if (config.maxSpansToKeep().isPresent()
            && allExportedSpans.size() >= config.maxSpansToKeep().get()) {
          SpanData evicted = allExportedSpans.pollFirst();
          if (evicted != null) {
            handleEviction(evicted);
          }
        }
        allExportedSpans.addLast(span);
        handleAddition(span);
      }
    }
    return CompletableResultCode.ofSuccess();
  }

  private void handleAddition(SpanData span) {
    String spanName = span.getName();
    String eventId = span.getAttributes().get(AttributeKey.stringKey("gcp.vertex.agent.event_id"));
    boolean isEventTraceSpan =
        spanName != null
            && (spanName.equals("call_llm")
                || spanName.equals("send_data")
                || spanName.startsWith("tool_response")
                || spanName.startsWith("execute_tool"));
    if (eventId != null && !eventId.isEmpty()) {
      eventIdRefCount.merge(eventId, 1, Integer::sum);
      if (isEventTraceSpan) {
        Map<String, Object> attributesMap = new HashMap<>();
        span.getAttributes().forEach((key, value) -> attributesMap.put(key.getKey(), value));
        attributesMap.put("trace_id", span.getSpanContext().getTraceId());
        attributesMap.put("span_id", span.getSpanContext().getSpanId());
        attributesMap.putIfAbsent("gcp.vertex.agent.event_id", eventId);
        exporterLog.debug("Storing event-based trace attributes for event_id: {}", eventId);
        eventIdTraceStorage.put(eventId, attributesMap);
      }
    } else if (isEventTraceSpan) {
      exporterLog.trace(
          "Span {} for event-based trace did not have 'gcp.vertex.agent.event_id'"
              + " attribute or it was empty.",
          spanName);
    }

    String sessionId = sessionIdOf(span);
    if (sessionId != null) {
      String traceId = span.getSpanContext().getTraceId();
      sessionToTraceIdsMap
          .computeIfAbsent(sessionId, k -> new LinkedHashMap<>())
          .merge(traceId, 1, Integer::sum);
      exporterLog.trace(
          "Associated trace_id {} with session_id {} for session tracing", traceId, sessionId);
    }
  }

  /** Returns the session ID on {@code span}: its ADK session ID, else its conversation ID. */
  private static @Nullable String sessionIdOf(SpanData span) {
    String sessionId = span.getAttributes().get(SESSION_ID);
    if (sessionId != null && !sessionId.isEmpty()) {
      return sessionId;
    }
    String conversationId = span.getAttributes().get(CONVERSATION_ID);
    return conversationId != null && !conversationId.isEmpty() ? conversationId : null;
  }

  private void handleEviction(SpanData span) {
    String eventId = span.getAttributes().get(AttributeKey.stringKey("gcp.vertex.agent.event_id"));
    if (eventId != null && !eventId.isEmpty()) {
      Integer count = eventIdRefCount.get(eventId);
      if (count != null) {
        if (count <= 1) {
          eventIdRefCount.remove(eventId);
          eventIdTraceStorage.remove(eventId);
        } else {
          eventIdRefCount.put(eventId, count - 1);
        }
      }
    }

    String sessionId = sessionIdOf(span);
    if (sessionId != null) {
      Map<String, Integer> traceIds = sessionToTraceIdsMap.get(sessionId);
      if (traceIds != null) {
        traceIds.computeIfPresent(
            span.getSpanContext().getTraceId(), (traceId, count) -> count > 1 ? count - 1 : null);
        if (traceIds.isEmpty()) {
          sessionToTraceIdsMap.remove(sessionId);
        }
      }
    }
  }

  @Override
  public CompletableResultCode flush() {
    return CompletableResultCode.ofSuccess();
  }

  @Override
  public CompletableResultCode shutdown() {
    exporterLog.debug("Shutting down ApiServerSpanExporter.");
    synchronized (allExportedSpans) {
      allExportedSpans.clear();
      eventIdRefCount.clear();
      eventIdTraceStorage.clear();
      sessionToTraceIdsMap.clear();
    }
    return CompletableResultCode.ofSuccess();
  }
}
