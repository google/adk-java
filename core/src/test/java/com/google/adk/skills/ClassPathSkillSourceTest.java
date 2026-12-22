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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.ByteSource;
import com.google.common.reflect.ClassPath.ResourceInfo;
import io.reactivex.rxjava3.core.Single;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class ClassPathSkillSourceTest {

  private static final String BASE_PATH = "skills/";

  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  // =========================================================================
  // Constructor & Base Path Normalization
  // =========================================================================

  @Test
  public void testConstructor_normalizesPathWithoutTrailingSlash() {
    SkillSource source = new ClassPathSkillSource("skills");
    Frontmatter fm = source.loadFrontmatter("normal-skill").blockingGet();
    assertThat(fm.name()).isEqualTo("normal-skill");
  }

  @Test
  public void testConstructor_emptyBasePath() {
    SkillSource emptySource = new ClassPathSkillSource("");
    ImmutableMap<String, Frontmatter> skills = emptySource.listFrontmatters().blockingGet();
    assertThat(skills).containsKey("root-skill");
  }

  // =========================================================================
  // listFrontmatters
  // =========================================================================

  @Test
  public void testListFrontmatters() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    ImmutableMap<String, Frontmatter> skills = source.listFrontmatters().blockingGet();

    assertThat(skills).hasSize(2);
    assertThat(skills).containsKey("normal-skill");
    assertThat(skills).containsKey("underscore-skill");

    assertThat(skills.get("normal-skill").description()).isEqualTo("A normal skill with a hyphen");
    assertThat(skills.get("underscore-skill").description())
        .isEqualTo("A skill with an underscore");
  }

  // =========================================================================
  // loadFrontmatter
  // =========================================================================

  @Test
  public void testLoadFrontmatter() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    Frontmatter fm = source.loadFrontmatter("normal-skill").blockingGet();

    assertThat(fm.name()).isEqualTo("normal-skill");
    assertThat(fm.description()).isEqualTo("A normal skill with a hyphen");
  }

  @Test
  public void testLoadFrontmatter_underscoreMapping() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    Frontmatter fm = source.loadFrontmatter("underscore-skill").blockingGet();

    assertThat(fm.name()).isEqualTo("underscore-skill");
    assertThat(fm.description()).isEqualTo("A skill with an underscore");
  }

  @Test
  public void testLoadFrontmatter_skillNotFound() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    var single = source.loadFrontmatter("non-existent");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_NOT_FOUND);
  }

  // =========================================================================
  // loadInstructions
  // =========================================================================

  @Test
  public void testLoadInstructions() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    String instructions = source.loadInstructions("normal-skill").blockingGet();

    assertThat(instructions).isEqualTo("body 1");
  }

  // =========================================================================
  // listResources
  // =========================================================================

  @Test
  public void testListResources_skillNotFound() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    var single = source.listResources("non-existent", "assets");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_NOT_FOUND);
  }

  @Test
  public void testListResources_resourceDirectoryNotFound() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    var single = source.listResources("normal-skill", "non-existent-dir");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.RESOURCE_NOT_FOUND);
  }

  @Test
  public void testListResources() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    ImmutableList<String> resources = source.listResources("normal-skill", "assets").blockingGet();
    assertThat(resources).containsExactly("assets/spec/spec.txt");
  }

  @Test
  public void testListResources_excludesSkillMd() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    ImmutableList<String> resources = source.listResources("normal-skill", "").blockingGet();
    assertThat(resources).containsExactly("assets/spec/spec.txt", "resource/extra.txt");
  }

  @Test
  public void testListResources_underscoreMapping() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    ImmutableList<String> resources =
        source.listResources("underscore-skill", "resource").blockingGet();
    assertThat(resources).containsExactly("resource/dummy.txt");
  }

  // =========================================================================
  // loadResource
  // =========================================================================

  @Test
  public void testLoadResource() throws Exception {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    ByteSource byteSource =
        source.loadResource("normal-skill", "assets/spec/spec.txt").blockingGet();
    assertThat(byteSource.asCharSource(UTF_8).read().trim()).isEqualTo("A spec file");
  }

  @Test
  public void testLoadResource_underscoreMapping() throws Exception {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    ByteSource byteSource =
        source.loadResource("underscore-skill", "resource/dummy.txt").blockingGet();
    assertThat(byteSource.asCharSource(UTF_8).read().trim()).isEqualTo("dummy content");
  }

  @Test
  public void testLoadResource_notFound() {
    SkillSource source = new ClassPathSkillSource(BASE_PATH);
    var single = source.loadResource("normal-skill", "non-existent.txt");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.RESOURCE_NOT_FOUND);
  }

  // =========================================================================
  // Error Handling & Conflicts
  // =========================================================================

  @Test
  public void testConflictingSkillMds() {
    SkillSource source = new ClassPathSkillSource("skills_conflict/");
    var single = source.listFrontmatters();
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_LOAD_ERROR);
    assertThat(cause).hasMessageThat().contains("Conflicting SKILL.md files found for skill 'a-b'");
  }

  // =========================================================================
  // Packaged Resources & ClassLoader Compatibility
  // =========================================================================

  @Test
  public void testOrdinaryJar_withoutDirectoryEntries() throws Exception {
    Path jar = skillJar("ordinary.jar", "", "ordinary-skill");
    try (URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "ordinary-skill");
    }
  }

  @Test
  public void testJarUrl_withoutDirectoryEntries() throws Exception {
    Path jar = skillJar("jar-url.jar", "", "jar-skill");
    try (URLClassLoader loader = new URLClassLoader(new URL[] {jarRoot(jar, "")}, null)) {
      assertThat(loader.getResource("skills/jar-skill/SKILL.md")).isNotNull();
      assertSkill(new ClassPathSkillSource("skills/", loader), "jar-skill");
    }
  }

  @Test
  public void testJarSubdirectory_isRelativeToClassLoaderRoot() throws Exception {
    Path jar = skillJar("application with spaces.jar", "BOOT-INF/classes/", "app-skill");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jarRoot(jar, "BOOT-INF/classes/")}, null)) {
      assertSkill(new ClassPathSkillSource("skills", loader), "app-skill");
      assertThat(new ClassPathSkillSource("", loader).listFrontmatters().blockingGet().keySet())
          .containsExactly("root-skill");
    }
  }

  @Test
  public void testScanJarUrls_alongsideFileUrlsAndParentLoaders() throws Exception {
    Path parentJar = skillJar("parent.jar", "", "parent-skill");
    Path childJar = skillJar("child.jar", "", "child-skill");
    try (URLClassLoader parent = new URLClassLoader(new URL[] {jarRoot(parentJar, "")}, null);
        URLClassLoader child = new URLClassLoader(new URL[] {childJar.toUri().toURL()}, parent)) {
      ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
      assertThat(source.listFrontmatters().blockingGet().keySet())
          .containsExactly("parent-skill", "child-skill");
      assertThat(source.loadInstructions("parent-skill").blockingGet()).isEqualTo("Instructions.");
      assertThat(source.loadInstructions("child-skill").blockingGet()).isEqualTo("Instructions.");
    }
  }

  @Test
  public void testCompatibility_retainsGenericSuperclassAndProtectedMethods() throws Exception {
    Path jar = skillJar("legacy.jar", "", "legacy-skill");
    try (URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null)) {
      AbstractSkillSource<ResourceInfo> source = new ClassPathSkillSource("skills/", loader);
      ResourceInfo skill = source.findSkillMdPath("legacy-skill").blockingGet();
      assertThat(skill.getResourceName()).isEqualTo("skills/legacy-skill/SKILL.md");
      assertThat(source.listSkills().count().blockingGet()).isEqualTo(1);
      ResourceInfo resource =
          source.findResourcePath("legacy-skill", "references/nested/guide.txt").blockingGet();
      try (var stream = Channels.newInputStream(source.openChannel(resource))) {
        assertThat(new String(stream.readAllBytes(), UTF_8)).isEqualTo("Reference text.");
      }
      assertThat(source.loadInstructions("legacy-skill").blockingGet()).isEqualTo("Instructions.");
    }
  }

  @Test
  public void testScan_isLazyAndSharedWithProtectedMethods() throws Exception {
    Path jar = skillJar("cached.jar", "", "cached-skill");
    AtomicInteger scans = new AtomicInteger();
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jar.toUri().toURL()}, null) {
          @Override
          public URL[] getURLs() {
            scans.incrementAndGet();
            return super.getURLs();
          }
        }) {
      ClassPathSkillSource source = new ClassPathSkillSource("skills/", loader);
      assertThat(scans.get()).isEqualTo(0);
      assertThat(source.listFrontmatters().blockingGet()).containsKey("cached-skill");
      int scansAfterDiscovery = scans.get();
      assertThat(scansAfterDiscovery).isGreaterThan(0);

      // Public and protected lookups reuse discovery, regardless of its scan phases.
      assertSkill(source, "cached-skill");
      assertThat(source.findSkillMdPath("cached-skill").blockingGet()).isNotNull();
      assertThat(
              source.findResourcePath("cached-skill", "references/nested/guide.txt").blockingGet())
          .isNotNull();
      assertThat(source.listSkills().toList().blockingGet()).hasSize(1);
      assertThat(scans.get()).isEqualTo(scansAfterDiscovery);
    }
  }

  @Test
  public void testScan_sameArchiveExposedAsFileAndJarDoesNotDuplicateSkills() throws Exception {
    Path jar = skillJar("duplicate-url.jar", "", "single-skill");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jar.toUri().toURL(), jarRoot(jar, "")}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "single-skill");
    }
  }

  @Test
  public void testScan_retainsNativeDuplicateNameConflictsAcrossLoaders() throws Exception {
    Path parentJar = skillJar("native-parent.jar", "", "conflicting-skill");
    Path childJar = skillJar("native-child.jar", "", "conflicting-skill");
    try (URLClassLoader parent = new URLClassLoader(new URL[] {parentJar.toUri().toURL()}, null);
        URLClassLoader child = new URLClassLoader(new URL[] {childJar.toUri().toURL()}, parent)) {
      ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
      assertSkillLoadError(source.listFrontmatters(), "Conflicting SKILL.md");
      assertSkillLoadError(source.findSkillMdPath("conflicting-skill"), "Conflicting SKILL.md");
    }
  }

  @Test
  public void testNativeReads_retainTheDiscoveringLoader() throws Exception {
    Path jar = skillJar("native-origin.jar", "", "parent-skill");
    URL replacement = temporary.newFile("replacement.txt").toURI().toURL();
    try (URLClassLoader parent = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null);
        URLClassLoader child =
            new URLClassLoader(new URL[0], parent) {
              @Override
              public URL getResource(String name) {
                return name.startsWith("skills/") ? replacement : super.getResource(name);
              }
            }) {
      assertSkill(new ClassPathSkillSource("skills/", child), "parent-skill");
    }
  }

  @Test
  public void testJarReads_retainParentLoaderDespiteChildOverride() throws Exception {
    Path jar = skillJar("parent-origin.jar", "", "parent-skill");
    try (URLClassLoader parent = new URLClassLoader(new URL[] {jarRoot(jar, "")}, null);
        URLClassLoader child =
            new URLClassLoader(new URL[0], parent) {
              @Override
              public InputStream getResourceAsStream(String name) {
                return null;
              }
            }) {
      assertSkill(new ClassPathSkillSource("skills/", child), "parent-skill");
    }
  }

  @Test
  public void testJarReads_childFileAliasRetainsParentLoader() throws Exception {
    Path jar = skillJar("parent-aliased.jar", "", "parent-skill");
    URL replacement = temporary.newFile("replacement.txt").toURI().toURL();
    try (URLClassLoader parent = new URLClassLoader(new URL[] {jarRoot(jar, "")}, null);
        URLClassLoader child =
            new URLClassLoader(new URL[] {jar.toUri().toURL()}, parent) {
              @Override
              public URL getResource(String name) {
                return name.startsWith("skills/") ? replacement : super.getResource(name);
              }
            }) {
      assertSkill(new ClassPathSkillSource("skills/", child), "parent-skill");
    }
  }

  @Test
  public void testListResources_overlappingChildResourceIsListedOnce() throws Exception {
    Path jar = skillJar("parent-resource.jar", "", "parent-skill");
    Path childRoot = temporary.newFolder("child-resources").toPath();
    Path references =
        Files.createDirectories(childRoot.resolve("skills/parent-skill/references/nested"));
    Files.writeString(references.resolve("guide.txt"), "Child reference.", UTF_8);
    try (URLClassLoader parent = new URLClassLoader(new URL[] {jarRoot(jar, "")}, null);
        URLClassLoader child = new URLClassLoader(new URL[] {childRoot.toUri().toURL()}, parent)) {
      assertSkill(new ClassPathSkillSource("skills/", child), "parent-skill");
    }
  }

  @Test
  public void testScan_duplicateJarResourcesConflictAcrossLoaders() throws Exception {
    Path parentJar = skillJar("jar-parent.jar", "", "shared-skill", "Parent instructions.");
    Path childJar = skillJar("jar-child.jar", "", "shared-skill", "Child instructions.");
    try (URLClassLoader parent = new URLClassLoader(new URL[] {jarRoot(parentJar, "")}, null);
        URLClassLoader child = new URLClassLoader(new URL[] {jarRoot(childJar, "")}, parent)) {
      ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
      assertSkillLoadError(source.listFrontmatters(), "Conflicting SKILL.md");
    }
  }

  @Test
  public void testScan_differentFileAndJarRootsWithSameResourceConflict() throws Exception {
    Path parentJar = skillJar("mixed-parent.jar", "", "shared-skill");
    Path childJar = skillJar("mixed-child.jar", "", "shared-skill");
    for (boolean parentUsesJarUrl : ImmutableList.of(false, true)) {
      URL parentUrl = parentUsesJarUrl ? jarRoot(parentJar, "") : parentJar.toUri().toURL();
      URL childUrl = parentUsesJarUrl ? childJar.toUri().toURL() : jarRoot(childJar, "");
      try (URLClassLoader parent = new URLClassLoader(new URL[] {parentUrl}, null);
          URLClassLoader child = new URLClassLoader(new URL[] {childUrl}, parent)) {
        ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
        assertSkillLoadError(source.listFrontmatters(), "Conflicting SKILL.md");
      }
    }
  }

  @Test
  public void testScan_sameJarRootAcrossLoadersIsScannedOnce() throws Exception {
    Path jar = skillJar("shared-root.jar", "", "shared-skill");
    URL root = jarRoot(jar, "");
    try (URLClassLoader parent = new URLClassLoader(new URL[] {root}, null);
        URLClassLoader child = new URLClassLoader(new URL[] {root}, parent)) {
      assertSkill(new ClassPathSkillSource("skills/", child), "shared-skill");
    }
  }

  @Test
  public void testScan_leavesSharedCachedJarFileOpen() throws Exception {
    for (String prefix : ImmutableList.of("", "BOOT-INF/classes/")) {
      Path jar =
          skillJar(
              prefix.isEmpty() ? "cached-root.jar" : "cached-boot-inf.jar", prefix, "cached-skill");
      URL archiveRoot = jarRoot(jar, "");
      try (JarFile shared = ((JarURLConnection) archiveRoot.openConnection()).getJarFile();
          URLClassLoader loader = new URLClassLoader(new URL[] {jarRoot(jar, prefix)}, null)) {
        // Caching connections share one JarFile, so the scan must not close that instance.
        assertThat(((JarURLConnection) archiveRoot.openConnection()).getJarFile())
            .isSameInstanceAs(shared);
        assertSkill(new ClassPathSkillSource("skills/", loader), "cached-skill");
        try (InputStream stream =
            shared.getInputStream(shared.getEntry(prefix + "skills/cached-skill/SKILL.md"))) {
          assertThat(new String(stream.readAllBytes(), UTF_8)).endsWith("Instructions.");
        }
      }
    }
  }

  @Test
  public void testScan_sharedJarRootRetainsParentLoaderOwnership() throws Exception {
    Path first = skillJar("parent-first.jar", "", "shared-skill", "Parent instructions.");
    Path shared = skillJar("parent-shared.jar", "", "shared-skill", "Shared instructions.");
    for (boolean parentUsesJarUrl : ImmutableList.of(false, true)) {
      URL firstUrl = parentUsesJarUrl ? jarRoot(first, "") : first.toUri().toURL();
      URL sharedRoot = jarRoot(shared, "");
      for (URL childRoot : ImmutableList.of(sharedRoot, shared.toUri().toURL())) {
        try (URLClassLoader parent = new URLClassLoader(new URL[] {firstUrl, sharedRoot}, null);
            URLClassLoader child = new URLClassLoader(new URL[] {childRoot}, parent)) {
          ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
          assertThat(source.listFrontmatters().blockingGet().keySet())
              .containsExactly("shared-skill");
          assertThat(source.loadInstructions("shared-skill").blockingGet())
              .isEqualTo("Parent instructions.");
          assertThat(source.listResources("shared-skill", "references").blockingGet())
              .containsExactly("references/nested/guide.txt");
        }
      }
    }
  }

  @Test
  public void testScan_sharedJarRootDoesNotHideDistinctChildRootConflict() throws Exception {
    Path shared = skillJar("shared-parent.jar", "", "shared-skill");
    Path distinct = skillJar("distinct-child.jar", "", "shared-skill");
    URL sharedRoot = jarRoot(shared, "");
    for (URL childRoot : ImmutableList.of(sharedRoot, shared.toUri().toURL())) {
      for (URL distinctRoot : ImmutableList.of(jarRoot(distinct, ""), distinct.toUri().toURL())) {
        try (URLClassLoader parent = new URLClassLoader(new URL[] {sharedRoot}, null);
            URLClassLoader child =
                new URLClassLoader(new URL[] {childRoot, distinctRoot}, parent)) {
          ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
          assertSkillLoadError(
              source.listFrontmatters(),
              "Conflicting SKILL.md files found for skill 'shared-skill'");
        }
      }
    }
  }

  @Test
  public void testNativeReads_crossProtocolDedupRetainsParentResource() throws Exception {
    Path first = skillJar("native-first.jar", "", "shared-skill");
    Path shared = skillJar("native-shared.jar", "", "shared-skill");
    URL replacement = temporary.newFile("replacement.txt").toURI().toURL();
    try (URLClassLoader parent =
            new URLClassLoader(new URL[] {first.toUri().toURL(), jarRoot(shared, "")}, null);
        URLClassLoader child =
            new URLClassLoader(new URL[] {shared.toUri().toURL()}, parent) {
              @Override
              public URL getResource(String name) {
                return name.startsWith("skills/") ? replacement : super.getResource(name);
              }
            }) {
      assertSkill(new ClassPathSkillSource("skills/", child), "shared-skill");
    }
  }

  @Test
  public void testScan_unreadableParentJarAliasDoesNotClaimChildResources() throws Exception {
    Path shared = skillJar("unreadable-parent.jar", "", "shared-skill");
    Path distinct = skillJar("readable-child.jar", "", "shared-skill");
    URL unreadableRoot =
        customUrl(
            jarRoot(shared, "").toExternalForm(),
            new URLStreamHandler() {
              @Override
              protected URLConnection openConnection(URL url) throws IOException {
                return new JarURLConnection(url) {
                  @Override
                  public void connect() {}

                  @Override
                  public JarFile getJarFile() throws IOException {
                    throw new IOException("Simulated unreadable parent alias");
                  }
                };
              }
            });
    try (URLClassLoader parent = new URLClassLoader(new URL[] {unreadableRoot}, null);
        URLClassLoader child =
            new URLClassLoader(new URL[] {shared.toUri().toURL(), jarRoot(distinct, "")}, parent)) {
      assertSkill(new ClassPathSkillSource("skills/", child), "shared-skill");
    }
  }

  @Test
  public void testScan_sameLoaderJarRootsKeepFirstSkillAndResource() throws Exception {
    Path classes = skillJar("classes.jar", "", "app-skill", "From classes.");
    Path dependency = skillJar("dependency.jar", "", "app-skill", "From dependency.");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jarRoot(classes, ""), jarRoot(dependency, "")}, null)) {
      ClassPathSkillSource source = new ClassPathSkillSource("skills/", loader);
      assertThat(source.listFrontmatters().blockingGet().keySet()).containsExactly("app-skill");
      assertThat(source.loadInstructions("app-skill").blockingGet()).isEqualTo("From classes.");
      assertThat(source.listResources("app-skill", "references").blockingGet())
          .containsExactly("references/nested/guide.txt");
    }
  }

  @Test
  public void testScan_sameLoaderMixedRootsKeepFirstSkill() throws Exception {
    Path first = skillJar("mixed-first.jar", "", "mixed-skill", "First instructions.");
    Path second = skillJar("mixed-second.jar", "", "mixed-skill", "Second instructions.");
    for (boolean jarFirst : ImmutableList.of(false, true)) {
      URL firstUrl = jarFirst ? jarRoot(first, "") : first.toUri().toURL();
      URL secondUrl = jarFirst ? second.toUri().toURL() : jarRoot(second, "");
      try (URLClassLoader loader = new URLClassLoader(new URL[] {firstUrl, secondUrl}, null)) {
        ClassPathSkillSource source = new ClassPathSkillSource("skills/", loader);
        assertThat(source.listFrontmatters().blockingGet().keySet()).containsExactly("mixed-skill");
        assertThat(source.loadInstructions("mixed-skill").blockingGet())
            .isEqualTo("First instructions.");
        assertThat(source.listResources("mixed-skill", "references").blockingGet())
            .containsExactly("references/nested/guide.txt");
      }
    }
  }

  @Test
  public void testScan_skipsMalformedJarRootAlongsideValidFileRoot() throws Exception {
    Path jar = skillJar("valid-after-malformed.jar", "", "valid-skill");
    // A URI would reject the malformed escape before the scanner sees it.
    @SuppressWarnings("deprecation")
    URL malformed = new URL("jar:file:/a.jar!/x%zz/");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {malformed, jar.toUri().toURL()}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "valid-skill");
    }
  }

  @Test
  public void testScan_skipsBrokenFileHandlerAlongsideValidJarRoot() throws Exception {
    Path jar = skillJar("valid-before-broken.jar", "", "valid-skill");
    URL broken =
        customUrl(
            "file:/broken.jar",
            new URLStreamHandler() {
              @Override
              protected String toExternalForm(URL url) {
                throw new IllegalStateException("Cannot render file URL");
              }

              @Override
              protected URLConnection openConnection(URL url) {
                throw new AssertionError("Broken root must not be opened");
              }
            });
    try (URLClassLoader loader = new URLClassLoader(new URL[] {jarRoot(jar, ""), broken}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "valid-skill");
    }
  }

  @Test
  public void testScan_skipsDeniedJarRootAlongsideValidFileRoot() throws Exception {
    Path jar = skillJar("valid-before-denied.jar", "", "valid-skill");
    AtomicInteger attempts = new AtomicInteger();
    URL deniedRoot =
        customUrl(
            "jar:file:/denied.jar!/",
            new URLStreamHandler() {
              @Override
              protected URLConnection openConnection(URL url) {
                attempts.incrementAndGet();
                throw new SecurityException("Reading this classpath root is not allowed");
              }
            });
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jar.toUri().toURL(), deniedRoot}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "valid-skill");
      assertThat(attempts.get()).isEqualTo(1);
    }
  }

  @Test
  public void testScan_sameLoaderDirectoryAndJarKeepFirstSkill() throws Exception {
    Path directory = skillDirectory("classes", "mixed-skill");
    Path jar = skillJar("directory-mixed.jar", "", "mixed-skill", "JAR instructions.");
    for (boolean jarFirst : ImmutableList.of(false, true)) {
      URL[] urls =
          jarFirst
              ? new URL[] {jarRoot(jar, ""), directory.toUri().toURL()}
              : new URL[] {directory.toUri().toURL(), jarRoot(jar, "")};
      try (URLClassLoader loader = new URLClassLoader(urls, null)) {
        ClassPathSkillSource source = new ClassPathSkillSource("skills/", loader);
        assertThat(source.listFrontmatters().blockingGet().keySet()).containsExactly("mixed-skill");
        assertThat(source.loadInstructions("mixed-skill").blockingGet())
            .isEqualTo(jarFirst ? "JAR instructions." : "Directory instructions.");
      }
    }
  }

  @Test
  public void testScan_directoryAliasesRemainDistinctWhileCyclesAreSkipped() throws Exception {
    Path directory = skillDirectory("symlink-classes", "mixed-skill");
    Path skill = directory.resolve("skills/mixed-skill");
    Path references = Files.createDirectories(skill.resolve("references"));
    Path assets = temporary.newFolder("assets").toPath();
    Files.writeString(assets.resolve("guide.txt"), "Shared reference.", UTF_8);
    Files.createSymbolicLink(assets.resolve("loop"), assets);
    Files.createSymbolicLink(references.resolve("first"), assets);
    Files.createSymbolicLink(references.resolve("second"), assets);
    Path jar = skillJar("symlink-mixed.jar", "", "mixed-skill");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {directory.toUri().toURL(), jarRoot(jar, "")}, null)) {
      ClassPathSkillSource source = new ClassPathSkillSource("skills/", loader);
      assertThat(source.listFrontmatters().blockingGet().keySet()).containsExactly("mixed-skill");
      assertThat(source.listResources("mixed-skill", "references").blockingGet())
          .containsExactly(
              "references/first/guide.txt",
              "references/second/guide.txt",
              "references/nested/guide.txt");
      assertThat(
              source
                  .loadResource("mixed-skill", "references/second/guide.txt")
                  .blockingGet()
                  .read())
          .isEqualTo("Shared reference.".getBytes(UTF_8));
    }
  }

  @Test
  public void testScan_childExplicitRootRetainsParentManifestOwnership() throws Exception {
    temporary.newFolder("real");
    temporary.newFolder("alias");
    Path launcher = manifestJar("real/launcher.jar", "dep.jar").toRealPath();
    Path unused = skillJar("real/dep.jar", "", "real-skill");
    Path aliasDependency = skillJar("alias/dep.jar", "", "alias-skill");
    Files.createSymbolicLink(aliasDependency.resolveSibling("launcher.jar"), launcher);
    Path bridge = manifestJar("real/bridge.jar", "launcher.jar").toRealPath();
    Path realEntry = manifestJar("real/entry.jar", "bridge.jar").toRealPath();
    Path aliasEntry = manifestJar("alias/entry.jar", "launcher.jar").toRealPath();
    Path other = skillJar("other-alias.jar", "", "alias-skill", "Other instructions.");
    for (boolean parentUsesJarUrl : ImmutableList.of(false, true)) {
      URL otherUrl = parentUsesJarUrl ? jarRoot(other, "") : other.toUri().toURL();
      try (URLClassLoader parent =
              new URLClassLoader(
                  new URL[] {realEntry.toUri().toURL(), aliasEntry.toUri().toURL(), otherUrl},
                  null);
          URLClassLoader child = new URLClassLoader(new URL[] {bridge.toUri().toURL()}, parent)) {
        assertSkill(new ClassPathSkillSource("skills/", child), "alias-skill");
      }
    }
  }

  @Test
  public void testScan_childExplicitManifestDependencyRetainsCrossLoaderConflict()
      throws Exception {
    Path dependency = skillJar("reserved-dependency.jar", "", "shared").toRealPath();
    Path other = skillJar("other-reserved.jar", "", "shared");
    Path launcher = manifestJar("reserved-launcher.jar", "reserved-dependency.jar").toRealPath();
    for (boolean parentUsesJarUrl : ImmutableList.of(false, true)) {
      URL otherUrl = parentUsesJarUrl ? jarRoot(other, "") : other.toUri().toURL();
      try (URLClassLoader parent =
              new URLClassLoader(new URL[] {launcher.toUri().toURL(), otherUrl}, null);
          URLClassLoader child =
              new URLClassLoader(new URL[] {dependency.toUri().toURL()}, parent)) {
        assertSkillLoadError(
            new ClassPathSkillSource("skills/", child).listFrontmatters(),
            "Conflicting SKILL.md files found for skill 'shared'");
      }
    }
  }

  @Test
  public void testScan_manifestDependencyAndJarAliasDoNotDuplicate() throws Exception {
    Path dependency = skillJar("manifest-dependency.jar", "", "manifest-skill");
    Path bridge = manifestJar("bridge.jar", "manifest-dependency.jar launcher.jar");
    Path launcher = manifestJar("launcher.jar", bridge.getFileName().toString());
    for (boolean acrossLoaders : ImmutableList.of(false, true)) {
      URL[] parentUrls = acrossLoaders ? new URL[] {launcher.toUri().toURL()} : new URL[0];
      URL[] childUrls =
          acrossLoaders
              ? new URL[] {jarRoot(dependency, "")}
              : new URL[] {launcher.toUri().toURL(), jarRoot(dependency, "")};
      try (URLClassLoader parent = new URLClassLoader(parentUrls, null);
          URLClassLoader child = new URLClassLoader(childUrls, parent)) {
        assertSkill(new ClassPathSkillSource("skills/", child), "manifest-skill");
      }
    }
  }

  @Test
  public void testScan_manifestDependenciesAreRelativeToSymlinkLocation() throws Exception {
    temporary.newFolder("real path");
    temporary.newFolder("alias path");
    Path launcher = manifestJar("real path/launcher.jar", "dep.jar");
    Path realDependency = skillJar("real path/dep.jar", "", "real-skill");
    Path aliasDependency = skillJar("alias path/dep.jar", "", "alias-skill");
    Path link = Files.createSymbolicLink(aliasDependency.resolveSibling("launcher.jar"), launcher);
    for (boolean exposeAlias : ImmutableList.of(false, true)) {
      URL[] urls =
          exposeAlias
              ? new URL[] {
                link.toUri().toURL(), jarRoot(aliasDependency, ""), jarRoot(realDependency, "")
              }
              : new URL[] {link.toUri().toURL(), jarRoot(realDependency, "")};
      try (URLClassLoader loader = new URLClassLoader(urls, null)) {
        ClassPathSkillSource source = new ClassPathSkillSource("skills/", loader);
        assertThat(source.listFrontmatters().blockingGet().keySet())
            .containsExactly("alias-skill", "real-skill");
        for (String name : ImmutableList.of("alias-skill", "real-skill")) {
          assertThat(source.loadInstructions(name).blockingGet()).isEqualTo("Instructions.");
          assertThat(source.loadResource(name, "references/nested/guide.txt").blockingGet().read())
              .isEqualTo("Reference text.".getBytes(UTF_8));
        }
      }
    }
  }

  @Test
  public void testScan_manifestAliasesAcrossLoadersRetainBothDependencyRoots() throws Exception {
    Path real = temporary.newFolder("real").toPath();
    temporary.newFolder("alias");
    Path launcher = manifestJar("real/launcher.jar", "dep.jar loop/launcher.jar");
    Path realDependency = skillJar("real/dep.jar", "", "real-skill");
    Path aliasDependency = skillJar("alias/dep.jar", "", "alias-skill");
    Path link = Files.createSymbolicLink(aliasDependency.resolveSibling("launcher.jar"), launcher);
    Files.createSymbolicLink(real.resolve("loop"), real);
    for (boolean parentUsesAlias : ImmutableList.of(true, false)) {
      URL parentUrl = (parentUsesAlias ? link : launcher).toUri().toURL();
      URL childUrl = (parentUsesAlias ? launcher : link).toUri().toURL();
      try (URLClassLoader parent = new URLClassLoader(new URL[] {parentUrl}, null);
          URLClassLoader child =
              new URLClassLoader(
                  new URL[] {childUrl, jarRoot(aliasDependency, ""), jarRoot(realDependency, "")},
                  parent)) {
        ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
        assertThat(source.listFrontmatters().blockingGet().keySet())
            .containsExactly("alias-skill", "real-skill");
        for (String name : ImmutableList.of("alias-skill", "real-skill")) {
          assertThat(source.loadInstructions(name).blockingGet()).isEqualTo("Instructions.");
          assertThat(source.listResources(name, "references").blockingGet())
              .containsExactly("references/nested/guide.txt");
        }
      }
    }
  }

  @Test
  public void testScan_indirectManifestAliasesFollowParentFirstOrder() throws Exception {
    temporary.newFolder("real");
    temporary.newFolder("alias");
    Path launcher = manifestJar("real/launcher.jar", "dep.jar");
    Path realDependency = skillJar("real/dep.jar", "", "real-skill");
    Path aliasDependency = skillJar("alias/dep.jar", "", "alias-skill");
    Files.createSymbolicLink(aliasDependency.resolveSibling("launcher.jar"), launcher);
    Path realEntry = manifestJar("real/entry.jar", "launcher.jar");
    Path aliasEntry = manifestJar("alias/entry.jar", "launcher.jar");
    for (boolean parentUsesAlias : ImmutableList.of(true, false)) {
      URL parentUrl = (parentUsesAlias ? aliasEntry : realEntry).toUri().toURL();
      URL childUrl = (parentUsesAlias ? realEntry : aliasEntry).toUri().toURL();
      Path childDependency = parentUsesAlias ? realDependency : aliasDependency;
      try (URLClassLoader parent = new URLClassLoader(new URL[] {parentUrl}, null);
          URLClassLoader child =
              new URLClassLoader(new URL[] {childUrl, jarRoot(childDependency, "")}, parent)) {
        ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
        assertThat(source.listFrontmatters().blockingGet().keySet())
            .containsExactly("alias-skill", "real-skill");
        for (String name : ImmutableList.of("alias-skill", "real-skill")) {
          assertThat(source.loadInstructions(name).blockingGet()).isEqualTo("Instructions.");
          assertThat(source.loadResource(name, "references/nested/guide.txt").blockingGet().read())
              .isEqualTo("Reference text.".getBytes(UTF_8));
        }
      }
    }
  }

  @Test
  public void testScan_explicitManifestAliasDoesNotSkipIndirectRoot() throws Exception {
    temporary.newFolder("real");
    temporary.newFolder("alias");
    Path launcher = manifestJar("real/launcher.jar", "dep.jar");
    Path realDependency = skillJar("real/dep.jar", "", "real-skill");
    Path aliasDependency = skillJar("alias/dep.jar", "", "alias-skill");
    Path link = Files.createSymbolicLink(aliasDependency.resolveSibling("launcher.jar"), launcher);
    Path entry = manifestJar("real/entry.jar", "launcher.jar");
    try (URLClassLoader parent =
            new URLClassLoader(new URL[] {link.toUri().toURL(), entry.toUri().toURL()}, null);
        URLClassLoader child =
            new URLClassLoader(
                new URL[] {jarRoot(realDependency, ""), jarRoot(aliasDependency, "")}, parent)) {
      ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
      assertThat(source.listFrontmatters().blockingGet().keySet())
          .containsExactly("alias-skill", "real-skill");
      for (String name : ImmutableList.of("alias-skill", "real-skill")) {
        assertThat(source.loadInstructions(name).blockingGet()).isEqualTo("Instructions.");
        assertThat(source.loadResource(name, "references/nested/guide.txt").blockingGet().read())
            .isEqualTo("Reference text.".getBytes(UTF_8));
      }
    }
  }

  @Test
  public void testScan_invalidManifestEntriesDoNotHideValidDependency() throws Exception {
    Path dependency = skillJar("valid-manifest-dependency.jar", "", "manifest-skill");
    Files.writeString(temporary.newFile("not-a-jar.txt").toPath(), "not a JAR", UTF_8);
    Path launcher =
        manifestJar(
            "invalid-entries.jar",
            "missing.jar not-a-jar.txt http://[invalid https://invalid.example/ignored.jar "
                + dependency.getFileName());
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jarRoot(dependency, ""), launcher.toUri().toURL()}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "manifest-skill");
    }
  }

  @Test
  public void testScan_fileUrlAndJarUrlFormsDoNotDuplicate() throws Exception {
    Path jar = skillJar("url form.jar", "", "url-form-skill");
    URL fileUrl = jar.getParent().resolve(".").resolve(jar.getFileName()).toUri().toURL();
    URL jarUrl = jarRoot(jar, "");
    assertThat(fileUrl.toExternalForm())
        .isNotEqualTo(
            ((JarURLConnection) jarUrl.openConnection()).getJarFileURL().toExternalForm());
    try (URLClassLoader loader = new URLClassLoader(new URL[] {fileUrl, jarUrl}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "url-form-skill");
    }
  }

  @Test
  public void testScan_systemClassPathAndChildJarRootDoNotDuplicate() throws Exception {
    Path jar = skillJar("system-classpath.jar", "", "system-classpath-skill");
    String java =
        ProcessHandle.current()
            .info()
            .command()
            .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    String classPath = System.getProperty("java.class.path") + File.pathSeparator + jar;
    File logFile = temporary.newFile("system-classpath-probe.log");
    Process process =
        new ProcessBuilder(
                java, "-cp", classPath, SystemClassPathProbe.class.getName(), jar.toString())
            .redirectOutput(logFile)
            .redirectErrorStream(true)
            .start();
    boolean finished = process.waitFor(30, TimeUnit.SECONDS);
    if (!finished) {
      process.destroyForcibly();
    }
    String output = Files.readString(logFile.toPath(), UTF_8);
    assertThat(finished).isTrue();
    assertWithMessage(output).that(process.exitValue()).isEqualTo(0);
    assertThat(output).contains("system-classpath-skill");
  }

  @Test
  public void testScan_runtimeFragmentAndPlainJarRootAcrossLoadersDoNotConflict() throws Exception {
    Path jar = skillJar("runtime-once.jar", "BOOT-INF/classes/", "runtime-once-skill");
    URL plain = jarRoot(jar, "BOOT-INF/classes/");
    URL runtime = jarRoot(jar, "BOOT-INF/classes/#runtime");
    try (URLClassLoader parent = new URLClassLoader(new URL[] {plain}, null);
        URLClassLoader child = new URLClassLoader(new URL[] {runtime}, parent)) {
      assertSkill(new ClassPathSkillSource("skills/", child), "runtime-once-skill");
    }
  }

  @Test
  public void testScan_failedAliasDoesNotHideEquivalentValidRoot() throws Exception {
    Path jar = skillJar("failed-alias.jar", "", "valid-alias-skill");
    URL validRoot = jarRoot(jar, "");
    URL failedRoot =
        customUrl(
            validRoot.toExternalForm(),
            new URLStreamHandler() {
              @Override
              protected URLConnection openConnection(URL url) throws IOException {
                return new JarURLConnection(url) {
                  @Override
                  public void connect() {}

                  @Override
                  public JarFile getJarFile() throws IOException {
                    throw new IOException("Simulated unreadable alias");
                  }
                };
              }
            });
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {failedRoot, validRoot}, null) {
          @Override
          public InputStream getResourceAsStream(String name) {
            try {
              return jarRoot(jar, name).openStream();
            } catch (IOException e) {
              return null;
            }
          }
        }) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "valid-alias-skill");
    }
  }

  @Test
  public void testScan_doesNotOpenUnsupportedProtocolRoots() throws Exception {
    URL root =
        customUrl(
            "custom:/skills/",
            new URLStreamHandler() {
              @Override
              protected URLConnection openConnection(URL url) {
                throw new AssertionError("Unsupported root must not be opened");
              }
            });
    try (URLClassLoader loader = new URLClassLoader(new URL[] {root}, null)) {
      assertThat(new ClassPathSkillSource("skills/", loader).listFrontmatters().blockingGet())
          .isEmpty();
    }
  }

  @Test
  public void testScan_skipsMissingJarRootAlongsideValidFileRoot() throws Exception {
    Path validJar = skillJar("valid.jar", "", "valid-skill");
    Path missingJar = temporary.getRoot().toPath().resolve("missing.jar");
    URL missingRoot = URI.create("jar:" + missingJar.toUri() + "!/").toURL();
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {missingRoot, validJar.toUri().toURL()}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "valid-skill");
    }
  }

  @Test
  public void testScan_skipsRemoteJarRoots() throws Exception {
    URLStreamHandler handler =
        new URLStreamHandler() {
          @Override
          protected URLConnection openConnection(URL url) {
            throw new AssertionError("Remote JAR URL handler must not be opened");
          }
        };
    URL remote = customUrl("jar:https://example.invalid/remote.jar!/", handler);
    URL nested = customUrl("jar:jar:https://example.invalid/remote.jar!/", handler);
    try (URLClassLoader loader = new URLClassLoader(new URL[] {remote, nested}, null)) {
      assertThat(new ClassPathSkillSource("skills/", loader).listFrontmatters().blockingGet())
          .isEmpty();
    }
  }

  @Test
  public void testScan_supportsMultiReleaseJarUrlFragment() throws Exception {
    Path jar = skillJar("multi-release.jar", "BOOT-INF/classes/", "runtime-skill");
    URL runtimeRoot = URI.create("jar:" + jar.toUri() + "!/BOOT-INF/classes/#runtime").toURL();
    try (URLClassLoader loader = new URLClassLoader(new URL[] {runtimeRoot}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "runtime-skill");
    }
  }

  @Test
  public void testScan_nonUrlClassLoaderDelegatesToJarParent() throws Exception {
    Path jar = skillJar("parent-only.jar", "", "parent-skill");
    try (URLClassLoader parent = new URLClassLoader(new URL[] {jarRoot(jar, "")}, null)) {
      ClassLoader child = new ClassLoader(parent) {};
      assertSkill(new ClassPathSkillSource("skills/", child), "parent-skill");
    }
  }

  @Test
  public void testLoadFrontmatter_jarResourceStreamMissing() throws Exception {
    Path jar = skillJar("missing-stream.jar", "", "missing-stream-skill");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jarRoot(jar, "")}, null) {
          @Override
          public InputStream getResourceAsStream(String name) {
            return null;
          }
        }) {
      assertSkillLoadError(
          new ClassPathSkillSource("skills/", loader).listFrontmatters(),
          "Cannot load frontmatter");
    }
  }

  @Test
  public void testScan_jarProtocolWithoutJarUrlConnectionIsIgnored() throws Exception {
    URL root =
        customUrl(
            "jar:custom:/skills.jar!/",
            new URLStreamHandler() {
              @Override
              protected URLConnection openConnection(URL url) {
                return new URLConnection(url) {
                  @Override
                  public void connect() {}
                };
              }
            });
    try (URLClassLoader loader = new URLClassLoader(new URL[] {root}, null)) {
      assertThat(new ClassPathSkillSource("skills/", loader).listFrontmatters().blockingGet())
          .isEmpty();
    }
  }

  @Test
  public void testScan_jarRootsNormalizeDotSegments() throws Exception {
    Path rootJar = skillJar("dot-root.jar", "", "dot-skill");
    Path subdirectoryJar = skillJar("dot-subdirectory.jar", "BOOT-INF/classes/", "dot-skill");
    for (String prefix : ImmutableList.of("./", "other/../", "././")) {
      try (URLClassLoader loader = new URLClassLoader(new URL[] {jarRoot(rootJar, prefix)}, null)) {
        assertSkill(new ClassPathSkillSource("skills/", loader), "dot-skill");
      }
    }
    for (String prefix : ImmutableList.of("BOOT-INF/./classes/", "BOOT-INF/other/../classes/")) {
      for (String fragment : ImmutableList.of("", "#runtime")) {
        URL root = jarRoot(subdirectoryJar, prefix + fragment);
        try (URLClassLoader loader = new URLClassLoader(new URL[] {root}, null)) {
          assertSkill(new ClassPathSkillSource("skills/", loader), "dot-skill");
        }
      }
    }
  }

  @Test
  public void testScan_dotSegmentJarAliasesAcrossLoadersDoNotConflict() throws Exception {
    Path jar = skillJar("dot-alias.jar", "BOOT-INF/classes/", "dot-skill");
    try (URLClassLoader parent =
            new URLClassLoader(new URL[] {jarRoot(jar, "BOOT-INF/classes/")}, null);
        URLClassLoader child =
            new URLClassLoader(
                new URL[] {jarRoot(jar, "BOOT-INF/other/../classes/#runtime")}, parent)) {
      assertSkill(new ClassPathSkillSource("skills/", child), "dot-skill");
    }
  }

  @Test
  public void testScan_dotSegmentNormalizationKeepsFragmentForCustomHandler() throws Exception {
    Path jar = skillJar("fragment-handler.jar", "BOOT-INF/classes/", "fragment-skill");
    for (String fragment : ImmutableList.of("", "#runtime")) {
      String expectedRef = fragment.isEmpty() ? null : fragment.substring(1);
      URL root =
          customUrl(
              jarRoot(jar, "BOOT-INF/other/../classes/" + fragment).toExternalForm(),
              new URLStreamHandler() {
                @Override
                protected URLConnection openConnection(URL url) throws IOException {
                  // A handler can pick the archive view from the fragment, as the JDK does.
                  if (!Objects.equals(url.getRef(), expectedRef)) {
                    throw new IOException("Unexpected fragment");
                  }
                  return URI.create(url.toExternalForm()).toURL().openConnection();
                }
              });
      try (URLClassLoader loader = jarReadingLoader(root, jar, "BOOT-INF/classes/")) {
        assertSkill(new ClassPathSkillSource("skills/", loader), "fragment-skill");
      }
    }
  }

  @Test
  public void testScan_jarRootWithoutDotSegmentsIsNotReparsed() throws Exception {
    Path jar = skillJar("not-reparsed.jar", "", "not-reparsed-skill");
    URL root =
        customUrl(
            jarRoot(jar, "").toExternalForm(),
            new URLStreamHandler() {
              @Override
              protected void parseURL(URL url, String spec, int start, int limit) {
                // Reject relative specs such as ".", which parseURL receives with start 0.
                checkArgument(start != 0, "Relative spec");
                super.parseURL(url, spec, start, limit);
              }

              @Override
              protected URLConnection openConnection(URL url) throws IOException {
                return URI.create(url.toExternalForm()).toURL().openConnection();
              }
            });
    try (URLClassLoader loader = jarReadingLoader(root, jar, "")) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "not-reparsed-skill");
    }
  }

  @Test
  public void testScan_encodedDotsRemainLiteralEntryNames() throws Exception {
    Path jar = skillJar("literal-dots.jar", "BOOT-INF/./classes/", "literal-skill");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jarRoot(jar, "BOOT-INF/%2e/classes/")}, null)) {
      assertSkill(new ClassPathSkillSource("skills/", loader), "literal-skill");
    }
  }

  @Test
  public void testScan_skipsJarSubdirectoryWithoutTrailingSlash() throws Exception {
    Path jar = skillJar("subdirectory-no-slash.jar", "BOOT-INF/classes/", "app-skill");
    try (URLClassLoader loader =
        new URLClassLoader(new URL[] {jarRoot(jar, "BOOT-INF/classes")}, null)) {
      assertThat(new ClassPathSkillSource("skills/", loader).listFrontmatters().blockingGet())
          .isEmpty();
    }
  }

  @SuppressWarnings("deprecation") // URL.of(URI, URLStreamHandler) needs Java 20.
  private static URL customUrl(String spec, URLStreamHandler handler) throws IOException {
    return new URL(null, spec, handler);
  }

  /** Returns a loader over {@code root} that reads resources straight from {@code jar}. */
  private static URLClassLoader jarReadingLoader(URL root, Path jar, String prefix) {
    return new URLClassLoader(new URL[] {root}, null) {
      @Override
      public InputStream getResourceAsStream(String name) {
        try {
          return jarRoot(jar, prefix + name).openStream();
        } catch (IOException e) {
          return null;
        }
      }
    };
  }

  private static void assertSkillLoadError(Single<?> single, String message) {
    RuntimeException error = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(error).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) error.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_LOAD_ERROR);
    assertThat(cause).hasMessageThat().contains(message);
  }

  private void assertSkill(ClassPathSkillSource source, String name) throws IOException {
    assertThat(source.listFrontmatters().blockingGet().keySet()).containsExactly(name);
    assertThat(source.loadFrontmatter(name).blockingGet().name()).isEqualTo(name);
    assertThat(source.loadInstructions(name).blockingGet()).isEqualTo("Instructions.");
    assertThat(source.listResources(name, "references").blockingGet())
        .containsExactly("references/nested/guide.txt");
    assertThat(source.loadResource(name, "references/nested/guide.txt").blockingGet().read())
        .isEqualTo("Reference text.".getBytes(UTF_8));
  }

  private Path skillDirectory(String directoryName, String name) throws IOException {
    Path directory = temporary.newFolder(directoryName).toPath();
    Path skill = Files.createDirectories(directory.resolve("skills/" + name));
    Files.writeString(
        skill.resolve("SKILL.md"),
        "---\nname: " + name + "\ndescription: Directory skill\n---\nDirectory instructions.",
        UTF_8);
    return directory;
  }

  private Path skillJar(String filename, String prefix, String name) throws IOException {
    return skillJar(filename, prefix, name, "Instructions.");
  }

  private Path skillJar(String filename, String prefix, String name, String instructions)
      throws IOException {
    Path path = temporary.newFile(filename).toPath();
    ImmutableMap<String, String> files =
        ImmutableMap.of(
            prefix + "skills/" + name + "/SKILL.md",
            "---\nname: " + name + "\ndescription: A packaged skill\n---\n" + instructions,
            prefix + "skills/" + name + "/references/nested/guide.txt",
            "Reference text.",
            prefix + "root-skill/SKILL.md",
            "---\nname: root-skill\ndescription: At the classpath root\n---\nInstructions.",
            "outside/hidden-skill/SKILL.md",
            "---\nname: hidden-skill\ndescription: Not in the classpath root\n---\nHidden.");
    try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path))) {
      for (Map.Entry<String, String> file : files.entrySet()) {
        output.putNextEntry(new JarEntry(file.getKey()));
        output.write(file.getValue().getBytes(UTF_8));
        output.closeEntry();
      }
    }
    return path;
  }

  private Path manifestJar(String filename, String classPath) throws IOException {
    Path path = temporary.newFile(filename).toPath();
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
    manifest.getMainAttributes().putValue("Class-Path", classPath);
    try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
      // Only the manifest is needed to expose the dependency through the class loader.
    }
    return path;
  }

  private static URL jarRoot(Path jar, String prefix) throws IOException {
    return URI.create("jar:" + jar.toUri() + "!/" + prefix).toURL();
  }

  public static final class SystemClassPathProbe {
    private SystemClassPathProbe() {}

    public static void main(String[] args) throws Exception {
      Path jar = Path.of(args[0]);
      try (URLClassLoader child =
          new URLClassLoader(new URL[] {jarRoot(jar, "")}, ClassLoader.getSystemClassLoader())) {
        ClassPathSkillSource source = new ClassPathSkillSource("skills/", child);
        String name = "system-classpath-skill";
        if (!source.listFrontmatters().blockingGet().containsKey(name)
            || !source.loadInstructions(name).blockingGet().equals("Instructions.")
            || !source
                .listResources(name, "references")
                .blockingGet()
                .equals(ImmutableList.of("references/nested/guide.txt"))) {
          throw new AssertionError("Unexpected system classpath skill result");
        }
        System.out.println(name);
      }
    }
  }
}
