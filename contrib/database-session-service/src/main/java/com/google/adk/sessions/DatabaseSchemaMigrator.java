/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.adk.sessions;

import com.google.adk.sessions.DatabaseDiagnostics.Phase;
import com.google.adk.sessions.DatabaseSessionService.Dialect;
import com.google.common.annotations.VisibleForTesting;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.jspecify.annotations.Nullable;

/**
 * Isolated, explicit Flyway bootstrap. Never adopts tables merely because their names match.
 *
 * <p>Flyway is used as an embedded library over the application's data source, kept apart from any
 * Flyway the application runs for itself:
 *
 * <ul>
 *   <li>The scripts are in {@code com/google/adk/sessions/migration/<dialect>}, not in Flyway's
 *       default {@code db/migration}, so an application's own Flyway does not pick them up.
 *   <li>The history is kept in {@code adk_schema_history}, not in the application's {@code
 *       flyway_schema_history}.
 *   <li>A schema that already holds other tables is baselined at version 0, so that version 1 of
 *       this module still runs in it.
 * </ul>
 *
 * <p>The table names are those of the Python v1 schema and are common words. The tables found under
 * those names are therefore checked to be this module's own three times: before Flyway starts,
 * under Flyway's lock right before version 1 creates them, and after the migration; see {@link
 * #migrate}.
 *
 * <p>This is the only class that refers to Flyway. A deployment that creates the tables from the
 * SQL scripts itself, and never calls {@code migrate()}, does not load it.
 */
final class DatabaseSchemaMigrator {
  // Flyway script version for V1, distinct from DatabaseDialect.SCHEMA_VERSION (the metadata row).
  private static final String INITIAL_SCHEMA_VERSION = "1";
  // Serializes in-JVM SQLite attempts because Flyway takes no lock on SQLite.
  private static final Lock sqliteMigrationLock = new ReentrantLock();
  private static final Duration SQLITE_RETRY_BUDGET = Duration.ofSeconds(30);
  private static final long INITIAL_SQLITE_BACKOFF_MS = 20L;
  private static final long MAX_SQLITE_BACKOFF_MS = 250L;
  private static final String MIGRATION_FAILURE_MESSAGE =
      "Unable to migrate the ADK database schema; verify database and Flyway configuration. If"
          + " another instance was migrating at the same time, call migrate() again.";

  /** This module's Flyway history table, kept apart from the application's. */
  private static final String HISTORY_TABLE = "adk_schema_history";

  /** The tables of the session schema, all created by version 1. */
  private static final Set<String> SESSION_TABLES =
      Set.of("adk_internal_metadata", "sessions", "events", "app_states", "user_states");

  /** The tables of the session schema together with this module's Flyway history table. */
  private static final Set<String> TABLES =
      Set.of(
          "adk_internal_metadata",
          "sessions",
          "events",
          "app_states",
          "user_states",
          HISTORY_TABLE);

  private DatabaseSchemaMigrator() {}

  /**
   * Brings the session schema to the current version, creating it in an empty or foreign schema and
   * doing nothing when it is up to date.
   *
   * <p>Instances that migrate at the same time, and a migration that stopped half way, are left to
   * Flyway as far as possible:
   *
   * <ul>
   *   <li><b>Before Flyway.</b> Without this module's history table, tables under its names are
   *       someone else's, a Python schema, or created by hand, and are refused before Flyway
   *       creates anything next to them. With the history table, the decision waits for Flyway's
   *       lock: an earlier migration may have stopped right after creating it, or another instance
   *       may be creating the tables at this moment, which on MySQL and MariaDB cannot be hidden in
   *       a transaction. If only {@code adk_schema_history} exists and it holds a failed version 1
   *       row, {@code repair()} removes that row before migrating.
   *   <li><b>Under Flyway's lock.</b> Version 1 is applied only when none of its tables exists yet;
   *       see {@link RefuseExistingTables}. A second instance that waited for the lock finds
   *       version 1 applied and does nothing.
   *   <li><b>After Flyway.</b> The complete schema, with this module's metadata, must be visible on
   *       a new connection.
   * </ul>
   *
   * @throws SessionException if tables of the same names exist that this module did not create, the
   *     schema is only partly there, or the migration itself fails
   */
  static void migrate(DataSource dataSource, Dialect dialect) {
    migrate(
        dataSource,
        dialect,
        SQLITE_RETRY_BUDGET,
        sqliteMigrationLock,
        DatabaseSchemaMigrator::sleepBeforeRetry);
  }

  @VisibleForTesting
  static void migrate(
      DataSource dataSource, Dialect dialect, Duration sqliteRetryBudget, Lock sqliteLock) {
    migrate(
        dataSource,
        dialect,
        sqliteRetryBudget,
        sqliteLock,
        DatabaseSchemaMigrator::sleepBeforeRetry);
  }

  @VisibleForTesting
  static void migrate(
      DataSource dataSource,
      Dialect dialect,
      Duration sqliteRetryBudget,
      Lock sqliteLock,
      RetrySleeper retrySleeper) {
    boolean sqlite = dialect == Dialect.SQLITE;
    long deadlineNanos = sqlite ? System.nanoTime() + sqliteRetryBudget.toNanos() : 0L;
    int sqliteAttempt = 0;
    boolean retriedHistoryRace = false;
    @Nullable Throwable lastConflict = null;
    for (; ; ) {
      if (sqlite) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        try {
          if (remainingNanos <= 0 || !sqliteLock.tryLock(remainingNanos, TimeUnit.NANOSECONDS)) {
            throw DatabaseDiagnostics.failure(
                "migrate",
                Phase.MIGRATION,
                dialect,
                MIGRATION_FAILURE_MESSAGE,
                lastConflict != null
                    ? lastConflict
                    : new TimeoutException("Timed out waiting for SQLite migration lock."));
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw DatabaseDiagnostics.failure(
              "migrate",
              Phase.SCHEMA,
              dialect,
              "Interrupted while waiting to migrate the ADK database schema.",
              interrupted);
        }
      }
      Phase phase = Phase.SCHEMA;
      boolean hadHistory = false;
      @Nullable Throwable conflict = null;
      Phase conflictPhase = Phase.MIGRATION;
      long remainingMs = 0L;
      try {
        Set<String> existing = refuseForeignTables(dataSource, dialect);
        hadHistory = existing.contains(HISTORY_TABLE);
        boolean historyOnly = existing.equals(Set.of(HISTORY_TABLE));
        phase = Phase.MIGRATION;
        // The class loader of this module, so that the scripts are found in its jar whatever the
        // thread's context class loader is.
        Flyway flyway =
            new FluentConfiguration(DatabaseSchemaMigrator.class.getClassLoader())
                .dataSource(dataSource)
                .locations(
                    "classpath:com/google/adk/sessions/migration/"
                        + dialect.name().toLowerCase(Locale.ROOT))
                .table(HISTORY_TABLE)
                // Without a baseline Flyway refuses a schema that has tables but no history table,
                // which is what an application's own database looks like on the first run.
                .baselineOnMigrate(true)
                .baselineVersion("0")
                // This module must never be able to drop the tables of the schema it shares.
                .cleanDisabled(true)
                .failOnMissingLocations(true)
                .validateMigrationNaming(true)
                .callbacks(new RefuseExistingTables())
                // An empty list of loggers keeps Flyway quiet; its own log lines include the JDBC
                // URL.
                .loggers(new String[0])
                .load();
        if (historyOnly && hasFailedInitialMigration(flyway)) {
          try {
            flyway.repair();
          } catch (RuntimeException e) {
            // Another caller cleared the failed V1 while keeping history; migrate() re-checks.
            if (refusal(e) == null
                || !historyTableExists(dataSource)
                || hasFailedInitialMigration(flyway)) {
              throw e;
            }
          }
        }
        flyway.migrate();
        phase = Phase.SCHEMA;
        // On a new connection, as the service will use: a data source that hands out private
        // in-memory databases would have migrated one that nobody can reach afterwards.
        if (!validateOwnership(dataSource, dialect)) {
          throw new DatabaseDiagnostics.Configuration(
              "The migrated ADK schema is not visible on a new database connection.");
        }
        return;
      } catch (DatabaseDiagnostics.Configuration configuration) {
        throw new SessionException(configuration.getMessage());
      } catch (SQLException | RuntimeException e) {
        // Flyway wraps what its callbacks throw.
        DatabaseDiagnostics.Configuration refusal = refusal(e);
        if (refusal != null) {
          throw new SessionException(refusal.getMessage());
        }
        // Flyway skips re-checking history before baselining; retry once another caller creates it.
        if (!retriedHistoryRace
            && phase == Phase.MIGRATION
            && !hadHistory
            && e.getClass() == FlywayException.class
            && e.getCause() == null
            && historyTableExists(dataSource)) {
          retriedHistoryRace = true;
          continue;
        }
        remainingMs = sqlite ? (deadlineNanos - System.nanoTime()) / 1_000_000L : 0L;
        if (sqlite && remainingMs > 0 && DatabaseDiagnostics.concurrencyConflict(e, dialect)) {
          lastConflict = e;
          conflict = e;
          conflictPhase = phase;
        } else {
          throw DatabaseDiagnostics.failure(
              "migrate",
              phase,
              dialect,
              phase == Phase.SCHEMA
                  ? "Unable to verify ADK schema ownership before or after migration."
                  : MIGRATION_FAILURE_MESSAGE,
              e);
        }
      } finally {
        if (sqlite) {
          sqliteLock.unlock();
        }
      }
      // Sleep outside try/finally so sqliteLock is released before backing off.
      if (conflict != null && !retrySleeper.sleep(++sqliteAttempt, remainingMs)) {
        throw DatabaseDiagnostics.failure(
            "migrate",
            conflictPhase,
            dialect,
            conflictPhase == Phase.SCHEMA
                ? "Unable to verify ADK schema ownership before or after migration."
                : MIGRATION_FAILURE_MESSAGE,
            conflict);
      }
    }
  }

  private static boolean historyTableExists(DataSource dataSource) {
    try (Connection connection = dataSource.getConnection()) {
      DatabaseDiagnostics.requireConnection(connection, false);
      return existingTables(connection).contains(HISTORY_TABLE);
    } catch (SQLException | RuntimeException ignored) {
      // Preserve the original migration failure instead of masking it with a probe error.
      return false;
    }
  }

  private static boolean hasFailedInitialMigration(Flyway flyway) {
    for (MigrationInfo info : flyway.info().all()) {
      if (info.getState().isFailed()
          && info.getVersion() != null
          && INITIAL_SCHEMA_VERSION.equals(info.getVersion().getVersion())) {
        return true;
      }
    }
    return false;
  }

  @VisibleForTesting
  static boolean sleepBeforeRetry(int attempt, long remainingMs) {
    long base = Math.min(INITIAL_SQLITE_BACKOFF_MS * attempt, MAX_SQLITE_BACKOFF_MS);
    long delayMs = base + ThreadLocalRandom.current().nextLong(base + 1);
    if (delayMs >= remainingMs) {
      return false;
    }
    try {
      Thread.sleep(delayMs);
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * Refuses tables under this module's names in a schema without its history table, before Flyway
   * creates anything. With the history table present it does nothing and leaves the schema to
   * Flyway and {@link RefuseExistingTables}.
   *
   * @return the subset of this module's table names currently present in the schema
   * @throws DatabaseDiagnostics.Configuration if the schema holds such tables
   */
  private static Set<String> refuseForeignTables(DataSource dataSource, Dialect dialect)
      throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      DatabaseDiagnostics.requireConnection(connection, true);
      Set<String> existing = existingTables(connection);
      if (!existing.contains(HISTORY_TABLE)) {
        // Without the history table the set cannot be complete, so this either finds nothing or
        // throws.
        owned(connection, dialect, existing);
      }
      return existing;
    }
  }

  /**
   * Looks at the tables that carry one of this module's names in the schema the data source
   * connects to, and decides whose they are; see {@link #owned}.
   *
   * @return whether the complete schema of this module is present
   * @throws DatabaseDiagnostics.Configuration if tables are present that are not this module's
   *     complete schema
   */
  private static boolean validateOwnership(DataSource dataSource, Dialect dialect)
      throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      DatabaseDiagnostics.requireConnection(connection, true);
      return owned(connection, dialect, existingTables(connection));
    }
  }

  /**
   * Decides whose the tables are that carry one of this module's names.
   *
   * <ul>
   *   <li>None of them exists: nothing to own yet.
   *   <li>All of them exist and the metadata rows are this module's: the schema is ours.
   *   <li>Anything in between is refused: tables without the metadata table belong to someone else,
   *       metadata without the Java marker is a Python schema, and an incomplete set is a migration
   *       that stopped half way or a table that was dropped.
   * </ul>
   *
   * @param existing the names found by {@link #existingTables}
   * @return whether the complete schema of this module is present
   * @throws DatabaseDiagnostics.Configuration if tables are present that are not this module's
   *     complete schema
   */
  private static boolean owned(Connection connection, Dialect dialect, Set<String> existing)
      throws SQLException {
    if (existing.isEmpty()) {
      return false;
    }
    if (!existing.contains("adk_internal_metadata")) {
      throw new DatabaseDiagnostics.Configuration(
          "The database session schema was not created by ADK Java.");
    }
    try (Statement statement = connection.createStatement();
        ResultSet metadata = statement.executeQuery(DatabaseDialect.metadataQuery(dialect))) {
      // A Python V1 schema has the same version but no Java storage-format marker.
      DatabaseDialect.requireMetadata(metadata);
    }
    if (!existing.equals(TABLES)) {
      throw new DatabaseDiagnostics.Configuration(
          "ADK migration found a partial or conflicting schema.");
    }
    return true;
  }

  /**
   * Returns which of this module's table names exist in the catalog and schema of the connection,
   * in lower case. Tables of the same names elsewhere on the server are none of this module's
   * business. Names are compared in lower case because engines differ in how they report the case
   * of an unquoted name.
   */
  private static Set<String> existingTables(Connection connection) throws SQLException {
    Set<String> existing = new HashSet<>();
    try (ResultSet tables =
        connection
            .getMetaData()
            .getTables(
                connection.getCatalog(),
                connection.getSchema(),
                null,
                new String[] {"TABLE", "VIEW"})) {
      while (tables.next()) {
        String name = tables.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
        if (TABLES.contains(name)) {
          existing.add(name);
        }
      }
    }
    return existing;
  }

  /** Finds a refusal of this module in the causes of what Flyway threw. */
  private static DatabaseDiagnostics.@Nullable Configuration refusal(Throwable thrown) {
    for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
      if (cause instanceof DatabaseDiagnostics.Configuration configuration) {
        return configuration;
      }
    }
    return null;
  }

  @VisibleForTesting
  @FunctionalInterface
  interface RetrySleeper {
    boolean sleep(int attempt, long remainingMs);
  }

  /**
   * Refuses version 1 when any of the tables it creates exists already, and refuses repair when
   * partial session tables remain. Flyway calls {@code BEFORE_EACH_MIGRATE} on its migration
   * connection under its schema-history lock, while {@code BEFORE_REPAIR} runs just before history
   * cleanup without holding that lock (narrowing the race window). Its exception stops the
   * migration or repair before the script or history cleanup runs, and Flyway records no failed
   * migration for it.
   *
   * <p>Such tables are someone else's that appeared after the check before Flyway, or the remains
   * of a version 1 that stopped half way without a record in the history, which is possible on
   * MySQL and MariaDB; either way they are not adopted and any failed history row is preserved.
   */
  private static final class RefuseExistingTables implements Callback {
    @Override
    public boolean supports(Event event, @Nullable Context context) {
      if (event == Event.BEFORE_REPAIR) {
        return true;
      }
      if (event != Event.BEFORE_EACH_MIGRATE) {
        return false;
      }
      // Flyway first asks without a context, to learn which events the callback is for.
      if (context == null) {
        return true;
      }
      MigrationInfo migration = context.getMigrationInfo();
      return migration != null
          && migration.getVersion() != null
          && INITIAL_SCHEMA_VERSION.equals(migration.getVersion().getVersion());
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
      return true;
    }

    @Override
    public void handle(Event event, Context context) {
      Set<String> existing;
      try {
        existing = existingTables(context.getConnection());
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
      existing.retainAll(SESSION_TABLES);
      if (!existing.isEmpty()) {
        throw new DatabaseDiagnostics.Configuration(
            "ADK migration found a partial or conflicting schema.");
      }
    }

    @Override
    public String getCallbackName() {
      return "adk-session-schema-refuse-existing-tables";
    }
  }
}
