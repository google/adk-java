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

package com.google.adk.tools.applicationintegrationtoolset;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Thread-safe {@link CredentialsHelper} that caches the scoped {@link GoogleCredentials} for the
 * most recent key on each helper instance.
 *
 * <p>{@code null} and blank service account JSON values share a single Application Default
 * Credentials entry; non-blank values are matched by exact string equality, and this helper retains
 * the last loaded non-blank JSON string until replaced or garbage collected. Concurrent and
 * repeated calls for the same key receive the shared {@link GoogleCredentials} instance. Token
 * refresh via {@link GoogleCredentials#refreshIfExpired()} runs on every call outside the cache
 * lock, while credential loading (including cold Application Default Credentials discovery) and
 * scoping run under the lock.
 */
public final class GoogleCredentialsHelper implements CredentialsHelper {

  private static final String CLOUD_PLATFORM_SCOPE =
      "https://www.googleapis.com/auth/cloud-platform";

  @FunctionalInterface
  interface CredentialsLoader {
    GoogleCredentials load(@Nullable String serviceAccountJson) throws IOException;
  }

  private final CredentialsLoader credentialsLoader;
  private final Object lock = new Object();
  private volatile @Nullable CachedCredentials cached;

  /** Creates a helper backed by {@link ServiceAccountCredentials} and ADC discovery. */
  public GoogleCredentialsHelper() {
    this(GoogleCredentialsHelper::loadCredentials);
  }

  @VisibleForTesting
  GoogleCredentialsHelper(CredentialsLoader credentialsLoader) {
    this.credentialsLoader = Preconditions.checkNotNull(credentialsLoader);
  }

  @Override
  public GoogleCredentials getGoogleCredentials(@Nullable String serviceAccountJson)
      throws IOException {
    String key =
        serviceAccountJson != null && !serviceAccountJson.isBlank() ? serviceAccountJson : null;
    GoogleCredentials credentials = getOrCreateCredentials(key);
    credentials.refreshIfExpired();
    return credentials;
  }

  private GoogleCredentials getOrCreateCredentials(@Nullable String key) throws IOException {
    CachedCredentials current = cached;
    if (current != null && Objects.equals(current.serviceAccountJson, key)) {
      return current.credentials;
    }
    synchronized (lock) {
      current = cached;
      if (current != null && Objects.equals(current.serviceAccountJson, key)) {
        return current.credentials;
      }
      GoogleCredentials credentials =
          credentialsLoader.load(key).createScoped(CLOUD_PLATFORM_SCOPE);
      cached = new CachedCredentials(key, credentials);
      return credentials;
    }
  }

  private static GoogleCredentials loadCredentials(@Nullable String serviceAccountJson)
      throws IOException {
    if (serviceAccountJson != null) {
      try (InputStream is = new ByteArrayInputStream(serviceAccountJson.getBytes(UTF_8))) {
        return ServiceAccountCredentials.fromStream(is);
      }
    }
    return GoogleCredentials.getApplicationDefault();
  }

  // Plain class instead of a record so generated toString() cannot leak raw credential JSON.
  private static final class CachedCredentials {
    final @Nullable String serviceAccountJson;
    final GoogleCredentials credentials;

    CachedCredentials(@Nullable String serviceAccountJson, GoogleCredentials credentials) {
      this.serviceAccountJson = serviceAccountJson;
      this.credentials = credentials;
    }
  }
}
