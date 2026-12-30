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

package com.google.adk.flows.llmflows;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Correspondence.transforming;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.AgentMode;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.EventCompaction;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.Model;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.workflow.NodeInfo;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import com.google.genai.types.ToolCall;
import com.google.genai.types.ToolResponse;
import com.google.genai.types.Transcription;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mockito;

/** Unit tests for {@link Contents}. */
@RunWith(JUnit4.class)
@SuppressWarnings("deprecation") // Exercises the deprecated groupFunctionResponsesInHistory flag.
public final class ContentsTest {

  private static final String USER = "user";
  private static final String AGENT = "agent";
  private static final String OTHER_AGENT = "other_agent";

  private static final Contents contentsProcessor = new Contents();
  private static final InMemorySessionService sessionService = new InMemorySessionService();

  @Test
  public void rearrangeLatest_emptyList_returnsEmptyList() {
    List<Content> result = runContentsProcessor(ImmutableList.of());
    assertThat(result).isEmpty();
  }

  @Test
  public void rearrangeLatest_noFunctionResponseAtEnd_returnsOriginalList() {
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Hello"), createAgentEvent("e2", "Hi there"));
    List<Content> result = runContentsProcessor(events);
    assertThat(result).isEqualTo(eventsToContents(events));
  }

  @Test
  public void rearrangeLatest_simpleMatchedFR_returnsOriginalList() {
    Event fcEvent = createFunctionCallEvent("fc1", "tool1", "call1");
    Event frEvent = createFunctionResponseEvent("fr1", "tool1", "call1");
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent);
    List<Content> result = runContentsProcessor(events);
    assertThat(result).isEqualTo(eventsToContents(events));
  }

  @Test
  public void rearrangeLatest_asyncFRSimple_returnsRearrangedList() {
    Event fcEvent = createFunctionCallEvent("fc1", "tool1", "call1");
    Event userEvent = createUserEvent("u2", "Something else");
    Event frEvent = createFunctionResponseEvent("fr1", "tool1", "call1");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, userEvent, frEvent);
    ImmutableList<Content> expected =
        eventsToContents(ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent));

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(expected);
  }

  @Test
  public void rearrangeLatest_asyncFRMultipleIntermediate_returnsRearrangedList() {
    Event fcEvent = createFunctionCallEvent("fc1", "tool1", "call1");
    Event modelEvent1 = createAgentEvent("m1", "Thinking...");
    Event userEvent = createUserEvent("u2", "More input");
    Event modelEvent2 = createAgentEvent("m2", "Still thinking...");
    Event frEvent = createFunctionResponseEvent("fr1", "tool1", "call1");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(
            createUserEvent("u1", "Query"), fcEvent, modelEvent1, userEvent, modelEvent2, frEvent);
    ImmutableList<Content> expected =
        eventsToContents(ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent));

    List<Content> result = runContentsProcessor(inputEvents);
    assertThat(result).isEqualTo(expected);
  }

  @Test
  public void rearrangeLatest_multipleFRsForSameFCAsync_returnsMergedFR() {
    Event fcEvent = createFunctionCallEvent("fc1", "tool1", "call1");
    Event frEvent1 =
        createFunctionResponseEvent("fr1", "tool1", "call1", ImmutableMap.of("status", "running"));
    Event frEvent2 =
        createFunctionResponseEvent("fr2", "tool1", "call1", ImmutableMap.of("status", "done"));
    ImmutableList<Event> inputEvents =
        ImmutableList.of(
            createUserEvent("u1", "Query"),
            fcEvent,
            createUserEvent("u2", "Wait"),
            frEvent1,
            createUserEvent("u3", "Done?"),
            frEvent2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).hasSize(3);
    assertThat(result.get(0)).isEqualTo(inputEvents.get(0).content().get());
    assertThat(result.get(1)).isEqualTo(inputEvents.get(1).content().get()); // Check merged event
    Content mergedContent = result.get(2);
    assertThat(mergedContent.parts().get()).hasSize(1);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("status", "done"); // Last FR wins
  }

  @Test
  public void rearrangeLatest_missingFCEvent_throwsException() {
    Event frEvent = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event frEvent2 = createFunctionResponseEvent("fr2", "tool1", "call1");
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Query"), frEvent, frEvent2);

    assertThrows(IllegalStateException.class, () -> runContentsProcessor(events));
  }

  @Test
  public void rearrangeLatest_parallelFCsAsyncFR_returnsRearrangedList() {
    Event fcEvent = createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2");
    Event userEvent = createUserEvent("u2", "Wait");
    Event frEvent1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, userEvent, frEvent1);
    ImmutableList<Content> expected =
        eventsToContents(ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent1));
    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(expected);
  }

  @Test
  public void rearrangeHistory_emptyList_returnsEmptyList() {
    List<Content> result = runContentsProcessor(ImmutableList.of());
    assertThat(result).isEmpty();
  }

  @Test
  public void rearrangeHistory_noFCFR_returnsOriginalList() {
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Hello"), createAgentEvent("e2", "Hi there"));
    List<Content> result = runContentsProcessor(events);
    assertThat(result).isEqualTo(eventsToContents(events));
  }

  @Test
  public void rearrangeHistory_simpleMatchedFCFR_returnsOriginalList() {
    Event fcEvent = createFunctionCallEvent("fc1", "tool1", "call1");
    Event frEvent = createFunctionResponseEvent("fr1", "tool1", "call1");
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent);
    List<Content> result = runContentsProcessor(events);
    assertThat(result).isEqualTo(eventsToContents(events));
  }

  @Test
  public void rearrangeHistory_asyncFR_returnsRearrangedList() {
    Event fcEvent = createFunctionCallEvent("fc1", "tool1", "call1");
    Event userEvent = createUserEvent("u2", "Something else");
    Event frEvent = createFunctionResponseEvent("fr1", "tool1", "call1");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, userEvent, frEvent);
    ImmutableList<Content> expected =
        eventsToContents(ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent));

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(expected);
  }

  @Test
  public void rearrangeHistory_multipleFRsForSameFC_returnsMergedFR() {
    Event fcEvent = createFunctionCallEvent("fc1", "tool1", "call1");
    Event frEvent1 =
        createFunctionResponseEvent("fr1", "tool1", "call1", ImmutableMap.of("status", "pending"));
    Event frEvent2 =
        createFunctionResponseEvent("fr2", "tool1", "call1", ImmutableMap.of("status", "running"));
    Event frEvent3 =
        createFunctionResponseEvent("fr3", "tool1", "call1", ImmutableMap.of("status", "done"));
    ImmutableList<Event> inputEvents =
        ImmutableList.of(
            createUserEvent("u1", "Query"),
            fcEvent,
            createUserEvent("u2", "Wait"),
            frEvent1,
            createUserEvent("u3", "Done?"),
            frEvent2,
            frEvent3,
            createUserEvent("u4", "Follow up query"));

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).hasSize(6); // u1, fc1, merged_fr, u2, u3, u4
    assertThat(result.get(0)).isEqualTo(inputEvents.get(0).content().get());
    assertThat(result.get(1)).isEqualTo(inputEvents.get(1).content().get()); // Check fcEvent
    Content mergedContent = result.get(2);
    assertThat(mergedContent.parts().get()).hasSize(1);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("status", "done"); // Last FR wins (frEvent3)
    assertThat(result.get(3)).isEqualTo(inputEvents.get(2).content().get()); // u2
    assertThat(result.get(4)).isEqualTo(inputEvents.get(4).content().get()); // u3
    assertThat(result.get(5)).isEqualTo(inputEvents.get(7).content().get()); // u4
  }

  @Test
  public void rearrangeHistory_multipleFRsForMultipleFC_returnsMergedFR() {
    Event fcEvent1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fcEvent2 = createFunctionCallEvent("fc2", "tool1", "call2");

    Event frEvent1 =
        createFunctionResponseEvent("fr1", "tool1", "call1", ImmutableMap.of("status", "pending"));
    Event frEvent2 =
        createFunctionResponseEvent("fr2", "tool1", "call1", ImmutableMap.of("status", "done"));

    Event frEvent3 =
        createFunctionResponseEvent("fr3", "tool1", "call2", ImmutableMap.of("status", "pending"));
    Event frEvent4 =
        createFunctionResponseEvent("fr4", "tool1", "call2", ImmutableMap.of("status", "done"));

    ImmutableList<Event> inputEvents =
        ImmutableList.of(
            createUserEvent("u1", "I"),
            fcEvent1,
            createUserEvent("u2", "am"),
            frEvent1,
            createUserEvent("u3", "waiting"),
            frEvent2,
            createUserEvent("u4", "for"),
            fcEvent2,
            createUserEvent("u5", "you"),
            frEvent3,
            createUserEvent("u6", "to"),
            frEvent4,
            createUserEvent("u7", "Follow up query"));

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).hasSize(11); // u1, fc1, frEvent2, u2, u3, u4, fc2, frEvent4, u5, u6, u7
    assertThat(result.get(0)).isEqualTo(inputEvents.get(0).content().get()); // u1
    assertThat(result.get(1)).isEqualTo(inputEvents.get(1).content().get()); // fc1
    Content mergedContent = result.get(2);
    assertThat(mergedContent.parts().get()).hasSize(1);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("status", "done"); // Last FR wins (frEvent2)
    assertThat(result.get(3)).isEqualTo(inputEvents.get(2).content().get()); // u2
    assertThat(result.get(4)).isEqualTo(inputEvents.get(4).content().get()); // u3
    assertThat(result.get(5)).isEqualTo(inputEvents.get(6).content().get()); // u4
    assertThat(result.get(6)).isEqualTo(inputEvents.get(7).content().get()); // fc2
    Content mergedContent2 = result.get(7);
    assertThat(mergedContent2.parts().get()).hasSize(1);
    assertThat(mergedContent2.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("status", "done"); // Last FR wins (frEvent4)
    assertThat(result.get(8)).isEqualTo(inputEvents.get(8).content().get()); // u5
    assertThat(result.get(9)).isEqualTo(inputEvents.get(10).content().get()); // u6
    assertThat(result.get(10)).isEqualTo(inputEvents.get(12).content().get()); // u7
  }

  @Test
  public void rearrangeHistory_parallelFCsSequentialFRs_returnsMergedFR() {
    Event fcEvent = createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2");
    Event frEvent1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event frEvent2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent1, frEvent2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).hasSize(3); // u1, fc1, merged_fr
    assertThat(result.get(0)).isEqualTo(inputEvents.get(0).content().get());
    assertThat(result.get(1)).isEqualTo(inputEvents.get(1).content().get()); // Check merged event
    Content mergedContent = result.get(2);
    assertThat(mergedContent.parts().get()).hasSize(2);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().name())
        .hasValue("tool1");
    assertThat(mergedContent.parts().get().get(1).functionResponse().get().name())
        .hasValue("tool2");
  }

  @Test
  public void rearrangeHistory_parallelFCsAsyncFRs_returnsMergedFR() {
    Event fcEvent = createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2");
    Event userEvent1 = createUserEvent("u2", "Wait");
    Event frEvent1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event userEvent2 = createUserEvent("u3", "More wait");
    Event frEvent2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(
            createUserEvent("u1", "Query"), fcEvent, userEvent1, frEvent1, userEvent2, frEvent2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).hasSize(3); // u1, fc1, merged_fr
    assertThat(result.get(0)).isEqualTo(inputEvents.get(0).content().get());
    assertThat(result.get(1)).isEqualTo(inputEvents.get(1).content().get()); // Check merged event
    Content mergedContent = result.get(2);
    assertThat(mergedContent.parts().get()).hasSize(2);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().name())
        .hasValue("tool1");
    assertThat(mergedContent.parts().get().get(1).functionResponse().get().name())
        .hasValue("tool2");
  }

  @Test
  public void rearrangeHistory_missingFR_doesNotThrow() {
    Event fcEvent1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event userEvent = createUserEvent("u2", "Input");
    Event fcEvent2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event frEvent2 =
        createFunctionResponseEvent("fr2", "tool2", "call2"); // FC1 has no corresponding FR
    ImmutableList<Event> inputEvents =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent1, userEvent, fcEvent2, frEvent2);
    ImmutableList<Content> expected = eventsToContents(inputEvents);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(expected);
  }

  @Test
  public void rearrangeHistory_interleavedFCFR_returnsCorrectOrder() {
    Event fcEvent1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event frEvent1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event userEvent = createUserEvent("u2", "Input");
    Event fcEvent2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event frEvent2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(
            createUserEvent("u1", "Query"), fcEvent1, frEvent1, userEvent, fcEvent2, frEvent2);
    ImmutableList<Content> expected =
        eventsToContents(
            ImmutableList.of(
                createUserEvent("u1", "Query"), fcEvent1, frEvent1, userEvent, fcEvent2, frEvent2));
    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(expected);
  }

  @Test
  public void rearrangeLatest_answerToAnEarlierCallBeforeTheLatestAnswer_isDroppedWithoutAMode() {
    Event u1 = createUserEvent("u1", "Approve it.");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event u2 = createUserEvent("u2", "Now the task.");
    Event fc2 = createFunctionCallEvent("fc2", "worker", "call2");
    Event fr1 = createFunctionResponseEvent("fr1", "approve", "call1");
    Event fr2 = createFunctionResponseEvent("fr2", "worker", "call2");

    List<Content> result = runContentsProcessor(ImmutableList.of(u1, fc1, u2, fc2, fr1, fr2));

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, u2, fc2, fr2)));
  }

  @Test
  public void rearrangeLatest_withAMode_keepsTheEarlierAnswer() {
    Event u1 = createUserEvent("u1", "Approve it.");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event u2 = createUserEvent("u2", "Now the task.");
    Event fc2 = createFunctionCallEvent("fc2", "worker", "call2");
    Event fr1 = createFunctionResponseEvent("fr1", "approve", "call1");
    Event fr2 = createFunctionResponseEvent("fr2", "worker", "call2");

    List<Content> result =
        runContentsProcessorWithMode(ImmutableList.of(u1, fc1, u2, fc2, fr1, fr2));

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, fr1, u2, fc2, fr2)));
  }

  @Test
  public void rearrangeLatest_withAMode_answerToAReusedIntermediateCall_isDropped() {
    Event u1 = createUserEvent("u1", "Approve it.");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event u2 = createUserEvent("u2", "Now the task.");
    Event fc2 = createFunctionCallEvent("fc2", "worker", "call2");
    Event fc3 = createFunctionCallEvent("fc3", "approve", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "approve", "call1");
    Event fr2 = createFunctionResponseEvent("fr2", "worker", "call2");

    List<Content> result =
        runContentsProcessorWithMode(ImmutableList.of(u1, fc1, u2, fc2, fc3, fr1, fr2));

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, u2, fc2, fr2)));
  }

  @Test
  public void rearrangeLatest_withAMode_eventAlsoAnsweringAnUnknownCall_isDropped() {
    Event u1 = createUserEvent("u1", "Approve it.");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event u2 = createUserEvent("u2", "Now the task.");
    Event fc2 = createFunctionCallEvent("fc2", "worker", "call2");
    Event fr1 =
        createFunctionResponseEvent(
            "fr1",
            FunctionResponse.builder().name("approve").id("call1").build(),
            FunctionResponse.builder().name("other").id("unknown").build());
    Event fr2 = createFunctionResponseEvent("fr2", "worker", "call2");

    List<Content> result =
        runContentsProcessorWithMode(ImmutableList.of(u1, fc1, u2, fc2, fr1, fr2));

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, u2, fc2, fr2)));
  }

  @Test
  public void rearrangeLatest_withAModeAndNoHistory_keepsTheEarlierAnswerInTheTurn() {
    Event u1 = createUserEvent("u1", "Approve it.");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event u2 = createUserEvent("u2", "Now the task.");
    Event fc2 = createFunctionCallEvent("fc2", "worker", "call2");
    // User-authored answers extend the current turn back to the first message.
    Event fr1 =
        createFunctionResponseEvent("fr1", "approve", "call1").toBuilder().author(USER).build();
    Event fr2 =
        createFunctionResponseEvent("fr2", "worker", "call2").toBuilder().author(USER).build();

    List<Content> result =
        runContentsProcessorWithMode(
            ImmutableList.of(u1, fc1, u2, fc2, fr1, fr2),
            LlmAgent.IncludeContents.NONE,
            /* isolationScope= */ null);

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, fr1, u2, fc2, fr2)));
  }

  @Test
  public void rearrangeLatest_withAModeInAScopeWithNoTurn_keepsTheEarlierAnswer() {
    ImmutableList<Event> events =
        Stream.of(
                createFunctionCallEvent("fc1", "lookup", "call1"),
                createFunctionCallEvent("fc2", "fetch", "call2"),
                createFunctionResponseEvent("fr1", "lookup", "call1"),
                createFunctionResponseEvent("fr2", "fetch", "call2"))
            .map(event -> event.toBuilder().isolationScope("scope").build())
            .collect(toImmutableList());

    List<Content> result =
        runContentsProcessorWithMode(events, LlmAgent.IncludeContents.NONE, "scope");

    // With no turn in the scope, the fallback builds the history and keeps the earlier answer.
    assertThat(result)
        .isEqualTo(
            eventsToContents(
                ImmutableList.of(events.get(0), events.get(2), events.get(1), events.get(3))));
  }

  @Test
  public void rearrangeHistory_interleavedAsyncFCFR_returnsCorrectOrder() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event u2 = createUserEvent("u2", "Query 2");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event u3 = createUserEvent("u3", "Intermediate");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event u4 = createUserEvent("u4", "More intermediate");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");

    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1, u2, fc2, u3, fr1, u4, fr2);
    ImmutableList<Content> expected = eventsToContents(ImmutableList.of(u1, fc1, u2, fc2, fr2));

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(expected);
  }

  @Test
  public void convertForeignEvent_eventsFromOtherAgents_returnsContextualOnlyEvents() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event o1 =
        createAgentEventWithTextAndFunctionCall(
            OTHER_AGENT,
            "o1",
            "Some text",
            "tool1",
            "call1",
            ImmutableMap.of("arg1", "value", "arg2", ImmutableList.of(1, 2)));
    Event fr1 =
        createFunctionResponseEvent(
            OTHER_AGENT, "fr1", "tool1", "call1", ImmutableMap.of("result", "ok"));
    Event a1 =
        createAgentEventWithTextAndFunctionCall(
            AGENT, "a1", "Some other response", "tool2", "call2", ImmutableMap.of("arg", "foo"));
    Event fr2 =
        createFunctionResponseEvent(
            AGENT, "fr2", "tool2", "call2", ImmutableMap.of("result", "bar"));
    ImmutableList<Event> inputEvents = ImmutableList.of(u1, o1, fr1, a1, fr2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result)
        .containsExactly(
            u1.content().get(),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[other_agent] said:", "Some text"),
                otherAgentPart(
                    "[other_agent] called tool `tool1` with parameters:",
                    "{\"arg1\":\"value\",\"arg2\":[1,2]}")),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart(
                    "[other_agent] `tool1` tool returned result:", "{\"result\":\"ok\"}")),
            a1.content().get(),
            fr2.content().get())
        .inOrder();
  }

  @Test
  public void processRequest_userAnswerToNodesCall_isNarratedWithTheCall() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event o1 = nodeEvent(createFunctionCallEvent(OTHER_AGENT, "o1", "ask_user", "call1"));
    Event fr1 =
        createFunctionResponseEvent(
            USER, "fr1", "ask_user", "call1", ImmutableMap.of("result", "yes"));

    List<Content> result = runContentsProcessor(ImmutableList.of(u1, o1, fr1));

    assertThat(result)
        .containsExactly(
            u1.content().get(),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[other_agent] called tool `ask_user` with parameters:", "{}")),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[user] `ask_user` tool returned result:", "{\"result\":\"yes\"}")))
        .inOrder();
  }

  @Test
  public void processRequest_userAnswerToOtherAgentsCallOutsideAWorkflow_isNarratedWithTheCall() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event o1 = createFunctionCallEvent(OTHER_AGENT, "o1", "ask_user", "call1");
    Event fr1 =
        createFunctionResponseEvent(
            USER, "fr1", "ask_user", "call1", ImmutableMap.of("result", "yes"));
    Event u2 = createUserEvent("u2", "Query 2");

    List<Content> result = runContentsProcessor(ImmutableList.of(u1, o1, fr1, u2));

    assertThat(result)
        .containsExactly(
            u1.content().get(),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[other_agent] called tool `ask_user` with parameters:", "{}")),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[user] `ask_user` tool returned result:", "{\"result\":\"yes\"}")),
            u2.content().get())
        .inOrder();
  }

  @Test
  public void processRequest_userAnswerToOwnCall_staysAFunctionResponse() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event fr1 =
        createFunctionResponseEvent(USER, "fr1", "approve", "call1", ImmutableMap.of("ok", true));

    List<Content> result = runContentsProcessor(ImmutableList.of(u1, fc1, fr1));

    assertThat(result)
        .containsExactly(u1.content().get(), fc1.content().get(), fr1.content().get())
        .inOrder();
  }

  @Test
  public void processRequest_userAnswerToOwnCallReusingOtherAgentsCallId_staysAFunctionResponse() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event o1 = createFunctionCallEvent(OTHER_AGENT, "o1", "ask_user", "call1");
    Event fr1 =
        createFunctionResponseEvent(
            USER, "fr1", "ask_user", "call1", ImmutableMap.of("result", "yes"));
    Event fc2 = createFunctionCallEvent("fc2", "approve", "call1");
    Event fr2 =
        createFunctionResponseEvent(USER, "fr2", "approve", "call1", ImmutableMap.of("ok", true));

    List<Content> result = runContentsProcessor(ImmutableList.of(u1, o1, fr1, fc2, fr2));

    assertThat(result)
        .containsExactly(
            u1.content().get(),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[other_agent] called tool `ask_user` with parameters:", "{}")),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[user] `ask_user` tool returned result:", "{\"result\":\"yes\"}")),
            fc2.content().get(),
            fr2.content().get())
        .inOrder();
  }

  @Test
  public void processRequest_userAnswerToOtherAgentsCallWithEmptyId_isLeftOut() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event o1 = createFunctionCallEvent(OTHER_AGENT, "o1", "ask_user", "");
    Event fr1 =
        createFunctionResponseEvent(USER, "fr1", "ask_user", "", ImmutableMap.of("result", "yes"));
    Event u2 = createUserEvent("u2", "Query 2");

    List<Content> result = runContentsProcessor(ImmutableList.of(u1, o1, fr1, u2));

    assertThat(result)
        .containsExactly(
            u1.content().get(),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[other_agent] called tool `ask_user` with parameters:", "{}")),
            u2.content().get())
        .inOrder();
  }

  @Test
  public void processRequest_includeContentsNone_lastEventIsUser() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Turn 1"),
            createAgentEvent("a1", "Reply 1"),
            createUserEvent("u2", "Turn 2"));
    List<Content> result =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);
    assertThat(result).containsExactly(events.get(2).content().get());
  }

  @Test
  public void processRequest_includeContentsNone_lastEventIsOtherAgent() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Turn 1"),
            createAgentEvent("a1", "Reply 1"),
            createAgentEvent(OTHER_AGENT, "oa1", "Other Agent Turn"));
    List<Content> result =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);
    assertThat(result)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[other_agent] said:", "Other Agent Turn")));
  }

  @Test
  public void processRequest_includeContentsNone_noUserMessage() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createAgentEvent("a1", "Reply 1"),
            createFunctionCallEvent("fc1", "tool1", "call1"),
            createFunctionResponseEvent("fr1", "tool1", "call1"));
    List<Content> result =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);
    assertThat(result).isEmpty();
  }

  @Test
  public void processRequest_includeContentsNone_asyncFRAcrossTurns_throwsException() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event u2 = createUserEvent("u2", "Query 2");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1"); // FR for fc1
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call1"); // FR for fc2

    ImmutableList<Event> events = ImmutableList.of(u1, fc1, u2, fr1, fr2);

    // The current turn starts from u2. fc1 is not in the sublist [u2, fr1, fr2], so rearrangement
    // fails.
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE));
    assertThat(e)
        .hasMessageThat()
        .contains("No function call event found for function response IDs: [call1]");
  }

  @Test
  public void processRequest_notEnoughEvents_returnsOriginalList() {
    Event fr1 =
        createFunctionCallAndResponseEvent(
            "fr1", "tool1", "call1", ImmutableMap.of("result", "ok"), "user");

    ImmutableList<Event> events = ImmutableList.of(fr1);

    List<Content> result =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE, "A2A-agent");
    assertThat(result).isEmpty();
  }

  @Test
  public void processRequest_includeContentsNone_asyncFRWithinTurn() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event a1 = createAgentEvent("a1", "Agent thinking");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");

    ImmutableList<Event> events = ImmutableList.of(u1, fc1, a1, fr1);
    // Current turn starts with u1. The list passed to getContents is [u1, fc1, a1, fr1].
    List<Content> result =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);
    assertThat(result)
        .containsExactly(
            events.get(0).content().get(), // u1
            events.get(1).content().get(), // fc1
            events.get(3).content().get()) // fr1 (merged)
        .inOrder();
  }

  @Test
  public void
      processRequest_includeContentsNone_userAnswerToOtherAgentsCall_reachesBackToTheCall() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event o1 = createFunctionCallEvent(OTHER_AGENT, "o1", "ask_user", "call1");
    Event fr1 =
        createFunctionResponseEvent(
            USER, "fr1", "ask_user", "call1", ImmutableMap.of("result", "yes"));

    List<Content> result =
        runContentsProcessorWithIncludeContents(
            ImmutableList.of(u1, o1, fr1), LlmAgent.IncludeContents.NONE);

    assertThat(result)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[other_agent] called tool `ask_user` with parameters:", "{}")),
            Content.fromParts(
                otherAgentPreamblePart(),
                otherAgentPart("[user] `ask_user` tool returned result:", "{\"result\":\"yes\"}")))
        .inOrder();
  }

  @Test
  public void processRequest_includeContentsNone_userAnswerToOwnCall_reachesBackToTheUsersTurn() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event fr1 =
        createFunctionResponseEvent(USER, "fr1", "approve", "call1", ImmutableMap.of("ok", true));

    List<Content> result =
        runContentsProcessorWithIncludeContents(
            ImmutableList.of(u1, fc1, fr1), LlmAgent.IncludeContents.NONE);

    assertThat(result)
        .containsExactly(u1.content().get(), fc1.content().get(), fr1.content().get())
        .inOrder();
  }

  @Test
  public void
      processRequest_includeContentsNone_userTurnBetweenCallAndAnswer_doesNotStartTheTurn() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event fc1 = createFunctionCallEvent("fc1", "approve", "call1");
    Event u2 = createUserEvent("u2", "Any news?");
    Event a1 = createAgentEvent("a1", "Still waiting.");
    Event fr1 =
        createFunctionResponseEvent(USER, "fr1", "approve", "call1", ImmutableMap.of("ok", true));

    List<Content> result =
        runContentsProcessorWithIncludeContents(
            ImmutableList.of(u1, fc1, u2, a1, fr1), LlmAgent.IncludeContents.NONE);

    assertThat(result)
        .containsExactly(u1.content().get(), fc1.content().get(), fr1.content().get())
        .inOrder();
  }

  // With no call to reach back to, the unpaired answer still starts the turn and is dropped.
  @Test
  public void processRequest_includeContentsNone_userAnswerToUnknownCall_doesNotReachBack() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Query 1"),
            createFunctionResponseEvent(
                USER, "fr1", "ask_user", "missing", ImmutableMap.of("result", "yes")));

    List<Content> result =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(result).isEmpty();
  }

  // An answer outside this agent's context does not move its turn back to the call.
  @Test
  public void processRequest_includeContentsNone_userAnswerOnAnotherBranch_doesNotReachBack() {
    Event offBranchAnswer =
        createFunctionResponseEvent(
                USER, "fr1", "ask_user", "call1", ImmutableMap.of("result", "yes"))
            .toBuilder()
            .branch("root.agent_1")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Query 1"),
            createFunctionCallEvent("agent_10", "fc1", "ask_user", "call1"),
            createUserEvent("u2", "Query 2"),
            offBranchAnswer);

    List<Content> contents =
        runContentsProcessorOnBranch(
            events, "agent_10", "root.agent_10", LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Query 2");
  }

  @Test
  public void processRequest_sequentialFCFR_returnsOriginalList() {
    Event e1 = createUserEvent("e1", "Not important");
    Event e2 =
        createAgentEventWithTextAndFunctionCall(
            AGENT, "e2", "some text", "tool1", "call1", ImmutableMap.of("request", "foo"));
    Event e3 =
        createFunctionResponseEvent(
            AGENT, "e3", "tool1", "call1", ImmutableMap.of("response", "bar"));
    Event e4 =
        createAgentEventWithTextAndFunctionCall(
            AGENT, "e4", "some other text", "tool2", "call2", ImmutableMap.of("request", "X"));
    Event e5 =
        createFunctionResponseEvent(
            AGENT, "e5", "tool2", "call2", ImmutableMap.of("response", "Y"));
    ImmutableList<Event> inputEvents = ImmutableList.of(e1, e2, e3, e4, e5);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(eventsToContents(inputEvents));
  }

  @Test
  public void rearrangeHistory_groupingEnabled_interleavedFcFr_groupsFcThenFr() {
    Event u1 = createUserEvent("u1", "Query");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");

    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1, fr1, fc2, fr2);

    List<Content> result = runContentsProcessorGrouped(inputEvents);

    // With grouping enabled, all function calls come first, then all function responses.
    assertThat(result).hasSize(4);
    assertThat(result.get(0)).isEqualTo(u1.content().get());
    assertThat(result.get(1)).isEqualTo(fc1.content().get());
    assertThat(result.get(2)).isEqualTo(fc2.content().get());
    Content mergedContent = result.get(3);
    assertThat(mergedContent.parts().get()).hasSize(2);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().name())
        .hasValue("tool1");
    assertThat(mergedContent.parts().get().get(1).functionResponse().get().name())
        .hasValue("tool2");
  }

  @Test
  public void rearrangeHistory_groupingEnabled_multipleTurns_flushesEachTurnWithoutDuplicating() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event fc1a = createFunctionCallEvent("fc1a", "tool1a", "call1a");
    Event fr1a = createFunctionResponseEvent("fr1a", "tool1a", "call1a");
    Event fc1b = createFunctionCallEvent("fc1b", "tool1b", "call1b");
    Event fr1b = createFunctionResponseEvent("fr1b", "tool1b", "call1b");
    Event u2 = createUserEvent("u2", "Query 2");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    // Chained calls miss the fast path, so the buffer must clear between the two flushes.
    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1a, fr1a, fc1b, fr1b, u2, fc2, fr2);

    assertThat(Contents.isAlreadyArranged(inputEvents, /* groupFunctionResponses= */ true))
        .isFalse();
    List<Content> result = runContentsProcessorGrouped(inputEvents);

    assertThat(result).hasSize(7);
    assertThat(result.get(0)).isEqualTo(u1.content().get());
    assertThat(result.get(1)).isEqualTo(fc1a.content().get());
    assertThat(result.get(2)).isEqualTo(fc1b.content().get());
    Content turn1Merged = result.get(3);
    assertThat(turn1Merged.parts().get()).hasSize(2);
    assertThat(turn1Merged.parts().get().get(0).functionResponse().get().name()).hasValue("tool1a");
    assertThat(turn1Merged.parts().get().get(1).functionResponse().get().name()).hasValue("tool1b");
    assertThat(result.get(4)).isEqualTo(u2.content().get());
    assertThat(result.get(5)).isEqualTo(fc2.content().get());
    assertThat(result.get(6)).isEqualTo(fr2.content().get());
  }

  @Test
  public void rearrangeHistory_gemini3_overrideUnset_groupsByDefault() {
    Event u1 = createUserEvent("u1", "Query");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1, fr1, fc2, fr2);

    List<Content> result =
        runContentsProcessorWithModel(
            inputEvents, "gemini-3-flash-exp", RunConfig.builder().build());

    // With no explicit override, Gemini 3 groups all calls first, then all responses.
    assertThat(result).hasSize(4);
    assertThat(result.get(0)).isEqualTo(u1.content().get());
    assertThat(result.get(1)).isEqualTo(fc1.content().get());
    assertThat(result.get(2)).isEqualTo(fc2.content().get());
    Content mergedContent = result.get(3);
    assertThat(mergedContent.parts().get()).hasSize(2);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().name())
        .hasValue("tool1");
    assertThat(mergedContent.parts().get().get(1).functionResponse().get().name())
        .hasValue("tool2");
  }

  @Test
  public void rearrangeHistory_gemini3_overrideDisabled_preservesInterleavedOrder() {
    Event u1 = createUserEvent("u1", "Query");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1, fr1, fc2, fr2);

    // An explicit false disables grouping even for Gemini 3.
    List<Content> result =
        runContentsProcessorWithModel(
            inputEvents,
            "gemini-3-flash-exp",
            RunConfig.builder().groupFunctionResponsesInHistory(false).build());

    assertThat(result).isEqualTo(eventsToContents(inputEvents));
  }

  @Test
  public void rearrangeHistory_nonGemini3_overrideUnset_preservesInterleavedOrder() {
    Event u1 = createUserEvent("u1", "Query");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1, fr1, fc2, fr2);

    List<Content> result =
        runContentsProcessorWithModel(inputEvents, "gemini-2.5-pro", RunConfig.builder().build());

    assertThat(result).isEqualTo(eventsToContents(inputEvents));
  }

  @Test
  public void rearrangeHistory_nonGemini3_overrideEnabled_groupsForAllModels() {
    Event u1 = createUserEvent("u1", "Query");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1, fr1, fc2, fr2);

    // An explicit true enables grouping for a non-Gemini-3 model.
    List<Content> result =
        runContentsProcessorWithModel(
            inputEvents,
            "gemini-2.5-pro",
            RunConfig.builder().groupFunctionResponsesInHistory(true).build());

    assertThat(result).hasSize(4);
    assertThat(result.get(1)).isEqualTo(fc1.content().get());
    assertThat(result.get(2)).isEqualTo(fc2.content().get());
    assertThat(result.get(3).parts().get()).hasSize(2);
  }

  @Test
  public void rearrangeHistory_sequentialCalls_preservesInterleavedOrder() {
    Event u1 = createUserEvent("u1", "Query");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");

    ImmutableList<Event> inputEvents = ImmutableList.of(u1, fc1, fr1, fc2, fr2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).isEqualTo(eventsToContents(inputEvents));
  }

  @Test
  public void rearrangeHistory_parallelCallsSeparateResponseEvents_mergesResponses() {
    Event fcEvent = createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2");
    Event frEvent1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event frEvent2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent1, frEvent2);

    List<Content> result = runContentsProcessorGrouped(inputEvents);

    assertThat(result).hasSize(3); // u1, fc1, merged_fr
    assertThat(result.get(0)).isEqualTo(inputEvents.get(0).content().get());
    assertThat(result.get(1)).isEqualTo(inputEvents.get(1).content().get());
    Content mergedContent = result.get(2);
    assertThat(mergedContent.parts().get()).hasSize(2);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().name())
        .hasValue("tool1");
    assertThat(mergedContent.parts().get().get(1).functionResponse().get().name())
        .hasValue("tool2");
  }

  @Test
  public void rearrangeHistory_parallelCallsSeparateResponseEventsInHistory_mergesResponses() {
    Event fcEvent = createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2");
    Event frEvent1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event frEvent2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    Event u2 = createUserEvent("u2", "Second Query");
    ImmutableList<Event> inputEvents =
        ImmutableList.of(createUserEvent("u1", "Query"), fcEvent, frEvent1, frEvent2, u2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result).hasSize(4); // u1, fc1, merged_fr, u2
    assertThat(result.get(0)).isEqualTo(inputEvents.get(0).content().get());
    assertThat(result.get(1)).isEqualTo(inputEvents.get(1).content().get());
    Content mergedContent = result.get(2);
    assertThat(mergedContent.parts().get()).hasSize(2);
    assertThat(mergedContent.parts().get().get(0).functionResponse().get().name())
        .hasValue("tool1");
    assertThat(mergedContent.parts().get().get(1).functionResponse().get().name())
        .hasValue("tool2");
    assertThat(result.get(3)).isEqualTo(inputEvents.get(4).content().get());
  }

  @Test
  public void rearrangeHistory_reusedCallIdWithoutCompaction_pairsEachCallWithItsOwnResponse() {
    Event fc1 = createFunctionCallEvent("fc1", "site_posture", "call_807");
    Event fr1 =
        createFunctionResponseEvent(
            "fr1", "site_posture", "call_807", ImmutableMap.of("result", "site"));
    Event fc2 = createFunctionCallEvent("fc2", "fleet_summary", "call_807");
    Event fr2 =
        createFunctionResponseEvent(
            "fr2", "fleet_summary", "call_807", ImmutableMap.of("result", "fleet"));
    Event u2 = createUserEvent("u2", "Follow-up question");
    ImmutableList<Event> inputEvents = ImmutableList.of(fc1, fr1, fc2, fr2, u2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result)
        .containsExactly(
            fc1.content().get(),
            fr1.content().get(),
            fc2.content().get(),
            fr2.content().get(),
            u2.content().get())
        .inOrder();
  }

  @Test
  public void rearrangeHistory_reusedCallIdWithoutCompaction_keepsLastUpdatePerCall() {
    Event fc1 = createFunctionCallEvent("fc1", "watch", "call_7");
    Event fr1Progress =
        createFunctionResponseEvent(
            "fr1_progress", "watch", "call_7", ImmutableMap.of("result", "progress"));
    Event fr1Done =
        createFunctionResponseEvent(
            "fr1_done", "watch", "call_7", ImmutableMap.of("result", "done"));
    Event fc2 = createFunctionCallEvent("fc2", "watch", "call_7");
    Event fr2 =
        createFunctionResponseEvent(
            "fr2", "watch", "call_7", ImmutableMap.of("result", "second_call"));
    Event u2 = createUserEvent("u2", "Follow-up question");
    ImmutableList<Event> inputEvents = ImmutableList.of(fc1, fr1Progress, fr1Done, fc2, fr2, u2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result)
        .containsExactly(
            fc1.content().get(),
            fr1Done.content().get(),
            fc2.content().get(),
            fr2.content().get(),
            u2.content().get())
        .inOrder();
  }

  @Test
  public void rearrangeHistory_responsePrecedingFirstCallWithSameId_pairsWithFirstCall() {
    Event fr1 =
        createFunctionResponseEvent(
            "fr1", "lookup", "call_1", ImmutableMap.of("result", "early_response"));
    Event fc1 = createFunctionCallEvent("fc1", "lookup", "call_1");
    Event u2 = createUserEvent("u2", "Follow-up question");
    ImmutableList<Event> inputEvents = ImmutableList.of(fr1, fc1, u2);

    List<Content> result = runContentsProcessor(inputEvents);

    assertThat(result)
        .containsExactly(fc1.content().get(), fr1.content().get(), u2.content().get())
        .inOrder();
  }

  @Test
  public void processRequest_singleCompaction() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("env1", "content 1", "inv1", 1),
            createUserEvent("env2", "content 2", "inv2", 2),
            createCompactedEvent(1, 2, "Summary 1-2"),
            createUserEvent("env3", "content 3", "inv3", 3));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("Summary 1-2", "content 3");
  }

  @Test
  public void processRequest_startsWithCompaction() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createCompactedEvent(1, 2, "Summary 1-2"),
            createUserEvent("env3", "content 3", "inv3", 3),
            createUserEvent("env4", "content 4", "inv4", 4));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("Summary 1-2", "content 3", "content 4");
  }

  @Test
  public void processRequest_endsWithCompaction() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("env1", "content 1", "inv1", 1),
            createUserEvent("env2", "content 2", "inv2", 2),
            createUserEvent("env3", "content 3", "inv3", 2),
            createCompactedEvent(2, 3, "Summary 2-3"));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("content 1", "Summary 2-3");
  }

  @Test
  public void processRequest_multipleCompactions() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("env1", "content 1", "inv1", 1),
            createUserEvent("env2", "content 2", "inv2", 2),
            createUserEvent("env3", "content 3", "inv3", 3),
            createUserEvent("env4", "content 4", "inv4", 4),
            createCompactedEvent(1, 4, "Summary 1-4"),
            createUserEvent("env5", "content 5", "inv5", 5),
            createUserEvent("env6", "content 6", "inv6", 6),
            createUserEvent("env7-1", "content 7-1", "inv7", 7),
            createUserEvent("env7-2", "content 7-2", "inv8", 8),
            createUserEvent("env9", "content 9", "inv9", 9),
            createCompactedEvent(6, 9, "Summary 6-9"),
            createUserEvent("env10", "content 10", "inv10", 10));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("Summary 1-4", "content 5", "Summary 6-9", "content 10");
  }

  @Test
  public void processRequest_compactionWithUncompactedEventsBetween() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("e1", "content 1", "inv1", 1),
            createUserEvent("e2", "content 2", "inv2", 2),
            createUserEvent("e3", "content 3", "inv3", 3),
            createCompactedEvent(1, 2, "Summary 1-2"));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("content 3", "Summary 1-2");
  }

  @Test
  public void processRequest_rollingSummary_removesRedundancy() {
    // Scenario: Rolling summary where a later summary covers a superset of the time range.
    // Input: [E1(1), C1(Cover 1-1), E3(3), C2(Cover 1-3)]
    // Expected: [C2]
    // Explanation: C2 covers the range [1, 3], which includes the range covered by C1 [1, 1].
    // Therefore, C1 is redundant. E1 and E3 are also covered by C2.
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("e1", "E1", "inv1", 1),
            createCompactedEvent(1, 1, "C1"),
            createUserEvent("e3", "E3", "inv3", 3),
            createCompactedEvent(1, 3, "C2"));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("C2");
  }

  @Test
  public void processRequest_rollingSummaryWithRetention() {
    // Input: with retention size 3: [E1, E2, E3, E4, C1(Cover 1-1), E6, E7, C2(Cover 1-3), E9]
    // Expected: [C2, E4, E6, E7, E9]
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("e1", "E1", "inv1", 1),
            createUserEvent("e2", "E2", "inv2", 2),
            createUserEvent("e3", "E3", "inv3", 3),
            createUserEvent("e4", "E4", "inv4", 4),
            createCompactedEvent(1, 1, "C1"),
            createUserEvent("e6", "E6", "inv6", 6),
            createUserEvent("e7", "E7", "inv7", 7),
            createCompactedEvent(1, 3, "C2"),
            createUserEvent("e9", "E9", "inv9", 9));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("C2", "E4", "E6", "E7", "E9");
  }

  @Test
  public void processRequest_rollingSummary_preservesUncoveredHistory() {
    // Input: [E1(1), E2(2), E3(3), E4(4), C1(2-2), E6(6), E7(7), C2(2-3), E9(9)]
    // Expected: [E1, C2, E4, E6, E7, E9]
    // E1 is before C1/C2 range, so it is preserved.
    // C1 (2-2) is covered by C2 (2-3), so C1 is removed.
    // E2, E3 are covered by C2.
    // E4, E6, E7, E9 are retained.
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("e1", "E1", "inv1", 1),
            createUserEvent("e2", "E2", "inv2", 2),
            createUserEvent("e3", "E3", "inv3", 3),
            createUserEvent("e4", "E4", "inv4", 4),
            createCompactedEvent(2, 2, "C1"),
            createUserEvent("e6", "E6", "inv6", 6),
            createUserEvent("e7", "E7", "inv7", 7),
            createCompactedEvent(2, 3, "C2"),
            createUserEvent("e9", "E9", "inv9", 9));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("E1", "C2", "E4", "E6", "E7", "E9");
  }

  @Test
  public void processRequest_slidingWindow_preservesOverlappingCompactions() {
    // Case 1: Sliding Window + Retention
    // Input: [E1(1), E2(2), E3(3), C1(1-2), E4(5), C2(2-3), E5(7)]
    // Overlap: C1 and C2 overlap at 2. C1 is NOT redundant (start 1 < start 2).
    // Expected: [C1, C2, E4, E5]
    // E1(1) covered by C1.
    // E2(2) covered by C1 (and C2).
    // E3(3) covered by C2.
    // E4(5) retained.
    // E5(7) retained.
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("e1", "E1", "inv1", 1),
            createUserEvent("e2", "E2", "inv2", 2),
            createUserEvent("e3", "E3", "inv3", 3),
            createCompactedEvent(1, 2, "C1"),
            createUserEvent("e4", "E4", "inv4", 5),
            createCompactedEvent(2, 3, "C2"),
            createUserEvent("e5", "E5", "inv5", 7));

    List<Content> contents = runContentsProcessor(events);
    assertThat(contents)
        .comparingElementsUsing(
            transforming((Content c) -> c.parts().get().get(0).text().get(), "content text"))
        .containsExactly("C1", "C2", "E4", "E5");
  }

  @Test
  public void processRequest_compaction_recoversCompactedFunctionCallForResumedResponse() {
    Event u1 = createUserEvent("u1", "Start workflow", "inv1", 1);
    Event fcEvent =
        createFunctionCallEvent("fc1", "tool1", "call1").toBuilder().timestamp(2).build();
    Event frPlaceholder =
        createFunctionResponseEvent("fr1", "tool1", "call1", ImmutableMap.of("status", "pending"))
            .toBuilder()
            .timestamp(3)
            .build();
    Event compactionEvent = createCompactedEvent(1, 3, "Summary 1-3");
    Event frResumed =
        createFunctionResponseEvent("fr2", "tool1", "call1", ImmutableMap.of("result", "done"))
            .toBuilder()
            .timestamp(4)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(u1, fcEvent, frPlaceholder, compactionEvent, frResumed);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(3);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-3");
    assertThat(contents.get(1)).isEqualTo(fcEvent.content().get());
    assertThat(contents.get(2)).isEqualTo(frResumed.content().get());
  }

  @Test
  public void processRequest_compaction_recoversCompactedFunctionCallInHistory() {
    Event u1 = createUserEvent("u1", "Start workflow", "inv1", 1);
    Event fcEvent =
        createFunctionCallEvent("fc1", "tool1", "call1").toBuilder().timestamp(2).build();
    Event frPlaceholder =
        createFunctionResponseEvent("fr1", "tool1", "call1", ImmutableMap.of("status", "pending"))
            .toBuilder()
            .timestamp(3)
            .build();
    Event compactionEvent = createCompactedEvent(1, 3, "Summary 1-3");
    Event frResumed =
        createFunctionResponseEvent("fr2", "tool1", "call1", ImmutableMap.of("result", "done"))
            .toBuilder()
            .timestamp(4)
            .build();
    Event u2 = createUserEvent("u2", "Follow up", "inv2", 5);

    ImmutableList<Event> events =
        ImmutableList.of(u1, fcEvent, frPlaceholder, compactionEvent, frResumed, u2);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(4);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-3");
    assertThat(contents.get(1)).isEqualTo(fcEvent.content().get());
    assertThat(contents.get(2)).isEqualTo(frResumed.content().get());
    assertThat(contents.get(3)).isEqualTo(u2.content().get());
  }

  @Test
  public void processRequest_compaction_recoversParallelFunctionCallWithLatestSiblingResponse() {
    Event u1 = createUserEvent("u1", "Start parallel workflows", "inv1", 1);
    Event parallelFc =
        createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2").toBuilder()
            .timestamp(2)
            .build();
    Event fr2Placeholder =
        createFunctionResponseEvent(
                "fr2_pending", "tool2", "call2", ImmutableMap.of("status", "pending"))
            .toBuilder()
            .timestamp(3)
            .build();
    Event fr2Done =
        createFunctionResponseEvent(
                "fr2_done", "tool2", "call2", ImmutableMap.of("result", "done-2"))
            .toBuilder()
            .timestamp(4)
            .build();
    Event compactionEvent = createCompactedEvent(1, 4, "Summary 1-4");
    Event fr1Done =
        createFunctionResponseEvent(
                "fr1_done", "tool1", "call1", ImmutableMap.of("result", "done-1"))
            .toBuilder()
            .timestamp(5)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(u1, parallelFc, fr2Placeholder, fr2Done, compactionEvent, fr1Done);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(3);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-4");
    assertThat(contents.get(1)).isEqualTo(parallelFc.content().get());
    Content mergedResponse = contents.get(2);
    assertThat(mergedResponse.parts().get()).hasSize(2);
    assertThat(mergedResponse.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("result", "done-2");
    assertThat(mergedResponse.parts().get().get(1).functionResponse().get().response().get())
        .containsExactly("result", "done-1");
  }

  @Test
  public void processRequest_compaction_reinjectsSharedParallelCallEventOnlyOnce() {
    Event u1 = createUserEvent("u1", "Start parallel workflows", "inv1", 1);
    Event parallelFc =
        createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2").toBuilder()
            .timestamp(2)
            .build();
    Event compactionEvent = createCompactedEvent(1, 2, "Summary 1-2");
    Event fr1Done =
        createFunctionResponseEvent(
                "fr1_done", "tool1", "call1", ImmutableMap.of("result", "done-1"))
            .toBuilder()
            .timestamp(3)
            .build();
    Event fr2Done =
        createFunctionResponseEvent(
                "fr2_done", "tool2", "call2", ImmutableMap.of("result", "done-2"))
            .toBuilder()
            .timestamp(4)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(u1, parallelFc, compactionEvent, fr1Done, fr2Done);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(3);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-2");
    assertThat(contents.get(1)).isEqualTo(parallelFc.content().get());
    Content mergedResponse = contents.get(2);
    assertThat(mergedResponse.parts().get()).hasSize(2);
    assertThat(mergedResponse.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("result", "done-1");
    assertThat(mergedResponse.parts().get().get(1).functionResponse().get().response().get())
        .containsExactly("result", "done-2");
  }

  @Test
  public void processRequest_compaction_deduplicatesAndOrdersMergedSiblingResponses() {
    Event u1 = createUserEvent("u1", "Start three parallel calls", "inv1", 1);
    Event parallelFc =
        createParallelFunctionCallEvent("fc1", "tool1", "call1", "tool2", "call2", "tool3", "call3")
            .toBuilder()
            .invocationId("inv1")
            .timestamp(2)
            .build();
    Event initialMergedResponse =
        createFunctionResponseEvent(
                "fr_init",
                FunctionResponse.builder()
                    .name("tool1")
                    .id("call1")
                    .response(ImmutableMap.of("status", "pending"))
                    .build(),
                FunctionResponse.builder()
                    .name("tool2")
                    .id("call2")
                    .response(ImmutableMap.of("result", "done-2"))
                    .build(),
                FunctionResponse.builder()
                    .name("tool3")
                    .id("call3")
                    .response(ImmutableMap.of("status", "pending"))
                    .build())
            .toBuilder()
            .invocationId("inv1")
            .timestamp(3)
            .build();
    Event call1Done =
        createFunctionResponseEvent(
                "fr1_done", "tool1", "call1", ImmutableMap.of("result", "done-1"))
            .toBuilder()
            .timestamp(4)
            .build();
    Event compactionEvent = createCompactedEvent(1, 4, "Summary 1-4");
    Event call3Done =
        createFunctionResponseEvent(
                "fr3_done", "tool3", "call3", ImmutableMap.of("result", "done-3"))
            .toBuilder()
            .timestamp(5)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(
            u1, parallelFc, initialMergedResponse, call1Done, compactionEvent, call3Done);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(3);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-4");
    assertThat(contents.get(1)).isEqualTo(parallelFc.content().get());
    Content mergedResponse = contents.get(2);
    assertThat(mergedResponse.parts().get()).hasSize(3);
    assertThat(mergedResponse.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("result", "done-1");
    assertThat(mergedResponse.parts().get().get(1).functionResponse().get().response().get())
        .containsExactly("result", "done-2");
    assertThat(mergedResponse.parts().get().get(2).functionResponse().get().response().get())
        .containsExactly("result", "done-3");
  }

  @Test
  public void
      processRequest_compaction_sharedCompactedSiblingResponseAcrossTwoRecoveredCalls_reinjectedOnce() {
    Event callA =
        createParallelFunctionCallEvent("fc_a", "toolA1", "a1", "toolA2", "a2").toBuilder()
            .timestamp(1)
            .build();
    Event callB =
        createParallelFunctionCallEvent("fc_b", "toolB1", "b1", "toolB2", "b2").toBuilder()
            .timestamp(2)
            .build();
    Event sharedSiblingResponse =
        createFunctionResponseEvent(
                "fr_shared",
                FunctionResponse.builder()
                    .name("toolA2")
                    .id("a2")
                    .response(ImmutableMap.of("result", "done-a2"))
                    .build(),
                FunctionResponse.builder()
                    .name("toolB2")
                    .id("b2")
                    .response(ImmutableMap.of("result", "done-b2"))
                    .build())
            .toBuilder()
            .timestamp(3)
            .build();
    Event compactionEvent = createCompactedEvent(1, 3, "Summary 1-3");
    Event a1Done =
        createFunctionResponseEvent("fr_a1", "toolA1", "a1", ImmutableMap.of("result", "done-a1"))
            .toBuilder()
            .timestamp(4)
            .build();
    Event b1Done =
        createFunctionResponseEvent("fr_b1", "toolB1", "b1", ImmutableMap.of("result", "done-b1"))
            .toBuilder()
            .timestamp(5)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(callA, callB, sharedSiblingResponse, compactionEvent, a1Done, b1Done);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(5);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-3");
    assertThat(contents.get(1)).isEqualTo(callA.content().get());
    Content mergedResponseA = contents.get(2);
    assertThat(mergedResponseA.parts().get()).hasSize(3);
    assertThat(mergedResponseA.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("result", "done-a2");
    assertThat(mergedResponseA.parts().get().get(1).functionResponse().get().response().get())
        .containsExactly("result", "done-b2");
    assertThat(mergedResponseA.parts().get().get(2).functionResponse().get().response().get())
        .containsExactly("result", "done-a1");
    assertThat(contents.get(3)).isEqualTo(callB.content().get());
    assertThat(contents.get(4)).isEqualTo(b1Done.content().get());
  }

  @Test
  public void processRequest_compaction_reusedCallIdForMultipleResponsesOfSingleLongRunningTool() {
    Event u1 = createUserEvent("u1", "Start long workflow", "inv1", 1);
    Event fcEvent =
        createFunctionCallEvent("fc1", "workflow_tool", "call1").toBuilder().timestamp(2).build();
    Event frPending =
        createFunctionResponseEvent(
                "fr1", "workflow_tool", "call1", ImmutableMap.of("status", "pending"))
            .toBuilder()
            .timestamp(3)
            .build();
    Event compactionEvent = createCompactedEvent(1, 3, "Summary 1-3");
    Event frProgress =
        createFunctionResponseEvent(
                "fr2", "workflow_tool", "call1", ImmutableMap.of("status", "running"))
            .toBuilder()
            .timestamp(4)
            .build();
    Event frFinal =
        createFunctionResponseEvent(
                "fr3", "workflow_tool", "call1", ImmutableMap.of("result", "completed"))
            .toBuilder()
            .timestamp(5)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(u1, fcEvent, frPending, compactionEvent, frProgress, frFinal);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(3);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-3");
    assertThat(contents.get(1)).isEqualTo(fcEvent.content().get());
    assertThat(contents.get(2).parts().get()).hasSize(1);
    assertThat(contents.get(2).parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("result", "completed");
  }

  @Test
  public void processRequest_compaction_reusedCallIdAcrossTurns_pairsWithLatestPrecedingCall() {
    Event oldCall =
        createAgentEventWithTextAndFunctionCall(
                AGENT, "fc_old", "Old call", "lookup", "shared", ImmutableMap.of("item", "old"))
            .toBuilder()
            .timestamp(1)
            .build();
    Event oldResponse =
        createFunctionResponseEvent(
                "fr_old", "lookup", "shared", ImmutableMap.of("result", "old-result"))
            .toBuilder()
            .timestamp(2)
            .build();
    Event currentCall =
        createAgentEventWithTextAndFunctionCall(
                AGENT,
                "fc_current",
                "Current call",
                "lookup",
                "shared",
                ImmutableMap.of("item", "current"))
            .toBuilder()
            .timestamp(3)
            .build();
    Event pendingResponse =
        createFunctionResponseEvent(
                "fr_pending", "lookup", "shared", ImmutableMap.of("status", "pending"))
            .toBuilder()
            .timestamp(4)
            .build();
    Event compactionEvent = createCompactedEvent(3, 4, "Summary 3-4");
    Event resumedResponse =
        createFunctionResponseEvent(
                "fr_resumed", "lookup", "shared", ImmutableMap.of("result", "current-result"))
            .toBuilder()
            .timestamp(5)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(
            oldCall, oldResponse, currentCall, pendingResponse, compactionEvent, resumedResponse);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(5);
    assertThat(contents.get(0)).isEqualTo(oldCall.content().get());
    assertThat(contents.get(1)).isEqualTo(oldResponse.content().get());
    assertThat(contents.get(2).parts().get().get(0).text()).hasValue("Summary 3-4");
    assertThat(contents.get(3)).isEqualTo(currentCall.content().get());
    assertThat(contents.get(4)).isEqualTo(resumedResponse.content().get());
  }

  @Test
  public void
      processRequest_compaction_recoveredParallelCallKeepsItsOwnSiblingResultWhenIdReused() {
    Event parallelCall =
        createParallelFunctionCallEvent("fc_parallel", "wait", "pending-1", "done", "reused")
            .toBuilder()
            .timestamp(1)
            .build();
    Event siblingResponse =
        createFunctionResponseEvent(
                "fr_sibling", "done", "reused", ImmutableMap.of("result", "first"))
            .toBuilder()
            .timestamp(2)
            .build();
    Event laterCall =
        createFunctionCallEvent("fc_later", "done", "reused").toBuilder().timestamp(3).build();
    Event laterResponse =
        createFunctionResponseEvent(
                "fr_later", "done", "reused", ImmutableMap.of("result", "second"))
            .toBuilder()
            .timestamp(4)
            .build();
    Event compactionEvent = createCompactedEvent(1, 4, "Summary 1-4");
    Event resumedResponse =
        createFunctionResponseEvent(
                "fr_resumed", "wait", "pending-1", ImmutableMap.of("result", "finally"))
            .toBuilder()
            .timestamp(5)
            .build();

    ImmutableList<Event> events =
        ImmutableList.of(
            parallelCall,
            siblingResponse,
            laterCall,
            laterResponse,
            compactionEvent,
            resumedResponse);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(3);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-4");
    assertThat(contents.get(1)).isEqualTo(parallelCall.content().get());
    Content mergedResponse = contents.get(2);
    assertThat(mergedResponse.parts().get()).hasSize(2);
    assertThat(mergedResponse.parts().get().get(0).functionResponse().get().response().get())
        .containsExactly("result", "first");
    assertThat(mergedResponse.parts().get().get(1).functionResponse().get().response().get())
        .containsExactly("result", "finally");
  }

  @Test
  public void processRequest_compaction_ignoresResponsesWithoutMatchingCallOrId() {
    Event fcEmptyId =
        createFunctionCallEvent("fc_empty", "tool_empty", "").toBuilder().timestamp(1).build();
    Event fcEvent =
        createFunctionCallEvent("fc1", "tool1", "call1").toBuilder().timestamp(2).build();
    Event compactionEvent = createCompactedEvent(1, 2, "Summary 1-2");
    Event frMixed =
        createFunctionResponseEvent(
                "fr_mixed",
                FunctionResponse.builder()
                    .name("tool_empty")
                    .id("")
                    .response(ImmutableMap.of("status", "ignored"))
                    .build(),
                FunctionResponse.builder()
                    .name("tool_orphan")
                    .id("orphan")
                    .response(ImmutableMap.of("status", "unmatched"))
                    .build(),
                FunctionResponse.builder()
                    .name("tool1")
                    .id("call1")
                    .response(ImmutableMap.of("result", "done"))
                    .build())
            .toBuilder()
            .invocationId("inv1")
            .timestamp(3)
            .build();
    Event u2 = createUserEvent("u2", "Follow up", "inv2", 4);

    ImmutableList<Event> events =
        ImmutableList.of(fcEmptyId, fcEvent, compactionEvent, frMixed, u2);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(4);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summary 1-2");
    assertThat(contents.get(1)).isEqualTo(fcEvent.content().get());
    assertThat(contents.get(2)).isEqualTo(frMixed.content().get());
    assertThat(contents.get(3)).isEqualTo(u2.content().get());
  }

  @Test
  public void processRequest_notEmptyContent() {
    Event e =
        Event.builder()
            .id("e1")
            .author(AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder().text("").thought(true).build(),
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .name("test-tool")
                                        .id("test-call-id")
                                        .build())
                                .thought(false)
                                .build()))
                    .build())
            .build();
    List<Content> contents = runContentsProcessor(ImmutableList.of(e));
    assertThat(contents).containsExactly(e.content().get());
  }

  // On models that return a signature for every part, it arrives on parts holding nothing else.
  // Dropping those as "empty" loses the reasoning the model expects back on the next turn.
  @Test
  public void processRequest_contentFreeThoughtSignatureEvent_notSkipped() {
    Event signatureEvent =
        createModelEvent(
            "e2", Part.builder().thoughtSignature("call-context".getBytes(UTF_8)).build());
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Summarize the video."), signatureEvent);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(2);
    assertThat(contents.get(1).parts().get().get(0).thoughtSignature())
        .hasValue("call-context".getBytes(UTF_8));
  }

  // A thought part carrying a signature is kept for the same reason, even though a bare thought
  // part is dropped.
  @Test
  public void processRequest_thoughtWithSignatureEvent_notSkipped() {
    Event thoughtEvent =
        createModelEvent(
            "e2",
            Part.builder()
                .thought(true)
                .text("Let me check the frame at 0:05.")
                .thoughtSignature("thought-sig".getBytes(UTF_8))
                .build());
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Summarize the video."), thoughtEvent);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(2);
    assertThat(contents.get(1).parts().get().get(0).thoughtSignature())
        .hasValue("thought-sig".getBytes(UTF_8));
  }

  // The caller must echo server-side tool parts back, so dropping them as "empty" makes the model
  // redo the work or fail on a call with no matching response.
  @Test
  public void processRequest_serverSideToolCallAndResponseEvents_notSkipped() {
    Event toolCallEvent =
        createModelEvent(
            "e2",
            Part.builder()
                .toolCall(
                    ToolCall.builder()
                        .id("tc1")
                        .args(ImmutableMap.of("url", "https://example.com"))
                        .build())
                .build());
    Event toolResponseEvent =
        createModelEvent(
            "e3",
            Part.builder()
                .toolResponse(
                    ToolResponse.builder()
                        .id("tc1")
                        .response(ImmutableMap.of("content", "page text"))
                        .build())
                .build());
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("e1", "Summarize the linked page."), toolCallEvent, toolResponseEvent);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(3);
    assertThat(contents.get(1).parts().get().get(0).toolCall().get().id()).hasValue("tc1");
    ToolResponse toolResponse = contents.get(2).parts().get().get(0).toolResponse().get();
    assertThat(toolResponse.id()).hasValue("tc1");
    assertThat(toolResponse.response()).hasValue(ImmutableMap.of("content", "page text"));
  }

  // The echo-back contract holds regardless of how the model labels the part, so a thought marking
  // must not drop it.
  @Test
  public void processRequest_serverSideToolCallMarkedAsThought_notSkipped() {
    Event toolCallEvent =
        createModelEvent(
            "e2",
            Part.builder()
                .thought(true)
                .toolCall(
                    ToolCall.builder()
                        .id("tc1")
                        .args(ImmutableMap.of("url", "https://example.com"))
                        .build())
                .build());
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Summarize the linked page."), toolCallEvent);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(2);
    assertThat(contents.get(1).parts().get().get(0).toolCall().get().id()).hasValue("tc1");
  }

  // A server-side call belongs to the model instance that made it, so the other-agent path must
  // keep dropping it rather than claiming the call on this agent's behalf.
  @Test
  public void processRequest_serverSideToolCallFromOtherAgent_isDropped() {
    Event otherAgentToolCall =
        Event.builder()
            .id("e2")
            .author(OTHER_AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder()
                                .toolCall(
                                    ToolCall.builder()
                                        .id("tc1")
                                        .args(ImmutableMap.of("url", "https://example.com"))
                                        .build())
                                .build()))
                    .build())
            .invocationId("invocationId")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Summarize the linked page."), otherAgentToolCall);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(1);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summarize the linked page.");
  }

  @Test
  public void processRequest_serverSideToolCallWithThoughtFromOtherAgent_isDropped() {
    Event otherAgentToolCall =
        Event.builder()
            .id("e2")
            .author(OTHER_AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder().thought(true).text("Let me look it up.").build(),
                            Part.builder()
                                .toolCall(
                                    ToolCall.builder()
                                        .id("tc1")
                                        .args(ImmutableMap.of("url", "https://example.com"))
                                        .build())
                                .build()))
                    .build())
            .invocationId("invocationId")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Summarize the linked page."), otherAgentToolCall);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(1);
    assertThat(contents.get(0).parts().get().get(0).text()).hasValue("Summarize the linked page.");
  }

  // A thought-marked function call from another agent must not be narrated: the thought guard runs
  // before the branches that would turn it into "[agent] called tool ...".
  @Test
  public void processRequest_thoughtMarkedFunctionCallFromOtherAgent_isDropped() {
    Event otherAgentEvent =
        Event.builder()
            .id("e2")
            .author(OTHER_AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder()
                                .thought(true)
                                .functionCall(
                                    FunctionCall.builder()
                                        .name("lookup")
                                        .args(ImmutableMap.of("q", "x"))
                                        .build())
                                .build()))
                    .build())
            .invocationId("invocationId")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "What is in the picture?"), otherAgentEvent);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(1);
  }

  // Whitespace-only text is not content either, so the carrier that carries it must not be narrated
  // as a bare "said:". Matches what the emptiness rule already treats as blank.
  @Test
  public void processRequest_blankTextSignaturePartFromOtherAgent_isNotNarrated() {
    Event otherAgentEvent =
        Event.builder()
            .id("e2")
            .author(OTHER_AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder()
                                .text("   ")
                                .thoughtSignature(new byte[] {7, 7, 7})
                                .build()))
                    .build())
            .invocationId("invocationId")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Summarize the video."), otherAgentEvent);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(1);
  }

  // Another agent's reasoning belongs to that agent and is never narrated: only the answer text
  // beside it may be attributed.
  @Test
  public void processRequest_thoughtTextFromOtherAgent_isNotNarrated() {
    Event otherAgentEvent =
        Event.builder()
            .id("e2")
            .author(OTHER_AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder().thought(true).text("Let me check the map.").build(),
                            Part.fromText("It is in Paris.")))
                    .build())
            .invocationId("invocationId")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "Where is it?"), otherAgentEvent);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(2);
    assertThat(
            contents.get(1).parts().get().stream()
                .map(part -> part.text().orElse(""))
                .collect(toImmutableList()))
        .containsExactly(
            Fencing.OTHER_AGENT_CONTEXT_PREAMBLE,
            "[" + OTHER_AGENT + "] said:\n" + Fencing.quoteUntrusted("It is in Paris."));
  }

  // The other-agent path still narrates what it can: media parts pass through unchanged, so the
  // drop above is about attribution rather than a blanket filter.
  @Test
  public void processRequest_mediaPartFromOtherAgent_isKept() {
    Event otherAgentImage =
        Event.builder()
            .id("e2")
            .author(OTHER_AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(
                        ImmutableList.of(
                            Part.builder()
                                .inlineData(
                                    Blob.builder()
                                        .mimeType("image/png")
                                        .data(new byte[] {1, 2, 3})
                                        .build())
                                .build()))
                    .build())
            .invocationId("invocationId")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("e1", "What is in the picture?"), otherAgentImage);

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents).hasSize(2);
    assertThat(contents.get(1).parts().get()).hasSize(2);
    assertThat(contents.get(1).parts().get().get(0).text())
        .hasValue(Fencing.OTHER_AGENT_CONTEXT_PREAMBLE);
    assertThat(contents.get(1).parts().get().get(1).inlineData()).isPresent();
  }

  @Test
  @SuppressWarnings("deprecation") // Testing internal Builder.eventsView seam.
  public void processRequest_concurrentReadAndWrite_noException() throws Exception {
    LlmAgent agent =
        LlmAgent.builder().name(AGENT).includeContents(LlmAgent.IncludeContents.DEFAULT).build();
    List<Event> customEvents =
        new ArrayList<Event>() {
          private void checkLock() {
            if (!Thread.holdsLock(this)) {
              throw new ConcurrentModificationException("Unsynchronized iteration detected!");
            }
          }

          @Override
          public Object[] toArray() {
            checkLock();
            return super.toArray();
          }

          @Override
          public <T> T[] toArray(T[] a) {
            checkLock();
            return super.toArray(a);
          }

          @Override
          public Iterator<Event> iterator() {
            checkLock();
            return super.iterator();
          }

          @Override
          public ListIterator<Event> listIterator() {
            checkLock();
            return super.listIterator();
          }

          @Override
          public ListIterator<Event> listIterator(int index) {
            checkLock();
            return super.listIterator(index);
          }

          @Override
          public Stream<Event> stream() {
            checkLock();
            return super.stream();
          }
        };

    // The list must have at least one element so that operations interacting with events trigger
    // copying/iteration.
    customEvents.add(createUserEvent("dummy", "dummy"));

    Session session =
        Session.builder("test-session")
            .appName("test-app")
            .userId("test-user")
            .eventsView(customEvents)
            .build();

    InvocationContext context =
        InvocationContext.builder()
            .invocationId("test-invocation")
            .agent(agent)
            .session(session)
            .sessionService(sessionService)
            .build();

    LlmRequest initialRequest = LlmRequest.builder().build();

    // This single call will throw the exception if the list is accessed without holding its lock.
    var unused = contentsProcessor.processRequest(context, initialRequest).blockingGet();
  }

  @Test
  public void processRequest_siblingBranchSharesNamePrefix_excludesSiblingEvent() {
    Event siblingEvent =
        createBranchedAgentEvent("agent_1", "e1", "sibling output", "root.agent_1");

    List<Content> result =
        runContentsProcessorOnBranch(ImmutableList.of(siblingEvent), "agent_10", "root.agent_10");

    assertThat(result).isEmpty();
  }

  @Test
  public void processRequest_sameBranch_includesEvent() {
    Event ownEvent = createBranchedAgentEvent("agent_10", "e1", "own output", "root.agent_10");

    List<Content> result =
        runContentsProcessorOnBranch(ImmutableList.of(ownEvent), "agent_10", "root.agent_10");

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(ownEvent)));
  }

  @Test
  public void processRequest_ancestorBranch_includesEvent() {
    Event ancestorEvent = createBranchedAgentEvent("agent_10", "e1", "ancestor output", "root");

    List<Content> result =
        runContentsProcessorOnBranch(ImmutableList.of(ancestorEvent), "agent_10", "root.agent_10");

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(ancestorEvent)));
  }

  @Test
  public void processRequest_eventWithoutBranch_includesEvent() {
    Event userEvent = createUserEvent("u1", "user input");

    List<Content> result =
        runContentsProcessorOnBranch(ImmutableList.of(userEvent), "agent_10", "root.agent_10");

    assertThat(result).isEqualTo(eventsToContents(ImmutableList.of(userEvent)));
  }

  @Test
  public void processRequest_noInvocationBranch_includesBranchedEvent() {
    Event siblingEvent =
        createBranchedAgentEvent("agent_1", "e1", "sibling output", "root.agent_1");

    List<Content> result =
        runContentsProcessorOnBranch(ImmutableList.of(siblingEvent), "agent_10", null);

    assertThat(result)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[agent_1] said:", "sibling output")));
  }

  // A live run stores what was said as transcription chunks; a later run replays them.
  @Test
  public void processRequest_transcriptionOnlyEvents_becomeUserAndModelText() {
    ImmutableList<Event> events =
        ImmutableList.of(heard("My name "), heard("is Ada."), spoken("Hi "), spoken("Ada!"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents))
        .containsExactly("user: My name is Ada.", "model: Hi Ada!")
        .inOrder();
  }

  @Test
  public void processRequest_typedAndSpokenTurns_keepTheirOrder() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Hello."),
            createAgentEvent("a1", "Hi, who is this?"),
            heard("It is Ada."),
            spoken("Nice to meet you, "),
            spoken("Ada."),
            createUserEvent("u2", "What is my name?"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents))
        .containsExactly(
            "user: Hello.",
            "model: Hi, who is this?",
            "user: It is Ada.",
            "model: Nice to meet you, Ada.",
            "user: What is my name?")
        .inOrder();
  }

  @Test
  public void processRequest_alternatingSpokenTurns_staySeparate() {
    ImmutableList<Event> events =
        ImmutableList.of(heard("a"), spoken("b"), heard("c"), spoken("d"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents))
        .containsExactly("user: a", "model: b", "user: c", "model: d")
        .inOrder();
  }

  @Test
  public void processRequest_spokenRunsSplitByATypedTurn_stayApart() {
    ImmutableList<Event> events =
        ImmutableList.of(heard("a"), createUserEvent("u1", "typed"), heard("b"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: a", "user: typed", "user: b").inOrder();
  }

  // The event with content is kept as it is, so the run before it must not carry over past it.
  @Test
  public void processRequest_runBeforeAnEventWithContent_isFlushedFirst() {
    Event typed =
        createUserEvent("u1", "typed").toBuilder().inputTranscription(transcription("x")).build();
    ImmutableList<Event> events = ImmutableList.of(heard("a"), typed, heard("b"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: a", "user: typed", "user: b").inOrder();
  }

  @Test
  public void processRequest_eventWithContentAndTranscription_keepsOnlyItsContent() {
    Event typed =
        createUserEvent("u1", "typed").toBuilder().inputTranscription(transcription("x")).build();

    List<Content> contents = runContentsProcessor(ImmutableList.of(typed));

    assertThat(turns(contents)).containsExactly("user: typed");
  }

  @Test
  public void processRequest_emptyChunkInsideRun_doesNotSplitIt() {
    Event noText =
        Event.builder()
            .author(AGENT)
            .inputTranscription(Transcription.builder().finished(false).build())
            .build();
    ImmutableList<Event> events = ImmutableList.of(heard("My "), heard(""), noText, heard("name."));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: My name.");
  }

  @Test
  public void processRequest_emptyTranscription_isDropped() {
    ImmutableList<Event> events =
        ImmutableList.of(heard(""), spoken(""), createUserEvent("u1", "Hello."));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: Hello.");
  }

  @Test
  public void processRequest_spaceChunkBetweenWords_isKept() {
    ImmutableList<Event> events = ImmutableList.of(heard("Hello"), heard(" "), heard("world."));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: Hello world.");
  }

  @Test
  public void processRequest_blankSpokenRun_isDropped() {
    ImmutableList<Event> events = ImmutableList.of(heard("Hi."), spoken(" "), spoken("  "));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: Hi.");
  }

  // Thoughts or an empty part list say nothing, so they must not hide what was said.
  @Test
  public void processRequest_emptyOrThoughtOnlyContentWithTranscription_isMergedAsTranscription() {
    Event emptyContent =
        heard("Hi.").toBuilder()
            .content(Content.builder().role(USER).parts(ImmutableList.of()).build())
            .build();
    Event thoughtOnly =
        spoken("Hello.").toBuilder()
            .content(
                Content.builder()
                    .role("model")
                    .parts(Part.builder().text("Greet them.").thought(true).build())
                    .build())
            .build();

    List<Content> contents = runContentsProcessor(ImmutableList.of(emptyContent, thoughtOnly));

    assertThat(turns(contents)).containsExactly("user: Hi.", "model: Hello.").inOrder();
  }

  @Test
  public void processRequest_otherAgentsSpokenReply_isPresentedAsContext() {
    ImmutableList<Event> events =
        ImmutableList.of(
            heard("Is it sunny?"), spoken(OTHER_AGENT, "Yes, "), spoken(OTHER_AGENT, "sunny."));

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents)
        .containsExactly(
            Content.fromParts(Part.fromText("Is it sunny?")),
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[other_agent] said:", "Yes, sunny.")))
        .inOrder();
  }

  @Test
  public void processRequest_spokenRepliesFromTwoAgents_stayAttributedToEach() {
    ImmutableList<Event> events =
        ImmutableList.of(
            heard("Weather and time?"),
            spoken(OTHER_AGENT, "Sunny."),
            spoken("clock_agent", "Noon."));

    List<Content> contents = runContentsProcessor(events);

    assertThat(contents)
        .containsExactly(
            Content.fromParts(Part.fromText("Weather and time?")),
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[other_agent] said:", "Sunny.")),
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[clock_agent] said:", "Noon.")))
        .inOrder();
  }

  // A live run stores the user's speech under the listening agent's name; it is still the user's.
  @Test
  public void processRequest_speechHeardByAnotherAgent_isTheUsersTurn() {
    ImmutableList<Event> events = ImmutableList.of(heard(OTHER_AGENT, "Is it sunny?"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: Is it sunny?");
  }

  @Test
  public void processRequest_speechHeardByTwoAgents_staysOneTurn() {
    ImmutableList<Event> events =
        ImmutableList.of(heard(OTHER_AGENT, "Is it "), heard(AGENT, "sunny?"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: Is it sunny?");
  }

  @Test
  public void processRequest_compactionEndingInsideASpokenRun_keepsOnlyTheUncoveredChunks() {
    ImmutableList<Event> events =
        ImmutableList.of(
            heard("one ").toBuilder().timestamp(100).build(),
            heard("two").toBuilder().timestamp(200).build(),
            createCompactedEvent(100, 150, "Summary"));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("model: Summary", "user: two").inOrder();
  }

  @Test
  public void processRequest_includeContentsNone_keepsTheWholeSpokenRun() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Earlier question."),
            createAgentEvent("a1", "Earlier answer."),
            heard("My name "),
            heard("is Ada."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: My name is Ada.");
  }

  @Test
  public void processRequest_includeContentsNone_userAuthoredSpeech_keepsTheWholeSpokenRun() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Earlier question."),
            heard(USER, "My name "),
            heard(USER, "is Ada."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: My name is Ada.");
  }

  @Test
  public void processRequest_includeContentsNone_keepsAnotherAgentsWholeSpokenRun() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Is it sunny?"),
            spoken(OTHER_AGENT, "Yes, "),
            spoken(OTHER_AGENT, "sunny."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(contents)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[other_agent] said:", "Yes, sunny.")));
  }

  @Test
  public void processRequest_includeContentsNone_otherAgentsSpokenRunWithThoughts_startsTheTurn() {
    Content thought =
        Content.builder()
            .role("model")
            .parts(Part.builder().text("Look it up.").thought(true).build())
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Is it sunny?"),
            spoken(OTHER_AGENT, "Yes, ").toBuilder().content(thought).build(),
            spoken(OTHER_AGENT, "sunny.").toBuilder().content(thought).build());

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(contents)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[other_agent] said:", "Yes, sunny.")));
  }

  // The agent's own speech answers the turn rather than starting one.
  @Test
  public void processRequest_includeContentsNone_ownSpokenReply_staysInTheUsersTurn() {
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Is it sunny?"), spoken("Yes, "), spoken("sunny."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents))
        .containsExactly("user: Is it sunny?", "model: Yes, sunny.")
        .inOrder();
  }

  // Speech heard on a sibling branch is outside this agent's context, so it cannot start the turn.
  @Test
  public void processRequest_includeContentsNone_speechOnAnotherBranch_doesNotStartTheTurn() {
    Event offBranch = heard("agent_1", "Hi.").toBuilder().branch("root.agent_1").build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Is it sunny?"), offBranch);

    List<Content> contents =
        runContentsProcessorOnBranch(
            events, "agent_10", "root.agent_10", LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Is it sunny?");
  }

  @Test
  public void processRequest_includeContentsNone_replyOnAnotherBranch_doesNotStartTheTurn() {
    Event offBranch =
        createAgentEvent("agent_1", "o1", "Sibling reply.").toBuilder()
            .branch("root.agent_1")
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Is it sunny?"), offBranch);

    List<Content> contents =
        runContentsProcessorOnBranch(
            events, "agent_10", "root.agent_10", LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Is it sunny?");
  }

  @Test
  public void processRequest_includeContentsNone_trailingEmptyChunk_keepsTheTurn() {
    ImmutableList<Event> events = ImmutableList.of(heard(USER, "Hello."), heard(USER, ""));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Hello.");
  }

  @Test
  public void processRequest_includeContentsNone_runWithAnExcludedChunk_staysWhole() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Earlier question."), heard("My "), heard(""), heard("name."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: My name.");
  }

  @Test
  public void processRequest_includeContentsNone_blankSpokenRun_doesNotBlankTheTurn() {
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Is it sunny?"), spoken(OTHER_AGENT, "   "));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Is it sunny?");
  }

  @Test
  public void processRequest_includeContentsNone_otherAgentsTextReplies_keepsOnlyTheLast() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Is it sunny?"),
            createAgentEvent(OTHER_AGENT, "o1", "Checking."),
            createAgentEvent(OTHER_AGENT, "o2", "Sunny."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(contents)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[other_agent] said:", "Sunny.")));
  }

  @Test
  public void processRequest_includeContentsNone_otherAgentsTrailingEmptyChunk_keepsTheTurn() {
    ImmutableList<Event> events = ImmutableList.of(heard("Hello."), heard(OTHER_AGENT, ""));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Hello.");
  }

  @Test
  public void processRequest_includeContentsNone_otherAgentsRunWithTrailingEmptyChunk_staysWhole() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Is it sunny?"),
            spoken(OTHER_AGENT, "Yes, "),
            spoken(OTHER_AGENT, "sunny."),
            spoken(OTHER_AGENT, ""));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(contents)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[other_agent] said:", "Yes, sunny.")));
  }

  // A live run stores a turnComplete-only event after each turn, under the agent that spoke.
  @Test
  public void
      processRequest_includeContentsNone_otherAgentsRunBeforeItsTurnComplete_startsTheTurn() {
    ImmutableList<Event> events =
        ImmutableList.of(
            createUserEvent("u1", "Is it sunny?"),
            spoken(OTHER_AGENT, "Yes."),
            Event.builder().author(OTHER_AGENT).turnComplete(true).build());

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(contents)
        .containsExactly(
            Content.fromParts(
                otherAgentPreamblePart(), otherAgentPart("[other_agent] said:", "Yes.")));
  }

  // The confirmation response is left out of the context, so the turn starts at the user's message.
  @Test
  public void processRequest_includeContentsNone_trailingConfirmationResponse_keepsTheUsersTurn() {
    Event confirmationResponse =
        Event.builder()
            .author(USER)
            .content(
                Content.fromParts(
                    Part.fromFunctionResponse(
                        Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
                        ImmutableMap.of("confirmed", true))))
            .build();
    ImmutableList<Event> events =
        ImmutableList.of(createUserEvent("u1", "Delete it."), confirmationResponse);

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Delete it.");
  }

  @Test
  public void processRequest_includeContentsNone_spokenRunOpeningTheSession_staysWhole() {
    ImmutableList<Event> events = ImmutableList.of(heard("My name "), heard("is Ada."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: My name is Ada.");
  }

  @Test
  public void processRequest_includeContentsNone_earlierSpokenRunBeforeAReply_isLeftOut() {
    ImmutableList<Event> events =
        ImmutableList.of(heard("Earlier."), createAgentEvent("a1", "Answer."), heard("Now."));

    List<Content> contents =
        runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.NONE);

    assertThat(turns(contents)).containsExactly("user: Now.");
  }

  @Test
  public void processRequest_blankRunBeforeAnotherRun_addsNothingToIt() {
    ImmutableList<Event> events = ImmutableList.of(spoken(" "), heard("Hi."));

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents)).containsExactly("user: Hi.");
  }

  // Pins today's behavior: an event carrying both transcriptions is merged as input, as ADK
  // Python's merge does, and its output is lost.
  @Test
  public void processRequest_eventWithBothTranscriptions_isMergedAsInput() {
    Event both = heard("Hi.").toBuilder().outputTranscription(transcription("Hello.")).build();

    List<Content> contents = runContentsProcessor(ImmutableList.of(both));

    assertThat(turns(contents)).containsExactly("user: Hi.");
  }

  // Content with no role is not visible, so it does not hide a transcription.
  @Test
  public void processRequest_rolelessContentWithTranscription_isMergedAsTranscription() {
    Event event =
        spoken("said").toBuilder()
            .content(Content.builder().parts(Part.fromText("raw")).build())
            .build();

    List<Content> contents = runContentsProcessor(ImmutableList.of(event));

    assertThat(turns(contents)).containsExactly("model: said");
  }

  // A live run stores a turnComplete-only event after each turn, which must not split a run.
  @Test
  public void processRequest_turnCompleteEventsBetweenChunks_doNotSplitARun() {
    Event turnComplete = Event.builder().author(AGENT).turnComplete(true).build();
    ImmutableList<Event> events =
        ImmutableList.of(
            heard("My name "),
            heard("is Ada."),
            spoken("Hi "),
            turnComplete,
            spoken("Ada!"),
            turnComplete);

    List<Content> contents = runContentsProcessor(events);

    assertThat(turns(contents))
        .containsExactly("user: My name is Ada.", "model: Hi Ada!")
        .inOrder();
  }

  @Test
  public void processRequest_multiTurnHistoryWithToolsAndParallelCalls_buildsExactContents() {
    Event u1 = createUserEvent("u1", "First question");
    Event fc1 = createFunctionCallEvent("fc1", "lookup", "call1");
    Event fr1 =
        createFunctionResponseEvent(USER, "fr1", "lookup", "call1", ImmutableMap.of("v", 1));
    Event thoughtOnly =
        Event.builder()
            .id("th1")
            .author(AGENT)
            .content(
                Content.builder()
                    .role("model")
                    .parts(Part.builder().text("hidden thought").thought(true).build())
                    .build())
            .build();
    Event a1 = createAgentEvent("a1", "First answer");
    Event u2 = createUserEvent("u2", "Run two tools");
    Event parallelFc = createParallelFunctionCallEvent("fc2", "t1", "call2", "t2", "call3");
    Event parallelFr =
        createFunctionResponseEvent(
            "fr2",
            FunctionResponse.builder()
                .id("call2")
                .name("t1")
                .response(ImmutableMap.of("ok", true))
                .build(),
            FunctionResponse.builder()
                .id("call3")
                .name("t2")
                .response(ImmutableMap.of("ok", false))
                .build());
    Event confirmCall =
        createFunctionCallEvent(
            "conf1", Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME, "c_conf");
    Event confirmResp =
        createFunctionResponseEvent(
            USER,
            "conf2",
            Functions.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME,
            "c_conf",
            ImmutableMap.of("confirmed", true));
    Event a2 = createAgentEvent("a2", "Both done");

    ImmutableList<Event> unbranched =
        ImmutableList.of(
            u1,
            fc1,
            fr1,
            thoughtOnly,
            a1,
            u2,
            parallelFc,
            parallelFr,
            confirmCall,
            confirmResp,
            a2);
    ImmutableList<Content> expected =
        eventsToContents(ImmutableList.of(u1, fc1, fr1, a1, u2, parallelFc, parallelFr, a2));

    assertThat(runContentsProcessor(unbranched)).isEqualTo(expected);
    assertThat(runContentsProcessorGrouped(unbranched)).isEqualTo(expected);
  }

  @Test
  public void processRequest_branchedAndToolSubBranchHistory_filtersByBranchAndRecordedCallIds() {
    Event u1 = createUserEvent("u1", "First question");
    Event fc1 = createFunctionCallEvent("fc1", "lookup", "call1");
    Event fr1 =
        createFunctionResponseEvent(USER, "fr1", "lookup", "call1", ImmutableMap.of("v", 1));
    Event a1 = createAgentEvent("a1", "First answer");

    Event toolBranchUnderRoot =
        createAgentEvent("sub_root", "internal tool step").toBuilder()
            .branch("helper@call1")
            .build();
    assertThat(runContentsProcessor(ImmutableList.of(u1, fc1, toolBranchUnderRoot, fr1, a1)))
        .isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, fr1, a1)));

    Event onParentBranch = u1.toBuilder().branch("root").build();
    Event onCurrentBranch = fc1.toBuilder().branch("root.agent").build();
    Event toolSubBranch =
        createAgentEvent("sub1", "internal tool step").toBuilder()
            .branch("root.agent.helper@call1")
            .build();
    Event siblingBranch =
        createAgentEvent("sib1", "sibling output").toBuilder().branch("root.other").build();
    Event currentFr = fr1.toBuilder().branch("root.agent").build();
    Event currentAnswer = a1.toBuilder().branch("root.agent").build();

    List<Content> branchedResult =
        runContentsProcessorOnBranch(
            ImmutableList.of(
                onParentBranch,
                onCurrentBranch,
                toolSubBranch,
                siblingBranch,
                currentFr,
                currentAnswer),
            AGENT,
            "root.agent");
    assertThat(branchedResult)
        .isEqualTo(
            eventsToContents(
                ImmutableList.of(onParentBranch, onCurrentBranch, currentFr, currentAnswer)));
  }

  @Test
  public void processRequest_toolSubBranchInLaterTurn_isDropped() {
    Event u1 = createUserEvent("u1", "First question");
    Event fc1 = createFunctionCallEvent("fc1", "lookup", "call1");
    Event toolBranch1 =
        createBranchedAgentEvent("helper", "sub1", "first internal tool step", "helper@call1");
    Event fr1 =
        createFunctionResponseEvent(USER, "fr1", "lookup", "call1", ImmutableMap.of("v", 1));
    Event a1 = createAgentEvent("a1", "First answer");

    Event u2 = createUserEvent("u2", "Second question");
    Event fc2 = createFunctionCallEvent("fc2", "lookup", "call2");
    Event toolBranch2 =
        createBranchedAgentEvent("helper", "sub2", "second internal tool step", "helper@call2");
    Event fr2 =
        createFunctionResponseEvent(USER, "fr2", "lookup", "call2", ImmutableMap.of("v", 2));
    Event a2 = createAgentEvent("a2", "Second answer");

    assertThat(
            runContentsProcessor(
                ImmutableList.of(u1, fc1, toolBranch1, fr1, a1, u2, fc2, toolBranch2, fr2, a2)))
        .isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, fr1, a1, u2, fc2, fr2, a2)));
  }

  @Test
  public void processRequest_unmatchedNullIdAndMixedPrecedingResponses_fallBackFromFastPath() {
    Event u1 = createUserEvent("u1", "Start");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event unmatchedFr = createFunctionResponseEvent("fr_bad", "tool1", "unknown_call");
    Event a1 = createAgentEvent("a1", "Done");
    assertThat(runContentsProcessor(ImmutableList.of(u1, fc1, unmatchedFr, a1)))
        .isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, a1)));

    Event nullIdFr = createNullIdFunctionResponseEvent();
    assertThat(runContentsProcessor(ImmutableList.of(u1, fc1, nullIdFr, a1)))
        .isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, a1)));

    Event mixed = createMixedResponseAndCallEvent();
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    assertThat(runContentsProcessor(ImmutableList.of(u1, fc1, mixed, fr2, a1)))
        .isEqualTo(eventsToContents(ImmutableList.of(u1, fc1, mixed, a1)));
  }

  @Test
  public void rearrangeEventsForAsyncFunctionResponsesInHistory_fastPathMatchesFullPass() {
    Event u1 = createUserEvent("u1", "Query 1");
    Event u2 = createUserEvent("u2", "Query 2");
    Event u3 = createUserEvent("u3", "Query 3");
    Event u4 = createUserEvent("u4", "Query 4");
    Event a1 = createAgentEvent("a1", "Done");
    Event fc1 = createFunctionCallEvent("fc1", "tool1", "call1");
    Event fr1 = createFunctionResponseEvent("fr1", "tool1", "call1");
    Event fc2 = createFunctionCallEvent("fc2", "tool2", "call2");
    Event fr2 = createFunctionResponseEvent("fr2", "tool2", "call2");
    Event fc3 = createFunctionCallEvent("fc3", "tool3", "call3");
    Event fr3 = createFunctionResponseEvent("fr3", "tool3", "call3");
    Event parallelFc = createParallelFunctionCallEvent("pfc", "tool1", "call1", "tool2", "call2");
    Event parallelFr =
        createFunctionResponseEvent(
            "pfr",
            FunctionResponse.builder()
                .id("call1")
                .name("tool1")
                .response(ImmutableMap.of("ok", true))
                .build(),
            FunctionResponse.builder()
                .id("call2")
                .name("tool2")
                .response(ImmutableMap.of("ok", false))
                .build());
    Event fr1Pending =
        createFunctionResponseEvent(
            "fr1_pending", "tool1", "call1", ImmutableMap.of("status", "pending"));
    Event fr1Done =
        createFunctionResponseEvent(
            "fr1_done", "tool1", "call1", ImmutableMap.of("status", "done"));
    Event fc1Reused = createFunctionCallEvent("fc1_reused", "site_posture", "call_reused");
    Event fr1Reused =
        createFunctionResponseEvent(
            "fr1_reused", "site_posture", "call_reused", ImmutableMap.of("result", "site"));
    Event fr1ReusedProgress =
        createFunctionResponseEvent(
            "fr1_reused_progress",
            "site_posture",
            "call_reused",
            ImmutableMap.of("result", "progress"));
    Event fc2Reused = createFunctionCallEvent("fc2_reused", "fleet_summary", "call_reused");
    Event fr2Reused =
        createFunctionResponseEvent(
            "fr2_reused", "fleet_summary", "call_reused", ImmutableMap.of("result", "fleet"));
    Event frUnknown = createFunctionResponseEvent("fr_unknown", "tool1", "unknown_call");
    Event frNullId = createNullIdFunctionResponseEvent();
    Event mixed = createMixedResponseAndCallEvent();

    assertFastPathMatchesFull(ImmutableList.of(), FastPath.BOTH);
    assertFastPathMatchesFull(ImmutableList.of(u1, a1), FastPath.BOTH);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, fr1), FastPath.BOTH);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, fr1, u2, fc2, fr2), FastPath.BOTH);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, fr1, fc2, fr2), FastPath.UNGROUPED_ONLY);
    assertFastPathMatchesFull(
        ImmutableList.of(u1, fc1, fr1, fc2, fr2, u2, fc3, fr3), FastPath.UNGROUPED_ONLY);
    assertFastPathMatchesFull(ImmutableList.of(u1, parallelFc, parallelFr, a1), FastPath.BOTH);
    assertFastPathMatchesFull(ImmutableList.of(u1, parallelFc, fr1, fr2, u2), FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, u2, fr1), FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(u1, parallelFc, u2, fr1, u3, fr2), FastPath.NEITHER);
    assertFastPathMatchesFull(
        ImmutableList.of(u1, fc1, u2, fr1Pending, u3, fr1Done, u4), FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, u2, fc2, fr2), FastPath.BOTH);
    assertFastPathMatchesFull(
        ImmutableList.of(fc1Reused, fr1Reused, fc2Reused, fr2Reused, u2), FastPath.UNGROUPED_ONLY);
    assertFastPathMatchesFull(
        ImmutableList.of(fc1Reused, fr1ReusedProgress, fr1Reused, fc2Reused, fr2Reused, u2),
        FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(fr1, fc1, u2), FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, frUnknown, a1), FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, frNullId, a1), FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, mixed, fr2, a1), FastPath.NEITHER);
    assertFastPathMatchesFull(ImmutableList.of(u1, fc1, mixed, a1), FastPath.BOTH);
  }

  private enum FastPath {
    BOTH,
    UNGROUPED_ONLY,
    NEITHER
  }

  private static void assertFastPathMatchesFull(ImmutableList<Event> events, FastPath fastPath) {
    for (boolean groupFunctionResponses : new boolean[] {false, true}) {
      boolean expectFast =
          fastPath == FastPath.BOTH
              || (!groupFunctionResponses && fastPath == FastPath.UNGROUPED_ONLY);
      assertThat(Contents.isAlreadyArranged(events, groupFunctionResponses)).isEqualTo(expectFast);
      List<Event> fast =
          Contents.rearrangeEventsForAsyncFunctionResponsesInHistory(
              events, groupFunctionResponses);
      List<Event> full =
          Contents.rearrangeEventsForAsyncFunctionResponsesInHistoryFull(
              events, groupFunctionResponses);
      assertThat(fast).isEqualTo(full);
      if (expectFast) {
        assertThat(fast).isSameInstanceAs(events);
      }
    }
  }

  private static Event createNullIdFunctionResponseEvent() {
    return createFunctionResponseEvent(
        "fr_null",
        FunctionResponse.builder().name("tool1").response(ImmutableMap.of("result", "ok")).build());
  }

  private static Event createMixedResponseAndCallEvent() {
    return Event.builder()
        .id("mixed")
        .author(AGENT)
        .invocationId("invocationId")
        .content(
            Content.builder()
                .role("model")
                .parts(
                    Part.builder()
                        .functionResponse(
                            FunctionResponse.builder()
                                .id("call1")
                                .name("tool1")
                                .response(ImmutableMap.of("v", 1))
                                .build())
                        .build(),
                    Part.builder()
                        .functionCall(FunctionCall.builder().id("call2").name("tool2").build())
                        .build())
                .build())
        .build();
  }

  private static Event createUserEvent(String id, String text) {
    return Event.builder()
        .id(id)
        .author(USER)
        .content(Content.fromParts(Part.fromText(text)))
        .invocationId("invocationId")
        .build();
  }

  private static Event createUserEvent(
      String id, String text, String invocationId, long timestamp) {
    return Event.builder()
        .id(id)
        .author(USER)
        .content(Content.fromParts(Part.fromText(text)))
        .invocationId(invocationId)
        .timestamp(timestamp)
        .build();
  }

  private static Part otherAgentPreamblePart() {
    return Part.fromText(Fencing.OTHER_AGENT_CONTEXT_PREAMBLE);
  }

  private static Part otherAgentPart(String attribution, String payload) {
    return Part.fromText(attribution + "\n" + Fencing.quoteUntrusted(payload));
  }

  private static Event createModelEvent(String id, Part part) {
    return Event.builder()
        .id(id)
        .author(AGENT)
        .content(Content.builder().role("model").parts(ImmutableList.of(part)).build())
        .invocationId("invocationId")
        .build();
  }

  private static Event createAgentEvent(String id, String text) {
    return createAgentEvent(AGENT, id, text);
  }

  private static Event createAgentEvent(String agent, String id, String text) {
    return Event.builder()
        .id(id)
        .author(agent)
        .content(
            Content.builder().role("model").parts(ImmutableList.of(Part.fromText(text))).build())
        .invocationId("invocationId")
        .build();
  }

  private static Event createBranchedAgentEvent(
      String agent, String id, String text, String branch) {
    return Event.builder()
        .id(id)
        .author(agent)
        .content(
            Content.builder().role("model").parts(ImmutableList.of(Part.fromText(text))).build())
        .invocationId("invocationId")
        .branch(branch)
        .build();
  }

  private static Event createFunctionCallEvent(String id, String toolName, String callId) {
    return createFunctionCallEvent(AGENT, id, toolName, callId);
  }

  private static Event createFunctionCallEvent(
      String agent, String id, String toolName, String callId) {
    return Event.builder()
        .id(id)
        .author(agent)
        .content(
            Content.builder()
                .role("model")
                .parts(
                    ImmutableList.of(
                        Part.builder()
                            .functionCall(FunctionCall.builder().name(toolName).id(callId).build())
                            .build()))
                .build())
        .invocationId("invocationId")
        .build();
  }

  /** Returns {@code event} as a workflow node emits it, carrying the node's path. */
  private static Event nodeEvent(Event event) {
    return event.toBuilder().nodeInfo(NodeInfo.builder().path("wf@1/ask@1").build()).build();
  }

  private static Event createAgentEventWithTextAndFunctionCall(
      String agent,
      String id,
      String text,
      String toolName,
      String callId,
      Map<String, Object> args) {
    return Event.builder()
        .id(id)
        .author(agent)
        .content(
            Content.builder()
                .role("model")
                .parts(
                    ImmutableList.of(
                        Part.fromText(text),
                        Part.builder()
                            .functionCall(
                                FunctionCall.builder().name(toolName).id(callId).args(args).build())
                            .build()))
                .build())
        .invocationId("invocationId")
        .build();
  }

  private static Event createParallelFunctionCallEvent(String id, String... toolNamesAndCallIds) {
    ImmutableList.Builder<Part> parts = ImmutableList.builder();
    for (int i = 0; i < toolNamesAndCallIds.length; i += 2) {
      parts.add(
          Part.builder()
              .functionCall(
                  FunctionCall.builder()
                      .name(toolNamesAndCallIds[i])
                      .id(toolNamesAndCallIds[i + 1])
                      .build())
              .build());
    }
    return Event.builder()
        .id(id)
        .author(AGENT)
        .content(Content.builder().role("model").parts(parts.build()).build())
        .invocationId("invocationId")
        .build();
  }

  private static Event createFunctionResponseEvent(String id, FunctionResponse... responses) {
    return Event.builder()
        .id(id)
        .author(AGENT)
        .invocationId("invocationId")
        .content(
            Content.fromParts(
                Stream.of(responses)
                    .map(response -> Part.builder().functionResponse(response).build())
                    .toArray(Part[]::new)))
        .build();
  }

  private static Event createFunctionResponseEvent(String id, String toolName, String callId) {
    return createFunctionResponseEvent(id, toolName, callId, ImmutableMap.of("result", "ok"));
  }

  private static Event createFunctionResponseEvent(
      String id, String toolName, String callId, Map<String, Object> response) {
    return Event.builder()
        .id(id)
        .author(AGENT)
        .invocationId("invocationId")
        .content(
            Content.fromParts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .name(toolName)
                            .id(callId)
                            .response(response)
                            .build())
                    .build()))
        .build();
  }

  private static Event createFunctionResponseEvent(
      String agent, String id, String toolName, String callId, Map<String, Object> response) {
    return Event.builder()
        .id(id)
        .author(agent)
        .invocationId("invocationId")
        .content(
            Content.fromParts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .name(toolName)
                            .id(callId)
                            .response(response)
                            .build())
                    .build()))
        .build();
  }

  private static Event createFunctionCallAndResponseEvent(
      String id, String toolName, String callId, Map<String, Object> response, String author) {
    return Event.builder()
        .id(id)
        .author(author)
        .invocationId("invocationId")
        .content(
            Content.fromParts(
                Part.builder()
                    .functionCall(FunctionCall.builder().name(toolName).id(callId).build())
                    .build(),
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .name(toolName)
                            .id(callId)
                            .response(response)
                            .build())
                    .build()))
        .build();
  }

  private List<Content> runContentsProcessor(List<Event> events) {
    return runContentsProcessorWithIncludeContents(events, LlmAgent.IncludeContents.DEFAULT);
  }

  private List<Content> runContentsProcessorWithIncludeContents(
      List<Event> events, LlmAgent.IncludeContents includeContents) {
    return runContentsProcessorWithIncludeContents(events, includeContents, AGENT);
  }

  private List<Content> runContentsProcessorWithIncludeContents(
      List<Event> events, LlmAgent.IncludeContents includeContents, String agentName) {
    LlmAgent agent = LlmAgent.builder().name(agentName).includeContents(includeContents).build();
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    session.addEvents(events);
    InvocationContext context =
        InvocationContext.builder()
            .invocationId("test-invocation")
            .agent(agent)
            .session(session)
            .sessionService(sessionService)
            .build();

    LlmRequest initialRequest = LlmRequest.builder().build();
    RequestProcessor.RequestProcessingResult result =
        contentsProcessor.processRequest(context, initialRequest).blockingGet();
    return result.updatedRequest().contents();
  }

  private List<Content> runContentsProcessorWithMode(List<Event> events) {
    return runContentsProcessorWithMode(
        events, LlmAgent.IncludeContents.DEFAULT, /* isolationScope= */ null);
  }

  /** Runs the processor for a chat agent, the mode a workflow node would give it. */
  private List<Content> runContentsProcessorWithMode(
      List<Event> events,
      LlmAgent.IncludeContents includeContents,
      @Nullable String isolationScope) {
    LlmAgent agent = LlmAgent.builder().name(AGENT).includeContents(includeContents).build();
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    session.addEvents(events);
    InvocationContext context =
        Mockito.spy(
            InvocationContext.builder()
                .invocationId("test-invocation")
                .agent(agent)
                .session(session)
                .sessionService(sessionService)
                .build());
    Mockito.doReturn(Optional.of(AgentMode.CHAT)).when(context).agentMode(agent);
    Mockito.doReturn(Optional.ofNullable(isolationScope)).when(context).isolationScope();

    return contentsProcessor
        .processRequest(context, LlmRequest.builder().build())
        .blockingGet()
        .updatedRequest()
        .contents();
  }

  private List<Content> runContentsProcessorGrouped(List<Event> events) {
    LlmAgent agent =
        LlmAgent.builder().name(AGENT).includeContents(LlmAgent.IncludeContents.DEFAULT).build();
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    session.addEvents(events);
    InvocationContext context =
        InvocationContext.builder()
            .invocationId("test-invocation")
            .agent(agent)
            .session(session)
            .sessionService(sessionService)
            .runConfig(RunConfig.builder().groupFunctionResponsesInHistory(true).build())
            .build();

    LlmRequest initialRequest = LlmRequest.builder().build();
    RequestProcessor.RequestProcessingResult result =
        contentsProcessor.processRequest(context, initialRequest).blockingGet();
    return result.updatedRequest().contents();
  }

  private List<Content> runContentsProcessorOnBranch(
      List<Event> events, String agentName, @Nullable String invocationBranch) {
    return runContentsProcessorOnBranch(
        events, agentName, invocationBranch, LlmAgent.IncludeContents.DEFAULT);
  }

  private List<Content> runContentsProcessorOnBranch(
      List<Event> events,
      String agentName,
      @Nullable String invocationBranch,
      LlmAgent.IncludeContents includeContents) {
    LlmAgent agent = LlmAgent.builder().name(agentName).includeContents(includeContents).build();
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    session.addEvents(events);
    InvocationContext context =
        InvocationContext.builder()
            .invocationId("test-invocation")
            .agent(agent)
            .session(session)
            .sessionService(sessionService)
            .branch(invocationBranch)
            .build();

    LlmRequest initialRequest = LlmRequest.builder().build();
    RequestProcessor.RequestProcessingResult result =
        contentsProcessor.processRequest(context, initialRequest).blockingGet();
    return result.updatedRequest().contents();
  }

  private List<Content> runContentsProcessorWithModel(
      List<Event> events, String modelName, RunConfig runConfig) {
    LlmAgent agent =
        Mockito.spy(
            LlmAgent.builder()
                .name(AGENT)
                .includeContents(LlmAgent.IncludeContents.DEFAULT)
                .build());
    Mockito.doReturn(Model.builder().modelName(modelName).build()).when(agent).resolvedModel();
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    session.addEvents(events);
    InvocationContext context =
        InvocationContext.builder()
            .invocationId("test-invocation")
            .agent(agent)
            .session(session)
            .sessionService(sessionService)
            .runConfig(runConfig)
            .build();

    LlmRequest initialRequest = LlmRequest.builder().build();
    RequestProcessor.RequestProcessingResult result =
        contentsProcessor.processRequest(context, initialRequest).blockingGet();
    return result.updatedRequest().contents();
  }

  private static ImmutableList<Content> eventsToContents(List<Event> events) {
    return events.stream()
        .map(Event::content)
        .filter(Objects::nonNull)
        .map(Optional::get)
        .collect(toImmutableList());
  }

  private Event createCompactedEvent(long startTimestamp, long endTimestamp, String content) {
    return Event.builder()
        .actions(
            EventActions.builder()
                .compaction(
                    EventCompaction.builder()
                        .startTimestamp(startTimestamp)
                        .endTimestamp(endTimestamp)
                        .compactedContent(
                            Content.builder()
                                .role("model")
                                .parts(Part.builder().text(content).build())
                                .build())
                        .build())
                .build())
        .build();
  }

  /** A chunk of the user's speech, stored under the listening agent's name as a live run does. */
  private static Event heard(String text) {
    return heard(AGENT, text);
  }

  private static Event heard(String author, String text) {
    return Event.builder().author(author).inputTranscription(transcription(text)).build();
  }

  /** A chunk of an agent's speech. */
  private static Event spoken(String text) {
    return spoken(AGENT, text);
  }

  private static Event spoken(String author, String text) {
    return Event.builder().author(author).outputTranscription(transcription(text)).build();
  }

  private static Transcription transcription(String text) {
    return Transcription.builder().text(text).build();
  }

  /** Each content as "role: text", joining the text of its parts. */
  private static ImmutableList<String> turns(List<Content> contents) {
    return contents.stream()
        .map(
            content ->
                content.role().orElse("")
                    + ": "
                    + content.parts().orElse(ImmutableList.of()).stream()
                        .map(part -> part.text().orElse(""))
                        .collect(joining(" | ")))
        .collect(toImmutableList());
  }
}
