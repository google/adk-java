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

package com.google.adk.tools.applicationintegrationtoolset;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonParseException;
import com.google.adk.tools.BaseTool;
import com.google.auth.Credentials;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

@RunWith(JUnit4.class)
public final class ApplicationIntegrationToolsetTest {

  @Rule public final MockitoRule mockito = MockitoJUnit.rule();
  @Mock private HttpClient mockHttpClient;
  @Mock private CredentialsHelper mockCredentialsHelper;
  @Mock private Credentials mockCredentials;

  private static final String LOCATION = "us-central1";
  private static final String PROJECT = "test-project";
  private static final String CONNECTION =
      "projects/test-project/locations/us-central1/connections/test-conn";

  @Before
  public void setUp() throws IOException {
    when(mockCredentialsHelper.getGoogleCredentials(any())).thenReturn(mockCredentials);
  }

  @Test
  public void getTools_forIntegration_success() throws Exception {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            "test-integration",
            ImmutableList.of("api_trigger/trigger-1"),
            null,
            null,
            null,
            null,
            null,
            null,
            mockHttpClient,
            mockCredentialsHelper);

    String mockOpenApiSpecJson =
        "{\"openApiSpec\":"
            + "\"{\\\"paths\\\":{\\\"/p1?triggerId=api_trigger/trigger-1\\\":{\\\"post\\\":{\\\"operationId\\\":\\\"trigger-1\\\"}}},"
            + "\\\"components\\\":{\\\"schemas\\\":{}}}\"}";

    @SuppressWarnings("unchecked")
    HttpResponse<String> mockHttpResponse = mock(HttpResponse.class);
    when(mockHttpResponse.statusCode()).thenReturn(200);
    when(mockHttpResponse.body()).thenReturn(mockOpenApiSpecJson);
    when(mockHttpClient.<String>send(any(HttpRequest.class), any())).thenReturn(mockHttpResponse);

    List<BaseTool> tools = toolset.getTools(null).toList().blockingGet();

    assertThat(tools).hasSize(1);
    assertThat(tools.get(0).name()).isEqualTo("trigger-1");
  }

  @Test
  public void getTools_forConnection_success() throws Exception {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            null,
            null,
            CONNECTION,
            ImmutableMap.of("Issue", ImmutableList.of("GET")),
            null,
            null,
            "Jira",
            "Tools for Jira",
            mockHttpClient,
            mockCredentialsHelper);

    String mockConnectionDetailsJson =
        "{\"name\":\""
            + CONNECTION
            + "\", \"serviceName\":\"jira.example.com\", \"host\":\"1.2.3.4\"}";
    String mockEntitySchemaJson =
        "{\"name\": \"op1\", \"done\": true, \"response\": {\"jsonSchema\": {}, \"operations\":"
            + " [\"GET\"]}}";

    @SuppressWarnings("unchecked")
    HttpResponse<String> mockHttpResponse = mock(HttpResponse.class);

    when(mockHttpResponse.statusCode()).thenReturn(200);
    when(mockHttpResponse.body())
        .thenReturn(mockConnectionDetailsJson)
        .thenReturn(mockEntitySchemaJson);
    when(mockHttpClient.<String>send(any(HttpRequest.class), any())).thenReturn(mockHttpResponse);

    List<BaseTool> tools = toolset.getTools(null).toList().blockingGet();

    assertThat(tools).hasSize(1);
    assertThat(tools.get(0).name()).isEqualTo("Jira_get_issue");
  }

  @Test
  public void getTools_invalidArguments_emitsError() {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            null,
            null,
            CONNECTION,
            null,
            null,
            null,
            null,
            null,
            mockHttpClient,
            mockCredentialsHelper);

    toolset
        .getTools(null)
        .test()
        .assertError(
            throwable ->
                throwable instanceof IllegalArgumentException
                    && Objects.equals(
                        throwable.getMessage(),
                        "Invalid request, Either integration or (connection and"
                            + " (entityOperations or actions)) should be provided."));
  }

  @Test
  public void getTools_forConnection_noEntityOperationsOrActions_emitsError() {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            mockHttpClient,
            mockCredentialsHelper);

    toolset
        .getTools(null)
        .test()
        .assertError(
            throwable ->
                throwable instanceof IllegalArgumentException
                    && Objects.equals(
                        throwable.getMessage(),
                        "Invalid request, Either integration or (connection and"
                            + " (entityOperations or actions)) should be provided."));
  }

  @Test
  public void getPathUrl_success() throws Exception {
    String openApiSpec =
        "{\"openApiSpec\": \"{\\\"paths\\\":{\\\"/path1\\\":{},\\\"/path2\\\":{}}}\"}";
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            null, null, null, null, null, null, null, null, null, null);
    List<String> paths = toolset.getPathUrl(openApiSpec);
    assertThat(paths).containsExactly("/path1", "/path2").inOrder();
  }

  @Test
  public void getPathUrl_invalidJson_throwsException() {
    String openApiSpec = "{\"openApiSpec\": \"invalid json\"}";
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            null, null, null, null, null, null, null, null, null, null);
    assertThrows(JsonParseException.class, () -> toolset.getPathUrl(openApiSpec));
  }

  @Test
  public void getTools_forConnection_multipleTools_fetchesConnectionDetailsOnceAndPreservesOrder()
      throws Exception {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            null,
            null,
            CONNECTION,
            ImmutableMap.of(
                "Issue",
                ImmutableList.of("GET", "LIST", "CREATE"),
                "User",
                ImmutableList.of("UPDATE", "DELETE")),
            null,
            null,
            "Jira",
            "Tools for Jira",
            mockHttpClient,
            mockCredentialsHelper);

    String connectionDetailsJson =
        "{\"name\":\""
            + CONNECTION
            + "\",\"tlsServiceDirectory\":\"jira.example.com\",\"host\":\"1.2.3.4\"}";
    String issueSchemaJson =
        "{\"name\":\"op-issue\",\"done\":true,\"response\":{\"jsonSchema\":{},\"operations\":"
            + "[\"GET\",\"LIST\",\"CREATE\"]}}";
    String userSchemaJson =
        "{\"name\":\"op-user\",\"done\":true,\"response\":{\"jsonSchema\":{},\"operations\":"
            + "[\"UPDATE\",\"DELETE\"]}}";

    stubHttpResponses(url -> {
      if (url.endsWith("?view=BASIC")) {
        return connectionDetailsJson;
      }
      if (url.endsWith("entityId=Issue")) {
        return "{\"name\":\"op-issue\"}";
      }
      if (url.endsWith("/op-issue")) {
        return issueSchemaJson;
      }
      if (url.endsWith("entityId=User")) {
        return "{\"name\":\"op-user\"}";
      }
      if (url.endsWith("/op-user")) {
        return userSchemaJson;
      }
      return null;
    });

    List<BaseTool> tools = toolset.getTools(null).toList().blockingGet();

    assertThat(tools.stream().map(BaseTool::name).toList())
        .containsExactly(
            "Jira_get_issue",
            "Jira_list_issue",
            "Jira_create_issue",
            "Jira_update_user",
            "Jira_delete_user")
        .inOrder();
    verify(mockHttpClient, times(1))
        .send(argThat(r -> r.uri().toString().endsWith("?view=BASIC")), any());
    for (BaseTool tool : tools) {
      Map<String, Object> args = new HashMap<>();
      var unused = tool.runAsync(args, null);
      assertThat(args)
          .containsAtLeast(
              "connectionName", CONNECTION,
              "serviceName", "jira.example.com",
              "host", "1.2.3.4");
    }
  }

  @Test
  public void getTools_forConnection_noOperations_skipsConnectionDetailsFetch() throws Exception {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            null,
            null,
            CONNECTION,
            ImmutableMap.of("Issue", ImmutableList.of()),
            null,
            null,
            "Jira",
            "Tools for Jira",
            mockHttpClient,
            mockCredentialsHelper);

    stubHttpResponses(url -> {
      if (url.endsWith("entityId=Issue")) {
        return "{\"name\":\"op-issue\"}";
      }
      if (url.endsWith("/op-issue")) {
        return "{\"name\":\"op-issue\",\"done\":true,\"response\":"
            + "{\"jsonSchema\":{},\"operations\":[]}}";
      }
      return null;
    });

    List<BaseTool> tools = toolset.getTools(null).toList().blockingGet();

    assertThat(tools).isEmpty();
    verify(mockHttpClient, never())
        .send(argThat(r -> r.uri().toString().endsWith("?view=BASIC")), any());
  }

  @Test
  public void getTools_forIntegration_multiplePathsAndMethods_preservesOrderAndOperationIds()
      throws Exception {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            "test-integration",
            ImmutableList.of("api_trigger/trigger-1"),
            null,
            null,
            null,
            null,
            null,
            null,
            mockHttpClient,
            mockCredentialsHelper);

    String innerSpec =
        """
        {
          "paths": {
            "/p1": {
              "parameters": [{"name": "id"}],
              "get": {"summary": "no operationId"},
              "post": {"operationId": "op1"},
              "put": {"operationId": "op2"}
            },
            "/p2": {"post": {"operationId": null}},
            "/p3": {"post": {"operationId": ""}},
            "/p4": {"post": {"operationId": 42}}
          }
        }
        """;
    String responseJson =
        ApplicationIntegrationToolset.objectMapper.writeValueAsString(
            ImmutableMap.of("openApiSpec", innerSpec));
    stubHttpResponses(url -> url.endsWith(":generateOpenApiSpec") ? responseJson : null);

    List<BaseTool> tools = toolset.getTools(null).toList().blockingGet();

    assertThat(tools.stream().map(BaseTool::name).toList())
        .containsExactly("op1", "null", "", "42")
        .inOrder();
  }

  @Test
  public void getTools_forIntegration_missingOperationId_emitsIOException() throws Exception {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            "test-integration",
            ImmutableList.of("api_trigger/trigger-1"),
            null,
            null,
            null,
            null,
            null,
            null,
            mockHttpClient,
            mockCredentialsHelper);

    String innerSpec = "{\"paths\":{\"/p1\":{\"get\":{\"summary\":\"missing\"}}}}";
    String responseJson =
        ApplicationIntegrationToolset.objectMapper.writeValueAsString(
            ImmutableMap.of("openApiSpec", innerSpec));
    stubHttpResponses(url -> url.endsWith(":generateOpenApiSpec") ? responseJson : null);

    toolset
        .getTools(null)
        .test()
        .assertError(throwable ->
            throwable instanceof IOException
                && Objects.equals(
                    throwable.getMessage(), "Could not find operationId for pathUrl: /p1"));
  }

  @Test
  public void getTools_forIntegration_invalidOpenApiSpecWrapper_emitsIllegalArgumentException()
      throws Exception {
    ApplicationIntegrationToolset toolset =
        new ApplicationIntegrationToolset(
            PROJECT,
            LOCATION,
            "test-integration",
            ImmutableList.of("api_trigger/trigger-1"),
            null,
            null,
            null,
            null,
            null,
            null,
            mockHttpClient,
            mockCredentialsHelper);

    stubHttpResponses(
        url -> url.endsWith(":generateOpenApiSpec") ? "{\"invalidKey\":\"value\"}" : null);

    toolset
        .getTools(null)
        .test()
        .assertError(throwable ->
            throwable instanceof IllegalArgumentException
                && Objects.equals(
                    throwable.getMessage(),
                    "Failed to get OpenApiSpec, please check the project and region for the"
                        + " integration."));
  }

  private void stubHttpResponses(Function<String, String> bodyByUrl) throws Exception {
    when(mockHttpClient.<String>send(any(HttpRequest.class), any()))
        .thenAnswer(invocation -> {
          HttpRequest request = invocation.getArgument(0);
          String url = request.uri().toString();
          String body = bodyByUrl.apply(url);
          if (body == null) {
            throw new AssertionError("Unexpected HTTP request URL: " + url);
          }
          @SuppressWarnings("unchecked")
          HttpResponse<String> response = mock(HttpResponse.class);
          when(response.statusCode()).thenReturn(200);
          when(response.body()).thenReturn(body);
          return response;
        });
  }
}
