package com.google.adk.web;

/*
 * Copyright 2025 Google LLC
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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.JsonBaseModel;
import com.google.adk.agents.BaseAgent;
import com.google.adk.apps.App;
import com.google.adk.artifacts.BaseArtifactService;
import com.google.adk.artifacts.InMemoryArtifactService;
import com.google.adk.artifacts.MapDbArtifactService;
import com.google.adk.memory.BaseMemoryService;
import com.google.adk.memory.InMemoryMemoryService;
import com.google.adk.memory.MapDBMemoryService;
import com.google.adk.memory.MapDBVectorStore;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.MapDbSessionService;
import com.google.adk.web.config.BackendUrl;
import com.google.adk.web.config.DevUiAssets;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ObjectArrays;
import java.io.IOException;
import java.time.InstantSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Spring Boot application for the Agent Server.
 *
 * @author Sandeep Belgavi
 * @since September 17, 2026
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AdkWebServer implements WebMvcConfigurer {

  private static final Logger log = LoggerFactory.getLogger(AdkWebServer.class);

  @Value("${adk.web.ui.dir:#{null}}")
  private String webUiDir;

  @Value("${adk.mapdb.enabled:false}")
  private boolean mapDbEnabled;

  @Value("${adk.mapdb.base-path:adk_data}")
  private String mapDbBasePath;

  @Value("${adk.web.backend-url:}")
  private String backendUrlProperty;

  /** One bean, so this and the runtime-config endpoint cannot read the property differently. */
  @Bean
  public BackendUrl backendUrl() {
    return BackendUrl.from(backendUrlProperty);
  }

  /** Supplies the timestamps the server generates itself, such as that of a run's error event. */
  @Bean
  InstantSource instantSource() {
    return InstantSource.system();
  }

  @Bean
  public BaseSessionService sessionService() {
    if (mapDbEnabled) {
      try {
        String file = mapDbBasePath + "/sessions.db";
        log.info("Using MapDbSessionService at {} (adk.mapdb.enabled=true)", file);
        return new MapDbSessionService(file);
      } catch (IOException e) {
        log.error(
            "Failed to initialize MapDbSessionService, falling back to InMemorySessionService", e);
      }
    }
    log.info("Using InMemorySessionService (MapDB disabled)");
    return new InMemorySessionService();
  }

  /**
   * Provides the singleton instance of the ArtifactService (InMemory). TODO: configure this based
   * on config (e.g., DB URL)
   *
   * @return An instance of BaseArtifactService (currently InMemoryArtifactService).
   */
  @Bean
  public BaseArtifactService artifactService() {
    if (mapDbEnabled) {
      String file = mapDbBasePath + "/artifacts.db";
      log.info("Using MapDbArtifactService at {} (adk.mapdb.enabled=true)", file);
      return new MapDbArtifactService(file);
    }
    log.info("Using InMemoryArtifactService (MapDB disabled)");
    return new InMemoryArtifactService();
  }

  /**
   * Provides the singleton instance of the MemoryService (InMemory). Will be made configurable once
   * we have the Vertex MemoryService.
   *
   * @return An instance of BaseMemoryService (currently InMemoryMemoryService).
   */
  @Bean
  public BaseMemoryService memoryService() {
    if (mapDbEnabled) {
      log.info("Using MapDBMemoryService (adk.mapdb.enabled=true)");
      String file = mapDbBasePath + "/memory.db";
      return new MapDBMemoryService(
          new MapDBVectorStore(file, "adk-memory"),
          new com.google.adk.memory.ZeroEmbeddingService(768));
    }
    log.info("Using InMemoryMemoryService (MapDB disabled)");
    return new InMemoryMemoryService();
  }

  /**
   * Configures the Jackson ObjectMapper for JSON serialization. Uses the ADK standard mapper
   * configuration.
   *
   * @return Configured ObjectMapper instance
   */
  @Bean
  @Primary
  public ObjectMapper objectMapper() {
    return JsonBaseModel.getMapper();
  }

  /**
   * Configures the message converter to use the custom ADK ObjectMapper. This ensures that Spring
   * Web uses the correct JSON serialization settings (like omitting absent optional fields) and
   * prevents double-serialization issues, particularly for Server-Sent Events (SSE).
   *
   * @param objectMapper The primary ObjectMapper configured for the ADK.
   * @return A configured MappingJackson2HttpMessageConverter.
   */
  @Bean
  public MappingJackson2HttpMessageConverter mappingJackson2HttpMessageConverter(
      ObjectMapper objectMapper) {
    return new MappingJackson2HttpMessageConverter(objectMapper);
  }

  /**
   * Maps requests under "/dev-ui/" to the directory named by the 'adk.web.ui.dir' property, or to
   * the bundled copy on the classpath when that is unset.
   */
  @Override
  public void addResourceHandlers(ResourceHandlerRegistry registry) {
    String location = DevUiAssets.assetRoot(webUiDir);
    log.debug("Mapping URL path /dev-ui/** to static resources at location: {}", location);
    registry
        .addResourceHandler("/dev-ui/**")
        .addResourceLocations(location)
        .setCachePeriod(0)
        .resourceChain(true);
  }

  /**
   * Configures simple automated controllers: "/" and "/dev-ui" both redirect to the UI, at {@code
   * adk.web.backend-url}'s path when a usable value is set, and it forwards to index.html. The
   * trailing slash is required: index.html declares a {@code <base href="./">}, so served from
   * "/dev-ui" the app resolves its own router path to "dev-ui" and matches none of its routes. The
   * query string is carried across because the UI selects its agent from {@code ?app=}.
   */
  @Override
  public void addViewControllers(ViewControllerRegistry registry) {
    String prefix = backendUrl().pathPrefix();
    // The configured value is the public base, so do not stack the context path on it.
    boolean contextRelative = prefix.isEmpty();
    registry
        .addRedirectViewController("/", prefix + "/dev-ui/")
        .setKeepQueryParams(true)
        .setContextRelative(contextRelative);
    registry
        .addRedirectViewController("/dev-ui", prefix + "/dev-ui/")
        .setKeepQueryParams(true)
        .setContextRelative(contextRelative);
    registry.addViewController("/dev-ui/").setViewName("forward:/dev-ui/index.html");
  }

  /**
   * Main entry point for the Spring Boot application. It listens on 127.0.0.1 unless {@code
   * server.address} is set, for example to 0.0.0.0 in a container.
   *
   * @param args Command line arguments.
   */
  public static void main(String[] args) {
    run(args);
    log.info("AdkWebServer application started successfully.");
  }

  /** Like {@link #main}, returning the context it starts. */
  @VisibleForTesting
  static ConfigurableApplicationContext run(String[] args) {
    // Increase the default websocket buffer size to 10MB to accommodate live API messages.
    System.setProperty(
        "org.apache.tomcat.websocket.DEFAULT_BUFFER_SIZE", String.valueOf(10 * 1024 * 1024));
    return newApplication().run(args);
  }

  // TODO: return a Closeable that stops the server and resets the static state.
  /** Starts the server with {@code agents}, on 127.0.0.1 unless {@code server.address} is set. */
  public static void start(BaseAgent... agents) {
    startWithLoader(new String[0], "agentLoader", new AgentStaticLoader(agents));
  }

  /**
   * Starts the server with {@code app} and {@code moreApps}, each served under its name, on
   * 127.0.0.1 unless {@code server.address} is set. An app can run an agent or a workflow.
   *
   * @throws IllegalArgumentException if two apps share a name
   */
  public static void start(App app, App... moreApps) {
    startApps(new String[0], app, moreApps);
  }

  /** Like {@link #start(App, App...)}, passing {@code args} to Spring and returning its context. */
  @VisibleForTesting
  static ConfigurableApplicationContext startApps(String[] args, App app, App... moreApps) {
    return startWithLoader(
        args, "appLoader", new InMemoryAppLoader(ObjectArrays.concat(app, moreApps)));
  }

  private static ConfigurableApplicationContext startWithLoader(
      String[] args, String loaderBeanName, Object loader) {
    // Disable CompiledAgentLoader by setting property to prevent its creation
    System.setProperty("adk.agents.loader", "static");
    // Increase the default websocket buffer size to 10MB to accommodate live API messages.
    System.setProperty(
        "org.apache.tomcat.websocket.DEFAULT_BUFFER_SIZE", String.valueOf(10 * 1024 * 1024));

    // Create Spring Application with custom initializer
    SpringApplication app = newApplication();
    app.addInitializers(
        new ApplicationContextInitializer<ConfigurableApplicationContext>() {
          @Override
          public void initialize(ConfigurableApplicationContext context) {
            // Register the loader bean before context refresh
            DefaultListableBeanFactory beanFactory =
                (DefaultListableBeanFactory) context.getBeanFactory();
            beanFactory.registerSingleton(loaderBeanName, loader);
          }
        });

    return app.run(args);
  }

  /**
   * Returns an application that listens on 127.0.0.1 unless {@code server.address} is set, since no
   * endpoint authenticates its callers. A blank address counts as unset, because Spring would bind
   * it to every interface.
   */
  private static SpringApplication newApplication() {
    SpringApplication app = new SpringApplication(AdkWebServer.class);
    app.addInitializers(
        context -> {
          ConfigurableEnvironment environment = context.getEnvironment();
          if (environment.getProperty("server.address", "").isBlank()) {
            environment
                .getPropertySources()
                .addFirst(
                    new MapPropertySource(
                        "adkLoopbackAddress", ImmutableMap.of("server.address", "127.0.0.1")));
            log.info(
                "server.address is not set; listening on 127.0.0.1 only. Set server.address to"
                    + " accept connections from other machines.");
          }
        });
    return app;
  }
}
