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

package com.google.adk.models;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Discovers and registers all {@link ModelProvider} implementations on the classpath using Java's
 * {@link ServiceLoader} mechanism.
 *
 * <p>Without this class, a model name such as {@code "groq/<model-id>"} does not resolve unless
 * application code calls {@link LlmRegistry#registerLlm} for the matching pattern before the agent
 * first runs. Calling {@link #registerAll()} once at startup replaces all such manual registration:
 * any provider JAR on the classpath that declares an implementation in {@code
 * META-INF/services/com.google.adk.models.ModelProvider} is picked up automatically.
 *
 * <pre>{@code
 * ModelProviderRegistry.registerAll();
 *
 * LlmAgent agent =
 *     LlmAgent.builder()
 *         .name("assistant")
 *         .model("groq/some-model")
 *         .build();
 * }</pre>
 */
public final class ModelProviderRegistry {

  private static final Logger logger = LoggerFactory.getLogger(ModelProviderRegistry.class);

  /**
   * Upper bound on discovery steps. A class loader whose resource lookup keeps failing makes {@link
   * ServiceLoader} report the same error on every step instead of running out of entries.
   */
  private static final int MAX_DISCOVERY_STEPS = 100;

  /** Prefixes whose model names would also match a pattern {@link LlmRegistry} registers itself. */
  private static final String BUILT_IN_PREFIXES = "apigee|gemini-.*|gemma-.*";

  private static final String DUPLICATE_PREFIX =
      "ModelProvider prefix '%s' is declared by both %s and %s";

  private ModelProviderRegistry() {}

  /**
   * Loads all {@link ModelProvider} implementations via {@link ServiceLoader} and registers each
   * one with {@link LlmRegistry}.
   *
   * <p>Providers are looked up through the thread context class loader. To use another one, call
   * {@link #registerAll(ClassLoader)}.
   *
   * @return an immutable list of registered providers (useful for logging and diagnostics)
   */
  public static ImmutableList<ModelProvider> registerAll() {
    return registerAll(Thread.currentThread().getContextClassLoader());
  }

  /**
   * Same as {@link #registerAll()} but discovers providers through the given {@link ClassLoader}.
   *
   * <p>A services entry whose class is not found, or a provider whose constructor throws, is logged
   * at {@code WARN} and skipped without preventing the remaining providers from registering. Errors
   * linking a provider class, such as {@link NoClassDefFoundError}, are not caught. Discovery gives
   * up after 100 steps, so a class loader that keeps failing cannot loop forever.
   *
   * @throws IllegalStateException if a provider's {@link ModelProvider#prefix()} is invalid or
   *     clashes with a built-in model, two providers have the same prefix, or discovery gives up;
   *     no provider is registered in that case
   */
  public static ImmutableList<ModelProvider> registerAll(ClassLoader classLoader) {
    ImmutableList<ModelProvider> providers = discover(classLoader);
    register(providers);
    return providers;
  }

  @VisibleForTesting
  static void register(ImmutableList<ModelProvider> providers) {
    indexByPrefix(providers).forEach(ModelProviderRegistry::registerProvider);
  }

  /** Checks every provider's prefix before any is registered, rejecting duplicates. */
  private static ImmutableMap<String, ModelProvider> indexByPrefix(
      ImmutableList<ModelProvider> providers) {
    Map<String, ModelProvider> byPrefix = new LinkedHashMap<>();
    for (ModelProvider provider : providers) {
      String prefix = validPrefix(provider);
      ModelProvider previous = byPrefix.putIfAbsent(prefix, provider);
      if (previous != null) {
        throw new IllegalStateException(
            DUPLICATE_PREFIX.formatted(
                prefix, previous.getClass().getName(), provider.getClass().getName()));
      }
    }
    return ImmutableMap.copyOf(byPrefix);
  }

  private static String validPrefix(ModelProvider provider) {
    String prefix = provider.prefix();
    checkState(
        Strings.nullToEmpty(prefix).matches("[a-zA-Z0-9_-]+"),
        "Prefix '%s' of %s must be one or more ASCII letters, digits, '-' or '_'",
        prefix,
        provider.getClass().getName());
    checkState(
        !prefix.matches(BUILT_IN_PREFIXES),
        "Prefix '%s' of %s clashes with the models built into ADK",
        prefix,
        provider.getClass().getName());
    return prefix;
  }

  private static ImmutableList<ModelProvider> discover(ClassLoader classLoader) {
    Iterator<ModelProvider> iterator =
        ServiceLoader.load(ModelProvider.class, classLoader).iterator();
    ImmutableList.Builder<ModelProvider> providers = ImmutableList.builder();
    for (int step = 0; iterator.hasNext(); step++) {
      checkState(
          step < MAX_DISCOVERY_STEPS,
          "Gave up looking for model providers after %s steps",
          MAX_DISCOVERY_STEPS);
      tryNext(iterator).ifPresent(providers::add);
    }
    return providers.build();
  }

  private static void registerProvider(String prefix, ModelProvider provider) {
    String pattern = prefix + "/.*";
    String className = provider.getClass().getName();
    LlmRegistry.registerLlm(pattern, modelName -> createLlm(provider, prefix, modelName));
    logger.info("Registered model provider '{}' for pattern '{}'", className, pattern);
  }

  /** Strips the prefix and its slash, which {@link LlmRegistry} has already matched. */
  private static BaseLlm createLlm(ModelProvider provider, String prefix, String modelName) {
    String bareModelName = modelName.substring(prefix.length() + 1);
    checkArgument(!bareModelName.isBlank(), "No model name after the prefix in '%s'", modelName);
    return checkNotNull(
        provider.createFromBareModelName(bareModelName),
        "%s returned null for model '%s'",
        provider.getClass().getName(),
        bareModelName);
  }

  /**
   * Loads and instantiates the next {@link ModelProvider}. A broken entry surfaces as a {@link
   * ServiceConfigurationError} from {@code next()}, after which {@link ServiceLoader} continues
   * with the next entry on a best-effort basis.
   *
   * @return the provider instance, or empty if the entry could not be loaded or instantiated
   */
  private static Optional<ModelProvider> tryNext(Iterator<ModelProvider> iterator) {
    try {
      return Optional.of(iterator.next());
    } catch (ServiceConfigurationError e) {
      logger.warn("Skipping ModelProvider: {}", e.getMessage(), e);
      return Optional.empty();
    }
  }
}
