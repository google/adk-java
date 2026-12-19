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

package com.google.adk.flows.llmflows;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;

import com.google.adk.agents.ActiveStreamingTool;
import com.google.adk.agents.Callbacks.AfterToolCallback;
import com.google.adk.agents.Callbacks.BeforeToolCallback;
import com.google.adk.agents.Callbacks.OnToolErrorCallback;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.Role;
import com.google.adk.agents.RunConfig.ToolExecutionMode;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.events.ToolConfirmation;
import com.google.adk.models.FunctionCallIds;
import com.google.adk.platform.UuidProvider;
import com.google.adk.telemetry.Instrumentation;
import com.google.adk.telemetry.Instrumentation.ToolExecution;
import com.google.adk.telemetry.Tracing;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.tools.computeruse.ComputerUseTool;
import com.google.adk.workflow.NodeRunner;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponsePart;
import com.google.genai.types.Part;
import io.opentelemetry.context.Context;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.SerialDisposable;
import io.reactivex.rxjava3.functions.Function;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Utility class for handling function calls. */
public final class Functions {
  /** The function call name for the request confirmation function. */
  public static final String REQUEST_CONFIRMATION_FUNCTION_CALL_NAME = "adk_request_confirmation";

  /** Session state key for storing the security policy outcomes for tool calls. */
  public static final String TOOL_CALL_SECURITY_STATES = "adk_tool_call_security_states";

  private static final Logger logger = LoggerFactory.getLogger(Functions.class);

  static final String UNNAMED_TOOL = "<unnamed>";
  private static final String TOOL_NOT_FOUND_ERROR =
      "No tool with the requested name is registered";

  /** Generates a unique ID for a function call. */
  public static String generateClientFunctionCallId() {
    return FunctionCallIds.generateClientFunctionCallId();
  }

  /**
   * Populates missing function call IDs in the provided event's content.
   *
   * <p>If the event contains function calls without an ID, this method generates a unique
   * client-side ID for each and updates the event content.
   *
   * @param modelResponseEvent The event potentially containing function calls.
   */
  public static void populateClientFunctionCallId(Event modelResponseEvent) {
    populateClientFunctionCallId(modelResponseEvent, UuidProvider.SYSTEM);
  }

  /**
   * Populates missing function call IDs in the provided event's content using the given {@link
   * UuidProvider}.
   *
   * @param modelResponseEvent The event potentially containing function calls.
   * @param uuidProvider The provider used to mint new function call IDs.
   */
  public static void populateClientFunctionCallId(
      Event modelResponseEvent, UuidProvider uuidProvider) {
    Optional<Content> originalContentOptional = modelResponseEvent.content();
    if (originalContentOptional.isEmpty()) {
      return;
    }
    Content originalContent = originalContentOptional.get();
    List<Part> originalParts = originalContent.parts().orElse(ImmutableList.of());
    if (originalParts.stream().noneMatch(part -> part.functionCall().isPresent())) {
      return; // No function calls to process
    }

    List<Part> newParts = new ArrayList<>();
    boolean modified = false;
    for (Part part : originalParts) {
      if (part.functionCall().isPresent()) {
        FunctionCall functionCall = part.functionCall().get();
        if (functionCall.id().isEmpty() || functionCall.id().get().isEmpty()) {
          FunctionCall updatedFunctionCall =
              functionCall.toBuilder()
                  .id(FunctionCallIds.generateClientFunctionCallId(uuidProvider))
                  .build();
          newParts.add(part.toBuilder().functionCall(updatedFunctionCall).build());
          modified = true;
        } else {
          newParts.add(part); // Keep original part if ID exists
        }
      } else {
        newParts.add(part); // Keep non-function call parts
      }
    }

    if (modified) {
      String role =
          originalContent
              .role()
              .orElseThrow(() ->
                  new IllegalStateException(
                      "Content role is missing in event: " + modelResponseEvent.id()));
      Content newContent = Content.builder().role(role).parts(newParts).build();
      modelResponseEvent.setContent(newContent);
    }
  }

  /** Handles standard, non-streaming function calls. */
  public static Maybe<Event> handleFunctionCalls(
      InvocationContext invocationContext, Event functionCallEvent, Map<String, BaseTool> tools) {
    return handleFunctionCalls(invocationContext, functionCallEvent, tools, ImmutableMap.of());
  }

  /** Handles standard, non-streaming function calls with tool confirmations. */
  public static Maybe<Event> handleFunctionCalls(
      InvocationContext invocationContext,
      Event functionCallEvent,
      Map<String, BaseTool> tools,
      Map<String, ToolConfirmation> toolConfirmations) {
    ImmutableList<FunctionCall> functionCalls = functionCallEvent.functionCalls();

    Context parentContext = Context.current();
    Function<FunctionCall, Maybe<Event>> functionCallMapper =
        getFunctionCallMapper(invocationContext, tools, toolConfirmations, false, parentContext);

    // When a call's child node waits, the calls that already finished keep their responses, in
    // call order, as in Python. Other failures keep nothing, as before.
    Map<Integer, Event> finished = new ConcurrentSkipListMap<>();
    Map<FunctionCall, Integer> callIndex = new IdentityHashMap<>();
    for (int i = 0; i < functionCalls.size(); i++) {
      callIndex.put(functionCalls.get(i), i);
    }
    Observable<Event> functionResponseEventsObservable =
        buildToolExecutionObservable(
            invocationContext,
            functionCalls,
            tools,
            call ->
                functionCallMapper
                    .apply(call)
                    .doOnSuccess(event -> finished.put(callIndex.get(call), event)));
    return functionResponseEventsObservable
        .toList()
        .toMaybe()
        .onErrorResumeNext(error ->
            NodeRunner.isWaitSignal(error)
                ? Maybe.error(
                    new WaitWithFinishedResponses(
                        error, keptResponses(invocationContext, finished.values())))
                : Maybe.error(error))
        .compose(Tracing.withContext(parentContext))
        .flatMap(events -> {
          if (events.isEmpty()) {
            return Maybe.empty();
          }
          Optional<Event> maybeMergedEvent =
              Functions.mergeParallelFunctionResponseEvents(invocationContext, events);
          if (maybeMergedEvent.isEmpty()) {
            return Maybe.empty();
          }
          var mergedEvent = maybeMergedEvent.get();

          if (events.size() > 1) {
            return Maybe.just(mergedEvent)
                .compose(
                    Tracing.<Event>trace("execute_tool (merged)")
                        .setParent(parentContext)
                        .onSuccess((span, event) ->
                            Tracing.traceMergedToolCalls(span, event.id(), event)));
          }
          return Maybe.just(mergedEvent);
        });
  }

  /**
   * Handles function calls in a live/streaming context, supporting background execution and stream
   * termination.
   */
  public static Maybe<Event> handleFunctionCallsLive(
      InvocationContext invocationContext, Event functionCallEvent, Map<String, BaseTool> tools) {
    return handleFunctionCallsLive(invocationContext, functionCallEvent, tools, ImmutableMap.of());
  }

  /**
   * Handles function calls in a live/streaming context with tool confirmations, supporting
   * background execution and stream termination.
   */
  public static Maybe<Event> handleFunctionCallsLive(
      InvocationContext invocationContext,
      Event functionCallEvent,
      Map<String, BaseTool> tools,
      Map<String, ToolConfirmation> toolConfirmations) {
    ImmutableList<FunctionCall> functionCalls = functionCallEvent.functionCalls();

    Context parentContext = Context.current();
    Function<FunctionCall, Maybe<Event>> functionCallMapper =
        getFunctionCallMapper(invocationContext, tools, toolConfirmations, true, parentContext);

    Observable<Event> responseEventsObservable =
        buildToolExecutionObservable(invocationContext, functionCalls, tools, functionCallMapper);

    return responseEventsObservable
        .toList()
        .toMaybe()
        .compose(Tracing.withContext(parentContext))
        .flatMap(events -> {
          if (events.isEmpty()) {
            return Maybe.empty();
          }
          return Maybe.fromOptional(
              Functions.mergeParallelFunctionResponseEvents(invocationContext, events));
        });
  }

  /**
   * Builds the tool-execution {@link Observable} for the configured {@link ToolExecutionMode}.
   *
   * <ul>
   *   <li>{@link ToolExecutionMode#SEQUENTIAL} (or a single call, where parallelism is moot) uses
   *       {@code concatMapMaybe}: each tool is subscribed only after the previous one completes.
   *   <li>{@link ToolExecutionMode#PARALLEL} (the default) uses {@code concatMapEager}: all tools
   *       are subscribed eagerly on the caller thread. Async tools therefore run concurrently, but
   *       tools that block the subscribing thread still execute sequentially. This matches the
   *       historical behavior of the default mode.
   *   <li>{@link ToolExecutionMode#PARALLEL_SUBSCRIBE} uses {@code concatMapEager} and additionally
   *       subscribes each tool on a worker scheduler, so blocking tools also run concurrently. Each
   *       computer use action still starts after the previous one finishes, in model order. {@code
   *       concatMapEager} preserves input order required by {@link
   *       #mergeParallelFunctionResponseEvents}.
   * </ul>
   */
  private static Observable<Event> buildToolExecutionObservable(
      InvocationContext invocationContext,
      List<FunctionCall> functionCalls,
      Map<String, BaseTool> tools,
      Function<FunctionCall, Maybe<Event>> functionCallMapper) {
    ToolExecutionMode mode = invocationContext.runConfig().toolExecutionMode();
    boolean sequential = mode == ToolExecutionMode.SEQUENTIAL || functionCalls.size() <= 1;
    if (sequential) {
      return Observable.fromIterable(functionCalls).concatMapMaybe(functionCallMapper);
    }
    if (mode == ToolExecutionMode.PARALLEL_SUBSCRIBE) {
      Scheduler scheduler = resolveWorkerScheduler(invocationContext);
      return Observable.defer(() -> {
        // Computer use actions would otherwise start in whatever order the workers pick them
        // up, so each one waits for the previous one to finish, keeping the model's order.
        AtomicReference<Completable> previousComputerAction =
            new AtomicReference<>(Completable.complete());
        return Observable.fromIterable(functionCalls)
            .concatMapEager(call -> {
              Observable<Event> onWorker =
                  functionCallMapper.apply(call).toObservable().subscribeOn(scheduler);
              if (!(call.name().map(tools::get).orElse(null) instanceof ComputerUseTool)) {
                return onWorker;
              }
              CompletableSubject done = CompletableSubject.create();
              Completable previous = previousComputerAction.getAndSet(done);
              // Only a finished action releases the next one; an error or a disposal ends the
              // whole batch, so the actions after it never start.
              return previous.andThen(onWorker).doOnComplete(done::onComplete);
            });
      });
    }
    // PARALLEL (and NONE, which defaults to PARALLEL): eager subscribe on the caller thread,
    // without offloading to a worker. Async tools run concurrently; blocking tools still block.
    return Observable.fromIterable(functionCalls)
        .concatMapEager(call -> functionCallMapper.apply(call).toObservable());
  }

  /**
   * Returns the scheduler for the work this invocation hands to a worker (tool calls in {@code
   * ToolExecutionMode.PARALLEL_SUBSCRIBE} mode and the live send loop): the agent's executor when
   * set, otherwise the invocation's scheduler.
   */
  static Scheduler resolveWorkerScheduler(InvocationContext invocationContext) {
    if (invocationContext.agent() instanceof LlmAgent llmAgent) {
      return llmAgent.executor().map(Schedulers::from).orElseGet(invocationContext::scheduler);
    }
    return invocationContext.scheduler();
  }

  private static Function<FunctionCall, Maybe<Event>> getFunctionCallMapper(
      InvocationContext invocationContext,
      Map<String, BaseTool> tools,
      Map<String, ToolConfirmation> toolConfirmations,
      boolean isLive,
      Context parentContext) {
    return functionCall ->
        Maybe.defer(() -> {
              String rawName = functionCall.name().orElse("");
              BaseTool resolvedTool = tools.get(rawName);
              BaseTool tool =
                  resolvedTool != null
                      ? resolvedTool
                      : new MissingTool(rawName.isEmpty() ? UNNAMED_TOOL : rawName);
              ToolContext toolContext =
                  ToolContext.builder(invocationContext)
                      .functionCallId(functionCall.id().orElse(""))
                      .toolConfirmation(functionCall.id().map(toolConfirmations::get).orElse(null))
                      .build();

              Map<String, Object> functionArgs =
                  functionCall.args().map(HashMap::new).orElse(new HashMap<>());

              return postProcessFunctionResult(
                  invocationContext,
                  tool,
                  tools,
                  functionCall,
                  functionArgs,
                  toolContext,
                  isLive,
                  parentContext);
            })
            .compose(Tracing.withContext(parentContext));
  }

  /**
   * Processes a single function call in a live context. Manages starting, stopping, and running
   * tools.
   */
  private static Maybe<Map<String, Object>> processFunctionLive(
      InvocationContext invocationContext,
      BaseTool tool,
      ToolContext toolContext,
      FunctionCall functionCall,
      Map<String, Object> args) {
    // Case 1: Handle a call to stopStreaming
    if (functionCall.name().filter("stopStreaming"::equals).isPresent()
        && args.containsKey("functionName")) {
      String functionNameToStop = (String) args.get("functionName");
      ActiveStreamingTool activeTool =
          invocationContext.activeStreamingTools().get(functionNameToStop);
      if (activeTool != null) {
        // Dispose the running task if it exists and is not disposed
        if (activeTool.task() != null && !activeTool.task().isDisposed()) {
          activeTool.task().dispose();
        }
        // Close the associated output stream if it exists
        if (activeTool.stream() != null) {
          activeTool.stream().close();
        }
        invocationContext.activeStreamingTools().remove(functionNameToStop);
        logger.info("Successfully stopped streaming function {}", functionNameToStop);
        return Maybe.just(
            ImmutableMap.of(
                "status", "Successfully stopped streaming function " + functionNameToStop));
      } else {
        logger.warn("No active streaming function named {} found to stop", functionNameToStop);
        return Maybe.just(
            ImmutableMap.of("status", "No active streaming function named " + functionNameToStop));
      }
    }

    // Case 2: Handle a streaming-capable tool (FunctionTool with Flowable return type)
    if (tool instanceof FunctionTool functionTool) {
      if (functionTool.isStreaming()) {
        SerialDisposable task = new SerialDisposable();
        try {
          Flowable<Map<String, Object>> toolOutputStream =
              functionTool.callLive(args, toolContext, invocationContext);

          // Set before subscribing so the send loop copies requests sent while the tool is
          // starting.
          invocationContext
              .activeStreamingTools()
              .computeIfAbsent(tool.name(), unused -> new ActiveStreamingTool())
              .task(task);

          // Subscribe to the tool's output to process results in the background.
          task.set(
              toolOutputStream.subscribe(
                  result -> {
                    String resultText = "Function " + tool.name() + " returned: " + result;
                    Content updateContent =
                        Content.builder().role(Role.USER).parts(Part.fromText(resultText)).build();
                    invocationContext.liveRequestQueue().get().content(updateContent);
                  },
                  error -> {
                    logger.error("Error in streaming tool " + tool.name(), error);
                    // Marks the call as stopped so the send loop no longer copies requests into
                    // its input stream. A SerialDisposable reports isDisposed() as true only once
                    // it is disposed itself, not when the subscription it holds ends.
                    task.dispose();
                  },
                  () -> {
                    logger.info("Streaming tool {} completed.", tool.name());
                    invocationContext.activeStreamingTools().remove(tool.name());
                  }));

          return Maybe.just(
              ImmutableMap.of(
                  "status", "The function is running asynchronously and the results are pending."));

        } catch (Exception e) {
          // Marks the call as stopped so the send loop does not copy requests into the tool's input
          // stream after startup fails.
          task.dispose();
          logger.error("Failed to start streaming tool: " + tool.name(), e);
          return Maybe.error(e);
        }
      }
    }

    // Case 3: Fallback for regular, non-streaming tools
    return callTool(tool, args, toolContext);
  }

  public static Set<String> getLongRunningFunctionCalls(
      List<FunctionCall> functionCalls, Map<String, BaseTool> tools) {
    Set<String> longRunningFunctionCalls = new HashSet<>();
    for (FunctionCall functionCall : functionCalls) {
      // Streamed function-call chunks may carry no name; skip them.
      String name = functionCall.name().orElse(null);
      if (name == null || !tools.containsKey(name)) {
        continue;
      }
      BaseTool tool = tools.get(name);
      if (tool != null && tool.longRunning()) {
        longRunningFunctionCalls.add(functionCall.id().orElse(""));
      }
    }
    return longRunningFunctionCalls;
  }

  /**
   * Returns the most recent function-call event whose call id matches a function response in the
   * last event, or empty. Mirrors Python ADK's {@code find_matching_function_call}.
   */
  public static Optional<Event> findMatchingFunctionCallEvent(List<Event> events) {
    if (events.isEmpty()) {
      return Optional.empty();
    }
    Set<String> responseIds = new HashSet<>();
    for (FunctionResponse functionResponse : Iterables.getLast(events).functionResponses()) {
      functionResponse.id().ifPresent(responseIds::add);
    }
    if (responseIds.isEmpty()) {
      return Optional.empty();
    }
    for (int i = events.size() - 2; i >= 0; i--) {
      Event event = events.get(i);
      for (FunctionCall functionCall : event.functionCalls()) {
        if (functionCall.id().isPresent() && responseIds.contains(functionCall.id().get())) {
          return Optional.of(event);
        }
      }
    }
    return Optional.empty();
  }

  /**
   * Returns whether the event emits a long-running function call still awaiting a response (e.g. a
   * HITL request). Mirrors Python ADK v1's {@code should_pause_invocation}.
   */
  public static boolean hasPendingLongRunningCall(Event event) {
    Set<String> longRunningToolIds = event.longRunningToolIds().orElse(ImmutableSet.of());
    if (longRunningToolIds.isEmpty()) {
      return false;
    }
    for (FunctionCall functionCall : event.functionCalls()) {
      if (functionCall.id().isPresent() && longRunningToolIds.contains(functionCall.id().get())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns whether either of the last two events emits a long-running call, meaning the legacy
   * resumption flow should pause instead of calling the model again. Responses are not matched
   * against calls: a long-running tool that returns a value in the same turn still pauses, because
   * its call event is inside the window. The resumable flow does not use this -- it decides in
   * {@code StepResume}, which does match responses.
   */
  static boolean hasPendingLongRunningCall(List<Event> events) {
    int from = Math.max(0, events.size() - 2);
    for (int i = events.size() - 1; i >= from; i--) {
      if (hasPendingLongRunningCall(events.get(i))) {
        return true;
      }
    }
    return false;
  }

  private static Maybe<Event> postProcessFunctionResult(
      InvocationContext invocationContext,
      BaseTool tool,
      Map<String, BaseTool> tools,
      FunctionCall functionCall,
      Map<String, Object> functionArgs,
      ToolContext toolContext,
      boolean isLive,
      Context parentContext) {
    return Maybe.using(
        () ->
            Instrumentation.recordToolExecution(
                tool, invocationContext.agent(), functionArgs, parentContext),
        toolExecution -> {
          Context toolOtelContext = toolExecution.context().otelContext();
          Maybe<Event> responseEvent;
          if (tool instanceof MissingTool) {
            // Let before-tool callbacks answer first; otherwise skip after-tool callbacks.
            responseEvent =
                Maybe.defer(() ->
                        maybeInvokeBeforeToolCall(
                            invocationContext, tool, functionArgs, toolContext))
                    .compose(Tracing.withContext(toolOtelContext))
                    .flatMap(beforeResult ->
                        applyAfterToolAndBuildEvent(
                            beforeResult,
                            invocationContext,
                            tool,
                            functionArgs,
                            toolContext,
                            toolOtelContext))
                    .switchIfEmpty(
                        Maybe.defer(() ->
                                respondToolNotFound(
                                    invocationContext,
                                    tool,
                                    tools,
                                    functionArgs,
                                    toolContext,
                                    toolOtelContext))
                            .compose(Tracing.withContext(toolOtelContext)));
          } else {
            Maybe<Map<String, Object>> maybeFunctionResult =
                Maybe.defer(() ->
                        maybeInvokeBeforeToolCall(
                            invocationContext, tool, functionArgs, toolContext))
                    .compose(Tracing.withContext(toolOtelContext))
                    .switchIfEmpty(
                        Maybe.defer(() ->
                                isLive
                                    ? processFunctionLive(
                                        invocationContext,
                                        tool,
                                        toolContext,
                                        functionCall,
                                        functionArgs)
                                    : callTool(tool, functionArgs, toolContext))
                            .compose(Tracing.withContext(toolOtelContext)));
            responseEvent =
                processFunctionResult(
                    maybeFunctionResult,
                    invocationContext,
                    tool,
                    functionArgs,
                    toolContext,
                    isLive,
                    toolOtelContext);
          }
          return responseEvent
              .compose(Tracing.withContext(toolOtelContext))
              .doOnSuccess(event -> toolExecution.context().setFunctionResponseEvent(event))
              // A child node waiting on the user pauses the tool call rather than failing it.
              .doOnError(error -> {
                if (!NodeRunner.isWaitSignal(error)) {
                  toolExecution.setError(error);
                }
              });
        },
        ToolExecution::close);
  }

  private static Maybe<Event> respondToolNotFound(
      InvocationContext invocationContext,
      BaseTool tool,
      Map<String, BaseTool> tools,
      Map<String, Object> functionArgs,
      ToolContext toolContext,
      Context toolOtelContext) {
    String availableToolNames = tools.isEmpty() ? "none" : String.join(", ", tools.keySet());
    IllegalArgumentException lookupError =
        new IllegalArgumentException(
            TOOL_NOT_FOUND_ERROR + ". The tools you can call are: " + availableToolNames + ".");
    return Maybe.defer(() ->
            handleOnToolErrorCallback(
                invocationContext, tool, functionArgs, toolContext, lookupError))
        .compose(Tracing.withContext(toolOtelContext))
        .switchIfEmpty(
            Maybe.fromCallable(() -> {
              // The name itself is model-provided, so log only the shape of the miss.
              logger.warn(
                  "Model called a tool name that is not registered; {} tool(s) available.",
                  tools.size());
              return buildToolNotFoundResponse(tool.name(), availableToolNames);
            }))
        .map(response -> buildResponseEvent(tool, response, toolContext, invocationContext));
  }

  private static ImmutableMap<String, Object> buildToolNotFoundResponse(
      String toolName, String availableToolNames) {
    return ImmutableMap.of(
        "error",
        String.format(
            "Invoking `%s()` failed as no tool with that name is available. The tools you can call"
                + " are: %s. You could retry, but it is IMPORTANT that you only call a tool from"
                + " that list.",
            toolName, availableToolNames));
  }

  /**
   * Returns whether {@code tool} is the placeholder created for an unregistered tool name.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  @Experimental
  public static boolean isMissingTool(BaseTool tool) {
    return tool instanceof MissingTool;
  }

  /** Stands in for an unregistered tool name so callbacks receive a {@link BaseTool}. */
  private static final class MissingTool extends BaseTool {
    MissingTool(String name) {
      super(name, "Tool not found");
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
      return Single.error(new IllegalStateException(TOOL_NOT_FOUND_ERROR));
    }
  }

  private static Maybe<Event> processFunctionResult(
      Maybe<Map<String, Object>> maybeFunctionResult,
      InvocationContext invocationContext,
      BaseTool tool,
      Map<String, Object> functionArgs,
      ToolContext toolContext,
      boolean isLive,
      Context toolOtelContext) {
    return maybeFunctionResult
        .map(Optional::of)
        .defaultIfEmpty(Optional.empty())
        .onErrorResumeNext(t -> {
          // A waiting child node must end the agent's run, so error callbacks cannot handle it.
          if (NodeRunner.isWaitSignal(t)) {
            return Single.error(t);
          }
          Maybe<Map<String, Object>> errorCallbackResult =
              Maybe.defer(() ->
                      handleOnToolErrorCallback(
                          invocationContext, tool, functionArgs, toolContext, t))
                  .compose(Tracing.withContext(toolOtelContext));
          Maybe<Optional<Map<String, Object>>> mappedResult;
          if (isLive) {
            // In live mode, handle null results from the error callback gracefully.
            mappedResult = errorCallbackResult.map(Optional::ofNullable);
          } else {
            // In non-live mode, a null result from the error callback will cause an NPE
            // when wrapped with Optional.of(), potentially matching prior behavior.
            mappedResult = errorCallbackResult.map(Optional::of);
          }
          return mappedResult.switchIfEmpty(Single.error(t));
        })
        .flatMapMaybe(optionalInitialResult ->
            applyAfterToolAndBuildEvent(
                optionalInitialResult.orElse(null),
                invocationContext,
                tool,
                functionArgs,
                toolContext,
                toolOtelContext));
  }

  private static Maybe<Event> applyAfterToolAndBuildEvent(
      @Nullable Map<String, Object> initialFunctionResult,
      InvocationContext invocationContext,
      BaseTool tool,
      Map<String, Object> functionArgs,
      ToolContext toolContext,
      Context toolOtelContext) {
    // A task delegation answers when its task ends, so no callback may answer it now.
    if (LlmAgent.delegatesTask(tool)
        && (initialFunctionResult == null || initialFunctionResult.isEmpty())) {
      return Maybe.empty();
    }

    return Maybe.defer(() ->
            maybeInvokeAfterToolCall(
                invocationContext, tool, functionArgs, toolContext, initialFunctionResult))
        .compose(Tracing.withContext(toolOtelContext))
        .map(Optional::of)
        .defaultIfEmpty(Optional.ofNullable(initialFunctionResult))
        .flatMapMaybe(finalOptionalResult -> {
          Map<String, Object> finalFunctionResult = finalOptionalResult.orElse(null);
          boolean hasNoResult = finalFunctionResult == null || finalFunctionResult.isEmpty();
          // A long-running tool with no result yet defers its response, so skip the
          // function-response event to avoid re-invoking the model with a
          // placeholder. The empty-map case is included because FunctionTool
          // coerces an absent return into an empty map.
          if (tool.longRunning() && hasNoResult) {
            return Maybe.empty();
          }
          Event event =
              buildResponseEvent(tool, finalFunctionResult, toolContext, invocationContext);
          return Maybe.just(event);
        });
  }

  /**
   * Returns whether the agent's latest step in this invocation and branch called a task delegation
   * that nothing answered since.
   *
   * <p>This method is only for use by Agent Development Kit.
   */
  public static boolean leftADelegationUnanswered(
      InvocationContext context, Map<String, BaseTool> tools) {
    // Only an agent that can delegate scans its events, so other agents cost what they did.
    if (tools.values().stream().noneMatch(LlmAgent::delegatesTask)) {
      return false;
    }
    ImmutableList<Event> events =
        context.events(/* currentInvocation= */ true, /* currentBranch= */ true);
    Set<String> answered = new HashSet<>();
    for (int i = events.size() - 1; i >= 0; i--) {
      Event event = events.get(i);
      event.functionResponses().forEach(response -> response.id().ifPresent(answered::add));
      if (!context.agent().name().equals(event.author()) || event.functionCalls().isEmpty()) {
        continue;
      }
      return event.functionCalls().stream()
          .anyMatch(call ->
              call.id().filter(id -> !id.isEmpty() && !answered.contains(id)).isPresent()
                  && call.name().map(tools::get).filter(LlmAgent::delegatesTask).isPresent());
    }
    return false;
  }

  // A finish_task response ends a task, so it is never kept from a step that did not end.
  private static final String FINISH_TASK = "finish_task";

  /**
   * The wait of a call's child node, carrying the merged responses of the calls in the same step
   * that already finished, so the agent records them before it waits and a resume does not run them
   * again.
   */
  static final class WaitWithFinishedResponses extends RuntimeException {
    private final transient @Nullable Event finishedResponses;

    private WaitWithFinishedResponses(Throwable wait, @Nullable Event finishedResponses) {
      super(
          wait.getMessage(), wait, /* enableSuppression= */ false, /* writableStackTrace= */ false);
      this.finishedResponses = finishedResponses;
    }

    Optional<Event> finishedResponses() {
      return Optional.ofNullable(finishedResponses);
    }
  }

  /**
   * Returns the merged responses in {@code finished} that only carry a tool's result: one with a
   * control-flow action, or a {@code finish_task} response, belongs to a step that never ended.
   */
  private static @Nullable Event keptResponses(
      InvocationContext invocationContext, Collection<Event> finished) {
    ImmutableList<Event> plain =
        finished.stream().filter(Functions::isPlainResult).collect(toImmutableList());
    return mergeParallelFunctionResponseEvents(invocationContext, plain).orElse(null);
  }

  private static boolean isPlainResult(Event event) {
    EventActions actions =
        event.actions().toBuilder()
            .stateDelta(new ConcurrentHashMap<>())
            .artifactDelta(new ConcurrentHashMap<>())
            .skipSummarization(null)
            .build();
    return actions.equals(new EventActions())
        && event.functionResponses().stream()
            .noneMatch(response -> response.name().filter(FINISH_TASK::equals).isPresent());
  }

  private static Optional<Event> mergeParallelFunctionResponseEvents(
      InvocationContext invocationContext, List<Event> functionResponseEvents) {
    if (functionResponseEvents.isEmpty()) {
      return Optional.empty();
    }
    if (functionResponseEvents.size() == 1) {
      return Optional.of(functionResponseEvents.get(0));
    }
    // Use the first event as the base for common attributes
    Event baseEvent = functionResponseEvents.get(0);

    List<Part> mergedParts = new ArrayList<>();
    for (Event event : functionResponseEvents) {
      event.content().flatMap(Content::parts).ifPresent(mergedParts::addAll);
    }

    // Merge actions from all events
    // TODO: validate that pending actions are not cleared away
    EventActions.Builder mergedActionsBuilder = EventActions.builder();
    for (Event event : functionResponseEvents) {
      mergedActionsBuilder.merge(event.actions());
    }

    return Optional.of(
        Event.builder()
            .id(invocationContext.newUuid())
            .invocationId(baseEvent.invocationId())
            .author(baseEvent.author())
            .branch(baseEvent.branch().orElse(null))
            .content(Content.builder().role(Role.USER).parts(mergedParts).build())
            .actions(mergedActionsBuilder.build())
            .timestamp(baseEvent.timestamp())
            .build());
  }

  private static Maybe<Map<String, Object>> maybeInvokeBeforeToolCall(
      InvocationContext invocationContext,
      BaseTool tool,
      Map<String, Object> functionArgs,
      ToolContext toolContext) {
    if (invocationContext.agent() instanceof LlmAgent) {
      LlmAgent agent = (LlmAgent) invocationContext.agent();

      Maybe<Map<String, Object>> pluginResult =
          invocationContext.pluginManager().beforeToolCallback(tool, functionArgs, toolContext);

      List<? extends BeforeToolCallback> callbacks = agent.canonicalBeforeToolCallbacks();
      if (callbacks.isEmpty()) {
        return pluginResult;
      }

      Maybe<Map<String, Object>> callbackResult =
          Maybe.defer(() ->
              Flowable.fromIterable(callbacks)
                  .concatMapMaybe(
                      callback -> callback.call(invocationContext, tool, functionArgs, toolContext))
                  .firstElement());

      return pluginResult.switchIfEmpty(callbackResult);
    }
    return Maybe.empty();
  }

  /**
   * Invokes {@link OnToolErrorCallback}s when a tool call fails. If any returns a response, it's
   * used instead of the error.
   *
   * @return A {@link Maybe} with the override result.
   */
  private static Maybe<Map<String, Object>> handleOnToolErrorCallback(
      InvocationContext invocationContext,
      BaseTool tool,
      Map<String, Object> functionArgs,
      ToolContext toolContext,
      Throwable throwable) {
    Exception ex = throwable instanceof Exception exception ? exception : new Exception(throwable);

    Maybe<Map<String, Object>> pluginResult =
        invocationContext
            .pluginManager()
            .onToolErrorCallback(tool, functionArgs, toolContext, throwable);

    if (invocationContext.agent() instanceof LlmAgent) {
      LlmAgent agent = (LlmAgent) invocationContext.agent();

      List<? extends OnToolErrorCallback> callbacks = agent.canonicalOnToolErrorCallbacks();
      if (callbacks.isEmpty()) {
        return pluginResult;
      }

      Maybe<Map<String, Object>> callbackResult =
          Maybe.defer(() ->
              Flowable.fromIterable(callbacks)
                  .concatMapMaybe(callback ->
                      callback.call(invocationContext, tool, functionArgs, toolContext, ex))
                  .firstElement());

      return pluginResult.switchIfEmpty(callbackResult);
    }
    return pluginResult;
  }

  private static Maybe<Map<String, Object>> maybeInvokeAfterToolCall(
      InvocationContext invocationContext,
      BaseTool tool,
      Map<String, Object> functionArgs,
      ToolContext toolContext,
      Map<String, Object> functionResult) {
    if (invocationContext.agent() instanceof LlmAgent) {
      LlmAgent agent = (LlmAgent) invocationContext.agent();

      Maybe<Map<String, Object>> pluginResult =
          invocationContext
              .pluginManager()
              .afterToolCallback(tool, functionArgs, toolContext, functionResult);

      List<? extends AfterToolCallback> callbacks = agent.canonicalAfterToolCallbacks();
      if (callbacks.isEmpty()) {
        return pluginResult;
      }

      Maybe<Map<String, Object>> callbackResult =
          Maybe.defer(() ->
              Flowable.fromIterable(callbacks)
                  .concatMapMaybe(callback ->
                      callback.call(
                          invocationContext, tool, functionArgs, toolContext, functionResult))
                  .firstElement());

      return pluginResult.switchIfEmpty(callbackResult);
    }
    return Maybe.empty();
  }

  private static Maybe<Map<String, Object>> callTool(
      BaseTool tool, Map<String, Object> args, ToolContext toolContext) {
    // The tool span records the failure once, through Instrumentation.ToolExecution.
    return tool.runAsync(args, toolContext)
        .toMaybe()
        .onErrorResumeNext(e ->
            Maybe.error(
                // A child node's wait signal is an Error that must reach the flow unwrapped.
                e instanceof RuntimeException || NodeRunner.isWaitSignal(e)
                    ? e
                    : new RuntimeException("Failed to call tool: " + tool.name(), e)));
  }

  private static Event buildResponseEvent(
      BaseTool tool,
      Map<String, Object> response,
      ToolContext toolContext,
      InvocationContext invocationContext) {
    // use an empty placeholder response if tool response is null.
    Map<String, Object> finalResponse = response != null ? response : new HashMap<>();

    FunctionResponse.Builder functionResponse =
        FunctionResponse.builder().id(toolContext.functionCallId().orElse("")).name(tool.name());
    Optional<FunctionResponsePart> screenshot = decodeComputerUseImage(tool, finalResponse);
    if (screenshot.isPresent()) {
      Map<String, Object> withoutImage = new HashMap<>(finalResponse);
      withoutImage.remove("image");
      finalResponse = withoutImage;
      functionResponse.parts(ImmutableList.of(screenshot.get()));
    }
    Part partFunctionResponse =
        Part.builder().functionResponse(functionResponse.response(finalResponse).build()).build();

    return Event.builder()
        .id(invocationContext.newUuid())
        .timestamp(invocationContext.now().toEpochMilli())
        .invocationId(invocationContext.invocationId())
        .author(invocationContext.agent().name())
        .branch(invocationContext.branch().orElse(null))
        .content(Content.builder().role(Role.USER).parts(partFunctionResponse).build())
        .actions(toolContext.eventActions())
        .build();
  }

  /** Decodes a computer use screenshot so the model receives it as an image, not as text. */
  private static Optional<FunctionResponsePart> decodeComputerUseImage(
      BaseTool tool, Map<String, Object> response) {
    if (!(tool instanceof ComputerUseTool)
        || !(response.get("image") instanceof Map<?, ?> image)
        || !(image.get("data") instanceof String data)
        || !(image.get("mimetype") instanceof String mimeType)
        || mimeType.isEmpty()) {
      return Optional.empty();
    }
    try {
      byte[] bytes = Base64.getDecoder().decode(data);
      // Gemini rejects an empty image as malformed.
      return bytes.length == 0
          ? Optional.empty()
          : Optional.of(FunctionResponsePart.fromBytes(bytes, mimeType));
    } catch (IllegalArgumentException e) {
      logger.warn("Failed to decode image from computer use tool {}", tool.name());
      return Optional.empty();
    }
  }

  /**
   * Generates a request confirmation event from a function response event.
   *
   * @param invocationContext The invocation context.
   * @param functionCallEvent The event containing the original function call.
   * @param functionResponseEvent The event containing the function response.
   * @return An optional event containing the request confirmation function call.
   */
  public static Optional<Event> generateRequestConfirmationEvent(
      InvocationContext invocationContext, Event functionCallEvent, Event functionResponseEvent) {
    if (functionResponseEvent.actions().requestedToolConfirmations().isEmpty()) {
      return Optional.empty();
    }

    List<Part> parts = new ArrayList<>();
    Set<String> longRunningToolIds = new HashSet<>();
    ImmutableMap<String, FunctionCall> functionCallsById =
        functionCallEvent.functionCalls().stream()
            .filter(fc -> fc.id().isPresent())
            .collect(toImmutableMap(fc -> fc.id().get(), fc -> fc));

    for (Map.Entry<String, ToolConfirmation> entry :
        functionResponseEvent.actions().requestedToolConfirmations().entrySet().stream()
            .filter(fc -> functionCallsById.containsKey(fc.getKey()))
            .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue))
            .entrySet()) {

      FunctionCall requestConfirmationFunctionCall =
          FunctionCall.builder()
              .name(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME)
              .args(
                  ImmutableMap.of(
                      "originalFunctionCall",
                      functionCallsById.get(entry.getKey()),
                      "toolConfirmation",
                      entry.getValue()))
              .id(FunctionCallIds.generateClientFunctionCallId(invocationContext.uuidProvider()))
              .build();

      longRunningToolIds.add(requestConfirmationFunctionCall.id().get());
      parts.add(Part.builder().functionCall(requestConfirmationFunctionCall).build());
    }

    if (parts.isEmpty()) {
      return Optional.empty();
    }

    var contentBuilder = Content.builder().parts(parts);
    functionResponseEvent.content().flatMap(Content::role).ifPresent(contentBuilder::role);

    return Optional.of(
        Event.builder()
            .id(invocationContext.newUuid())
            .timestamp(invocationContext.now().toEpochMilli())
            .invocationId(invocationContext.invocationId())
            .author(invocationContext.agent().name())
            .branch(invocationContext.branch().orElse(null))
            .content(contentBuilder.build())
            .longRunningToolIds(longRunningToolIds)
            .build());
  }

  /**
   * Gets the ask user confirmation function calls from the event.
   *
   * @param event The event to extract function calls from.
   * @return A list of function calls for asking user confirmation.
   */
  public static ImmutableList<FunctionCall> getAskUserConfirmationFunctionCalls(Event event) {
    return event.content().flatMap(Content::parts).orElse(ImmutableList.of()).stream()
        .flatMap(part -> part.functionCall().stream())
        .filter(Functions::isRequestConfirmationFunctionCall)
        .collect(toImmutableList());
  }

  private static boolean isRequestConfirmationFunctionCall(FunctionCall functionCall) {
    return functionCall
        .name()
        .map(name -> name.equals(REQUEST_CONFIRMATION_FUNCTION_CALL_NAME))
        .orElse(false);
  }

  private Functions() {}
}
