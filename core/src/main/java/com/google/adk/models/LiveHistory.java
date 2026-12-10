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

package com.google.adk.models;

import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.adk.annotations.Experimental;
import com.google.common.collect.ImmutableList;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FileData;
import com.google.genai.types.Part;
import java.util.Optional;

/**
 * Which parts of a session's history a new live connection can replay to the model. Shared by ADK's
 * live flow and connections; not meant for applications.
 */
@Experimental
public final class LiveHistory {

  /**
   * Returns {@code content} without audio, which a live session cannot replay, or {@code _adk_live}
   * artifact references, which the model cannot resolve; empty if no part remains.
   */
  public static Optional<Content> replayableParts(Content content) {
    ImmutableList<Part> parts =
        content.parts().orElse(ImmutableList.of()).stream()
            .filter(part -> !isAudio(part) && !isAdkLiveArtifact(part))
            .collect(toImmutableList());
    return parts.isEmpty()
        ? Optional.empty()
        : Optional.of(content.toBuilder().parts(parts).build());
  }

  /**
   * Returns {@code content} without the file references no live connection can replay: audio files
   * and {@code _adk_live} artifacts. Inline audio stays for the connection to handle. Empty if no
   * part remains.
   */
  public static Optional<Content> withoutUnreplayableFileData(Content content) {
    ImmutableList<Part> parts =
        content.parts().orElse(ImmutableList.of()).stream()
            .filter(part -> !isAudioFile(part) && !isAdkLiveArtifact(part))
            .collect(toImmutableList());
    return parts.isEmpty()
        ? Optional.empty()
        : Optional.of(content.toBuilder().parts(parts).build());
  }

  private static boolean isAudio(Part part) {
    return part.inlineData().flatMap(Blob::mimeType).map(m -> m.startsWith("audio/")).orElse(false)
        || isAudioFile(part);
  }

  private static boolean isAudioFile(Part part) {
    return part.fileData()
        .flatMap(FileData::mimeType)
        .map(m -> m.startsWith("audio/"))
        .orElse(false);
  }

  /**
   * Matches the {@code _adk_live} references that ADK Python and ADK Kotlin live runs save to a
   * session.
   */
  private static boolean isAdkLiveArtifact(Part part) {
    return part.fileData()
        .flatMap(FileData::fileUri)
        .map(uri -> uri.startsWith("artifact://") && uri.contains("/_adk_live/"))
        .orElse(false);
  }

  private LiveHistory() {}
}
