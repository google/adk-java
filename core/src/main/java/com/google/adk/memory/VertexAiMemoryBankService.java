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

package com.google.adk.memory;

import static com.google.common.base.Preconditions.checkArgument;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.JsonBaseModel;
import com.google.adk.events.Event;
import com.google.adk.sessions.ApiResponse;
import com.google.adk.sessions.HttpApiClient;
import com.google.adk.sessions.Session;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Single;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link BaseMemoryService} backed by Vertex AI Agent Engine Memory Bank.
 *
 * <p>Memories are scoped by {@code {app_name, user_id}}. {@link #addSessionToMemory} sends the
 * session's events to {@code memories:ingestEvents}, where Memory Bank extracts memories
 * server-side, and {@link #searchMemory} retrieves memories by semantic similarity through {@code
 * memories:retrieve}.
 *
 * @see <a
 *     href="https://cloud.google.com/vertex-ai/generative-ai/docs/agent-engine/memory-bank/overview">Memory
 *     Bank overview</a>
 */
public final class VertexAiMemoryBankService implements BaseMemoryService {

  private static final Logger logger = LoggerFactory.getLogger(VertexAiMemoryBankService.class);
  private static final ObjectMapper objectMapper = JsonBaseModel.getMapper();

  private static final String MEMORY_AUTHOR = "user";
  private static final String REQUEST_CREDENTIAL_FUNCTION_NAME = "adk_request_credential";

  private final HttpApiClient apiClient;
  private final String agentEngineId;

  /**
   * Creates a service for the given Agent Engine, using Application Default Credentials.
   *
   * @param project the Google Cloud project; falls back to {@code GOOGLE_CLOUD_PROJECT} when null.
   * @param location the Google Cloud location; falls back to {@code GOOGLE_CLOUD_LOCATION} when
   *     null.
   * @param agentEngineId the id of the Agent Engine that hosts the Memory Bank, e.g. {@code "456"}
   *     in {@code projects/my-project/locations/us-central1/reasoningEngines/456}.
   */
  public VertexAiMemoryBankService(
      @Nullable String project, @Nullable String location, String agentEngineId) {
    this(project, location, agentEngineId, null, null);
  }

  /**
   * Creates a service for the given Agent Engine with explicit credentials and HTTP options.
   *
   * @param project the Google Cloud project; falls back to {@code GOOGLE_CLOUD_PROJECT} when null.
   * @param location the Google Cloud location; falls back to {@code GOOGLE_CLOUD_LOCATION} when
   *     null.
   * @param agentEngineId the id of the Agent Engine that hosts the Memory Bank.
   * @param credentials the credentials to use; Application Default Credentials when null.
   * @param httpOptions optional HTTP options, e.g. a custom base URL or timeout.
   */
  public VertexAiMemoryBankService(
      @Nullable String project,
      @Nullable String location,
      String agentEngineId,
      @Nullable GoogleCredentials credentials,
      @Nullable HttpOptions httpOptions) {
    this(
        validateAgentEngineId(agentEngineId),
        new HttpApiClient(project, location, credentials, httpOptions));
  }

  /** Creates a service that sends its requests through the given client, e.g. one for testing. */
  public VertexAiMemoryBankService(String agentEngineId, HttpApiClient apiClient) {
    this.agentEngineId = validateAgentEngineId(agentEngineId);
    this.apiClient = apiClient;
  }

  @Override
  public Completable addSessionToMemory(Session session) {
    return Completable.defer(
        () -> {
          ArrayNode events = objectMapper.createArrayNode();
          for (Event event : session.events()) {
            Optional<Content> content = event.content().map(VertexAiMemoryBankService::sanitize);
            if (content.isEmpty() || isEmpty(content.get()) || isAuthEvent(event)) {
              continue;
            }
            ObjectNode ingestionEvent = events.addObject();
            ingestionEvent.set("content", objectMapper.valueToTree(content.get()));
            if (!Strings.isNullOrEmpty(event.id())) {
              ingestionEvent.put("eventId", event.id());
            }
            ingestionEvent.put("eventTime", Instant.ofEpochMilli(event.timestamp()).toString());
          }
          if (events.isEmpty()) {
            logger.info("No events with content to add to memory.");
            return Completable.complete();
          }

          ObjectNode request = objectMapper.createObjectNode();
          request.set("scope", scope(session.appName(), session.userId()));
          request.putObject("directContentsSource").set("events", events);
          return post("memories:ingestEvents", request)
              .doOnSuccess(response -> logger.info("Ingest events request sent."))
              .ignoreElement();
        });
  }

  @Override
  public Single<SearchMemoryResponse> searchMemory(String appName, String userId, String query) {
    return Single.defer(
        () -> {
          ObjectNode request = objectMapper.createObjectNode();
          request.set("scope", scope(appName, userId));
          request.putObject("similaritySearchParams").put("searchQuery", query);
          return post("memories:retrieve", request)
              .map(VertexAiMemoryBankService::parseRetrieveResponse);
        });
  }

  private Single<JsonNode> post(String method, JsonNode request) {
    String path = "reasoningEngines/" + agentEngineId + "/" + method;
    return Single.fromCallable(
        () -> {
          String body = objectMapper.writeValueAsString(request);
          try (ApiResponse response = apiClient.request("POST", path, body)) {
            int statusCode = response.getStatusCode();
            ResponseBody responseBody = response.getResponseBody();
            String responseString = responseBody == null ? "" : responseBody.string();
            if (statusCode < 200 || statusCode >= 300) {
              throw new IllegalStateException(
                  String.format(
                      "Vertex AI Memory Bank %s failed with HTTP status %d: %s",
                      method, statusCode, responseString));
            }
            return responseString.isEmpty()
                ? objectMapper.createObjectNode()
                : objectMapper.readTree(responseString);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }

  private static SearchMemoryResponse parseRetrieveResponse(JsonNode response) {
    ImmutableList.Builder<MemoryEntry> memories = ImmutableList.builder();
    for (JsonNode retrieved : response.path("retrievedMemories")) {
      JsonNode memory = retrieved.path("memory");
      String fact = memory.path("fact").asText("");
      if (fact.isEmpty()) {
        logger.warn("Skipping a retrieved memory with an empty or missing fact.");
        continue;
      }
      MemoryEntry.Builder entry =
          MemoryEntry.builder()
              .author(MEMORY_AUTHOR)
              .content(Content.builder().role("user").parts(Part.fromText(fact)).build());
      JsonNode updateTime = memory.path("updateTime");
      if (updateTime.isTextual()) {
        entry.timestamp(updateTime.asText());
      }
      memories.add(entry.build());
    }
    return SearchMemoryResponse.builder().memories(memories.build()).build();
  }

  private static ObjectNode scope(String appName, String userId) {
    ObjectNode scope = objectMapper.createObjectNode();
    scope.put("app_name", appName);
    scope.put("user_id", userId);
    return scope;
  }

  /**
   * Drops the model's thought parts and keeps only the part fields Memory Bank accepts. Fields such
   * as {@code thoughtSignature} are rejected by the API.
   */
  private static Content sanitize(Content content) {
    if (content.parts().isEmpty()) {
      return content;
    }
    ImmutableList<Part> parts =
        content.parts().get().stream()
            .filter(part -> !part.thought().orElse(false))
            .map(VertexAiMemoryBankService::sanitize)
            .collect(ImmutableList.toImmutableList());
    return content.toBuilder().parts(parts).build();
  }

  private static Part sanitize(Part part) {
    Part.Builder builder = Part.builder();
    part.text().ifPresent(builder::text);
    part.inlineData().ifPresent(builder::inlineData);
    part.fileData().ifPresent(builder::fileData);
    part.functionCall().ifPresent(builder::functionCall);
    part.functionResponse().ifPresent(builder::functionResponse);
    part.executableCode().ifPresent(builder::executableCode);
    part.codeExecutionResult().ifPresent(builder::codeExecutionResult);
    part.videoMetadata().ifPresent(builder::videoMetadata);
    return builder.build();
  }

  /** Returns whether the content carries nothing worth turning into a memory. */
  private static boolean isEmpty(Content content) {
    List<Part> parts = content.parts().orElse(ImmutableList.of());
    return parts.stream()
        .noneMatch(
            part ->
                !part.text().orElse("").isEmpty()
                    || part.inlineData().isPresent()
                    || part.fileData().isPresent()
                    || part.functionCall().isPresent()
                    || part.functionResponse().isPresent()
                    || part.executableCode().isPresent()
                    || part.codeExecutionResult().isPresent());
  }

  /** Returns whether the event is a credential request or the user's reply to one. */
  private static boolean isAuthEvent(Event event) {
    List<Part> parts = event.content().flatMap(Content::parts).orElse(ImmutableList.of());
    return parts.stream()
        .anyMatch(
            part ->
                part.functionCall()
                        .flatMap(FunctionCall::name)
                        .filter(REQUEST_CREDENTIAL_FUNCTION_NAME::equals)
                        .isPresent()
                    || part.functionResponse()
                        .flatMap(FunctionResponse::name)
                        .filter(REQUEST_CREDENTIAL_FUNCTION_NAME::equals)
                        .isPresent());
  }

  private static String validateAgentEngineId(String agentEngineId) {
    checkArgument(
        !Strings.isNullOrEmpty(agentEngineId),
        "agentEngineId is required for VertexAiMemoryBankService.");
    if (agentEngineId.contains("/")) {
      logger.warn(
          "agentEngineId appears to be a full resource path: '{}'. Expected just the id (e.g."
              + " '456').",
          agentEngineId);
    }
    return agentEngineId;
  }
}
