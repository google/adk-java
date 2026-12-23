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

package com.google.adk.tools;

import com.google.adk.agents.InvocationContext;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.artifacts.ListArtifactsResponse;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Stores the artifacts of an {@link AgentTool}'s nested run in the caller's session, as
 * adk-python's {@code ForwardingArtifactService} does.
 *
 * <p>The nested run's app, user and session ids are ignored, as its session is discarded. A saved
 * artifact is also recorded in the calling tool's artifact delta, as {@code
 * ToolContext.saveArtifact} records it.
 */
final class ForwardingArtifactService implements BaseArtifactService {

  private final ToolContext toolContext;
  private final BaseArtifactService delegate;

  ForwardingArtifactService(ToolContext toolContext, BaseArtifactService delegate) {
    this.toolContext = toolContext;
    this.delegate = delegate;
  }

  @Override
  public Single<Integer> saveArtifact(
      String appName, String userId, String sessionId, String filename, Part artifact) {
    InvocationContext caller = toolContext.invocationContext();
    return delegate
        .saveArtifact(caller.appName(), caller.userId(), caller.session().id(), filename, artifact)
        .doOnSuccess(version -> toolContext.actions().artifactDelta().put(filename, version));
  }

  @Override
  public Maybe<Part> loadArtifact(
      String appName, String userId, String sessionId, String filename, @Nullable Integer version) {
    InvocationContext caller = toolContext.invocationContext();
    return delegate.loadArtifact(
        caller.appName(), caller.userId(), caller.session().id(), filename, version);
  }

  @Override
  public Single<ListArtifactsResponse> listArtifactKeys(
      String appName, String userId, String sessionId) {
    InvocationContext caller = toolContext.invocationContext();
    return delegate.listArtifactKeys(caller.appName(), caller.userId(), caller.session().id());
  }

  @Override
  public Completable deleteArtifact(
      String appName, String userId, String sessionId, String filename) {
    InvocationContext caller = toolContext.invocationContext();
    return delegate.deleteArtifact(
        caller.appName(), caller.userId(), caller.session().id(), filename);
  }

  @Override
  public Single<ImmutableList<Integer>> listVersions(
      String appName, String userId, String sessionId, String filename) {
    InvocationContext caller = toolContext.invocationContext();
    return delegate.listVersions(
        caller.appName(), caller.userId(), caller.session().id(), filename);
  }

  @Override
  public Optional<String> gcsBucketName() {
    return delegate.gcsBucketName();
  }
}
