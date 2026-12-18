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
import com.google.adk.JsonBaseModel;
import com.google.auto.value.AutoValue;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import org.jspecify.annotations.Nullable;

// BEGIN_GENERATED_CODE: ToolConfirmation
// Do not edit, code generation overwrites it.
/** Represents a tool confirmation configuration. */
@AutoValue
@JsonDeserialize(builder = ToolConfirmation.Builder.class)
public abstract class ToolConfirmation extends JsonBaseModel {

  @JsonProperty("hint")
  public abstract @Nullable String hint();

  @JsonProperty("confirmed")
  public abstract boolean confirmed();

  @JsonProperty("payload")
  public abstract @Nullable Object payload();

  /** Returns a builder initialized with the values of this {@link ToolConfirmation}. */
  public abstract Builder toBuilder();

  /** Returns a new builder for creating a {@link ToolConfirmation}. */
  public static Builder builder() {
    return new AutoValue_ToolConfirmation.Builder().hint("").confirmed(false);
  }

  // END_GENERATED_CODE: ToolConfirmation

  // BEGIN_GENERATED_CODE: ToolConfirmation.Builder
  // Do not edit, code generation overwrites it.
  /** Builder for {@link ToolConfirmation}. */
  @AutoValue.Builder
  public abstract static class Builder {

    @JsonCreator
    static Builder create() {
      return new AutoValue_ToolConfirmation.Builder();
    }

    @CanIgnoreReturnValue
    @JsonProperty("hint")
    public abstract Builder hint(@Nullable String hint);

    @CanIgnoreReturnValue
    @JsonProperty("confirmed")
    public abstract Builder confirmed(boolean confirmed);

    @CanIgnoreReturnValue
    @JsonProperty("payload")
    public abstract Builder payload(@Nullable Object payload);

    public abstract ToolConfirmation build();
    // END_GENERATED_CODE: ToolConfirmation.Builder
  }
}
