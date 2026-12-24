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

import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.agents.LlmAgent;
import com.google.adk.sessions.ApiResponse;
import com.google.adk.sessions.HttpApiClient;
import com.google.adk.testing.TestLlm;
import com.google.adk.testing.TestUtils;
import com.google.adk.tools.ExampleTool;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.ClientException;
import com.google.genai.errors.ServerException;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import java.util.List;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.ArgumentCaptor;

@RunWith(JUnit4.class)
public final class VertexAiExampleStoreTest {

  private static final String STORE_NAME =
      "projects/test-project/locations/us-central1/exampleStores/123";
  private static final ObjectMapper mapper = JsonBaseModel.getMapper();
  private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

  private HttpApiClient apiClient;
  private VertexAiExampleStore store;

  @Before
  public void setUp() {
    apiClient = mock(HttpApiClient.class);
    store = new VertexAiExampleStore(STORE_NAME, apiClient);
  }

  @Test
  public void getExamples_postsSearchToStore() {
    respond("{}");

    var unused = store.getExamples("query");

    ArgumentCaptor<String> method = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> path = ArgumentCaptor.forClass(String.class);
    verify(apiClient).request(method.capture(), path.capture(), anyString());
    assertThat(method.getValue()).isEqualTo("POST");
    assertThat(path.getValue()).isEqualTo(STORE_NAME + ":searchExamples");
  }

  @Test
  public void getExamples_sendsQueryAsLastUserEntry() throws Exception {
    respond("{}");

    var unused = store.getExamples("What is the weather in Paris?");

    JsonNode request = sentRequest();
    JsonNode searchKey = request.at("/storedContentsExampleParameters/contentSearchKey");
    assertThat(searchKey.at("/contents/0/role").asText()).isEqualTo("user");
    assertThat(searchKey.at("/contents/0/parts/0/text").asText())
        .isEqualTo("What is the weather in Paris?");
    assertThat(searchKey.at("/searchKeyGenerationMethod/lastEntry").isObject()).isTrue();
    assertThat(request.get("topK").asInt()).isEqualTo(10);
  }

  @Test
  public void getExamples_noResults_returnsEmptyList() {
    respond("{}");

    assertThat(store.getExamples("query")).isEmpty();
  }

  @Test
  public void getExamples_emptyBody_returnsEmptyList() {
    respond("");

    assertThat(store.getExamples("query")).isEmpty();
  }

  @Test
  public void getExamples_convertsTextPart() {
    respond(
        results(result("What is the weather in Paris?", 0.9, content("model", text("Sunny.")))));

    Example example = getOnlyElement(store.getExamples("query"));

    assertThat(example.input())
        .isEqualTo(
            Content.builder()
                .role("user")
                .parts(Part.fromText("What is the weather in Paris?"))
                .build());
    assertThat(example.output())
        .containsExactly(Content.builder().role("model").parts(Part.fromText("Sunny.")).build());
  }

  @Test
  public void getExamples_keepsResultAtThreshold() {
    respond(results(result("at", 0.5, content("model", text("kept")))));

    assertThat(store.getExamples("query")).hasSize(1);
  }

  @Test
  public void getExamples_dropsResultsBelowThreshold() {
    respond(
        results(
            result("below", 0.49, content("model", text("dropped"))),
            result("above", 0.8, content("model", text("kept")))));

    assertThat(firstTexts(store.getExamples("query"))).containsExactly("above");
  }

  @Test
  public void getExamples_integerSimilarityScore_keepsResult() {
    respond(results(result("exact", 1, content("model", text("kept")))));

    assertThat(store.getExamples("query")).hasSize(1);
  }

  @Test
  public void getExamples_missingSimilarityScore_dropsResult() {
    respond(
        results(
            ImmutableMap.of(
                "example",
                ImmutableMap.of(
                    "storedContentsExample",
                    stored("no score", ImmutableList.of(expected(content("model", text("x")))))))));

    assertThat(store.getExamples("query")).isEmpty();
  }

  @Test
  public void getExamples_convertsFunctionCallPart() {
    respond(
        results(
            result(
                "Weather in Paris?",
                0.9,
                content(
                    "model",
                    ImmutableMap.of(
                        "functionCall",
                        ImmutableMap.of(
                            "name", "get_weather", "args", ImmutableMap.of("city", "Paris")))))));

    FunctionCall call = onlyOutputPart(store.getExamples("query")).functionCall().get();

    assertThat(call.name()).hasValue("get_weather");
    assertThat(call.args()).hasValue(ImmutableMap.of("city", "Paris"));
  }

  @Test
  public void getExamples_convertsFunctionResponsePart() {
    respond(
        results(
            result(
                "Weather in Paris?",
                0.9,
                content(
                    "user",
                    ImmutableMap.of(
                        "functionResponse",
                        ImmutableMap.of(
                            "name",
                            "get_weather",
                            "response",
                            ImmutableMap.of("result", "sunny")))))));

    FunctionResponse response = onlyOutputPart(store.getExamples("query")).functionResponse().get();

    assertThat(response.name()).hasValue("get_weather");
    assertThat(response.response()).hasValue(ImmutableMap.of("result", "sunny"));
  }

  @Test
  public void getExamples_keepsInlineDataPart() {
    respond(
        results(
            result(
                "Describe this",
                0.9,
                content(
                    "user",
                    ImmutableMap.of(
                        "inlineData", ImmutableMap.of("mimeType", "image/png", "data", "AQID"))))));

    Blob blob = onlyOutputPart(store.getExamples("query")).inlineData().get();

    assertThat(blob.mimeType()).hasValue("image/png");
    assertThat(blob.data().get()).isEqualTo(new byte[] {1, 2, 3});
  }

  @Test
  public void getExamples_keepsAllExpectedContentsInOrder() {
    respond(
        results(
            ImmutableMap.of(
                "similarityScore",
                0.9,
                "example",
                ImmutableMap.of(
                    "storedContentsExample",
                    stored(
                        "Weather in Paris?",
                        ImmutableList.of(
                            expected(content("model", text("first"))),
                            expected(content("model", text("second")))))))));

    List<Content> output = getOnlyElement(store.getExamples("query")).output();

    assertThat(output.stream().map(c -> c.parts().get().get(0).text().get()))
        .containsExactly("first", "second")
        .inOrder();
  }

  @Test
  public void getExamples_skipsExpectedContentWithoutContent() {
    respond(
        results(
            ImmutableMap.of(
                "similarityScore",
                0.9,
                "example",
                ImmutableMap.of(
                    "storedContentsExample",
                    stored(
                        "Weather in Paris?",
                        ImmutableList.of(
                            ImmutableMap.of(), expected(content("model", text("kept")))))))));

    assertThat(getOnlyElement(store.getExamples("query")).output()).hasSize(1);
  }

  @Test
  public void getExamples_skipsResultWithoutStoredContentsExample() {
    respond(
        results(
            ImmutableMap.of("similarityScore", 0.9, "example", ImmutableMap.of()),
            result("kept", 0.9, content("model", text("x")))));

    assertThat(firstTexts(store.getExamples("query"))).containsExactly("kept");
  }

  @Test
  public void getExamples_noContentsExample_returnsEmptyOutput() {
    respond(
        results(
            ImmutableMap.of(
                "similarityScore",
                0.9,
                "example",
                ImmutableMap.of(
                    "storedContentsExample", ImmutableMap.of("searchKey", "no contents")))));

    Example example = getOnlyElement(store.getExamples("query"));

    assertThat(example.output()).isEmpty();
  }

  @Test
  public void getExamples_missingSearchKey_usesEmptyInputText() {
    respond(
        results(
            ImmutableMap.of(
                "similarityScore",
                0.9,
                "example",
                ImmutableMap.of(
                    "storedContentsExample",
                    ImmutableMap.of(
                        "contentsExample",
                        ImmutableMap.of(
                            "expectedContents",
                            ImmutableList.of(expected(content("model", text("x"))))))))));

    assertThat(firstTexts(store.getExamples("query"))).containsExactly("");
  }

  @Test
  public void getExamples_errorStatus_throwsWithStatusOnly() {
    respondWithStatus(
        500, "{\"error\": {\"message\": \"secret detail\", \"status\": \"INTERNAL\"}}");

    ServerException e = assertThrows(ServerException.class, () -> store.getExamples("query"));

    assertThat(e.code()).isEqualTo(500);
    assertThat(e.status()).isEqualTo("INTERNAL");
    assertThat(e).hasMessageThat().doesNotContain("secret detail");
  }

  @Test
  public void getExamples_notFound_throws() {
    respondWithStatus(404, "");

    ClientException e = assertThrows(ClientException.class, () -> store.getExamples("query"));

    assertThat(e.code()).isEqualTo(404);
    assertThat(e.status()).isEqualTo("UNKNOWN");
  }

  @Test
  public void getExamples_errorStatusWithoutJsonBody_throwsWithUnknownStatus() {
    respondWithStatus(503, "<html>unavailable</html>");

    ServerException e = assertThrows(ServerException.class, () -> store.getExamples("query"));

    assertThat(e.code()).isEqualTo(503);
    assertThat(e.status()).isEqualTo("UNKNOWN");
  }

  @Test
  public void getExamples_redirectStatus_throwsApiException() {
    respondWithStatus(302, "");

    ApiException e = assertThrows(ApiException.class, () -> store.getExamples("query"));

    assertThat(e).isNotInstanceOf(ClientException.class);
    assertThat(e.code()).isEqualTo(302);
  }

  @Test
  public void getExamples_okStatusWithoutJsonBody_throws() {
    respondWithStatus(200, "not json");

    assertThrows(IllegalStateException.class, () -> store.getExamples("query"));
  }

  @Test
  public void getExamples_nanSimilarityScore_dropsResult() {
    respond(
        "{\"results\": [{\"similarityScore\": \"NaN\", \"example\": {\"storedContentsExample\":"
            + " {\"searchKey\": \"nan\"}}}]}");

    assertThat(store.getExamples("query")).isEmpty();
  }

  @Test
  public void getExamples_closesResponse() {
    ApiResponse response = spy(response(200, "{}"));
    when(apiClient.request(anyString(), anyString(), anyString())).thenReturn(response);

    var unused = store.getExamples("query");

    verify(response).close();
  }

  @Test
  public void getExamples_errorStatus_closesResponse() {
    ApiResponse response = spy(response(500, ""));
    when(apiClient.request(anyString(), anyString(), anyString())).thenReturn(response);

    assertThrows(ServerException.class, () -> store.getExamples("query"));

    verify(response).close();
  }

  @Test
  public void newApiClient_takesProjectAndLocationFromStoreName() {
    HttpApiClient client = VertexAiExampleStore.newApiClient(STORE_NAME, credentials());

    assertThat(client.project()).isEqualTo("test-project");
    assertThat(client.location()).isEqualTo("us-central1");
  }

  @Test
  public void newApiClient_storeIdWithoutEnvironment_throws() {
    assumeTrue(System.getenv("GOOGLE_CLOUD_PROJECT") == null);
    GoogleCredentials credentials = credentials();

    assertThrows(
        IllegalArgumentException.class,
        () -> VertexAiExampleStore.newApiClient("exampleStores/123", credentials));
  }

  @Test
  public void newApiClient_emptyLocationSegmentWithoutEnvironment_throws() {
    assumeTrue(System.getenv("GOOGLE_CLOUD_LOCATION") == null);
    GoogleCredentials credentials = credentials();

    assertThrows(
        IllegalArgumentException.class,
        () ->
            VertexAiExampleStore.newApiClient(
                "projects/test-project/locations//exampleStores/123", credentials));
  }

  @Test
  public void newApiClient_nameWithoutLocationSegment_throws() {
    assertInvalidName("projects/test-project/exampleStores/123");
  }

  @Test
  public void newApiClient_locationThatEndsTheHostName_throws() {
    assertInvalidName("projects/test-project/locations/example.com#/exampleStores/123");
  }

  @Test
  public void newApiClient_fragmentOrQuery_throws() {
    assertInvalidName(STORE_NAME + "#");
    assertInvalidName(STORE_NAME + "?alt=json");
    assertInvalidName("exampleStores/123#");
  }

  @Test
  public void newApiClient_dotSegments_throws() {
    assertInvalidName("projects/test-project/locations/us-central1/../../v1/other");
    assertInvalidName("projects/../locations/us-central1/exampleStores/123");
  }

  @Test
  public void newApiClient_nameWithoutStoreId_throws() {
    assertInvalidName("projects/test-project/locations/us-central1/exampleStores/");
    assertInvalidName("exampleStores/");
  }

  @Test
  public void newApiClient_leadingSlashOrBareId_throws() {
    assertInvalidName("/" + STORE_NAME);
    assertInvalidName("123");
  }

  @Test
  public void newApiClient_domainScopedProject_takesItFromStoreName() {
    HttpApiClient client =
        VertexAiExampleStore.newApiClient(
            "projects/example.com:test-project/locations/us-central1/exampleStores/123",
            credentials());

    assertThat(client.project()).isEqualTo("example.com:test-project");
  }

  @Test
  public void runWithExampleTool_modelGetsStoreExample() throws Exception {
    respond(
        results(result("What is the weather in Paris?", 0.9, content("model", text("Sunny.")))));
    TestLlm testLlm =
        new TestLlm(ImmutableList.of(TestUtils.createTextLlmResponse("done")), "gemini-2.5-flash");
    LlmAgent agent =
        TestUtils.createTestAgentBuilder(testLlm)
            .tools(ExampleTool.builder().exampleProvider(store).build())
            .build();

    var unused =
        agent
            .runAsync(
                TestUtils.createInvocationContext(agent).toBuilder()
                    .userContent(Content.fromParts(Part.fromText("How warm is it in Krakow?")))
                    .build())
            .toList()
            .blockingGet();

    String systemInstruction =
        String.join("\n", getOnlyElement(testLlm.getRequests()).getSystemInstructions());
    assertThat(systemInstruction)
        .contains("[user]\nWhat is the weather in Paris?\n[model]\nSunny.\nEnd example");
    assertThat(
            sentRequest()
                .at("/storedContentsExampleParameters/contentSearchKey/contents/0/parts/0/text")
                .asText())
        .isEqualTo("How warm is it in Krakow?");
  }

  private void respond(String body) {
    respondWithStatus(200, body);
  }

  private void respond(Object body) {
    try {
      respond(mapper.writeValueAsString(body));
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private void respondWithStatus(int status, String body) {
    when(apiClient.request(anyString(), anyString(), anyString()))
        .thenAnswer(unused -> response(status, body));
  }

  private JsonNode sentRequest() throws Exception {
    ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
    verify(apiClient).request(anyString(), anyString(), body.capture());
    return mapper.readTree(body.getValue());
  }

  private static ApiResponse response(int status, String body) {
    return new ApiResponse() {
      @Override
      public ResponseBody getResponseBody() {
        return ResponseBody.create(body, JSON);
      }

      @Override
      public int getStatusCode() {
        return status;
      }

      @Override
      public void close() {}
    };
  }

  private static ImmutableMap<String, Object> results(Object... results) {
    return ImmutableMap.of("results", ImmutableList.copyOf(results));
  }

  private static ImmutableMap<String, Object> result(
      String searchKey, Number score, ImmutableMap<String, Object> content) {
    return ImmutableMap.of(
        "similarityScore",
        score,
        "example",
        ImmutableMap.of(
            "storedContentsExample", stored(searchKey, ImmutableList.of(expected(content)))));
  }

  private static ImmutableMap<String, Object> stored(String searchKey, List<?> expectedContents) {
    return ImmutableMap.of(
        "searchKey",
        searchKey,
        "contentsExample",
        ImmutableMap.of("expectedContents", expectedContents));
  }

  private static ImmutableMap<String, Object> expected(ImmutableMap<String, Object> content) {
    return ImmutableMap.of("content", content);
  }

  private static ImmutableMap<String, Object> content(String role, Object... parts) {
    return ImmutableMap.of("role", role, "parts", ImmutableList.copyOf(parts));
  }

  private static ImmutableMap<String, Object> text(String text) {
    return ImmutableMap.of("text", text);
  }

  private static GoogleCredentials credentials() {
    return GoogleCredentials.create(new AccessToken("token", null));
  }

  private static void assertInvalidName(String name) {
    GoogleCredentials credentials = credentials();

    IllegalArgumentException e =
        assertThrows(
            name,
            IllegalArgumentException.class,
            () -> VertexAiExampleStore.newApiClient(name, credentials));
    assertThat(e).hasMessageThat().startsWith("exampleStoreName must be");
  }

  private static Part onlyOutputPart(List<Example> examples) {
    return getOnlyElement(getOnlyElement(getOnlyElement(examples).output()).parts().get());
  }

  private static ImmutableList<String> firstTexts(List<Example> examples) {
    return examples.stream()
        .map(example -> example.input().parts().get().get(0).text().get())
        .collect(ImmutableList.toImmutableList());
  }
}
