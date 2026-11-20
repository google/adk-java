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

package com.google.adk;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.tools.mcp.SseServerParameters;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.LiveServerGoAway;
import com.google.genai.types.Part;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for JSON serialization/deserialization of classes inheriting from JsonBaseModel. */
@RunWith(JUnit4.class)
public class JsonBaseModelTest {

  @Test
  public void duration_roundTripsNegativeNanosecond() throws Exception {
    LiveServerGoAway goAway = LiveServerGoAway.builder().timeLeft(Duration.ofNanos(-1)).build();

    String json = JsonBaseModel.toJsonString(goAway);

    assertThat(json).isEqualTo("{\"timeLeft\":\"-0.000000001s\"}");
    assertThat(JsonBaseModel.getMapper().readValue(json, LiveServerGoAway.class)).isEqualTo(goAway);
  }

  @Test
  public void duration_aboveMaximum_throwsMappingException() {
    assertThrows(
        JsonMappingException.class,
        () ->
            JsonBaseModel.getMapper()
                .readValue("{\"timeLeft\":\"9223372036854775808s\"}", LiveServerGoAway.class));
  }

  @Test
  public void duration_belowMinimum_throwsMappingException() {
    assertThrows(
        JsonMappingException.class,
        () ->
            JsonBaseModel.getMapper()
                .readValue(
                    "{\"timeLeft\":\"-9223372036854775808.000000001s\"}", LiveServerGoAway.class));
  }

  @Test
  public void duration_fractionalSecondsAboveMaximum_throwsMappingException() {
    assertThrows(
        JsonMappingException.class,
        () -> JsonBaseModel.getMapper().readValue("{\"timeLeft\":1e30}", LiveServerGoAway.class));
  }

  @Test
  public void duration_copyWithOwnCodec_usesItForGenAiTypes() throws Exception {
    ObjectMapper copy =
        JsonBaseModel.getMapper()
            .copy()
            .registerModule(
                new SimpleModule()
                    .addSerializer(Duration.class, new MillisSerializer())
                    .addDeserializer(Duration.class, new MillisDeserializer()));
    LiveServerGoAway goAway = LiveServerGoAway.builder().timeLeft(Duration.ofMillis(30500)).build();

    assertThat(copy.writeValueAsString(goAway)).isEqualTo("{\"timeLeft\":30500}");
    assertThat(copy.readValue("{\"timeLeft\":30500}", LiveServerGoAway.class)).isEqualTo(goAway);
    assertThat(JsonBaseModel.toJsonString(goAway)).isEqualTo("{\"timeLeft\":\"30.5s\"}");
  }

  @Test
  public void duration_copyWithOwnNullHandling_usesItForGenAiTypes() {
    ObjectMapper copy = JsonBaseModel.getMapper().copy();
    copy.configOverride(Duration.class).setSetterInfo(JsonSetter.Value.forValueNulls(Nulls.FAIL));

    assertThrows(
        JsonMappingException.class,
        () -> copy.readValue("{\"timeLeft\":null}", LiveServerGoAway.class));
  }

  @Test
  public void duration_outsideGenAiTypes_keepsJavaTimeFormat() {
    ElapsedHolder holder = new ElapsedHolder();
    holder.elapsed = Duration.ofSeconds(30);

    assertThat(JsonBaseModel.toJsonString(holder)).isEqualTo("{\"elapsed\":30.000000000}");
  }

  @Test
  public void duration_outsideGenAiTypes_honorsJsonFormatUnit() throws Exception {
    MinutesHolder holder =
        JsonBaseModel.getMapper().readValue("{\"timeout\":30}", MinutesHolder.class);

    assertThat(holder.timeout).isEqualTo(Duration.ofMinutes(30));
  }

  @Test
  public void duration_outsideGenAiTypes_keepsExplicitNull() throws Exception {
    SseServerParameters parameters =
        JsonBaseModel.getMapper()
            .readValue(
                "{\"url\":\"http://localhost\",\"timeout\":null}", SseServerParameters.class);

    assertThat(parameters.timeout()).isNull();
  }

  @Test
  public void eventSerialization_usesCamelCase() {
    Event event =
        Event.builder()
            .id(Event.generateEventId())
            .invocationId("test-invocation-id")
            .author("user")
            .content(
                Content.builder().parts(ImmutableList.of(Part.fromText("Hello, world!"))).build())
            .actions(
                EventActions.builder()
                    .stateDelta(
                        new ConcurrentHashMap<String, Object>(ImmutableMap.of("key", "value")))
                    .build())
            .partial(true)
            .turnComplete(false)
            .errorCode(new FinishReason("TEST_ERROR"))
            .errorMessage("This is a test error")
            .interrupted(true)
            .longRunningToolIds(ImmutableSet.of("tool_id_1", "tool_id_2"))
            .build();

    String json = event.toJson();

    // Basic checks for camelCase keys
    assertThat(json).contains("\"invocationId\":");
    assertThat(json).contains("\"errorCode\":");
    assertThat(json).contains("\"errorMessage\":");
    assertThat(json).contains("\"turnComplete\":");
    assertThat(json).contains("\"longRunningToolIds\":");
    assertThat(json).contains("\"partial\":");
    assertThat(json).contains("\"interrupted\":");
    assertThat(json).contains("\"stateDelta\":");
  }

  @Test
  public void eventDeserialization_handlesCamelCase() {
    String json =
        "{"
            + "\"id\":\"test-id\","
            + "\"invocationId\":\"test-invocation\","
            + "\"author\":\"agent\","
            + "\"content\":{\"parts\":[{\"text\":\"Response text\"}]},"
            + "\"partial\":false,"
            + "\"turnComplete\":true,"
            + "\"errorCode\":null," // Test null handling
            + "\"errorMessage\":null," // same as above
            + "\"interrupted\":false,\"longRunningToolIds\":[\"tool_id_3\"],"
            + "\"actions\":{\"stateDelta\":{\"key\":\"value\"},\"artifactDelta\":{},\"requestedAuthConfigs\":{}},"
            + "\"timestamp\":1234567890}";

    Event event = Event.fromJson(json);

    assertThat(event).isNotNull();
    assertThat(event.id()).isEqualTo("test-id");
    assertThat(event.invocationId()).isEqualTo("test-invocation");
    assertThat(event.author()).isEqualTo("agent");
    assertThat(event.content()).isPresent();
    assertThat(event.content().get().parts()).isPresent();
    assertThat(event.content().get().parts().get()).hasSize(1);
    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Response text");
    assertThat(event.actions()).isNotNull();
    assertThat(event.actions().stateDelta()).containsExactly("key", "value");
    assertThat(event.partial()).hasValue(false);
    assertThat(event.turnComplete()).hasValue(true);
    assertThat(event.errorCode()).isEmpty();
    assertThat(event.errorMessage()).isEmpty();
    assertThat(event.interrupted()).hasValue(false);
    assertThat(event.longRunningToolIds()).hasValue(ImmutableSet.of("tool_id_3"));
    assertThat(event.timestamp()).isEqualTo(1234567890L);
  }

  /** Holds a duration in the mapper's default format. */
  static final class ElapsedHolder {
    public Duration elapsed;
  }

  /** Holds a duration that is read in minutes. */
  static final class MinutesHolder {
    @JsonFormat(pattern = "MINUTES")
    public Duration timeout;
  }

  /** Writes a duration as a number of milliseconds. */
  private static final class MillisSerializer extends StdSerializer<Duration> {
    MillisSerializer() {
      super(Duration.class);
    }

    @Override
    public void serialize(Duration value, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      generator.writeNumber(value.toMillis());
    }
  }

  /** Reads a duration from a number of milliseconds. */
  private static final class MillisDeserializer extends StdDeserializer<Duration> {
    MillisDeserializer() {
      super(Duration.class);
    }

    @Override
    public Duration deserialize(JsonParser parser, DeserializationContext context)
        throws IOException {
      return Duration.ofMillis(parser.getLongValue());
    }
  }
}
