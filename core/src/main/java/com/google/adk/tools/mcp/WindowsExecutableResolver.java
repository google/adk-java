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

import static com.google.common.base.Strings.isNullOrEmpty;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Resolves a Windows batch shim to the file {@code ProcessBuilder} can start.
 *
 * <p>{@code ProcessBuilder} delegates to Win32 {@code CreateProcess}, which appends only {@code
 * .exe} to a command and never consults {@code PATHEXT}, whereas a shell does. npm installs its CLI
 * tools as {@code .cmd} shims, so {@code command("npx")} starts no process at all and the MCP
 * client silently waits out its initialization timeout (google/adk-java#1686).
 *
 * <p>Only {@code .cmd} and {@code .bat} matches are substituted. A command that {@code
 * CreateProcess} can already start is returned unchanged -- one that names a batch file itself, or
 * one whose {@code .exe} is on {@code PATH} -- so the binary that runs today keeps running.
 */
final class WindowsExecutableResolver {

  private static final String WINDOWS_OS_PREFIX = "windows";
  private static final String PATH_ENV = "PATH";
  private static final String PATH_EXT_ENV = "PATHEXT";
  private static final String EXE_EXTENSION = ".exe";
  private static final Splitter SEMICOLON_SPLITTER = Splitter.on(';').omitEmptyStrings();

  /**
   * The extensions this class resolves, in the order to try them. These are the ones a shell starts
   * and {@code CreateProcess} cannot; both appear in the {@code PATHEXT} Windows sets by default,
   * which is also the fallback when the variable is unset.
   */
  private static final ImmutableList<String> SHIM_EXTENSIONS = ImmutableList.of(".BAT", ".CMD");

  private WindowsExecutableResolver() {}

  /** Resolves {@code command} against the current process environment. */
  static String resolve(String command) {
    return resolve(
        command,
        System.getProperty("os.name"),
        System.getenv(PATH_ENV),
        System.getenv(PATH_EXT_ENV));
  }

  /**
   * Test seam for {@link #resolve(String)}: lets the platform, lookup path and {@code PATHEXT} be
   * supplied.
   *
   * <p>Returns {@code command} unchanged off Windows, for commands that are already paths, for
   * commands {@code CreateProcess} can start as they are, and when no shim is found; {@code
   * ProcessBuilder} then reports its own error, which is more useful than one from here.
   */
  static String resolve(
      String command, @Nullable String osName, @Nullable String path, @Nullable String pathExt) {
    if (!isWindows(osName) || hasPathSeparator(command) || isNullOrEmpty(path)) {
      return command;
    }
    List<String> directories = SEMICOLON_SPLITTER.splitToList(path);
    if (namesBatchFile(command) || findOnPath(directories, command + EXE_EXTENSION) != null) {
      // CreateProcess already starts this one: either the caller named the batch file itself, or an
      // .exe of that name is on PATH. Leaving it alone keeps the binary that runs today.
      return command;
    }
    // PATH is walked on the outside and PATHEXT on the inside, as a shell does it: the first
    // directory holding any shim wins, and PATHEXT order only decides between shims in one
    // directory. Scanning PATH once also avoids a second pass per extension.
    List<String> extensions = shimExtensions(pathExt);
    for (String directory : directories) {
      for (String extension : extensions) {
        Path shim = find(directory, command + extension);
        if (shim != null) {
          return shim.toAbsolutePath().toString();
        }
      }
    }
    return command;
  }

  /**
   * Returns the first {@code PATH} entry holding {@code fileName}, or {@code null} when there is
   * none.
   */
  private static @Nullable Path findOnPath(List<String> directories, String fileName) {
    for (String directory : directories) {
      Path match = find(directory, fileName);
      if (match != null) {
        return match;
      }
    }
    return null;
  }

  /**
   * Returns {@code directory/fileName} when it is a regular file, or {@code null} when it is absent
   * or the entry is malformed.
   *
   * <p>Each candidate is probed directly rather than looked up in a directory listing: this runs
   * only on Windows, whose filesystem already matches names case-insensitively, and entries such as
   * {@code System32} hold thousands of files.
   */
  private static @Nullable Path find(String directory, String fileName) {
    try {
      Path candidate = Path.of(directory, fileName);
      return Files.isRegularFile(candidate) ? candidate : null;
    } catch (InvalidPathException e) {
      // A malformed PATH entry, such as one left quoted by a botched setx, is skipped rather than
      // aborting the lookup.
      return null;
    }
  }

  /**
   * Returns the shim extensions to try, in {@code PATHEXT} order, falling back to {@link
   * #SHIM_EXTENSIONS} when {@code PATHEXT} is unset.
   *
   * <p>The spelling from {@code PATHEXT} is kept as-is, and {@code PATH} is not listed: Windows
   * matches file names case-insensitively, so probing {@code npx.CMD} finds the {@code npx.cmd}
   * that npm wrote.
   */
  private static List<String> shimExtensions(@Nullable String pathExt) {
    if (isNullOrEmpty(pathExt)) {
      return SHIM_EXTENSIONS;
    }
    ImmutableList.Builder<String> extensions = ImmutableList.builder();
    for (String extension : SEMICOLON_SPLITTER.split(pathExt)) {
      if (SHIM_EXTENSIONS.contains(extension.toUpperCase(Locale.ROOT))) {
        extensions.add(extension);
      }
    }
    return extensions.build();
  }

  /** Returns whether {@code command} already names a batch file, so no extension is appended. */
  private static boolean namesBatchFile(String command) {
    String lowerCommand = command.toLowerCase(Locale.ROOT);
    for (String extension : SHIM_EXTENSIONS) {
      if (lowerCommand.endsWith(extension.toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isWindows(@Nullable String osName) {
    return osName != null && osName.toLowerCase(Locale.ROOT).startsWith(WINDOWS_OS_PREFIX);
  }

  private static boolean hasPathSeparator(String command) {
    return command.indexOf('/') >= 0 || command.indexOf('\\') >= 0;
  }
}
