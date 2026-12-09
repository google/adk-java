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
package com.google.adk.a2a.converters;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.a2a.common.GenAiFieldMissingException;
import com.google.adk.models.DisallowedFileUriException;
import com.google.adk.models.FileUriPolicy;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ascii;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.JsonSerializable;
import com.google.genai.types.Blob;
import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.ExecutableCode;
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Language;
import com.google.genai.types.Outcome;
import com.google.genai.types.Part;
import com.google.genai.types.ToolCall;
import com.google.genai.types.ToolResponse;
import io.a2a.spec.DataPart;
import io.a2a.spec.FileContent;
import io.a2a.spec.FilePart;
import io.a2a.spec.FileWithBytes;
import io.a2a.spec.FileWithUri;
import io.a2a.spec.Message;
import io.a2a.spec.TextPart;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Utility class for converting between Google GenAI Parts and A2A DataParts. */
public final class PartConverter {

  private static final Logger logger = LoggerFactory.getLogger(PartConverter.class);
  private static final ObjectMapper objectMapper = new ObjectMapper();
  // Constants for metadata types.
  public static final String LANGUAGE_KEY = "language";
  public static final String OUTCOME_KEY = "outcome";
  public static final String CODE_KEY = "code";
  public static final String OUTPUT_KEY = "output";
  public static final String NAME_KEY = "name";
  public static final String ARGS_KEY = "args";
  public static final String RESPONSE_KEY = "response";
  public static final String ID_KEY = "id";
  public static final String WILL_CONTINUE_KEY = "willContinue";
  public static final String PARTIAL_ARGS_KEY = "partialArgs";
  public static final String SCHEDULING_KEY = "scheduling";
  public static final String PARTS_KEY = "parts";
  public static final String A2A_DATA_PART_START_TAG = "<a2a_datapart_json>";
  public static final String A2A_DATA_PART_END_TAG = "</a2a_datapart_json>";
  public static final String A2A_DATA_PART_TEXT_MIME_TYPE = "text/plain";

  private static final String THOUGHT_SIGNATURE_KEY = "adk_thought_signature";
  private static final int MAX_PLACEHOLDER_VALUE_LENGTH = 128;
  private static final ImmutableSet<String> LOGGED_URI_SCHEMES =
      ImmutableSet.of("gs", "https", "http", "file", "data", "ftp", "s3");
  private static final A2APartConverter DEFAULT_CONVERTER =
      defaultConverter(FileUriPolicy.defaultPolicy());

  public static Optional<TextPart> toTextPart(io.a2a.spec.Part<?> part) {
    if (part instanceof TextPart textPart) {
      return Optional.of(textPart);
    }
    return Optional.empty();
  }

  /**
   * Converts an A2A part into a GenAI part.
   *
   * <p>A {@link FileWithUri} is checked against {@link FileUriPolicy#defaultPolicy()}, and one it
   * does not admit becomes a text placeholder. Use {@link #defaultConverter(FileUriPolicy)} to
   * choose another policy.
   */
  public static com.google.genai.types.Part toGenaiPart(io.a2a.spec.Part<?> a2aPart) {
    // The default policy's action is PLACEHOLDER, so every part converts to exactly one part.
    return DEFAULT_CONVERTER.convert(a2aPart).get(0);
  }

  /**
   * Returns the converter ADK uses for A2A parts from callers and remote agents, admitting the file
   * URIs that {@code policy} allows.
   */
  public static A2APartConverter defaultConverter(FileUriPolicy policy) {
    checkNotNull(policy, "policy");
    return a2aPart -> {
      checkNotNull(a2aPart, "A2A part cannot be null");
      if (a2aPart instanceof FilePart filePart
          && filePart.getFile() instanceof FileWithUri fileWithUri
          && (fileWithUri.uri() == null
              || !policy.isAllowed(
                  FileUriPolicy.FileUriContext.of(
                      fileWithUri.uri(), fileWithUri.mimeType(), fileWithUri.name())))) {
        return disallowedFilePart(filePart, fileWithUri, policy.onDisallowed());
      }
      return ImmutableList.of(convertPart(a2aPart));
    };
  }

  /**
   * Converts A2A parts into GenAI parts under the default file URI policy; see {@link
   * #toGenaiPart}.
   */
  public static ImmutableList<com.google.genai.types.Part> toGenaiParts(
      List<io.a2a.spec.Part<?>> a2aParts) {
    return toGenaiParts(a2aParts, DEFAULT_CONVERTER);
  }

  /** Converts A2A parts into GenAI parts with {@code converter}. */
  public static ImmutableList<com.google.genai.types.Part> toGenaiParts(
      List<io.a2a.spec.Part<?>> a2aParts, A2APartConverter converter) {
    checkNotNull(converter, "converter");
    return a2aParts.stream()
        .flatMap(a2aPart -> converter.convert(a2aPart).stream())
        .collect(toImmutableList());
  }

  private static com.google.genai.types.Part convertPart(io.a2a.spec.Part<?> a2aPart) {
    if (a2aPart instanceof TextPart textPart) {
      com.google.genai.types.Part.Builder partBuilder =
          com.google.genai.types.Part.builder().text(textPart.getText());
      if (textPart.getMetadata() != null) {
        if (Objects.equals(textPart.getMetadata().get("thought"), true)) {
          partBuilder.thought(true);
        }
        if (!textPart.getMetadata().isEmpty()) {
          partBuilder.partMetadata(textPart.getMetadata());
        }
      }
      return partBuilder.build();
    }

    if (a2aPart instanceof FilePart filePart) {
      return convertFilePartToGenAiPart(filePart);
    }

    if (a2aPart instanceof DataPart dataPart) {
      return convertDataPartToGenAiPart(dataPart);
    }

    throw new IllegalArgumentException("Unsupported A2A part type: " + a2aPart.getClass());
  }

  private static ImmutableList<com.google.genai.types.Part> disallowedFilePart(
      FilePart filePart, FileWithUri fileWithUri, FileUriPolicy.DisallowedAction action) {
    if (logger.isWarnEnabled()) {
      logger.warn(
          "A2A file URI not allowed by the file URI policy (scheme: {}); action: {}",
          uriScheme(fileWithUri.uri()),
          action);
    }
    return switch (action) {
      case PLACEHOLDER -> ImmutableList.of(placeholderPart(filePart));
      case DROP -> ImmutableList.of();
      case REJECT -> throw new DisallowedFileUriException();
    };
  }

  private static com.google.genai.types.Part placeholderPart(FilePart filePart) {
    FileWithUri fileWithUri = (FileWithUri) filePart.getFile();
    String text =
        String.format(
            "[A2A file reference not loaded: name=\"%s\", mime=\"%s\"]",
            sanitizeForPlaceholder(fileWithUri.name()),
            sanitizeForPlaceholder(fileWithUri.mimeType()));
    com.google.genai.types.Part.Builder builder = com.google.genai.types.Part.builder().text(text);
    Map<String, Object> metadata = filePart.getMetadata();
    if (metadata != null && !metadata.isEmpty()) {
      builder.partMetadata(metadata);
    }
    return builder.build();
  }

  /** Keeps a caller-chosen value on one line and inside its quotes in the placeholder. */
  private static String sanitizeForPlaceholder(@Nullable String value) {
    if (value == null) {
      return "";
    }
    String cleaned =
        value
            .codePoints()
            .map(c -> Character.isISOControl(c) || c == '\u2028' || c == '\u2029' ? ' ' : c)
            .filter(c -> c != '"' && c != '\\')
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString()
            .trim();
    // Counted in code points, so the cut never splits a surrogate pair.
    return cleaned
        .codePoints()
        .limit(MAX_PLACEHOLDER_VALUE_LENGTH)
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
        .toString();
  }

  /** Names the URI's scheme for logs, without echoing caller-chosen text. */
  @VisibleForTesting
  static String uriScheme(@Nullable String uri) {
    if (uri == null) {
      return "none";
    }
    String lowerUri = Ascii.toLowerCase(uri);
    return LOGGED_URI_SCHEMES.stream()
        .filter(scheme -> lowerUri.startsWith(scheme + ":"))
        .findFirst()
        .orElse("other");
  }

  private static com.google.genai.types.Part convertFilePartToGenAiPart(FilePart filePart) {
    FileContent fileContent = filePart.getFile();
    Map<String, Object> metadata = filePart.getMetadata();
    if (fileContent instanceof FileWithUri fileWithUri) {
      FileData.Builder fileData = FileData.builder().fileUri(fileWithUri.uri());
      if (fileWithUri.mimeType() != null) {
        fileData.mimeType(fileWithUri.mimeType());
      }
      com.google.genai.types.Part.Builder builder =
          com.google.genai.types.Part.builder().fileData(fileData.build());
      if (metadata != null && !metadata.isEmpty()) {
        builder.partMetadata(metadata);
      }
      return builder.build();
    }

    if (fileContent instanceof FileWithBytes fileWithBytes) {
      String bytesString = fileWithBytes.bytes();
      if (bytesString == null) {
        throw new GenAiFieldMissingException("FileWithBytes missing byte content");
      }
      byte[] decoded = Base64.getDecoder().decode(bytesString);
      com.google.genai.types.Part.Builder builder =
          com.google.genai.types.Part.builder()
              .inlineData(Blob.builder().data(decoded).mimeType(fileWithBytes.mimeType()).build());
      if (metadata != null && !metadata.isEmpty()) {
        builder.partMetadata(metadata);
      }
      return builder.build();
    }

    throw new IllegalArgumentException("Unsupported FilePart content: " + fileContent.getClass());
  }

  private static com.google.genai.types.Part convertDataPartToGenAiPart(DataPart dataPart) {
    Map<String, Object> data =
        Optional.ofNullable(dataPart.getData()).map(HashMap::new).orElseGet(HashMap::new);
    Map<String, Object> metadata =
        Optional.ofNullable(dataPart.getMetadata()).map(HashMap::new).orElseGet(HashMap::new);

    String metadataType = metadata.getOrDefault(A2AMetadataKey.TYPE.getType(), "").toString();

    if (metadataType.equals(A2ADataPartMetadataType.FUNCTION_CALL.getType())) {
      String functionName = String.valueOf(data.getOrDefault(NAME_KEY, ""));
      String functionId = String.valueOf(data.getOrDefault(ID_KEY, ""));
      Map<String, Object> args = coerceToMap(data.get(ARGS_KEY));
      com.google.genai.types.Part.Builder builder =
          com.google.genai.types.Part.builder()
              .functionCall(
                  FunctionCall.builder().name(functionName).id(functionId).args(args).build());
      return withSignatureAndMetadata(builder, metadata);
    }

    if (metadataType.equals(A2ADataPartMetadataType.FUNCTION_RESPONSE.getType())) {
      String functionName = String.valueOf(data.getOrDefault(NAME_KEY, ""));
      String functionId = String.valueOf(data.getOrDefault(ID_KEY, ""));
      Map<String, Object> response = coerceToMap(data.get(RESPONSE_KEY));
      com.google.genai.types.Part.Builder builder =
          com.google.genai.types.Part.builder()
              .functionResponse(
                  FunctionResponse.builder()
                      .name(functionName)
                      .id(functionId)
                      .response(response)
                      .build());
      return withSignatureAndMetadata(builder, metadata);
    }

    if (metadataType.equals(A2ADataPartMetadataType.EXECUTABLE_CODE.getType())) {
      String code = String.valueOf(data.getOrDefault(CODE_KEY, ""));
      String language =
          String.valueOf(
              data.getOrDefault(LANGUAGE_KEY, Language.Known.LANGUAGE_UNSPECIFIED.toString()));
      com.google.genai.types.Part.Builder builder =
          com.google.genai.types.Part.builder()
              .executableCode(
                  ExecutableCode.builder().code(code).language(new Language(language)).build());
      return withSignatureAndMetadata(builder, metadata);
    }

    if (metadataType.equals(A2ADataPartMetadataType.CODE_EXECUTION_RESULT.getType())) {
      String outcome =
          String.valueOf(data.getOrDefault(OUTCOME_KEY, Outcome.Known.OUTCOME_OK).toString());
      String output = String.valueOf(data.getOrDefault(OUTPUT_KEY, ""));
      com.google.genai.types.Part.Builder builder =
          com.google.genai.types.Part.builder()
              .codeExecutionResult(
                  CodeExecutionResult.builder()
                      .outcome(new Outcome(outcome))
                      .output(output)
                      .build());
      return withSignatureAndMetadata(builder, metadata);
    }

    if (metadataType.equals(A2ADataPartMetadataType.TOOL_CALL.getType())) {
      return withSignatureAndMetadata(
          Part.builder().toolCall(decodeData(data, ToolCall.class)), metadata);
    }

    if (metadataType.equals(A2ADataPartMetadataType.TOOL_RESPONSE.getType())) {
      return withSignatureAndMetadata(
          Part.builder().toolResponse(decodeData(data, ToolResponse.class)), metadata);
    }

    logIfUnlabelledControlPayload(data, metadataType);

    try {
      String json = objectMapper.writeValueAsString(dataPart);
      String wrappedJson = A2A_DATA_PART_START_TAG + json + A2A_DATA_PART_END_TAG;
      byte[] bytes = wrappedJson.getBytes(StandardCharsets.UTF_8);
      com.google.genai.types.Part.Builder builder =
          com.google.genai.types.Part.builder()
              .inlineData(
                  Blob.builder().data(bytes).mimeType(A2A_DATA_PART_TEXT_MIME_TYPE).build());
      if (!metadata.isEmpty()) {
        builder.partMetadata(metadata);
      }
      return builder.build();
    } catch (JsonProcessingException e) {
      // The exception can quote the payload, so only its type is kept.
      throw new IllegalArgumentException(
          "Failed to serialize DataPart payload (" + e.getClass().getSimpleName() + ")");
    }
  }

  /**
   * Builds a typed part after moving any valid thought signature from {@code metadata} onto the
   * part and attaching the remaining entries as part metadata.
   */
  private static Part withSignatureAndMetadata(Part.Builder builder, Map<String, Object> metadata) {
    removeThoughtSignature(metadata).ifPresent(builder::thoughtSignature);
    if (!metadata.isEmpty()) {
      builder.partMetadata(metadata);
    }
    return builder.build();
  }

  /**
   * Removes the base64 thought signature from {@code metadata} and decodes it, if it is valid. An
   * invalid one is dropped, so it is not sent on.
   */
  private static Optional<byte[]> removeThoughtSignature(Map<String, Object> metadata) {
    if (!(metadata.remove(THOUGHT_SIGNATURE_KEY) instanceof String encoded)) {
      return Optional.empty();
    }
    try {
      return Optional.of(Base64.getDecoder().decode(encoded));
    } catch (IllegalArgumentException e) {
      logger.warn("Ignoring a thought signature that is not valid base64");
      return Optional.empty();
    }
  }

  /**
   * Warns when a DataPart carries a payload shaped like a control part but no {@code adk_type}
   * label, so it is about to be carried through as generic data.
   *
   * <p>Conversion used to be inferred from this shape. A sender still relying on that - typically a
   * non-ADK peer - now silently gets an inline JSON blob instead of a function call or response, so
   * name the cause rather than leaving someone to bisect the converter.
   */
  private static void logIfUnlabelledControlPayload(Map<String, Object> data, String metadataType) {
    if (!metadataType.isEmpty() || !logger.isWarnEnabled()) {
      return;
    }
    String inferredType = null;
    if (data.containsKey(NAME_KEY) && data.containsKey(ARGS_KEY)) {
      inferredType = A2ADataPartMetadataType.FUNCTION_CALL.getType();
    } else if (data.containsKey(NAME_KEY) && data.containsKey(RESPONSE_KEY)) {
      inferredType = A2ADataPartMetadataType.FUNCTION_RESPONSE.getType();
    } else if (data.containsKey(CODE_KEY) && data.containsKey(LANGUAGE_KEY)) {
      inferredType = A2ADataPartMetadataType.EXECUTABLE_CODE.getType();
    } else if (data.containsKey(OUTCOME_KEY) && data.containsKey(OUTPUT_KEY)) {
      inferredType = A2ADataPartMetadataType.CODE_EXECUTION_RESULT.getType();
    }
    if (inferredType != null) {
      logger.warn(
          "A2A DataPart looks like a '{}' but carries no '{}' metadata; treating it as generic"
              + " data. Senders must label control parts explicitly.",
          inferredType,
          A2AMetadataKey.TYPE.getType());
    }
  }

  /**
   * Converts an A2A Message to a Google GenAI Content object under the default file URI policy; see
   * {@link #toGenaiPart}.
   *
   * @param message The A2A Message to convert.
   * @return The converted Google GenAI Content object.
   */
  public static Content messageToContent(Message message) {
    return messageToContent(message, DEFAULT_CONVERTER);
  }

  /** Converts an A2A Message to a Google GenAI Content object with {@code converter}. */
  public static Content messageToContent(Message message, A2APartConverter converter) {
    ImmutableList<com.google.genai.types.Part> parts = toGenaiParts(message.getParts(), converter);
    return Content.builder().role("user").parts(parts).build();
  }

  /**
   * Creates an A2A DataPart from a Google GenAI FunctionResponse.
   *
   * @return Optional containing the converted A2A Part, or empty if conversion fails.
   */
  private static DataPart createDataPartFromFunctionCall(
      FunctionCall functionCall, ImmutableMap.Builder<String, Object> metadata) {
    ImmutableMap.Builder<String, Object> data = ImmutableMap.builder();
    addValueIfPresent(data, NAME_KEY, functionCall.name());
    addValueIfPresent(data, ID_KEY, functionCall.id());
    addValueIfPresent(data, ARGS_KEY, functionCall.args());
    addValueIfPresent(data, WILL_CONTINUE_KEY, functionCall.willContinue());
    addValueIfPresent(data, PARTIAL_ARGS_KEY, functionCall.partialArgs());

    metadata.put(A2AMetadataKey.TYPE.getType(), A2ADataPartMetadataType.FUNCTION_CALL.getType());

    return new DataPart(data.buildOrThrow(), metadata.buildKeepingLast());
  }

  private static void addValueIfPresent(
      ImmutableMap.Builder<String, Object> data, String key, Optional<?> value) {
    value.ifPresent(v -> data.put(key, v));
  }

  /**
   * Creates an A2A DataPart from a Google GenAI FunctionResponse.
   *
   * @param functionResponse The GenAI FunctionResponse to convert.
   * @return The converted A2A Part.
   */
  private static DataPart createDataPartFromFunctionResponse(
      FunctionResponse functionResponse, ImmutableMap.Builder<String, Object> metadata) {
    ImmutableMap.Builder<String, Object> data = ImmutableMap.builder();
    addValueIfPresent(data, NAME_KEY, functionResponse.name());
    addValueIfPresent(data, ID_KEY, functionResponse.id());
    addValueIfPresent(data, RESPONSE_KEY, functionResponse.response());
    addValueIfPresent(data, WILL_CONTINUE_KEY, functionResponse.willContinue());
    addValueIfPresent(data, SCHEDULING_KEY, functionResponse.scheduling());
    addValueIfPresent(data, PARTS_KEY, functionResponse.parts());

    metadata.put(
        A2AMetadataKey.TYPE.getType(), A2ADataPartMetadataType.FUNCTION_RESPONSE.getType());

    return new DataPart(data.buildOrThrow(), metadata.buildKeepingLast());
  }

  /**
   * Creates an A2A DataPart of {@code type} holding {@code value}'s JSON fields, as ADK Python
   * sends a server-side tool call or response.
   */
  private static DataPart createTypedDataPart(
      JsonSerializable value,
      A2ADataPartMetadataType type,
      ImmutableMap.Builder<String, Object> metadata) {
    Map<String, Object> data;
    try {
      data = JsonSerializable.objectMapper().convertValue(value, new TypeReference<>() {});
    } catch (RuntimeException e) {
      // The exception can quote the payload, so only its type is kept.
      throw new IllegalArgumentException(
          "Failed to serialize "
              + type.getType()
              + " payload ("
              + e.getClass().getSimpleName()
              + ")");
    }
    // A part read from a peer already carries this key in its part metadata.
    metadata.put(A2AMetadataKey.TYPE.getType(), type.getType());
    return new DataPart(data, metadata.buildKeepingLast());
  }

  /**
   * Reads a GenAI type from a DataPart's fields. A snake_case {@code tool_type} is read as {@code
   * toolType}, as ADK Python and Kotlin accept both.
   */
  private static <T extends JsonSerializable> T decodeData(
      Map<String, Object> data, Class<T> type) {
    if (!data.containsKey("toolType") && data.containsKey("tool_type")) {
      data.put("toolType", data.get("tool_type"));
    }
    try {
      return JsonSerializable.objectMapper().convertValue(data, type);
    } catch (RuntimeException e) {
      // The exception can quote the payload, so only its type is kept.
      throw new IllegalArgumentException(
          "Failed to parse DataPart payload as "
              + type.getSimpleName()
              + " ("
              + e.getClass().getSimpleName()
              + ")");
    }
  }

  /**
   * Creates an A2A DataPart from a Google GenAI CodeExecutionResult.
   *
   * @param codeExecutionResult The GenAI CodeExecutionResult to convert.
   * @return The converted A2A Part.
   */
  private static DataPart createDataPartFromCodeExecutionResult(
      CodeExecutionResult codeExecutionResult, ImmutableMap.Builder<String, Object> metadata) {
    ImmutableMap.Builder<String, Object> data = ImmutableMap.builder();
    data.put(
        OUTCOME_KEY,
        codeExecutionResult
            .outcome()
            .map(Outcome::toString)
            .orElse(new Outcome(Outcome.Known.OUTCOME_UNSPECIFIED).toString()));
    addValueIfPresent(data, OUTPUT_KEY, codeExecutionResult.output());

    metadata.put(
        A2AMetadataKey.TYPE.getType(), A2ADataPartMetadataType.CODE_EXECUTION_RESULT.getType());

    return new DataPart(data.buildOrThrow(), metadata.buildKeepingLast());
  }

  /**
   * Creates an A2A DataPart from a Google GenAI ExecutableCode.
   *
   * @param executableCode The GenAI ExecutableCode to convert.
   * @return The converted A2A Part.
   */
  private static DataPart createDataPartFromExecutableCode(
      ExecutableCode executableCode, ImmutableMap.Builder<String, Object> metadata) {
    ImmutableMap.Builder<String, Object> data = ImmutableMap.builder();
    data.put(
        LANGUAGE_KEY,
        executableCode
            .language()
            .map(Language::toString)
            .orElse(Language.Known.LANGUAGE_UNSPECIFIED.toString()));
    addValueIfPresent(data, CODE_KEY, executableCode.code());

    metadata.put(A2AMetadataKey.TYPE.getType(), A2ADataPartMetadataType.EXECUTABLE_CODE.getType());

    return new DataPart(data.buildOrThrow(), metadata.buildKeepingLast());
  }

  /**
   * {@return true if the given Blob contains inlineData that represents a serialized A2A DataPart,
   * false otherwise}
   *
   * <p>A DataPart in inlineData is expected to have a "text/plain" MIME type and the content
   * wrapped in {@link #A2A_DATA_PART_START_TAG} and {@link #A2A_DATA_PART_END_TAG}.
   *
   * @param blob The Blob to check.
   */
  private static boolean isDataPartInlineData(Blob blob) {
    String mimeType = blob.mimeType().orElse("");
    if (!mimeType.equals(A2A_DATA_PART_TEXT_MIME_TYPE)) {
      return false;
    }
    byte[] data = blob.data().orElse(null);
    if (data == null) {
      return false;
    }
    String str = new String(data, StandardCharsets.UTF_8);
    return str.startsWith(A2A_DATA_PART_START_TAG) && str.endsWith(A2A_DATA_PART_END_TAG);
  }

  private static DataPart inlineDataToA2ADataPart(
      Blob blob, ImmutableMap<String, Object> metadata) {
    byte[] data = blob.data().orElse(null);
    if (data == null) {
      throw new IllegalArgumentException("Blob data cannot be null");
    }
    String str = new String(data, StandardCharsets.UTF_8);
    String jsonContent =
        str.substring(
            A2A_DATA_PART_START_TAG.length(), str.length() - A2A_DATA_PART_END_TAG.length());
    try {
      DataPart deserialized = objectMapper.readValue(jsonContent, DataPart.class);

      ImmutableMap.Builder<String, Object> mergedMetadata = ImmutableMap.builder();
      if (deserialized.getMetadata() != null) {
        mergedMetadata.putAll(deserialized.getMetadata());
      }
      mergedMetadata.putAll(metadata);

      return new DataPart(deserialized.getData(), mergedMetadata.buildKeepingLast());
    } catch (Exception e) {
      // The exception can quote the payload, so only its type is kept.
      throw new IllegalArgumentException(
          "Failed to parse DataPart payload from inlineData ("
              + e.getClass().getSimpleName()
              + ")");
    }
  }

  private PartConverter() {}

  /** Convert a GenAI part into the A2A JSON representation. */
  public static io.a2a.spec.Part<?> fromGenaiPart(Part part, boolean isPartial) {
    if (part == null) {
      throw new GenAiFieldMissingException("GenAI part cannot be null");
    }
    ImmutableMap.Builder<String, Object> metadata = ImmutableMap.builder();
    // Copied first, so the keys this converter puts win over a peer's copied ones.
    part.partMetadata().ifPresent(metadata::putAll);
    if (isPartial) {
      metadata.put(A2AMetadataKey.PARTIAL.getType(), true);
    }

    if (part.text().isPresent()) {
      addValueIfPresent(metadata, "thought", part.thought());
      return new TextPart(part.text().get(), metadata.buildKeepingLast());
    }

    if (part.inlineData().isPresent() && isDataPartInlineData(part.inlineData().get())) {
      return inlineDataToA2ADataPart(part.inlineData().get(), metadata.buildKeepingLast());
    }

    if (part.fileData().isPresent() || part.inlineData().isPresent()) {
      return filePartToA2A(part, metadata);
    }

    // A typed data part carries the part's thought signature, as in ADK Python and Kotlin.
    part.thoughtSignature()
        .ifPresent(signature ->
            metadata.put(THOUGHT_SIGNATURE_KEY, Base64.getEncoder().encodeToString(signature)));
    if (part.functionCall().isPresent()) {
      return createDataPartFromFunctionCall(part.functionCall().get(), metadata);
    }
    if (part.functionResponse().isPresent()) {
      return createDataPartFromFunctionResponse(part.functionResponse().get(), metadata);
    }
    if (part.codeExecutionResult().isPresent()) {
      return createDataPartFromCodeExecutionResult(part.codeExecutionResult().get(), metadata);
    }
    if (part.executableCode().isPresent()) {
      return createDataPartFromExecutableCode(part.executableCode().get(), metadata);
    }
    if (part.toolCall().isPresent()) {
      return createTypedDataPart(
          part.toolCall().get(), A2ADataPartMetadataType.TOOL_CALL, metadata);
    }
    if (part.toolResponse().isPresent()) {
      return createTypedDataPart(
          part.toolResponse().get(), A2ADataPartMetadataType.TOOL_RESPONSE, metadata);
    }

    throw new IllegalArgumentException("Unsupported GenAI part type");
  }

  private static FilePart filePartToA2A(Part part, ImmutableMap.Builder<String, Object> metadata) {
    if (part.fileData().isPresent()) {
      FileData fileData = part.fileData().get();
      String uri = fileData.fileUri().orElse(null);
      String mime = fileData.mimeType().orElse(null);
      String name = fileData.displayName().orElse(null);
      return new FilePart(new FileWithUri(mime, name, uri), metadata.buildKeepingLast());
    }
    Blob blob = part.inlineData().get();
    byte[] bytes = blob.data().orElse(null);
    String encoded = bytes != null ? Base64.getEncoder().encodeToString(bytes) : null;
    addValueIfPresent(metadata, "video_metadata", part.videoMetadata());
    return new FilePart(
        new FileWithBytes(blob.mimeType().orElse(null), blob.displayName().orElse(null), encoded),
        metadata.buildKeepingLast());
  }

  /**
   * Converts a remote call part to a user part.
   *
   * <p>Events are rephrased as if a user was telling what happened in the session up to the point.
   * E.g.
   *
   * <pre>{@code
   * For context:
   * User said: Now help me with Z
   * Agent A said: Agent B can help you with it!
   * Agent B said: Agent C might know better.*
   * }</pre>
   *
   * @param author The author of the part.
   * @param part The part to convert.
   * @return The converted part.
   */
  public static Part remoteCallAsUserPart(String author, Part part) {
    if (part.text().isPresent()) {
      String partText = String.format("[%s] said: %s", author, part.text().get());
      return Part.builder().text(partText).build();
    } else if (part.functionCall().isPresent()) {
      FunctionCall functionCall = part.functionCall().get();
      String partText =
          String.format(
              "[%s] called tool %s with parameters: %s",
              author,
              functionCall.name().orElse("<unknown>"),
              functionCall.args().orElse(ImmutableMap.of()));
      return Part.builder().text(partText).build();
    } else if (part.functionResponse().isPresent()) {
      FunctionResponse functionResponse = part.functionResponse().get();
      String partText =
          String.format(
              "[%s] %s tool returned result: %s",
              author,
              functionResponse.name().orElse("<unknown>"),
              functionResponse.response().orElse(ImmutableMap.of()));
      return Part.builder().text(partText).build();
    } else {
      return part;
    }
  }

  @SuppressWarnings("unchecked") // safe conversion from objectMapper.readValue
  private static Map<String, Object> coerceToMap(Object value) {
    if (value == null) {
      return new HashMap<>();
    }
    if (value instanceof Optional<?> optional) {
      return coerceToMap(optional.orElse(null));
    }
    if (value instanceof Map<?, ?> map) {
      Map<String, Object> result = new HashMap<>();
      map.forEach((k, v) -> result.put(String.valueOf(k), v));
      return result;
    }
    if (value instanceof String str) {
      if (str.isEmpty()) {
        return new HashMap<>();
      }
      try {
        return objectMapper.readValue(str, Map.class);
      } catch (JsonProcessingException e) {
        // The parser's message quotes the peer's text, so only the exception's type is logged.
        logger.warn("Failed to parse map from string payload ({})", e.getClass().getSimpleName());
        Map<String, Object> fallback = new HashMap<>();
        fallback.put("value", str);
        return fallback;
      }
    }
    Map<String, Object> wrapper = new HashMap<>();
    wrapper.put("value", value);
    return wrapper;
  }
}
