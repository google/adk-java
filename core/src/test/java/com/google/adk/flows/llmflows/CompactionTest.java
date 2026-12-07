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

package com.google.adk.flows.llmflows;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.events.Event;
import com.google.adk.models.LlmRequest;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.Session;
import com.google.adk.summarizer.BaseEventSummarizer;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.Optional;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class CompactionTest {

  private InvocationContext context;
  private LlmRequest request;
  private Session session;
  private BaseSessionService sessionService;
  private BaseEventSummarizer summarizer;

  @Before
  public void setUp() {
    context = mock(InvocationContext.class);
    request = LlmRequest.builder().build();
    session = Session.builder("test-session").build();
    sessionService = mock(BaseSessionService.class);
    summarizer = mock(BaseEventSummarizer.class);

    when(context.session()).thenReturn(session);
    when(context.sessionService()).thenReturn(sessionService);
    when(context.agent()).thenReturn(LlmAgent.builder().name("agent").build());
  }

  @Test
  public void processRequest_noConfig_doesNothing() {
    when(context.eventsCompactionConfig()).thenReturn(Optional.empty());

    Compaction compaction = new Compaction();
    compaction
        .processRequest(context, request)
        .test()
        .assertNoErrors()
        .assertValue(r -> r.updatedRequest() == request);

    verify(sessionService, never()).appendEvent(any(), any());
  }

  @Test
  public void processRequest_withConfig_triggersCompaction() {
    // Setup config with threshold 100
    EventsCompactionConfig config = new EventsCompactionConfig(5, 1, summarizer, 100, 2);
    when(context.eventsCompactionConfig()).thenReturn(Optional.of(config));

    // Setup events with usage > 100 to trigger compaction
    Event event1 = Event.builder().timestamp(1).build();
    Event event2 = Event.builder().timestamp(2).build();
    Event event3 = eventWithPromptTokenCount(3, 200);

    session =
        Session.builder("test-session").events(ImmutableList.of(event1, event2, event3)).build();
    when(context.session()).thenReturn(session);

    // Summarizer mock
    Event summaryEvent = Event.builder().id("summary").timestamp(4).build();
    when(summarizer.summarizeEvents(any())).thenReturn(Maybe.just(summaryEvent));
    when(sessionService.appendEvent(any(), any())).thenReturn(Single.just(summaryEvent));

    Compaction compaction = new Compaction();
    compaction
        .processRequest(context, request)
        .test()
        .assertNoErrors()
        .assertValue(r -> r.updatedRequest() == request);

    // Verify compaction happened and result was appended
    verify(sessionService).appendEvent(eq(session), eq(summaryEvent));
  }

  @Test
  public void processRequest_inAScope_compactsOnlyThatScope() {
    EventsCompactionConfig config = new EventsCompactionConfig(5, 1, summarizer, 100, 1);
    when(context.eventsCompactionConfig()).thenReturn(Optional.of(config));
    when(context.isolationScope()).thenReturn(Optional.of("t1"));
    Event taskTurn = scoped(Event.builder().timestamp(1), "t1");
    Event otherTurn = Event.builder().timestamp(2).build();
    Event taskReply =
        scoped(
            Event.builder()
                .timestamp(3)
                .author("agent")
                .usageMetadata(
                    GenerateContentResponseUsageMetadata.builder().promptTokenCount(200).build()),
            "t1");
    // A helper's later small count in the scope measures its own prompt, not the agent's.
    Event helperReply =
        scoped(
            Event.builder()
                .timestamp(4)
                .author("helper")
                .usageMetadata(
                    GenerateContentResponseUsageMetadata.builder().promptTokenCount(10).build()),
            "t1");
    session =
        Session.builder("test-session")
            .events(ImmutableList.of(taskTurn, otherTurn, taskReply, helperReply))
            .build();
    when(context.session()).thenReturn(session);
    Event summaryEvent = Event.builder().id("summary").timestamp(5).build();
    when(summarizer.summarizeEvents(any())).thenReturn(Maybe.just(summaryEvent));
    when(sessionService.appendEvent(any(), any())).thenReturn(Single.just(summaryEvent));

    new Compaction().processRequest(context, request).test().assertNoErrors();

    verify(summarizer).summarizeEvents(eq(ImmutableList.of(taskTurn, taskReply)));
    verify(sessionService)
        .appendEvent(eq(session), eq(summaryEvent.toBuilder().isolationScope("t1").build()));
  }

  @Test
  public void processRequest_withoutAScope_readsAnotherAgentsCount() {
    EventsCompactionConfig config = new EventsCompactionConfig(5, 1, summarizer, 100, 1);
    when(context.eventsCompactionConfig()).thenReturn(Optional.of(config));
    Event event1 = Event.builder().timestamp(1).build();
    Event event2 = Event.builder().timestamp(2).build();
    Event helperReply = eventWithPromptTokenCount(3, 200).toBuilder().author("helper").build();
    session =
        Session.builder("test-session")
            .events(ImmutableList.of(event1, event2, helperReply))
            .build();
    when(context.session()).thenReturn(session);
    Event summaryEvent = Event.builder().id("summary").timestamp(4).build();
    when(summarizer.summarizeEvents(any())).thenReturn(Maybe.just(summaryEvent));
    when(sessionService.appendEvent(any(), any())).thenReturn(Single.just(summaryEvent));

    new Compaction().processRequest(context, request).test().assertNoErrors();

    // Unscoped agents share one history, so another agent's count measures it.
    verify(summarizer).summarizeEvents(any());
  }

  @Test
  public void processRequest_withConfig_skipsCompactionIfBelowThreshold() {
    // Setup config with threshold 500
    EventsCompactionConfig config = new EventsCompactionConfig(5, 1, summarizer, 500, 2);
    when(context.eventsCompactionConfig()).thenReturn(Optional.of(config));

    // Setup events with usage 200 (below 500)
    Event event3 = eventWithPromptTokenCount(3, 200);

    session = Session.builder("test-session").events(ImmutableList.of(event3)).build();
    when(context.session()).thenReturn(session);

    Compaction compaction = new Compaction();
    compaction
        .processRequest(context, request)
        .test()
        .assertNoErrors()
        .assertValue(r -> r.updatedRequest() == request);

    // Verify NO compaction
    verify(sessionService, never()).appendEvent(any(), any());
  }

  @Test
  public void processRequest_withConfig_toolResponseAfterTokenUsage_triggersCompaction() {
    // Threshold 300: the reported count of 200 alone is within it, but the function response
    // appended after it (an 800-character result, over 200 tokens) pushes the estimate above.
    EventsCompactionConfig config = new EventsCompactionConfig(5, 1, summarizer, 300, 2);
    when(context.eventsCompactionConfig()).thenReturn(Optional.of(config));

    Event event1 = Event.builder().timestamp(1).build();
    Event event2 = eventWithPromptTokenCount(2, 200);
    Event event3 =
        Event.builder()
            .timestamp(3)
            .content(
                Content.fromParts(
                    Part.fromFunctionResponse("tool", ImmutableMap.of("result", "x".repeat(800)))))
            .build();

    session =
        Session.builder("test-session").events(ImmutableList.of(event1, event2, event3)).build();
    when(context.session()).thenReturn(session);

    Event summaryEvent = Event.builder().id("summary").timestamp(4).build();
    when(summarizer.summarizeEvents(any())).thenReturn(Maybe.just(summaryEvent));
    when(sessionService.appendEvent(any(), any())).thenReturn(Single.just(summaryEvent));

    Compaction compaction = new Compaction();
    compaction
        .processRequest(context, request)
        .test()
        .assertNoErrors()
        .assertValue(r -> r.updatedRequest() == request);

    verify(sessionService).appendEvent(eq(session), eq(summaryEvent));
  }

  @Test
  public void processRequest_withConfig_nullRetentionSize_doesNothing() {
    // Setup config with retentionSize = null
    EventsCompactionConfig config = new EventsCompactionConfig(5, 1, summarizer, 100, null);
    when(context.eventsCompactionConfig()).thenReturn(Optional.of(config));

    Compaction compaction = new Compaction();
    compaction
        .processRequest(context, request)
        .test()
        .assertNoErrors()
        .assertValue(r -> r.updatedRequest() == request);

    // Verify NO compaction and session.events() is not called
    verify(sessionService, never()).appendEvent(any(), any());
    verify(context, never()).session();
  }

  private static Event eventWithPromptTokenCount(long timestamp, int promptTokenCount) {
    return Event.builder()
        .timestamp(timestamp)
        .author("agent")
        .usageMetadata(
            GenerateContentResponseUsageMetadata.builder()
                .promptTokenCount(promptTokenCount)
                .build())
        .build();
  }

  private static Event scoped(Event.Builder event, String scope) {
    return event.isolationScope(scope).build();
  }
}
