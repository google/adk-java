/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.adk.sessions;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.JsonBaseModel;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.EventCompaction;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.models.CacheMetadata;
import com.google.adk.workflow.NodeInfo;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.Part;
import com.google.genai.types.StringList;
import com.google.genai.types.VideoMetadata;
import java.io.InputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/**
 * Reads the events that ADK Python's {@code DatabaseSessionService} stored, as {@code
 * src/test/resources/python-v1/write_events.py} has them written, and writes them back.
 */
final class PythonEventFixtureTest {
  private static final byte[] BINARY = {(byte) 0xfb, (byte) 0xff, (byte) 0xfe, 0};

  /** The {@code event_data} of each stored event, by event ID, in the order they were stored. */
  private static final Map<String, String> STORED = load();

  private final SessionDataCodec codec = new SessionDataCodec();

  @TempDir Path directory;

  @Test
  void fixtureWasWrittenByAdkPython() throws Exception {
    assertThat(fixture().path("adk_python_version").asText()).isEqualTo("2.17.0");
    assertThat(STORED.keySet())
        .containsExactly(
            "user-message",
            "function-call",
            "function-response",
            "model-answer",
            "workflow-output",
            "tool-confirmation",
            "compaction",
            "error",
            "microseconds")
        .inOrder();
  }

  @Test
  void everyStoredEventIsWrittenBackAsAdkPythonWroteIt() throws Exception {
    for (Map.Entry<String, String> stored : STORED.entrySet()) {
      ObjectNode python = (ObjectNode) tree(stored.getValue());
      ObjectNode java = (ObjectNode) tree(codec.writeEvent(codec.readEvent(stored.getValue())));
      if (stored.getKey().equals("microseconds")) {
        // Java keeps milliseconds; see aTimeFromPythonsClockIsFlooredToTheMillisecond.
        python.remove("timestamp");
        java.remove("timestamp");
      }
      assertWithMessage(stored.getKey()).that(java).isEqualTo(python);
    }
  }

  @Test
  void contentAndModelFieldsHaveTheirJavaValues() {
    Event call = read("function-call");

    assertThat(call.timestamp()).isEqualTo(1_765_360_001_250L);
    assertThat(call.invocationId()).isEqualTo("invocation-1");
    assertThat(call.branch()).hasValue("root.weather_agent");
    assertThat(call.finishReason().orElseThrow().toString()).isEqualTo("STOP");
    assertThat(call.usageMetadata().orElseThrow().promptTokenCount()).hasValue(10);
    assertThat(call.longRunningToolIds()).hasValue(Set.of("call-1"));
    List<Part> parts = call.content().orElseThrow().parts().orElseThrow();
    assertThat(parts.get(0).thought()).hasValue(true);
    assertThat(parts.get(0).thoughtSignature().orElseThrow()).isEqualTo(BINARY);
    FunctionCall functionCall = parts.get(1).functionCall().orElseThrow();
    Map<String, Object> args = new LinkedHashMap<>();
    args.put("cityName", "Prague");
    args.put("options", Map.of("unitSystem", "metric", "days", List.of(1, 2)));
    args.put("nothing", null);
    assertThat(functionCall.args()).hasValue(args);
    assertThat(call.customMetadata().orElseThrow())
        .containsExactly(
            CustomMetadata.builder().key("source").stringValue("fixture").build(),
            CustomMetadata.builder().key("score").numericValue(0.5f).build(),
            CustomMetadata.builder()
                .key("tags")
                .stringListValue(StringList.builder().values(List.of("a", "b")).build())
                .build())
        .inOrder();

    Event answer = read("model-answer");
    Part mediaPart = answer.content().orElseThrow().parts().orElseThrow().get(0);
    assertThat(mediaPart.inlineData().orElseThrow().data().orElseThrow()).isEqualTo(BINARY);
    VideoMetadata video = mediaPart.videoMetadata().orElseThrow();
    assertThat(video.startOffset()).hasValue(Duration.ofSeconds(10));
    assertThat(video.endOffset()).hasValue(Duration.ofSeconds(25, 500_000_000));
    assertThat(answer.turnComplete()).hasValue(true);
    CacheMetadata cache = answer.cacheMetadata().orElseThrow();
    assertThat(cache.expireTime()).hasValue(Instant.ofEpochSecond(1_765_363_600L, 500_000_000));
    assertThat(cache.contentsCount()).isEqualTo(2);
    assertThat(answer.groundingMetadata().orElseThrow().webSearchQueries())
        .hasValue(List.of("weather Prague"));

    Event error = read("error");
    assertThat(error.errorCode().orElseThrow().toString()).isEqualTo("RESOURCE_EXHAUSTED");
    assertThat(error.errorMessage()).hasValue("Quota exceeded.");
    assertThat(error.interrupted()).hasValue(true);
  }

  @Test
  void actionsHaveTheirJavaValues() {
    EventActions response = read("function-response").actions();

    assertThat(response.skipSummarization()).hasValue(true);
    assertThat(response.artifactDelta()).containsExactly("forecast.png", 0);
    // ADK Python stores a removal as null and its temp: keys not at all, as this module does.
    assertThat(response.stateDelta())
        .containsExactly(
            "lastCity",
            "Prague",
            "app:requests",
            2,
            "user:preferredUnit",
            "metric",
            "removed",
            State.REMOVED);

    Event workflow = read("workflow-output");
    EventActions actions = workflow.actions();
    assertThat(actions.transferToAgent()).hasValue("helper");
    assertThat(actions.escalate()).hasValue(true);
    assertThat(actions.endOfAgent()).isTrue();
    assertThat(actions.agentState()).hasValue(Map.of("step", 2, "visitedNodes", List.of("a")));
    assertThat(actions.rewindBeforeInvocationId()).hasValue("invocation-0");
    assertThat(workflow.output()).hasValue(Map.of("answer", 42, "unitSystem", "metric"));
    assertThat(workflow.isolationScope()).hasValue("scope");
    NodeInfo node = workflow.nodeInfo().orElseThrow();
    assertThat(node.path()).isEqualTo("workflow@1/node@2");
    assertThat(node.outputFor()).containsExactly("workflow@1");
    assertThat(node.messageAsOutput()).isTrue();

    ToolConfirmation confirmation =
        read("tool-confirmation").actions().requestedToolConfirmations().get("call-2");
    assertThat(confirmation.hint()).isEqualTo("Approve?");
    assertThat(confirmation.confirmed()).isFalse();
    assertThat(confirmation.payload()).isEqualTo(Map.of("amountEur", 10));

    EventCompaction compaction = read("compaction").actions().compaction().orElseThrow();
    assertThat(compaction.startTimestamp()).isEqualTo(1_765_360_000_100L);
    assertThat(compaction.endTimestamp()).isEqualTo(1_765_360_005_500L);
    assertThat(compaction.compactedContent().text()).isEqualTo("Weather was asked.");
  }

  @Test
  void aTimeFromPythonsClockIsFlooredToTheMillisecond() {
    // Stored as 1765360008.122999, as Python takes it from the clock.
    assertThat(read("microseconds").timestamp()).isEqualTo(1_765_360_008_122L);
  }

  @Test
  void aSessionHoldingRowsThatAdkPythonWroteLoadsAndAppendsAfterThem() throws Exception {
    SQLiteDataSource source = DatabaseSchemaMigratorTest.source(directory.resolve("python.db"));
    DatabaseSessionService service = new DatabaseSessionService(source);
    service.migrate().blockingAwait();
    service.createSession(new SessionKey("app", "user", "session")).blockingGet();
    try (Connection connection = source.getConnection();
        PreparedStatement insert =
            connection.prepareStatement(
                "INSERT INTO events VALUES ('app', 'user', 'session', ?, ?, ?, ?, ?)")) {
      long sequence = 0;
      for (Map.Entry<String, String> stored : STORED.entrySet()) {
        Event event = codec.readEvent(stored.getValue());
        insert.setLong(1, ++sequence);
        insert.setString(2, stored.getKey());
        insert.setString(3, event.invocationId());
        DatabaseTime.bind(
            insert,
            4,
            Instant.ofEpochMilli(event.timestamp()),
            DatabaseSessionService.Dialect.SQLITE);
        insert.setString(5, stored.getValue());
        insert.addBatch();
      }
      insert.executeBatch();
    }

    Session session =
        service.getSession(new SessionKey("app", "user", "session"), null).blockingGet();

    assertThat(session.immutableEvents().stream().map(Event::id).toList())
        .containsExactlyElementsIn(STORED.keySet())
        .inOrder();
    service
        .appendEvent(
            session,
            Event.builder().id("from-java").author("user").timestamp(1_765_360_009_000L).build())
        .blockingGet();
    assertThat(
            service
                .getSession(new SessionKey("app", "user", "session"), null)
                .blockingGet()
                .immutableEvents()
                .get(STORED.size())
                .id())
        .isEqualTo("from-java");
  }

  private Event read(String id) {
    return codec.readEvent(STORED.get(id));
  }

  private static Map<String, String> load() {
    try {
      Map<String, String> stored = new LinkedHashMap<>();
      for (JsonNode event : fixture().path("events")) {
        stored.put(event.path("id").asText(), event.path("event_data").asText());
      }
      return stored;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static JsonNode fixture() throws Exception {
    try (InputStream json =
        PythonEventFixtureTest.class.getResourceAsStream("/python-v1/events.json")) {
      return JsonBaseModel.getMapper().readTree(json);
    }
  }

  private static JsonNode tree(String json) throws Exception {
    return JsonBaseModel.getMapper().readTree(json);
  }
}
