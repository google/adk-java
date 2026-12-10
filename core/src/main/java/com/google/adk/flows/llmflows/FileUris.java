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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.adk.agents.InvocationContext;
import com.google.adk.annotations.Experimental;
import com.google.adk.models.DisallowedFileUriException;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.models.FileUriPolicy.FileUriContext;
import com.google.adk.models.LlmRequest;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponseFileData;
import com.google.genai.types.FunctionResponsePart;
import com.google.genai.types.Part;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks file URIs against the invocation's {@link FileUriPolicy} before they reach a model, which
 * fetches them with the agent's credentials. By default a caller's new message is checked before it
 * is stored, as A2A input is; {@link FileUriPolicy#checksAllContent()} also checks every model
 * request, the session's history included.
 */
@Experimental
public final class FileUris {

  private static final Logger logger = LoggerFactory.getLogger(FileUris.class);

  private FileUris() {}

  /**
   * Returns {@code content} as the invocation's policy lets it reach a model, or empty if no part
   * is left. Only a policy that {@linkplain FileUriPolicy#checksAllContent() checks all content}
   * checks it; by default the caller's input is checked once, before it is stored. A rejection
   * becomes a placeholder here; {@link #filterCallerContent} rejects.
   */
  public static Optional<Content> filter(InvocationContext context, Content content) {
    checkNotNull(context, "context");
    checkNotNull(content, "content");
    FileUriPolicy policy = boundPolicy(context);
    if (!policy.checksAllContent() || !hasFileUri(content)) {
      return Optional.of(content);
    }
    return filter(withoutReject(policy), content);
  }

  /**
   * Returns {@code request} as the invocation's policy lets it reach a model. Only a policy that
   * {@linkplain FileUriPolicy#checksAllContent() checks all content} checks it, history and what
   * the app, its tools and agents added included; a rejection becomes a placeholder, so a URI
   * already stored cannot fail every later call.
   */
  static LlmRequest filter(InvocationContext context, LlmRequest request) {
    FileUriPolicy policy = boundPolicy(context);
    if (!policy.checksAllContent()) {
      return request;
    }
    FileUriPolicy placeholders = withoutReject(policy);
    ImmutableList<Content> contents =
        request.contents().stream()
            .map(content -> filter(placeholders, content))
            .flatMap(Optional::stream)
            .collect(toImmutableList());
    return request.toBuilder().contents(contents).build();
  }

  private static Optional<Content> filter(FileUriPolicy policy, Content content) {
    if (!hasFileUri(content)) {
      return Optional.of(content);
    }
    ImmutableList<Part> kept =
        content.parts().get().stream()
            .map(part -> filter(policy, part))
            .flatMap(Optional::stream)
            .collect(toImmutableList());
    return kept.isEmpty() ? Optional.empty() : Optional.of(content.toBuilder().parts(kept).build());
  }

  private static Optional<Part> filter(FileUriPolicy policy, Part part) {
    // A part can carry both fields, so each is checked on its own.
    Part checked = filterFunctionResponse(policy, part);
    Optional<FileData> fileData = checked.fileData();
    if (fileData.isEmpty()
        || isAllowed(
            policy,
            fileData.get().fileUri(),
            fileData.get().mimeType(),
            fileData.get().displayName())) {
      return Optional.of(checked);
    }
    logDisallowed(policy, fileData.get().fileUri());
    if (policy.onDisallowed() == FileUriPolicy.DisallowedAction.REJECT) {
      throw new DisallowedFileUriException();
    }
    // A function response on the same part stays, as the model expects one for each call.
    if (checked.functionResponse().isPresent()) {
      return Optional.of(checked.toBuilder().clearFileData().build());
    }
    return policy.onDisallowed() == FileUriPolicy.DisallowedAction.PLACEHOLDER
        ? Optional.of(placeholder(checked, fileData.get()))
        : Optional.empty();
  }

  /**
   * Returns {@code content}, which the caller wrote, as the invocation's policy lets it reach a
   * model, or empty if no part is left. Every file URI in it is checked. ADK applies it to a
   * caller's new message before the message is stored.
   *
   * @throws DisallowedFileUriException if the policy rejects a URI it meets
   */
  public static Optional<Content> filterCallerContent(InvocationContext context, Content content) {
    checkNotNull(context, "context");
    checkNotNull(content, "content");
    return hasFileUri(content) ? filter(boundPolicy(context), content) : Optional.of(content);
  }

  /**
   * Removes the file parts of a function response that {@code policy} does not admit; the response
   * itself stays, since the model expects one for each call. A function response part cannot hold
   * text, so {@link FileUriPolicy.DisallowedAction#PLACEHOLDER} drops it too.
   */
  private static Part filterFunctionResponse(FileUriPolicy policy, Part part) {
    Optional<FunctionResponse> response = part.functionResponse();
    List<FunctionResponsePart> responseParts =
        response.flatMap(FunctionResponse::parts).orElse(ImmutableList.of());
    ImmutableList.Builder<FunctionResponsePart> kept = ImmutableList.builder();
    boolean removed = false;
    for (FunctionResponsePart responsePart : responseParts) {
      Optional<FunctionResponseFileData> fileData = responsePart.fileData();
      if (fileData.isPresent()
          && !isAllowed(
              policy,
              fileData.get().fileUri(),
              fileData.get().mimeType(),
              fileData.get().displayName())) {
        logDisallowed(policy, fileData.get().fileUri());
        if (policy.onDisallowed() == FileUriPolicy.DisallowedAction.REJECT) {
          throw new DisallowedFileUriException();
        }
        removed = true;
      } else {
        kept.add(responsePart);
      }
    }
    return removed
        ? part.toBuilder()
            .functionResponse(response.get().toBuilder().parts(kept.build()).build())
            .build()
        : part;
  }

  /** Returns {@code policy} with {@code REJECT} turned into {@code PLACEHOLDER}. */
  private static FileUriPolicy withoutReject(FileUriPolicy policy) {
    return policy.onDisallowed() == FileUriPolicy.DisallowedAction.REJECT
        ? policy.withPlaceholders()
        : policy;
  }

  /**
   * Returns the invocation's policy bound to its session, or unbound when the session lacks an app,
   * user or id; an unbound policy admits no own artifacts.
   */
  private static FileUriPolicy boundPolicy(InvocationContext context) {
    FileUriPolicy policy = context.fileUriPolicy();
    String appName = context.appName();
    String userId = context.userId();
    String sessionId = context.session().id();
    return appName == null || userId == null || sessionId == null
        ? policy
        : policy.forSession(appName, userId, sessionId);
  }

  private static boolean hasFileUri(Content content) {
    return content.parts().orElse(ImmutableList.of()).stream().anyMatch(FileUris::hasFileUri);
  }

  private static boolean hasFileUri(Part part) {
    return part.fileData().isPresent()
        || part.functionResponse()
            .flatMap(FunctionResponse::parts)
            .map(parts -> parts.stream().anyMatch(p -> p.fileData().isPresent()))
            .orElse(false);
  }

  private static boolean isAllowed(
      FileUriPolicy policy,
      Optional<String> uri,
      Optional<String> mimeType,
      Optional<String> displayName) {
    return uri.isPresent()
        && policy.isAllowed(
            FileUriContext.of(uri.get(), mimeType.orElse(null), displayName.orElse(null)));
  }

  /** Returns the placeholder for {@code part}'s file, keeping the part's metadata, as A2A does. */
  private static Part placeholder(Part part, FileData fileData) {
    Part.Builder placeholder =
        Part.builder()
            .text(
                FileUriPolicy.placeholderText(
                    "File reference",
                    fileData.displayName().orElse(null),
                    fileData.mimeType().orElse(null)));
    part.partMetadata().ifPresent(placeholder::partMetadata);
    return placeholder.build();
  }

  private static void logDisallowed(FileUriPolicy policy, Optional<String> uri) {
    if (logger.isWarnEnabled()) {
      logger.warn(
          "File URI not allowed by the file URI policy (scheme: {}); action: {}",
          FileUriPolicy.loggableScheme(uri.orElse(null)),
          policy.onDisallowed());
    }
  }
}
