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

package com.google.adk.web;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.adk.web.config.AgentLoadingProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Tests for {@link CompiledAgentLoader}, focused on directory confinement. */
public class CompiledAgentLoaderTest {

  @Test
  public void confineToSourceDir_defaultsOn(@TempDir Path tmp) throws Exception {
    AgentLoadingProperties props = new AgentLoadingProperties();
    assertTrue(props.isConfineToSourceDir());

    Path root = Files.createDirectory(tmp.resolve("root"));
    Path inside = Files.createDirectories(root.resolve("target").resolve("classes"));
    Path outside = Files.createDirectory(tmp.resolve("outside"));
    props.setSourceDir(root.toString());
    CompiledAgentLoader loader = new CompiledAgentLoader(props);

    assertTrue(loader.isDirWithinSourceRoot(inside));
    assertFalse(loader.isDirWithinSourceRoot(outside));
  }

  @Test
  public void isDirWithinSourceRoot_confinementOff_allowsOutsideDir(@TempDir Path tmp)
      throws Exception {
    Path root = Files.createDirectory(tmp.resolve("root"));
    Path outside = Files.createDirectory(tmp.resolve("outside"));
    CompiledAgentLoader loader = newLoader(root, /* confine= */ false);

    assertTrue(loader.isDirWithinSourceRoot(outside));
  }

  @Test
  public void isDirWithinSourceRoot_confinementOn_blocksOutsideAllowsInside(@TempDir Path tmp)
      throws Exception {
    Path root = Files.createDirectory(tmp.resolve("root"));
    Path inside = Files.createDirectories(root.resolve("target").resolve("classes"));
    Path outside = Files.createDirectory(tmp.resolve("outside"));
    CompiledAgentLoader loader = newLoader(root, /* confine= */ true);

    assertTrue(loader.isDirWithinSourceRoot(inside));
    assertFalse(loader.isDirWithinSourceRoot(outside));
  }

  @Test
  public void isDirWithinSourceRoot_confinementOn_blocksSymlinkEscape(@TempDir Path tmp)
      throws Exception {
    Path root = Files.createDirectory(tmp.resolve("root"));
    Path outside = Files.createDirectory(tmp.resolve("outside"));
    // A symlink inside the source root that points outside it must not be accepted.
    Path escape = Files.createSymbolicLink(root.resolve("escape"), outside);
    CompiledAgentLoader loader = newLoader(root, /* confine= */ true);

    assertFalse(loader.isDirWithinSourceRoot(escape));
  }

  @Test
  public void listAgents_outOfTreeBuildOutputDir_skippedByDefaultAndLoadedWhenOptedOut(
      @TempDir Path tmp) throws Exception {
    Path root = Files.createDirectory(tmp.resolve("root"));
    Files.createDirectory(root.resolve("unit"));
    Path outside = Files.createDirectory(tmp.resolve("outside"));
    Path src = Files.createDirectory(tmp.resolve("src"));
    compileTestAgent(src, outside, "OutsideTestAgent", "outside-agent");

    AgentLoadingProperties defaultProps = new AgentLoadingProperties();
    defaultProps.setSourceDir(root.toString());
    defaultProps.setBuildOutputDirs(new String[] {"../../outside"});
    CompiledAgentLoader defaultLoader = new CompiledAgentLoader(defaultProps);
    assertThat(defaultLoader.listAgents()).isEmpty();

    AgentLoadingProperties optOutProps = new AgentLoadingProperties();
    optOutProps.setSourceDir(root.toString());
    optOutProps.setBuildOutputDirs(new String[] {"../../outside"});
    optOutProps.setConfineToSourceDir(false);
    CompiledAgentLoader optOutLoader = new CompiledAgentLoader(optOutProps);
    assertThat(optOutLoader.listAgents()).containsExactly("outside-agent");
  }

  @Test
  public void binder_confineToSourceDir_defaultsTrueAndBindsFalse() {
    AgentLoadingProperties defaults =
        new Binder(new MapConfigurationPropertySource(Map.of()))
            .bindOrCreate("adk.agents", AgentLoadingProperties.class);
    assertThat(defaults.isConfineToSourceDir()).isTrue();

    AgentLoadingProperties disabled =
        new Binder(
                new MapConfigurationPropertySource(
                    Map.of("adk.agents.confine-to-source-dir", "false")))
            .bindOrCreate("adk.agents", AgentLoadingProperties.class);
    assertThat(disabled.isConfineToSourceDir()).isFalse();
  }

  @Test
  public void constructor_logsWarningsOnlyWhenDisabledOrSkippingOutsideDir(@TempDir Path tmp)
      throws Exception {
    Path root = Files.createDirectory(tmp.resolve("root"));
    Files.createDirectory(root.resolve("inside"));

    AgentLoadingProperties defaultProps = new AgentLoadingProperties();
    defaultProps.setSourceDir(root.toString());
    assertThat(warningsDuringConstruction(defaultProps)).isEmpty();

    AgentLoadingProperties optOutProps = new AgentLoadingProperties();
    optOutProps.setSourceDir(root.toString());
    optOutProps.setConfineToSourceDir(false);
    List<String> optOutWarnings = warningsDuringConstruction(optOutProps);
    assertThat(optOutWarnings).hasSize(1);
    assertThat(optOutWarnings.get(0)).contains("adk.agents.confine-to-source-dir=false");

    Path outside = Files.createDirectory(tmp.resolve("outside"));
    AgentLoadingProperties skipProps = new AgentLoadingProperties();
    skipProps.setSourceDir(root.toString());
    skipProps.setBuildOutputDirs(new String[] {"../../outside"});
    List<String> skipWarnings = warningsDuringConstruction(skipProps);
    assertThat(skipWarnings).hasSize(1);
    assertThat(skipWarnings.get(0)).contains("Skipping directory outside source-dir:");
    assertThat(skipWarnings.get(0)).contains(outside.toRealPath().toString());
    assertThat(skipWarnings.get(0))
        .contains("If intentional, set adk.agents.confine-to-source-dir=false.");
  }

  private static List<String> warningsDuringConstruction(AgentLoadingProperties props) {
    Logger logger = (Logger) LoggerFactory.getLogger(CompiledAgentLoader.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      new CompiledAgentLoader(props);
    } finally {
      logger.detachAppender(appender);
    }
    return appender.list.stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private static void compileTestAgent(
      Path sourceRoot, Path outputDir, String className, String agentName) throws IOException {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertThat(compiler).isNotNull();
    Path sourceFile = sourceRoot.resolve(className + ".java");
    String source =
        "import com.google.adk.agents.BaseAgent;\n"
            + "import com.google.adk.agents.LlmAgent;\n"
            + "public class "
            + className
            + " {\n"
            + "  public static final BaseAgent ROOT_AGENT =\n"
            + "      LlmAgent.builder().name(\""
            + agentName
            + "\").model(\"gemini-2.5-flash\").build();\n"
            + "}\n";
    Files.writeString(sourceFile, source);
    int exitCode =
        compiler.run(
            /* in= */ null,
            /* out= */ null,
            /* err= */ null,
            "-cp",
            System.getProperty("java.class.path"),
            "-d",
            outputDir.toString(),
            sourceFile.toString());
    assertThat(exitCode).isEqualTo(0);
  }

  private static CompiledAgentLoader newLoader(Path sourceDir, boolean confine) {
    AgentLoadingProperties props = new AgentLoadingProperties();
    props.setSourceDir(sourceDir.toString());
    props.setConfineToSourceDir(confine);
    return new CompiledAgentLoader(props);
  }
}
