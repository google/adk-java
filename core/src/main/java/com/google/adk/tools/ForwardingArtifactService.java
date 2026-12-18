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

import static java.util.Comparator.naturalOrder;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores the artifacts of an {@link AgentTool}'s nested run in the caller's session, as
 * adk-python's {@code ForwardingArtifactService} does.
 *
 * <p>The nested run's app, user and session ids are ignored, as its session is discarded. A saved
 * artifact is also recorded in the calling tool's artifact delta, as {@code
 * ToolContext.saveArtifact} records it.
 */
final class ForwardingArtifactService implements BaseArtifactService {

  private static final Logger logger = LoggerFactory.getLogger(ForwardingArtifactService.class);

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

  /**
   * Forwards to the delegate's method, which may return a file reference that {@code loadArtifact}
   * would not, such as {@code GcsArtifactService}'s {@code gs://} URI. That method returns no
   * version, so the latest one listed is recorded in the artifact delta.
   */
  @Override
  public Single<Part> saveAndReloadArtifact(
      String appName, String userId, String sessionId, String filename, Part artifact) {
    InvocationContext caller = toolContext.invocationContext();
    return delegate
        .saveAndReloadArtifact(
            caller.appName(), caller.userId(), caller.session().id(), filename, artifact)
        .flatMap(saved -> recordLatestVersion(filename).andThen(Single.just(saved)));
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

  private Completable recordLatestVersion(String filename) {
    // The file is saved by now, so failing to list its versions only leaves it out of the delta.
    return Single.defer(() -> listVersions("", "", "", filename))
        .doOnSuccess(
            versions ->
                versions.stream()
                    .max(naturalOrder())
                    .ifPresent(
                        version -> toolContext.actions().artifactDelta().put(filename, version)))
        .doOnError(
            error ->
                // The exception message can contain the file name, so log only the type.
                logger.warn(
                    "Saved an artifact but could not list its versions ({}).",
                    error.getClass().getSimpleName()))
        .ignoreElement()
        .onErrorComplete();
  }
}
