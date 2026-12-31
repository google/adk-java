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

import static com.google.common.base.Strings.isNullOrEmpty;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Application Integration Toolset */
public class ApplicationIntegrationToolset implements BaseToolset {
  String project;
  String location;
  @Nullable String integration;
  @Nullable List<String> triggers;
  @Nullable String connection;
  @Nullable Map<String, List<String>> entityOperations;
  @Nullable List<String> actions;
  String serviceAccountJson;
  @Nullable String toolNamePrefix;
  @Nullable String toolInstructions;
  public static final ObjectMapper objectMapper = new ObjectMapper();
  private final HttpClient httpClient;
  private final CredentialsHelper credentialsHelper;

  /**
   * ApplicationIntegrationToolset generates tools from a given Application Integration resource.
   *
   * <p>Example Usage:
   *
   * <p>integrationTool = new ApplicationIntegrationToolset( project="test-project",
   * location="us-central1", integration="test-integration",
   * triggers=ImmutableList.of("api_trigger/test_trigger", "api_trigger/test_trigger_2",
   * serviceAccountJson="{....}"),connection=null,enitityOperations=null,actions=null,toolNamePrefix="test-integration-tool",toolInstructions="This
   * tool is used to get response from test-integration.");
   *
   * <p>connectionTool = new ApplicationIntegrationToolset( project="test-project",
   * location="us-central1", integration=null, triggers=null, connection="test-connection",
   * entityOperations=ImmutableMap.of("Entity1", ImmutableList.of("LIST", "GET", "UPDATE")),
   * "Entity2", ImmutableList.of()), actions=ImmutableList.of("ExecuteCustomQuery"),
   * serviceAccountJson="{....}", toolNamePrefix="test-tool", toolInstructions="This tool is used to
   * list, get and update issues in Jira.");
   *
   * @param project The GCP project ID.
   * @param location The GCP location of integration.
   * @param integration The integration name.
   * @param triggers(Optional) The list of trigger ids in the integration.
   * @param connection(Optional) The connection name.
   * @param entityOperations(Optional) The entity operations.
   * @param actions(Optional) The actions.
   * @param serviceAccountJson(Optional) The service account configuration as a dictionary. Required
   *     if not using default service credential. Used for fetching the Application Integration or
   *     Integration Connector resource.
   * @param toolNamePrefix(Optional) The tool name prefix.
   * @param toolInstructions(Optional) The tool instructions.
   */
  public ApplicationIntegrationToolset(
      String project,
      String location,
      String integration,
      List<String> triggers,
      String connection,
      Map<String, List<String>> entityOperations,
      List<String> actions,
      String serviceAccountJson,
      String toolNamePrefix,
      String toolInstructions) {
    this(
        project,
        location,
        integration,
        triggers,
        connection,
        entityOperations,
        actions,
        serviceAccountJson,
        toolNamePrefix,
        toolInstructions,
        HttpClient.newHttpClient(),
        new GoogleCredentialsHelper());
  }

  ApplicationIntegrationToolset(
      String project,
      String location,
      String integration,
      List<String> triggers,
      String connection,
      Map<String, List<String>> entityOperations,
      List<String> actions,
      String serviceAccountJson,
      String toolNamePrefix,
      String toolInstructions,
      HttpClient httpClient,
      CredentialsHelper credentialsHelper) {
    this.project = project;
    this.location = location;
    this.integration = integration;
    this.triggers = triggers;
    this.connection = connection;
    this.entityOperations = entityOperations;
    this.actions = actions;
    this.serviceAccountJson = serviceAccountJson;
    this.toolNamePrefix = toolNamePrefix;
    this.toolInstructions = toolInstructions;
    this.httpClient = httpClient;
    this.credentialsHelper = credentialsHelper;
  }

  private static JsonNode parseOpenApiSpec(String openApiSchemaString) throws IOException {
    JsonNode topLevelNode = objectMapper.readTree(openApiSchemaString);
    JsonNode specNode = topLevelNode.path("openApiSpec");
    if (specNode.isMissingNode() || !specNode.isTextual()) {
      throw new IllegalArgumentException(
          "Failed to get OpenApiSpec, please check the project and region for the integration.");
    }
    return objectMapper.readTree(specNode.asText());
  }

  List<String> getPathUrl(String openApiSchemaString) throws Exception {
    List<String> pathUrls = new ArrayList<>();
    JsonNode pathsNode = parseOpenApiSpec(openApiSchemaString).path("paths");
    for (Map.Entry<String, JsonNode> pathEntry : pathsNode.properties()) {
      String pathUrl = pathEntry.getKey();
      pathUrls.add(pathUrl);
    }
    return pathUrls;
  }

  private List<BaseTool> getAllTools() throws Exception {
    String openApiSchemaString = null;
    List<BaseTool> tools = new ArrayList<>();
    if (!isNullOrEmpty(this.integration)) {
      IntegrationClient integrationClient =
          new IntegrationClient(
              this.project,
              this.location,
              this.integration,
              this.triggers,
              null,
              null,
              null,
              this.serviceAccountJson,
              this.httpClient,
              this.credentialsHelper);
      openApiSchemaString = integrationClient.generateOpenApiSpec();
      JsonNode rootNode = parseOpenApiSpec(openApiSchemaString);
      for (Map.Entry<String, JsonNode> pathEntry : rootNode.path("paths").properties()) {
        String pathUrl = pathEntry.getKey();
        String toolName =
            IntegrationClient.getOperationIdFromPathItem(pathUrl, pathEntry.getValue());
        if (toolName != null) {
          tools.add(
              new IntegrationConnectorTool(
                  openApiSchemaString,
                  pathUrl,
                  toolName,
                  toolInstructions,
                  null,
                  null,
                  null,
                  this.serviceAccountJson,
                  this.httpClient,
                  this.credentialsHelper));
        }
      }
    } else if (!isNullOrEmpty(this.connection)
        && (this.entityOperations != null || this.actions != null)) {
      IntegrationClient integrationClient =
          new IntegrationClient(
              this.project,
              this.location,
              null,
              null,
              this.connection,
              this.entityOperations,
              this.actions,
              this.serviceAccountJson,
              this.httpClient,
              this.credentialsHelper);
      ObjectNode parentOpenApiSpec = objectMapper.createObjectNode();
      ObjectNode openApiSpec =
          integrationClient.getOpenApiSpecForConnection(toolNamePrefix, toolInstructions);
      String openApiSpecString = objectMapper.writeValueAsString(openApiSpec);
      parentOpenApiSpec.put("openApiSpec", openApiSpecString);
      openApiSchemaString = objectMapper.writeValueAsString(parentOpenApiSpec);
      JsonNode rootNode = parseOpenApiSpec(openApiSchemaString);
      ConnectionsClient.ConnectionDetails connectionDetails = null;
      for (Map.Entry<String, JsonNode> pathEntry : rootNode.path("paths").properties()) {
        String pathUrl = pathEntry.getKey();
        String toolName =
            IntegrationClient.getOperationIdFromPathItem(pathUrl, pathEntry.getValue());
        if (!isNullOrEmpty(toolName)) {
          if (connectionDetails == null) {
            ConnectionsClient connectionsClient =
                new ConnectionsClient(
                    this.project,
                    this.location,
                    this.connection,
                    this.serviceAccountJson,
                    this.httpClient,
                    this.credentialsHelper,
                    objectMapper);
            connectionDetails = connectionsClient.getConnectionDetails();
          }

          tools.add(
              new IntegrationConnectorTool(
                  openApiSchemaString,
                  pathUrl,
                  toolName,
                  "",
                  connectionDetails.name,
                  connectionDetails.serviceName,
                  connectionDetails.host,
                  this.serviceAccountJson,
                  this.httpClient,
                  this.credentialsHelper));
        }
      }
    } else {
      throw new IllegalArgumentException(
          "Invalid request, Either integration or (connection and"
              + " (entityOperations or actions)) should be provided.");
    }

    return tools;
  }

  @Override
  public Flowable<BaseTool> getTools(@Nullable ReadonlyContext readonlyContext) {
    try {
      List<BaseTool> allTools = getAllTools();
      return Flowable.fromIterable(allTools);
    } catch (Exception e) {
      return Flowable.error(e);
    }
  }

  @Override
  public void close() throws Exception {
    // Nothing to close.
  }
}
