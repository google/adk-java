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

package com.google.adk.tools.mcp;

import com.google.adk.agents.ReadonlyContext;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableMap;
import io.modelcontextprotocol.client.McpSyncClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps one MCP session per set of headers returned by an {@link McpToolset} header provider.
 *
 * <p>Each caller {@linkplain #acquire leases} the session for its headers and {@linkplain
 * Lease#close releases} it when done. A session nobody has used for the idle TTL is closed the next
 * time any session is leased, so a provider that returns a new token every hour does not keep every
 * old connection open. A session with a call in flight is never evicted.
 */
final class HeaderScopedMcpSessions implements AutoCloseable {

  private static final Logger logger = LoggerFactory.getLogger(HeaderScopedMcpSessions.class);

  /** Same idle TTL as ADK Python's MCP session pool. */
  static final Duration DEFAULT_IDLE_TTL = Duration.ofMinutes(15);

  private final McpSessionManager sessionManager;
  private final Function<ReadonlyContext, Map<String, String>> headerProvider;
  private final long idleTtlNanos;
  private final LongSupplier nanoClock;

  // Guarded by this.
  private final Map<ImmutableMap<String, String>, Entry> sessions = new HashMap<>();

  // Guarded by this. Bumped by close(), so a session opened while close() ran is not pooled.
  private long generation = 0;

  HeaderScopedMcpSessions(
      McpSessionManager sessionManager,
      Function<ReadonlyContext, Map<String, String>> headerProvider) {
    this(sessionManager, headerProvider, DEFAULT_IDLE_TTL, System::nanoTime);
  }

  @VisibleForTesting
  HeaderScopedMcpSessions(
      McpSessionManager sessionManager,
      Function<ReadonlyContext, Map<String, String>> headerProvider,
      Duration idleTtl,
      LongSupplier nanoClock) {
    this.sessionManager = Objects.requireNonNull(sessionManager);
    this.headerProvider = Objects.requireNonNull(headerProvider);
    this.idleTtlNanos = idleTtl.toNanos();
    this.nanoClock = Objects.requireNonNull(nanoClock);
  }

  /**
   * Returns the headers to open a session with for this context. Connections that cannot carry
   * headers (stdio) always get the empty map, so they keep a single session.
   */
  ImmutableMap<String, String> headersFor(@Nullable ReadonlyContext context) {
    if (context == null || !sessionManager.supportsHeaders()) {
      return ImmutableMap.of();
    }
    Map<String, String> headers = headerProvider.apply(context);
    return headers == null ? ImmutableMap.of() : ImmutableMap.copyOf(headers);
  }

  /** Leases the session for {@code headers}, opening one if there is none yet. */
  Lease acquire(ImmutableMap<String, String> headers) {
    List<McpSyncClient> idle = new ArrayList<>();
    Entry entry;
    long openedInGeneration;
    synchronized (this) {
      openedInGeneration = generation;
      collectIdle(headers, idle);
      entry = sessions.get(headers);
      if (entry != null) {
        entry.inFlight++;
      }
    }
    closeQuietly(idle);
    if (entry != null) {
      return new Lease(headers, entry);
    }

    // Open the session outside the lock: initialization is a network round trip, and other header
    // sets should not wait behind it.
    McpSyncClient created = sessionManager.createSession(headers);
    McpSyncClient extra = null;
    synchronized (this) {
      if (generation != openedInGeneration) {
        // close() ran while the session was opening. Let this call use it, but keep it out of the
        // pool so it is closed when the call ends instead of outliving the close.
        entry = new Entry(created);
        entry.retired = true;
        entry.inFlight++;
        return new Lease(headers, entry);
      }
      entry = sessions.get(headers);
      if (entry == null) {
        entry = new Entry(created);
        sessions.put(headers, entry);
      } else {
        // Another caller opened a session for the same headers first; use theirs.
        extra = created;
      }
      entry.inFlight++;
    }
    if (extra != null) {
      closeQuietly(List.of(extra));
    }
    return new Lease(headers, entry);
  }

  /**
   * Closes every pooled session. Sessions with a call in flight, including one still being opened
   * when this runs, are closed when that call ends. The pool stays usable: a later lease opens a
   * new session, like {@link McpToolset#getTools} does after {@link McpToolset#close}.
   */
  @Override
  public void close() {
    List<McpSyncClient> toClose = new ArrayList<>();
    synchronized (this) {
      generation++;
      for (Entry entry : sessions.values()) {
        entry.retired = true;
        if (entry.inFlight == 0) {
          toClose.add(entry.client);
        }
      }
      sessions.clear();
    }
    closeQuietly(toClose);
  }

  @VisibleForTesting
  synchronized int size() {
    return sessions.size();
  }

  /** Must hold the lock. Moves idle sessions other than {@code keep} into {@code out}. */
  private void collectIdle(ImmutableMap<String, String> keep, List<McpSyncClient> out) {
    long now = nanoClock.getAsLong();
    Iterator<Map.Entry<ImmutableMap<String, String>, Entry>> it = sessions.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<ImmutableMap<String, String>, Entry> e = it.next();
      Entry entry = e.getValue();
      if (e.getKey().equals(keep) || entry.inFlight > 0) {
        continue;
      }
      if (now - entry.lastUsedNanos >= idleTtlNanos) {
        logger.debug("Closing MCP session idle for longer than the TTL.");
        entry.retired = true;
        it.remove();
        out.add(entry.client);
      }
    }
  }

  private static void closeQuietly(List<McpSyncClient> clients) {
    for (McpSyncClient client : clients) {
      try {
        client.close();
      } catch (RuntimeException e) {
        logger.warn("Failed to close MCP session", e);
      }
    }
  }

  private final class Entry {
    final McpSyncClient client;
    int inFlight = 0;
    long lastUsedNanos = nanoClock.getAsLong();
    boolean retired = false;

    Entry(McpSyncClient client) {
      this.client = client;
    }
  }

  /** A session leased for one listing or tool call. Close it when the call is done. */
  final class Lease implements AutoCloseable {
    private final ImmutableMap<String, String> headers;
    private final Entry entry;
    private boolean released = false;

    private Lease(ImmutableMap<String, String> headers, Entry entry) {
      this.headers = headers;
      this.entry = entry;
    }

    McpSyncClient client() {
      return entry.client;
    }

    /**
     * Drops this session from the pool after a failure, so the next lease for the same headers
     * opens a new one. The session itself is closed once its last lease is released.
     */
    void discard() {
      synchronized (HeaderScopedMcpSessions.this) {
        if (sessions.get(headers) == entry) {
          sessions.remove(headers);
        }
        entry.retired = true;
      }
    }

    @Override
    public void close() {
      boolean closeClient;
      synchronized (HeaderScopedMcpSessions.this) {
        if (released) {
          return;
        }
        released = true;
        entry.inFlight--;
        entry.lastUsedNanos = nanoClock.getAsLong();
        closeClient = entry.retired && entry.inFlight == 0;
      }
      if (closeClient) {
        closeQuietly(List.of(entry.client));
      }
    }
  }
}
