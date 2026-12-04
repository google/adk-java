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
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
  private final ResourceSource<ResourceHandle> delegate;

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
            ResourceInfo::asByteSource);
    this.delegate =
        new ResourceSource<>(
            normalizedPath,
            nativeResources
                .map(resources -> supplementJarResources(normalizedPath, classLoader, resources))
                .cache(),
            ResourceHandle::name,
            ResourceHandle::content);
  }

  @Override
  public Single<ImmutableMap<String, Frontmatter>> listFrontmatters() {
    return delegate.listFrontmatters();
  }

  @Override
  public Single<Frontmatter> loadFrontmatter(String skillName) {
    return delegate.loadFrontmatter(skillName);
  }

  @Override
  public Single<String> loadInstructions(String skillName) {
    return delegate.loadInstructions(skillName);
  }

  @Override
  public Single<ByteSource> loadResource(String skillName, String resourcePath) {
    return delegate.loadResource(skillName, resourcePath);
  }

  @Override
  public Single<ImmutableList<String>> listResources(String skillName, String resourceDirectory) {
    return delegate.listResources(skillName, resourceDirectory);
  }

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

  private static ImmutableList<ResourceHandle> supplementJarResources(
      String baseResourcePath,
      ClassLoader classLoader,
      ImmutableList<ResourceInfo> nativeResources) {
    Map<String, Integer> changes =
        scanJarUrls(baseResourcePath, classLoader, !nativeResources.isEmpty());
    ImmutableList.Builder<ResourceHandle> nativeHandles = ImmutableList.builder();
    // Drop redundant later copies first, retaining Guava's parent-first reads.
    for (ResourceInfo info : nativeResources.reverse()) {
      String name = info.getResourceName();
      if (changes.getOrDefault(name, 0) < 0) {
        changes.merge(name, 1, Integer::sum);
        continue;
      }
      // Preserve Guava's resource identity and lazy reads, including duplicate-name conflicts.
      nativeHandles.add(
          new ResourceHandle(
              info.getResourceName(),
              new ByteSource() {
                @Override
                public InputStream openStream() throws IOException {
                  return info.asByteSource().openStream();
                }
              }));
    }
    List<ResourceHandle> resources = new ArrayList<>(nativeHandles.build().reverse());
    for (Map.Entry<String, Integer> change : changes.entrySet()) {
      String name = change.getKey();
      for (int i = 0; i < change.getValue(); i++) {
        // Match the supplied loader's resource lookup order; never retain an enumeration JarFile.
        resources.add(
            new ResourceHandle(
                name,
                new ByteSource() {
                  @Override
                  public InputStream openStream() throws IOException {
                    InputStream stream = classLoader.getResourceAsStream(name);
                    if (stream == null) {
                      throw new IOException("Classpath resource not found: " + name);
                    }
                    return stream;
                  }
                }));
      }
    }
    return ImmutableList.copyOf(resources);
  }

  /** Net changes to native name counts after assigning file and JAR roots to their loaders. */
  private static Map<String, Integer> scanJarUrls(
      String baseResourcePath, ClassLoader classLoader, boolean hasNativeResources) {
    Map<String, Integer> changes = new LinkedHashMap<>();
    // Guava only scans file: classpath entries. Executable JAR classloaders also expose jar:
    // roots, whose URL handlers provide JarURLConnection even for nested archives.
    Set<JarRoot> scannedRoots = new HashSet<>();
    // Without matching native resources, there are no file/JAR duplicates to reconcile.
    FileClassPath fileClassPath =
        hasNativeResources ? null : new FileClassPath(new HashMap<>(), new HashMap<>());
    ImmutableList.Builder<ClassLoader> hierarchy = ImmutableList.builder();
    for (ClassLoader loader = classLoader; loader != null; loader = loader.getParent()) {
      hierarchy.add(loader);
    }
    for (ClassLoader loader : hierarchy.build().reverse()) {
      if (!(loader instanceof URLClassLoader urlLoader)) {
        continue;
      }
      // Same-loader classpath order wins. Cross-loader duplicates stay so they still conflict.
      Map<String, Integer> namesInLoader = null;
      for (URL url : urlLoader.getURLs()) {
        if (!url.getProtocol().equals("jar") || hasNetworkInnerProtocol(url)) {
          continue;
        }
        try {
          URL rootUrl = normalizeJarRootUrl(url);
          if (!(rootUrl.openConnection() instanceof JarURLConnection connection)) {
            continue;
          }
          URL jarFileUrl = connection.getJarFileURL();
          if (isNetworkProtocol(jarFileUrl.getProtocol())) {
            continue;
          }
          String root = Objects.requireNonNullElse(connection.getEntryName(), "");
          if (!root.isEmpty() && !root.endsWith("/")) {
            root += "/";
          }
          String archiveIdentity = jarFileIdentity(jarFileUrl);
          JarRoot jarRoot = new JarRoot(archiveIdentity, root);
          if (scannedRoots.contains(jarRoot)) {
            continue;
          }
          // File aliases owned by this loader or a parent are already covered by Guava.
          // A child's alias must instead retain this JAR root's parent-first ownership.
          // Subdirectory roots remap names, so they remain distinct from file roots.
          if (fileClassPath == null) {
            fileClassPath = fileClassPath(baseResourcePath, classLoader);
          }
          List<FileRoot> nativeRoots =
              root.isEmpty()
                  ? fileClassPath.archiveRoots().getOrDefault(archiveIdentity, ImmutableList.of())
                  : ImmutableList.of();
          if (nativeRoots.stream().anyMatch(fileRoot -> isAncestor(fileRoot.loader(), urlLoader))) {
            continue;
          }
          connection = archiveRootConnection(rootUrl, connection, root);
          connection.setUseCaches(false);
          try (JarFile jar = connection.getJarFile()) {
            if (namesInLoader == null) {
              namesInLoader =
                  fileClassPath.namesByLoader().computeIfAbsent(loader, unused -> new HashMap<>());
            }
            // Claim a child's file aliases only after the parent JAR root opens successfully.
            for (FileRoot nativeRoot : nativeRoots) {
              Map<String, Integer> previousNames =
                  fileClassPath.namesByLoader().get(nativeRoot.loader());
              for (String name : nativeRoot.names()) {
                if (previousNames.merge(name, -1, Integer::sum) == 0) {
                  previousNames.remove(name);
                  changes.merge(name, -1, Integer::sum);
                }
                if (namesInLoader.merge(name, 1, Integer::sum) == 1) {
                  changes.merge(name, 1, Integer::sum);
                }
              }
            }
            scannedRoots.add(jarRoot);
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
              JarEntry entry = entries.nextElement();
              if (!entry.isDirectory() && entry.getName().startsWith(root)) {
                String name = entry.getName().substring(root.length());
                if (name.startsWith(baseResourcePath)
                    && namesInLoader.putIfAbsent(name, 1) == null) {
                  changes.merge(name, 1, Integer::sum);
                }
              }
            }
          }
        } catch (IOException | SecurityException ignored) {
          // Match Guava ClassPath: an unreadable classpath root must not hide valid roots.
        }
      }
    }
    return changes;
  }

  private static boolean isAncestor(ClassLoader ancestor, ClassLoader loader) {
    for (ClassLoader current = loader; current != null; current = current.getParent()) {
      if (current == ancestor) {
        return true;
      }
    }
    return false;
  }

  private static FileClassPath fileClassPath(String baseResourcePath, ClassLoader classLoader) {
    Map<File, ClassLoader> entries = new LinkedHashMap<>();
    ImmutableList.Builder<ClassLoader> hierarchy = ImmutableList.builder();
    for (ClassLoader loader = classLoader; loader != null; loader = loader.getParent()) {
      hierarchy.add(loader);
    }
    for (ClassLoader loader : hierarchy.build().reverse()) {
      if (loader instanceof URLClassLoader urlLoader) {
        for (URL url : urlLoader.getURLs()) {
          if (url.getProtocol().equals("file")) {
            entries.putIfAbsent(fileFromUrl(url), loader);
          }
        }
      } else if (loader.equals(ClassLoader.getSystemClassLoader())) {
        addJavaClassPath(entries, loader);
      }
    }
    // Guava reserves all explicit paths before following manifests, then scans them parent-first.
    // Keep these paths separate from canonical archive identities: aliases can resolve relative
    // manifest entries to different directories.
    Set<File> visited = new HashSet<>(entries.keySet());
    Map<String, List<FileRoot>> roots = new HashMap<>();
    Map<ClassLoader, Map<String, Integer>> namesByLoader = new HashMap<>();
    for (Map.Entry<File, ClassLoader> entry : entries.entrySet()) {
      Map<String, Integer> names =
          namesByLoader.computeIfAbsent(entry.getValue(), unused -> new HashMap<>());
      addFileClassPathRoot(
          baseResourcePath, entry.getKey(), entry.getValue(), visited, roots, names);
    }
    return new FileClassPath(roots, namesByLoader);
  }

  private static void addFileClassPathRoot(
      String baseResourcePath,
      File file,
      ClassLoader loader,
      Set<File> visited,
      Map<String, List<FileRoot>> roots,
      Map<String, Integer> namesInLoader) {
    Set<String> names = new HashSet<>();
    try {
      if (!file.exists()) {
        return;
      }
    } catch (SecurityException ignored) {
      // Guava skips classpath entries whose existence cannot be checked.
      return;
    }
    if (file.isDirectory()) {
      try {
        Set<File> ancestors = new HashSet<>();
        ancestors.add(file.getCanonicalFile());
        addDirectoryResources(file, "", baseResourcePath, ancestors, names);
      } catch (IOException ignored) {
        // An unreadable directory must not hide other roots.
      }
      names.forEach(name -> namesInLoader.merge(name, 1, Integer::sum));
      return;
    }
    try (JarFile jar = new JarFile(file)) {
      roots
          .computeIfAbsent(file.getCanonicalPath(), unused -> new ArrayList<>())
          .add(new FileRoot(loader, names));
      Manifest manifest = jar.getManifest();
      String classPath =
          manifest == null ? null : manifest.getMainAttributes().getValue("Class-Path");
      if (classPath != null) {
        for (String entry : Splitter.on(' ').omitEmptyStrings().split(classPath)) {
          try {
            URL dependency = new URL(file.toURI().toURL(), entry);
            if (dependency.getProtocol().equals("file")) {
              File dependencyFile = fileFromUrl(dependency);
              // Guava checks canonical paths for recursive edges, but resolves from the original.
              if (visited.add(dependencyFile.getCanonicalFile())) {
                addFileClassPathRoot(
                    baseResourcePath, dependencyFile, loader, visited, roots, namesInLoader);
              }
            }
          } catch (IllegalArgumentException | IOException ignored) {
            // A malformed manifest entry must not hide the remaining roots.
          }
        }
      }
      Enumeration<JarEntry> jarEntries = jar.entries();
      while (jarEntries.hasMoreElements()) {
        JarEntry entry = jarEntries.nextElement();
        if (!entry.isDirectory()
            && !entry.getName().equals(JarFile.MANIFEST_NAME)
            && entry.getName().startsWith(baseResourcePath)) {
          names.add(entry.getName());
        }
      }
    } catch (IOException ignored) {
      // Missing, unreadable, and non-JAR entries are also skipped by Guava.
    }
    names.forEach(name -> namesInLoader.merge(name, 1, Integer::sum));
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

  private static void addJavaClassPath(Map<File, ClassLoader> entries, ClassLoader loader) {
    String classPath = System.getProperty("java.class.path");
    if (classPath == null) {
      return;
    }
    for (String entry : Splitter.on(File.pathSeparatorChar).split(classPath)) {
      entries.putIfAbsent(new File(entry).getAbsoluteFile(), loader);
    }
  }

  private record FileRoot(ClassLoader loader, Set<String> names) {}

  // Count each file root's contribution: moving one must not erase another root's same name.
  private record FileClassPath(
      Map<String, List<FileRoot>> archiveRoots,
      Map<ClassLoader, Map<String, Integer>> namesByLoader) {}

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
    } catch (IllegalArgumentException | URISyntaxException e) {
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
    String directory = file.endsWith("/") ? file : file + "/";
    // Resolve through the original handler, before decoding escaped entry names such as %2e.
    return new URL(new URL(url, "jar:" + directory + fragment), "." + fragment);
  }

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

  private record ResourceHandle(String name, ByteSource content) {}

  /** Shares lookup and parsing behavior between the legacy and supplemented resource catalogs. */
  private static final class ResourceSource<P> extends AbstractSkillSource<P> {
    private final String baseResourcePath;
    private final Single<ImmutableList<P>> allResourcesSingle;
    private final Single<ImmutableMap<String, P>> skillMdsSingle;
    private final Function<P, String> resourceName;
    private final Function<P, ByteSource> content;

    ResourceSource(
        String baseResourcePath,
        Single<ImmutableList<P>> resources,
        Function<P, String> resourceName,
        Function<P, ByteSource> content) {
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
      return Channels.newChannel(content.apply(path).openStream());
    }
  }
}
