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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.BeanPropertyWriter;
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.google.adk.JsonBaseModel;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.EventCompaction;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.StringList;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Event JSON in the form ADK Python stores in {@code events.event_data}: what {@code
 * Event.model_dump(exclude_none=True, mode="json")} produces there, and what it reads back.
 *
 * <ul>
 *   <li>Fields of ADK and GenAI types are in snake_case, as Python names them: {@code
 *       invocation_id}, {@code function_call}, {@code state_delta}. Jackson derives the names from
 *       the Java properties; none is spelled out here.
 *   <li>A field without a value is left out, as with {@code exclude_none}. A {@code null} inside a
 *       map is kept.
 *   <li>Untyped data, which Java declares as {@code Object} or as a map, list or optional of it, is
 *       written as ADK's own mapper writes it. The keys inside function call arguments, function
 *       responses, state values and agent state stay as the application wrote them.
 *   <li>The event's {@code timestamp} and a compaction's {@code start_timestamp} and {@code
 *       end_timestamp} are seconds since the epoch, as a decimal number; Java holds milliseconds.
 *   <li>{@code custom_metadata} is a key-value object, as in Python; Java holds a list of entries.
 *   <li>Binary data is URL-safe base64, as Pydantic writes it; both alphabets are read.
 * </ul>
 *
 * <p>The conversions of time, custom metadata and base64 follow core's {@code
 * SessionJsonConverter}, which applies them to the raw event it sends to the Vertex AI session
 * service, there with camelCase names. Fields that only one side knows are kept when written and
 * ignored when read.
 *
 * <p>Instances are immutable and safe to share between threads.
 */
final class PythonEventFormat {
  /**
   * Name of the per-call attribute that holds the event being written. The delta serializer
   * compares it with the object it is nested in, to act on that event's own delta only.
   */
  private static final String EVENT_ROOT = "com.google.adk.sessions.persistedEvent";

  private static final String STATE_DELTA_SNAPSHOT = "com.google.adk.sessions.stateDeltaSnapshot";

  private final ObjectWriter writer;
  private final ObjectReader reader;

  /**
   * @param plain ADK's mapper as the codec uses it for state; untyped data inside an event is
   *     written with it too, so that it has the same form as in the state tables
   */
  @SuppressWarnings(
      "deprecation") // ADK's mapper is a plain ObjectMapper, not a JsonMapper to rebuild.
  PythonEventFormat(ObjectMapper plain) {
    ObjectMapper events = JsonBaseModel.getMapper().copy();
    // ADK and GenAI name every property explicitly, in camelCase; without this the naming strategy
    // would leave them all as they are.
    events.configure(MapperFeature.ALLOW_EXPLICIT_PROPERTY_RENAMING, true);
    events.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
    events.setDefaultPropertyInclusion(
        JsonInclude.Value.construct(JsonInclude.Include.NON_NULL, JsonInclude.Include.ALWAYS));
    events.configOverride(Duration.class).setSetterInfo(JsonSetter.Value.forValueNulls(Nulls.SKIP));
    events.addMixIn(Event.class, EventSeconds.class);
    events.addMixIn(Event.Builder.class, EventBuilderSeconds.class);
    events.addMixIn(EventCompaction.class, CompactionSeconds.class);
    events.addMixIn(EventCompaction.Builder.class, CompactionBuilderSeconds.class);
    events.registerModule(
        new SimpleModule("adk-python-event")
            .addSerializer(byte[].class, new UrlSafeBase64Serializer())
            .addDeserializer(byte[].class, new LenientBase64Deserializer())
            .addSerializer(Duration.class, new ProtobufDurationSerializer())
            .addDeserializer(Duration.class, new ProtobufDurationDeserializer())
            .setSerializerModifier(new DataAsWritten(plain)));
    writer = events.writer();
    // Text after the document, such as a second object, means the column does not hold what was
    // written; fail instead of reading only its beginning.
    reader = events.readerFor(Event.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  /**
   * Writes the event using {@code stateDeltaSnapshot} in place of the live map on {@code event}
   * when non-null. The event itself is not changed.
   */
  String write(Event event, @Nullable Map<String, Object> stateDeltaSnapshot)
      throws JsonProcessingException {
    // The attribute tells the delta serializer which object is the event being stored.
    ObjectWriter configured = writer.withAttribute(EVENT_ROOT, event);
    if (stateDeltaSnapshot != null) {
      configured = configured.withAttribute(STATE_DELTA_SNAPSHOT, stateDeltaSnapshot);
    }
    return configured.writeValueAsString(event);
  }

  /** Reads an event written by {@link #write} or by ADK Python. */
  Event read(String json) throws IOException {
    return reader.readValue(json);
  }

  /**
   * Gives the properties that hold untyped data a serializer that writes them with ADK's own
   * mapper, and the stored event's state delta its own; see {@link StoredDeltaSerializer}.
   * Everything else is written by the event mapper, in snake_case.
   */
  private static final class DataAsWritten extends BeanSerializerModifier {
    private final ObjectMapper plain;

    DataAsWritten(ObjectMapper plain) {
      this.plain = plain;
    }

    @Override
    public List<BeanPropertyWriter> changeProperties(
        SerializationConfig config, BeanDescription bean, List<BeanPropertyWriter> properties) {
      for (BeanPropertyWriter property : properties) {
        if (bean.getBeanClass() == EventActions.class
            && property.getMember().getName().equals("stateDelta")) {
          property.assignSerializer(new StoredDeltaSerializer(plain));
        } else if (!property.hasSerializer() && untyped(property.getType())) {
          property.assignSerializer(new AsWritten(plain));
        }
      }
      return properties;
    }

    /** {@code Object}, or an optional, map or collection of it, nested to any depth. */
    private static boolean untyped(JavaType type) {
      JavaType value = type.isReferenceType() ? type.getReferencedType() : type;
      while (value.isMapLikeType() || value.isCollectionLikeType()) {
        value = value.getContentType();
      }
      return value.isJavaLangObject();
    }
  }

  /** Writes a value, or the content of an optional, with ADK's own mapper. */
  private static final class AsWritten extends StdSerializer<Object> {
    private final ObjectMapper plain;

    AsWritten(ObjectMapper plain) {
      super(Object.class);
      this.plain = plain;
    }

    @Override
    public boolean isEmpty(SerializerProvider provider, Object value) {
      return value == null || (value instanceof Optional<?> optional && optional.isEmpty());
    }

    @Override
    public void serialize(Object value, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      plain.writeValue(
          generator, value instanceof Optional<?> optional ? optional.orElse(null) : value);
    }
  }

  /**
   * Writes the state delta of the event being stored: {@code temp:} entries are skipped without
   * looking at their values, and a removed key is written as {@code null}, which the builder of
   * {@link EventActions} turns back into {@link State#REMOVED} on reading. Values are untyped data.
   *
   * <p>It applies only to the delta of the stored event itself. An {@link EventActions} can also
   * turn up as plain data, inside state or a tool's output, and is then written as it is.
   */
  private static final class StoredDeltaSerializer extends StdSerializer<Object> {
    private final ObjectMapper plain;

    StoredDeltaSerializer(ObjectMapper plain) {
      super(Object.class);
      this.plain = plain;
    }

    @Override
    public void serialize(Object value, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      // The delta's own object is not open yet, so the current context is the EventActions
      // around it and the parent is whatever holds that. For the stored event's delta the
      // parent is the event itself, writing its "actions" field.
      JsonStreamContext parent = generator.getOutputContext().getParent();
      if (parent == null
          || parent.getCurrentValue() != provider.getAttribute(EVENT_ROOT)
          || !"actions".equals(parent.getCurrentName())) {
        plain.writeValue(generator, value);
        return;
      }
      Object snapshot = provider.getAttribute(STATE_DELTA_SNAPSHOT);
      Object source = snapshot != null ? snapshot : value;
      if (!(source instanceof Map<?, ?> delta)) {
        plain.writeValue(generator, value);
        return;
      }
      generator.writeStartObject();
      for (Map.Entry<?, ?> entry : delta.entrySet()) {
        String key = String.valueOf(entry.getKey());
        // Filter before inspecting/serializing the value: temp state need not be JSON-serializable.
        if (key.startsWith(State.TEMP_PREFIX)) {
          continue;
        }
        generator.writeFieldName(key);
        Object entryValue = entry.getValue();
        if (entryValue == null || entryValue == State.REMOVED) {
          generator.writeNull();
        } else {
          plain.writeValue(generator, entryValue);
        }
      }
      generator.writeEndObject();
    }
  }

  /** Event fields that Python writes in another form than Java: seconds, and a key-value object. */
  private abstract static class EventSeconds {
    @JsonSerialize(using = EpochSecondsSerializer.class)
    abstract long timestamp();

    @JsonSerialize(contentUsing = CustomMetadataSerializer.class)
    abstract Optional<List<CustomMetadata>> customMetadata();
  }

  /** The builder's side of {@link EventSeconds}. */
  private abstract static class EventBuilderSeconds {
    @JsonDeserialize(using = EpochSecondsDeserializer.class)
    abstract Event.Builder timestamp(long value);

    @JsonDeserialize(using = CustomMetadataDeserializer.class)
    abstract Event.Builder customMetadata(@Nullable List<CustomMetadata> value);
  }

  /** The times of a compaction, in seconds as in Python. */
  private abstract static class CompactionSeconds {
    @JsonSerialize(using = EpochSecondsSerializer.class)
    abstract long startTimestamp();

    @JsonSerialize(using = EpochSecondsSerializer.class)
    abstract long endTimestamp();
  }

  /** The builder's side of {@link CompactionSeconds}. */
  private abstract static class CompactionBuilderSeconds {
    @JsonDeserialize(using = EpochSecondsDeserializer.class)
    abstract EventCompaction.Builder startTimestamp(long value);

    @JsonDeserialize(using = EpochSecondsDeserializer.class)
    abstract EventCompaction.Builder endTimestamp(long value);
  }

  /**
   * Writes milliseconds as seconds with up to three decimals, and at least one, as Python writes a
   * float: {@code 1765360000.12}, {@code 1765360000.0}.
   */
  private static final class EpochSecondsSerializer extends StdSerializer<Long> {
    EpochSecondsSerializer() {
      super(Long.class);
    }

    @Override
    public void serialize(Long millis, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      BigDecimal seconds = BigDecimal.valueOf(millis, 3).stripTrailingZeros();
      generator.writeNumber(seconds.scale() < 1 ? seconds.setScale(1) : seconds);
    }
  }

  /** Reads seconds, integral or not, as milliseconds. */
  private static final class EpochSecondsDeserializer extends StdDeserializer<Long> {
    /** About the largest number of seconds whose milliseconds fit a long. */
    private static final BigDecimal MAX_SECONDS = new BigDecimal("9.2e15");

    private static final BigDecimal MIN_ROUNDED_MICROS = BigDecimal.valueOf(5, 7);

    EpochSecondsDeserializer() {
      super(Long.class);
    }

    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
      if (!parser.currentToken().isNumeric()) {
        return (Long) context.handleUnexpectedToken(Long.class, parser);
      }
      // The decimal as written, not a double, which loses milliseconds far from 1970.
      BigDecimal seconds = parser.getDecimalValue();
      // Compared before any arithmetic, which a huge exponent would make costly.
      if (seconds.abs().compareTo(MAX_SECONDS) > 0) {
        return (Long) context.handleWeirdNumberValue(Long.class, seconds, "out of range");
      }
      // Guard against tiny huge-negative-exponent decimals (e.g. 1e-20000000) before setScale.
      if (seconds.abs().compareTo(MIN_ROUNDED_MICROS) < 0) {
        return 0L;
      }
      // As core's SessionJsonConverter: rounding to microseconds first cancels the error of a
      // float written by Python, then the time is floored to milliseconds.
      return seconds
          .setScale(6, RoundingMode.HALF_UP)
          .movePointRight(3)
          .setScale(0, RoundingMode.FLOOR)
          .longValueExact();
    }
  }

  /**
   * Writes the entries as one object. An entry's value is its string, its number, its list of
   * strings, or {@code null}; an entry without a key is left out, and of two with the same key the
   * last one is kept.
   */
  private static final class CustomMetadataSerializer extends StdSerializer<List<CustomMetadata>> {
    @SuppressWarnings("unchecked") // The class of a generic list.
    CustomMetadataSerializer() {
      super((Class<List<CustomMetadata>>) (Class<?>) List.class);
    }

    @Override
    public void serialize(
        List<CustomMetadata> entries, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      // Mirrors core's SessionJsonConverter locally to avoid cross-JAR package-private coupling.
      Map<String, @Nullable Object> json = new LinkedHashMap<>();
      for (CustomMetadata entry : entries) {
        entry
            .key()
            .ifPresent(key ->
                json.put(
                    key,
                    entry
                        .stringValue()
                        .<Object>map(value -> value)
                        .or(entry::numericValue)
                        .or(() -> entry.stringListValue().flatMap(StringList::values))
                        .orElse(null)));
      }
      generator.writeStartObject();
      for (Map.Entry<String, @Nullable Object> entry : json.entrySet()) {
        generator.writeFieldName(entry.getKey());
        provider.defaultSerializeValue(entry.getValue(), generator);
      }
      generator.writeEndObject();
    }
  }

  /**
   * Reads the key-value object into entries. A string, a number and a list keep their kind; a
   * boolean or an object, for which {@link CustomMetadata} has no field, is kept as its JSON text,
   * as are the items of a list that are not strings.
   */
  private static final class CustomMetadataDeserializer
      extends StdDeserializer<List<CustomMetadata>> {
    CustomMetadataDeserializer() {
      super(List.class);
    }

    @Override
    public List<CustomMetadata> deserialize(JsonParser parser, DeserializationContext context)
        throws IOException {
      JsonNode json = context.readTree(parser);
      if (!json.isObject()) {
        return context.reportInputMismatch(this, "custom_metadata must be an object");
      }
      List<CustomMetadata> entries = new ArrayList<>();
      for (Map.Entry<String, JsonNode> field : json.properties()) {
        CustomMetadata.Builder entry = CustomMetadata.builder().key(field.getKey());
        JsonNode value = field.getValue();
        if (value.isTextual()) {
          entry.stringValue(value.textValue());
        } else if (value.isNumber()) {
          entry.numericValue(value.floatValue());
        } else if (value.isArray()) {
          List<String> items = new ArrayList<>();
          value.forEach(item -> items.add(item.isTextual() ? item.textValue() : item.toString()));
          entry.stringListValue(StringList.builder().values(items).build());
        } else if (!value.isNull()) {
          entry.stringValue(value.toString());
        }
        entries.add(entry.build());
      }
      return entries;
    }
  }

  /** Writes binary data in the URL-safe alphabet, with padding, as Pydantic does. */
  private static final class UrlSafeBase64Serializer extends StdSerializer<byte[]> {
    UrlSafeBase64Serializer() {
      super(byte[].class);
    }

    @Override
    public void serialize(byte[] value, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      generator.writeString(Base64.getUrlEncoder().encodeToString(value));
    }
  }

  /**
   * Writes {@link Duration} in protobuf JSON format (e.g. {@code "10s"}, {@code "25.5s"}). Copied
   * from {@code google-genai} instead of delegating because its deserializer echoes input values in
   * exception messages, and its classes are package-private.
   */
  private static final class ProtobufDurationSerializer extends StdSerializer<Duration> {
    ProtobufDurationSerializer() {
      super(Duration.class);
    }

    @Override
    public void serialize(Duration value, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      BigDecimal seconds =
          BigDecimal.valueOf(value.getSeconds()).add(BigDecimal.valueOf(value.getNano(), 9));
      generator.writeString(seconds.stripTrailingZeros().toPlainString() + "s");
    }
  }

  /** Reads {@link Duration} from protobuf JSON strings (e.g. {@code "10s"}) or numeric seconds. */
  private static final class ProtobufDurationDeserializer extends StdDeserializer<Duration> {
    private static final Pattern DURATION_PATTERN = Pattern.compile("-?\\d{1,19}(\\.\\d{1,9})?s");
    private static final BigDecimal MIN_SECONDS = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal MAX_SECONDS =
        BigDecimal.valueOf(Long.MAX_VALUE).add(BigDecimal.valueOf(999_999_999, 9));
    private static final BigDecimal MIN_ROUNDED_NANOS = BigDecimal.valueOf(5, 10);

    ProtobufDurationDeserializer() {
      super(Duration.class);
    }

    @Override
    public @Nullable Duration deserialize(JsonParser parser, DeserializationContext context)
        throws IOException {
      JsonToken token = parser.currentToken();
      if (token.isNumeric()) {
        return fromSeconds(parser.getDecimalValue(), parser);
      }
      if (token != JsonToken.VALUE_STRING) {
        throw JsonMappingException.from(parser, "Invalid duration value");
      }
      String text = parser.getText();
      if (text.isEmpty()) {
        return null;
      }
      if (!DURATION_PATTERN.matcher(text).matches()) {
        // Leave the value out of the message: it is event content.
        throw JsonMappingException.from(parser, "Invalid duration value");
      }
      return fromSeconds(new BigDecimal(text.substring(0, text.length() - 1)), parser);
    }

    private static Duration fromSeconds(BigDecimal seconds, JsonParser parser)
        throws JsonMappingException {
      if (seconds.compareTo(MIN_SECONDS) < 0 || seconds.compareTo(MAX_SECONDS) > 0) {
        throw JsonMappingException.from(parser, "Duration value is out of range");
      }
      // Guard against tiny huge-negative-exponent decimals (e.g. 1e-999999999) before setScale.
      if (seconds.abs().compareTo(MIN_ROUNDED_NANOS) < 0) {
        return Duration.ZERO;
      }
      long wholeSeconds = seconds.setScale(0, RoundingMode.DOWN).longValue();
      int nanos =
          seconds
              .subtract(BigDecimal.valueOf(wholeSeconds))
              .movePointRight(9)
              .setScale(0, RoundingMode.HALF_UP)
              .intValue();
      return Duration.ofSeconds(wholeSeconds, nanos);
    }
  }

  /**
   * Reads binary data in either base64 alphabet. Mirrors core's {@code SessionJsonConverter}
   * locally to avoid cross-JAR package-private coupling.
   */
  private static final class LenientBase64Deserializer extends StdDeserializer<byte[]> {
    LenientBase64Deserializer() {
      super(byte[].class);
    }

    @Override
    public byte[] deserialize(JsonParser parser, DeserializationContext context)
        throws IOException {
      String text = parser.getValueAsString();
      if (text == null) {
        return (byte[]) context.handleUnexpectedToken(byte[].class, parser);
      }
      try {
        return Base64.getDecoder().decode(text.replace('-', '+').replace('_', '/'));
      } catch (IllegalArgumentException e) {
        // Leaves the value out of the message: it is event content.
        throw JsonMappingException.from(parser, "Invalid base64 value", e);
      }
    }
  }
}
