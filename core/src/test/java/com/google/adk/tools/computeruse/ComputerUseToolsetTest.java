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

package com.google.adk.tools.computeruse;

import static com.google.adk.testing.TestUtils.createFunctionCallLlmResponse;
import static com.google.adk.testing.TestUtils.createTestLlm;
import static com.google.adk.testing.TestUtils.createTextLlmResponse;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.Assert.assertThrows;

import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.agents.RunConfig;
import com.google.adk.agents.RunConfig.ToolExecutionMode;
import com.google.adk.events.Event;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.flows.llmflows.Functions;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.sessions.Session;
import com.google.adk.testing.TestLlm;
import com.google.adk.tools.Annotations.Schema;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.genai.types.Content;
import com.google.genai.types.Environment;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponseBlob;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit tests for {@link ComputerUseToolset}. */
@RunWith(JUnit4.class)
public final class ComputerUseToolsetTest {

  private static final byte[] SCREENSHOT = {(byte) 0x89, 'P', 'N', 'G'};

  private LlmAgent agent;
  private InMemorySessionService sessionService;
  private ToolContext toolContext;
  private MockComputer mockComputer;
  private ComputerUseToolset toolset;

  @Before
  public void setUp() {
    agent = LlmAgent.builder().name("test-agent").build();
    sessionService = new InMemorySessionService();
    Session session =
        sessionService.createSession("test-app", "test-user", null, "test-session").blockingGet();
    InvocationContext invocationContext =
        InvocationContext.builder()
            .agent(agent)
            .session(session)
            .sessionService(sessionService)
            .invocationId("invocation-id")
            .build();
    toolContext = ToolContext.builder(invocationContext).functionCallId("functionCallId").build();

    mockComputer = new MockComputer();
    toolset = new ComputerUseToolset(mockComputer);
  }

  @Test
  public void testGetTools() {
    List<BaseTool> tools = toolset.getTools(null).toList().blockingGet();

    assertThat(mockComputer.initializeCallCount).isEqualTo(1);

    // Verify method filtering
    assertThat(tools.stream().map(BaseTool::name))
        .containsExactly(
            "open_web_browser",
            "click_at",
            "hover_at",
            "type_text_at",
            "scroll_document",
            "scroll_at",
            "go_back",
            "go_forward",
            "search",
            "navigate",
            "key_combination",
            "drag_and_drop",
            "click",
            "hotkey",
            "move",
            "press_key",
            "scroll",
            "take_screenshot",
            "type",
            "wait",
            "wait_5_seconds");
  }

  @Test
  public void testEnsureInitializedOnlyCalledOnce() {
    var unused1 = toolset.getTools(null).toList().blockingGet();
    var unused2 = toolset.getTools(null).toList().blockingGet();

    assertThat(mockComputer.initializeCallCount).isEqualTo(1);
  }

  @Test
  public void testGetTools_cachesTools() {
    List<BaseTool> tools1 = toolset.getTools(null).toList().blockingGet();
    List<BaseTool> tools2 = toolset.getTools(null).toList().blockingGet();

    assertThat(tools1).hasSize(tools2.size());
    for (int i = 0; i < tools1.size(); i++) {
      assertThat(tools1.get(i)).isSameInstanceAs(tools2.get(i));
    }
  }

  @Test
  public void testProcessLlmRequest() {
    LlmRequest.Builder builder =
        LlmRequest.builder().model("test-model").config(GenerateContentConfig.builder().build());

    toolset.processLlmRequest(builder, toolContext).blockingAwait();

    LlmRequest request = builder.build();
    assertThat(request.config()).isPresent();
    GenerateContentConfig config = request.config().get();

    assertThat(config.tools()).isPresent();
    List<Tool> tools = config.tools().get();

    // Find the computer use tool
    Optional<Tool> computerUseTool =
        tools.stream().filter(t -> t.computerUse().isPresent()).findFirst();
    assertThat(computerUseTool).isPresent();
    assertThat(computerUseTool.get().computerUse().get().environment().get().knownEnum())
        .isEqualTo(Environment.Known.ENVIRONMENT_BROWSER);

    // The model gets its predefined actions from computerUse, not from function declarations.
    assertThat(tools.stream().noneMatch(t -> t.functionDeclarations().isPresent())).isTrue();
  }

  @Test
  public void runAsync_firstTurn_sendsComputerUseWithoutDuplicateTools() {
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> events = runAgent(agent);

    assertThat(events).isNotEmpty();
    LlmRequest request = testLlm.getLastRequest();
    List<Tool> tools = request.config().get().tools().get();
    assertThat(tools).hasSize(1);
    assertThat(tools.get(0).computerUse()).isPresent();
    assertThat(mockComputer.initializeCallCount).isEqualTo(1);
    assertThat(request.tools().keySet()).containsAtLeast("click_at", "navigate", "search");
  }

  @Test
  public void runAsync_modelCallsAction_runsComputerAndReturnsScreenshotAsImage() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call-1", "click_at", ImmutableMap.of("x", 500, "y", 500)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastClick).isEqualTo(new int[] {960, 540});
    FunctionResponse response = lastFunctionResponse(testLlm);
    assertThat(response.name()).hasValue("click_at");
    assertThat(response.response().get()).doesNotContainKey("image");
    assertThat(response.response().get()).containsEntry("url", "https://example.com");
    FunctionResponseBlob image = response.parts().get().get(0).inlineData().get();
    assertThat(image.mimeType()).hasValue("image/png");
    assertThat(image.data().get()).isEqualTo(SCREENSHOT);
  }

  @Test
  public void runAsync_modelCallsWait5Seconds_waitsFiveSeconds() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("call-1", "wait_5_seconds", ImmutableMap.of()),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastWait).isEqualTo(Duration.ofSeconds(5));
  }

  @Test
  public void runAsync_imageWithInvalidBase64_keepsImageInResponse() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("call-1", "click_at", ImmutableMap.of("x", 1, "y", 1)),
            createTextLlmResponse("done"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(testLlm)
            .tools(toolset)
            .afterToolCallbackSync((invocationContext, tool, input, toolContext, response) ->
                Optional.of(
                    ImmutableMap.of(
                        "image", ImmutableMap.of("mimetype", "image/png", "data", "%%%"))))
            .build();

    List<Event> unused = runAgent(agent);

    FunctionResponse response = lastFunctionResponse(testLlm);
    assertThat(response.response().get()).containsKey("image");
    assertThat(response.parts()).isEmpty();
  }

  @Test
  public void runAsync_otherToolReturnsImage_keepsImageInResponse() {
    ImmutableMap<String, Object> image =
        ImmutableMap.of("mimetype", "image/png", "data", "iVBORw0K");
    FunctionTool imageTool = FunctionTool.create(ImageTool.class, "screenshot");
    ImageTool.result = ImmutableMap.of("image", image);
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("call-1", "screenshot", ImmutableMap.of()),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(imageTool).build();

    List<Event> unused = runAgent(agent);

    FunctionResponse response = lastFunctionResponse(testLlm);
    assertThat(response.response().get()).containsEntry("image", image);
    assertThat(response.parts()).isEmpty();
  }

  @Test
  public void runAsync_standaloneComputerUseTool_isDeclaredAsFunction() throws Exception {
    ComputerUseTool tool =
        new ComputerUseTool(
            mockComputer,
            BaseComputer.class.getMethod("navigate", String.class),
            new int[] {1920, 1080},
            new int[] {1000, 1000});
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(tool).build();

    List<Event> unused = runAgent(agent);

    LlmRequest request = testLlm.getLastRequest();
    assertThat(request.tools()).containsKey("navigate");
    assertThat(request.config().get().tools().get().get(0).functionDeclarations().get()).hasSize(1);
  }

  @Test
  public void runAsync_customComputerUseToolAfterToolset_isDeclaredAsFunction() throws Exception {
    ComputerUseTool customTool =
        new ComputerUseTool(
            new CustomAction(),
            CustomAction.class.getMethod("refresh"),
            new int[] {1920, 1080},
            new int[] {1000, 1000});
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent =
        LlmAgent.builder().name("agent").model(testLlm).tools(toolset, customTool).build();

    List<Event> unused = runAgent(agent);

    LlmRequest request = testLlm.getLastRequest();
    assertThat(request.tools()).containsKey("refresh");
    assertThat(declaredFunctionNames(request)).containsExactly("refresh");
    assertThat(
            request.config().get().tools().get().stream()
                .anyMatch(t -> t.computerUse().isPresent()))
        .isTrue();
  }

  @Test
  public void runAsync_toolsetWithFunctionTool_declaresOnlyTheFunctionTool() {
    FunctionTool imageTool = FunctionTool.create(ImageTool.class, "screenshot");
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent =
        LlmAgent.builder().name("agent").model(testLlm).tools(toolset, imageTool).build();

    List<Event> unused = runAgent(agent);

    LlmRequest request = testLlm.getLastRequest();
    assertThat(request.tools().keySet()).containsAtLeast("screenshot", "click_at");
    assertThat(declaredFunctionNames(request)).containsExactly("screenshot");
  }

  @Test
  public void runAsync_functionToolNamedLikeComputerAction_throwsDuplicateToolName() {
    FunctionTool navigateTool = FunctionTool.create(NavigateTool.class, "navigate");
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent =
        LlmAgent.builder().name("agent").model(testLlm).tools(navigateTool, toolset).build();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> runAgent(agent));

    assertThat(e).hasMessageThat().contains("Duplicate tool name: navigate");
  }

  @Test
  public void runAsync_standaloneComputerUseToolWithTakenName_throwsDuplicateToolName()
      throws Exception {
    FunctionTool navigateTool = FunctionTool.create(NavigateTool.class, "navigate");
    ComputerUseTool computerTool =
        new ComputerUseTool(
            mockComputer,
            BaseComputer.class.getMethod("navigate", String.class),
            new int[] {1920, 1080},
            new int[] {1000, 1000});
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent =
        LlmAgent.builder().name("agent").model(testLlm).tools(navigateTool, computerTool).build();

    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> runAgent(agent));

    assertThat(e).hasMessageThat().contains("Duplicate tool name: navigate");
  }

  @Test
  public void runAsync_emptyScreenshot_sendsNoImagePart() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("call-1", "go_back", ImmutableMap.of()),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    FunctionResponse response = lastFunctionResponse(testLlm);
    assertThat(response.parts()).isEmpty();
    assertThat(response.response().get()).containsKey("image");
  }

  @Test
  public void runAsync_imageWithEmptyMimeType_keepsImageInResponse() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("call-1", "click_at", ImmutableMap.of("x", 1, "y", 1)),
            createTextLlmResponse("done"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(testLlm)
            .tools(toolset)
            .afterToolCallbackSync((invocationContext, tool, input, toolContext, response) ->
                Optional.of(
                    ImmutableMap.of("image", ImmutableMap.of("mimetype", "", "data", "iVBORw0K"))))
            .build();

    List<Event> unused = runAgent(agent);

    FunctionResponse response = lastFunctionResponse(testLlm);
    assertThat(response.parts()).isEmpty();
    assertThat(response.response().get()).containsKey("image");
  }

  @Test
  public void runAsync_toolsFromGetToolsWithoutToolset_areDeclaredAsFunctions() {
    List<BaseTool> tools = toolset.getTools(null).toList().blockingGet();
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(tools).build();

    List<Event> unused = runAgent(agent);

    LlmRequest request = testLlm.getLastRequest();
    assertThat(request.tools()).containsKey("click_at");
    assertThat(declaredFunctionNames(request)).contains("click_at");
  }

  @Test
  public void runAsync_toolsetSubclassAddsFunctionTool_declaresOnlyTheFunctionTool() {
    FunctionTool imageTool = FunctionTool.create(ImageTool.class, "screenshot");
    ComputerUseToolset subclass =
        new ComputerUseToolset(mockComputer) {
          @Override
          public Flowable<BaseTool> getTools(ReadonlyContext readonlyContext) {
            return super.getTools(readonlyContext).concatWith(Flowable.just(imageTool));
          }
        };
    TestLlm testLlm = createTestLlm(createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(subclass).build();

    List<Event> unused = runAgent(agent);

    LlmRequest request = testLlm.getLastRequest();
    assertThat(request.tools().keySet()).containsAtLeast("screenshot", "click_at");
    assertThat(declaredFunctionNames(request)).containsExactly("screenshot");
  }

  @Test
  public void runAsync_keyCombinationWithKeysString_splitsKeys() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call-1", "key_combination", ImmutableMap.of("keys", "control+c")),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastKeys).containsExactly("control", "c").inOrder();
  }

  @Test
  public void runAsync_scrollAtWithoutMagnitude_usesDefaultMagnitude() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call-1", "scroll_at", ImmutableMap.of("x", 500, "y", 500, "direction", "down")),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastScrollMagnitude).isEqualTo(800);
  }

  @Test
  public void runAsync_keyCombinationWithKeysList_passesKeys() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call-1", "key_combination", ImmutableMap.of("keys", ImmutableList.of("a", "b"))),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastKeys).containsExactly("a", "b").inOrder();
  }

  @Test
  public void runAsync_scrollAtWithMagnitude_keepsMagnitude() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "call-1",
                "scroll_at",
                ImmutableMap.of("x", 500, "y", 500, "direction", "down", "magnitude", 400)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastScrollMagnitude).isEqualTo(400);
  }

  @Test
  public void runAsync_gemini3Actions_runTheMatchingComputerMethods() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("c1", "click", ImmutableMap.of("x", 500, "y", 500)),
            createFunctionCallLlmResponse("c2", "move", ImmutableMap.of("x", 250, "y", 750)),
            createFunctionCallLlmResponse("c3", "press_key", ImmutableMap.of("key", "Enter")),
            createFunctionCallLlmResponse(
                "c4", "hotkey", ImmutableMap.of("keys", ImmutableList.of("Control", "a"))),
            createFunctionCallLlmResponse(
                "c5", "scroll", ImmutableMap.of("x", 500, "y", 500, "direction", "up")),
            createFunctionCallLlmResponse("c6", "take_screenshot", ImmutableMap.of()),
            createFunctionCallLlmResponse("c7", "wait", ImmutableMap.of("seconds", 2.5)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastClick).isEqualTo(new int[] {960, 540});
    assertThat(mockComputer.lastHover).isEqualTo(new int[] {480, 810});
    assertThat(mockComputer.keyPresses)
        .containsExactly(ImmutableList.of("Enter"), ImmutableList.of("Control", "a"))
        .inOrder();
    assertThat(mockComputer.lastScrollDirection).isEqualTo("up");
    assertThat(mockComputer.lastScrollMagnitude).isEqualTo(300);
    assertThat(mockComputer.currentStateCalls).isEqualTo(1);
    assertThat(mockComputer.lastWait).isEqualTo(Duration.ofSeconds(3));
  }

  @Test
  public void runAsync_gemini3DragAndDrop_mapsAndNormalizesStartAndEnd() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "c1",
                "drag_and_drop",
                ImmutableMap.of("start_x", 100, "start_y", 200, "end_x", 500, "end_y", 1000)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastDrag).isEqualTo(new int[] {192, 216, 960, 1079});
  }

  @Test
  public void runAsync_dragAndDropWithLegacyAndStartCoordinates_keepsLegacyCoordinates() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "c1",
                "drag_and_drop",
                ImmutableMap.of(
                    "x",
                    100,
                    "y",
                    200,
                    "destination_x",
                    500,
                    "destination_y",
                    1000,
                    "start_x",
                    900)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastDrag).isEqualTo(new int[] {192, 216, 960, 1079});
  }

  @Test
  public void runAsync_gemini3Type_typesEachCharacterAndPressesEnter() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "c1", "type", ImmutableMap.of("text", "hi", "press_enter", true)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.keyPresses)
        .containsExactly(ImmutableList.of("h"), ImmutableList.of("i"), ImmutableList.of("Enter"))
        .inOrder();
  }

  @Test
  public void processLlmRequest_gemini3Model_excludesUnimplementedActions() {
    LlmRequest.Builder builder = LlmRequest.builder().model("gemini-3.8-flash");

    toolset.processLlmRequest(builder, toolContext).blockingAwait();

    assertThat(
            builder
                .build()
                .config()
                .get()
                .tools()
                .get()
                .get(0)
                .computerUse()
                .get()
                .excludedPredefinedFunctions()
                .get())
        .containsExactly(
            "double_click",
            "triple_click",
            "middle_click",
            "right_click",
            "mouse_down",
            "mouse_up",
            "key_down",
            "key_up");
  }

  @Test
  public void processLlmRequest_gemini2Model_excludesNothing() {
    LlmRequest.Builder builder =
        LlmRequest.builder().model("gemini-2.5-computer-use-preview-10-2025");

    toolset.processLlmRequest(builder, toolContext).blockingAwait();

    assertThat(
            builder
                .build()
                .config()
                .get()
                .tools()
                .get()
                .get(0)
                .computerUse()
                .get()
                .excludedPredefinedFunctions())
        .isEmpty();
  }

  @Test
  public void processLlmRequest_unnumberedCurrentModel_excludesUnimplementedActions() {
    LlmRequest.Builder builder = LlmRequest.builder().model("gemini-flash-latest");

    toolset.processLlmRequest(builder, toolContext).blockingAwait();

    assertThat(
            builder
                .build()
                .config()
                .get()
                .tools()
                .get()
                .get(0)
                .computerUse()
                .get()
                .excludedPredefinedFunctions()
                .get())
        .contains("double_click");
  }

  @Test
  public void processLlmRequest_legacyUnnumberedModel_excludesNothing() {
    LlmRequest.Builder builder = LlmRequest.builder().model("gemini-pro");

    toolset.processLlmRequest(builder, toolContext).blockingAwait();

    assertThat(
            builder
                .build()
                .config()
                .get()
                .tools()
                .get()
                .get(0)
                .computerUse()
                .get()
                .excludedPredefinedFunctions())
        .isEmpty();
  }

  @Test
  public void processLlmRequest_pathPrefixedGemini3Model_excludesUnimplementedActions() {
    for (String model :
        ImmutableList.of(
            "models/gemini-3.8-flash",
            "projects/p/locations/global/publishers/google/models/gemini-3.8-flash")) {
      LlmRequest.Builder builder = LlmRequest.builder().model(model);

      toolset.processLlmRequest(builder, toolContext).blockingAwait();

      assertThat(
              builder
                  .build()
                  .config()
                  .get()
                  .tools()
                  .get()
                  .get(0)
                  .computerUse()
                  .get()
                  .excludedPredefinedFunctions()
                  .get())
          .contains("double_click");
    }
  }

  @Test
  public void processLlmRequest_malformedGemini3Path_excludesNothing() {
    for (String model :
        ImmutableList.of(
            "projects/x/models/gemini-3.8-flash", "models/gemini-flash-latest/gemini-3")) {
      LlmRequest.Builder builder = LlmRequest.builder().model(model);

      toolset.processLlmRequest(builder, toolContext).blockingAwait();

      assertThat(
              builder
                  .build()
                  .config()
                  .get()
                  .tools()
                  .get()
                  .get(0)
                  .computerUse()
                  .get()
                  .excludedPredefinedFunctions())
          .isEmpty();
    }
  }

  @Test
  public void runAsync_safetyDecisionRequiresConfirmation_runsActionOnlyAfterApproval() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("c1", "click", requireConfirmationArgs()),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    List<Event> before = runTurn(runner, session, Content.fromParts(Part.fromText("click")));

    assertThat(mockComputer.lastClick).isNull();
    assertThat(testLlm.getRequests()).hasSize(1);
    FunctionCall confirmationCall = confirmationCall(before);
    assertThat(requestedHint(before)).isEqualTo("Clicking accepts the terms.");

    List<Event> unused = runTurn(runner, session, confirmationResponse(confirmationCall, true));

    assertThat(mockComputer.lastClick).isEqualTo(new int[] {960, 540});
    FunctionResponse response = lastFunctionResponse(testLlm);
    assertThat(response.response().get()).containsEntry("safety_acknowledgement", "true");
  }

  @Test
  public void runAsync_flaggedActionWithOtherActions_runsOnlyTheOthersBeforeApproval() {
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(
                    Content.builder()
                        .role("model")
                        .parts(
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("c1")
                                        .name("click")
                                        .args(requireConfirmationArgs())
                                        .build())
                                .build(),
                            Part.builder()
                                .functionCall(
                                    FunctionCall.builder()
                                        .id("c2")
                                        .name("press_key")
                                        .args(ImmutableMap.of("key", "Enter"))
                                        .build())
                                .build())
                        .build())
                .build(),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    List<Event> unused = runTurn(runner, session, Content.fromParts(Part.fromText("click")));

    // As in Python, only the flagged action waits for the user.
    assertThat(mockComputer.lastClick).isNull();
    assertThat(mockComputer.keyPresses).containsExactly(ImmutableList.of("Enter"));
  }

  @Test
  public void runAsync_severalActionsInOneResponse_runOneAtATimeInOrder() {
    SlowComputer slowComputer = new SlowComputer();
    TestLlm testLlm =
        createTestLlm(
            LlmResponse.builder()
                .content(
                    Content.builder()
                        .role("model")
                        .parts(
                            functionCallPart("c1", "click", ImmutableMap.of("x", 100, "y", 100)),
                            functionCallPart("c2", "move", ImmutableMap.of("x", 200, "y", 200)),
                            functionCallPart("c3", "click", ImmutableMap.of("x", 300, "y", 300)))
                        .build())
                .build(),
            createTextLlmResponse("done"));
    LlmAgent agent =
        LlmAgent.builder()
            .name("agent")
            .model(testLlm)
            .tools(new ComputerUseToolset(slowComputer))
            .build();

    List<Event> unused = runAgent(agent);

    assertThat(slowComputer.maxConcurrentActions.get()).isEqualTo(1);
    assertThat(slowComputer.actions)
        .containsExactly("click 192", "hover 384", "click 576")
        .inOrder();
  }

  @Test
  public void runAsync_parallelSubscribe_runsActionsInModelOrder() {
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      for (int attempt = 0; attempt < 20; attempt++) {
        SlowComputer slowComputer = new SlowComputer();
        TestLlm testLlm =
            createTestLlm(
                LlmResponse.builder()
                    .content(
                        Content.builder()
                            .role("model")
                            .parts(
                                functionCallPart(
                                    "c1", "click", ImmutableMap.of("x", 100, "y", 100)),
                                functionCallPart("c2", "move", ImmutableMap.of("x", 200, "y", 200)),
                                functionCallPart(
                                    "c3", "click", ImmutableMap.of("x", 300, "y", 300)),
                                functionCallPart("c4", "move", ImmutableMap.of("x", 400, "y", 400)))
                            .build())
                    .build(),
                createTextLlmResponse("done"));
        LlmAgent agent =
            LlmAgent.builder()
                .name("agent")
                .model(testLlm)
                .executor(executor)
                .tools(new ComputerUseToolset(slowComputer))
                .build();
        InMemoryRunner runner = new InMemoryRunner(agent);
        Session session =
            runner.sessionService().createSession(runner.appName(), "user").blockingGet();

        List<Event> unused =
            runner
                .runAsync(
                    session.userId(),
                    session.id(),
                    Content.fromParts(Part.fromText("go")),
                    RunConfig.builder()
                        .toolExecutionMode(ToolExecutionMode.PARALLEL_SUBSCRIBE)
                        .build())
                .toList()
                .blockingGet();

        assertThat(slowComputer.maxConcurrentActions.get()).isEqualTo(1);
        assertThat(slowComputer.actions)
            .containsExactly("click 192", "hover 384", "click 576", "hover 768")
            .inOrder();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void runAsync_parallelSubscribeSiblingToolFails_laterActionsDoNotStart() {
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      SlowComputer slowComputer = new SlowComputer();
      BaseTool failingTool =
          new BaseTool("fail", "Always fails.") {
            @Override
            public Optional<FunctionDeclaration> declaration() {
              return Optional.of(FunctionDeclaration.builder().name("fail").build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(
                Map<String, Object> args, ToolContext toolContext) {
              return Single.error(new IllegalStateException("boom"));
            }
          };
      TestLlm testLlm =
          createTestLlm(
              LlmResponse.builder()
                  .content(
                      Content.builder()
                          .role("model")
                          .parts(
                              functionCallPart("c1", "click", ImmutableMap.of("x", 100, "y", 100)),
                              functionCallPart("c2", "fail", ImmutableMap.of()),
                              functionCallPart("c3", "move", ImmutableMap.of("x", 200, "y", 200)))
                          .build())
                  .build());
      LlmAgent agent =
          LlmAgent.builder()
              .name("agent")
              .model(testLlm)
              .executor(executor)
              .tools(new ComputerUseToolset(slowComputer), failingTool)
              .build();
      InMemoryRunner runner = new InMemoryRunner(agent);
      Session session =
          runner.sessionService().createSession(runner.appName(), "user").blockingGet();

      assertThrows(
          RuntimeException.class,
          () ->
              runner
                  .runAsync(
                      session.userId(),
                      session.id(),
                      Content.fromParts(Part.fromText("go")),
                      RunConfig.builder()
                          .toolExecutionMode(ToolExecutionMode.PARALLEL_SUBSCRIBE)
                          .build())
                  .blockingSubscribe());
      // Let any wrongly released action reach the computer before checking.
      Thread.sleep(200);

      assertThat(slowComputer.actions).doesNotContain("hover 384");
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void runAsync_safetyDecisionRejected_doesNotRunAction() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("c1", "click", requireConfirmationArgs()),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    List<Event> before = runTurn(runner, session, Content.fromParts(Part.fromText("click")));
    List<Event> unused =
        runTurn(runner, session, confirmationResponse(confirmationCall(before), false));

    assertThat(mockComputer.lastClick).isNull();
    assertThat(lastFunctionResponse(testLlm).response().get())
        .containsEntry("error", "This tool call is rejected.");
  }

  @Test
  public void runAsync_gemini3ActionsWithoutOptionalArgs_useDefaults() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("c1", "scroll", ImmutableMap.of("x", 500, "y", 500)),
            createFunctionCallLlmResponse("c2", "wait", ImmutableMap.of()),
            createFunctionCallLlmResponse("c3", "type", ImmutableMap.of("text", "a")),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastScrollDirection).isEqualTo("down");
    assertThat(mockComputer.lastScrollMagnitude).isEqualTo(300);
    assertThat(mockComputer.lastWait).isEqualTo(Duration.ofSeconds(1));
    assertThat(mockComputer.keyPresses).containsExactly(ImmutableList.of("a"));
  }

  @Test
  public void runAsync_waitWithNegativeSeconds_waitsZero() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse("c1", "wait", ImmutableMap.of("seconds", -2)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();

    List<Event> unused = runAgent(agent);

    assertThat(mockComputer.lastWait).isEqualTo(Duration.ZERO);
  }

  @Test
  public void typeText_emptyText_returnsCurrentState() {
    ComputerState unused = mockComputer.typeText("", false).blockingGet();

    assertThat(mockComputer.keyPresses).isEmpty();
    assertThat(mockComputer.currentStateCalls).isEqualTo(1);
  }

  @Test
  public void runAsync_safetyDecisionWithoutExplanation_usesDefaultHint() {
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "c1",
                "click",
                ImmutableMap.of(
                    "x",
                    500,
                    "y",
                    500,
                    "safety_decision",
                    ImmutableMap.of("decision", "require_confirmation"))),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(toolset).build();
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();

    List<Event> events = runTurn(runner, session, Content.fromParts(Part.fromText("click")));

    assertThat(requestedHint(events))
        .isEqualTo("This computer use action requires safety confirmation.");
  }

  @Test
  public void runAsync_customToolDeclaringStartX_keepsNormalizedStartCoordinates()
      throws Exception {
    CustomDrag customDrag = new CustomDrag();
    ComputerUseTool tool =
        new ComputerUseTool(
            customDrag,
            CustomDrag.class.getMethod("dragAndDrop", int.class, int.class),
            new int[] {1920, 1080},
            new int[] {1000, 1000});
    TestLlm testLlm =
        createTestLlm(
            createFunctionCallLlmResponse(
                "c1", "drag_and_drop", ImmutableMap.of("start_x", 500, "start_y", 500)),
            createTextLlmResponse("done"));
    LlmAgent agent = LlmAgent.builder().name("agent").model(testLlm).tools(tool).build();

    List<Event> unused = runAgent(agent);

    assertThat(customDrag.lastStart).isEqualTo(new int[] {960, 540});
  }

  @Test
  public void testProcessLlmRequest_withComputerError() {
    mockComputer.nextError = new RuntimeException("Computer failure");
    LlmRequest.Builder builder =
        LlmRequest.builder().model("test-model").config(GenerateContentConfig.builder().build());

    assertThrows(
        RuntimeException.class,
        () -> toolset.processLlmRequest(builder, toolContext).blockingAwait());
  }

  private static List<Event> runAgent(LlmAgent agent) {
    InMemoryRunner runner = new InMemoryRunner(agent);
    Session session = runner.sessionService().createSession(runner.appName(), "user").blockingGet();
    return runner
        .runAsync(session.userId(), session.id(), Content.fromParts(Part.fromText("click")))
        .toList()
        .blockingGet();
  }

  private static ImmutableList<String> declaredFunctionNames(LlmRequest request) {
    return request.config().get().tools().get().stream()
        .flatMap(t -> t.functionDeclarations().orElse(ImmutableList.of()).stream())
        .map(d -> d.name().orElse(""))
        .collect(toImmutableList());
  }

  private static ImmutableMap<String, Object> requireConfirmationArgs() {
    return ImmutableMap.of(
        "x",
        500,
        "y",
        500,
        "safety_decision",
        ImmutableMap.of(
            "decision", "require_confirmation", "explanation", "Clicking accepts the terms."));
  }

  private static List<Event> runTurn(InMemoryRunner runner, Session session, Content message) {
    return runner.runAsync(session.userId(), session.id(), message).toList().blockingGet();
  }

  private static FunctionCall confirmationCall(List<Event> events) {
    return events.stream()
        .flatMap(e -> Functions.getAskUserConfirmationFunctionCalls(e).stream())
        .collect(onlyElement());
  }

  private static Part functionCallPart(String id, String name, ImmutableMap<String, Object> args) {
    return Part.builder()
        .functionCall(FunctionCall.builder().id(id).name(name).args(args).build())
        .build();
  }

  private static String requestedHint(List<Event> events) {
    return events.stream()
        .flatMap(e -> e.actions().requestedToolConfirmations().values().stream())
        .map(ToolConfirmation::hint)
        .collect(onlyElement());
  }

  private static Content confirmationResponse(FunctionCall confirmationCall, boolean confirmed) {
    return Content.fromParts(
        Part.builder()
            .functionResponse(
                FunctionResponse.builder()
                    .id(confirmationCall.id().get())
                    .name(confirmationCall.name().get())
                    .response(ImmutableMap.of("confirmed", confirmed)))
            .build());
  }

  private static FunctionResponse lastFunctionResponse(TestLlm testLlm) {
    return testLlm.getLastRequest().contents().stream()
        .flatMap(c -> c.parts().orElse(ImmutableList.of()).stream())
        .flatMap(p -> p.functionResponse().stream())
        .collect(onlyElement());
  }

  /** A function tool whose result carries an image map, like a computer use tool. */
  public static final class ImageTool {
    static ImmutableMap<String, Object> result;

    public static ImmutableMap<String, Object> screenshot() {
      return result;
    }
  }

  /** A function tool whose name collides with a computer use action. */
  public static final class NavigateTool {
    public static ImmutableMap<String, Object> navigate(String url) {
      return ImmutableMap.of();
    }
  }

  /** A custom drag action that takes the Gemini 3.x start coordinates. */
  public static final class CustomDrag {
    int[] lastStart;

    @Schema(name = "drag_and_drop")
    public Single<ComputerState> dragAndDrop(
        @Schema(name = "start_x") int startX, @Schema(name = "start_y") int startY) {
      lastStart = new int[] {startX, startY};
      return Single.just(ComputerState.create(SCREENSHOT, "https://example.com"));
    }
  }

  /** A custom action outside {@link BaseComputer}. */
  public static final class CustomAction {
    public Single<ComputerState> refresh() {
      return Single.just(ComputerState.create(SCREENSHOT, "https://example.com"));
    }
  }

  /** A computer whose actions finish asynchronously, recording any overlap between them. */
  private static final class SlowComputer extends MockComputer {
    final List<String> actions = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger runningActions = new AtomicInteger();
    final AtomicInteger maxConcurrentActions = new AtomicInteger();

    private Single<ComputerState> slowAction(String action) {
      return Single.defer(() -> {
        maxConcurrentActions.accumulateAndGet(runningActions.incrementAndGet(), Math::max);
        actions.add(action);
        return Single.timer(50, MILLISECONDS)
            .map(unused -> ComputerState.create(SCREENSHOT, "https://example.com"))
            // Counted as finished before the result reaches the next action.
            .doOnEvent((state, error) -> runningActions.decrementAndGet());
      });
    }

    @Override
    public Single<ComputerState> clickAt(int x, int y) {
      return slowAction("click " + x);
    }

    @Override
    public Single<ComputerState> hoverAt(int x, int y) {
      return slowAction("hover " + x);
    }
  }

  private static class MockComputer implements BaseComputer {
    int initializeCallCount = 0;
    int[] lastClick;
    int[] lastHover;
    int[] lastDrag;
    List<String> lastKeys;
    final List<List<String>> keyPresses = new ArrayList<>();
    int currentStateCalls;
    Integer lastScrollMagnitude;
    String lastScrollDirection;
    Duration lastWait;
    Throwable nextError = null;

    @Override
    public Completable initialize() {
      if (nextError != null) {
        return Completable.error(nextError);
      }
      this.initializeCallCount++;
      return Completable.complete();
    }

    @Override
    public Single<int[]> screenSize() {
      if (nextError != null) {
        return Single.error(nextError);
      }
      return Single.just(new int[] {1920, 1080});
    }

    @Override
    public Single<ComputerEnvironment> environment() {
      if (nextError != null) {
        return Single.error(nextError);
      }
      return Single.just(ComputerEnvironment.ENVIRONMENT_BROWSER);
    }

    @Override
    public Single<ComputerState> openWebBrowser() {
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> clickAt(int x, int y) {
      lastClick = new int[] {x, y};
      return Single.just(ComputerState.create(SCREENSHOT, "https://example.com"));
    }

    @Override
    public Single<ComputerState> hoverAt(int x, int y) {
      lastHover = new int[] {x, y};
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> typeTextAt(
        int x, int y, String text, Boolean pressEnter, Boolean clearBeforeTyping) {
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> scrollDocument(String direction) {
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> scrollAt(int x, int y, String direction, int magnitude) {
      lastScrollDirection = direction;
      lastScrollMagnitude = magnitude;
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> wait(Duration duration) {
      lastWait = duration;
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> goBack() {
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> goForward() {
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> search() {
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> navigate(String url) {
      return Single.just(ComputerState.builder().screenshot(new byte[0]).url(url).build());
    }

    @Override
    public Single<ComputerState> keyCombination(List<String> keys) {
      lastKeys = keys;
      keyPresses.add(keys);
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> dragAndDrop(int x, int y, int destinationX, int destinationY) {
      lastDrag = new int[] {x, y, destinationX, destinationY};
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Single<ComputerState> currentState() {
      currentStateCalls++;
      return Single.just(ComputerState.builder().screenshot(new byte[0]).build());
    }

    @Override
    public Completable close() {
      return Completable.complete();
    }
  }
}
