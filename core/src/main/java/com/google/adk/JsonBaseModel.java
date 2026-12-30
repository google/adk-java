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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.AnnotationIntrospector;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.MutableConfigOverride;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBuilder;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.deser.SettableBeanProperty;
import com.fasterxml.jackson.databind.deser.impl.NullsConstantProvider;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.introspect.AnnotatedMethod;
import com.fasterxml.jackson.databind.introspect.NopAnnotationIntrospector;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.ContextualSerializer;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.deser.DurationDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.DurationSerializer;
import com.google.common.collect.ImmutableList;
import com.google.genai.JsonSerializable;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** The base class for the types that needs JSON serialization/deserialization capability. */
public abstract class JsonBaseModel {

  private static final ObjectMapper objectMapper = createObjectMapper();

  /** Creates the ObjectMapper. */
  private static ObjectMapper createObjectMapper() {
    ObjectMapper objectMapper =
        new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.ALWAYS)
            .setPropertyNamingStrategy(PropertyNamingStrategies.LOWER_CAMEL_CASE)
            // Register support for java.util.Optional
            .registerModule(new Jdk8Module())
            // Register support for java.util.Date
            .registerModule(new JavaTimeModule()) // TODO: echo sec module replace, locale
            // Ignore unknown properties during deserialization
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    // If a field in a model is of type Optional and its value is null or Optional.empty(), then
    // that fieldwill be omitted entirely from the serialized JSON output. Fields that contain a
    // present Optional (e.g., Optional.of("someValue")) will be included as normal.
    MutableConfigOverride configOverride = objectMapper.configOverride(Optional.class);
    configOverride.setInclude(
        JsonInclude.Value.construct(
            JsonInclude.Include.NON_ABSENT, JsonInclude.Include.NON_ABSENT));
    // GenAI types exchange durations as protobuf JSON. Other types keep JavaTimeModule's format.
    GenAiDurationIntrospector genAiDurations = new GenAiDurationIntrospector();
    objectMapper.setAnnotationIntrospectors(
        AnnotationIntrospector.pair(
            objectMapper.getSerializationConfig().getAnnotationIntrospector(), genAiDurations),
        AnnotationIntrospector.pair(
            objectMapper.getDeserializationConfig().getAnnotationIntrospector(), genAiDurations));
    objectMapper.registerModule(
        new SimpleModule("adk-genai-duration-nulls")
            .setDeserializerModifier(new GenAiDurationNulls()));
    return objectMapper;
  }

  private static boolean isGenAiType(Class<?> type) {
    // AutoValue builders are nested in the GenAI type and are not JsonSerializable themselves.
    for (Class<?> current = type; current != null; current = current.getEnclosingClass()) {
      if (JsonSerializable.class.isAssignableFrom(current)) {
        return true;
      }
    }
    return false;
  }

  /** Applies the protobuf JSON duration codec to properties of GenAI types only. */
  private static final class GenAiDurationIntrospector extends NopAnnotationIntrospector {
    private static final long serialVersionUID = 1L;
    private static final ProtobufDurationSerializer SERIALIZER = new ProtobufDurationSerializer();
    private static final ProtobufDurationDeserializer DESERIALIZER =
        new ProtobufDurationDeserializer();

    @Override
    public @Nullable Object findSerializer(Annotated annotated) {
      return isGenAiDuration(annotated, /* content= */ false) ? SERIALIZER : null;
    }

    @Override
    public @Nullable Object findContentSerializer(Annotated annotated) {
      // GenAI getters return Optional<Duration>.
      return isGenAiDuration(annotated, /* content= */ true) ? SERIALIZER : null;
    }

    @Override
    public @Nullable Object findDeserializer(Annotated annotated) {
      return isGenAiDuration(annotated, /* content= */ false) ? DESERIALIZER : null;
    }

    @Override
    public @Nullable Object findContentDeserializer(Annotated annotated) {
      return isGenAiDuration(annotated, /* content= */ true) ? DESERIALIZER : null;
    }

    private static boolean isGenAiDuration(Annotated annotated, boolean content) {
      if (!(annotated instanceof AnnotatedMember member)
          || !isGenAiType(member.getDeclaringClass())) {
        return false;
      }
      JavaType type =
          member instanceof AnnotatedMethod method && method.getParameterCount() == 1
              ? method.getParameterType(0)
              : member.getType();
      if (content) {
        type = type.getContentType();
      }
      return type != null && type.hasRawClass(Duration.class);
    }
  }

  /**
   * Leaves an explicitly null GenAI duration unset, since AutoValue builders reject null. A mapper
   * that configures null handling for {@link Duration} itself, such as a copy, keeps its setting.
   */
  private static final class GenAiDurationNulls extends BeanDeserializerModifier {
    private static final long serialVersionUID = 1L;

    @Override
    public BeanDeserializerBuilder updateBuilder(
        DeserializationConfig config, BeanDescription beanDesc, BeanDeserializerBuilder builder) {
      if (isGenAiType(beanDesc.getBeanClass())) {
        for (SettableBeanProperty property : ImmutableList.copyOf(builder.getProperties())) {
          if (property.getType().hasRawClass(Duration.class)
              && property.getMetadata().getValueNulls() == null) {
            builder.addOrReplaceProperty(
                property.withNullProvider(NullsConstantProvider.skipper()),
                /* allowOverride= */ true);
          }
        }
      }
      return builder;
    }
  }

  /**
   * Writes protobuf JSON seconds with up to nine fractional digits. A mapper that registers its own
   * {@link Duration} serializer, such as a copy, keeps using it.
   */
  private static final class ProtobufDurationSerializer extends StdSerializer<Duration>
      implements ContextualSerializer {
    ProtobufDurationSerializer() {
      super(Duration.class);
    }

    @Override
    public JsonSerializer<?> createContextual(SerializerProvider provider, BeanProperty property)
        throws JsonMappingException {
      JsonSerializer<?> registered = provider.findValueSerializer(Duration.class);
      return registered instanceof DurationSerializer
          ? this
          : provider.handleSecondaryContextualization(registered, property);
    }

    @Override
    public void serialize(Duration value, JsonGenerator generator, SerializerProvider provider)
        throws IOException {
      BigDecimal seconds =
          BigDecimal.valueOf(value.getSeconds()).add(BigDecimal.valueOf(value.getNano(), 9));
      generator.writeString(seconds.stripTrailingZeros().toPlainString() + "s");
    }
  }

  /**
   * Reads protobuf JSON durations while accepting numeric seconds and ISO-8601 strings. A mapper
   * that registers its own {@link Duration} deserializer, such as a copy, keeps using it.
   */
  private static final class ProtobufDurationDeserializer extends StdDeserializer<Duration>
      implements ContextualDeserializer {
    private static final Pattern PROTOBUF_DURATION =
        Pattern.compile("-?\\d{1,19}(?:\\.\\d{1,9})?s");
    private static final BigDecimal MIN_SECONDS = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal MAX_SECONDS =
        BigDecimal.valueOf(Long.MAX_VALUE).add(BigDecimal.valueOf(999_999_999, 9));

    ProtobufDurationDeserializer() {
      super(Duration.class);
    }

    @Override
    public JsonDeserializer<?> createContextual(
        DeserializationContext context, BeanProperty property) throws JsonMappingException {
      JavaType type = context.constructType(Duration.class);
      JsonDeserializer<?> registered = context.findNonContextualValueDeserializer(type);
      return registered instanceof DurationDeserializer
          ? this
          : context.handleSecondaryContextualization(registered, property, type);
    }

    @Override
    public Duration deserialize(JsonParser parser, DeserializationContext context)
        throws IOException {
      if (parser.hasToken(JsonToken.VALUE_NUMBER_FLOAT)) {
        // JavaTimeModule wraps fractional seconds beyond the range instead of failing.
        BigDecimal seconds = parser.getDecimalValue();
        if (seconds.compareTo(MIN_SECONDS) < 0 || seconds.compareTo(MAX_SECONDS) > 0) {
          throw JsonMappingException.from(parser, "Duration value is out of range");
        }
      }
      if (!parser.hasToken(JsonToken.VALUE_STRING)
          || !PROTOBUF_DURATION.matcher(parser.getText()).matches()) {
        return DurationDeserializer.INSTANCE.deserialize(parser, context);
      }

      String text = parser.getText();
      BigDecimal seconds = new BigDecimal(text.substring(0, text.length() - 1));
      // Duration stores a nonnegative nanosecond adjustment even for negative values.
      BigDecimal wholeSeconds = seconds.setScale(0, RoundingMode.FLOOR);
      try {
        int nanos = seconds.subtract(wholeSeconds).movePointRight(9).intValueExact();
        return Duration.ofSeconds(wholeSeconds.longValueExact(), nanos);
      } catch (ArithmeticException e) {
        throw JsonMappingException.from(parser, "Duration value is out of range", e);
      }
    }
  }

  /** Serializes an object to a Json string. */
  public static String toJsonString(Object object) {
    try {
      return objectMapper.writeValueAsString(object);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Returns the mutable ObjectMapper instance used by ADK. */
  public static ObjectMapper getMapper() {
    return objectMapper;
  }

  /** Serializes this object (i.e., the ObjectMappper instance used by ADK) to a Json string. */
  public String toJson() {
    return toJsonString(this);
  }

  /** Serializes an object to a JsonNode. */
  protected static JsonNode toJsonNode(Object object) {
    return objectMapper.valueToTree(object);
  }

  /** Deserializes a Json string to an object of the given type. */
  public static <T extends JsonBaseModel> T fromJsonString(String jsonString, Class<T> clazz) {
    try {
      return objectMapper.readValue(jsonString, clazz);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Deserializes a JsonNode to an object of the given type. */
  public static <T extends JsonBaseModel> T fromJsonNode(JsonNode jsonNode, Class<T> clazz) {
    try {
      return objectMapper.treeToValue(jsonNode, clazz);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }
}
