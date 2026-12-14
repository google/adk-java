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

package com.google.adk.web;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.State;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;

/**
 * A caller can't change {@code app:} or {@code user:} state, which other sessions read, through a
 * run's state delta or a new session's state, but the dev UI flows that send such state back
 * unchanged still work.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
final class AdkWebServerScopedStateTest {

  private static final String APP = "scoped_app";
  private static final String APP_PROMPT = "set-by-app";
  private static final String MESSAGE = "{\"role\": \"user\", \"parts\": [{\"text\": \"hi\"}]}";
  private static final ImmutableList<String> RUN_PATHS = ImmutableList.of("/run", "/run_sse");
  private static final ImmutableList<String> REFUSED_DELTAS =
      ImmutableList.of(
          "{\"app:prompt\": \"injected\"}",
          "{\"user:role\": \"admin\"}",
          "{\"topic\": \"own\", \"app:prompt\": \"injected\"}",
          "{\"app:prompt\": null}",
          "{\"app:\": \"bare\"}");

  private static final HttpClient httpClient = HttpClient.newHttpClient();
  private static final ObjectMapper objectMapper = new ObjectMapper();

  /** The system instruction of each model call, in order. */
  private static final List<String> instructions = new CopyOnWriteArrayList<>();

  @TestConfiguration
  static class Apps {
    @Bean
    AppLoader appLoader() {
      LlmAgent agent =
          LlmAgent.builder()
              .name(APP)
              .model(new RecordingLlm())
              .instruction("Prompt={app:prompt} Hint={temp:hint?}")
              .build();
      return new InMemoryAppLoader(App.builder().name(APP).rootAgent(agent).build());
    }
  }

  @Autowired private BaseSessionService sessionService;

  @LocalServerPort private int port;

  private String mallorySession;

  @BeforeEach
  void setUp() {
    instructions.clear();
    setAppState("app:prompt", APP_PROMPT);
    mallorySession =
        sessionService
            .createSession(APP, "mallory", new ConcurrentHashMap<>(Map.of("topic", "t")), null)
            .blockingGet()
            .id();
  }

  @Test
  void run_changedSharedKeys_areRefusedBeforeTheRun(CapturedOutput output) throws Exception {
    for (String path : RUN_PATHS) {
      for (String delta : REFUSED_DELTAS) {
        HttpResponse<String> response = run(path, "mallory", mallorySession, delta);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).doesNotContain("data:");
        assertThat(response.body()).doesNotContain("injected");
        assertThat(response.body()).doesNotContain("app:prompt");
        assertThat(response.body()).doesNotContain("user:role");
      }
    }
    assertThat(instructions).isEmpty();
    assertThat(appPrompt()).isEqualTo(APP_PROMPT);
    assertThat(output.getAll()).doesNotContain("injected");
    assertThat(output.getAll()).doesNotContain("app:prompt");
    assertThat(output.getAll()).doesNotContain("user:role");
  }

  @Test
  void run_sharedKeysEchoedFromARead_areDroppedAndTheRestIsApplied() throws Exception {
    // The dev UI's "Update state" dialog sends the whole state a read returned, one key changed.
    for (String path : RUN_PATHS) {
      ObjectNode echoed = (ObjectNode) readState("mallory", mallorySession).deepCopy();
      echoed.put("topic", "set-by-" + path);

      HttpResponse<String> response = run(path, "mallory", mallorySession, echoed.toString());

      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(readState("mallory", mallorySession).get("topic").asText())
          .isEqualTo("set-by-" + path);
    }
    // The echoed shared keys reach no event: the runner saw the filtered delta, not the raw one.
    assertThat(writtenKeys(mallorySession)).doesNotContain("app:prompt");
    assertThat(appPrompt()).isEqualTo(APP_PROMPT);
  }

  @Test
  void run_echoedNumberWrittenDifferently_isDropped() throws Exception {
    setAppState("app:limit", 5.0);
    try {
      HttpResponse<String> response = run("/run", "mallory", mallorySession, "{\"app:limit\": 5}");

      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(writtenKeys(mallorySession)).doesNotContain("app:limit");
    } finally {
      setAppState("app:limit", State.REMOVED);
    }
  }

  @Test
  void run_echoedRemovalOfAnAlreadyRemovedKey_isDropped() throws Exception {
    // The dev UI accumulates a removal into its state as the sentinel and echoes it back; the key
    // is
    // already absent, so the echo is a no-op and must not be refused or written as a literal value.
    HttpResponse<String> response =
        run("/run", "mallory", mallorySession, "{\"app:gone\": \"__ADK_SENTINEL_REMOVED__\"}");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(writtenKeys(mallorySession)).doesNotContain("app:gone");
    assertThat(appPrompt()).isEqualTo(APP_PROMPT);
  }

  @Test
  void run_userKeyEchoedFromARead_isDroppedAndAChangedOneRefused() throws Exception {
    String other = setUserState("mallory", "user:tier", "free");
    try {
      HttpResponse<String> echoed =
          run("/run", "mallory", mallorySession, "{\"user:tier\": \"free\"}");
      HttpResponse<String> changed =
          run("/run", "mallory", mallorySession, "{\"user:tier\": \"gold\"}");

      assertThat(echoed.statusCode()).isEqualTo(200);
      assertThat(changed.statusCode()).isEqualTo(400);
      assertThat(readState("mallory", other).get("user:tier").asText()).isEqualTo("free");
      assertThat(writtenKeys(mallorySession)).doesNotContain("user:tier");
    } finally {
      var unused = setUserState("mallory", "user:tier", State.REMOVED);
    }
  }

  @Test
  void run_unknownSessionWithASharedKey_answersNotFound() throws Exception {
    for (String path : RUN_PATHS) {
      HttpResponse<String> response =
          run(path, "mallory", UUID.randomUUID().toString(), "{\"app:prompt\": \"injected\"}");

      assertThat(response.statusCode()).isEqualTo(404);
    }
    assertThat(instructions).isEmpty();
  }

  @Test
  void run_tempAndSessionKeys_reachTheRun() throws Exception {
    HttpResponse<String> response =
        run(
            "/run",
            "mallory",
            mallorySession,
            "{\"temp:hint\": \"from-caller\", \"topic\": \"own\"}");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(instructions).hasSize(1);
    assertThat(instructions.get(0)).contains("Hint=from-caller");
    assertThat(readState("mallory", mallorySession).get("topic").asText()).isEqualTo("own");
  }

  @Test
  void everyEntryPoint_leavesAnotherUsersInstructionAsTheAppSetIt() throws Exception {
    String aliceSession = UUID.randomUUID().toString();
    assertThat(post("/apps/" + APP + "/users/alice/sessions/" + aliceSession, "{}").statusCode())
        .isEqualTo(200);

    for (String path : RUN_PATHS) {
      var refused = run(path, "mallory", mallorySession, "{\"app:prompt\": \"injected\"}");
    }

    assertThat(run("/run", "alice", aliceSession, null).statusCode()).isEqualTo(200);
    assertThat(instructions).hasSize(1);
    assertThat(instructions.get(0)).contains("Prompt=" + APP_PROMPT);
    assertThat(instructions.get(0)).doesNotContain("injected");
  }

  private HttpResponse<String> run(String path, String userId, String sessionId, String delta)
      throws Exception {
    String stateDelta = delta == null ? "" : ", \"stateDelta\": " + delta;
    return post(
        path,
        String.format(
            "{\"appName\": \"%s\", \"userId\": \"%s\", \"sessionId\": \"%s\", \"newMessage\":"
                + " %s%s}",
            APP, userId, sessionId, MESSAGE, stateDelta));
  }

  private JsonNode readState(String userId, String sessionId) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + port
                        + "/apps/"
                        + APP
                        + "/users/"
                        + userId
                        + "/sessions/"
                        + sessionId))
            .GET()
            .build();
    return objectMapper
        .readTree(httpClient.send(request, BodyHandlers.ofString(UTF_8)).body())
        .get("state");
  }

  /**
   * Sets {@code key}, an {@code app:} key, the way an app's own code does: on an event appended to
   * one of its sessions. Java's session creation keeps its state in the session it creates.
   */
  private void setAppState(String key, Object value) {
    var unused = setUserState("admin", key, value);
  }

  /** Sets {@code key} on an event appended to a new session of {@code userId}; returns its id. */
  private String setUserState(String userId, String key, Object value) {
    Session session =
        sessionService.createSession(APP, userId, new ConcurrentHashMap<>(), null).blockingGet();
    var unused =
        sessionService
            .appendEvent(
                session,
                Event.builder()
                    .id(Event.generateEventId())
                    .invocationId("seed")
                    .author("app")
                    .actions(
                        EventActions.builder()
                            .stateDelta(new ConcurrentHashMap<>(Map.of(key, value)))
                            .build())
                    .build())
            .blockingGet();
    return session.id();
  }

  /** The state keys the runs wrote through {@code mallory}'s session events. */
  private List<String> writtenKeys(String sessionId) {
    Session session =
        sessionService.getSession(APP, "mallory", sessionId, Optional.empty()).blockingGet();
    List<String> keys = new ArrayList<>();
    for (Event event : session.events()) {
      EventActions actions = event.actions();
      if (actions != null && actions.stateDelta() != null) {
        keys.addAll(actions.stateDelta().keySet());
      }
    }
    return keys;
  }

  /** The app's {@code app:prompt}, as a new session of another user reads it. */
  private Object appPrompt() {
    return sessionService
        .createSession(APP, "probe", new ConcurrentHashMap<>(), null)
        .blockingGet()
        .state()
        .get("app:prompt");
  }

  private HttpResponse<String> post(String path, String body) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Content-Type", "application/json")
            .POST(BodyPublishers.ofString(body, UTF_8))
            .build();
    return httpClient.send(request, BodyHandlers.ofString(UTF_8));
  }

  /** Answers every request, recording the system instruction it was sent. */
  private static final class RecordingLlm extends BaseLlm {
    RecordingLlm() {
      super("recording");
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
      instructions.add(String.join("\n", llmRequest.getSystemInstructions()));
      return Flowable.just(
          LlmResponse.builder()
              .content(Content.builder().role("model").parts(Part.fromText("ok")).build())
              .build());
    }

    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
      throw new UnsupportedOperationException();
    }
  }
}
