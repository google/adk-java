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

import static com.google.adk.testing.TestUtils.createInvocationContext;
import static com.google.adk.testing.TestUtils.createTestAgent;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.InvocationContext;
import com.google.adk.events.Event;
import com.google.adk.models.DisallowedFileUriException;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.models.FileUriPolicy.DisallowedAction;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.sessions.Session;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponseFileData;
import com.google.genai.types.FunctionResponsePart;
import com.google.genai.types.Part;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class FileUrisTest {

  private static final String SECRET_URI = "gs://victim-bucket/salaries.csv";
  private static final Part TEXT = Part.fromText("Summarize this file");

  @Test
  public void defaultPolicy_replacesFileUriWithPlaceholder() {
    LlmRequest request = process(context(null), userContent(TEXT, filePart(SECRET_URI)));

    assertThat(request.contents())
        .containsExactly(
            userContent(
                TEXT,
                Part.fromText("[File reference not loaded: name=\"report\", mime=\"text/csv\"]")));
  }

  @Test
  public void defaultPolicy_requestFilterLeavesHistoryAsItWas() {
    Content storedTurn = userContent(filePart(SECRET_URI));
    Content modelTurn = Content.builder().role("model").parts(filePart(SECRET_URI)).build();
    InvocationContext context = withCallerContent(context(null), storedTurn);

    LlmRequest request =
        FileUris.filter(
            context,
            LlmRequest.builder().contents(ImmutableList.of(storedTurn, modelTurn)).build());

    assertThat(request.contents()).containsExactly(storedTurn, modelTurn).inOrder();
  }

  @Test
  public void checkAllContent_checksFileUrisWhoeverWroteThem() {
    Content modelTurn = Content.builder().role("model").parts(filePart(SECRET_URI)).build();
    InvocationContext context =
        withCallerContent(
            context(FileUriPolicy.builder().checkAllContent().build()),
            userContent(Part.fromText("hello")));

    LlmRequest request =
        FileUris.filter(
            context, LlmRequest.builder().contents(ImmutableList.of(modelTurn)).build());

    assertThat(request.contents().get(0).parts().get().get(0).fileData()).isEmpty();
  }

  @Test
  public void allowedPrefix_keepsFileUri() {
    Content content = userContent(TEXT, filePart(SECRET_URI));

    LlmRequest request =
        process(context(FileUriPolicy.allowPrefixes("gs://victim-bucket/")), content);

    assertThat(request.contents()).containsExactly(content);
  }

  @Test
  public void ownArtifact_isAdmittedForTheInvocationSession() {
    InvocationContext context = context(FileUriPolicy.allowOwnArtifacts("artifacts"));
    String ownArtifact =
        String.format(
            "gs://artifacts/%s/%s/%s/report.csv/0",
            context.appName(), context.userId(), context.session().id());
    Content content = userContent(filePart(ownArtifact), filePart("gs://artifacts/x/y/z/a.csv/0"));

    LlmRequest request = process(context, content);

    assertThat(request.contents().get(0).parts().get().get(0).fileData()).isPresent();
    assertThat(request.contents().get(0).parts().get().get(1).fileData()).isEmpty();
  }

  @Test
  public void ownArtifactReference_isAdmittedByDefault() {
    InvocationContext context = context(null);
    String session =
        String.format(
            "artifact://apps/%s/users/%s/sessions/%s/artifacts/report.csv/versions/0",
            context.appName(), context.userId(), context.session().id());
    String user =
        String.format(
            "artifact://apps/%s/users/%s/artifacts/profile.png/versions/2",
            context.appName(), context.userId());
    String otherSession =
        String.format(
            "artifact://apps/%s/users/%s/sessions/other/artifacts/report.csv/versions/0",
            context.appName(), context.userId());
    String otherUser =
        String.format(
            "artifact://apps/%s/users/someone-else/artifacts/profile.png/versions/2",
            context.appName());
    Content content =
        userContent(filePart(session), filePart(user), filePart(otherSession), filePart(otherUser));

    LlmRequest request = process(context, content);

    List<Part> kept = request.contents().get(0).parts().get();
    assertThat(kept.get(0).fileData()).isPresent();
    // User-scoped references span the user's other sessions, so they are not admitted by default.
    assertThat(kept.get(1).fileData()).isEmpty();
    assertThat(kept.get(2).fileData()).isEmpty();
    assertThat(kept.get(3).fileData()).isEmpty();
  }

  @Test
  public void drop_removesPartAndEmptyContent() {
    FileUriPolicy drop = FileUriPolicy.builder().onDisallowed(DisallowedAction.DROP).build();
    Content onlyFile = userContent(filePart(SECRET_URI));
    Content mixed = userContent(TEXT, filePart(SECRET_URI));

    LlmRequest request = process(context(drop), onlyFile, mixed);

    assertThat(request.contents()).containsExactly(userContent(TEXT));
  }

  @Test
  public void reject_newMessageThrows() {
    FileUriPolicy reject = FileUriPolicy.builder().onDisallowed(DisallowedAction.REJECT).build();
    InvocationContext context = context(reject);
    Content sent = userContent(filePart(SECRET_URI));

    assertThrows(
        DisallowedFileUriException.class, () -> FileUris.filterCallerContent(context, sent));
  }

  @Test
  public void checkAllContent_reject_storedUriBecomesAPlaceholder() {
    FileUriPolicy reject =
        FileUriPolicy.builder().onDisallowed(DisallowedAction.REJECT).checkAllContent().build();
    Content stored = userContent(filePart(SECRET_URI));
    InvocationContext context = withCallerContent(context(reject), stored);

    LlmRequest request =
        FileUris.filter(context, LlmRequest.builder().contents(ImmutableList.of(stored)).build());

    assertThat(request.contents())
        .containsExactly(
            userContent(
                Part.fromText("[File reference not loaded: name=\"report\", mime=\"text/csv\"]")));
  }

  @Test
  public void functionResponseFile_isRemovedAndResponseKept() {
    FunctionResponse response =
        FunctionResponse.builder()
            .name("fetch")
            .response(ImmutableMap.of("ok", true))
            .parts(
                FunctionResponsePart.builder()
                    .fileData(
                        FunctionResponseFileData.builder()
                            .fileUri(SECRET_URI)
                            .mimeType("text/csv")
                            .build())
                    .build())
            .build();
    Content content =
        Content.builder()
            .role("user")
            .parts(Part.builder().functionResponse(response).build())
            .build();

    LlmRequest request = process(context(null), content);

    FunctionResponse kept = request.contents().get(0).parts().get().get(0).functionResponse().get();
    assertThat(kept.name()).hasValue("fetch");
    assertThat(kept.response()).hasValue(ImmutableMap.of("ok", true));
    assertThat(kept.parts()).hasValue(ImmutableList.of());
  }

  @Test
  public void partWithAllowedFileAndDisallowedResponseFile_checksBoth() {
    Part part =
        Part.builder()
            .fileData(FileData.builder().fileUri("gs://allowed/ok.txt").mimeType("text/plain"))
            .functionResponse(
                FunctionResponse.builder()
                    .name("fetch")
                    .parts(
                        FunctionResponsePart.builder()
                            .fileData(FunctionResponseFileData.builder().fileUri(SECRET_URI))
                            .build()))
            .build();

    LlmRequest request =
        process(context(FileUriPolicy.allowPrefixes("gs://allowed/")), userContent(part));

    Part kept = request.contents().get(0).parts().get().get(0);
    assertThat(kept.fileData().flatMap(FileData::fileUri)).hasValue("gs://allowed/ok.txt");
    assertThat(kept.functionResponse().get().parts()).hasValue(ImmutableList.of());
  }

  @Test
  public void functionResponseFile_keepsAllowedPartsAndRejectsUnderReject() {
    FunctionResponsePart allowed =
        FunctionResponsePart.builder()
            .fileData(FunctionResponseFileData.builder().fileUri("gs://allowed/ok.txt"))
            .build();
    FunctionResponsePart denied =
        FunctionResponsePart.builder()
            .fileData(FunctionResponseFileData.builder().fileUri(SECRET_URI))
            .build();
    Content content =
        userContent(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder().name("fetch").parts(allowed, denied).build())
                .build());

    LlmRequest request = process(context(FileUriPolicy.allowPrefixes("gs://allowed/")), content);
    FileUriPolicy reject =
        FileUriPolicy.builder()
            .allowPrefix("gs://allowed/")
            .onDisallowed(DisallowedAction.REJECT)
            .build();

    assertThat(request.contents().get(0).parts().get().get(0).functionResponse().get().parts())
        .hasValue(ImmutableList.of(allowed));
    InvocationContext rejectContext = context(reject);
    assertThrows(
        DisallowedFileUriException.class,
        () -> FileUris.filterCallerContent(rejectContext, content));
  }

  @Test
  public void partWithDeniedFileAndFunctionResponse_keepsTheResponse() {
    Part part =
        Part.builder()
            .fileData(FileData.builder().fileUri(SECRET_URI))
            .functionResponse(FunctionResponse.builder().name("fetch"))
            .build();

    LlmRequest request = process(context(null), userContent(part));

    Part kept = request.contents().get(0).parts().get().get(0);
    assertThat(kept.fileData()).isEmpty();
    assertThat(kept.functionResponse().flatMap(FunctionResponse::name)).hasValue("fetch");
  }

  @Test
  public void functionResponseFile_allowedPartAfterADeniedOneIsKept() {
    FunctionResponsePart denied =
        FunctionResponsePart.builder()
            .fileData(FunctionResponseFileData.builder().fileUri(SECRET_URI))
            .build();
    FunctionResponsePart allowed =
        FunctionResponsePart.builder()
            .fileData(FunctionResponseFileData.builder().fileUri("gs://allowed/ok.txt"))
            .build();
    Content content =
        userContent(
            Part.builder()
                .functionResponse(
                    FunctionResponse.builder().name("fetch").parts(denied, allowed).build())
                .build());

    LlmRequest request = process(context(FileUriPolicy.allowPrefixes("gs://allowed/")), content);

    assertThat(request.contents().get(0).parts().get().get(0).functionResponse().get().parts())
        .hasValue(ImmutableList.of(allowed));
  }

  @Test
  public void functionResponseWithoutFileParts_isUnchanged() {
    Part response =
        Part.builder()
            .functionResponse(
                FunctionResponse.builder().name("tool").response(ImmutableMap.of("ok", true)))
            .build();
    Content content = userContent(response, filePart(SECRET_URI));

    LlmRequest request = process(context(null), content);

    assertThat(request.contents().get(0).parts().get().get(0)).isSameInstanceAs(response);
  }

  @Test
  public void filterContent_appliesThePolicyToOneContent() {
    Content sent = userContent(filePart(SECRET_URI));
    InvocationContext checkAll = context(FileUriPolicy.builder().checkAllContent().build());

    assertThat(FileUris.filter(context(null), sent)).hasValue(sent);
    assertThat(FileUris.filter(checkAll, sent))
        .hasValue(
            userContent(
                Part.fromText("[File reference not loaded: name=\"report\", mime=\"text/csv\"]")));
    Content text = userContent(TEXT);
    assertThrows(NullPointerException.class, () -> FileUris.filter(null, text));
  }

  @Test
  public void filterCallerContent_checksEveryUriInIt() {
    Content sent = userContent(filePart(SECRET_URI));

    assertThat(FileUris.filterCallerContent(context(null), sent))
        .hasValue(
            userContent(
                Part.fromText("[File reference not loaded: name=\"report\", mime=\"text/csv\"]")));
    assertThrows(NullPointerException.class, () -> FileUris.filterCallerContent(null, sent));
  }

  @Test
  public void sessionWithoutAppOrUser_textRequestPasses() {
    InvocationContext base = context(null);
    InvocationContext context =
        base.toBuilder().session(Session.builder("no-app-or-user").build()).build();
    LlmRequest request = LlmRequest.builder().contents(ImmutableList.of(userContent(TEXT))).build();

    assertThat(FileUris.filter(context, request).contents()).containsExactly(userContent(TEXT));
  }

  @Test
  public void contentWithoutFileUris_isUnchanged() {
    Content content = userContent(TEXT);

    LlmRequest request = process(context(null), content);

    assertThat(request.contents().get(0)).isSameInstanceAs(content);
  }

  @Test
  public void placeholder_keepsCallerTextOnOneLineAndInsideQuotes() {
    Part file =
        Part.builder()
            .fileData(
                FileData.builder()
                    .fileUri(SECRET_URI)
                    .displayName("a\"b\nc\\d")
                    .mimeType("text/csv")
                    .build())
            .build();

    LlmRequest request = process(context(null), userContent(file));

    assertThat(request.contents().get(0).parts().get().get(0).text())
        .hasValue("[File reference not loaded: name=\"ab cd\", mime=\"text/csv\"]");
  }

  /** Filters {@code contents} as the runner filters a caller's new message before storing it. */
  private static LlmRequest process(InvocationContext context, Content... contents) {
    return LlmRequest.builder()
        .contents(
            Arrays.stream(contents)
                .map(content -> FileUris.filterCallerContent(context, content))
                .flatMap(Optional::stream)
                .collect(ImmutableList.toImmutableList()))
        .build();
  }

  /** Stores {@code contents} as the caller's user turn, as the runner does before a run. */
  private static InvocationContext withCallerContent(
      InvocationContext context, Content... contents) {
    Content message =
        Content.builder()
            .role("user")
            .parts(
                Arrays.stream(contents)
                    .flatMap(c -> c.parts().orElse(ImmutableList.of()).stream())
                    .collect(ImmutableList.toImmutableList()))
            .build();
    var unused =
        context
            .sessionService()
            .appendEvent(
                context.session(),
                Event.builder()
                    .id(UUID.randomUUID().toString())
                    .author("user")
                    .content(message)
                    .build())
            .blockingGet();
    return context.toBuilder().userContent(message).build();
  }

  private static InvocationContext context(FileUriPolicy policy) {
    return createInvocationContext(createTestAgent(createTestLlm(LlmResponse.builder().build())))
        .toBuilder()
        .fileUriPolicy(policy)
        .build();
  }

  private static Content userContent(Part... parts) {
    return Content.builder().role("user").parts(parts).build();
  }

  private static Part filePart(String uri) {
    return Part.builder()
        .fileData(
            FileData.builder().fileUri(uri).displayName("report").mimeType("text/csv").build())
        .build();
  }
}
