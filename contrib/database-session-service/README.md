# Database Session Service for ADK Java

A JDBC `BaseSessionService` for SQLite, PostgreSQL, MySQL, and MariaDB. It follows
Java session behavior and uses the [Python v1 schema](https://github.com/google/adk-python/blob/098eefa2466d923cf5fec10b297057e012069d89/src/google/adk/sessions/schemas/v1.py)
as its relational layout. SQL Server and Spanner are outside this first version.

## Getting started

### 1. Add the module

Keep this module and ADK core on the same version. Java 17 or later.

<!-- x-release-please-released-start-version -->

```xml
<dependency>
  <groupId>com.google.adk</groupId>
  <artifactId>google-adk-database-session-service</artifactId>
  <version>2.0.0</version>
</dependency>
```

```gradle
implementation 'com.google.adk:google-adk-database-session-service:2.0.0'
```

<!-- x-release-please-released-end -->

> Note: Published from the first release after `2.0.0`.

Add the driver for your database. To let the module create the tables with
`migrate()` (step 3), also add `org.flywaydb:flyway-core` and, except for
SQLite, the Flyway plugin of the same version (verified with 12.4.0). The module
declares Flyway optional, so an application that creates the tables itself does
not get it on its classpath.

| Database | JDBC driver | Flyway plugin |
| --- | --- | --- |
| SQLite | `org.xerial:sqlite-jdbc` | Included in Flyway core |
| PostgreSQL | `org.postgresql:postgresql` | `org.flywaydb:flyway-database-postgresql` |
| MySQL | `com.mysql:mysql-connector-j` | `org.flywaydb:flyway-mysql` |
| MariaDB | `org.mariadb.jdbc:mariadb-java-client` | `org.flywaydb:flyway-mysql` |

### 2. Prepare a database

Give the service a database, or at least a schema, of its own, and its own
`DataSource`. Neither is enforced, and both are worth it:

- The tables are named as in the Python v1 schema: `sessions`, `events`,
  `app_states`, `user_states` and `adk_internal_metadata`. Four of those names
  are plain enough for an application to use already, and there is no prefix
  option. The migration stops when it finds tables under these names that it
  did not create; it never adopts or changes them.
- The service needs connections with auto-commit on and blocks the calling
  thread while it uses them. With its own pool, its settings and its load stay
  apart from the application's.

Sharing the application's `DataSource` works as long as its connections have
auto-commit on and its schema holds no tables with the names above.

| Database | JDBC URL, for example |
| --- | --- |
| PostgreSQL | `jdbc:postgresql://<host>:5432/adk_sessions` |
| MySQL | `jdbc:mysql://<host>:3306/adk_sessions` |
| MariaDB | `jdbc:mariadb://<host>:3306/adk_sessions` |
| SQLite | `jdbc:sqlite:/var/lib/my-app/adk-sessions.db` |

Creating the database and its accounts is up to the deployment. The account
that creates the tables needs to be able to create tables and indexes; at run
time the service only reads and writes rows (`SELECT`, `INSERT`, `UPDATE`,
`DELETE`). Create PostgreSQL and MySQL/MariaDB databases with UTF-8
(`ENCODING 'UTF8'`, `CHARACTER SET utf8mb4`); the tables set their own key
collations.

To keep the tables inside a PostgreSQL database you already have, give them a
schema of their own and name it in the URL, for example
`jdbc:postgresql://<host>:5432/<your-database>?currentSchema=adk`. In MySQL
and MariaDB a schema is a database, so a database of its own is the way to
separate the tables. For SQLite use a file; a per-connection `:memory:`
database does not persist across borrows.

MySQL needs 8.0.17 or later, for the `utf8mb4_0900_bin` collation of the key
columns. The versions the module is tested with are listed under
[Verification](#verification).

### 3. Create the tables

Either let the module do it, connected as the owner:

```java
DatabaseSessionService sessions = new DatabaseSessionService(ownerDataSource);
sessions.migrate().blockingAwait();
```

`migrate()` can be repeated; on an up-to-date schema it changes nothing. On
PostgreSQL, MySQL, and MariaDB, instances may call it at the same time: one of
them creates the tables, the others coordinate through Flyway's lock and find
them created. On SQLite, Flyway takes no lock, so in-JVM calls are serialized
and cross-process callers rely on SQLite's locking plus bounded retry; a narrow
cross-process race remains (callback refusals are not retried), so prefer a
single migration owner when multiple processes share one SQLite file. A first
migration that stopped before its tables were created, or on PostgreSQL and
SQLite before it committed, can be repeated as well. On MySQL and MariaDB, whose
DDL is not transactional, a migration that stopped after creating some of its
tables leaves them behind along with a failed entry in `adk_schema_history`;
drop the partial session tables (and optionally `adk_schema_history`), then call
`migrate()` again (it repairs a failed version 1 entry automatically when no
session tables remain). A service built with `.autoMigrate(true)` runs it before
its first operation instead. Migrations use only the ADK migration locations and
`adk_schema_history`; they neither scan application migrations nor adopt foreign
or partial tables.

Or run the schema script yourself, as the owner. There is one per database, in
this repository under
[`src/main/resources/com/google/adk/sessions/migration`](src/main/resources/com/google/adk/sessions/migration)
and at the same path in the module's jar:

```shell
unzip -p google-adk-database-session-service-<version>.jar \
  com/google/adk/sessions/migration/postgresql/V1__create_session_schema.sql > schema.sql

psql    -h <host> -U adk_sessions -d adk_sessions -v ON_ERROR_STOP=1 -f schema.sql
mysql   -h <host> -u adk_sessions -p adk_sessions < schema.sql    # from migration/mysql
mariadb -h <host> -u adk_sessions -p adk_sessions < schema.sql    # from migration/mariadb
sqlite3 /var/lib/my-app/adk-sessions.db < schema.sql              # from migration/sqlite
```

The script is the same SQL that `migrate()` runs, but it leaves no Flyway
history. Choose one of the two ways and stay with it: on tables created by
hand, keep auto-migration off and do not call `migrate()`, which reports them
as a partial schema. Apply the scripts of later versions by hand as well.

### 4. Connect and use it

The service takes any `DataSource`. The module reads no environment variables,
system properties or configuration files; where the URL and the credentials
come from is up to the application. With HikariCP, for example:

```java
HikariConfig config = new HikariConfig();
config.setJdbcUrl(System.getenv("ADK_SESSIONS_JDBC_URL")); // the application's own names
config.setUsername(System.getenv("ADK_SESSIONS_DB_USER"));
config.setPassword(System.getenv("ADK_SESSIONS_DB_PASSWORD"));
config.setMaximumPoolSize(10);
DataSource dataSource = new HikariDataSource(config);

DatabaseSessionService sessions = new DatabaseSessionService(dataSource);

Runner runner =
    Runner.builder().appName("my-app").agent(yourAgent).sessionService(sessions).build();
```

Your application owns the `DataSource`, pool, and timeouts, and closes them.
Construction performs no I/O. Operations are cold and JDBC runs on the
subscribing thread; use an application-owned scheduler if needed.

Use independently borrowed auto-commit connections, writable for writes. A
connection that is already inside a transaction, such as one from a pool
configured with auto-commit off, is refused before anything runs on it. The
service runs its own short transactions and does not join one of the caller's.

The builder has the optional settings:

| Setting | Default | Purpose |
| --- | --- | --- |
| `dialect(Dialect)` | detected from JDBC metadata on first use | Skip detection, or name the dialect of a compatible database. |
| `autoMigrate(boolean)` | `false` | Migrate before the first operation instead of calling `migrate()`. |
| `statementTimeout(Duration)` | 15 seconds | Limit for each statement, and for SQLite's wait on a competing writer. Not an end-to-end deadline: one operation runs several statements. Connection and network timeouts belong to the `DataSource`. |
| `instantSource(InstantSource)` | system clock | Creation time of a session. |
| `uuidProvider(UuidProvider)` | random UUID | ID of a session created without one. |

```java
DatabaseSessionService sessions =
    DatabaseSessionService.builder(dataSource)
        .dialect(DatabaseSessionService.Dialect.POSTGRESQL)
        .statementTimeout(Duration.ofSeconds(30))
        .build();
```

### Spring Boot

Declare the service as a bean over a `DataSource`:

```java
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;

@Configuration
class SessionServiceConfiguration {
  @Bean
  @DependsOnDatabaseInitialization
  DatabaseSessionService sessionService(DataSource dataSource) {
    DatabaseSessionService sessions = new DatabaseSessionService(dataSource);
    sessions.migrate().blockingAwait();
    return sessions;
  }
}
```

- `@DependsOnDatabaseInitialization` makes Spring Boot create the bean after
  the application's own database initialization, its Flyway migrations
  included. Without it the module may migrate first. The application's Flyway
  then finds a schema with tables but no history of its own and refuses to
  start, or, with `spring.flyway.baseline-on-migrate=true`, records a baseline
  at version 1 and skips the application's own `V1` script.
- Both migrations then work in the same schema, each with its own script
  location and history table (`flyway_schema_history` and
  `adk_schema_history`). Running second, the module records a baseline at
  version 0 next to the application's tables and applies its own `V1`.
- On Spring Boot 3, `flyway-core` on the classpath alone switches on Boot's
  Flyway for the primary `DataSource`. An application that does not use Flyway
  itself sets `spring.flyway.enabled=false`; the module's `migrate()` does not
  read `spring.flyway.*`. Spring Boot 4 needs `spring-boot-flyway` for that.
- Leave `spring.datasource.hikari.auto-commit` at its default, `true`.
- For a database of its own, give the service a `DataSource` other than the
  application's primary one.

## Behavior

| Operation | JDBC behavior and comparison |
| --- | --- |
| Create | As in InMemory, a blank session ID asks for a generated one; any other ID is kept exactly as given. A duplicate ID is rejected with `SESSION_ALREADY_EXISTS`. Initial `app:`/`user:` keys go to the shared state, as in Python and unlike InMemory. |
| Append | Like InMemory, partial events are no-ops and history follows append order, even when timestamps tie or go backwards. An event ID must be unique within its session, as in Python v1 and unlike InMemory. |
| Get | As in InMemory, take the last N appends, then apply the inclusive time cursor. N=0 returns no history; a missing session returns an empty `Maybe`. |
| List | Returns state/metadata without loading events, ordered by update time then ID. |
| Delete / list events | A missing session throws `SessionNotFoundException` per the Java interface Javadocs. Deleting a session cascades its events but preserves shared state. |
| State | App/user state is shared, local state is per session, and `temp:` is never persisted (including event deltas). A committed append applies only its delta to the supplied session; as in InMemory that includes its `temp:` keys, so later steps of the same invocation can read them, and they are gone on reload. Other sessions' shared changes are visible on reload. |

**Append needs the current tail.** For each `Session` returned by
`createSession`, `getSession`, or updated by `appendEvent`, the service tracks
the last persisted event ID (and falls back to the session's last event ID for
detached copies), so unpersisted in-memory events such as workflow node inputs
do not make a session appear stale. The transaction compares that ID with the
last stored one, or requires both to be empty. A session loaded with
`numRecentEvents` or `afterTimestamp` in its `GetSessionConfig` may lack the
stored tail, so load it again without a filter before passing it to
`appendEvent`. Of two appends that start from the same history, through one
`Session` object or two copies, the one that commits second is rejected and has
to reload. Do not reuse a session object after the session was deleted and
created again: an empty history, or a reused event ID, cannot tell the old
session from the new one.

Only after commit and connection cleanup succeed does the service update the
supplied session. Do not mutate the submitted event/delta while it is being
persisted. If commit acknowledgement is lost, or cleanup fails after commit,
reload before retrying. Errors distinguish these outcomes without exposing raw
driver messages, credentials, or payloads.

When the database itself gives up on a transaction because of a concurrent one
(a deadlock victim, a serialization failure, or a lock wait that timed out), the
error says that nothing was written and the same call can simply be repeated.
Every failure is logged at WARN with its operation, phase, SQLSTATE and vendor
code. At DEBUG for `com.google.adk.sessions.DatabaseDiagnostics`, the service
adds the bounded cause chain's class names, SQLSTATEs, and vendor codes without
logging exception messages, SQL, payloads, or credentials.

## Storage

The five Python v1 tables, scoped primary keys, and
`idx_events_app_user_session_ts_id` are retained, under their Python names.
Java adds a per-session `event_sequence` for append order, its storage-format
marker, explicit key collations and validation checks, and Flyway history.

- Zone-free UTC SQL times have six fractional digits (fixed-width text on
  SQLite), with a common year range of 1000–9999. Session creation time is
  truncated to microseconds; event timestamps retain Java milliseconds.
  App/user update times come from the database UTC clock.
- Identifiers use exact `VARCHAR(128)` comparisons (C/BINARY or a MySQL/MariaDB
  binary NO PAD collation). Case, accents, and trailing spaces are significant.
  MySQL/MariaDB require InnoDB pages of at least 16 KiB for the composite keys.
- Each event is stored in `event_data` as JSON in the form ADK Python stores,
  that of `Event.model_dump(exclude_none=True, mode="json")`: field names in
  snake_case, times in seconds since the epoch, `custom_metadata` as a
  key-value object, and binary data in URL-safe base64. The keys inside
  function call arguments, function responses, state and agent state stay as
  the application wrote them. The column is PostgreSQL `json`, MySQL/MariaDB
  validated LONGTEXT, and SQLite validated text. The `invocation_id` column is
  only a copy (empty when absent, at most 256 code points). Java always writes
  `event_data`; a NULL payload cannot be decoded.
- Events stored by ADK Python 2.16 read back unchanged, and ADK Python reads the
  events this module writes, except where they use what only Java has:
  `actions.deleted_artifact_ids`, and Java's own form of
  `actions.requested_auth_configs`.

**The tables are not shared with ADK Python or another ADK SDK.** The events
have Python's form, the schema does not quite: Java requires both
`schema_version=1` and `adk_java_storage_format=python-v1`, which ADK Python
does not write, and refuses a schema that ADK Python created. ADK Python cannot
append to Java's tables, whose `event_sequence` it does not fill. No conversion
from the former MySQL-only contribution is included.

## Verification

From the repository root, with Docker running for the integration profile:

```shell
./mvnw -pl core -am -DskipTests install
./mvnw -pl contrib/database-session-service test
./mvnw -pl contrib/database-session-service '-Pintegration-tests,consumer-tests' '-Dadk.test.backends=postgresql,mysql,mariadb,postgresql18,mariadb114' verify
```

The same contract runs on SQLite default/WAL and real PostgreSQL 17.10/18.4,
MySQL 8.4.11, and MariaDB 11.8.7/11.4.12 containers. Its part that describes
behavior shared with `InMemorySessionService` also runs against that reference
in core. Docker is required, not silently skipped. Consumer tests also cover
the packaged module under Spring Boot 4.1 dependency management, and a Spring
Boot application context whose own Flyway migrates the same schema, with the
bean declared as above and without the annotation. Reports are in the module's
`target`.
