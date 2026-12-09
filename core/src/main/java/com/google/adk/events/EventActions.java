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
import com.google.adk.annotations.Experimental;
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

/** Represents the actions attached to an event. */
@JsonDeserialize(builder = EventActions.Builder.class)
public class EventActions extends JsonBaseModel {

  private @Nullable Boolean skipSummarization;
  private ConcurrentMap<String, Object> stateDelta;
  private ConcurrentMap<String, Integer> artifactDelta;
  private Set<String> deletedArtifactIds;
  private @Nullable String transferToAgent;
  private @Nullable Boolean escalate;
  private ConcurrentMap<String, Map<String, Object>> requestedAuthConfigs;
  private ConcurrentMap<String, ToolConfirmation> requestedToolConfirmations;
  private boolean endOfAgent;
  private @Nullable Map<String, Object> agentState;
  private @Nullable EventCompaction compaction;
  private @Nullable Object setModelResponse;
  private @Nullable String rewindBeforeInvocationId;
  private @Nullable ImmutableList<Route> route;

  /** Default constructor for Jackson. */
  public EventActions() {
    this.stateDelta = new ConcurrentHashMap<>();
    this.artifactDelta = new ConcurrentHashMap<>();
    this.deletedArtifactIds = new HashSet<>();
    this.requestedAuthConfigs = new ConcurrentHashMap<>();
    this.requestedToolConfirmations = new ConcurrentHashMap<>();
    this.endOfAgent = false;
  }

  private EventActions(Builder builder) {
    this.skipSummarization = builder.skipSummarization;
    this.stateDelta = builder.stateDelta;
    this.artifactDelta = builder.artifactDelta;
    this.deletedArtifactIds = builder.deletedArtifactIds;
    this.transferToAgent = builder.transferToAgent;
    this.escalate = builder.escalate;
    this.requestedAuthConfigs = builder.requestedAuthConfigs;
    this.requestedToolConfirmations = builder.requestedToolConfirmations;
    this.endOfAgent = builder.endOfAgent;
    this.agentState = builder.agentState;
    this.compaction = builder.compaction;
    this.setModelResponse = builder.setModelResponse;
    this.rewindBeforeInvocationId = builder.rewindBeforeInvocationId;
    this.route = builder.route;
  }

  @JsonProperty("skipSummarization")
  public Optional<Boolean> skipSummarization() {
    return Optional.ofNullable(skipSummarization);
  }

  public void setSkipSummarization(@Nullable Boolean skipSummarization) {
    this.skipSummarization = skipSummarization;
  }

  public void setSkipSummarization(boolean skipSummarization) {
    this.skipSummarization = skipSummarization;
  }

  @JsonProperty("stateDelta")
  public Map<String, Object> stateDelta() {
    return stateDelta;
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

  @JsonProperty("artifactDelta")
  public Map<String, Integer> artifactDelta() {
    return artifactDelta;
  }

  public void setArtifactDelta(Map<String, Integer> artifactDelta) {
    this.artifactDelta = new ConcurrentHashMap<>(artifactDelta);
  }

  @JsonProperty("deletedArtifactIds")
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public Set<String> deletedArtifactIds() {
    return deletedArtifactIds;
  }

  public void setDeletedArtifactIds(Set<String> deletedArtifactIds) {
    this.deletedArtifactIds = deletedArtifactIds;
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
    if (requestedAuthConfigs == null) {
      this.requestedAuthConfigs = new ConcurrentHashMap<>();
    } else {
      this.requestedAuthConfigs = new ConcurrentHashMap<>(requestedAuthConfigs);
    }
  }

  @JsonProperty("requestedToolConfirmations")
  public Map<String, ToolConfirmation> requestedToolConfirmations() {
    return requestedToolConfirmations;
  }

  public void setRequestedToolConfirmations(
      Map<String, ToolConfirmation> requestedToolConfirmations) {
    if (requestedToolConfirmations == null) {
      this.requestedToolConfirmations = new ConcurrentHashMap<>();
    } else {
      this.requestedToolConfirmations = new ConcurrentHashMap<>(requestedToolConfirmations);
    }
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
  @Experimental
  @JsonProperty("route")
  public Optional<ImmutableList<Route>> route() {
    return Optional.ofNullable(route);
  }

  @Experimental
  public void setRoute(@Nullable List<Route> route) {
    this.route = route == null ? null : ImmutableList.copyOf(route);
  }

  public static Builder builder() {
    return new Builder();
  }

  public Builder toBuilder() {
    return new Builder(this);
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

  /** Builder for {@link EventActions}. */
  public static class Builder {
    private @Nullable Boolean skipSummarization;
    private ConcurrentMap<String, Object> stateDelta;
    private ConcurrentMap<String, Integer> artifactDelta;
    private Set<String> deletedArtifactIds;
    private @Nullable String transferToAgent;
    private @Nullable Boolean escalate;
    private ConcurrentMap<String, Map<String, Object>> requestedAuthConfigs;
    private ConcurrentMap<String, ToolConfirmation> requestedToolConfirmations;
    private boolean endOfAgent = false;
    private @Nullable Map<String, Object> agentState;
    private @Nullable EventCompaction compaction;
    private @Nullable Object setModelResponse;
    private @Nullable String rewindBeforeInvocationId;
    private @Nullable ImmutableList<Route> route;

    public Builder() {
      this.stateDelta = new ConcurrentHashMap<>();
      this.artifactDelta = new ConcurrentHashMap<>();
      this.deletedArtifactIds = new HashSet<>();
      this.requestedAuthConfigs = new ConcurrentHashMap<>();
      this.requestedToolConfirmations = new ConcurrentHashMap<>();
    }

    private Builder(EventActions eventActions) {
      this.skipSummarization = eventActions.skipSummarization;
      this.stateDelta = new ConcurrentHashMap<>(eventActions.stateDelta());
      this.artifactDelta = new ConcurrentHashMap<>(eventActions.artifactDelta());
      this.deletedArtifactIds = new HashSet<>(eventActions.deletedArtifactIds());
      this.transferToAgent = eventActions.transferToAgent;
      this.escalate = eventActions.escalate;
      this.requestedAuthConfigs = new ConcurrentHashMap<>(eventActions.requestedAuthConfigs());
      this.requestedToolConfirmations =
          new ConcurrentHashMap<>(eventActions.requestedToolConfirmations());
      this.endOfAgent = eventActions.endOfAgent;
      this.agentState = eventActions.agentState;
      this.compaction = eventActions.compaction;
      this.setModelResponse = eventActions.setModelResponse;
      this.rewindBeforeInvocationId = eventActions.rewindBeforeInvocationId;
      this.route = eventActions.route;
    }

    @CanIgnoreReturnValue
    @JsonProperty("skipSummarization")
    public Builder skipSummarization(@Nullable Boolean skipSummarization) {
      this.skipSummarization = skipSummarization;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("stateDelta")
    public Builder stateDelta(@Nullable Map<String, Object> value) {
      this.stateDelta = new ConcurrentHashMap<>();
      if (value != null) {
        // Convert null values to State.REMOVED to avoid NPEs.
        value
            .entrySet()
            .forEach(
                entry -> {
                  stateDelta.put(
                      entry.getKey(), Optional.ofNullable(entry.getValue()).orElse(State.REMOVED));
                });
      }
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("artifactDelta")
    public Builder artifactDelta(@Nullable Map<String, Integer> value) {
      if (value == null) {
        this.artifactDelta = new ConcurrentHashMap<>();
      } else {
        this.artifactDelta = new ConcurrentHashMap<>(value);
      }
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("deletedArtifactIds")
    public Builder deletedArtifactIds(Set<String> value) {
      this.deletedArtifactIds = value;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("transferToAgent")
    public Builder transferToAgent(@Nullable String agentId) {
      this.transferToAgent = agentId;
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
        @Nullable Map<String, ? extends Map<String, Object>> value) {
      if (value == null) {
        this.requestedAuthConfigs = new ConcurrentHashMap<>();
      } else {
        this.requestedAuthConfigs = new ConcurrentHashMap<>(value);
      }
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("requestedToolConfirmations")
    public Builder requestedToolConfirmations(@Nullable Map<String, ToolConfirmation> value) {
      if (value == null) {
        this.requestedToolConfirmations = new ConcurrentHashMap<>();
      } else {
        this.requestedToolConfirmations = new ConcurrentHashMap<>(value);
      }
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("endOfAgent")
    public Builder endOfAgent(boolean endOfAgent) {
      this.endOfAgent = endOfAgent;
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
    @JsonProperty("agentState")
    public Builder agentState(@Nullable Map<String, Object> agentState) {
      this.agentState = agentState;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("compaction")
    public Builder compaction(@Nullable EventCompaction value) {
      this.compaction = value;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("setModelResponse")
    public Builder setModelResponse(@Nullable Object value) {
      this.setModelResponse = value;
      return this;
    }

    @CanIgnoreReturnValue
    @JsonProperty("rewindBeforeInvocationId")
    public Builder rewindBeforeInvocationId(@Nullable String value) {
      this.rewindBeforeInvocationId = value;
      return this;
    }

    // ADK Python writes a single route as a bare value rather than a one-element list.
    @Experimental
    @CanIgnoreReturnValue
    @JsonProperty("route")
    @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
    public Builder route(@Nullable List<Route> value) {
      this.route = value == null ? null : ImmutableList.copyOf(value);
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

    public EventActions build() {
      return new EventActions(this);
    }
  }
}
