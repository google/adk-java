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
package com.google.adk.models.springai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.anthropic.models.messages.Usage;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.tools.BaseTool;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.model.tool.StructuredOutputChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeType;

class MessageConverterTest {

  private MessageConverter messageConverter;
  private ObjectMapper objectMapper;

  @BeforeEach
  void setUp() {
    objectMapper = new ObjectMapper();
    messageConverter = new MessageConverter(objectMapper);
  }

  @Test
  void toLlmPrompt_nonToolCallingDefaults_warnsOnceAndNamesOptionsClass() {
    List<ILoggingEvent> warnings =
        portableOptionsWarnings(ChatOptions.builder().build(), /* calls= */ 2);

    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0).getFormattedMessage())
        .contains("org.springframework.ai.chat.prompt.DefaultChatOptions");
  }

  @Test
  void toLlmPrompt_toolCallingDefaults_doNotWarn() {
    List<ILoggingEvent> warnings =
        portableOptionsWarnings(ToolCallingChatOptions.builder().build(), /* calls= */ 1);

    assertThat(warnings).isEmpty();
  }

  private static LlmRequest portableOptionsRequest() {
    return LlmRequest.builder()
        .contents(
            List.of(Content.builder().role("user").parts(List.of(Part.fromText("hello"))).build()))
        .config(GenerateContentConfig.builder().build())
        .build();
  }

  /**
   * Calls toLlmPrompt on the portable-options request with the given defaults and returns the WARN
   * events logged by the converter. The local appender is started before attaching and detached and
   * stopped in finally, so it never hooks the shared logger for other tests.
   */
  private List<ILoggingEvent> portableOptionsWarnings(ChatOptions defaults, int calls) {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    Logger converterLogger = (Logger) LoggerFactory.getLogger(MessageConverter.class);
    converterLogger.addAppender(appender);
    try {
      LlmRequest request = portableOptionsRequest();
      for (int i = 0; i < calls; i++) {
        messageConverter.toLlmPrompt(request, defaults);
      }
      return appender.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
    } finally {
      converterLogger.detachAppender(appender);
      appender.stop();
    }
  }

  @Test
  void testToLlmPromptWithUserMessage() {
    Content userContent =
        Content.builder().role("user").parts(List.of(Part.fromText("Hello, how are you?"))).build();

    LlmRequest request = LlmRequest.builder().contents(List.of(userContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(UserMessage.class);
    UserMessage userMessage = (UserMessage) message;
    assertThat(userMessage.getText()).isEqualTo("Hello, how are you?");
    assertThat(userMessage.getMedia()).isEmpty();
  }

  @Test
  void testToLlmPromptWithSystemInstructions() {
    Content userContent =
        Content.builder().role("user").parts(List.of(Part.fromText("Hello"))).build();

    LlmRequest request =
        LlmRequest.builder()
            .appendInstructions(List.of("You are a helpful assistant"))
            .contents(List.of(userContent))
            .build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(2);

    Message systemMessage = prompt.getInstructions().get(0);
    assertThat(systemMessage).isInstanceOf(SystemMessage.class);
    assertThat(((SystemMessage) systemMessage).getText()).isEqualTo("You are a helpful assistant");

    Message userMessage = prompt.getInstructions().get(1);
    assertThat(userMessage).isInstanceOf(UserMessage.class);
    assertThat(((UserMessage) userMessage).getText()).isEqualTo("Hello");
  }

  @Test
  void testToLlmPromptWithAssistantMessage() {
    Content assistantContent =
        Content.builder()
            .role("model")
            .parts(List.of(Part.fromText("I'm doing well, thank you!")))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(assistantContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(AssistantMessage.class);
    assertThat(((AssistantMessage) message).getText()).isEqualTo("I'm doing well, thank you!");
  }

  @Test
  void testToLlmPromptWithFunctionCall() {
    FunctionCall functionCall =
        FunctionCall.builder()
            .name("get_weather")
            .args(Map.of("location", "San Francisco"))
            .id("call_123")
            .build();

    // Create Part with FunctionCall inside using Part.builder
    Part functionCallPart = Part.builder().functionCall(functionCall).build();

    Content assistantContent =
        Content.builder()
            .role("model")
            .parts(Part.fromText("Let me check the weather for you."), functionCallPart)
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(assistantContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(AssistantMessage.class);

    AssistantMessage assistantMessage = (AssistantMessage) message;
    assertThat(assistantMessage.getText()).isEqualTo("Let me check the weather for you.");
    assertThat(assistantMessage.getToolCalls()).hasSize(1);

    AssistantMessage.ToolCall toolCall = assistantMessage.getToolCalls().get(0);
    assertThat(toolCall.id()).isEqualTo("call_123"); // ID should be preserved now
    assertThat(toolCall.name()).isEqualTo("get_weather");
    assertThat(toolCall.type()).isEqualTo("function");
  }

  @Test
  @SuppressWarnings("unchecked")
  void testToLlmPromptReplaysThoughtSignatureOnFunctionCall() {
    // A thought signature on the model's function-call part must be surfaced in the assistant
    // message metadata so the Spring AI Google provider can replay it on the next request.
    byte[] signature = "thought-signature".getBytes(StandardCharsets.UTF_8);
    FunctionCall functionCall =
        FunctionCall.builder()
            .name("get_weather")
            .args(Map.of("location", "San Francisco"))
            .id("call_123")
            .build();
    Content assistantContent =
        Content.builder()
            .role("model")
            .parts(Part.builder().functionCall(functionCall).thoughtSignature(signature).build())
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(assistantContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(AssistantMessage.class);
    AssistantMessage assistantMessage = (AssistantMessage) message;
    assertThat(assistantMessage.getToolCalls()).hasSize(1);
    Object signatures = assistantMessage.getMetadata().get("thoughtSignatures");
    assertThat(signatures).isInstanceOf(List.class);
    assertThat((List<byte[]>) signatures).containsExactly(signature);
  }

  @Test
  void testToLlmResponsePreservesThoughtSignatureOnFunctionCall() {
    // A thought signature carried in the provider's assistant-message metadata must be attached to
    // the ADK function-call part so it survives the round-trip back to the model.
    byte[] signature = "thought-signature".getBytes(StandardCharsets.UTF_8);
    AssistantMessage assistantMessage =
        AssistantMessage.builder()
            .content("")
            .properties(Map.of("thoughtSignatures", List.of(signature)))
            .toolCalls(
                List.of(
                    new AssistantMessage.ToolCall(
                        "call_123", "function", "get_weather", "{\"location\":\"San Francisco\"}")))
            .build();
    ChatResponse chatResponse = new ChatResponse(List.of(new Generation(assistantMessage)));

    LlmResponse response = messageConverter.toLlmResponse(chatResponse);

    List<Part> parts = response.content().orElseThrow().parts().orElseThrow();
    Part functionCallPart =
        parts.stream().filter(part -> part.functionCall().isPresent()).findFirst().orElseThrow();
    assertThat(functionCallPart.thoughtSignature()).isPresent();
    assertThat(functionCallPart.thoughtSignature().get()).isEqualTo(signature);
  }

  @Test
  @SuppressWarnings("unchecked")
  void testToLlmPromptReplaysThoughtSignaturesForParallelToolCalls() {
    // Parallel tool calls each carry their own thought signature; order must be preserved.
    byte[] signatureA = "signature-a".getBytes(StandardCharsets.UTF_8);
    byte[] signatureB = "signature-b".getBytes(StandardCharsets.UTF_8);
    Content assistantContent =
        Content.builder()
            .role("model")
            .parts(
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .name("get_weather")
                            .args(Map.of("location", "San Francisco"))
                            .id("call_a")
                            .build())
                    .thoughtSignature(signatureA)
                    .build(),
                Part.builder()
                    .functionCall(
                        FunctionCall.builder()
                            .name("get_time")
                            .args(Map.of("location", "New York"))
                            .id("call_b")
                            .build())
                    .thoughtSignature(signatureB)
                    .build())
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(assistantContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    AssistantMessage assistantMessage = (AssistantMessage) prompt.getInstructions().get(0);
    assertThat(assistantMessage.getToolCalls()).hasSize(2);
    Object signatures = assistantMessage.getMetadata().get("thoughtSignatures");
    assertThat((List<byte[]>) signatures).containsExactly(signatureA, signatureB);
  }

  @Test
  void testToLlmPromptWithFunctionResponse() {
    FunctionResponse functionResponse =
        FunctionResponse.builder()
            .name("get_weather")
            .response(Map.of("temperature", "72°F", "condition", "sunny"))
            .id("call_123")
            .build();

    Content userContent =
        Content.builder()
            .role("user")
            .parts(
                Part.fromText("What's the weather?"),
                Part.builder().functionResponse(functionResponse).build())
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(userContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    // A user text part plus a function response yield a UserMessage and a ToolResponseMessage.
    assertThat(prompt.getInstructions()).hasSize(2);

    Message userMessage = prompt.getInstructions().get(0);
    assertThat(userMessage).isInstanceOf(UserMessage.class);
    assertThat(((UserMessage) userMessage).getText()).isEqualTo("What's the weather?");

    Message toolMessage = prompt.getInstructions().get(1);
    assertThat(toolMessage).isInstanceOf(ToolResponseMessage.class);
    List<ToolResponseMessage.ToolResponse> responses =
        ((ToolResponseMessage) toolMessage).getResponses();
    assertThat(responses).hasSize(1);
    ToolResponseMessage.ToolResponse response = responses.get(0);
    assertThat(response.id()).isEqualTo("call_123");
    assertThat(response.name()).isEqualTo("get_weather");
    assertThat(response.responseData()).contains("72°F").contains("sunny");
  }

  @Test
  void testToLlmPromptWithFunctionResponseOnly() {
    // A function-response-only turn must become a ToolResponseMessage, not an empty UserMessage:
    // otherwise the request ends on the model's tool-call turn and the backend rejects it.
    FunctionResponse functionResponse =
        FunctionResponse.builder()
            .name("get_weather")
            .response(Map.of("temperature", "72°F"))
            .id("call_123")
            .build();

    Content toolResponseContent =
        Content.builder()
            .role("user")
            .parts(Part.builder().functionResponse(functionResponse).build())
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(toolResponseContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(ToolResponseMessage.class);
    ToolResponseMessage.ToolResponse response =
        ((ToolResponseMessage) message).getResponses().get(0);
    assertThat(response.id()).isEqualTo("call_123");
    assertThat(response.name()).isEqualTo("get_weather");
  }

  @Test
  void testToLlmResponseFromChatResponse() {
    AssistantMessage assistantMessage = new AssistantMessage("Hello there!");
    Generation generation = new Generation(assistantMessage);
    ChatResponse chatResponse = new ChatResponse(List.of(generation));

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

    assertThat(llmResponse.content()).isPresent();
    Content content = llmResponse.content().get();
    assertThat(content.role()).contains("model");
    assertThat(content.parts()).isPresent();
    assertThat(content.parts().get()).hasSize(1);
    assertThat(content.parts().get().get(0).text()).contains("Hello there!");
  }

  @Test
  void testToLlmResponseFromChatResponseWithToolCalls() {
    AssistantMessage.ToolCall toolCall =
        new AssistantMessage.ToolCall(
            "call_123", "function", "get_weather", "{\"location\":\"San Francisco\"}");

    AssistantMessage assistantMessage =
        AssistantMessage.builder()
            .content("Let me check the weather.")
            .toolCalls(List.of(toolCall))
            .build();

    Generation generation = new Generation(assistantMessage);
    ChatResponse chatResponse = new ChatResponse(List.of(generation));

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

    assertThat(llmResponse.content()).isPresent();
    Content content = llmResponse.content().get();
    assertThat(content.parts()).isPresent();
    assertThat(content.parts().get()).hasSize(2);

    Part textPart = content.parts().get().get(0);
    assertThat(textPart.text()).contains("Let me check the weather.");

    Part functionCallPart = content.parts().get().get(1);
    assertThat(functionCallPart.functionCall()).isPresent();
    assertThat(functionCallPart.functionCall().get().name()).contains("get_weather");
    // Verify ID is preserved
    assertThat(functionCallPart.functionCall().get().id()).contains("call_123");
  }

  @Test
  void testUsageMetadataShouldBeEmptyWhenSpringAiMetadataIsNull() {
    MessageConverter converter = new MessageConverter(new ObjectMapper());
    AssistantMessage assistantMessage = new AssistantMessage("intermediate chunk");
    Generation generation = new Generation(assistantMessage);

    ChatResponse chatResponse = new ChatResponse(List.of(generation), null);

    LlmResponse llmResponse = converter.toLlmResponse(chatResponse, true);

    assertThat(llmResponse.usageMetadata().isEmpty());
  }

  @Test
  void testUsageMetadataShouldBeEmptyWhenSpringAiUsageIsNull() {
    MessageConverter converter = new MessageConverter(new ObjectMapper());
    AssistantMessage assistantMessage = new AssistantMessage("intermediate chunk");
    Generation generation = new Generation(assistantMessage);

    ChatResponseMetadata metadata = ChatResponseMetadata.builder().id("resp-no-usage").build();

    ChatResponse chatResponse = new ChatResponse(List.of(generation), metadata);

    LlmResponse llmResponse = converter.toLlmResponse(chatResponse, true);

    assertThat(llmResponse.usageMetadata().isEmpty());
  }

  @Test
  void testUsageMetadataShouldDefaultToZeroWhenSpringAiTokensAreNull() {
    MessageConverter converter = new MessageConverter(new ObjectMapper());
    AssistantMessage assistantMessage = new AssistantMessage("final chunk");
    Generation generation = new Generation(assistantMessage);

    // Anonymous implementation to simulate incomplete provider data where some token counts are
    // null
    DefaultUsage incompleteUsage = new DefaultUsage(null, null, 42);
    ChatResponseMetadata metadata =
        ChatResponseMetadata.builder().id("resp-partial-tokens").usage(incompleteUsage).build();

    ChatResponse chatResponse = new ChatResponse(List.of(generation), metadata);

    LlmResponse llmResponse = converter.toLlmResponse(chatResponse, false);

    assertThat(llmResponse.usageMetadata().isPresent());
    assertThat(llmResponse.usageMetadata().get().promptTokenCount().orElse(-1)).isEqualTo(0);
    assertThat(llmResponse.usageMetadata().get().candidatesTokenCount().orElse(-1)).isEqualTo(0);
    assertThat(llmResponse.usageMetadata().get().totalTokenCount().orElse(-1)).isEqualTo(42);
  }

  @Test
  void testUsageMetadataShouldMapCorrectlyWhenAllFieldsArePresent() {
    MessageConverter converter = new MessageConverter(new ObjectMapper());
    AssistantMessage assistantMessage = new AssistantMessage("final chunk");
    Generation generation = new Generation(assistantMessage);

    DefaultUsage completeUsage = new DefaultUsage(15, 25, 40);
    ChatResponseMetadata metadata =
        ChatResponseMetadata.builder().id("resp-happy-path").usage(completeUsage).build();

    ChatResponse chatResponse = new ChatResponse(List.of(generation), metadata);

    LlmResponse llmResponse = converter.toLlmResponse(chatResponse, false);

    assertThat(llmResponse.usageMetadata().isPresent());
    assertThat(llmResponse.usageMetadata().get().promptTokenCount().orElse(-1)).isEqualTo(15);
    assertThat(llmResponse.usageMetadata().get().candidatesTokenCount().orElse(-1)).isEqualTo(25);
    assertThat(llmResponse.usageMetadata().get().totalTokenCount().orElse(-1)).isEqualTo(40);
  }

  @Test
  void toLlmResponse_usageWithCacheReadTokens_setsCachedContentTokenCount() {
    DefaultUsage springUsage =
        new DefaultUsage(
            /* promptTokens= */ 2006,
            /* completionTokens= */ 300,
            /* totalTokens= */ 2306,
            /* nativeUsage= */ null,
            /* cacheReadInputTokens= */ 1920L,
            /* cacheWriteInputTokens= */ null);
    ChatResponse chatResponse =
        new ChatResponse(
            List.of(new Generation(new AssistantMessage("hello"))),
            ChatResponseMetadata.builder().usage(springUsage).build());

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

    GenerateContentResponseUsageMetadata usage = llmResponse.usageMetadata().orElseThrow();
    assertThat(usage.promptTokenCount()).hasValue(2006);
    assertThat(usage.cachedContentTokenCount()).hasValue(1920);
  }

  @Test
  void toLlmResponse_usageWithoutCacheReadTokens_leavesCachedContentTokenCountEmpty() {
    ChatResponse chatResponse =
        new ChatResponse(
            List.of(new Generation(new AssistantMessage("hello"))),
            ChatResponseMetadata.builder().usage(new DefaultUsage(15, 25, 40)).build());

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

    GenerateContentResponseUsageMetadata usage = llmResponse.usageMetadata().orElseThrow();
    assertThat(usage.cachedContentTokenCount()).isEmpty();
  }

  @Test
  void toLlmResponse_anthropicUsageWithCacheRead_foldsCacheReadIntoPromptAndTotal() {
    ChatResponse chatResponse =
        new ChatResponse(
            List.of(new Generation(new AssistantMessage("hello"))),
            ChatResponseMetadata.builder()
                .usage(
                    anthropicUsage(
                        /* inputTokens= */ 86,
                        /* outputTokens= */ 300,
                        /* cacheReadTokens= */ 1920L,
                        /* cacheWriteTokens= */ 0L))
                .build());

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

    GenerateContentResponseUsageMetadata usage = llmResponse.usageMetadata().orElseThrow();
    assertThat(usage.promptTokenCount()).hasValue(2006);
    assertThat(usage.cachedContentTokenCount()).hasValue(1920);
    assertThat(usage.candidatesTokenCount()).hasValue(300);
    assertThat(usage.totalTokenCount()).hasValue(2306);
  }

  @Test
  void toLlmResponse_anthropicUsageWithCacheWriteOnly_foldsCacheWriteWithoutCachedCount() {
    ChatResponse chatResponse =
        new ChatResponse(
            List.of(new Generation(new AssistantMessage("hello"))),
            ChatResponseMetadata.builder()
                .usage(
                    anthropicUsage(
                        /* inputTokens= */ 12,
                        /* outputTokens= */ 40,
                        /* cacheReadTokens= */ null,
                        /* cacheWriteTokens= */ 5000L))
                .build());

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

    GenerateContentResponseUsageMetadata usage = llmResponse.usageMetadata().orElseThrow();
    assertThat(usage.promptTokenCount()).hasValue(5012);
    assertThat(usage.cachedContentTokenCount()).isEmpty();
    assertThat(usage.totalTokenCount()).hasValue(5052);
  }

  /** Builds usage the way Spring AI's Anthropic model does, with the SDK usage as native usage. */
  private static DefaultUsage anthropicUsage(
      long inputTokens,
      long outputTokens,
      @Nullable Long cacheReadTokens,
      @Nullable Long cacheWriteTokens) {
    Usage nativeUsage =
        Usage.builder()
            .inputTokens(inputTokens)
            .outputTokens(outputTokens)
            .cacheReadInputTokens(Optional.ofNullable(cacheReadTokens))
            .cacheCreationInputTokens(Optional.ofNullable(cacheWriteTokens))
            .cacheCreation(Optional.empty())
            .inferenceGeo(Optional.empty())
            .outputTokensDetails(Optional.empty())
            .serverToolUse(Optional.empty())
            .serviceTier(Optional.empty())
            .speed(Optional.empty())
            .build();
    return new DefaultUsage(
        Math.toIntExact(inputTokens),
        Math.toIntExact(outputTokens),
        Math.toIntExact(inputTokens + outputTokens),
        nativeUsage,
        cacheReadTokens,
        cacheWriteTokens);
  }

  @Test
  void testToolCallIdPreservedInConversion() {
    // Create AssistantMessage with tool call including ID
    AssistantMessage.ToolCall toolCall =
        new AssistantMessage.ToolCall(
            "call_abc123", // ID must be preserved
            "function",
            "get_weather",
            "{\"location\":\"San Francisco\"}");

    AssistantMessage assistantMessage =
        AssistantMessage.builder()
            .content("Let me check the weather.")
            .toolCalls(List.of(toolCall))
            .build();

    Generation generation = new Generation(assistantMessage);
    ChatResponse chatResponse = new ChatResponse(List.of(generation));

    // Convert to LlmResponse
    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse);

    // Verify the converted content preserves the tool call ID
    assertThat(llmResponse.content()).isPresent();
    Content content = llmResponse.content().get();
    assertThat(content.parts()).isPresent();

    List<Part> parts = content.parts().get();
    Part functionCallPart =
        parts.stream()
            .filter(p -> p.functionCall().isPresent())
            .findFirst()
            .orElseThrow(() -> new AssertionError("Expected function call part"));

    FunctionCall convertedCall = functionCallPart.functionCall().get();
    assertThat(convertedCall.id()).contains("call_abc123"); // ✅ ID MUST BE PRESERVED
    assertThat(convertedCall.name()).contains("get_weather");
    assertThat(convertedCall.args()).isPresent();
    assertThat(convertedCall.args().get()).containsEntry("location", "San Francisco");
  }

  @Test
  void testToLlmResponseWithEmptyResponse() {
    ChatResponse emptyChatResponse = new ChatResponse(List.of());

    LlmResponse llmResponse = messageConverter.toLlmResponse(emptyChatResponse);

    assertThat(llmResponse.content()).isEmpty();
  }

  @Test
  void testToLlmResponseWithNullResponse() {
    LlmResponse llmResponse = messageConverter.toLlmResponse(null);

    assertThat(llmResponse.content()).isEmpty();
  }

  @Test
  void testToLlmResponseStreamingMode() {
    AssistantMessage assistantMessage = new AssistantMessage("Partial response");
    Generation generation = new Generation(assistantMessage);
    ChatResponse chatResponse = new ChatResponse(List.of(generation));

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse, true);

    assertThat(llmResponse.partial()).contains(true);
    assertThat(llmResponse.turnComplete()).contains(true);
  }

  @Test
  void testToLlmResponseNonStreamingMode() {
    AssistantMessage assistantMessage = new AssistantMessage("Complete response.");
    Generation generation = new Generation(assistantMessage);
    ChatResponse chatResponse = new ChatResponse(List.of(generation));

    LlmResponse llmResponse = messageConverter.toLlmResponse(chatResponse, false);

    assertThat(llmResponse.partial()).contains(false);
    assertThat(llmResponse.turnComplete()).contains(true);
  }

  @Test
  void testPartialResponseDetection() {
    // Test partial response (no punctuation ending)
    AssistantMessage partialMessage = new AssistantMessage("I am thinking");
    Generation partialGeneration = new Generation(partialMessage);
    ChatResponse partialResponse = new ChatResponse(List.of(partialGeneration));

    LlmResponse partialLlmResponse = messageConverter.toLlmResponse(partialResponse, true);
    assertThat(partialLlmResponse.partial()).contains(true);

    // Test complete response (ends with punctuation)
    AssistantMessage completeMessage = new AssistantMessage("I am done.");
    Generation completeGeneration = new Generation(completeMessage);
    ChatResponse completeResponse = new ChatResponse(List.of(completeGeneration));

    LlmResponse completeLlmResponse = messageConverter.toLlmResponse(completeResponse, true);
    assertThat(completeLlmResponse.partial()).contains(false);
  }

  @Test
  void testHandleSystemContent() {
    Content systemContent =
        Content.builder()
            .role("system")
            .parts(List.of(Part.fromText("You are a helpful assistant.")))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(systemContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(SystemMessage.class);
    assertThat(((SystemMessage) message).getText()).isEqualTo("You are a helpful assistant.");
  }

  @Test
  void testHandleUnknownRole() {
    Content unknownContent =
        Content.builder().role("unknown").parts(List.of(Part.fromText("Test message"))).build();

    LlmRequest request = LlmRequest.builder().contents(List.of(unknownContent)).build();

    assertThrows(IllegalStateException.class, () -> messageConverter.toLlmPrompt(request));
  }

  @Test
  void testMultipleContentParts() {
    Content multiPartContent =
        Content.builder()
            .role("user")
            .parts(List.of(Part.fromText("First part. "), Part.fromText("Second part.")))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(multiPartContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(UserMessage.class);
    assertThat(((UserMessage) message).getText()).isEqualTo("First part. Second part.");
  }

  @Test
  void testEmptyContentParts() {
    Content emptyContent = Content.builder().role("user").build();

    LlmRequest request = LlmRequest.builder().contents(List.of(emptyContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(UserMessage.class);
    assertThat(((UserMessage) message).getText()).isEmpty();
  }

  @Test
  void testGetToolRegistry() {
    Map<String, com.google.adk.tools.BaseTool> emptyTools = Map.of();
    LlmRequest request = LlmRequest.builder().contents(List.of()).build();

    Map<String, ToolConverter.ToolMetadata> toolRegistry =
        messageConverter.getToolRegistry(request);

    assertThat(toolRegistry).isNotNull();
  }

  @Test
  void testCombineMultipleSystemMessagesForGeminiCompatibility() {
    // Test that multiple system Content objects are combined into one system message for Gemini
    // compatibility
    Content systemContent1 =
        Content.builder()
            .role("system")
            .parts(List.of(Part.fromText("You are a helpful assistant.")))
            .build();
    Content systemContent2 =
        Content.builder()
            .role("system")
            .parts(List.of(Part.fromText("Be concise in your responses.")))
            .build();
    Content userContent =
        Content.builder().role("user").parts(List.of(Part.fromText("Hello world"))).build();

    LlmRequest request =
        LlmRequest.builder().contents(List.of(systemContent1, systemContent2, userContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    // Should have exactly one system message (combined) plus the user message
    assertThat(prompt.getInstructions()).hasSize(2);

    // First message should be the combined system message
    Message firstMessage = prompt.getInstructions().get(0);
    assertThat(firstMessage).isInstanceOf(SystemMessage.class);
    String combinedSystemText = ((SystemMessage) firstMessage).getText();
    assertThat(combinedSystemText)
        .contains("You are a helpful assistant.")
        .contains("Be concise in your responses.");

    // Second message should be the user message
    Message secondMessage = prompt.getInstructions().get(1);
    assertThat(secondMessage).isInstanceOf(UserMessage.class);
    assertThat(((UserMessage) secondMessage).getText()).isEqualTo("Hello world");
  }

  @Test
  void testUserMessageWithInlineMediaData() {
    // Test conversion of ADK Content with inline media (image bytes) to Spring AI UserMessage
    byte[] imageData = "fake-image-data".getBytes();
    String mimeType = "image/png";

    Content userContent =
        Content.builder()
            .role("user")
            .parts(
                List.of(
                    Part.fromText("What's in this image?"),
                    Part.builder()
                        .inlineData(
                            com.google.genai.types.Blob.builder()
                                .mimeType(mimeType)
                                .data(imageData)
                                .build())
                        .build()))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(userContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(UserMessage.class);

    UserMessage userMessage = (UserMessage) message;
    assertThat(userMessage.getText()).isEqualTo("What's in this image?");
    assertThat(userMessage.getMedia()).hasSize(1);
    org.springframework.ai.content.Media media = userMessage.getMedia().get(0);
    assertThat(media.getMimeType().toString()).isEqualTo(mimeType);
    assertThat(media.getData()).isInstanceOf(byte[].class);
    byte[] actualData = (byte[]) media.getData();
    assertThat(actualData).isEqualTo(imageData);
  }

  @Test
  void testUserMessageWithFileMediaData() {
    // Test conversion of ADK Content with file-based media (URI) to Spring AI UserMessage
    String fileUri = "gs://bucket/image.jpg";
    String mimeType = "image/jpeg";

    Content userContent =
        Content.builder()
            .role("user")
            .parts(
                List.of(
                    Part.fromText("Analyze this image"),
                    Part.builder()
                        .fileData(
                            com.google.genai.types.FileData.builder()
                                .mimeType(mimeType)
                                .fileUri(fileUri)
                                .build())
                        .build()))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(userContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    Message message = prompt.getInstructions().get(0);
    assertThat(message).isInstanceOf(UserMessage.class);

    UserMessage userMessage = (UserMessage) message;
    assertThat(userMessage.getText()).isEqualTo("Analyze this image");
    assertThat(userMessage.getMedia()).hasSize(1);
    org.springframework.ai.content.Media media = userMessage.getMedia().get(0);
    assertThat(media.getMimeType().toString()).isEqualTo(mimeType);
    assertThat(media.getData()).isInstanceOf(String.class);
    String actualUri = (String) media.getData();
    assertThat(actualUri).isEqualTo(fileUri);
  }

  @Test
  void testUserMessageWithMultipleMediaAttachments() {
    // Test conversion with multiple media attachments
    byte[] image1 = "image1-data".getBytes();
    byte[] image2 = "image2-data".getBytes();

    Content userContent =
        Content.builder()
            .role("user")
            .parts(
                List.of(
                    Part.fromText("Compare these images"),
                    Part.builder()
                        .inlineData(
                            com.google.genai.types.Blob.builder()
                                .mimeType("image/png")
                                .data(image1)
                                .build())
                        .build(),
                    Part.builder()
                        .inlineData(
                            com.google.genai.types.Blob.builder()
                                .mimeType("image/jpeg")
                                .data(image2)
                                .build())
                        .build()))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(userContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    UserMessage userMessage = (UserMessage) prompt.getInstructions().get(0);
    assertThat(userMessage.getText()).isEqualTo("Compare these images");
    assertThat(userMessage.getMedia()).hasSize(2);
  }

  @Test
  void testUserMessageWithInvalidMimeTypeGracefullySkipsMediaPart() {
    // Test that an invalid MIME type string causes the media part to be skipped gracefully
    byte[] imageData = "fake-image-data".getBytes();

    Content userContent =
        Content.builder()
            .role("user")
            .parts(
                List.of(
                    Part.fromText("What's in this image?"),
                    Part.builder()
                        .inlineData(
                            com.google.genai.types.Blob.builder()
                                .mimeType("invalid/mime/type!!!") // invalid MIME type
                                .data(imageData)
                                .build())
                        .build()))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(userContent)).build();

    // Should not throw — invalid MIME type is silently skipped
    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    UserMessage userMessage = (UserMessage) prompt.getInstructions().get(0);
    assertThat(userMessage.getText()).isEqualTo("What's in this image?");
    // Media part is skipped due to invalid MIME type
    assertThat(userMessage.getMedia()).isEmpty();
  }

  private static BaseTool testTool() {
    FunctionDeclaration function =
        FunctionDeclaration.builder()
            .name("get_weather")
            .description("Get the current weather for a location")
            .parameters(
                Schema.builder()
                    .type("OBJECT")
                    .properties(Map.of("location", Schema.builder().type("STRING").build()))
                    .required(List.of("location"))
                    .build())
            .build();
    return new BaseTool("get_weather", "Get the current weather for a location") {
      @Override
      public Optional<FunctionDeclaration> declaration() {
        return Optional.of(function);
      }
    };
  }

  @Test
  void testToolOptionsPreserveProviderSpecificTypeToAvoidClassCastException() {
    // Regression test for GitHub adk-java #1295: Spring AI OpenAI 2.0.0 casts
    // Prompt.getOptions() directly to OpenAiChatOptions in createRequest(). When ADK passed a
    // provider-neutral DefaultToolCallingChatOptions, that cast threw a ClassCastException. Basing
    // the prompt options on the model's own options must keep the concrete provider type.
    OpenAiChatOptions modelDefaultOptions =
        OpenAiChatOptions.builder().model("gpt-4o").apiKey("dummy-key").build();

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(List.of(Part.fromText("What's the weather in Paris?")))
                        .build()))
            .tools(Map.of("get_weather", testTool()))
            .build();

    Prompt prompt = messageConverter.toLlmPrompt(request, modelDefaultOptions);

    ChatOptions options = prompt.getOptions();
    // The exact cast performed by OpenAiChatModel.createRequest(...); must not throw.
    assertThat(options).isInstanceOf(OpenAiChatOptions.class);
    OpenAiChatOptions openAiOptions = (OpenAiChatOptions) options;

    // Tools are attached and provider-specific settings are preserved from the model defaults.
    assertThat(openAiOptions.getToolCallbacks()).hasSize(1);
    assertThat(openAiOptions.getModel()).isEqualTo("gpt-4o");
    assertThat(openAiOptions.getApiKey()).isEqualTo("dummy-key");
  }

  @Test
  void testProviderOptionsPreservedWithConfigOnlyAndNoTools() {
    // Even without tools, provider-neutral options previously reached the provider cast. Ensure the
    // provider-specific type is preserved and the ADK generation config is overlaid.
    OpenAiChatOptions modelDefaultOptions =
        OpenAiChatOptions.builder().model("gpt-4o").apiKey("dummy-key").build();

    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder().role("user").parts(List.of(Part.fromText("Hello"))).build()))
            .config(GenerateContentConfig.builder().temperature(0.25f).build())
            .build();

    Prompt prompt = messageConverter.toLlmPrompt(request, modelDefaultOptions);

    ChatOptions options = prompt.getOptions();
    assertThat(options).isInstanceOf(OpenAiChatOptions.class);
    assertThat(options.getModel()).isEqualTo("gpt-4o");
    assertThat(options.getTemperature()).isEqualTo(0.25);
  }

  @Test
  void testToolOptionsFallBackToGenericWhenNoProviderDefaults() {
    // When the model's default options are unavailable, keep the provider-neutral behavior so
    // providers that normalize generic options continue to work.
    LlmRequest request =
        LlmRequest.builder()
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(List.of(Part.fromText("What's the weather in Paris?")))
                        .build()))
            .tools(Map.of("get_weather", testTool()))
            .build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    ChatOptions options = prompt.getOptions();
    assertThat(options).isInstanceOf(ToolCallingChatOptions.class);
    assertThat(((ToolCallingChatOptions) options).getToolCallbacks()).hasSize(1);
  }

  @Test
  void testUserMessageWithMediaOnly() {
    // Test conversion with media but no text
    byte[] imageData = "image-only".getBytes();

    Content userContent =
        Content.builder()
            .role("user")
            .parts(
                List.of(
                    Part.builder()
                        .inlineData(
                            com.google.genai.types.Blob.builder()
                                .mimeType("image/png")
                                .data(imageData)
                                .build())
                        .build()))
            .build();

    LlmRequest request = LlmRequest.builder().contents(List.of(userContent)).build();

    Prompt prompt = messageConverter.toLlmPrompt(request);

    assertThat(prompt.getInstructions()).hasSize(1);
    UserMessage userMessage = (UserMessage) prompt.getInstructions().get(0);
    assertThat(userMessage.getText()).isEmpty();
    assertThat(userMessage.getMedia()).hasSize(1);
  }

  @Test
  void toAdkContent_userMessageWithTextAndMedia_convertsTextInlineAndFileMedia() {
    byte[] inlineBytes = "png-bytes".getBytes(StandardCharsets.UTF_8);
    Media inlineMedia =
        new Media(MimeType.valueOf("image/png"), new ByteArrayResource(inlineBytes));
    Media uriMedia = new Media(MimeType.valueOf("image/jpeg"), URI.create("gs://bucket/photo.jpg"));
    UserMessage userMessage =
        UserMessage.builder().text("Describe these").media(List.of(inlineMedia, uriMedia)).build();

    Content content = messageConverter.toAdkContent(userMessage);

    assertThat(content.role()).contains("user");
    List<Part> parts = content.parts().orElseThrow();
    assertThat(parts).hasSize(3);
    assertThat(parts.get(0).text()).contains("Describe these");
    assertThat(parts.get(1).inlineData().orElseThrow().mimeType()).contains("image/png");
    assertThat(parts.get(1).inlineData().orElseThrow().data()).contains(inlineBytes);
    assertThat(parts.get(2).fileData().orElseThrow().mimeType()).contains("image/jpeg");
    assertThat(parts.get(2).fileData().orElseThrow().fileUri()).contains("gs://bucket/photo.jpg");
  }

  @Test
  void toAdkContent_systemMessage_convertsToSystemContent() {
    SystemMessage systemMessage = new SystemMessage("You are a concise assistant.");

    Content content = messageConverter.toAdkContent(systemMessage);

    assertThat(content.role()).contains("system");
    assertThat(content.parts().orElseThrow()).hasSize(1);
    assertThat(content.parts().orElseThrow().get(0).text())
        .contains("You are a concise assistant.");
  }

  @Test
  void toAdkContent_toolResponseMessage_convertsJsonObjectAndScalarResponses() {
    ToolResponseMessage toolResponseMessage =
        ToolResponseMessage.builder()
            .responses(
                List.of(
                    new ToolResponseMessage.ToolResponse(
                        "call_1", "get_weather", "{\"temp\":22,\"unit\":\"C\"}"),
                    new ToolResponseMessage.ToolResponse("call_2", "ping", "raw-text{"),
                    new ToolResponseMessage.ToolResponse("call_3", "answer", "42 is the answer")))
            .build();

    Content content = messageConverter.toAdkContent(toolResponseMessage);

    assertThat(content.role()).contains("user");
    List<Part> parts = content.parts().orElseThrow();
    assertThat(parts).hasSize(3);
    assertThat(parts.get(2).functionResponse().orElseThrow().response())
        .contains(Map.of("result", "42 is the answer"));
    FunctionResponse first = parts.get(0).functionResponse().orElseThrow();
    assertThat(first.id()).contains("call_1");
    assertThat(first.name()).contains("get_weather");
    assertThat(first.response()).contains(Map.of("temp", 22, "unit", "C"));

    FunctionResponse second = parts.get(1).functionResponse().orElseThrow();
    assertThat(second.id()).contains("call_2");
    assertThat(second.name()).contains("ping");
    assertThat(second.response()).contains(Map.of("result", "raw-text{"));
  }

  @Test
  void toAdkContent_assistantMessageWithMediaAndToolCalls_roundTripsWithToSpringAiMessages() {
    byte[] signature = "sig-bytes".getBytes(StandardCharsets.UTF_8);
    byte[] audioBytes = "audio-bytes".getBytes(StandardCharsets.UTF_8);
    Media audioMedia = new Media(MimeType.valueOf("audio/wav"), new ByteArrayResource(audioBytes));
    AssistantMessage assistantMessage =
        AssistantMessage.builder()
            .content("Checking now.")
            .properties(Map.of("thoughtSignatures", List.of(signature)))
            .toolCalls(
                List.of(
                    new AssistantMessage.ToolCall(
                        "call_99", "function", "get_weather", "{\"location\":\"Paris\"}")))
            .media(List.of(audioMedia))
            .build();

    Content adkContent = messageConverter.toAdkContent(assistantMessage);
    List<Message> roundTrippedMessages = messageConverter.toSpringAiMessages(adkContent);

    assertThat(adkContent.role()).contains("model");
    List<Part> parts = adkContent.parts().orElseThrow();
    assertThat(parts).hasSize(3);
    assertThat(parts.get(0).text()).contains("Checking now.");
    assertThat(parts.get(1).inlineData().orElseThrow().data()).contains(audioBytes);
    assertThat(parts.get(2).functionCall().orElseThrow().id()).contains("call_99");
    assertThat(parts.get(2).thoughtSignature()).contains(signature);

    assertThat(roundTrippedMessages).hasSize(1);
    AssistantMessage roundTripped = (AssistantMessage) roundTrippedMessages.get(0);
    assertThat(roundTripped.getText()).isEqualTo("Checking now.");
    assertThat(roundTripped.getMedia()).hasSize(1);
    assertThat(roundTripped.getToolCalls()).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anthropicThinking_roundTripsSignedAndRedactedBlocksWithoutDuplicateThoughts(
      boolean withTool) {
    List<Map<String, Object>> blocks =
        ImmutableList.of(
            ImmutableMap.of("thinking", "first thought", "signature", "first+/= signature"),
            ImmutableMap.of("thinking", "", "signature", "empty-text signature"),
            ImmutableMap.of("redactedData", "opaque redacted+/="));
    AssistantMessage.Builder builder =
        AssistantMessage.builder()
            .content("Answer")
            .properties(ImmutableMap.of("anthropicThinkingContents", blocks));
    if (withTool) {
      builder.toolCalls(
          ImmutableList.of(new AssistantMessage.ToolCall("call_1", "function", "inspect", "{}")));
    }
    ChatResponse response =
        new ChatResponse(
            ImmutableList.of(
                new Generation(builder.build()),
                new Generation(
                    AssistantMessage.builder()
                        .content("first thought")
                        .properties(ImmutableMap.of("signature", "first+/= signature"))
                        .build()),
                new Generation(
                    AssistantMessage.builder()
                        .content("")
                        .properties(ImmutableMap.of("signature", "empty-text signature"))
                        .build()),
                new Generation(
                    AssistantMessage.builder()
                        .properties(ImmutableMap.of("data", "opaque redacted+/="))
                        .build())));
    Content converted = messageConverter.toLlmResponse(response).content().orElseThrow();
    Content restored = Content.fromJson(converted.toJson());
    List<Part> parts = restored.parts().orElseThrow();
    assertThat(parts).hasSize(withTool ? 5 : 4);
    assertThat(parts.subList(0, 3)).allSatisfy(part -> assertThat(part.thought()).contains(true));
    assertThat(parts.get(0).text()).contains("first thought");
    assertThat(parts.get(1).text()).contains("");
    assertThat(parts.get(2).text()).isEmpty();
    assertThat(parts.get(0).thoughtSignature())
        .contains("first+/= signature".getBytes(StandardCharsets.UTF_8));
    AssistantMessage replayed =
        (AssistantMessage) messageConverter.toSpringAiMessages(restored).get(0);
    assertThat(replayed.getText()).isEqualTo("Answer");
    assertThat(replayed.getMetadata()).containsEntry("anthropicThinkingContents", blocks);
    assertThat(replayed.getToolCalls()).hasSize(withTool ? 1 : 0);
  }

  @Test
  void toSpringAiMessages_thoughtsWithoutAnAnthropicSignatureAreNotReplayed() {
    Content content =
        Content.builder()
            .role("model")
            .parts(
                Part.builder().text("unsigned thought").thought(true).build(),
                Part.builder()
                    .text("binary signature")
                    .thought(true)
                    .thoughtSignature(new byte[] {(byte) 0xff})
                    .build(),
                Part.fromText("Answer"))
            .build();
    AssistantMessage replayed =
        (AssistantMessage) messageConverter.toSpringAiMessages(content).get(0);
    assertThat(replayed.getText()).isEqualTo("Answer");
    assertThat(replayed.getMetadata()).doesNotContainKey("anthropicThinkingContents");
    assertThat(replayed.getMetadata()).containsEntry("reasoningContent", "unsigned thought");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void toLlmResponse_reasoningContent_roundTripsThroughJsonWithoutBecomingAnswerText(
      boolean withToolCall) {
    AssistantMessage.Builder builder =
        AssistantMessage.builder()
            .content("Answer")
            .properties(ImmutableMap.of("reasoningContent", "Check first", "index", 0));
    if (withToolCall) {
      builder.toolCalls(
          ImmutableList.of(new AssistantMessage.ToolCall("call_1", "function", "inspect", "{}")));
    }
    LlmResponse response =
        messageConverter.toLlmResponse(
            new ChatResponse(
                ImmutableList.of(
                    new Generation(builder.build()),
                    new Generation(
                        AssistantMessage.builder()
                            .content("Other candidate")
                            .properties(
                                ImmutableMap.of("reasoningContent", "Other reasoning", "index", 1))
                            .build()))));
    Content restored = Content.fromJson(response.content().orElseThrow().toJson());
    List<Part> parts = restored.parts().orElseThrow();
    assertThat(parts.get(0).thought()).contains(true);
    assertThat(parts.get(0).text()).contains("Check first");
    assertThat(parts.get(0).partMetadata()).isEmpty();
    assertThat(parts.get(1).text()).contains("Answer");
    AssistantMessage replayed =
        (AssistantMessage) messageConverter.toSpringAiMessages(restored).get(0);
    assertThat(replayed.getText()).isEqualTo("Answer");
    assertThat(replayed.getMetadata()).containsEntry("reasoningContent", "Check first");
    assertThat(replayed.getToolCalls()).hasSize(withToolCall ? 1 : 0);
    if (withToolCall) {
      assertThat(replayed.getToolCalls().get(0).id()).isEqualTo("call_1");
    }
  }

  @Test
  void toAdkContent_nullMetadata_preservesAnswer() {
    AssistantMessage message =
        new AssistantMessage("Answer") {
          @Override
          public Map<String, Object> getMetadata() {
            return null;
          }
        };
    assertThat(messageConverter.toAdkContent(message).parts().orElseThrow())
        .containsExactly(Part.fromText("Answer"));
  }

  private static ImmutableList<Object> emptyOrNonStringReasoning() {
    return ImmutableList.of("", 42);
  }

  @ParameterizedTest
  @MethodSource("emptyOrNonStringReasoning")
  void toAdkContent_emptyOrNonStringReasoning_doesNotCreateThoughtPart(Object reasoning) {
    Content content =
        messageConverter.toAdkContent(
            AssistantMessage.builder()
                .content("Answer")
                .properties(ImmutableMap.of("reasoningContent", reasoning))
                .build());
    assertThat(content.parts().orElseThrow()).containsExactly(Part.fromText("Answer"));
  }

  @Test
  void toLlmResponse_multipleCandidates_keepsOnlyFirstCandidate() {
    Generation firstChoice =
        new Generation(
            AssistantMessage.builder().content("first").properties(Map.of("index", 0)).build());
    Generation secondChoice =
        new Generation(
            AssistantMessage.builder().content("second").properties(Map.of("index", 1)).build());

    LlmResponse response =
        messageConverter.toLlmResponse(new ChatResponse(List.of(firstChoice, secondChoice)));

    assertThat(response.content().orElseThrow().parts().orElseThrow())
        .extracting(part -> part.text().orElseThrow())
        .containsExactly("first");
  }

  @Test
  void toLlmResponse_streamingThoughtThenToolCall_isCompleteNotPartial() {
    Generation thoughtGen =
        new Generation(
            AssistantMessage.builder()
                .content("thinking step")
                .properties(Map.of("isThought", true))
                .build());
    Generation toolCallGen =
        new Generation(
            AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("id_1", "function", "ping", "{}")))
                .build(),
            ChatGenerationMetadata.builder().finishReason("STOP").build());

    LlmResponse response =
        messageConverter.toLlmResponse(new ChatResponse(List.of(thoughtGen, toolCallGen)), true);

    assertThat(response.partial()).contains(false);
    assertThat(response.turnComplete()).contains(true);
    assertThat(response.finishReason()).contains(new FinishReason(FinishReason.Known.STOP));
  }

  @Test
  void toLlmResponse_firstGenerationWithoutOutput_keepsLaterGenerationsOfFirstCandidate() {
    Generation withoutOutput =
        new Generation(null, ChatGenerationMetadata.builder().finishReason("SAFETY").build());
    Generation withOutput =
        new Generation(
            AssistantMessage.builder().content("hello.").properties(Map.of("index", 0)).build());

    LlmResponse response =
        messageConverter.toLlmResponse(new ChatResponse(List.of(withoutOutput, withOutput)));

    assertThat(response.content().orElseThrow().parts().orElseThrow())
        .extracting(part -> part.text().orElseThrow())
        .containsExactly("hello.");
    assertThat(response.finishReason()).contains(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  void toLlmResponse_streamingGenerationWithoutOutput_doesNotThrow() {
    LlmResponse response =
        messageConverter.toLlmResponse(new ChatResponse(List.of(new Generation(null))), true);

    assertThat(response.partial()).contains(false);
    assertThat(response.content().orElseThrow().parts().orElseThrow()).isEmpty();
  }

  @Test
  void toAdkContent_toolCallArgumentsWithTrailingJson_throws() {
    AssistantMessage trailingJson =
        AssistantMessage.builder()
            .content("")
            .toolCalls(
                List.of(
                    new AssistantMessage.ToolCall(
                        "id_2", "function", "ping", "{\"a\":1}{\"b\":2}")))
            .build();

    assertThrows(
        MessageConversionException.class, () -> messageConverter.toAdkContent(trailingJson));
  }

  @Test
  void toLlmPrompt_openAiDefaults_sendsStrictOutputSchema() throws Exception {
    LlmRequest request =
        LlmRequest.builder()
            .config(
                GenerateContentConfig.builder()
                    .responseJsonSchema(
                        Map.of(
                            "type",
                            "object",
                            "properties",
                            Map.of(
                                "city",
                                Map.of("type", "string"),
                                "tempC",
                                Map.of("type", "number")),
                            "required",
                            List.of("city")))
                    .build())
            .build();

    ChatOptions openAiOptions =
        messageConverter
            .toLlmPrompt(request, OpenAiChatOptions.builder().model("gpt-4o").build())
            .getOptions();
    ChatOptions googleOptions =
        messageConverter
            .toLlmPrompt(request, GoogleGenAiChatOptions.builder().model("gemini").build())
            .getOptions();

    Map<?, ?> strictSchema =
        new ObjectMapper()
            .readValue(((StructuredOutputChatOptions) openAiOptions).getOutputSchema(), Map.class);
    Map<?, ?> googleSchema =
        new ObjectMapper()
            .readValue(((StructuredOutputChatOptions) googleOptions).getOutputSchema(), Map.class);
    assertThat(strictSchema.get("additionalProperties")).isEqualTo(false);
    assertThat(strictSchema.get("required")).isEqualTo(List.of("city", "tempC"));
    assertThat(googleSchema.containsKey("additionalProperties")).isFalse();
    assertThat(googleSchema.get("required")).isEqualTo(List.of("city"));
  }

  @Test
  void toLlmResponse_nonStopFinishReason_setsErrorCodeAndMessage() {
    Generation lengthGen =
        new Generation(
            new AssistantMessage("cut off"),
            ChatGenerationMetadata.builder().finishReason("length").build());
    Generation safetyGen =
        new Generation(
            new AssistantMessage(""),
            ChatGenerationMetadata.builder().finishReason("SAFETY").build());
    Generation stopGen =
        new Generation(
            new AssistantMessage("done."),
            ChatGenerationMetadata.builder().finishReason("stop").build());

    LlmResponse lengthResponse =
        messageConverter.toLlmResponse(new ChatResponse(List.of(lengthGen)));
    LlmResponse safetyResponse =
        messageConverter.toLlmResponse(new ChatResponse(List.of(safetyGen)));
    LlmResponse stopResponse = messageConverter.toLlmResponse(new ChatResponse(List.of(stopGen)));

    assertThat(lengthResponse.errorCode())
        .contains(new FinishReason(FinishReason.Known.MAX_TOKENS));
    assertThat(lengthResponse.errorMessage()).contains("Maximum tokens reached");
    assertThat(safetyResponse.errorCode()).contains(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(safetyResponse.errorMessage()).contains("Finished with SAFETY");
    assertThat(stopResponse.errorCode()).isEmpty();
    assertThat(stopResponse.errorMessage()).isEmpty();
  }

  @Test
  void toAdkContent_unknownMessageType_throwsIllegalArgumentException() {
    Message unknownMessage =
        new Message() {
          @Override
          public MessageType getMessageType() {
            return MessageType.SYSTEM;
          }

          @Override
          public String getText() {
            return "custom";
          }

          @Override
          public Map<String, Object> getMetadata() {
            return Map.of();
          }
        };

    assertThrows(
        IllegalArgumentException.class, () -> messageConverter.toAdkContent(unknownMessage));
  }

  @Test
  void toAdkContent_anthropicThinkingAndEmptyToolCallId_marksThoughtAndOmitsId() {
    AssistantMessage thinkingMessage =
        AssistantMessage.builder()
            .content("reasoning")
            .properties(Map.of("signature", "sig"))
            .build();
    AssistantMessage toolCallMessage =
        AssistantMessage.builder()
            .content("")
            .toolCalls(List.of(new AssistantMessage.ToolCall("", "function", "ping", "{}")))
            .build();

    Part thinkingPart = messageConverter.toAdkContent(thinkingMessage).parts().orElseThrow().get(0);
    FunctionCall functionCall =
        messageConverter
            .toAdkContent(toolCallMessage)
            .parts()
            .orElseThrow()
            .get(0)
            .functionCall()
            .orElseThrow();

    assertThat(thinkingPart.thought()).contains(true);
    assertThat(functionCall.id()).isEmpty();
    assertThat(functionCall.name()).contains("ping");
  }

  @Test
  void toLlmRequest_duplicateToolNames_throwsIllegalArgumentException() {
    ToolCallback weather =
        FunctionToolCallback.builder("get_weather", (Map<String, Object> args) -> "{}")
            .description("Weather")
            .inputType(Map.class)
            .build();
    Prompt prompt =
        new Prompt(
            List.of(new UserMessage("Weather?")),
            ToolCallingChatOptions.builder().toolCallbacks(List.of(weather, weather)).build());

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> messageConverter.toLlmRequest(prompt));

    assertThat(error).hasMessageContaining("Duplicate tool name: get_weather");
  }

  @Test
  void toLlmRequest_promptWithSystemMessagesToolsAndOptions_convertsAllFields() {
    LlmRequest originalRequest =
        LlmRequest.builder()
            .config(GenerateContentConfig.builder().temperature(0.5f).maxOutputTokens(500).build())
            .appendInstructions(List.of("System instruction"))
            .contents(
                List.of(
                    Content.builder()
                        .role("user")
                        .parts(List.of(Part.fromText("What is the weather in Paris?")))
                        .build()))
            .tools(Map.of("get_weather", testTool()))
            .build();
    OpenAiChatOptions defaultOptions = OpenAiChatOptions.builder().model("gpt-4o").build();
    Prompt prompt = messageConverter.toLlmPrompt(originalRequest, defaultOptions);

    LlmRequest convertedRequest = messageConverter.toLlmRequest(prompt);

    assertThat(convertedRequest.model()).contains("gpt-4o");
    assertThat(convertedRequest.getSystemInstructions()).containsExactly("System instruction");
    assertThat(convertedRequest.contents()).hasSize(1);
    assertThat(convertedRequest.contents().get(0).role()).contains("user");
    assertThat(convertedRequest.contents().get(0).parts().orElseThrow().get(0).text())
        .contains("What is the weather in Paris?");
    assertThat(convertedRequest.config()).isPresent();
    assertThat(convertedRequest.config().get().temperature()).contains(0.5f);
    assertThat(convertedRequest.config().get().maxOutputTokens()).contains(500);
    assertThat(convertedRequest.tools()).containsOnlyKeys("get_weather");
    assertThat(convertedRequest.config().get().tools().orElseThrow())
        .singleElement()
        .satisfies(
            tool ->
                assertThat(tool.functionDeclarations().orElseThrow())
                    .extracting(declaration -> declaration.name().orElseThrow())
                    .containsExactly("get_weather"));
  }

  @Test
  void toChatResponse_llmResponseWithContentFinishReasonUsageAndModel_roundTrips() {
    GenerateContentResponseUsageMetadata usage =
        GenerateContentResponseUsageMetadata.builder()
            .promptTokenCount(12)
            .candidatesTokenCount(18)
            .totalTokenCount(30)
            .cachedContentTokenCount(8)
            .build();
    LlmResponse originalResponse =
        LlmResponse.builder()
            .content(
                Content.builder()
                    .role("model")
                    .parts(List.of(Part.fromText("Paris is sunny.")))
                    .build())
            .finishReason(new FinishReason(FinishReason.Known.STOP))
            .usageMetadata(usage)
            .modelVersion("gemini-2.5-flash")
            .build();

    ChatResponse chatResponse = messageConverter.toChatResponse(originalResponse);
    LlmResponse roundTripped = messageConverter.toLlmResponse(chatResponse);

    assertThat(chatResponse.getResults()).hasSize(1);
    assertThat(chatResponse.getResult().getOutput().getText()).isEqualTo("Paris is sunny.");
    assertThat(chatResponse.getResult().getMetadata().getFinishReason()).isEqualTo("STOP");
    assertThat(chatResponse.getMetadata().getModel()).isEqualTo("gemini-2.5-flash");
    assertThat(chatResponse.getMetadata().getUsage().getTotalTokens()).isEqualTo(30);
    assertThat(chatResponse.getMetadata().getUsage().getCacheReadInputTokens()).isEqualTo(8L);

    assertThat(roundTripped.content()).isEqualTo(originalResponse.content());
    assertThat(roundTripped.finishReason()).contains(new FinishReason(FinishReason.Known.STOP));
    assertThat(roundTripped.modelVersion()).contains("gemini-2.5-flash");
    assertThat(roundTripped.usageMetadata()).contains(usage);
  }

  @Test
  void toChatResponse_nullOrFinishReasonOnlyResponse_preservesFinishReason() {
    LlmResponse safetyBlockedResponse =
        LlmResponse.builder().finishReason(new FinishReason(FinishReason.Known.SAFETY)).build();

    ChatResponse fromNull = messageConverter.toChatResponse(null);
    ChatResponse fromSafety = messageConverter.toChatResponse(safetyBlockedResponse);

    assertThat(fromNull.getResults()).isEmpty();
    assertThat(fromSafety.getResults()).hasSize(1);
    assertThat(fromSafety.getResult().getMetadata().getFinishReason()).isEqualTo("SAFETY");
  }

  @Test
  void toLlmResponse_finishReasonsAndMultiGeneration_mapsFinishReasonsAndMergesParts() {
    Generation maxTokensGen =
        new Generation(
            new AssistantMessage("truncated"),
            ChatGenerationMetadata.builder().finishReason("length").build());
    Generation safetyGen =
        new Generation(
            new AssistantMessage(""),
            ChatGenerationMetadata.builder().finishReason("content_filter").build());
    Generation recitationGen =
        new Generation(
            new AssistantMessage(""),
            ChatGenerationMetadata.builder().finishReason("recitation").build());
    Generation unknownGen =
        new Generation(
            new AssistantMessage(""),
            ChatGenerationMetadata.builder().finishReason("custom_provider_reason").build());
    Generation thoughtGen =
        new Generation(
            AssistantMessage.builder()
                .content("thinking step")
                .properties(Map.of("isThought", true))
                .build());
    Generation toolCallGen =
        new Generation(
            AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("id_1", "function", "ping", "")))
                .build(),
            ChatGenerationMetadata.builder().finishReason("STOP").build());

    LlmResponse maxTokensResp =
        messageConverter.toLlmResponse(new ChatResponse(List.of(maxTokensGen)));
    LlmResponse safetyResp = messageConverter.toLlmResponse(new ChatResponse(List.of(safetyGen)));
    LlmResponse recitationResp =
        messageConverter.toLlmResponse(new ChatResponse(List.of(recitationGen)));
    LlmResponse unknownResp = messageConverter.toLlmResponse(new ChatResponse(List.of(unknownGen)));
    LlmResponse mergedResp =
        messageConverter.toLlmResponse(new ChatResponse(List.of(thoughtGen, toolCallGen)));

    assertThat(maxTokensResp.finishReason())
        .contains(new FinishReason(FinishReason.Known.MAX_TOKENS));
    assertThat(safetyResp.finishReason()).contains(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(recitationResp.finishReason())
        .contains(new FinishReason(FinishReason.Known.RECITATION));
    assertThat(unknownResp.finishReason()).contains(new FinishReason(FinishReason.Known.OTHER));

    List<Part> mergedParts = mergedResp.content().orElseThrow().parts().orElseThrow();
    assertThat(mergedParts).hasSize(2);
    assertThat(mergedParts.get(0).text()).contains("thinking step");
    assertThat(mergedParts.get(0).thought()).contains(true);
    assertThat(mergedParts.get(1).functionCall().orElseThrow().name()).contains("ping");
    assertThat(mergedParts.get(1).functionCall().orElseThrow().args()).contains(Map.of());
    assertThat(mergedResp.finishReason()).contains(new FinishReason(FinishReason.Known.STOP));
  }

  @Test
  void toSpringAiMessages_assistantContentWithThoughtAndIdlessFunctionCall_separatesReasoning() {
    Content assistantContent =
        Content.builder()
            .role("model")
            .parts(
                List.of(
                    Part.builder().text("internal thought").thought(true).build(),
                    Part.fromText("Visible answer."),
                    Part.builder()
                        .functionCall(FunctionCall.builder().name("ping").args(Map.of()).build())
                        .build()))
            .build();

    List<Message> messages = messageConverter.toSpringAiMessages(assistantContent);

    assertThat(messages).hasSize(1);
    AssistantMessage assistantMessage = (AssistantMessage) messages.get(0);
    assertThat(assistantMessage.getText()).isEqualTo("Visible answer.");
    assertThat(assistantMessage.getMetadata())
        .containsEntry("reasoningContent", "internal thought");
    assertThat(assistantMessage.getToolCalls()).hasSize(1);
    assertThat(assistantMessage.getToolCalls().get(0).id()).isEmpty();
  }
}
