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

package com.google.adk.examples;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.sessions.ApiResponse;
import com.google.adk.sessions.HttpApiClient;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.ClientException;
import com.google.genai.errors.ServerException;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.ResponseBody;
import org.jspecify.annotations.Nullable;

/** Provides few-shot examples from a Vertex AI Example Store, searched with the user's query. */
public final class VertexAiExampleStore implements BaseExampleProvider {

  private static final int TOP_K = 10;

  // Below this an example is more likely to mislead the model than help it.
  private static final double SIMILARITY_THRESHOLD = 0.5;

  private static final ObjectMapper objectMapper = JsonBaseModel.getMapper();

  // Keeps the name inside its URL segments; the location becomes part of the host name.
  private static final Pattern STORE_NAME =
      Pattern.compile(
          "(?:projects/([a-zA-Z0-9][a-zA-Z0-9.:_-]*)?/locations/([a-zA-Z0-9-]*)/)?"
              + "exampleStores/[a-zA-Z0-9][a-zA-Z0-9._-]*");

  private final String exampleStoreName;
  private final HttpApiClient apiClient;

  /**
   * Creates a store that searches with application-default credentials.
   *
   * @param exampleStoreName {@code projects/{project}/locations/{location}/exampleStores/{id}}, or
   *     {@code exampleStores/{id}} with the project and location in {@code GOOGLE_CLOUD_PROJECT}
   *     and {@code GOOGLE_CLOUD_LOCATION}
   * @throws IllegalArgumentException if the name has another form, or neither the name nor the
   *     environment gives the project and location
   */
  public VertexAiExampleStore(String exampleStoreName) {
    this(exampleStoreName, newApiClient(exampleStoreName, null));
  }

  VertexAiExampleStore(String exampleStoreName, HttpApiClient apiClient) {
    this.exampleStoreName = exampleStoreName;
    this.apiClient = apiClient;
  }

  // A qualified name names one endpoint, so it wins; the client reads the environment for the rest.
  static HttpApiClient newApiClient(
      String exampleStoreName, @Nullable GoogleCredentials credentials) {
    Matcher name = STORE_NAME.matcher(exampleStoreName);
    if (!name.matches()) {
      throw new IllegalArgumentException(
          "exampleStoreName must be projects/{project}/locations/{location}/exampleStores/{id} or"
              + " exampleStores/{id}");
    }
    return new HttpApiClient(name.group(1), Strings.emptyToNull(name.group(2)), credentials, null);
  }

  @Override
  public List<Example> getExamples(String query) {
    JsonNode response;
    try (ApiResponse apiResponse =
        apiClient.request("POST", exampleStoreName + ":searchExamples", searchRequest(query))) {
      response = parse(apiResponse);
    }
    ImmutableList.Builder<Example> examples = ImmutableList.builder();
    for (JsonNode result : response.path("results")) {
      JsonNode stored = result.path("example").path("storedContentsExample");
      if (!(result.path("similarityScore").asDouble(0) >= SIMILARITY_THRESHOLD)
          || !stored.isObject()) {
        continue;
      }
      ImmutableList.Builder<Content> output = ImmutableList.builder();
      for (JsonNode expected : stored.path("contentsExample").path("expectedContents")) {
        if (expected.path("content").isObject()) {
          output.add(Content.fromJson(expected.get("content").toString()));
        }
      }
      examples.add(
          Example.builder()
              .input(
                  Content.builder()
                      .role("user")
                      .parts(Part.fromText(stored.path("searchKey").asText("")))
                      .build())
              .output(output.build())
              .build());
    }
    return examples.build();
  }

  @SuppressWarnings("UnusedException") // Jackson's message can quote the input, so it is dropped.
  private static String searchRequest(String query) {
    ImmutableMap<String, Object> request =
        ImmutableMap.of(
            "storedContentsExampleParameters",
            ImmutableMap.of(
                "contentSearchKey",
                ImmutableMap.of(
                    "contents",
                    ImmutableList.of(
                        ImmutableMap.of(
                            "role",
                            "user",
                            "parts",
                            ImmutableList.of(ImmutableMap.of("text", query)))),
                    "searchKeyGenerationMethod",
                    ImmutableMap.of("lastEntry", ImmutableMap.of()))),
            "topK",
            TOP_K);
    try {
      return objectMapper.writeValueAsString(request);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Cannot write the example store request");
    }
  }

  private static JsonNode parse(ApiResponse apiResponse) {
    String body;
    try {
      ResponseBody responseBody = apiResponse.getResponseBody();
      body = responseBody == null ? "" : responseBody.string();
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot read the example store response", e);
    }
    JsonNode json;
    try {
      json = body.isEmpty() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
    } catch (JsonProcessingException e) {
      json = null;
    }
    int code = apiResponse.getStatusCode();
    if (code >= 200 && code < 300) {
      if (json == null) {
        throw new IllegalStateException("Cannot parse the example store response");
      }
      return json;
    }
    // The error message can echo the request, so only the code and status leave here.
    String status = json == null ? "UNKNOWN" : json.path("error").path("status").asText("UNKNOWN");
    String message = "Example store search failed";
    if (code >= 400 && code < 500) {
      throw new ClientException(code, status, message);
    }
    if (code >= 500) {
      throw new ServerException(code, status, message);
    }
    throw new ApiException(code, status, message);
  }
}
