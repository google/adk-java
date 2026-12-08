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

package com.google.adk.a2a.converters;

import static com.google.common.base.Preconditions.checkState;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.rules.ExternalResource;
import org.slf4j.ILoggerFactory;
import org.slf4j.IMarkerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.event.Level;
import org.slf4j.helpers.BasicMDCAdapter;
import org.slf4j.helpers.BasicMarkerFactory;
import org.slf4j.helpers.LegacyAbstractLogger;
import org.slf4j.helpers.MessageFormatter;
import org.slf4j.spi.MDCAdapter;
import org.slf4j.spi.SLF4JServiceProvider;

/**
 * An SLF4J provider for tests that records log calls, so a test can check what the code under test
 * logs. A test uses a {@link #rule()}, which records only while the test runs; {@link #entries()}
 * fails unless the test JVM selects this provider with {@code -Dslf4j.provider=} and this class's
 * name, so tests that don't read the entries run without it.
 */
public final class RecordingLogs implements SLF4JServiceProvider {

  /** One recorded log call: its level, formatted message and attached exception, if any. */
  public record Entry(Level level, String message, @Nullable Throwable thrown) {}

  private static final Object lock = new Object();

  @GuardedBy("lock")
  private static final List<Entry> entries = new ArrayList<>();

  @GuardedBy("lock")
  private static boolean recording = false;

  /** Returns a rule that records log calls for the duration of each test. */
  public static ExternalResource rule() {
    return new ExternalResource() {
      @Override
      protected void before() {
        setRecording(true);
      }

      @Override
      protected void after() {
        setRecording(false);
      }
    };
  }

  /** Returns the entries recorded during the current test. */
  public static ImmutableList<Entry> entries() {
    checkState(
        LoggerFactory.getILoggerFactory() instanceof RecordingLoggerFactory,
        "RecordingLogs is not the SLF4J provider; run with -Dslf4j.provider=%s",
        RecordingLogs.class.getName());
    synchronized (lock) {
      checkState(recording, "RecordingLogs.rule() is not active");
      return ImmutableList.copyOf(entries);
    }
  }

  private static void setRecording(boolean on) {
    synchronized (lock) {
      entries.clear();
      recording = on;
    }
  }

  private static void record(Entry entry) {
    synchronized (lock) {
      if (recording) {
        entries.add(entry);
      }
    }
  }

  private final ILoggerFactory loggerFactory = new RecordingLoggerFactory();
  private final IMarkerFactory markerFactory = new BasicMarkerFactory();
  private final MDCAdapter mdcAdapter = new BasicMDCAdapter();

  @Override
  public ILoggerFactory getLoggerFactory() {
    return loggerFactory;
  }

  @Override
  public IMarkerFactory getMarkerFactory() {
    return markerFactory;
  }

  @Override
  public MDCAdapter getMDCAdapter() {
    return mdcAdapter;
  }

  @Override
  public String getRequestedApiVersion() {
    return "2.0.99";
  }

  @Override
  public void initialize() {}

  private static final class RecordingLoggerFactory implements ILoggerFactory {
    @Override
    public Logger getLogger(String name) {
      return new RecordingLogger(name);
    }
  }

  private static final class RecordingLogger extends LegacyAbstractLogger {
    RecordingLogger(String name) {
      this.name = name;
    }

    @Override
    public boolean isTraceEnabled() {
      return true;
    }

    @Override
    public boolean isDebugEnabled() {
      return true;
    }

    @Override
    public boolean isInfoEnabled() {
      return true;
    }

    @Override
    public boolean isWarnEnabled() {
      return true;
    }

    @Override
    public boolean isErrorEnabled() {
      return true;
    }

    @Override
    protected @Nullable String getFullyQualifiedCallerName() {
      return null;
    }

    @Override
    protected void handleNormalizedLoggingCall(
        Level level,
        @Nullable Marker marker,
        @Nullable String messagePattern,
        Object @Nullable [] arguments,
        @Nullable Throwable thrown) {
      record(
          new Entry(
              level,
              Strings.nullToEmpty(MessageFormatter.basicArrayFormat(messagePattern, arguments)),
              thrown));
    }
  }
}
