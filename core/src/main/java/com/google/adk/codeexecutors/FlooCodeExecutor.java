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

package com.google.adk.codeexecutors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.agents.InvocationContext;
import com.google.adk.codeexecutors.CodeExecutionUtils.CodeExecutionInput;
import com.google.adk.codeexecutors.CodeExecutionUtils.CodeExecutionResult;
import com.google.adk.codeexecutors.CodeExecutionUtils.File;
import com.google.common.annotations.VisibleForTesting;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A code executor that runs code in an isolated <a href="https://getfloo.com">Floo</a> sandbox.
 *
 * <p>Floo sandboxes are isolated code-execution environments reached through Floo's API: a
 * sandbox's files live in a workspace, and a micro-VM attaches only while a command runs. This
 * executor speaks the same wire protocol as Floo's Python SDK ({@code floo-sandbox} on PyPI,
 * version 0.2.0): each call is a {@code POST} to {@code {apiUrl}/v1/sandbox/<call>} with an {@code
 * Authorization: Bearer} header, and the body (and the answer) is one line of JSON holding the
 * call's arguments, followed by any payload bytes the call carries. A fresh sandbox is created for
 * each execution and terminated when it ends, so executions do not share state.
 *
 * <p>The API key is read from the {@code FLOO_KEY} environment variable (falling back to {@code
 * FLOO_API_KEY}, the name the Python SDK uses) unless one is passed to the constructor. Set {@code
 * FLOO_ORG_ID} when a person's key must act in a specific org, and {@code FLOO_API_URL} to point
 * at a non-default Floo API base URL.
 */
public final class FlooCodeExecutor extends BaseCodeExecutor {
  private static final Logger logger = LoggerFactory.getLogger(FlooCodeExecutor.class);

  private static final String DEFAULT_API_URL = "https://api.getfloo.com";
  private static final String DEFAULT_APP_NAME = "adk-code-executor";

  /** The sandbox wire protocol version, sent as the {@code Floo-Sandbox-Wire} header. */
  private static final String WIRE_VERSION = "1";

  /**
   * The default sandbox image: the Dockerfile equivalent of the Python SDK's {@code
   * Image.debian_slim("3.12")} (Debian slim with Python, a compiler, pip, wheel and uv).
   */
  private static final String DEFAULT_DOCKERFILE =
      "FROM python:3.12-slim-trixie\n"
          + "RUN apt-get update\n"
          + "RUN apt-get install -y gcc gfortran build-essential\n"
          + "RUN pip install --upgrade pip wheel uv\n"
          + "RUN echo 'debconf debconf/frontend select Noninteractive' | debconf-set-selections\n";

  /** Default max wall-clock time a single execution may run before its command is killed. */
  private static final long DEFAULT_EXECUTION_TIMEOUT_SECONDS = 60L;

  /** How long one {@code output} call waits for more of a running command's output. */
  private static final long OUTPUT_WAIT_SECONDS = 20L;

  /** How long image building may take before giving up (the first build takes minutes). */
  private static final long IMAGE_BUILD_DEADLINE_SECONDS = 600L;

  private final ObjectMapper mapper = new ObjectMapper();
  private final HttpClient httpClient = HttpClient.newHttpClient();
  private final @Nullable String apiKey;
  private final @Nullable String orgId;
  private final String apiUrl;
  private final String appName;
  private final String dockerfile;
  private final Object appLock = new Object();
  private @Nullable String appId;
  private boolean imageBuilt;
  private long executionTimeoutSeconds = DEFAULT_EXECUTION_TIMEOUT_SECONDS;

  /** Creates a FlooCodeExecutor with the API key and settings taken from the environment. */
  public FlooCodeExecutor() {
    this(null);
  }

  /**
   * Creates a FlooCodeExecutor with an explicit API key.
   *
   * @param apiKey The Floo API key. If null or empty, {@code FLOO_KEY} (then {@code FLOO_API_KEY})
   *     is read from the environment.
   */
  public FlooCodeExecutor(@Nullable String apiKey) {
    this.apiKey = firstNonEmpty(apiKey, System.getenv("FLOO_KEY"), System.getenv("FLOO_API_KEY"));
    this.orgId = System.getenv("FLOO_ORG_ID");
    this.apiUrl = trimTrailingSlash(firstNonEmpty(System.getenv("FLOO_API_URL"), DEFAULT_API_URL));
    this.appName = DEFAULT_APP_NAME;
    this.dockerfile = DEFAULT_DOCKERFILE;
    if (this.apiKey == null) {
      logger.warn("No Floo API key found (FLOO_KEY). Floo code execution will not be available.");
    }
  }

  /**
   * Sets the maximum wall-clock time (in seconds) a single execution may run before its command
   * is killed. Defaults to 60 seconds.
   */
  public FlooCodeExecutor setExecutionTimeoutSeconds(long executionTimeoutSeconds) {
    this.executionTimeoutSeconds = executionTimeoutSeconds;
    return this;
  }

  @Override
  public boolean stateful() {
    return false;
  }

  @Override
  public boolean optimizeDataFile() {
    return false;
  }

  @Override
  public CodeExecutionResult executeCode(
      InvocationContext invocationContext, CodeExecutionInput codeExecutionInput) {
    if (apiKey == null) {
      return CodeExecutionResult.builder()
          .stderr("Floo code execution is not available: no API key (set FLOO_KEY).")
          .build();
    }
    String sandboxId = null;
    try {
      sandboxId = createSandbox();
      for (File inputFile : codeExecutionInput.inputFiles()) {
        writeFile(sandboxId, inputFile);
      }
      return runCode(sandboxId, codeExecutionInput.code());
    } catch (IOException e) {
      throw new IllegalStateException("Floo code execution failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Floo code execution was interrupted", e);
    } finally {
      if (sandboxId != null) {
        terminateQuietly(sandboxId);
      }
    }
  }

  /**
   * Looks up (creating if needed) the Floo app, waits for the image build, and starts a sandbox.
   */
  private String createSandbox() throws IOException, InterruptedException {
    String resolvedAppId = ensureAppAndImage();
    ObjectNode args = mapper.createObjectNode();
    args.put("app_id", resolvedAppId);
    // The sandbox lives a little longer than one execution may run.
    args.put("timeout", executionTimeoutSeconds + OUTPUT_WAIT_SECONDS * 2);
    args.put("dockerfile", dockerfile);
    JsonNode answer = call("create", args, new byte[0]).fields();
    return answer.get("sandbox_id").asText();
  }

  private String ensureAppAndImage() throws IOException, InterruptedException {
    synchronized (appLock) {
      if (appId == null) {
        ObjectNode args = mapper.createObjectNode();
        args.put("name", appName);
        args.put("create_if_missing", true);
        appId = call("app", args, new byte[0]).fields().get("app_id").asText();
      }
      if (!imageBuilt) {
        long deadline =
            System.nanoTime() + Duration.ofSeconds(IMAGE_BUILD_DEADLINE_SECONDS).toNanos();
        while (true) {
          ObjectNode args = mapper.createObjectNode();
          args.put("dockerfile", dockerfile);
          args.put("seconds", OUTPUT_WAIT_SECONDS);
          if (call("image", args, new byte[0]).fields().get("built").asBoolean()) {
            imageBuilt = true;
            break;
          }
          if (System.nanoTime() > deadline) {
            throw new IllegalStateException("Timed out waiting for the Floo sandbox image build.");
          }
        }
      }
      return appId;
    }
  }

  /** Writes one input file into the sandbox; its content is the base64 form ADK carries. */
  private void writeFile(String sandboxId, File inputFile)
      throws IOException, InterruptedException {
    ObjectNode args = mapper.createObjectNode();
    args.put("sandbox_id", sandboxId);
    args.put("path", inputFile.name().startsWith("/") ? inputFile.name() : "/" + inputFile.name());
    args.putNull("mode");
    byte[] content = Base64.getDecoder().decode(inputFile.content());
    call("write", args, content);
  }

  /** Runs {@code python3 -c <code>} in the sandbox and collects its output until it ends. */
  private CodeExecutionResult runCode(String sandboxId, String code)
      throws IOException, InterruptedException {
    ObjectNode args = mapper.createObjectNode();
    args.put("sandbox_id", sandboxId);
    ArrayNode command = args.putArray("args");
    command.add("python3");
    command.add("-c");
    command.add(code);
    args.putNull("workdir");
    args.set("env", mapper.createObjectNode());
    args.put("timeout", executionTimeoutSeconds);

    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    Answer answer = call("run", args, new byte[0]);
    String processId = answer.fields().get("process_id").asText();
    int taken = collectChunks(answer, stdout, stderr);
    JsonNode last = answer.fields();
    try {
      while (!last.get("ended").asBoolean()) {
        ObjectNode outputArgs = mapper.createObjectNode();
        outputArgs.put("sandbox_id", sandboxId);
        outputArgs.put("process_id", processId);
        outputArgs.put("after", taken);
        outputArgs.put("seconds", OUTPUT_WAIT_SECONDS);
        answer = call("output", outputArgs, new byte[0]);
        taken += collectChunks(answer, stdout, stderr);
        last = answer.fields();
      }
    } finally {
      forgetQuietly(sandboxId, processId);
    }

    String stderrText = stderr.toString(StandardCharsets.UTF_8);
    if (last.has("timed_out") && last.get("timed_out").asBoolean()) {
      String timedOut =
          String.format("Code execution timed out after %d seconds.", executionTimeoutSeconds);
      stderrText = stderrText.isEmpty() ? timedOut : stderrText + "\n" + timedOut;
    }
    if (last.hasNonNull("restarted")) {
      String restarted =
          "The sandbox's host restarted during execution: " + last.get("restarted").asText();
      stderrText = stderrText.isEmpty() ? restarted : stderrText + "\n" + restarted;
    }
    return CodeExecutionResult.builder()
        .stdout(stdout.toString(StandardCharsets.UTF_8))
        .stderr(stderrText)
        .build();
  }

  /**
   * Hands the chunks an {@code run}/{@code output} answer carries to stdout (descriptor 1) or
   * stderr (descriptor 2). Each chunk entry is a {@code [descriptor, size]} pair, and the sizes
   * slice the answer's payload bytes in order. Returns how many chunks the answer held.
   */
  private static int collectChunks(
      Answer answer, ByteArrayOutputStream stdout, ByteArrayOutputStream stderr) {
    JsonNode chunks = answer.fields().get("chunks");
    byte[] data = answer.payload();
    int start = 0;
    int count = 0;
    for (JsonNode chunk : chunks) {
      int descriptor = chunk.get(0).asInt();
      int size = chunk.get(1).asInt();
      if (size < 0 || start + size > data.length) {
        throw new IllegalStateException("Floo sandbox answer held a chunk past its payload.");
      }
      (descriptor == 1 ? stdout : stderr).write(data, start, size);
      start += size;
      count++;
    }
    return count;
  }

  private void forgetQuietly(String sandboxId, String processId) {
    try {
      ObjectNode args = mapper.createObjectNode();
      args.put("sandbox_id", sandboxId);
      args.put("process_id", processId);
      call("forget", args, new byte[0]);
    } catch (IOException | InterruptedException | RuntimeException e) {
      logger.debug("Failed to forget Floo sandbox process {}", processId, e);
    }
  }

  private void terminateQuietly(String sandboxId) {
    try {
      ObjectNode args = mapper.createObjectNode();
      args.put("sandbox_id", sandboxId);
      call("terminate", args, new byte[0]);
    } catch (IOException | InterruptedException | RuntimeException e) {
      logger.warn("Failed to terminate Floo sandbox {}", sandboxId, e);
    }
  }

  /** One sandbox call's answer: its JSON fields, and the payload bytes that followed them. */
  @VisibleForTesting
  record Answer(JsonNode fields, byte[] payload) {}

  /**
   * Packs a call as the wire protocol carries it: the arguments as one line of JSON, then the
   * payload bytes.
   */
  @VisibleForTesting
  static byte[] pack(JsonNode args, byte[] payload) throws IOException {
    byte[] header = new ObjectMapper().writeValueAsBytes(args);
    byte[] body = new byte[header.length + 1 + payload.length];
    System.arraycopy(header, 0, body, 0, header.length);
    body[header.length] = '\n';
    System.arraycopy(payload, 0, body, header.length + 1, payload.length);
    return body;
  }

  /** Unpacks an answer in the same shape {@link #pack} sends: a JSON line, then payload bytes. */
  @VisibleForTesting
  static Answer unpack(byte[] body, ObjectMapper mapper) throws IOException {
    int newline = -1;
    for (int i = 0; i < body.length; i++) {
      if (body[i] == '\n') {
        newline = i;
        break;
      }
    }
    if (newline < 0) {
      throw new IOException("Floo sandbox answer held no JSON line.");
    }
    JsonNode fields = mapper.readTree(body, 0, newline);
    byte[] payload = new byte[body.length - newline - 1];
    System.arraycopy(body, newline + 1, payload, 0, payload.length);
    return new Answer(fields, payload);
  }

  /** Makes one call on Floo's sandbox API and returns its answer, raising what the call raised. */
  private Answer call(String name, ObjectNode args, byte[] payload)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder()
            .uri(URI.create(apiUrl + "/v1/sandbox/" + name))
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/octet-stream")
            .header("User-Agent", "floo-sandbox")
            .header("Floo-Sandbox-Wire", WIRE_VERSION)
            .POST(HttpRequest.BodyPublishers.ofByteArray(pack(args, payload)));
    if (orgId != null && !orgId.isEmpty()) {
      request.header("X-Floo-Org-Id", orgId);
    }
    HttpResponse<byte[]> response =
        httpClient.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    if (response.statusCode() != 200) {
      String said = new String(response.body(), StandardCharsets.UTF_8);
      if (said.length() > 300) {
        said = said.substring(0, 300);
      }
      throw new IOException("Floo answered " + response.statusCode() + ": " + said);
    }
    Answer answer = unpack(response.body(), mapper);
    if (answer.fields().has("error")) {
      JsonNode error = answer.fields().get("error");
      String message = error.has("message") ? error.get("message").asText() : error.toString();
      throw new IOException("Floo sandbox call '" + name + "' failed: " + message);
    }
    return answer;
  }

  private static @Nullable String firstNonEmpty(@Nullable String... values) {
    for (String value : values) {
      if (value != null && !value.isEmpty()) {
        return value;
      }
    }
    return null;
  }

  private static String trimTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }
}
