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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static org.junit.Assert.assertThrows;

import com.google.adk.models.FileUriPolicy.DisallowedAction;
import com.google.adk.models.FileUriPolicy.FileUriContext;
import com.google.common.collect.ImmutableList;
import java.util.Objects;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class FileUriPolicyTest {

  @Test
  public void ownArtifactReference_admitsOnlyPlainReferencesToTheBoundSession() {
    FileUriPolicy policy = FileUriPolicy.denyAll().forSession("app", "u1", "s1");
    String prefix = "artifact://apps/app/users/u1/sessions/s1/artifacts/";

    assertThat(policy.isAllowed(context(prefix + "report.pdf/versions/0"))).isTrue();
    assertThat(policy.isAllowed(context(prefix + "dir/report.pdf/versions/12"))).isTrue();
    for (String filename :
        ImmutableList.of(
            "../secret",
            "a/../secret",
            "a\u2028/../secret",
            "a\u2029/../secret",
            "a\u0085/../secret",
            "..\\other\\secret",
            "/etc/passwd",
            "./x",
            "a//b",
            "a%2F..%2Fsecret",
            "a?b",
            "a#b",
            "a\tb",
            "user:secret.pdf",
            "")) {
      assertWithMessage(filename)
          .that(policy.isAllowed(context(prefix + filename + "/versions/0")))
          .isFalse();
    }
    assertThat(policy.isAllowed(context(prefix + "report.pdf/versions/x"))).isFalse();
    assertThat(policy.isAllowed(context(prefix + "report.pdf"))).isFalse();
    assertThat(
            policy.isAllowed(
                context("artifact://apps/app/users/u1/sessions/s2/artifacts/a/versions/0")))
        .isFalse();
    assertThat(policy.isAllowed(context("artifact://apps/app/users/u1/artifacts/a/versions/0")))
        .isFalse();
    assertThat(FileUriPolicy.denyAll().isAllowed(context(prefix + "report.pdf/versions/0")))
        .isFalse();
  }

  @Test
  public void ownArtifactReference_unsafeSessionIdsAdmitNothing() {
    for (String sessionId : ImmutableList.of("..", ".", "s%2F1", "s\\1", "s?1", "user")) {
      FileUriPolicy policy = FileUriPolicy.denyAll().forSession("app", "u1", sessionId);
      assertWithMessage(sessionId)
          .that(
              policy.isAllowed(
                  context(
                      "artifact://apps/app/users/u1/sessions/"
                          + sessionId
                          + "/artifacts/a/versions/0")))
          .isFalse();
    }
  }

  @Test
  public void withOwnArtifacts_keepsTheRestOfThePolicy() {
    FileUriPolicy policy =
        FileUriPolicy.builder()
            .allowPrefix("gs://shared/inbox/")
            .predicate(context -> context.uri().endsWith(".ok"))
            .onDisallowed(DisallowedAction.REJECT)
            .checkAllContent()
            .build();

    FileUriPolicy withArtifacts =
        policy.withOwnArtifacts("artifacts").forSession("app", "user", "session");

    assertThat(withArtifacts.onDisallowed()).isEqualTo(DisallowedAction.REJECT);
    assertThat(withArtifacts.checksAllContent()).isTrue();
    assertThat(withArtifacts.isAllowed(FileUriContext.of("gs://shared/inbox/a.pdf", null, null)))
        .isTrue();
    assertThat(withArtifacts.isAllowed(FileUriContext.of("gs://elsewhere/b.ok", null, null)))
        .isTrue();
    assertThat(
            withArtifacts.isAllowed(
                FileUriContext.of("gs://artifacts/app/user/session/report.pdf/0", null, null)))
        .isTrue();
    assertThat(withArtifacts.isAllowed(FileUriContext.of("gs://elsewhere/c.pdf", null, null)))
        .isFalse();
  }

  @Test
  public void withPlaceholders_keepsTheRestOfThePolicy() {
    FileUriPolicy policy =
        FileUriPolicy.builder()
            .allowPrefix("gs://shared/inbox/")
            .allowOwnArtifacts("artifacts")
            .predicate(context -> context.uri().endsWith(".ok"))
            .onDisallowed(DisallowedAction.REJECT)
            .checkAllContent()
            .build();

    // Bound first, as ADK binds the policy to the session before replacing REJECT.
    FileUriPolicy placeholder = policy.forSession("app", "user", "session").withPlaceholders();

    assertThat(placeholder.onDisallowed()).isEqualTo(DisallowedAction.PLACEHOLDER);
    assertThat(placeholder.checksAllContent()).isTrue();
    assertThat(placeholder.isAllowed(FileUriContext.of("gs://shared/inbox/a.pdf", null, null)))
        .isTrue();
    assertThat(placeholder.isAllowed(FileUriContext.of("gs://elsewhere/b.ok", null, null)))
        .isTrue();
    assertThat(
            placeholder.isAllowed(
                FileUriContext.of("gs://artifacts/app/user/session/report.pdf/0", null, null)))
        .isTrue();
    assertThat(placeholder.isAllowed(FileUriContext.of("gs://elsewhere/c.pdf", null, null)))
        .isFalse();
  }

  @Test
  public void denyAll_deniesEveryUri() {
    FileUriPolicy policy = FileUriPolicy.denyAll();

    assertThat(policy.isAllowed(context("gs://bucket/f"))).isFalse();
    assertThat(policy.isAllowed(context("https://example.com/f.png"))).isFalse();
    assertThat(policy.onDisallowed()).isEqualTo(DisallowedAction.PLACEHOLDER);
  }

  @Test
  public void defaultPolicy_deniesEveryUri() {
    assertThat(FileUriPolicy.defaultPolicy()).isSameInstanceAs(FileUriPolicy.denyAll());
  }

  @Test
  public void trustUriSchemes_admitsHostlessAndHostedUrisOfThatScheme() {
    FileUriPolicy policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build();

    assertThat(allowed(policy, "blobstore:///blobstore/prod/support/upload/abc123")).isTrue();
    assertThat(allowed(policy, "blobstore://blob-123")).isTrue();
    assertThat(allowed(policy, "BLOBSTORE:///blobstore/prod/abc")).isTrue();
  }

  @Test
  public void trustUriSchemes_admitsBlobstoreNamesAsAppsMintThem() {
    FileUriPolicy policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build();

    for (String uri :
        new String[] {
          "blobstore:///blobstore/global/support-guidance/upload/prod/0b7e4c1a-1f2e-4d3c-9a8b-7c6d5e4f3a2b",
          "blobstore:///support-guidance/clone/prod/global::0b7e4c1a-1f2e-4d3c",
          "blobstore:///blobstore/prod:support-attachments/0b7e4c1a",
        }) {
      assertWithMessage(uri).that(allowed(policy, uri)).isTrue();
    }
  }

  @Test
  public void trustUriSchemes_keepsOtherSchemesDenied() {
    FileUriPolicy policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build();

    assertThat(allowed(policy, "gs://victim-bucket/salaries.csv")).isFalse();
    assertThat(allowed(policy, "other:///blobstore/prod/abc")).isFalse();
    assertThat(allowed(policy, "files/abc-123")).isFalse();
  }

  @Test
  public void trustUriSchemes_stillDeniesNeverSafeHostsAndTraversal() {
    FileUriPolicy policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build();

    assertThat(allowed(policy, "blobstore:///blobstore/prod/../../etc/passwd")).isFalse();
    assertThat(allowed(policy, "blobstore:///blobstore/%2e%2e/secret")).isFalse();
    assertThat(allowed(policy, "blobstore://localhost/abc")).isFalse();
    assertThat(allowed(policy, "blobstore://169.254.169.254/abc")).isFalse();
    assertThat(allowed(policy, "blobstore:abc")).isFalse();
  }

  @Test
  public void trustUriSchemes_deniesQueryFragmentAndHostSmuggling() {
    FileUriPolicy policy = FileUriPolicy.builder().trustUriSchemes("blobstore").build();

    for (String uri :
        new String[] {
          "blobstore:///prod/?/../../etc/passwd",
          "blobstore:///prod/a#/../../etc/passwd",
          "blobstore:///prod/?%2e%2e/secret",
          "blobstore://?x=../../etc/passwd",
          "blobstore://#../../etc/passwd",
          "blobstore:////localhost/etc/passwd",
          "blobstore:////169.254.169.254/computeMetadata/v1/",
          "blobstore:/prod/abc",
          "blobstore://u:p@localhost/abc",
          "blobstore://[::1]/abc",
          "blobstore:///prod/%252e%252e/secret",
          "blobstore:///prod/..;x/secret",
        }) {
      assertWithMessage(uri).that(allowed(policy, uri)).isFalse();
    }
  }

  @Test
  public void trustUriSchemes_doesNotWidenTheSessionScopedArtifactCheck() {
    FileUriPolicy policy =
        FileUriPolicy.builder().trustUriSchemes("blobstore").build().forSession("app", "u", "s");

    assertThat(
            allowed(
                policy,
                "artifact://apps/app/users/other/sessions/s2/artifacts/secret.pdf/versions/0"))
        .isFalse();
  }

  @Test
  public void trustUriSchemes_rejectsSchemesThatCannotBeTrusted() {
    FileUriPolicy.Builder builder = FileUriPolicy.builder();

    for (String scheme :
        new String[] {
          "file",
          "data",
          "javascript",
          "ftp",
          "jar",
          "gs",
          "https",
          "http",
          "artifact",
          "Blobstore",
          "",
          "1x",
          null
        }) {
      assertThrows(IllegalArgumentException.class, () -> builder.trustUriSchemes(scheme));
    }
    assertThrows(
        IllegalArgumentException.class, () -> builder.trustUriSchemes("blobstore", "file"));
    assertThat(allowed(builder.build(), "blobstore:///prod/abc")).isFalse();
  }

  @Test
  public void trustUriSchemes_survivesPolicyCopies() {
    FileUriPolicy policy =
        FileUriPolicy.builder()
            .trustUriSchemes("blobstore")
            .onDisallowed(FileUriPolicy.DisallowedAction.REJECT)
            .build()
            .withPlaceholders()
            .withOwnArtifacts("artifacts")
            .forSession("app", "user", "session");

    assertThat(allowed(policy, "blobstore:///blobstore/prod/abc")).isTrue();
  }

  private static boolean allowed(FileUriPolicy policy, String uri) {
    return policy.isAllowed(FileUriContext.of(uri, null, null));
  }

  @Test
  public void allowStandardUris_deniesOtherSchemes() {
    FileUriPolicy policy = FileUriPolicy.allowStandardUris();

    for (String uri :
        ImmutableList.of(
            "ftps://h.example.com/x",
            "sftp://h.example.com/x",
            "gopher://h.example.com/x",
            "dict://h.example.com:2628/x",
            "ldap://h.example.com/x",
            "smb://h.example.com/x",
            "blobstore://test/file.pdf")) {
      assertWithMessage(uri).that(policy.isAllowed(context(uri))).isFalse();
    }
    assertThat(policy.isAllowed(context("HTTP://example.com/f"))).isTrue();
  }

  @Test
  public void predicateOrPrefix_canAdmitOtherSchemes() {
    assertThat(
            FileUriPolicy.builder()
                .predicate(c -> c.uri().startsWith("blobstore://"))
                .build()
                .isAllowed(context("blobstore://test/file.pdf")))
        .isTrue();
    assertThat(
            FileUriPolicy.allowPrefixes("blobstore://test/")
                .isAllowed(context("blobstore://test/file.pdf")))
        .isTrue();
  }

  @Test
  public void allowStandardUris_admitsOrdinaryUris() {
    FileUriPolicy policy = FileUriPolicy.allowStandardUris();

    assertThat(policy.isAllowed(context("gs://bucket/path/f.pdf"))).isTrue();
    assertThat(policy.isAllowed(context("https://example.com/f.png?x=1"))).isTrue();
    assertThat(policy.isAllowed(context("https://example.com:8443/f.png"))).isTrue();
    assertThat(policy.isAllowed(context("gs://123456/f.pdf"))).isTrue();
    assertThat(policy.isAllowed(context("gs://0xbucket/f.pdf"))).isTrue();
    assertThat(policy.isAllowed(context("gs://my_bucket.example.com/f.pdf"))).isTrue();
  }

  @Test
  public void unencodedArtifactNames_areJudgedLikeEncodedOnes() {
    // GcsArtifactService links are "gs://" + bucket + "/" + blob name, with the name unencoded.
    FileUriPolicy prefixes = FileUriPolicy.allowPrefixes("gs://artifacts/app/user/");
    FileUriContext spaces = context("gs://artifacts/app/user/session/my report.pdf/0");
    FileUriContext percentAndBrackets =
        context("gs://artifacts/app/user/session/100% done [v2].txt/1");
    FileUriContext nonAsciiAndBraces =
        context("gs://artifacts/app/user/session/caf\u00e9 {d}.md/0");

    assertThat(FileUriPolicy.allowStandardUris().isAllowed(spaces)).isTrue();
    assertThat(FileUriPolicy.allowStandardUris().isAllowed(percentAndBrackets)).isTrue();
    assertThat(FileUriPolicy.allowStandardUris().isAllowed(nonAsciiAndBraces)).isTrue();
    assertThat(prefixes.isAllowed(spaces)).isTrue();
    assertThat(prefixes.isAllowed(percentAndBrackets)).isTrue();
    assertThat(prefixes.isAllowed(nonAsciiAndBraces)).isTrue();
    assertThat(prefixes.isAllowed(context("gs://artifacts/app/other/s/my report.pdf/0"))).isFalse();
  }

  @Test
  public void unencodedPath_withShortHost_isEncodedFromTheFirstSlash() {
    // The host is shorter than the scheme, so the path's first slash comes soon after "://".
    FileUriContext shortHost = context("https://a.co/my report.pdf");

    assertThat(FileUriPolicy.allowStandardUris().isAllowed(shortHost)).isTrue();
    assertThat(FileUriPolicy.allowPrefixes("https://a.co/").isAllowed(shortHost)).isTrue();
  }

  @Test
  public void allowPrefixes_admitsHttpPathWithEncodedSlash() {
    String firebaseLink =
        "https://firebasestorage.googleapis.com/v0/b/bkt/o/dir%2Ffile.png?alt=media";

    assertThat(
            FileUriPolicy.allowPrefixes("https://firebasestorage.googleapis.com/v0/b/bkt/o/")
                .isAllowed(context(firebaseLink)))
        .isTrue();
    assertThat(FileUriPolicy.allowStandardUris().isAllowed(context(firebaseLink))).isTrue();
  }

  @Test
  public void allowPrefixes_readsGcsQuestionMarkAndHashAsPartOfObjectName() {
    FileUriPolicy policy = FileUriPolicy.allowPrefixes("gs://shared/inbox/");

    assertThat(policy.isAllowed(context("gs://shared/inbox/C# notes.md"))).isTrue();
    assertThat(policy.isAllowed(context("gs://shared/inbox/why?.txt"))).isTrue();
    assertThat(policy.isAllowed(context("gs://shared/inbox?/a"))).isFalse();
    assertThat(policy.isAllowed(context("gs://shared/in#box/a"))).isFalse();
  }

  @Test
  public void allowStandardUris_admitsPathsWithEmptySegments() {
    // These stay on the URI's own host and under its prefix even where "//" is collapsed.
    for (String uri :
        ImmutableList.of(
            "https://example.com/a//b",
            "https://web.archive.org/web/2020/https://example.com/x",
            "gs://bucket//f")) {
      assertWithMessage(uri)
          .that(FileUriPolicy.allowStandardUris().isAllowed(context(uri)))
          .isTrue();
    }
    assertThat(
            FileUriPolicy.allowPrefixes("https://example.com/inbox/")
                .isAllowed(context("https://example.com//inbox/x")))
        .isFalse();
  }

  @Test
  public void allowStandardUris_admitsHostWithTrailingDot() {
    // A fully qualified name may end in "."; denied hosts stay denied with or without it.
    assertThat(FileUriPolicy.allowStandardUris().isAllowed(context("https://cdn.example.com./f")))
        .isTrue();
    assertThat(FileUriPolicy.allowStandardUris().isAllowed(context("http://localhost./f")))
        .isFalse();
  }

  @Test
  public void allowPrefixes_comparesHostCaseInAsciiOnly() {
    FileUriPolicy policy = FileUriPolicy.allowPrefixes("https://k.example.com/");

    assertThat(policy.isAllowed(context("https://K.EXAMPLE.COM/f"))).isTrue();
    assertThat(policy.isAllowed(context("https://\u212A.example.com/f"))).isFalse();
  }

  @Test
  public void filesApiName_isAdmittedOnlyByAllowStandardUrisOrPredicate() {
    FileUriContext filesApiName = context("files/abc-123");

    assertThat(FileUriPolicy.denyAll().isAllowed(filesApiName)).isFalse();
    assertThat(FileUriPolicy.allowPrefixes("gs://inbox/in/").isAllowed(filesApiName)).isFalse();
    assertThat(FileUriPolicy.allowStandardUris().isAllowed(filesApiName)).isTrue();
    assertThat(
            FileUriPolicy.builder()
                .predicate(c -> c.uri().startsWith("files/"))
                .build()
                .isAllowed(filesApiName))
        .isTrue();
  }

  @Test
  public void allowPrefixes_admitsUrisUnderPrefix() {
    FileUriPolicy policy = FileUriPolicy.allowPrefixes("gs://shared/inbox/");

    assertThat(policy.isAllowed(context("gs://shared/inbox/f.pdf"))).isTrue();
    assertThat(policy.isAllowed(context("gs://shared/inbox/sub/f.pdf"))).isTrue();
    assertThat(policy.isAllowed(context("GS://SHARED/inbox/f.pdf"))).isTrue();
  }

  @Test
  public void allowPrefixes_deniesUrisOutsidePrefix() {
    FileUriPolicy policy = FileUriPolicy.allowPrefixes("gs://shared/inbox/");

    assertThat(policy.isAllowed(context("gs://shared/inbox-other/f.pdf"))).isFalse();
    assertThat(policy.isAllowed(context("gs://shared-other/inbox/f.pdf"))).isFalse();
    assertThat(policy.isAllowed(context("gs://shared/f.pdf"))).isFalse();
    assertThat(policy.isAllowed(context("gs://shared/INBOX/f.pdf"))).isFalse();
    assertThat(policy.isAllowed(context("https://shared/inbox/f.pdf"))).isFalse();
    assertThat(policy.isAllowed(context("gs://shared/inbox/../secret"))).isFalse();
    assertThat(policy.isAllowed(context("gs://shared/inbox/%2e%2e/secret"))).isFalse();
  }

  @Test
  public void allowPrefixes_matchesAnyOfSeveralPrefixes() {
    FileUriPolicy policy =
        FileUriPolicy.allowPrefixes("gs://inbox/in/", "https://cdn.example.com/");

    assertThat(policy.isAllowed(context("gs://inbox/in/f"))).isTrue();
    assertThat(policy.isAllowed(context("https://cdn.example.com/img.png"))).isTrue();
    assertThat(policy.isAllowed(context("https://cdn.example.com.evil.test/img.png"))).isFalse();
  }

  @Test
  public void allowPrefix_rejectsMalformedPrefixes() {
    FileUriPolicy.Builder builder = FileUriPolicy.builder();

    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix(null));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix(""));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("gs://bucket/a\tb/"));

    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("gs://bucket"));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("gs://bucket/path"));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("gs://"));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("bucket/path/"));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("file:///tmp/"));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("http://127.0.0.1/"));
    assertThrows(
        IllegalArgumentException.class, () -> builder.allowPrefix("https://example.com/?q=1/"));
    assertThrows(IllegalArgumentException.class, () -> builder.allowPrefix("gs://bucket/../"));
  }

  @Test
  public void predicate_admitsWhatPrefixesDoNot() {
    FileUriPolicy policy =
        FileUriPolicy.builder()
            .allowPrefix("gs://inbox/in/")
            .predicate(
                c -> Objects.equals(c.mimeType(), "image/png") && c.uri().startsWith("https://"))
            .build();

    assertThat(policy.isAllowed(context("gs://inbox/in/f"))).isTrue();
    assertThat(policy.isAllowed(FileUriContext.of("https://x.test/i.png", "image/png", null)))
        .isTrue();
    assertThat(policy.isAllowed(FileUriContext.of("https://x.test/i.pdf", "application/pdf", null)))
        .isFalse();
  }

  @Test
  public void builder_setsDisallowedAction() {
    FileUriPolicy policy = FileUriPolicy.builder().onDisallowed(DisallowedAction.REJECT).build();

    assertThat(policy.onDisallowed()).isEqualTo(DisallowedAction.REJECT);
  }

  @Test
  public void allowOwnArtifacts_admitsSessionAndUserScopedArtifacts() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");

    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/report.pdf/0"))).isTrue();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/user/user:notes/3")))
        .isTrue();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/dir/my report.pdf/1")))
        .isTrue();
    assertThat(policy.isAllowed(sessionContext("GS://ARTIFACTS/app/u1/s1/report.pdf/0"))).isTrue();
  }

  @Test
  public void allowOwnArtifacts_deniesArtifactsOfOtherSessions() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");

    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s2/report.pdf/0"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u2/s1/report.pdf/0"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u2/user/notes/0"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/other/u1/s1/report.pdf/0")))
        .isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://elsewhere/app/u1/s1/report.pdf/0"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("https://artifacts/app/u1/s1/report.pdf/0")))
        .isFalse();
  }

  @Test
  public void allowOwnArtifacts_deniesPathsThatAreNotArtifactObjects() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");

    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/report.pdf"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/report.pdf/"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/../s2/a/0"))).isFalse();
  }

  @Test
  public void allowOwnArtifacts_readsQuestionMarkAndHashAsPartOfTheObjectName() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");

    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/C# notes/0"))).isTrue();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1?/a/0"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1#/s1/a/0"))).isFalse();
  }

  @Test
  public void allowOwnArtifacts_deniesWithoutSession() {
    assertThat(
            FileUriPolicy.allowOwnArtifacts("artifacts")
                .isAllowed(context("gs://artifacts/app/u1/s1/report.pdf/0")))
        .isFalse();
  }

  @Test
  public void allowOwnArtifacts_comparesWholeSegments() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");
    // An id containing "/" must not stretch over the next segment.
    FileUriContext slashUser =
        context("gs://artifacts/app/u1/s1/s1/a/0").withSession("app", "u1/s1", "s1");

    assertThat(policy.isAllowed(slashUser)).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1x/s1/a/0"))).isFalse();
  }

  @Test
  public void allowOwnArtifacts_deniesIdsThatArePercentEncoded() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");
    // A fetcher may or may not decode "%40", so neither spelling can be trusted to name the object.
    FileUriContext encodedForAtSign =
        context("gs://artifacts/app/a%40x/s1/a/0").withSession("app", "a@x", "s1");
    FileUriContext literalPercent =
        context("gs://artifacts/app/a%40x/s1/a/0").withSession("app", "a%40x", "s1");
    FileUriContext literalAtSign =
        context("gs://artifacts/app/a@x/s1/a/0").withSession("app", "a@x", "s1");

    FileUriContext encodedApp =
        context("gs://artifacts/a%40x/u1/s1/a/0").withSession("a%40x", "u1", "s1");
    FileUriContext encodedSession =
        context("gs://artifacts/app/u1/a%40x/a/0").withSession("app", "u1", "a%40x");

    assertThat(policy.isAllowed(encodedForAtSign)).isFalse();
    assertThat(policy.isAllowed(encodedApp)).isFalse();
    assertThat(policy.isAllowed(encodedSession)).isFalse();
    assertThat(policy.isAllowed(literalPercent)).isFalse();
    assertThat(policy.isAllowed(literalAtSign)).isTrue();
  }

  @Test
  public void allowOwnArtifacts_deniesOtherContextWhoseIdExtendsTheCallers() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");
    // Context "X/user" stores under A2A_USER_X/user/X/user/...; context "X" must not reach it.
    FileUriContext caller =
        context("gs://artifacts/app/A2A_USER_X/user/X/user/secret.pdf/0")
            .withSession("app", "A2A_USER_X", "X");
    FileUriContext ownUserArtifact =
        context("gs://artifacts/app/A2A_USER_X/user/user:notes/0")
            .withSession("app", "A2A_USER_X", "X");

    assertThat(policy.isAllowed(caller)).isFalse();
    assertThat(policy.isAllowed(ownUserArtifact)).isTrue();
  }

  @Test
  public void allowOwnArtifacts_matchesAppNameThatContainsSlashes() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");
    String engine = "projects/p/locations/us-central1/reasoningEngines/123";

    assertThat(
            policy.isAllowed(
                context("gs://artifacts/" + engine + "/u1/s1/report.pdf/0")
                    .withSession(engine, "u1", "s1")))
        .isTrue();
    assertThat(
            policy.isAllowed(
                context(
                        "gs://artifacts/projects/p/locations/us-central1/reasoningEngines/1234/u1/s1/a/0")
                    .withSession(engine, "u1", "s1")))
        .isFalse();
    assertThat(
            policy.isAllowed(
                context("gs://artifacts/projects/p/u1/s1/report.pdf/0")
                    .withSession(engine, "u1", "s1")))
        .isFalse();
  }

  @Test
  public void allowOwnArtifacts_deniesEmptyIdsAndEmptySegments() {
    FileUriPolicy policy = FileUriPolicy.allowOwnArtifacts("artifacts");

    assertThat(policy.isAllowed(context("gs://artifacts/app/u1//f/0").withSession("app", "u1", "")))
        .isFalse();
    assertThat(policy.isAllowed(context("gs://artifacts/app//s1/f/0").withSession("app", "", "s1")))
        .isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1//f/0"))).isFalse();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app//s1/f/0"))).isFalse();
    // An empty segment inside the session's own folder stays inside it.
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/dir//f/0"))).isTrue();
  }

  @Test
  public void forSession_onBoundPolicy_replacesTheSession() {
    FileUriPolicy rebound =
        FileUriPolicy.allowOwnArtifacts("artifacts")
            .forSession("app", "u1", "s1")
            .forSession("app", "u2", "s2");

    assertThat(rebound.isAllowed(context("gs://artifacts/app/u2/s2/a.pdf/0"))).isTrue();
    assertThat(rebound.isAllowed(context("gs://artifacts/app/u1/s1/a.pdf/0"))).isFalse();
  }

  @Test
  public void forSession_keepsSessionNamedByTheContext() {
    FileUriPolicy bound =
        FileUriPolicy.allowOwnArtifacts("artifacts").forSession("app", "u1", "s1");

    assertThat(
            bound.isAllowed(
                context("gs://artifacts/app/u2/s2/a.pdf/0").withSession("app", "u2", "s2")))
        .isTrue();
    assertThat(
            bound.isAllowed(
                context("gs://artifacts/app/u1/s1/a.pdf/0").withSession("app", "u2", "s2")))
        .isFalse();
  }

  @Test
  public void forSession_bindsTheSessionForOwnArtifacts() {
    FileUriPolicy bound =
        FileUriPolicy.allowOwnArtifacts("artifacts").forSession("app", "u1", "s1");

    assertThat(bound.isAllowed(context("gs://artifacts/app/u1/s1/a.pdf/0"))).isTrue();
    assertThat(bound.isAllowed(context("gs://artifacts/app/u2/s1/a.pdf/0"))).isFalse();
    assertThat(bound.allowsOwnArtifacts()).isTrue();
    assertThat(bound.onDisallowed()).isEqualTo(DisallowedAction.PLACEHOLDER);
    assertThat(FileUriPolicy.allowStandardUris().allowsOwnArtifacts()).isFalse();
  }

  @Test
  public void allowOwnArtifacts_rejectsBucketThatIsNotABucketName() {
    assertThrows(IllegalArgumentException.class, () -> FileUriPolicy.allowOwnArtifacts("gs://b"));
    assertThrows(IllegalArgumentException.class, () -> FileUriPolicy.allowOwnArtifacts("b/app"));
    assertThrows(IllegalArgumentException.class, () -> FileUriPolicy.allowOwnArtifacts("Bucket"));
  }

  @Test
  public void builder_combinesOwnArtifactsWithPrefixes() {
    FileUriPolicy policy =
        FileUriPolicy.builder()
            .allowPrefix("gs://shared/inbox/")
            .allowOwnArtifacts("artifacts")
            .build();

    assertThat(policy.isAllowed(sessionContext("gs://shared/inbox/a.pdf"))).isTrue();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u1/s1/a.pdf/0"))).isTrue();
    assertThat(policy.isAllowed(sessionContext("gs://artifacts/app/u2/s1/a.pdf/0"))).isFalse();
  }

  private static FileUriContext context(String uri) {
    return FileUriContext.of(uri, null, null);
  }

  private static FileUriContext sessionContext(String uri) {
    return context(uri).withSession("app", "u1", "s1");
  }
}
