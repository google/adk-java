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

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.google.adk.JsonBaseModel;
import com.google.adk.sessions.State;
import com.google.adk.workflow.Route;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.jspecify.annotations.Nullable;

// BEGIN_GENERATED_CODE: EventActions
// Do not edit, code generation overwrites it.
/** Represents the actions attached to an event. */
@JsonDeserialize(builder = EventActions.Builder.class)
public class EventActions extends JsonBaseModel {

  private @Nullable Boolean skipSummarization;
  private ConcurrentMap<String, Object> stateDelta = new ConcurrentHashMap<>();
  private ConcurrentMap<String, Integer> artifactDelta = new ConcurrentHashMap<>();
  private Set<String> deletedArtifactIds = new HashSet<>();
  private @Nullable String transferToAgent;
  private @Nullable Boolean escalate;
  private ConcurrentMap<String, Map<String, Object>> requestedAuthConfigs =
      new ConcurrentHashMap<>();
  private ConcurrentMap<String, ToolConfirmation> requestedToolConfirmations =
      new ConcurrentHashMap<>();
  private boolean endOfAgent = false;
  private @Nullable Map<String, Object> agentState;
  private @Nullable EventCompaction compaction;
  private @Nullable Object setModelResponse;
  private @Nullable String rewindBeforeInvocationId;
  private @Nullable ImmutableList<Route> route;

  public EventActions() {}

  @JsonProperty("skipSummarization")
  public Optional<Boolean> skipSummarization() {
    return Optional.ofNullable(skipSummarization);
  }

  public void setSkipSummarization(@Nullable Boolean skipSummarization) {
    this.skipSummarization = skipSummarization;
  }

  @JsonProperty("stateDelta")
  public Map<String, Object> stateDelta() {
    return stateDelta;
  }

  @JsonProperty("artifactDelta")
  public Map<String, Integer> artifactDelta() {
    return artifactDelta;
  }

  public void setArtifactDelta(Map<String, Integer> artifactDelta) {
    this.artifactDelta =
        artifactDelta == null ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(artifactDelta);
  }

  @JsonProperty("deletedArtifactIds")
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public Set<String> deletedArtifactIds() {
    return deletedArtifactIds;
  }

  public void setDeletedArtifactIds(Set<String> deletedArtifactIds) {
    this.deletedArtifactIds =
        deletedArtifactIds == null ? new HashSet<>() : new HashSet<>(deletedArtifactIds);
  }

  @JsonProperty("transferToAgent")
  public Optional<String> transferToAgent() {
    return Optional.ofNullable(transferToAgent);
  }

  public void setTransferToAgent(@Nullable String transferToAgent) {
    this.transferToAgent = transferToAgent;
  }

  @JsonProperty("escalate")
  public Optional<Boolean> escalate() {
    return Optional.ofNullable(escalate);
  }

  public void setEscalate(@Nullable Boolean escalate) {
    this.escalate = escalate;
  }

  @JsonProperty("requestedAuthConfigs")
  public Map<String, Map<String, Object>> requestedAuthConfigs() {
    return requestedAuthConfigs;
  }

  public void setRequestedAuthConfigs(
      Map<String, ? extends Map<String, Object>> requestedAuthConfigs) {
    this.requestedAuthConfigs =
        requestedAuthConfigs == null
            ? new ConcurrentHashMap<>()
            : new ConcurrentHashMap<>(requestedAuthConfigs);
  }

  @JsonProperty("requestedToolConfirmations")
  public Map<String, ToolConfirmation> requestedToolConfirmations() {
    return requestedToolConfirmations;
  }

  public void setRequestedToolConfirmations(
      Map<String, ToolConfirmation> requestedToolConfirmations) {
    this.requestedToolConfirmations =
        requestedToolConfirmations == null
            ? new ConcurrentHashMap<>()
            : new ConcurrentHashMap<>(requestedToolConfirmations);
  }

  @JsonProperty("endOfAgent")
  @JsonInclude(JsonInclude.Include.NON_DEFAULT)
  public boolean endOfAgent() {
    return endOfAgent;
  }

  public void setEndOfAgent(boolean endOfAgent) {
    this.endOfAgent = endOfAgent;
  }

  /**
   * The checkpointed state of the authoring agent at this event, used for session resumability.
   * Only set by ADK workflow/agent machinery on resumable invocations.
   */
  @JsonProperty("agentState")
  public Optional<Map<String, Object>> agentState() {
    return Optional.ofNullable(agentState);
  }

  public void setAgentState(@Nullable Map<String, Object> agentState) {
    this.agentState = agentState;
  }

  @JsonProperty("compaction")
  public Optional<EventCompaction> compaction() {
    return Optional.ofNullable(compaction);
  }

  public void setCompaction(@Nullable EventCompaction compaction) {
    this.compaction = compaction;
  }

  /**
   * The successfully validated structured response set by the {@code set_model_response} tool.
   * Empty when the tool was not called or its arguments failed output-schema validation.
   */
  @JsonProperty("setModelResponse")
  public Optional<Object> setModelResponse() {
    return Optional.ofNullable(setModelResponse);
  }

  public void setSetModelResponse(@Nullable Object setModelResponse) {
    this.setModelResponse = setModelResponse;
  }

  /**
   * On a rewind event, the ID of the invocation to rewind before: the history from that invocation
   * up to the rewind event is dropped. ADK Java does not apply rewinds itself; the field exists for
   * runtimes that do, such as ADK Kotlin.
   */
  @JsonProperty("rewindBeforeInvocationId")
  public Optional<String> rewindBeforeInvocationId() {
    return Optional.ofNullable(rewindBeforeInvocationId);
  }

  public void setRewindBeforeInvocationId(@Nullable String rewindBeforeInvocationId) {
    this.rewindBeforeInvocationId = rewindBeforeInvocationId;
  }

  /**
   * For a workflow node, returns the routes this event selects; an edge is followed when it has one
   * of these routes. The value is optional because an empty list is still a routing decision that
   * selects no route, whereas an absent value means the event makes no routing decision. When
   * merging, an empty list replaces the existing routes, while an absent value keeps them.
   */
  @JsonProperty("route")
  public Optional<ImmutableList<Route>> route() {
    return Optional.ofNullable(route);
  }

  public void setRoute(@Nullable List<Route> route) {
    this.route = route == null ? null : ImmutableList.copyOf(route);
  }

  /** Returns a new builder for creating a {@link EventActions}. */
  public static Builder builder() {
    return new Builder();
  }

  /** Returns a builder initialized with the values of this {@link EventActions}. */
  public Builder toBuilder() {
    return new Builder()
        .skipSummarization(skipSummarization)
        .stateDelta(stateDelta())
        .artifactDelta(artifactDelta())
        .deletedArtifactIds(deletedArtifactIds())
        .transferToAgent(transferToAgent)
        .escalate(escalate)
        .requestedAuthConfigs(requestedAuthConfigs())
        .requestedToolConfirmations(requestedToolConfirmations())
        .endOfAgent(endOfAgent)
        .agentState(agentState)
        .compaction(compaction)
        .setModelResponse(setModelResponse)
        .rewindBeforeInvocationId(rewindBeforeInvocationId)
        .route(route);
  }

  // END_GENERATED_CODE: EventActions

  public void setSkipSummarization(boolean skipSummarization) {
    this.skipSummarization = skipSummarization;
  }

  /**
   * Replaces the state delta.
   *
   * @deprecated Update the map returned by {@link #stateDelta()} instead, and use {@link
   *     #removeStateByKey(String)} to remove a key.
   */
  @Deprecated
  public void setStateDelta(ConcurrentMap<String, Object> stateDelta) {
    this.stateDelta = stateDelta;
  }

  /**
   * Removes a key from the state delta.
   *
   * @param key The key to remove.
   */
  public void removeStateByKey(String key) {
    stateDelta.put(key, State.REMOVED);
  }

  /**
   * @deprecated Use {@link #endOfAgent()} instead.
   */
  @Deprecated
  public Optional<Boolean> endInvocation() {
    return endOfAgent ? Optional.of(true) : Optional.empty();
  }

  /**
   * @deprecated Use {@link #setEndOfAgent(boolean)} instead.
   */
  @Deprecated
  public void setEndInvocation(boolean endInvocation) {
    this.endOfAgent = endInvocation;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof EventActions that)) {
      return false;
    }
    return Objects.equals(skipSummarization, that.skipSummarization)
        && Objects.equals(stateDelta, that.stateDelta)
        && Objects.equals(artifactDelta, that.artifactDelta)
        && Objects.equals(deletedArtifactIds, that.deletedArtifactIds)
        && Objects.equals(transferToAgent, that.transferToAgent)
        && Objects.equals(escalate, that.escalate)
        && Objects.equals(requestedAuthConfigs, that.requestedAuthConfigs)
        && Objects.equals(requestedToolConfirmations, that.requestedToolConfirmations)
        && (endOfAgent == that.endOfAgent)
        && Objects.equals(agentState, that.agentState)
        && Objects.equals(compaction, that.compaction)
        && Objects.equals(setModelResponse, that.setModelResponse)
        && Objects.equals(rewindBeforeInvocationId, that.rewindBeforeInvocationId)
        && Objects.equals(route, that.route);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        skipSummarization,
        stateDelta,
        artifactDelta,
        deletedArtifactIds,
        transferToAgent,
        escalate,
        requestedAuthConfigs,
        requestedToolConfirmations,
        endOfAgent,
        agentState,
        compaction,
        setModelResponse,
        rewindBeforeInvocationId,
        route);
  }

  // BEGIN_GENERATED_CODE: EventActions.Builder
  // Do not edit, code generation overwrites it.
  /** Builder for {@link EventActions}. */
  public static class Builder {

    private @Nullable Boolean skipSummarization;
    private ConcurrentMap<String, Object> stateDelta = new ConcurrentHashMap<>();
    private ConcurrentMap<String, Integer> artifactDelta = new ConcurrentHashMap<>();
    private Set<String> deletedArtifactIds = new HashSet<>();
    private @Nullable String transferToAgent;
    private @Nullable Boolean escalate;
    private ConcurrentMap<String, Map<String, Object>> requestedAuthConfigs =
        new ConcurrentHashMap<>();
    private ConcurrentMap<String, ToolConfirmation> requestedToolConfirmations =
        new ConcurrentHashMap<>();
    private boolean endOfAgent = false;
    private @Nullable Map<String, Object> agentState;
    private @Nullable EventCompaction compaction;
    private @Nullable Object setModelResponse;
    private @Nullable String rewindBeforeInvocationId;
    private @Nullable ImmutableList<Route> route;

    @CanIgnoreReturnValue
    @JsonProperty("skipSummarization")
    public Builder skipSummarization(@Nullable Boolean skipSummarization) {
      this.skipSummarization = skipSummarization;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("artifactDelta")
    public Builder artifactDelta(@Nullable Map<String, Integer> artifactDelta) {
      this.artifactDelta =
          artifactDelta == null
              ? new ConcurrentHashMap<>()
              : new ConcurrentHashMap<>(artifactDelta);
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("deletedArtifactIds")
    public Builder deletedArtifactIds(@Nullable Set<String> deletedArtifactIds) {
      this.deletedArtifactIds =
          deletedArtifactIds == null ? new HashSet<>() : new HashSet<>(deletedArtifactIds);
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("transferToAgent")
    public Builder transferToAgent(@Nullable String transferToAgent) {
      this.transferToAgent = transferToAgent;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("escalate")
    public Builder escalate(@Nullable Boolean escalate) {
      this.escalate = escalate;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("requestedAuthConfigs")
    public Builder requestedAuthConfigs(
        @Nullable Map<String, ? extends Map<String, Object>> requestedAuthConfigs) {
      this.requestedAuthConfigs =
          requestedAuthConfigs == null
              ? new ConcurrentHashMap<>()
              : new ConcurrentHashMap<>(requestedAuthConfigs);
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("requestedToolConfirmations")
    public Builder requestedToolConfirmations(
        @Nullable Map<String, ToolConfirmation> requestedToolConfirmations) {
      this.requestedToolConfirmations =
          requestedToolConfirmations == null
              ? new ConcurrentHashMap<>()
              : new ConcurrentHashMap<>(requestedToolConfirmations);
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("endOfAgent")
    public Builder endOfAgent(boolean endOfAgent) {
      this.endOfAgent = endOfAgent;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("agentState")
    public Builder agentState(@Nullable Map<String, Object> agentState) {
      this.agentState = agentState;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("compaction")
    public Builder compaction(@Nullable EventCompaction compaction) {
      this.compaction = compaction;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("setModelResponse")
    public Builder setModelResponse(@Nullable Object setModelResponse) {
      this.setModelResponse = setModelResponse;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("rewindBeforeInvocationId")
    public Builder rewindBeforeInvocationId(@Nullable String rewindBeforeInvocationId) {
      this.rewindBeforeInvocationId = rewindBeforeInvocationId;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("route")
    @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
    public Builder route(@Nullable List<Route> route) {
      this.route = route == null ? null : ImmutableList.copyOf(route);
      return this;
    }

    public EventActions build() {
      EventActions built = new EventActions();
      built.skipSummarization = skipSummarization;
      built.stateDelta = stateDelta;
      built.artifactDelta = artifactDelta;
      built.deletedArtifactIds = deletedArtifactIds;
      built.transferToAgent = transferToAgent;
      built.escalate = escalate;
      built.requestedAuthConfigs = requestedAuthConfigs;
      built.requestedToolConfirmations = requestedToolConfirmations;
      built.endOfAgent = endOfAgent;
      built.agentState = agentState;
      built.compaction = compaction;
      built.setModelResponse = setModelResponse;
      built.rewindBeforeInvocationId = rewindBeforeInvocationId;
      built.route = route;
      return built;
    }

    // END_GENERATED_CODE: EventActions.Builder

    @CanIgnoreReturnValue
    @JsonProperty("stateDelta")
    public Builder stateDelta(@Nullable Map<String, Object> value) {
      this.stateDelta = new ConcurrentHashMap<>();
      if (value != null) {
        // Convert null values to State.REMOVED to avoid NPEs.
        value
            .entrySet()
            .forEach(entry -> {
              stateDelta.put(
                  entry.getKey(), Optional.ofNullable(entry.getValue()).orElse(State.REMOVED));
            });
      }
      return this;
    }

    /**
     * @deprecated Use {@link #endOfAgent(boolean)} instead.
     */
    @CanIgnoreReturnValue
    @JsonProperty("endInvocation")
    @Deprecated
    public Builder endInvocation(boolean endInvocation) {
      this.endOfAgent = endInvocation;
      return this;
    }

    @CanIgnoreReturnValue
    public Builder merge(EventActions other) {
      other.skipSummarization().ifPresent(this::skipSummarization);
      other.stateDelta().forEach((key, value) -> stateDelta.merge(key, value, Builder::deepMerge));
      this.artifactDelta.putAll(other.artifactDelta());
      this.deletedArtifactIds.addAll(other.deletedArtifactIds());
      other.transferToAgent().ifPresent(this::transferToAgent);
      other.escalate().ifPresent(this::escalate);
      this.requestedAuthConfigs.putAll(other.requestedAuthConfigs());
      this.requestedToolConfirmations.putAll(other.requestedToolConfirmations());
      this.endOfAgent = this.endOfAgent || other.endOfAgent();
      other.agentState().ifPresent(this::agentState);
      other.compaction().ifPresent(this::compaction);
      other.setModelResponse().ifPresent(this::setModelResponse);
      other.rewindBeforeInvocationId().ifPresent(this::rewindBeforeInvocationId);
      other.route().ifPresent(this::route);
      return this;
    }

    private static @Nullable Object deepMerge(@Nullable Object target, @Nullable Object source) {
      if (!(target instanceof Map) || !(source instanceof Map)) {
        // If one of them is not a map, the source value overwrites the target.
        return source;
      }

      Map<?, ?> targetMap = (Map<?, ?>) target;
      Map<?, ?> sourceMap = (Map<?, ?>) source;

      if (!targetMap.isEmpty() && !sourceMap.isEmpty()) {
        Object targetKey = targetMap.keySet().iterator().next();
        Object sourceKey = sourceMap.keySet().iterator().next();
        if (targetKey != null
            && sourceKey != null
            && !targetKey.getClass().equals(sourceKey.getClass())) {
          throw new IllegalArgumentException(
              String.format(
                  "Cannot merge maps with different key types: %s vs %s",
                  targetKey.getClass().getName(), sourceKey.getClass().getName()));
        }
      }

      // LinkedHashMap and put() preserve nested nulls that ConcurrentHashMap/Map.merge() reject.
      Map<Object, @Nullable Object> mergedMap = new LinkedHashMap<>(targetMap);
      for (Map.Entry<?, ?> entry : sourceMap.entrySet()) {
        Object key = entry.getKey();
        mergedMap.put(key, deepMerge(mergedMap.get(key), entry.getValue()));
      }
      return mergedMap;
    }
  }
}
