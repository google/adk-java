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
package consumer;

import com.google.adk.sessions.DatabaseSessionService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.api.FlywayException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.sqlite.SQLiteDataSource;

/**
 * A Spring Boot 4.1 application whose own Flyway migrates the same SQLite schema as the module,
 * with the service bean declared as in the README, and once without its annotation.
 */
public final class BootContextConsumer {
  public static void main(String[] arguments) throws Exception {
    Path directory = Path.of(arguments[0]).toAbsolutePath();
    Files.createDirectories(directory);

    // Without the annotation, the bean the application declares is created before Boot's Flyway
    // initializer: the module migrates first, and the application's Flyway then refuses a schema
    // that has tables but no history of its own.
    Path unordered = fresh(directory.resolve("unordered.db"));
    try (ConfigurableApplicationContext context = start(Unordered.class, unordered, "off")) {
      throw new IllegalStateException("Boot's Flyway accepted a schema the module migrated first.");
    } catch (RuntimeException expected) {
      if (!refusedByApplicationFlyway(expected)) {
        throw expected;
      }
    }
    require(count(sqlite(unordered), "adk_schema_history WHERE version = '1'") == 1);

    // With it, as in the README, Boot's Flyway runs first and the module second.
    Path ordered = fresh(directory.resolve("ordered.db"));
    try (ConfigurableApplicationContext context = start(Ordered.class, ordered, "warn")) {
      DataSource source = context.getBean(DataSource.class);
      require(count(source, "flyway_schema_history WHERE version = '1' AND success = 1") == 1);
      require(count(source, "application_data") == 0);
      // A baseline at version 0 next to the application's tables, then the module's own V1.
      require(count(source, "adk_schema_history WHERE version = '0'") == 1);
      require(count(source, "adk_schema_history WHERE version = '1' AND success = 1") == 1);
      DatabaseSessionService service = context.getBean(DatabaseSessionService.class);
      var session = service.createSession("boot", "user").blockingGet();
      require(service.getSession(session.sessionKey(), null).blockingGet() != null);
    }
    System.out.println("ADK_BOOT_CONTEXT_CONSUMER_OK boot=4.1.2");
  }

  private static ConfigurableApplicationContext start(
      Class<?> configuration, Path database, String logging) {
    SpringApplication application = new SpringApplication(configuration);
    application.setWebApplicationType(WebApplicationType.NONE);
    application.setDefaultProperties(
        Map.of(
            "consumer.database",
            database.toString(),
            "spring.flyway.locations",
            "classpath:application",
            "spring.main.banner-mode",
            "off",
            "logging.level.root",
            logging));
    return application.run();
  }

  @Configuration(proxyBeanMethods = false)
  @EnableAutoConfiguration
  static class Ordered {
    @Bean
    DataSource dataSource(Environment environment) {
      return sqlite(Path.of(environment.getRequiredProperty("consumer.database")));
    }

    @Bean
    @DependsOnDatabaseInitialization
    DatabaseSessionService sessionService(DataSource dataSource) {
      DatabaseSessionService sessions = new DatabaseSessionService(dataSource);
      sessions.migrate().blockingAwait();
      return sessions;
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableAutoConfiguration
  static class Unordered {
    @Bean
    DataSource dataSource(Environment environment) {
      return sqlite(Path.of(environment.getRequiredProperty("consumer.database")));
    }

    @Bean
    DatabaseSessionService sessionService(DataSource dataSource) {
      DatabaseSessionService sessions = new DatabaseSessionService(dataSource);
      sessions.migrate().blockingAwait();
      return sessions;
    }
  }

  private static SQLiteDataSource sqlite(Path file) {
    SQLiteDataSource source = new SQLiteDataSource();
    source.setUrl("jdbc:sqlite:" + file);
    return source;
  }

  private static Path fresh(Path file) throws Exception {
    Files.deleteIfExists(file);
    return file;
  }

  private static long count(DataSource source, String from) throws Exception {
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + from)) {
      result.next();
      return result.getLong(1);
    }
  }

  private static boolean refusedByApplicationFlyway(Throwable thrown) {
    for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
      if (cause instanceof FlywayException
          && String.valueOf(cause.getMessage()).contains("no schema history table")) {
        return true;
      }
    }
    return false;
  }

  private static void require(boolean condition) {
    if (!condition) {
      throw new IllegalStateException("Spring Boot consumer check failed.");
    }
  }
}
