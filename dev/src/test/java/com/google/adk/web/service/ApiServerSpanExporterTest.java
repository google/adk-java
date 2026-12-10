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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ApiServerSpanExporterTest {

  private static final AtomicLong ID_COUNTER = new AtomicLong();

  private SpanData mockSpan() {
    return mockSpan("some-span", null, null);
  }

  private SpanData mockSpan(String name, String eventId, String sessionId) {
    return mockSpan(name, eventId, sessionId, /* conversationId= */ null, /* traceId= */ null);
  }

  private SpanData mockSpan(
      String name, String eventId, String sessionId, String conversationId, String traceId) {
    SpanData span = mock(SpanData.class);
    Attributes attrs = mock(Attributes.class);
    SpanContext spanContext = mock(SpanContext.class);

    long id = ID_COUNTER.incrementAndGet();
    when(span.getName()).thenReturn(name);
    when(span.getAttributes()).thenReturn(attrs);
    when(span.getSpanContext()).thenReturn(spanContext);
    when(spanContext.getTraceId()).thenReturn(traceId != null ? traceId : "trace-" + id);
    when(spanContext.getSpanId()).thenReturn("span-" + id);

    when(attrs.get(any()))
        .thenAnswer(invocation -> {
          AttributeKey<?> key = invocation.getArgument(0);
          if ("gcp.vertex.agent.event_id".equals(key.getKey())) {
            return eventId;
          }
          if ("gcp.vertex.agent.session_id".equals(key.getKey())) {
            return sessionId;
          }
          if ("gen_ai.conversation.id".equals(key.getKey())) {
            return conversationId;
          }
          return null;
        });

    return span;
  }

  @Test
  void standardUsage_shouldStoreAndRetrieveData() {
    ApiServerSpanExporter exporter = new ApiServerSpanExporter();
    String eventId = "test-event";
    String sessionId = "test-session";

    SpanData callLlm = mockSpan("call_llm", eventId, sessionId);
    exporter.export(Collections.singletonList(callLlm));

    assertEquals(1, exporter.getAllExportedSpans().size());
    Map<String, Object> eventAttrs = exporter.getEventTraceAttributes(eventId);
    assertEquals(eventId, eventAttrs.get("gcp.vertex.agent.event_id"));
    assertEquals(callLlm.getSpanContext().getTraceId(), eventAttrs.get("trace_id"));

    Map<String, List<String>> sessionMap = exporter.getSessionToTraceIdsMap();
    assertTrue(sessionMap.containsKey(sessionId));
    assertTrue(sessionMap.get(sessionId).contains(callLlm.getSpanContext().getTraceId()));
  }

  @Test
  void export_executeToolSpans_shouldStoreTheirEventTraces() {
    ApiServerSpanExporter exporter = new ApiServerSpanExporter();
    SpanData toolSpan = mockSpan("execute_tool get_weather", "tool-event", null);
    SpanData mergedSpan = mockSpan("execute_tool (merged)", "merged-event", null);
    SpanData agentSpan = mockSpan("invoke_agent weather_agent", "agent-event", null);

    exporter.export(List.of(toolSpan, mergedSpan, agentSpan));

    Map<String, Object> toolAttrs = exporter.getEventTraceAttributes("tool-event");
    assertNotNull(toolAttrs);
    assertEquals(toolSpan.getSpanContext().getSpanId(), toolAttrs.get("span_id"));
    Map<String, Object> mergedAttrs = exporter.getEventTraceAttributes("merged-event");
    assertNotNull(mergedAttrs);
    assertEquals(mergedSpan.getSpanContext().getSpanId(), mergedAttrs.get("span_id"));
    assertNull(exporter.getEventTraceAttributes("agent-event"));
  }

  @Test
  void export_spanWithOnlyAConversationId_linksItsTraceToTheSession() {
    ApiServerSpanExporter exporter = new ApiServerSpanExporter();

    exporter.export(
        Collections.singletonList(
            mockSpan("invoke_node greet", null, null, "test-session", "node-trace")));

    assertEquals(List.of("node-trace"), exporter.getSessionToTraceIdsMap().get("test-session"));
  }

  @Test
  void export_spanWithBothIds_linksItsTraceThroughTheSessionId() {
    ApiServerSpanExporter exporter = new ApiServerSpanExporter();

    exporter.export(
        Collections.singletonList(
            mockSpan("call_llm", null, "session-a", "conversation-b", "both-ids-trace")));

    assertEquals(List.of("both-ids-trace"), exporter.getSessionToTraceIdsMap().get("session-a"));
    assertNull(exporter.getSessionToTraceIdsMap().get("conversation-b"));
  }

  @Test
  void export_manySpansOfOneTrace_listTheTraceOnce() {
    ApiServerSpanExporter exporter = new ApiServerSpanExporter();

    exporter.export(
        List.of(
            mockSpan("invoke_node a", null, null, "test-session", "shared-trace"),
            mockSpan("call_llm", "event", "test-session", null, "shared-trace"),
            mockSpan("invoke_workflow wf", null, null, "test-session", "shared-trace")));

    assertEquals(List.of("shared-trace"), exporter.getSessionToTraceIdsMap().get("test-session"));
  }

  @Test
  void eviction_keepsASessionTraceUntilItsLastSpanIsEvicted() {
    ApiServerSpanExporter exporter =
        new ApiServerSpanExporter(
            ApiServerSpanExporterConfig.builder().maxSpansToKeep(Optional.of(2)).build());
    exporter.export(
        List.of(
            mockSpan("invoke_node a", null, null, "test-session", "shared-trace"),
            mockSpan("invoke_node b", null, null, "test-session", "shared-trace")));

    exporter.export(Collections.singletonList(mockSpan()));
    assertEquals(List.of("shared-trace"), exporter.getSessionToTraceIdsMap().get("test-session"));

    exporter.export(Collections.singletonList(mockSpan()));
    assertNull(exporter.getSessionToTraceIdsMap().get("test-session"));
  }

  @Test
  void eviction_shouldRespectRefCount() {
    // Limit to 2 spans
    ApiServerSpanExporter exporter =
        new ApiServerSpanExporter(
            ApiServerSpanExporterConfig.builder().maxSpansToKeep(Optional.of(2)).build());
    String eventId = "shared-event";

    // Export two spans with same eventId
    SpanData span1 = mockSpan("call_llm", eventId, "session1");
    SpanData span2 = mockSpan("tool_response", eventId, null);
    exporter.export(Collections.singletonList(span1));
    exporter.export(Collections.singletonList(span2));

    // Verify storage is present
    assertNotNull(exporter.getEventTraceAttributes(eventId));

    // Export 3rd span, triggering eviction of span1
    exporter.export(Collections.singletonList(mockSpan("other", null, null)));

    // eventId should still be there because span2 is still in memory (refCount=1)
    assertNotNull(exporter.getEventTraceAttributes(eventId));

    // Export 4th span, triggering eviction of span2
    exporter.export(Collections.singletonList(mockSpan("another", null, null)));

    // Now eventId storage should be gone
    assertNull(exporter.getEventTraceAttributes(eventId));
  }

  @Test
  void noArgConstructor_shouldKeepAllSpansByDefault() {
    ApiServerSpanExporter exporter = new ApiServerSpanExporter();
    // Default is unlimited; verify no eviction occurs.
    for (int i = 0; i < 1000; i++) {
      exporter.export(Collections.singletonList(mockSpan()));
    }
    assertEquals(1000, exporter.getAllExportedSpans().size());
  }

  @Test
  void export_shouldLimitSpans() {
    int maxSpans = 5;
    ApiServerSpanExporter exporter =
        new ApiServerSpanExporter(
            ApiServerSpanExporterConfig.builder().maxSpansToKeep(Optional.of(maxSpans)).build());

    for (int i = 0; i < 10; i++) {
      exporter.export(Collections.singletonList(mockSpan()));
    }

    assertEquals(maxSpans, exporter.getAllExportedSpans().size());
  }

  @Test
  void export_noLimit_shouldKeepAllSpans() {
    ApiServerSpanExporter exporter =
        new ApiServerSpanExporter(ApiServerSpanExporterConfig.builder().build());

    for (int i = 0; i < 100; i++) {
      exporter.export(Collections.singletonList(mockSpan()));
    }

    assertEquals(100, exporter.getAllExportedSpans().size());
  }

  @Test
  void configConstructor_shouldUseConfiguredLimits() {
    int maxSpans = 3;
    ApiServerSpanExporterConfig config =
        ApiServerSpanExporterConfig.builder().maxSpansToKeep(Optional.of(maxSpans)).build();
    ApiServerSpanExporter exporter = new ApiServerSpanExporter(config);

    for (int i = 0; i < 10; i++) {
      exporter.export(Collections.singletonList(mockSpan()));
    }

    assertEquals(maxSpans, exporter.getAllExportedSpans().size());
  }

  @Test
  void configBuilder_shouldRejectNonPositiveMaxSpans() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ApiServerSpanExporterConfig.builder().maxSpansToKeep(Optional.of(0)).build());
    assertThrows(
        IllegalArgumentException.class,
        () -> ApiServerSpanExporterConfig.builder().maxSpansToKeep(Optional.of(-1)).build());
  }

  @Test
  void shutdown_shouldClearStorage() {
    ApiServerSpanExporter exporter =
        new ApiServerSpanExporter(
            ApiServerSpanExporterConfig.builder().maxSpansToKeep(Optional.of(10)).build());
    exporter.export(Collections.singletonList(mockSpan()));

    assertEquals(1, exporter.getAllExportedSpans().size());

    exporter.shutdown();

    assertTrue(exporter.getAllExportedSpans().isEmpty());
    assertTrue(exporter.getSessionToTraceIdsMap().isEmpty());
    // eventIdTraceStorage is private but we can infer it should be cleared if we had access or
    // tests for it
  }
}
