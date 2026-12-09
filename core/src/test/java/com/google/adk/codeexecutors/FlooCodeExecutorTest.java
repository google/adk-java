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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.codeexecutors.FlooCodeExecutor.Answer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link FlooCodeExecutor}'s sandbox wire framing (no live Floo calls). */
@RunWith(JUnit4.class)
public final class FlooCodeExecutorTest {

  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  public void pack_writesJsonLineThenPayload() throws IOException {
    ObjectNode args = mapper.createObjectNode();
    args.put("sandbox_id", "sb-123");
    args.put("path", "/data.csv");

    byte[] body = FlooCodeExecutor.pack(args, "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8));

    String packed = new String(body, StandardCharsets.UTF_8);
    assertThat(packed).startsWith("{\"sandbox_id\":\"sb-123\",\"path\":\"/data.csv\"}\n");
    assertThat(packed).endsWith("a,b\n1,2\n");
  }

  @Test
  public void unpack_readsJsonLineAndPayload() throws IOException {
    byte[] body =
        "{\"process_id\":\"p-1\",\"chunks\":[[1,5],[2,3]],\"ended\":true}\nhelloerr"
            .getBytes(StandardCharsets.UTF_8);

    Answer answer = FlooCodeExecutor.unpack(body, mapper);

    assertThat(answer.fields().get("process_id").asText()).isEqualTo("p-1");
    assertThat(answer.fields().get("ended").asBoolean()).isTrue();
    assertThat(new String(answer.payload(), StandardCharsets.UTF_8)).isEqualTo("helloerr");
  }

  @Test
  public void unpack_withoutJsonLine_throws() {
    assertThrows(
        IOException.class,
        () -> FlooCodeExecutor.unpack("no newline here".getBytes(StandardCharsets.UTF_8), mapper));
  }

  @Test
  public void executor_isStatelessAndDoesNotOptimizeDataFiles() {
    FlooCodeExecutor executor = new FlooCodeExecutor("test-key");

    assertThat(executor.stateful()).isFalse();
    assertThat(executor.optimizeDataFile()).isFalse();
    assertThat(executor.errorRetryAttempts()).isEqualTo(2);
  }
}
