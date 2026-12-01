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

package com.google.adk.skills;

import static com.google.adk.skills.SkillSourceException.RESOURCE_NOT_FOUND;
import static com.google.adk.skills.SkillSourceException.SKILL_LOAD_ERROR;
import static com.google.adk.skills.SkillSourceException.SKILL_NOT_FOUND;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.base.Ascii;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.ByteSource;
import com.google.common.reflect.ClassPath;
import com.google.common.reflect.ClassPath.ResourceInfo;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/** Loads skills from file-based classpaths and {@code jar:} roots exposed by URL class loaders. */
public final class ClassPathSkillSource extends AbstractSkillSource<ResourceInfo> {

  private static final Splitter PATH_SPLITTER = Splitter.on('/');

  private final ResourceSource<ResourceInfo> legacySource;
  private final Single<SkillSource> delegate;

  /**
   * Creates a new {@link ClassPathSkillSource} that loads skills from the given base resource path
   * using the current thread's context class loader.
   *
   * @param baseResourcePath the base classpath path to scan for skills (e.g., "skills/")
   */
  public ClassPathSkillSource(String baseResourcePath) {
    this(
        baseResourcePath,
        Objects.requireNonNullElse(
            Thread.currentThread().getContextClassLoader(),
            ClassPathSkillSource.class.getClassLoader()));
  }

  /**
   * Creates a new {@link ClassPathSkillSource} that loads skills from the given base resource path
   * using the specified {@link ClassLoader}.
   *
   * @param baseResourcePath the base classpath path to scan for skills
   * @param classLoader the class loader to use for scanning resources
   */
  public ClassPathSkillSource(String baseResourcePath, ClassLoader classLoader) {
    String normalizedPath = normalizePath(baseResourcePath);
    Single<ImmutableList<ResourceInfo>> nativeResources =
        Single.fromCallable(() -> scanNativeResources(normalizedPath, classLoader)).cache();
    this.legacySource =
        new ResourceSource<>(
            normalizedPath,
            nativeResources,
            ResourceInfo::getResourceName,
            info -> info.asByteSource().openStream());
    this.delegate = Single.fromCallable(() -> selectSource(normalizedPath, classLoader)).cache();
  }

  @Override
  public Single<ImmutableMap<String, Frontmatter>> listFrontmatters() {
    return delegate.flatMap(SkillSource::listFrontmatters);
  }

  @Override
  public Single<Frontmatter> loadFrontmatter(String skillName) {
    return delegate.flatMap(source -> source.loadFrontmatter(skillName));
  }

  @Override
  public Single<String> loadInstructions(String skillName) {
    return delegate.flatMap(source -> source.loadInstructions(skillName));
  }

  @Override
  public Single<ByteSource> loadResource(String skillName, String resourcePath) {
    return delegate.flatMap(source -> source.loadResource(skillName, resourcePath));
  }

  @Override
  public Single<ImmutableList<String>> listResources(String skillName, String resourceDirectory) {
    return delegate.flatMap(source -> source.listResources(skillName, resourceDirectory));
  }

  // These protected overrides preserve 2.x compatibility and only see Guava file: resources,
  // not jar: roots.
  @Override
  protected Flowable<SkillMdPath<ResourceInfo>> listSkills() {
    return legacySource.listSkills();
  }

  @Override
  protected Single<ResourceInfo> findSkillMdPath(String skillName) {
    return legacySource.findSkillMdPath(skillName);
  }

  @Override
  protected Single<ResourceInfo> findResourcePath(String skillName, String resourcePath) {
    return legacySource.findResourcePath(skillName, resourcePath);
  }

  @Override
  protected ReadableByteChannel openChannel(ResourceInfo path) throws IOException {
    return legacySource.openChannel(path);
  }

  private static String normalizePath(String path) {
    if (path.isEmpty()) {
      return "";
    }
    if (path.endsWith("/")) {
      return path;
    }
    return path + "/";
  }

  private static ImmutableList<ResourceInfo> scanNativeResources(
      String baseResourcePath, ClassLoader classLoader) throws SkillSourceException {
    try {
      return ClassPath.from(classLoader).getResources().stream()
          .filter(info -> info.getResourceName().startsWith(baseResourcePath))
          .collect(toImmutableList());
    } catch (IOException e) {
      throw new SkillSourceException(
          "Failed to scan classpath under " + baseResourcePath, SKILL_LOAD_ERROR, e);
    }
  }

  private SkillSource selectSource(String baseResourcePath, ClassLoader classLoader) {
    if (!hasJarRoot(classLoader)) {
      return legacySource;
    }

    ImmutableListMultimap.Builder<ClassLoader, URL> urls = ImmutableListMultimap.builder();
    ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
    for (ClassLoader loader = classLoader; loader != null; loader = loader.getParent()) {
      if (loader instanceof URLClassLoader urlLoader) {
        urls.putAll(loader, urlLoader.getURLs());
      } else if (loader.equals(systemLoader)) {
        // Since Java 9 the system loader need not be a URLClassLoader.
        for (String path :
            Splitter.on(File.pathSeparatorChar).split(System.getProperty("java.class.path", ""))) {
          try {
            urls.put(loader, new File(path).toURI().toURL());
          } catch (IOException | RuntimeException ignored) {
            // Ignore unusable system classpath entries.
          }
        }
      }
    }
    ImmutableListMultimap<ClassLoader, URL> roots = urls.build();

    MixedClassPath scanner = new MixedClassPath(baseResourcePath);
    return new ResourceSource<>(
        baseResourcePath,
        Single.just(scanner.scan(roots)),
        ResourceHandle::name,
        ResourceHandle::openStream);
  }

  private static boolean hasJarRoot(ClassLoader classLoader) {
    for (ClassLoader loader = classLoader; loader != null; loader = loader.getParent()) {
      if (loader instanceof URLClassLoader urlLoader) {
        for (URL url : urlLoader.getURLs()) {
          if (url.getProtocol().equals("jar")) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /** Scans mixed roots once, retaining the discovering loader for lazy reads. */
  private static final class MixedClassPath {
    private final String baseResourcePath;
    private final Set<File> visitedFiles = new HashSet<>();
    private final Set<JarRoot> scannedRoots = new HashSet<>();

    MixedClassPath(String baseResourcePath) {
      this.baseResourcePath = baseResourcePath;
    }

    ImmutableList<ResourceHandle> scan(ImmutableListMultimap<ClassLoader, URL> roots) {
      // Reserve explicit paths before following manifests so a dependency that is also
      // on a child's classpath keeps its explicit owner, as it does in Guava.
      for (URL url : roots.values()) {
        if (url.getProtocol().equals("file")) {
          visitedFiles.add(fileFromUrl(url));
        }
      }
      Set<File> scannedFiles = new HashSet<>();
      ImmutableList.Builder<ResourceHandle> resources = ImmutableList.builder();
      for (ClassLoader loader : roots.keySet().asList().reverse()) {
        // Same-loader overrides resolve in classpath order. Keep distinct loaders' copies
        // so duplicate skill declarations still conflict.
        Set<String> names = new LinkedHashSet<>();
        for (URL url : roots.get(loader)) {
          if (url.getProtocol().equals("file")) {
            File file = fileFromUrl(url);
            if (scannedFiles.add(file)) {
              scanFile(file, names);
            }
          } else if (url.getProtocol().equals("jar")) {
            scanJarUrl(url, names);
          }
        }
        for (String name : names) {
          resources.add(new ResourceHandle(name, loader));
        }
      }
      return resources.build();
    }

    private void scanJarUrl(URL url, Set<String> names) {
      try {
        // URLClassLoader cannot read entries under a slashless JAR subdirectory.
        if (!url.getFile().endsWith("/") || hasNetworkInnerProtocol(url)) {
          return;
        }
        URL rootUrl = normalizeJarRootUrl(url);
        if (!(rootUrl.openConnection() instanceof JarURLConnection connection)) {
          return;
        }
        URL jarFileUrl = connection.getJarFileURL();
        if (isNetworkProtocol(jarFileUrl.getProtocol())) {
          return;
        }
        String root = Objects.requireNonNullElse(connection.getEntryName(), "");
        JarRoot key = new JarRoot(jarFileIdentity(jarFileUrl), root);
        if (scannedRoots.contains(key)) {
          return;
        }
        connection = archiveRootConnection(rootUrl, connection, root);
        connection.setUseCaches(false);
        try (JarFile jar = connection.getJarFile()) {
          scanArchive(jar, key, names);
        }
      } catch (IOException | RuntimeException ignored) {
        // A malformed escape or a failing URL handler must not hide other roots.
      }
    }

    private void scanFile(File file, Set<String> names) {
      try {
        File canonical = file.getCanonicalFile();
        if (file.isDirectory()) {
          Set<File> ancestors = new HashSet<>();
          ancestors.add(canonical);
          addDirectoryResources(file, "", baseResourcePath, ancestors, names);
          return;
        }
        try (JarFile jar = new JarFile(file)) {
          scanArchive(jar, new JarRoot(canonical.getPath(), ""), names);
          // Symlink aliases can resolve relative dependencies to different directories.
          scanManifest(file, jar.getManifest(), names);
        }
      } catch (IOException | RuntimeException ignored) {
        // Missing, unreadable, and non-JAR entries must not hide other roots.
      }
    }

    private void scanManifest(File file, Manifest manifest, Set<String> names) {
      String classPath =
          manifest == null ? null : manifest.getMainAttributes().getValue("Class-Path");
      if (classPath == null) {
        return;
      }
      for (String entry : Splitter.on(' ').omitEmptyStrings().split(classPath)) {
        try {
          URL dependency = file.toURI().resolve(entry).toURL();
          if (dependency.getProtocol().equals("file")) {
            File dependencyFile = fileFromUrl(dependency);
            if (visitedFiles.add(dependencyFile.getCanonicalFile())) {
              scanFile(dependencyFile, names);
            }
          }
        } catch (IOException | RuntimeException ignored) {
          // A malformed manifest entry must not hide the remaining dependencies.
        }
      }
    }

    private void scanArchive(JarFile jar, JarRoot key, Set<String> names) {
      if (scannedRoots.contains(key)) {
        return;
      }
      String prefix = key.root() + baseResourcePath;
      Enumeration<JarEntry> entries = jar.entries();
      while (entries.hasMoreElements()) {
        JarEntry entry = entries.nextElement();
        if (!entry.isDirectory()
            && entry.getName().startsWith(prefix)
            && !entry.getName().equals(JarFile.MANIFEST_NAME)) {
          names.add(entry.getName().substring(key.root().length()));
        }
      }
      scannedRoots.add(key);
    }
  }

  private static void addDirectoryResources(
      File directory,
      String prefix,
      String baseResourcePath,
      Set<File> ancestors,
      Set<String> names)
      throws IOException {
    File[] files = directory.listFiles();
    if (files == null) {
      return;
    }
    for (File file : files) {
      String name = prefix + file.getName();
      if (file.isDirectory()) {
        File canonical = file.getCanonicalFile();
        // Match Guava: stop cycles in the current path, but retain distinct symlink aliases.
        if (ancestors.add(canonical)) {
          addDirectoryResources(canonical, name + "/", baseResourcePath, ancestors, names);
          ancestors.remove(canonical);
        }
      } else if (!name.equals(JarFile.MANIFEST_NAME) && name.startsWith(baseResourcePath)) {
        names.add(name);
      }
    }
  }

  private static String jarFileIdentity(URL url) {
    if (!url.getProtocol().equals("file")) {
      return withoutFragment(url);
    }
    try {
      return fileFromUrl(url).getCanonicalPath();
    } catch (IOException e) {
      return withoutFragment(url);
    }
  }

  private static File fileFromUrl(URL url) {
    try {
      URI uri = url.toURI();
      return new File(new URI(uri.getScheme(), uri.getAuthority(), uri.getPath(), null, null));
    } catch (RuntimeException | URISyntaxException e) {
      // A custom handler can fail while rendering a file URL. Use its local path directly.
      return new File(url.getPath());
    }
  }

  private static String withoutFragment(URL url) {
    String value = url.toExternalForm();
    int fragment = value.indexOf('#');
    return fragment < 0 ? value : value.substring(0, fragment);
  }

  private static boolean hasNetworkInnerProtocol(URL url) {
    String spec = url.getFile();
    while (true) {
      int separator = spec.indexOf(':');
      if (separator <= 0) {
        return false;
      }
      String protocol = spec.substring(0, separator);
      if (isNetworkProtocol(protocol)) {
        return true;
      }
      if (!protocol.equalsIgnoreCase("jar")) {
        return false;
      }
      spec = spec.substring(separator + 1);
    }
  }

  private static boolean isNetworkProtocol(String protocol) {
    return protocol.equalsIgnoreCase("http")
        || protocol.equalsIgnoreCase("https")
        || protocol.equalsIgnoreCase("ftp");
  }

  @SuppressWarnings("deprecation") // Java 17 needs the context URL to retain its custom handler.
  private static URL normalizeJarRootUrl(URL url) throws IOException {
    String file = url.getFile();
    int separator = file.lastIndexOf("!/");
    if (separator < 0) {
      return url;
    }
    List<String> parts = PATH_SPLITTER.splitToList(file.substring(separator + 2));
    if (!parts.contains(".") && !parts.contains("..")) {
      return url;
    }
    String fragment = url.getRef() == null ? "" : "#" + url.getRef();
    // Resolve through the original handler, before decoding escaped entry names such as %2e.
    return new URL(url, "." + fragment);
  }

  @SuppressWarnings("deprecation") // Preserve the original handler on Java 17.
  private static JarURLConnection archiveRootConnection(
      URL url, JarURLConnection connection, String root) throws IOException {
    if (root.isEmpty()) {
      return connection;
    }
    String file = url.getFile();
    int separator = file.lastIndexOf("!/");
    if (separator < 0) {
      throw new IOException("Malformed JAR URL without !/: " + url);
    }
    String fragment = url.getRef() == null ? "" : "#" + url.getRef();
    URL archiveRoot = new URL(url, "jar:" + file.substring(0, separator + 2) + fragment);
    if (!(archiveRoot.openConnection() instanceof JarURLConnection archiveConnection)) {
      throw new IOException("JAR URL did not provide a JarURLConnection: " + archiveRoot);
    }
    return archiveConnection;
  }

  private record JarRoot(String archiveIdentity, String root) {}

  private record ResourceHandle(String name, ClassLoader loader) {
    InputStream openStream() throws IOException {
      InputStream stream = loader.getResourceAsStream(name);
      if (stream == null) {
        throw new IOException("Classpath resource not found: " + name);
      }
      return stream;
    }
  }

  @FunctionalInterface
  private interface ResourceOpener<P> {
    InputStream open(P path) throws IOException;
  }

  /** Shares lookup and parsing behavior between Guava and mixed classpaths. */
  private static final class ResourceSource<P> extends AbstractSkillSource<P> {
    private final String baseResourcePath;
    private final Single<ImmutableList<P>> allResourcesSingle;
    private final Single<ImmutableMap<String, P>> skillMdsSingle;
    private final Function<P, String> resourceName;
    private final ResourceOpener<P> content;

    ResourceSource(
        String baseResourcePath,
        Single<ImmutableList<P>> resources,
        Function<P, String> resourceName,
        ResourceOpener<P> content) {
      this.baseResourcePath = baseResourcePath;
      this.allResourcesSingle = resources;
      this.resourceName = resourceName;
      this.content = content;
      this.skillMdsSingle = resources.map(this::extractSkillMds).cache();
    }

    private ImmutableMap<String, P> extractSkillMds(ImmutableList<P> resources)
        throws SkillSourceException {
      Map<String, P> skillMdMap = new HashMap<>();
      for (P info : resources) {
        String relPath = resourceName.apply(info).substring(baseResourcePath.length());
        List<String> parts = PATH_SPLITTER.splitToList(relPath);
        // Check if the path format matches exactly {skillName}/SKILL.md (or skill.md
        // case-insensitively).
        if (parts.size() == 2 && Ascii.equalsIgnoreCase(parts.get(1), "SKILL.md")) {
          String skillName = parts.get(0);
          String logicalName = skillName.replace('_', '-');
          if (skillMdMap.containsKey(logicalName)) {
            P existing = skillMdMap.get(logicalName);
            throw new SkillSourceException(
                "Conflicting SKILL.md files found for skill '"
                    + logicalName
                    + "': "
                    + resourceName.apply(existing)
                    + " and "
                    + resourceName.apply(info),
                SKILL_LOAD_ERROR);
          }
          skillMdMap.put(logicalName, info);
        }
      }
      return ImmutableMap.copyOf(skillMdMap);
    }

    @Override
    public Single<ImmutableList<String>> listResources(String skillName, String resourceDirectory) {
      String logicalSkillName = skillName.replace('_', '-');
      String prefix =
          resourceDirectory.isEmpty()
              ? ""
              : (resourceDirectory.endsWith("/") ? resourceDirectory : resourceDirectory + "/");

      // Support both standard ADK hyphenated directories and legacy underscore directories.
      String hyphenatedDir = logicalSkillName;
      String underscoredDir = logicalSkillName.replace('-', '_');

      return findSkillMdPath(skillName)
          .flatMap(
              ignored ->
                  allResourcesSingle.map(
                      resources ->
                          resources.stream()
                              .map(
                                  info ->
                                      resourceName.apply(info).substring(baseResourcePath.length()))
                              .filter(
                                  relPath ->
                                      relPath.startsWith(hyphenatedDir + "/" + prefix)
                                          || relPath.startsWith(underscoredDir + "/" + prefix))
                              .map(
                                  relPath -> {
                                    if (relPath.startsWith(hyphenatedDir + "/")) {
                                      return relPath.substring(hyphenatedDir.length() + 1);
                                    } else {
                                      return relPath.substring(underscoredDir.length() + 1);
                                    }
                                  })
                              .filter(path -> !Ascii.equalsIgnoreCase(path, "SKILL.md"))
                              .distinct()
                              .collect(toImmutableList())))
          .flatMap(
              list ->
                  (!resourceDirectory.isEmpty() && list.isEmpty())
                      ? Single.error(
                          new SkillSourceException(
                              "Resource directory '"
                                  + resourceDirectory
                                  + "' not found for skill '"
                                  + logicalSkillName
                                  + "'",
                              RESOURCE_NOT_FOUND))
                      : Single.just(list));
    }

    @Override
    protected Flowable<SkillMdPath<P>> listSkills() {
      return skillMdsSingle
          .flattenAsFlowable(ImmutableMap::entrySet)
          .map(entry -> new SkillMdPath<>(entry.getKey(), entry.getValue()));
    }

    @Override
    protected Single<P> findSkillMdPath(String skillName) {
      String logicalSkillName = skillName.replace('_', '-');
      return skillMdsSingle
          .mapOptional(map -> Optional.ofNullable(map.get(logicalSkillName)))
          .switchIfEmpty(
              Single.error(
                  new SkillSourceException(
                      "SKILL.md not found for skill: " + logicalSkillName, SKILL_NOT_FOUND)));
    }

    @Override
    protected Single<P> findResourcePath(String skillName, String resourcePath) {
      String logicalSkillName = skillName.replace('_', '-');
      // Support both standard ADK hyphenated directories and legacy underscore directories.
      String hyphenatedDir = logicalSkillName;
      String underscoredDir = logicalSkillName.replace('-', '_');

      String hyphenatedPath = baseResourcePath + hyphenatedDir + "/" + resourcePath;
      String underscoredPath = baseResourcePath + underscoredDir + "/" + resourcePath;

      return allResourcesSingle
          .mapOptional(
              resources ->
                  resources.stream()
                      .filter(
                          info ->
                              resourceName.apply(info).equals(hyphenatedPath)
                                  || resourceName.apply(info).equals(underscoredPath))
                      .findFirst())
          .switchIfEmpty(
              Single.error(
                  new SkillSourceException(
                      "Resource not found: " + resourcePath + " for skill: " + logicalSkillName,
                      RESOURCE_NOT_FOUND)));
    }

    @Override
    protected ReadableByteChannel openChannel(P path) throws IOException {
      return Channels.newChannel(content.open(path));
    }
  }
}
