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
package com.google.adk.artifacts;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link InMemoryArtifactService}. */
@RunWith(JUnit4.class)
public class InMemoryArtifactServiceTest {

  private static final String APP_NAME = "test-app";
  private static final String USER_ID = "test-user";
  private static final String SESSION_ID = "test-session";
  private static final String FILENAME = "test-file.txt";
  private static final String USER_FILENAME = "user:config.json";
  private static final String SESSION_A = "session-A";
  private static final String SESSION_B = "session-B";

  private InMemoryArtifactService service;

  @Before
  public void setUp() {
    service = new InMemoryArtifactService();
  }

  @Test
  public void saveArtifact_savesAndReturnsVersion() {
    Part artifact = Part.fromBytes(new byte[] {1, 2, 3}, "text/plain");
    int version =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME, artifact).blockingGet();
    assertThat(version).isEqualTo(0);
  }

  @Test
  public void loadArtifact_loadsLatest() {
    Part artifact1 = Part.fromBytes(new byte[] {1}, "text/plain");
    Part artifact2 = Part.fromBytes(new byte[] {1, 2}, "text/plain");
    var unused1 =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME, artifact1).blockingGet();
    var unused2 =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME, artifact2).blockingGet();
    Optional<Part> result =
        asOptional(service.loadArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME));
    assertThat(result).hasValue(artifact2);
  }

  @Test
  public void saveAndReloadArtifact_reloadsArtifact() {
    Part artifact = Part.fromBytes(new byte[] {1, 2, 3}, "text/plain");
    Optional<Part> result =
        asOptional(
            service.saveAndReloadArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME, artifact));
    assertThat(result).hasValue(artifact);
  }

  @Test
  public void save_userNamespace_visibleAcrossSessions() {
    // "user:"-prefixed filenames are documented/tested (GcsArtifactServiceTest) as living in a
    // session-independent namespace: GcsArtifactService.getBlobPrefix special-cases
    // fileHasUserNamespace(filename) to build "appName/userId/user/filename/" (no sessionId
    // segment at all). InMemoryArtifactService must mirror that: a "user:" artifact saved in one
    // session has to be readable from a different session for the same app/user.
    Part artifact = Part.fromBytes(new byte[] {9, 9, 9}, "application/json");

    var unused =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME, artifact).blockingGet();

    Optional<Part> resultFromOtherSession =
        asOptional(service.loadArtifact(APP_NAME, USER_ID, SESSION_B, USER_FILENAME));

    assertThat(resultFromOtherSession).hasValue(artifact);
  }

  @Test
  public void load_nonNamespacedFilename_notVisibleAcrossSessions() {
    // Regression guard: the user-namespace fix must not make every artifact global. A
    // non-prefixed filename saved in one session must remain invisible from a different session,
    // exactly as before the fix.
    Part artifact = Part.fromBytes(new byte[] {1, 2, 3}, "text/plain");

    var unused =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_A, FILENAME, artifact).blockingGet();

    Optional<Part> resultFromOtherSession =
        asOptional(service.loadArtifact(APP_NAME, USER_ID, SESSION_B, FILENAME));

    assertThat(resultFromOtherSession).isEmpty();
  }

  @Test
  public void listArtifactKeys_userNamespace_visibleAcrossSessions() {
    Part artifact = Part.fromBytes(new byte[] {9, 9, 9}, "application/json");

    var unused =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME, artifact).blockingGet();

    ListArtifactsResponse response =
        service.listArtifactKeys(APP_NAME, USER_ID, SESSION_B).blockingGet();

    assertThat(response.filenames()).contains(USER_FILENAME);
  }

  @Test
  public void listVersions_userNamespace_visibleAcrossSessions() {
    Part artifact1 = Part.fromBytes(new byte[] {1}, "application/json");
    Part artifact2 = Part.fromBytes(new byte[] {1, 2}, "application/json");

    var unused1 =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME, artifact1).blockingGet();
    var unused2 =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME, artifact2).blockingGet();

    ImmutableList<Integer> versions =
        service.listVersions(APP_NAME, USER_ID, SESSION_B, USER_FILENAME).blockingGet();

    assertThat(versions).containsExactly(0, 1).inOrder();
  }

  @Test
  public void deleteArtifact_userNamespace_removesAcrossSessions() {
    Part artifact = Part.fromBytes(new byte[] {9, 9, 9}, "application/json");

    var unused =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME, artifact).blockingGet();

    service.deleteArtifact(APP_NAME, USER_ID, SESSION_B, USER_FILENAME).blockingAwait();

    Optional<Part> resultFromOriginalSession =
        asOptional(service.loadArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME));

    assertThat(resultFromOriginalSession).isEmpty();
  }

  @Test
  public void listArtifactKeys_failedUserNamespaceLoad_doesNotCreatePhantomKey() {
    Optional<Part> missing =
        asOptional(service.loadArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME));

    assertThat(missing).isEmpty();

    ListArtifactsResponse response =
        service.listArtifactKeys(APP_NAME, USER_ID, SESSION_B).blockingGet();

    assertThat(response.filenames()).isEmpty();
  }

  @Test
  public void listArtifactKeys_nullSessionId_listsUserNamespaceArtifactsWithoutNpe() {
    Part artifact = Part.fromBytes(new byte[] {9, 9, 9}, "application/json");
    var unused =
        service.saveArtifact(APP_NAME, USER_ID, SESSION_A, USER_FILENAME, artifact).blockingGet();

    ListArtifactsResponse response =
        service.listArtifactKeys(APP_NAME, USER_ID, null).blockingGet();

    assertThat(response.filenames()).containsExactly(USER_FILENAME);
  }

  @Test
  public void readAndDelete_nullFilename_handlesGracefullyWithoutNpe() {
    assertThat(asOptional(service.loadArtifact(APP_NAME, USER_ID, SESSION_ID, null))).isEmpty();
    assertThat(service.listVersions(APP_NAME, USER_ID, SESSION_ID, null).blockingGet()).isEmpty();
    service.deleteArtifact(APP_NAME, USER_ID, SESSION_ID, null).blockingAwait();
  }

  @Test
  public void saveArtifact_concurrentAccess_isThreadSafe() throws Exception {
    int threadCount = 16;
    int writesPerThread = 50;
    CyclicBarrier startBarrier = new CyclicBarrier(threadCount);
    ExecutorService executor = Executors.newFixedThreadPool(threadCount);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < threadCount; t++) {
        final int threadId = t;
        futures.add(
            executor.submit(
                () -> {
                  startBarrier.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < writesPerThread; i++) {
                    String filename = "file_" + (i % 5) + ".txt";
                    Part part =
                        Part.fromBytes(new byte[] {(byte) threadId, (byte) i}, "text/plain");
                    var unused =
                        service
                            .saveArtifact(
                                APP_NAME, USER_ID, "session_" + (threadId % 3), filename, part)
                            .blockingGet();
                  }
                  return null;
                }));
      }

      for (Future<?> future : futures) {
        future.get(5, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
    }

    ImmutableList<String> expectedFilenames =
        ImmutableList.of("file_0.txt", "file_1.txt", "file_2.txt", "file_3.txt", "file_4.txt");
    int[] expectedCountsBySession = {60, 50, 50};
    for (int s = 0; s < expectedCountsBySession.length; s++) {
      String sessionId = "session_" + s;
      ListArtifactsResponse keysResponse =
          service.listArtifactKeys(APP_NAME, USER_ID, sessionId).blockingGet();
      assertThat(keysResponse.filenames()).containsExactlyElementsIn(expectedFilenames).inOrder();

      ImmutableList<Integer> expectedVersions =
          IntStream.range(0, expectedCountsBySession[s]).boxed().collect(toImmutableList());
      for (String filename : expectedFilenames) {
        ImmutableList<Integer> versions =
            service.listVersions(APP_NAME, USER_ID, sessionId, filename).blockingGet();
        assertThat(versions).containsExactlyElementsIn(expectedVersions).inOrder();
      }
    }
  }

  @Test
  public void saveArtifact_concurrentAppendsToSameFile_preservesDistinctMonotonicVersions()
      throws Exception {
    int threadCount = 16;
    int writesPerThread = 200;
    int totalWrites = threadCount * writesPerThread;
    CyclicBarrier startBarrier = new CyclicBarrier(threadCount);
    ExecutorService executor = Executors.newFixedThreadPool(threadCount);
    List<Integer> assignedVersions = new ArrayList<>(totalWrites);
    try {
      List<Future<List<Integer>>> futures = new ArrayList<>();
      for (int t = 0; t < threadCount; t++) {
        final int threadId = t;
        futures.add(
            executor.submit(
                () -> {
                  startBarrier.await(5, TimeUnit.SECONDS);
                  List<Integer> threadVersions = new ArrayList<>(writesPerThread);
                  for (int i = 0; i < writesPerThread; i++) {
                    Part part =
                        Part.fromBytes(new byte[] {(byte) threadId, (byte) i}, "text/plain");
                    threadVersions.add(
                        service
                            .saveArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME, part)
                            .blockingGet());
                  }
                  return threadVersions;
                }));
      }

      for (Future<List<Integer>> future : futures) {
        assignedVersions.addAll(future.get(10, TimeUnit.SECONDS));
      }
    } finally {
      executor.shutdownNow();
    }

    ImmutableList<Integer> expectedVersions =
        IntStream.range(0, totalWrites).boxed().collect(toImmutableList());
    assertThat(assignedVersions).containsExactlyElementsIn(expectedVersions);

    ImmutableList<Integer> listedVersions =
        service.listVersions(APP_NAME, USER_ID, SESSION_ID, FILENAME).blockingGet();
    assertThat(listedVersions).containsExactlyElementsIn(expectedVersions).inOrder();
  }

  @Test
  public void concurrentMixedOperations_readsAndDeletesWithSaves_remainConsistent()
      throws Exception {
    int writerThreads = 4;
    int readerThreads = 4;
    int deleterThreads = 2;
    int totalThreads = writerThreads + readerThreads + deleterThreads;
    int iterations = 150;
    CyclicBarrier startBarrier = new CyclicBarrier(totalThreads);
    ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int w = 0; w < writerThreads; w++) {
        final int writerId = w;
        futures.add(
            executor.submit(
                () -> {
                  startBarrier.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < iterations; i++) {
                    String filename = "stable_" + (i % 4) + ".txt";
                    Part part =
                        Part.fromBytes(new byte[] {(byte) writerId, (byte) i}, "text/plain");
                    var unused1 =
                        service
                            .saveArtifact(APP_NAME, USER_ID, SESSION_ID, filename, part)
                            .blockingGet();
                    var unused2 =
                        service
                            .saveArtifact(APP_NAME, USER_ID, SESSION_ID, "ephemeral.txt", part)
                            .blockingGet();
                  }
                  return null;
                }));
      }

      for (int r = 0; r < readerThreads; r++) {
        futures.add(
            executor.submit(
                () -> {
                  startBarrier.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < iterations; i++) {
                    ListArtifactsResponse response =
                        service.listArtifactKeys(APP_NAME, USER_ID, SESSION_ID).blockingGet();
                    for (String key : response.filenames()) {
                      if (key.startsWith("stable_")) {
                        // Without deletes on stable keys, publishing must never expose an empty
                        // version list.
                        assertThat(
                                service
                                    .listVersions(APP_NAME, USER_ID, SESSION_ID, key)
                                    .blockingGet())
                            .isNotEmpty();
                        assertThat(
                                asOptional(
                                    service.loadArtifact(APP_NAME, USER_ID, SESSION_ID, key)))
                            .isPresent();
                      } else {
                        var unusedVersions =
                            service.listVersions(APP_NAME, USER_ID, SESSION_ID, key).blockingGet();
                        var unusedPart =
                            asOptional(service.loadArtifact(APP_NAME, USER_ID, SESSION_ID, key));
                      }
                    }
                  }
                  return null;
                }));
      }

      for (int d = 0; d < deleterThreads; d++) {
        futures.add(
            executor.submit(
                () -> {
                  startBarrier.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < iterations; i++) {
                    service.deleteArtifact(APP_NAME, USER_ID, SESSION_ID, "ephemeral.txt")
                        .blockingAwait();
                  }
                  return null;
                }));
      }

      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void saveAndReloadArtifact_concurrentWithDeletes_returnsSavedArtifact() throws Exception {
    int saverThreads = 4;
    int deleterThreads = 2;
    int totalThreads = saverThreads + deleterThreads;
    int iterations = 150;
    CyclicBarrier startBarrier = new CyclicBarrier(totalThreads);
    ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int s = 0; s < saverThreads; s++) {
        final int saverId = s;
        futures.add(
            executor.submit(
                () -> {
                  startBarrier.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < iterations; i++) {
                    Part part =
                        Part.fromBytes(new byte[] {(byte) saverId, (byte) i}, "text/plain");
                    Part reloaded =
                        service
                            .saveAndReloadArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME, part)
                            .blockingGet();
                    assertThat(reloaded).isEqualTo(part);
                  }
                  return null;
                }));
      }

      for (int d = 0; d < deleterThreads; d++) {
        futures.add(
            executor.submit(
                () -> {
                  startBarrier.await(5, TimeUnit.SECONDS);
                  for (int i = 0; i < iterations; i++) {
                    service.deleteArtifact(APP_NAME, USER_ID, SESSION_ID, FILENAME).blockingAwait();
                  }
                  return null;
                }));
      }

      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
    }
  }

  private static <T> Optional<T> asOptional(Maybe<T> maybe) {
    return maybe.map(Optional::of).defaultIfEmpty(Optional.empty()).blockingGet();
  }

  private static <T> Optional<T> asOptional(Single<T> single) {
    return Optional.of(single.blockingGet());
  }
}
