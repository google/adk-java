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

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.RunConfig;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.events.Event;
import com.google.adk.models.DisallowedFileUriException;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.plugins.PluginManager;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FileData;
import com.google.genai.types.FinishReason;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.GroundingMetadata;
import io.a2a.client.ClientEvent;
import io.a2a.client.MessageEvent;
import io.a2a.client.TaskEvent;
import io.a2a.client.TaskUpdateEvent;
import io.a2a.spec.Artifact;
import io.a2a.spec.DataPart;
import io.a2a.spec.FilePart;
import io.a2a.spec.FileWithBytes;
import io.a2a.spec.FileWithUri;
import io.a2a.spec.Message;
import io.a2a.spec.Task;
import io.a2a.spec.TaskArtifactUpdateEvent;
import io.a2a.spec.TaskState;
import io.a2a.spec.TaskStatus;
import io.a2a.spec.TaskStatusUpdateEvent;
import io.a2a.spec.TextPart;
import io.reactivex.rxjava3.core.Flowable;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExternalResource;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.slf4j.event.Level;

@RunWith(JUnit4.class)
public final class ResponseConverterTest {

  // Invocation metadata an ADK Python agent writes on every task and update; no event field.
  private static final ImmutableMap<String, Object> INVOCATION_METADATA =
      ImmutableMap.of("adk_app_name", "app", "adk_user_id", "user", "adk_session_id", "session");
  private static final String USAGE = A2AMetadataKey.USAGE_METADATA.getType();
  private static final String USAGE_7 = "{\"totalTokenCount\":7}";

  @Rule public final ExternalResource logs = RecordingLogs.rule();

  private InvocationContext invocationContext;
  private Session session;

  @Before
  public void setUp() {
    session =
        Session.builder("session-1")
            .appName("demo")
            .userId("user")
            .events(ImmutableList.of())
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

  private Task.Builder testTask() {
    return new Task.Builder().id("task-1").contextId("context-1");
  }

  private static TaskStatusUpdateEvent.Builder testTaskStatusUpdateEvent() {
    return new TaskStatusUpdateEvent.Builder().taskId("task-1").contextId("context-1");
  }

  private TaskUpdateEvent statusUpdateEvent(
      TaskState state, boolean isFinal, io.a2a.spec.Part<?>... parts) {
    Message statusMessage =
        new Message.Builder().role(Message.Role.AGENT).parts(ImmutableList.copyOf(parts)).build();
    TaskStatus status = new TaskStatus(state, statusMessage, null);
    return new TaskUpdateEvent(
        testTask().status(status).build(),
        testTaskStatusUpdateEvent().isFinal(isFinal).status(status).build());
  }

  private static final String PEER_URI = "gs://peer-artifacts/app/report.pdf";
  // Outside ALLOW_PEER's prefix, so only PEER_URI distinguishes it from the default policy.
  private static final String OTHER_URI = "gs://elsewhere/app/report.pdf";
  private static final A2APartConverter ALLOW_PEER =
      PartConverter.defaultConverter(FileUriPolicy.allowPrefixes("gs://peer-artifacts/"));

  private static FilePart peerFilePart() {
    return filePart(PEER_URI);
  }

  private static FilePart filePart(String uri) {
    return new FilePart(new FileWithUri("application/pdf", "report.pdf", uri));
  }

  private static ImmutableList<String> fileUris(Event event) {
    return event.content().flatMap(Content::parts).orElse(ImmutableList.of()).stream()
        .flatMap(part -> part.fileData().flatMap(FileData::fileUri).stream())
        .collect(toImmutableList());
  }

  @Test
  public void clientEventToEvent_withConverter_appliesItToEveryEventKind() {
    ImmutableList<io.a2a.spec.Part<?>> parts =
        ImmutableList.of(peerFilePart(), filePart(OTHER_URI));
    Message message =
        new Message.Builder().messageId("msg-1").role(Message.Role.AGENT).parts(parts).build();
    Artifact artifact = new Artifact.Builder().artifactId("artifact-1").parts(parts).build();
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(ImmutableList.of(artifact))
            .build();
    Task taskWithStatusMessage =
        testTask()
            .status(
                new TaskStatus(
                    TaskState.COMPLETED,
                    new Message.Builder()
                        .messageId("status-1")
                        .role(Message.Role.AGENT)
                        .parts(parts)
                        .build(),
                    null))
            .build();
    TaskUpdateEvent statusUpdate =
        statusUpdateEvent(TaskState.COMPLETED, true, peerFilePart(), filePart(OTHER_URI));
    TaskUpdateEvent artifactUpdate =
        new TaskUpdateEvent(
            task,
            new TaskArtifactUpdateEvent.Builder()
                .lastChunk(true)
                .contextId("context-1")
                .artifact(artifact)
                .taskId("task-id-1")
                .build());
    ImmutableList<ClientEvent> events =
        ImmutableList.of(
            new MessageEvent(message),
            new TaskEvent(task),
            new TaskEvent(taskWithStatusMessage),
            statusUpdate,
            artifactUpdate);

    for (ClientEvent clientEvent : events) {
      Event withDefault =
          ResponseConverter.clientEventToEvent(clientEvent, invocationContext).get();
      Event withConverter =
          ResponseConverter.clientEventToEvent(clientEvent, invocationContext, ALLOW_PEER).get();

      assertWithMessage("default, %s", clientEvent.getClass().getSimpleName())
          .that(fileUris(withDefault))
          .isEmpty();
      assertWithMessage("converter, %s", clientEvent.getClass().getSimpleName())
          .that(fileUris(withConverter))
          .containsExactly(PEER_URI);
    }
  }

  @Test
  public void messageToEvent_pendingWithConverter_marksConvertedPartsAsThoughts() {
    Message message =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(peerFilePart(), filePart(OTHER_URI)))
            .build();

    Event event =
        ResponseConverter.messageToEvent(
            message, invocationContext, /* isPending= */ true, ALLOW_PEER);

    ImmutableList<com.google.genai.types.Part> parts =
        ImmutableList.copyOf(event.content().get().parts().get());
    assertThat(fileUris(event)).containsExactly(PEER_URI);
    assertThat(parts.get(1).text().get()).contains("file reference not loaded");
    assertThat(parts.stream().allMatch(part -> part.thought().orElse(false))).isTrue();
  }

  @Test
  public void artifactToEvent_withConverterReturningSeveralParts_keepsAllAndTracksLongRunning() {
    DataPart call =
        new DataPart(
            ImmutableMap.of("name", "approve", "id", "call-1", "args", ImmutableMap.of()),
            ImmutableMap.of(
                A2AMetadataKey.TYPE.getType(),
                A2ADataPartMetadataType.FUNCTION_CALL.getType(),
                A2AMetadataKey.IS_LONG_RUNNING.getType(),
                true));
    A2APartConverter duplicate =
        a2aPart -> {
          com.google.genai.types.Part converted =
              PartConverter.defaultConverter(FileUriPolicy.defaultPolicy()).convert(a2aPart).get(0);
          return ImmutableList.of(converted, converted);
        };
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(call)).build();

    Event event = ResponseConverter.artifactToEvent(artifact, invocationContext, duplicate);

    assertThat(event.content().get().parts().get()).hasSize(2);
    assertThat(event.longRunningToolIds()).hasValue(ImmutableSet.of("call-1"));
  }

  @Test
  public void messageToEvent_withNullConverter_throws() {
    Message message =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("hi")))
            .build();

    assertThrows(
        NullPointerException.class,
        () -> ResponseConverter.messageToEvent(message, invocationContext, null));
  }

  @Test
  public void clientEventToEvent_withMessageEvent_returnsEvent() {
    Message a2aMessage =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.USER)
            .parts(ImmutableList.of(new TextPart("Hello")))
            .build();
    MessageEvent messageEvent = new MessageEvent(a2aMessage);

    Optional<Event> optionalEvent =
        ResponseConverter.clientEventToEvent(messageEvent, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event event = optionalEvent.get();
    assertThat(event.id()).isNotEmpty();
    assertThat(event.author()).isEqualTo(invocationContext.agent().name());
    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Hello");
  }

  @Test
  public void messageToEvent_convertsMessage() {
    Message a2aMessage =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.USER)
            .parts(ImmutableList.of(new TextPart("test-message")))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.author()).isEqualTo("test_agent");
    assertThat(event.content()).isPresent();
    Content content = event.content().get();
    assertThat(content.role()).hasValue("model");
    assertThat(content.parts().get()).hasSize(1);
    assertThat(content.parts().get().get(0).text()).hasValue("test-message");
  }

  @Test
  public void messageToEvent_usesInvocationProvidersForIdAndTimestamp() {
    InvocationContext providerContext =
        invocationContext.toBuilder()
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> "fixed-uuid")
            .build();
    Message a2aMessage =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.USER)
            .parts(ImmutableList.of(new TextPart("test-message")))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, providerContext);

    assertThat(event.id()).isEqualTo("fixed-uuid");
    assertThat(event.timestamp()).isEqualTo(1234L);
  }

  @Test
  public void taskToEvent_withNoMessage_emptyEventUsesInvocationProviders() {
    InvocationContext providerContext =
        invocationContext.toBuilder()
            .instantSource(() -> Instant.ofEpochMilli(1234L))
            .uuidProvider(() -> "fixed-uuid")
            .build();
    Task task = testTask().status(new TaskStatus(TaskState.WORKING, null, null)).build();

    Event event = ResponseConverter.taskToEvent(task, providerContext);

    assertThat(event.id()).isEqualTo("fixed-uuid");
    assertThat(event.timestamp()).isEqualTo(1234L);
  }

  @Test
  public void taskToEvent_withArtifacts_returnsEventFromLastArtifact() {
    io.a2a.spec.Part<?> a2aPart = new TextPart("Artifact content");
    com.google.genai.types.Part expected =
        com.google.genai.types.Part.builder().text("Artifact content").build();
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(a2aPart)).build();
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(ImmutableList.of(artifact))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.content().get().parts().get().get(0)).isEqualTo(expected);
  }

  @Test
  public void taskToEvent_withStatusMessage_returnsEvent() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task = testTask().status(status).artifacts(null).build();
    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Status message");
  }

  @Test
  public void taskToEvent_withGroundingMetadata_returnsEvent() {
    GroundingMetadata groundingMetadata =
        GroundingMetadata.builder().webSearchQueries("test-query").build();
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(
                ImmutableMap.of(
                    A2AMetadataKey.GROUNDING_METADATA.getType(), groundingMetadata.toJson()))
            .build();
    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Status message");
    assertThat(event.groundingMetadata()).hasValue(groundingMetadata);
  }

  @Test
  public void taskToEvent_withCustomMetadata_returnsEvent() {
    ImmutableList<CustomMetadata> customMetadataList =
        ImmutableList.of(
            CustomMetadata.builder().key("test-key").stringValue("test-value").build());
    String customMetadataJson =
        customMetadataList.stream().map(CustomMetadata::toJson).collect(joining(",", "[", "]"));
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(ImmutableMap.of(A2AMetadataKey.CUSTOM_METADATA.getType(), customMetadataJson))
            .build();
    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Status message");
    assertThat(event.customMetadata().get())
        .containsExactly(
            CustomMetadata.builder().key("a2a:task_id").stringValue("task-1").build(),
            CustomMetadata.builder().key("a2a:context_id").stringValue("context-1").build(),
            CustomMetadata.builder().key("test-key").stringValue("test-value").build())
        .inOrder();
  }

  @Test
  public void messageToEvent_withBareStringErrorCode_readsIt() {
    // As ADK Python and Go send it.
    Message a2aMessage =
        agentMessage()
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

    assertThat(event.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void messageToEvent_withJsonStringErrorCode_readsIt() {
    Message a2aMessage =
        agentMessage()
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "\"SAFETY\""))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

    assertThat(event.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void messageToEvent_withEmptyErrorCode_readsNone() {
    for (String empty : ImmutableList.of("", "\"\"")) {
      Message a2aMessage =
          agentMessage()
              .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), empty))
              .build();

      Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

      assertWithMessage(empty).that(event.errorCode()).isEmpty();
    }
  }

  @Test
  public void messageToEvent_withErrorCodeNotAJsonString_readsTextAsIs() {
    // Text that is not a JSON string, such as a numeric code Go sends.
    for (String text : ImmutableList.of("418", "{}", "  ")) {
      Message a2aMessage =
          agentMessage()
              .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), text))
              .build();

      Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

      assertWithMessage(text).that(event.errorCode()).hasValue(new FinishReason(text));
    }
  }

  @Test
  public void taskToEvent_withUnparseableUsage_logsOnlyKeyAndExceptionType() {
    String secret = "PEER-SECRET-7f3a";
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .metadata(
                ImmutableMap.of(
                    A2AMetadataKey.USAGE_METADATA.getType(),
                    "{\"totalTokenCount\": \"" + secret + "\"}"))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.usageMetadata()).isEmpty();
    assertThat(RecordingLogs.entries())
        .containsExactly(
            new RecordingLogs.Entry(
                Level.WARN,
                "Dropping unparseable A2A metadata for key adk_usage_metadata"
                    + " (InvalidFormatException)",
                null));
  }

  @Test
  public void taskToEvent_withMalformedMetadata_dropsFieldsAndConverts() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(
                ImmutableMap.of(
                    A2AMetadataKey.GROUNDING_METADATA.getType(), "not-valid-json",
                    A2AMetadataKey.USAGE_METADATA.getType(), "not-valid-json",
                    A2AMetadataKey.CUSTOM_METADATA.getType(), "not-valid-json",
                    A2AMetadataKey.ERROR_CODE.getType(), ImmutableMap.of()))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Status message");
    assertThat(event.groundingMetadata()).isEmpty();
    assertThat(event.usageMetadata()).isEmpty();
    assertThat(event.errorCode()).isEmpty();
    assertThat(event.customMetadata().get())
        .containsExactly(
            CustomMetadata.builder().key("a2a:task_id").stringValue("task-1").build(),
            CustomMetadata.builder().key("a2a:context_id").stringValue("context-1").build());
  }

  @Test
  public void taskToEvent_withUnrecognizedMetadataField_dropsField() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(
                ImmutableMap.of(
                    // A nested object takes the convertValue branch rather than readValue. The
                    // genai builders reject unknown fields, so snake_case fails to convert.
                    A2AMetadataKey.GROUNDING_METADATA.getType(),
                    ImmutableMap.of("web_search_queries", ImmutableList.of("test-query"))))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.groundingMetadata()).isEmpty();
    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Status message");
  }

  @Test
  public void taskToEvent_withOneMalformedMetadataField_keepsTheValidFields() {
    GroundingMetadata groundingMetadata =
        GroundingMetadata.builder().webSearchQueries("test-query").build();
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(
                ImmutableMap.of(
                    A2AMetadataKey.GROUNDING_METADATA.getType(),
                    groundingMetadata.toJson(),
                    A2AMetadataKey.USAGE_METADATA.getType(),
                    "not-valid-json"))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.groundingMetadata()).hasValue(groundingMetadata);
    assertThat(event.usageMetadata()).isEmpty();
  }

  @Test
  public void messageToEvent_withTaskIdOnly_recordsTaskId() {
    Event event =
        ResponseConverter.messageToEvent(
            agentMessage().taskId("task-1").build(), invocationContext);

    assertThat(event.customMetadata().get())
        .containsExactly(customMetadata("a2a:task_id", "task-1"));
  }

  @Test
  public void messageToEvent_withoutTaskId_recordsContextIdAndMetadata() {
    Message a2aMessage =
        agentMessage()
            .contextId("context-1")
            .metadata(
                ImmutableMap.<String, Object>builder()
                    .putAll(forwardedMetadata(customMetadata("k", "v")))
                    .put(A2AMetadataKey.ERROR_CODE.getType(), "\"SAFETY\"")
                    .buildOrThrow())
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

    assertThat(event.customMetadata().get())
        .containsExactly(customMetadata("a2a:context_id", "context-1"), customMetadata("k", "v"))
        .inOrder();
    assertThat(event.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void messageToEvent_withoutIdsButForwardedIds_recordsNoIds() {
    Message a2aMessage =
        agentMessage()
            .metadata(
                forwardedMetadata(
                    customMetadata("a2a:task_id", "inner-task"),
                    customMetadata("a2a:context_id", "inner-context"),
                    customMetadata("adk_task_id", "legacy-task"),
                    customMetadata("adk_context_id", "legacy-context"),
                    customMetadata("k", "v")))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

    assertThat(event.customMetadata().get()).containsExactly(customMetadata("k", "v"));
  }

  @Test
  public void messageToEvent_withNullForwardedEntry_dropsIt() {
    Message a2aMessage =
        agentMessage()
            .contextId("context-1")
            .metadata(
                ImmutableMap.of(
                    A2AMetadataKey.CUSTOM_METADATA.getType(),
                    "[null," + customMetadata("k", "v").toJson() + "]"))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

    assertThat(event.customMetadata().get())
        .containsExactly(customMetadata("a2a:context_id", "context-1"), customMetadata("k", "v"))
        .inOrder();
  }

  @Test
  public void messageToEvent_withoutIdsOrMetadata_recordsNoMetadata() {
    Event event = ResponseConverter.messageToEvent(agentMessage().build(), invocationContext);

    assertThat(event.customMetadata()).isEmpty();
  }

  @Test
  public void taskToEvent_withForwardedIds_keepsOnlyItsOwnIds() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED, null, null))
            .metadata(
                forwardedMetadata(
                    customMetadata("a2a:task_id", "inner-task"),
                    customMetadata("a2a:context_id", "inner-context")))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.customMetadata().get())
        .containsExactly(
            customMetadata("a2a:task_id", "task-1"), customMetadata("a2a:context_id", "context-1"))
        .inOrder();
  }

  @Test
  public void taskToEvent_withNoMessage_returnsEmptyEvent() {
    TaskStatus status = new TaskStatus(TaskState.WORKING, null, null);
    Task task = testTask().status(status).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.invocationId()).isEqualTo(invocationContext.invocationId());
  }

  @Test
  public void taskToEvent_withInputRequired_parsesLongRunningToolIds() {
    ImmutableMap<String, Object> data =
        ImmutableMap.of("name", "myTool", "id", "call_123", "args", ImmutableMap.of());
    ImmutableMap<String, Object> metadata =
        ImmutableMap.of(
            A2AMetadataKey.TYPE.getType(),
            "function_call",
            A2AMetadataKey.IS_LONG_RUNNING.getType(),
            true);
    DataPart dataPart = new DataPart(data, metadata);
    ImmutableMap<String, Object> statusData =
        ImmutableMap.of("name", "messageTools", "id", "msg_123", "args", ImmutableMap.of());
    ImmutableMap<String, Object> statusMetadata =
        ImmutableMap.of(
            A2AMetadataKey.TYPE.getType(),
            "function_call",
            A2AMetadataKey.IS_LONG_RUNNING.getType(),
            true);
    DataPart statusDataPart = new DataPart(statusData, statusMetadata);
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(statusDataPart))
            .build();
    TaskStatus status = new TaskStatus(TaskState.INPUT_REQUIRED, statusMessage, null);

    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(dataPart)).build();
    Task task = testTask().status(status).artifacts(ImmutableList.of(artifact)).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.longRunningToolIds().get()).containsExactly("call_123", "msg_123");
  }

  @Test
  public void taskToEvent_withAuthRequired_parsesLongRunningToolIds() {
    ImmutableMap<String, Object> data =
        ImmutableMap.of("name", "myTool", "id", "call_123", "args", ImmutableMap.of());
    ImmutableMap<String, Object> metadata =
        ImmutableMap.of(
            A2AMetadataKey.TYPE.getType(),
            "function_call",
            A2AMetadataKey.IS_LONG_RUNNING.getType(),
            true);
    DataPart dataPart = new DataPart(data, metadata);
    ImmutableMap<String, Object> statusData =
        ImmutableMap.of("name", "messageTools", "id", "msg_123", "args", ImmutableMap.of());
    ImmutableMap<String, Object> statusMetadata =
        ImmutableMap.of(
            A2AMetadataKey.TYPE.getType(),
            "function_call",
            A2AMetadataKey.IS_LONG_RUNNING.getType(),
            true);
    DataPart statusDataPart = new DataPart(statusData, statusMetadata);
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(statusDataPart))
            .build();
    TaskStatus status = new TaskStatus(TaskState.AUTH_REQUIRED, statusMessage, null);

    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(dataPart)).build();
    Task task = testTask().status(status).artifacts(ImmutableList.of(artifact)).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.longRunningToolIds().get()).containsExactly("call_123", "msg_123");
    assertThat(event.turnComplete()).hasValue(true);
  }

  @Test
  public void taskToEvent_withDataPartWithoutMetadata_fallsBackToInlineJson() {
    DataPart dataPart =
        new DataPart(
            ImmutableMap.of("name", "myTool", "id", "call_123", "args", ImmutableMap.of()));
    DataPart statusDataPart =
        new DataPart(
            ImmutableMap.of("name", "messageTool", "id", "msg_123", "args", ImmutableMap.of()));
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(statusDataPart))
            .build();
    TaskStatus status = new TaskStatus(TaskState.INPUT_REQUIRED, statusMessage, null);
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(dataPart)).build();
    Task task = testTask().status(status).artifacts(ImmutableList.of(artifact)).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.longRunningToolIds().get()).isEmpty();
    List<com.google.genai.types.Part> parts = event.content().get().parts().get();
    assertThat(parts).hasSize(2);
    assertThat(parts.get(0).functionCall()).isEmpty();
    assertThat(inlineJson(parts.get(0))).contains("call_123");
    assertThat(parts.get(1).functionCall()).isEmpty();
    assertThat(inlineJson(parts.get(1))).contains("msg_123");
  }

  @Test
  public void artifactToEvent_withDataPartWithoutMetadata_fallsBackToInlineJson() {
    DataPart dataPart =
        new DataPart(
            ImmutableMap.of("name", "myTool", "id", "call_123", "args", ImmutableMap.of()));
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(dataPart)).build();

    Event event = ResponseConverter.artifactToEvent(artifact, invocationContext);

    assertThat(event.longRunningToolIds().get()).isEmpty();
    List<com.google.genai.types.Part> parts = event.content().get().parts().get();
    assertThat(parts).hasSize(1);
    assertThat(parts.get(0).functionCall()).isEmpty();
    assertThat(inlineJson(parts.get(0))).contains("call_123");
  }

  /**
   * {@return the wrapped JSON payload of a part that {@link PartConverter} carried through as
   * generic data}
   *
   * <p>A DataPart with no {@code adk_type} metadata is not converted into a function call, even
   * when its data is shaped like one; it is serialized into an inline JSON blob instead.
   */
  private static String inlineJson(com.google.genai.types.Part part) {
    assertThat(part.inlineData()).isPresent();
    assertThat(part.inlineData().get().mimeType()).hasValue("text/plain");
    return new String(part.inlineData().get().data().get(), UTF_8);
  }

  @Test
  public void taskToEvent_withMixedMetadataParts_keepsLongRunningId() {
    DataPart noMetadataPart =
        new DataPart(
            ImmutableMap.of("name", "plainTool", "id", "call_plain", "args", ImmutableMap.of()));
    DataPart longRunningPart =
        new DataPart(
            ImmutableMap.of("name", "lrTool", "id", "call_lr", "args", ImmutableMap.of()),
            ImmutableMap.of(
                A2AMetadataKey.TYPE.getType(),
                "function_call",
                A2AMetadataKey.IS_LONG_RUNNING.getType(),
                true));
    Artifact artifact =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(ImmutableList.of(noMetadataPart, longRunningPart))
            .build();
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.INPUT_REQUIRED, null, null))
            .artifacts(ImmutableList.of(artifact))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.longRunningToolIds().get()).containsExactly("call_lr");
    assertThat(event.content().get().parts().get()).hasSize(2);
  }

  @Test
  public void messageToEvent_withUnconvertiblePart_skipsOnlyThatPart() {
    Message a2aMessage =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.AGENT)
            .parts(
                ImmutableList.of(
                    new TextPart("before"), invalidBase64Part(), new TextPart("after")))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

    assertThat(event.content().get().parts().get().stream().map(p -> p.text().orElse(null)))
        .containsExactly("before", "after")
        .inOrder();
  }

  @Test
  public void messageToEvent_withRejectedFileUri_throwsInsteadOfSkipping() {
    Message a2aMessage =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("before"), peerFilePart()))
            .build();
    A2APartConverter reject =
        PartConverter.defaultConverter(
            FileUriPolicy.builder().onDisallowed(FileUriPolicy.DisallowedAction.REJECT).build());

    assertThrows(
        DisallowedFileUriException.class,
        () -> ResponseConverter.messageToEvent(a2aMessage, invocationContext, reject));
  }

  @Test
  public void messageToEvent_withNullPart_skipsIt() {
    // A peer can send a null element in "parts"; the v0.3 Message keeps the list as given.
    Message a2aMessage =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.AGENT)
            .parts(
                Arrays.<io.a2a.spec.Part<?>>asList(
                    new TextPart("before"), null, new TextPart("after")))
            .build();

    Event event = ResponseConverter.messageToEvent(a2aMessage, invocationContext);

    assertThat(event.content().get().parts().get().stream().map(p -> p.text().orElse(null)))
        .containsExactly("before", "after")
        .inOrder();
  }

  @Test
  public void clientEventToEvent_withUnconvertiblePartInStatusUpdate_skipsOnlyThatPart() {
    TaskUpdateEvent event =
        statusUpdateEvent(TaskState.WORKING, false, new TextPart("thought-1"), invalidBase64Part());

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);

    assertThat(optionalEvent).isPresent();
    assertThat(
            optionalEvent.get().content().get().parts().get().stream()
                .map(p -> p.text().orElse(null)))
        .containsExactly("thought-1");
  }

  @Test
  public void clientEventToEvent_withOnlyUnconvertibleMessagePartAndErrorCode_keepsEvent() {
    Message a2aMessage =
        agentMessage()
            .parts(ImmutableList.of(invalidBase64Part()))
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "\"SAFETY\""))
            .build();

    Optional<Event> optionalEvent =
        ResponseConverter.clientEventToEvent(new MessageEvent(a2aMessage), invocationContext);

    assertThat(optionalEvent.flatMap(Event::errorCode))
        .hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void clientEventToEvent_withOnlyUnconvertibleMessagePart_returnsEmpty() {
    Message a2aMessage =
        new Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(invalidBase64Part()))
            .build();

    Optional<Event> optionalEvent =
        ResponseConverter.clientEventToEvent(new MessageEvent(a2aMessage), invocationContext);

    assertThat(optionalEvent).isEmpty();
  }

  @Test
  public void clientEventToEvent_withOnlyUnconvertiblePartsInWorkingStatusUpdate_returnsEmpty() {
    TaskUpdateEvent event = statusUpdateEvent(TaskState.WORKING, false, invalidBase64Part());

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);

    assertThat(optionalEvent).isEmpty();
  }

  @Test
  public void
      clientEventToEvent_withOnlyUnconvertiblePartsInFinalStatusUpdate_returnsTurnComplete() {
    TaskUpdateEvent event = statusUpdateEvent(TaskState.COMPLETED, true, invalidBase64Part());

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);

    assertThat(optionalEvent).isPresent();
    Event result = optionalEvent.get();
    assertThat(result.turnComplete()).hasValue(true);
    assertThat(result.partial()).hasValue(false);
    assertThat(result.content()).isEmpty();
  }

  @Test
  public void taskToEvent_withUnconvertiblePartBeforeLongRunningCall_keepsLongRunningId() {
    DataPart longRunningPart =
        new DataPart(
            ImmutableMap.of("name", "lrTool", "id", "call_lr", "args", ImmutableMap.of()),
            ImmutableMap.of(
                A2AMetadataKey.TYPE.getType(),
                "function_call",
                A2AMetadataKey.IS_LONG_RUNNING.getType(),
                true));
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(invalidBase64Part(), longRunningPart))
            .build();
    Task task =
        testTask().status(new TaskStatus(TaskState.INPUT_REQUIRED, statusMessage, null)).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.longRunningToolIds().get()).containsExactly("call_lr");
    assertThat(event.content().get().parts().get()).hasSize(1);
  }

  @Test
  public void clientEventToEvent_withOnlyUnconvertibleArtifactPart_returnsEmpty() {
    Artifact artifact =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(ImmutableList.of(invalidBase64Part()))
            .build();
    TaskArtifactUpdateEvent updateEvent =
        new TaskArtifactUpdateEvent.Builder()
            .append(true)
            .lastChunk(false)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-1")
            .build();
    TaskUpdateEvent event =
        new TaskUpdateEvent(
            testTask().status(new TaskStatus(TaskState.WORKING)).build(), updateEvent);

    assertThat(ResponseConverter.clientEventToEvent(event, invocationContext)).isEmpty();
  }

  @Test
  public void taskToEvent_withFailedState_setsErrorCode() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Task failed")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.FAILED, statusMessage, null);
    Task task = testTask().status(status).artifacts(ImmutableList.of()).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.errorMessage()).hasValue("Task failed");
  }

  @Test
  public void taskToEvent_withFinalEvent_returnsEmptyEvent() {
    TaskStatus status = new TaskStatus(TaskState.COMPLETED);
    Task task = testTask().status(status).artifacts(ImmutableList.of()).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.invocationId()).isEqualTo(invocationContext.invocationId());
    assertThat(event.turnComplete()).hasValue(true);
    assertThat(event.content().flatMap(Content::parts).orElse(ImmutableList.of())).isEmpty();
  }

  @Test
  public void taskToEvent_withEmptyParts_returnsEmptyEvent() {
    TaskStatus status = new TaskStatus(TaskState.SUBMITTED);
    Task task = testTask().status(status).artifacts(ImmutableList.of()).build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.invocationId()).isEqualTo(invocationContext.invocationId());
    assertThat(event.content()).isPresent();
    assertThat(event.content().get().parts().orElse(ImmutableList.of())).isEmpty();
  }

  @Test
  public void clientEventToEvent_withTaskUpdateEventAndThought_returnsThoughtEvent() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("thought-1")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task = testTask().status(status).build();
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent("task-id-1", status, "context-1", false, null);
    TaskUpdateEvent event = new TaskUpdateEvent(task, updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.content().get().parts().get().get(0).text()).hasValue("thought-1");
    assertThat(resultEvent.content().get().parts().get().get(0).thought().get()).isTrue();
  }

  @Test
  public void clientEventToEvent_withTaskArtifactUpdateEvent_withLastChunkTrue_returnsTaskEvent() {
    io.a2a.spec.Part<?> a2aPart = new TextPart("Artifact content");
    com.google.genai.types.Part expected =
        com.google.genai.types.Part.builder().text("Artifact content").build();
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(a2aPart)).build();
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(ImmutableList.of(artifact))
            .build();
    TaskArtifactUpdateEvent updateEvent =
        new TaskArtifactUpdateEvent.Builder()
            .lastChunk(true)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-id-1")
            .build();
    TaskUpdateEvent event = new TaskUpdateEvent(task, updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.content().get().parts().get().get(0)).isEqualTo(expected);
  }

  @Test
  public void
      clientEventToEvent_withTaskArtifactUpdateEvent_withLastChunkFalse_returnsHandlingPartialEvent() {
    io.a2a.spec.Part<?> a2aPart = new TextPart("Artifact content");
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(a2aPart)).build();
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(ImmutableList.of(artifact))
            .build();
    TaskArtifactUpdateEvent updateEvent =
        new TaskArtifactUpdateEvent.Builder()
            .lastChunk(false)
            .append(false)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-id-1")
            .build();
    TaskUpdateEvent event = new TaskUpdateEvent(task, updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.partial().orElse(false)).isTrue();
  }

  @Test
  public void clientEventToEvent_withFinalTaskStatusUpdateEvent_withMessage_returnsEvent() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Final status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.COMPLETED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        testTaskStatusUpdateEvent().isFinal(true).status(status).build();

    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.content().get().parts().get().get(0).text())
        .hasValue("Final status message");
    assertThat(resultEvent.content().get().parts().get().get(0).thought()).hasValue(false);
    assertThat(resultEvent.partial().orElse(false)).isFalse();
    assertThat(resultEvent.turnComplete()).hasValue(true);
  }

  @Test
  public void clientEventToEvent_withMetadataOnStatusMessage_readsIt() {
    // ADK Python writes the error code on the status message and its invocation on the update.
    Message statusMessage =
        agentMessage()
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))
            .build();
    TaskStatus status = new TaskStatus(TaskState.COMPLETED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent("task-id-1", status, "context-1", true, INVOCATION_METADATA);
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);

    assertThat(optionalEvent.flatMap(Event::errorCode))
        .hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void clientEventToEvent_withMetadataOnArtifact_readsIt() {
    Artifact artifact =
        artifact("artifact-1", ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"));
    TaskArtifactUpdateEvent updateEvent =
        new TaskArtifactUpdateEvent.Builder()
            .lastChunk(true)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-1")
            .metadata(INVOCATION_METADATA)
            .build();
    TaskUpdateEvent event =
        new TaskUpdateEvent(
            testTask().status(new TaskStatus(TaskState.WORKING)).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);

    assertThat(optionalEvent.flatMap(Event::errorCode))
        .hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void clientEventToEvent_withMetadataOnUpdateAndArtifact_prefersArtifactAndFillsInKeys() {
    Artifact artifact =
        artifact("artifact-1", ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"));
    TaskArtifactUpdateEvent updateEvent =
        new TaskArtifactUpdateEvent.Builder()
            .lastChunk(true)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-1")
            .metadata(
                ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "MAX_TOKENS", USAGE, USAGE_7))
            .build();
    TaskUpdateEvent event =
        new TaskUpdateEvent(
            testTask().status(new TaskStatus(TaskState.WORKING)).build(), updateEvent);

    Event result = ResponseConverter.clientEventToEvent(event, invocationContext).orElseThrow();

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(totalTokens(result)).hasValue(7);
  }

  @Test
  public void clientEventToEvent_withMetadataOnUpdateAndStatusMessage_prefersStatusMessage() {
    Message statusMessage =
        agentMessage()
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))
            .build();
    TaskStatus status = new TaskStatus(TaskState.COMPLETED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent(
            "task-id-1",
            status,
            "context-1",
            true,
            ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "MAX_TOKENS"));
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);

    assertThat(optionalEvent.flatMap(Event::errorCode))
        .hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void clientEventToEvent_withNullKeyOnStatusMessage_keepsUpdatesKey() {
    Map<String, Object> messageMetadata = new HashMap<>();
    messageMetadata.put(A2AMetadataKey.ERROR_CODE.getType(), null);
    Message statusMessage = agentMessage().metadata(messageMetadata).build();
    TaskStatus status = new TaskStatus(TaskState.COMPLETED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent(
            "task-id-1",
            status,
            "context-1",
            true,
            ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"));
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);

    assertThat(optionalEvent.flatMap(Event::errorCode))
        .hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void clientEventToEvent_withMetadataOnStatusMessageOfWorkingUpdate_readsIt() {
    Message statusMessage = agentMessage().metadata(ImmutableMap.of(USAGE, USAGE_7)).build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent("task-id-1", status, "context-1", false, INVOCATION_METADATA);
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Event result = ResponseConverter.clientEventToEvent(event, invocationContext).orElseThrow();

    assertThat(result.turnComplete().orElse(false)).isFalse();
    assertThat(totalTokens(result)).hasValue(7);
  }

  @Test
  public void taskToEvent_withMetadataOnArtifactAndStatusMessage_readsOnlyArtifact() {
    Task task =
        testTask()
            .status(
                new TaskStatus(
                    TaskState.COMPLETED,
                    agentMessage()
                        .metadata(
                            ImmutableMap.of(
                                A2AMetadataKey.ERROR_CODE.getType(), "MAX_TOKENS", USAGE, USAGE_7))
                        .build(),
                    null))
            .artifacts(
                ImmutableList.of(
                    artifact(
                        "artifact-1",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .metadata(INVOCATION_METADATA)
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(result.usageMetadata()).isEmpty();
  }

  @Test
  public void taskToEvent_withMultipleArtifacts_takesFirstThatSetsAField() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact("artifact-1", INVOCATION_METADATA),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY")),
                    artifact(
                        "artifact-3",
                        ImmutableMap.of(
                            A2AMetadataKey.ERROR_CODE.getType(), "MAX_TOKENS", USAGE, USAGE_7))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(result.usageMetadata()).isEmpty();
  }

  @Test
  public void taskToEvent_withArtifactWithoutEventFields_readsStatusMessage() {
    Task task =
        testTask()
            .status(
                new TaskStatus(
                    TaskState.FAILED,
                    agentMessage()
                        .parts(ImmutableList.of(new TextPart("Blocked by safety")))
                        .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))
                        .build(),
                    null))
            .artifacts(ImmutableList.of(artifact("artifact-1", INVOCATION_METADATA)))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(result.errorMessage()).hasValue("Blocked by safety");
  }

  @Test
  public void taskToEvent_withMetadataOnTaskAndStatusMessage_fillsInMissingKeys() {
    Task task =
        testTask()
            .status(
                new TaskStatus(
                    TaskState.COMPLETED,
                    agentMessage()
                        .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))
                        .build(),
                    null))
            .metadata(
                ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "MAX_TOKENS", USAGE, USAGE_7))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(totalTokens(result)).hasValue(7);
  }

  @Test
  public void taskToEvent_withUnparseableFieldOnFirstArtifact_takesNextArtifact() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact("artifact-1", ImmutableMap.of(USAGE, "not json")),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void taskToEvent_withCitationOnFirstArtifact_skipsLaterArtifacts() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact(
                        "artifact-1",
                        ImmutableMap.of(
                            "adk_citation_metadata",
                            ImmutableMap.of("citations", ImmutableList.of()))),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).isEmpty();
  }

  @Test
  public void taskToEvent_withOnlyJavaCustomMetadataOnFirstArtifact_readsIt() {
    String customMetadataJson =
        "[" + CustomMetadata.builder().key("topic").stringValue("weather").build().toJson() + "]";
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact(
                        "artifact-1",
                        ImmutableMap.of(
                            A2AMetadataKey.CUSTOM_METADATA.getType(), customMetadataJson)),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).isEmpty();
    assertThat(
            result.customMetadata().orElse(ImmutableList.of()).stream()
                .map(entry -> entry.key().orElse("")))
        .contains("topic");
  }

  @Test
  public void taskToEvent_withEmptyCustomMetadataListOnFirstArtifact_takesNextArtifact() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact(
                        "artifact-1",
                        ImmutableMap.of(A2AMetadataKey.CUSTOM_METADATA.getType(), "[]")),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void taskToEvent_withNullMetadataOnFirstArtifact_takesNextArtifact() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    new Artifact.Builder()
                        .artifactId("artifact-1")
                        .parts(ImmutableList.of(new TextPart("Answer")))
                        .build(),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void taskToEvent_withJsonStringUsageOnFirstArtifact_skipsLaterArtifacts() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact("artifact-1", ImmutableMap.of(USAGE, USAGE_7)),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(totalTokens(result)).hasValue(7);
    assertThat(result.errorCode()).isEmpty();
  }

  @Test
  public void taskToEvent_withJsonNullErrorCodeOnFirstArtifact_takesNextArtifact() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact(
                        "artifact-1", ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "null")),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
  }

  @Test
  public void taskToEvent_withGroundingOnFirstArtifact_skipsLaterArtifacts() {
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact(
                        "artifact-1",
                        ImmutableMap.of(
                            A2AMetadataKey.GROUNDING_METADATA.getType(),
                            ImmutableMap.of("webSearchQueries", ImmutableList.of("weather")))),
                    artifact(
                        "artifact-2",
                        ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.groundingMetadata()).isPresent();
    assertThat(result.errorCode()).isEmpty();
  }

  @Test
  public void taskToEvent_withCustomMetadataMapFromAdkPython_readsOtherFields() {
    // ADK Python sends custom metadata as a map, which ADK Java's custom metadata list cannot hold.
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(
                ImmutableList.of(
                    artifact(
                        "artifact-1",
                        ImmutableMap.of(
                            A2AMetadataKey.CUSTOM_METADATA.getType(),
                            ImmutableMap.of("topic", "weather"),
                            A2AMetadataKey.ERROR_CODE.getType(),
                            "SAFETY"))))
            .build();

    Event result = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(
            result.customMetadata().orElse(ImmutableList.of()).stream()
                .map(entry -> entry.key().orElse("")))
        .containsExactly("a2a:task_id", "a2a:context_id");
  }

  @Test
  public void clientEventToEvent_withOnlyUnconvertibleArtifactPartAndErrorCode_keepsEvent() {
    Event result =
        ResponseConverter.clientEventToEvent(
                unconvertibleArtifactUpdate(
                    /* append= */ false, /* lastChunk= */ true, "SAFETY", null),
                invocationContext)
            .orElseThrow();

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(result.content()).isEmpty();
    assertThat(result.partial().orElse(false)).isFalse();
  }

  @Test
  public void clientEventToEvent_withOnlyUnconvertibleAppendedLastChunkAndErrorCode_isFinal() {
    Event result =
        ResponseConverter.clientEventToEvent(
                unconvertibleArtifactUpdate(
                    /* append= */ true, /* lastChunk= */ true, "SAFETY", null),
                invocationContext)
            .orElseThrow();

    assertThat(result.partial().orElse(false)).isFalse();
  }

  @Test
  public void clientEventToEvent_withOnlyUnconvertibleMidStreamChunkAndErrorCode_isPartial() {
    Event result =
        ResponseConverter.clientEventToEvent(
                unconvertibleArtifactUpdate(
                    /* append= */ true, /* lastChunk= */ false, "SAFETY", null),
                invocationContext)
            .orElseThrow();

    assertThat(result.partial()).hasValue(true);
  }

  @Test
  public void
      clientEventToEvent_withOnlyUnconvertibleArtifactPartAndErrorCodeOnUpdate_returnsEmpty() {
    // As in ADK Python, only the artifact's own error code keeps an event with no content.
    assertThat(
            ResponseConverter.clientEventToEvent(
                unconvertibleArtifactUpdate(
                    /* append= */ false, /* lastChunk= */ true, null, "SAFETY"),
                invocationContext))
        .isEmpty();
  }

  @Test
  public void
      clientEventToEvent_withOnlyUnconvertiblePartsAndErrorCodeInWorkingStatus_keepsEvent() {
    Message statusMessage =
        agentMessage()
            .parts(ImmutableList.of(invalidBase64Part()))
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent("task-1", status, "context-1", false, null);
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Event result = ResponseConverter.clientEventToEvent(event, invocationContext).orElseThrow();

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(result.content()).isEmpty();
    assertThat(result.turnComplete().orElse(false)).isFalse();
  }

  @Test
  public void
      clientEventToEvent_withOnlyUnconvertiblePartsAndErrorCodeOnWorkingUpdate_returnsEmpty() {
    // As in ADK Python, only the status message's own error code keeps an event with no content.
    Message statusMessage = agentMessage().parts(ImmutableList.of(invalidBase64Part())).build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent(
            "task-1",
            status,
            "context-1",
            false,
            ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"));
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    assertThat(ResponseConverter.clientEventToEvent(event, invocationContext)).isEmpty();
  }

  @Test
  public void clientEventToEvent_withMetadataOnUpdateAndStatusMessage_fillsInMissingKeys() {
    Message statusMessage =
        agentMessage()
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "SAFETY"))
            .build();
    TaskStatus status = new TaskStatus(TaskState.COMPLETED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent(
            "task-id-1", status, "context-1", true, ImmutableMap.of(USAGE, USAGE_7));
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Event result = ResponseConverter.clientEventToEvent(event, invocationContext).orElseThrow();

    assertThat(result.errorCode()).hasValue(new FinishReason(FinishReason.Known.SAFETY));
    assertThat(totalTokens(result)).hasValue(7);
  }

  @Test
  public void clientEventToEvent_withFinalTaskStatusUpdateEvent_withoutMessage_returnsEvent() {
    TaskStatus status = new TaskStatus(TaskState.COMPLETED, null, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent("task-id-1", status, "context-1", true, null);
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.turnComplete()).hasValue(true);
  }

  @Test
  public void
      clientEventToEvent_withAuthRequiredTaskStatusUpdateEvent_evenIfNonFinal_returnsTurnComplete() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Auth required message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.AUTH_REQUIRED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        testTaskStatusUpdateEvent().isFinal(false).status(status).build();

    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.content().get().parts().get().get(0).text())
        .hasValue("Auth required message");
    assertThat(resultEvent.partial().orElse(false)).isFalse();
    assertThat(resultEvent.turnComplete()).hasValue(true);
  }

  @Test
  public void
      clientEventToEvent_withInputRequiredTaskStatusUpdateEvent_evenIfNonFinal_returnsTurnComplete() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Input required message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.INPUT_REQUIRED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        testTaskStatusUpdateEvent().isFinal(false).status(status).build();

    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.content().get().parts().get().get(0).text())
        .hasValue("Input required message");
    assertThat(resultEvent.partial().orElse(false)).isFalse();
    assertThat(resultEvent.turnComplete()).hasValue(true);
  }

  @Test
  public void clientEventToEvent_withNonFinalTaskStatusUpdateEvent_withoutMessage_returnsEmpty() {
    TaskStatus status = new TaskStatus(TaskState.WORKING, null, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent("task-id-1", status, "context-1", false, null);
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isEmpty();
  }

  @Test
  public void clientEventToEvent_withFailedTaskStatusUpdateEvent_returnsErrorEvent() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Task failed")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.FAILED, statusMessage, null);
    TaskStatusUpdateEvent updateEvent =
        new TaskStatusUpdateEvent("task-id-1", status, "context-1", true, null);
    TaskUpdateEvent event = new TaskUpdateEvent(testTask().status(status).build(), updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isPresent();
    Event resultEvent = optionalEvent.get();
    assertThat(resultEvent.errorMessage()).hasValue("Task failed");
    assertThat(resultEvent.turnComplete()).hasValue(true);
  }

  @Test
  public void taskToEvent_withInvalidMetadata_dropsFieldInsteadOfThrowing() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(
                ImmutableMap.of(A2AMetadataKey.GROUNDING_METADATA.getType(), "{ invalid json ]"))
            .build();

    Event event = ResponseConverter.taskToEvent(task, invocationContext);

    assertThat(event.groundingMetadata()).isEmpty();
    assertThat(event.content().get().parts().get().get(0).text()).hasValue("Status message");
  }

  @Test
  public void taskToEvent_withErrorCode_returnsEvent() {
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), "\"STOP\""))
            .build();
    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.errorCode()).hasValue(new FinishReason(FinishReason.Known.STOP));
  }

  @Test
  public void taskToEvent_withUsageMetadata_returnsEvent() {
    GenerateContentResponseUsageMetadata usageMetadata =
        GenerateContentResponseUsageMetadata.builder()
            .promptTokenCount(10)
            .candidatesTokenCount(20)
            .totalTokenCount(30)
            .build();
    Message statusMessage =
        new Message.Builder()
            .role(Message.Role.AGENT)
            .parts(ImmutableList.of(new TextPart("Status message")))
            .build();
    TaskStatus status = new TaskStatus(TaskState.WORKING, statusMessage, null);
    Task task =
        testTask()
            .status(status)
            .artifacts(null)
            .metadata(
                ImmutableMap.of(A2AMetadataKey.USAGE_METADATA.getType(), usageMetadata.toJson()))
            .build();
    Event event = ResponseConverter.taskToEvent(task, invocationContext);
    assertThat(event).isNotNull();
    assertThat(event.usageMetadata()).hasValue(usageMetadata);
  }

  @Test
  public void clientEventToEvent_withTaskArtifactUpdateEventAndPartialTrue_returnsEmpty() {
    io.a2a.spec.Part<?> a2aPart = new TextPart("Artifact content");
    Artifact artifact =
        new Artifact.Builder().artifactId("artifact-1").parts(ImmutableList.of(a2aPart)).build();
    Task task =
        testTask()
            .status(new TaskStatus(TaskState.COMPLETED))
            .artifacts(ImmutableList.of(artifact))
            .build();
    TaskArtifactUpdateEvent updateEvent =
        new TaskArtifactUpdateEvent.Builder()
            .lastChunk(true)
            .metadata(ImmutableMap.of(A2AMetadataKey.PARTIAL.getType(), true))
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-id-1")
            .build();
    TaskUpdateEvent event = new TaskUpdateEvent(task, updateEvent);

    Optional<Event> optionalEvent = ResponseConverter.clientEventToEvent(event, invocationContext);
    assertThat(optionalEvent).isEmpty();
  }

  /** An artifact update for task-1 whose only part does not convert. */
  private TaskUpdateEvent unconvertibleArtifactUpdate(
      boolean append,
      boolean lastChunk,
      @Nullable String artifactErrorCode,
      @Nullable String updateErrorCode) {
    Artifact artifact =
        new Artifact.Builder()
            .artifactId("artifact-1")
            .parts(ImmutableList.of(invalidBase64Part()))
            .metadata(
                artifactErrorCode == null
                    ? ImmutableMap.of()
                    : ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), artifactErrorCode))
            .build();
    TaskArtifactUpdateEvent update =
        new TaskArtifactUpdateEvent.Builder()
            .append(append)
            .lastChunk(lastChunk)
            .contextId("context-1")
            .artifact(artifact)
            .taskId("task-1")
            .metadata(
                updateErrorCode == null
                    ? ImmutableMap.of()
                    : ImmutableMap.of(A2AMetadataKey.ERROR_CODE.getType(), updateErrorCode))
            .build();
    return new TaskUpdateEvent(
        testTask().status(new TaskStatus(TaskState.WORKING)).build(), update);
  }

  /** An artifact with one text part and {@code metadata}. */
  private static Artifact artifact(String id, Map<String, Object> metadata) {
    return new Artifact.Builder()
        .artifactId(id)
        .parts(ImmutableList.of(new TextPart("Answer")))
        .metadata(metadata)
        .build();
  }

  private static Optional<Integer> totalTokens(Event event) {
    return event.usageMetadata().flatMap(GenerateContentResponseUsageMetadata::totalTokenCount);
  }

  /** A file part whose bytes are not valid base64, so {@link PartConverter} cannot convert it. */
  private static FilePart invalidBase64Part() {
    return new FilePart(new FileWithBytes("text/plain", "bad.txt", "!!!"));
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

  private static Message.Builder agentMessage() {
    return new Message.Builder()
        .messageId("msg-1")
        .role(Message.Role.AGENT)
        .parts(ImmutableList.of(new TextPart("Hello")));
  }

  private static CustomMetadata customMetadata(String key, String value) {
    return CustomMetadata.builder().key(key).stringValue(value).build();
  }

  /** A2A metadata forwarding {@code entries} as the remote agent's custom metadata. */
  private static ImmutableMap<String, Object> forwardedMetadata(CustomMetadata... entries) {
    String json =
        Arrays.stream(entries).map(CustomMetadata::toJson).collect(joining(",", "[", "]"));
    return ImmutableMap.of(A2AMetadataKey.CUSTOM_METADATA.getType(), json);
  }
}
