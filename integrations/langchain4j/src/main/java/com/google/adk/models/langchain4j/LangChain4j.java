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
package com.google.adk.models.langchain4j;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.auto.value.AutoValue;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionCallingConfigMode;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.ToolConfig;
import com.google.genai.types.Type;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.data.video.Video;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import io.reactivex.rxjava3.core.BackpressureStrategy;
import io.reactivex.rxjava3.core.Flowable;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@AutoValue
public abstract class LangChain4j extends BaseLlm {

  private static final Logger logger = LoggerFactory.getLogger(LangChain4j.class);
  // Reference and composition keywords that genai's Schema cannot carry.
  private static final Set<String> UNSUPPORTED_SCHEMA_KEYWORDS = Set.of("$ref", "oneOf", "allOf");
  private static final TypeReference<Map<String, Object>> MAP_TYPE_REFERENCE =
      new TypeReference<>() {};

  LangChain4j() {
    super("");
  }

  @Nullable
  public abstract ChatModel chatModel();

  @Nullable
  public abstract StreamingChatModel streamingChatModel();

  public abstract ObjectMapper objectMapper();

  @Nullable
  public abstract String modelName();

  @Nullable
  public abstract TokenCountEstimator tokenCountEstimator();

  @Override
  public String model() {
    return modelName();
  }

  public static Builder builder() {
    return new AutoValue_LangChain4j.Builder().objectMapper(new ObjectMapper());
  }

  @AutoValue.Builder
  public abstract static class Builder {
    public abstract Builder chatModel(ChatModel chatModel);

    public abstract Builder streamingChatModel(StreamingChatModel streamingChatModel);

    public abstract Builder tokenCountEstimator(TokenCountEstimator tokenCountEstimator);

    public abstract Builder objectMapper(ObjectMapper objectMapper);

    public abstract Builder modelName(String modelName);

    abstract @Nullable ChatModel chatModel();

    abstract @Nullable StreamingChatModel streamingChatModel();

    abstract @Nullable String modelName();

    abstract LangChain4j autoBuild();

    public LangChain4j build() {
      if (modelName() == null) {
        String name = chatModel() == null ? null : nameOf(chatModel().defaultRequestParameters());
        if (name == null && streamingChatModel() != null) {
          name = nameOf(streamingChatModel().defaultRequestParameters());
        }
        if (name == null) {
          throw new IllegalStateException(
              "Set modelName(), or use a ChatModel or StreamingChatModel whose"
                  + " defaultRequestParameters() declare a model name");
        }
        modelName(name);
      }
      return autoBuild();
    }

    private static @Nullable String nameOf(@Nullable ChatRequestParameters parameters) {
      return parameters == null ? null : parameters.modelName();
    }
  }

  public LangChain4j(ChatModel chatModel) {
    this(chatModel, null, null, chatModel.defaultRequestParameters().modelName(), null);
  }

  public LangChain4j(ChatModel chatModel, String modelName) {
    this(chatModel, null, null, modelName, null);
  }

  public LangChain4j(StreamingChatModel streamingChatModel) {
    this(
        null,
        streamingChatModel,
        null,
        streamingChatModel.defaultRequestParameters().modelName(),
        null);
  }

  public LangChain4j(StreamingChatModel streamingChatModel, String modelName) {
    this(null, streamingChatModel, null, modelName, null);
  }

  public LangChain4j(ChatModel chatModel, StreamingChatModel streamingChatModel, String modelName) {
    this(chatModel, streamingChatModel, null, modelName, null);
  }

  private LangChain4j(
      ChatModel chatModel,
      StreamingChatModel streamingChatModel,
      ObjectMapper objectMapper,
      String modelName,
      TokenCountEstimator tokenCountEstimator) {
    this();
    LangChain4j.builder()
        .chatModel(chatModel)
        .streamingChatModel(streamingChatModel)
        .objectMapper(objectMapper)
        .modelName(modelName)
        .tokenCountEstimator(tokenCountEstimator)
        .build();
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    if (stream) {
      if (this.streamingChatModel() == null) {
        return Flowable.error(new IllegalStateException("StreamingChatModel is not configured"));
      }

      ChatRequest chatRequest = toChatRequest(llmRequest);

      return Flowable.create(
          emitter -> {
            streamingChatModel()
                .chat(
                    chatRequest,
                    new StreamingChatResponseHandler() {
                      @Override
                      public void onPartialResponse(String s) {
                        if (s == null || s.isEmpty()) {
                          return;
                        }
                        emitter.onNext(
                            LlmResponse.builder()
                                .content(
                                    Content.builder().role("model").parts(Part.fromText(s)).build())
                                .partial(true)
                                .build());
                      }

                      @Override
                      public void onCompleteResponse(ChatResponse chatResponse) {
                        // Ends every turn, even an empty one, or the flow calls the model again.
                        LlmResponse.Builder response;
                        try {
                          AiMessage aiMessage = chatResponse.aiMessage();
                          // A streamed turn with no calls and an empty text has no parts.
                          List<Part> parts =
                              aiMessage.hasToolExecutionRequests()
                                      || (aiMessage.text() != null && !aiMessage.text().isEmpty())
                                  ? toParts(aiMessage)
                                  : List.of();
                          response =
                              LlmResponse.builder()
                                  .content(Content.builder().role("model").parts(parts).build());
                          setFinishReason(response, chatResponse);
                          usageMetadata(chatResponse, chatRequest)
                              .ifPresent(response::usageMetadata);
                        } catch (RuntimeException e) {
                          // LangChain4j drops a handler's exception, so the run would hang.
                          emitter.onError(e);
                          return;
                        }
                        emitter.onNext(response.build());
                        emitter.onComplete();
                      }

                      @Override
                      public void onError(Throwable throwable) {
                        emitter.onError(throwable);
                      }
                    });
          },
          BackpressureStrategy.BUFFER);
    } else {
      if (this.chatModel() == null) {
        return Flowable.error(new IllegalStateException("ChatModel is not configured"));
      }

      ChatRequest chatRequest = toChatRequest(llmRequest);
      ChatResponse chatResponse = chatModel().chat(chatRequest);
      LlmResponse llmResponse = toLlmResponse(chatResponse, chatRequest);

      return Flowable.just(llmResponse);
    }
  }

  private ChatRequest toChatRequest(LlmRequest llmRequest) {
    ChatRequest.Builder requestBuilder = ChatRequest.builder();

    List<ToolSpecification> toolSpecifications = toToolSpecifications(llmRequest);
    requestBuilder.toolSpecifications(toolSpecifications);

    if (llmRequest.config().isPresent()) {
      GenerateContentConfig generateContentConfig = llmRequest.config().get();

      generateContentConfig
          .temperature()
          .ifPresent(temp -> requestBuilder.temperature(temp.doubleValue()));
      generateContentConfig.topP().ifPresent(topP -> requestBuilder.topP(topP.doubleValue()));
      generateContentConfig.topK().ifPresent(topK -> requestBuilder.topK(topK.intValue()));
      generateContentConfig.maxOutputTokens().ifPresent(requestBuilder::maxOutputTokens);
      generateContentConfig.stopSequences().ifPresent(requestBuilder::stopSequences);
      generateContentConfig
          .frequencyPenalty()
          .ifPresent(freqPenalty -> requestBuilder.frequencyPenalty(freqPenalty.doubleValue()));
      generateContentConfig
          .presencePenalty()
          .ifPresent(presPenalty -> requestBuilder.presencePenalty(presPenalty.doubleValue()));

      if (generateContentConfig.toolConfig().isPresent()) {
        ToolConfig toolConfig = generateContentConfig.toolConfig().get();
        toolConfig
            .functionCallingConfig()
            .ifPresent(
                functionCallingConfig -> {
                  functionCallingConfig
                      .mode()
                      .ifPresent(
                          functionMode -> {
                            if (FunctionCallingConfigMode.Known.AUTO.equals(
                                functionMode.knownEnum())) {
                              requestBuilder.toolChoice(ToolChoice.AUTO);
                            } else if (FunctionCallingConfigMode.Known.ANY.equals(
                                functionMode.knownEnum())) {
                              // TODO check if it's the correct
                              // mapping
                              requestBuilder.toolChoice(ToolChoice.REQUIRED);
                              functionCallingConfig
                                  .allowedFunctionNames()
                                  .ifPresent(
                                      allowedFunctionNames -> {
                                        requestBuilder.toolSpecifications(
                                            toolSpecifications.stream()
                                                .filter(
                                                    toolSpecification ->
                                                        allowedFunctionNames.contains(
                                                            toolSpecification.name()))
                                                .toList());
                                      });
                            } else if (FunctionCallingConfigMode.Known.NONE.equals(
                                functionMode.knownEnum())) {
                              requestBuilder.toolSpecifications(List.of());
                            }
                          });
                });
        toolConfig
            .retrievalConfig()
            .ifPresent(
                retrievalConfig -> {
                  // TODO? It exposes Latitude / Longitude, what to do with this?
                });
      }
    }

    return requestBuilder.messages(toMessages(llmRequest)).build();
  }

  private List<ChatMessage> toMessages(LlmRequest llmRequest) {
    List<ChatMessage> messages =
        new ArrayList<>(
            llmRequest.getSystemInstructions().stream().map(SystemMessage::from).toList());
    llmRequest.contents().forEach(content -> messages.addAll(toChatMessage(content)));
    return messages;
  }

  private List<ChatMessage> toChatMessage(Content content) {
    String role = content.role().orElseThrow().toLowerCase();
    return switch (role) {
      case "user" -> toUserOrToolResultMessage(content);
      case "model", "assistant" -> List.of(toAiMessage(content));
      default -> throw new IllegalStateException("Unexpected role: " + role);
    };
  }

  private List<ChatMessage> toUserOrToolResultMessage(Content content) {
    List<ToolExecutionResultMessage> toolExecutionResultMessages = new ArrayList<>();
    List<ToolExecutionRequest> toolExecutionRequests = new ArrayList<>();

    List<dev.langchain4j.data.message.Content> lc4jContents = new ArrayList<>();

    for (Part part : content.parts().orElse(List.of())) {
      if (part.text().isPresent()) {
        lc4jContents.add(TextContent.from(part.text().get()));
      } else if (part.functionResponse().isPresent()) {
        FunctionResponse functionResponse = part.functionResponse().get();
        toolExecutionResultMessages.add(
            ToolExecutionResultMessage.from(
                functionResponse.id().orElseThrow(),
                functionResponse.name().orElseThrow(),
                toJson(functionResponse.response().orElseThrow())));
      } else if (part.functionCall().isPresent()) {
        FunctionCall functionCall = part.functionCall().get();
        toolExecutionRequests.add(
            ToolExecutionRequest.builder()
                .id(functionCall.id().orElseThrow())
                .name(functionCall.name().orElseThrow())
                .arguments(toJson(functionCall.args().orElse(Map.of())))
                .build());
      } else if (part.inlineData().isPresent()) {
        Blob blob = part.inlineData().get();

        if (blob.mimeType().isEmpty() || blob.data().isEmpty()) {
          throw new IllegalArgumentException("Mime type and data required");
        }

        byte[] bytes = blob.data().get();
        String mimeType = blob.mimeType().get();

        Base64.Encoder encoder = Base64.getEncoder();

        dev.langchain4j.data.message.Content lc4jContent = null;

        if (mimeType.startsWith("audio/")) {
          lc4jContent =
              AudioContent.from(
                  Audio.builder()
                      .base64Data(encoder.encodeToString(bytes))
                      .mimeType(mimeType)
                      .build());
        } else if (mimeType.startsWith("video/")) {
          lc4jContent =
              VideoContent.from(
                  Video.builder()
                      .base64Data(encoder.encodeToString(bytes))
                      .mimeType(mimeType)
                      .build());
        } else if (mimeType.startsWith("image/")) {
          lc4jContent =
              ImageContent.from(
                  Image.builder()
                      .base64Data(encoder.encodeToString(bytes))
                      .mimeType(mimeType)
                      .build());
        } else if (mimeType.startsWith("application/pdf")) {
          lc4jContent =
              PdfFileContent.from(
                  PdfFile.builder()
                      .base64Data(encoder.encodeToString(bytes))
                      .mimeType(mimeType)
                      .build());
        } else if (mimeType.startsWith("text/")
            || mimeType.startsWith("application/json")
            || mimeType.contains("+json")
            || mimeType.contains("+xml")) {
          // TODO are there missing text based mime types?
          // TODO should we assume UTF_8?
          lc4jContent = TextContent.from(new String(bytes, extractCharset(mimeType)));
        }

        if (lc4jContent != null) {
          lc4jContents.add(lc4jContent);
        } else {
          throw new IllegalArgumentException("Unknown or unhandled mime type: " + mimeType);
        }
      } else {
        throw new IllegalStateException(
            "Text, media or functionCall is expected, but was: " + part);
      }
    }

    if (!toolExecutionResultMessages.isEmpty()) {
      return new ArrayList<ChatMessage>(toolExecutionResultMessages);
    } else if (!toolExecutionRequests.isEmpty()) {
      return toolExecutionRequests.stream()
          .map(AiMessage::aiMessage)
          .map(msg -> (ChatMessage) msg)
          .toList();
    } else {
      return List.of(UserMessage.from(lc4jContents));
    }
  }

  private Charset extractCharset(String mimeType) {
    String charSetString = "charset=";
    if (mimeType == null || !mimeType.toLowerCase().contains(charSetString)) {
      return java.nio.charset.StandardCharsets.UTF_8;
    }
    try {
      String[] parts = mimeType.toLowerCase().split(charSetString);
      String charsetName = parts[1].split(";")[0].trim().replace("\"", "").replace("'", "");
      return java.nio.charset.Charset.forName(charsetName);
    } catch (IllegalArgumentException e) {
      logger.warn(
          "Invalid charset extracted from mimeType: '{}'. Falling back to UTF-8.", mimeType);
      return java.nio.charset.StandardCharsets.UTF_8;
    }
  }

  private AiMessage toAiMessage(Content content) {
    List<String> texts = new ArrayList<>();
    List<ToolExecutionRequest> toolExecutionRequests = new ArrayList<>();

    content
        .parts()
        .orElse(List.of())
        .forEach(
            part -> {
              if (part.text().isPresent()) {
                texts.add(part.text().get());
              } else if (part.functionCall().isPresent()) {
                FunctionCall functionCall = part.functionCall().get();
                ToolExecutionRequest toolExecutionRequest =
                    ToolExecutionRequest.builder()
                        .id(functionCall.id().orElseThrow())
                        .name(functionCall.name().orElseThrow())
                        .arguments(toJson(functionCall.args().orElseThrow()))
                        .build();
                toolExecutionRequests.add(toolExecutionRequest);
              } else {
                throw new IllegalStateException(
                    "Either text or functionCall is expected, but was: " + part);
              }
            });

    return AiMessage.builder()
        .text(String.join("\n", texts))
        .toolExecutionRequests(toolExecutionRequests)
        .build();
  }

  private String toJson(Object object) {
    try {
      return objectMapper().writeValueAsString(object);
    } catch (JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }

  private List<ToolSpecification> toToolSpecifications(LlmRequest llmRequest) {
    List<ToolSpecification> toolSpecifications = new ArrayList<>();

    llmRequest
        .tools()
        .values()
        .forEach(baseTool -> {
          if (baseTool.declaration().isPresent()) {
            FunctionDeclaration functionDeclaration = baseTool.declaration().get();
            Schema schema = null;
            if (functionDeclaration.parametersJsonSchema().isPresent()) {
              Object jsonSchemaObj = functionDeclaration.parametersJsonSchema().get();
              rejectUnsupportedKeywords(
                  baseTool.name(),
                  JsonBaseModel.getMapper().convertValue(jsonSchemaObj, Object.class));
              try {
                if (jsonSchemaObj instanceof Schema) {
                  schema = (Schema) jsonSchemaObj;
                } else {
                  schema = JsonBaseModel.getMapper().convertValue(jsonSchemaObj, Schema.class);
                }
              } catch (Exception e) {
                throw new IllegalStateException(
                    "Failed to convert parametersJsonSchema to Schema: " + e.getMessage(), e);
              }
            } else if (functionDeclaration.parameters().isPresent()) {
              schema = functionDeclaration.parameters().get();
            }

            if (schema != null) {
              ToolSpecification toolSpecification =
                  ToolSpecification.builder()
                      .name(baseTool.name())
                      .description(baseTool.description())
                      .parameters(toParameters(schema))
                      .build();
              toolSpecifications.add(toolSpecification);
            } else {
              throw new IllegalStateException("Tool lacking parameters: " + baseTool);
            }
          } else {
            throw new IllegalStateException("Tool lacking declaration: " + baseTool);
          }
        });

    return toolSpecifications;
  }

  private JsonObjectSchema toParameters(Schema schema) {
    // An untyped root with anyOf or items describes something other than an object.
    if (schema.type().isEmpty()
        && !declaresKeys(schema)
        && (!schema.anyOf().orElse(List.of()).isEmpty() || schema.items().isPresent())) {
      throw new UnsupportedOperationException(
          "LangChain4jLlm does not support an untyped root schema with anyOf or items");
    }
    // Any other untyped root describes an object.
    if (schema.type().map(t -> t.knownEnum() == Type.Known.OBJECT).orElse(true)) {
      return JsonObjectSchema.builder()
          .description(schema.description().orElse(null))
          .addProperties(toProperties(schema))
          .required(schema.required().orElse(List.of()))
          .build();
    } else {
      throw new UnsupportedOperationException(
          "LangChain4jLlm does not support schema of type: " + schema.type());
    }
  }

  private Map<String, JsonSchemaElement> toProperties(Schema schema) {
    Map<String, Schema> properties = schema.properties().orElse(Map.of());
    Map<String, JsonSchemaElement> result = new HashMap<>();
    properties.forEach((k, v) -> result.put(k, toJsonSchemaElement(v)));
    return result;
  }

  private JsonSchemaElement toJsonSchemaElement(@Nullable Schema schema) {
    if (schema == null) {
      return anyValue(null);
    }
    @Nullable String description = schema.description().orElse(null);
    // Untyped: keys make an object and items an array, as in SchemaUtils; else anyOf decides.
    if (schema.type().isEmpty() && !declaresKeys(schema)) {
      if (!schema.anyOf().orElse(List.of()).isEmpty()) {
        return toAnyOf(schema);
      }
      if (schema.items().isEmpty()) {
        return anyValue(description);
      }
    }
    Type.Known type =
        schema
            .type()
            .map(Type::knownEnum)
            .orElse(declaresKeys(schema) ? Type.Known.OBJECT : Type.Known.ARRAY);
    return switch (type) {
      case STRING -> JsonStringSchema.builder().description(description).build();
      case NUMBER -> JsonNumberSchema.builder().description(description).build();
      case INTEGER -> JsonIntegerSchema.builder().description(description).build();
      case BOOLEAN -> JsonBooleanSchema.builder().description(description).build();
      case ARRAY ->
          JsonArraySchema.builder()
              .description(description)
              .items(schema.items().map(this::toJsonSchemaElement).orElseGet(() -> anyValue(null)))
              .build();
      case OBJECT -> toParameters(schema);
      default ->
          throw new UnsupportedFeatureException(
              "LangChain4jLlm does not support schema of type: " + type);
    };
  }

  /** Returns whether an untyped {@code schema} names keys, which makes it an object. */
  private static boolean declaresKeys(Schema schema) {
    return schema.properties().isPresent() || schema.required().isPresent();
  }

  /**
   * Throws if an untyped schema in {@code jsonSchema} uses a keyword that genai's {@link Schema}
   * drops, which would send the model "any value" instead of the contract the tool declares.
   */
  private static void rejectUnsupportedKeywords(String toolName, @Nullable Object jsonSchema) {
    if (!(jsonSchema instanceof Map<?, ?> schema)) {
      return;
    }
    if (!schema.containsKey("type")) {
      for (String keyword : UNSUPPORTED_SCHEMA_KEYWORDS) {
        if (schema.containsKey(keyword)) {
          throw new UnsupportedOperationException(
              "LangChain4jLlm does not support "
                  + keyword
                  + " in the parameters of tool "
                  + toolName);
        }
      }
    }
    if (schema.get("properties") instanceof Map<?, ?> properties) {
      properties.values().forEach(property -> rejectUnsupportedKeywords(toolName, property));
    }
    rejectUnsupportedKeywords(toolName, schema.get("items"));
    if (schema.get("anyOf") instanceof List<?> branches) {
      branches.forEach(branch -> rejectUnsupportedKeywords(toolName, branch));
    }
  }

  /**
   * Maps the anyOf branches of {@code schema} without NULL branches, so an optional parameter goes
   * out as its non-null type. A single remaining branch is returned as itself.
   */
  private JsonSchemaElement toAnyOf(Schema schema) {
    @Nullable String description = schema.description().orElse(null);
    List<Schema> branches = new ArrayList<>();
    for (Schema branch : schema.anyOf().get()) {
      if (branch.type().map(t -> t.knownEnum() != Type.Known.NULL).orElse(true)) {
        branches.add(branch);
      }
    }
    if (branches.isEmpty()) {
      return anyValue(description);
    }
    if (branches.size() == 1) {
      Schema only = branches.get(0);
      if (description != null && only.description().isEmpty()) {
        only = only.toBuilder().description(description).build();
      }
      return toJsonSchemaElement(only);
    }
    List<JsonSchemaElement> elements = new ArrayList<>();
    for (Schema branch : branches) {
      elements.add(toJsonSchemaElement(branch));
    }
    return JsonAnyOfSchema.builder().description(description).anyOf(elements).build();
  }

  /**
   * Returns an element that accepts a string, number, boolean, object, or an array of those, for a
   * schema without a type. Not a {@code JsonRawSchema}, which the Gemini provider rejects. The
   * array branch has items, which Gemini requires.
   */
  private static JsonSchemaElement anyValue(@Nullable String description) {
    List<JsonSchemaElement> nonArrays =
        List.of(
            new JsonStringSchema(),
            new JsonNumberSchema(),
            new JsonBooleanSchema(),
            JsonObjectSchema.builder().build());
    List<JsonSchemaElement> anyOf = new ArrayList<>(nonArrays);
    anyOf.add(
        JsonArraySchema.builder()
            .items(JsonAnyOfSchema.builder().anyOf(nonArrays).build())
            .build());
    return JsonAnyOfSchema.builder().description(description).anyOf(anyOf).build();
  }

  private LlmResponse toLlmResponse(ChatResponse chatResponse, ChatRequest chatRequest) {
    Content content =
        Content.builder().role("model").parts(toParts(chatResponse.aiMessage())).build();

    LlmResponse.Builder builder = LlmResponse.builder().content(content);
    setFinishReason(builder, chatResponse);
    usageMetadata(chatResponse, chatRequest).ifPresent(builder::usageMetadata);
    return builder.build();
  }

  /**
   * Copies the finish reason of {@code chatResponse}, if it has one. A reason other than STOP is
   * also an error, as for the Gemini and Spring AI models.
   */
  private static void setFinishReason(LlmResponse.Builder builder, ChatResponse chatResponse) {
    if (chatResponse.finishReason() == null) {
      return;
    }
    FinishReason.Known reason =
        switch (chatResponse.finishReason()) {
          case STOP, TOOL_EXECUTION -> FinishReason.Known.STOP;
          case LENGTH -> FinishReason.Known.MAX_TOKENS;
          case CONTENT_FILTER -> FinishReason.Known.SAFETY;
          default -> FinishReason.Known.OTHER;
        };
    FinishReason finishReason = new FinishReason(reason);
    builder.finishReason(finishReason);
    if (reason != FinishReason.Known.STOP) {
      builder
          .errorCode(finishReason)
          .errorMessage(
              reason == FinishReason.Known.MAX_TOKENS
                  ? "Maximum tokens reached"
                  : "Finished with " + finishReason);
    }
  }

  /** Returns the usage of {@code chatResponse}, estimated when a token count estimator is set. */
  private Optional<GenerateContentResponseUsageMetadata> usageMetadata(
      ChatResponse chatResponse, ChatRequest chatRequest) {
    if (tokenCountEstimator() != null) {
      try {
        int estimatedInput =
            tokenCountEstimator().estimateTokenCountInMessages(chatRequest.messages());
        // A turn with only calls has no text.
        int estimatedOutput =
            tokenCountEstimator()
                .estimateTokenCountInText(
                    Objects.requireNonNullElse(chatResponse.aiMessage().text(), ""));
        int estimatedTotal = estimatedInput + estimatedOutput;
        return Optional.of(
            GenerateContentResponseUsageMetadata.builder()
                .promptTokenCount(estimatedInput)
                .candidatesTokenCount(estimatedOutput)
                .totalTokenCount(estimatedTotal)
                .build());
      } catch (RuntimeException e) {
        // The exception's message can quote the conversation, so only its type is logged.
        logger.warn("Could not estimate token usage: {}", e.getClass().getSimpleName());
      }
    }
    TokenUsage tokenUsage = chatResponse.tokenUsage();
    if (tokenUsage != null) {
      return Optional.of(
          GenerateContentResponseUsageMetadata.builder()
              .promptTokenCount(tokenUsage.inputTokenCount())
              .candidatesTokenCount(tokenUsage.outputTokenCount())
              .totalTokenCount(tokenUsage.totalTokenCount())
              .build());
    }
    return Optional.empty();
  }

  private List<Part> toParts(AiMessage aiMessage) {
    if (aiMessage.hasToolExecutionRequests()) {
      List<Part> parts = new ArrayList<>();
      String text = aiMessage.text();
      if (text != null && !text.isEmpty()) {
        parts.add(Part.fromText(text));
      }
      aiMessage
          .toolExecutionRequests()
          .forEach(
              toolExecutionRequest -> {
                FunctionCall functionCall =
                    FunctionCall.builder()
                        .id(
                            toolExecutionRequest.id() != null
                                ? toolExecutionRequest.id()
                                : UUID.randomUUID().toString())
                        .name(toolExecutionRequest.name())
                        .args(toArgs(toolExecutionRequest))
                        .build();
                Part part = Part.builder().functionCall(functionCall).build();
                parts.add(part);
              });
      return parts;
    } else {
      String text = aiMessage.text();
      if (text == null) {
        return List.of();
      }
      return List.of(Part.builder().text(text).build());
    }
  }

  private Map<String, Object> toArgs(ToolExecutionRequest toolExecutionRequest) {
    try {
      return objectMapper().readValue(toolExecutionRequest.arguments(), MAP_TYPE_REFERENCE);
    } catch (JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    throw new UnsupportedOperationException(
        "Live connection is not supported for LangChain4j models.");
  }
}
