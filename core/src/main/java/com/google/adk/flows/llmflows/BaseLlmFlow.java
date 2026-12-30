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

import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.adk.agents.ActiveStreamingTool;
import com.google.adk.agents.AgentMode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.CallbackContext;
import com.google.adk.agents.Callbacks.AfterModelCallback;
import com.google.adk.agents.Callbacks.BeforeModelCallback;
import com.google.adk.agents.Callbacks.OnModelErrorCallback;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LiveRequest;
import com.google.adk.agents.LiveRequestQueue;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.ReadonlyContext;
import com.google.adk.agents.Role;
import com.google.adk.agents.RunConfig.StreamingMode;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.flows.BaseFlow;
import com.google.adk.flows.llmflows.RequestProcessor.RequestProcessingResult;
import com.google.adk.flows.llmflows.ResponseProcessor.ResponseProcessingResult;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LiveHistory;
import com.google.adk.models.LlmCallsLimitExceededException;
import com.google.adk.models.LlmRegistry;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.telemetry.Tracing;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.BaseToolset;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Sets;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.Part;
import com.google.genai.types.Tool;
import com.google.genai.types.Transcription;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.functions.Action;
import io.reactivex.rxjava3.functions.Predicate;
import io.reactivex.rxjava3.observers.DisposableCompletableObserver;
import io.reactivex.rxjava3.processors.FlowableProcessor;
import io.reactivex.rxjava3.processors.UnicastProcessor;
import io.reactivex.rxjava3.subjects.CompletableSubject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A basic flow that calls the LLM in a loop until a final response is generated. */
public abstract class BaseLlmFlow implements BaseFlow {
  private static final Logger logger = LoggerFactory.getLogger(BaseLlmFlow.class);

  /**
   * Maximum wait for the last function response to finish sending before closing a live connection.
   * Matches the 1 second ADK Python always waits, {@code DEFAULT_TRANSFER_AGENT_DELAY} after a
   * transfer and {@code DEFAULT_TASK_COMPLETION_DELAY} after task_completed.
   */
  private static final Duration CLOSING_ANSWER_TIMEOUT = Duration.ofSeconds(1);

  /**
   * Function responses the flow queued on each live request queue, told apart from caller content
   * by identity. Kept per queue, not per connection, since a restart or transfer reuses the queue.
   */
  private static final Map<LiveRequestQueue, Set<Content>> flowAnswersByQueue =
      Collections.synchronizedMap(new WeakHashMap<>());

  protected final List<RequestProcessor> requestProcessors;
  protected final List<ResponseProcessor> responseProcessors;

  // Warning: This is local, in-process state that won't be preserved if the runtime is restarted.
  // "Max steps" is experimental and may evolve in the future (e.g., to support persistence).
  protected final int maxSteps;

  public BaseLlmFlow(
      List<RequestProcessor> requestProcessors, List<ResponseProcessor> responseProcessors) {
    this(requestProcessors, responseProcessors, /* maxSteps= */ Optional.empty());
  }

  public BaseLlmFlow(
      List<RequestProcessor> requestProcessors,
      List<ResponseProcessor> responseProcessors,
      Optional<Integer> maxSteps) {
    this.requestProcessors = requestProcessors;
    this.responseProcessors = responseProcessors;
    this.maxSteps = maxSteps.orElse(Integer.MAX_VALUE);
  }

  /**
   * Pre-processes the LLM request before sending it to the LLM. Executes all registered {@link
   * RequestProcessor} transforming the provided {@code llmRequestRef} in-place, and emits the
   * events generated by them.
   */
  private Flowable<Event> preprocess(
      InvocationContext context, AtomicReference<LlmRequest> llmRequestRef) {
    Context currentContext = Context.current();
    LlmAgent agent = (LlmAgent) context.agent();

    Iterable<RequestProcessor> allProcessors =
        Iterables.concat(requestProcessors, ImmutableList.of(getRequestProcessorFromTools(agent)));

    return Flowable.fromIterable(allProcessors)
        .concatMap(processor ->
            Single.defer(() -> processor.processRequest(context, llmRequestRef.get()))
                .compose(Tracing.withContext(currentContext))
                .doOnSuccess(result -> llmRequestRef.set(result.updatedRequest()))
                .flatMapPublisher(result -> {
                  ImmutableList<Event> events =
                      result.events() != null
                          ? ImmutableList.copyOf(result.events())
                          : ImmutableList.of();
                  if (events.isEmpty()) {
                    return Flowable.empty();
                  }
                  // Wait for preprocess events to persist before later processors and StepResume.
                  return Flowable.fromIterable(events)
                      .concatWith(PersistBarrier.awaitPersisted(context, events).toFlowable());
                }))
        .onErrorResumeNext(error ->
            error instanceof Functions.WaitWithFinishedResponses wait
                // A confirmed call that waits: the finished calls' responses are saved first.
                ? Flowable.fromOptional(wait.finishedResponses())
                    .concatWith(Flowable.error(wait.getCause()))
                : Flowable.error(error));
  }

  /**
   * Constructs a {@link RequestProcessor} that registers all tools and toolsets associated with
   * this agent on the incoming {@link LlmRequest}, batching runs of plain {@link FunctionTool}
   * instances and sequentially applying {@code processLlmRequest} for all other tools and toolsets.
   *
   * @return A {@link RequestProcessor} that applies tool-specific modifications to LLM requests.
   */
  @VisibleForTesting
  RequestProcessor getRequestProcessorFromTools(LlmAgent agent) {
    return (context, request) -> {
      List<?> toolsUnion = agent.toolsUnion();
      boolean offerTaskCompleted = TaskCompletedTool.offeredTo(context, agent);
      int n = toolsUnion.size();
      int firstNonFn = 0;
      while (firstNonFn < n && isPlainFunctionTool(toolsUnion.get(firstNonFn))) {
        firstNonFn++;
      }
      // Fast path: skips context and Flowable setup on the common all-FunctionTool case.
      if (firstNonFn == n && !offerTaskCompleted) {
        if (n == 0) {
          return Single.just(RequestProcessingResult.create(request, ImmutableList.of()));
        }
        return Single.fromCallable(() -> {
          LlmRequest.Builder builder = request.toBuilder();
          appendFunctionToolsBatch(builder, toolsUnion, request);
          return RequestProcessingResult.create(builder.build(), ImmutableList.of());
        });
      }

      ReadonlyContext readonlyContext = new ReadonlyContext(context);
      List<BiFunction<LlmRequest.Builder, ToolContext, Completable>> processors = new ArrayList<>();

      for (int i = 0; i < n; ) {
        Object toolOrToolset = toolsUnion.get(i);
        if (isPlainFunctionTool(toolOrToolset)) {
          int start = i;
          while (i < n && isPlainFunctionTool(toolsUnion.get(i))) {
            i++;
          }
          List<?> batch = toolsUnion.subList(start, i);
          processors.add((builder, ctx) -> {
            appendFunctionToolsBatch(builder, batch, builder.build());
            return Completable.complete();
          });
          continue;
        }
        i++;
        if (toolOrToolset instanceof BaseTool baseTool) {
          processors.add((builder, ctx) -> {
            Completable c = baseTool.processLlmRequest(builder, ctx);
            return c == null ? Completable.complete() : c;
          });
        } else if (toolOrToolset instanceof BaseToolset baseToolset) {
          // First apply the toolset's own request processor, then unwrap all tools from the toolset
          // and apply each individual tool's request processor sequentially.
          processors.add((builder, ctx) -> {
            Completable c = baseToolset.processLlmRequest(builder, ctx);
            Completable toolsetProcessor = c == null ? Completable.complete() : c;
            return toolsetProcessor
                .andThen(baseToolset.getTools(readonlyContext))
                .concatMapCompletable(b -> {
                  Completable tc = b.processLlmRequest(builder, ctx);
                  return tc == null ? Completable.complete() : tc;
                });
          });
        } else {
          throw new IllegalArgumentException(
              "Object in tools list is not of a supported type: "
                  + toolOrToolset.getClass().getName());
        }
      }

      if (offerTaskCompleted) {
        processors.add((builder, ctx) -> {
          // A step's own task_completed tool wins, even one from a toolset.
          if (builder.build().tools().containsKey(TaskCompletedTool.NAME)) {
            return Completable.complete();
          }
          builder.appendInstructions(ImmutableList.of(TaskCompletedTool.INSTRUCTION));
          return new TaskCompletedTool().processLlmRequest(builder, ctx);
        });
      }

      LlmRequest.Builder builder = request.toBuilder();
      ToolContext toolContext = ToolContext.builder(context).build();
      return Flowable.fromIterable(processors)
          .concatMapCompletable(f -> f.apply(builder, toolContext))
          .andThen(
              Single.fromCallable(
                  () -> RequestProcessingResult.create(builder.build(), ImmutableList.of())));
    };
  }

  // Plain FunctionTool inherits BaseTool.processLlmRequest and always builds a declaration.
  private static boolean isPlainFunctionTool(Object toolOrToolset) {
    return toolOrToolset != null && toolOrToolset.getClass() == FunctionTool.class;
  }

  private static void appendFunctionToolsBatch(
      LlmRequest.Builder builder, List<?> functionTools, LlmRequest current) {
    int count = functionTools.size();
    // Reversing preserves the map iteration order of sequential single-tool appendTools calls.
    List<BaseTool> reversedTools = new ArrayList<>(count);
    ImmutableList.Builder<FunctionDeclaration> addedDecls =
        ImmutableList.builderWithExpectedSize(count);
    for (int i = 0; i < count; i++) {
      reversedTools.add((FunctionTool) functionTools.get(count - 1 - i));
      addedDecls.add(((FunctionTool) functionTools.get(i)).declaration().orElseThrow());
    }
    try {
      builder.appendTools(reversedTools);
    } catch (IllegalArgumentException e) {
      // Replay per-tool appends in forward order so the error matches the sequential path.
      LlmRequest.Builder replay = current.toBuilder();
      for (Object tool : functionTools) {
        replay.appendTools(ImmutableList.of((BaseTool) tool));
      }
      throw e;
    }
    ImmutableList<Tool> newTools =
        mergeFunctionDeclarations(
            current.config().flatMap(GenerateContentConfig::tools).orElse(ImmutableList.of()),
            addedDecls.build());
    builder.config(
        current
            .config()
            .map(GenerateContentConfig::toBuilder)
            .orElseGet(GenerateContentConfig::builder)
            .tools(newTools)
            .build());
    builder.liveConnectConfig(current.liveConnectConfig().toBuilder().tools(newTools).build());
  }

  private static ImmutableList<Tool> mergeFunctionDeclarations(
      List<Tool> existingTools, ImmutableList<FunctionDeclaration> addedDecls) {
    if (existingTools.isEmpty()) {
      return ImmutableList.of(Tool.builder().functionDeclarations(addedDecls).build());
    }
    Tool firstWithDecls = null;
    ImmutableList.Builder<Tool> newTools = ImmutableList.builder();
    for (Tool tool : existingTools) {
      if (tool.functionDeclarations().isEmpty()) {
        newTools.add(tool);
      } else if (firstWithDecls == null) {
        // Intentionally drop any later declaration-bearing Tool to match BaseTool's findFirst.
        firstWithDecls = tool;
      }
    }
    Tool merged =
        firstWithDecls == null
            ? Tool.builder().functionDeclarations(addedDecls).build()
            : firstWithDecls.toBuilder()
                .functionDeclarations(
                    ImmutableList.<FunctionDeclaration>builderWithExpectedSize(
                            firstWithDecls.functionDeclarations().get().size() + addedDecls.size())
                        .addAll(firstWithDecls.functionDeclarations().get())
                        .addAll(addedDecls)
                        .build())
                .build();
    return newTools.add(merged).build();
  }

  /**
   * Post-processes the LLM response after receiving it from the LLM. Executes all registered {@link
   * ResponseProcessor} instances. Emits events for the model response and any subsequent function
   * calls.
   */
  protected Flowable<Event> postprocess(
      InvocationContext context,
      Event baseEventForLlmResponse,
      LlmRequest llmRequest,
      LlmResponse llmResponse,
      Context parentContext) {

    List<Iterable<Event>> eventIterables = new ArrayList<>();
    Single<LlmResponse> currentLlmResponse = Single.just(llmResponse);
    for (ResponseProcessor processor : responseProcessors) {
      currentLlmResponse =
          currentLlmResponse
              .flatMap(response -> processor.processResponse(context, response))
              .doOnSuccess(result -> {
                if (result.events() != null) {
                  eventIterables.add(result.events());
                }
              })
              .map(ResponseProcessingResult::updatedResponse);
    }
    return currentLlmResponse.flatMapPublisher(updatedResponse ->
        buildPostprocessingEvents(
                updatedResponse,
                eventIterables,
                context,
                baseEventForLlmResponse,
                llmRequest,
                parentContext)
            .compose(Tracing.withContext(parentContext)));
  }

  /**
   * Sends a request to the LLM and returns its response.
   *
   * @param context The invocation context.
   * @param llmRequest The LLM request.
   * @param eventForCallbackUsage An Event object primarily for providing context (like actions) to
   *     callbacks. Callbacks should not rely on its ID if they create their own separate events.
   */
  private Flowable<Event> callLlm(
      Context spanContext,
      InvocationContext context,
      LlmRequest llmRequest,
      Event eventForCallbackUsage) {
    LlmRequest.Builder llmRequestBuilder = llmRequest.toBuilder();

    return Flowable.defer(() -> {
      Span span = Tracing.getTracer().spanBuilder("call_llm").setParent(spanContext).startSpan();
      Context callLlmContext = spanContext.with(span);

      return Tracing.traceFlowable(
              callLlmContext,
              span,
              () ->
                  handleBeforeModelCallback(context, llmRequestBuilder, eventForCallbackUsage)
                      .doOnError(error -> recordModelCallFailure(span, error))
                      .toFlowable()
                      .concatMap(llmResp ->
                          postprocess(
                                  context,
                                  eventForCallbackUsage,
                                  llmRequestBuilder.build(),
                                  llmResp,
                                  callLlmContext)
                              .doOnSubscribe(subscription ->
                                  traceCallLlm(
                                      span,
                                      context,
                                      eventForCallbackUsage.id(),
                                      llmRequestBuilder.build(),
                                      llmResp)))
                      .switchIfEmpty(
                          Flowable.defer(() -> {
                            LlmAgent agent = (LlmAgent) context.agent();
                            BaseLlm llm;
                            try {
                              llm =
                                  agent.resolvedModel().model().isPresent()
                                      ? agent.resolvedModel().model().get()
                                      : LlmRegistry.getLlm(agent.resolvedModel().modelName().get());
                            } catch (RuntimeException e) {
                              // Preprocessing resolves the model first; this keeps a late failure.
                              recordModelCallFailure(span, e);
                              return Flowable.error(e);
                            }
                            // Checked here, after the before-model callbacks, so a callback can
                            // still resolve a URI it owns (such as artifact://) into bytes.
                            LlmRequest finalLlmRequest =
                                FileUris.filter(context, llmRequestBuilder.build());
                            // A reply's chunks share one id; the next reply gets a new one.
                            AtomicReference<String> replyId =
                                new AtomicReference<>(eventForCallbackUsage.id());
                            // The call_llm span records the id of the last reply emitted.
                            AtomicReference<String> lastEmittedReplyId =
                                new AtomicReference<>(eventForCallbackUsage.id());

                            return Flowable.defer(() ->
                                    llm.generateContent(
                                        finalLlmRequest,
                                        context.runConfig().streamingMode() == StreamingMode.SSE))
                                .compose(
                                    Tracing.traceGenerateContent(
                                        callLlmContext,
                                        llm,
                                        finalLlmRequest,
                                        context,
                                        eventForCallbackUsage.id()))
                                .onErrorResumeNext(exception ->
                                    handleOnModelErrorCallback(
                                            context,
                                            llmRequestBuilder,
                                            eventForCallbackUsage,
                                            exception)
                                        .switchIfEmpty(Single.error(exception))
                                        .toFlowable())
                                .doOnError(error -> recordModelCallFailure(span, error))
                                .concatMap(llmResp ->
                                    // Plugins pair a call's model callbacks by event id.
                                    handleAfterModelCallback(
                                            context, llmResp, eventForCallbackUsage)
                                        .doOnError(error -> recordModelCallFailure(span, error))
                                        .flatMapPublisher(response -> {
                                          Event replyEvent =
                                              eventForCallbackUsage.toBuilder()
                                                  .id(replyId.get())
                                                  .build();
                                          return postprocess(
                                                  context,
                                                  replyEvent,
                                                  finalLlmRequest,
                                                  response,
                                                  callLlmContext)
                                              .doOnSubscribe(subscription ->
                                                  traceCallLlm(
                                                      span,
                                                      context,
                                                      lastEmittedReplyId.get(),
                                                      finalLlmRequest,
                                                      response))
                                              .doOnNext(event -> {
                                                if (!replyEvent.id().equals(event.id())) {
                                                  return;
                                                }
                                                // A new reply moves the span to its id.
                                                if (!event
                                                    .id()
                                                    .equals(
                                                        lastEmittedReplyId.getAndSet(event.id()))) {
                                                  traceCallLlm(
                                                      span,
                                                      context,
                                                      event.id(),
                                                      finalLlmRequest,
                                                      response);
                                                }
                                                // A complete event ends the reply.
                                                if (!event.partial().orElse(false)) {
                                                  replyId.set(context.newUuid());
                                                }
                                              });
                                        }));
                          })))
          .compose(Tracing.withContext(spanContext));
    });
  }

  /**
   * Records a failure of the model call or its model callbacks on its {@code call_llm} span; a
   * failure of a tool the model asked for is the tool span's, as in Python ADK.
   */
  private static void recordModelCallFailure(Span span, Throwable error) {
    Tracing.recordFailure(span, error, Tracing.failureDescription(error));
  }

  /**
   * Invokes {@link BeforeModelCallback}s. If any returns a response, it's used instead of calling
   * the LLM.
   *
   * @return A {@link Maybe} with the callback result.
   */
  private Maybe<LlmResponse> handleBeforeModelCallback(
      InvocationContext context, LlmRequest.Builder llmRequestBuilder, Event modelResponseEvent) {
    Context currentContext = Context.current();
    Event callbackEvent = modelResponseEvent.toBuilder().build();
    CallbackContext callbackContext =
        new CallbackContext(context, callbackEvent.actions(), callbackEvent.id());

    Maybe<LlmResponse> pluginResult =
        context.pluginManager().beforeModelCallback(callbackContext, llmRequestBuilder);

    LlmAgent agent = (LlmAgent) context.agent();

    List<? extends BeforeModelCallback> callbacks = agent.canonicalBeforeModelCallbacks();
    if (callbacks.isEmpty()) {
      return pluginResult;
    }

    Maybe<LlmResponse> callbackResult =
        Maybe.defer(() ->
            Flowable.fromIterable(callbacks)
                .concatMapMaybe(callback ->
                    callback
                        .call(callbackContext, llmRequestBuilder)
                        .compose(Tracing.withContext(currentContext)))
                .firstElement());

    return pluginResult.switchIfEmpty(callbackResult);
  }

  /**
   * Invokes {@link OnModelErrorCallback}s when an LLM call fails. If any returns a response, it's
   * used instead of the error.
   *
   * @return A {@link Maybe} with the override {@link LlmResponse}.
   */
  private Maybe<LlmResponse> handleOnModelErrorCallback(
      InvocationContext context,
      LlmRequest.Builder llmRequestBuilder,
      Event modelResponseEvent,
      Throwable throwable) {
    Context currentContext = Context.current();
    Event callbackEvent = modelResponseEvent.toBuilder().build();
    CallbackContext callbackContext =
        new CallbackContext(context, callbackEvent.actions(), callbackEvent.id());
    Exception ex = throwable instanceof Exception e ? e : new Exception(throwable);

    Maybe<LlmResponse> pluginResult =
        context.pluginManager().onModelErrorCallback(callbackContext, llmRequestBuilder, throwable);

    LlmAgent agent = (LlmAgent) context.agent();
    List<? extends OnModelErrorCallback> callbacks = agent.canonicalOnModelErrorCallbacks();

    if (callbacks.isEmpty()) {
      return pluginResult;
    }

    Maybe<LlmResponse> callbackResult =
        Maybe.defer(() -> {
          LlmRequest llmRequest = llmRequestBuilder.build();
          return Flowable.fromIterable(callbacks)
              .concatMapMaybe(callback ->
                  callback
                      .call(callbackContext, llmRequest, ex)
                      .compose(Tracing.withContext(currentContext)))
              .firstElement();
        });

    return pluginResult.switchIfEmpty(callbackResult);
  }

  /**
   * Invokes {@link AfterModelCallback}s after an LLM response. If any returns a response, it
   * replaces the original.
   *
   * @return A {@link Single} with the final {@link LlmResponse}.
   */
  private Single<LlmResponse> handleAfterModelCallback(
      InvocationContext context, LlmResponse llmResponse, Event modelResponseEvent) {
    return afterModelCallbackResponse(context, llmResponse, modelResponseEvent)
        .defaultIfEmpty(llmResponse);
  }

  /** Returns the {@link AfterModelCallback} replacement for {@code llmResponse}, if any. */
  private Maybe<LlmResponse> afterModelCallbackResponse(
      InvocationContext context, LlmResponse llmResponse, Event modelResponseEvent) {
    Context currentContext = Context.current();
    Event callbackEvent = modelResponseEvent.toBuilder().build();
    CallbackContext callbackContext =
        new CallbackContext(context, callbackEvent.actions(), callbackEvent.id());

    Maybe<LlmResponse> pluginResult =
        context.pluginManager().afterModelCallback(callbackContext, llmResponse);

    LlmAgent agent = (LlmAgent) context.agent();
    List<? extends AfterModelCallback> callbacks = agent.canonicalAfterModelCallbacks();

    if (callbacks.isEmpty()) {
      return pluginResult;
    }

    Maybe<LlmResponse> callbackResult =
        Maybe.defer(() ->
            Flowable.fromIterable(callbacks)
                .concatMapMaybe(callback ->
                    callback
                        .call(callbackContext, llmResponse)
                        .compose(Tracing.withContext(currentContext)))
                .firstElement());

    return pluginResult.switchIfEmpty(callbackResult);
  }

  /**
   * Executes a single iteration of the LLM flow: preprocessing → LLM call → postprocessing.
   *
   * <p>Handles early termination, LLM call limits, and agent transfer if needed.
   *
   * @return A {@link Flowable} of {@link Event} objects from this step.
   * @throws LlmCallsLimitExceededException if the agent exceeds allowed LLM invocations.
   * @throws IllegalStateException if a transfer agent is specified but not found.
   */
  private Flowable<Event> runOneStep(
      Context spanContext, InvocationContext context, AtomicBoolean pausedInStep) {
    AtomicReference<LlmRequest> llmRequestRef = new AtomicReference<>(LlmRequest.builder().build());

    return Flowable.defer(() -> {
      AtomicBoolean preprocessAnswered = new AtomicBoolean(false);
      return preprocess(context, llmRequestRef)
          .doOnNext(event -> {
            if (!event.functionResponses().isEmpty() && event.finalResponse()) {
              preprocessAnswered.set(true);
            }
          })
          .concatWith(
              Flowable.defer(() -> {
                LlmRequest llmRequestAfterPreprocess = llmRequestRef.get();
                if (context.endInvocation()) {
                  logger.debug("End invocation requested during preprocessing.");
                  return Flowable.empty();
                }
                // A tool answered during preprocessing would be replayed below.
                if (context.isResumable() && preprocessAnswered.get()) {
                  logger.debug("Preprocessing produced a final response; ending the step.");
                  return Flowable.empty();
                }

                // As in Python, decide before the model call: the branch may owe work.
                StepResume.Decision resume =
                    StepResume.decide(context, llmRequestAfterPreprocess.tools());
                if (resume.action == StepResume.Action.PAUSE) {
                  logger.debug("Pausing the flow: a call is still unanswered.");
                  pausedInStep.set(true);
                  return Flowable.empty();
                }
                if (resume.action == StepResume.Action.REPLAY_CALLS) {
                  logger.debug("Replaying function calls a previous run did not execute.");
                  // Re-id as Python's replay does; PersistBarrier skips an id-less event.
                  return runFunctionCalls(
                          context, resume.replayEvent(), llmRequestAfterPreprocess, spanContext)
                      .map(event -> event.toBuilder().id(context.newUuid()).build())
                      .concatMap(event -> followTransfer(event, context, spanContext));
                }

                try {
                  context.incrementLlmCallsCount();
                } catch (LlmCallsLimitExceededException e) {
                  logger.error("LLM calls limit exceeded.", e);
                  return Flowable.error(e);
                }

                final Event mutableEventTemplate =
                    Event.builder()
                        .id(context.newUuid())
                        .timestamp(context.now().toEpochMilli())
                        .invocationId(context.invocationId())
                        .author(context.agent().name())
                        .branch(context.branch().orElse(null))
                        .build();

                return callLlm(
                        spanContext, context, llmRequestAfterPreprocess, mutableEventTemplate)
                    .concatMap(event -> {
                      // A custom ResponseProcessor may emit an event without an id.
                      if (isNullOrEmpty(event.id())) {
                        event = event.toBuilder().id(context.newUuid()).build();
                      }
                      return followTransfer(event, context, spanContext);
                    });
              }));
    });
  }

  /**
   * Executes the full LLM flow by repeatedly calling {@link #runOneStep} until a final response is
   * produced.
   *
   * @return A {@link Flowable} of all {@link Event}s generated during the flow.
   */
  @Override
  public Flowable<Event> run(InvocationContext invocationContext) {
    Context spanContext = Context.current();
    return Flowable.defer(() -> {
      AtomicInteger stepsCompleted = new AtomicInteger(0);
      AtomicBoolean continueFlow = new AtomicBoolean(false);
      // Resubscribe without growing the stack when steps complete synchronously.
      return Flowable.defer(() ->
              runStepAndCheckContinue(
                  spanContext, invocationContext, stepsCompleted.getAndIncrement(), continueFlow))
          .repeatUntil(() -> !continueFlow.getAndSet(false));
    });
  }

  /**
   * Runs {@link #runOneStep} once. If the flow should run another step, sets {@code continueFlow}
   * and waits until the Runner has persisted this step's events.
   */
  private Flowable<Event> runStepAndCheckContinue(
      Context spanContext,
      InvocationContext invocationContext,
      int stepsCompleted,
      AtomicBoolean continueFlow) {
    AtomicBoolean pausedInStep = new AtomicBoolean(false);
    Flowable<Event> currentStepEvents =
        cancellableCache(runOneStep(spanContext, invocationContext, pausedInStep));
    // In a node run, only steps that called the model count, so a resume that replays calls
    // leaves the budget alone.
    boolean nodeRun = invocationContext.agentMode(invocationContext.agent()).isPresent();
    if (!nodeRun && stepsCompleted + 1 >= maxSteps) {
      logger.debug("Ending flow execution because max steps reached.");
      return currentStepEvents;
    }
    @SuppressWarnings("deprecation") // The shim it reports is deprecated by design.
    boolean legacyResumption = invocationContext.isLegacyResumability();

    return currentStepEvents.concatWith(
        currentStepEvents
            .toList()
            .flatMapPublisher(eventList -> {
              if (pausedInStep.get()
                  || eventList.isEmpty()
                  || Iterables.getLast(eventList).finalResponse()
                  || Iterables.getLast(eventList).actions().endOfAgent()
                  // The workflow runs the target, so the node's flow stops at its handoff.
                  || eventList.stream().anyMatch(event -> handsOffToANode(invocationContext, event))
                  || (nodeRun
                      && invocationContext.stepsTaken(invocationContext.agent()) >= maxSteps)) {
                logger.debug(
                    "Ending flow execution based on final response, endInvocation action or"
                        + " empty event list.");
                return Flowable.empty();
              } else if (legacyResumption && Functions.hasPendingLongRunningCall(eventList)) {
                // The resumable flow decides before the model call instead, in StepResume.
                logger.debug("Pausing flow execution on a pending long-running call.");
                return Flowable.empty();
              } else {
                logger.debug("Continuing to next step of the flow.");
                continueFlow.set(true);
                // Wait until the Runner has persisted this step's events so the next step's
                // request is not built from a stale session (see PersistBarrier).
                return PersistBarrier.awaitPersisted(invocationContext, eventList).toFlowable();
              }
            }));
  }

  /**
   * Like {@code step.cache()}, but cancels {@code step} when a subscriber cancels. {@code cache()}
   * never cancels upstream, so a client disconnect left the model stream and pending tool calls
   * running. A subscriber that arrives after the cancel still gets the buffered events.
   */
  private static Flowable<Event> cancellableCache(Flowable<Event> step) {
    CompletableSubject cancelled = CompletableSubject.create();
    return step.takeUntil(cancelled.toFlowable()).cache().doOnCancel(cancelled::onComplete);
  }

  /**
   * Stops the streaming tools an agent started when its live run ends or hands off, so they do not
   * keep sending to a live request queue that nobody reads or that the next agent's model reads,
   * matching ADK Python.
   */
  private static void stopStreamingTools(InvocationContext context) {
    for (ActiveStreamingTool tool : context.activeStreamingTools().values()) {
      Disposable task = tool.task();
      if (task != null) {
        task.dispose();
      }
    }
  }

  /**
   * Executes the LLM flow in streaming mode.
   *
   * <p>Handles sending history and live requests to the LLM, receiving responses, processing them,
   * and managing agent transfers.
   *
   * @return A {@link Flowable} of {@link Event}s streamed in real-time.
   */
  @Override
  public Flowable<Event> runLive(InvocationContext invocationContext) {
    AtomicReference<LlmRequest> llmRequestRef = new AtomicReference<>(LlmRequest.builder().build());
    Flowable<Event> preprocessEvents = preprocess(invocationContext, llmRequestRef);
    // Capture agent context at assembly time to use as parent for agent transfer at subscription
    // time. See Flowable.defer() usages below.
    Context spanContext = Context.current();

    return preprocessEvents.concatWith(
        Flowable.defer(() -> {
          LlmRequest llmRequestAfterPreprocess = llmRequestRef.get();
          if (invocationContext.endInvocation()) {
            return Flowable.empty();
          }

          String eventIdForSendData = invocationContext.newUuid();
          LlmAgent agent = (LlmAgent) invocationContext.agent();
          BaseLlm llm =
              agent.resolvedModel().model().isPresent()
                  ? agent.resolvedModel().model().get()
                  : LlmRegistry.getLlm(agent.resolvedModel().modelName().get());
          // Skips callLlm, so checked here; unreplayable files are dropped, not turned to text.
          LlmRequest liveRequest =
              invocationContext.fileUriPolicy().checksAllContent()
                  ? FileUris.filter(
                      invocationContext, withoutUnreplayableFileData(llmRequestAfterPreprocess))
                  : llmRequestAfterPreprocess;
          BaseLlmConnection connection = llm.connect(liveRequest);
          Completable historySent =
              sendLiveHistory(
                  invocationContext, connection, liveRequest, eventIdForSendData, spanContext);

          // The last function response for this connection, which closes only once it is sent.
          AtomicReference<Content> closingAnswer = new AtomicReference<>();
          CompletableSubject closingAnswerSent = CompletableSubject.create();
          Set<Content> flowAnswers = flowAnswers(invocationContext.liveRequestQueue().get());
          // Events produced by screening typed input: a replacement for blocked input or callback
          // writes.
          FlowableProcessor<Event> blockedInputTurns =
              UnicastProcessor.<Event>create().toSerialized();
          Disposable sendTask =
              startLiveSendLoop(
                  invocationContext,
                  llmRequestAfterPreprocess,
                  connection,
                  historySent,
                  closingAnswer,
                  closingAnswerSent,
                  flowAnswers,
                  blockedInputTurns);

          Span span =
              Tracing.getTracer().spanBuilder("call_llm").setParent(spanContext).startSpan();
          Context callLlmContext = spanContext.with(span);

          AtomicBoolean connectionClosed = new AtomicBoolean();
          Action closeConnection =
              () -> {
                if (connectionClosed.compareAndSet(false, true)) {
                  sendTask.dispose();
                  connection.close();
                }
              };
          Function<Event, Completable> closeAfterAnswer =
              event -> closeAfterAnswer(event, closingAnswerSent, closeConnection);

          // The model's output transcription so far in the current turn.
          AtomicReference<String> turnOutput = new AtomicReference<>("");
          // A blocked model output or spoken input ends this connection; the flow then restarts.
          Set<String> restartEventIds = ConcurrentHashMap.newKeySet();
          // Ends this connection; what it sends afterwards is not read, as in ADK Python 2.x.
          Predicate<Event> endsConnection =
              event ->
                  event.actions().transferToAgent().isPresent()
                      || completesTask(event)
                      || restartEventIds.contains(event.id());
          // The events each model response leads to, decided when its turn in the order comes.
          Flowable<Single<Flowable<Event>>> responseTurns =
              connection
                  .receive()
                  .doOnError(error -> recordModelCallFailure(span, error))
                  // The connection does not wait for demand, and the sender may be draining below.
                  .onBackpressureBuffer()
                  .map(llmResponse ->
                      Single.defer(() ->
                              screenLiveResponse(
                                  invocationContext,
                                  llmRequestAfterPreprocess,
                                  llmResponse,
                                  callLlmContext,
                                  turnOutput,
                                  restartEventIds))
                          .doOnError(error -> recordModelCallFailure(span, error)))
                  .doOnComplete(blockedInputTurns::onComplete);
          Flowable<Event> receiveFlow =
              Flowable.merge(
                      responseTurns,
                      blockedInputTurns.map(blocked -> Single.just(Flowable.just(blocked))))
                  // Taken as they come, so typed-input replacements and responses keep their order.
                  .onBackpressureBuffer()
                  // Screened one at a time; their events then flow as they come, so a running tool
                  // holds nothing else up.
                  .concatMapSingle(turn -> turn)
                  .flatMap(events -> events)
                  // Keeps the events in order when the caller consumes them slowly.
                  .onBackpressureBuffer()
                  // Before the transfer below, so a sub-agent's events skip this agent's handling.
                  .doOnNext(event ->
                      onLiveEvent(
                          invocationContext,
                          event,
                          endsConnection,
                          restartEventIds,
                          closingAnswer,
                          flowAnswers,
                          closeConnection))
                  .takeUntil(endsConnection)
                  .flatMap(event ->
                      followLiveEvent(
                          invocationContext, event, spanContext, closeAfterAnswer, restartEventIds))
                  // Also closes when the model stream ends, stopping the send loop as in ADK
                  // Python. Unlike doFinally, doOnTerminate runs before downstream sees
                  // termination.
                  .doOnTerminate(closeConnection)
                  .doOnCancel(closeConnection)
                  // Also stops the run's streaming tools however it ends, as in ADK Python.
                  .doOnTerminate(() -> stopStreamingTools(invocationContext))
                  .doOnCancel(() -> stopStreamingTools(invocationContext));

          return Tracing.traceFlowable(callLlmContext, span, () -> receiveFlow)
              .compose(Tracing.withContext(spanContext));
        }));
  }

  private static Set<Content> flowAnswers(LiveRequestQueue queue) {
    return flowAnswersByQueue.computeIfAbsent(
        queue, unused -> Collections.synchronizedSet(Sets.newIdentityHashSet()));
  }

  /** Returns {@code request} without the file references no live connection can replay. */
  private static LlmRequest withoutUnreplayableFileData(LlmRequest request) {
    return request.toBuilder()
        .contents(
            request.contents().stream()
                .map(LiveHistory::withoutUnreplayableFileData)
                .flatMap(Optional::stream)
                .collect(toImmutableList()))
        .build();
  }

  /** Sends the request's contents as history to a new live connection. */
  private static Completable sendLiveHistory(
      InvocationContext invocationContext,
      BaseLlmConnection connection,
      LlmRequest llmRequest,
      String eventIdForSendData,
      Context spanContext) {
    // Uses the span itself, not the current one, since the send may finish on another thread.
    return llmRequest.contents().isEmpty()
        ? Completable.complete()
        : Completable.defer(() -> {
              Tracing.traceSendData(
                  Span.current(), invocationContext, eventIdForSendData, llmRequest.contents());
              return connection.sendHistory(llmRequest.contents());
            })
            .compose(
                Tracing.<Event>trace("send_data")
                    .setParent(spanContext)
                    .onError((span, error) ->
                        Tracing.recordFailure(span, error, Tracing.failureDescription(error))));
  }

  /**
   * Closes the connection once any function response in {@code event} has been sent. Closing while
   * a function response is unsent either drops it or leaves it queued for the next connection.
   */
  private static Completable closeAfterAnswer(
      Event event, CompletableSubject closingAnswerSent, Action closeConnection) {
    return (event.functionResponses().isEmpty()
            ? Completable.complete()
            : closingAnswerSent
                .timeout(CLOSING_ANSWER_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .doOnError(error -> logger.warn("A function response was not sent before closing."))
                .onErrorComplete())
        .andThen(Completable.fromAction(closeConnection));
  }

  /**
   * Starts sending requests from the live request queue to {@code connection} once its history has
   * been sent.
   *
   * @return the send task, which is disposed when the connection closes.
   */
  private Disposable startLiveSendLoop(
      InvocationContext invocationContext,
      LlmRequest llmRequest,
      BaseLlmConnection connection,
      Completable historySent,
      AtomicReference<Content> closingAnswer,
      CompletableSubject closingAnswerSent,
      Set<Content> flowAnswers,
      FlowableProcessor<Event> blockedInputTurns) {
    Flowable<LiveRequest> liveRequests =
        invocationContext
            .liveRequestQueue()
            .get()
            .get()
            .doOnNext(request -> {
              for (ActiveStreamingTool activeStreamingTool :
                  invocationContext.activeStreamingTools().values()) {
                // Only a running tool reads its stream, so as in ADK Python, nothing accumulates in
                // the stream of a tool that has not started or has stopped.
                Disposable task = activeStreamingTool.task();
                if (activeStreamingTool.stream() != null && task != null && !task.isDisposed()) {
                  activeStreamingTool.stream().send(request);
                }
              }
            });
    Scheduler sendScheduler = Functions.resolveWorkerScheduler(invocationContext);
    return historySent
        .observeOn(sendScheduler)
        .andThen(
            liveRequests
                // Send one request at a time so a restart leaves unsent requests queued.
                .flatMapCompletable(
                request -> {
                  if (request.content().isPresent()) {
                    Content content = request.content().get();
                    boolean fromFlow = flowAnswers.remove(content);
                    return Completable.defer(() ->
                            sendLiveContent(
                                invocationContext,
                                llmRequest,
                                connection,
                                content,
                                fromFlow,
                                request.isPartial(),
                                blockedInputTurns))
                        // Runs on the agent worker, not during the caller's send,
                        // matching how ADK Python screens input in its send task.
                        .subscribeOn(sendScheduler)
                        .doOnComplete(() -> {
                          if (content.equals(closingAnswer.get())) {
                            closingAnswerSent.onComplete();
                          }
                        });
                  } else if (request.blob().isPresent()) {
                    return connection.sendRealtime(request.blob().get());
                  }
                  return Completable.fromAction(connection::close);
                },
                /* delayErrors= */ false,
                /* maxConcurrency= */ 1))
        .subscribeWith(
            new DisposableCompletableObserver() {
              @Override
              public void onComplete() {
                connection.close();
                // Nothing more is sent, so a close need not wait for a response.
                closingAnswerSent.onComplete();
              }

              @Override
              public void onError(Throwable e) {
                logger.error("The live send loop failed; closing the connection.", e);
                connection.close(e);
                closingAnswerSent.onComplete();
              }
            });
  }

  /**
   * Screens the spoken input and output of a model response with the model callbacks.
   *
   * @return the resulting events; a blocked turn among them restarts the connection.
   */
  private Single<Flowable<Event>> screenLiveResponse(
      InvocationContext invocationContext,
      LlmRequest llmRequest,
      LlmResponse llmResponse,
      Context callLlmContext,
      AtomicReference<String> turnOutput,
      Set<String> restartEventIds) {
    // What the old connection sends after a block is dropped, not screened.
    if (!restartEventIds.isEmpty()) {
      return Single.just(Flowable.<Event>empty());
    }
    Event baseEventForThisLlmResponse = newLiveEvent(invocationContext);
    Event inputScreeningEvent = newLiveEvent(invocationContext);
    Flowable<Event> events =
        Flowable.defer(() ->
            postprocess(
                invocationContext,
                baseEventForThisLlmResponse,
                llmRequest,
                llmResponse,
                callLlmContext));
    String spoken = turnOutput.updateAndGet(sofar -> spokenSoFar(sofar, llmResponse));
    Maybe<Event> blockedOutput =
        llmResponse.outputTranscription().isEmpty() || spoken.isEmpty()
            ? Maybe.empty()
            : screenModelOutput(
                invocationContext, llmRequest, llmResponse, spoken, baseEventForThisLlmResponse);
    // A partial response is not saved, so its after-model writes get a separate event.
    Flowable<Event> outputWrites =
        llmResponse.partial().orElse(false)
            ? callbackWrites(invocationContext, baseEventForThisLlmResponse).toFlowable()
            : Flowable.empty();
    return blockedOutput
        .map(blocked -> {
          restartEventIds.add(blocked.id());
          return Flowable.just(blocked);
        })
        .switchIfEmpty(
            screenSpokenInput(invocationContext, llmRequest, llmResponse, inputScreeningEvent)
                .map(blocked -> {
                  restartEventIds.add(blocked.id());
                  return Flowable.concat(outputWrites, events, Flowable.just(blocked));
                })
                .defaultIfEmpty(
                    Flowable.concat(
                        outputWrites,
                        callbackWrites(invocationContext, inputScreeningEvent).toFlowable(),
                        events)));
  }

  /**
   * Queues the function responses in {@code event} for the model. When the event ends the
   * connection, stops the connection's streaming tools; a restart also closes the connection at
   * once.
   */
  private static void onLiveEvent(
      InvocationContext invocationContext,
      Event event,
      Predicate<Event> endsConnection,
      Set<String> restartEventIds,
      AtomicReference<Content> closingAnswer,
      Set<Content> flowAnswers,
      Action closeConnection)
      throws Throwable {
    ImmutableList<FunctionResponse> functionResponses = event.functionResponses();
    boolean endsThisConnection = endsConnection.test(event);
    if (endsThisConnection) {
      stopStreamingTools(invocationContext);
    }
    if (!functionResponses.isEmpty()) {
      Content answer = event.content().get();
      if (endsThisConnection) {
        closingAnswer.set(answer);
      }
      flowAnswers.add(answer);
      invocationContext.liveRequestQueue().get().content(answer);
    }
    // Only a restart closes right away; a transfer or task_completed closes once
    // its function response is sent.
    if (restartEventIds.contains(event.id())) {
      closeConnection.run();
    }
  }

  /**
   * Emits {@code event}; when it ends the connection, follows with the transferred-to agent's run,
   * the end of a step, or a restart on a new connection.
   */
  private Flowable<Event> followLiveEvent(
      InvocationContext invocationContext,
      Event event,
      Context spanContext,
      Function<Event, Completable> closeAfterAnswer,
      Set<String> restartEventIds) {
    Flowable<Event> events = Flowable.just(event);
    if (event.actions().transferToAgent().isPresent()) {
      BaseAgent rootAgent = invocationContext.agent().rootAgent();
      Optional<BaseAgent> nextAgent = rootAgent.findAgent(event.actions().transferToAgent().get());
      if (nextAgent.isEmpty()) {
        throw new IllegalStateException(
            "Agent not found: " + event.actions().transferToAgent().get());
      }
      Flowable<Event> nextAgentEvents =
          closeAfterAnswer
              .apply(event)
              .andThen(
                  Flowable.defer(() -> {
                    try (Scope scope = spanContext.makeCurrent()) {
                      return nextAgent.get().runLive(invocationContext);
                    }
                  }));
      events = Flowable.concat(events, nextAgentEvents);
    } else if (completesTask(event)) {
      // The step ends here, so the next one starts on a new connection.
      events = events.concatWith(closeAfterAnswer.apply(event));
    } else if (restartEventIds.contains(event.id())) {
      // A new connection replays the history, which now ends with the blocked turn.
      events =
          events.concatWith(
              // Wait for the Runner to save the turn so the replayed history
              // includes it.
              PersistBarrier.awaitPersisted(invocationContext, ImmutableList.of(event))
                  .andThen(
                      Flowable.defer(() -> {
                        try (Scope scope = spanContext.makeCurrent()) {
                          return runLive(invocationContext);
                        }
                      })));
    }
    return events;
  }

  /**
   * Any live agent's own task_completed tool ends its live run, not only when running as a
   * SequentialAgent step; offeredTo limits only which agents receive the tool. ADK Python does the
   * same.
   */
  private static boolean completesTask(Event event) {
    return event.functionResponses().stream()
        .anyMatch(response -> response.name().equals(Optional.of(TaskCompletedTool.NAME)));
  }

  /**
   * Sends content from the live request queue, saving any complete user turn to the session first
   * so a later connection's history includes it. Content with only function responses is sent as is
   * and not saved here; the flow saves the ones it generates as the agent's events. Other content
   * is not sent if a before-model callback blocks it; {@code blockedInputTurns} receives its
   * replacement turn instead.
   *
   * <p>Caller content meets the file URI policy before it is saved, screened or sent; function
   * responses the flow queued ({@code fromFlow}) only under {@code checkAllContent}, as in {@code
   * callLlm}.
   */
  private Completable sendLiveContent(
      InvocationContext context,
      LlmRequest llmRequest,
      BaseLlmConnection connection,
      Content liveContent,
      boolean fromFlow,
      boolean partial,
      FlowableProcessor<Event> blockedInputTurns) {
    // Reject before saving or sending, as in ADK Python.
    if (liveContent.parts().orElse(ImmutableList.of()).stream()
        .anyMatch(part -> part.functionCall().isPresent())) {
      return Completable.error(
          new IllegalArgumentException("User message cannot contain function calls."));
    }
    Optional<Content> admitted =
        fromFlow
            ? FileUris.filter(context, liveContent)
            : FileUris.filterCallerContent(context, liveContent);
    if (admitted.isEmpty()) {
      return Completable.complete();
    }
    Content content = admitted.get();
    List<Part> parts = content.parts().orElse(ImmutableList.of());
    if (!parts.isEmpty() && parts.stream().allMatch(part -> part.functionResponse().isPresent())) {
      return connection.sendContent(content, partial);
    }
    boolean answersTools = parts.stream().anyMatch(part -> part.functionResponse().isPresent());
    Content userContent =
        answersTools || content.role().filter(role -> !role.isEmpty()).isPresent()
            ? content
            : content.toBuilder().role(Role.USER).build();
    // Deferred so the before-model callbacks run when the send loop subscribes, in send order.
    Completable screenThenSend =
        Completable.defer(() -> {
          Event screeningEvent = newLiveEvent(context);
          return screenLiveInput(context, llmRequest, userContent, screeningEvent)
              .doOnSuccess(blockedInputTurns::onNext)
              .isEmpty()
              .flatMapCompletable(passed ->
                  passed
                      ? callbackWrites(context, screeningEvent)
                          .doOnSuccess(blockedInputTurns::onNext)
                          .ignoreElement()
                          .andThen(connection.sendContent(userContent, partial))
                      : Completable.complete());
        });
    if (partial || answersTools) {
      return screenThenSend;
    }
    Event userEvent =
        Event.builder()
            .id(context.newUuid())
            .timestamp(context.now().toEpochMilli())
            .invocationId(context.invocationId())
            .author(Role.USER)
            .content(userContent)
            .build();
    return context
        .sessionService()
        .appendEvent(context.session(), userEvent)
        .ignoreElement()
        .andThen(screenThenSend);
  }

  /**
   * Runs the before-model callbacks over a request holding only {@code content}, a live user input.
   *
   * @return the turn that replaces the input when a callback returns a response.
   */
  private Maybe<Event> screenLiveInput(
      InvocationContext context, LlmRequest llmRequest, Content content, Event baseEvent) {
    LlmRequest.Builder screenedRequest = llmRequest.toBuilder().contents(ImmutableList.of(content));
    return handleBeforeModelCallback(context, screenedRequest, baseEvent)
        .map(response -> replacementTurn(context, baseEvent, llmRequest, response));
  }

  /** Screens a finished input transcription in {@code llmResponse} as the user's spoken input. */
  private Maybe<Event> screenSpokenInput(
      InvocationContext context, LlmRequest llmRequest, LlmResponse llmResponse, Event baseEvent) {
    Optional<String> heard =
        llmResponse
            .inputTranscription()
            .filter(transcription -> transcription.finished().orElse(false))
            .flatMap(Transcription::text)
            .filter(text -> !text.isEmpty());
    if (heard.isEmpty()) {
      return Maybe.empty();
    }
    return screenLiveInput(
        context,
        llmRequest,
        Content.builder().role(Role.USER).parts(Part.fromText(heard.get())).build(),
        baseEvent);
  }

  /**
   * Runs the after-model callbacks over {@code llmResponse} carrying the turn's output
   * transcription so far, {@code spoken}.
   *
   * @return the turn that replaces the model's output when a callback returns a response.
   */
  private Maybe<Event> screenModelOutput(
      InvocationContext context,
      LlmRequest llmRequest,
      LlmResponse llmResponse,
      String spoken,
      Event baseEvent) {
    Transcription spokenTranscription =
        Transcription.builder().text(spoken).finished(false).build();
    LlmResponse screened = llmResponse.toBuilder().outputTranscription(spokenTranscription).build();
    return afterModelCallbackResponse(context, screened, baseEvent)
        .map(response ->
            replacementTurn(
                context,
                baseEvent,
                llmRequest,
                // The accumulated transcription is the flow's, so it is dropped unless replaced.
                response.outputTranscription().equals(Optional.of(spokenTranscription))
                    ? response.toBuilder().outputTranscription(null).build()
                    : response));
  }

  /** Returns the turn the model's output so far amounts to once {@code llmResponse} arrives. */
  private static String spokenSoFar(String spoken, LlmResponse llmResponse) {
    String turnSoFar =
        llmResponse.turnComplete().orElse(false) || llmResponse.interrupted().orElse(false)
            ? ""
            : spoken;
    Optional<Transcription> heard = llmResponse.outputTranscription();
    if (heard.isEmpty()) {
      return turnSoFar;
    }
    return heard.get().finished().orElse(false) ? "" : turnSoFar + heard.get().text().orElse("");
  }

  /** Returns the completed turn that stands in for live input or output a callback blocked. */
  private Event replacementTurn(
      InvocationContext context, Event baseEvent, LlmRequest llmRequest, LlmResponse response) {
    LlmResponse.Builder turn = response.toBuilder().partial(false).turnComplete(true);
    // It is the model's turn, whatever role the callback gave it: a history replayed after a
    // restart must end with the model's turn, or the model answers it.
    response
        .content()
        .ifPresent(content -> turn.content(content.toBuilder().role(Role.MODEL).build()));
    return buildModelResponseEvent(context, baseEvent, llmRequest, turn.build());
  }

  /**
   * Returns an event that saves the state and artifact changes made through the actions of {@code
   * callbackEvent} when a callback returns no response, as in ADK Kotlin.
   */
  private static Maybe<Event> callbackWrites(InvocationContext context, Event callbackEvent) {
    return Maybe.defer(() -> {
      EventActions actions = callbackEvent.actions();
      if (actions.stateDelta().isEmpty() && actions.artifactDelta().isEmpty()) {
        return Maybe.empty();
      }
      return Maybe.just(
          newLiveEvent(context).toBuilder()
              .actions(
                  EventActions.builder()
                      .stateDelta(actions.stateDelta())
                      .artifactDelta(actions.artifactDelta())
                      .build())
              .build());
    });
  }

  private static Event newLiveEvent(InvocationContext context) {
    return Event.builder()
        .id(context.newUuid())
        .timestamp(context.now().toEpochMilli())
        .invocationId(context.invocationId())
        .author(context.agent().name())
        .branch(context.branch().orElse(null))
        .build();
  }

  /**
   * Builds an {@link Event} from LLM response, request, and base event data.
   *
   * <p>Populates the event with LLM output and tool function call metadata.
   *
   * @return A fully constructed {@link Event} representing the LLM response.
   */
  private Flowable<Event> buildPostprocessingEvents(
      LlmResponse updatedResponse,
      List<Iterable<Event>> eventIterables,
      InvocationContext context,
      Event baseEventForLlmResponse,
      LlmRequest llmRequest,
      Context parentContext) {
    Flowable<Event> processorEvents = Flowable.fromIterable(Iterables.concat(eventIterables));
    if (updatedResponse.content().isEmpty()
        && updatedResponse.errorCode().isEmpty()
        && !updatedResponse.interrupted().orElse(false)
        && !updatedResponse.turnComplete().orElse(false)
        && (context.runConfig().streamingMode() != StreamingMode.BIDI
            || updatedResponse.usageMetadata().isEmpty())
        && updatedResponse.inputTranscription().isEmpty()
        && updatedResponse.outputTranscription().isEmpty()
        && updatedResponse.groundingMetadata().isEmpty()) {
      return processorEvents;
    }

    Event modelResponseEvent =
        buildModelResponseEvent(context, baseEventForLlmResponse, llmRequest, updatedResponse);
    if (modelResponseEvent.functionCalls().isEmpty()
        || modelResponseEvent.partial().orElse(false)) {
      return processorEvents.concatWith(Flowable.just(modelResponseEvent));
    }

    Flowable<Event> functionEvents =
        runFunctionCalls(context, modelResponseEvent, llmRequest, parentContext);

    return processorEvents.concatWith(Flowable.just(modelResponseEvent)).concatWith(functionEvents);
  }

  /**
   * Returns whether {@code event} is a complete handoff by the chat or task workflow node that
   * {@code context} runs; the workflow runs its target as a node and checks that target itself.
   */
  private static boolean handsOffToANode(InvocationContext context, Event event) {
    return !event.partial().orElse(false)
        && context
            .agentMode(context.agent())
            .filter(mode -> mode == AgentMode.CHAT || mode == AgentMode.TASK)
            .isPresent()
        && event.actions().transferToAgent().isPresent();
  }

  /**
   * Emits {@code event}, followed by the transferred-to agent's run when it carries a transfer.
   * Shared so a replayed transfer continues into its target the way a fresh one does.
   */
  private Flowable<Event> followTransfer(
      Event event, InvocationContext context, Context spanContext) {
    Flowable<Event> self = Flowable.just(event);
    // A reply's chunks share its actions, so its complete event carries the same transfer.
    if (event.partial().orElse(false) || event.actions().transferToAgent().isEmpty()) {
      return self;
    }
    // The workflow runs a chat or task node's handoff as a node.
    if (handsOffToANode(context, event)) {
      return self;
    }
    String agentToTransfer = event.actions().transferToAgent().get();
    Optional<BaseAgent> nextAgent = context.agent().rootAgent().findAgent(agentToTransfer);
    if (nextAgent.isEmpty()) {
      logger.error("Agent not found: {}", agentToTransfer);
      return self.concatWith(
          Flowable.error(new IllegalStateException("Agent not found: " + agentToTransfer)));
    }
    // In a workflow an agent its parent calls as a tool runs only as one, even when the model names
    // it in a transfer.
    if (context.nodePath().isPresent() && LlmAgent.runsAsTool(nextAgent.get())) {
      return self.concatWith(
          Flowable.error(
              new IllegalStateException(
                  "Agent "
                      + context.agent().name()
                      + " cannot transfer to agent "
                      + agentToTransfer
                      + ", which runs only as a tool.")));
    }
    BaseAgent target;
    // Resumable only: restricting the default flow too would move behavior for existing callers.
    if (context.isResumable() && context.agent() instanceof LlmAgent llmAgent) {
      Optional<BaseAgent> declared = declaredTransferTarget(context, llmAgent, agentToTransfer);
      if (declared.isEmpty()) {
        return self.concatWith(
            Flowable.error(
                new IllegalStateException(
                    "Agent "
                        + llmAgent.name()
                        + " is not allowed to transfer to the requested agent.")));
      }
      target = declared.get();
    } else {
      target = nextAgent.get();
    }
    // Otherwise the target can build its request from a session missing the transfer event.
    return self.concatWith(
        PersistBarrier.awaitPersisted(context, ImmutableList.of(event))
            .andThen(
                // Not around the barrier: andThen may subscribe the target on another thread.
                Flowable.defer(() -> target.runAsync(context))
                    .compose(Tracing.withContext(spanContext))));
  }

  /**
   * Returns the agent {@code from} may transfer to under {@code name}, or empty when the transfer
   * is not allowed. Resolves through the declared targets rather than the tree, as Python does, so
   * a same-named agent on an unrelated branch cannot stand in for the declared one.
   */
  private static Optional<BaseAgent> declaredTransferTarget(
      InvocationContext context, LlmAgent from, String name) {
    if (name.equals(from.name())) {
      return Optional.of(from);
    }
    return from.transferTargets(context).stream()
        .filter(candidate -> candidate.name().equals(name))
        .findFirst();
  }

  /**
   * Runs {@code callEvent}'s function calls and emits what follows from them: the tool-confirmation
   * request, the function response, and any structured final response. Shared by the normal
   * postprocessing path and by replaying calls a previous run never executed.
   */
  private Flowable<Event> runFunctionCalls(
      InvocationContext context, Event callEvent, LlmRequest llmRequest, Context parentContext) {
    try (Scope scope = parentContext.makeCurrent()) {
      Maybe<Event> maybeFunctionResponseEvent =
          context.runConfig().streamingMode() == StreamingMode.BIDI
              ? Functions.handleFunctionCallsLive(context, callEvent, llmRequest.tools())
              : Functions.handleFunctionCalls(context, callEvent, llmRequest.tools());
      return maybeFunctionResponseEvent
          .flatMapPublisher(functionResponseEvent -> {
            Optional<Event> toolConfirmationEvent =
                Functions.generateRequestConfirmationEvent(
                    context, callEvent, functionResponseEvent);
            List<Event> events = new ArrayList<>();
            toolConfirmationEvent.ifPresent(events::add);
            events.add(functionResponseEvent);
            OutputSchema.getStructuredModelResponse(functionResponseEvent)
                .ifPresent(
                    json -> events.add(OutputSchema.createFinalModelResponseEvent(context, json)));
            return Flowable.fromIterable(events);
          })
          .onErrorResumeNext(error ->
              error instanceof Functions.WaitWithFinishedResponses wait
                  // The finished calls' responses are saved first, then the node waits.
                  ? Flowable.fromOptional(wait.finishedResponses())
                      .concatWith(Flowable.error(wait.getCause()))
                  : Flowable.error(error));
    }
  }

  /**
   * Traces an LLM call without an associated exception. This is an overload for {@link
   * Tracing#traceCallLlm} for successful calls.
   */
  private void traceCallLlm(
      Span span,
      InvocationContext context,
      String eventId,
      LlmRequest llmRequest,
      LlmResponse llmResponse) {
    Tracing.traceCallLlm(span, context, eventId, llmRequest, llmResponse, null);
  }

  private Event buildModelResponseEvent(
      InvocationContext context,
      Event baseEventForLlmResponse,
      LlmRequest llmRequest,
      LlmResponse llmResponse) {
    Event.Builder eventBuilder =
        baseEventForLlmResponse.toBuilder()
            .timestamp(context.now().toEpochMilli())
            .content(llmResponse.content().orElse(null))
            .partial(llmResponse.partial().orElse(null))
            .errorCode(llmResponse.errorCode().orElse(null))
            .errorMessage(llmResponse.errorMessage().orElse(null))
            .interrupted(llmResponse.interrupted().orElse(null))
            .turnComplete(llmResponse.turnComplete().orElse(null))
            .groundingMetadata(llmResponse.groundingMetadata().orElse(null))
            .avgLogprobs(llmResponse.avgLogprobs().orElse(null))
            .finishReason(llmResponse.finishReason().orElse(null))
            .usageMetadata(llmResponse.usageMetadata().orElse(null))
            .modelVersion(llmResponse.modelVersion().orElse(null))
            .inputTranscription(llmResponse.inputTranscription().orElse(null))
            .outputTranscription(llmResponse.outputTranscription().orElse(null))
            .cacheMetadata(llmResponse.cacheMetadata().orElse(null));

    Event event = eventBuilder.build();

    // Only ids and tool names: the event's content and the calls' arguments can quote the user.
    logger.debug(
        "Event {} has function calls: {}",
        event.id(),
        event.functionCalls().stream()
            .map(functionCall -> functionCall.name().orElse(""))
            .collect(toImmutableList()));

    if (!event.functionCalls().isEmpty()) {
      Functions.populateClientFunctionCallId(event, context.uuidProvider());
      Set<String> longRunningToolIds =
          Functions.getLongRunningFunctionCalls(event.functionCalls(), llmRequest.tools());
      logger.debug("longRunningToolIds: {}", longRunningToolIds);
      if (!longRunningToolIds.isEmpty()) {
        event.setLongRunningToolIds(longRunningToolIds);
      }
    }
    return event;
  }
}
