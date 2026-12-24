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

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.ByteSource;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class LocalSkillSourceTest {

  @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void testListFrontmatters() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skill1 = skillsBase.resolve("skill-1");
    Files.createDirectory(skill1);
    Files.writeString(
        skill1.resolve("SKILL.md"),
        """
        ---
        name: skill-1
        description: test1
        ---
        body
        """);

    Path skill2 = skillsBase.resolve("skill-2");
    Files.createDirectory(skill2);
    Files.writeString(
        skill2.resolve("SKILL.md"),
        """
        ---
        name: skill-2
        description: test2
        ---
        body
        """);

    SkillSource source = new LocalSkillSource(skillsBase);
    ImmutableMap<String, Frontmatter> skills = source.listFrontmatters().blockingGet();

    assertThat(skills).hasSize(2);
    assertThat(skills).containsKey("skill-1");
    assertThat(skills).containsKey("skill-2");
    assertThat(skills.get("skill-1").description()).isEqualTo("test1");
  }

  @Test
  public void testListResources() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Path assetsDir = skillDir.resolve("assets");
    Files.createDirectory(assetsDir);

    Files.createFile(assetsDir.resolve("file1.txt"));
    Path subDir = assetsDir.resolve("subdir");
    Files.createDirectory(subDir);
    Files.createFile(subDir.resolve("file2.txt"));

    SkillSource source = new LocalSkillSource(skillsBase);
    ImmutableList<String> resources = source.listResources("my-skill", "assets").blockingGet();

    assertThat(resources).containsExactly("assets/file1.txt", "assets/subdir/file2.txt");
  }

  @Test
  public void testListResources_windowsFileSystem() throws IOException {
    // Use Windows paths on any host so Ubuntu CI covers separator normalization.
    try (FileSystem fileSystem = Jimfs.newFileSystem(Configuration.windows())) {
      Path skillsBase = fileSystem.getPath("C:\\skills");
      Path assetsDir = skillsBase.resolve("my-skill").resolve("assets");
      Files.createDirectories(assetsDir.resolve("subdir"));
      Files.writeString(assetsDir.resolve("file1.txt"), "resource content");
      Files.writeString(assetsDir.resolve("subdir").resolve("file2.txt"), "resource content");

      SkillSource source = new LocalSkillSource(skillsBase);
      ImmutableList<String> resources = source.listResources("my-skill", "assets").blockingGet();

      assertThat(resources).containsExactly("assets/file1.txt", "assets/subdir/file2.txt");
      for (String resourcePath : resources) {
        ByteSource resource = source.loadResource("my-skill", resourcePath).blockingGet();
        assertThat(new String(resource.read(), UTF_8)).isEqualTo("resource content");
      }
    }
  }

  @Test
  public void testListResources_notDirectory() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    // No assets directory created

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.listResources("my-skill", "assets");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
  }

  @Test
  public void testListResources_skillNotFound() {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.listResources("non-existent", "assets");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
  }

  @Test
  public void testLoadFrontmatter() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(
        skillDir.resolve("SKILL.md"),
        """
        ---
        name: my-skill
        description: This is a test skill
        ---
        body
        """);

    SkillSource source = new LocalSkillSource(skillsBase);
    Frontmatter fm = source.loadFrontmatter("my-skill").blockingGet();

    assertThat(fm.name()).isEqualTo("my-skill");
    assertThat(fm.description()).isEqualTo("This is a test skill");
  }

  @Test
  public void testLoadInstructions() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(
        skillDir.resolve("SKILL.md"),
        """
        ---
        name: my-skill
        description: Test
        ---
        Some Markdown Body
        """);

    SkillSource source = new LocalSkillSource(skillsBase);
    String instructions = source.loadInstructions("my-skill").blockingGet();

    assertThat(instructions).isEqualTo("Some Markdown Body");
  }

  @Test
  public void testLoadInstructions_unclosedFrontmatter() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(
        skillDir.resolve("SKILL.md"),
        """
        ---
        name: my-skill
        description: Test
        Some Markdown Body without closing dashes
        """);

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadInstructions("my-skill");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains("Skill file frontmatter not properly closed with ---");
  }

  @Test
  public void testLoadResource() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Path assetsDir = skillDir.resolve("assets");
    Files.createDirectory(assetsDir);
    Path file = assetsDir.resolve("file1.txt");
    Files.writeString(file, "hello content");

    SkillSource source = new LocalSkillSource(skillsBase);
    ByteSource resource = source.loadResource("my-skill", "assets/file1.txt").blockingGet();

    assertThat(new String(resource.read(), UTF_8)).isEqualTo("hello content");
  }

  @Test
  public void testLoadResource_notFound() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadResource("my-skill", "non-existent.txt");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.RESOURCE_NOT_FOUND);
  }

  @Test
  public void testLoadFrontmatter_skillNotFound() {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadFrontmatter("non-existent");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_NOT_FOUND);
  }

  @Test
  public void testListSkillMdPaths_skillSourceException() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    SkillSource source = new LocalSkillSource(skillsBase);

    // Delete the directory to trigger IOException on Files.list
    Files.delete(skillsBase);

    var single = source.listFrontmatters();
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_LOAD_ERROR);
  }

  @Test
  public void testLoadFrontmatter_missingStartDashes() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(
        skillDir.resolve("SKILL.md"),
        """
        name: my-skill
        description: This is a test skill
        ---
        body
        """);

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadFrontmatter("my-skill");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains("Skill file must start with ---");
  }

  @Test
  public void testLoadInstructions_missingStartDashes() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(
        skillDir.resolve("SKILL.md"),
        """
        name: my-skill
        description: Test
        ---
        Some Markdown Body
        """);

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadInstructions("my-skill");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains("Skill file must start with ---");
  }

  @Test
  public void testLoadFrontmatter_nameMismatch() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(
        skillDir.resolve("SKILL.md"),
        """
        ---
        name: other-skill
        description: This is a test skill
        ---
        body
        """);

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadFrontmatter("my-skill");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains(
            "Skill name in the frontmatter 'other-skill' does not match skill name 'my-skill'.");
  }

  @Test
  public void testLoadFrontmatter_emptyFile() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(skillDir.resolve("SKILL.md"), "");

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadFrontmatter("my-skill");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains("Skill file must start with ---");
  }

  @Test
  public void testLoadInstructions_emptyFile() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    Path skillDir = skillsBase.resolve("my-skill");
    Files.createDirectory(skillDir);
    Files.writeString(skillDir.resolve("SKILL.md"), "");

    SkillSource source = new LocalSkillSource(skillsBase);
    var single = source.loadInstructions("my-skill");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains("Skill file must start with ---");
  }

  @Test
  public void testLoadResource_pathTraversalRejected() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);
    // A secret file outside the skills base directory.
    Files.writeString(tempFolder.getRoot().toPath().resolve("secret.txt"), "top-secret");

    SkillSource source = new LocalSkillSource(skillsBase);

    // A skill name that escapes the skills base via "..".
    var single = source.loadResource("..", "secret.txt");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_NOT_FOUND);
  }

  @Test
  public void testListResources_pathTraversalRejected() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    SkillSource source = new LocalSkillSource(skillsBase);

    var single = source.listResources("../../etc", "");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_NOT_FOUND);
  }

  @Test
  public void testLoadFrontmatter_pathTraversalRejected() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);

    SkillSource source = new LocalSkillSource(skillsBase);

    // loadFrontmatter routes through findSkillMdPath, which must reject a traversing skill name.
    var single = source.loadFrontmatter("../..");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_NOT_FOUND);
  }

  @Test
  public void testLoadResource_resourcePathTraversalRejected() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);
    Files.createDirectory(skillsBase.resolve("skill-1"));
    // A secret file outside the individual skill directory (but under the skills base).
    Files.writeString(tempFolder.getRoot().toPath().resolve("secret.txt"), "top-secret");

    SkillSource source = new LocalSkillSource(skillsBase);

    // Valid skill name, but a resource path that escapes the skill directory via "..".
    var single = source.loadResource("skill-1", "../../secret.txt");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.RESOURCE_NOT_FOUND);
  }

  @Test
  public void testLoadResource_absolutePathRejected() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Files.createDirectory(skillsBase);
    Path secret = tempFolder.getRoot().toPath().resolve("secret.txt");
    Files.writeString(secret, "top-secret");

    SkillSource source = new LocalSkillSource(skillsBase);

    // An absolute skill name must be rejected outright.
    var single = source.loadResource(secret.toAbsolutePath().toString(), "");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception)
        .hasCauseThat()
        .hasMessageThat()
        .contains("Absolute paths are not allowed");
    SkillSourceException cause = (SkillSourceException) exception.getCause();
    assertThat(cause.getErrorCode()).isEqualTo(SkillSourceException.SKILL_NOT_FOUND);
  }

  @Test
  public void testLoadResource_symlinkToOutsideFileRejected() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Path references = skillsBase.resolve("skill-1/references");
    Files.createDirectories(references);
    Path secret = tempFolder.getRoot().toPath().resolve("secret.txt");
    Files.writeString(secret, "top-secret");
    Files.createSymbolicLink(references.resolve("link.txt"), secret);

    SkillSource source = new LocalSkillSource(skillsBase);

    var single = source.loadResource("skill-1", "references/link.txt");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");
  }

  @Test
  public void testLoadResource_symlinkDirectoryToOutsideRejected() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Path assets = skillsBase.resolve("skill-1/assets");
    Files.createDirectories(assets);
    Path outsideDir = tempFolder.getRoot().toPath().resolve("outside");
    Files.createDirectory(outsideDir);
    Files.writeString(outsideDir.resolve("secret.txt"), "top-secret");
    Files.createSymbolicLink(assets.resolve("linkdir"), outsideDir);

    SkillSource source = new LocalSkillSource(skillsBase);

    var single = source.loadResource("skill-1", "assets/linkdir/secret.txt");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
    assertThat(exception).hasCauseThat().hasMessageThat().contains("Path traversal detected");

    var listSingle = source.listResources("skill-1", "assets/linkdir");
    RuntimeException listException =
        assertThrows(RuntimeException.class, listSingle::blockingGet);
    assertThat(listException).hasCauseThat().isInstanceOf(SkillSourceException.class);
  }

  @Test
  public void testListFrontmatters_symlinkSkillMdToOutsideSkipped() throws IOException {
    Path skillsBase = tempFolder.getRoot().toPath().resolve("skills");
    Path skill = skillsBase.resolve("skill-1");
    Files.createDirectories(skill);
    Path outsideSkillMd = tempFolder.getRoot().toPath().resolve("outside-SKILL.md");
    Files.writeString(
        outsideSkillMd,
        """
        ---
        name: skill-1
        description: Description 1
        ---
        Instructions 1
        """);
    Files.createSymbolicLink(skill.resolve("SKILL.md"), outsideSkillMd);

    SkillSource source = new LocalSkillSource(skillsBase);

    assertThat(source.listFrontmatters().blockingGet()).isEmpty();

    var single = source.loadFrontmatter("skill-1");
    RuntimeException exception = assertThrows(RuntimeException.class, single::blockingGet);
    assertThat(exception).hasCauseThat().isInstanceOf(SkillSourceException.class);
  }
}
