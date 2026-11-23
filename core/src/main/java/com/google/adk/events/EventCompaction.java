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

package com.google.adk.events;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.google.auto.value.AutoValue;
import com.google.genai.types.Content;

// BEGIN_GENERATED_CODE: EventCompaction
// Do not edit, code generation overwrites it.
/** The compaction of the events. */
@AutoValue
@JsonDeserialize(builder = EventCompaction.Builder.class)
public abstract class EventCompaction {

  @JsonProperty("startTimestamp")
  public abstract long startTimestamp();

  @JsonProperty("endTimestamp")
  public abstract long endTimestamp();

  @JsonProperty("compactedContent")
  public abstract Content compactedContent();

  /** Returns a new builder for creating a {@link EventCompaction}. */
  public static Builder builder() {
    return new AutoValue_EventCompaction.Builder();
  }

  // END_GENERATED_CODE: EventCompaction

  // BEGIN_GENERATED_CODE: EventCompaction.Builder
  // Do not edit, code generation overwrites it.
  /** Builder for {@link EventCompaction}. */
  @AutoValue.Builder
  public abstract static class Builder {

    @JsonCreator
    static Builder create() {
      return EventCompaction.builder();
    }

    @JsonProperty("startTimestamp")
    public abstract Builder startTimestamp(long startTimestamp);

    @JsonProperty("endTimestamp")
    public abstract Builder endTimestamp(long endTimestamp);

    @JsonProperty("compactedContent")
    public abstract Builder compactedContent(Content compactedContent);

    public abstract EventCompaction build();
    // END_GENERATED_CODE: EventCompaction.Builder
  }
}
