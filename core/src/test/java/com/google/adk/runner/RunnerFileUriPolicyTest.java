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

package com.google.adk.runner;

import static com.google.adk.testing.ResumabilityTestUtils.functionResponseContent;
import static com.google.adk.testing.ResumabilityTestUtils.newSession;
import static com.google.adk.testing.ResumabilityTestUtils.pauseThenSay;
import static com.google.adk.testing.ResumabilityTestUtils.pausingAgent;
import static com.google.adk.testing.ResumabilityTestUtils.resumableRunner;
import static com.google.adk.testing.ResumabilityTestUtils.runTurn;
import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.apps.App;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.artifacts.ListArtifactsResponse;
import com.google.adk.events.Event;
import com.google.adk.models.DisallowedFileUriException;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.models.LlmRequest;
import com.google.adk.plugins.BasePlugin;
import com.google.adk.plugins.SaveFilesAsArtifactsPlugin;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.AgentTool;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** What file URIs reach the model through {@link Runner}, under its file URI policy. */
@RunWith(JUnit4.class)
public final class RunnerFileUriPolicyTest {

  private static final String APP = "app";
  private static final String USER = "user";
  private static final String SECRET_URI = "gs://victim-bucket/salaries.csv";

  private final TestLlm llm =
      createTestLlm(createLlmResponse(Content.fromParts(Part.fromText("ok"))));
  private final LlmAgent agent = LlmAgent.builder().name("assistant").model(llm).build();

  @Test
  public void newMessage_fileUriDoesNotReachTheModelByDefault() {
    Runner runner = runner(App.builder().name(APP).rootAgent(agent).build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(Part.fromText("Summarize this file"), filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void laterTurn_fileUriStoredInTheSessionDoesNotReachTheModel() {
    Runner runner = runner(App.builder().name(APP).rootAgent(agent).build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    run(runner, session, message(filePart(SECRET_URI)));

    run(runner, session, message(Part.fromText("And what else?")));

    assertThat(llm.getRequests()).hasSize(2);
    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void agentAuthoredFileUri_reachesTheModelByDefault() {
    Runner runner = runner(App.builder().name(APP).rootAgent(agent).build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Event seeded =
        Event.builder()
            .id("seeded")
            .author(agent.name())
            .content(Content.builder().role("model").parts(filePart(SECRET_URI)).build())
            .build();
    var unused = runner.sessionService().appendEvent(session, seeded).blockingGet();

    run(runner, session, message(Part.fromText("What did you read?")));

    assertThat(fileUris(llm.getLastRequest())).containsExactly(SECRET_URI);
  }

  @Test
  public void checkAllContent_agentAuthoredFileUriDoesNotReachTheModel() {
    Runner runner =
        runner(
            App.builder()
                .name(APP)
                .rootAgent(agent)
                .fileUriPolicy(FileUriPolicy.builder().checkAllContent().build())
                .build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Event seeded =
        Event.builder()
            .id("seeded")
            .author(agent.name())
            .content(Content.builder().role("model").parts(filePart(SECRET_URI)).build())
            .build();
    var unused = runner.sessionService().appendEvent(session, seeded).blockingGet();

    run(runner, session, message(Part.fromText("What did you read?")));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void appPolicy_admitsItsPrefixes() {
    Runner runner =
        runner(
            App.builder()
                .name(APP)
                .rootAgent(agent)
                .fileUriPolicy(FileUriPolicy.allowPrefixes("gs://victim-bucket/"))
                .build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).containsExactly(SECRET_URI);
  }

  @Test
  public void runnerPolicy_replacesTheAppPolicy() {
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .fileUriPolicy(FileUriPolicy.allowPrefixes("gs://victim-bucket/"))
                    .build())
            .fileUriPolicy(FileUriPolicy.denyAll())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void beforeModelCallback_resolvesTheCallersUriIntoBytes() {
    LlmAgent resolves =
        LlmAgent.builder()
            .name("assistant")
            .model(llm)
            .beforeModelCallback((callbackContext, request) -> {
              request.contents(
                  request.build().contents().stream()
                      .map(content ->
                          content.toBuilder()
                              .parts(
                                  content.parts().orElse(ImmutableList.of()).stream()
                                      .map(part ->
                                          part.fileData().isPresent()
                                              ? Part.fromBytes("a,b".getBytes(UTF_8), "text/csv")
                                              : part)
                                      .collect(toImmutableList()))
                              .build())
                      .collect(toImmutableList()));
              return Maybe.empty();
            })
            .build();
    Runner runner = runner(App.builder().name(APP).rootAgent(resolves).build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    String ownReference =
        String.format(
            "artifact://apps/%s/users/%s/sessions/%s/artifacts/report.csv/versions/0",
            APP, USER, session.id());

    run(runner, session, message(Part.fromUri(ownReference, "text/csv")));

    assertThat(
            llm.getLastRequest().contents().stream()
                .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                .filter(part -> part.inlineData().isPresent()))
        .hasSize(1);
  }

  @Test
  public void checkAllContent_fileUriABeforeModelCallbackAddsIsChecked() {
    LlmAgent addsFile =
        LlmAgent.builder()
            .name("assistant")
            .model(llm)
            .beforeModelCallback((callbackContext, request) -> {
              request.contents(
                  ImmutableList.<Content>builder()
                      .addAll(request.build().contents())
                      .add(message(filePart(SECRET_URI)))
                      .build());
              return Maybe.empty();
            })
            .build();
    Runner runner =
        runner(
            App.builder()
                .name(APP)
                .rootAgent(addsFile)
                .fileUriPolicy(FileUriPolicy.builder().checkAllContent().build())
                .build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(Part.fromText("hi")));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void agentTool_nestedRunInheritsThePolicy() {
    TestLlm childLlm = createTestLlm(createLlmResponse(Content.fromParts(Part.fromText("done"))));
    LlmAgent child =
        LlmAgent.builder()
            .name("child")
            .model(childLlm)
            .beforeModelCallback((callbackContext, request) -> {
              request.contents(ImmutableList.of(message(filePart(SECRET_URI))));
              return Maybe.empty();
            })
            .build();
    TestLlm parentLlm =
        createTestLlm(
            createFunctionCallLlmResponse("call", "child", ImmutableMap.of("request", "go")),
            createLlmResponse(Content.fromParts(Part.fromText("ok"))));
    LlmAgent parent =
        LlmAgent.builder().name("parent").model(parentLlm).tools(AgentTool.create(child)).build();
    Runner runner =
        runner(
            App.builder()
                .name(APP)
                .rootAgent(parent)
                .fileUriPolicy(FileUriPolicy.builder().checkAllContent().build())
                .build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(Part.fromText("delegate")));

    // At the runner's default the child's own URI would pass; the parent's policy removes it.
    assertThat(fileUris(childLlm.getLastRequest())).isEmpty();
  }

  @Test
  public void reject_failsTheTurnAndLaterTextTurnsStillReachTheModel() {
    Runner runner =
        runner(
            App.builder()
                .name(APP)
                .rootAgent(agent)
                .fileUriPolicy(
                    FileUriPolicy.builder()
                        .onDisallowed(FileUriPolicy.DisallowedAction.REJECT)
                        .build())
                .build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    Content withFile = message(filePart(SECRET_URI));

    assertThrows(DisallowedFileUriException.class, () -> run(runner, session, withFile));
    run(runner, session, message(Part.fromText("And now just text")));

    assertThat(llm.getRequests()).hasSize(1);
    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void defaultPolicy_uriStoredBeforeTheFixIsLeftAsItWas() {
    InMemorySessionService sessions = new InMemorySessionService();
    Runner runner =
        Runner.builder()
            .app(App.builder().name(APP).rootAgent(agent).build())
            .sessionService(sessions)
            .build();
    Session session = sessions.createSession(APP, USER).blockingGet();
    // Stored before the policy existed, as a 1.16 session would hold it.
    var unused =
        sessions
            .appendEvent(
                session,
                Event.builder()
                    .id("old")
                    .author("user")
                    .content(message(filePart(SECRET_URI)))
                    .build())
            .blockingGet();

    run(runner, session, message(Part.fromText("And what else?")));

    assertThat(fileUris(llm.getLastRequest())).containsExactly(SECRET_URI);
  }

  @Test
  public void checkAllContent_uriStoredBeforeTheFixDoesNotReachTheModel() {
    InMemorySessionService sessions = new InMemorySessionService();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .fileUriPolicy(FileUriPolicy.builder().checkAllContent().build())
                    .build())
            .sessionService(sessions)
            .build();
    Session session = sessions.createSession(APP, USER).blockingGet();
    var unused =
        sessions
            .appendEvent(
                session,
                Event.builder()
                    .id("old")
                    .author("user")
                    .content(message(filePart(SECRET_URI)))
                    .build())
            .blockingGet();

    run(runner, session, message(Part.fromText("And what else?")));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void checkAllContent_reject_storedUriDoesNotFailLaterTurns() {
    InMemorySessionService sessions = new InMemorySessionService();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .fileUriPolicy(
                        FileUriPolicy.builder()
                            .onDisallowed(FileUriPolicy.DisallowedAction.REJECT)
                            .checkAllContent()
                            .build())
                    .build())
            .sessionService(sessions)
            .build();
    Session session = sessions.createSession(APP, USER).blockingGet();
    var unused =
        sessions
            .appendEvent(
                session,
                Event.builder()
                    .id("old")
                    .author("user")
                    .content(message(filePart(SECRET_URI)))
                    .build())
            .blockingGet();

    run(runner, session, message(Part.fromText("And now just text")));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void drop_messageWithOnlyDisallowedFilesFailsWithoutStoringOrCallingTheModel() {
    Runner runner =
        runner(
            App.builder()
                .name(APP)
                .rootAgent(agent)
                .fileUriPolicy(
                    FileUriPolicy.builder()
                        .onDisallowed(FileUriPolicy.DisallowedAction.DROP)
                        .build())
                .build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Content onlyFile = message(filePart(SECRET_URI));

    assertThrows(IllegalArgumentException.class, () -> run(runner, session, onlyFile));

    assertThat(llm.getRequests()).isEmpty();
    assertThat(
            runner
                .sessionService()
                .getSession(APP, USER, session.id(), Optional.empty())
                .blockingGet()
                .immutableEvents())
        .isEmpty();
  }

  @Test
  public void onUserMessageCallback_checkAllContent_replacedMessageIsChecked() {
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .fileUriPolicy(FileUriPolicy.builder().checkAllContent().build())
                    .plugins(
                        new BasePlugin("rewrite") {
                          @Override
                          public Maybe<Content> onUserMessageCallback(
                              InvocationContext context, Content message) {
                            return Maybe.just(
                                message(Part.fromText("rewritten"), filePart(SECRET_URI)));
                          }
                        })
                    .build())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(Part.fromText("hi")));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void onUserMessageCallback_seesTheCheckedMessage() {
    List<Content> seen = new ArrayList<>();
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .plugins(
                        new BasePlugin("record") {
                          @Override
                          public Maybe<Content> onUserMessageCallback(
                              InvocationContext context, Content message) {
                            seen.add(message);
                            return Maybe.empty();
                          }
                        })
                    .build())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(Part.fromText("hi"), filePart(SECRET_URI)));

    assertThat(seen).hasSize(1);
    assertThat(seen.get(0).parts().get().stream().map(Part::fileData).flatMap(Optional::stream))
        .isEmpty();
  }

  @Test
  public void onUserMessageCallback_resumedAnswer_seesTheCheckedMessage() {
    List<Content> seen = new ArrayList<>();
    BasePlugin recorder =
        new BasePlugin("record") {
          @Override
          public Maybe<Content> onUserMessageCallback(InvocationContext context, Content message) {
            seen.add(message);
            return Maybe.empty();
          }
        };
    Runner runner = resumableRunner(pausingAgent("pauser", pauseThenSay("c1", "done")), recorder);
    Session session = newSession(runner);
    runTurn(runner, session, "start");
    seen.clear();
    Content answer =
        Content.builder()
            .role("user")
            .parts(
                functionResponseContent("c1", "pendingTool", ImmutableMap.of("ok", true))
                    .parts()
                    .get()
                    .get(0),
                filePart(SECRET_URI))
            .build();

    List<Event> unused = runner.runAsync("user", session.id(), answer).toList().blockingGet();

    assertThat(seen).hasSize(1);
    assertThat(seen.get(0).parts().get().stream().map(Part::fileData).flatMap(Optional::stream))
        .isEmpty();
  }

  @Test
  public void onUserMessageCallback_addedFileUriIsAppContent() {
    String appFile = "gs://app-bucket/report.csv";
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .plugins(
                        new BasePlugin("attach") {
                          @Override
                          public Maybe<Content> onUserMessageCallback(
                              InvocationContext context, Content message) {
                            return Maybe.just(
                                message(Part.fromText("rewritten"), filePart(appFile)));
                          }
                        })
                    .build())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(Part.fromText("hi")));

    assertThat(fileUris(llm.getLastRequest())).containsExactly(appFile);
  }

  @Test
  public void saveFilesAsArtifactsPlugin_customArtifactService_referenceReachesTheModel() {
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .plugins(new SaveFilesAsArtifactsPlugin())
                    .build())
            .artifactService(new GcsBackedArtifactService("artifacts", /* reportsBucket= */ false))
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Part upload =
        Part.builder()
            .inlineData(
                Blob.builder()
                    .mimeType("text/csv")
                    .displayName("report.csv")
                    .data("a,b".getBytes(UTF_8)))
            .build();

    run(runner, session, message(upload));

    assertThat(fileUris(llm.getLastRequest()))
        .containsExactly(
            String.format("gs://artifacts/%s/%s/%s/report.csv/0", APP, USER, session.id()));
  }

  @Test
  public void placeholder_keepsThePartMetadata() {
    Runner runner = Runner.builder().app(App.builder().name(APP).rootAgent(agent).build()).build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Part tagged =
        filePart(SECRET_URI).toBuilder()
            .partMetadata(ImmutableMap.of("id", "attachment-1"))
            .build();

    run(runner, session, message(tagged));

    Part sent = Iterables.getLast(llm.getLastRequest().contents()).parts().get().get(0);
    assertThat(sent.text()).isPresent();
    assertThat(sent.partMetadata()).hasValue(ImmutableMap.of("id", "attachment-1"));
  }

  @Test
  public void nullArtifactService_appliesTheDefaultPolicy() {
    @SuppressWarnings("deprecation") // The deprecated constructor is the path under test.
    Runner runner =
        new Runner(agent, APP, /* artifactService= */ null, new InMemorySessionService(), null);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void invalidGcsBucketName_admitsNoArtifacts() {
    Runner runner =
        Runner.builder()
            .app(App.builder().name(APP).rootAgent(agent).build())
            .artifactService(new GcsBackedArtifactService("gs://Not A Bucket"))
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void appToBuilder_keepsTheFileUriPolicy() {
    FileUriPolicy policy = FileUriPolicy.allowPrefixes("gs://victim-bucket/");
    App app = App.builder().name(APP).rootAgent(agent).fileUriPolicy(policy).build();

    assertThat(app.toBuilder().build().fileUriPolicy()).isSameInstanceAs(policy);
  }

  @Test
  public void gcsArtifactService_defaultAdmitsTheSessionsOwnArtifacts() {
    Runner runner =
        Runner.builder()
            .app(App.builder().name(APP).rootAgent(agent).build())
            .artifactService(new GcsBackedArtifactService("artifacts"))
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    String ownArtifact =
        String.format("gs://artifacts/%s/%s/%s/report.csv/0", APP, USER, session.id());
    String otherSession = String.format("gs://artifacts/%s/%s/other/report.csv/0", APP, USER);

    run(runner, session, message(filePart(ownArtifact), filePart(otherSession)));

    assertThat(fileUris(llm.getLastRequest())).containsExactly(ownArtifact);
  }

  @Test
  public void saveFilesAsArtifactsPlugin_referenceToTheSavedFileReachesTheModel() {
    Runner runner =
        Runner.builder()
            .app(
                App.builder()
                    .name(APP)
                    .rootAgent(agent)
                    .plugins(new SaveFilesAsArtifactsPlugin())
                    .build())
            .artifactService(new GcsBackedArtifactService("artifacts"))
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    Part upload =
        Part.builder()
            .inlineData(
                Blob.builder()
                    .mimeType("text/csv")
                    .displayName("report.csv")
                    .data("a,b".getBytes(UTF_8)))
            .build();

    run(runner, session, message(upload));

    assertThat(fileUris(llm.getLastRequest()))
        .containsExactly(
            String.format("gs://artifacts/%s/%s/%s/report.csv/0", APP, USER, session.id()));
  }

  @Test
  public void deprecatedConstructor_appliesTheDefaultPolicy() {
    @SuppressWarnings("deprecation") // The deprecated constructor is the path under test.
    Runner runner =
        new Runner(
            agent,
            APP,
            new InMemoryArtifactService(),
            new InMemorySessionService(),
            /* memoryService= */ null);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  @Test
  public void subclassConstructor_appliesItsFileUriPolicy() {
    String filesApiName = "files/doc-123";
    Runner runner =
        new PolicyRunner(
            agent,
            FileUriPolicy.builder().predicate(file -> file.uri().equals(filesApiName)).build());
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(filePart(filesApiName), filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).containsExactly(filesApiName);
  }

  @Test
  public void subclassConstructor_nullPolicy_appliesTheDefaultPolicy() {
    Runner runner = new PolicyRunner(agent, /* fileUriPolicy= */ null);
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();

    run(runner, session, message(filePart(SECRET_URI)));

    assertThat(fileUris(llm.getLastRequest())).isEmpty();
  }

  /** A subclass that sets its policy through the protected constructor. */
  private static final class PolicyRunner extends Runner {
    PolicyRunner(LlmAgent agent, @Nullable FileUriPolicy fileUriPolicy) {
      super(
          agent,
          APP,
          new InMemoryArtifactService(),
          new InMemorySessionService(),
          /* memoryService= */ null,
          ImmutableList.of(),
          /* eventsCompactionConfig= */ null,
          /* contextCacheConfig= */ null,
          /* resumabilityConfig= */ null,
          fileUriPolicy);
    }
  }

  /** An in-memory artifact service that reports {@code bucket} as its GCS bucket. */
  private static final class GcsBackedArtifactService implements BaseArtifactService {
    private final InMemoryArtifactService delegate = new InMemoryArtifactService();
    private final String bucket;
    private final boolean reportsBucket;

    GcsBackedArtifactService(String bucket) {
      this(bucket, /* reportsBucket= */ true);
    }

    /**
     * With {@code reportsBucket} false, it stands for a wrapper that does not report the bucket.
     */
    GcsBackedArtifactService(String bucket, boolean reportsBucket) {
      this.bucket = bucket;
      this.reportsBucket = reportsBucket;
    }

    @Override
    public Optional<String> gcsBucketName() {
      return reportsBucket ? Optional.of(bucket) : Optional.empty();
    }

    @Override
    public Single<Integer> saveArtifact(
        String appName, String userId, String sessionId, String filename, Part artifact) {
      return delegate.saveArtifact(appName, userId, sessionId, filename, artifact);
    }

    /** Returns a reference laid out as {@code GcsArtifactService} names its objects. */
    @Override
    public Single<Part> saveAndReloadArtifact(
        String appName, String userId, String sessionId, String filename, Part artifact) {
      return saveArtifact(appName, userId, sessionId, filename, artifact)
          .map(version ->
              Part.builder()
                  .fileData(
                      FileData.builder()
                          .fileUri(
                              String.format(
                                  "gs://%s/%s/%s/%s/%s/%d",
                                  bucket, appName, userId, sessionId, filename, version))
                          .mimeType("text/csv"))
                  .build());
    }

    @Override
    public Maybe<Part> loadArtifact(
        String appName,
        String userId,
        String sessionId,
        String filename,
        @Nullable Integer version) {
      return delegate.loadArtifact(appName, userId, sessionId, filename, version);
    }

    @Override
    public Single<ListArtifactsResponse> listArtifactKeys(
        String appName, String userId, String sessionId) {
      return delegate.listArtifactKeys(appName, userId, sessionId);
    }

    @Override
    public Completable deleteArtifact(
        String appName, String userId, String sessionId, String filename) {
      return delegate.deleteArtifact(appName, userId, sessionId, filename);
    }

    @Override
    public Single<ImmutableList<Integer>> listVersions(
        String appName, String userId, String sessionId, String filename) {
      return delegate.listVersions(appName, userId, sessionId, filename);
    }
  }

  private static Runner runner(App app) {
    return Runner.builder().app(app).build();
  }

  private static void run(Runner runner, Session session, Content message) {
    List<Event> unused = runner.runAsync(USER, session.id(), message).toList().blockingGet();
  }

  private static Content message(Part... parts) {
    return Content.builder().role("user").parts(parts).build();
  }

  private static Part filePart(String uri) {
    return Part.builder()
        .fileData(FileData.builder().fileUri(uri).mimeType("text/csv").build())
        .build();
  }

  private static ImmutableList<String> fileUris(LlmRequest request) {
    return request.contents().stream()
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .map(Part::fileData)
        .flatMap(Optional::stream)
        .map(fileData -> fileData.fileUri().orElse(""))
        .collect(toImmutableList());
  }
}
