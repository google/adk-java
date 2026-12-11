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

package com.google.adk.web.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.adk.JsonBaseModel;
import com.google.genai.types.Content;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Data Transfer Object (DTO) for POST /run and POST /run-sse requests. Contains information needed
 * to execute an agent run.
 */
public class AgentRunRequest {
  @JsonProperty("appName")
  public String appName;

  @JsonProperty("userId")
  public String userId;

  @JsonProperty("sessionId")
  public String sessionId;

  @JsonProperty("newMessage")
  public Object newMessage;

  @JsonProperty("streaming")
  public boolean streaming = false;

  /**
   * Optional state delta to merge into the session state before running the agent. This allows
   * updating session state dynamically per request, useful for injecting configuration (e.g.,
   * replay mode settings) without modifying the stored session.
   *
   * <p>{@code app:} and {@code user:} keys sent back unchanged from a session read are dropped, and
   * any other such key is refused with 400, since other sessions read that state.
   */
  @JsonProperty("stateDelta")
  public @Nullable Map<String, Object> stateDelta;

  public AgentRunRequest() {}

  public String getAppName() {
    return appName;
  }

  public String getUserId() {
    return userId;
  }

  public String getSessionId() {
    return sessionId;
  }

  public Content getNewMessage() {
    if (newMessage instanceof Content) {
      return (Content) newMessage;
    }
    if (newMessage != null) {
      try {
        return JsonBaseModel.getMapper().convertValue(newMessage, Content.class);
      } catch (IllegalArgumentException e) {
        throw new IllegalStateException("Failed to parse newMessage into Content", e);
      }
    }
    return null;
  }

  public boolean getStreaming() {
    return streaming;
  }

  public @Nullable Map<String, Object> getStateDelta() {
    return stateDelta;
  }
}
