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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.adk.sessions.DatabaseSessionService.Dialect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

/** Actual file-backed SQLite migrations, not H2 or mocked JDBC. */
@Timeout(30)
final class DatabaseSchemaMigratorTest {
  @TempDir Path directory;

  @Test
  void migrationIsColdAndRepeatableAndConstructionDoesNotCreateTheFile() throws Exception {
    Path file = directory.resolve("sessions.db");
    SQLiteDataSource source = source(file);
    DatabaseSessionService service =
        DatabaseSessionService.builder(source).autoMigrate(true).build();
    var migration = service.migrate();
    assertThat(Files.exists(file)).isFalse();

    migration.blockingAwait();
    migration.blockingAwait();

    assertThat(tables(source))
        .containsAtLeast(
            "sessions",
            "events",
            "app_states",
            "user_states",
            "adk_internal_metadata",
            "adk_schema_history");
    assertThat(scalar(source, "SELECT value FROM adk_internal_metadata WHERE key='schema_version'"))
        .isEqualTo(DatabaseDialect.SCHEMA_VERSION);
    assertThat(
            scalar(
                source,
                "SELECT value FROM adk_internal_metadata WHERE key='adk_java_storage_format'"))
        .isEqualTo(DatabaseDialect.STORAGE_FORMAT);
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history WHERE success=1"))
        .isEqualTo("1");
  }

  @Test
  void optInInitializationMigratesOnFirstPublicOperationButDefaultDoesNot() throws Exception {
    SQLiteDataSource defaultSource = source(directory.resolve("default.db"));
    DatabaseSessionService defaultService = new DatabaseSessionService(defaultSource);
    assertThrows(
        SessionException.class, () -> defaultService.listSessions("app", "user").blockingGet());
    assertThat(tables(defaultSource)).isEmpty();

    SQLiteDataSource optedIn = source(directory.resolve("opted-in.db"));
    DatabaseSessionService service =
        DatabaseSessionService.builder(optedIn).autoMigrate(true).build();
    assertThat(service.listSessions("app", "user").blockingGet().sessionIds()).isEmpty();
    Session created = service.createSession("app", "user").blockingGet();
    assertThat(created.id()).isNotEmpty();
    assertThat(scalar(optedIn, "SELECT COUNT(*) FROM adk_schema_history")).isEqualTo("1");
  }

  @Test
  void collidingForeignTableIsNotAdoptedOrDeleted() throws Exception {
    SQLiteDataSource source = source(directory.resolve("foreign.db"));
    execute(source, "CREATE TABLE sessions (private_value TEXT)");
    execute(source, "INSERT INTO sessions VALUES ('private-value')");

    SessionException error =
        assertThrows(
            SessionException.class,
            () -> new DatabaseSessionService(source).migrate().blockingAwait());

    assertThat(error).hasCauseThat().isNull();
    assertThat(error).hasMessageThat().doesNotContain("private-value");
    assertThat(tables(source)).containsExactly("sessions");
    assertThat(scalar(source, "SELECT private_value FROM sessions")).isEqualTo("private-value");
  }

  @Test
  void applicationFlywayAndDefaultLocationsRemainIndependent() throws Exception {
    SQLiteDataSource source = source(directory.resolve("application.db"));
    new FluentConfiguration().dataSource(source).loggers(new String[0]).load().migrate();

    new DatabaseSessionService(source).migrate().blockingAwait();
    new FluentConfiguration().dataSource(source).loggers(new String[0]).load().migrate();

    assertThat(tables(source))
        .containsAtLeast(
            "application_data", "flyway_schema_history", "adk_schema_history", "sessions");
    assertThat(scalar(source, "SELECT COUNT(*) FROM flyway_schema_history")).isEqualTo("1");
    // ADK baselines the nonempty application schema at 0 and then applies its own V1.
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history")).isEqualTo("2");
  }

  @Test
  void unknownMetadataVersionFailsMigrationAndIsLeftUntouched() throws Exception {
    SQLiteDataSource source = migrated();
    execute(
        source,
        "UPDATE adk_internal_metadata SET value='future-private-version' WHERE"
            + " key='schema_version'");

    SessionException error =
        assertThrows(
            SessionException.class,
            () -> new DatabaseSessionService(source).migrate().blockingAwait());

    assertThat(error).hasCauseThat().isNull();
    assertThat(error).hasMessageThat().doesNotContain("future-private-version");
    assertThat(scalar(source, "SELECT value FROM adk_internal_metadata WHERE key='schema_version'"))
        .isEqualTo("future-private-version");
  }

  @Test
  void pythonStyleVersionAloneIsNotAnOwnershipMarker() throws Exception {
    SQLiteDataSource source = source(directory.resolve("python-v1.db"));
    execute(
        source,
        "CREATE TABLE adk_internal_metadata (key VARCHAR(128) PRIMARY KEY, value VARCHAR(256))");
    execute(source, "INSERT INTO adk_internal_metadata VALUES ('schema_version','1')");
    for (String table : List.of("sessions", "events", "app_states", "user_states")) {
      execute(source, "CREATE TABLE " + table + " (id VARCHAR(128))");
    }
    execute(source, "INSERT INTO sessions VALUES ('untouched')");
    DatabaseSessionService service = new DatabaseSessionService(source);

    SessionException migrate =
        assertThrows(SessionException.class, () -> service.migrate().blockingAwait());
    SessionException crud =
        assertThrows(
            SessionException.class, () -> service.createSession("app", "user").blockingGet());
    assertThat(migrate).hasMessageThat().contains("not created by ADK Java");
    assertThat(crud).hasMessageThat().contains("not created by ADK Java");
    assertThat(tables(source))
        .containsExactly(
            "adk_internal_metadata", "sessions", "events", "app_states", "user_states");
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_internal_metadata")).isEqualTo("1");
    assertThat(scalar(source, "SELECT id FROM sessions")).isEqualTo("untouched");
  }

  @Test
  void unknownStorageFormatIsRejectedEvenWithCorrectVersion() throws Exception {
    SQLiteDataSource source = migrated();
    execute(
        source,
        "UPDATE adk_internal_metadata SET value='other' WHERE key='adk_java_storage_format'");
    DatabaseSessionService service = new DatabaseSessionService(source);
    SessionException failure =
        assertThrows(
            SessionException.class, () -> service.listSessions("app", "user").blockingGet());
    assertThat(failure).hasMessageThat().contains("not created by ADK Java");
  }

  @Test
  void incompleteSchemaIsNotSilentlyRecreated() throws Exception {
    SQLiteDataSource source = migrated();
    execute(source, "DROP TABLE events");

    assertThrows(
        SessionException.class, () -> new DatabaseSessionService(source).migrate().blockingAwait());
    assertThat(tables(source)).doesNotContain("events");
  }

  @Test
  void aFirstMigrationThatStoppedAfterCreatingItsHistoryCanBeRepeated() throws Exception {
    SQLiteDataSource source = source(directory.resolve("interrupted.db"));
    JdbcProbe dropped = new JdbcProbe(source, DatabaseSessionService.Dialect.SQLITE);
    dropped.hook =
        (sql, after) -> {
          if (!after && sql.contains("CREATE TABLE sessions")) {
            throw new SQLException("connection lost");
          }
        };

    assertThrows(
        SessionException.class,
        () -> new DatabaseSessionService(dropped).migrate().blockingAwait());
    // Flyway committed its history table on its own; version 1 was rolled back.
    assertThat(tables(source)).containsExactly("adk_schema_history");

    new DatabaseSessionService(source).migrate().blockingAwait();

    assertThat(tables(source))
        .containsExactly(
            "adk_internal_metadata",
            "sessions",
            "events",
            "app_states",
            "user_states",
            "adk_schema_history");
    assertThat(
            new DatabaseSessionService(source)
                .createSession(new SessionKey("app", "user", "after-retry"))
                .blockingGet()
                .id())
        .isEqualTo("after-retry");
  }

  @Test
  void tablesThatAppearNextToAnUnfinishedHistoryAreRefusedUnderFlywaysLock() throws Exception {
    SQLiteDataSource source = migrated();
    dropSessionTables(source);
    execute(source, "DELETE FROM adk_schema_history WHERE version='1'");
    execute(source, "CREATE TABLE sessions (private_value TEXT)");
    execute(source, "INSERT INTO sessions VALUES ('private-value')");

    SessionException error =
        assertThrows(
            SessionException.class,
            () -> new DatabaseSessionService(source).migrate().blockingAwait());

    assertThat(error).hasCauseThat().isNull();
    assertThat(error).hasMessageThat().contains("partial or conflicting schema");
    assertThat(tables(source)).containsExactly("adk_schema_history", "sessions");
    assertThat(scalar(source, "SELECT private_value FROM sessions")).isEqualTo("private-value");
    // Refused before the script ran, so Flyway recorded no failed version 1 to repair.
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1'"))
        .isEqualTo("0");
  }

  @Test
  void concurrentHistoryCreationDuringBaselineCheckRetriesAndSucceeds() throws Exception {
    SQLiteDataSource source = source(directory.resolve("baseline-race.db"));
    // WAL lets a second connection commit while Flyway's read connection is open (like MVCC).
    execute(source, "PRAGMA journal_mode=WAL");
    JdbcProbe probe = new JdbcProbe(source, Dialect.SQLITE);
    AtomicInteger historyChecks = new AtomicInteger();
    AtomicInteger injected = new AtomicInteger();
    probe.hook =
        (sql, after) -> {
          // Finish a concurrent migration between Flyway's history and schema-empty checks.
          if (after && sql.contains("tbl_name='adk_schema_history'")) {
            historyChecks.incrementAndGet();
          } else if (!after
              && historyChecks.get() == 2
              && sql.contains("SELECT tbl_name FROM")
              && !sql.contains("adk_schema_history")
              && injected.compareAndSet(0, 1)) {
            new DatabaseSessionService(source).migrate().blockingAwait();
          }
        };

    new DatabaseSessionService(probe).migrate().blockingAwait();

    assertThat(injected.get()).isEqualTo(1);
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1'"))
        .isEqualTo("1");
  }

  @Test
  void failedInitialMigrationRowIsRepairedOncePartialTablesAreDropped() throws Exception {
    SQLiteDataSource source = migrated();
    dropSessionTables(source);
    execute(source, "UPDATE adk_schema_history SET success=0 WHERE version='1'");

    new DatabaseSessionService(source).migrate().blockingAwait();

    assertThat(tables(source))
        .containsAtLeast(
            "adk_internal_metadata", "sessions", "events", "app_states", "user_states");
    assertThat(
            scalar(
                source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1' AND success=1"))
        .isEqualTo("1");
  }

  @Test
  void failedInitialMigrationRowIsKeptWhilePartialTablesRemain() throws Exception {
    SQLiteDataSource source = migrated();
    execute(source, "DROP TABLE events");
    execute(source, "UPDATE adk_schema_history SET success=0 WHERE version='1'");

    assertThrows(
        SessionException.class, () -> new DatabaseSessionService(source).migrate().blockingAwait());

    assertThat(
            scalar(
                source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1' AND success=0"))
        .isEqualTo("1");
  }

  @Test
  void failedInitialMigrationRowIsNotRepairedIfPartialTablesAppearBeforeRepair() throws Exception {
    SQLiteDataSource source = migrated();
    dropSessionTables(source);
    execute(source, "UPDATE adk_schema_history SET success=0 WHERE version='1'");
    JdbcProbe probe = new JdbcProbe(source, Dialect.SQLITE);
    AtomicBoolean injected = new AtomicBoolean();
    probe.hook =
        (sql, after) -> {
          if (after && "CLOSE CONNECTION".equals(sql) && injected.compareAndSet(false, true)) {
            execute(source, "CREATE TABLE sessions (id TEXT)");
          }
        };

    SessionException error =
        assertThrows(
            SessionException.class,
            () ->
                DatabaseSchemaMigrator.migrate(
                    probe, Dialect.SQLITE, Duration.ofSeconds(10), new ReentrantLock()));

    assertThat(injected.get()).isTrue();
    assertThat(error).hasCauseThat().isNull();
    assertThat(error).hasMessageThat().contains("partial or conflicting schema");
    assertThat(
            scalar(
                source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1' AND success=0"))
        .isEqualTo("1");
  }

  @Test
  void concurrentRecoveryBeforeRepairProceedsToMigrate() throws Exception {
    SQLiteDataSource source = migrated();
    dropSessionTables(source);
    execute(source, "UPDATE adk_schema_history SET success=0 WHERE version='1'");
    JdbcProbe probe = new JdbcProbe(source, Dialect.SQLITE);
    AtomicInteger closes = new AtomicInteger();
    AtomicBoolean recovered = new AtomicBoolean();
    probe.hook =
        (sql, after) -> {
          // After hasFailedInitialMigration() closes its connection, another instance recovers.
          if (after
              && "CLOSE CONNECTION".equals(sql)
              && closes.incrementAndGet() == 2
              && recovered.compareAndSet(false, true)) {
            DatabaseSchemaMigrator.migrate(
                source, Dialect.SQLITE, Duration.ofSeconds(10), new ReentrantLock());
          }
        };

    DatabaseSchemaMigrator.migrate(
        probe, Dialect.SQLITE, Duration.ofSeconds(10), new ReentrantLock());

    assertThat(recovered.get()).isTrue();
    assertThat(
            scalar(
                source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1' AND success=1"))
        .isEqualTo("1");
  }

  @Test
  void sqliteBusyRetryStillAllowsBaselineHistoryRaceRetry() throws Exception {
    SQLiteDataSource source = source(directory.resolve("busy-then-baseline-race.db"));
    execute(source, "PRAGMA journal_mode=WAL");
    JdbcProbe probe = new JdbcProbe(source, Dialect.SQLITE);
    AtomicBoolean busyArmed = new AtomicBoolean(true);
    AtomicInteger historyChecks = new AtomicInteger();
    AtomicInteger injected = new AtomicInteger();
    probe.hook =
        (sql, after) -> {
          if (!after
              && sql.contains("tbl_name='adk_schema_history'")
              && busyArmed.compareAndSet(true, false)) {
            throw new SQLException("busy", null, 5);
          }
          if (after && sql.contains("tbl_name='adk_schema_history'")) {
            historyChecks.incrementAndGet();
          } else if (!after
              && historyChecks.get() == 2
              && sql.contains("SELECT tbl_name FROM")
              && !sql.contains("adk_schema_history")
              && injected.compareAndSet(0, 1)) {
            new DatabaseSessionService(source).migrate().blockingAwait();
          }
        };

    DatabaseSchemaMigrator.migrate(
        probe, Dialect.SQLITE, Duration.ofSeconds(10), new ReentrantLock());

    assertThat(busyArmed.get()).isFalse();
    assertThat(injected.get()).isEqualTo(1);
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1'"))
        .isEqualTo("1");
  }

  @Test
  void sqliteMigrationRetriesOnBusyConflict() throws Exception {
    SQLiteDataSource source = source(directory.resolve("busy-retry.db"));
    JdbcProbe probe = new JdbcProbe(source, DatabaseSessionService.Dialect.SQLITE);
    AtomicBoolean armed = new AtomicBoolean(true);
    probe.hook =
        (sql, after) -> {
          if (!after && sql.contains("CREATE TABLE sessions") && armed.compareAndSet(true, false)) {
            throw new SQLException("busy", null, 5);
          }
        };

    new DatabaseSessionService(probe).migrate().blockingAwait();

    assertThat(armed.get()).isFalse();
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1'"))
        .isEqualTo("1");
  }

  @Test
  void sqliteMigrationExhaustedBudgetReportsMigrationFailure() {
    SQLiteDataSource source = source(directory.resolve("busy-exhausted.db"));
    JdbcProbe probe = new JdbcProbe(source, Dialect.SQLITE);
    AtomicBoolean hookCalled = new AtomicBoolean();
    probe.hook =
        (sql, after) -> {
          if (!after && sql.contains("CREATE TABLE sessions")) {
            hookCalled.set(true);
            throw new SQLException("busy", null, 5);
          }
        };

    SessionException error =
        assertThrows(
            SessionException.class,
            () ->
                DatabaseSchemaMigrator.migrate(
                    probe, Dialect.SQLITE, Duration.ofMillis(50), new ReentrantLock()));

    assertThat(hookCalled.get()).isTrue();
    assertThat(error).hasCauseThat().isNull();
    assertThat(error).hasMessageThat().startsWith("Unable to migrate the ADK database schema");

    SQLiteDataSource lockExhaustedSource = source(directory.resolve("busy-lock-exhausted.db"));
    JdbcProbe lockExhaustedProbe = new JdbcProbe(lockExhaustedSource, Dialect.SQLITE);
    lockExhaustedProbe.hook = probe.hook;
    AtomicInteger lockAttempts = new AtomicInteger();
    ReentrantLock failSecondTryLock =
        new ReentrantLock() {
          @Override
          public boolean tryLock(long timeout, TimeUnit unit) throws InterruptedException {
            return lockAttempts.incrementAndGet() == 1 && super.tryLock(timeout, unit);
          }
        };
    SessionException lockTimeoutAfterBusy =
        assertThrows(
            SessionException.class,
            () ->
                DatabaseSchemaMigrator.migrate(
                    lockExhaustedProbe,
                    Dialect.SQLITE,
                    Duration.ofSeconds(10),
                    failSecondTryLock,
                    (attempt, remainingMs) -> true));
    assertThat(lockAttempts.get()).isEqualTo(2);
    assertThat(lockTimeoutAfterBusy).hasCauseThat().isNull();
    assertThat(lockTimeoutAfterBusy)
        .hasMessageThat()
        .startsWith("Unable to migrate the ADK database schema");

    assertThat(DatabaseSchemaMigrator.sleepBeforeRetry(1, 10)).isFalse();
    assertThat(DatabaseSchemaMigrator.sleepBeforeRetry(1, 20)).isFalse();
  }

  @Test
  void sqliteMigrationLockTimeoutReportsMigrationFailure() throws Exception {
    SQLiteDataSource source = source(directory.resolve("lock-timeout.db"));
    ReentrantLock lock = new ReentrantLock();
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService workers = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> holder =
          workers.submit(() -> {
            lock.lock();
            try {
              locked.countDown();
              return release.await(10, TimeUnit.SECONDS);
            } finally {
              lock.unlock();
            }
          });
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

      SessionException error =
          assertThrows(
              SessionException.class,
              () ->
                  DatabaseSchemaMigrator.migrate(
                      source, Dialect.SQLITE, Duration.ofMillis(20), lock));

      assertThat(error).hasCauseThat().isNull();
      assertThat(error).hasMessageThat().startsWith("Unable to migrate the ADK database schema");
      release.countDown();
      assertThat(holder.get(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void sqliteMigrationInterruptionWhileWaitingForLockRestoresFlag() throws Exception {
    SQLiteDataSource source = source(directory.resolve("lock-interrupt.db"));
    ReentrantLock lock = new ReentrantLock();
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService workers = Executors.newSingleThreadExecutor();
    try {
      Future<Boolean> holder =
          workers.submit(() -> {
            lock.lock();
            try {
              locked.countDown();
              return release.await(10, TimeUnit.SECONDS);
            } finally {
              lock.unlock();
            }
          });
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
      Thread.currentThread().interrupt();
      try {
        SessionException error =
            assertThrows(
                SessionException.class,
                () ->
                    DatabaseSchemaMigrator.migrate(
                        source, Dialect.SQLITE, Duration.ofSeconds(10), lock));
        assertThat(error).hasMessageThat().contains("Interrupted");
        assertThat(Thread.interrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
      release.countDown();
      assertThat(holder.get(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      release.countDown();
      workers.shutdownNow();
      assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void sqliteMigrationReleasesLockDuringBackoff() throws Exception {
    SQLiteDataSource source = source(directory.resolve("backoff-unlock.db"));
    JdbcProbe probe = new JdbcProbe(source, Dialect.SQLITE);
    ReentrantLock lock = new ReentrantLock();
    CountDownLatch backingOff = new CountDownLatch(1);
    CountDownLatch releaseSleep = new CountDownLatch(1);
    AtomicBoolean keepFailing = new AtomicBoolean(true);
    AtomicBoolean heldDuringSleep = new AtomicBoolean(true);
    probe.hook =
        (sql, after) -> {
          if (!after && sql.contains("CREATE TABLE sessions") && keepFailing.get()) {
            throw new SQLException("busy", null, 5);
          }
        };
    ExecutorService workers = Executors.newSingleThreadExecutor();
    try {
      Future<?> migrating =
          workers.submit(() ->
              DatabaseSchemaMigrator.migrate(
                  probe,
                  Dialect.SQLITE,
                  Duration.ofSeconds(10),
                  lock,
                  (attempt, remainingMs) -> {
                    heldDuringSleep.set(lock.isHeldByCurrentThread());
                    backingOff.countDown();
                    try {
                      return releaseSleep.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return false;
                    }
                  }));
      assertThat(backingOff.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(heldDuringSleep.get()).isFalse();
      boolean acquired = lock.tryLock();
      assertThat(acquired).isTrue();
      try {
        keepFailing.set(false);
      } finally {
        lock.unlock();
        releaseSleep.countDown();
      }
      migrating.get(10, TimeUnit.SECONDS);
    } finally {
      keepFailing.set(false);
      releaseSleep.countDown();
      workers.shutdownNow();
      assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1'"))
        .isEqualTo("1");
  }

  @Test
  void instancesThatMigrateAtTheSameTimeBothSucceed() throws Exception {
    for (int round = 0; round < 5; round++) {
      SQLiteDataSource source = source(directory.resolve("concurrent-" + round + ".db"));
      source.setBusyTimeout(10_000);
      DatabaseSessionContract.together(
          () -> {
            new DatabaseSessionService(source).migrate().blockingAwait();
            return Boolean.TRUE;
          },
          () -> {
            new DatabaseSessionService(source).migrate().blockingAwait();
            return Boolean.TRUE;
          });
      assertThat(scalar(source, "SELECT COUNT(*) FROM adk_schema_history WHERE version='1'"))
          .isEqualTo("1");
    }
  }

  private static void dropSessionTables(SQLiteDataSource source) throws Exception {
    for (String table :
        List.of("events", "sessions", "app_states", "user_states", "adk_internal_metadata")) {
      execute(source, "DROP TABLE " + table);
    }
  }

  @Test
  void realSchemaEnforcesKeysJsonAndForeignKeyCascade() throws Exception {
    SQLiteDataSource source = migrated();
    String time = "'1970-01-01 00:00:00.000000'";
    String times = time + "," + time;
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA foreign_keys=ON");
      assertThrows(
          SQLException.class,
          () ->
              statement.executeUpdate(
                  "INSERT INTO sessions VALUES ('a','u','s','[]'," + times + ")"));
      assertThrows(
          SQLException.class,
          () -> statement.executeUpdate("INSERT INTO app_states VALUES ('a','[]'," + time + ")"));
      assertThrows(
          SQLException.class,
          () ->
              statement.executeUpdate(
                  "INSERT INTO app_states VALUES ('" + "x".repeat(129) + "','{}'," + time + ")"));
      String insertSession = "INSERT INTO sessions VALUES ('a','u','s','{}'," + times + ")";
      statement.executeUpdate(insertSession);
      assertThrows(SQLException.class, () -> statement.executeUpdate(insertSession));
      String eventSuffix = ",''," + time + ",'{}')";
      statement.executeUpdate("INSERT INTO events VALUES ('a','u','s',1,'id'" + eventSuffix);
      assertThrows(
          SQLException.class,
          () ->
              statement.executeUpdate(
                  "INSERT INTO events VALUES ('a','u','s',2,'id'" + eventSuffix));
      assertThrows(
          SQLException.class,
          () ->
              statement.executeUpdate(
                  "INSERT INTO events VALUES ('a','u','s',1,'other'" + eventSuffix));
      statement.executeUpdate("INSERT INTO events VALUES ('a','u','s',2,'other'" + eventSuffix);
      assertThrows(
          SQLException.class,
          () ->
              statement.executeUpdate(
                  "INSERT INTO events VALUES ('a','u','missing',1,'id'" + eventSuffix));
      statement.executeUpdate("DELETE FROM sessions WHERE app_name='a'");
      try (ResultSet events = statement.executeQuery("SELECT COUNT(*) FROM events")) {
        assertThat(events.next()).isTrue();
        assertThat(events.getInt(1)).isEqualTo(0);
      }
    }
  }

  @Test
  void schemaIndexesEventTimestampsWithoutAnUnusedSessionTimeIndex() throws Exception {
    SQLiteDataSource source = migrated();
    assertThat(
            scalar(
                source,
                "SELECT group_concat(column_order, ',') FROM (SELECT name || ':' || \"desc\" AS"
                    + " column_order FROM pragma_index_xinfo('idx_events_app_user_session_ts_id')"
                    + " WHERE \"key\"=1 ORDER BY seqno)"))
        .isEqualTo("app_name:0,user_id:0,session_id:0,timestamp:1,id:1");
    assertThat(
            scalar(
                source,
                "SELECT COUNT(*) FROM sqlite_master WHERE name IN"
                    + " ('idx_sessions_app_user_updated','idx_events_app_user_session_ts') AND"
                    + " type='index'"))
        .isEqualTo("0");
  }

  @Test
  void connectionLocalMemoryCannotPretendToHaveMigratedADurableSource() {
    SQLiteDataSource source = new SQLiteDataSource();
    source.setUrl("jdbc:sqlite::memory:");
    SessionException failure =
        assertThrows(
            SessionException.class,
            () -> new DatabaseSessionService(source).migrate().blockingAwait());
    assertThat(failure).hasCauseThat().isNull();
  }

  @Test
  void namedSharedMemoryWorksWithAnApplicationOwnedKeeperConnection() throws Exception {
    SQLiteDataSource source = new SQLiteDataSource();
    source.setUrl(
        "jdbc:sqlite:file:adk-" + java.util.UUID.randomUUID() + "?mode=memory&cache=shared");
    try (Connection keeper = source.getConnection()) {
      DatabaseSessionService service = new DatabaseSessionService(source);
      service.migrate().blockingAwait();
      Session session = service.createSession("app", "user").blockingGet();
      assertThat(service.getSession(session.sessionKey(), null).blockingGet()).isNotNull();
      assertThat(keeper.isClosed()).isFalse();
    }
  }

  private SQLiteDataSource migrated() {
    SQLiteDataSource source = source(directory.resolve("schema.db"));
    new DatabaseSessionService(source).migrate().blockingAwait();
    return source;
  }

  static SQLiteDataSource source(Path file) {
    SQLiteDataSource source = new SQLiteDataSource();
    source.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
    return source;
  }

  private static Set<String> tables(SQLiteDataSource source) throws Exception {
    Set<String> names = new HashSet<>();
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
      while (result.next()) {
        names.add(result.getString(1));
      }
    }
    return names;
  }

  private static String scalar(SQLiteDataSource source, String query) throws Exception {
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(query)) {
      assertThat(result.next()).isTrue();
      return result.getString(1);
    }
  }

  private static void execute(SQLiteDataSource source, String query) throws Exception {
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute(query);
    }
  }
}
