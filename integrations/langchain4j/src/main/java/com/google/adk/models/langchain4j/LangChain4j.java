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
import dev.langchain4j.model.ModelProvider;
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
import dev.langchain4j.model.chat.response.PartialThinking;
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

      ModelProvider provider = this.streamingChatModel().provider();
      ChatRequest chatRequest = toChatRequest(llmRequest, provider);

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
                      public void onPartialThinking(PartialThinking partialThinking) {
                        if (partialThinking == null
                            || partialThinking.text() == null
                            || partialThinking.text().isEmpty()) {
                          return;
                        }
                        emitter.onNext(
                            LlmResponse.builder()
                                .content(
                                    Content.builder()
                                        .role("model")
                                        .parts(
                                            Part.builder()
                                                .text(partialThinking.text())
                                                .thought(true)
                                                .build())
                                        .build())
                                .partial(true)
                                .build());
                      }

                      @Override
                      public void onCompleteResponse(ChatResponse chatResponse) {
                        // Ends every turn, even an empty one, or the flow calls the model again.
                        LlmResponse.Builder response;
                        try {
                          AiMessage aiMessage = chatResponse.aiMessage();
                          List<Part> parts = toParts(aiMessage);
                          response =
                              LlmResponse.builder()
                                  .content(Content.builder().role("model").parts(parts).build());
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

      ModelProvider provider = this.chatModel().provider();
      ChatRequest chatRequest = toChatRequest(llmRequest, provider);
      ChatResponse chatResponse = chatModel().chat(chatRequest);
      LlmResponse llmResponse = toLlmResponse(chatResponse, chatRequest);

      return Flowable.just(llmResponse);
    }
  }

  private static boolean isGoogleAiGeminiProvider(@Nullable ModelProvider provider) {
    return provider == ModelProvider.GOOGLE_AI_GEMINI;
  }

  private static boolean isAnthropicProvider(@Nullable ModelProvider provider) {
    return provider == ModelProvider.ANTHROPIC
        || provider == ModelProvider.GOOGLE_VERTEX_AI_ANTHROPIC;
  }

  private ChatRequest toChatRequest(LlmRequest llmRequest, @Nullable ModelProvider provider) {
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

    return requestBuilder.messages(toMessages(llmRequest, provider)).build();
  }

  private List<ChatMessage> toMessages(LlmRequest llmRequest, @Nullable ModelProvider provider) {
    List<ChatMessage> messages =
        new ArrayList<>(
            llmRequest.getSystemInstructions().stream().map(SystemMessage::from).toList());
    llmRequest.contents().forEach(content -> messages.addAll(toChatMessage(content, provider)));
    return messages;
  }

  private List<ChatMessage> toChatMessage(Content content, @Nullable ModelProvider provider) {
    String role = content.role().orElseThrow().toLowerCase();
    return switch (role) {
      case "user" -> toUserOrToolResultMessage(content);
      case "model", "assistant" -> {
        AiMessage aiMessage = toAiMessage(content, provider);
        yield aiMessage == null ? List.of() : List.of(aiMessage);
      }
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

  private @Nullable AiMessage toAiMessage(Content content, @Nullable ModelProvider provider) {
    boolean geminiProvider = isGoogleAiGeminiProvider(provider);
    boolean anthropicProvider = isAnthropicProvider(provider);
    List<String> texts = new ArrayList<>();
    List<String> thinkings = new ArrayList<>();
    List<ToolExecutionRequest> toolExecutionRequests = new ArrayList<>();

    for (Part part : content.parts().orElse(List.of())) {
      if (part.thought().orElse(false) && !hasContentFields(part)) {
        // Anthropic requires signed thinking blocks on replay; skip thought parts so unsigned
        // blocks do not trigger HTTP 400 errors.
        if (!anthropicProvider && part.text().isPresent() && !part.text().get().isEmpty()) {
          thinkings.add(part.text().get());
        }
      } else if (part.functionCall().isPresent()) {
        FunctionCall functionCall = part.functionCall().get();
        ToolExecutionRequest toolExecutionRequest =
            ToolExecutionRequest.builder()
                .id(functionCall.id().orElseThrow())
                .name(functionCall.name().orElseThrow())
                .arguments(toJson(functionCall.args().orElse(Map.of())))
                .build();
        toolExecutionRequests.add(toolExecutionRequest);
      } else if (part.text().isPresent()) {
        if (!part.text().get().isEmpty()) {
          texts.add(part.text().get());
        }
      } else if (!isContentFreeSignature(part)) {
        // Standalone content-free signature parts cannot be represented independently in
        // LangChain4j history; ignore them and reject all other unsupported part types.
        throw new IllegalStateException(
            "Either text or functionCall is expected, but was: " + part);
      }
    }

    // Omit turns with nothing replayable (e.g. empty text, standalone signatures, or filtered
    // Anthropic thoughts). Also omit thought-only turns for Gemini: LangChain4j defaults
    // sendThinking to false and would serialize them as {"role":"model","parts":[]}.
    if (texts.isEmpty()
        && toolExecutionRequests.isEmpty()
        && (geminiProvider || thinkings.isEmpty())) {
      return null;
    }

    AiMessage.Builder builder =
        AiMessage.builder()
            .text(texts.isEmpty() ? null : String.join("\n", texts))
            .toolExecutionRequests(toolExecutionRequests);
    if (!thinkings.isEmpty()) {
      builder.thinking(String.join("\n", thinkings));
    }
    return builder.build();
  }

  private static boolean hasContentFields(Part part) {
    return part.functionCall().isPresent()
        || part.functionResponse().isPresent()
        || part.inlineData().isPresent()
        || part.fileData().isPresent()
        || part.executableCode().isPresent()
        || part.codeExecutionResult().isPresent()
        || part.toolCall().isPresent()
        || part.toolResponse().isPresent()
        || part.audioTranscription().isPresent();
  }

  private static boolean isContentFreeSignature(Part part) {
    return part.thoughtSignature().map(signature -> signature.length > 0).orElse(false)
        && !part.thought().orElse(false)
        && part.text().map(String::isEmpty).orElse(true)
        && !hasContentFields(part);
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
    AiMessage aiMessage = chatResponse.aiMessage();
    List<Part> parts = toParts(aiMessage);
    // Preserve non-streaming empty-string responses as an empty text Part so an agent's outputKey
    // overwrites previous turn state rather than retaining stale values.
    if (parts.isEmpty() && "".equals(aiMessage.text())) {
      parts = List.of(Part.fromText(""));
    }
    Content content = Content.builder().role("model").parts(parts).build();

    LlmResponse.Builder builder = LlmResponse.builder().content(content);
    usageMetadata(chatResponse, chatRequest).ifPresent(builder::usageMetadata);
    return builder.build();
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
    List<Part> parts = new ArrayList<>();
    String thinking = aiMessage.thinking();
    if (thinking != null && !thinking.isEmpty()) {
      parts.add(Part.builder().text(thinking).thought(true).build());
    }
    String text = aiMessage.text();
    if (text != null && !text.isEmpty()) {
      parts.add(Part.fromText(text));
    }
    if (aiMessage.hasToolExecutionRequests()) {
      for (ToolExecutionRequest toolExecutionRequest : aiMessage.toolExecutionRequests()) {
        FunctionCall functionCall =
            FunctionCall.builder()
                .id(
                    toolExecutionRequest.id() != null
                        ? toolExecutionRequest.id()
                        : UUID.randomUUID().toString())
                .name(toolExecutionRequest.name())
                .args(toArgs(toolExecutionRequest))
                .build();
        parts.add(Part.builder().functionCall(functionCall).build());
      }
    }
    return parts;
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
