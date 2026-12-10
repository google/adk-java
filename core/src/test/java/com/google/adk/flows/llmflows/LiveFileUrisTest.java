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

package com.google.adk.flows.llmflows;

import static com.google.adk.flows.llmflows.FakeLiveModel.await;
import static com.google.adk.testing.TestUtils.createLlmResponse;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.google.adk.agents.CallbackContext;
import com.google.adk.agents.Callbacks.BeforeModelCallbackSync;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.flows.llmflows.FakeLiveModel.FakeLiveTransport;
import com.google.adk.flows.llmflows.ResponseProcessor.ResponseProcessingResult;
import com.google.adk.models.DisallowedFileUriException;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponseFileData;
import com.google.genai.types.FunctionResponsePart;
import com.google.genai.types.LiveSendClientContentParameters;
import com.google.genai.types.LiveServerContent;
import com.google.genai.types.LiveServerMessage;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.subscribers.TestSubscriber;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** What file URIs reach a live model through {@link BaseLlmFlow#runLive}. */
@RunWith(JUnit4.class)
public final class LiveFileUrisTest {

  private static final String APP = "app";
  private static final String USER = "user";
  private static final String SECRET_URI = "gs://victim-bucket/salaries.csv";
  private static final String APP_URI = "gs://app-owned-bucket/report.pdf";

  @Test
  public void liveContent_fileUriTheDefaultPolicyDeniesDoesNotReachTheModel() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    LiveRun run = startLive(model, /* fileUriPolicy= */ null, ImmutableList.of());

    run.queue.content(userContent(Part.fromText("Summarize this file"), filePart(SECRET_URI)));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(fileUris(run.transport.clientContents)).isEmpty();
    assertThat(texts(run.transport.clientContents))
        .contains("[File reference not loaded: name=\"\", mime=\"text/csv\"]");
  }

  @Test
  public void liveContent_fileUriTheDefaultPolicyDeniesIsNotSavedToTheSession() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    LiveRun run = startLive(model, /* fileUriPolicy= */ null, ImmutableList.of());

    run.queue.content(userContent(filePart(SECRET_URI)));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(savedFileUris(run)).isEmpty();
  }

  @Test
  public void liveContent_onlyDroppedFiles_sendsNothing() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    FileUriPolicy drop =
        FileUriPolicy.builder().onDisallowed(FileUriPolicy.DisallowedAction.DROP).build();
    LiveRun run = startLive(model, drop, ImmutableList.of());

    run.queue.content(userContent(filePart(SECRET_URI)));
    run.queue.content(userContent(Part.fromText("hello")));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(texts(run.transport.clientContents)).containsExactly("hello");
  }

  @Test
  public void liveContent_beforeModelCallbackSeesThePlaceholder() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    List<Content> screened = new CopyOnWriteArrayList<>();
    LiveRun run =
        startLive(
            model,
            /* fileUriPolicy= */ null,
            ImmutableList.of(),
            /* flowAnswerUri= */ null,
            recordingCallback(screened));

    run.queue.content(userContent(Part.fromText("Summarize this file"), filePart(SECRET_URI)));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(screened).hasSize(1);
    assertThat(screened.get(0).parts().get().stream().map(Part::fileData).flatMap(Optional::stream))
        .isEmpty();
    assertThat(screened.get(0).text())
        .contains("[File reference not loaded: name=\"\", mime=\"text/csv\"]");
  }

  @Test
  public void liveContent_onlyDroppedFiles_beforeModelCallbackIsNotCalled() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    FileUriPolicy drop =
        FileUriPolicy.builder().onDisallowed(FileUriPolicy.DisallowedAction.DROP).build();
    List<Content> screened = new CopyOnWriteArrayList<>();
    LiveRun run =
        startLive(
            model,
            drop,
            ImmutableList.of(),
            /* flowAnswerUri= */ null,
            recordingCallback(screened));

    run.queue.content(userContent(filePart(SECRET_URI)));
    run.queue.content(userContent(Part.fromText("hello")));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(screened.stream().map(Content::text)).containsExactly("hello");
  }

  @Test
  public void liveContent_allowedPrefix_reachesTheModel() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    LiveRun run =
        startLive(model, FileUriPolicy.allowPrefixes("gs://victim-bucket/"), ImmutableList.of());

    run.queue.content(userContent(filePart(SECRET_URI)));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(fileUris(run.transport.clientContents)).containsExactly(SECRET_URI);
  }

  @Test
  public void history_unreplayableLiveRefsAreDroppedNotReplacedWithPlaceholders() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    Content savedLiveTurn =
        userContent(
            Part.fromUri("artifact://app/user/s/_adk_live/media_1.pcm#0", "audio/pcm"),
            Part.fromText("earlier question"));

    // Only a policy that checks all content checks history, which is where a placeholder could
    // otherwise stand in for an unreplayable part.
    LiveRun run =
        startLive(
            model,
            FileUriPolicy.builder().checkAllContent().build(),
            ImmutableList.of(savedLiveTurn));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    LiveSendClientContentParameters history = run.transport.clientContents.get(0);
    assertThat(texts(ImmutableList.of(history))).containsExactly("earlier question");
  }

  @Test
  public void history_defaultPolicy_storedFileUriIsReplayedAsItWas() throws Exception {
    FakeLiveModel model = new FakeLiveModel();

    LiveRun run =
        startLive(
            model,
            /* fileUriPolicy= */ null,
            ImmutableList.of(userContent(Part.fromText("read"), filePart(SECRET_URI))));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(fileUris(run.transport.clientContents)).containsExactly(SECRET_URI);
  }

  @Test
  public void history_checkAllContent_storedFileUriIsCheckedBeforeReplay() throws Exception {
    FakeLiveModel model = new FakeLiveModel();

    LiveRun run =
        startLive(
            model,
            FileUriPolicy.builder().checkAllContent().build(),
            ImmutableList.of(userContent(Part.fromText("read"), filePart(SECRET_URI))));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(fileUris(run.transport.clientContents)).isEmpty();
  }

  @Test
  public void history_checkAllContent_connectGetsTheCheckedRequest() throws Exception {
    FakeLiveModel model = new FakeLiveModel();

    LiveRun run =
        startLive(
            model,
            FileUriPolicy.builder().checkAllContent().build(),
            ImmutableList.of(userContent(Part.fromText("read"), filePart(SECRET_URI))));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(requestFileUris(model.connectRequests.get(0))).isEmpty();
  }

  @Test
  public void history_checkAllContent_nonAudioAdkLiveRefIsDroppedNotReplacedWithPlaceholder()
      throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    Content savedLiveTurn =
        userContent(
            Part.fromUri("artifact://app/user/s/_adk_live/frame_1.png#0", "image/png"),
            Part.fromText("earlier question"));

    LiveRun run =
        startLive(
            model,
            FileUriPolicy.builder().checkAllContent().build(),
            ImmutableList.of(savedLiveTurn));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(texts(run.transport.clientContents)).containsExactly("earlier question");
  }

  @Test
  public void history_checkAllContent_audioFileIsDroppedNotReplacedWithPlaceholder()
      throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    Content savedTurn =
        userContent(
            Part.fromUri("gs://victim-bucket/clip.wav", "audio/wav"),
            Part.fromText("earlier question"));

    LiveRun run =
        startLive(
            model, FileUriPolicy.builder().checkAllContent().build(), ImmutableList.of(savedTurn));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(texts(run.transport.clientContents)).containsExactly("earlier question");
  }

  @Test
  public void history_inlineAudioIsLeftForTheConnection() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    Part audio = Part.fromBytes(new byte[] {1, 2}, "audio/pcm");

    LiveRun run =
        startLive(
            model,
            FileUriPolicy.builder().checkAllContent().build(),
            ImmutableList.of(userContent(audio, Part.fromText("earlier question"))));
    await(() -> run.transport.clientContents.size() == 1);
    run.stop();

    assertThat(
            model.connectRequests.get(0).contents().stream()
                .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                .filter(part -> part.inlineData().isPresent()))
        .hasSize(1);
  }

  @Test
  public void flowFunctionResponse_defaultPolicy_fileOutputReachesTheModel() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    LiveRun run =
        startLive(
            model, /* fileUriPolicy= */ null, ImmutableList.of(), /* flowAnswerUri= */ APP_URI);

    run.transport.push(turnComplete());
    await(() -> run.transport.toolResponses.size() == 1);
    run.stop();

    FunctionResponse sent = run.transport.toolResponses.get(0).functionResponses().get().get(0);
    assertThat(responseFileUris(sent)).containsExactly(APP_URI);
  }

  @Test
  public void flowFunctionResponse_checkAllContent_disallowedFileOutputIsRemoved()
      throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    LiveRun run =
        startLive(
            model,
            FileUriPolicy.builder().checkAllContent().build(),
            ImmutableList.of(),
            /* flowAnswerUri= */ APP_URI);

    run.transport.push(turnComplete());
    await(() -> run.transport.toolResponses.size() == 1);
    run.stop();

    FunctionResponse sent = run.transport.toolResponses.get(0).functionResponses().get().get(0);
    assertThat(responseFileUris(sent)).isEmpty();
  }

  @Test
  public void liveFunctionResponse_disallowedFileIsRemovedAndResponseSent() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    LiveRun run = startLive(model, /* fileUriPolicy= */ null, ImmutableList.of());

    run.queue.content(
        Content.builder()
            .role("user")
            .parts(
                Part.builder()
                    .functionResponse(
                        FunctionResponse.builder()
                            .id("call-1")
                            .name("fetch")
                            .response(ImmutableMap.of("ok", true))
                            .parts(
                                FunctionResponsePart.builder()
                                    .fileData(
                                        FunctionResponseFileData.builder().fileUri(SECRET_URI))
                                    .build()))
                    .build())
            .build());
    await(() -> run.transport.toolResponses.size() == 1);
    run.stop();

    FunctionResponse sent = run.transport.toolResponses.get(0).functionResponses().get().get(0);
    assertThat(sent.name()).hasValue("fetch");
    assertThat(sent.parts()).hasValue(ImmutableList.of());
  }

  @Test
  public void liveContent_rejectPolicy_endsTheRunWithoutSendingOrSaving() throws Exception {
    FakeLiveModel model = new FakeLiveModel();
    FileUriPolicy reject =
        FileUriPolicy.builder().onDisallowed(FileUriPolicy.DisallowedAction.REJECT).build();
    LiveRun run = startLive(model, reject, ImmutableList.of());

    run.queue.content(userContent(filePart(SECRET_URI)));
    assertThat(run.events.await(5, SECONDS)).isTrue();

    run.events.assertError(DisallowedFileUriException.class);
    assertThat(run.transport.clientContents).isEmpty();
    assertThat(savedFileUris(run)).isEmpty();
  }

  @Test
  public void runAsyncInsideALiveRun_keepsAudioPartsForGenerateContent() {
    TestLlm llm = createTestLlm(createLlmResponse(Content.fromParts(Part.fromText("ok"))));
    LlmAgent agent = LlmAgent.builder().name("agent").model(llm).build();
    Runner runner = Runner.builder().app(App.builder().name(APP).rootAgent(agent).build()).build();
    Session created = runner.sessionService().createSession(APP, USER).blockingGet();
    Part audio = Part.fromBytes(new byte[] {1, 2}, "audio/wav");
    var unusedEvent =
        runner
            .sessionService()
            .appendEvent(
                created,
                Event.builder()
                    .id("audio")
                    .author(USER)
                    .content(userContent(audio, Part.fromText("transcribe this")))
                    .build())
            .blockingGet();
    Session session =
        runner.sessionService().getSession(APP, USER, created.id(), Optional.empty()).blockingGet();
    InvocationContext liveContext =
        InvocationContext.builder()
            .sessionService(runner.sessionService())
            .artifactService(runner.artifactService())
            .invocationId("inv")
            .agent(agent)
            .session(session)
            .userContent(userContent(audio, Part.fromText("transcribe this")))
            .runConfig(RunConfig.builder().build())
            .liveRequestQueue(new LiveRequestQueue())
            .build();

    var unused = agent.runAsync(liveContext).toList().blockingGet();

    assertThat(
            llm.getLastRequest().contents().stream()
                .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
                .filter(part -> part.inlineData().isPresent()))
        .hasSize(1);
  }

  private static ImmutableList<String> savedFileUris(LiveRun run) {
    Session saved =
        run.runner
            .sessionService()
            .getSession(APP, USER, run.session.id(), Optional.empty())
            .blockingGet();
    return saved.immutableEvents().stream()
        .flatMap(event -> event.content().stream())
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .map(Part::fileData)
        .flatMap(Optional::stream)
        .map(fileData -> fileData.fileUri().orElse(""))
        .collect(toImmutableList());
  }

  private record LiveRun(
      Runner runner,
      Session session,
      LiveRequestQueue queue,
      FakeLiveTransport transport,
      TestSubscriber<Event> events) {
    void stop() throws InterruptedException {
      queue.close();
      assertThat(events.await(5, SECONDS)).isTrue();
    }
  }

  private static LiveRun startLive(
      FakeLiveModel model, @Nullable FileUriPolicy fileUriPolicy, List<Content> history)
      throws InterruptedException {
    return startLive(model, fileUriPolicy, history, /* flowAnswerUri= */ null);
  }

  private static LiveRun startLive(
      FakeLiveModel model,
      @Nullable FileUriPolicy fileUriPolicy,
      List<Content> history,
      @Nullable String flowAnswerUri)
      throws InterruptedException {
    return startLive(model, fileUriPolicy, history, flowAnswerUri, /* beforeModel= */ null);
  }

  /**
   * Starts a live run; with {@code flowAnswerUri}, the agent's flow answers the first model
   * response with a function response holding that file, as a tool's file output is queued.
   */
  private static LiveRun startLive(
      FakeLiveModel model,
      @Nullable FileUriPolicy fileUriPolicy,
      List<Content> history,
      @Nullable String flowAnswerUri,
      @Nullable BeforeModelCallbackSync beforeModel)
      throws InterruptedException {
    LlmAgent.Builder agentBuilder =
        LlmAgent.builder().name("agent").model(model).executor(Runnable::run);
    if (beforeModel != null) {
      agentBuilder.beforeModelCallbackSync(beforeModel);
    }
    LlmAgent agent =
        flowAnswerUri == null
            ? agentBuilder.build()
            : new LlmAgent(agentBuilder) {
              @Override
              protected BaseLlmFlow determineLlmFlow() {
                return new FileAnswerFlow(flowAnswerUri);
              }
            };
    Runner runner =
        Runner.builder()
            .app(App.builder().name(APP).rootAgent(agent).fileUriPolicy(fileUriPolicy).build())
            .build();
    Session session = runner.sessionService().createSession(APP, USER).blockingGet();
    for (Content content : history) {
      var unused =
          runner
              .sessionService()
              .appendEvent(
                  session,
                  Event.builder()
                      .id("e" + content.hashCode())
                      .author(USER)
                      .content(content)
                      .build())
              .blockingGet();
    }
    LiveRequestQueue queue = new LiveRequestQueue();
    TestSubscriber<Event> events =
        runner.runLive(session, queue, RunConfig.builder().build()).test();
    return new LiveRun(runner, session, queue, model.awaitConnection(0), events);
  }

  /** A before-model callback that records the content of each request it screens. */
  private static BeforeModelCallbackSync recordingCallback(List<Content> screened) {
    return (CallbackContext context, LlmRequest.Builder request) -> {
      screened.add(Iterables.getOnlyElement(request.build().contents()));
      return Optional.empty();
    };
  }

  private static Content userContent(Part... parts) {
    return Content.builder().role("user").parts(parts).build();
  }

  private static Part filePart(String uri) {
    return Part.builder().fileData(FileData.builder().fileUri(uri).mimeType("text/csv")).build();
  }

  private static ImmutableList<String> fileUris(List<LiveSendClientContentParameters> sent) {
    return parts(sent).stream()
        .map(Part::fileData)
        .flatMap(Optional::stream)
        .map(fileData -> fileData.fileUri().orElse(""))
        .collect(toImmutableList());
  }

  private static ImmutableList<String> texts(List<LiveSendClientContentParameters> sent) {
    return parts(sent).stream()
        .map(Part::text)
        .flatMap(Optional::stream)
        .collect(toImmutableList());
  }

  private static ImmutableList<Part> parts(List<LiveSendClientContentParameters> sent) {
    return sent.stream()
        .flatMap(params -> params.turns().orElse(ImmutableList.of()).stream())
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .collect(toImmutableList());
  }

  private static ImmutableList<String> requestFileUris(LlmRequest request) {
    return request.contents().stream()
        .flatMap(content -> content.parts().orElse(ImmutableList.of()).stream())
        .map(Part::fileData)
        .flatMap(Optional::stream)
        .map(fileData -> fileData.fileUri().orElse(""))
        .collect(toImmutableList());
  }

  private static ImmutableList<String> responseFileUris(FunctionResponse response) {
    return response.parts().orElse(ImmutableList.of()).stream()
        .map(FunctionResponsePart::fileData)
        .flatMap(Optional::stream)
        .map(fileData -> fileData.fileUri().orElse(""))
        .collect(toImmutableList());
  }

  private static LiveServerMessage turnComplete() {
    return LiveServerMessage.builder()
        .serverContent(LiveServerContent.builder().turnComplete(true))
        .build();
  }

  /** A flow that answers its first model response with a function response holding a file. */
  private static final class FileAnswerFlow extends SingleFlow {
    FileAnswerFlow(String uri) {
      super(
          ImmutableList.of(),
          ImmutableList.of(new FileAnswerProcessor(uri)),
          /* maxSteps= */ Optional.empty());
    }
  }

  private static final class FileAnswerProcessor implements ResponseProcessor {
    private final String uri;
    private final AtomicBoolean answered = new AtomicBoolean();

    FileAnswerProcessor(String uri) {
      this.uri = uri;
    }

    @Override
    public Single<ResponseProcessingResult> processResponse(
        InvocationContext context, LlmResponse response) {
      if (answered.getAndSet(true)) {
        return Single.just(ResponseProcessingResult.create(response, ImmutableList.of()));
      }
      Event answer =
          Event.builder()
              .id("answer")
              .invocationId(context.invocationId())
              .author(context.agent().name())
              .content(
                  Content.builder()
                      .role("user")
                      .parts(
                          Part.builder()
                              .functionResponse(
                                  FunctionResponse.builder()
                                      .id("call-1")
                                      .name("report")
                                      .response(ImmutableMap.of("ok", true))
                                      .parts(
                                          FunctionResponsePart.builder()
                                              .fileData(
                                                  FunctionResponseFileData.builder()
                                                      .fileUri(uri)
                                                      .mimeType("application/pdf"))
                                              .build()))
                              .build())
                      .build())
              .build();
      return Single.just(ResponseProcessingResult.create(response, ImmutableList.of(answer)));
    }
  }
}
