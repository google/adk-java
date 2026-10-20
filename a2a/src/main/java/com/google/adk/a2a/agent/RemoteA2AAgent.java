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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.base.Strings.emptyToNull;
import static com.google.common.base.Strings.nullToEmpty;
import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.google.adk.a2a.common.A2AMetadata;
import com.google.adk.a2a.converters.A2APartConverter;
import com.google.adk.a2a.converters.AdkMetadataKey;
import com.google.adk.a2a.converters.EventConverter;
import com.google.adk.a2a.converters.PartConverter;
import com.google.adk.a2a.converters.ResponseConverter;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Callbacks;
import com.google.adk.agents.InvocationContext;
import com.google.adk.events.Event;
import com.google.adk.models.DisallowedFileUriException;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.sessions.Session;
import com.google.adk.utils.AgentEnums.AgentOrigin;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.genai.types.Content;
import com.google.genai.types.CustomMetadata;
import com.google.genai.types.FinishReason;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.GroundingMetadata;
import com.google.genai.types.Part;
import io.a2a.client.Client;
import io.a2a.client.ClientEvent;
import io.a2a.client.MessageEvent;
import io.a2a.client.TaskEvent;
import io.a2a.client.TaskUpdateEvent;
import io.a2a.spec.A2AClientException;
import io.a2a.spec.AgentCard;
import io.a2a.spec.Message;
import io.a2a.spec.TaskArtifactUpdateEvent;
import io.a2a.spec.TaskState;
import io.a2a.spec.TaskStatusUpdateEvent;
import io.reactivex.rxjava3.core.BackpressureStrategy;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.FlowableEmitter;
import io.reactivex.rxjava3.exceptions.Exceptions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Agent that communicates with a remote A2A agent via an A2A client.
 *
 * <p>The remote agent can be specified directly by providing an {@link AgentCard} to the builder,
 * or it can be resolved automatically using the provided A2A client.
 *
 * <p>Key responsibilities of this agent include:
 *
 * <ul>
 *   <li>Agent card resolution and validation
 *   <li>Converting ADK session history events into A2A requests ({@link io.a2a.spec.Message})
 *   <li>Handling streaming and non-streaming responses from the A2A client
 *   <li>Buffering and aggregating streamed response chunks into ADK {@link
 *       com.google.adk.events.Event}s
 *   <li>Converting A2A client responses back into ADK format
 * </ul>
 *
 * <p>A failed request ends the turn with an event from this agent whose {@code errorMessage} says
 * what failed; the event records the request under {@code a2a:request}.
 */
public class RemoteA2AAgent extends BaseAgent {

  private static final Logger logger = LoggerFactory.getLogger(RemoteA2AAgent.class);
  private static final ImmutableSet<String> PAUSED_TASK_STATES =
      ImmutableSet.of(TaskState.INPUT_REQUIRED.asString(), TaskState.AUTH_REQUIRED.asString());

  // Custom metadata keys of a streamed chunk that its merged event does not keep.
  private static final ImmutableSet<String> UNBUFFERED_KEYS =
      ImmutableSet.of(
          A2AMetadata.Key.REQUEST.getValue(),
          A2AMetadata.Key.RESPONSE.getValue(),
          A2AMetadata.Key.AGGREGATED.getValue(),
          AdkMetadataKey.TASK_ID.getType(),
          AdkMetadataKey.CONTEXT_ID.getType(),
          // The keys older sessions recorded the IDs under, still read by EventConverter.
          "adk_task_id",
          "adk_context_id");
  private static final ObjectMapper objectMapper =
      new ObjectMapper().registerModule(new JavaTimeModule());

  private final AgentCard agentCard;
  private final Client a2aClient;
  private String description;
  private final boolean streaming;
  private final @Nullable A2APartConverter a2aPartConverter;
  private final FileUriPolicy fileUriPolicy;
  private final @Nullable A2ARequestMetadataProvider requestMetadataProvider;

  // Internal constructor used by builder
  private RemoteA2AAgent(Builder builder) {
    super(
        builder.name,
        builder.description,
        builder.subAgents,
        builder.beforeAgentCallback,
        builder.afterAgentCallback);

    if (builder.a2aClient == null) {
      throw new IllegalArgumentException("a2aClient cannot be null");
    }

    this.a2aClient = builder.a2aClient;
    if (builder.agentCard != null) {
      this.agentCard = builder.agentCard;
    } else {
      try {
        this.agentCard = this.a2aClient.getAgentCard();
      } catch (A2AClientException e) {
        throw new AgentCardResolutionError("Failed to resolve agent card", e);
      }
    }
    if (this.agentCard == null) {
      throw new IllegalArgumentException("agentCard cannot be null");
    }
    this.description = nullToEmpty(builder.description);
    // If builder description is empty, use the one from AgentCard
    if (this.description.isEmpty() && this.agentCard.description() != null) {
      this.description = this.agentCard.description();
    }
    this.streaming = builder.streaming && this.agentCard.capabilities().streaming();
    checkState(
        builder.fileUriPolicy == null || builder.a2aPartConverter == null,
        "Set fileUriPolicy or a2aPartConverter, not both; a custom converter can delegate to"
            + " PartConverter.defaultConverter(policy)");
    this.a2aPartConverter = builder.a2aPartConverter;
    this.fileUriPolicy =
        builder.fileUriPolicy != null ? builder.fileUriPolicy : FileUriPolicy.defaultPolicy();
    this.requestMetadataProvider = builder.requestMetadataProvider;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Builder for {@link RemoteA2AAgent}. */
  public static class Builder {
    private String name;
    private AgentCard agentCard;
    private Client a2aClient;
    private String description = "";
    private List<? extends BaseAgent> subAgents;
    private List<Callbacks.BeforeAgentCallback> beforeAgentCallback;
    private List<Callbacks.AfterAgentCallback> afterAgentCallback;
    private boolean streaming;
    private @Nullable FileUriPolicy fileUriPolicy;
    private @Nullable A2APartConverter a2aPartConverter;
    private @Nullable A2ARequestMetadataProvider requestMetadataProvider;

    @CanIgnoreReturnValue
    public Builder streaming(boolean streaming) {
      this.streaming = streaming;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder name(String name) {
      this.name = name;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder agentCard(AgentCard agentCard) {
      this.agentCard = agentCard;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder description(String description) {
      this.description = description;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder subAgents(List<? extends BaseAgent> subAgents) {
      this.subAgents = subAgents;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder beforeAgentCallback(List<Callbacks.BeforeAgentCallback> beforeAgentCallback) {
      this.beforeAgentCallback = beforeAgentCallback;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder afterAgentCallback(List<Callbacks.AfterAgentCallback> afterAgentCallback) {
      this.afterAgentCallback = afterAgentCallback;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder a2aClient(Client a2aClient) {
      this.a2aClient = a2aClient;
      return this;
    }

    /**
     * Which file URIs from the remote agent may reach the model; unset means {@link
     * FileUriPolicy#defaultPolicy()}. A part that {@link FileUriPolicy.DisallowedAction#REJECT}
     * rejects ends the turn with an error event, like any other failed request. Exclusive with
     * {@link #a2aPartConverter(A2APartConverter)}.
     */
    @CanIgnoreReturnValue
    public Builder fileUriPolicy(FileUriPolicy fileUriPolicy) {
      this.fileUriPolicy = checkNotNull(fileUriPolicy, "fileUriPolicy");
      return this;
    }

    /**
     * Converts each part the remote agent returns, in place of {@link
     * PartConverter#defaultConverter(FileUriPolicy)} with the policy bound to the invoking session
     * through {@link FileUriPolicy#forSession}. A part it rejects with a {@link
     * DisallowedFileUriException} ends the turn with an error event; one it fails to convert for
     * any other reason is skipped. Exclusive with {@link #fileUriPolicy(FileUriPolicy)}.
     */
    @CanIgnoreReturnValue
    public Builder a2aPartConverter(A2APartConverter a2aPartConverter) {
      this.a2aPartConverter = checkNotNull(a2aPartConverter, "a2aPartConverter");
      return this;
    }

    /**
     * Sets an optional provider called once for each outgoing message, after its parts and
     * identifiers have been populated. Session state is never forwarded automatically.
     */
    @CanIgnoreReturnValue
    public Builder requestMetadataProvider(@Nullable A2ARequestMetadataProvider provider) {
      this.requestMetadataProvider = provider;
      return this;
    }

    public RemoteA2AAgent build() {
      return new RemoteA2AAgent(this);
    }
  }

  public boolean isStreaming() {
    return streaming;
  }

  private Message.Builder newA2AMessage(
      InvocationContext invocationContext, Message.Role role, List<io.a2a.spec.Part<?>> parts) {
    return new Message.Builder().messageId(invocationContext.newUuid()).role(role).parts(parts);
  }

  /** Returns the message to send, or null if there are no parts to send. */
  private @Nullable Message prepareMessage(
      InvocationContext invocationContext, ImmutableList<Event> events) {
    // An answer that was all credentials answers no call, so history is sent instead.
    ImmutableList<Event> answered =
        withoutTrailingEmptyEvents(events, invocationContext.invocationId());
    Event callEvent = answered.isEmpty() ? null : EventConverter.findUserFunctionCall(answered);
    if (callEvent != null) {
      // As in ADK Python, a call that came without ids sends none.
      return newA2AMessage(
              invocationContext, Message.Role.USER, EventConverter.answerParts(answered))
          .taskId(emptyToNull(EventConverter.taskId(callEvent)))
          .contextId(emptyToNull(EventConverter.contextId(callEvent)))
          .build();
    }
    ImmutableList<io.a2a.spec.Part<?>> parts =
        EventConverter.messagePartsFromContext(invocationContext);
    if (parts.isEmpty()) {
      return null;
    }
    // The next turn continues the context of this agent's last remote response, and a text reply
    // to a task paused for input or authorization resumes it.
    String contextId = lastRemoteContextId(events);
    return newA2AMessage(invocationContext, Message.Role.USER, parts)
        .contextId(emptyToNull(contextId))
        .taskId(resumableTaskId(events, contextId))
        .build();
  }

  private Message withRequestMetadata(InvocationContext invocationContext, Message message) {
    if (requestMetadataProvider == null) {
      return message;
    }
    Map<String, Object> metadata = requestMetadataProvider.provide(invocationContext, message);
    return metadata == null
        ? message
        : new Message.Builder(message).metadata(new LinkedHashMap<>(metadata)).build();
  }

  /**
   * Returns the context ID of this agent's last event that records a remote response or a context
   * ID, or "". A response that could not be serialized still records its context ID.
   */
  private String lastRemoteContextId(ImmutableList<Event> events) {
    return events.reverse().stream()
        .filter(event -> event.author().equals(name()))
        .filter(event -> recordsResponse(event) || !EventConverter.contextId(event).isEmpty())
        .findFirst()
        .map(EventConverter::contextId)
        .orElse("");
  }

  private static boolean recordsResponse(Event event) {
    return event.customMetadata().orElse(ImmutableList.of()).stream()
        .anyMatch(m -> m.key().orElse("").equals(A2AMetadata.Key.RESPONSE.getValue()));
  }

  /**
   * Returns the ID of the task that this agent's last remote response in {@code contextId} left
   * waiting for input or authorization, or null. Returns null if a recorded failed request came
   * after that response, since the request may already have resumed the task.
   */
  private @Nullable String resumableTaskId(ImmutableList<Event> events, String contextId) {
    if (contextId.isEmpty()) {
      return null;
    }
    for (Event event : events.reverse()) {
      if (!event.author().equals(name())) {
        continue;
      }
      if (metadataValue(event, A2AMetadata.Key.ERROR).isPresent()) {
        return null;
      }
      Optional<String> response = metadataValue(event, A2AMetadata.Key.RESPONSE);
      if (response.isEmpty()) {
        // A response that kept its context ID but could not be recorded hides the task's state.
        if (!EventConverter.contextId(event).isEmpty()) {
          return null;
        }
        continue;
      }
      // The first recorded response is the one lastRemoteContextId took the context from.
      if (!PAUSED_TASK_STATES.contains(taskState(response.get()))) {
        return null;
      }
      return emptyToNull(EventConverter.taskId(event));
    }
    return null;
  }

  /** Returns the task state in a recorded response, or "" if it holds none or is not JSON. */
  private static String taskState(String response) {
    try {
      JsonNode root = objectMapper.readTree(response);
      JsonNode task = root.has("task") ? root.get("task") : root;
      return task.path("status").path("state").asText("");
    } catch (JsonProcessingException e) {
      // A response that is not JSON holds no task state, so it resumes nothing.
      return "";
    }
  }

  private static Optional<String> metadataValue(Event event, A2AMetadata.Key key) {
    return event.customMetadata().orElse(ImmutableList.of()).stream()
        .filter(m -> m.key().orElse("").equals(key.getValue()))
        .findFirst()
        .flatMap(CustomMetadata::stringValue);
  }

  /** Returns {@code events} without this agent's empty events of this invocation at the end. */
  private ImmutableList<Event> withoutTrailingEmptyEvents(
      ImmutableList<Event> events, String invocationId) {
    int end = events.size();
    while (end > 0
        && EventConverter.isEmptyEventOfInvocation(events.get(end - 1), name(), invocationId)) {
      end--;
    }
    return events.subList(0, end);
  }

  @Override
  protected Flowable<Event> runAsyncImpl(InvocationContext invocationContext) {
    // One snapshot, so the call found and the answer sent come from the same list.
    ImmutableList<Event> sessionEvents = invocationContext.session().immutableEvents();

    if (sessionEvents.isEmpty()) {
      logger.warn("No events in session, cannot send message to remote agent.");
      return Flowable.empty();
    }

    Message prepared = prepareMessage(invocationContext, sessionEvents);
    if (prepared == null) {
      // As in ADK Python, the turn still ends with an event from this agent.
      logger.warn("No parts to send to remote agent; emitting an empty event.");
      return Flowable.just(
          Event.builder()
              .id(invocationContext.newUuid())
              .invocationId(invocationContext.invocationId())
              .author(name())
              .branch(invocationContext.branch().orElse(null))
              .content(Content.builder().build())
              .timestamp(invocationContext.now().toEpochMilli())
              .build());
    }
    Message originalMessage = withRequestMetadata(invocationContext, prepared);
    String requestJson = serializeMessageToJson(originalMessage);

    return Flowable.create(
        emitter -> {
          StreamHandler handler =
              new StreamHandler(
                  emitter.serialize(),
                  invocationContext,
                  requestJson,
                  name(),
                  partConverter(invocationContext));
          ImmutableList<BiConsumer<ClientEvent, AgentCard>> consumers =
              ImmutableList.of(handler::handleEvent);
          try {
            a2aClient.sendMessage(originalMessage, consumers, handler::handleError, null);
          } catch (Throwable t) {
            // Also a conversion failure rethrown from a response delivered inside sendMessage.
            Exceptions.throwIfFatal(t);
            handler.handleError(t);
          }
        },
        BackpressureStrategy.BUFFER);
  }

  /** The converter for the remote agent's replies, which arrive in the invoking session. */
  private A2APartConverter partConverter(InvocationContext invocationContext) {
    if (a2aPartConverter != null) {
      return a2aPartConverter;
    }
    Session session = invocationContext.session();
    // A session built by hand may lack an app or user; its replies then admit no own artifacts.
    if (session.appName() == null || session.userId() == null) {
      return PartConverter.defaultConverter(fileUriPolicy);
    }
    return PartConverter.defaultConverter(
        fileUriPolicy.forSession(session.appName(), session.userId(), session.id()));
  }

  private @Nullable String serializeMessageToJson(Message message) {
    try {
      return objectMapper.writeValueAsString(message);
    } catch (JsonProcessingException e) {
      // The exception can quote the request's content, so only its type is logged.
      logger.warn("Failed to serialize request ({})", e.getClass().getSimpleName());
      return null;
    }
  }

  private static class StreamHandler {
    private final FlowableEmitter<Event> emitter;
    private final InvocationContext invocationContext;
    private final String requestJson;
    private final String agentName;
    private final A2APartConverter partConverter;

    private boolean done = false;

    /** The context ID of the last task update, which did not finish the task if not done. */
    private @Nullable String unfinishedTaskContextId = null;

    private final StringBuilder textBuffer = new StringBuilder();
    private final StringBuilder thoughtsBuffer = new StringBuilder();
    // Metadata of the buffered chunks: the latest of each field, custom metadata merged by key.
    private @Nullable GroundingMetadata bufferedGrounding;
    private @Nullable GenerateContentResponseUsageMetadata bufferedUsage;
    private @Nullable FinishReason bufferedErrorCode;
    private final Map<String, CustomMetadata> bufferedCustomMetadata = new LinkedHashMap<>();

    StreamHandler(
        FlowableEmitter<Event> emitter,
        InvocationContext invocationContext,
        String requestJson,
        String agentName,
        A2APartConverter partConverter) {
      this.emitter = emitter;
      this.invocationContext = invocationContext;
      this.requestJson = requestJson;
      this.agentName = agentName;
      this.partConverter = partConverter;
    }

    /** Handles the a2a client's error callback, which gets null when the stream ends normally. */
    synchronized void handleError(@Nullable Throwable e) {
      if (e == null) {
        handleStreamEnd();
        return;
      }
      handleError("Failed to communicate with the remote agent", e);
    }

    /**
     * Ends the turn with an event from this agent that records the failed request, as ADK Python
     * does, so the next turn neither resumes a task the request may have reached nor drops the
     * failed turn's input. The error message and the log name only the exception type, since the
     * exception message can carry the remote's data.
     */
    synchronized void handleError(String message, Throwable e) {
      // Mark the flow as done if it is already cancelled.
      if (!done) {
        done = emitter.isCancelled();
      }

      // If the flow is already done, stop processing.
      if (done) {
        return;
      }
      done = true;
      String errorMessage = message + " (" + e.getClass().getSimpleName() + ")";
      logger.error(errorMessage);
      emitter.onNext(failedTurnEvent(errorMessage, ImmutableList.of()));
      emitter.onComplete();
    }

    /**
     * Ends the turn when the stream ends before a task update finished the turn. A task left
     * unfinished is reported with an error event, as ADK Python does, but the event keeps the
     * task's context, as in ADK Kotlin, so the next turn does not resend its input.
     */
    private void handleStreamEnd() {
      if (!done) {
        done = emitter.isCancelled();
      }
      if (done) {
        return;
      }
      done = true;
      emitAggregatedEventAndClearBuffer(null);
      if (unfinishedTaskContextId != null) {
        String errorMessage = "The remote agent's stream ended before its task finished";
        logger.error(errorMessage);
        emitter.onNext(
            failedTurnEvent(
                errorMessage,
                ImmutableList.of(
                    CustomMetadata.builder()
                        .key(AdkMetadataKey.CONTEXT_ID.getType())
                        .stringValue(unfinishedTaskContextId)
                        .build())));
      }
      emitter.onComplete();
    }

    /** Returns an event from this agent with {@code errorMessage} that records the request. */
    private Event failedTurnEvent(String errorMessage, ImmutableList<CustomMetadata> metadata) {
      Event event =
          Event.builder()
              .id(invocationContext.newUuid())
              .invocationId(invocationContext.invocationId())
              .author(agentName)
              .branch(invocationContext.branch().orElse(null))
              .errorMessage(errorMessage)
              .customMetadata(
                  ImmutableList.<CustomMetadata>builder()
                      .add(
                          CustomMetadata.builder()
                              .key(A2AMetadata.Key.ERROR.getValue())
                              .stringValue(errorMessage)
                              .build())
                      .addAll(metadata)
                      .build())
              .timestamp(invocationContext.now().toEpochMilli())
              .build();
      addMetadata(event, null);
      return event;
    }

    synchronized void handleEvent(ClientEvent clientEvent, AgentCard unused) {
      // Mark the flow as done if it is already cancelled.
      if (!done) {
        done = emitter.isCancelled();
      }

      // If the flow is already done, stop processing.
      if (done) {
        return;
      }

      Optional<Event> eventOpt;
      try {
        eventOpt =
            ResponseConverter.clientEventToEvent(clientEvent, invocationContext, partConverter);
      } catch (Throwable t) {
        Exceptions.throwIfFatal(t);
        handleError("Failed to convert the remote agent's response", t);
        // Rethrow so the transport tears the connection down. Inside sendMessage, the catch around
        // it gets the throw, and the turn has already ended.
        throw t;
      }
      if (clientEvent instanceof TaskEvent taskEvent) {
        unfinishedTaskContextId = taskEvent.getTask().getContextId();
      } else if (clientEvent instanceof TaskUpdateEvent updateEvent) {
        unfinishedTaskContextId = updateEvent.getTask().getContextId();
      }
      emit(clientEvent, eventOpt);
    }

    /**
     * Emits a converted event.
     *
     * <p>Outside the conversion guard above only because of the {@code emitter} calls: RxJava's
     * contract is that a downstream {@code onNext} does not throw, so such a throw is the
     * subscriber's bug and must not be reported to that same subscriber as a failed request. The
     * surrounding aggregation bookkeeping is ADK's own; none of it throws on peer input today.
     */
    private void emit(ClientEvent clientEvent, Optional<Event> eventOpt) {
      eventOpt.ifPresent(event -> {
        addMetadata(event, clientEvent);

        if (isCompleted(clientEvent)) {
          // Terminal event, check if we can merge.
          boolean mergeResult = mergeAggregatedContentIntoEvent(event);
          if (!mergeResult) {
            emitAggregatedEventAndClearBuffer(null);
          }
        } else if (!isMidStreamEmptyUpdate(clientEvent, event)) {
          boolean isPartial = event.partial().orElse(false);
          if (isPartial) {
            if (shouldResetBuffer(clientEvent)) {
              clearBuffer();
            }
            if (bufferContent(event, clientEvent)) {
              bufferMetadata(event);
            } else {
              // Partial event with no content to buffer (e.g. tool call). Flush before emitting it.
              // A last chunk is never stored, so its metadata goes on the merged event, if any.
              if (isLastChunk(clientEvent) && hasBufferedText()) {
                bufferMetadata(event);
              }
              emitAggregatedEventAndClearBuffer(null);
            }
          } else if (isReplacingLastChunk(clientEvent) && event.content().isPresent()) {
            // The chunk holds the whole answer, so the buffered chunks are dropped, as in ADK Go.
            clearBuffer();
          } else {
            // Intermediate non-partial.
            emitAggregatedEventAndClearBuffer(null);
          }
        }
        emitter.onNext(event);
      });

      // Wait until the client receives a status payload marking the completion of the task
      // regardless of the underlying streaming or non-streaming protocol configuration.
      if (isCompleted(clientEvent)) {
        // Only complete the flow once.
        if (!done) {
          emitAggregatedEventAndClearBuffer(clientEvent);
          done = true;
          emitter.onComplete();
        }
      }
    }

    private void addMetadata(Event event, @Nullable ClientEvent clientEvent) {
      ImmutableList.Builder<CustomMetadata> eventMetadataBuilder = ImmutableList.builder();
      event.customMetadata().ifPresent(eventMetadataBuilder::addAll);
      if (requestJson != null) {
        eventMetadataBuilder.add(
            CustomMetadata.builder()
                .key(A2AMetadata.Key.REQUEST.getValue())
                .stringValue(requestJson)
                .build());
      }
      try {
        if (clientEvent != null) {
          eventMetadataBuilder.add(
              CustomMetadata.builder()
                  .key(A2AMetadata.Key.RESPONSE.getValue())
                  .stringValue(objectMapper.writeValueAsString(clientEvent))
                  .build());
        }
      } catch (JsonProcessingException e) {
        // Metadata serialization is not critical for agent execution, so we just log and continue.
        // The exception can quote the peer's response, so only its type is logged.
        logger.warn("Failed to serialize response metadata ({})", e.getClass().getSimpleName());
      }
      event.setCustomMetadata(eventMetadataBuilder.build());
    }

    /**
     * Buffers the content from the event into the text and thoughts buffers.
     *
     * @return true if the event has content that was added to the buffer, false otherwise.
     */
    private boolean bufferContent(Event event, ClientEvent clientEvent) {
      if (!shouldBuffer(clientEvent)) {
        return false;
      }

      boolean updated = false;
      for (Part part : eventParts(event)) {
        if (part.text().isPresent()) {
          String t = part.text().get();
          if (part.thought().orElse(false)) {
            thoughtsBuffer.append(t);
            updated = true;
          } else {
            textBuffer.append(t);
            updated = true;
          }
        }
      }
      return updated;
    }

    /**
     * Determines if the event should be buffered.
     *
     * <p>Buffering is used to aggregate content from partial events. We buffer events that can
     * contain content which is streamed in chunks, like {@link MessageEvent} or {@link
     * TaskArtifactUpdateEvent}. Events that do not contain content to be aggregated, like {@link
     * TaskStatusUpdateEvent} or {@link TaskEvent} without artifacts, should not be buffered.
     */
    private boolean shouldBuffer(ClientEvent event) {
      if (event instanceof TaskUpdateEvent taskUpdateEvent) {
        Object innerEvent = taskUpdateEvent.getUpdateEvent();
        return !(innerEvent instanceof TaskStatusUpdateEvent);
      }
      if (event instanceof TaskEvent taskEvent) {
        return !taskEvent.getTask().getArtifacts().isEmpty();
      }
      return true;
    }

    /**
     * Determines if text buffers should be reset before processing new content.
     *
     * <p>When receiving artifact updates via {@link TaskArtifactUpdateEvent}, if {@code append} is
     * false, it indicates the new content should replace any prior chunks. If this is not the
     * {@code last_chunk}, it means we are at the beginning of receiving a new set of chunks, so we
     * need to reset buffers to avoid appending to stale content from a prior update.
     */
    private boolean shouldResetBuffer(ClientEvent event) {
      if (event instanceof TaskUpdateEvent taskUpdateEvent) {
        Object innerEvent = taskUpdateEvent.getUpdateEvent();
        if (innerEvent instanceof TaskArtifactUpdateEvent artifactEvent) {
          return Objects.equals(artifactEvent.isAppend(), false)
              && Objects.equals(artifactEvent.isLastChunk(), false);
        }
      }
      return false;
    }

    private boolean hasBufferedText() {
      return thoughtsBuffer.length() > 0 || textBuffer.length() > 0;
    }

    private void clearBuffer() {
      thoughtsBuffer.setLength(0);
      textBuffer.setLength(0);
      bufferedGrounding = null;
      bufferedUsage = null;
      bufferedErrorCode = null;
      bufferedCustomMetadata.clear();
    }

    private void bufferMetadata(Event event) {
      event.groundingMetadata().ifPresent(value -> bufferedGrounding = value);
      // Usage is cumulative, so the latest chunk's is the total.
      event.usageMetadata().ifPresent(value -> bufferedUsage = value);
      event.errorCode().ifPresent(value -> bufferedErrorCode = value);
      for (CustomMetadata entry : event.customMetadata().orElse(ImmutableList.of())) {
        // A chunk's request, response and task and context IDs do not carry over.
        entry
            .key()
            .filter(key -> !UNBUFFERED_KEYS.contains(key))
            .ifPresent(key -> bufferedCustomMetadata.put(key, entry));
      }
    }

    private void emitAggregatedEventAndClearBuffer(@Nullable ClientEvent triggerEvent) {
      if (thoughtsBuffer.length() > 0 || textBuffer.length() > 0) {
        List<Part> parts = new ArrayList<>();
        if (thoughtsBuffer.length() > 0) {
          parts.add(Part.builder().thought(true).text(thoughtsBuffer.toString()).build());
        }
        if (textBuffer.length() > 0) {
          parts.add(Part.builder().text(textBuffer.toString()).build());
        }
        Content aggregatedContent = Content.builder().role("model").parts(parts).build();
        emitter.onNext(createAggregatedEvent(aggregatedContent, triggerEvent));
        clearBuffer();
      }
    }

    private boolean mergeAggregatedContentIntoEvent(Event event) {
      if (thoughtsBuffer.isEmpty() && textBuffer.isEmpty()) {
        return false;
      }
      boolean hasContent =
          event.content().isPresent()
              && !event.content().get().parts().orElse(ImmutableList.of()).isEmpty();
      if (hasContent) {
        return false;
      }

      List<Part> parts = new ArrayList<>();
      if (thoughtsBuffer.length() > 0) {
        parts.add(Part.builder().thought(true).text(thoughtsBuffer.toString()).build());
      }
      if (textBuffer.length() > 0) {
        parts.add(Part.builder().text(textBuffer.toString()).build());
      }
      Content aggregatedContent = Content.builder().role("model").parts(parts).build();

      event.setContent(aggregatedContent);
      if (event.groundingMetadata().isEmpty()) {
        event.setGroundingMetadata(bufferedGrounding);
      }
      if (event.usageMetadata().isEmpty()) {
        event.setUsageMetadata(bufferedUsage);
      }
      if (event.errorCode().isEmpty()) {
        event.setErrorCode(bufferedErrorCode);
      }

      // The completing event's own custom metadata is kept as is and wins over the buffered one.
      List<CustomMetadata> own = event.customMetadata().orElse(ImmutableList.of());
      ImmutableSet<String> ownKeys =
          own.stream().flatMap(entry -> entry.key().stream()).collect(toImmutableSet());
      ImmutableList.Builder<CustomMetadata> newMetadata = ImmutableList.builder();
      newMetadata.addAll(own);
      bufferedCustomMetadata.forEach((key, entry) -> {
        if (!ownKeys.contains(key)) {
          newMetadata.add(entry);
        }
      });
      newMetadata.add(
          CustomMetadata.builder()
              .key(A2AMetadata.Key.AGGREGATED.getValue())
              .stringValue("true")
              .build());
      event.setCustomMetadata(newMetadata.build());

      clearBuffer();
      return true;
    }

    private Event createAggregatedEvent(Content content, @Nullable ClientEvent triggerEvent) {
      ImmutableList.Builder<CustomMetadata> aggMetadataBuilder = ImmutableList.builder();
      aggMetadataBuilder.addAll(bufferedCustomMetadata.values());
      aggMetadataBuilder.add(
          CustomMetadata.builder()
              .key(A2AMetadata.Key.AGGREGATED.getValue())
              .stringValue("true")
              .build());
      if (requestJson != null) {
        aggMetadataBuilder.add(
            CustomMetadata.builder()
                .key(A2AMetadata.Key.REQUEST.getValue())
                .stringValue(requestJson)
                .build());
      }
      if (triggerEvent != null) {
        try {
          aggMetadataBuilder.add(
              CustomMetadata.builder()
                  .key(A2AMetadata.Key.RESPONSE.getValue())
                  .stringValue(objectMapper.writeValueAsString(triggerEvent))
                  .build());
        } catch (JsonProcessingException e) {
          logger.warn(
              "Failed to serialize response metadata for aggregated event ({})",
              e.getClass().getSimpleName());
        }
      }

      return Event.builder()
          .id(invocationContext.newUuid())
          .invocationId(invocationContext.invocationId())
          .author(agentName)
          .content(content)
          .timestamp(invocationContext.now().toEpochMilli())
          .groundingMetadata(bufferedGrounding)
          .usageMetadata(bufferedUsage)
          .errorCode(bufferedErrorCode)
          .customMetadata(aggMetadataBuilder.build())
          .build();
    }
  }

  /**
   * Returns whether {@code event}, converted from {@code clientEvent}, is a task update without
   * content that neither ends the turn nor is an artifact's last chunk, such as an error code alone
   * in the middle of a stream. It leaves the streamed text alone, as in ADK Kotlin.
   */
  private static boolean isMidStreamEmptyUpdate(ClientEvent clientEvent, Event event) {
    return clientEvent instanceof TaskUpdateEvent
        && event.content().isEmpty()
        && !event.turnComplete().orElse(false)
        && !isLastChunk(clientEvent);
  }

  private static boolean isReplacingLastChunk(ClientEvent event) {
    return event instanceof TaskUpdateEvent taskUpdateEvent
        && taskUpdateEvent.getUpdateEvent() instanceof TaskArtifactUpdateEvent artifactEvent
        && Objects.equals(artifactEvent.isLastChunk(), true)
        && Objects.equals(artifactEvent.isAppend(), false);
  }

  private static boolean isLastChunk(ClientEvent event) {
    return event instanceof TaskUpdateEvent taskUpdateEvent
        && taskUpdateEvent.getUpdateEvent() instanceof TaskArtifactUpdateEvent artifactEvent
        && Objects.equals(artifactEvent.isLastChunk(), true);
  }

  private static boolean isCompleted(ClientEvent event) {
    TaskState state;
    if (event instanceof TaskEvent taskEvent) {
      state = taskEvent.getTask().getStatus().state();
    } else if (event instanceof TaskUpdateEvent updateEvent) {
      state = updateEvent.getTask().getStatus().state();
    } else {
      return false;
    }
    return state.isFinal() || state == TaskState.INPUT_REQUIRED || state == TaskState.AUTH_REQUIRED;
  }

  private static ImmutableList<Part> eventParts(Event event) {
    return ImmutableList.copyOf(event.content().flatMap(Content::parts).orElse(ImmutableList.of()));
  }

  @Override
  protected Flowable<Event> runLiveImpl(InvocationContext invocationContext) {
    throw new UnsupportedOperationException(
        "runLiveImpl for " + getClass() + " via A2A is not implemented.");
  }

  @Override
  public AgentOrigin toolOrigin() {
    return AgentOrigin.A2A;
  }

  /** Exception thrown when the agent card cannot be resolved. */
  public static class AgentCardResolutionError extends RuntimeException {
    public AgentCardResolutionError(String message) {
      super(message);
    }

    public AgentCardResolutionError(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Exception thrown when a type error occurs. */
  public static class TypeError extends RuntimeException {
    public TypeError(String message) {
      super(message);
    }
  }
}
