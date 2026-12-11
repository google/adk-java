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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.adk.annotations.Experimental;
import com.google.common.base.Ascii;
import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Decides which file URIs from a caller or a remote agent may reach the model.
 *
 * <p>A model backend fetches a file URI with the agent's own credentials, so a URI chosen by a
 * caller or a remote agent can read anything the agent can. {@link #denyAll()} admits none but
 * references to the session's own artifacts.
 */
public final class FileUriPolicy {

  /** What to do with a file part whose URI the policy does not admit. */
  public enum DisallowedAction {
    /** Replace the part with a text note saying a file reference was not loaded. */
    PLACEHOLDER,
    /** Remove the part. */
    DROP,
    /**
     * Fail a caller's new message with {@link DisallowedFileUriException} before it is stored.
     * Under {@link Builder#checkAllContent()}, a disallowed URI elsewhere in a model request, such
     * as one in the session's history, becomes a placeholder instead, so it cannot fail every later
     * model call.
     */
    REJECT
  }

  /**
   * A file reference as seen by a policy predicate, with the ADK session it arrived in when the
   * caller knows it.
   */
  public static final class FileUriContext {
    private final String uri;
    private final @Nullable String mimeType;
    private final @Nullable String name;
    private final @Nullable String appName;
    private final @Nullable String userId;
    private final @Nullable String sessionId;

    private FileUriContext(
        String uri,
        @Nullable String mimeType,
        @Nullable String name,
        @Nullable String appName,
        @Nullable String userId,
        @Nullable String sessionId) {
      this.uri = checkNotNull(uri, "uri");
      this.mimeType = mimeType;
      this.name = name;
      this.appName = appName;
      this.userId = userId;
      this.sessionId = sessionId;
    }

    public static FileUriContext of(String uri, @Nullable String mimeType, @Nullable String name) {
      return new FileUriContext(uri, mimeType, name, null, null, null);
    }

    /** Returns a copy of this context that names the ADK session the file reference arrived in. */
    public FileUriContext withSession(String appName, String userId, String sessionId) {
      return new FileUriContext(
          uri,
          mimeType,
          name,
          checkNotNull(appName, "appName"),
          checkNotNull(userId, "userId"),
          checkNotNull(sessionId, "sessionId"));
    }

    public String uri() {
      return uri;
    }

    public @Nullable String mimeType() {
      return mimeType;
    }

    public @Nullable String name() {
      return name;
    }

    public @Nullable String appName() {
      return appName;
    }

    public @Nullable String userId() {
      return userId;
    }

    public @Nullable String sessionId() {
      return sessionId;
    }
  }

  // The schemes model backends fetch; allowStandardUris() admits no others.
  private static final ImmutableSet<String> STANDARD_SCHEMES =
      ImmutableSet.of("gs", "http", "https");
  // Never fetched for a model, whichever policy is set.
  private static final ImmutableSet<String> DENIED_SCHEMES =
      ImmutableSet.of("file", "data", "javascript", "ftp", "jar");
  // Loopback aliases, every name the GCE metadata server answers to, and the EC2 metadata names.
  private static final ImmutableSet<String> DENIED_HOSTS =
      ImmutableSet.of(
          "localhost",
          "localhost.localdomain",
          "ip6-localhost",
          "ip6-loopback",
          "metadata",
          "metadata.goog",
          "metadata.google",
          "metadata.google.internal",
          "instance-data",
          "instance-data.ec2.internal");
  private static final ImmutableList<String> DENIED_ENCODINGS =
      ImmutableList.of("%2e", "%2f", "%5c");
  // An HTTP server reads an encoded "/" as part of a segment name, as in Firebase Storage links
  // (.../o/dir%2Ffile.png); dot segments are still checked once the path is decoded.
  private static final ImmutableList<String> DENIED_HTTP_ENCODINGS = ImmutableList.of("%2e", "%5c");
  private static final Pattern FILES_API_NAME = Pattern.compile("files/[a-z0-9-]{1,64}");
  private static final Pattern GCS_BUCKET = Pattern.compile("[a-z0-9][a-z0-9._-]{1,220}[a-z0-9]");
  private static final Pattern HOST_AND_PORT = Pattern.compile("([a-z0-9._-]+)(?::[0-9]{1,5})?");
  // ASCII characters java.net.URI rejects in a path, query or fragment. Non-ASCII is allowed there.
  private static final CharMatcher ILLEGAL_PATH_CHARS = CharMatcher.anyOf(" \"<>[]^`{|}");
  // A GCS object name is the whole string after the bucket, so "?" and "#" are part of it.
  private static final CharMatcher SEGMENT_SUFFIX_START = CharMatcher.anyOf(";?#");
  private static final CharMatcher GCS_LITERAL_CHARS =
      ILLEGAL_PATH_CHARS.or(CharMatcher.anyOf("?#"));
  private static final CharMatcher HEX_DIGITS =
      CharMatcher.inRange('0', '9')
          .or(CharMatcher.inRange('a', 'f'))
          .or(CharMatcher.inRange('A', 'F'));
  private static final String HEX = "0123456789ABCDEF";
  // GcsArtifactService keeps user-scoped artifacts under this name in place of a session id, and
  // gives their filenames this prefix.
  private static final String USER_NAMESPACE = "user";
  private static final String USER_FILENAME_PREFIX = "user:";

  private static final int MAX_PLACEHOLDER_VALUE_LENGTH = 128;
  private static final ImmutableSet<String> LOGGED_URI_SCHEMES =
      ImmutableSet.of("gs", "https", "http", "file", "data", "ftp", "s3");

  private static final FileUriPolicy DENY_ALL =
      new FileUriPolicy(
          false,
          ImmutableList.of(),
          ImmutableSet.of(),
          ImmutableSet.of(),
          null,
          DisallowedAction.PLACEHOLDER,
          false);
  private static final FileUriPolicy ALLOW_STANDARD =
      new FileUriPolicy(
          true,
          ImmutableList.of(),
          ImmutableSet.of(),
          ImmutableSet.of(),
          null,
          DisallowedAction.PLACEHOLDER,
          false);
  // ADK's own artifact references, which only the session-scoped check may admit.
  private static final String ARTIFACT_SCHEME = "artifact";
  // A scheme name: a letter, then letters, digits, "+", "-" or ".".
  private static final Pattern SCHEME = Pattern.compile("[a-z][a-z0-9+.-]*");

  private final boolean allowStandard;
  private final ImmutableList<URI> allowedPrefixes;
  private final ImmutableSet<String> ownArtifactBuckets;
  private final ImmutableSet<String> trustedSchemes;
  private final @Nullable Predicate<FileUriContext> predicate;
  private final DisallowedAction onDisallowed;
  private final boolean checkAllContent;
  // Set by forSession: the session every file reference this policy sees arrived in.
  private final @Nullable FileUriContext boundSession;

  private FileUriPolicy(
      boolean allowStandard,
      ImmutableList<URI> allowedPrefixes,
      ImmutableSet<String> ownArtifactBuckets,
      ImmutableSet<String> trustedSchemes,
      @Nullable Predicate<FileUriContext> predicate,
      DisallowedAction onDisallowed,
      boolean checkAllContent) {
    this(
        allowStandard,
        allowedPrefixes,
        ownArtifactBuckets,
        trustedSchemes,
        predicate,
        onDisallowed,
        checkAllContent,
        null);
  }

  private FileUriPolicy(
      boolean allowStandard,
      ImmutableList<URI> allowedPrefixes,
      ImmutableSet<String> ownArtifactBuckets,
      ImmutableSet<String> trustedSchemes,
      @Nullable Predicate<FileUriContext> predicate,
      DisallowedAction onDisallowed,
      boolean checkAllContent,
      @Nullable FileUriContext boundSession) {
    this.allowStandard = allowStandard;
    this.allowedPrefixes = allowedPrefixes;
    this.ownArtifactBuckets = ownArtifactBuckets;
    this.trustedSchemes = trustedSchemes;
    this.predicate = predicate;
    this.onDisallowed = onDisallowed;
    this.checkAllContent = checkAllContent;
    this.boundSession = boundSession;
  }

  /**
   * The policy ADK applies when none is configured: {@link #denyAll()}, which, like every policy,
   * still admits references to the session's own artifacts once bound to the session.
   */
  public static FileUriPolicy defaultPolicy() {
    return DENY_ALL;
  }

  /**
   * Admits no file URI but the session's own {@code artifact://} references, once bound to the
   * session, and replaces each other one with a placeholder.
   */
  public static FileUriPolicy denyAll() {
    return DENY_ALL;
  }

  /**
   * Admits {@code gs}, {@code http} and {@code https} URIs and Gemini Files API names, except those
   * that are never safe: loopback and IP-literal hosts, the cloud metadata server, and paths that
   * climb out of their directory. Other schemes need a prefix or a predicate.
   *
   * <p>Use this only when every caller and remote agent is trusted with the agent's access.
   */
  public static FileUriPolicy allowStandardUris() {
    return ALLOW_STANDARD;
  }

  /** Admits file URIs under any of {@code prefixes}; see {@link Builder#allowPrefix(String)}. */
  public static FileUriPolicy allowPrefixes(String... prefixes) {
    Builder builder = builder();
    for (String prefix : prefixes) {
      builder.allowPrefix(prefix);
    }
    return builder.build();
  }

  /**
   * Admits the artifacts that {@code GcsArtifactService} stored in {@code bucket} for the session
   * the file reference arrived in, for example on an A2A server the session the caller's context id
   * names. See {@link Builder#allowOwnArtifacts(String)}.
   */
  public static FileUriPolicy allowOwnArtifacts(String bucket) {
    return builder().allowOwnArtifacts(bucket).build();
  }

  /** Returns a builder for a policy that admits nothing until prefixes or a predicate are added. */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * Whether the file reference in {@code context} may be passed to the model.
   *
   * <p>A Gemini Files API name such as {@code files/abc-123} has no scheme or authority, so only
   * {@link #allowStandardUris()} or a predicate can admit it.
   */
  public boolean isAllowed(FileUriContext context) {
    if (boundSession != null && context.sessionId() == null) {
      context =
          context.withSession(
              boundSession.appName(), boundSession.userId(), boundSession.sessionId());
    }
    if (isOwnArtifactReference(context)) {
      return true;
    }
    if (FILES_API_NAME.matcher(context.uri()).matches()) {
      return allowStandard || (predicate != null && predicate.test(context));
    }
    if (!trustedSchemes.isEmpty() && isTrustedSchemeUri(context.uri())) {
      return true;
    }
    Optional<URI> parsed = parseSafe(context.uri());
    if (parsed.isEmpty()) {
      return false;
    }
    URI uri = parsed.get();
    if (allowStandard) {
      return STANDARD_SCHEMES.contains(Ascii.toLowerCase(uri.getScheme()));
    }
    for (URI prefix : allowedPrefixes) {
      if (isUnder(uri, prefix)) {
        return true;
      }
    }
    return isOwnArtifact(uri, context) || (predicate != null && predicate.test(context));
  }

  /** What happens to a file part whose URI this policy does not admit. */
  public DisallowedAction onDisallowed() {
    return onDisallowed;
  }

  /**
   * Whether ADK also checks every model request, history included, or only a caller's new message;
   * see {@link Builder#checkAllContent()}.
   */
  @Experimental
  public boolean checksAllContent() {
    return checkAllContent;
  }

  /**
   * Returns the placeholder text that stands for a file part a policy does not admit, given the
   * part's caller-chosen name and MIME type, kept on one line and inside their quotes. For use by
   * ADK's converters and flows.
   *
   * @param label what the part was, such as {@code "File reference"}
   */
  @Experimental
  public static String placeholderText(
      String label, @Nullable String name, @Nullable String mimeType) {
    checkNotNull(label, "label");
    return String.format(
        "[%s not loaded: name=\"%s\", mime=\"%s\"]",
        label, sanitizeForPlaceholder(name), sanitizeForPlaceholder(mimeType));
  }

  /** Names a URI's scheme for logs, without echoing caller-chosen text. For use by ADK. */
  @Experimental
  public static String loggableScheme(@Nullable String uri) {
    if (uri == null) {
      return "none";
    }
    String lowerUri = Ascii.toLowerCase(uri);
    return LOGGED_URI_SCHEMES.stream()
        .filter(scheme -> lowerUri.startsWith(scheme + ":"))
        .findFirst()
        .orElse("other");
  }

  private static String sanitizeForPlaceholder(@Nullable String value) {
    if (value == null) {
      return "";
    }
    String cleaned =
        value
            .codePoints()
            .map(c -> Character.isISOControl(c) || c == '\u2028' || c == '\u2029' ? ' ' : c)
            .filter(c -> c != '"' && c != '\\')
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString()
            .trim();
    // Counted in code points, so the cut never splits a surrogate pair.
    return cleaned
        .codePoints()
        .limit(MAX_PLACEHOLDER_VALUE_LENGTH)
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
        .toString();
  }

  /** Whether this policy admits a session's own artifacts; see {@link #allowOwnArtifacts}. */
  public boolean allowsOwnArtifacts() {
    return !ownArtifactBuckets.isEmpty();
  }

  /**
   * Returns this policy replacing each URI it does not admit with a placeholder, whatever its own
   * action. For use by ADK, which rejects only a caller's new message.
   */
  @Experimental
  public FileUriPolicy withPlaceholders() {
    return onDisallowed == DisallowedAction.PLACEHOLDER
        ? this
        : new FileUriPolicy(
            allowStandard,
            allowedPrefixes,
            ownArtifactBuckets,
            trustedSchemes,
            predicate,
            DisallowedAction.PLACEHOLDER,
            checkAllContent,
            boundSession);
  }

  /**
   * Returns this policy also admitting the session's own artifacts in {@code bucket}; see {@link
   * Builder#allowOwnArtifacts(String)}.
   *
   * @throws IllegalArgumentException if {@code bucket} is not a valid lowercase bucket name
   */
  @Experimental
  public FileUriPolicy withOwnArtifacts(String bucket) {
    checkArgument(
        bucket != null && GCS_BUCKET.matcher(bucket).matches(),
        "Artifact bucket must be a GCS bucket name, without gs:// or a path");
    if (ownArtifactBuckets.contains(bucket)) {
      return this;
    }
    return new FileUriPolicy(
        allowStandard,
        allowedPrefixes,
        ImmutableSet.<String>builder().addAll(ownArtifactBuckets).add(bucket).build(),
        trustedSchemes,
        predicate,
        onDisallowed,
        checkAllContent,
        boundSession);
  }

  /**
   * Returns this policy applied to file references that arrived in the given ADK session, for code
   * that takes a policy but not a session. Only a policy that knows the session can admit its own
   * artifacts: the GCS ones of {@link Builder#allowOwnArtifacts(String)} and the session's {@code
   * artifact://} references. Calling this on a policy that is already bound replaces the session,
   * and a context that names its own session keeps it.
   */
  public FileUriPolicy forSession(String appName, String userId, String sessionId) {
    return new FileUriPolicy(
        allowStandard,
        allowedPrefixes,
        ownArtifactBuckets,
        trustedSchemes,
        predicate,
        onDisallowed,
        checkAllContent,
        FileUriContext.of("", null, null).withSession(appName, userId, sessionId));
  }

  /**
   * Whether {@code raw} is {@code scheme://host/path} or {@code scheme:///path} for one of {@link
   * #trustedSchemes}, and passes the checks that hold whatever the scheme: a safe host if it names
   * one, or else a path that cannot be read as naming another host; no query or fragment, which a
   * storage backend may read as part of the path; and no path that climbs out of its directory.
   */
  private boolean isTrustedSchemeUri(String raw) {
    int colon = raw.indexOf(':');
    if (colon <= 0 || !raw.startsWith("://", colon)) {
      return false;
    }
    URI uri;
    try {
      uri = new URI(encodeIllegalPathChars(raw));
    } catch (URISyntaxException e) {
      return false;
    }
    String scheme = uri.getScheme();
    if (scheme == null
        || uri.isOpaque()
        || !trustedSchemes.contains(Ascii.toLowerCase(scheme))
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null) {
      return false;
    }
    String authority = uri.getRawAuthority();
    String rawPath = uri.getRawPath();
    if (authority == null) {
      if (rawPath == null || !rawPath.startsWith("/") || rawPath.startsWith("//")) {
        return false;
      }
    } else if (isDeniedAuthority(Ascii.toLowerCase(scheme), authority)) {
      return false;
    }
    return !isDeniedPath(Ascii.toLowerCase(scheme), uri);
  }

  private static boolean isUnder(URI uri, URI prefix) {
    return Ascii.equalsIgnoreCase(prefix.getScheme(), uri.getScheme())
        && Ascii.equalsIgnoreCase(prefix.getRawAuthority(), uri.getRawAuthority())
        && uri.getRawPath().startsWith(prefix.getRawPath());
  }

  /**
   * Whether {@code uri} names an artifact of the session in {@code context}. GcsArtifactService
   * names objects {@code {app}/{userId}/{sessionId}/{filename}/{version}}, or {@code
   * {app}/{userId}/user/user:{name}/{version}} for user-scoped ones. The app name is matched as a
   * prefix, so it may contain {@code /}; user and session ids that contain {@code /} match nothing.
   */
  private boolean isOwnArtifact(URI uri, FileUriContext context) {
    String appName = context.appName();
    // An empty id would match an empty path segment, which "//" in a URI produces.
    if (Strings.isNullOrEmpty(appName)
        || Strings.isNullOrEmpty(context.userId())
        || Strings.isNullOrEmpty(context.sessionId())
        || !Ascii.equalsIgnoreCase(uri.getScheme(), "gs")
        || !ownArtifactBuckets.contains(Ascii.toLowerCase(uri.getRawAuthority()))) {
      return false;
    }
    String appPrefix = "/" + appName + "/";
    String rawPath = uri.getRawPath();
    // Reject "%" in the ids: GCS names are literal, and fetchers differ on decoding.
    if (appName.contains("%") || !rawPath.startsWith(appPrefix)) {
      return false;
    }
    List<String> segments = Splitter.on('/').splitToList(rawPath.substring(appPrefix.length()));
    if (segments.size() < 4
        || Iterables.getLast(segments).isEmpty()
        || segments.subList(0, 2).stream().anyMatch(segment -> segment.contains("%"))
        || !segments.get(0).equals(context.userId())) {
      return false;
    }
    return segments.get(1).equals(context.sessionId())
        || (segments.get(1).equals(USER_NAMESPACE)
            && segments.get(2).startsWith(USER_FILENAME_PREFIX));
  }

  /**
   * Whether {@code context} is an ADK {@code artifact://} reference to an artifact of the session
   * it arrived in: {@code artifact://apps/{app}/users/{userId}/sessions/{sessionId}/artifacts/
   * {filename}/versions/{version}}. A model cannot fetch such a reference, and code that resolves
   * it reads only that session's artifacts, so every policy admits it once bound to the session.
   * User-scoped references, which other sessions of the user share, are not admitted this way.
   */
  private static boolean isOwnArtifactReference(FileUriContext context) {
    String appName = context.appName();
    String userId = context.userId();
    String sessionId = context.sessionId();
    // A session named like the user namespace would read the user-scoped store.
    if (!isPlainSegment(appName)
        || !isPlainSegment(userId)
        || !isPlainSegment(sessionId)
        || sessionId.equals(USER_NAMESPACE)) {
      return false;
    }
    String prefix =
        "artifact://apps/"
            + appName
            + "/users/"
            + userId
            + "/sessions/"
            + sessionId
            + "/artifacts/";
    String uri = context.uri();
    if (!uri.startsWith(prefix)) {
      return false;
    }
    String rest = uri.substring(prefix.length());
    int versions = rest.lastIndexOf("/versions/");
    if (versions <= 0) {
      return false;
    }
    String version = rest.substring(versions + "/versions/".length());
    if (version.isEmpty() || !version.chars().allMatch(c -> c >= '0' && c <= '9')) {
      return false;
    }
    String filename = rest.substring(0, versions);
    // A "user:" filename names the user-scoped artifact every session of the user shares.
    if (filename.startsWith(USER_FILENAME_PREFIX)) {
      return false;
    }
    // The filename may hold "/", as ADK artifact names can, but each part must be plain.
    return Splitter.on('/').splitToStream(filename).allMatch(FileUriPolicy::isPlainSegment);
  }

  /**
   * Whether {@code segment} is one path segment that every resolver reads the same way: non-empty,
   * not {@code .} or {@code ..}, and free of separators, escapes, query or fragment marks, and
   * control or line-separator characters.
   */
  private static boolean isPlainSegment(@Nullable String segment) {
    if (Strings.isNullOrEmpty(segment) || segment.equals(".") || segment.equals("..")) {
      return false;
    }
    return segment
        .codePoints()
        .noneMatch(c ->
            c == '/'
                || c == '\\'
                || c == '%'
                || c == '?'
                || c == '#'
                || Character.isISOControl(c)
                || c == '\u0085'
                || c == '\u2028'
                || c == '\u2029');
  }

  /** Parses {@code raw}, or returns empty when it is malformed or never safe to fetch. */
  private static Optional<URI> parseSafe(@Nullable String raw) {
    if (raw == null) {
      return Optional.empty();
    }
    URI uri;
    try {
      uri = new URI(encodeIllegalPathChars(raw));
    } catch (URISyntaxException e) {
      return Optional.empty();
    }
    String scheme = uri.getScheme();
    String authority = uri.getRawAuthority();
    if (scheme == null
        || uri.isOpaque()
        || DENIED_SCHEMES.contains(Ascii.toLowerCase(scheme))
        || authority == null
        || isDeniedAuthority(Ascii.toLowerCase(scheme), authority)
        || isDeniedPath(Ascii.toLowerCase(scheme), uri)) {
      return Optional.empty();
    }
    return Optional.of(uri);
  }

  /**
   * Percent-encodes characters that {@link URI} rejects after the authority, such as the spaces in
   * {@code gs://bucket/my report.pdf}, which ADK's own GCS artifact links contain. For {@code
   * gs://} it also encodes {@code ?} and {@code #}, so the path checks see the whole object name
   * rather than stopping at what would otherwise parse as a query or fragment. Characters before
   * the authority ends are left alone, so the authority checks still see them.
   */
  private static String encodeIllegalPathChars(String raw) {
    boolean isGcs = Ascii.toLowerCase(raw).startsWith("gs://");
    CharMatcher toEncode = isGcs ? GCS_LITERAL_CHARS : ILLEGAL_PATH_CHARS;
    // Without "://" there is no authority, and parseSafe denies the URI whatever this returns.
    int authorityStart = raw.indexOf("://") + 3;
    int pathStart =
        isGcs
            ? CharMatcher.anyOf("/?#").indexIn(raw, authorityStart)
            : raw.indexOf('/', authorityStart);
    if (pathStart == -1) {
      return raw;
    }
    StringBuilder encoded = new StringBuilder(raw.substring(0, pathStart));
    for (int i = pathStart; i < raw.length(); i++) {
      char c = raw.charAt(i);
      boolean isEscape =
          c == '%'
              && i + 2 < raw.length()
              && HEX_DIGITS.matches(raw.charAt(i + 1))
              && HEX_DIGITS.matches(raw.charAt(i + 2));
      if (toEncode.matches(c) || (c == '%' && !isEscape)) {
        encoded.append('%').append(HEX.charAt(c >> 4)).append(HEX.charAt(c & 0xf));
      } else {
        encoded.append(c);
      }
    }
    return encoded.toString();
  }

  private static boolean isDeniedAuthority(String scheme, String authority) {
    // Both patterns below admit only ASCII letters, digits and ".-_", so user-info ("u:p@"),
    // percent escapes and non-ASCII characters, which can spell a denied host in a form the checks
    // miss (such as %6c%6f%63%61%6c%68%6f%73%74 or an ideographic full stop), never pass.
    String host = Ascii.toLowerCase(authority);
    if (scheme.equals("gs")) {
      // A bucket name, not a network host; it may be all digits.
      return !GCS_BUCKET.matcher(host).matches();
    }
    // A host with at most a numeric port; this also rejects bracketed and bare IPv6 literals.
    Matcher hostAndPort = HOST_AND_PORT.matcher(host);
    if (!hostAndPort.matches()) {
      return true;
    }
    host = hostAndPort.group(1);
    while (host.endsWith(".")) {
      host = host.substring(0, host.length() - 1);
    }
    if (host.isEmpty() || DENIED_HOSTS.contains(host) || host.endsWith(".localhost")) {
      return true;
    }
    // No registered top-level domain is numeric, so a numeric or hex last label is an IP address
    // in one of its many spellings (127.0.0.1, 2130706433, 0x7f.1).
    String lastLabel = host.substring(host.lastIndexOf('.') + 1);
    return lastLabel.chars().allMatch(Character::isDigit) || lastLabel.startsWith("0x");
  }

  private static boolean isDeniedPath(String scheme, URI uri) {
    String rawPath = uri.getRawPath();
    if (rawPath == null) {
      return true;
    }
    String lowerRawPath = Ascii.toLowerCase(rawPath);
    ImmutableList<String> deniedRawEncodings =
        scheme.equals("http") || scheme.equals("https") ? DENIED_HTTP_ENCODINGS : DENIED_ENCODINGS;
    if (deniedRawEncodings.stream().anyMatch(lowerRawPath::contains)) {
      return true;
    }
    String path = uri.getPath();
    if (path.indexOf('\\') >= 0 || path.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
      return true;
    }
    // A fetcher that decodes again would turn %252e%252e or %2%65%2%65 into a traversal.
    String lowerPath = Ascii.toLowerCase(path);
    if (DENIED_ENCODINGS.stream().anyMatch(lowerPath::contains)) {
      return true;
    }
    for (String segment : Splitter.on('/').split(path)) {
      // Servlet containers drop ";params" from a segment, so "..;x" also climbs; so does "..?x" in
      // a
      // gs:// object name once a fetcher maps it to an HTTP URL.
      int end = SEGMENT_SUFFIX_START.indexIn(segment);
      String name = end >= 0 ? segment.substring(0, end) : segment;
      if (name.equals(".") || name.equals("..")) {
        return true;
      }
    }
    return false;
  }

  /** Builder for {@link FileUriPolicy}. */
  public static final class Builder {
    private final ImmutableList.Builder<URI> allowedPrefixes = ImmutableList.builder();
    private final ImmutableSet.Builder<String> ownArtifactBuckets = ImmutableSet.builder();
    private final ImmutableSet.Builder<String> trustedSchemes = ImmutableSet.builder();
    private @Nullable Predicate<FileUriContext> predicate;
    private DisallowedAction onDisallowed = DisallowedAction.PLACEHOLDER;
    private boolean checkAllContent;

    private Builder() {}

    /**
     * Admits file URIs under {@code prefix}, such as {@code gs://my-bucket/inbox/}.
     *
     * <p>The prefix needs a scheme and an authority (a bucket or host) and must end in {@code /},
     * so that {@code gs://b/a/} admits neither {@code gs://b/a-other/} nor {@code gs://b-other/a/}.
     * Paths are compared percent-encoded, so {@code gs://b/my dir/} and {@code gs://b/my%20dir/}
     * are the same prefix.
     *
     * @throws IllegalArgumentException if the prefix is malformed or never safe to fetch
     */
    @CanIgnoreReturnValue
    public Builder allowPrefix(String prefix) {
      Optional<URI> parsed = parseSafe(prefix);
      checkArgument(
          parsed.isPresent()
              && parsed.get().getRawQuery() == null
              && parsed.get().getRawFragment() == null
              && parsed.get().getRawPath().endsWith("/"),
          "Allowed file URI prefix must be an absolute URI with an authority, no query or fragment,"
              + " and a path ending in '/'");
      allowedPrefixes.add(parsed.get());
      return this;
    }

    /**
     * Admits the artifacts that {@code GcsArtifactService} stored in {@code bucket} for the session
     * the file reference arrived in: those under {@code gs://{bucket}/{app}/{userId}/{sessionId}/}
     * and the user-scoped ones under {@code gs://{bucket}/{app}/{userId}/user/}. Nothing else in
     * the bucket is admitted, nor an artifact whose app, user or session id needs percent-encoding.
     *
     * <p>This is only as narrow as the session ids are. Where a caller chooses the session, as on
     * an A2A server that derives it from the caller's context id, the caller can name the artifacts
     * of any session whose id it knows, just as it can already continue that conversation; ADK's
     * A2A servers refuse context ids that contain {@code /} under such a policy, since those would
     * blur where one session's artifacts end. File references checked without a session, by a
     * policy that was not bound through {@link #forSession}, are not admitted.
     *
     * @throws IllegalArgumentException if {@code bucket} is not a valid lowercase bucket name
     */
    @CanIgnoreReturnValue
    public Builder allowOwnArtifacts(String bucket) {
      checkArgument(
          bucket != null && GCS_BUCKET.matcher(bucket).matches(),
          "Artifact bucket must be a GCS bucket name, without gs:// or a path");
      ownArtifactBuckets.add(bucket);
      return this;
    }

    /**
     * Also admits file URIs for which {@code predicate} returns true. URIs that are never safe to
     * fetch, such as {@code data:}, {@code file:}, loopback and IP literal URIs, stay denied when
     * checked; the ones an app adds itself are checked only if the policy {@linkplain
     * #checkAllContent() checks all content}.
     */
    @CanIgnoreReturnValue
    public Builder predicate(Predicate<FileUriContext> predicate) {
      this.predicate = checkNotNull(predicate, "predicate");
      return this;
    }

    /**
     * Admits every file URI with one of {@code schemes}, such as {@code blobstore}, in the forms
     * {@code scheme://host/path} and {@code scheme:///path}; the second has no host, so no prefix
     * or predicate can admit it. URIs with a query or fragment, paths that climb out of their
     * directory, and hosts that are never safe stay denied. {@code file}, {@code data}, {@code
     * javascript}, {@code ftp}, {@code jar}, {@code gs}, {@code http}, {@code https} and ADK's own
     * {@code artifact} cannot be trusted this way.
     *
     * <p>The model fetches these URIs with the agent's credentials, so a caller who can choose one
     * can read anything the agent can under that scheme. Use this only for URIs the app produces
     * itself, when no caller or remote agent can put one in a message; otherwise attach the app's
     * files in a plugin, which ADK does not check by default.
     *
     * @throws IllegalArgumentException if a scheme is not a valid lowercase scheme name or is one
     *     that cannot be trusted this way
     */
    @Experimental
    @CanIgnoreReturnValue
    public Builder trustUriSchemes(String... schemes) {
      checkNotNull(schemes, "schemes");
      for (String scheme : schemes) {
        checkArgument(
            scheme != null
                && SCHEME.matcher(scheme).matches()
                && !DENIED_SCHEMES.contains(scheme)
                && !STANDARD_SCHEMES.contains(scheme)
                && !scheme.equals(ARTIFACT_SCHEME),
            "Trusted file URI scheme must be a lowercase scheme name other than file, data,"
                + " javascript, ftp, jar, gs, http, https or artifact");
      }
      trustedSchemes.add(schemes);
      return this;
    }

    /** Sets what to do with a file part the policy does not admit; defaults to PLACEHOLDER. */
    @CanIgnoreReturnValue
    public Builder onDisallowed(DisallowedAction onDisallowed) {
      this.onDisallowed = checkNotNull(onDisallowed, "onDisallowed");
      return this;
    }

    /**
     * Also checks every model request, after the before-model callbacks: the session's history and
     * the URIs the app, its tools and agents add. By default ADK checks only a caller's new
     * message, before it is stored, and leaves what is already in the session as it was. Set this
     * to also cover URIs stored earlier, or when the app writes caller data under other authors or
     * its tools turn a caller's links into file parts; the app must then admit its own URIs too.
     */
    @Experimental
    @CanIgnoreReturnValue
    public Builder checkAllContent() {
      this.checkAllContent = true;
      return this;
    }

    public FileUriPolicy build() {
      return new FileUriPolicy(
          false,
          allowedPrefixes.build(),
          ownArtifactBuckets.build(),
          trustedSchemes.build(),
          predicate,
          onDisallowed,
          checkAllContent);
    }
  }
}
