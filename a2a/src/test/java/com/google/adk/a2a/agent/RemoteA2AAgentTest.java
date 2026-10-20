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

package com.google.adk.a2a.agent;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.adk.JsonBaseModel;
import com.google.adk.a2a.common.A2AMetadata;
import com.google.adk.a2a.converters.EventConverter;
import com.google.adk.a2a.converters.PartConverter;
import com.google.adk.a2a.converters.RecordingLogs;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.CallbackContext;
import com.google.adk.agents.Callbacks;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.RunConfig;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.plugins.PluginManager;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.MoreCollectors;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.a2a.client.Client;
import io.a2a.client.ClientEvent;
import io.a2a.client.MessageEvent;
import io.a2a.client.TaskEvent;
import io.a2a.client.TaskUpdateEvent;
import io.a2a.spec.A2AClientException;
import io.a2a.spec.AgentCapabilities;
import io.a2a.spec.AgentCard;
import io.a2a.spec.Artifact;
import io.a2a.spec.DataPart;
import io.a2a.spec.FilePart;
import io.a2a.spec.FileWithBytes;
import io.a2a.spec.FileWithUri;
import io.a2a.spec.Message;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.Task;
import io.a2a.spec.TaskArtifactUpdateEvent;
import io.a2a.spec.TaskState;
import io.a2a.spec.TaskStatus;
import io.a2a.spec.TaskStatusUpdateEvent;
import io.a2a.spec.TextPart;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExternalResource;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;
import org.slf4j.event.Level;

@RunWith(JUnit4.class)
public final class RemoteA2AAgentTest {

  private static final ImmutableMap<String, Object> AUTH_CONFIG =
      ImmutableMap.of("authScheme", "oauth2", "rawAuthCredential", "secret");
  private static final String PEER_SECRET = "PEER-SECRET-8e4f";

  @Rule public final ExternalResource logs = RecordingLogs.rule();

  private Client mockClient;
  private AgentCard agentCard;
  private InvocationContext invocationContext;
  private Session session;

  @Before
  public void setUp() {
    mockClient = mock(Client.class);
    agentCard =
        new AgentCard.Builder()
            .name("remote-agent")
            .description("Remote Agent")
            .version("1.0.0")
            .url("http://example.com")
            .capabilities(new AgentCapabilities.Builder().streaming(true).build())
            .defaultInputModes(ImmutableList.of("text"))
            .defaultOutputModes(ImmutableList.of("text"))
            .skills(ImmutableList.of())
            .build();

    when(mockClient.getAgentCard()).thenReturn(agentCard);

    session =
        Session.builder("session-1")
            .appName("demo")
            .userId("user")
            .events(
                ImmutableList.of(
                    Event.builder()
                        .id("event-1")
                        .author("user")
                        .content(
                            Content.builder()
                                .role("user")
                                .parts(ImmutableList.of(Part.builder().text("Hello").build()))
                                .build())
                        .build()))
            .build();

    invocationContext =
        InvocationContext.builder()
            .sessionService(new InMemorySessionService())
            .artifactService(new InMemoryArtifactService())
            .pluginManager(new PluginManager())
            .invocationId("invocation-1")
            .agent(new TestAgent())
            .session(session)
            .runConfig(RunConfig.builder().build())
            .endInvocation(false)
            .build();
  }

  @Test
  public void runAsync_withoutMetadataProvider_doesNotForwardSessionState() {
    session.state().put("user_id", "customer-42");
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    var unused = createAgent().runAsync(invocationContext).toList().blockingGet();

    assertThat(captureSentMessage().getMetadata()).isNull();
  }

  @Test
  public void runAsync_metadataProvider_receivesCompleteMessageAndInvocation() {
    AtomicInteger calls = new AtomicInteger();
    session.state().put("user_id", "customer-42");
    session.state().put("private_key", "not-forwarded");
    RemoteA2AAgent agent =
        getAgentBuilder()
            .requestMetadataProvider(
                (context, message) -> {
                  calls.incrementAndGet();
                  assertThat(context.invocationId()).isEqualTo(invocationContext.invocationId());
                  assertThat(context.session()).isSameInstanceAs(session);
                  assertThat(context.agent()).isInstanceOf(RemoteA2AAgent.class);
                  assertThat(message.getMessageId()).isNotEmpty();
                  assertThat(message.getRole()).isEqualTo(Message.Role.USER);
                  assertThat(((TextPart) message.getParts().get(0)).getText()).isEqualTo("Hello");
                  return Map.of("user_id", context.session().state().get("user_id"));
                })
            .build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    var unused = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(calls.get()).isEqualTo(1);
    assertThat(captureSentMessage().getMetadata()).containsExactly("user_id", "customer-42");
  }

  @Test
  public void runAsync_metadataProvider_preservesFunctionCallTaskAndContext() {
    InvocationContext followup =
        answerContext(
            functionCall("lookup", "call-1"),
            ImmutableList.of(
                metadata("a2a:task_id", "task-42"), metadata("a2a:context_id", "context-42")),
            functionResponse("lookup", "call-1", ImmutableMap.of("result", "found")));
    RemoteA2AAgent agent =
        getAgentBuilder()
            .requestMetadataProvider(
                (context, message) -> {
                  assertThat(message.getTaskId()).isEqualTo("task-42");
                  assertThat(message.getContextId()).isEqualTo("context-42");
                  return Map.of("selected", true);
                })
            .build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    var unused = agent.runAsync(followup).toList().blockingGet();

    Message sent = captureSentMessage();
    assertThat(sent.getTaskId()).isEqualTo("task-42");
    assertThat(sent.getContextId()).isEqualTo("context-42");
    assertThat(sent.getMetadata()).containsExactly("selected", true);
  }

  @Test
  public void runAsync_metadataProvider_isEvaluatedForEachInvocation() {
    RemoteA2AAgent agent =
        getAgentBuilder()
            .requestMetadataProvider(
                (context, message) -> Map.of("user_id", context.session().state().get("user_id")))
            .build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));
    session.state().put("user_id", "first");
    var first = agent.runAsync(invocationContext).toList().blockingGet();
    session.state().put("user_id", "second");
    var second = agent.runAsync(invocationContext).toList().blockingGet();

    ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient, times(2))
        .sendMessage(captor.capture(), any(List.class), any(Consumer.class), any());
    assertThat(captor.getAllValues().get(0).getMetadata()).containsExactly("user_id", "first");
    assertThat(captor.getAllValues().get(1).getMetadata()).containsExactly("user_id", "second");
  }

  @Test
  public void runAsync_metadataProviderNullResult_leavesMetadataUnset() {
    RemoteA2AAgent agent =
        getAgentBuilder().requestMetadataProvider((context, message) -> null).build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    var unused = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(captureSentMessage().getMetadata()).isNull();
  }

  @Test
  public void runAsync_metadataProviderEmptyResult_preservesEmptyMap() {
    RemoteA2AAgent agent =
        getAgentBuilder().requestMetadataProvider((context, message) -> Map.of()).build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    var unused = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(captureSentMessage().getMetadata()).isEmpty();
  }

  @Test
  public void runAsync_metadataProviderResult_isCopiedAndAllowsJsonNull() {
    Map<String, Object> metadata = new HashMap<>();
    metadata.put("optional", null);
    metadata.put("nested", Map.of("roles", List.of("reader")));
    RemoteA2AAgent agent =
        getAgentBuilder().requestMetadataProvider((context, message) -> metadata).build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    var unused = agent.runAsync(invocationContext).toList().blockingGet();
    metadata.put("unexpected", "later");

    assertThat(captureSentMessage().getMetadata())
        .containsExactly("optional", null, "nested", Map.of("roles", List.of("reader")));
  }

  @Test
  public void runAsync_metadataProviderFailure_abortsSend() {
    IllegalStateException failure = new IllegalStateException("provider failure");
    RemoteA2AAgent agent =
        getAgentBuilder()
            .requestMetadataProvider(
                (context, message) -> {
                  throw failure;
                })
            .build();

    agent.runAsync(invocationContext).test().assertError(failure);

    verify(mockClient, times(0)).sendMessage(any(), any(List.class), any(Consumer.class), any());
  }

  @Test
  public void runAsync_metadataSurvivesSdkJsonRoundTripWithoutBecomingRequestMetadata()
      throws Exception {
    Map<String, Object> selected = Map.of("user_id", "customer-42", "roles", List.of("reader"));
    RemoteA2AAgent agent =
        getAgentBuilder().requestMetadataProvider((context, message) -> selected).build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));
    var unused = agent.runAsync(invocationContext).toList().blockingGet();
    MessageSendParams params =
        new MessageSendParams.Builder()
            .message(captureSentMessage())
            .metadata(Map.of("request_key", "unchanged"))
            .build();
    var mapper = JsonBaseModel.getMapper();

    MessageSendParams received =
        mapper.readValue(mapper.writeValueAsString(params), MessageSendParams.class);

    assertThat(received.message().getMetadata()).isEqualTo(selected);
    assertThat(received.metadata()).containsExactly("request_key", "unchanged");
    assertThat(((TextPart) received.message().getParts().get(0)).getText()).isEqualTo("Hello");
  }

  @Test
  public void runAsync_clearedMetadataProvider_keepsDefaultBehavior() {
    RemoteA2AAgent agent =
        getAgentBuilder()
            .requestMetadataProvider((context, message) -> Map.of("unused", true))
            .requestMetadataProvider(null)
            .build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    var unused = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(captureSentMessage().getMetadata()).isNull();
  }

  @Test
  public void runAsync_emptySession_doesNotEvaluateMetadataProvider() {
    A2ARequestMetadataProvider provider = mock(A2ARequestMetadataProvider.class);
    RemoteA2AAgent agent = getAgentBuilder().requestMetadataProvider(provider).build();
    Session empty =
        Session.builder("empty").appName("demo").userId("user").events(List.of()).build();

    assertThat(
            agent
                .runAsync(invocationContext.toBuilder().session(empty).build())
                .toList()
                .blockingGet())
        .isEmpty();

    verifyNoInteractions(provider);
    verify(mockClient, times(0)).sendMessage(any(), any(List.class), any(Consumer.class), any());
  }

  @SuppressWarnings("unchecked")
  private Message captureSentMessage() {
    ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient).sendMessage(captor.capture(), any(List.class), any(Consumer.class), any());
    return captor.getValue();
  }

  @Test
  public void createAgent_streaming_false_returnsNonStreamingAgent() {
    // With streaming false, the agent should not stream even if the AgentCard supports streaming.
    RemoteA2AAgent agent = getAgentBuilder().streaming(false).build();
    assertThat(agent.isStreaming()).isFalse();
  }

  @Test
  public void createAgent_streaming_true_returnsStreamingAgent() {
    // With streaming true, the agent should support streaming if the AgentCard supports streaming.
    RemoteA2AAgent agent = getAgentBuilder().streaming(true).build();
    assertThat(agent.isStreaming()).isTrue();
  }

  @Test
  public void runAsync_withUnconvertiblePartInStream_skipsItAndCompletes() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Hello", true, false), agentCard);
          TaskStatus working =
              new TaskStatus(
                  TaskState.WORKING,
                  new Message.Builder()
                      .role(Message.Role.AGENT)
                      .parts(
                          ImmutableList.of(
                              new FilePart(new FileWithBytes("text/plain", "bad.txt", "!!!"))))
                      .build(),
                  null);
          consumer.accept(
              new TaskUpdateEvent(
                  new Task.Builder().id("task-1").contextId("context-1").status(working).build(),
                  new TaskStatusUpdateEvent.Builder()
                      .taskId("task-1")
                      .contextId("context-1")
                      .status(working)
                      .isFinal(false)
                      .build()),
              agentCard);
          consumer.accept(createFinalEvent("Done"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(3);
    assertText(events.get(0), "Hello");
    assertText(events.get(1), "Hello");
    assertAggregated(events.get(1));
    assertText(events.get(2), "Done");
  }

  @Test
  public void runAsync_aggregatesPartialEvents() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
          consumer.accept(createPartialEvent("World!", true, false), agentCard);
          consumer.accept(createFinalEvent("Final artifact content"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(4);
    assertText(events.get(0), "Hello ");
    assertNotAggregated(events.get(0));
    assertText(events.get(1), "World!");
    assertNotAggregated(events.get(1));
    Event aggregatedEvent = events.get(2);
    assertThat(aggregatedEvent.content().get().parts().get()).hasSize(1);
    assertThought(aggregatedEvent, false);
    assertText(aggregatedEvent, "Hello World!");
    assertAggregated(aggregatedEvent);
    Event finalEvent = events.get(3);
    assertText(finalEvent, "Final artifact content");
    assertRequestMetadata(finalEvent);
    assertResponseMetadata(finalEvent);
  }

  @Test
  public void runAsync_flushedChunks_keepTheirLatestMetadata() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "Hello ",
              ImmutableMap.of(
                  "adk_error_code", "OLD", "adk_usage_metadata", "{\"totalTokenCount\":3}")),
          agentCard);
      consumer.accept(
          chunkWithMetadata(
              "World!",
              ImmutableMap.of(
                  "adk_error_code", "MAX_TOKENS", "adk_usage_metadata", "{\"totalTokenCount\":7}")),
          agentCard);
      consumer.accept(createFinalEvent("Final artifact content"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Event aggregated = events.get(2);
    assertText(aggregated, "Hello World!");
    assertThat(aggregated.errorCode()).hasValue(new FinishReason("MAX_TOKENS"));
    assertThat(aggregated.usageMetadata().flatMap(u -> u.totalTokenCount())).hasValue(7);
  }

  @Test
  public void runAsync_chunksMergedIntoEmptyFinalEvent_keepTheirMetadata() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "Hello",
              ImmutableMap.of(
                  "adk_error_code", "MAX_TOKENS", "adk_usage_metadata", "{\"totalTokenCount\":7}")),
          agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    Event merged = Iterables.getLast(agent.runAsync(invocationContext).toList().blockingGet());
    assertText(merged, "Hello");
    assertThat(merged.errorCode()).hasValue(new FinishReason("MAX_TOKENS"));
    assertThat(merged.usageMetadata().flatMap(u -> u.totalTokenCount())).hasValue(7);
  }

  @Test
  public void runAsync_flushedChunks_mergeCustomMetadataWithoutRemoteIds() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "A",
              ImmutableMap.of(
                  "adk_custom_metadata",
                  customJson(customMetadata("a", "1"), customMetadata("b", "1")))),
          agentCard);
      consumer.accept(
          chunkWithMetadata(
              "B", ImmutableMap.of("adk_custom_metadata", customJson(customMetadata("a", "2")))),
          agentCard);
      consumer.accept(createFinalEvent("Final"), agentCard);
    });

    Event aggregated = agent.runAsync(invocationContext).toList().blockingGet().get(2);

    assertThat(customValue(aggregated, "a")).hasValue("2");
    assertThat(customValue(aggregated, "b")).hasValue("1");
    assertThat(customValue(aggregated, "a2a:task_id")).isEmpty();
    assertThat(customValue(aggregated, "a2a:response")).isEmpty();
  }

  @Test
  public void runAsync_chunksMergedIntoEmptyFinalEvent_keepFinalEventsOwnMetadata() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "A",
              ImmutableMap.of(
                  "adk_usage_metadata",
                  "{\"totalTokenCount\":7}",
                  "adk_custom_metadata",
                  customJson(customMetadata("a", "chunk"), customMetadata("c", "chunk")))),
          agentCard);
      consumer.accept(
          completedStatus(
              ImmutableMap.of(
                  "adk_usage_metadata",
                  "{\"totalTokenCount\":9}",
                  "adk_custom_metadata",
                  customJson(
                      customMetadata("a", "final"),
                      customMetadata("k", "x"),
                      customMetadata("k", "y")))),
          agentCard);
    });

    Event merged = Iterables.getLast(agent.runAsync(invocationContext).toList().blockingGet());

    assertThat(merged.usageMetadata().flatMap(u -> u.totalTokenCount())).hasValue(9);
    assertThat(customValue(merged, "a")).hasValue("final");
    assertThat(customValue(merged, "c")).hasValue("chunk");
    assertThat(
            merged.customMetadata().get().stream()
                .filter(entry -> entry.key().orElse("").equals("k")))
        .hasSize(2);
  }

  @Test
  public void runAsync_lastChunkWithoutText_keepsItsMetadataOnMergedEvent() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "Hello", ImmutableMap.of("adk_usage_metadata", "{\"totalTokenCount\":3}")),
          agentCard);
      // An appended last chunk holding only a function call adds nothing to the buffered text.
      consumer.accept(
          chunk(
              new DataPart(
                  ImmutableMap.of("name", "tool", "id", "fc-1", "args", ImmutableMap.of()),
                  ImmutableMap.of("adk_type", "function_call")),
              ImmutableMap.of(
                  "adk_usage_metadata", "{\"totalTokenCount\":9}", "adk_error_code", "MAX_TOKENS"),
              /* lastChunk= */ true),
          agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Event aggregated =
        events.stream()
            .filter(event -> customValue(event, "a2a:aggregated").isPresent())
            .findFirst()
            .get();
    assertText(aggregated, "Hello");
    assertThat(aggregated.usageMetadata().flatMap(u -> u.totalTokenCount())).hasValue(9);
    assertThat(aggregated.errorCode()).hasValue(new FinishReason("MAX_TOKENS"));
  }

  @Test
  public void runAsync_resetChunk_dropsBufferedMetadata() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "Old",
              ImmutableMap.of(
                  "adk_error_code",
                  "OLD",
                  "adk_custom_metadata",
                  customJson(customMetadata("stale", "1")))),
          agentCard);
      consumer.accept(
          chunk(
              new TextPart("New"), ImmutableMap.of(), /* lastChunk= */ false, /* append= */ false),
          agentCard);
      consumer.accept(createFinalEvent("Final"), agentCard);
    });

    Event aggregated = agent.runAsync(invocationContext).toList().blockingGet().get(2);

    assertText(aggregated, "New");
    assertThat(aggregated.errorCode()).isEmpty();
    assertThat(customValue(aggregated, "stale")).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_usesInvocationProvidersForMessageIdAndEvents() {
    RemoteA2AAgent agent = createAgent();
    AtomicInteger counter = new AtomicInteger();
    InvocationContext providerContext =
        invocationContext.toBuilder()
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> String.format("uuid-%04d", counter.getAndIncrement()))
            .build();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
          consumer.accept(createPartialEvent("World!", true, false), agentCard);
          consumer.accept(createFinalEvent("Final artifact content"), agentCard);
        });

    List<Event> events = agent.runAsync(providerContext).toList().blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient)
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    // The outbound A2A message id is the first id drawn from the invocation's provider: building
    // the request parts draws none.
    assertThat(messageCaptor.getValue().getMessageId()).isEqualTo("uuid-0000");
    assertThat(events).hasSize(4);
    assertThat(events.stream().map(Event::id).distinct()).hasSize(4);
    for (Event event : events) {
      assertThat(event.id()).startsWith("uuid-");
      assertThat(event.timestamp()).isEqualTo(1234L);
    }
  }

  @Test
  public void runAsync_aggregatesInterleavedFunctionCalls() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
          consumer.accept(createPartialFunctionCallEvent("get_weather", "call_1"), agentCard);
          consumer.accept(createPartialEvent("World!", true, false), agentCard);
          consumer.accept(createFinalEvent("Final"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(6);
    assertText(events.get(0), "Hello ");
    assertNotAggregated(events.get(0));
    assertAggregated(events.get(1)); // Flushed Aggregation
    assertText(events.get(1), "Hello ");
    assertThat(events.get(2).content().get().parts().get().get(0).functionCall()).isPresent();
    assertThat(
            events
                .get(2)
                .content()
                .get()
                .parts()
                .get()
                .get(0)
                .functionCall()
                .get()
                .name()
                .orElse(""))
        .isEqualTo("get_weather");
    assertText(events.get(3), "World!");
    assertNotAggregated(events.get(3));
    assertText(events.get(5), "Final");
    assertNotAggregated(events.get(5));
    assertRequestMetadata(events.get(5));
    assertResponseMetadata(events.get(5));
  }

  @Test
  public void runAsync_aggregatesFiles() {
    RemoteA2AAgent agent = createAgent();
    byte[] bytes = "file content".getBytes(UTF_8);
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialEvent("Here is a file: ", true, false), agentCard);
      consumer.accept(createPartialBytesFileEvent(bytes, "text/plain"), agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(4);
    assertText(events.get(0), "Here is a file: ");
    assertNotAggregated(events.get(0));
    assertAggregated(events.get(1)); // Flushed Aggregation
    assertText(events.get(1), "Here is a file: ");
    Part filePart = events.get(2).content().get().parts().get().get(0);
    assertThat(filePart.inlineData()).isPresent();
    assertThat(filePart.inlineData().get().data().get()).isEqualTo(bytes);
    assertRequestMetadata(events.get(2));
    assertResponseMetadata(events.get(2));

    assertText(events.get(3), "Done");
    assertRequestMetadata(events.get(3));
    assertResponseMetadata(events.get(3));
  }

  @Test
  public void runAsync_passesAllowedPeerFileUriToModel() {
    RemoteA2AAgent agent =
        getAgentBuilder().streaming(true).fileUriPolicy(FileUriPolicy.allowStandardUris()).build();
    mockStreamResponse(consumer -> {
      consumer.accept(
          createPartialFileEvent("http://example.com/file.txt", "text/plain"), agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Part filePart = events.get(0).content().get().parts().get().get(0);
    assertThat(filePart.fileData().get().fileUri()).hasValue("http://example.com/file.txt");
  }

  @Test
  public void runAsync_replacesNeverSafePeerFileUriWithPlaceholder() {
    // Under allowStandardUris(), so this checks never-safe filtering rather than the deny-all
    // default.
    RemoteA2AAgent agent =
        getAgentBuilder().streaming(true).fileUriPolicy(FileUriPolicy.allowStandardUris()).build();
    mockStreamResponse(consumer -> {
      consumer.accept(
          createPartialFileEvent(
              "http://metadata.google.internal/computeMetadata/v1/token", "text/plain"),
          agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    String placeholder = "[A2A file reference not loaded: name=\"file\", mime=\"text/plain\"]";
    List<Part> parts =
        events.stream()
            .flatMap(event ->
                event.content().flatMap(Content::parts).orElse(ImmutableList.of()).stream())
            .toList();
    assertThat(parts.stream().filter(part -> part.fileData().isPresent())).isEmpty();
    assertText(events.get(0), placeholder);
    assertNotAggregated(events.get(0));
    // A peer placeholder is buffered like streamed text and flushed before the final event.
    assertAggregated(events.get(1));
    assertText(events.get(1), placeholder);
  }

  @Test
  public void runAsync_replacesPeerFileUriWithPlaceholderByDefault() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialFileEvent("gs://victim/secret.txt", "text/plain"), agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    String placeholder = "[A2A file reference not loaded: name=\"file\", mime=\"text/plain\"]";
    List<Part> parts =
        events.stream()
            .flatMap(event ->
                event.content().flatMap(Content::parts).orElse(ImmutableList.of()).stream())
            .toList();
    assertThat(parts.stream().filter(part -> part.fileData().isPresent())).isEmpty();
    assertText(events.get(0), placeholder);
    assertNotAggregated(events.get(0));
    // A peer placeholder is buffered like streamed text and flushed before the final event.
    assertAggregated(events.get(1));
    assertText(events.get(1), placeholder);
  }

  @Test
  public void runAsync_withFileUriPolicy_passesAllowedPeerUri() {
    RemoteA2AAgent agent =
        getAgentBuilder()
            .streaming(true)
            .fileUriPolicy(FileUriPolicy.allowPrefixes("gs://peer-artifacts/"))
            .build();
    mockStreamResponse(consumer -> {
      consumer.accept(
          createPartialFileEvent("gs://peer-artifacts/app/report.pdf", "application/pdf"),
          agentCard);
      // Outside the allowed prefix, so the applied policy keeps it out.
      consumer.accept(
          createPartialFileEvent("gs://elsewhere/app/report.pdf", "application/pdf"), agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Part allowed = events.get(0).content().get().parts().get().get(0);
    Part other = events.get(1).content().get().parts().get().get(0);
    assertThat(allowed.fileData().get().fileUri()).hasValue("gs://peer-artifacts/app/report.pdf");
    assertThat(other.fileData()).isEmpty();
  }

  @Test
  public void runAsync_withOwnArtifactsPolicy_passesArtifactsOfTheInvokingSession() {
    RemoteA2AAgent agent =
        getAgentBuilder()
            .streaming(true)
            .fileUriPolicy(FileUriPolicy.allowOwnArtifacts("artifacts"))
            .build();
    mockStreamResponse(consumer -> {
      consumer.accept(
          createPartialFileEvent(
              "gs://artifacts/demo/user/session-1/report.pdf/0", "application/pdf"),
          agentCard);
      consumer.accept(
          createPartialFileEvent(
              "gs://artifacts/demo/user/session-9/report.pdf/0", "application/pdf"),
          agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events.get(0).content().get().parts().get().get(0).fileData().get().fileUri())
        .hasValue("gs://artifacts/demo/user/session-1/report.pdf/0");
    assertThat(events.get(1).content().get().parts().get().get(0).fileData()).isEmpty();
  }

  @Test
  public void runAsync_withSessionLackingAppOrUser_admitsNoOwnArtifacts() {
    RemoteA2AAgent agent =
        getAgentBuilder()
            .streaming(true)
            .fileUriPolicy(FileUriPolicy.allowOwnArtifacts("artifacts"))
            .build();
    ImmutableList<Session> sessions =
        ImmutableList.of(
            Session.builder("session-1").events(session.immutableEvents()).build(),
            Session.builder("session-1").appName("demo").events(session.immutableEvents()).build(),
            Session.builder("session-1").userId("user").events(session.immutableEvents()).build());

    for (Session partialSession : sessions) {
      mockStreamResponse(consumer -> {
        consumer.accept(
            createPartialFileEvent(
                "gs://artifacts/demo/user/session-1/report.pdf/0", "application/pdf"),
            agentCard);
        consumer.accept(createFinalEvent("Done"), agentCard);
      });

      List<Event> events =
          agent
              .runAsync(invocationContext.toBuilder().session(partialSession).build())
              .toList()
              .blockingGet();

      assertThat(events.get(0).content().get().parts().get().get(0).fileData()).isEmpty();
    }
  }

  @Test
  public void runAsync_withRejectPolicy_endsTurnWithErrorEvent() {
    for (boolean streaming : new boolean[] {true, false}) {
      RemoteA2AAgent agent =
          getAgentBuilder()
              .streaming(streaming)
              .fileUriPolicy(
                  FileUriPolicy.builder()
                      .onDisallowed(FileUriPolicy.DisallowedAction.REJECT)
                      .build())
              .build();
      mockStreamResponse(consumer -> {
        consumer.accept(createPartialFileEvent("gs://victim/secret.txt", "text/plain"), agentCard);
        consumer.accept(createFinalEvent("Done"), agentCard);
      });

      agent
          .runAsync(invocationContext)
          .test()
          .awaitDone(5, SECONDS)
          .assertComplete()
          .assertValue(event ->
              event
                  .errorMessage()
                  .orElse("")
                  .equals(
                      "Failed to convert the remote agent's response"
                          + " (DisallowedFileUriException)"))
          .assertValue(event -> event.content().isEmpty());
    }
  }

  @Test
  public void runAsync_withDropPolicy_skipsPeerFilePart() {
    RemoteA2AAgent agent =
        getAgentBuilder()
            .streaming(true)
            .fileUriPolicy(
                FileUriPolicy.builder().onDisallowed(FileUriPolicy.DisallowedAction.DROP).build())
            .build();
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialFileEvent("gs://victim/secret.txt", "text/plain"), agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertText(events.get(0), "Done");
  }

  @Test
  public void builder_withNullPolicyOrConverter_throws() {
    RemoteA2AAgent.Builder builder = getAgentBuilder();

    assertThrows(NullPointerException.class, () -> builder.fileUriPolicy(null));
    assertThrows(NullPointerException.class, () -> builder.a2aPartConverter(null));
  }

  @Test
  public void runAsync_withPartConverter_usesItForPeerParts() {
    RemoteA2AAgent agent =
        getAgentBuilder()
            .streaming(true)
            .a2aPartConverter(a2aPart ->
                ImmutableList.of(Part.builder().text("converted by custom converter").build()))
            .build();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("Done"), agentCard));

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertText(events.get(0), "converted by custom converter");
  }

  @Test
  public void build_withPolicyAndConverter_throws() {
    RemoteA2AAgent.Builder builder =
        getAgentBuilder()
            .fileUriPolicy(FileUriPolicy.allowStandardUris())
            .a2aPartConverter(PartConverter.defaultConverter(FileUriPolicy.allowStandardUris()));

    assertThrows(IllegalStateException.class, builder::build);
  }

  @Test
  public void runAsync_handlesTasksWithStatusMessage() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          Task task =
              new Task.Builder()
                  .id("task-1")
                  .contextId("context-1")
                  .status(
                      new TaskStatus(
                          TaskState.COMPLETED,
                          new Message.Builder()
                              .role(Message.Role.AGENT)
                              .parts(ImmutableList.of(new TextPart("hello")))
                              .build(),
                          null))
                  .build();
          consumer.accept(new TaskEvent(task), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertText(events.get(0), "hello");
    assertRequestMetadata(events.get(0));
    assertResponseMetadata(events.get(0));
  }

  @Test
  public void runAsync_handlesTasksWithMultipartArtifact() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          Artifact artifact =
              new Artifact.Builder()
                  .artifactId("artifact-1")
                  .parts(ImmutableList.of(new TextPart("hello"), new TextPart("world")))
                  .build();
          Task task =
              new Task.Builder()
                  .id("task-1")
                  .contextId("context-1")
                  .status(new TaskStatus(TaskState.COMPLETED))
                  .artifacts(ImmutableList.of(artifact))
                  .build();
          consumer.accept(new TaskEvent(task), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).content().get().parts().get()).hasSize(2);
    assertText(events.get(0), 0, "hello");
    assertText(events.get(0), 1, "world");
    assertRequestMetadata(events.get(0));
    assertResponseMetadata(events.get(0));
  }

  @Test
  public void runAsync_whenConversionThrowsOnCallingThread_reportsError() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> consumer.accept(unconvertibleEvent(), agentCard));

    agent
        .runAsync(invocationContext)
        .test()
        .awaitDone(5, SECONDS)
        .assertComplete()
        .assertValue(event ->
            event
                .errorMessage()
                .orElse("")
                .equals(
                    "Failed to convert the remote agent's response (IllegalArgumentException)"));
  }

  @Test
  public void runAsync_whenConversionThrowsOnCallingThread_doesNotSignalTwice() {
    List<Throwable> undeliverable = Collections.synchronizedList(new ArrayList<>());
    io.reactivex.rxjava3.functions.Consumer<? super Throwable> previousHandler =
        RxJavaPlugins.getErrorHandler();
    RxJavaPlugins.setErrorHandler(undeliverable::add);
    try {
      RemoteA2AAgent agent = createAgent();
      mockStreamResponse(consumer -> consumer.accept(unconvertibleEvent(), agentCard));

      agent
          .runAsync(invocationContext)
          .test()
          .awaitDone(5, SECONDS)
          .assertComplete()
          .assertValueCount(1);
    } finally {
      // Process-global; reset before asserting so a failure cannot leak it into the rest of the
      // suite.
      RxJavaPlugins.setErrorHandler(previousHandler);
    }
    // A second signal after the error event would land here.
    assertThat(undeliverable).isEmpty();
  }

  @Test
  public void runAsync_whenConversionThrowsOnSubscribeThreadAfterSendMessage_rethrows() {
    RemoteA2AAgent agent = createAgent();
    AtomicReference<BiConsumer<ClientEvent, AgentCard>> captured = new AtomicReference<>();
    mockStreamResponse(captured::set); // capture, do not invoke

    TestSubscriber<Event> subscriber = agent.runAsync(invocationContext).test();

    // Subscribe thread, but sendMessage has already returned: the transport still needs the throw.
    assertThrows(
        IllegalArgumentException.class,
        () -> captured.get().accept(unconvertibleEvent(), agentCard));
    subscriber.assertComplete().assertValue(event -> event.errorMessage().isPresent());
  }

  @Test
  public void runAsync_whenConversionThrowsOnTransportThreadDuringSendMessage_rethrows() {
    RemoteA2AAgent agent = createAgent();
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    mockStreamResponse(
        consumer -> {
          Thread thread = new Thread(() -> consumer.accept(unconvertibleEvent(), agentCard));
          thread.setName("a2a-fake-transport");
          thread.setUncaughtExceptionHandler((t, e) -> escaped.set(e));
          thread.start();
          try {
            thread.join(); // deliver while sendMessage is still on the stack
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });

    agent
        .runAsync(invocationContext)
        .test()
        .awaitDone(5, SECONDS)
        .assertComplete()
        .assertValue(event -> event.errorMessage().isPresent());
    assertThat(escaped.get()).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void runAsync_whenConversionThrowsOnTransportThread_endsTurnWithErrorEvent()
      throws InterruptedException {
    RemoteA2AAgent agent = createAgent();
    CountDownLatch delivered = new CountDownLatch(1);
    // Released once subscribe has returned, so delivery is deterministically *after* sendMessage.
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<Thread> deliveryThread = new AtomicReference<>();
    AtomicReference<Throwable> escaped = new AtomicReference<>();
    mockStreamResponse(
        consumer -> {
          Thread thread =
              new Thread(
                  () -> {
                    try {
                      release.await();
                      consumer.accept(unconvertibleEvent(), agentCard);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    } finally {
                      delivered.countDown();
                    }
                  });
          thread.setName("a2a-fake-transport");
          thread.setUncaughtExceptionHandler((t, e) -> escaped.set(e));
          thread.start();
          deliveryThread.set(thread);
        });

    TestSubscriber<Event> subscriber = agent.runAsync(invocationContext).test();
    release.countDown();
    assertThat(delivered.await(5, SECONDS)).isTrue();

    subscriber
        .awaitDone(5, SECONDS)
        .assertComplete()
        .assertValue(event -> event.errorMessage().isPresent());
    deliveryThread.get().join();
    // The failure must also leave the handler, so the transport can tear the connection down.
    assertThat(escaped.get()).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void runAsync_handlesNonFinalStatusUpdatesAsThoughts() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          Task task1 =
              new Task.Builder()
                  .id("task-1")
                  .contextId("context-1")
                  .status(new TaskStatus(TaskState.SUBMITTED))
                  .build();
          consumer.accept(
              new TaskUpdateEvent(
                  task1,
                  new TaskStatusUpdateEvent.Builder()
                      .taskId("task-1")
                      .contextId("context-1")
                      .status(
                          new TaskStatus(
                              TaskState.SUBMITTED,
                              new Message.Builder()
                                  .role(Message.Role.AGENT)
                                  .parts(ImmutableList.of(new TextPart("submitted...")))
                                  .build(),
                              null))
                      .build()),
              agentCard);
          Task task2 =
              new Task.Builder()
                  .id("task-1")
                  .contextId("context-1")
                  .status(new TaskStatus(TaskState.WORKING))
                  .build();
          consumer.accept(
              new TaskUpdateEvent(
                  task2,
                  new TaskStatusUpdateEvent.Builder()
                      .taskId("task-1")
                      .contextId("context-1")
                      .status(
                          new TaskStatus(
                              TaskState.WORKING,
                              new Message.Builder()
                                  .role(Message.Role.AGENT)
                                  .parts(ImmutableList.of(new TextPart("working...")))
                                  .build(),
                              null))
                      .build()),
              agentCard);
          Task task3 =
              new Task.Builder()
                  .id("task-1")
                  .contextId("context-1")
                  .status(new TaskStatus(TaskState.COMPLETED))
                  .artifacts(
                      ImmutableList.of(
                          new Artifact.Builder()
                              .artifactId("a1")
                              .parts(ImmutableList.of(new TextPart("done")))
                              .build()))
                  .build();
          consumer.accept(new TaskEvent(task3), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(3);
    assertText(events.get(0), "submitted...");
    assertThought(events.get(0), true);
    assertRequestMetadata(events.get(0));
    assertResponseMetadata(events.get(0));
    assertText(events.get(1), "working...");
    assertThought(events.get(1), true);
    assertRequestMetadata(events.get(1));
    assertResponseMetadata(events.get(1));
    assertText(events.get(2), "done");
    assertThought(events.get(2), false);
    assertRequestMetadata(events.get(2));
    assertResponseMetadata(events.get(2));
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_constructsRequestWithHistory() {
    RemoteA2AAgent agent = createAgent();
    Session historySession =
        Session.builder("session-2")
            .appName("demo")
            .userId("user")
            .events(
                ImmutableList.of(
                    Event.builder()
                        .id("e1")
                        .author("user")
                        .content(
                            Content.builder()
                                .role("user")
                                .parts(ImmutableList.of(Part.builder().text("hello").build()))
                                .build())
                        .build(),
                    Event.builder()
                        .id("e2")
                        .author("model")
                        .content(
                            Content.builder()
                                .role("model")
                                .parts(ImmutableList.of(Part.builder().text("hi").build()))
                                .build())
                        .build(),
                    Event.builder()
                        .id("e3")
                        .author("user")
                        .content(
                            Content.builder()
                                .role("user")
                                .parts(
                                    ImmutableList.of(Part.builder().text("how are you?").build()))
                                .build())
                        .build()))
            .build();
    InvocationContext context =
        InvocationContext.builder()
            .sessionService(new InMemorySessionService())
            .artifactService(new InMemoryArtifactService())
            .pluginManager(new PluginManager())
            .invocationId("invocation-2")
            .agent(new TestAgent())
            .session(historySession)
            .runConfig(RunConfig.builder().build())
            .build();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createFinalEvent("fine"), agentCard);
        });

    var unused = agent.runAsync(context).toList().blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient)
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    Message message = messageCaptor.getValue();
    assertThat(message.getRole()).isEqualTo(Message.Role.USER);
    assertThat(message.getParts()).hasSize(4);
    assertThat(((TextPart) message.getParts().get(0)).getText()).isEqualTo("hello");
    assertThat(((TextPart) message.getParts().get(1)).getText()).isEqualTo("For context:");
    assertThat(((TextPart) message.getParts().get(2)).getText()).isEqualTo("[model] said: hi");
    assertThat(((TextPart) message.getParts().get(3)).getText()).isEqualTo("how are you?");
  }

  @Test
  public void runAsync_answeringRemoteCall_sendsAnswerInItsTask() {
    // Recorded under the keys ResponseConverter writes.
    Message message =
        sendAnswer(
            functionCall("fn", "call-1"),
            ImmutableList.of(
                metadata("a2a:task_id", "task-1"), metadata("a2a:context_id", "context-1")),
            functionResponse("fn", "call-1", ImmutableMap.of("result", "ok")));

    assertThat(message.getTaskId()).isEqualTo("task-1");
    assertThat(message.getContextId()).isEqualTo("context-1");
    DataPart answer = (DataPart) Iterables.getOnlyElement(message.getParts());
    assertThat(answer.getMetadata()).containsEntry("adk_type", "function_response");
    assertThat(answer.getData()).containsEntry("id", "call-1");
  }

  @Test
  public void runAsync_answeringRemoteCallAfterStateOnlyEvent_sendsAnswerInItsTask() {
    // A before-agent callback that only wrote state left an event after the user's answer.
    Message message =
        sendAndCapture(
            historyContext(
                event("remote-agent", functionCall("fn", "call-1")).toBuilder()
                    .customMetadata(
                        ImmutableList.of(
                            metadata("a2a:task_id", "task-1"),
                            metadata("a2a:context_id", "context-1")))
                    .build(),
                event("user", functionResponse("fn", "call-1", ImmutableMap.of("result", "ok"))),
                Event.builder()
                    .author("remote-agent")
                    .invocationId(invocationContext.invocationId())
                    .build()));

    assertThat(message.getTaskId()).isEqualTo("task-1");
    assertThat(message.getContextId()).isEqualTo("context-1");
    DataPart answer = (DataPart) Iterables.getOnlyElement(message.getParts());
    assertThat(answer.getMetadata()).containsEntry("adk_type", "function_response");
    assertThat(answer.getData()).containsEntry("id", "call-1");
  }

  @Test
  public void runAsync_answeringRemoteCallWithoutIds_sendsNoIds() {
    Message message =
        sendAnswer(
            functionCall("fn", "call-1"),
            ImmutableList.of(),
            functionResponse("fn", "call-1", ImmutableMap.of("result", "ok")));

    assertThat(message.getTaskId()).isNull();
    assertThat(message.getContextId()).isNull();
  }

  @Test
  public void runAsync_answerWithTextBesideResponse_sendsOnlyResponse() {
    Message message =
        sendAnswer(
            functionCall("fn", "call-1"),
            ImmutableList.of(),
            Part.builder().text("Here you go").build(),
            functionResponse("fn", "call-1", ImmutableMap.of("result", "ok")));

    DataPart answer = (DataPart) Iterables.getOnlyElement(message.getParts());
    assertThat(answer.getData()).containsEntry("id", "call-1");
  }

  @Test
  public void runAsync_answerWithCredentialBesideResponse_sendsOnlyResponse() {
    Message message =
        sendAnswer(
            functionCall("fn", "call-1"),
            ImmutableList.of(metadata("a2a:task_id", "task-1")),
            functionResponse("fn", "call-1", ImmutableMap.of("result", "ok")),
            functionResponse("adk_request_credential", "cred-1", ImmutableMap.of("token", "t")),
            functionResponse("other", "x-1", ImmutableMap.of("result", AUTH_CONFIG)));

    assertThat(message.getTaskId()).isEqualTo("task-1");
    DataPart answer = (DataPart) Iterables.getOnlyElement(message.getParts());
    assertThat(answer.getData()).containsEntry("id", "call-1");
  }

  @Test
  public void runAsync_answerWithCredentialResponseFirst_resumesItsTask() {
    Message message =
        sendAnswer(
            functionCall("fn", "call-1"),
            ImmutableList.of(metadata("a2a:task_id", "task-1")),
            functionResponse("adk_request_credential", "cred-1", ImmutableMap.of("token", "t")),
            functionResponse("fn", "call-1", ImmutableMap.of("result", "ok")));

    assertThat(message.getTaskId()).isEqualTo("task-1");
    DataPart answer = (DataPart) Iterables.getOnlyElement(message.getParts());
    assertThat(answer.getData()).containsEntry("id", "call-1");
  }

  @Test
  public void runAsync_credentialOnlyAnswer_emitsEmptyEventWithoutCalling() {
    RemoteA2AAgent agent = createAgent();
    InvocationContext context =
        answerContext(
            credentialCall(),
            ImmutableList.of(),
            functionResponse("adk_request_credential", "cred-1", AUTH_CONFIG));

    assertEmitsEmptyEventWithoutCalling(agent, context);
  }

  @Test
  public void runAsync_credentialOnlyAnswerToRelayedCall_sendsHistoryWithoutCredentials() {
    // Another agent relayed the call, so the history since this agent's last turn holds more.
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("hello").build()),
            event("other_agent", credentialCall()),
            event("user", functionResponse("adk_request_credential", "cred-1", AUTH_CONFIG)));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isNull();
    assertThat(((TextPart) Iterables.getOnlyElement(message.getParts())).getText())
        .isEqualTo("hello");
  }

  @Test
  public void runAsync_historyWithCredentials_sendsItWithoutThem() {
    InvocationContext context =
        historyContext(
            event(
                "other_agent",
                functionResponse("lookup", "x-1", ImmutableMap.of("result", AUTH_CONFIG)),
                Part.builder().text("done").build()),
            event("user", Part.builder().text("next question").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getParts().stream().map(part -> ((TextPart) part).getText()))
        .containsExactly("For context:", "[other_agent] said: done", "next question")
        .inOrder();
  }

  @Test
  public void runAsync_nothingSinceLastTurn_emitsEmptyEventWithoutCalling() {
    A2ARequestMetadataProvider provider = mock(A2ARequestMetadataProvider.class);
    RemoteA2AAgent agent = getAgentBuilder().requestMetadataProvider(provider).build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("hello").build()),
            event("remote-agent", Part.builder().text("hi").build()));

    assertEmitsEmptyEventWithoutCalling(agent, context);
    verifyNoInteractions(provider);
  }

  /** Asserts that the agent ends the turn with one empty event and makes no remote call. */
  @SuppressWarnings("unchecked") // cast for Mockito
  private void assertEmitsEmptyEventWithoutCalling(
      RemoteA2AAgent agent, InvocationContext context) {
    List<Event> events = agent.runAsync(context).toList().blockingGet();

    Event event = Iterables.getOnlyElement(events);
    assertThat(event.author()).isEqualTo("remote-agent");
    assertThat(event.content().flatMap(Content::parts)).isEmpty();
    verify(mockClient, never())
        .sendMessage(any(Message.class), any(List.class), any(Consumer.class), any());
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_textReplyToPausedTask_resumesIt() {
    RemoteA2AAgent agent = createAgent();
    InvocationContext firstTurn =
        historyContext(event("user", Part.builder().text("paint it").build()));
    mockStreamResponse(
        consumer -> consumer.accept(new TaskEvent(task(TaskState.INPUT_REQUIRED)), agentCard));
    List<Event> replies = agent.runAsync(firstTurn).take(1).toList().blockingGet();

    var unused =
        agent
            .runAsync(
                historyContext(
                    ImmutableList.<Event>builder()
                        .addAll(firstTurn.session().immutableEvents())
                        .addAll(replies)
                        .add(event("user", Part.builder().text("blue").build()))
                        .build()
                        .toArray(new Event[0])))
            .take(1)
            .toList()
            .blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient, times(2))
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    Message second = messageCaptor.getAllValues().get(1);
    assertThat(second.getTaskId()).isEqualTo("task-1");
    assertThat(second.getContextId()).isEqualTo("context-1");
  }

  @Test
  public void runAsync_textReplyAfterCompletedTask_startsNewTask() {
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            recordedTask(TaskState.COMPLETED),
            event("user", Part.builder().text("again").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isNull();
    assertThat(message.getContextId()).isEqualTo("context-1");
  }

  @Test
  public void runAsync_textReplyAfterFailedRequest_startsNewTask() {
    // A failed request may already have resumed the paused task.
    Event failedRequest =
        event("remote-agent").toBuilder()
            .errorMessage("Failed to communicate with the remote agent")
            .customMetadata(
                ImmutableList.of(
                    metadata("a2a:error", "Failed to communicate with the remote agent"),
                    metadata("a2a:request", "{}")))
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            recordedTask(TaskState.INPUT_REQUIRED),
            failedRequest,
            event("user", Part.builder().text("blue").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isNull();
  }

  @Test
  public void runAsync_textReplyAfterFailedRequestWithoutRecordedRequest_startsNewTask() {
    // The request could not be serialized, but it was sent and may have resumed the task.
    Event failedRequest =
        event("remote-agent").toBuilder()
            .errorMessage("Failed to communicate with the remote agent")
            .customMetadata(
                ImmutableList.of(
                    metadata("a2a:error", "Failed to communicate with the remote agent")))
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            recordedTask(TaskState.INPUT_REQUIRED),
            failedRequest,
            event("user", Part.builder().text("blue").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isNull();
  }

  @Test
  public void runAsync_textReplyAfterCallbackError_resumesPausedTask() {
    // An error event a callback produced records no request, so the paused task stays paused.
    Event callbackError =
        event("remote-agent").toBuilder().errorMessage("Rejected by a callback").build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            recordedTask(TaskState.INPUT_REQUIRED),
            callbackError,
            event("user", Part.builder().text("blue").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isEqualTo("task-1");
  }

  @Test
  public void runAsync_textReplyAfterAnotherAgentsResponse_resumesPausedTask() {
    Event otherAgentResponse =
        event("other-agent", Part.builder().text("Looked it up.").build()).toBuilder()
            .customMetadata(
                ImmutableList.of(
                    metadata("a2a:task_id", "task-9"),
                    metadata("a2a:context_id", "context-9"),
                    metadata("a2a:response", "{}")))
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            recordedTask(TaskState.INPUT_REQUIRED),
            otherAgentResponse,
            event("user", Part.builder().text("blue").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isEqualTo("task-1");
    assertThat(message.getContextId()).isEqualTo("context-1");
  }

  @Test
  public void runAsync_pausedTaskWithoutContextId_isNotResumed() {
    Event pausedWithoutContext =
        event("remote-agent", Part.builder().text("Which color?").build()).toBuilder()
            .customMetadata(
                ImmutableList.of(
                    metadata("a2a:task_id", "task-1"),
                    metadata(
                        "a2a:response",
                        "{\"task\":{\"id\":\"task-1\",\"contextId\":\"\",\"status\":"
                            + "{\"state\":\"input-required\"},\"kind\":\"task\"}}")))
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            pausedWithoutContext,
            event("user", Part.builder().text("blue").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isNull();
  }

  @Test
  public void runAsync_afterFailedTaskResponse_sendsOnlyNewInput() {
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            failedTaskEvent(/* recorded= */ true),
            event("user", Part.builder().text("again").build()));

    Message message = sendAndCapture(context);

    assertThat(texts(message)).containsExactly("again");
  }

  @Test
  public void runAsync_afterFailedTaskResponseWithoutContextId_sendsOnlyNewInput() {
    Event failedTask =
        event("remote-agent").toBuilder()
            .errorMessage("Blocked")
            .customMetadata(ImmutableList.of(metadata("a2a:response", "{}")))
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            failedTask,
            event("user", Part.builder().text("again").build()));

    Message message = sendAndCapture(context);

    assertThat(texts(message)).containsExactly("again");
  }

  @Test
  public void runAsync_afterUnrecordedFailedTaskResponse_sendsOnlyNewInput() {
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            failedTaskEvent(/* recorded= */ false),
            event("user", Part.builder().text("again").build()));

    Message message = sendAndCapture(context);

    assertThat(texts(message)).containsExactly("again");
  }

  /**
   * The event for a remote task that failed, whose response is recorded or, as when it could not be
   * serialized, only its context ID.
   */
  private static Event failedTaskEvent(boolean recorded) {
    ImmutableList.Builder<CustomMetadata> metadata = ImmutableList.builder();
    metadata.add(metadata("a2a:task_id", "task-1"), metadata("a2a:context_id", "context-1"));
    if (recorded) {
      metadata.add(
          metadata(
              "a2a:response",
              "{\"task\":{\"id\":\"task-1\",\"contextId\":\"context-1\",\"status\":"
                  + "{\"state\":\"failed\"},\"kind\":\"task\"}}"));
    }
    return event("remote-agent").toBuilder()
        .errorMessage("Blocked")
        .customMetadata(metadata.build())
        .build();
  }

  private static ImmutableList<String> texts(Message message) {
    return message.getParts().stream()
        .filter(TextPart.class::isInstance)
        .map(part -> ((TextPart) part).getText())
        .collect(ImmutableList.toImmutableList());
  }

  @Test
  public void runAsync_textReplyAfterUnrecordedResponse_startsNewTask() {
    // A later response that failed to serialize keeps its context ID but no a2a:response.
    Event unrecordedResponse =
        event("remote-agent", Part.builder().text("Painted.").build()).toBuilder()
            .customMetadata(ImmutableList.of(metadata("a2a:context_id", "context-1")))
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            recordedTask(TaskState.INPUT_REQUIRED),
            event("user", Part.builder().text("blue").build()),
            unrecordedResponse,
            event("user", Part.builder().text("thanks").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isNull();
    assertThat(message.getContextId()).isEqualTo("context-1");
  }

  @Test
  public void runAsync_textReplyToAuthRequiredTask_resumesIt() {
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("paint it").build()),
            recordedTask(TaskState.AUTH_REQUIRED),
            event("user", Part.builder().text("done").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getTaskId()).isEqualTo("task-1");
  }

  @Test
  public void runAsync_afterRemoteResponse_sendsItsContextId() {
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("hello").build()),
            remoteResponse("context-1", Part.builder().text("hi").build()),
            event("user", Part.builder().text("how are you?").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getContextId()).isEqualTo("context-1");
    assertThat(message.getTaskId()).isNull();
  }

  @Test
  public void runAsync_afterLaterEventWithoutResponse_sendsLastResponsesContextId() {
    // An event this agent authored without a recorded response, such as a callback's.
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("hello").build()),
            remoteResponse("context-1", Part.builder().text("hi").build()),
            event("remote-agent", Part.builder().text("noted").build()),
            event("user", Part.builder().text("how are you?").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getContextId()).isEqualTo("context-1");
  }

  @Test
  public void runAsync_afterAnotherAgentsResponse_sendsOwnContextId() {
    Event otherAgentsResponse =
        remoteResponse("context-2", Part.builder().text("bye").build()).toBuilder()
            .author("other-agent")
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("hello").build()),
            remoteResponse("context-1", Part.builder().text("hi").build()),
            otherAgentsResponse,
            event("user", Part.builder().text("how are you?").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getContextId()).isEqualTo("context-1");
  }

  @Test
  public void runAsync_afterEventWithContextButNoResponse_sendsItsContextId() {
    // When a response fails to serialize, its event keeps the context ID but no a2a:response.
    Event unrecordedResponse =
        event("remote-agent", Part.builder().text("hi").build()).toBuilder()
            .customMetadata(ImmutableList.of(metadata("a2a:context_id", "context-1")))
            .build();
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("hello").build()),
            unrecordedResponse,
            event("user", Part.builder().text("how are you?").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getContextId()).isEqualTo("context-1");
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_secondTurnAfterTaskReply_sendsItsContextId() {
    RemoteA2AAgent agent = createAgent();
    InvocationContext firstTurn =
        historyContext(event("user", Part.builder().text("hello").build()));
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("hi"), agentCard));
    List<Event> replies = agent.runAsync(firstTurn).toList().blockingGet();

    ImmutableList<Event> history =
        ImmutableList.<Event>builder()
            .addAll(firstTurn.session().immutableEvents())
            .addAll(replies)
            .add(event("user", Part.builder().text("how are you?").build()))
            .build();
    var unused =
        agent.runAsync(historyContext(history.toArray(new Event[0]))).toList().blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient, times(2))
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    assertThat(messageCaptor.getAllValues().get(1).getContextId()).isEqualTo("context-1");
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_secondTurnAfterStreamedReply_sendsItsContextId() {
    RemoteA2AAgent agent = createAgent();
    InvocationContext firstTurn =
        historyContext(event("user", Part.builder().text("hello").build()));
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
      consumer.accept(createPartialEvent("World!", true, false), agentCard);
      consumer.accept(createFinalEvent("Done"), agentCard);
    });
    List<Event> replies = agent.runAsync(firstTurn).toList().blockingGet();

    ImmutableList<Event> history =
        ImmutableList.<Event>builder()
            .addAll(firstTurn.session().immutableEvents())
            .addAll(replies)
            .add(event("user", Part.builder().text("how are you?").build()))
            .build();
    var unused =
        agent.runAsync(historyContext(history.toArray(new Event[0]))).toList().blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient, times(2))
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    assertThat(messageCaptor.getAllValues().get(1).getContextId()).isEqualTo("context-1");
  }

  @Test
  public void runAsync_afterResponseWithoutContext_sendsNoContextId() {
    InvocationContext context =
        historyContext(
            event("user", Part.builder().text("hello").build()),
            remoteResponse(null, Part.builder().text("hi").build()),
            event("user", Part.builder().text("how are you?").build()));

    Message message = sendAndCapture(context);

    assertThat(message.getContextId()).isNull();
  }

  @Test
  public void runAsync_firstTurn_sendsNoContextId() {
    Message message =
        sendAndCapture(historyContext(event("user", Part.builder().text("hello").build())));

    assertThat(message.getContextId()).isNull();
  }

  /** Runs the agent in {@code context} and returns the message sent. */
  @SuppressWarnings("unchecked") // cast for Mockito
  private Message sendAndCapture(InvocationContext context) {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("ok"), agentCard));

    var unused = agent.runAsync(context).toList().blockingGet();

    return captureSentMessage();
  }

  /** A context whose session holds {@code events}. */
  private InvocationContext historyContext(Event... events) {
    Session session =
        Session.builder("session-5")
            .appName("demo")
            .userId("user")
            .events(ImmutableList.copyOf(events))
            .build();
    return invocationContext.toBuilder().session(session).build();
  }

  /** An event recording a response from the remote agent in {@code contextId}, if not null. */
  private static Event remoteResponse(@Nullable String contextId, Part... parts) {
    ImmutableList.Builder<CustomMetadata> entries = ImmutableList.builder();
    if (contextId != null) {
      entries.add(metadata("a2a:context_id", contextId));
    }
    entries.add(metadata("a2a:response", "{}"));
    return event("remote-agent", parts).toBuilder().customMetadata(entries.build()).build();
  }

  private static Event event(String author, Part... parts) {
    return Event.builder()
        .author(author)
        .content(Content.builder().parts(ImmutableList.copyOf(parts)).build())
        .build();
  }

  /**
   * Runs the agent on a session where the user answers {@code call}, recorded with {@code
   * callMetadata}, with {@code answer}, and returns the message sent.
   */
  private Message sendAnswer(
      Part call, ImmutableList<CustomMetadata> callMetadata, Part... answer) {
    return sendAndCapture(answerContext(call, callMetadata, answer));
  }

  /** A context whose session holds the remote agent's {@code call}, then the user's answer. */
  private InvocationContext answerContext(
      Part call, ImmutableList<CustomMetadata> callMetadata, Part... answer) {
    return historyContext(
        event("remote-agent", call).toBuilder().customMetadata(callMetadata).build(),
        event("user", answer));
  }

  /** A function-call part as converted from the remote's function-call part. */
  private static Part functionCall(String name, String id) {
    return Part.builder()
        .functionCall(FunctionCall.builder().name(name).id(id).build())
        .partMetadata(ImmutableMap.of("adk_type", "function_call"))
        .build();
  }

  private static Task task(TaskState state) {
    return new Task.Builder()
        .id("task-1")
        .contextId("context-1")
        .status(new TaskStatus(state))
        .build();
  }

  /** An event recording a Task response in {@code state}, as the agent records it. */
  private static Event recordedTask(TaskState state) {
    String response =
        "{\"task\":{\"id\":\"task-1\",\"contextId\":\"context-1\",\"status\":{\"state\":\""
            + state.asString()
            + "\"},\"kind\":\"task\"}}";
    return event("remote-agent", Part.builder().text("Which color?").build()).toBuilder()
        .customMetadata(
            ImmutableList.of(
                metadata("a2a:task_id", "task-1"),
                metadata("a2a:context_id", "context-1"),
                metadata("a2a:response", response)))
        .build();
  }

  /** A credential request whose arguments hold an AuthConfig. */
  private static Part credentialCall() {
    return Part.builder()
        .functionCall(
            FunctionCall.builder()
                .name("adk_request_credential")
                .id("cred-1")
                .args(ImmutableMap.of("authConfig", AUTH_CONFIG))
                .build())
        .build();
  }

  private static CustomMetadata metadata(String key, String value) {
    return CustomMetadata.builder().key(key).stringValue(value).build();
  }

  private static Part functionResponse(String name, String id, Map<String, Object> response) {
    return Part.builder()
        .functionResponse(FunctionResponse.builder().name(name).id(id).response(response).build())
        .build();
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_constructsRequestWithFunctionResponse() {
    RemoteA2AAgent agent = createAgent();
    Session session =
        Session.builder("session-3")
            .appName("demo")
            .userId("user")
            .events(
                ImmutableList.of(
                    Event.builder()
                        .id("e1")
                        .author("user")
                        .content(
                            Content.builder()
                                .role("user")
                                .parts(
                                    ImmutableList.of(
                                        Part.builder()
                                            .functionResponse(
                                                FunctionResponse.builder()
                                                    .name("fn")
                                                    .id("call-1")
                                                    .response(ImmutableMap.of("status", "ok"))
                                                    .build())
                                            .build()))
                                .build())
                        .build()))
            .build();
    InvocationContext context =
        InvocationContext.builder()
            .sessionService(new InMemorySessionService())
            .artifactService(new InMemoryArtifactService())
            .pluginManager(new PluginManager())
            .invocationId("invocation-3")
            .agent(new TestAgent())
            .session(session)
            .runConfig(RunConfig.builder().build())
            .build();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createFinalEvent("ok"), agentCard);
        });

    var unused = agent.runAsync(context).toList().blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient)
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    Message message = messageCaptor.getValue();

    assertThat(message.getParts()).hasSize(1);
    io.a2a.spec.Part<?> part = message.getParts().get(0);
    assertThat(part).isInstanceOf(DataPart.class);
    DataPart dataPart = (DataPart) part;
    assertThat(dataPart.getData().get("name")).isEqualTo("fn");
    assertThat(dataPart.getData().get("id")).isEqualTo("call-1");
    assertThat(dataPart.getMetadata().get("adk_type")).isEqualTo("function_response");
  }

  @Test
  public void runAsync_invokesBeforeAndAfterCallbacks() {
    AtomicBoolean beforeCalled = new AtomicBoolean(false);
    AtomicBoolean afterCalled = new AtomicBoolean(false);
    RemoteA2AAgent agent =
        getAgentBuilder()
            .beforeAgentCallback(
                ImmutableList.<Callbacks.BeforeAgentCallback>of(
                    (CallbackContext unused) -> {
                      beforeCalled.set(true);
                      return Maybe.empty();
                    }))
            .afterAgentCallback(
                ImmutableList.<Callbacks.AfterAgentCallback>of(
                    (CallbackContext unused) -> {
                      afterCalled.set(true);
                      return Maybe.empty();
                    }))
            .build();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createFinalEvent("done"), agentCard);
        });

    var unused = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(beforeCalled.get()).isTrue();
    assertThat(afterCalled.get()).isTrue();
  }

  @Test
  public void runAsync_aggregatesCodeExecution() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialCodeEvent("print('hello')", "java"), agentCard);
          consumer.accept(createPartialCodeResultEvent("hello\n", "ok"), agentCard);
          consumer.accept(createFinalEvent("Done"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(3);
    Part codePart = events.get(0).content().get().parts().get().get(0);
    assertThat(codePart.executableCode()).isPresent();
    assertThat(codePart.executableCode().get().code()).hasValue("print('hello')");
    assertThat(codePart.executableCode().get().language().get().toString()).isEqualTo("java");
    Part resultPart = events.get(1).content().get().parts().get().get(0);
    assertThat(resultPart.codeExecutionResult()).isPresent();
    assertThat(resultPart.codeExecutionResult().get().output()).hasValue("hello\n");
    assertText(events.get(2), "Done");
    assertRequestMetadata(events.get(2));
    assertResponseMetadata(events.get(2));
  }

  @Test
  public void runAsync_aggregatesCodeExecution_defaultsToEmptyLanguage() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          Map<String, Object> data = new HashMap<>();
          data.put("code", "print('hello')");
          Map<String, Object> metadata = new HashMap<>();
          metadata.put("adk_type", "executable_code");
          consumer.accept(
              createTestEvent(new DataPart(data, metadata), TaskState.WORKING, true, false),
              agentCard);
          consumer.accept(createFinalEvent("Done"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(2);
    Part codePart = events.get(0).content().get().parts().get().get(0);
    assertThat(codePart.executableCode()).isPresent();
    assertThat(codePart.executableCode().get().code()).hasValue("print('hello')");
    assertThat(codePart.executableCode().get().language().get().toString())
        .isEqualTo("LANGUAGE_UNSPECIFIED");
  }

  @Test
  public void runAsync_aggregatesCodeExecutionResult_withOnlyMetadata() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          Map<String, Object> data = new HashMap<>();
          Map<String, Object> metadata = new HashMap<>();
          metadata.put("adk_type", "code_execution_result");
          consumer.accept(
              createTestEvent(new DataPart(data, metadata), TaskState.WORKING, true, false),
              agentCard);
          consumer.accept(createFinalEvent("Done"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(2);
    Part resultPart = events.get(0).content().get().parts().get().get(0);
    assertThat(resultPart.codeExecutionResult()).isPresent();
    assertThat(resultPart.codeExecutionResult().get().outcome().get().toString())
        .isEqualTo("OUTCOME_OK");
    assertThat(resultPart.codeExecutionResult().get().output()).hasValue("");
  }

  @Test
  public void runAsync_aggregatesPartialEvents_emptyFinalEvent() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
          consumer.accept(createPartialEvent("World!", true, false), agentCard);
          Task task =
              new Task.Builder()
                  .id("task-1")
                  .contextId("context-1")
                  .status(new TaskStatus(TaskState.COMPLETED))
                  .build();
          consumer.accept(new TaskEvent(task), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(3);
    assertText(events.get(0), "Hello ");
    assertNotAggregated(events.get(0));
    assertText(events.get(1), "World!");
    assertNotAggregated(events.get(1));
    Event finalEvent = events.get(2);
    assertText(finalEvent, "Hello World!");
    assertAggregated(finalEvent);
  }

  @Test
  public void runAsync_aggregatesPartialButNotNonPartialEvents() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("1", true, false), agentCard);
          consumer.accept(createPartialEvent("2", true, false), agentCard);
          consumer.accept(createPartialEvent("3", false, false), agentCard);
          consumer.accept(createPartialEvent("4", true, false), agentCard);
          consumer.accept(createFinalEvent("5"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(6);
    assertText(events.get(0), "1");
    assertRequestMetadata(events.get(0));
    assertResponseMetadata(events.get(0));
    assertNotAggregated(events.get(0));
    assertText(events.get(1), "2");
    assertRequestMetadata(events.get(1));
    assertResponseMetadata(events.get(1));
    assertNotAggregated(events.get(1));
    assertText(events.get(2), "3");
    assertRequestMetadata(events.get(2));
    assertResponseMetadata(events.get(2));
    assertNotAggregated(events.get(2));
    assertText(events.get(3), "4");
    assertRequestMetadata(events.get(3));
    assertResponseMetadata(events.get(3));
    assertNotAggregated(events.get(3));
    assertText(events.get(4), "34");
    assertRequestMetadata(events.get(4));
    // Aggregated events do not carry response metadata
    assertAggregated(events.get(4));
    assertText(events.get(5), "5");
    assertRequestMetadata(events.get(5));
    assertResponseMetadata(events.get(5));
    assertNotAggregated(events.get(5));
  }

  @Test
  public void runAsync_beforeCallbackCanShortCircuit() {
    Content shortCircuitContent =
        Content.builder()
            .role("model")
            .parts(ImmutableList.of(Part.builder().text("short circuit").build()))
            .build();
    RemoteA2AAgent agent =
        getAgentBuilder()
            .beforeAgentCallback(
                ImmutableList.<Callbacks.BeforeAgentCallback>of(
                    (CallbackContext unused) -> Maybe.just(shortCircuitContent)))
            .build();

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertText(events.get(0), "short circuit");
    verifyNoInteractions(mockClient);
  }

  @Test
  public void runAsync_blockingTaskWithErrorCodeOnArtifact_emitsAndStoresIt() {
    // ADK Python writes an event's error code on the artifact, not on the task.
    Artifact artifact =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(ImmutableList.of(new TextPart("Blocked")))
            .metadata(ImmutableMap.of("adk_error_code", "SAFETY"))
            .build();
    Task task =
        new Task.Builder()
            .id("task-1")
            .contextId("context-1")
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(ImmutableList.of(artifact))
            .build();
    mockStreamResponse(consumer -> consumer.accept(new TaskEvent(task), agentCard));

    assertErrorCodeEmittedAndStored(getAgentBuilder().streaming(false).build());
  }

  @Test
  public void runAsync_streamedStatusWithErrorCodeOnMessage_emitsAndStoresIt() {
    // ADK Python writes an event's error code on the status message, not on the update.
    Message message =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Blocked")))
            .metadata(ImmutableMap.of("adk_error_code", "SAFETY"))
            .build();
    TaskStatus status = new TaskStatus(TaskState.FAILED, message, null);
    Task task = new Task.Builder().id("task-1").contextId("context-1").status(status).build();
    TaskStatusUpdateEvent update =
        new TaskStatusUpdateEvent("task-1", status, "context-1", true, null);
    mockStreamResponse(consumer -> consumer.accept(new TaskUpdateEvent(task, update), agentCard));

    assertErrorCodeEmittedAndStored(createAgent());
  }

  @Test
  public void runAsync_streamedErrorOnlyUpdates_keepStreamedTextInOneEvent() {
    TaskStatus completed = new TaskStatus(TaskState.COMPLETED);
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
      consumer.accept(
          createErrorOnlyChunk("SAFETY", /* append= */ true, /* lastChunk= */ false), agentCard);
      consumer.accept(
          createErrorOnlyChunk("SPII", /* append= */ false, /* lastChunk= */ false), agentCard);
      consumer.accept(createErrorOnlyStatusUpdate("RECITATION"), agentCard);
      consumer.accept(createPartialEvent("world", true, false), agentCard);
      consumer.accept(
          createErrorOnlyChunk("BLOCKLIST", /* append= */ true, /* lastChunk= */ true), agentCard);
      consumer.accept(
          new TaskUpdateEvent(
              new Task.Builder().id("task-1").contextId("context-1").status(completed).build(),
              new TaskStatusUpdateEvent("task-1", completed, "context-1", true, null)),
          agentCard);
    });
    InMemoryRunner runner = new InMemoryRunner(createAgent());
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("Hi")))
            .toList()
            .blockingGet();

    assertThat(errorCodes(events))
        .containsExactly(
            new FinishReason("SAFETY"),
            new FinishReason("SPII"),
            new FinishReason("RECITATION"),
            new FinishReason("BLOCKLIST"))
        .inOrder();
    ImmutableList<Event> stored =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet()
            .immutableEvents()
            .stream()
            .filter(event -> event.author().equals("remote-agent"))
            .collect(ImmutableList.toImmutableList());
    // The mid-stream chunks are partial, and partial events are not stored. The streamed text is
    // stored as one event before the last chunk's error.
    assertThat(storedSummary(stored))
        .containsExactly("error=RECITATION", "text=Hello world", "error=BLOCKLIST")
        .inOrder();
  }

  @Test
  public void runAsync_errorOnlyLastChunkThenNewArtifact_keepsBothTextsInOrder() {
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
      consumer.accept(
          createErrorOnlyChunk("SAFETY", /* append= */ true, /* lastChunk= */ true), agentCard);
      consumer.accept(createPartialEvent("Bye", false, false), agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    assertThat(storedSummary(runStoringEvents()))
        .containsExactly("text=Hello ", "error=SAFETY", "text=Bye")
        .inOrder();
  }

  @Test
  public void runAsync_errorOnlyLastChunkThenCompleted_storesTextBeforeError() {
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialEvent("Hello ", true, false), agentCard);
      consumer.accept(
          createErrorOnlyChunk("SAFETY", /* append= */ true, /* lastChunk= */ true), agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    assertThat(storedSummary(runStoringEvents()))
        .containsExactly("text=Hello ", "error=SAFETY")
        .inOrder();
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_finalUpdateOnWorkingTask_storesTextBeforeIt() {
    TaskStatus working = new TaskStatus(TaskState.WORKING);
    doAnswer(
            invocation -> {
              List<BiConsumer<ClientEvent, AgentCard>> consumers = invocation.getArgument(1);
              Consumer<Throwable> errorConsumer = invocation.getArgument(2);
              consumers.get(0).accept(createPartialEvent("Hello ", true, false), agentCard);
              consumers
                  .get(0)
                  .accept(
                      new TaskUpdateEvent(
                          new Task.Builder()
                              .id("task-1")
                              .contextId("context-1")
                              .status(working)
                              .build(),
                          new TaskStatusUpdateEvent("task-1", working, "context-1", true, null)),
                      agentCard);
              // The a2a client signals the end of the stream with a null error.
              errorConsumer.accept(null);
              return null;
            })
        .when(mockClient)
        .sendMessage(any(Message.class), any(List.class), any(Consumer.class), any());

    ImmutableList<Event> stored = runStoringEvents();

    // The update that ends the turn comes after the streamed text.
    assertThat(stored.get(0).stringifyContent()).isEqualTo("Hello ");
    assertThat(stored.get(1).turnComplete()).hasValue(true);
  }

  private static ClientEvent completedStatusUpdate() {
    TaskStatus completed = new TaskStatus(TaskState.COMPLETED);
    return new TaskUpdateEvent(
        new Task.Builder().id("task-1").contextId("context-1").status(completed).build(),
        new TaskStatusUpdateEvent("task-1", completed, "context-1", true, null));
  }

  /** Runs the agent once through an {@link InMemoryRunner}; returns the events it stored. */
  private ImmutableList<Event> runStoringEvents() {
    InMemoryRunner runner = new InMemoryRunner(createAgent());
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    var unused =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("Hi")))
            .toList()
            .blockingGet();
    return runner
        .sessionService()
        .getSession(runner.appName(), "user", session.id(), Optional.empty())
        .blockingGet()
        .immutableEvents()
        .stream()
        .filter(event -> event.author().equals("remote-agent"))
        .collect(ImmutableList.toImmutableList());
  }

  /** Returns each stored event's text and error code, in order. */
  private static ImmutableList<String> storedSummary(List<Event> stored) {
    ImmutableList.Builder<String> summary = ImmutableList.builder();
    for (Event event : stored) {
      String text = event.stringifyContent();
      if (!text.isEmpty()) {
        summary.add("text=" + text);
      }
      event.errorCode().ifPresent(code -> summary.add("error=" + code.toString()));
    }
    return summary.build();
  }

  /** An artifact chunk whose only part does not convert, carrying {@code errorCode}. */
  private static ClientEvent createErrorOnlyChunk(
      String errorCode, boolean append, boolean lastChunk) {
    Artifact artifact =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(
                ImmutableList.of(new FilePart(new FileWithBytes("text/plain", "bad.txt", "!!!"))))
            .metadata(ImmutableMap.of("adk_error_code", errorCode))
            .build();
    Task task =
        new Task.Builder()
            .id("task-1")
            .contextId("context-1")
            .status(new TaskStatus(TaskState.WORKING))
            .build();
    TaskArtifactUpdateEvent update =
        new TaskArtifactUpdateEvent.Builder()
            .append(append)
            .lastChunk(lastChunk)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-1")
            .build();
    return new TaskUpdateEvent(task, update);
  }

  /** A working task's status update whose message's only part does not convert. */
  private static ClientEvent createErrorOnlyStatusUpdate(String errorCode) {
    TaskStatus working =
        new TaskStatus(
            TaskState.WORKING,
            new Message.Builder()
                .role(Message.Role.AGENT)
                .parts(
                    ImmutableList.of(
                        new FilePart(new FileWithBytes("text/plain", "bad.txt", "!!!"))))
                .metadata(ImmutableMap.of("adk_error_code", errorCode))
                .build(),
            null);
    return new TaskUpdateEvent(
        new Task.Builder().id("task-1").contextId("context-1").status(working).build(),
        new TaskStatusUpdateEvent("task-1", working, "context-1", false, null));
  }

  /** Runs {@code agent} once and checks that its event and the stored event carry SAFETY. */
  private void assertErrorCodeEmittedAndStored(RemoteA2AAgent agent) {
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    List<Event> events =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("Hi")))
            .toList()
            .blockingGet();

    Session stored =
        runner
            .sessionService()
            .getSession(runner.appName(), "user", session.id(), Optional.empty())
            .blockingGet();
    FinishReason safety = new FinishReason(FinishReason.Known.SAFETY);
    assertThat(errorCodes(events)).contains(safety);
    assertThat(errorCodes(stored.immutableEvents())).contains(safety);
  }

  private static ImmutableList<FinishReason> errorCodes(List<Event> events) {
    return events.stream()
        .filter(event -> event.author().equals("remote-agent"))
        .flatMap(event -> event.errorCode().stream())
        .collect(ImmutableList.toImmutableList());
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_afterStateOnlyBeforeAgentCallback_sendsTheUserMessage() {
    // A before-agent callback that only writes state lets the agent run, but leaves an event of
    // this agent with no content in the session.
    RemoteA2AAgent agent =
        getAgentBuilder()
            .beforeAgentCallback(
                ImmutableList.<Callbacks.BeforeAgentCallback>of(
                    (CallbackContext callbackContext) -> {
                      callbackContext.state().put("seen", true);
                      return Maybe.empty();
                    }))
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("hi"), agentCard));

    var unused =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("hello")))
            .toList()
            .blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient)
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    assertThat(((TextPart) messageCaptor.getValue().getParts().get(0)).getText())
        .isEqualTo("hello");
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_afterTurnBlockedByStateOnlyCallback_doesNotSendBlockedInput() {
    // The guard blocks "blocked input" without replying: it writes state and ends the invocation.
    RemoteA2AAgent agent =
        getAgentBuilder()
            .beforeAgentCallback(
                ImmutableList.<Callbacks.BeforeAgentCallback>of(
                    (CallbackContext callbackContext) -> {
                      boolean blocked =
                          callbackContext.userContent().flatMap(Content::parts).stream()
                              .flatMap(List::stream)
                              .anyMatch(part -> part.text().orElse("").equals("blocked input"));
                      if (blocked) {
                        callbackContext.state().put("blocked", true);
                        callbackContext.invocationContext().setEndInvocation(true);
                      }
                      return Maybe.empty();
                    }))
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("ok"), agentCard));

    for (String text : ImmutableList.of("first question", "blocked input", "next question")) {
      var unused =
          runner
              .runAsync("user", session.id(), Content.fromParts(Part.fromText(text)))
              .toList()
              .blockingGet();
    }

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient, times(2))
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    Message last = messageCaptor.getAllValues().get(1);
    assertThat(
            last.getParts().stream()
                .map(part -> ((TextPart) part).getText())
                .collect(ImmutableList.toImmutableList()))
        .containsExactly("next question");
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_afterFailedTurnWithStateOnlyCallback_resendsFailedInput() {
    // The callback writes state on every turn; the first turn's request fails.
    RemoteA2AAgent agent =
        getAgentBuilder()
            .beforeAgentCallback(
                ImmutableList.<Callbacks.BeforeAgentCallback>of(
                    (CallbackContext callbackContext) -> {
                      callbackContext.state().put("seen", true);
                      return Maybe.empty();
                    }))
            .build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    mockStreamError(new RuntimeException("network down"));
    var unused =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("first question")))
            .toList()
            .blockingGet();
    mockStreamResponse(consumer -> consumer.accept(createFinalEvent("ok"), agentCard));

    unused =
        runner
            .runAsync("user", session.id(), Content.fromParts(Part.fromText("second question")))
            .toList()
            .blockingGet();

    ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
    verify(mockClient, times(2))
        .sendMessage(messageCaptor.capture(), any(List.class), any(Consumer.class), any());
    assertThat(
            messageCaptor.getAllValues().get(1).getParts().stream()
                .map(part -> ((TextPart) part).getText())
                .collect(ImmutableList.toImmutableList()))
        .containsExactly("first question", "second question")
        .inOrder();
  }

  @Test
  public void runAsync_handlesClientError() {
    RemoteA2AAgent agent = createAgent();
    mockStreamError(new RuntimeException("Connection failed: secret"));

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Event failure = Iterables.getOnlyElement(events);
    assertThat(failure.author()).isEqualTo("remote-agent");
    assertThat(failure.errorMessage())
        .hasValue("Failed to communicate with the remote agent (RuntimeException)");
    assertThat(metadataValues(failure))
        .containsEntry(
            "a2a:error", "Failed to communicate with the remote agent (RuntimeException)");
    assertRequestMetadata(failure);
  }

  @Test
  public void runAsync_whenConversionThrowsFatalError_rethrowsItWithoutEvent() {
    RemoteA2AAgent agent = createAgent();
    List<io.a2a.spec.Part<?>> overflowingParts =
        new AbstractList<>() {
          @Override
          public io.a2a.spec.Part<?> get(int index) {
            throw new StackOverflowError();
          }

          @Override
          public int size() {
            return 1;
          }
        };
    mockStreamResponse(consumer ->
        consumer.accept(
            new MessageEvent(
                new Message.Builder().role(Message.Role.AGENT).parts(overflowingParts).build()),
            agentCard));
    List<Event> received = new ArrayList<>();
    Flowable<Event> events = agent.runAsync(invocationContext);

    assertThrows(StackOverflowError.class, () -> events.subscribe(received::add));
    assertThat(received).isEmpty();
  }

  @Test
  public void runAsync_whenSendMessageThrowsFatalError_rethrowsIt() throws Exception {
    RemoteA2AAgent agent = createAgent();
    doThrow(new StackOverflowError())
        .when(mockClient)
        .sendMessage(any(Message.class), anyList(), any(), any());

    Flowable<Event> events = agent.runAsync(invocationContext);

    assertThrows(StackOverflowError.class, events::test);
  }

  private static ImmutableMap<String, String> metadataValues(Event event) {
    return event.customMetadata().orElse(ImmutableList.of()).stream()
        .filter(m -> m.key().isPresent() && m.stringValue().isPresent())
        .collect(ImmutableMap.toImmutableMap(m -> m.key().get(), m -> m.stringValue().get()));
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_streamEndsAfterFinalEvent_completesOnce() {
    RemoteA2AAgent agent = createAgent();
    doAnswer(
            invocation -> {
              List<BiConsumer<ClientEvent, AgentCard>> consumers = invocation.getArgument(1);
              Consumer<Throwable> errorConsumer = invocation.getArgument(2);
              consumers.get(0).accept(createFinalEvent("Done"), agentCard);
              errorConsumer.accept(null);
              return null;
            })
        .when(mockClient)
        .sendMessage(any(Message.class), any(List.class), any(Consumer.class), any());

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertText(events.get(0), "Done");
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_streamEndsBeforeTaskFinishes_endsTurnWithErrorEvent() {
    RemoteA2AAgent agent = createAgent();
    doAnswer(
            invocation -> {
              List<BiConsumer<ClientEvent, AgentCard>> consumers = invocation.getArgument(1);
              Consumer<Throwable> errorConsumer = invocation.getArgument(2);
              consumers.get(0).accept(createPartialEvent("Half an ans", true, false), agentCard);
              errorConsumer.accept(null);
              return null;
            })
        .when(mockClient)
        .sendMessage(any(Message.class), any(List.class), any(Consumer.class), any());

    List<Event> events =
        agent.runAsync(invocationContext).test().awaitDone(5, SECONDS).assertComplete().values();

    assertThat(events).hasSize(3);
    assertText(events.get(1), "Half an ans"); // the buffered text, flushed
    Event failure = events.get(2);
    assertThat(failure.errorMessage())
        .hasValue("The remote agent's stream ended before its task finished");
    assertThat(EventConverter.contextId(failure)).isEqualTo("context-1");
    assertRequestMetadata(failure);
  }

  @Test
  @SuppressWarnings("unchecked") // cast for Mockito
  public void runAsync_streamEndsAfterMessage_completesWithoutError() {
    RemoteA2AAgent agent = createAgent();
    doAnswer(
            invocation -> {
              List<BiConsumer<ClientEvent, AgentCard>> consumers = invocation.getArgument(1);
              Consumer<Throwable> errorConsumer = invocation.getArgument(2);
              consumers.get(0).accept(createMessageEvent("Hi there"), agentCard);
              errorConsumer.accept(null);
              return null;
            })
        .when(mockClient)
        .sendMessage(any(Message.class), any(List.class), any(Consumer.class), any());

    List<Event> events =
        agent.runAsync(invocationContext).test().awaitDone(5, SECONDS).assertComplete().values();

    assertThat(events).hasSize(1);
    assertThat(events.get(0).errorMessage()).isEmpty();
  }

  @Test
  public void runAsync_whenSendMessageThrows_endsTurnWithErrorEvent() throws Exception {
    RemoteA2AAgent agent = createAgent();
    doThrow(new A2AClientException("Task not found"))
        .when(mockClient)
        .sendMessage(any(Message.class), anyList(), any(), any());

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(Iterables.getOnlyElement(events).errorMessage())
        .hasValue("Failed to communicate with the remote agent (A2AClientException)");
  }

  @Test
  public void runAsync_failedReplyToPausedTask_nextReplyStartsNewTask() {
    // Turn 1 pauses task-1 for input; the remote then rejects every request naming it.
    List<String> sentTaskIds = new ArrayList<>();
    List<List<String>> sentTexts = new ArrayList<>();
    doAnswer(
            invocation -> {
              Message message = invocation.getArgument(0);
              sentTaskIds.add(message.getTaskId());
              sentTexts.add(
                  message.getParts().stream()
                      .filter(TextPart.class::isInstance)
                      .map(part -> ((TextPart) part).getText())
                      .collect(ImmutableList.toImmutableList()));
              List<BiConsumer<ClientEvent, AgentCard>> consumers = invocation.getArgument(1);
              Consumer<Throwable> errorConsumer = invocation.getArgument(2);
              if (message.getTaskId() != null) {
                errorConsumer.accept(new RuntimeException("Task not found"));
              } else if (sentTaskIds.size() == 1) {
                consumers.get(0).accept(inputRequiredEvent(), agentCard);
              } else {
                consumers.get(0).accept(createFinalEvent("Painted."), agentCard);
              }
              return null;
            })
        .when(mockClient)
        .sendMessage(any(Message.class), anyList(), any(), any());
    InMemoryRunner runner = new InMemoryRunner(createAgent());
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    for (String text : ImmutableList.of("paint it", "blue", "red", "green")) {
      var unused =
          runner
              .runAsync("user", session.id(), Content.fromParts(Part.fromText(text)))
              .toList()
              .blockingGet();
    }

    assertThat(sentTaskIds).containsExactly(null, "task-1", null, null).inOrder();
    // The failed turn's input was maybe never received, so the next turn sends it again.
    assertThat(sentTexts.get(2)).containsExactly("blue", "red").inOrder();
    assertThat(sentTexts.get(3)).containsExactly("green");
  }

  private static ClientEvent inputRequiredEvent() {
    TaskStatus status =
        new TaskStatus(
            TaskState.INPUT_REQUIRED,
            new Message.Builder()
                .role(Message.Role.AGENT)
                .parts(ImmutableList.of(new TextPart("Which color?")))
                .build(),
            null);
    Task task = new Task.Builder().id("task-1").contextId("context-1").status(status).build();
    return new TaskUpdateEvent(
        task, new TaskStatusUpdateEvent("task-1", status, "context-1", true, null));
  }

  /** A partial appended chunk with {@code text} whose artifact carries {@code metadata}. */
  @Test
  public void runAsync_laterChunkWithoutMetadata_keepsEarlierChunksMetadata() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "Hello ",
              ImmutableMap.of(
                  "adk_error_code",
                  "MAX_TOKENS",
                  "adk_usage_metadata",
                  "{\"totalTokenCount\":7}",
                  "adk_grounding_metadata",
                  "{\"webSearchQueries\":[\"weather\"]}")),
          agentCard);
      consumer.accept(chunkWithMetadata("World!", ImmutableMap.of()), agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Event merged = aggregatedEvent(events);
    assertText(merged, "Hello World!");
    assertThat(merged.errorCode()).hasValue(new FinishReason("MAX_TOKENS"));
    assertThat(merged.usageMetadata().flatMap(u -> u.totalTokenCount())).hasValue(7);
    assertThat(merged.groundingMetadata().flatMap(g -> g.webSearchQueries()))
        .hasValue(ImmutableList.of("weather"));
  }

  @Test
  public void runAsync_lastChunkWithoutTextOnEmptyBuffer_doesNotLeakIntoLaterText() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      // A last chunk holding only a function call, with nothing buffered yet.
      consumer.accept(
          chunk(
              new DataPart(
                  ImmutableMap.of("name", "tool", "id", "fc-1", "args", ImmutableMap.of()),
                  ImmutableMap.of("adk_type", "function_call")),
              ImmutableMap.of("adk_error_code", "MAX_TOKENS"),
              /* lastChunk= */ true),
          agentCard);
      consumer.accept(chunkWithMetadata("Clean reply", ImmutableMap.of()), agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Event merged = aggregatedEvent(events);
    assertText(merged, "Clean reply");
    assertThat(merged.errorCode()).isEmpty();
  }

  @Test
  public void runAsync_chunkWithAggregatedKey_keepsOneAggregatedMarker() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      consumer.accept(
          chunkWithMetadata(
              "Hello",
              ImmutableMap.of(
                  "adk_custom_metadata", customJson(customMetadata("a2a:aggregated", "false")))),
          agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    Event merged = aggregatedEvent(events);
    assertThat(
            merged.customMetadata().orElse(ImmutableList.of()).stream()
                .filter(entry -> entry.key().orElse("").equals("a2a:aggregated"))
                .map(entry -> entry.stringValue().orElse("")))
        .containsExactly("true");
  }

  @Test
  public void runAsync_replacingLastChunk_storesAnswerAndUsageOnce() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(consumer -> {
      // As ADK Python's executor streams: the first chunk opens the artifact, the next appends,
      // and the last replaces it with the whole answer.
      consumer.accept(
          chunk(
              new TextPart("Hel"),
              ImmutableMap.of("adk_usage_metadata", "{\"totalTokenCount\":3}"),
              /* lastChunk= */ false,
              /* append= */ false),
          agentCard);
      consumer.accept(
          chunk(
              new TextPart("lo"),
              ImmutableMap.of("adk_usage_metadata", "{\"totalTokenCount\":7}"),
              /* lastChunk= */ false,
              /* append= */ true),
          agentCard);
      consumer.accept(
          chunk(
              new TextPart("Hello"),
              ImmutableMap.of("adk_usage_metadata", "{\"totalTokenCount\":7}"),
              /* lastChunk= */ true,
              /* append= */ false),
          agentCard);
      consumer.accept(completedStatusUpdate(), agentCard);
    });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    List<Event> stored =
        events.stream()
            .filter(event -> !event.partial().orElse(false))
            .filter(event -> event.content().isPresent())
            .collect(toImmutableList());
    assertThat(stored).hasSize(1);
    assertText(stored.get(0), "Hello");
    assertThat(stored.get(0).usageMetadata().flatMap(u -> u.totalTokenCount())).hasValue(7);
  }

  /** Returns the merged event among {@code events}. */
  private static Event aggregatedEvent(List<Event> events) {
    return events.stream()
        .filter(event -> !event.partial().orElse(false))
        .filter(event -> customValue(event, "a2a:aggregated").isPresent())
        .collect(MoreCollectors.onlyElement());
  }

  private ClientEvent chunkWithMetadata(String text, Map<String, Object> metadata) {
    return chunk(new TextPart(text), metadata, /* lastChunk= */ false);
  }

  private ClientEvent chunk(
      io.a2a.spec.Part<?> part, Map<String, Object> metadata, boolean lastChunk) {
    return chunk(part, metadata, lastChunk, /* append= */ true);
  }

  private ClientEvent chunk(
      io.a2a.spec.Part<?> part, Map<String, Object> metadata, boolean lastChunk, boolean append) {
    Artifact artifact =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(ImmutableList.of(part))
            .metadata(metadata)
            .build();
    Task task =
        new Task.Builder()
            .id("task-1")
            .contextId("context-1")
            .status(new TaskStatus(TaskState.WORKING))
            .artifacts(ImmutableList.of(artifact))
            .build();
    return new TaskUpdateEvent(
        task,
        new TaskArtifactUpdateEvent.Builder()
            .lastChunk(lastChunk)
            .append(append)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-1")
            .build());
  }

  /** A final completed status update with {@code metadata} and no message. */
  private static ClientEvent completedStatus(Map<String, Object> metadata) {
    TaskStatus status = new TaskStatus(TaskState.COMPLETED);
    Task task = new Task.Builder().id("task-1").contextId("context-1").status(status).build();
    return new TaskUpdateEvent(
        task, new TaskStatusUpdateEvent("task-1", status, "context-1", true, metadata));
  }

  private static CustomMetadata customMetadata(String key, String value) {
    return CustomMetadata.builder().key(key).stringValue(value).build();
  }

  private static String customJson(CustomMetadata... entries) {
    return Arrays.stream(entries).map(CustomMetadata::toJson).collect(joining(",", "[", "]"));
  }

  private static Optional<String> customValue(Event event, String key) {
    return event.customMetadata().orElse(ImmutableList.of()).stream()
        .filter(entry -> entry.key().orElse("").equals(key))
        .findFirst()
        .flatMap(CustomMetadata::stringValue);
  }

  private ClientEvent createPartialEvent(String text, boolean append, boolean lastChunk) {
    return createTestEvent(new TextPart(text), TaskState.WORKING, append, lastChunk);
  }

  private ClientEvent createPartialFunctionCallEvent(String name, String id) {
    Map<String, Object> data = new HashMap<>();
    data.put("name", name);
    data.put("id", id);
    data.put("args", new HashMap<>());
    Map<String, Object> metadata = new HashMap<>();
    metadata.put("adk_type", "function_call");

    return createTestEvent(new DataPart(data, metadata), TaskState.WORKING, true, false);
  }

  private ClientEvent createPartialCodeEvent(String code, String language) {
    Map<String, Object> data = new HashMap<>();
    data.put("code", code);
    data.put("language", language);
    Map<String, Object> metadata = new HashMap<>();
    metadata.put("adk_type", "executable_code");

    return createTestEvent(new DataPart(data, metadata), TaskState.WORKING, true, false);
  }

  private ClientEvent createPartialCodeResultEvent(String output, String outcome) {
    Map<String, Object> data = new HashMap<>();
    data.put("output", output);
    data.put("outcome", outcome);
    Map<String, Object> metadata = new HashMap<>();
    metadata.put("adk_type", "code_execution_result");

    return createTestEvent(new DataPart(data, metadata), TaskState.WORKING, true, false);
  }

  private ClientEvent createPartialFileEvent(String uri, String mimeType) {
    return createTestEvent(
        new FilePart(new FileWithUri(mimeType, "file", uri)), TaskState.WORKING, true, false);
  }

  private ClientEvent createPartialBytesFileEvent(byte[] bytes, String mimeType) {
    return createTestEvent(
        new FilePart(
            new FileWithBytes(mimeType, "file", Base64.getEncoder().encodeToString(bytes))),
        TaskState.WORKING,
        true,
        false);
  }

  @Test
  public void runAsync_requestThatFailsToSerialize_logsOnlyTheExceptionType() {
    Message message =
        sendAnswer(
            functionCall("fn", "call-1"),
            ImmutableList.of(),
            functionResponse("fn", "call-1", ImmutableMap.of("result", new ThrowingGetter())));

    assertThat(message.getParts()).hasSize(1);
    assertThat(RecordingLogs.entries())
        .containsExactly(
            new RecordingLogs.Entry(
                Level.WARN, "Failed to serialize request (JsonMappingException)", null));
  }

  @Test
  public void runAsync_responseThatFailsToSerialize_logsOnlyTheExceptionType() {
    mockStreamResponse(
        consumer -> consumer.accept(new TaskEvent(taskWithUnserializableMetadata()), agentCard));

    List<Event> events = createAgent().runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(1);
    assertThat(RecordingLogs.entries())
        .containsExactly(
            new RecordingLogs.Entry(
                Level.WARN, "Failed to serialize response metadata (JsonMappingException)", null));
  }

  @Test
  public void runAsync_aggregatedResponseThatFailsToSerialize_logsOnlyTheExceptionType() {
    // A completing last chunk marked partial converts to no event, so the buffered text becomes a
    // merged event that records that chunk as its response.
    Artifact lastChunk =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(ImmutableList.of(new TextPart("is")))
            .metadata(ImmutableMap.of("note", new ThrowingGetter()))
            .build();
    Task completedTask =
        new Task.Builder()
            .id("task-1")
            .contextId("context-1")
            .status(new TaskStatus(TaskState.COMPLETED))
            .build();
    TaskArtifactUpdateEvent lastChunkUpdate =
        new TaskArtifactUpdateEvent.Builder()
            .append(true)
            .lastChunk(true)
            .contextId("context-1")
            .artifact(lastChunk)
            .taskId("task-1")
            .metadata(ImmutableMap.of("adk_partial", true))
            .build();
    mockStreamResponse(consumer -> {
      consumer.accept(createPartialEvent("Par", true, false), agentCard);
      consumer.accept(new TaskUpdateEvent(completedTask, lastChunkUpdate), agentCard);
    });

    List<Event> events = createAgent().runAsync(invocationContext).toList().blockingGet();

    // The partial chunk, then the merged event.
    assertThat(events).hasSize(2);
    assertThat(RecordingLogs.entries())
        .containsExactly(
            new RecordingLogs.Entry(
                Level.WARN,
                "Failed to serialize response metadata for aggregated event (JsonMappingException)",
                null));
  }

  /** A completed task whose artifact metadata holds a value Jackson cannot serialize. */
  private static Task taskWithUnserializableMetadata() {
    Artifact artifact =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(ImmutableList.of(new TextPart("Paris")))
            .metadata(ImmutableMap.of("note", new ThrowingGetter()))
            .build();
    return new Task.Builder()
        .id("task-1")
        .contextId("context-1")
        .status(new TaskStatus(TaskState.COMPLETED))
        .artifacts(ImmutableList.of(artifact))
        .build();
  }

  /** A value Jackson cannot serialize: its getter throws with {@link #PEER_SECRET}. */
  private static final class ThrowingGetter {
    @SuppressWarnings("DoNotCallSuggester") // Jackson calls it; throwing is the point.
    public String getValue() {
      throw new IllegalStateException("cannot read " + PEER_SECRET);
    }
  }

  private ClientEvent createFinalEvent(String text) {
    return createTestEvent(new TextPart(text), TaskState.COMPLETED, false, false);
  }

  private ClientEvent createTerminalStatusUpdateEvent(String message, TaskState state) {
    Task task =
        new Task.Builder()
            .id("task-id-1")
            .contextId("context-1")
            .status(new TaskStatus(state))
            .build();
    TaskStatusUpdateEvent statusUpdate =
        new TaskStatusUpdateEvent.Builder()
            .taskId("task-id-1")
            .contextId("context-1")
            .status(
                new TaskStatus(
                    state,
                    new Message.Builder()
                        .role(Message.Role.AGENT)
                        .parts(ImmutableList.of(new TextPart(message)))
                        .build(),
                    null))
            .build();
    return new TaskUpdateEvent(task, statusUpdate);
  }

  private ClientEvent createFailedEvent(String errorMessage) {
    return createTerminalStatusUpdateEvent(errorMessage, TaskState.FAILED);
  }

  private ClientEvent createCanceledEvent(String message) {
    return createTerminalStatusUpdateEvent(message, TaskState.CANCELED);
  }

  private ClientEvent createMessageEvent(String text) {
    Message message =
        new Message.Builder()
            .messageId("msg-id-1")
            .role(Message.Role.AGENT)
            .parts(new TextPart(text))
            .build();
    return new MessageEvent(message);
  }

  private ClientEvent createTestEvent(
      io.a2a.spec.Part<?> part, TaskState state, boolean append, boolean lastChunk) {
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(part)).build();
    Task task =
        new Task.Builder()
            .id("task-1")
            .contextId("context-1")
            .status(new TaskStatus(state))
            .artifacts(ImmutableList.of(artifact))
            .build();

    if (state == TaskState.COMPLETED && !append && !lastChunk) {
      return new TaskEvent(task);
    }

    TaskArtifactUpdateEvent updateEvent =
        new TaskArtifactUpdateEvent.Builder()
            .lastChunk(lastChunk)
            .append(append)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-id-1")
            .build();
    return new TaskUpdateEvent(task, updateEvent);
  }

  @Test
  public void runAsync_terminatesOnFailureTaskState() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Processing data...", true, false), agentCard);
          consumer.accept(createFailedEvent("Internal Server Error"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    // The stream must terminate cleanly and include the final event with error info.
    assertThat(events).hasSize(2);
    assertText(events.get(0), "Processing data...");
    assertText(events.get(1), "Processing data..."); // aggregated/merged
    assertThat(events.get(1).errorMessage().orElse(null)).isEqualTo("Internal Server Error");
  }

  @Test
  public void runAsync_terminatesOnCanceledTaskState() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Processing data...", true, false), agentCard);
          consumer.accept(createCanceledEvent("Execution Canceled"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    // The stream must terminate cleanly and include the final event with cancellation info.
    assertThat(events).hasSize(3);
    assertText(events.get(0), "Processing data...");
    assertText(events.get(1), "Processing data..."); // aggregated
    assertText(events.get(2), "Execution Canceled"); // terminal canceled event
  }

  @Test
  public void runAsync_terminatesOnInputRequiredTaskState() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Processing data...", true, false), agentCard);
          consumer.accept(
              createTerminalStatusUpdateEvent("User Action Needed", TaskState.INPUT_REQUIRED),
              agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(3);
    assertText(events.get(0), "Processing data...");
    assertText(events.get(1), "Processing data..."); // aggregated
    assertText(events.get(2), "User Action Needed");
  }

  @Test
  public void runAsync_terminatesOnRejectedTaskState() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Analyzing request...", true, false), agentCard);
          consumer.accept(
              createTerminalStatusUpdateEvent("Execution Rejected by Policy", TaskState.REJECTED),
              agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    assertThat(events).hasSize(3);
    assertText(events.get(0), "Analyzing request...");
    assertText(events.get(1), "Analyzing request..."); // aggregated
    assertText(events.get(2), "Execution Rejected by Policy");
  }

  @Test
  public void runAsync_doesNotTerminateOnMessageEvent() {
    RemoteA2AAgent agent = createAgent();
    mockStreamResponse(
        consumer -> {
          consumer.accept(createPartialEvent("Processing data...", true, false), agentCard);
          consumer.accept(createMessageEvent("Standard chat update message"), agentCard);
          consumer.accept(createFinalEvent("Done"), agentCard);
        });

    List<Event> events = agent.runAsync(invocationContext).toList().blockingGet();

    // The stream must not terminate early on MessageEvent, and run until createFinalEvent.
    assertThat(events).hasSize(4);
    assertText(events.get(0), "Processing data...");
    assertText(events.get(1), "Processing data..."); // aggregated (flushed)
    assertText(events.get(2), "Standard chat update message"); // message event
    assertText(events.get(3), "Done"); // terminal completed event
  }

  private RemoteA2AAgent.Builder getAgentBuilder() {
    return RemoteA2AAgent.builder().name("remote-agent").a2aClient(mockClient).agentCard(agentCard);
  }

  private RemoteA2AAgent createAgent() {
    return getAgentBuilder().streaming(true).build();
  }

  /**
   * An event whose conversion throws. Conversion skips malformed peer parts and metadata, so the
   * failure is injected through a parts list that throws when read.
   */
  private ClientEvent unconvertibleEvent() {
    List<io.a2a.spec.Part<?>> unreadableParts =
        new AbstractList<>() {
          @Override
          public io.a2a.spec.Part<?> get(int index) {
            throw new IllegalArgumentException("injected");
          }

          @Override
          public int size() {
            return 1;
          }
        };
    return new MessageEvent(
        new Message.Builder().role(Message.Role.AGENT).parts(unreadableParts).build());
  }

  @SuppressWarnings("unchecked") // cast for Mockito
  private void mockStreamResponse(Consumer<BiConsumer<ClientEvent, AgentCard>> responseProducer) {
    doAnswer(
            invocation -> {
              List<BiConsumer<ClientEvent, AgentCard>> consumers = invocation.getArgument(1);
              BiConsumer<ClientEvent, AgentCard> consumer = consumers.get(0);
              responseProducer.accept(consumer);
              return null;
            })
        .when(mockClient)
        .sendMessage(any(Message.class), any(List.class), any(Consumer.class), any());
  }

  @SuppressWarnings("unchecked") // cast for Mockito
  private void mockStreamError(Throwable error) {
    doAnswer(
            invocation -> {
              Consumer<Throwable> errorConsumer = invocation.getArgument(2);
              errorConsumer.accept(error);
              return null;
            })
        .when(mockClient)
        .sendMessage(any(Message.class), any(List.class), any(Consumer.class), any());
  }

  private void assertText(Event event, String expectedText) {
    assertText(event, 0, expectedText);
  }

  private void assertText(Event event, int partIndex, String expectedText) {
    assertThat(event.content().get().parts().get().get(partIndex).text().orElse(""))
        .isEqualTo(expectedText);
  }

  private void assertThought(Event event, boolean expected) {
    assertThat(event.content().get().parts().get().get(0).thought().orElse(false))
        .isEqualTo(expected);
  }

  private void assertAggregated(Event event) {
    assertThat(event.customMetadata()).isPresent();
    List<CustomMetadata> metadata = event.customMetadata().get();

    boolean hasAggregated =
        metadata.stream()
            .anyMatch(
                m ->
                    A2AMetadata.Key.AGGREGATED.getValue().equals(m.key().orElse(""))
                        && Objects.equals(m.stringValue().orElse(""), "true"));
    boolean hasRequest =
        metadata.stream()
            .anyMatch(m -> A2AMetadata.Key.REQUEST.getValue().equals(m.key().orElse("")));

    assertThat(hasAggregated).isTrue();
    assertThat(hasRequest).isTrue();
  }

  private void assertNotAggregated(Event event) {
    if (event.customMetadata().isEmpty()) {
      return;
    }
    List<CustomMetadata> metadata = event.customMetadata().get();
    boolean hasAggregated =
        metadata.stream()
            .anyMatch(
                m ->
                    A2AMetadata.Key.AGGREGATED.getValue().equals(m.key().orElse(""))
                        && Objects.equals(m.stringValue().orElse(""), "true"));
    assertThat(hasAggregated).isFalse();
  }

  private void assertRequestMetadata(Event event) {
    assertThat(event.customMetadata()).isPresent();
    List<CustomMetadata> metadata = event.customMetadata().get();
    boolean hasRequest =
        metadata.stream()
            .anyMatch(m -> A2AMetadata.Key.REQUEST.getValue().equals(m.key().orElse("")));
    assertThat(hasRequest).isTrue();
  }

  private void assertResponseMetadata(Event event) {
    assertThat(event.customMetadata()).isPresent();
    List<CustomMetadata> metadata = event.customMetadata().get();
    boolean hasResponse =
        metadata.stream()
            .anyMatch(m -> A2AMetadata.Key.RESPONSE.getValue().equals(m.key().orElse("")));
    assertThat(hasResponse).isTrue();
  }

  private static final class TestAgent extends BaseAgent {
    TestAgent() {
      super("test_agent", "test", ImmutableList.of(), null, null);
    }

    @Override
    protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
      return Flowable.empty();
    }

    @Override
    protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
      return Flowable.empty();
    }
  }
}
