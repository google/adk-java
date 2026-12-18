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

package com.google.adk.events;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.adk.models.CacheMetadata;
import com.google.adk.workflow.NodeInfo;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.CodeExecutionResult;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.Transcription;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class EventTest {

  private static final FunctionCall FUNCTION_CALL =
      FunctionCall.builder().name("function_name").args(ImmutableMap.of("key", "value")).build();
  private static final Content CONTENT =
      Content.builder()
          .parts(ImmutableList.of(Part.builder().functionCall(FUNCTION_CALL).build()))
          .build();
  private static final EventActions EVENT_ACTIONS =
      EventActions.builder()
          .skipSummarization(true)
          .stateDelta(new ConcurrentHashMap<>(ImmutableMap.of("key", "value")))
          .artifactDelta(new ConcurrentHashMap<>(ImmutableMap.of("artifact_key", 1)))
          .transferToAgent("agent_id")
          .escalate(true)
          .requestedAuthConfigs(
              new ConcurrentHashMap<>(
                  ImmutableMap.of(
                      "auth_config_key",
                      new ConcurrentHashMap<>(ImmutableMap.of("auth_key", "auth_value")))))
          .build();
  private static final NodeInfo NODE_INFO =
      NodeInfo.builder().path("wf@1/a@1").outputFor(ImmutableList.of("wf@1/a@1")).build();

  private static final Event EVENT =
      Event.builder()
          .id("event_id")
          .invocationId("invocation_id")
          .author("agent")
          .content(CONTENT)
          .actions(EVENT_ACTIONS)
          .longRunningToolIds(ImmutableSet.of("tool_id"))
          .partial(true)
          .turnComplete(true)
          .errorCode(new FinishReason("error_code"))
          .errorMessage("error_message")
          .finishReason(new FinishReason("finish_reason"))
          .usageMetadata(
              GenerateContentResponseUsageMetadata.builder()
                  .promptTokenCount(10)
                  .candidatesTokenCount(20)
                  .totalTokenCount(30)
                  .build())
          .avgLogprobs(0.5)
          .interrupted(true)
          .timestamp(123456789L)
          .modelVersion("model_version")
          .build();

  @Test
  public void event_builder_works() {
    assertThat(EVENT.functionCalls()).containsExactly(FUNCTION_CALL);
    assertThat(EVENT.functionResponses()).isEmpty();
    assertThat(EVENT.longRunningToolIds().get()).containsExactly("tool_id");
    assertThat(EVENT.partial().get()).isTrue();
    assertThat(EVENT.turnComplete().get()).isTrue();
    assertThat(EVENT.errorCode()).hasValue(new FinishReason("error_code"));
    assertThat(EVENT.errorMessage()).hasValue("error_message");
    assertThat(EVENT.finishReason()).hasValue(new FinishReason("finish_reason"));
    assertThat(EVENT.usageMetadata())
        .hasValue(
            GenerateContentResponseUsageMetadata.builder()
                .promptTokenCount(10)
                .candidatesTokenCount(20)
                .totalTokenCount(30)
                .build());
    assertThat(EVENT.avgLogprobs()).hasValue(0.5);
    assertThat(EVENT.interrupted()).hasValue(true);
    assertThat(EVENT.timestamp()).isEqualTo(123456789L);
    assertThat(EVENT.actions()).isEqualTo(EVENT_ACTIONS);
    assertThat(EVENT.modelVersion()).hasValue("model_version");
  }

  @Test
  public void event_builder_fills_default_actions() {
    Event event =
        Event.builder().id("event_id").invocationId("invocation_id").author("agent").build();
    assertThat(event.id()).isEqualTo("event_id");
    assertThat(event.invocationId()).isEqualTo("invocation_id");
    assertThat(event.author()).isEqualTo("agent");
    assertThat(event.actions()).isEqualTo(EventActions.builder().build());
  }

  @Test
  public void event_builder_fills_default_timestamp() {
    long before = Instant.now().toEpochMilli();
    Event event =
        Event.builder().id("event_id").invocationId("invocation_id").author("agent").build();
    long after = Instant.now().toEpochMilli();
    assertThat(event.timestamp()).isAtLeast(before);
    assertThat(event.timestamp()).isAtMost(after);
  }

  @Test
  public void event_toBuilder_preserves_zero_timestamp() {
    Event event =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(0L)
            .build();

    Event copy = event.toBuilder().build();

    assertThat(copy.timestamp()).isEqualTo(0L);
  }

  @Test
  public void event_equals_works() {
    Event event1 =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .build();
    Event event2 =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .build();

    assertThat(event1).isEqualTo(event2);
  }

  @Test
  public void event_hashcode_works() {
    Event event1 =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .build();
    Event event2 =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .build();

    assertThat(event1.hashCode()).isEqualTo(event2.hashCode());
  }

  @Test
  public void event_hashcode_works_with_map() {
    Event event1 =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .build();
    Event event2 =
        Event.builder()
            .id("event_id_2")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .build();

    ImmutableMap<Event, String> map = ImmutableMap.of(event1, "e1", event2, "e2");
    assertThat(map).containsEntry(event1, "e1");
    assertThat(map).containsEntry(event2, "e2");
  }

  @Test
  public void event_json_serialization_works() throws Exception {
    String json = EVENT.toJson();
    Event deserializedEvent = Event.fromJson(json);
    assertThat(deserializedEvent).isEqualTo(EVENT);
  }

  @Test
  public void toBuilder_copiesOutputAndNodeInfo() {
    Event event =
        EVENT.toBuilder().output(ImmutableMap.of("answer", 42)).nodeInfo(NODE_INFO).build();

    assertThat(event.toBuilder().build()).isEqualTo(event);
  }

  @Test
  public void outputAndNodeInfo_roundTripThroughJson() {
    Event event =
        EVENT.toBuilder().output(ImmutableMap.of("answer", 42)).nodeInfo(NODE_INFO).build();

    assertThat(Event.fromJson(event.toJson())).isEqualTo(event);
  }

  @Test
  public void fromJson_readsContentOutputInItsJsonForm() {
    Event event = EVENT.toBuilder().output(CONTENT).build();

    assertThat(Event.fromJson(event.toJson()).output().orElseThrow()).isInstanceOf(Map.class);
  }

  @Test
  public void outputAndNodeInfo_absentByDefault() {
    assertThat(EVENT.output()).isEmpty();
    assertThat(EVENT.nodeInfo()).isEmpty();
  }

  @Test
  public void toJson_omitsAbsentOutputAndNodeInfo() {
    String json = EVENT.toJson();

    assertThat(json).doesNotContain("\"output\"");
    assertThat(json).doesNotContain("\"nodeInfo\"");
  }

  @Test
  public void fromJson_keepsAnEmptyNodeInfo() {
    Event event =
        Event.fromJson(
            eventJsonWithNodeInfo("{\"path\":\"\",\"outputFor\":null,\"messageAsOutput\":null}"));

    assertThat(event.nodeInfo()).hasValue(NodeInfo.builder().build());
  }

  @Test
  public void fromJson_readsNullNodeInfoAsAbsent() {
    Event event = Event.fromJson(eventJsonWithNodeInfo("null"));

    assertThat(event.nodeInfo()).isEmpty();
  }

  @Test
  public void json_roundTripsAnEmptyNodeInfo() {
    Event event =
        Event.builder().id("event_id").author("agent").nodeInfo(NodeInfo.builder().build()).build();

    assertThat(Event.fromJson(event.toJson())).isEqualTo(event);
  }

  @Test
  public void nodeName_isTheEmittingNodesName() {
    Event event = EVENT.toBuilder().nodeInfo(NodeInfo.builder().path("wf@1/a@2").build()).build();

    assertThat(event.nodeName()).hasValue("a");
  }

  @Test
  public void nodeName_emptyOutsideAWorkflow() {
    assertThat(EVENT.nodeName()).isEmpty();
    assertThat(EVENT.toBuilder().nodeInfo(NodeInfo.builder().build()).build().nodeName()).isEmpty();
  }

  @Test
  public void nodeName_emptyForAgentStateAndEndOfAgentEvents() {
    Event endOfAgent =
        EVENT.toBuilder()
            .nodeInfo(NODE_INFO)
            .actions(EventActions.builder().endOfAgent(true).build())
            .build();
    Event agentState =
        EVENT.toBuilder()
            .nodeInfo(NODE_INFO)
            .actions(EventActions.builder().agentState(ImmutableMap.of()).build())
            .build();

    assertThat(endOfAgent.nodeName()).isEmpty();
    assertThat(agentState.nodeName()).isEmpty();
  }

  @Test
  public void event_builder_with_transcriptions_works() {
    Transcription inputTranscription =
        Transcription.builder().text("user said hello").finished(true).build();
    Transcription outputTranscription =
        Transcription.builder().text("model said hi").finished(false).build();
    Event event =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .inputTranscription(inputTranscription)
            .outputTranscription(outputTranscription)
            .build();

    assertThat(event.inputTranscription()).hasValue(inputTranscription);
    assertThat(event.outputTranscription()).hasValue(outputTranscription);
  }

  @Test
  public void event_transcriptions_empty_by_default() {
    Event event =
        Event.builder().id("event_id").invocationId("invocation_id").author("agent").build();

    assertThat(event.inputTranscription()).isEmpty();
    assertThat(event.outputTranscription()).isEmpty();
  }

  @Test
  public void event_equals_differentiates_transcriptions() {
    Transcription transcription = Transcription.builder().text("hello").finished(true).build();
    Event eventWithTranscription =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .inputTranscription(transcription)
            .build();
    Event eventWithoutTranscription =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .build();

    assertThat(eventWithTranscription).isNotEqualTo(eventWithoutTranscription);
  }

  @Test
  public void event_json_serialization_with_transcriptions_works() throws Exception {
    Transcription inputTranscription =
        Transcription.builder().text("user said hello").finished(true).build();
    Transcription outputTranscription =
        Transcription.builder().text("model said hi").finished(false).build();
    Event event =
        Event.builder()
            .id("event_id")
            .invocationId("invocation_id")
            .author("agent")
            .timestamp(123456789L)
            .inputTranscription(inputTranscription)
            .outputTranscription(outputTranscription)
            .build();

    String json = event.toJson();
    Event deserialized = Event.fromJson(json);

    assertThat(deserialized).isEqualTo(event);
    assertThat(deserialized.inputTranscription()).hasValue(inputTranscription);
    assertThat(deserialized.outputTranscription()).hasValue(outputTranscription);
  }

  @Test
  public void event_cacheMetadata_survivesJsonAndToBuilder() {
    CacheMetadata cacheMetadata =
        CacheMetadata.builder()
            .fingerprint("abc123")
            .contentsCount(2)
            .cacheName("cachedContents/42")
            .expireTime(Instant.ofEpochSecond(2_000_000_000L, 500_000_000))
            .invocationsUsed(3)
            .createdAt(Instant.ofEpochSecond(1_999_998_200L))
            .build();
    Event event = EVENT.toBuilder().cacheMetadata(cacheMetadata).build();

    assertThat(event.cacheMetadata()).hasValue(cacheMetadata);
    assertThat(event.toBuilder().build()).isEqualTo(event);
    assertThat(Event.fromJson(event.toJson()).cacheMetadata()).hasValue(cacheMetadata);
    assertThat(event).isNotEqualTo(EVENT);
    assertThat(event.hashCode()).isNotEqualTo(EVENT.hashCode());
  }

  @Test
  public void event_cacheMetadata_emptyByDefault() {
    assertThat(EVENT.cacheMetadata()).isEmpty();
    assertThat(EVENT.toJson()).doesNotContain("cacheMetadata");
  }

  @Test
  public void event_isolationScope_survivesJsonAndToBuilder() {
    Event event = EVENT.toBuilder().isolationScope("wf@1/task@1").build();

    assertThat(event.isolationScope()).hasValue("wf@1/task@1");
    assertThat(event.toBuilder().build()).isEqualTo(event);
    assertThat(Event.fromJson(event.toJson())).isEqualTo(event);
    assertThat(event).isNotEqualTo(EVENT);
    assertThat(event.hashCode()).isNotEqualTo(EVENT.hashCode());
  }

  @Test
  public void event_isolationScope_emptyByDefault() {
    assertThat(EVENT.isolationScope()).isEmpty();
    assertThat(EVENT.toJson()).doesNotContain("isolationScope");
  }

  @Test
  public void fromJson_readsIsolationScope() {
    Event event =
        Event.fromJson("{\"id\":\"event_id\",\"author\":\"agent\",\"isolationScope\":\"fc-1\"}");

    assertThat(event.isolationScope()).hasValue("fc-1");
  }

  @Test
  public void finalResponse_returnsTrueIfNoToolCalls() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromText("hello")))
            .build();
    assertThat(event.finalResponse()).isTrue();
  }

  @Test
  public void finalResponse_returnsFalseIfToolCalls() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromFunctionCall("tool", ImmutableMap.of("k", "v"))))
            .build();
    assertThat(event.finalResponse()).isFalse();
  }

  @Test
  public void finalResponse_isTrueForEventWithTextContent() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromText("hello")))
            .build();
    assertThat(event.finalResponse()).isTrue();
  }

  @Test
  public void finalResponse_isTrueForEventWithToolCallAndLongRunningToolId() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromFunctionCall("tool", ImmutableMap.of("k", "v"))))
            .longRunningToolIds(ImmutableSet.of("tool1"))
            .build();
    // A pending long-running tool call ends the invocation, so the event is a final response.
    assertThat(event.finalResponse()).isTrue();
  }

  @Test
  public void finalResponse_returnsTrueIfSkipSummarization() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromFunctionCall("tool", ImmutableMap.of("k", "v"))))
            .actions(EventActions.builder().skipSummarization(true).build())
            .build();
    assertThat(event.finalResponse()).isTrue();
  }

  @Test
  public void finalResponse_isTrueForErrorEvent() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromText("hello")))
            .errorCode(new FinishReason("SOME_ERROR"))
            .errorMessage("Something went wrong")
            .build();
    assertThat(event.finalResponse()).isTrue();
  }

  @Test
  public void finalResponse_isTrueForErrorEventWithFunctionResponse() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(
                Content.fromParts(Part.fromFunctionResponse("tool", ImmutableMap.of("k", "v"))))
            .errorCode(new FinishReason("SOME_ERROR"))
            .errorMessage("Something went wrong")
            .build();
    assertThat(event.finalResponse()).isTrue();
  }

  @Test
  public void finalResponse_isFalseForErrorEventWithFunctionCall() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromFunctionCall("tool", ImmutableMap.of("k", "v"))))
            .errorCode(new FinishReason("SOME_ERROR"))
            .errorMessage("Something went wrong")
            .build();
    assertThat(event.finalResponse()).isFalse();
  }

  @Test
  public void finalResponse_isFalseForPartialErrorEvent() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(Content.fromParts(Part.fromText("hello")))
            .errorCode(new FinishReason("SOME_ERROR"))
            .errorMessage("Something went wrong")
            .partial(true)
            .build();
    assertThat(event.finalResponse()).isFalse();
  }

  @Test
  public void finalResponse_isFalseForFunctionResponse() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(
                Content.fromParts(Part.fromFunctionResponse("tool", ImmutableMap.of("k", "v"))))
            .build();
    assertThat(event.finalResponse()).isFalse();
  }

  @Test
  public void finalResponse_isFalseForTrailingCodeExecutionResult() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(
                Content.fromParts(
                    Part.fromText("hello"),
                    Part.builder()
                        .codeExecutionResult(
                            CodeExecutionResult.builder().outcome("OK").output("42").build())
                        .build()))
            .build();
    assertThat(event.finalResponse()).isFalse();
  }

  @Test
  public void finalResponse_isTrueForErrorEventWithTrailingCodeExecutionResult() {
    Event event =
        Event.builder()
            .id("e1")
            .invocationId("i1")
            .author("agent")
            .content(
                Content.fromParts(
                    Part.fromText("hello"),
                    Part.builder()
                        .codeExecutionResult(
                            CodeExecutionResult.builder().outcome("OK").output("42").build())
                        .build()))
            .errorCode(new FinishReason("SOME_ERROR"))
            .errorMessage("Something went wrong")
            .build();
    assertThat(event.finalResponse()).isTrue();
  }

  @Test
  public void functionCallsAndResponses_emptyAndNonFunctionEvents_returnEmptyImmutableLists() {
    Event emptyContent = Event.builder().id("e1").author("agent").build();
    Event noParts =
        Event.builder()
            .id("e2")
            .author("agent")
            .content(Content.builder().role("model").build())
            .build();
    Event emptyParts =
        Event.builder()
            .id("e3")
            .author("agent")
            .content(Content.builder().role("model").parts(ImmutableList.of()).build())
            .build();
    Event textOnly =
        Event.builder()
            .id("e4")
            .author("agent")
            .content(Content.fromParts(Part.fromText("hello")))
            .build();
    Event thoughtOnly =
        Event.builder()
            .id("e5")
            .author("agent")
            .content(Content.fromParts(Part.builder().text("thinking").thought(true).build()))
            .build();

    FunctionResponse dummyResponse = FunctionResponse.builder().name("tool").build();
    for (Event event : ImmutableList.of(emptyContent, noParts, emptyParts, textOnly, thoughtOnly)) {
      ImmutableList<FunctionCall> calls = event.functionCalls();
      ImmutableList<FunctionResponse> responses = event.functionResponses();
      assertThat(calls).isEmpty();
      assertThat(responses).isEmpty();
      assertImmutable(calls, FUNCTION_CALL);
      assertImmutable(responses, dummyResponse);
    }
  }

  @Test
  public void functionCallsAndResponses_singleAndMixedWithThought_preserveOrderAndImmutability() {
    FunctionCall fc1 = FunctionCall.builder().id("c1").name("tool1").build();
    FunctionCall fc2 = FunctionCall.builder().id("c2").name("tool2").build();
    FunctionResponse fr1 = FunctionResponse.builder().id("c1").name("tool1").build();
    FunctionResponse fr2 = FunctionResponse.builder().id("c2").name("tool2").build();

    Event singleCall =
        Event.builder()
            .id("e1")
            .author("agent")
            .content(Content.fromParts(Part.builder().functionCall(fc1).build()))
            .build();
    ImmutableList<FunctionCall> singleCallResult = singleCall.functionCalls();
    assertThat(singleCallResult).containsExactly(fc1);
    assertThat(singleCall.functionResponses()).isEmpty();
    assertImmutable(singleCallResult, fc2);

    Event singleResponse =
        Event.builder()
            .id("e2")
            .author("user")
            .content(Content.fromParts(Part.builder().functionResponse(fr1).build()))
            .build();
    ImmutableList<FunctionResponse> singleResponseResult = singleResponse.functionResponses();
    assertThat(singleResponse.functionCalls()).isEmpty();
    assertThat(singleResponseResult).containsExactly(fr1);
    assertImmutable(singleResponseResult, fr2);

    Event mixed =
        Event.builder()
            .id("e3")
            .author("agent")
            .content(
                Content.fromParts(
                    Part.builder().text("reasoning").thought(true).build(),
                    Part.fromText("calling tools"),
                    Part.builder().thought(true).functionCall(fc1).build(),
                    Part.builder().functionResponse(fr1).build(),
                    Part.fromText("more text"),
                    Part.builder().functionCall(fc2).build(),
                    Part.builder().functionResponse(fr2).build()))
            .build();

    ImmutableList<FunctionCall> calls = mixed.functionCalls();
    ImmutableList<FunctionResponse> responses = mixed.functionResponses();
    assertThat(calls).containsExactly(fc1, fc2).inOrder();
    assertThat(responses).containsExactly(fr1, fr2).inOrder();
    assertImmutable(calls, fc1);
    assertImmutable(responses, fr1);
  }

  private static <T> void assertImmutable(List<T> list, T element) {
    assertThrows(UnsupportedOperationException.class, () -> list.add(element));
  }

  private static String eventJsonWithNodeInfo(String nodeInfoJson) {
    return "{\"id\":\"event_id\",\"author\":\"agent\",\"nodeInfo\":" + nodeInfoJson + "}";
  }
}
