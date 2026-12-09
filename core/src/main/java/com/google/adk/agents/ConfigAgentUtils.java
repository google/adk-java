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

package com.google.adk.agents;

import static com.google.common.base.Strings.nullToEmpty;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.adk.utils.ComponentRegistry;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Utility class for loading agent configurations from YAML files.
 *
 * <p>TODO: Config agent features are not yet ready for public use.
 */
public final class ConfigAgentUtils {

  private static final Logger logger = LoggerFactory.getLogger(ConfigAgentUtils.class);

  private static final ImmutableMap<Class<? extends BaseAgent>, Class<? extends BaseAgentConfig>>
      AGENT_TO_CONFIG_CLASS =
          ImmutableMap.of(
              LlmAgent.class, LlmAgentConfig.class,
              SequentialAgent.class, SequentialAgentConfig.class,
              ParallelAgent.class, ParallelAgentConfig.class,
              LoopAgent.class, LoopAgentConfig.class);

  private static final int MAX_SYMLINK_DEPTH = 40;

  private ConfigAgentUtils() {}

  /**
   * Configures the common properties of an agent builder from the configuration.
   *
   * @param builder The agent builder.
   * @param config The agent configuration.
   * @param configAbsPath The path to the parent config file, which may be null only when no
   *     subagent uses {@code config_path}.
   * @throws ConfigurationException if the configuration is invalid, including absolute or
   *     out-of-directory {@code config_path} values.
   */
  public static void resolveAndSetCommonAgentFields(
      BaseAgent.Builder<?> builder, BaseAgentConfig config, @Nullable String configAbsPath)
      throws ConfigurationException {
    if (config.name() == null || config.name().trim().isEmpty()) {
      throw new ConfigurationException("Agent name is required");
    }
    builder.name(config.name());
    builder.description(nullToEmpty(config.description()));

    if (config.subAgents() != null && !config.subAgents().isEmpty()) {
      builder.subAgents(resolveSubAgents(config.subAgents(), configAbsPath));
    }

    setBaseAgentCallbacks(config, builder::beforeAgentCallback, builder::afterAgentCallback);
  }

  /**
   * Resolves and sets callbacks from configuration.
   *
   * @param refs The list of callback references from config.
   * @param callbackBaseClass The base class of the callback.
   * @param callbackTypeName The name of the callback type for error messages.
   * @param builderSetter The setter method on the builder to apply the resolved callbacks.
   * @param <T> The type of the callback.
   * @throws ConfigurationException if a callback cannot be resolved.
   */
  public static <T> void resolveAndSetCallback(
      @Nullable List<BaseAgentConfig.CallbackRef> refs,
      Class<T> callbackBaseClass,
      String callbackTypeName,
      Consumer<ImmutableList<T>> builderSetter)
      throws ConfigurationException {
    if (refs != null) {
      ImmutableList.Builder<T> list = ImmutableList.builder();
      for (BaseAgentConfig.CallbackRef ref : refs) {
        list.add(
            ComponentRegistry.getInstance()
                .get(ref.name(), callbackBaseClass)
                .orElseThrow(
                    () ->
                        new ConfigurationException(
                            "Invalid " + callbackTypeName + ": " + ref.name())));
      }
      builderSetter.accept(list.build());
    }
  }

  /**
   * Sets the common agent callbacks (before/after agent) from the config to the builder setters.
   *
   * @param config The agent configuration.
   * @param beforeSetter The setter for before-agent callbacks.
   * @param afterSetter The setter for after-agent callbacks.
   * @throws ConfigurationException if a callback cannot be resolved.
   */
  public static void setBaseAgentCallbacks(
      BaseAgentConfig config,
      Consumer<ImmutableList<Callbacks.BeforeAgentCallbackBase>> beforeSetter,
      Consumer<ImmutableList<Callbacks.AfterAgentCallbackBase>> afterSetter)
      throws ConfigurationException {
    resolveAndSetCallback(
        config.beforeAgentCallbacks(),
        Callbacks.BeforeAgentCallbackBase.class,
        "before_agent_callback",
        beforeSetter);
    resolveAndSetCallback(
        config.afterAgentCallbacks(),
        Callbacks.AfterAgentCallbackBase.class,
        "after_agent_callback",
        afterSetter);
  }

  /**
   * Load agent from a YAML config file path.
   *
   * @param configPath the path to a YAML config file
   * @return the created agent instance as a {@link BaseAgent}
   * @throws ConfigurationException if loading fails
   */
  public static BaseAgent fromConfig(String configPath) throws ConfigurationException {
    File configFile = new File(configPath);
    if (!configFile.exists()) {
      logger.error("Config file not found: {}", configPath);
      throw new ConfigurationException("Config file not found: " + configPath);
    }

    String absolutePath = configFile.getAbsolutePath();

    try {
      // Load the base config to determine the agent class
      BaseAgentConfig baseConfig = loadConfigAsType(absolutePath, BaseAgentConfig.class);
      Class<? extends BaseAgent> agentClass =
          ComponentRegistry.resolveAgentClass(baseConfig.agentClass());

      // Load the config file with the specific config class
      Class<? extends BaseAgentConfig> configClass = getConfigClassForAgent(agentClass);
      BaseAgentConfig config = loadConfigAsType(absolutePath, configClass);
      logger.info("agentClass value = '{}'", config.agentClass());
      logger.info("configClass value = '{}'", configClass.getName());

      // Use reflection to call the fromConfig method with the correct types
      java.lang.reflect.Method fromConfigMethod =
          agentClass.getDeclaredMethod("fromConfig", configClass, String.class);
      return (BaseAgent) fromConfigMethod.invoke(null, config, absolutePath);

    } catch (ConfigurationException e) {
      throw e;
    } catch (Exception e) {
      throw new ConfigurationException("Failed to create agent from config: " + configPath, e);
    }
  }

  /**
   * Resolves subagent configurations into actual BaseAgent instances. This method is used by
   * concrete agent implementations to resolve their subagents.
   *
   * @param subAgentConfigs The list of subagent configurations.
   * @param configAbsPath The path to the parent config file, which may be null only when no
   *     subagent uses {@code config_path}.
   * @return A list of resolved BaseAgent instances.
   * @throws ConfigurationException if any subagent fails to resolve, including absolute or
   *     out-of-directory {@code config_path} values.
   */
  public static ImmutableList<BaseAgent> resolveSubAgents(
      @Nullable List<BaseAgentConfig.AgentRefConfig> subAgentConfigs,
      @Nullable String configAbsPath)
      throws ConfigurationException {

    if (subAgentConfigs == null || subAgentConfigs.isEmpty()) {
      return ImmutableList.of();
    }

    List<BaseAgent> resolvedSubAgents = new ArrayList<>();
    for (BaseAgentConfig.AgentRefConfig subAgentConfig : subAgentConfigs) {
      try {
        BaseAgent subAgent = resolveSubAgent(subAgentConfig, configAbsPath);
        resolvedSubAgents.add(subAgent);
        logger.debug("Successfully resolved subagent: {}", subAgent.name());
      } catch (Exception e) {
        String errorMsg = "Failed to resolve subagent";
        logger.error(errorMsg, e);
        throw new ConfigurationException(errorMsg, e);
      }
    }

    return ImmutableList.copyOf(resolvedSubAgents);
  }

  /**
   * Resolves a single subagent configuration into a BaseAgent instance.
   *
   * @param subAgentConfig The subagent configuration.
   * @param configAbsPath The path to the parent config file, if available.
   * @return The resolved BaseAgent instance.
   * @throws ConfigurationException if the subagent cannot be resolved.
   */
  private static BaseAgent resolveSubAgent(
      BaseAgentConfig.AgentRefConfig subAgentConfig, @Nullable String configAbsPath)
      throws ConfigurationException {

    if (subAgentConfig.configPath() != null && !subAgentConfig.configPath().trim().isEmpty()) {
      return resolveSubAgentFromConfigPath(subAgentConfig, configAbsPath);
    }

    // Check for programmatic references (only 'code' is supported)
    if (subAgentConfig.code() != null && !subAgentConfig.code().trim().isEmpty()) {
      String registryKey = subAgentConfig.code().trim();
      return ComponentRegistry.resolveAgentInstance(registryKey)
          .orElseThrow(
              () ->
                  new ConfigurationException(
                      "Failed to resolve subagent from registry with code key: " + registryKey));
    }

    throw new ConfigurationException(
        "Subagent configuration must specify either 'configPath' or 'code'.");
  }

  /** Resolves a subagent from a configuration file path. */
  private static BaseAgent resolveSubAgentFromConfigPath(
      BaseAgentConfig.AgentRefConfig subAgentConfig, @Nullable String configAbsPath)
      throws ConfigurationException {
    Path configDir = parseParentConfigDir(configAbsPath);
    String configPath = subAgentConfig.configPath().trim();
    Path rawConfigPath = parseRelativeConfigPath(configPath);
    Path realBaseDir = resolveRealBaseDir(configDir, rawConfigPath, configPath);
    Path realConfigPath = resolveContainedRealConfigPath(realBaseDir, rawConfigPath, configPath);
    return fromConfig(realConfigPath.toString());
  }

  private static Path parseParentConfigDir(@Nullable String configAbsPath)
      throws ConfigurationException {
    if (configAbsPath == null || configAbsPath.isBlank()) {
      throw new ConfigurationException(
          "Cannot resolve config_path without a valid parent config directory");
    }
    Path configDir;
    try {
      configDir = Path.of(configAbsPath).getParent();
    } catch (InvalidPathException e) {
      throw new ConfigurationException("Invalid parent config path", e);
    }
    if (configDir == null) {
      throw new ConfigurationException(
          "Cannot resolve config_path without a valid parent config directory");
    }
    return configDir;
  }

  private static Path parseRelativeConfigPath(String configPath) throws ConfigurationException {
    Path rawConfigPath;
    try {
      rawConfigPath = Path.of(configPath);
    } catch (InvalidPathException e) {
      throw new ConfigurationException("Invalid config_path: " + configPath, e);
    }
    if (rawConfigPath.isAbsolute() || rawConfigPath.getRoot() != null) {
      throw new ConfigurationException(
          "Absolute paths are not allowed in config_path: " + configPath);
    }
    return rawConfigPath;
  }

  private static Path resolveRealBaseDir(Path configDir, Path rawConfigPath, String configPath)
      throws ConfigurationException {
    try {
      return configDir.toRealPath();
    } catch (NoSuchFileException e) {
      Path baseDir = configDir.toAbsolutePath().normalize();
      Path normalizedTarget = configDir.resolve(rawConfigPath).toAbsolutePath().normalize();
      if (!normalizedTarget.startsWith(baseDir)) {
        throw pathTraversalException(configPath);
      }
      throw new ConfigurationException("Config file not found for config_path: " + configPath, e);
    } catch (IOException e) {
      throw new ConfigurationException("Failed to resolve config_path: " + configPath, e);
    }
  }

  private static Path resolveContainedRealConfigPath(
      Path realBaseDir, Path rawConfigPath, String configPath) throws ConfigurationException {
    Path subAgentConfigPath = realBaseDir.resolve(rawConfigPath);
    Path realConfigPath;
    try {
      realConfigPath = subAgentConfigPath.toRealPath();
    } catch (FileSystemLoopException e) {
      throw new ConfigurationException("Failed to resolve config_path: " + configPath, e);
    } catch (IOException e) {
      // Resolve through symlinks on failure too so errors do not reveal outside paths.
      Path canonicalPath;
      try {
        canonicalPath = resolveCanonicalPathForMissingTarget(subAgentConfigPath, configPath);
      } catch (IOException resolveError) {
        throw new ConfigurationException(
            "Failed to resolve config_path: " + configPath, resolveError);
      }
      if (!canonicalPath.startsWith(realBaseDir)) {
        throw pathTraversalException(configPath);
      }
      if (e instanceof NoSuchFileException) {
        throw new ConfigurationException("Config file not found for config_path: " + configPath, e);
      }
      throw new ConfigurationException("Failed to resolve config_path: " + configPath, e);
    }
    if (!realConfigPath.startsWith(realBaseDir)) {
      throw pathTraversalException(configPath);
    }
    return realConfigPath;
  }

  private static Path resolveCanonicalPathForMissingTarget(Path target, String configPath)
      throws IOException, ConfigurationException {
    Path cur = target.toAbsolutePath();
    for (int depth = 0; depth < MAX_SYMLINK_DEPTH; depth++) {
      Deque<Path> missingSegments = new ArrayDeque<>();
      while (cur != null && !Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
        Path fileName = cur.getFileName();
        if (fileName != null) {
          missingSegments.addFirst(fileName);
        }
        cur = cur.getParent();
      }
      if (cur == null) {
        throw new IOException("No existing ancestor for config_path: " + configPath);
      }
      if (Files.isSymbolicLink(cur)) {
        Path linkTarget = Files.readSymbolicLink(cur);
        Path parent = cur.getParent();
        Path resolved = parent != null ? parent.toRealPath().resolve(linkTarget) : linkTarget;
        for (Path segment : missingSegments) {
          resolved = resolved.resolve(segment);
        }
        cur = resolved.toAbsolutePath();
        continue;
      }
      Path canonical = cur.toRealPath();
      for (Path segment : missingSegments) {
        canonical = canonical.resolve(segment);
      }
      return canonical.normalize();
    }
    throw new ConfigurationException(
        "Failed to resolve config_path (too many levels of symbolic links): " + configPath);
  }

  private static ConfigurationException pathTraversalException(String configPath) {
    return new ConfigurationException(
        "Path traversal detected: config_path resolves outside the agent directory: " + configPath);
  }

  /**
   * Load configuration from a YAML file path as a specific type.
   *
   * @param configPath the absolute path to the config file
   * @param configClass the class to deserialize the config into
   * @return the loaded configuration
   * @throws ConfigurationException if loading fails
   */
  private static <T extends BaseAgentConfig> T loadConfigAsType(
      String configPath, Class<T> configClass) throws ConfigurationException {
    try {
      String yamlContent = Files.readString(Paths.get(configPath), StandardCharsets.UTF_8);

      // Preprocess YAML to convert snake_case to camelCase
      String processedYaml = YamlPreprocessor.preprocessYaml(yamlContent);

      ObjectMapper mapper =
          JsonMapper.builder(new YAMLFactory())
              .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
              .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
              .build();
      return mapper.readValue(processedYaml, configClass);
    } catch (IOException e) {
      throw new ConfigurationException("Failed to load or parse config file: " + configPath, e);
    }
  }

  /**
   * Maps agent classes to their corresponding config classes.
   *
   * @param agentClass the agent class
   * @return the corresponding config class
   */
  private static Class<? extends BaseAgentConfig> getConfigClassForAgent(
      Class<? extends BaseAgent> agentClass) {
    return AGENT_TO_CONFIG_CLASS.getOrDefault(agentClass, BaseAgentConfig.class);
  }

  /** Exception thrown when configuration is invalid. */
  public static class ConfigurationException extends Exception {
    public ConfigurationException(String message) {
      super(message);
    }

    public ConfigurationException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
