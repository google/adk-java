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

package com.google.adk.summarizer;

import com.google.adk.events.Event;
import com.google.auto.value.AutoBuilder;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.List;
import java.util.function.ToIntFunction;
import org.jspecify.annotations.Nullable;

/**
 * Configuration for event compaction.
 *
 * <p>Token-threshold compaction summarizes the history of each isolation scope on its own, such as
 * a {@link com.google.adk.agents.AgentMode#TASK} agent's, while compaction by invocation count
 * summarizes only events outside isolation scopes.
 *
 * @param compactionInterval The number of <b>new</b> user-initiated invocations that, once fully
 *     represented in the session's events, will trigger a compaction.
 * @param overlapSize The number of preceding invocations to include from the end of the last
 *     compacted range. This creates an overlap between consecutive compacted summaries, maintaining
 *     context.
 * @param summarizer An event summarizer to use for compaction.
 * @param tokenThreshold The number of tokens above which compaction will be triggered. If null, no
 *     token limit will be enforced. It will trigger compaction within the invocation.
 * @param eventRetentionSize The maximum number of events to retain and preserve from compaction. If
 *     null, no event retention limit will be enforced.
 * @param tokenEstimator Optional function returning a non-negative token estimate for an immutable
 *     list of events in chronological order within one scope. It receives the response reporting
 *     the latest applicable prompt count and any later events. Without a count since compaction, it
 *     receives the latest summary (if any) and all uncompacted events. By default, four characters
 *     count as one token.
 */
public record EventsCompactionConfig(
    @Nullable Integer compactionInterval,
    @Nullable Integer overlapSize,
    @Nullable BaseEventSummarizer summarizer,
    @Nullable Integer tokenThreshold,
    @Nullable Integer eventRetentionSize,
    @Nullable ToIntFunction<List<Event>> tokenEstimator) {

  public EventsCompactionConfig(
      @Nullable Integer compactionInterval,
      @Nullable Integer overlapSize,
      @Nullable BaseEventSummarizer summarizer,
      @Nullable Integer tokenThreshold,
      @Nullable Integer eventRetentionSize) {
    this(compactionInterval, overlapSize, summarizer, tokenThreshold, eventRetentionSize, null);
  }

  public static Builder builder() {
    return new AutoBuilder_EventsCompactionConfig_Builder();
  }

  public Builder toBuilder() {
    return new AutoBuilder_EventsCompactionConfig_Builder(this);
  }

  /** Builder for {@link EventsCompactionConfig}. */
  @AutoBuilder
  public abstract static class Builder {
    @CanIgnoreReturnValue
    public abstract Builder compactionInterval(@Nullable Integer compactionInterval);

    @CanIgnoreReturnValue
    public abstract Builder overlapSize(@Nullable Integer overlapSize);

    @CanIgnoreReturnValue
    public abstract Builder summarizer(@Nullable BaseEventSummarizer summarizer);

    @CanIgnoreReturnValue
    public abstract Builder tokenThreshold(@Nullable Integer tokenThreshold);

    @CanIgnoreReturnValue
    public abstract Builder eventRetentionSize(@Nullable Integer eventRetentionSize);

    /** Sets a local estimator for events outside the reported prompt count. */
    @CanIgnoreReturnValue
    public abstract Builder tokenEstimator(@Nullable ToIntFunction<List<Event>> tokenEstimator);

    public abstract EventsCompactionConfig build();
  }

  public EventsCompactionConfig(int compactionInterval, int overlapSize) {
    this(compactionInterval, overlapSize, null, null, null);
  }

  public EventsCompactionConfig(
      int compactionInterval, int overlapSize, @Nullable BaseEventSummarizer summarizer) {
    this(compactionInterval, overlapSize, summarizer, null, null);
  }

  public boolean hasSlidingWindowCompactionConfig() {
    return compactionInterval != null && compactionInterval > 0 && overlapSize != null;
  }
}
