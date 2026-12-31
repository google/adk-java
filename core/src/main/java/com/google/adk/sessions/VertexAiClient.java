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

package com.google.adk.sessions;

import static java.util.concurrent.TimeUnit.SECONDS;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.common.base.Splitter;
import com.google.common.collect.Iterables;
import com.google.common.net.UrlEscapers;
import com.google.genai.types.HttpOptions;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Client for interacting with the Vertex AI Session API. */
final class VertexAiClient {
  private static final int MAX_RETRY_ATTEMPTS = 5;
  private static final ObjectMapper objectMapper = JsonBaseModel.getMapper();
  private static final Logger logger = LoggerFactory.getLogger(VertexAiClient.class);

  private final HttpApiClient apiClient;

  VertexAiClient(String project, String location, HttpApiClient apiClient) {
    this.apiClient = apiClient;
  }

  VertexAiClient() {
    this.apiClient = new HttpApiClient((String) null, null, null, null);
  }

  VertexAiClient(
      String project,
      String location,
      @Nullable GoogleCredentials credentials,
      @Nullable HttpOptions httpOptions) {
    this.apiClient = new HttpApiClient(project, location, credentials, httpOptions);
  }

  /**
   * Creates a session, optionally under a caller-chosen {@code sessionId}. The backend mints an id
   * when none is supplied.
   */
  Maybe<JsonNode> createSession(
      String reasoningEngineId,
      String userId,
      @Nullable Map<String, Object> state,
      @Nullable String sessionId) {
    Map<String, Object> sessionJsonMap = new HashMap<>();
    sessionJsonMap.put("userId", userId);
    if (state != null) {
      sessionJsonMap.put("sessionState", state);
    }
    String createPath =
        "reasoningEngines/"
            + reasoningEngineId
            + "/sessions"
            + (sessionId == null
                ? ""
                : "?sessionId=" + UrlEscapers.urlFormParameterEscaper().escape(sessionId));

    return Single.fromCallable(() -> objectMapper.writeValueAsString(sessionJsonMap))
        .flatMap(sessionJson -> performApiRequest("POST", createPath, sessionJson))
        .flatMapMaybe(
            apiResponse -> {
              logger.debug("Create Session response {}", apiResponse.getResponseBody());
              return getJsonResponse(apiResponse);
            })
        .flatMap(
            jsonResponse -> {
              String sessionName = jsonResponse.get("name").asText();
              List<String> parts = Splitter.on('/').splitToList(sessionName);
              // The backend is authoritative and mints its own id when none was supplied.
              String sessId = parts.get(parts.size() - 3);
              String operationId = Iterables.getLast(parts);

              return pollOperation(operationId, 0).andThen(getSession(reasoningEngineId, sessId));
            });
  }

  /**
   * Polls the status of a long-running operation.
   *
   * @param operationId The ID of the operation to poll.
   * @param attempt The current retry attempt number (starting from 0).
   * @return A Completable that completes when the operation is done, or errors with
   *     TimeoutException if max retries are exceeded.
   */
  private Completable pollOperation(String operationId, int attempt) {
    if (attempt >= MAX_RETRY_ATTEMPTS) {
      return Completable.error(
          new TimeoutException("Operation " + operationId + " did not complete in time."));
    }
    return performApiRequest("GET", "operations/" + operationId, "")
        .flatMapMaybe(VertexAiClient::getJsonResponse)
        .flatMapCompletable(
            lroJsonResponse -> {
              if (lroJsonResponse != null && lroJsonResponse.path("done").asBoolean(false)) {
                return Completable.complete(); // Operation is done
              } else {
                // Not done, retry after a delay
                return Completable.timer(1, SECONDS)
                    .andThen(pollOperation(operationId, attempt + 1));
              }
            });
  }

  Maybe<JsonNode> listSessions(String reasoningEngineId, String userId) {
    // Send the user id as a quoted AIP-160 literal so its contents cannot alter
    // the filter, then URL-escape the whole filter for transport.
    String filter = "user_id=" + quoteFilterLiteral(userId);
    return performApiRequest(
            "GET",
            "reasoningEngines/"
                + reasoningEngineId
                + "/sessions?filter="
                + UrlEscapers.urlFormParameterEscaper().escape(filter),
            "")
        .flatMapMaybe(VertexAiClient::getJsonResponse);
  }

  /**
   * Wraps a value in an AIP-160 double-quoted string literal. Per https://google.aip.dev/160, only
   * backslashes and double quotes need escaping inside the quotes.
   */
  private static String quoteFilterLiteral(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  Maybe<JsonNode> listEvents(String reasoningEngineId, String sessionId, @Nullable String filter) {
    String path = "reasoningEngines/" + reasoningEngineId + "/sessions/" + sessionId + "/events";
    if (filter != null) {
      path += "?filter=" + UrlEscapers.urlFormParameterEscaper().escape(filter);
    }
    return performApiRequest("GET", path, "")
        .doOnSuccess(apiResponse -> logger.debug("List events response {}", apiResponse))
        .flatMapMaybe(VertexAiClient::getJsonResponse);
  }

  Maybe<JsonNode> getSession(String reasoningEngineId, String sessionId) {
    return performApiRequest(
            "GET", "reasoningEngines/" + reasoningEngineId + "/sessions/" + sessionId, "")
        .flatMapMaybe(apiResponse -> getJsonResponse(apiResponse));
  }

  Completable deleteSession(String reasoningEngineId, String sessionId) {
    return performApiRequest(
            "DELETE", "reasoningEngines/" + reasoningEngineId + "/sessions/" + sessionId, "")
        .doOnSuccess(ApiResponse::close)
        .ignoreElement();
  }

  Completable appendEvent(String reasoningEngineId, String sessionId, String eventJson) {
    return performApiRequest(
            "POST",
            "reasoningEngines/" + reasoningEngineId + "/sessions/" + sessionId + ":appendEvent",
            eventJson)
        .flatMapCompletable(
            response -> {
              try (response) {
                ResponseBody responseBody = response.getResponseBody();
                if (responseBody != null) {
                  String responseString = responseBody.string();
                  if (responseString.contains("com.google.genai.errors.ClientException")) {
                    logger.warn("Failed to append event: {}", eventJson);
                  }
                }
                return Completable.complete();
              } catch (IOException e) {
                return Completable.error(new UncheckedIOException(e));
              }
            });
  }

  /**
   * Performs an API request and returns a Single emitting the ApiResponse.
   *
   * <p>Note: The caller is responsible for closing the returned {@link ApiResponse}.
   */
  private Single<ApiResponse> performApiRequest(String method, String path, String body) {
    return Single.fromCallable(
        () -> {
          return apiClient.request(method, path, body);
        });
  }

  /**
   * Parses the JSON response body from the given API response.
   *
   * @throws UncheckedIOException if parsing fails.
   */
  @Nullable
  private static Maybe<JsonNode> getJsonResponse(ApiResponse apiResponse) {
    if (apiResponse == null) {
      return Maybe.empty();
    }
    try {
      int statusCode = apiResponse.getStatusCode();
      String responseString;
      try {
        ResponseBody responseBody = apiResponse.getResponseBody();
        responseString = responseBody == null ? "" : responseBody.string();
      } catch (IOException e) {
        return Maybe.error(new UncheckedIOException(e));
      }

      if (statusCode == 404) {
        return Maybe.empty();
      }
      if (statusCode < 200 || statusCode >= 300) {
        return Maybe.error(new VertexAiApiException(statusCode, responseString));
      }
      if (responseString.isEmpty()) {
        return Maybe.empty();
      }
      try {
        return Maybe.just(objectMapper.readTree(responseString));
      } catch (IOException e) {
        return Maybe.error(new UncheckedIOException(e));
      }
    } finally {
      apiResponse.close();
    }
  }
}
