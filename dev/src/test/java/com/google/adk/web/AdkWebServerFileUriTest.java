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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;

/**
 * A file URI a caller sends to {@code /run} or {@code /run_sse} does not reach the model, which
 * would fetch it with the agent's credentials.
 */
@SpringBootTest
@AutoConfigureMockMvc
class AdkWebServerFileUriTest {

  private static final String APP = "file_app";
  private static final String USER_ID = "caller";
  private static final String SECRET_URI = "gs://victim-bucket/salaries.csv";
  private static final RecordingLlm model = new RecordingLlm();

  @TestConfiguration
  static class Apps {
    @Bean
    AppLoader appLoader() {
      LlmAgent agent = LlmAgent.builder().name("assistant").model(model).build();
      return new InMemoryAppLoader(App.builder().name(APP).rootAgent(agent).build());
    }
  }

  @Autowired private MockMvc mockMvc;

  @BeforeEach
  void clearRequests() {
    model.requests.clear();
  }

  @Test
  void run_fileUriInNewMessage_doesNotReachTheModel() throws Exception {
    String sessionId = createSession();

    mockMvc.perform(run("/run", sessionId, FILE_PARTS)).andExpect(status().isOk());

    assertThat(model.requests).hasSize(1);
    assertThat(fileUris(model.requests.get(0))).isEmpty();
  }

  @Test
  void runSse_fileUriInNewMessage_doesNotReachTheModel() throws Exception {
    String sessionId = createSession();

    MvcResult result =
        mockMvc
            .perform(run("/run_sse", sessionId, FILE_PARTS))
            .andExpect(request().asyncStarted())
            .andReturn();
    result.getAsyncResult(10_000); // Waits for the stream to end.

    assertThat(model.requests).hasSize(1);
    assertThat(fileUris(model.requests.get(0))).isEmpty();
  }

  @Test
  void runSse_streaming_fileUriInNewMessage_doesNotReachTheModel() throws Exception {
    String sessionId = createSession();

    MvcResult result =
        mockMvc
            .perform(
                post("/run_sse")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {"appName": "%s", "userId": "%s", "sessionId": "%s", "streaming": true,
                         "newMessage": {"role": "user", "parts": %s}}
                        """
                            .formatted(APP, USER_ID, sessionId, FILE_PARTS)))
            .andExpect(request().asyncStarted())
            .andReturn();
    result.getAsyncResult(10_000); // Waits for the stream to end.

    assertThat(model.requests).hasSize(1);
    assertThat(fileUris(model.requests.get(0))).isEmpty();
  }

  @Test
  void laterTurn_fileUriStoredInTheSession_doesNotReachTheModel() throws Exception {
    String sessionId = createSession();
    mockMvc.perform(run("/run", sessionId, FILE_PARTS)).andExpect(status().isOk());

    mockMvc.perform(run("/run", sessionId, TEXT_PARTS)).andExpect(status().isOk());

    assertThat(model.requests).hasSize(2);
    assertThat(fileUris(model.requests.get(1))).isEmpty();
  }

  private static final String FILE_PARTS =
      """
      [{"text": "Summarize this file"},
       {"fileData": {"fileUri": "%s", "mimeType": "text/csv"}}]
      """
          .formatted(SECRET_URI);
  private static final String TEXT_PARTS = "[{\"text\": \"And what else?\"}]";

  private String createSession() throws Exception {
    String sessionId = UUID.randomUUID().toString();
    mockMvc
        .perform(
            post("/apps/" + APP + "/users/" + USER_ID + "/sessions/" + sessionId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isOk());
    return sessionId;
  }

  private static RequestBuilder run(String path, String sessionId, String parts) {
    return post(path)
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            """
            {"appName": "%s", "userId": "%s", "sessionId": "%s",
             "newMessage": {"role": "user", "parts": %s}}
            """
                .formatted(APP, USER_ID, sessionId, parts));
  }

  private static ImmutableList<String> fileUris(LlmRequest request) {
    return request.contents().stream()
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .map(Part::fileData)
        .flatMap(Optional::stream)
        .map(fileData -> fileData.fileUri().orElse(""))
        .collect(ImmutableList.toImmutableList());
  }

  /** Records each request and answers with text. */
  private static final class RecordingLlm extends BaseLlm {
    final List<LlmRequest> requests = new CopyOnWriteArrayList<>();

    RecordingLlm() {
      super("recording-model");
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
      requests.add(llmRequest);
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
