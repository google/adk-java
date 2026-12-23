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

package com.google.adk.tokt

import com.google.adk.agents.BaseAgent as JavaBaseAgent
import com.google.adk.agents.CallbackContext as JavaCallbackContext
import com.google.adk.agents.InvocationContext as JavaInvocationContext
import com.google.adk.agents.LiveRequest as JavaLiveRequest
import com.google.adk.agents.LiveRequestQueue
import com.google.adk.agents.ReadonlyContext as JavaReadonlyContext
import com.google.adk.agents.RunConfig as JavaRunConfig
import com.google.adk.artifacts.InMemoryArtifactService as JavaInMemoryArtifactService
import com.google.adk.events.Event as JavaEvent
import com.google.adk.events.EventActions as JavaEventActions
import com.google.adk.events.EventCompaction as JavaEventCompaction
import com.google.adk.kt.agents.BaseAgent as KtBaseAgent
import com.google.adk.kt.agents.CallbackContext as KtCallbackContext
import com.google.adk.kt.agents.Context as KtContext
import com.google.adk.kt.agents.InvocationContext as KtInvocationContext
import com.google.adk.kt.agents.LiveRequestQueue as KtLiveRequestQueue
import com.google.adk.kt.agents.LiveRunConfig as KtLiveRunConfig
import com.google.adk.kt.agents.LlmAgent as KtLlmAgent
import com.google.adk.kt.agents.ResumabilityConfig as KtResumabilityConfig
import com.google.adk.kt.agents.RunConfig as KtRunConfig
import com.google.adk.kt.agents.StreamingMode as KtStreamingMode
import com.google.adk.kt.agents.ToolExecutionMode as KtToolExecutionMode
import com.google.adk.kt.agents.TypedData
import com.google.adk.kt.annotations.FrameworkInternalApi
import com.google.adk.kt.apps.App as KtApp
import com.google.adk.kt.callbacks.AfterModelCallback as KtAfterModelCallback
import com.google.adk.kt.callbacks.CallbackChoice as KtCallbackChoice
import com.google.adk.kt.events.Event as KtEvent
import com.google.adk.kt.events.EventActions as KtEventActions
import com.google.adk.kt.events.EventCompaction as KtEventCompaction
import com.google.adk.kt.models.CacheMetadata as KtCacheMetadata
import com.google.adk.kt.models.LiveConnection as KtLiveConnection
import com.google.adk.kt.models.LlmRequest as KtLlmRequest
import com.google.adk.kt.models.LlmResponse as KtLlmResponse
import com.google.adk.kt.models.Model as KtModel
import com.google.adk.kt.models.RealtimeInput as KtRealtimeInput
import com.google.adk.kt.plugins.Plugin as KtPlugin
import com.google.adk.kt.runners.InMemoryRunner as KtInMemoryRunner
import com.google.adk.kt.runners.Runner as KtRunner
import com.google.adk.kt.serialization.anyToJsonElement
import com.google.adk.kt.sessions.GetSessionConfig as KtGetSessionConfig
import com.google.adk.kt.sessions.InMemorySessionService as KtInMemorySessionService
import com.google.adk.kt.sessions.Session as KtSession
import com.google.adk.kt.sessions.SessionKey as KtSessionKey
import com.google.adk.kt.sessions.SessionService as KtSessionService
import com.google.adk.kt.sessions.State as KtState
import com.google.adk.kt.tools.BaseTool as KtBaseTool
import com.google.adk.kt.tools.BuiltInCodeExecutionTool as KtBuiltInCodeExecutionTool
import com.google.adk.kt.tools.ToolContext as KtToolContext
import com.google.adk.kt.types.ActivityHandling as KtActivityHandling
import com.google.adk.kt.types.AudioTranscriptionConfig as KtAudioTranscriptionConfig
import com.google.adk.kt.types.AudioTranscriptionConfigMode as KtAudioTranscriptionConfigMode
import com.google.adk.kt.types.AutomaticActivityDetection as KtAutomaticActivityDetection
import com.google.adk.kt.types.AvatarConfig as KtAvatarConfig
import com.google.adk.kt.types.Behavior as KtBehavior
import com.google.adk.kt.types.Blob as KtBlob
import com.google.adk.kt.types.Citation as KtCitation
import com.google.adk.kt.types.CitationMetadata as KtCitationMetadata
import com.google.adk.kt.types.Content as KtContent
import com.google.adk.kt.types.ContextWindowCompressionConfig as KtContextWindowCompressionConfig
import com.google.adk.kt.types.CustomizedAvatar as KtCustomizedAvatar
import com.google.adk.kt.types.EndSensitivity as KtEndSensitivity
import com.google.adk.kt.types.FileData as KtFileData
import com.google.adk.kt.types.FinishReason as KtFinishReason
import com.google.adk.kt.types.FunctionCall as KtFunctionCall
import com.google.adk.kt.types.FunctionCallingConfig as KtFunctionCallingConfig
import com.google.adk.kt.types.FunctionCallingConfigMode as KtFunctionCallingConfigMode
import com.google.adk.kt.types.FunctionDeclaration as KtFunctionDeclaration
import com.google.adk.kt.types.FunctionResponse as KtFunctionResponse
import com.google.adk.kt.types.FunctionResponseBlob as KtFunctionResponseBlob
import com.google.adk.kt.types.FunctionResponseFileData as KtFunctionResponseFileData
import com.google.adk.kt.types.FunctionResponsePart as KtFunctionResponsePart
import com.google.adk.kt.types.FunctionResponseScheduling as KtFunctionResponseScheduling
import com.google.adk.kt.types.GenerateContentConfig as KtConfig
import com.google.adk.kt.types.GenerationConfigRoutingConfig as KtRoutingConfig
import com.google.adk.kt.types.GenerationConfigRoutingConfigManualRoutingMode as KtManualRoutingMode
import com.google.adk.kt.types.GoogleMaps as KtGoogleMaps
import com.google.adk.kt.types.GoogleSearch as KtGoogleSearch
import com.google.adk.kt.types.GroundingMetadata as KtGroundingMetadata
import com.google.adk.kt.types.HarmBlockMethod as KtHarmBlockMethod
import com.google.adk.kt.types.HarmBlockThreshold as KtHarmBlockThreshold
import com.google.adk.kt.types.HarmCategory as KtHarmCategory
import com.google.adk.kt.types.InteractionStatus as KtInteractionStatus
import com.google.adk.kt.types.LiveConnectConfig as KtLiveConnectConfig
import com.google.adk.kt.types.LiveServerGoAway as KtLiveServerGoAway
import com.google.adk.kt.types.LiveServerSessionResumptionUpdate as KtLiveServerSessionResumptionUpdate
import com.google.adk.kt.types.LogprobsResult as KtLogprobsResult
import com.google.adk.kt.types.MediaResolution as KtMediaResolution
import com.google.adk.kt.types.Modality as KtModality
import com.google.adk.kt.types.MultiSpeakerVoiceConfig as KtMultiSpeakerVoiceConfig
import com.google.adk.kt.types.Part as KtPart
import com.google.adk.kt.types.PartialArgValue as KtPartialArgValue
import com.google.adk.kt.types.PrebuiltVoiceConfig as KtPrebuiltVoiceConfig
import com.google.adk.kt.types.ProactivityConfig as KtProactivityConfig
import com.google.adk.kt.types.RealtimeInputConfig as KtRealtimeInputConfig
import com.google.adk.kt.types.ReplicatedVoiceConfig as KtReplicatedVoiceConfig
import com.google.adk.kt.types.Retrieval as KtRetrieval
import com.google.adk.kt.types.SafetySetting as KtSafetySetting
import com.google.adk.kt.types.Schema as KtSchema
import com.google.adk.kt.types.ServiceTier as KtServiceTier
import com.google.adk.kt.types.SessionResumptionConfig as KtSessionResumptionConfig
import com.google.adk.kt.types.SlidingWindow as KtSlidingWindow
import com.google.adk.kt.types.SpeakerVoiceConfig as KtSpeakerVoiceConfig
import com.google.adk.kt.types.SpeechConfig as KtSpeechConfig
import com.google.adk.kt.types.StartSensitivity as KtStartSensitivity
import com.google.adk.kt.types.ThinkingConfig as KtThinkingConfig
import com.google.adk.kt.types.ThinkingLevel as KtThinkingLevel
import com.google.adk.kt.types.Tool as KtTool
import com.google.adk.kt.types.ToolCodeExecution as KtToolCodeExecution
import com.google.adk.kt.types.ToolConfig as KtToolConfig
import com.google.adk.kt.types.Transcription as KtTranscription
import com.google.adk.kt.types.TranslationConfig as KtTranslationConfig
import com.google.adk.kt.types.TurnCompleteReason as KtTurnCompleteReason
import com.google.adk.kt.types.TurnCoverage as KtTurnCoverage
import com.google.adk.kt.types.Type as KtType
import com.google.adk.kt.types.UrlContext as KtUrlContext
import com.google.adk.kt.types.UsageMetadata as KtUsageMetadata
import com.google.adk.kt.types.VertexAISearch as KtVertexAISearch
import com.google.adk.kt.types.VertexAISearchDataStoreSpec as KtVertexAISearchDataStoreSpec
import com.google.adk.kt.types.VertexRagStore as KtVertexRagStore
import com.google.adk.kt.types.VertexRagStoreRagResource as KtVertexRagStoreRagResource
import com.google.adk.kt.types.VoiceActivity as KtVoiceActivity
import com.google.adk.kt.types.VoiceConfig as KtVoiceConfig
import com.google.adk.kt.types.VoiceConsentSignature as KtVoiceConsentSignature
import com.google.adk.kt.types.WordInfo as KtWordInfo
import com.google.adk.kt.workflow.Edge as KtEdge
import com.google.adk.kt.workflow.Node as KtNode
import com.google.adk.kt.workflow.NodeInfo as KtNodeInfo
import com.google.adk.kt.workflow.RequestInput as KtRequestInput
import com.google.adk.kt.workflow.Route as KtRoute
import com.google.adk.kt.workflow.Start as KtStart
import com.google.adk.kt.workflow.Workflow as KtWorkflow
import com.google.adk.memory.InMemoryMemoryService as JavaInMemoryMemoryService
import com.google.adk.models.BaseLlm as JavaBaseLlm
import com.google.adk.models.BaseLlmConnection as JavaBaseLlmConnection
import com.google.adk.models.CacheMetadata as JavaCacheMetadata
import com.google.adk.models.LlmRequest as JavaLlmRequest
import com.google.adk.models.LlmResponse as JavaLlmResponse
import com.google.adk.plugins.BasePlugin as JavaBasePlugin
import com.google.adk.plugins.PluginManager as JavaPluginManager
import com.google.adk.runner.Runner as JavaRunner
import com.google.adk.sessions.BaseSessionService as JavaBaseSessionService
import com.google.adk.sessions.GetSessionConfig as JavaGetSessionConfig
import com.google.adk.sessions.InMemorySessionService as JavaInMemorySessionService
import com.google.adk.sessions.ListEventsResponse as JavaListEventsResponse
import com.google.adk.sessions.Session as JavaSession
import com.google.adk.sessions.SessionKey as JavaSessionKey
import com.google.adk.sessions.State as JavaState
import com.google.adk.tokt.adapters.reconcileActionsToKt
import com.google.adk.tokt.codecs.ContentCodec
import com.google.adk.tokt.codecs.EventCodec
import com.google.adk.tokt.codecs.FunctionDeclarationCodec
import com.google.adk.tokt.codecs.GenerateContentConfigCodec
import com.google.adk.tokt.codecs.GroundingMetadataCodec
import com.google.adk.tokt.codecs.KtBackedEventsMutableView
import com.google.adk.tokt.codecs.KtEventActionsToJavaView
import com.google.adk.tokt.codecs.LiveConnectConfigCodec
import com.google.adk.tokt.codecs.LlmRequestCodec
import com.google.adk.tokt.codecs.LlmResponseCodec
import com.google.adk.tokt.codecs.PartCodec
import com.google.adk.tokt.codecs.RunConfigCodec
import com.google.adk.tokt.codecs.SchemaCodec
import com.google.adk.tokt.codecs.SessionCodec
import com.google.adk.tokt.codecs.TranscriptionCodec
import com.google.adk.tokt.codecs.agentStateFromJava
import com.google.adk.tokt.codecs.agentStateToJava
import com.google.adk.tokt.codecs.reapplyJavaEvent
import com.google.adk.tokt.codecs.reapplyJavaResponse
import com.google.adk.tokt.codecs.stateValueFromJava
import com.google.adk.tokt.codecs.toGenai
import com.google.adk.tokt.codecs.toKt
import com.google.adk.tokt.codecs.typedDataFromJava
import com.google.adk.tokt.codecs.unsupportedFields
import com.google.adk.tools.Annotations.Schema
import com.google.adk.tools.BaseTool as JavaBaseTool
import com.google.adk.tools.BaseToolset as JavaBaseToolset
import com.google.adk.tools.BuiltInCodeExecutionTool as JavaBuiltInCodeExecutionTool
import com.google.adk.tools.FunctionTool as JavaFunctionTool
import com.google.adk.tools.ToolContext as JavaToolContext
import com.google.adk.workflow.NodeInfo as JavaNodeInfo
import com.google.adk.workflow.Route as JavaRoute
import com.google.common.truth.Truth.assertThat
import com.google.errorprone.annotations.CanIgnoreReturnValue
import com.google.genai.types.ActivityHandling as GenaiActivityHandling
import com.google.genai.types.AudioTranscriptionConfig as GenaiAudioTranscriptionConfig
import com.google.genai.types.AudioTranscriptionConfigMode as GenaiAudioTranscriptionConfigMode
import com.google.genai.types.AutomaticActivityDetection as GenaiAutomaticActivityDetection
import com.google.genai.types.AvatarConfig as GenaiAvatarConfig
import com.google.genai.types.Behavior as GenaiBehavior
import com.google.genai.types.Blob as GenaiBlob
import com.google.genai.types.CodeExecutionResult as GenaiCodeExecutionResult
import com.google.genai.types.Content as GenaiContent
import com.google.genai.types.ContextWindowCompressionConfig as GenaiContextWindowCompressionConfig
import com.google.genai.types.CustomMetadata as GenaiCustomMetadata
import com.google.genai.types.CustomizedAvatar as GenaiCustomizedAvatar
import com.google.genai.types.EndSensitivity as GenaiEndSensitivity
import com.google.genai.types.ExecutableCode as GenaiExecutableCode
import com.google.genai.types.FinishReason as GenaiFinishReason
import com.google.genai.types.FunctionCall as GenaiFunctionCall
import com.google.genai.types.FunctionCallingConfig as GenaiFunctionCallingConfig
import com.google.genai.types.FunctionDeclaration as GenaiFunctionDeclaration
import com.google.genai.types.FunctionResponse as GenaiFunctionResponse
import com.google.genai.types.FunctionResponseBlob as GenaiFunctionResponseBlob
import com.google.genai.types.FunctionResponseFileData as GenaiFunctionResponseFileData
import com.google.genai.types.FunctionResponsePart as GenaiFunctionResponsePart
import com.google.genai.types.GenerateContentConfig as GenaiGenerateContentConfig
import com.google.genai.types.GenerateContentResponseUsageMetadata as GenaiUsageMetadata
import com.google.genai.types.GroundingChunk as GenaiGroundingChunk
import com.google.genai.types.GroundingChunkMaps as GenaiGroundingChunkMaps
import com.google.genai.types.GroundingChunkRetrievedContext as GenaiGroundingChunkRetrievedContext
import com.google.genai.types.GroundingChunkWeb as GenaiGroundingChunkWeb
import com.google.genai.types.GroundingMetadata as GenaiGroundingMetadata
import com.google.genai.types.GroundingSupport as GenaiGroundingSupport
import com.google.genai.types.HarmBlockThreshold as GenaiHarmBlockThreshold
import com.google.genai.types.HarmCategory as GenaiHarmCategory
import com.google.genai.types.LanguageAuto as GenaiLanguageAuto
import com.google.genai.types.LanguageHints as GenaiLanguageHints
import com.google.genai.types.LiveConnectConfig as GenaiLiveConnectConfig
import com.google.genai.types.MediaModality as GenaiMediaModality
import com.google.genai.types.MediaResolution as GenaiMediaResolution
import com.google.genai.types.Modality as GenaiModality
import com.google.genai.types.ModalityTokenCount as GenaiModalityTokenCount
import com.google.genai.types.MultiSpeakerVoiceConfig as GenaiMultiSpeakerVoiceConfig
import com.google.genai.types.Part as GenaiPart
import com.google.genai.types.PartMediaResolution as GenaiPartMediaResolution
import com.google.genai.types.PartialArg as GenaiPartialArg
import com.google.genai.types.PrebuiltVoiceConfig as GenaiPrebuiltVoiceConfig
import com.google.genai.types.ProactivityConfig as GenaiProactivityConfig
import com.google.genai.types.RealtimeInputConfig as GenaiRealtimeInputConfig
import com.google.genai.types.ReplicatedVoiceConfig as GenaiReplicatedVoiceConfig
import com.google.genai.types.RetrievalMetadata as GenaiRetrievalMetadata
import com.google.genai.types.SafetySetting as GenaiSafetySetting
import com.google.genai.types.Schema as GenaiSchema
import com.google.genai.types.SearchEntryPoint as GenaiSearchEntryPoint
import com.google.genai.types.Segment as GenaiSegment
import com.google.genai.types.SessionResumptionConfig as GenaiSessionResumptionConfig
import com.google.genai.types.SlidingWindow as GenaiSlidingWindow
import com.google.genai.types.SpeakerVoiceConfig as GenaiSpeakerVoiceConfig
import com.google.genai.types.SpeechConfig as GenaiSpeechConfig
import com.google.genai.types.StartSensitivity as GenaiStartSensitivity
import com.google.genai.types.ThinkingConfig as GenaiThinkingConfig
import com.google.genai.types.Tool as GenaiTool
import com.google.genai.types.ToolCall as GenaiToolCall
import com.google.genai.types.ToolCodeExecution as GenaiToolCodeExecution
import com.google.genai.types.ToolConfig as GenaiToolConfig
import com.google.genai.types.ToolResponse as GenaiToolResponse
import com.google.genai.types.TrafficType as GenaiTrafficType
import com.google.genai.types.Transcription as GenaiTranscription
import com.google.genai.types.TranslationConfig as GenaiTranslationConfig
import com.google.genai.types.TurnCoverage as GenaiTurnCoverage
import com.google.genai.types.VideoMetadata as GenaiVideoMetadata
import com.google.genai.types.VoiceConfig as GenaiVoiceConfig
import com.google.genai.types.VoiceConsentSignature as GenaiVoiceConsentSignature
import com.google.genai.types.WordInfo as GenaiWordInfo
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Flowable
import io.reactivex.rxjava3.core.Maybe
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.processors.FlowableProcessor
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.jvm.optionals.getOrNull
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/** Runs one user turn on the shared test session and collects the events it emits. */
@CanIgnoreReturnValue
private suspend fun KtInMemoryRunner.turn(text: String = "go") =
  runAsync(userId = "u", sessionId = "s", newMessage = KtContent.fromText("user", text)).toList()

/**
 * Exercises the Kotlin (engine) [KtInMemoryRunner] driving a Kotlin agent whose components are ADK
 * Java components adapted via [JavaAdkToKt] (forward interop).
 */
class KtRunnerInteropTest {

  /** A Java tool that echoes its args; used by the engine runner via [JavaAdkToKt.asKtTool]. */
  private class JavaEchoTool : JavaBaseTool("java_echo", "echoes args") {
    // A parameter schema covering every SchemaCodec facet: object + properties, nested array items,
    // an enum, and required.
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(
        GenaiFunctionDeclaration.builder()
          .name("java_echo")
          .description("echoes args")
          .parameters(
            GenaiSchema.builder()
              .type("OBJECT")
              .properties(
                mapOf(
                  "text" to
                    GenaiSchema.builder().type("STRING").description("text to echo").build(),
                  "tags" to
                    GenaiSchema.builder()
                      .type("ARRAY")
                      .items(GenaiSchema.builder().type("STRING").build())
                      .build(),
                  "mode" to
                    GenaiSchema.builder().type("STRING").enum_(listOf("upper", "lower")).build(),
                )
              )
              .required(listOf("text"))
              .description("echo arguments")
              .build()
          )
          .build()
      )

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> = Single.just(mapOf("echoed" to (args["text"] ?: "")))
  }

  /** A Java tool provided by a [JavaBaseToolset]; used via [JavaAdkToKt.asKtToolset]. */
  private class JavaToolsetTool : JavaBaseTool("toolset_tool", "from a toolset") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("toolset_tool").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> = Single.just(mapOf("from" to "toolset"))
  }

  /** A Java toolset exposing a single [JavaToolsetTool]. */
  private class JavaEchoToolset : JavaBaseToolset {
    override fun getTools(readonlyContext: JavaReadonlyContext?): Flowable<JavaBaseTool> {
      // Read through the readonly-context view so its accessors are exercised, mirroring a real
      // dynamic toolset that filters its tools by the invocation context.
      readonlyContext?.let { ctx ->
        val reads =
          listOf(
            ctx.userContent(),
            ctx.invocationId(),
            ctx.branch(),
            ctx.agentName(),
            ctx.userId(),
            ctx.sessionId(),
            ctx.events(),
            ctx.state(),
            runCatching { ctx.invocationContext() }.isFailure,
          )
        // Pin the values, not just the fact that the accessors returned: a toolset filtering by
        // context is the reason ReadonlyContext is bridged at all.
        check(ctx.agentName() == "a") { "unexpected agentName: ${ctx.agentName()}" }
        check(ctx.userId() == "u") { "unexpected userId: ${ctx.userId()}" }
        check(ctx.sessionId() == "s") { "unexpected sessionId: ${ctx.sessionId()}" }
        check(reads.last() == true) { "invocationContext() should be unavailable here" }
      }
      return Flowable.just<JavaBaseTool>(JavaToolsetTool())
    }

    override fun close() {}
  }

  /**
   * A Java tool that gates on human confirmation: it requests confirmation when none is present,
   * and proceeds once the resumed call carries one. Exercises the interop confirmation bridge.
   */
  private class JavaConfirmTool : JavaBaseTool("java_confirm", "requires confirmation") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("java_confirm").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> {
      val confirmation = toolContext.toolConfirmation()
      if (confirmation.isEmpty) {
        toolContext.requestConfirmation("please approve java_confirm")
        return Single.just(mapOf("status" to "pending"))
      }
      return Single.just(
        mapOf("status" to if (confirmation.get().confirmed()) "confirmed" else "rejected")
      )
    }
  }

  /** A long-running Java tool that returns only a pending status. */
  private class JavaPendingTool :
    JavaBaseTool("java_pending", "long-running", /* isLongRunning= */ true) {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("java_pending").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> = Single.just(mapOf("status" to "pending"))
  }

  /**
   * A Java tool that mutates its [JavaToolContext.actions] in place (not via `setActions`) to set
   * every control-flow signal, exercising the live [KtEventActionsToJavaView] write-through.
   */
  private class JavaControlFlowTool :
    JavaBaseTool("java_control_flow", "sets control-flow actions") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("java_control_flow").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> {
      toolContext.actions().setEscalate(true)
      toolContext.actions().setSkipSummarization(true)
      toolContext.actions().setEndOfAgent(true)
      toolContext.actions().setTransferToAgent("b")
      return Single.just(mapOf("ok" to true))
    }
  }

  /**
   * A Java tool that writes to and removes from [JavaToolContext.state], exercising the Java ->
   * Kotlin removal-sentinel translation: it keeps one key and set-then-removes another.
   */
  private class JavaStateMutatingTool : JavaBaseTool("java_state_mutator", "mutates state") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("java_state_mutator").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> {
      toolContext.state()["kept"] = "yes"
      toolContext.state()["gone"] = "temp"
      val removed = toolContext.state().remove("gone")
      return Single.just(mapOf("removed" to (removed ?: "none")))
    }
  }

  /** A Java tool that echoes its running agent's name, exercising ToolContext.agentName(). */
  private class JavaAgentNameTool : JavaBaseTool("java_agent_name", "reports the agent name") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("java_agent_name").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> = Single.just(mapOf("agent" to toolContext.agentName()))
  }

  /**
   * A Java tool that replaces its actions wholesale via `setActions(...)`, the way a Java tool that
   * builds its own `EventActions` does, rather than mutating the live ones.
   */
  private class JavaActionsReplacingTool :
    JavaBaseTool("replace_actions", "replaces its EventActions wholesale") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("replace_actions").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> {
      toolContext.setActions(
        JavaEventActions.builder()
          .stateDelta(mutableMapOf<String, Any>("replaced_state" to "from_actions"))
          .artifactDelta(mutableMapOf<String, Int>("replaced_artifact.txt" to 7))
          .build()
      )
      return Single.just(mapOf("ok" to true))
    }
  }

  /**
   * A Java plugin that writes and removes state from the agent-level callbacks. Both callbacks are
   * covered because each reconciles the removal sentinel independently.
   */
  private class AgentStateRemovingPlugin : JavaBasePlugin("agent_state_removing_plugin") {
    override fun beforeAgentCallback(
      agent: JavaBaseAgent,
      callbackContext: JavaCallbackContext,
    ): Maybe<GenaiContent> = removeIn(callbackContext, "before")

    override fun afterAgentCallback(
      agent: JavaBaseAgent,
      callbackContext: JavaCallbackContext,
    ): Maybe<GenaiContent> = removeIn(callbackContext, "after")

    private fun removeIn(context: JavaCallbackContext, phase: String): Maybe<GenaiContent> {
      context.state()["agent_kept_$phase"] = "yes"
      context.state()["agent_gone_$phase"] = "temp"
      val unused = context.state().remove("agent_gone_$phase")
      return Maybe.empty()
    }
  }

  /** A Java plugin whose afterTool callback removes a state key via the live tool context. */
  private class ToolStateRemovingPlugin : JavaBasePlugin("tool_state_removing_plugin") {
    @JvmSuppressWildcards
    override fun afterToolCallback(
      tool: JavaBaseTool,
      toolArgs: Map<String, Any>,
      toolContext: JavaToolContext,
      result: Map<String, Any>,
    ): Maybe<Map<String, Any>> {
      toolContext.state()["kept3"] = "yes"
      toolContext.state()["gone3"] = "temp"
      val removed = toolContext.state().remove("gone3")
      return Maybe.just(mapOf("removed" to (removed ?: "none")))
    }
  }

  /**
   * A Java tool driving the three `EventActions` mutators the live view inherits rather than
   * overrides. Each writes a private field on the Java base class that the overridden getters do
   * not read, so a view missing the override loses the write with no error.
   */
  private class JavaInheritedActionMutatorsTool :
    JavaBaseTool("inherited_mutators", "exercises inherited EventActions mutators") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("inherited_mutators").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> {
      toolContext.actions().stateDelta()["doomed"] = "temp"
      toolContext.actions().removeStateByKey("doomed")
      toolContext.actions().setArtifactDelta(mapOf("replaced.txt" to 9))
      toolContext
        .actions()
        .setCompaction(
          JavaEventCompaction.builder()
            .startTimestamp(1L)
            .endTimestamp(2L)
            .compactedContent(modelText("summary"))
            .build()
        )
      return Single.just(mapOf("ok" to true))
    }
  }

  /** A Java plugin that records the run config it is handed. */
  private class RunConfigCapturingJavaPlugin : JavaBasePlugin("run_config_plugin") {
    var seen: JavaRunConfig? = null

    override fun beforeRunCallback(invocationContext: JavaInvocationContext): Maybe<GenaiContent> {
      seen = invocationContext.runConfig()
      return Maybe.empty()
    }
  }

  /** A Java plugin that counts how many invocations the runner started. */
  private class CountingJavaPlugin : JavaBasePlugin("counting_plugin") {
    var beforeRunCount = 0

    override fun beforeRunCallback(invocationContext: JavaInvocationContext): Maybe<GenaiContent> {
      beforeRunCount++
      return Maybe.empty()
    }
  }

  /** A Java plugin that tries to re-scope the branch of the invocation it is handed. */
  private class BranchSettingJavaPlugin : JavaBasePlugin("branch_setting_plugin") {
    var error: Throwable? = null

    override fun beforeRunCallback(invocationContext: JavaInvocationContext): Maybe<GenaiContent> {
      try {
        invocationContext.branch("custom-branch")
      } catch (e: UnsupportedOperationException) {
        error = e
      }
      return Maybe.empty()
    }
  }

  /** A Java plugin that records every error its onRunErrorCallback is notified of. */
  private class OnRunErrorJavaPlugin : JavaBasePlugin("on_run_error_plugin") {
    val errors = CopyOnWriteArrayList<Throwable>()

    override fun onRunErrorCallback(
      invocationContext: JavaInvocationContext,
      error: Throwable,
    ): Completable = Completable.fromAction { errors.add(error) }
  }

  /** A native Kotlin agent that always fails, to drive the run-error path. */
  private class FailingKtAgent : KtBaseAgent(name = "failing") {
    override fun runAsyncImpl(context: KtInvocationContext): Flow<KtEvent> = flow {
      throw RuntimeException("boom")
    }
  }

  /** A workflow node that emits [output] as its output and counts its runs. */
  private class EmittingKtNode(override val name: String, private val output: Any) : KtNode {
    var runs = 0
      private set

    override fun runNode(context: KtContext, nodeInput: Any?): Flow<Any?> = flow {
      runs++
      emit(output)
    }
  }

  /** A workflow node that asks the user for input, which pauses the workflow. */
  private class AskingKtNode(override val name: String, private val interruptId: String) : KtNode {
    override fun runNode(context: KtContext, nodeInput: Any?): Flow<Any?> = flow {
      emit(KtRequestInput(interruptId = interruptId, message = "Approve?"))
    }
  }

  /** A workflow node that selects [route] and emits no output. */
  private class RoutingKtNode(override val name: String, private val route: KtRoute) : KtNode {
    override fun runNode(context: KtContext, nodeInput: Any?): Flow<Any?> = flow {
      context.routes = listOf(route)
    }
  }

  /**
   * A Java tool that selects the route "yes", either in place or by replacing its actions
   * wholesale.
   */
  private class JavaRoutingTool(private val replaceActions: Boolean) :
    JavaBaseTool("java_route", "selects a workflow route") {
    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name("java_route").build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> {
      val route = listOf<JavaRoute>(JavaRoute.Tag("yes"))
      if (replaceActions) {
        toolContext.setActions(JavaEventActions.builder().route(route).build())
      } else {
        toolContext.actions().setRoute(route)
      }
      return Single.just(mapOf("ok" to true))
    }
  }

  /** A Java plugin whose afterTool callback selects the route "yes". */
  private class RoutingJavaPlugin : JavaBasePlugin("routing_plugin") {
    @JvmSuppressWildcards
    override fun afterToolCallback(
      tool: JavaBaseTool,
      toolArgs: Map<String, Any>,
      toolContext: JavaToolContext,
      result: Map<String, Any>,
    ): Maybe<Map<String, Any>> {
      toolContext.actions().setRoute(listOf(JavaRoute.Tag("yes")))
      return Maybe.empty()
    }
  }

  /** A native Kotlin agent emitting grounding metadata that has no image search queries. */
  private class GroundedKtAgent : KtBaseAgent(name = "grounded") {
    override fun runAsyncImpl(context: KtInvocationContext): Flow<KtEvent> = flow {
      emit(
        KtEvent(
          invocationId = context.invocationId,
          author = name,
          groundingMetadata = KtGroundingMetadata(webSearchQueries = listOf("q")),
        )
      )
    }
  }

  /** A Java plugin that requests an auth config the engine cannot represent, from before-agent. */
  private class AuthConfigRequestingJavaPlugin : JavaBasePlugin("auth_config_plugin") {
    override fun beforeAgentCallback(
      agent: JavaBaseAgent,
      callbackContext: JavaCallbackContext,
    ): Maybe<GenaiContent> {
      callbackContext
        .eventActions()
        .setRequestedAuthConfigs(mapOf("tool" to mapOf("scheme" to "x")))
      return Maybe.empty()
    }
  }

  /**
   * A Java plugin that inspects the engine agent it is handed: it records the sub-agent names (the
   * wrapped tree must be visible) and tries to run it (which must fail, since the view is
   * inspection-only). It captures the error and lets the run go on.
   */
  private class AgentInspectingJavaPlugin : JavaBasePlugin("agent_inspecting_plugin") {
    var runError: Throwable? = null
    var subAgentNames: List<String> = emptyList()

    override fun beforeRunCallback(invocationContext: JavaInvocationContext): Maybe<GenaiContent> {
      val agent = invocationContext.agent()
      subAgentNames = agent.subAgents().map { it.name() }
      return agent
        .runAsync(invocationContext)
        .count()
        .flatMapMaybe { Maybe.empty<GenaiContent>() }
        .onErrorComplete { e ->
          runError = e
          true
        }
    }
  }

  /**
   * A Java plugin that saves an artifact from its model callback, exercising the artifact service
   * wired into the callback context.
   */
  private class ArtifactSavingJavaPlugin : JavaBasePlugin("artifact_saving_plugin") {
    var saved = false
    var saveError: Throwable? = null

    override fun beforeModelCallback(
      callbackContext: JavaCallbackContext,
      llmRequestBuilder: JavaLlmRequest.Builder,
    ): Maybe<JavaLlmResponse> =
      callbackContext
        .saveArtifact("note.txt", GenaiPart.fromText("hi"))
        .doOnComplete { saved = true }
        .toMaybe<JavaLlmResponse>()
        .onErrorComplete { e ->
          saveError = e
          true
        }
  }

  /** A native Kotlin tool (not an adapted Java tool), used to prove plugin tool callbacks fire. */
  private class NativeKtEchoTool : KtBaseTool("native_kt_echo", "native kotlin echo") {
    override fun declaration(): com.google.adk.kt.types.FunctionDeclaration? = null

    override suspend fun run(context: KtToolContext, args: Map<String, Any?>): Any =
      mapOf("echoed" to (args["text"] ?: ""))
  }

  /** A native Kotlin tool whose body always fails - used to drive the onToolError path. */
  private class NativeKtThrowingTool :
    KtBaseTool("native_kt_throwing", "native kotlin failing tool") {
    override fun declaration(): com.google.adk.kt.types.FunctionDeclaration? = null

    override suspend fun run(context: KtToolContext, args: Map<String, Any?>): Any =
      throw IllegalStateException("native tool boom")
  }

  /**
   * A Java plugin that records the tools its beforeTool callback is handed and denies each one -
   * used to prove the callback fires, with the real tool name, even for a native Kotlin tool.
   */
  private class ToolDenyingJavaPlugin : JavaBasePlugin("tool_denying_plugin") {
    val seenToolNames = CopyOnWriteArrayList<String>()

    @JvmSuppressWildcards
    override fun beforeToolCallback(
      tool: JavaBaseTool,
      toolArgs: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Maybe<Map<String, Any>> {
      seenToolNames.add(tool.name())
      return Maybe.just(mapOf("error" to "denied by policy: ${tool.name()}"))
    }
  }

  /** A Java plugin whose beforeTool tries to *run* the tool it is handed, capturing any error. */
  private class ToolRunningJavaPlugin : JavaBasePlugin("tool_running_plugin") {
    var runError: Throwable? = null

    @JvmSuppressWildcards
    override fun beforeToolCallback(
      tool: JavaBaseTool,
      toolArgs: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Maybe<Map<String, Any>> {
      try {
        val unused = tool.runAsync(toolArgs, toolContext).blockingGet()
      } catch (e: Throwable) {
        runError = e
      }
      return Maybe.empty()
    }
  }

  /**
   * A Java plugin whose afterTool callback records the tools it is handed and replaces each
   * result - used to prove the callback fires, with the real tool name, even for a native Kotlin
   * tool.
   */
  private class ToolResultOverridingJavaPlugin : JavaBasePlugin("tool_result_overriding_plugin") {
    val seenToolNames = CopyOnWriteArrayList<String>()

    @JvmSuppressWildcards
    override fun afterToolCallback(
      tool: JavaBaseTool,
      toolArgs: Map<String, Any>,
      toolContext: JavaToolContext,
      result: Map<String, Any>,
    ): Maybe<Map<String, Any>> {
      seenToolNames.add(tool.name())
      return Maybe.just(mapOf("overridden" to tool.name()))
    }
  }

  /**
   * A Java plugin whose onToolError callback records the tool and error it is handed and returns a
   * fallback - used to prove the callback fires for a native Kotlin tool and can swallow its error.
   */
  private class ToolErrorSwallowingJavaPlugin : JavaBasePlugin("tool_error_swallowing_plugin") {
    val seenToolNames = CopyOnWriteArrayList<String>()
    var seenError: Throwable? = null

    @JvmSuppressWildcards
    override fun onToolErrorCallback(
      tool: JavaBaseTool,
      toolArgs: Map<String, Any>,
      toolContext: JavaToolContext,
      error: Throwable,
    ): Maybe<Map<String, Any>> {
      seenToolNames.add(tool.name())
      seenError = error
      return Maybe.just(mapOf("recovered" to "from ${tool.name()}"))
    }
  }

  /** A Java model that replays a fixed sequence of responses, one per LLM step. */
  private class SequentialJavaModel(private val turns: List<GenaiContent>) :
    JavaBaseLlm("java-model") {
    private var step = 0

    /** Every request the Kotlin engine converted for this model, for codec assertions. */
    val requests = CopyOnWriteArrayList<JavaLlmRequest>()

    override fun generateContent(
      llmRequest: JavaLlmRequest,
      stream: Boolean,
    ): Flowable<JavaLlmResponse> {
      requests.add(llmRequest)
      val content = turns[step.coerceAtMost(turns.size - 1)]
      step++
      // Attach finish reason + usage metadata so LlmResponseCodec / UsageMetadataCodec are covered.
      return Flowable.just(
        JavaLlmResponse.builder()
          .content(content)
          .finishReason(GenaiFinishReason("STOP"))
          .usageMetadata(
            GenaiUsageMetadata.builder()
              .promptTokenCount(3)
              .candidatesTokenCount(5)
              .totalTokenCount(8)
              .thoughtsTokenCount(2)
              .toolUsePromptTokenCount(1)
              .cachedContentTokenCount(4)
              .toolUsePromptTokensDetails(
                listOf(
                  GenaiModalityTokenCount.builder()
                    .modality(GenaiMediaModality.Known.TEXT)
                    .tokenCount(1)
                    .build()
                )
              )
              .trafficType(GenaiTrafficType.Known.ON_DEMAND)
              .promptTokensDetails(
                listOf(
                  GenaiModalityTokenCount.builder()
                    .modality(GenaiMediaModality("TEXT"))
                    .tokenCount(3)
                    .build()
                )
              )
              .build()
          )
          .customMetadata(
            listOf(
              GenaiCustomMetadata.builder().key("tag").stringValue("v1").build(),
              GenaiCustomMetadata.builder().key("score").numericValue(0.5f).build(),
            )
          )
          .build()
      )
    }

    override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
      throw UnsupportedOperationException()
  }

  /** A Kotlin model that records each request and answers "done". */
  private class RecordingKtModel : KtModel {
    override val name = "recording-model"

    val requests = CopyOnWriteArrayList<KtLlmRequest>()

    override fun generateContent(request: KtLlmRequest, stream: Boolean): Flow<KtLlmResponse> =
      flow {
        requests += request
        emit(KtLlmResponse(content = KtContent.fromText("model", "done")))
      }
  }

  /** A Kotlin runner that records whether [close] was called, delegating everything else. */
  private class ClosingSpyKtRunner(private val delegate: KtRunner) : KtRunner by delegate {
    var closed = false

    override fun close() {
      closed = true
      delegate.close()
    }
  }

  /** A Kotlin runner that records each runAsync call once its stream is collected. */
  private class RecordingKtRunner(private val delegate: KtRunner) : KtRunner by delegate {
    data class RunAsyncCall(
      val userId: String,
      val sessionId: String,
      val invocationId: String?,
      val newMessage: KtContent?,
    )

    val runAsyncCalls = mutableListOf<RunAsyncCall>()

    override fun runAsync(
      userId: String,
      sessionId: String,
      invocationId: String?,
      newMessage: KtContent?,
      stateDelta: Map<String, Any>?,
      runConfig: KtRunConfig?,
    ): Flow<KtEvent> = flow {
      runAsyncCalls.add(RunAsyncCall(userId, sessionId, invocationId, newMessage))
    }
  }

  @Test
  fun javaAdkToKt_convertsEntireCollections() {
    // Tools: order preserved, each Java tool wrapped as a Kotlin tool.
    val ktTools = JavaAdkToKt.asKtTools(listOf(JavaEchoTool(), JavaConfirmTool()))
    assertEquals(listOf("java_echo", "java_confirm"), ktTools.map { it.name })

    // Toolsets and plugins: size preserved.
    assertEquals(1, JavaAdkToKt.asKtToolsets(listOf(JavaEchoToolset())).size)
    assertEquals(1, JavaAdkToKt.asKtPlugins(listOf(CountingJavaPlugin())).size)

    // Empty collections convert to empty.
    assertTrue(JavaAdkToKt.asKtTools(emptyList()).isEmpty())
  }

  @Test
  fun javaAdkToKt_customDispatcher_runsAdaptedComponentsOnIt() = runBlocking {
    // A custom dispatcher passed to the forward entry points must actually carry the adapted Java
    // component's (possibly blocking) calls, rather than the default Dispatchers.IO.
    val dispatcher =
      Executors.newSingleThreadExecutor { r -> Thread(r, "tokt-custom-dispatcher") }
        .asCoroutineDispatcher()
    try {
      val modelThread = AtomicReference<String>()
      val toolThread = AtomicReference<String>()
      val model =
        object : JavaBaseLlm("java-model") {
          private var step = 0

          override fun generateContent(
            llmRequest: JavaLlmRequest,
            stream: Boolean,
          ): Flowable<JavaLlmResponse> {
            modelThread.set(Thread.currentThread().name)
            val content =
              if (step++ == 0) modelFunctionCall("java_echo", mapOf("text" to "hi"))
              else modelText("done")
            return Flowable.just(JavaLlmResponse.builder().content(content).build())
          }

          override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
            throw UnsupportedOperationException()
        }
      val tool =
        object : JavaBaseTool("java_echo", "echoes") {
          override fun declaration(): Optional<GenaiFunctionDeclaration> =
            Optional.of(GenaiFunctionDeclaration.builder().name("java_echo").build())

          @JvmSuppressWildcards
          override fun runAsync(
            args: Map<String, Any>,
            toolContext: JavaToolContext,
          ): Single<Map<String, Any>> {
            toolThread.set(Thread.currentThread().name)
            return Single.just(mapOf("echoed" to (args["text"] ?: "")))
          }
        }
      val agent =
        KtLlmAgent(
          name = "a",
          model = JavaAdkToKt.asKtModel(model, dispatcher),
          tools = listOf(JavaAdkToKt.asKtTool(tool, dispatcher)),
        )
      val runner = KtInMemoryRunner(agent, appName = "app")

      runner.turn()

      // Coroutines may append " @coroutine#N" to the thread name, so match the pool thread's
      // prefix.
      assertTrue(
        modelThread.get().orEmpty().startsWith("tokt-custom-dispatcher"),
        "the adapted Java model should run on the supplied dispatcher, not Dispatchers.IO; ran on " +
          modelThread.get(),
      )
      assertTrue(
        toolThread.get().orEmpty().startsWith("tokt-custom-dispatcher"),
        "the adapted Java tool should run on the supplied dispatcher, not Dispatchers.IO; ran on " +
          toolThread.get(),
      )
    } finally {
      dispatcher.close()
    }
  }

  @Test
  fun asJavaRunner_customDispatcher_runsReverseServiceAdaptersOnIt() {
    // The reverse direction (asJavaRunner) bridges Java RxJava calls back onto the Kotlin engine; a
    // reverse service adapter must run on the supplied dispatcher, not the default Dispatchers.IO.
    val dispatcher =
      Executors.newSingleThreadExecutor { r -> Thread(r, "tokt-reverse-dispatcher") }
        .asCoroutineDispatcher()
    try {
      val sessionThread = AtomicReference<String>()
      // A native Kotlin session service that records the thread its getSession runs on.
      val recording =
        object : KtSessionService by KtInMemorySessionService() {
          override suspend fun getSession(
            key: KtSessionKey,
            config: KtGetSessionConfig?,
          ): KtSession? {
            sessionThread.set(Thread.currentThread().name)
            return null
          }
        }
      val ktRunner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent =
                KtLlmAgent(
                  name = "a",
                  model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList())),
                ),
            ),
          sessionService = recording,
        )
      val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner, dispatcher)

      // Route through the Java-facing reverse session-service adapter (KtSessionServiceToJava
      // .getSession = rxMaybe(dispatcher) { service.getSession(...) }).
      val unused =
        javaRunner.sessionService().getSession("app", "u", "s", Optional.empty()).blockingGet()

      assertTrue(
        sessionThread.get().orEmpty().startsWith("tokt-reverse-dispatcher"),
        "the reverse session-service adapter should run on the supplied dispatcher; ran on " +
          sessionThread.get(),
      )
    } finally {
      dispatcher.close()
    }
  }

  @Test
  fun ktRunner_stateDeltaWrittenToAnAdaptedJavaSessionService_mapsOnlyTheRemovalSentinel() =
    runBlocking {
      // Kotlin event -> Java conversion must translate the Kotlin removal sentinel to the Java one
      // and leave every other value alone. Asserting both halves: translating unconditionally
      // would turn an ordinary value into a deletion.
      val javaSessions = JavaInMemorySessionService()
      val agent =
        KtLlmAgent(
          name = "a",
          model =
            JavaAdkToKt.asKtModel(
              SequentialJavaModel(
                listOf(modelFunctionCall("java_echo", mapOf("text" to "hi")), modelText("done"))
              )
            ),
          tools = listOf(JavaAdkToKt.asKtTool(JavaEchoTool())),
        )
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent = agent,
              plugins = listOf(JavaAdkToKt.asKtPlugin(ToolStateRemovingPlugin())),
            ),
          sessionService = JavaAdkToKt.asKtSessionService(javaSessions),
        )

      runner.turn()

      val stored =
        javaSessions.getSession("app", "u", "s", Optional.empty()).blockingGet()
          ?: fail("the adapted Java service should hold the session")
      val deltas = stored.events().map { it.actions().stateDelta() }
      assertEquals(
        "yes",
        deltas.firstNotNullOfOrNull { it["kept3"] },
        "an ordinary value must cross unchanged, not become a deletion",
      )
      assertSame(
        JavaState.REMOVED,
        deltas.firstNotNullOfOrNull { it["gone3"] },
        "the Kotlin removal sentinel must be translated to the Java one",
      )
    }

  @Test
  fun ktRunner_rewindThroughAnAdaptedJavaSessionService_dropsTheRewoundTurnFromTheNextPrompt() =
    runBlocking {
      // Without the marker surviving the Java store, the engine keeps sending the rewound turn.
      val javaSessions = JavaInMemorySessionService()
      val model = SequentialJavaModel(listOf(modelText("ok")))
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model)),
            ),
          sessionService = JavaAdkToKt.asKtSessionService(javaSessions),
        )
      runner.turn("keep me")
      val rewound = assertNotNull(runner.turn("forget me").first().invocationId)

      runner.rewindAsync(userId = "u", sessionId = "s", rewindBeforeInvocationId = rewound)
      runner.turn("after the rewind")

      val stored =
        javaSessions.getSession("app", "u", "s", Optional.empty()).blockingGet()
          ?: fail("the adapted Java service should hold the session")
      assertTrue(
        stored.events().any { it.actions().rewindBeforeInvocationId().getOrNull() == rewound },
        "the stored rewind event should keep its marker",
      )
      val lastPrompt =
        model.requests.last().contents().flatMap { content ->
          content.parts().getOrNull().orEmpty().mapNotNull { it.text().getOrNull() }
        }
      assertContains(lastPrompt, "keep me", "the turn before the rewind should stay in the prompt")
      assertFalse("forget me" in lastPrompt, "the rewound turn must not reach the model")
    }

  @Test
  fun ktRunner_workflowThroughAnAdaptedJavaSessionService_reloadsNodeInfoOutputAndRoute() =
    runBlocking {
      // A resumed workflow reads these fields back, so the Java store must keep each one.
      val sessions = JavaAdkToKt.asKtSessionService(JavaInMemorySessionService())
      val draft = EmittingKtNode("draft", mapOf("text" to "hello", "tags" to listOf("a", "b")))
      val router = RoutingKtNode("router", KtRoute.Tag("yes"))
      val done = EmittingKtNode("done", KtContent.fromText("model", "finished"))
      val workflow =
        KtWorkflow(
          name = "wf",
          edges =
            listOf(
              KtEdge(KtStart, draft),
              KtEdge(draft, router),
              KtEdge(router, done, listOf(KtRoute.Tag("yes"))),
            ),
        )
      val runner =
        KtInMemoryRunner(
          app = KtApp(appName = "app", rootNode = workflow),
          sessionService = sessions,
        )

      val emitted = runner.turn().filter { it.nodeInfo != null }

      assertTrue(emitted.any { it.output is Map<*, *> }, "a node should emit a value output")
      assertTrue(emitted.any { it.output is KtContent }, "a node should emit a message output")
      assertTrue(emitted.any { it.actions.route != null }, "a node should select a route")
      val reloaded =
        sessions.getSession(KtSessionKey("app", "u", "s"))?.events?.associateBy { it.id }
          ?: fail("the adapted Java service should hold the session")
      fun KtEvent.workflowFields() = Triple(nodeInfo, output, actions.route)
      assertEquals(
        emitted.map { it.workflowFields() },
        emitted.map { reloaded[it.id]?.workflowFields() },
        "each node event should reload with its node info, output and route",
      )
    }

  @Test
  fun ktRunner_workflowResumedThroughAnAdaptedJavaSessionService_replaysFinishedNodes() =
    runBlocking {
      // The answering turn reloads the session from the Java store, so prep must replay from it.
      val prep = EmittingKtNode("prep", "prepared")
      val ask = AskingKtNode("ask", "ask_1")
      val done = EmittingKtNode("done", "finished")
      val workflow =
        KtWorkflow(
          name = "wf",
          edges = listOf(KtEdge(KtStart, prep), KtEdge(prep, ask), KtEdge(ask, done)),
        )
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootNode = workflow,
              resumabilityConfig = KtResumabilityConfig(isResumable = true),
            ),
          sessionService = JavaAdkToKt.asKtSessionService(JavaInMemorySessionService()),
        )
      runner.turn()

      val answer =
        KtFunctionResponse(
          name = KtRequestInput.FUNCTION_CALL_NAME,
          id = "ask_1",
          response = mapOf("approved" to true),
        )
      runner
        .runAsync(
          userId = "u",
          sessionId = "s",
          newMessage = KtContent(role = "user", parts = listOf(KtPart(functionResponse = answer))),
        )
        .toList()

      assertEquals(1, prep.runs, "prep finished before the pause, so it should replay")
      assertEquals(1, done.runs, "the answer should let the workflow continue past the pause")
    }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun asJavaRunner_workflowOutputs_reachJavaCodeAsJavaTypes() {
    // Java callers and Java session services read these events, so outputs must use Java types.
    val sessions = JavaInMemorySessionService()
    val message = EmittingKtNode("message", KtContent.fromText("model", "drafted"))
    val json = EmittingKtNode("json", anyToJsonElement(mapOf("k" to 1)))
    val workflow =
      KtWorkflow(name = "wf", edges = listOf(KtEdge(KtStart, message), KtEdge(message, json)))
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(
          app = KtApp(appName = "app", rootNode = workflow),
          sessionService = JavaAdkToKt.asKtSessionService(sessions),
        )
      )

    val streamed =
      javaRunner
        .runAsync(
          "u",
          "s",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("go")).build(),
          JavaRunConfig.builder().autoCreateSession(true).build(),
        )
        .toList()
        .blockingGet()
    val stored =
      sessions.getSession("app", "u", "s", Optional.empty()).blockingGet()?.events().orEmpty()

    for ((source, events) in mapOf("runAsync" to streamed, "the session service" to stored)) {
      val outputs = events.mapNotNull { it.output().getOrNull() }
      assertEquals(
        "drafted",
        outputs.filterIsInstance<GenaiContent>().firstOrNull()?.text(),
        "$source should hold the message output as a genai Content",
      )
      assertContains(outputs, mapOf("k" to 1L), "$source should hold the JSON output as a map")
    }
  }

  @Test
  fun ktRunner_routeSetByAJavaToolOrPlugin_routesTheWorkflow() = runBlocking {
    // The engine routes on the agent node's own events, so the Java write must reach Kotlin.
    assertEquals(
      listOf("yes"),
      routedNodesAfter(JavaAdkToKt.asKtTool(JavaRoutingTool(replaceActions = false))),
      "a Java tool setting its route in place should route the workflow",
    )
    assertEquals(
      listOf("yes"),
      routedNodesAfter(JavaAdkToKt.asKtTool(JavaRoutingTool(replaceActions = true))),
      "a Java tool replacing its actions should route the workflow",
    )
    assertEquals(
      listOf("yes"),
      routedNodesAfter(NativeKtEchoTool(), RoutingJavaPlugin()),
      "a Java plugin setting the route after a tool call should route the workflow",
    )
  }

  /**
   * Runs a workflow whose agent node calls [tool] once, with [plugin] installed, and returns which
   * of the nodes behind the routes "yes" and "no" ran.
   */
  private suspend fun routedNodesAfter(
    tool: KtBaseTool,
    plugin: JavaBasePlugin? = null,
  ): List<String> {
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(listOf(modelFunctionCall(tool.name, emptyMap()), modelText("done")))
          ),
        tools = listOf(tool),
      )
    val yes = EmittingKtNode("yes", "took yes")
    val no = EmittingKtNode("no", "took no")
    val workflow =
      KtWorkflow(
        name = "wf",
        edges =
          listOf(
            KtEdge(KtStart, agent),
            KtEdge(agent, yes, listOf(KtRoute.Tag("yes"))),
            KtEdge(agent, no, listOf(KtRoute.Tag("no"))),
          ),
      )
    KtInMemoryRunner(
        KtApp(
          appName = "app",
          rootNode = workflow,
          plugins = listOfNotNull(plugin?.let { JavaAdkToKt.asKtPlugin(it) }),
        )
      )
      .turn()
    return listOf(yes, no).filter { it.runs > 0 }.map { it.name }
  }

  @Test
  fun ktRunner_pluginBeforeToolCallback_firesForNativeKotlinTool_andCanDenyIt() = runBlocking {
    // A native Kotlin tool has no Java form, yet a Java plugin's beforeToolCallback must still
    // reach
    // it (via an inspection-only Java view) so it can read the tool by name and short-circuit the
    // call - the mechanism tool-call policy enforcement relies on.
    val plugin = ToolDenyingJavaPlugin()
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("native_kt_echo", mapOf("text" to "hi")), modelText("done"))
            )
          ),
        tools = listOf(NativeKtEchoTool()),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    val events = runner.turn()

    // The callback fired for the native Kotlin tool, seeing its real name.
    assertEquals(listOf("native_kt_echo"), plugin.seenToolNames.toList())

    // The denial short-circuited execution: the function response is the injected error, not the
    // tool's own "echoed" output.
    val functionResponse =
      events.flatMap { it.functionResponses() }.singleOrNull()
        ?: fail("expected exactly one function response")
    assertEquals("denied by policy: native_kt_echo", functionResponse.response["error"])
    assertTrue(
      !functionResponse.response.containsKey("echoed"),
      "the tool body must not have run after a beforeTool denial",
    )
  }

  @Test
  fun ktRunner_pluginAfterToolCallback_firesForNativeKotlinTool_andCanOverrideResult() =
    runBlocking {
      // afterToolCallback is wired through the same inspection-only Java view as beforeTool, so it
      // must reach a native Kotlin tool too and be able to replace its result.
      val plugin = ToolResultOverridingJavaPlugin()
      val agent =
        KtLlmAgent(
          name = "a",
          model =
            JavaAdkToKt.asKtModel(
              SequentialJavaModel(
                listOf(
                  modelFunctionCall("native_kt_echo", mapOf("text" to "hi")),
                  modelText("done"),
                )
              )
            ),
          tools = listOf(NativeKtEchoTool()),
        )
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent = agent,
              plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
            )
        )

      val events = runner.turn()

      // The callback fired for the native Kotlin tool, seeing its real name.
      assertEquals(listOf("native_kt_echo"), plugin.seenToolNames.toList())

      // The override replaced the tool's own "echoed" output.
      val functionResponse =
        events.flatMap { it.functionResponses() }.singleOrNull()
          ?: fail("expected exactly one function response")
      assertEquals("native_kt_echo", functionResponse.response["overridden"])
      assertTrue(
        !functionResponse.response.containsKey("echoed"),
        "the afterTool override must replace the tool's own result",
      )
    }

  @Test
  fun ktRunner_pluginOnToolErrorCallback_firesForNativeKotlinTool_andCanSwallowTheError() =
    runBlocking {
      // onToolErrorCallback is wired through the same inspection-only Java view, so a Java plugin
      // can
      // observe and recover from a native Kotlin tool's failure, returning a fallback in its place.
      val plugin = ToolErrorSwallowingJavaPlugin()
      val agent =
        KtLlmAgent(
          name = "a",
          model =
            JavaAdkToKt.asKtModel(
              SequentialJavaModel(
                listOf(
                  modelFunctionCall("native_kt_throwing", mapOf("text" to "hi")),
                  modelText("done"),
                )
              )
            ),
          tools = listOf(NativeKtThrowingTool()),
        )
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent = agent,
              plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
            )
        )

      val events = runner.turn()

      // The callback fired for the native Kotlin tool, seeing its real name and the exact error the
      // tool body threw (delivered unwrapped, so this is the tool's failure, not a framework one).
      assertEquals(listOf("native_kt_throwing"), plugin.seenToolNames.toList())
      val seenError = plugin.seenError
      assertTrue(
        seenError is IllegalStateException,
        "onToolError should receive the tool's thrown error, got $seenError",
      )
      assertEquals("native tool boom", seenError?.message)

      // The fallback swallowed the error: the run produced the recovery result rather than failing.
      val functionResponse =
        events.flatMap { it.functionResponses() }.singleOrNull()
          ?: fail("expected exactly one function response")
      assertEquals("from native_kt_throwing", functionResponse.response["recovered"])
    }

  @Test
  fun ktRunner_inspectionOnlyToolView_failsLoudIfAPluginRunsANativeKotlinTool() = runBlocking {
    // The native Kotlin tool is handed to the plugin as an inspection-only Java view; running it
    // must fail loud (the Kotlin runner is the sole driver of tool execution), mirroring the
    // agent inspection-only view.
    val plugin = ToolRunningJavaPlugin()
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("native_kt_echo", mapOf("text" to "hi")), modelText("done"))
            )
          ),
        tools = listOf(NativeKtEchoTool()),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    runner.turn()

    val runError = plugin.runError
    assertTrue(
      runError is UnsupportedOperationException,
      "running the inspection-only tool view should fail with UnsupportedOperationException, got " +
        "$runError",
    )
    // BaseTool.runAsync's default also throws UnsupportedOperationException, so assert the message.
    assertTrue(
      runError?.message?.contains("inspection-only") == true,
      "the failure should be KtToolToJava's descriptive error mentioning \"inspection-only\", got " +
        "${runError?.message}",
    )
  }

  @Test
  fun ktRunner_modelPartWithExecutableCode_isCarried() = runBlocking {
    // executableCode now has a Kotlin counterpart, so a part carrying it crosses the Java -> Kotlin
    // interop instead of being dropped: the event keeps both the executable-code part and the text.
    val model =
      object : JavaBaseLlm("java-model") {
        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> =
          Flowable.just(
            JavaLlmResponse.builder()
              .content(
                GenaiContent.builder()
                  .role("model")
                  .parts(
                    listOf(
                      GenaiPart.builder()
                        .executableCode(GenaiExecutableCode.builder().code("print(1)").build())
                        .build(),
                      GenaiPart.builder().text("done").build(),
                    )
                  )
                  .build()
              )
              .build()
          )

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }
    val agent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model))
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    val parts = events.firstNotNullOfOrNull { it.content?.parts?.takeIf { p -> p.isNotEmpty() } }
    assertEquals(
      "print(1)",
      parts?.getOrNull(0)?.executableCode?.code,
      "the executableCode part should be carried across the interop",
    )
    assertEquals(
      listOf(null, "done"),
      parts?.map { it.text },
      "the executableCode part (no text) and the text part should both survive",
    )
  }

  @Test
  fun ktRunner_modelPartWithCodeExecutionResult_isCarried() = runBlocking {
    // codeExecutionResult now has a Kotlin counterpart, so a part carrying it crosses the
    // Java -> Kotlin interop instead of being dropped.
    val model =
      object : JavaBaseLlm("java-model") {
        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> =
          Flowable.just(
            JavaLlmResponse.builder()
              .content(
                GenaiContent.builder()
                  .role("model")
                  .parts(
                    listOf(
                      GenaiPart.builder()
                        .codeExecutionResult(GenaiCodeExecutionResult.builder().output("4").build())
                        .build(),
                      GenaiPart.builder().text("the answer is 4").build(),
                    )
                  )
                  .build()
              )
              .build()
          )

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }
    val agent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model))
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    val parts = events.firstNotNullOfOrNull { it.content?.parts?.takeIf { p -> p.isNotEmpty() } }
    assertEquals(
      "4",
      parts?.getOrNull(0)?.codeExecutionResult?.output,
      "the codeExecutionResult part should be carried across the interop",
    )
  }

  @Test
  fun ktRunner_configWithNewFields_reachesJavaModel() = runBlocking {
    // GenerateContentConfigCodec.toJava: the Kotlin agent config's newly-mapped fields (seed,
    // responseModalities, function-calling mode, safety block method) reach the Java model.
    val model = SequentialJavaModel(listOf(modelText("done")))
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        generateContentConfig =
          KtConfig(
            seed = 42,
            responseModalities = listOf("TEXT"),
            toolConfig =
              KtToolConfig(
                functionCallingConfig =
                  KtFunctionCallingConfig(mode = KtFunctionCallingConfigMode.ANY)
              ),
            safetySettings =
              listOf(
                KtSafetySetting(
                  category = KtHarmCategory.HARM_CATEGORY_HATE_SPEECH,
                  threshold = KtHarmBlockThreshold.BLOCK_ONLY_HIGH,
                  method = KtHarmBlockMethod.SEVERITY,
                )
              ),
          ),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    runner.turn()

    val cfg =
      assertNotNull(
        model.requests.first().config().getOrNull(),
        "the agent config should reach the Java model",
      )
    assertEquals(42, cfg.seed().getOrNull(), "seed")
    assertEquals(listOf("TEXT"), cfg.responseModalities().getOrNull(), "responseModalities")
    assertEquals(
      "ANY",
      cfg
        .toolConfig()
        .getOrNull()
        ?.functionCallingConfig()
        ?.getOrNull()
        ?.mode()
        ?.getOrNull()
        ?.toString(),
      "functionCallingConfig.mode",
    )
    assertEquals(
      "SEVERITY",
      cfg.safetySettings().getOrNull()?.firstOrNull()?.method()?.getOrNull()?.toString(),
      "safetySetting.method",
    )
  }

  @Test
  fun asJavaRunner_runsAKotlinRunner_throughTheJavaRunnerApi() {
    // A Kotlin-engine runner, wrapped and then driven exactly like an ADK Java Runner.
    val ktRunner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(
            name = "a",
            model =
              JavaAdkToKt.asKtModel(
                SequentialJavaModel(listOf(modelText("done from the kotlin engine")))
              ),
          ),
        appName = "app",
      )
    val javaRunner: JavaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    val events: List<JavaEvent> =
      javaRunner
        .runAsync(
          "u",
          "s",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
          JavaRunConfig.builder().autoCreateSession(true).build(),
        )
        .toList()
        .blockingGet()

    // Events come back Java-shaped (genai Content), converted from the Kotlin engine's output.
    assertEquals(
      "done from the kotlin engine",
      events.firstNotNullOfOrNull {
        it.content().getOrNull()?.parts()?.getOrNull()?.firstOrNull()?.text()?.getOrNull()
      },
      "the Java-facing runAsync should stream the Kotlin engine's events",
    )
    assertEquals("app", javaRunner.appName(), "appName should report the Kotlin runner's")

    // The run persisted through the Kotlin runner's own session service, readable via the
    // Java-facing accessor (the reverse session-service adapter).
    val session =
      javaRunner.sessionService().getSession("app", "u", "s", Optional.empty()).blockingGet()
    assertTrue(
      session != null && session.events().isNotEmpty(),
      "the run should be persisted and visible through the Java sessionService()",
    )
  }

  @Test
  fun asJavaRunner_resumeOverload_resumesThePausedInvocation() {
    // A resumable app pauses on a confirmation; the resume overload continues that invocation.
    val ktRunner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent =
              KtLlmAgent(
                name = "a",
                model =
                  JavaAdkToKt.asKtModel(
                    SequentialJavaModel(
                      listOf(
                        modelFunctionCall("java_confirm", emptyMap()),
                        modelText("confirmed done"),
                      )
                    )
                  ),
                tools = listOf(JavaAdkToKt.asKtTool(JavaConfirmTool())),
              ),
            resumabilityConfig = KtResumabilityConfig(isResumable = true),
          )
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)
    val autoCreate = JavaRunConfig.builder().autoCreateSession(true).build()

    val turn1 =
      javaRunner
        .runAsync(
          "u",
          "s",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("go")).build(),
          autoCreate,
        )
        .toList()
        .blockingGet()
    val (pausedEvent, confirmationCall) =
      turn1
        .flatMap { event -> event.functionCalls().map { event to it } }
        .first { (_, call) -> call.name().getOrNull() == "adk_request_confirmation" }
    val pausedInvocationId = pausedEvent.invocationId()
    val approval =
      GenaiContent.builder()
        .role("user")
        .parts(
          GenaiPart.builder()
            .functionResponse(
              GenaiFunctionResponse.builder()
                .name("adk_request_confirmation")
                .id(confirmationCall.id().get())
                .response(mapOf("confirmed" to true))
                .build()
            )
            .build()
        )
        .build()

    // The engine infers the paused invocation from the approval's function-response id.
    val turn2 =
      javaRunner
        .runAsync("u", "s", /* invocationId= */ null, approval, autoCreate, /* stateDelta= */ null)
        .toList()
        .blockingGet()

    val (resultEvent, toolResponse) =
      turn2
        .flatMap { event -> event.functionResponses().map { event to it } }
        .first { (_, response) -> response.name().getOrNull() == "java_confirm" }
    assertEquals(
      "confirmed",
      toolResponse.response().getOrNull()?.get("status"),
      "the resumed run should deliver the approval to the tool",
    )
    assertEquals(
      pausedInvocationId,
      resultEvent.invocationId(),
      "turn 2 should continue the paused invocation, not start a new one",
    )

    // Resuming the finished invocation by id alone is a no-op rather than an error.
    val turn3 =
      javaRunner
        .runAsync(
          "u",
          "s",
          pausedInvocationId,
          /* newMessage= */ null,
          autoCreate,
          /* stateDelta= */ null,
        )
        .toList()
        .blockingGet()
    assertTrue(turn3.isEmpty(), "resuming a finished invocation should emit nothing")
  }

  @Test
  fun asJavaRunner_resumeOverload_roleLessResponse_reachesTheModelAsAUserTurn() {
    val model =
      SequentialJavaModel(listOf(modelFunctionCall("java_pending", emptyMap()), modelText("done")))
    val ktRunner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent =
              KtLlmAgent(
                name = "a",
                model = JavaAdkToKt.asKtModel(model),
                tools = listOf(JavaAdkToKt.asKtTool(JavaPendingTool())),
              ),
            resumabilityConfig = KtResumabilityConfig(isResumable = true),
          )
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)
    val autoCreate = JavaRunConfig.builder().autoCreateSession(true).build()
    val turn1 =
      javaRunner
        .runAsync(
          "u",
          "s",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("go")).build(),
          autoCreate,
        )
        .toList()
        .blockingGet()
    val call =
      turn1.flatMap { it.functionCalls() }.first { it.name().getOrNull() == "java_pending" }
    val roleLessResponse =
      GenaiContent.builder()
        .parts(
          GenaiPart.builder()
            .functionResponse(
              GenaiFunctionResponse.builder()
                .name("java_pending")
                .id(call.id().get())
                .response(mapOf("status" to "done"))
                .build()
            )
            .build()
        )
        .build()

    val unusedResumeEvents =
      javaRunner
        .runAsync(
          "u",
          "s",
          turn1.first().invocationId(),
          roleLessResponse,
          autoCreate,
          /* stateDelta= */ null,
        )
        .toList()
        .blockingGet()

    val sentResponses =
      model.requests
        .last()
        .contents()
        .filter { it.role().getOrNull() == "user" }
        .flatMap { it.parts().getOrNull().orEmpty() }
        .mapNotNull { it.functionResponse().getOrNull()?.response()?.getOrNull() }
    assertTrue(
      mapOf("status" to "done") in sentResponses,
      "the role-less response should reach the model as a user turn",
    )
  }

  @Test
  fun asJavaRunner_resumeOverload_nonResumableApp_startsNewInvocationWithCallerId() {
    // The Java Runner throws for a non-resumable app; the Kotlin engine, like Python, runs it.
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(
              name = "a",
              model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
            ),
          appName = "app",
        )
      )

    val events =
      javaRunner
        .runAsync(
          "u",
          "s",
          "caller-id",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
          JavaRunConfig.builder().autoCreateSession(true).build(),
          /* stateDelta= */ null,
        )
        .toList()
        .blockingGet()

    assertTrue(events.isNotEmpty(), "the run should start a new invocation instead of throwing")
    assertTrue(
      events.all { it.invocationId() == "caller-id" },
      "the new invocation should use the caller's invocation id",
    )
  }

  @Test
  fun asJavaRunner_resumeOverload_nonResumableApp_nullMessage_throws() {
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
          appName = "app",
        )
      )

    val error =
      assertFailsWith<IllegalArgumentException> {
        javaRunner
          .runAsync(
            "u",
            "s",
            "caller-id",
            /* newMessage= */ null,
            JavaRunConfig.builder().autoCreateSession(true).build(),
            /* stateDelta= */ null,
          )
          .toList()
          .blockingGet()
      }
    assertContains(error.message.orEmpty(), "not resumable")
  }

  @Test
  fun asJavaRunner_everyRunAsyncOverload_routesToKotlinEngine() {
    // Every public runAsync overload must reach the Kotlin engine, not the base Runner.
    val recording =
      RecordingKtRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
          appName = "app",
        )
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(recording)
    val key = JavaSessionKey("app", "u", "s")
    // Pre-create the session for overloads whose default RunConfig disables autoCreateSession.
    javaRunner.sessionService().createSession(key).ignoreElement().blockingAwait()

    val msg = GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build()
    val autoCreate = JavaRunConfig.builder().autoCreateSession(true).build()

    javaRunner.runAsync("u", "s", msg, autoCreate).ignoreElements().blockingAwait()
    javaRunner
      .runAsync("u", "s", msg, autoCreate, /* stateDelta= */ null)
      .ignoreElements()
      .blockingAwait()
    javaRunner.runAsync("u", "s", msg).ignoreElements().blockingAwait()
    javaRunner
      .runAsync(key, msg, autoCreate, /* stateDelta= */ null)
      .ignoreElements()
      .blockingAwait()
    javaRunner.runAsync(key, msg, autoCreate).ignoreElements().blockingAwait()
    javaRunner.runAsync(key, msg).ignoreElements().blockingAwait()
    javaRunner
      .runAsync("u", "s", "invocation-xyz", msg, autoCreate, /* stateDelta= */ null)
      .ignoreElements()
      .blockingAwait()
    javaRunner
      .runAsync(
        "u",
        "s",
        "invocation-xyz",
        /* newMessage= */ null,
        autoCreate,
        /* stateDelta= */ null,
      )
      .ignoreElements()
      .blockingAwait()

    assertEquals(
      8,
      recording.runAsyncCalls.size,
      "each runAsync call should reach the Kotlin engine exactly once",
    )
    assertTrue(
      recording.runAsyncCalls.all { it.userId == "u" && it.sessionId == "s" },
      "every overload should pass userId and sessionId through",
    )
    assertEquals(
      listOf<String?>(null, null, null, null, null, null, "invocation-xyz", "invocation-xyz"),
      recording.runAsyncCalls.map { it.invocationId },
      "only the resume overload should carry an invocationId, unchanged",
    )
    assertEquals(
      listOf(true, true, true, true, true, true, true, false),
      recording.runAsyncCalls.map { it.newMessage != null },
      "a null message on the resume overload should reach the engine as null",
    )
  }

  @Test
  fun asJavaRunner_nonDefaultRunConfig_reachesTheKotlinEngine() {
    // A Java RunConfig set through the Java API must map onto the Kotlin engine; the plugin reads
    // the config the engine actually received.
    val plugin = RunConfigCapturingJavaPlugin()
    val ktRunner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent =
              KtLlmAgent(
                name = "a",
                model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
              ),
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    val events =
      javaRunner
        .runAsync(
          "u",
          "s",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
          JavaRunConfig.builder()
            .streamingMode(JavaRunConfig.StreamingMode.SSE)
            .maxLlmCalls(7)
            .toolExecutionMode(JavaRunConfig.ToolExecutionMode.SEQUENTIAL)
            .autoCreateSession(true)
            .build(),
        )
        .toList()
        .blockingGet()

    assertTrue(events.isNotEmpty(), "the run should have produced events")
    val seen = assertNotNull(plugin.seen, "the plugin should have been handed the run config")
    assertEquals(JavaRunConfig.StreamingMode.SSE, seen.streamingMode(), "streamingMode should map")
    assertEquals(7, seen.maxLlmCalls(), "maxLlmCalls should map")
    assertEquals(
      JavaRunConfig.ToolExecutionMode.SEQUENTIAL,
      seen.toolExecutionMode(),
      "toolExecutionMode should map",
    )
  }

  @Test
  fun asJavaRunner_agent_isAnInspectionViewOfTheKotlinAgent() {
    val ktRunner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
        appName = "app",
      )

    assertThat(KotlinAdkToJava.asJavaRunner(ktRunner).agent().name()).isEqualTo("a")
  }

  @Test
  fun asJavaRunner_runLive_javaQueueDrivesAKotlinLiveTurn() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.content(userText("hi"))
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    val replies =
      events.values().mapNotNull { it.outputTranscription().getOrNull()?.text()?.getOrNull() }
    assertThat(replies).contains("echo: hi")
    assertThat(events.values().map { it.turnComplete().getOrNull() }).contains(true)
    val connection = model.connections.single()
    assertThat(connection.sent).containsExactly(ContentCodec.fromJava(userText("hi")))
    assertThat(connection.closed).isTrue()
  }

  @Test
  fun asJavaRunner_runLive_mapsEachBlobByItsMimeType() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.realtime(blob("audio/pcm;rate=16000"))
    queue.realtime(blob("image/jpeg").toBuilder().displayName("frame").build())
    // A request carrying both content and a blob sends only the content.
    queue.send(JavaLiveRequest.builder().content(userText("both")).blob(blob("audio/pcm")).build())
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    assertThat(model.connections.single().sent)
      .containsExactly(
        KtRealtimeInput.Audio(blobKt("audio/pcm;rate=16000")),
        KtRealtimeInput.Video(blobKt("image/jpeg").copy(displayName = "frame")),
        ContentCodec.fromJava(userText("both")),
      )
      .inOrder()
  }

  @Test
  fun asJavaRunner_runLive_blobOfAnotherMimeType_isDroppedAndTheRunGoesOn() {
    // Only `audio/` and `image/` blobs are sent; `video/`, `text/` and untyped blobs are dropped.
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.realtime(blob("video/mp4"))
    queue.realtime(blob("text/plain"))
    queue.realtime(GenaiBlob.builder().data(byteArrayOf(1)).build())
    queue.content(userText("hi"))
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    assertThat(model.connections.single().sent)
      .containsExactly(ContentCodec.fromJava(userText("hi")))
  }

  @Test
  fun asJavaRunner_runLive_partialContent_reachesTheModelAsPartial() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.content(userText("hel"), /* partial= */ true)
    queue.content(userText("lo"))
    try {
      awaitTrue("both sends should arrive") {
        model.connections.singleOrNull()?.partials?.size == 2
      }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    assertThat(model.connections.single().partials).containsExactly(true, false).inOrder()
  }

  @Test
  fun asJavaRunner_runLive_partialFunctionResponse_reachesTheModelAsComplete() {
    // A function response has no partial form, so the flag is dropped instead of failing the run.
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()
    val response =
      GenaiContent.builder()
        .role("user")
        .parts(
          GenaiPart.builder()
            .functionResponse(
              GenaiFunctionResponse.builder().name("lookup").response(mapOf("ok" to true)).build()
            )
            .build()
        )
        .build()

    queue.content(response, /* partial= */ true)
    try {
      awaitTrue("the response should arrive") {
        model.connections.singleOrNull()?.partials?.size == 1
      }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    assertThat(model.connections.single().partials).containsExactly(false)
  }

  @Test
  fun asJavaRunner_runLive_emptyRoleContent_reachesTheModelAsUser() {
    // The engine defaults only a missing role, so an empty one is the adapter's to fix.
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.content(GenaiContent.builder().role("").parts(listOf(GenaiPart.fromText("hi"))).build())
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertNoErrors()
    assertThat((model.connections.single().sent.single() as KtContent).role).isEqualTo("user")
  }

  @Test
  fun asJavaRunner_runLive_emptyRequest_closesTheRun() {
    // Neither content nor a blob, and not a close: the run treats it as a close.
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.send(JavaLiveRequest.builder().build())

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    awaitTrue("the connection should close") { model.connections.single().closed }
  }

  @Test
  fun asJavaRunner_runLive_requestsSentBeforeSubscribing_areDelivered() {
    // The Java queue buffers until the stream subscribes, so nothing sent first is lost.
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    queue.content(userText("early"))
    queue.close()

    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    assertThat(model.connections.single().sent)
      .containsExactly(ContentCodec.fromJava(userText("early")))
  }

  @Test
  fun asJavaRunner_runLive_contentWithClose_reachesTheModelThenCloses() {
    // A closing request's content is still sent before the run closes.
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.send(JavaLiveRequest.builder().content(userText("bye")).close(true).build())

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    val connection = model.connections.single()
    assertThat(connection.sent).containsExactly(ContentCodec.fromJava(userText("bye")))
    awaitTrue("the connection should close") { connection.closed }
  }

  @Test
  fun asJavaRunner_runLive_functionCallContent_failsTheStream() {
    // The Kotlin queue rejects user content that holds a function call before sending it.
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.content(modelFunctionCall("f", emptyMap()))

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError { it is IllegalArgumentException }
    assertThat(model.connections.flatMap { it.sent }).isEmpty()
    awaitTrue("the pump should stop reading the Java queue") { !queue.hasReader }
  }

  @Test
  fun asJavaRunner_runLive_burstWhileThePumpCannotRun_reachesTheModelInFull() {
    // More requests than the Java queue's 128-slot buffer arrive while the dispatcher is busy.
    val executor = Executors.newSingleThreadExecutor()
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events =
      liveJavaRunner(model, executor.asCoroutineDispatcher())
        .runLive("u", "s", queue, autoCreateSessionConfig())
        .test()
    try {
      awaitTrue("the pump should subscribe") { queue.hasReader }
      val busy = CountDownLatch(1)
      val release = CountDownLatch(1)
      executor.execute {
        busy.countDown()
        release.await()
      }
      busy.await()

      try {
        repeat(300) { queue.content(userText("m$it")) }
      } finally {
        release.countDown()
      }

      awaitTrue("every request should reach the model") {
        model.connections.singleOrNull()?.sent?.size == 300
      }
      queue.close()
      events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    } finally {
      events.cancel()
      executor.shutdown()
    }
  }

  @Test
  fun asJavaRunner_runLive_javaQueueError_failsTheStreamAndClosesTheConnection() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()
    queue.content(userText("hi"))
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      (queue.get() as FlowableProcessor<*>).onError(IllegalStateException("queue broke"))
    }

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError { it is IllegalStateException && it.message == "queue broke" }
    awaitTrue("the connection should close") { model.connections.single().closed }
  }

  @Test
  fun asJavaRunner_runLive_modelEndsTheSession_completesAndStopsReadingTheQueue() {
    // The Java queue stays open; the run ending on its own must still complete the stream.
    val model = EchoLiveModel(endAfterFirstTurn = true)
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()

    queue.content(userText("hi"))

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    awaitTrue("the pump should stop reading the Java queue") { !queue.hasReader }
  }

  @Test
  fun asJavaRunner_runLive_connectFailure_failsTheStream() {
    val model = EchoLiveModel(connectFailure = IllegalStateException("model failed"))

    val events =
      liveJavaRunner(model).runLive("u", "s", LiveRequestQueue(), autoCreateSessionConfig()).test()

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError { it is IllegalStateException && it.message == "model failed" }
  }

  @Test
  fun asJavaRunner_runLive_receiveFailure_failsTheStream() {
    val model = EchoLiveModel(receiveFailure = IllegalStateException("model failed"))

    val events =
      liveJavaRunner(model).runLive("u", "s", LiveRequestQueue(), autoCreateSessionConfig()).test()

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError { it is IllegalStateException && it.message == "model failed" }
  }

  @Test
  fun asJavaRunner_runLive_unsupportedRunConfig_returnsWithoutConnectingOrReading() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val config =
      JavaRunConfig.builder().autoCreateSession(true).dollarEscapedPlaceholders(true).build()

    val unused = liveJavaRunner(model).runLive("u", "s", queue, config)

    assertThat(model.connectRequests).isEmpty()
    assertThat(queue.hasReader).isFalse()
  }

  @Test
  fun asJavaRunner_runLive_unsupportedRunConfig_failsTheStreamNamingTheSetting() {
    val config =
      JavaRunConfig.builder().autoCreateSession(true).dollarEscapedPlaceholders(true).build()

    val events =
      liveJavaRunner(EchoLiveModel()).runLive("u", "s", LiveRequestQueue(), config).test()

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError {
      it is IllegalArgumentException && "dollarEscapedPlaceholders" in it.message.orEmpty()
    }
  }

  @Test
  fun asJavaRunner_runLive_cancelledBeforeRequesting_opensNothing() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()

    liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test(0L).cancel()
    Thread.sleep(200)

    assertThat(model.connectRequests).isEmpty()
    assertThat(queue.hasReader).isFalse()
  }

  @Test
  fun asJavaRunner_runLive_cancelled_closesTheConnectionAndStopsReadingTheQueue() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events = liveJavaRunner(model).runLive("u", "s", queue, autoCreateSessionConfig()).test()
    queue.content(userText("hi"))
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      events.cancel()
    }

    awaitTrue("cancelling should close the connection") { model.connections.single().closed }
    awaitTrue("cancelling should stop reading the Java queue") { !queue.hasReader }
  }

  @Test
  fun asJavaRunner_runLive_missingSessionWithoutAutoCreate_failsTheStream() {
    val events =
      liveJavaRunner(EchoLiveModel())
        .runLive("u", "absent", LiveRequestQueue(), JavaRunConfig.builder().build())
        .test()

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError {
      it is IllegalArgumentException &&
        it.message == "Session not found and autoCreateSession=false"
    }
  }

  @Test
  fun asJavaRunner_runLiveOnASessionTheKotlinServiceLacks_failsEvenWithAutoCreate() {
    val javaRunner = liveJavaRunner(EchoLiveModel())
    val stranger =
      JavaInMemorySessionService().createSession(JavaSessionKey("app", "u", "s")).blockingGet()

    val events = javaRunner.runLive(stranger, LiveRequestQueue(), autoCreateSessionConfig()).test()

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError {
      it is IllegalArgumentException &&
        it.message ==
          "Session not found under this runner's app in the Kotlin runner's session service"
    }
  }

  @Test
  fun asJavaRunner_runLiveOnAnotherAppsSession_failsTheStream() {
    // The Kotlin service holds (u, s) under "app", which must not stand in for "other"'s session.
    val javaRunner = liveJavaRunner(EchoLiveModel())
    javaRunner
      .sessionService()
      .createSession(JavaSessionKey("app", "u", "s"))
      .ignoreElement()
      .blockingAwait()
    val otherApp =
      JavaInMemorySessionService().createSession(JavaSessionKey("other", "u", "s")).blockingGet()

    val events =
      javaRunner.runLive(otherApp, LiveRequestQueue(), JavaRunConfig.builder().build()).test()

    events.awaitDone(10, TimeUnit.SECONDS)
    events.assertError {
      it is IllegalArgumentException &&
        it.message ==
          "Session not found under this runner's app in the Kotlin runner's session service"
    }
  }

  @Test
  fun asJavaRunner_runLiveOnASessionKey_runs() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val events =
      liveJavaRunner(model)
        .runLive(JavaSessionKey("app", "u", "s"), queue, autoCreateSessionConfig())
        .test()

    queue.content(userText("hi"))
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    assertThat(model.connections.single().sent)
      .containsExactly(ContentCodec.fromJava(userText("hi")))
  }

  @Test
  fun asJavaRunner_runLiveOnAHeldSession_runs() {
    val model = EchoLiveModel()
    val javaRunner = liveJavaRunner(model)
    val session =
      javaRunner.sessionService().createSession(JavaSessionKey("app", "u", "s")).blockingGet()
    val queue = LiveRequestQueue()

    val events = javaRunner.runLive(session, queue, JavaRunConfig.builder().build()).test()
    try {
      queue.content(userText("hi"))
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    assertThat(model.connections.single().sent)
      .containsExactly(ContentCodec.fromJava(userText("hi")))
    // The turn lands on the stored copy, not on the caller's object.
    val stored =
      javaRunner.sessionService().getSession("app", "u", "s", Optional.empty()).blockingGet()
    assertThat(assertNotNull(stored).immutableEvents()).isNotEmpty()
    assertThat(session.immutableEvents()).isEmpty()
  }

  @Test
  fun asJavaRunner_runLive_runsOnTheRunnersDispatcherNotTheSendersThread() {
    // Model sends and Java signals run on the runner's dispatcher, never on the sender's thread.
    val executor = Executors.newFixedThreadPool(2) { Thread(it, "tokt-live-dispatcher") }
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val signalThreads = CopyOnWriteArrayList<String>()
    val events =
      liveJavaRunner(model, executor.asCoroutineDispatcher())
        .runLive("u", "s", queue, autoCreateSessionConfig())
        .doOnEach { signalThreads += Thread.currentThread().name }
        .test()
    try {
      thread(name = "java-sender") { queue.content(userText("hi")) }.join()
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
      queue.close()

      events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
      assertThat(model.connections.single().sendThreads.single()).startsWith("tokt-live-dispatcher")
      assertThat(signalThreads.size).isAtLeast(3)
      assertThat(signalThreads.filterNot { it.startsWith("tokt-live-dispatcher") }).isEmpty()
    } finally {
      events.cancel()
      executor.shutdown()
    }
  }

  @Test
  fun asJavaRunner_runLive_carriesTheLiveRunConfigToTheConnection() {
    val model = EchoLiveModel()
    val queue = LiveRequestQueue()
    val config =
      JavaRunConfig.builder()
        .autoCreateSession(true)
        .responseModalities(listOf(GenaiModality(GenaiModality.Known.TEXT)))
        .inputAudioTranscription(
          GenaiAudioTranscriptionConfig.builder().languageCodes(listOf("pl-PL")).build()
        )
        .realtimeInputConfig(
          GenaiRealtimeInputConfig.builder()
            .automaticActivityDetection(
              GenaiAutomaticActivityDetection.builder().silenceDurationMs(500).build()
            )
            .build()
        )
        .build()
    val events = liveJavaRunner(model).runLive("u", "s", queue, config).test()

    queue.content(userText("hi"))
    try {
      awaitTrue("the echo should arrive") { events.values().size >= 2 }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
    val liveConfig = model.connectRequests.single().liveConnectConfig
    assertThat(liveConfig.responseModalities).containsExactly(KtModality.TEXT)
    assertThat(liveConfig.inputAudioTranscription).isNotNull()
    assertThat(liveConfig.inputAudioTranscription?.languageCodes).containsExactly("pl-PL")
    assertThat(liveConfig.outputAudioTranscription).isNull()
    assertThat(liveConfig.realtimeInputConfig?.automaticActivityDetection?.silenceDurationMs)
      .isEqualTo(500)
  }

  @Test
  fun asJavaRunner_runLive_connectsInTheSubscribersTrace() {
    // Like runAsync, the run joins the trace that is current when it is subscribed.
    val parent =
      Span.wrap(
        SpanContext.create(
          "0af7651916cd43dd8448eb211c80319c",
          "b7ad6b7169203331",
          TraceFlags.getSampled(),
          TraceState.getDefault(),
        )
      )
    val connectTraceIds = CopyOnWriteArrayList<String>()
    val model =
      object : KtModel {
        override val name = "trace-probe"

        override fun generateContent(request: KtLlmRequest, stream: Boolean): Flow<KtLlmResponse> =
          throw UnsupportedOperationException("live only")

        override suspend fun connect(request: KtLlmRequest): KtLiveConnection {
          connectTraceIds += Span.current().spanContext.traceId
          throw IllegalStateException("connect recorded")
        }
      }

    val events =
      parent.makeCurrent().use {
        liveJavaRunner(model)
          .runLive("u", "s", LiveRequestQueue(), autoCreateSessionConfig())
          .test()
      }

    events.awaitDone(10, TimeUnit.SECONDS)
    assertThat(connectTraceIds).containsExactly(parent.spanContext.traceId)
  }

  @Test
  fun runConfigFromJavaLive_appliesTheJavaRunnersLiveDefaults() {
    val audio = RunConfigCodec.fromJavaLive(JavaRunConfig.builder().build())
    val text =
      RunConfigCodec.fromJavaLive(
        JavaRunConfig.builder()
          .responseModalities(listOf(GenaiModality(GenaiModality.Known.TEXT)))
          .build()
      )

    assertEquals(KtStreamingMode.BIDI, audio.streamingMode)
    assertEquals(listOf(KtModality.AUDIO), audio.live.responseModalities, "no modality means AUDIO")
    assertEquals(KtAudioTranscriptionConfig(), audio.live.inputAudioTranscription)
    assertEquals(KtAudioTranscriptionConfig(), audio.live.outputAudioTranscription)
    assertNull(audio.live.speechConfig)
    assertNull(audio.customMetadata)
    assertEquals(listOf(KtModality.TEXT), text.live.responseModalities)
    assertEquals(KtAudioTranscriptionConfig(), text.live.inputAudioTranscription)
    assertNull(text.live.outputAudioTranscription, "a text reply turns output transcription off")
  }

  @Test
  fun runConfigFromJavaLive_speechAndTranscriptionSettings_convert() {
    val java =
      JavaRunConfig.builder()
        .speechConfig(genaiSpeechConfig())
        .outputAudioTranscription(genaiTranscriptionConfig())
        .inputAudioTranscription(
          GenaiAudioTranscriptionConfig.builder().languageCodes(listOf("de-DE")).build()
        )
        .build()

    val kt = RunConfigCodec.fromJavaLive(java)

    assertEquals(ktSpeechConfig(), kt.live.speechConfig)
    assertEquals(ktTranscriptionConfig(), kt.live.outputAudioTranscription)
    assertEquals(
      KtAudioTranscriptionConfig(languageCodes = listOf("de-DE")),
      kt.live.inputAudioTranscription,
    )
  }

  @Test
  @Suppress("DEPRECATION") // Sets the deprecated grouping override to check that it is rejected.
  fun runConfigFromJavaLive_settingsTheEngineCannotHonor_failNamingThem() {
    val java =
      JavaRunConfig.builder()
        .avatarConfig(GenaiAvatarConfig.builder().avatarName("a").build())
        .groupFunctionResponsesInHistoryOverride(Optional.of(true))
        .dollarEscapedPlaceholders(true)
        .outputAudioTranscription(
          GenaiAudioTranscriptionConfig.builder()
            .languageAuto(GenaiLanguageAuto.builder().build())
            .languageHints(GenaiLanguageHints.builder().languageCodes(listOf("pl-PL")).build())
            .adaptationPhrases(listOf("ADK"))
            .mode(GenaiAudioTranscriptionConfigMode("m"))
            .build()
        )
        .inputAudioTranscription(
          GenaiAudioTranscriptionConfig.builder().adaptationPhrases(listOf("ADK")).build()
        )
        .build()

    val failure = assertFailsWith<IllegalArgumentException> { RunConfigCodec.fromJavaLive(java) }

    assertEquals(
      "RunConfig settings not supported by the ADK Kotlin engine: " +
        "[avatarConfig, groupFunctionResponsesInHistoryOverride, dollarEscapedPlaceholders, " +
        "outputAudioTranscription.languageAuto, outputAudioTranscription.languageHints, " +
        "outputAudioTranscription.adaptationPhrases, outputAudioTranscription.mode, " +
        "inputAudioTranscription.adaptationPhrases]",
      failure.message,
    )
  }

  @Test
  fun runConfigFromJavaLive_ignoresSaveInputBlobsAsArtifacts() {
    // ADK Java's own live run never reads it, so a live run it would start must start here too.
    val kt =
      RunConfigCodec.fromJavaLive(JavaRunConfig.builder().saveInputBlobsAsArtifacts(true).build())

    assertEquals(KtStreamingMode.BIDI, kt.streamingMode)
  }

  @Test
  fun runConfigFromJavaLive_unknownModality_fails() {
    // genai reads a name it does not know as MODALITY_UNSPECIFIED, which must not reach the model.
    val java = JavaRunConfig.builder().responseModalities(listOf(GenaiModality("DOCUMENT"))).build()

    val failure = assertFailsWith<IllegalArgumentException> { RunConfigCodec.fromJavaLive(java) }

    assertEquals("Response modality not supported by the ADK Kotlin engine", failure.message)
  }

  @Test
  fun runConfigFromJavaLive_carriesTheCallBudgetAndMetadata() {
    val kt =
      RunConfigCodec.fromJavaLive(
        JavaRunConfig.builder().maxLlmCalls(7).customMetadata(mapOf("k" to "v")).build()
      )

    assertEquals(7, kt.maxLlmCalls)
    assertEquals<Map<String, Any?>?>(mapOf("k" to "v"), kt.customMetadata)
  }

  @Test
  fun runConfigFromJavaLive_toolExecutionMode_maps() {
    fun fromJavaLive(mode: JavaRunConfig.ToolExecutionMode) =
      RunConfigCodec.fromJavaLive(JavaRunConfig.builder().toolExecutionMode(mode).build())
        .toolExecutionMode

    assertEquals(
      KtToolExecutionMode.PARALLEL,
      fromJavaLive(JavaRunConfig.ToolExecutionMode.NONE),
      "NONE should default to PARALLEL",
    )
    assertEquals(
      KtToolExecutionMode.PARALLEL,
      fromJavaLive(JavaRunConfig.ToolExecutionMode.PARALLEL),
    )
    assertEquals(
      KtToolExecutionMode.PARALLEL,
      fromJavaLive(JavaRunConfig.ToolExecutionMode.PARALLEL_SUBSCRIBE),
    )
    assertEquals(
      KtToolExecutionMode.SEQUENTIAL,
      fromJavaLive(JavaRunConfig.ToolExecutionMode.SEQUENTIAL),
    )
  }

  @Test
  fun runConfigFromJavaLive_outputTranscriptionDefault_followsTheJavaRunnersTextRule() {
    // Keep an explicit setting with TEXT, and apply a default only when no modality is TEXT.
    val textWithOutput =
      RunConfigCodec.fromJavaLive(
        JavaRunConfig.builder()
          .responseModalities(listOf(GenaiModality(GenaiModality.Known.TEXT)))
          .outputAudioTranscription(genaiTranscriptionConfig())
          .build()
      )
    val audioAndText =
      RunConfigCodec.fromJavaLive(
        JavaRunConfig.builder()
          .responseModalities(
            listOf(
              GenaiModality(GenaiModality.Known.AUDIO),
              GenaiModality(GenaiModality.Known.TEXT),
            )
          )
          .build()
      )
    val audioOnly =
      RunConfigCodec.fromJavaLive(
        JavaRunConfig.builder()
          .responseModalities(listOf(GenaiModality(GenaiModality.Known.AUDIO)))
          .build()
      )

    assertEquals(ktTranscriptionConfig(), textWithOutput.live.outputAudioTranscription)
    assertNull(audioAndText.live.outputAudioTranscription)
    assertEquals(KtAudioTranscriptionConfig(), audioOnly.live.outputAudioTranscription)
  }

  @Test
  fun runConfigFromJavaLive_rejectsInterimTranscriptTimestamps() {
    val config =
      JavaRunConfig.builder()
        .realtimeInputConfig(
          GenaiRealtimeInputConfig.builder().interimTranscriptTimestampEnabled(true).build()
        )
        .build()

    val failure = assertFailsWith<IllegalArgumentException> { RunConfigCodec.fromJavaLive(config) }

    assertThat(failure)
      .hasMessageThat()
      .contains("realtimeInputConfig.interimTranscriptTimestampEnabled")
  }

  @Test
  fun runConfigToJava_bidiWithLiveSettings_showsLiveSettings() {
    val kt =
      KtRunConfig(
        streamingMode = KtStreamingMode.BIDI,
        live =
          KtLiveRunConfig(
            responseModalities = listOf(KtModality.TEXT),
            speechConfig = ktSpeechConfig(),
            outputAudioTranscription = ktTranscriptionConfig(),
            inputAudioTranscription = KtAudioTranscriptionConfig(languageCodes = listOf("de-DE")),
            realtimeInputConfig =
              KtRealtimeInputConfig(
                automaticActivityDetection = KtAutomaticActivityDetection(silenceDurationMs = 500),
                activityHandling = KtActivityHandling.NO_INTERRUPTION,
              ),
          ),
      )

    val java = RunConfigCodec.toJava(kt)

    assertThat(java.streamingMode()).isEqualTo(JavaRunConfig.StreamingMode.BIDI)
    assertThat(java.responseModalities()).containsExactly(GenaiModality(GenaiModality.Known.TEXT))
    assertThat(java.speechConfig()).isNotNull()
    assertThat(java.speechConfig()?.toJson()).isEqualTo(genaiSpeechConfig().toJson())
    assertThat(java.outputAudioTranscription()).isEqualTo(genaiTranscriptionConfig())
    assertThat(java.inputAudioTranscription())
      .isEqualTo(GenaiAudioTranscriptionConfig.builder().languageCodes(listOf("de-DE")).build())
    assertEquals(
      kt.live.realtimeInputConfig,
      RunConfigCodec.fromJavaLive(java).live.realtimeInputConfig,
    )
  }

  @Test
  fun runConfigToJava_bidiWithoutModalities_showsAudio() {
    val java = RunConfigCodec.toJava(KtRunConfig(streamingMode = KtStreamingMode.BIDI))

    assertThat(java.responseModalities()).containsExactly(GenaiModality(GenaiModality.Known.AUDIO))
  }

  @Test
  fun runConfigToJava_bidiWithDefaultTranscription_showsEmptyTranscriptionConfigs() {
    // Kotlin turns transcription on by default, as an empty config.
    val java = RunConfigCodec.toJava(KtRunConfig(streamingMode = KtStreamingMode.BIDI))

    assertThat(java.outputAudioTranscription())
      .isEqualTo(GenaiAudioTranscriptionConfig.builder().build())
    assertThat(java.inputAudioTranscription())
      .isEqualTo(GenaiAudioTranscriptionConfig.builder().build())
  }

  @Test
  fun runConfigToJava_bidiWithTranscriptionOff_showsNoTranscriptionConfigs() {
    val java =
      RunConfigCodec.toJava(
        KtRunConfig(
          streamingMode = KtStreamingMode.BIDI,
          live = KtLiveRunConfig(outputAudioTranscription = null, inputAudioTranscription = null),
        )
      )

    assertThat(java.outputAudioTranscription()).isNull()
    assertThat(java.inputAudioTranscription()).isNull()
  }

  @Test
  fun runConfigToJava_defaultConfig_showsNoLiveSettings() {
    // Kotlin turns transcription on by default; a turn-based Java view hides it.
    val java = RunConfigCodec.toJava(KtRunConfig())

    assertThat(java.responseModalities()).isEmpty()
    assertThat(java.speechConfig()).isNull()
    assertThat(java.outputAudioTranscription()).isNull()
    assertThat(java.inputAudioTranscription()).isNull()
  }

  @Test
  fun runConfigToJava_sseWithLiveSettings_showsNoLiveSettings() {
    val java =
      RunConfigCodec.toJava(
        KtRunConfig(
          streamingMode = KtStreamingMode.SSE,
          live =
            KtLiveRunConfig(
              responseModalities = listOf(KtModality.TEXT),
              speechConfig = ktSpeechConfig(),
            ),
        )
      )

    assertThat(java.responseModalities()).isEmpty()
    assertThat(java.speechConfig()).isNull()
    assertThat(java.outputAudioTranscription()).isNull()
    assertThat(java.inputAudioTranscription()).isNull()
  }

  @Test
  fun runConfigFromJava_javaViewOfDefaultConfig_returnsDefaultConfig() {
    val java = RunConfigCodec.toJava(KtRunConfig())

    assertThat(RunConfigCodec.fromJava(java)).isEqualTo(KtRunConfig())
  }

  @Test
  fun audioTranscriptionConfigUnsupportedFields_genaiOnlyFieldsSet_namesEachField() {
    val transcription =
      GenaiAudioTranscriptionConfig.builder()
        .languageAuto(GenaiLanguageAuto.builder().build())
        .languageHints(GenaiLanguageHints.builder().languageCodes(listOf("pl-PL")).build())
        .adaptationPhrases(listOf("ADK"))
        .mode(GenaiAudioTranscriptionConfigMode("m"))
        .build()

    assertThat(transcription.unsupportedFields)
      .containsExactly("languageAuto", "languageHints", "adaptationPhrases", "mode")
      .inOrder()
  }

  @Test
  fun audioTranscriptionConfigUnsupportedFields_fullyMappedConfig_namesNothing() {
    assertThat(genaiTranscriptionConfig().unsupportedFields).isEmpty()
  }

  @Test
  fun speechConfigToGenai_everyFieldSet_convertsEveryField() {
    // As JSON: genai's equals compares the voice sample byte arrays by reference.
    assertThat(ktSpeechConfig().toGenai().toJson()).isEqualTo(genaiSpeechConfig().toJson())
  }

  @Test
  fun speechConfigToKt_everyFieldSet_convertsEveryField() {
    assertThat(genaiSpeechConfig().toKt()).isEqualTo(ktSpeechConfig())
  }

  @Test
  fun audioTranscriptionConfigToGenai_everyFieldSet_convertsEveryField() {
    assertThat(ktTranscriptionConfig().toGenai()).isEqualTo(genaiTranscriptionConfig())
  }

  @Test
  fun audioTranscriptionConfigToKt_everyFieldSet_convertsEveryField() {
    assertThat(genaiTranscriptionConfig().toKt()).isEqualTo(ktTranscriptionConfig())
  }

  @Test
  fun asKtTool_streamingJavaTool_returnsItsItemsAsAFlow(): Unit = runBlocking {
    // Returned in any mode: the engine owns the Flow, and a live run streams it to the model.
    val tool =
      JavaAdkToKt.asKtTool(JavaFunctionTool.create(StreamingJavaTools::class.java, "countUp"))

    val result = tool.run(KtToolContext(ktInvocationContext()), emptyMap())

    assertEquals(listOf("1", "2"), assertIs<Flow<*>>(result).toList())
  }

  @Test
  fun asKtTool_nonStreamingJavaTool_runsInALiveRun(): Unit = runBlocking {
    // Only a Flowable return streams; a queue parameter alone doesn't.
    val tool =
      JavaAdkToKt.asKtTool(JavaFunctionTool.create(StreamingJavaTools::class.java, "listen"))
    val live = ktInvocationContext(KtRunConfig(streamingMode = KtStreamingMode.BIDI))

    val result = tool.run(KtToolContext(live), emptyMap())

    assertEquals(mapOf("result" to "heard"), result)
  }

  @Test
  fun asKtTool_streamingJavaTool_carriesTheActionsItsBodySets(): Unit = runBlocking {
    val tool =
      JavaAdkToKt.asKtTool(
        JavaFunctionTool.create(StreamingJavaTools::class.java, "countUpQuietly")
      )
    val context = KtToolContext(ktInvocationContext())

    val result = tool.run(context, emptyMap())

    assertEquals(listOf("1"), assertIs<Flow<*>>(result).toList())
    assertTrue(context.actions.skipSummarization)
  }

  @Test
  fun asKtTool_streamingJavaToolWithAQueueParameter_getsNoQueue(): Unit = runBlocking {
    val tool =
      JavaAdkToKt.asKtTool(JavaFunctionTool.create(StreamingJavaTools::class.java, "countHeard"))

    val result = tool.run(KtToolContext(ktInvocationContext()), emptyMap())

    assertEquals(listOf("no queue"), assertIs<Flow<*>>(result).toList())
  }

  @Test
  fun asKtTool_streamingJavaToolThatThrows_failsWithItsOwnException(): Unit = runBlocking {
    val tool =
      JavaAdkToKt.asKtTool(JavaFunctionTool.create(StreamingJavaTools::class.java, "failToStart"))

    assertFailsWith<IllegalStateException> {
      tool.run(KtToolContext(ktInvocationContext()), emptyMap())
    }
  }

  @Test
  fun asKtTool_streamingJavaTool_runsAndEmitsOnTheDispatcher(): Unit = runBlocking {
    val executor = Executors.newSingleThreadExecutor { Thread(it, "tool-dispatcher") }
    try {
      val tool =
        JavaAdkToKt.asKtTool(
          JavaFunctionTool.create(StreamingJavaTools::class.java, "threadNames"),
          executor.asCoroutineDispatcher(),
        )

      val result = tool.run(KtToolContext(ktInvocationContext()), emptyMap())

      // Coroutine debug mode adds " @coroutine#n" to thread names.
      val threads = assertIs<Flow<*>>(result).toList().map { "$it".substringBefore(" @") }
      assertEquals(listOf("tool-dispatcher", "tool-dispatcher"), threads)
    } finally {
      executor.shutdown()
    }
  }

  @Test
  fun asJavaRunner_runLive_streamingJavaTool_streamsItsItemsToTheModel() {
    val model = ToolCallLiveModel("countUp")
    val countUp =
      JavaAdkToKt.asKtTool(JavaFunctionTool.create(StreamingJavaTools::class.java, "countUp"))
    val queue = LiveRequestQueue()
    val events =
      KotlinAdkToJava.asJavaRunner(
          KtInMemoryRunner(
            agent = KtLlmAgent(name = "a", model = model, tools = listOf(countUp)),
            appName = "app",
          )
        )
        .runLive("u", "s", queue, autoCreateSessionConfig())
        .test()

    try {
      awaitTrue("both items should reach the model") {
        model.results().containsAll(listOf("1", "2"))
      }
    } finally {
      queue.close()
    }

    events.awaitDone(10, TimeUnit.SECONDS).assertComplete().assertNoErrors()
  }

  @Test
  fun ktRunner_runLive_streamingJavaToolInStreamingModeNone_streamsItsItems() {
    // A native live run keeps the caller's RunConfig, NONE by default; the engine still streams.
    val model = ToolCallLiveModel("countUp")
    val countUp =
      JavaAdkToKt.asKtTool(JavaFunctionTool.create(StreamingJavaTools::class.java, "countUp"))
    val runner =
      KtInMemoryRunner(
        agent = KtLlmAgent(name = "a", model = model, tools = listOf(countUp)),
        appName = "app",
      )
    val queue = KtLiveRequestQueue()
    val failure = AtomicReference<Throwable?>()
    val run = thread {
      try {
        runBlocking { runner.runLive("u", "s", queue, KtRunConfig()).toList() }
      } catch (e: Throwable) {
        failure.set(e)
      }
    }

    try {
      awaitTrue("both items should reach the model") {
        model.results().containsAll(listOf("1", "2"))
      }
    } finally {
      queue.close()
    }

    run.join(TimeUnit.SECONDS.toMillis(10))
    assertFalse(run.isAlive, "the run should end once its queue closes")
    assertNull(failure.get())
  }

  @Test
  fun asJavaRunner_pluginManager_listsUnwrappedJavaPlugins() {
    // A Java plugin adapted onto the Kotlin runner is unwrapped back to the original instance, so a
    // Java caller (e.g. an AgentTool with includePlugins) sees the real plugins.
    val plugin = RunConfigCapturingJavaPlugin()
    val ktRunner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent =
              KtLlmAgent(
                name = "a",
                model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList())),
              ),
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    assertSame(
      plugin,
      javaRunner.pluginManager().getPlugin("run_config_plugin").getOrNull(),
      "the adapted Java plugin should be unwrapped to the original instance",
    )
  }

  @Test
  fun asJavaRunner_pluginManager_registrationThrows() {
    // The Kotlin engine's plugins are fixed at construction, so a late Java-side registration must
    // fail loudly rather than silently never run.
    val ktRunner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
        appName = "app",
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    assertFailsWith<UnsupportedOperationException> {
      javaRunner.pluginManager().registerPlugin(CountingJavaPlugin())
    }
  }

  @Test
  fun asJavaRunner_artifactService_present_isBridgedFaithfully() {
    val ktRunner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
        appName = "app",
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    // The runner's in-memory artifact service is bridged back faithfully: a save is visible to a
    // later load through the same service.
    val artifacts =
      assertNotNull(javaRunner.artifactService(), "artifactService() should be present")
    val version =
      artifacts.saveArtifact("app", "u", "s", "note.txt", GenaiPart.fromText("v1")).blockingGet()
    assertEquals(
      "v1",
      artifacts.loadArtifact("app", "u", "s", "note.txt").blockingGet()?.text()?.orElse(""),
      "a bridged artifact save (version $version) should be readable through the same service",
    )
  }

  @Test
  fun asJavaRunner_artifactService_absent_isNull() {
    val ktRunner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
        appName = "app",
        artifactService = null,
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    // No artifact service on the Kotlin runner: reported as null, mirroring its nullable field.
    assertNull(
      javaRunner.artifactService(),
      "artifactService() should be null when the Kotlin runner has none",
    )
  }

  @Test
  fun asJavaRunner_memoryService_absent_isNull() {
    val ktRunner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
        appName = "app",
        memoryService = null,
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    assertNull(
      javaRunner.memoryService(),
      "memoryService() should be null when the Kotlin runner has none",
    )
  }

  @Test
  fun asJavaRunner_memoryService_present_isBridgedFaithfully() {
    val ktRunner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(
            name = "a",
            model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("Paris")))),
          ),
        appName = "app",
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    // Run once so the Kotlin runner persists a session, then index and search it back through the
    // bridged Java memoryService() - present, and round-tripping faithfully.
    javaRunner
      .runAsync(
        "u",
        "s",
        GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
        JavaRunConfig.builder().autoCreateSession(true).build(),
      )
      .blockingSubscribe()
    val memory = assertNotNull(javaRunner.memoryService(), "memoryService() should be present")
    val session =
      javaRunner.sessionService().getSession("app", "u", "s", Optional.empty()).blockingGet()!!
    memory.addSessionToMemory(session).blockingAwait()

    assertTrue(
      memory.searchMemory("app", "u", "Paris").blockingGet().memories().isNotEmpty(),
      "a session indexed through the bridged memoryService() should be keyword-searchable",
    )
  }

  @Test
  fun asJavaRunner_close_closesTheKotlinRunner() {
    val ktRunner =
      ClosingSpyKtRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
          appName = "app",
        )
      )
    val javaRunner = KotlinAdkToJava.asJavaRunner(ktRunner)

    javaRunner.close().blockingAwait()

    assertTrue(ktRunner.closed, "close() should delegate to the Kotlin runner's close()")
  }

  @Test
  fun asJavaRunner_missingSession_withoutAutoCreate_errors() {
    // The Java Runner errors on a missing session unless autoCreateSession is set; the wrapper must
    // honor that rather than silently creating one the way the Kotlin engine does.
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(
              name = "a",
              model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
            ),
          appName = "app",
        )
      )

    assertFailsWith<IllegalArgumentException> {
      javaRunner
        .runAsync(
          "u",
          "missing",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
          JavaRunConfig.builder().build(),
        )
        .toList()
        .blockingGet()
    }
  }

  @Test
  fun asJavaRunner_missingSession_withAutoCreate_runs() {
    // With autoCreateSession set, a missing session is created and the run proceeds, matching the
    // Java Runner and the Kotlin engine's own default behavior.
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(
              name = "a",
              model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
            ),
          appName = "app",
        )
      )

    val events =
      javaRunner
        .runAsync(
          "u",
          "missing",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
          JavaRunConfig.builder().autoCreateSession(true).build(),
        )
        .toList()
        .blockingGet()

    assertTrue(events.isNotEmpty(), "the run should proceed once the session is auto-created")
  }

  @Test
  fun asJavaRunner_existingSession_withoutAutoCreate_runs() {
    // The Java RunConfig default is autoCreateSession=false; an existing session must still run,
    // covering the standard multi-turn path without auto-creation.
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(
              name = "a",
              model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
            ),
          appName = "app",
        )
      )
    javaRunner.sessionService().createSession("app", "u", null, "s").ignoreElement().blockingAwait()

    val events =
      javaRunner
        .runAsync(
          "u",
          "s",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
          JavaRunConfig.builder().build(),
        )
        .toList()
        .blockingGet()

    assertTrue(events.isNotEmpty(), "an existing session should run with the default RunConfig")
  }

  @Test
  fun asJavaRunner_runAsync_removedStateSentinel_deletesTheKey() {
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(
          agent =
            KtLlmAgent(
              name = "a",
              model =
                JavaAdkToKt.asKtModel(
                  SequentialJavaModel(listOf(modelText("one"), modelText("two")))
                ),
            ),
          appName = "app",
        )
      )

    // Turn 1: write a session-state key through the 5-arg runAsync stateDelta.
    javaRunner
      .runAsync(
        "u",
        "s",
        GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
        JavaRunConfig.builder().autoCreateSession(true).build(),
        mutableMapOf<String, Any>("k" to "v"),
      )
      .ignoreElements()
      .blockingAwait()
    assertEquals(
      "v",
      javaRunner
        .sessionService()
        .getSession("app", "u", "s", Optional.empty())
        .blockingGet()!!
        .state()["k"],
      "turn 1 should persist the state key (so the removal below is not a vacuous pass)",
    )
    // Turn 2: remove it with the Java REMOVED sentinel; the bridge must translate it to a deletion
    // rather than store the Java singleton as a value the engine cannot match.
    javaRunner
      .runAsync(
        "u",
        "s",
        GenaiContent.builder().role("user").parts(GenaiPart.fromText("bye")).build(),
        JavaRunConfig.builder().build(),
        mutableMapOf<String, Any>("k" to JavaState.REMOVED),
      )
      .ignoreElements()
      .blockingAwait()

    val session =
      javaRunner.sessionService().getSession("app", "u", "s", Optional.empty()).blockingGet()!!
    assertFalse(
      session.state().containsKey("k"),
      "a Java REMOVED sentinel in the runAsync stateDelta must delete the key, not store it",
    )
  }

  @Test
  fun ktRunner_javaPluginReadsRunConfig_seesTheRunsOwnSettings() = runBlocking {
    // The Java and Kotlin defaults coincide (NONE / 500 / empty), so only a non-default config
    // distinguishes a bridged run config from the Java builder's default.
    val plugin = RunConfigCapturingJavaPlugin()
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    runner
      .runAsync(
        userId = "u",
        sessionId = "s",
        newMessage = KtContent.fromText("user", "go"),
        runConfig =
          KtRunConfig(
            streamingMode = KtStreamingMode.SSE,
            maxLlmCalls = 7,
            customMetadata = mapOf("tenant" to "acme"),
          ),
      )
      .toList()

    val seen = assertNotNull(plugin.seen, "the plugin should have been handed a run config")
    assertEquals(JavaRunConfig.StreamingMode.SSE, seen.streamingMode(), "streamingMode")
    assertEquals(7, seen.maxLlmCalls(), "maxLlmCalls")
    assertEquals<Map<String, Any>>(
      mapOf("tenant" to "acme"),
      seen.customMetadata(),
      "customMetadata",
    )
  }

  @Test
  fun ktRunner_javaToolUsingInheritedActionMutators_writesReachTheKotlinSide() = runBlocking {
    val model =
      SequentialJavaModel(
        listOf(modelFunctionCall("inherited_mutators", emptyMap()), modelText("done"))
      )
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        tools = listOf(JavaAdkToKt.asKtTool(JavaInheritedActionMutatorsTool())),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    // removeStateByKey must land as the *Kotlin* sentinel, or the engine will not delete the key.
    assertEquals(
      KtState.REMOVED,
      events.firstNotNullOfOrNull { it.actions.stateDelta["doomed"] },
      "removeStateByKey should reach the Kotlin delta as its removal sentinel",
    )
    assertEquals(
      9,
      events.firstNotNullOfOrNull { it.actions.artifactDelta["replaced.txt"] },
      "setArtifactDelta should reach the Kotlin delta",
    )
    assertEquals(
      1L to 2L,
      events.firstNotNullOfOrNull { e ->
        e.actions.compaction?.let { it.startTimestamp to it.endTimestamp }
      },
      "setCompaction should reach the Kotlin actions",
    )
  }

  @Test
  fun ktRunner_javaPluginSetsBranch_throwsRatherThanSilentlyIgnoringIt() = runBlocking {
    // The Kotlin branch is immutable, so the write cannot be honored. Failing loudly is the
    // point: a silent no-op would leave the plugin believing it had re-scoped the invocation.
    val plugin = BranchSettingJavaPlugin()
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    val events = runner.turn()

    assertTrue(
      plugin.error is UnsupportedOperationException,
      "setting the branch should be rejected, got ${plugin.error}",
    )
    assertTrue(events.isNotEmpty(), "the run itself should still complete")
  }

  @Test
  fun ktRunner_runsAgent_withJavaModelAndJavaTool() = runBlocking {
    val model =
      SequentialJavaModel(
        listOf(
          modelFunctionCall("java_echo", mapOf("text" to "hi")),
          modelText("done from java model"),
        )
      )
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        tools = listOf(JavaAdkToKt.asKtTool(JavaEchoTool())),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    assertTrue(
      events.any { e -> e.content?.parts?.any { it.text == "done from java model" } == true }
    )
    assertTrue(
      events.any { e -> e.content?.parts?.any { it.functionResponse?.name == "java_echo" } == true }
    )

    // FunctionDeclarationCodec + SchemaCodec: the tool's declaration made the Java -> Kotlin ->
    // Java round trip intact. Asserting the schema, not just that the call happened, is what makes
    // deleting a field mapping fail this test.
    val declared =
      assertNotNull(
        model.requests
          .first()
          .config()
          .getOrNull()
          ?.tools()
          ?.getOrNull()
          ?.flatMap { it.functionDeclarations().getOrNull().orEmpty() }
          ?.firstOrNull { it.name().getOrNull() == "java_echo" },
        "the Java tool's declaration should reach the Java model",
      )
    val params = assertNotNull(declared.parameters().getOrNull(), "parameters")
    assertEquals("OBJECT", params.type().getOrNull()?.toString(), "root schema type")
    assertEquals(listOf("text"), params.required().getOrNull(), "required")
    val props = assertNotNull(params.properties().getOrNull(), "properties")
    assertEquals("text to echo", props["text"]?.description()?.getOrNull(), "nested description")
    assertEquals(
      "STRING",
      props["tags"]?.items()?.getOrNull()?.type()?.getOrNull()?.toString(),
      "array item type",
    )
    assertEquals(listOf("upper", "lower"), props["mode"]?.enum_()?.getOrNull(), "enum values")
  }

  @Test
  fun ktRunner_wrappedAgentIsInspectableButNotRunnable() = runBlocking {
    val plugin = AgentInspectingJavaPlugin()
    val subAgent =
      KtLlmAgent(
        name = "b",
        model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("sub")))),
      )
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("hello")))),
        subAgents = listOf(subAgent),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    val events = runner.turn("hi")

    // Inspection: the wrapped agent exposes the real sub-agent tree.
    assertEquals(listOf("b"), plugin.subAgentNames)
    // Execution: the wrapped agent is inspection-only, so running it must fail.
    assertTrue(
      plugin.runError is UnsupportedOperationException,
      "running the wrapped agent should be unsupported, got ${plugin.runError}",
    )
    // The run itself still completes normally.
    assertTrue(events.any { e -> e.content?.parts?.any { it.text == "hello" } == true })
  }

  @Test
  fun ktRunner_pluginCallbackCanUseArtifactService() = runBlocking {
    val plugin = ArtifactSavingJavaPlugin()
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("hi")))),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          ),
        artifactService = JavaAdkToKt.asKtArtifactService(JavaInMemoryArtifactService()),
      )

    runner.turn("hi")

    // The callback context wires the artifact service, so saving from a model callback succeeds
    // rather than failing with "Artifact service is not initialized".
    assertTrue(
      plugin.saved,
      "saveArtifact in a model callback should complete; error=${plugin.saveError}",
    )
    // Completing is not enough: the write must have landed in the engine's own artifact service,
    // not in some second service the adapter created for the callback context.
    assertEquals(
      "hi",
      runner.artifactService!!.loadArtifact(KtSessionKey("app", "u", "s"), "note.txt")?.text,
      "an artifact saved from a Java callback must be readable from the engine's service",
    )
  }

  @Test
  fun ktRunner_drivesEveryJavaAdapter_endToEnd() = runBlocking {
    // The real backing services are ADK Java; the runner sees them through the forward adapters.
    val javaSessions = JavaInMemorySessionService()
    val javaArtifacts = JavaInMemoryArtifactService()
    val javaMemory = JavaInMemoryMemoryService()
    val plugin = CountingJavaPlugin()

    val model =
      SequentialJavaModel(
        listOf(
          modelFunctionCall("java_echo", mapOf("text" to "hi")),
          modelFunctionCall("toolset_tool", emptyMap()),
          modelText("done from java model"),
        )
      )
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        tools = listOf(JavaAdkToKt.asKtTool(JavaEchoTool())),
        toolsets = listOf(JavaAdkToKt.asKtToolset(JavaEchoToolset())),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          ),
        sessionService = JavaAdkToKt.asKtSessionService(javaSessions),
        artifactService = JavaAdkToKt.asKtArtifactService(javaArtifacts),
        memoryService = JavaAdkToKt.asKtMemoryService(javaMemory),
      )

    val events = runner.turn()

    // Model adapter: the final model text was produced.
    assertTrue(
      events.any { e -> e.content?.parts?.any { it.text == "done from java model" } == true },
      "expected final model text",
    )
    // Tool adapter: the standalone Java tool ran.
    assertTrue(
      events.any { e ->
        e.content?.parts?.any { it.functionResponse?.name == "java_echo" } == true
      },
      "expected standalone tool to run",
    )
    // Toolset adapter: the Java toolset's tool ran.
    assertTrue(
      events.any { e ->
        e.content?.parts?.any { it.functionResponse?.name == "toolset_tool" } == true
      },
      "expected toolset tool to run",
    )
    // Plugin adapter: the Java plugin observed the run.
    assertTrue(plugin.beforeRunCount >= 1, "expected plugin beforeRun to fire")

    // Session-service adapter: the runner created and persisted the session through it.
    val key = KtSessionKey("app", "u", "s")
    val session = runner.sessionService.getSession(key)!!
    assertTrue(
      session.events.isNotEmpty(),
      "expected session persisted via adapted session service",
    )

    // Artifact-service adapter: save + load round-trip on the runner's adapted service.
    val version = runner.artifactService!!.saveArtifact(key, "note.txt", KtPart(text = "v1"))
    assertEquals(0, version, "the first save of a filename is version 0")
    val loaded = runner.artifactService!!.loadArtifact(key, "note.txt")
    assertEquals("v1", loaded?.text)

    // Memory-service adapter: index the run's text events (keyword search only handles text
    // parts), then keyword-search the model's reply.
    val textEvents =
      session.events.filter { e ->
        val parts = e.content?.parts
        parts != null && parts.isNotEmpty() && parts.all { !it.text.isNullOrEmpty() }
      }
    runner.memoryService!!.addSessionToMemory(session.copy(events = textEvents.toMutableList()))
    val hits = runner.memoryService!!.searchMemory("app", "u", "done")
    assertTrue(hits.memories.isNotEmpty(), "expected memory search to hit via adapted service")
  }

  @Test
  fun ktRunner_richGenerateContentConfigAndParts_crossToTheJavaModel() = runBlocking {
    val javaSessions = JavaInMemorySessionService()
    val javaArtifacts = JavaInMemoryArtifactService()
    val model =
      SequentialJavaModel(
        listOf(
          GenaiContent.builder()
            .role("model")
            .parts(
              GenaiPart.builder()
                .functionCall(
                  GenaiFunctionCall.builder()
                    .name("java_echo")
                    .args(mapOf("text" to "hi"))
                    .willContinue(false)
                    .partialArgs(
                      listOf(
                        GenaiPartialArg.builder()
                          .stringValue("hi")
                          .jsonPath("$.text")
                          .willContinue(false)
                          .build()
                      )
                    )
                    .build()
                )
                .build()
            )
            .build(),
          GenaiContent.builder()
            .role("model")
            .parts(
              GenaiPart.builder()
                .text("clip")
                .videoMetadata(
                  GenaiVideoMetadata.builder()
                    .startOffset(java.time.Duration.ofSeconds(1))
                    .endOffset(java.time.Duration.ofSeconds(2))
                    .fps(24.0)
                    .build()
                )
                .build()
            )
            .build(),
          modelText("done rich"),
        )
      )
    // Rich generation config so GenerateContentConfigCodec.toJava covers its parameter branches.
    val ktConfig =
      KtConfig(
        systemInstruction = KtContent.fromText("system", "be helpful"),
        temperature = 0.5f,
        topP = 0.9f,
        topK = 40,
        candidateCount = 1,
        maxOutputTokens = 256,
        stopSequences = listOf("STOP"),
        responseMimeType = "text/plain",
        responseSchema = KtSchema(type = KtType.STRING),
        labels = mapOf("env" to "test"),
        presencePenalty = 0.1f,
        frequencyPenalty = 0.2f,
        responseLogprobs = true,
        mediaResolution = KtMediaResolution.MEDIA_RESOLUTION_LOW,
        serviceTier = KtServiceTier.STANDARD,
        routingConfig =
          KtRoutingConfig(manualMode = KtManualRoutingMode(modelName = "router-model")),
        toolConfig =
          KtToolConfig(
            functionCallingConfig =
              KtFunctionCallingConfig(
                allowedFunctionNames = listOf("java_echo"),
                streamFunctionCallArguments = true,
              )
          ),
        safetySettings =
          listOf(
            KtSafetySetting(
              category = KtHarmCategory.HARM_CATEGORY_HATE_SPEECH,
              threshold = KtHarmBlockThreshold.BLOCK_ONLY_HIGH,
            )
          ),
        thinkingConfig =
          KtThinkingConfig(
            includeThoughts = true,
            thinkingBudget = 128,
            thinkingLevel = KtThinkingLevel.MEDIUM,
          ),
        tools =
          listOf(
            KtTool(googleSearch = KtGoogleSearch(excludeDomains = listOf("example.com"))),
            KtTool(googleMaps = KtGoogleMaps(enableWidget = true)),
            KtTool(urlContext = KtUrlContext()),
            KtTool(codeExecution = KtToolCodeExecution()),
            KtTool(
              retrieval =
                KtRetrieval(
                  vertexAiSearch =
                    KtVertexAISearch(
                      datastore = "ds",
                      engine = "eng",
                      filter = "f",
                      maxResults = 5,
                      dataStoreSpecs =
                        listOf(KtVertexAISearchDataStoreSpec(dataStore = "d", filter = "df")),
                    )
                )
            ),
            KtTool(
              retrieval =
                KtRetrieval(
                  vertexRagStore =
                    KtVertexRagStore(
                      ragCorpora = listOf("corpora/1"),
                      ragResources =
                        listOf(
                          KtVertexRagStoreRagResource(
                            ragCorpus = "corpora/2",
                            ragFileIds = listOf("f1"),
                          )
                        ),
                      similarityTopK = 3,
                      vectorDistanceThreshold = 0.7,
                    )
                )
            ),
          ),
      )
    // customMetadata rides on the LlmResponse and the engine does not copy it onto the event, so
    // a callback is the only place it is observable.
    val modelResponses = mutableListOf<KtLlmResponse>()
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        tools = listOf(JavaAdkToKt.asKtTool(JavaEchoTool())),
        generateContentConfig = ktConfig,
        afterModelCallbacks =
          listOf(
            KtAfterModelCallback { _, response ->
              modelResponses += response
              response
            }
          ),
      )
    val runner =
      KtInMemoryRunner(
        app = KtApp(appName = "app", rootAgent = agent),
        sessionService = JavaAdkToKt.asKtSessionService(javaSessions),
        artifactService = JavaAdkToKt.asKtArtifactService(javaArtifacts),
      )

    val events = runner.turn()
    assertTrue(events.isNotEmpty(), "expected the rich-config run to produce events")

    // GenerateContentConfigCodec: assert the fields actually crossed. Without this the whole codec
    // could be deleted and the run would still succeed.
    val javaConfig =
      assertNotNull(
        model.requests.first().config().getOrNull(),
        "the converted request should carry a generation config",
      )
    assertEquals(0.5f, javaConfig.temperature().getOrNull(), "temperature")
    assertEquals(0.9f, javaConfig.topP().getOrNull(), "topP")
    assertEquals(40.0f, javaConfig.topK().getOrNull(), "topK")
    assertEquals(256, javaConfig.maxOutputTokens().getOrNull(), "maxOutputTokens")
    assertEquals(listOf("STOP"), javaConfig.stopSequences().getOrNull(), "stopSequences")
    assertEquals("text/plain", javaConfig.responseMimeType().getOrNull(), "responseMimeType")
    assertEquals(mapOf("env" to "test"), javaConfig.labels().getOrNull(), "labels")
    assertEquals(0.1f, javaConfig.presencePenalty().getOrNull(), "presencePenalty")
    assertEquals(0.2f, javaConfig.frequencyPenalty().getOrNull(), "frequencyPenalty")
    assertEquals(true, javaConfig.responseLogprobs().getOrNull(), "responseLogprobs")
    assertTrue(
      javaConfig.systemInstruction().getOrNull() != null,
      "systemInstruction should cross as content",
    )
    // Enums are asserted on toString() (the wire value), not knownEnum(): knownEnum() matches
    // case-insensitively, so it would accept a wrongly-cased value. serviceTier is the one whose
    // wire form differs from its constant name.
    assertEquals(
      "STRING",
      javaConfig.responseSchema().getOrNull()?.type()?.getOrNull()?.toString(),
      "responseSchema",
    )
    assertEquals(
      "MEDIA_RESOLUTION_LOW",
      javaConfig.mediaResolution().getOrNull()?.toString(),
      "mediaResolution",
    )
    assertEquals("standard", javaConfig.serviceTier().getOrNull()?.toString(), "serviceTier")
    assertEquals(
      "router-model",
      javaConfig.routingConfig().getOrNull()?.manualMode()?.getOrNull()?.modelName()?.getOrNull(),
      "routingConfig manual model",
    )
    val functionCalling =
      assertNotNull(
        javaConfig.toolConfig().getOrNull()?.functionCallingConfig()?.getOrNull(),
        "toolConfig functionCallingConfig",
      )
    assertEquals(
      listOf("java_echo"),
      functionCalling.allowedFunctionNames().getOrNull(),
      "allowedFunctionNames",
    )
    assertEquals(
      true,
      functionCalling.streamFunctionCallArguments().getOrNull(),
      "streamFunctionCallArguments",
    )
    val safetySetting =
      assertNotNull(javaConfig.safetySettings().getOrNull()?.singleOrNull(), "safetySettings")
    assertEquals(
      "HARM_CATEGORY_HATE_SPEECH",
      safetySetting.category().getOrNull()?.toString(),
      "safetySetting category",
    )
    assertEquals(
      "BLOCK_ONLY_HIGH",
      safetySetting.threshold().getOrNull()?.toString(),
      "safetySetting threshold",
    )
    val thinking = assertNotNull(javaConfig.thinkingConfig().getOrNull(), "thinkingConfig")
    assertEquals(true, thinking.includeThoughts().getOrNull(), "includeThoughts")
    assertEquals(128, thinking.thinkingBudget().getOrNull(), "thinkingBudget")
    assertEquals("MEDIUM", thinking.thinkingLevel().getOrNull()?.toString(), "thinkingLevel")

    // The six built-in tool kinds: toolToJava / retrievalToJava / vertexRagStoreToJava.
    val javaTools = assertNotNull(javaConfig.tools().getOrNull(), "tools")
    assertEquals(
      listOf("example.com"),
      javaTools
        .firstNotNullOfOrNull { it.googleSearch().getOrNull() }
        ?.excludeDomains()
        ?.getOrNull(),
      "googleSearch excludeDomains",
    )
    assertEquals(
      true,
      javaTools.firstNotNullOfOrNull { it.googleMaps().getOrNull() }?.enableWidget()?.getOrNull(),
      "googleMaps enableWidget",
    )
    assertTrue(
      javaTools.any { it.urlContext().getOrNull() != null },
      "urlContext should cross as a tool",
    )
    assertEquals(
      1,
      javaTools.count { it.codeExecution().isPresent },
      "codeExecution should cross as exactly one tool",
    )
    val vertexSearch =
      assertNotNull(
        javaTools.firstNotNullOfOrNull {
          it.retrieval().getOrNull()?.vertexAiSearch()?.getOrNull()
        },
        "vertexAiSearch retrieval",
      )
    assertEquals("ds", vertexSearch.datastore().getOrNull(), "vertexAiSearch datastore")
    assertEquals("eng", vertexSearch.engine().getOrNull(), "vertexAiSearch engine")
    assertEquals("f", vertexSearch.filter().getOrNull(), "vertexAiSearch filter")
    assertEquals(5, vertexSearch.maxResults().getOrNull(), "vertexAiSearch maxResults")
    assertEquals(
      listOf("d" to "df"),
      vertexSearch.dataStoreSpecs().getOrNull()?.map {
        it.dataStore().getOrNull() to it.filter().getOrNull()
      },
      "vertexAiSearch dataStoreSpecs",
    )
    val ragStore =
      assertNotNull(
        javaTools.firstNotNullOfOrNull {
          it.retrieval().getOrNull()?.vertexRagStore()?.getOrNull()
        },
        "vertexRagStore retrieval",
      )
    assertEquals(listOf("corpora/1"), ragStore.ragCorpora().getOrNull(), "ragCorpora")
    assertEquals(
      listOf("corpora/2" to listOf("f1")),
      ragStore.ragResources().getOrNull()?.map {
        it.ragCorpus().getOrNull() to it.ragFileIds().getOrNull()
      },
      "ragResources",
    )
    assertEquals(3, ragStore.similarityTopK().getOrNull(), "similarityTopK")
    assertEquals(0.7, ragStore.vectorDistanceThreshold().getOrNull(), "vectorDistanceThreshold")

    // LlmResponseCodec / UsageMetadataCodec: the model attaches both to every turn.
    val usage = assertNotNull(events.firstNotNullOfOrNull { it.usageMetadata }, "usageMetadata")
    assertEquals(8, usage.totalTokenCount, "totalTokenCount")
    assertEquals(3, usage.promptTokenCount, "promptTokenCount")
    assertEquals("ON_DEMAND", usage.trafficType, "trafficType")
    assertEquals(
      listOf(1),
      usage.toolUsePromptTokensDetails?.map { it.tokenCount },
      "toolUsePromptTokensDetails",
    )
    assertTrue(
      events.any { it.finishReason != null },
      "finishReason should cross via LlmResponseCodec",
    )

    // PartCodec: the rich parts the model produced must be readable on the Kotlin side, and the
    // partial args must convert back for the next request.
    val partialArg =
      assertNotNull(
        events.firstNotNullOfOrNull { e ->
          e.content?.parts?.firstNotNullOfOrNull { it.functionCall?.partialArgs?.firstOrNull() }
        },
        "partialArgs should cross to the Kotlin side",
      )
    assertEquals("hi", (partialArg.value as? KtPartialArgValue.StringValue)?.value, "partialArg")
    assertEquals("$.text", partialArg.jsonPath, "partialArg jsonPath")
    val video =
      assertNotNull(
        events.firstNotNullOfOrNull { e ->
          e.content?.parts?.firstNotNullOfOrNull { it.videoMetadata }
        },
        "videoMetadata should cross to the Kotlin side",
      )
    assertEquals(1.seconds, video.startOffset, "videoMetadata startOffset")
    assertEquals(2.seconds, video.endOffset, "videoMetadata endOffset")
    assertEquals(24.0, video.fps, "videoMetadata fps")
    val expectedCustomMetadata: Map<String, Any> = mapOf("tag" to "v1", "score" to 0.5f)
    assertEquals(
      expectedCustomMetadata,
      modelResponses.firstNotNullOfOrNull { it.customMetadata?.takeIf { m -> m.isNotEmpty() } },
      "customMetadata should cross to the Kotlin side",
    )
    // toJava: the partial args survive back into the history the Java model is handed.
    assertEquals(
      "hi",
      model.requests
        .last()
        .contents()
        .firstNotNullOfOrNull { c ->
          c.parts().getOrNull().orEmpty().firstNotNullOfOrNull { part ->
            part.functionCall().getOrNull()?.partialArgs()?.getOrNull()?.firstOrNull()
          }
        }
        ?.stringValue()
        ?.getOrNull(),
      "partialArgs should convert back for the Java request",
    )
  }

  @Test
  fun ktRunner_artifactServiceApis_throughTheAdapter() = runBlocking {
    val javaArtifacts = JavaInMemoryArtifactService()
    val runner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(
            name = "a",
            model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
          ),
        appName = "app",
        artifactService = JavaAdkToKt.asKtArtifactService(javaArtifacts),
      )
    val key = KtSessionKey("app", "u", "s")
    val artifacts = runner.artifactService!!

    // PartCodec inlineData and fileData both round-trip through the adapted service.
    assertEquals(
      0,
      artifacts.saveArtifact(
        key,
        "img.png",
        KtPart(inlineData = KtBlob(mimeType = "image/png", data = byteArrayOf(1, 2, 3))),
      ),
      "the first save of a filename is version 0",
    )
    assertEquals(
      0,
      artifacts.saveArtifact(
        key,
        "doc.txt",
        KtPart(fileData = KtFileData(fileUri = "gs://b/doc.txt", mimeType = "text/plain")),
      ),
      "the first save of a filename is version 0",
    )
    val loadedInline = assertNotNull(artifacts.loadArtifact(key, "img.png"), "inlineData artifact")
    assertEquals("image/png", loadedInline.inlineData?.mimeType, "inlineData mimeType")
    assertContentEquals(byteArrayOf(1, 2, 3), loadedInline.inlineData?.data, "inlineData bytes")
    val loadedFile = assertNotNull(artifacts.loadArtifact(key, "doc.txt"), "fileData artifact")
    assertEquals("gs://b/doc.txt", loadedFile.fileData?.fileUri, "fileData fileUri")
    assertEquals("text/plain", loadedFile.fileData?.mimeType, "fileData mimeType")

    assertTrue(artifacts.listArtifactKeys(key).contains("img.png"), "listArtifactKeys")
    assertTrue(artifacts.listVersions(key, "img.png").isNotEmpty(), "listVersions")
    artifacts.deleteArtifact(key, "img.png")
    assertTrue(
      !artifacts.listArtifactKeys(key).contains("img.png"),
      "a deleted artifact should be gone from the adapted service",
    )
  }

  @Test
  fun ktRunner_sessionServiceApis_throughTheAdapter() = runBlocking {
    val javaSessions = JavaInMemorySessionService()
    val runner =
      KtInMemoryRunner(
        agent =
          KtLlmAgent(
            name = "a",
            model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
          ),
        appName = "app",
        sessionService = JavaAdkToKt.asKtSessionService(javaSessions),
      )
    val key = KtSessionKey("app", "u", "s")

    runner.turn()

    assertTrue(runner.sessionService.listSessions("app", "u").sessions.isNotEmpty(), "listSessions")
    assertNotNull(
      runner.sessionService.getSession(key, KtGetSessionConfig(numRecentEvents = 1)),
      "getSession with a config",
    )
    assertTrue(
      runner.sessionService.listEvents(key).events.isNotEmpty(),
      "listEvents should return the run's events through the adapted service",
    )
    runner.sessionService.deleteSession(key)
    assertTrue(
      runner.sessionService.getSession(key) == null,
      "a deleted session should be gone from the adapted service",
    )
  }

  @Test
  fun ktRunner_runsMultipleTurns_accumulatingHistory() = runBlocking {
    // Records how many contents (history) the Java model sees on each turn.
    val requestContentSizes = mutableListOf<Int>()
    val model =
      object : JavaBaseLlm("java-model") {
        private var step = 0

        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> {
          requestContentSizes.add(llmRequest.contents().size)
          return Flowable.just(
            JavaLlmResponse.builder().content(modelText("reply ${++step}")).build()
          )
        }

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }
    val runner =
      KtInMemoryRunner(KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model)), "app")

    val turn1 = runner.turn("first")
    val turn2 = runner.turn("second")
    val turn3 = runner.turn("third")

    assertTrue(turn1.any { e -> e.content?.parts?.any { it.text == "reply 1" } == true })
    assertTrue(turn2.any { e -> e.content?.parts?.any { it.text == "reply 2" } == true })
    assertTrue(turn3.any { e -> e.content?.parts?.any { it.text == "reply 3" } == true })

    // Each turn's request carries the history accumulated from prior turns (read back through the
    // session service and converted by ContentCodec / EventCodec).
    assertEquals(3, requestContentSizes.size)
    assertTrue(requestContentSizes[1] > requestContentSizes[0], "turn 2 should see more history")
    assertTrue(requestContentSizes[2] > requestContentSizes[1], "turn 3 should see more history")

    // All three turns' events are persisted on the one session.
    val session = runner.sessionService.getSession(KtSessionKey("app", "u", "s"))!!
    assertTrue(session.events.size >= 6, "expected user+model events across 3 turns")
  }

  @Test
  fun ktRunner_javaToolConfirmation_requestAndResume() = runBlocking {
    val model =
      SequentialJavaModel(
        listOf(modelFunctionCall("java_confirm", emptyMap()), modelText("confirmed done"))
      )
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        tools = listOf(JavaAdkToKt.asKtTool(JavaConfirmTool())),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    // Turn 1: the model calls the gated Java tool; it calls requestConfirmation(), so JavaToolToKt
    // copies the request onto the Kotlin actions and the engine emits an adk_request_confirmation
    // call and pauses.
    val turn1 = runner.turn()
    val confirmationId =
      turn1
        .flatMap { it.content?.parts.orEmpty() }
        .mapNotNull { it.functionCall }
        .firstOrNull { it.name == "adk_request_confirmation" }
        ?.id
    assertTrue(confirmationId != null, "turn 1 should emit an adk_request_confirmation call")

    // Turn 2: resume by sending the user's approval as a function response to that call.
    val turn2 =
      runner
        .runAsync(
          userId = "u",
          sessionId = "s",
          newMessage =
            KtContent(
              role = "user",
              parts =
                listOf(
                  KtPart(
                    functionResponse =
                      KtFunctionResponse(
                        name = "adk_request_confirmation",
                        id = confirmationId,
                        response = mapOf("confirmed" to true),
                      )
                  )
                ),
            ),
        )
        .toList()

    // On resume, ktToolContextToJava carries the confirmation to the Java tool (via
    // ToolConfirmationCodec.toJava), so it proceeds and reports "confirmed".
    val confirmResponse =
      turn2
        .flatMap { it.content?.parts.orEmpty() }
        .mapNotNull { it.functionResponse }
        .firstOrNull { it.name == "java_confirm" }
    assertEquals("confirmed", confirmResponse?.response?.get("status"))
  }

  @Test
  fun ktRunner_javaToolMutatingLiveActions_propagatesControlFlow() = runBlocking {
    // The tool transfers to this sub-agent; its reply proves transferToAgent propagated live.
    val subAgent =
      KtLlmAgent(
        name = "b",
        model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("transferred reply")))),
      )
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("java_control_flow", emptyMap()), modelText("a-final"))
            )
          ),
        tools = listOf(JavaAdkToKt.asKtTool(JavaControlFlowTool())),
        subAgents = listOf(subAgent),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    // The Java tool mutated toolContext.actions() in place; the live KtEventActionsToJavaView must
    // carry every control-flow signal onto the Kotlin function-response event.
    val actionEvent = events.firstOrNull { it.actions.transferToAgent == "b" }
    assertTrue(
      actionEvent != null,
      "expected a function-response event carrying the tool's actions",
    )
    assertTrue(actionEvent.actions.escalate, "escalate should propagate")
    assertTrue(actionEvent.actions.skipSummarization, "skipSummarization should propagate")
    assertTrue(actionEvent.actions.endOfAgent, "endOfAgent should propagate")

    // The transfer executed (findAgent("b") + ran it), confirming transferToAgent took effect.
    assertTrue(
      events.any { e -> e.content?.parts?.any { it.text == "transferred reply" } == true },
      "expected the transferred-to agent to run",
    )
  }

  @Test
  fun ktRunner_receivesGroundingFromJavaModel() = runBlocking {
    val grounding =
      GenaiGroundingMetadata.builder()
        .webSearchQueries(listOf("adk kotlin"))
        .retrievalQueries(listOf("adk kotlin retrieval"))
        .groundingChunks(
          listOf(
            GenaiGroundingChunk.builder()
              .web(GenaiGroundingChunkWeb.builder().uri("https://x.test").domain("x.test").build())
              .build(),
            GenaiGroundingChunk.builder()
              .retrievedContext(
                GenaiGroundingChunkRetrievedContext.builder().uri("gs://c").text("ctx").build()
              )
              .build(),
          )
        )
        .groundingSupports(
          listOf(
            GenaiGroundingSupport.builder()
              .segment(GenaiSegment.builder().startIndex(0).endIndex(5).text("hello").build())
              .groundingChunkIndices(listOf(0))
              .confidenceScores(listOf(0.9f))
              .build()
          )
        )
        .searchEntryPoint(GenaiSearchEntryPoint.builder().renderedContent("<div/>").build())
        .retrievalMetadata(
          GenaiRetrievalMetadata.builder().googleSearchDynamicRetrievalScore(0.5f).build()
        )
        .build()
    val model =
      object : JavaBaseLlm("java-model") {
        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> =
          Flowable.just(
            JavaLlmResponse.builder()
              .content(modelText("grounded"))
              .groundingMetadata(grounding)
              .build()
          )

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }
    // The engine does not re-surface a response's grounding on the emitted event, so capture it in
    // a bridged Java plugin's afterModel instead: that hands the plugin the Kotlin response
    // converted back to Java, exercising GroundingMetadataCodec in both directions.
    val seen = AtomicReference<GenaiGroundingMetadata>()
    val capturingPlugin =
      object : JavaBasePlugin("grounding-capture") {
        override fun afterModelCallback(
          callbackContext: JavaCallbackContext,
          llmResponse: JavaLlmResponse,
        ): Maybe<JavaLlmResponse> {
          llmResponse.groundingMetadata().ifPresent { seen.set(it) }
          return Maybe.empty()
        }
      }
    val runner =
      KtInMemoryRunner(
        KtApp(
          appName = "app",
          rootAgent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model)),
          plugins = listOf(JavaAdkToKt.asKtPlugin(capturingPlugin)),
        )
      )

    val events = runner.turn()

    assertTrue(
      events.any { e -> e.content?.parts?.any { it.text == "grounded" } == true },
      "expected the grounded model reply",
    )

    // GroundingMetadataCodec: assert the payload survived, not merely that nothing threw.
    val g = assertNotNull(seen.get(), "the bridged plugin should see the grounding metadata")
    assertEquals(listOf("adk kotlin"), g.webSearchQueries().getOrNull(), "webSearchQueries")
    assertEquals(
      listOf("adk kotlin retrieval"),
      g.retrievalQueries().getOrNull(),
      "retrievalQueries",
    )
    val chunks = assertNotNull(g.groundingChunks().getOrNull(), "groundingChunks")
    assertEquals("https://x.test", chunks[0].web().getOrNull()?.uri()?.getOrNull(), "web chunk uri")
    assertEquals(
      "ctx",
      chunks[1].retrievedContext().getOrNull()?.text()?.getOrNull(),
      "retrieved-context chunk text",
    )
    val support = assertNotNull(g.groundingSupports().getOrNull()?.firstOrNull(), "support")
    assertEquals("hello", support.segment().getOrNull()?.text()?.getOrNull(), "segment text")
    assertEquals(listOf(0), support.groundingChunkIndices().getOrNull(), "chunk indices")
    assertEquals(
      "<div/>",
      g.searchEntryPoint().getOrNull()?.renderedContent()?.getOrNull(),
      "searchEntryPoint",
    )
  }

  @Test
  fun ktRunner_bridgedPluginReturningTheResponse_keepsItsCacheMetadata() = runBlocking {
    // The event keeps the response's cache metadata; the next turn finds its cache there.
    val model =
      object : JavaBaseLlm("java-model") {
        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> =
          Flowable.just(
            JavaLlmResponse.builder()
              .content(modelText("cached"))
              .cacheMetadata(
                JavaCacheMetadata.builder().fingerprint("abc").contentsCount(2).build()
              )
              .build()
          )

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }
    // Returning the response sends it through LlmResponseCodec to Java and back.
    val passthrough =
      object : JavaBasePlugin("passthrough") {
        override fun afterModelCallback(
          callbackContext: JavaCallbackContext,
          llmResponse: JavaLlmResponse,
        ): Maybe<JavaLlmResponse> = Maybe.just(llmResponse)
      }
    val runner =
      KtInMemoryRunner(
        KtApp(
          appName = "app",
          rootAgent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model)),
          plugins = listOf(JavaAdkToKt.asKtPlugin(passthrough)),
        )
      )

    val events = runner.turn()

    assertEquals(
      KtCacheMetadata(fingerprint = "abc", contentsCount = 2),
      events.single { it.author == "a" }.cacheMetadata,
    )
  }

  @Test
  fun ktRunner_bridgedNoOpPlugin_preservesAgentTransfer() = runBlocking {
    // Regression: bridging any Java plugin must not drop the request's Kotlin-only toolsDict in
    // beforeModel, or the request-scoped transfer_to_agent tool disappears and transfer breaks.
    val subAgent =
      KtLlmAgent(
        name = "b",
        model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("transferred reply")))),
      )
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(
                modelFunctionCall("transfer_to_agent", mapOf("agent_name" to "b")),
                modelText("a-final"),
              )
            )
          ),
        subAgents = listOf(subAgent),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(CountingJavaPlugin())),
          )
      )

    val events = runner.turn()

    assertTrue(
      events.any { e -> e.content?.parts?.any { it.text == "transferred reply" } == true },
      "transfer_to_agent should still work when a Java plugin is bridged",
    )
  }

  @Test
  fun ktRunner_javaToolStateRemoval_appliesDeletion() = runBlocking {
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("java_state_mutator", emptyMap()), modelText("done"))
            )
          ),
        tools = listOf(JavaAdkToKt.asKtTool(JavaStateMutatingTool())),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    // The tool's removal writes the Java sentinel into the live delta; it must be translated to the
    // Kotlin one so the engine deletes the key rather than persisting a foreign sentinel.
    val deltaEvent = events.firstOrNull { it.actions.stateDelta.containsKey("gone") }
    assertTrue(deltaEvent != null, "expected an event carrying the tool's state delta")
    assertTrue(
      deltaEvent.actions.stateDelta["gone"] === KtState.REMOVED,
      "the Java removal sentinel should be translated to the Kotlin State.REMOVED",
    )

    val session = runner.sessionService.getSession(KtSessionKey("app", "u", "s"))!!
    assertEquals("yes", session.state["kept"], "a kept key should persist")
    assertTrue(!session.state.containsKey("gone"), "a removed key should not be in state")
  }

  @Test
  fun ktRunner_forwardsCachedContentToJavaModel() = runBlocking {
    // Regression: GenerateContentConfig.cachedContent must reach the Java model so context caching
    // is not silently disabled.
    var receivedCachedContent: String? = null
    val model =
      object : JavaBaseLlm("java-model") {
        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> {
          receivedCachedContent = llmRequest.config().getOrNull()?.cachedContent()?.getOrNull()
          return Flowable.just(JavaLlmResponse.builder().content(modelText("hi")).build())
        }

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        generateContentConfig = KtConfig(cachedContent = "cachedContents/abc"),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    runner.turn()

    assertEquals("cachedContents/abc", receivedCachedContent)
  }

  @Test
  fun ktArtifactService_saveAndReloadArtifact_roundTrips() = runBlocking {
    val service = JavaAdkToKt.asKtArtifactService(JavaInMemoryArtifactService())
    val key = KtSessionKey("app", "u", "s")

    val reloaded = service.saveAndReloadArtifact(key, "note.txt", KtPart(text = "v1"))

    assertEquals("v1", reloaded.text)
  }

  @Test
  fun ktRunner_preservesThoughtOnlyPartRoundTrip() = runBlocking {
    // A model response part carrying ONLY a thoughtSignature (no text/functionCall) must survive
    // both directions: Java model -> Kotlin event (fromJava) and Kotlin history -> Java request
    // (toJava). Dropping it breaks Gemini thinking continuity.
    val requests = mutableListOf<JavaLlmRequest>()
    val model =
      object : JavaBaseLlm("java-model") {
        private var step = 0

        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> {
          requests += llmRequest
          val content =
            if (step++ == 0)
              GenaiContent.builder()
                .role("model")
                .parts(
                  listOf(
                    GenaiPart.builder().thought(true).thoughtSignature("sig".toByteArray()).build(),
                    GenaiPart.builder()
                      .functionCall(
                        GenaiFunctionCall.builder().name("java_echo").args(emptyMap()).build()
                      )
                      .build(),
                  )
                )
                .build()
            else modelText("done")
          return Flowable.just(JavaLlmResponse.builder().content(content).build())
        }

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }
    val agent =
      KtLlmAgent(
        name = "a",
        model = JavaAdkToKt.asKtModel(model),
        tools = listOf(JavaAdkToKt.asKtTool(JavaEchoTool())),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    // fromJava: the thought-only part survives onto the emitted model event.
    assertTrue(
      events.any { e -> e.content?.parts?.any { it.thoughtSignature != null } == true },
      "thought-only part should survive Java model -> Kotlin event",
    )
    // toJava: the thought-only part survives in the history sent back on the next turn.
    assertTrue(
      requests.last().contents().any { c ->
        c.parts().getOrNull().orEmpty().any { it.thoughtSignature().isPresent }
      },
      "thought-only part should survive Kotlin history -> Java request",
    )
  }

  @Test
  fun ktRunner_javaToolReadsAgentName() = runBlocking {
    // A Java tool reading ToolContext.agentName() must not NPE: the tool-path invocation-context
    // view wires the agent.
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("java_agent_name", emptyMap()), modelText("done"))
            )
          ),
        tools = listOf(JavaAdkToKt.asKtTool(JavaAgentNameTool())),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    val response =
      events
        .flatMap { it.content?.parts.orEmpty() }
        .mapNotNull { it.functionResponse }
        .firstOrNull { it.name == "java_agent_name" }
    assertEquals("a", response?.response?.get("agent"))
  }

  @Test
  fun ktRunner_pluginAfterToolStateRemoval_appliesDeletion() = runBlocking {
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("java_echo", mapOf("text" to "hi")), modelText("done"))
            )
          ),
        tools = listOf(JavaAdkToKt.asKtTool(JavaEchoTool())),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(ToolStateRemovingPlugin())),
          )
      )

    runner.turn()

    // The plugin's afterTool removal writes the Java sentinel into the live delta; it must be
    // translated so the engine deletes the key rather than persisting a foreign sentinel.
    val session = runner.sessionService.getSession(KtSessionKey("app", "u", "s"))!!
    assertEquals("yes", session.state["kept3"], "a kept key should persist")
    assertTrue(
      !session.state.containsKey("gone3"),
      "a key removed in a plugin afterTool callback should not be in state",
    )
  }

  @Test
  fun ktRunner_javaToolSeesLiveSession_heldAcrossSteps() = runBlocking {
    // A Java tool HOLDS the Session from step 1 and re-reads it in step 2. Being a live view it
    // must reflect events and state added since; ReadonlyContext memoizes over it, so a
    // re-projected snapshot would go stale.
    val held = AtomicReference<JavaSession?>(null)
    val eventsAtHold = AtomicInteger(-1)

    val holdTool =
      object : JavaBaseTool("hold_session", "captures the session") {
        override fun declaration(): Optional<GenaiFunctionDeclaration> =
          Optional.of(GenaiFunctionDeclaration.builder().name("hold_session").build())

        @JvmSuppressWildcards
        override fun runAsync(
          args: Map<String, Any>,
          toolContext: JavaToolContext,
        ): Single<Map<String, Any>> {
          val session = toolContext.invocationContext().session()
          held.set(session)
          eventsAtHold.set(session.events().size)
          toolContext.state()["color"] = "teal"
          return Single.just(mapOf("ok" to true))
        }
      }
    val readHeldTool =
      object : JavaBaseTool("read_held", "reads the held session") {
        override fun declaration(): Optional<GenaiFunctionDeclaration> =
          Optional.of(GenaiFunctionDeclaration.builder().name("read_held").build())

        @JvmSuppressWildcards
        override fun runAsync(
          args: Map<String, Any>,
          toolContext: JavaToolContext,
        ): Single<Map<String, Any>> {
          val session = held.get() ?: return Single.just(mapOf("error" to "nothing held"))
          return Single.just(
            mapOf(
              "grew" to (session.events().size > eventsAtHold.get()),
              "color" to (session.state()["color"] ?: "MISSING"),
            )
          )
        }
      }

    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(
                modelFunctionCall("hold_session", emptyMap()),
                modelFunctionCall("read_held", emptyMap()),
                modelText("done"),
              )
            )
          ),
        tools = JavaAdkToKt.asKtTools(listOf(holdTool, readHeldTool)),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    val response =
      events
        .flatMap { it.content?.parts.orEmpty() }
        .mapNotNull { it.functionResponse }
        .firstOrNull { it.name == "read_held" }
        ?.response
    assertEquals(true, response?.get("grew"), "a held Session's events() must grow in place")
    assertEquals(
      "teal",
      response?.get("color"),
      "a held Session's state() must reflect a value set after it was captured",
    )
  }

  @Test
  fun ktRunner_javaToolDrivesNativeKotlinServices_throughItsInvocationContext() = runBlocking {
    // The primary one-way scenario: keep the Kotlin services, adapt only the Java tool. Because
    // nothing here is an adapted Java service, ServiceAdapters cannot unwrap, so the tool really
    // goes through KtSessionServiceToJava / KtArtifactServiceToJava / KtMemoryServiceToJava.
    val observed = ConcurrentHashMap<String, Any>()
    val serviceTool =
      object : JavaBaseTool("use_services", "drives the engine's services from Java") {
        override fun declaration(): Optional<GenaiFunctionDeclaration> =
          Optional.of(GenaiFunctionDeclaration.builder().name("use_services").build())

        @JvmSuppressWildcards
        override fun runAsync(
          args: Map<String, Any>,
          toolContext: JavaToolContext,
        ): Single<Map<String, Any>> {
          val ic = toolContext.invocationContext()
          val artifacts = ic.artifactService()
          val sessions = ic.sessionService()

          // KtArtifactServiceToJava: save -> load -> list -> versions.
          val version =
            artifacts
              .saveArtifact("app", "u", "s", "note.txt", GenaiPart.fromText("v1"))
              .blockingGet()
          observed["version"] = version
          observed["loaded"] =
            artifacts.loadArtifact("app", "u", "s", "note.txt").blockingGet()?.text()?.orElse("")
              ?: ""
          observed["keys"] = artifacts.listArtifactKeys("app", "u", "s").blockingGet().filenames()
          observed["versions"] = artifacts.listVersions("app", "u", "s", "note.txt").blockingGet()

          // KtSessionServiceToJava: getSession, then appendEvent on that snapshot.
          val javaSession = sessions.getSession("app", "u", "s", Optional.empty()).blockingGet()!!
          val eventsBefore = javaSession.events().size
          val appended =
            sessions
              .appendEvent(
                javaSession,
                JavaEvent.builder()
                  .id(JavaEvent.generateEventId())
                  .invocationId(ic.invocationId())
                  .author("use_services")
                  .content(GenaiContent.fromParts(GenaiPart.fromText("from the java tool")))
                  .build(),
              )
              .blockingGet()
          observed["appended_author"] = appended.author()
          // appendEvent mutates the caller's Java session in place.
          observed["events_grew"] = javaSession.events().size > eventsBefore
          observed["sessions"] = sessions.listSessions("app", "u").blockingGet().sessions().size

          // KtMemoryServiceToJava: add then search.
          ic.memoryService().addSessionToMemory(javaSession).blockingAwait()
          observed["memories"] =
            ic.memoryService().searchMemory("app", "u", "java").blockingGet().memories().size
          return Single.just(mapOf("ok" to true))
        }
      }

    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("use_services", emptyMap()), modelText("done"))
            )
          ),
        tools = listOf(JavaAdkToKt.asKtTool(serviceTool)),
      )
    // Native Kotlin services throughout: this is what makes the Kt -> Java adapters reachable.
    val runner = KtInMemoryRunner(agent, appName = "app")

    runner.turn()

    assertEquals(0, observed["version"], "first save of a filename is version 0")
    assertEquals("v1", observed["loaded"], "load must return what save stored")
    assertEquals(listOf("note.txt"), observed["keys"], "listArtifactKeys")
    assertEquals(listOf(0), observed["versions"], "listVersions")
    assertEquals(true, observed["events_grew"], "appendEvent must update the session in place")
    assertEquals(1, observed["sessions"], "listSessions")
    assertEquals(1, observed["memories"], "searchMemory should hit the appended text")
  }

  /**
   * Java tool that appends a note through `ic.sessionService()` with `ic.session()` and records
   * what that live session reflects immediately after the append.
   */
  private class AppendNoteJavaTool(name: String = "append_note") :
    JavaBaseTool(name, "appends a note through the live session") {
    val observed = ConcurrentHashMap<String, Any>()

    override fun declaration(): Optional<GenaiFunctionDeclaration> =
      Optional.of(GenaiFunctionDeclaration.builder().name(name()).build())

    @JvmSuppressWildcards
    override fun runAsync(
      args: Map<String, Any>,
      toolContext: JavaToolContext,
    ): Single<Map<String, Any>> {
      val ic = toolContext.invocationContext()
      val live = ic.session()
      val before = live.events().size
      // Pick a time after anything in the session, so a lastUpdateTime refresh is observable.
      val eventTime = live.lastUpdateTime().plusSeconds(1)
      val unused =
        ic
          .sessionService()
          .appendEvent(
            live,
            JavaEvent.builder()
              .id(JavaEvent.generateEventId())
              .invocationId(ic.invocationId())
              .author(name())
              .timestamp(eventTime.toEpochMilli())
              .content(GenaiContent.fromParts(GenaiPart.fromText("appended note")))
              .actions(
                JavaEventActions.builder()
                  .stateDelta(mutableMapOf<String, Any>("note" to "kept", "temp:scratch" to "t"))
                  .build()
              )
              .build(),
          )
          .blockingGet()
      observed["grew_by"] = live.events().size - before
      observed["note"] = live.state()["note"] ?: "MISSING"
      observed["temp"] = live.state()["temp:scratch"] ?: "MISSING"
      observed["event_time"] = eventTime
      observed["last_update_time"] = live.lastUpdateTime()
      return Single.just(mapOf("ok" to true))
    }
  }

  private fun appendNoteAgent(tool: AppendNoteJavaTool) =
    KtLlmAgent(
      name = "a",
      model =
        JavaAdkToKt.asKtModel(
          SequentialJavaModel(listOf(modelFunctionCall(tool.name(), emptyMap()), modelText("done")))
        ),
      tools = listOf(JavaAdkToKt.asKtTool(tool)),
    )

  @Test
  fun ktRunner_javaToolAppendsThroughItsLiveSession_invocationSeesTheEvent() = runBlocking {
    // The append must reach the running session itself, not a converted copy of it.
    val tool = AppendNoteJavaTool()
    val runner = KtInMemoryRunner(appendNoteAgent(tool), appName = "app")

    runner.turn()

    assertEquals(1, tool.observed["grew_by"], "the live session's events() must include the event")
    assertEquals("kept", tool.observed["note"], "the live session's state() must include its delta")
    assertEquals(
      tool.observed["event_time"],
      tool.observed["last_update_time"],
      "the live session's lastUpdateTime must follow the append",
    )
    // Older Kotlin releases drop temp: keys, so expect what a Kotlin caller gets.
    val kotlinCaller = runner.sessionService.createSession(KtSessionKey("app", "u", "kotlin"))
    val unused =
      runner.sessionService.appendEvent(
        kotlinCaller,
        KtEvent(
          author = "a",
          actions = KtEventActions(stateDelta = mutableMapOf<String, Any>("temp:scratch" to "t")),
        ),
      )
    assertEquals(
      kotlinCaller.state["temp:scratch"] ?: "MISSING",
      tool.observed["temp"],
      "the live session's state() must match what the Kotlin service gives a Kotlin caller",
    )
    val stored = runner.sessionService.getSession(KtSessionKey("app", "u", "s"))!!
    assertEquals(1, stored.events.count { it.author == "append_note" }, "stored exactly once")
  }

  @Test
  fun ktRunner_onAJavaSessionService_liveSessionAppend_reachesRunningSessionAndStore() =
    runBlocking {
      // A Java session service appends to the live view in place, so the view must support add.
      val javaSessions = JavaInMemorySessionService()
      val tool = AppendNoteJavaTool()
      val runner =
        KtInMemoryRunner(
          appendNoteAgent(tool),
          appName = "app",
          sessionService = JavaAdkToKt.asKtSessionService(javaSessions),
        )

      runner.turn()

      assertEquals(
        1,
        tool.observed["grew_by"],
        "the live session's events() must include the event",
      )
      assertEquals(
        "kept",
        tool.observed["note"],
        "the live session's state() must include its delta",
      )
      val stored = javaSessions.getSession("app", "u", "s", Optional.empty()).blockingGet()!!
      assertEquals(1, stored.events().count { it.author() == "append_note" }, "stored exactly once")
      assertEquals("kept", stored.state()["note"], "the delta is persisted")
    }

  @Test
  fun ktRunner_staleCheckingKtService_javaToolLiveAppend_runnerAppendsStillAccepted() =
    runBlocking {
      // Appending through the view alone would leave the running session's lastUpdateTime stale.
      val delegate = KtInMemorySessionService()
      val rejected = AtomicInteger()
      val staleChecking =
        object : KtSessionService by delegate {
          override suspend fun appendEvent(session: KtSession, event: KtEvent): KtEvent {
            if (!event.partial) {
              val stored = delegate.getSession(session.key)
              if (stored != null && stored.lastUpdateTime != session.lastUpdateTime) {
                rejected.incrementAndGet()
                error("stale session")
              }
            }
            return delegate.appendEvent(session, event)
          }
        }
      val tool = AppendNoteJavaTool()
      val runner =
        KtInMemoryRunner(appendNoteAgent(tool), appName = "app", sessionService = staleChecking)

      runner.turn()

      assertEquals(0, rejected.get(), "no append may be rejected as stale")
      assertEquals(
        1,
        tool.observed["grew_by"],
        "the live session's events() must include the event",
      )
      val stored = delegate.getSession(KtSessionKey("app", "u", "s"))!!
      assertEquals(1, stored.events.count { it.author == "append_note" }, "stored exactly once")
    }

  /**
   * Runs two turns of parallel and repeated Java tool appends on [sessionService], then asserts
   * that each append lands exactly once in the live session and the store, with no doubled events.
   */
  private suspend fun assertJavaAppendsLandOnce(sessionService: KtSessionService) {
    data class EventIdAndAuthor(val id: String, val author: String)
    val liveEvents = CopyOnWriteArrayList<List<EventIdAndAuthor>>()
    val probe =
      object : JavaBaseTool("probe", "records the live session's events") {
        override fun declaration(): Optional<GenaiFunctionDeclaration> =
          Optional.of(GenaiFunctionDeclaration.builder().name("probe").build())

        @JvmSuppressWildcards
        override fun runAsync(
          args: Map<String, Any>,
          toolContext: JavaToolContext,
        ): Single<Map<String, Any>> {
          liveEvents.add(
            toolContext.invocationContext().session().events().map {
              EventIdAndAuthor(it.id(), it.author())
            }
          )
          return Single.just(mapOf("ok" to true))
        }
      }
    val parallelNotes =
      GenaiContent.builder()
        .role("model")
        .parts(
          GenaiPart.fromFunctionCall("note_a", emptyMap()),
          GenaiPart.fromFunctionCall("note_b", emptyMap()),
        )
        .build()
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(
                parallelNotes,
                modelFunctionCall("note_a", emptyMap()),
                modelFunctionCall("probe", emptyMap()),
                modelText("done"),
                modelFunctionCall("note_b", emptyMap()),
                modelFunctionCall("probe", emptyMap()),
                modelText("done"),
              )
            )
          ),
        tools =
          JavaAdkToKt.asKtTools(
            listOf(AppendNoteJavaTool("note_a"), AppendNoteJavaTool("note_b"), probe)
          ),
      )
    val runner = KtInMemoryRunner(agent, appName = "app", sessionService = sessionService)

    runner.turn()
    runner.turn()

    fun assertEachNoteOnce(where: String, events: List<EventIdAndAuthor>, notes: Map<String, Int>) {
      assertEquals(events.size, events.map { it.id }.toSet().size, "$where: no event is doubled")
      assertEquals(
        notes,
        events.map { it.author }.filter { it.startsWith("note_") }.groupingBy { it }.eachCount(),
        "$where: one note per append",
      )
    }
    assertEachNoteOnce("turn 1 live session", liveEvents[0], mapOf("note_a" to 2, "note_b" to 1))
    assertEachNoteOnce("turn 2 live session", liveEvents[1], mapOf("note_a" to 2, "note_b" to 2))
    val stored = sessionService.getSession(KtSessionKey("app", "u", "s"))!!
    assertEachNoteOnce(
      "store",
      stored.events.map { EventIdAndAuthor(it.id, it.author) },
      mapOf("note_a" to 2, "note_b" to 2),
    )
  }

  @Test
  fun ktRunner_parallelAndRepeatedJavaAppends_eachLandOnce() = runBlocking {
    // Parallel tool calls append through one shared live session; none may be lost or doubled.
    assertJavaAppendsLandOnce(KtInMemorySessionService())
  }

  @Test
  fun ktRunner_onAJavaSessionService_parallelAndRepeatedJavaAppends_eachLandOnce() = runBlocking {
    // Tools append through the view's add and the runner through a copy; neither may double.
    assertJavaAppendsLandOnce(JavaAdkToKt.asKtSessionService(JavaInMemorySessionService()))
  }

  @Test
  fun ktRunner_onADecoratedJavaSessionService_parallelAndRepeatedJavaAppends_eachLandOnce() =
    runBlocking {
      // A decorator blocks unwrapping the adapter, so tool appends cross both adapters.
      val adapted = JavaAdkToKt.asKtSessionService(JavaInMemorySessionService())
      assertJavaAppendsLandOnce(object : KtSessionService by adapted {})
    }

  @Test
  fun liveEventsView_add_appendsToKotlinSession() {
    val session = KtSession(key = KtSessionKey("app", "u", "s"))
    val event = JavaEvent.builder().id(JavaEvent.generateEventId()).author("a").build()

    assertTrue(KtBackedEventsMutableView(session).add(event), "add must report the change")

    assertEquals(listOf(event.id()), session.events.map { it.id }, "add must reach the session")
  }

  @Test
  fun liveEventsView_otherMutations_throwUnsupportedOperation() {
    val session = KtSession(key = KtSessionKey("app", "u", "s"))
    val event = JavaEvent.builder().id(JavaEvent.generateEventId()).author("a").build()
    session.events.add(EventCodec.fromJava(event))
    val events = KtBackedEventsMutableView(session)

    assertFailsWith<UnsupportedOperationException> { events[0] = event }
    assertFailsWith<UnsupportedOperationException> { events.removeAt(0) }
    assertFailsWith<UnsupportedOperationException> { events.add(0, event) }
  }

  @Test
  fun sessionCodec_fromJava_eventListToleratesAppendDuringIteration() {
    val javaEvent = JavaEvent.builder().id(JavaEvent.generateEventId()).author("a").build()
    val events =
      SessionCodec.fromJava(
          JavaSession.builder("s").appName("app").userId("u").events(listOf(javaEvent)).build()
        )
        .events
    val iterator = events.iterator()

    events.add(KtEvent(author = "b"))

    assertEquals(javaEvent.id(), iterator.next().id, "an append must not break an open iterator")
  }

  /** Returns a runner after one text-only turn so session "s" exists in its store. */
  private suspend fun ktRunnerAfterOneTurn(): KtInMemoryRunner {
    val runner =
      KtInMemoryRunner(
        KtLlmAgent(
          name = "a",
          model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
        ),
        appName = "app",
      )
    runner.turn()
    return runner
  }

  @Test
  fun asJavaRunner_appendEventOnASnapshot_updatesItInPlace() = runBlocking {
    // Snapshot appends follow ADK Java's in-place contract, window included, plus temp: state.
    val ktRunner = ktRunnerAfterOneTurn()
    val sessions = KotlinAdkToJava.asJavaRunner(ktRunner).sessionService()
    val windowed =
      sessions
        .getSession(
          "app",
          "u",
          "s",
          Optional.of(JavaGetSessionConfig.builder().numRecentEvents(1).build()),
        )
        .blockingGet()!!
    assertEquals(1, windowed.events().size, "precondition: a one-event window")
    windowed.state()["local_only"] = "kept"
    windowed.state()["temp:stale"] = "x"
    val event =
      JavaEvent.builder()
        .id(JavaEvent.generateEventId())
        .invocationId("app-code")
        .author("app_code")
        .timestamp(windowed.lastUpdateTime().plusSeconds(1).toEpochMilli())
        .content(GenaiContent.fromParts(GenaiPart.fromText("from app code")))
        .actions(
          JavaEventActions.builder()
            .stateDelta(
              mutableMapOf<String, Any>(
                "color" to "teal",
                "temp:scratch" to "t",
                "temp:stale" to JavaState.REMOVED,
              )
            )
            .build()
        )
        .build()

    val unused = sessions.appendEvent(windowed, event).blockingGet()

    assertEquals(2, windowed.events().size, "the window plus the appended event")
    assertSame(event, windowed.events().last(), "the caller's own event instance is appended")
    assertEquals("teal", windowed.state()["color"], "the delta is applied in place")
    assertEquals("t", windowed.state()["temp:scratch"], "temp: state is applied in place too")
    assertNull(windowed.state()["temp:stale"], "temp: removals are applied in place")
    assertEquals("kept", windowed.state()["local_only"], "unstored state keys survive the append")
    val stored = ktRunner.sessionService.getSession(KtSessionKey("app", "u", "s"))!!
    assertEquals(3, stored.events.size, "the event is persisted once")
    assertEquals("teal", stored.state["color"], "the delta is persisted")
    assertNull(stored.state["local_only"], "only the event's delta is persisted")
    assertEquals(
      Instant.ofEpochMilli(event.timestamp()),
      windowed.lastUpdateTime(),
      "lastUpdateTime follows the append",
    )
  }

  @Test
  fun asJavaRunner_appendPartialEventOnASnapshot_leavesItUnchanged() = runBlocking {
    val ktRunner = ktRunnerAfterOneTurn()
    val sessions = KotlinAdkToJava.asJavaRunner(ktRunner).sessionService()
    val snapshot = sessions.getSession("app", "u", "s", Optional.empty()).blockingGet()!!
    val eventsBefore = snapshot.events().size
    val partial =
      JavaEvent.builder()
        .id(JavaEvent.generateEventId())
        .author("app_code")
        .partial(true)
        .actions(
          JavaEventActions.builder()
            .stateDelta(mutableMapOf<String, Any>("temp:scratch" to "t"))
            .build()
        )
        .build()

    val unused = sessions.appendEvent(snapshot, partial).blockingGet()

    assertEquals(eventsBefore, snapshot.events().size, "a partial event is not appended")
    assertNull(snapshot.state()["temp:scratch"], "a partial event's temp: state is not applied")
    val stored = ktRunner.sessionService.getSession(KtSessionKey("app", "u", "s"))!!
    assertEquals(eventsBefore, stored.events.size, "a partial event is not stored")
  }

  @Test
  fun ktRunner_javaToolReadsPluginManager_throughItsInvocationContext() = runBlocking {
    // A Java tool reads toolContext.invocationContext().pluginManager(): the one-way bridge exposes
    // the engine's plugins with each adapted Java plugin unwrapped to its original, so a Java
    // component (e.g. an AgentTool with includePlugins) sees the real plugins. Reverting the
    // invocation-context bridge leaves the base's empty PluginManager, so getPlugin finds nothing.
    val plugin = RunConfigCapturingJavaPlugin()
    val observed = ConcurrentHashMap<String, Any>()
    val pluginReadingTool =
      object : JavaBaseTool("read_plugins", "reads the plugin manager") {
        override fun declaration(): Optional<GenaiFunctionDeclaration> =
          Optional.of(GenaiFunctionDeclaration.builder().name("read_plugins").build())

        @JvmSuppressWildcards
        override fun runAsync(
          args: Map<String, Any>,
          toolContext: JavaToolContext,
        ): Single<Map<String, Any>> {
          val manager = toolContext.invocationContext().pluginManager() as JavaPluginManager
          observed["found"] = manager.getPlugin("run_config_plugin").getOrNull() ?: "MISSING"
          return Single.just(mapOf("ok" to true))
        }
      }

    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("read_plugins", emptyMap()), modelText("done"))
            )
          ),
        tools = listOf(JavaAdkToKt.asKtTool(pluginReadingTool)),
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = agent,
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    runner.turn()

    // The adapted Java plugin is unwrapped to the original instance, proving the tool read the
    // engine's bridged plugin manager and not the base's empty default.
    assertSame(
      plugin,
      observed["found"],
      "a Java tool should see the engine's plugins (unwrapped) through its invocation context",
    )
  }

  @Test
  fun ktRunner_javaToolReplacingItsActions_deltasStillReachTheKotlinSide() = runBlocking {
    // A Java tool may build a fresh EventActions and setActions(...) it, rather than mutating the
    // live Kotlin-backed maps. Then the two delta maps are different objects and the adapter has to
    // copy them across; without that copy the writes are silently lost.
    val agent =
      KtLlmAgent(
        name = "a",
        model =
          JavaAdkToKt.asKtModel(
            SequentialJavaModel(
              listOf(modelFunctionCall("replace_actions", emptyMap()), modelText("done"))
            )
          ),
        tools = listOf(JavaAdkToKt.asKtTool(JavaActionsReplacingTool())),
      )
    val runner = KtInMemoryRunner(agent, appName = "app")

    val events = runner.turn()

    assertEquals(
      "from_actions",
      runner.sessionService.getSession(KtSessionKey("app", "u", "s"))?.state?.get("replaced_state"),
      "a wholesale setActions() state delta must reach the Kotlin session",
    )
    assertEquals(
      7,
      events.firstNotNullOfOrNull { it.actions.artifactDelta["replaced_artifact.txt"] },
      "a wholesale setActions() artifact delta must reach the Kotlin actions",
    )
  }

  @Test
  fun ktRunner_javaPluginRemovingStateInAgentCallback_removalReachesTheKotlinSide() = runBlocking {
    // The Java removal sentinel differs from the Kotlin one, so every callback that lets a plugin
    // write state has to reconcile it. Without that, the key survives as a Java sentinel object
    // instead of being deleted.
    val runner =
      KtInMemoryRunner(
        KtApp(
          appName = "app",
          rootAgent =
            KtLlmAgent(
              name = "a",
              model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
            ),
          plugins = listOf(JavaAdkToKt.asKtPlugin(AgentStateRemovingPlugin())),
        )
      )

    runner.turn()

    val state = runner.sessionService.getSession(KtSessionKey("app", "u", "s"))?.state
    for (phase in listOf("before", "after")) {
      assertEquals(
        "yes",
        state?.get("agent_kept_$phase"),
        "the plugin's ${phase}Agent write must persist",
      )
      assertTrue(
        state?.containsKey("agent_gone_$phase") != true,
        "a key removed in ${phase}Agent must be deleted, not left as a Java sentinel",
      )
    }
  }

  @Test
  fun asKtSessionService_bridgesCloseSession_toTheJavaService() = runBlocking {
    // closeSession has a default no-op on both SPIs, so an unbridged override fails silently: the
    // Kotlin engine would close a session and the Java service would simply never hear about it.
    val closed = CopyOnWriteArrayList<String>()
    val delegate = JavaInMemorySessionService()
    val javaSessions =
      object : JavaBaseSessionService {
        override fun closeSession(session: JavaSession): Completable {
          closed.add(session.id())
          return Completable.complete()
        }

        // The deprecated ConcurrentMap overload is the abstract one; the Map overload is a default
        // that delegates to it, so an implementor has to override this one.
        @Suppress("OVERRIDE_DEPRECATION")
        override fun createSession(
          appName: String,
          userId: String,
          state: ConcurrentMap<String, Any>?,
          sessionId: String?,
        ): Single<JavaSession> = delegate.createSession(appName, userId, state, sessionId)

        override fun getSession(
          appName: String,
          userId: String,
          sessionId: String,
          config: Optional<JavaGetSessionConfig>,
        ): Maybe<JavaSession> = delegate.getSession(appName, userId, sessionId, config)

        override fun listSessions(appName: String, userId: String) =
          delegate.listSessions(appName, userId)

        override fun deleteSession(appName: String, userId: String, sessionId: String) =
          delegate.deleteSession(appName, userId, sessionId)

        override fun listEvents(appName: String, userId: String, sessionId: String) =
          delegate.listEvents(appName, userId, sessionId)
      }
    val ktService = JavaAdkToKt.asKtSessionService(javaSessions)
    val session = ktService.createSession(KtSessionKey("app", "u", "s"))

    ktService.closeSession(session)

    assertEquals(listOf("s"), closed, "closing through the bridge must reach the Java service")
  }

  @Test
  fun agentState_typedData_roundTripsThroughTheJavaFacadeMap() {
    // The resumable-run agentState must survive TypedData -> Java Map -> TypedData with every
    // variant and the int/long/double distinction intact, or resumption state is corrupted.
    val original =
      TypedData.MapValue(
        mapOf(
          "s" to TypedData.StringValue("x"),
          "i" to TypedData.IntValue(1),
          "l" to TypedData.LongValue(2L),
          "d" to TypedData.DoubleValue(3.5),
          "b" to TypedData.BooleanValue(true),
          "n" to TypedData.NullValue,
          "list" to TypedData.ListValue(listOf(TypedData.IntValue(7), TypedData.StringValue("y"))),
          "nested" to TypedData.MapValue(mapOf("k" to TypedData.LongValue(9L))),
        )
      )

    assertEquals(
      original,
      agentStateFromJava(agentStateToJava(original)),
      "every TypedData variant must survive the round trip through the Java agentState map",
    )
  }

  @Test
  fun agentState_incompatibleTypes_throw() {
    // A Java value TypedData cannot represent (here a Float) must throw, not be silently coerced.
    assertFailsWith<IllegalArgumentException> { typedDataFromJava(3.14f) }
    // A non-MapValue top-level agentState has no Java Map representation and must throw too.
    assertFailsWith<IllegalArgumentException> { agentStateToJava(TypedData.IntValue(1)) }
  }

  @Test
  fun eventCodec_agentState_roundTripsThroughTheJavaEvent() {
    // Wiring check: agentState crosses in both directions of EventCodec, so it survives a store to
    // and load from an adapted Java session service.
    val agentState = TypedData.MapValue(mapOf("phase" to TypedData.IntValue(2)))
    val ktEvent = KtEvent(author = "a", actions = KtEventActions(agentState = agentState))

    assertEquals(
      agentState,
      EventCodec.fromJava(EventCodec.toJava(ktEvent)).actions.agentState,
      "agentState must survive EventCodec.toJava -> fromJava",
    )
  }

  @Test
  fun eventCodec_rewindBeforeInvocationId_roundTripsThroughTheJavaEvent() {
    // Wiring check: without both directions, a Java session service drops the rewind marker.
    val ktEvent =
      KtEvent(author = "user", actions = KtEventActions(rewindBeforeInvocationId = "inv1"))

    assertEquals(
      "inv1",
      EventCodec.fromJava(EventCodec.toJava(ktEvent)).actions.rewindBeforeInvocationId,
      "rewindBeforeInvocationId must survive EventCodec.toJava -> fromJava",
    )
  }

  @Test
  fun asKtSessionService_cacheMetadata_survivesTheJavaStore() = runBlocking {
    // The next turn finds the context cache to reuse in the stored events.
    val sessions = JavaAdkToKt.asKtSessionService(JavaInMemorySessionService())
    val key = KtSessionKey("app", "u", "s")
    val session = sessions.createSession(key)
    val fingerprintOnly = KtCacheMetadata(fingerprint = "abc", contentsCount = 2)
    val active =
      KtCacheMetadata(
        fingerprint = "abc",
        contentsCount = 2,
        cacheName = "cachedContents/1",
        expireTime = 2_000_000_000_000L,
        invocationsUsed = 3,
        createdAt = 1_999_999_000_000L,
      )

    for (cache in listOf(fingerprintOnly, active)) {
      val unused = sessions.appendEvent(session, KtEvent(author = "model", cacheMetadata = cache))
    }

    val stored = assertNotNull(sessions.getSession(key)).events.map { it.cacheMetadata }
    assertEquals(listOf(fingerprintOnly, active), stored)
  }

  @Test
  fun asKtSessionService_isolationScope_survivesTheJavaStore() = runBlocking {
    // A task agent resumes from events in its own scope, so the scope must survive storage.
    val sessions = JavaAdkToKt.asKtSessionService(JavaInMemorySessionService())
    val key = KtSessionKey("app", "u", "s")
    val session = sessions.createSession(key)

    val unusedScoped =
      sessions.appendEvent(session, KtEvent(author = "task", isolationScope = "task-1"))
    val unusedUnscoped = sessions.appendEvent(session, KtEvent(author = "user"))

    val stored = assertNotNull(sessions.getSession(key)).events.map { it.isolationScope }
    assertEquals(listOf("task-1", null), stored)
  }

  @Test
  fun transcriptionCodec_everyField_convertsInBothDirections() {
    // Built independently on each side, so the codec cannot agree with itself by accident.
    assertEquals(genaiTranscription("in"), TranscriptionCodec.toJava(ktTranscription("in")))
    assertEquals(ktTranscription("in"), TranscriptionCodec.fromJava(genaiTranscription("in")))
  }

  @Test
  fun eventCodec_liveTranscriptions_crossToTheJavaEventAndBack() {
    // Wiring check: each slot crosses as itself, so a swap or a dropped slot fails.
    val ktEvent =
      KtEvent(
        author = "model",
        inputTranscription = ktTranscription("in"),
        outputTranscription = ktTranscription("out"),
      )

    val javaEvent = EventCodec.toJava(ktEvent)

    assertEquals(Optional.of(genaiTranscription("in")), javaEvent.inputTranscription())
    assertEquals(Optional.of(genaiTranscription("out")), javaEvent.outputTranscription())
    val back = EventCodec.fromJava(javaEvent)
    assertEquals(ktTranscription("in"), back.inputTranscription)
    assertEquals(ktTranscription("out"), back.outputTranscription)
  }

  @Test
  fun eventCodec_fieldsAdkJavaLacks_leaveNoTraceOnTheJavaEvent() {
    val base = KtEvent(author = "model")
    val ktEvent =
      base.copy(
        citationMetadata =
          KtCitationMetadata(citationSources = listOf(KtCitation(title = "t", uri = "u"))),
        turnCompleteReason = KtTurnCompleteReason.NEED_MORE_INPUT,
        interactionStatus = KtInteractionStatus.IDLE,
        liveSessionId = "live-1",
        liveSessionResumptionUpdate =
          KtLiveServerSessionResumptionUpdate(newHandle = "handle", resumable = true),
        voiceActivity = KtVoiceActivity(audioOffset = 1.seconds),
      )

    // A Kotlin-only field must not leak into a field ADK Java has.
    assertEquals(EventCodec.toJava(base), EventCodec.toJava(ktEvent))
  }

  @Test
  fun eventCodec_absentTranscriptions_stayAbsent() {
    val javaEvent = EventCodec.toJava(KtEvent(author = "model"))

    assertEquals(Optional.empty(), javaEvent.inputTranscription())
    assertEquals(Optional.empty(), javaEvent.outputTranscription())
    assertNull(EventCodec.fromJava(javaEvent).inputTranscription)
    assertNull(EventCodec.fromJava(javaEvent).outputTranscription)
  }

  @Test
  fun llmResponseCodec_turnCompleteAndTranscriptions_crossToTheJavaResponseAndBack() {
    val ktResponse =
      KtLlmResponse(
        turnComplete = true,
        inputTranscription = ktTranscription("in"),
        outputTranscription = ktTranscription("out"),
      )

    val javaResponse = LlmResponseCodec.toJava(ktResponse)

    assertEquals(Optional.of(true), javaResponse.turnComplete())
    assertEquals(Optional.of(genaiTranscription("in")), javaResponse.inputTranscription())
    assertEquals(Optional.of(genaiTranscription("out")), javaResponse.outputTranscription())
    val back = LlmResponseCodec.fromJava(javaResponse)
    assertEquals(true, back.turnComplete)
    assertEquals(ktTranscription("in"), back.inputTranscription)
    assertEquals(ktTranscription("out"), back.outputTranscription)
  }

  @Test
  fun llmResponseCodec_turnComplete_keepsFalseApartFromAbsent() {
    assertEquals(
      false,
      LlmResponseCodec.fromJava(JavaLlmResponse.builder().turnComplete(false).build()).turnComplete,
    )
    assertNull(LlmResponseCodec.fromJava(JavaLlmResponse.builder().build()).turnComplete)
    assertEquals(
      Optional.of(false),
      LlmResponseCodec.toJava(KtLlmResponse(turnComplete = false)).turnComplete(),
    )
    assertEquals(Optional.empty(), LlmResponseCodec.toJava(KtLlmResponse()).turnComplete())
  }

  @Test
  fun llmResponseCodec_fieldsAdkJavaLacks_areDropped() {
    val ktResponse =
      KtLlmResponse(
        turnComplete = true,
        turnCompleteReason = KtTurnCompleteReason.NEED_MORE_INPUT,
        interactionStatus = KtInteractionStatus.IDLE,
        liveSessionId = "live-1",
        liveSessionResumptionUpdate = KtLiveServerSessionResumptionUpdate(newHandle = "handle"),
        goAway = KtLiveServerGoAway(timeLeft = 5.seconds),
        voiceActivity = KtVoiceActivity(audioOffset = 1.seconds),
      )

    val back = LlmResponseCodec.fromJava(LlmResponseCodec.toJava(ktResponse))

    assertEquals(KtLlmResponse(turnComplete = true), back)
  }

  @Test
  fun asKtModel_javaResponseWithTurnComplete_reachesTheKotlinEngine(): Unit = runBlocking {
    // ADK Java sets turnComplete on live responses; a non-live Java model may set it too.
    val javaModel =
      object : JavaBaseLlm("turn-complete-model") {
        override fun generateContent(
          llmRequest: JavaLlmRequest,
          stream: Boolean,
        ): Flowable<JavaLlmResponse> =
          Flowable.just(
            JavaLlmResponse.builder().content(modelText("done")).turnComplete(true).build()
          )

        override fun connect(llmRequest: JavaLlmRequest): JavaBaseLlmConnection =
          throw UnsupportedOperationException()
      }

    val responses = JavaAdkToKt.asKtModel(javaModel).generateContent(KtLlmRequest(), false).toList()

    assertEquals(true, responses.single().turnComplete)
  }

  @Test
  fun asKtSessionService_appendedTranscriptionEvent_isStoredWithItsTranscriptions(): Unit =
    runBlocking {
      // Wiring check: a live run stores its transcription events through the adapted service.
      val javaSessions = JavaInMemorySessionService()
      val sessions = JavaAdkToKt.asKtSessionService(javaSessions)
      val session = sessions.createSession(KtSessionKey("app", "u", "s"))

      val unused =
        sessions.appendEvent(
          session,
          KtEvent(
            author = "model",
            inputTranscription = ktTranscription("in"),
            outputTranscription = ktTranscription("out"),
          ),
        )

      val stored =
        javaSessions.getSession("app", "u", "s", Optional.empty()).blockingGet()
          ?: fail("the adapted Java service should hold the session")
      val event = stored.immutableEvents().single()
      assertEquals(Optional.of(genaiTranscription("in")), event.inputTranscription())
      assertEquals(Optional.of(genaiTranscription("out")), event.outputTranscription())
    }

  @Test
  fun eventCodec_workflowFields_roundTripThroughTheJavaEvent() {
    // Java code reads these fields too, so a Kotlin Content in the output crosses as a genai one.
    val message = KtContent.fromText("model", "draft")
    val output = mapOf("message" to message, "scores" to listOf(1, 2.5, null))
    val ktEvent =
      KtEvent(
        author = "wf",
        output = output,
        nodeInfo =
          KtNodeInfo(
            path = "wf@1/a@1",
            outputFor = listOf("wf@1/a@1", "wf@1"),
            messageAsOutput = true,
          ),
        actions =
          KtEventActions(
            route = listOf(KtRoute.Tag("yes"), KtRoute.Num(2), KtRoute.Flag(false), KtRoute.Default)
          ),
      )

    val javaEvent = EventCodec.toJava(ktEvent)
    val roundTripped = EventCodec.fromJava(javaEvent)

    assertEquals<Any?>(
      mapOf("message" to ContentCodec.toJava(message), "scores" to listOf(1, 2.5, null)),
      javaEvent.output().getOrNull(),
    )
    assertEquals<Any?>(output, roundTripped.output)
    assertEquals(
      JavaNodeInfo.builder()
        .path("wf@1/a@1")
        .outputFor(listOf("wf@1/a@1", "wf@1"))
        .messageAsOutput(true)
        .build(),
      javaEvent.nodeInfo().getOrNull(),
    )
    assertEquals<List<JavaRoute>?>(
      listOf(
        JavaRoute.Tag("yes"),
        JavaRoute.Num(2),
        JavaRoute.Flag(false),
        JavaRoute.Default.INSTANCE,
      ),
      javaEvent.actions().route().getOrNull(),
    )
    assertEquals(ktEvent.nodeInfo, roundTripped.nodeInfo)
    assertEquals(ktEvent.actions.route, roundTripped.actions.route)
  }

  @Test
  fun eventCodec_emptyRouteList_staysARoutingDecision() {
    // An empty route list selects no edge, while no list makes no routing decision.
    val selectsNoRoute = KtEvent(author = "a", actions = KtEventActions(route = emptyList()))

    assertEquals(
      emptyList<KtRoute>(),
      EventCodec.fromJava(EventCodec.toJava(selectsNoRoute)).actions.route,
    )
    assertNull(EventCodec.fromJava(EventCodec.toJava(KtEvent(author = "a"))).actions.route)
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun eventCodec_jsonElementOutput_crossesAsPlainJavaValues() {
    // Java code can't use a kotlinx JsonElement, and Jackson would write its internals.
    val json: Any = anyToJsonElement(mapOf("k" to 1, "tags" to listOf("a", true)))

    val javaEvent = EventCodec.toJava(KtEvent(author = "wf", output = json))

    val plain = mapOf("k" to 1L, "tags" to listOf("a", true))
    assertEquals<Any?>(plain, javaEvent.output().getOrNull())
    assertContains(javaEvent.toJson(), "\"output\":{\"k\":1,\"tags\":[\"a\",true]}")
    assertEquals<Any?>(plain, EventCodec.fromJava(javaEvent).output)
  }

  @Test
  fun eventCodec_kotlinOutputWithNoJsonForm_throws() {
    // An output with no JSON form fails here, just as when a Kotlin session service saves it.
    assertFailsWith<IllegalArgumentException> {
      EventCodec.toJava(KtEvent(author = "wf", output = setOf("a")))
    }
  }

  /** An output object that Jackson serializes through its getters, as ADK Java allows. */
  private data class Draft(val title: String, val tags: Set<String>, val price: BigDecimal)

  @Test
  fun eventCodec_javaObjectOutput_crossesAsItsJsonForm() {
    // The Kotlin engine holds only JSON-native outputs, so a Java object must not reach it as is.
    val draft = Draft(title = "t", tags = setOf("a"), price = BigDecimal("1.50"))
    val javaEvent = JavaEvent.builder().author("wf").output(draft).build()

    val ktEvent = EventCodec.fromJava(javaEvent)

    val json = mapOf("title" to "t", "tags" to listOf("a"), "price" to 1.5)
    assertEquals<Any?>(json, ktEvent.output)
    assertEquals<Any?>(json, EventCodec.toJava(ktEvent).output().getOrNull())
    val bigInteger = JavaEvent.builder().author("wf").output(BigInteger.valueOf(7)).build()
    assertEquals<Any?>(7L, EventCodec.fromJava(bigInteger).output)
    val array = JavaEvent.builder().author("wf").output(arrayOf<Any>("a", BigDecimal("2"))).build()
    assertEquals<Any?>(listOf("a", 2L), EventCodec.fromJava(array).output)
  }

  @Test
  fun ktEventActionsView_route_readsAndWritesTheKotlinActions() {
    // A Java tool or plugin sees the current route, and its write reaches the engine at once.
    val actions = KtEventActions(route = listOf(KtRoute.Num(1)))
    val view = KtEventActionsToJavaView(actions)

    assertEquals<List<JavaRoute>?>(listOf(JavaRoute.Num(1)), view.route().getOrNull())
    view.setRoute(listOf(JavaRoute.Tag("yes")))
    assertEquals(listOf<KtRoute>(KtRoute.Tag("yes")), actions.route)
    view.setRoute(null)
    assertNull(actions.route)
  }

  @Test
  fun reapplyJavaEvent_unchangedJavaEvent_restoresEveryUnconvertedField() {
    val original =
      KtEvent(
        author = "model",
        invocationId = "inv-1",
        turnComplete = true,
        content = KtContent(role = "model", parts = listOf(KtPart(text = "hi"))),
        actions =
          KtEventActions(
            transferToAgent = "child",
            rewindBeforeInvocationId = "inv-0",
            route = listOf(KtRoute.Tag("next")),
            agentState = TypedData.MapValue(mapOf("phase" to TypedData.IntValue(2))),
            compaction =
              KtEventCompaction(
                startTimestamp = 1_000L,
                endTimestamp = 2_000L,
                compactedContent =
                  KtContent(role = "model", parts = listOf(KtPart(text = "summary"))),
              ),
          ),
        errorCode = "MAX_TOKENS",
        errorMessage = "cut short",
        finishReason = KtFinishReason.STOP,
        usageMetadata = KtUsageMetadata(promptTokenCount = 3),
        avgLogProbs = -0.5,
        branch = "root.child",
        groundingMetadata =
          KtGroundingMetadata(webSearchQueries = listOf("q"), imageSearchQueries = listOf("i")),
        modelVersion = "model-1",
        customMetadata = mapOf("k" to "v"),
        inputTranscription = ktTranscription("in"),
        outputTranscription = ktTranscription("out"),
        citationMetadata =
          KtCitationMetadata(citationSources = listOf(KtCitation(title = "t", uri = "u"))),
        cacheMetadata = KtCacheMetadata(fingerprint = "f", contentsCount = 2),
        output = "the node's output",
        nodeInfo = KtNodeInfo(path = "root/child"),
        turnCompleteReason = KtTurnCompleteReason.NEED_MORE_INPUT,
        interactionStatus = KtInteractionStatus.IDLE,
        liveSessionId = "live-1",
        liveSessionResumptionUpdate = KtLiveServerSessionResumptionUpdate(newHandle = "handle"),
        voiceActivity = KtVoiceActivity(audioOffset = 1.seconds),
        isolationScope = "scope-1",
      )

    // Every nullable field is set, so a field the re-apply forgets fails the last assertion.
    assertThat(unsetFieldsOf(original)).isEmpty()
    assertThat(unsetFieldsOf(original.actions)).isEmpty()

    val result = reapplyJavaEvent(original, EventCodec.toJava(original))

    assertThat(result).isEqualTo(original)
  }

  @Test
  fun reapplyJavaResponse_unchangedJavaResponse_restoresEveryUnconvertedField() {
    val original =
      KtLlmResponse(
        content = KtContent(role = "model", parts = listOf(KtPart(text = "hi"))),
        usageMetadata = KtUsageMetadata(promptTokenCount = 3),
        finishReason = KtFinishReason.STOP,
        errorMessage = "cut short",
        modelVersion = "model-1",
        groundingMetadata =
          KtGroundingMetadata(webSearchQueries = listOf("q"), imageSearchQueries = listOf("i")),
        errorCode = "MAX_TOKENS",
        customMetadata = mapOf("k" to "v"),
        avgLogprobs = -0.5,
        turnComplete = true,
        inputTranscription = ktTranscription("in"),
        outputTranscription = ktTranscription("out"),
        citationMetadata =
          KtCitationMetadata(citationSources = listOf(KtCitation(title = "t", uri = "u"))),
        logprobsResult = KtLogprobsResult(logProbabilitySum = -1.5),
        cacheMetadata = KtCacheMetadata(fingerprint = "f", contentsCount = 2),
        turnCompleteReason = KtTurnCompleteReason.NEED_MORE_INPUT,
        interactionStatus = KtInteractionStatus.IDLE,
        liveSessionId = "live-1",
        liveSessionResumptionUpdate = KtLiveServerSessionResumptionUpdate(newHandle = "handle"),
        goAway = KtLiveServerGoAway(timeLeft = 5.seconds),
        voiceActivity = KtVoiceActivity(audioOffset = 1.seconds),
      )

    assertThat(unsetFieldsOf(original)).isEmpty()

    val result = reapplyJavaResponse(original, LlmResponseCodec.toJava(original))

    assertThat(result).isEqualTo(original)
  }

  /** The names of [value]'s null fields, so a fixture can prove it sets every nullable one. */
  private fun unsetFieldsOf(value: Any): List<String> =
    value.javaClass.declaredFields
      .filterNot { Modifier.isStatic(it.modifiers) }
      .onEach { it.isAccessible = true }
      .filter { it.get(value) == null }
      .map { it.name }

  @Test
  fun javaPluginAfterModel_override_keepsTheUnconvertedFields() {
    runBlocking {
      val plugin = ResponseOverridingJavaPlugin {
        it.toBuilder().content(modelText("replaced")).build()
      }
      val response =
        KtLlmResponse(
          content = ContentCodec.fromJava(modelText("original")),
          goAway = KtLiveServerGoAway(timeLeft = 5.seconds),
          liveSessionResumptionUpdate = KtLiveServerSessionResumptionUpdate(newHandle = "handle"),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).afterModel(ktCallbackContext(), response)

      assertThat(result.content).isEqualTo(ContentCodec.fromJava(modelText("replaced")))
      assertThat(result.goAway).isEqualTo(response.goAway)
      assertThat(result.liveSessionResumptionUpdate).isEqualTo(response.liveSessionResumptionUpdate)
    }
  }

  @Test
  fun javaPluginAfterModel_override_takesTheValuesJavaChanged() {
    runBlocking {
      val plugin = ResponseOverridingJavaPlugin {
        it
          .toBuilder()
          .content(modelText("replaced"))
          .partial(false)
          .turnComplete(false)
          .usageMetadata(GenaiUsageMetadata.builder().promptTokenCount(7).build())
          .build()
      }
      val response =
        KtLlmResponse(
          content = ContentCodec.fromJava(modelText("original")),
          partial = true,
          turnComplete = true,
          usageMetadata = KtUsageMetadata(promptTokenCount = 3),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).afterModel(ktCallbackContext(), response)

      assertThat(result.content).isEqualTo(ContentCodec.fromJava(modelText("replaced")))
      assertThat(result.partial).isFalse()
      assertThat(result.turnComplete).isFalse()
      assertThat(result.usageMetadata).isEqualTo(KtUsageMetadata(promptTokenCount = 7))
    }
  }

  @Test
  fun javaPluginAfterModel_override_takesItsCacheMetadata() {
    runBlocking {
      val plugin = ResponseOverridingJavaPlugin {
        it
          .toBuilder()
          .cacheMetadata(JavaCacheMetadata.builder().fingerprint("plugin").contentsCount(1).build())
          .build()
      }
      val response =
        KtLlmResponse(cacheMetadata = KtCacheMetadata(fingerprint = "original", contentsCount = 2))

      val result = JavaAdkToKt.asKtPlugin(plugin).afterModel(ktCallbackContext(), response)

      assertThat(result.cacheMetadata)
        .isEqualTo(KtCacheMetadata(fingerprint = "plugin", contentsCount = 1))
    }
  }

  @Test
  fun javaPluginAfterModel_freshResponse_inheritsPartialTurnCompleteAndUsage() {
    runBlocking {
      val plugin = ResponseOverridingJavaPlugin {
        JavaLlmResponse.builder().content(modelText("replaced")).build()
      }
      val response =
        KtLlmResponse(
          content = ContentCodec.fromJava(modelText("original")),
          partial = true,
          turnComplete = true,
          usageMetadata = KtUsageMetadata(promptTokenCount = 3),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).afterModel(ktCallbackContext(), response)

      assertThat(result.content).isEqualTo(ContentCodec.fromJava(modelText("replaced")))
      assertThat(result.partial).isTrue()
      assertThat(result.turnComplete).isTrue()
      assertThat(result.usageMetadata).isEqualTo(response.usageMetadata)
    }
  }

  @Test
  fun javaPluginAfterModel_overrideThatReopensTheTurn_keepsTheReasonAndDropsTheStatus() {
    runBlocking {
      val plugin = ResponseOverridingJavaPlugin { it.toBuilder().turnComplete(false).build() }
      val response =
        KtLlmResponse(
          turnComplete = true,
          turnCompleteReason = KtTurnCompleteReason.NEED_MORE_INPUT,
          interactionStatus = KtInteractionStatus.IDLE,
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).afterModel(ktCallbackContext(), response)

      assertThat(result.turnComplete).isFalse()
      assertThat(result.turnCompleteReason).isEqualTo(KtTurnCompleteReason.NEED_MORE_INPUT)
      assertThat(result.interactionStatus).isNull()
    }
  }

  @Test
  fun javaPluginAfterModel_unchangedContentResponse_keepsTheTurnCompleteReason() {
    runBlocking {
      // Core puts the reason on content responses whose turnComplete is unset.
      val plugin = ResponseOverridingJavaPlugin { it }
      val response =
        KtLlmResponse(
          content = ContentCodec.fromJava(modelText("original")),
          turnCompleteReason = KtTurnCompleteReason.NEED_MORE_INPUT,
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).afterModel(ktCallbackContext(), response)

      assertThat(result.turnComplete).isNull()
      assertThat(result.turnCompleteReason).isEqualTo(KtTurnCompleteReason.NEED_MORE_INPUT)
    }
  }

  @Test
  fun javaPluginOnEvent_replacementThatReopensTheTurn_keepsTheReasonAndDropsTheStatus() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin { it.toBuilder().turnComplete(false).build() }
      val event =
        KtEvent(
          author = "model",
          turnComplete = true,
          turnCompleteReason = KtTurnCompleteReason.NEED_MORE_INPUT,
          interactionStatus = KtInteractionStatus.IDLE,
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).onEvent(ktInvocationContext(), event)

      assertThat(result.turnComplete).isFalse()
      assertThat(result.turnCompleteReason).isEqualTo(KtTurnCompleteReason.NEED_MORE_INPUT)
      assertThat(result.interactionStatus).isNull()
    }
  }

  @Test
  fun javaPluginOnEvent_replacement_takesItsContentAndKeepsTheVoiceActivity() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin {
        it.toBuilder().content(modelText("replaced")).build()
      }
      val event =
        KtEvent(
          author = "model",
          content = ContentCodec.fromJava(modelText("original")),
          voiceActivity = KtVoiceActivity(audioOffset = 1.seconds),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).onEvent(ktInvocationContext(), event)

      assertThat(result.content).isEqualTo(ContentCodec.fromJava(modelText("replaced")))
      assertThat(result.voiceActivity).isEqualTo(event.voiceActivity)
    }
  }

  @Test
  fun javaPluginOnEvent_replacement_takesItsWorkflowFields() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin {
        it
          .toBuilder()
          .output("the plugin's output")
          .actions(JavaEventActions.builder().route(listOf(JavaRoute.Tag("other"))).build())
          .nodeInfo(JavaNodeInfo.builder().path("plugin/node").build())
          .build()
      }
      val event =
        KtEvent(
          author = "model",
          actions = KtEventActions(route = listOf(KtRoute.Tag("next"))),
          output = "the node's output",
          nodeInfo = KtNodeInfo(path = "root/node"),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).onEvent(ktInvocationContext(), event)

      assertThat(result.output).isEqualTo("the plugin's output")
      assertThat(result.actions.route).isEqualTo(listOf(KtRoute.Tag("other")))
      assertThat(result.nodeInfo).isEqualTo(KtNodeInfo(path = "plugin/node"))
    }
  }

  @Test
  fun javaPluginOnEvent_replacement_takesItsCacheMetadata() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin {
        it
          .toBuilder()
          .cacheMetadata(JavaCacheMetadata.builder().fingerprint("plugin").contentsCount(1).build())
          .build()
      }
      val event =
        KtEvent(
          author = "model",
          cacheMetadata = KtCacheMetadata(fingerprint = "original", contentsCount = 2),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).onEvent(ktInvocationContext(), event)

      assertThat(result.cacheMetadata)
        .isEqualTo(KtCacheMetadata(fingerprint = "plugin", contentsCount = 1))
    }
  }

  @Test
  @OptIn(FrameworkInternalApi::class)
  fun javaPluginOnEvent_unchangedEvent_keepsATypedOutput() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin { it.toBuilder().build() }
      val event = KtEvent(author = "model", output = anyToJsonElement(mapOf("k" to 1)))

      val result = JavaAdkToKt.asKtPlugin(plugin).onEvent(ktInvocationContext(), event)

      assertThat(result.output).isSameInstanceAs(event.output)
    }
  }

  @Test
  fun javaPluginOnEvent_freshEvent_inheritsTheUnsetFlagsAndUsage() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin {
        JavaEvent.builder().author("model").content(modelText("replaced")).build()
      }
      val event =
        KtEvent(
          author = "model",
          content = ContentCodec.fromJava(modelText("original")),
          partial = true,
          turnComplete = true,
          interrupted = true,
          usageMetadata = KtUsageMetadata(promptTokenCount = 3),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).onEvent(ktInvocationContext(), event)

      assertThat(result.content).isEqualTo(ContentCodec.fromJava(modelText("replaced")))
      assertThat(result.partial).isTrue()
      assertThat(result.turnComplete).isTrue()
      assertThat(result.interrupted).isTrue()
      assertThat(result.usageMetadata).isEqualTo(event.usageMetadata)
    }
  }

  @Test
  fun javaPluginOnEvent_replacement_takesTheValuesJavaChanged() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin {
        it
          .toBuilder()
          .partial(false)
          .interrupted(false)
          .usageMetadata(GenaiUsageMetadata.builder().promptTokenCount(7).build())
          .build()
      }
      val event =
        KtEvent(
          author = "model",
          partial = true,
          interrupted = true,
          usageMetadata = KtUsageMetadata(promptTokenCount = 3),
        )

      val result = JavaAdkToKt.asKtPlugin(plugin).onEvent(ktInvocationContext(), event)

      assertThat(result.partial).isFalse()
      assertThat(result.interrupted).isFalse()
      assertThat(result.usageMetadata).isEqualTo(KtUsageMetadata(promptTokenCount = 7))
    }
  }

  @Test
  fun ktRunner_javaPluginReplacingAnEvent_keepsTheUnconvertedFields() {
    runBlocking {
      val plugin = EventOverridingJavaPlugin {
        it.toBuilder().content(modelText("replaced")).build()
      }
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent = VoiceActivityKtAgent(),
              plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
            )
        )

      val emitted = runner.turn().single { it.author == "voice" }
      val stored =
        runner.sessionService.getSession(KtSessionKey("app", "u", "s"))!!.events.single {
          it.author == "voice"
        }

      assertThat(emitted.content).isEqualTo(ContentCodec.fromJava(modelText("replaced")))
      assertThat(emitted.voiceActivity).isEqualTo(KtVoiceActivity(audioOffset = 1.seconds))
      assertThat(stored.content).isEqualTo(ContentCodec.fromJava(modelText("replaced")))
      assertThat(stored.voiceActivity).isEqualTo(KtVoiceActivity(audioOffset = 1.seconds))
    }
  }

  @Test
  fun javaPluginAfterModel_withoutAnOverride_returnsTheOriginal() {
    runBlocking {
      val plugin = JavaAdkToKt.asKtPlugin(ResponseOverridingJavaPlugin { null })
      val response = KtLlmResponse(goAway = KtLiveServerGoAway(timeLeft = 5.seconds))

      val result = plugin.afterModel(ktCallbackContext(), response)

      assertThat(result).isSameInstanceAs(response)
    }
  }

  @Test
  fun javaPluginOnEvent_withoutAnOverride_returnsTheOriginal() {
    runBlocking {
      val plugin = JavaAdkToKt.asKtPlugin(EventOverridingJavaPlugin { null })
      val event =
        KtEvent(author = "model", voiceActivity = KtVoiceActivity(audioOffset = 1.seconds))

      val result = plugin.onEvent(ktInvocationContext(), event)

      assertThat(result).isSameInstanceAs(event)
    }
  }

  @Test
  fun schemaCodec_carriesEveryFacet_roundTrips() {
    // Every facet the Kotlin Schema models must survive Java -> Kotlin -> Java, or structured
    // output (responseSchema) and tool parameter constraints are silently lost.
    val original =
      GenaiSchema.builder()
        .type("OBJECT")
        .description("root")
        .title("Root")
        .nullable(true)
        .format("custom")
        .pattern("[a-z]+")
        .minLength(1L)
        .maxLength(9L)
        .minItems(2L)
        .maxItems(8L)
        .minProperties(1L)
        .maxProperties(5L)
        .minimum(0.5)
        .maximum(9.5)
        .required(listOf("name"))
        .enum_(listOf("a", "b"))
        .default_("a")
        .properties(
          mapOf(
            "name" to GenaiSchema.builder().type("STRING").build(),
            "tags" to
              GenaiSchema.builder()
                .type("ARRAY")
                .items(GenaiSchema.builder().type("STRING").build())
                .build(),
          )
        )
        .anyOf(
          listOf(
            GenaiSchema.builder().type("STRING").build(),
            GenaiSchema.builder().type("INTEGER").build(),
          )
        )
        .build()

    val rt = SchemaCodec.toJava(SchemaCodec.fromJava(original))

    assertEquals("OBJECT", rt.type().getOrNull()?.knownEnum()?.name, "type")
    assertEquals("root", rt.description().getOrNull(), "description")
    assertEquals("Root", rt.title().getOrNull(), "title")
    assertEquals(true, rt.nullable().getOrNull(), "nullable")
    assertEquals("custom", rt.format().getOrNull(), "format")
    assertEquals("[a-z]+", rt.pattern().getOrNull(), "pattern")
    assertEquals(1L, rt.minLength().getOrNull(), "minLength")
    assertEquals(9L, rt.maxLength().getOrNull(), "maxLength")
    assertEquals(2L, rt.minItems().getOrNull(), "minItems")
    assertEquals(8L, rt.maxItems().getOrNull(), "maxItems")
    assertEquals(1L, rt.minProperties().getOrNull(), "minProperties")
    assertEquals(5L, rt.maxProperties().getOrNull(), "maxProperties")
    assertEquals(0.5, rt.minimum().getOrNull(), "minimum")
    assertEquals(9.5, rt.maximum().getOrNull(), "maximum")
    assertEquals(listOf("name"), rt.required().getOrNull(), "required")
    assertEquals(listOf("a", "b"), rt.enum_().getOrNull(), "enum")
    assertEquals("a", rt.default_().getOrNull(), "default")
    val props = assertNotNull(rt.properties().getOrNull(), "properties")
    assertEquals("STRING", props["name"]?.type()?.getOrNull()?.knownEnum()?.name, "nested property")
    assertEquals(
      "STRING",
      props["tags"]?.items()?.getOrNull()?.type()?.getOrNull()?.knownEnum()?.name,
      "nested array items",
    )
    assertEquals(
      listOf("STRING", "INTEGER"),
      rt.anyOf().getOrNull()?.map { it.type().getOrNull()?.knownEnum()?.name },
      "anyOf",
    )
  }

  @Test
  fun functionDeclarationCodec_carriesResponseSchema_roundTrip() {
    // A tool declaration's response schema must survive Java -> Kotlin -> Java, not just its
    // parameters, so a model prompted with the tool sees the declared return shape.
    val declaration =
      GenaiFunctionDeclaration.builder()
        .name("get_weather")
        .description("looks up weather")
        .parameters(GenaiSchema.builder().type("OBJECT").build())
        .response(GenaiSchema.builder().type("STRING").description("the forecast").build())
        .build()

    val rt = FunctionDeclarationCodec.toJava(FunctionDeclarationCodec.fromJava(declaration))

    val response = assertNotNull(rt.response().getOrNull(), "response schema should round-trip")
    assertEquals("STRING", response.type().getOrNull()?.knownEnum()?.name, "response type")
    assertEquals("the forecast", response.description().getOrNull(), "response description")
  }

  @Test
  fun asJavaRunner_groundingMetadataWithoutImageSearchQueries_streamsTheEvent() {
    // The Java runAsync API converts every engine event, so a missing list must not throw.
    val javaRunner =
      KotlinAdkToJava.asJavaRunner(KtInMemoryRunner(agent = GroundedKtAgent(), appName = "app"))

    val events =
      javaRunner
        .runAsync(
          "u",
          "s",
          GenaiContent.builder().role("user").parts(GenaiPart.fromText("hi")).build(),
          JavaRunConfig.builder().autoCreateSession(true).build(),
        )
        .toList()
        .blockingGet()

    val metadata = assertNotNull(events.firstNotNullOfOrNull { it.groundingMetadata().getOrNull() })
    assertThat(metadata.webSearchQueries()).hasValue(listOf("q"))
    assertThat(metadata.imageSearchQueries()).isEmpty()
  }

  @Test
  fun groundingMetadataCodec_carriesMapsChunkText_roundTrip() {
    // A maps grounding chunk's text (the place answer) must survive Java -> Kotlin -> Java; the
    // Kotlin type models it, so dropping it loses the maps answer.
    val metadata =
      GenaiGroundingMetadata.builder()
        .groundingChunks(
          listOf(
            GenaiGroundingChunk.builder()
              .maps(
                GenaiGroundingChunkMaps.builder()
                  .uri("https://maps.test/p")
                  .title("Cafe")
                  .placeId("places/abc")
                  .text("Open until 9pm.")
                  .build()
              )
              .build()
          )
        )
        .build()

    val rt = GroundingMetadataCodec.toJava(GroundingMetadataCodec.fromJava(metadata))

    val maps =
      assertNotNull(
        rt.groundingChunks().getOrNull()?.firstNotNullOfOrNull { it.maps().getOrNull() },
        "maps chunk should round-trip",
      )
    assertEquals("Open until 9pm.", maps.text().getOrNull(), "maps chunk text")
    assertEquals("places/abc", maps.placeId().getOrNull(), "maps chunk placeId")
  }

  @Test
  fun asKtSessionService_groundingMetadata_survivesTheJavaStore() = runBlocking {
    // Kotlin's Gemini leaves imageSearchQueries unset on a Google Search answer.
    val sessions = JavaAdkToKt.asKtSessionService(JavaInMemorySessionService())
    val key = KtSessionKey("app", "u", "s")
    val session = sessions.createSession(key)
    val webSearch = KtGroundingMetadata(webSearchQueries = listOf("tallest building"))
    val imageSearch = KtGroundingMetadata(imageSearchQueries = listOf("cat"))

    for (grounding in listOf(webSearch, imageSearch)) {
      val unused =
        sessions.appendEvent(session, KtEvent(author = "model", groundingMetadata = grounding))
    }

    val stored = assertNotNull(sessions.getSession(key)).events.map { it.groundingMetadata }
    assertEquals(listOf(webSearch, imageSearch), stored)
  }

  @Test
  fun asKtSessionService_listEvents_carriesNextPageToken() = runBlocking {
    // The listEvents bridge must carry nextPageToken, or a paged Java service's continuation token
    // is silently lost crossing to the Kotlin engine.
    val delegate = JavaInMemorySessionService()
    val javaSessions =
      object : JavaBaseSessionService {
        override fun listEvents(appName: String, userId: String, sessionId: String) =
          Single.just(
            JavaListEventsResponse.builder()
              .events(emptyList<JavaEvent>())
              .nextPageToken("next-page")
              .build()
          )

        @Suppress("OVERRIDE_DEPRECATION")
        override fun createSession(
          appName: String,
          userId: String,
          state: ConcurrentMap<String, Any>?,
          sessionId: String?,
        ): Single<JavaSession> = delegate.createSession(appName, userId, state, sessionId)

        override fun getSession(
          appName: String,
          userId: String,
          sessionId: String,
          config: Optional<JavaGetSessionConfig>,
        ): Maybe<JavaSession> = delegate.getSession(appName, userId, sessionId, config)

        override fun listSessions(appName: String, userId: String) =
          delegate.listSessions(appName, userId)

        override fun deleteSession(appName: String, userId: String, sessionId: String) =
          delegate.deleteSession(appName, userId, sessionId)
      }

    val response =
      JavaAdkToKt.asKtSessionService(javaSessions).listEvents(KtSessionKey("app", "u", "s"))

    assertEquals(
      "next-page",
      response.nextPageToken,
      "nextPageToken must cross the Java -> Kotlin listEvents bridge",
    )
  }

  @Test
  fun partCodec_toolCallAndToolResponse_roundTrip() {
    // Server-side tool call/response parts are modeled by the Kotlin Part, so they must survive
    // Java -> Kotlin -> Java rather than being dropped as an unmapped kind.
    val call =
      GenaiPart.builder()
        .toolCall(
          GenaiToolCall.builder()
            .id("call-1")
            .toolType("GOOGLE_SEARCH_WEB")
            .args(mapOf("q" to "adk"))
            .build()
        )
        .build()
    val response =
      GenaiPart.builder()
        .toolResponse(
          GenaiToolResponse.builder()
            .id("call-1")
            .toolType("URL_CONTEXT")
            .response(mapOf("ok" to true))
            .build()
        )
        .build()

    val rtCall =
      assertNotNull(PartCodec.toJavaOrThrow(PartCodec.fromJavaOrThrow(call)).toolCall().getOrNull())
    assertEquals("call-1", rtCall.id().getOrNull(), "toolCall id")
    assertEquals(
      "GOOGLE_SEARCH_WEB",
      rtCall.toolType().getOrNull()?.toString(),
      "toolCall toolType",
    )
    assertEquals(
      mapOf<String, Any>("q" to "adk"),
      assertNotNull(rtCall.args().getOrNull()),
      "toolCall args",
    )

    val rtResponse =
      assertNotNull(
        PartCodec.toJavaOrThrow(PartCodec.fromJavaOrThrow(response)).toolResponse().getOrNull()
      )
    assertEquals("call-1", rtResponse.id().getOrNull(), "toolResponse id")
    assertEquals(
      "URL_CONTEXT",
      rtResponse.toolType().getOrNull()?.toString(),
      "toolResponse toolType",
    )
    assertEquals(
      mapOf<String, Any>("ok" to true),
      assertNotNull(rtResponse.response().getOrNull()),
      "toolResponse response",
    )
  }

  @Test
  fun partCodec_mediaResolution_roundTrip() {
    // Part-level media resolution is now modeled by the Kotlin Part, so a part carrying only it
    // must
    // survive Java -> Kotlin -> Java rather than being dropped as an unmapped kind.
    val part =
      GenaiPart.builder()
        .mediaResolution(
          GenaiPartMediaResolution.builder()
            .level("MEDIA_RESOLUTION_ULTRA_HIGH")
            .numTokens(256)
            .build()
        )
        .build()

    val rt =
      assertNotNull(
        PartCodec.toJavaOrThrow(PartCodec.fromJavaOrThrow(part)).mediaResolution().getOrNull(),
        "mediaResolution should round-trip",
      )
    assertEquals(
      "MEDIA_RESOLUTION_ULTRA_HIGH",
      rt.level().getOrNull()?.knownEnum()?.name,
      "media resolution level",
    )
    assertEquals(256, rt.numTokens().getOrNull(), "media resolution numTokens")
  }

  @Test
  fun partCodec_mediaResolution_unknownLevel_mapsToUnspecified() {
    // genai reports an unrecognized level as PART_MEDIA_RESOLUTION_LEVEL_UNSPECIFIED; the codec
    // maps
    // a present-but-unknown level to MEDIA_RESOLUTION_UNSPECIFIED rather than dropping it to null.
    val part =
      GenaiPart.builder()
        .mediaResolution(GenaiPartMediaResolution.builder().level("SOMETHING_NEW").build())
        .build()

    val rt =
      assertNotNull(
        PartCodec.toJavaOrThrow(PartCodec.fromJavaOrThrow(part)).mediaResolution().getOrNull(),
        "mediaResolution should round-trip",
      )
    assertEquals(
      "MEDIA_RESOLUTION_UNSPECIFIED",
      rt.level().getOrNull()?.knownEnum()?.name,
      "unknown level maps to MEDIA_RESOLUTION_UNSPECIFIED",
    )
  }

  @Test
  fun partCodec_mediaResolution_absentLevel_staysNull() {
    // A media resolution with no level keeps a null level, not MEDIA_RESOLUTION_UNSPECIFIED.
    val part =
      GenaiPart.builder()
        .mediaResolution(GenaiPartMediaResolution.builder().numTokens(64).build())
        .build()

    val rt =
      assertNotNull(
        PartCodec.toJavaOrThrow(PartCodec.fromJavaOrThrow(part)).mediaResolution().getOrNull(),
        "mediaResolution should round-trip",
      )
    assertNull(rt.level().getOrNull(), "absent level stays absent")
    assertEquals(64, rt.numTokens().getOrNull(), "numTokens")
  }

  @Test
  fun partCodec_executableCode_roundTrip() {
    // executableCode is modeled by the Kotlin Part, so it must survive Java -> Kotlin -> Java with
    // its language and id - exercising executableCodeToJava as well as the fromJava direction.
    val part =
      GenaiPart.builder()
        .executableCode(
          GenaiExecutableCode.builder().code("print(1)").language("PYTHON").id("ec1").build()
        )
        .build()

    val rt =
      assertNotNull(
        PartCodec.toJavaOrThrow(PartCodec.fromJavaOrThrow(part)).executableCode().getOrNull(),
        "executableCode should round-trip",
      )
    assertEquals("print(1)", rt.code().getOrNull(), "executableCode code")
    assertEquals("PYTHON", rt.language().getOrNull()?.knownEnum()?.name, "executableCode language")
    assertEquals("ec1", rt.id().getOrNull(), "executableCode id")
  }

  @Test
  fun partCodec_codeExecutionResult_roundTrip() {
    // codeExecutionResult is modeled by the Kotlin Part, so its outcome, output and id must survive
    // Java -> Kotlin -> Java, exercising codeExecutionResultToJava as well as the fromJava
    // direction.
    val part =
      GenaiPart.builder()
        .codeExecutionResult(
          GenaiCodeExecutionResult.builder().outcome("OUTCOME_OK").output("done").id("ec1").build()
        )
        .build()

    val rt =
      assertNotNull(
        PartCodec.toJavaOrThrow(PartCodec.fromJavaOrThrow(part)).codeExecutionResult().getOrNull(),
        "codeExecutionResult should round-trip",
      )
    assertEquals(
      "OUTCOME_OK",
      rt.outcome().getOrNull()?.knownEnum()?.name,
      "codeExecutionResult outcome",
    )
    assertEquals("done", rt.output().getOrNull(), "codeExecutionResult output")
    assertEquals("ec1", rt.id().getOrNull(), "codeExecutionResult id")
  }

  @Test
  fun partCodec_emptyPart_isDropped() {
    // A part with no field the Kotlin Part can represent is dropped rather than crossing the
    // interop
    // as an empty part.
    assertNull(PartCodec.fromJava(GenaiPart.builder().build()))
  }

  @Test
  fun generateContentConfigCodec_fromJava_carriesNewFields() {
    // The Java -> Kotlin direction must carry the newly-mapped config fields (seed,
    // responseModalities and the function-calling mode), not only the toJava direction.
    val javaConfig =
      GenaiGenerateContentConfig.builder()
        .seed(7)
        .responseModalities(listOf("TEXT", "IMAGE"))
        .toolConfig(
          GenaiToolConfig.builder()
            .functionCallingConfig(GenaiFunctionCallingConfig.builder().mode("ANY").build())
            .build()
        )
        .build()

    val ktConfig = GenerateContentConfigCodec.fromJava(javaConfig)

    assertEquals(7, ktConfig.seed, "seed")
    assertEquals(listOf("TEXT", "IMAGE"), ktConfig.responseModalities, "responseModalities")
    assertEquals(
      KtFunctionCallingConfigMode.ANY,
      ktConfig.toolConfig?.functionCallingConfig?.mode,
      "function calling mode",
    )
  }

  @Test
  fun generateContentConfigCodec_carriesContinuationToken() {
    val token = byteArrayOf(0, 1, 2, -1)

    val javaConfig = GenerateContentConfigCodec.toJava(KtConfig(continuationToken = token))
    val ktConfig =
      GenerateContentConfigCodec.fromJava(
        GenaiGenerateContentConfig.builder().continuationToken(token).build()
      )

    assertContentEquals(token, javaConfig.continuationToken().getOrNull(), "toJava")
    assertContentEquals(token, ktConfig.continuationToken, "fromJava")
  }

  @Test
  fun generateContentConfigCodec_carriesCodeExecutionTool() {
    // A code-execution tool must not cross as an empty tool, which Gemini rejects.
    val javaConfig =
      GenerateContentConfigCodec.toJava(
        KtConfig(tools = listOf(KtTool(codeExecution = KtToolCodeExecution())))
      )
    val ktConfig =
      GenerateContentConfigCodec.fromJava(
        GenaiGenerateContentConfig.builder()
          .tools(
            listOf(
              GenaiTool.builder().codeExecution(GenaiToolCodeExecution.builder().build()).build()
            )
          )
          .build()
      )

    assertTrue(
      javaConfig.tools().getOrNull()?.singleOrNull()?.codeExecution()?.isPresent == true,
      "toJava",
    )
    assertNotNull(ktConfig.tools?.singleOrNull()?.codeExecution, "fromJava")
  }

  @Test
  fun partCodec_functionResponseScheduling_crossesBothWays() {
    for (scheduling in KtFunctionResponseScheduling.entries) {
      val javaPart =
        GenaiPart.builder()
          .functionResponse(
            GenaiFunctionResponse.builder().name("f").scheduling(scheduling.name).build()
          )
          .build()
      val ktPart =
        KtPart(functionResponse = KtFunctionResponse(name = "f", scheduling = scheduling))

      assertEquals(
        scheduling,
        PartCodec.fromJavaOrThrow(javaPart).functionResponse?.scheduling,
        "fromJava $scheduling",
      )
      assertEquals(
        scheduling.name,
        PartCodec.toJavaOrThrow(ktPart)
          .functionResponse()
          .getOrNull()
          ?.scheduling()
          ?.getOrNull()
          ?.toString(),
        "toJava $scheduling",
      )
    }
    val unscheduled =
      GenaiPart.builder()
        .functionResponse(GenaiFunctionResponse.builder().name("f").build())
        .build()
    assertNull(PartCodec.fromJavaOrThrow(unscheduled).functionResponse?.scheduling, "absent")
  }

  @Test
  fun partCodec_functionResponseMedia_crossesBothWays() {
    // Media a tool returned beside its response must reach the other side, inline and by URI.
    val bytes = byteArrayOf(1, 2, 3)
    val inline =
      GenaiFunctionResponsePart.builder()
        .inlineData(
          GenaiFunctionResponseBlob.builder()
            .data(bytes)
            .mimeType("image/png")
            .displayName("chart")
            .build()
        )
        .build()
    val byUri =
      GenaiFunctionResponsePart.builder()
        .fileData(
          GenaiFunctionResponseFileData.builder()
            .fileUri("gs://bucket/report.pdf")
            .mimeType("application/pdf")
            .displayName("report")
            .build()
        )
        .build()
    val javaPart =
      GenaiPart.builder()
        .functionResponse(GenaiFunctionResponse.builder().name("f").parts(inline, byUri).build())
        .build()

    val kt = assertNotNull(PartCodec.fromJavaOrThrow(javaPart).functionResponse)
    assertEquals(2, kt.parts.size)
    val ktBlob = assertNotNull(kt.parts[0].inlineData)
    assertContentEquals(bytes, ktBlob.data)
    assertEquals("image/png", ktBlob.mimeType)
    assertEquals("chart", ktBlob.displayName)
    assertNull(kt.parts[0].fileData)
    assertEquals(
      KtFunctionResponseFileData(
        mimeType = "application/pdf",
        displayName = "report",
        fileUri = "gs://bucket/report.pdf",
      ),
      kt.parts[1].fileData,
    )
    assertNull(kt.parts[1].inlineData)

    val back =
      assertNotNull(PartCodec.toJavaOrThrow(KtPart(functionResponse = kt)).functionResponse().get())
    assertEquals(2, back.parts().get().size)
    val (backInline, backByUri) = back.parts().get()
    val backBlob = backInline.inlineData().get()
    assertContentEquals(bytes, backBlob.data().get())
    assertEquals("image/png", backBlob.mimeType().get())
    assertEquals("chart", backBlob.displayName().get())
    assertFalse(backInline.fileData().isPresent)
    val backFile = backByUri.fileData().get()
    assertEquals("gs://bucket/report.pdf", backFile.fileUri().get())
    assertEquals("application/pdf", backFile.mimeType().get())
    assertEquals("report", backFile.displayName().get())
    assertFalse(backByUri.inlineData().isPresent)
  }

  @Test
  fun partCodec_functionResponseWithoutMedia_carriesNoParts() {
    val javaPart =
      GenaiPart.builder()
        .functionResponse(GenaiFunctionResponse.builder().name("f").build())
        .build()

    assertEquals(emptyList(), PartCodec.fromJavaOrThrow(javaPart).functionResponse?.parts)
    val emptyParts =
      GenaiPart.builder()
        .functionResponse(GenaiFunctionResponse.builder().name("f").parts(emptyList()).build())
        .build()
    assertEquals(emptyList(), PartCodec.fromJavaOrThrow(emptyParts).functionResponse?.parts)
    // No empty parts list on the Java side, so the response serializes as it did before.
    assertFalse(
      PartCodec.toJavaOrThrow(KtPart(functionResponse = KtFunctionResponse(name = "f")))
        .functionResponse()
        .get()
        .parts()
        .isPresent
    )
  }

  @Test
  fun partCodec_sparseFunctionResponseMedia_crossesBothWays() {
    // Unset media fields must stay unset both ways, not fail in the genai builders.
    val bytes = byteArrayOf(1)
    val javaPart =
      GenaiPart.builder()
        .functionResponse(
          GenaiFunctionResponse.builder()
            .name("f")
            .parts(
              GenaiFunctionResponsePart.builder()
                .inlineData(GenaiFunctionResponseBlob.builder().data(bytes).build())
                .build(),
              GenaiFunctionResponsePart.builder()
                .fileData(GenaiFunctionResponseFileData.builder().fileUri("gs://b/o").build())
                .build(),
              GenaiFunctionResponsePart.builder().build(),
            )
            .build()
        )
        .build()

    val kt = assertNotNull(PartCodec.fromJavaOrThrow(javaPart).functionResponse)
    assertEquals(
      listOf(
        KtFunctionResponsePart(inlineData = KtFunctionResponseBlob(data = bytes)),
        KtFunctionResponsePart(fileData = KtFunctionResponseFileData(fileUri = "gs://b/o")),
        KtFunctionResponsePart(),
      ),
      kt.parts,
    )

    val (blobOnly, uriOnly, empty) =
      PartCodec.toJavaOrThrow(KtPart(functionResponse = kt)).functionResponse().get().parts().get()
    val backBlob = blobOnly.inlineData().get()
    assertContentEquals(bytes, backBlob.data().get())
    assertFalse(backBlob.mimeType().isPresent)
    val backFile = uriOnly.fileData().get()
    assertEquals("gs://b/o", backFile.fileUri().get())
    assertFalse(backFile.mimeType().isPresent)
    assertFalse(empty.inlineData().isPresent || empty.fileData().isPresent)
  }

  @Test
  fun partCodec_functionResponseScheduling_unknownValue_mapsToUnspecified() {
    val part =
      GenaiPart.builder()
        .functionResponse(
          GenaiFunctionResponse.builder().name("f").scheduling("SOMETHING_NEW").build()
        )
        .build()

    assertEquals(
      KtFunctionResponseScheduling.SCHEDULING_UNSPECIFIED,
      PartCodec.fromJavaOrThrow(part).functionResponse?.scheduling,
    )
  }

  @Test
  fun ktRunner_javaBuiltInCodeExecutionTool_reachesTheKotlinModel(): Unit = runBlocking {
    // ADK Java's BuiltInCodeExecutionTool adds its tool in processLlmRequest, which must reach the
    // Kotlin model's request.
    val model = RecordingKtModel()
    val agent =
      KtLlmAgent(
        name = "a",
        model = model,
        tools = listOf(JavaAdkToKt.asKtTool(JavaBuiltInCodeExecutionTool())),
      )

    KtInMemoryRunner(app = KtApp(appName = "app", rootAgent = agent)).turn()

    val tools = assertNotNull(model.requests.firstOrNull()?.config?.tools, "the request's tools")
    assertNotNull(tools.singleOrNull()?.codeExecution, "the code-execution tool")
  }

  @Test
  fun ktRunner_kotlinCodeExecutionTool_survivesABridgedJavaPlugin(): Unit = runBlocking {
    // Every bridged Java plugin re-reads the request after beforeModelCallback, so the round trip
    // must keep the Kotlin code-execution tool.
    val model = RecordingKtModel()
    val agent = KtLlmAgent(name = "a", model = model, tools = listOf(KtBuiltInCodeExecutionTool()))
    val app =
      KtApp(
        appName = "app",
        rootAgent = agent,
        plugins = listOf(JavaAdkToKt.asKtPlugin(CountingJavaPlugin())),
      )

    KtInMemoryRunner(app = app).turn()

    val tools = assertNotNull(model.requests.firstOrNull()?.config?.tools, "the request's tools")
    assertNotNull(tools.singleOrNull()?.codeExecution, "the code-execution tool")
  }

  @Test
  fun ktRunner_nativeToolResponseScheduling_reachesTheJavaModel() = runBlocking {
    val tool =
      object : KtBaseTool("scheduled", "answers silently") {
        override val responseScheduling = KtFunctionResponseScheduling.SILENT

        override fun declaration() = KtFunctionDeclaration(name = name, description = description)

        override suspend fun run(context: KtToolContext, args: Map<String, Any?>): Any =
          mapOf("ok" to true)
      }
    val model =
      SequentialJavaModel(listOf(modelFunctionCall("scheduled", emptyMap()), modelText("done")))
    val agent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model), tools = listOf(tool))

    KtInMemoryRunner(app = KtApp(appName = "app", rootAgent = agent)).turn()

    val response =
      assertNotNull(
        model.requests
          .flatMap { it.contents() }
          .flatMap { it.parts().getOrNull().orEmpty() }
          .firstNotNullOfOrNull { it.functionResponse().getOrNull() },
        "the tool's function response in a later request",
      )
    assertEquals("SILENT", response.scheduling().getOrNull()?.toString())
  }

  @Test
  fun ktRunner_functionResponseMediaInHistory_reachesTheJavaModel() = runBlocking {
    // Media a tool returned, stored with its function response, must reach the Java model.
    val bytes = byteArrayOf(1, 2, 3)
    val model = SequentialJavaModel(listOf(modelText("done")))
    val agent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model))
    val runner = KtInMemoryRunner(app = KtApp(appName = "app", rootAgent = agent))
    val session = runner.sessionService.createSession(KtSessionKey("app", "u", "s"))
    val call = KtPart(functionCall = KtFunctionCall(name = "render", id = "c1"))
    val answer =
      KtPart(
        functionResponse =
          KtFunctionResponse(
            name = "render",
            id = "c1",
            response = mapOf("status" to "rendered"),
            parts =
              listOf(
                KtFunctionResponsePart(
                  inlineData = KtFunctionResponseBlob(mimeType = "image/png", data = bytes)
                )
              ),
          )
      )
    for (event in
      listOf(
        KtEvent(author = "a", content = KtContent(role = "model", parts = listOf(call))),
        KtEvent(author = "user", content = KtContent(role = "user", parts = listOf(answer))),
      )) {
      val unused = runner.sessionService.appendEvent(session, event)
    }

    runner.turn()

    val response =
      assertNotNull(
        model.requests
          .flatMap { it.contents() }
          .flatMap { it.parts().getOrNull().orEmpty() }
          .firstNotNullOfOrNull { it.functionResponse().getOrNull() },
        "the stored function response in the request",
      )
    val media = assertNotNull(response.parts().getOrNull()?.singleOrNull()?.inlineData()?.get())
    assertEquals("image/png", media.mimeType().getOrNull())
    assertContentEquals(bytes, media.data().getOrNull())
  }

  @Test
  fun llmResponseCodec_carriesContinuationFinishReason() {
    val ktResponse =
      LlmResponseCodec.fromJava(
        JavaLlmResponse.builder()
          .finishReason(GenaiFinishReason(GenaiFinishReason.Known.CONTINUATION))
          .build()
      )
    val javaResponse =
      LlmResponseCodec.toJava(KtLlmResponse(finishReason = KtFinishReason.CONTINUATION))

    assertEquals(KtFinishReason.CONTINUATION, ktResponse.finishReason, "fromJava")
    assertEquals("CONTINUATION", javaResponse.finishReason().getOrNull()?.toString(), "toJava")
  }

  @Test
  fun finishReasonCodecs_mapReasonKotlinLacksToOther() {
    val unknown = GenaiFinishReason("NEW_FINISH_REASON")

    val response =
      LlmResponseCodec.fromJava(JavaLlmResponse.builder().finishReason(unknown).build())
    val event =
      EventCodec.fromJava(
        JavaEvent.builder()
          .id(JavaEvent.generateEventId())
          .author("a")
          .finishReason(unknown)
          .build()
      )

    assertEquals(KtFinishReason.OTHER, response.finishReason, "LlmResponseCodec")
    assertEquals(KtFinishReason.OTHER, event.finishReason, "EventCodec")
  }

  @Test
  fun llmResponseCodec_matchesFinishReasonIgnoringCase() {
    val response =
      LlmResponseCodec.fromJava(
        JavaLlmResponse.builder().finishReason(GenaiFinishReason("stop")).build()
      )

    assertEquals(KtFinishReason.STOP, response.finishReason)
  }

  @Test
  fun ktRunner_javaPluginModelCallback_readsRunConfig_throughItsInvocationContext() = runBlocking {
    // A Java plugin's beforeModel callback reads callbackContext.invocationContext().runConfig();
    // the callback-context bridge must carry the run's RunConfig, not a default one.
    val seen = AtomicReference<JavaRunConfig?>()
    val plugin =
      object : JavaBasePlugin("model_run_config_plugin") {
        override fun beforeModelCallback(
          callbackContext: JavaCallbackContext,
          llmRequestBuilder: JavaLlmRequest.Builder,
        ): Maybe<JavaLlmResponse> {
          seen.set(callbackContext.invocationContext().runConfig())
          return Maybe.empty()
        }
      }
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent =
              KtLlmAgent(
                name = "a",
                model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
              ),
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    runner
      .runAsync(
        userId = "u",
        sessionId = "s",
        newMessage = KtContent.fromText("user", "go"),
        runConfig = KtRunConfig(streamingMode = KtStreamingMode.SSE, maxLlmCalls = 7),
      )
      .toList()

    val config =
      assertNotNull(seen.get(), "the model callback should have been handed a run config")
    assertEquals(
      JavaRunConfig.StreamingMode.SSE,
      config.streamingMode(),
      "streamingMode should map",
    )
    assertEquals(7, config.maxLlmCalls(), "maxLlmCalls should map")
  }

  @Test
  fun ktRunner_javaPluginModelCallbackSetsBranch_throwsRatherThanSilentlyIgnoringIt() =
    runBlocking {
      // The callback-context bridge must reject a branch write the same way the tool-context one
      // does: a silent no-op would leave the plugin believing it had re-scoped the invocation.
      val error = AtomicReference<Throwable?>()
      val plugin =
        object : JavaBasePlugin("model_branch_plugin") {
          override fun beforeModelCallback(
            callbackContext: JavaCallbackContext,
            llmRequestBuilder: JavaLlmRequest.Builder,
          ): Maybe<JavaLlmResponse> {
            try {
              callbackContext.invocationContext().branch("custom-branch")
            } catch (e: UnsupportedOperationException) {
              error.set(e)
            }
            return Maybe.empty()
          }
        }
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent =
                KtLlmAgent(
                  name = "a",
                  model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
                ),
              plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
            )
        )

      val events =
        runner
          .runAsync(
            userId = "u",
            sessionId = "s",
            newMessage = KtContent.fromText("user", "go"),
            runConfig = KtRunConfig(),
          )
          .toList()

      assertTrue(
        error.get() is UnsupportedOperationException,
        "setting the branch from a model callback should be rejected, got ${error.get()}",
      )
      assertTrue(events.isNotEmpty(), "the run itself should still complete")
    }

  @Test
  fun ktRunner_javaPluginBeforeAgentEndsInvocation_stopsTheAgentBeforeTheModelRuns() = runBlocking {
    // Ending the invocation from a before-agent callback must reach the engine: BaseAgent honors
    // isEndOfInvocation, so the agent's model is never called. A silent no-op would run it anyway.
    val model = SequentialJavaModel(listOf(modelText("should not run")))
    val plugin =
      object : JavaBasePlugin("ending_plugin") {
        override fun beforeAgentCallback(
          agent: JavaBaseAgent,
          callbackContext: JavaCallbackContext,
        ): Maybe<GenaiContent> {
          callbackContext.invocationContext().setEndInvocation(true)
          return Maybe.empty()
        }
      }
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model)),
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    runner
      .runAsync(
        userId = "u",
        sessionId = "s",
        newMessage = KtContent.fromText("user", "go"),
        runConfig = KtRunConfig(),
      )
      .toList()

    assertTrue(
      model.requests.isEmpty(),
      "ending the invocation in before-agent should stop the agent before it calls the model",
    )
  }

  @Test
  fun sessionCodec_nullLastUpdateTime_mapsToEpoch() {
    // A Java session can carry a null lastUpdateTime; the bridge must map it to the epoch instead
    // of throwing, matching the Java builder's own default.
    val javaSession = JavaSession.builder("s").appName("app").userId("u").build()
    javaSession.lastUpdateTime(null)

    val ktSession = SessionCodec.fromJava(javaSession)

    assertEquals(0L, ktSession.lastUpdateTime.toEpochMilliseconds())
  }

  @Test
  fun reconcileActions_carriesSkipSummarizationAndAgentState() {
    // Signals with an engine counterpart the live view cannot write through are carried here, so a
    // plugin (not only a tool) setting them reaches the engine.
    val java = JavaEventActions()
    java.setSkipSummarization(true)
    java.setAgentState(mapOf("resume" to "here"))
    val kt = KtEventActions()

    reconcileActionsToKt(java, kt)

    assertEquals(true, kt.skipSummarization)
    assertEquals<Map<String, Any?>?>(mapOf("resume" to "here"), agentStateToJava(kt.agentState))
  }

  @Test
  fun reconcileActions_requestedAuthConfigs_throws() {
    // No engine counterpart: fail loud rather than dropping the write.
    val java = JavaEventActions()
    java.setRequestedAuthConfigs(mapOf("tool" to mapOf("scheme" to "x")))

    assertFailsWith<IllegalArgumentException> { reconcileActionsToKt(java, KtEventActions()) }
  }

  @Test
  fun reconcileActions_deletedArtifactIds_throws() {
    val java = JavaEventActions()
    java.setDeletedArtifactIds(setOf("file.txt"))

    assertFailsWith<IllegalArgumentException> { reconcileActionsToKt(java, KtEventActions()) }
  }

  @Test
  fun ktEventActionsView_deprecatedSetters_writeThroughRatherThanDrop() {
    // The deprecated setStateDelta/setEndInvocation reassign base fields the overridden getters
    // never read; the live view must still land them on the engine's actions.
    val kt = KtEventActions()
    val view = KtEventActionsToJavaView(kt)

    @Suppress("DEPRECATION") view.setStateDelta(ConcurrentHashMap(mapOf("k" to "v")))
    @Suppress("DEPRECATION") view.setEndInvocation(true)

    assertEquals("v", kt.stateDelta["k"], "setStateDelta should reach the Kotlin delta")
    assertTrue(kt.endOfAgent, "setEndInvocation should reach the Kotlin actions")
  }

  @Test
  fun ktEventActionsView_rewindBeforeInvocationId_readsAndWritesThrough() {
    // A marker set in place by a Java tool must reach the engine's actions.
    val kt = KtEventActions(rewindBeforeInvocationId = "inv1")
    val view = KtEventActionsToJavaView(kt)

    assertEquals(
      "inv1",
      view.rewindBeforeInvocationId().getOrNull(),
      "the view should read through",
    )
    view.setRewindBeforeInvocationId("inv2")
    assertEquals("inv2", kt.rewindBeforeInvocationId, "the view should write through")
  }

  @Test
  fun reconcileActions_carriesRewindBeforeInvocationId() {
    // A Java tool that replaces its actions (setActions) must still carry the marker.
    val kt = KtEventActions()

    reconcileActionsToKt(JavaEventActions.builder().rewindBeforeInvocationId("inv1").build(), kt)

    assertEquals("inv1", kt.rewindBeforeInvocationId)
  }

  @Test
  fun stateValueFromJava_nullMapsToRemovalSentinel() {
    // ADK Java treats a null state value as a removal; the bridge must not NPE on the runAsync
    // path.
    assertEquals(KtState.REMOVED, stateValueFromJava(null))
  }

  @Test
  fun ktRunner_javaPluginOnRunErrorCallback_firesWhenRunFails() = runBlocking {
    // A bridged Java plugin's onRunErrorCallback fires (notification-only) when the run fails, and
    // the error still propagates to the caller.
    val plugin = OnRunErrorJavaPlugin()
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = FailingKtAgent(),
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    val thrown = assertFailsWith<RuntimeException> { runner.turn() }

    // The plugin was notified exactly once, with the same error instance that failed the run.
    assertEquals(1, plugin.errors.size)
    assertSame(thrown, plugin.errors.single())
  }

  @Test
  fun ktRunner_javaPluginRequestsUnsupportedAuthConfig_failsRatherThanDroppingIt() = runBlocking {
    // Proves the plugin path reconciles its actions: an unsupported write from a plugin callback
    // fails the run rather than being silently dropped.
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent =
              KtLlmAgent(
                name = "a",
                model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
              ),
            plugins = listOf(JavaAdkToKt.asKtPlugin(AuthConfigRequestingJavaPlugin())),
          )
      )

    val failure =
      assertFailsWith<IllegalArgumentException> {
        runner
          .runAsync(
            userId = "u",
            sessionId = "s",
            newMessage = KtContent.fromText("user", "go"),
            runConfig = KtRunConfig(),
          )
          .toList()
      }

    assertTrue(
      failure.message?.contains("requestedAuthConfigs") == true,
      "the failure should name the unsupported field, got ${failure.message}",
    )
  }

  @Test
  @Suppress("DEPRECATION") // Sets the deprecated grouping override to check that it is rejected.
  fun runConfigFromJava_settingsNoRunCanHonor_failNamingThem() {
    val java =
      JavaRunConfig.builder()
        .avatarConfig(GenaiAvatarConfig.builder().avatarName("a").build())
        .groupFunctionResponsesInHistoryOverride(Optional.of(true))
        .dollarEscapedPlaceholders(true)
        .build()

    val failure = assertFailsWith<IllegalArgumentException> { RunConfigCodec.fromJava(java) }

    assertEquals(
      "RunConfig settings not supported by the ADK Kotlin engine: " +
        "[avatarConfig, groupFunctionResponsesInHistoryOverride, dollarEscapedPlaceholders]",
      failure.message,
    )
  }

  @Test
  fun runConfigFromJava_unsupportedField_failsRatherThanDroppingIt() {
    val java = JavaRunConfig.builder().maxLlmCalls(5).saveInputBlobsAsArtifacts(true).build()

    val failure = assertFailsWith<IllegalArgumentException> { RunConfigCodec.fromJava(java) }

    assertTrue(
      failure.message?.contains("saveInputBlobsAsArtifacts") == true,
      "the failure should name the unsupported field, got ${failure.message}",
    )
  }

  @Test
  fun runConfigFromJava_dollarEscapedPlaceholders_failsRatherThanDroppingIt() {
    val java = JavaRunConfig.builder().dollarEscapedPlaceholders(true).build()

    val failure = assertFailsWith<IllegalArgumentException> { RunConfigCodec.fromJava(java) }

    assertTrue(
      failure.message?.contains("dollarEscapedPlaceholders") == true,
      "the failure should name dollarEscapedPlaceholders, got ${failure.message}",
    )
  }

  @Test
  fun runConfigFromJava_bidiStreaming_failsRatherThanDowngradingToNone() {
    val java = JavaRunConfig.builder().streamingMode(JavaRunConfig.StreamingMode.BIDI).build()

    val failure = assertFailsWith<IllegalArgumentException> { RunConfigCodec.fromJava(java) }

    assertTrue(
      "streamingMode=BIDI (use runLive)" in failure.message.orEmpty(),
      "the failure should name BIDI and point to runLive, got ${failure.message}",
    )
  }

  @Test
  fun runConfigFromJava_supportedFields_convert() {
    val java =
      JavaRunConfig.builder()
        .maxLlmCalls(5)
        .streamingMode(JavaRunConfig.StreamingMode.SSE)
        .customMetadata(mapOf("k" to "v"))
        .build()

    val kt = RunConfigCodec.fromJava(java)

    assertEquals(5, kt.maxLlmCalls)
    assertEquals(KtStreamingMode.SSE, kt.streamingMode)
    assertEquals<Map<String, Any?>?>(mapOf("k" to "v"), kt.customMetadata)
  }

  @Test
  fun runConfigFromJava_toolExecutionMode_maps() {
    fun fromJava(mode: JavaRunConfig.ToolExecutionMode) =
      RunConfigCodec.fromJava(JavaRunConfig.builder().toolExecutionMode(mode).build())
        .toolExecutionMode

    assertEquals(
      KtToolExecutionMode.PARALLEL,
      fromJava(JavaRunConfig.ToolExecutionMode.NONE),
      "NONE should default to PARALLEL",
    )
    assertEquals(KtToolExecutionMode.PARALLEL, fromJava(JavaRunConfig.ToolExecutionMode.PARALLEL))
    assertEquals(
      KtToolExecutionMode.PARALLEL,
      fromJava(JavaRunConfig.ToolExecutionMode.PARALLEL_SUBSCRIBE),
    )
    assertEquals(
      KtToolExecutionMode.SEQUENTIAL,
      fromJava(JavaRunConfig.ToolExecutionMode.SEQUENTIAL),
    )
  }

  @Test
  fun runConfigToJava_toolExecutionMode_maps() {
    fun toJava(mode: KtToolExecutionMode) =
      RunConfigCodec.toJava(KtRunConfig(toolExecutionMode = mode)).toolExecutionMode()

    assertEquals(JavaRunConfig.ToolExecutionMode.PARALLEL, toJava(KtToolExecutionMode.PARALLEL))
    assertEquals(JavaRunConfig.ToolExecutionMode.SEQUENTIAL, toJava(KtToolExecutionMode.SEQUENTIAL))
  }

  @Test
  fun toJavaLive_foldsTheAgentConfigIntoTheLiveConfig() {
    // A Java model reads only the live config, so the agent's settings are folded into it.
    val both =
      LlmRequestCodec.toJavaLive(
          KtLlmRequest(config = foldAgentConfig(), liveConnectConfig = foldLiveConfig())
        )
        .liveConnectConfig()
    val agentOnly =
      LlmRequestCodec.toJavaLive(KtLlmRequest(config = foldAgentConfig())).liveConnectConfig()

    assertEquals(
      mapOf(
        "instruction" to "agent",
        "tool" to "agent",
        "thinkingBudget" to 16,
        "safety" to GenaiHarmCategory.Known.HARM_CATEGORY_HATE_SPEECH,
      ),
      both.foldedFields(),
    )
    assertEquals(
      mapOf(
        "instruction" to "agent",
        "tool" to "agent",
        "thinkingBudget" to 16,
        "safety" to GenaiHarmCategory.Known.HARM_CATEGORY_HARASSMENT,
      ),
      agentOnly.foldedFields(),
    )
    assertEquals(Optional.of("system"), agentOnly.systemInstruction().get().role())
    // A live-only setting passes through untouched.
    assertEquals(
      listOf(GenaiModality.Known.TEXT),
      both.responseModalities().get().map { it.knownEnum() },
    )
  }

  @Test
  fun functionDeclarationCodec_toJava_carriesBehavior() {
    // A live run declares a streaming tool non-blocking; the Java model must not see it as
    // blocking.
    val java =
      FunctionDeclarationCodec.toJava(
        KtFunctionDeclaration("f", "d", behavior = KtBehavior.NON_BLOCKING)
      )

    assertEquals(GenaiBehavior.Known.NON_BLOCKING, java.behavior().getOrNull()?.knownEnum())
  }

  @Test
  fun toJavaLive_withoutAModality_asksTheJavaModelForAudio() {
    // Kotlin's live config means audio when it sets no modality; Java's would open as text.
    fun sentModalities(config: KtLiveConnectConfig) =
      LlmRequestCodec.toJavaLive(KtLlmRequest(liveConnectConfig = config))
        .liveConnectConfig()
        .responseModalities()
        .getOrNull()
        .orEmpty()
        .map { it.knownEnum() }

    assertEquals(listOf(GenaiModality.Known.AUDIO), sentModalities(KtLiveConnectConfig()))
    assertEquals(
      listOf(GenaiModality.Known.AUDIO),
      sentModalities(KtLiveConnectConfig(responseModalities = emptyList())),
    )
    assertEquals(
      listOf(GenaiModality.Known.TEXT),
      sentModalities(KtLiveConnectConfig(responseModalities = listOf(KtModality.TEXT))),
    )
  }

  @Test
  fun toJavaLive_withoutAgentInstructionOrTools_dropsTheLiveConfigsOwn() {
    // The agent's instruction and tools replace the live config's, even when unset.
    val liveInstruction = KtContent(role = "system", parts = listOf(KtPart(text = "from live")))
    val liveTools = listOf(KtTool(functionDeclarations = listOf(KtFunctionDeclaration("f", "d"))))

    val config =
      LlmRequestCodec.toJavaLive(
          KtLlmRequest(
            liveConnectConfig =
              KtLiveConnectConfig(
                systemInstruction = liveInstruction,
                tools = liveTools,
                thinkingConfig = KtThinkingConfig(thinkingBudget = 26),
              )
          )
        )
        .liveConnectConfig()

    assertFalse(config.systemInstruction().isPresent, "no instruction should be sent")
    assertTrue(config.tools().getOrNull().isNullOrEmpty(), "the live config's tools stay out")
    // Thinking is not replaced: the live config's own stays when the agent sets none.
    assertEquals(26, config.thinkingConfig().get().thinkingBudget().get())
  }

  @Test
  fun liveConnectConfigCodec_carriesEveryKotlinField() {
    val avatarImage = "png".encodeToByteArray()
    val tools = listOf(KtTool(functionDeclarations = listOf(KtFunctionDeclaration("f", "d"))))
    val thinking = KtThinkingConfig(includeThoughts = true, thinkingBudget = 64)
    val safety =
      listOf(
        KtSafetySetting(
          category = KtHarmCategory.HARM_CATEGORY_HARASSMENT,
          threshold = KtHarmBlockThreshold.BLOCK_ONLY_HIGH,
        )
      )
    val kt =
      KtLiveConnectConfig(
        responseModalities = listOf(KtModality.TEXT),
        temperature = 0.3f,
        topP = 0.9f,
        topK = 7,
        maxOutputTokens = 256,
        mediaResolution = KtMediaResolution.MEDIA_RESOLUTION_LOW,
        seed = 11,
        speechConfig = ktSpeechConfig(),
        thinkingConfig = thinking,
        enableAffectiveDialog = true,
        systemInstruction = KtContent(role = "system", parts = listOf(KtPart(text = "be brief"))),
        tools = tools,
        sessionResumption = KtSessionResumptionConfig(handle = "h", transparent = true),
        inputAudioTranscription = ktTranscriptionConfig(),
        outputAudioTranscription = KtAudioTranscriptionConfig(languageCodes = listOf("en-US")),
        realtimeInputConfig =
          KtRealtimeInputConfig(
            automaticActivityDetection =
              KtAutomaticActivityDetection(
                disabled = true,
                startOfSpeechSensitivity = KtStartSensitivity.START_SENSITIVITY_LOW,
                endOfSpeechSensitivity = KtEndSensitivity.END_SENSITIVITY_HIGH,
                prefixPaddingMs = 20,
                silenceDurationMs = 500,
              ),
            activityHandling = KtActivityHandling.NO_INTERRUPTION,
            turnCoverage = KtTurnCoverage.TURN_INCLUDES_ALL_INPUT,
          ),
        contextWindowCompression =
          KtContextWindowCompressionConfig(
            triggerTokens = 1000L,
            slidingWindow = KtSlidingWindow(targetTokens = 500L),
          ),
        proactivity = KtProactivityConfig(proactiveAudio = true),
        safetySettings = safety,
        explicitVadSignal = true,
        translationConfig =
          KtTranslationConfig(targetLanguageCode = "es", echoTargetLanguage = true),
        avatarConfig =
          KtAvatarConfig(
            avatarName = "a",
            customizedAvatar =
              KtCustomizedAvatar(imageMimeType = "image/png", imageData = avatarImage),
            audioBitrateBps = 16000,
            videoBitrateBps = 500000,
          ),
      )
    // Every Kotlin field is set, and each must reach the Java config under its own name.
    assertEquals(
      emptyList(),
      unsetFieldsOf(kt),
      "set every Kotlin field so the codec is held to carrying it",
    )
    val java = LiveConnectConfigCodec.toJava(kt)
    val json = java.toJson()
    val names =
      KtLiveConnectConfig::class
        .java
        .declaredFields
        .filterNot { Modifier.isStatic(it.modifiers) }
        .map { it.name }
    assertEquals(emptyList(), names.filterNot { "\"$it\"" in json }, "dropped")
    val expected =
      GenaiLiveConnectConfig.builder()
        .responseModalities(listOf(GenaiModality(GenaiModality.Known.TEXT)))
        .temperature(0.3f)
        .topP(0.9f)
        .topK(7f)
        .maxOutputTokens(256)
        .mediaResolution(GenaiMediaResolution(GenaiMediaResolution.Known.MEDIA_RESOLUTION_LOW))
        .seed(11)
        .speechConfig(genaiSpeechConfig())
        .thinkingConfig(
          GenaiThinkingConfig.builder().includeThoughts(true).thinkingBudget(64).build()
        )
        .enableAffectiveDialog(true)
        .systemInstruction(
          GenaiContent.builder().role("system").parts(GenaiPart.fromText("be brief")).build()
        )
        .tools(
          listOf(
            GenaiTool.builder()
              .functionDeclarations(
                listOf(GenaiFunctionDeclaration.builder().name("f").description("d").build())
              )
              .build()
          )
        )
        .sessionResumption(
          GenaiSessionResumptionConfig.builder().handle("h").transparent(true).build()
        )
        .inputAudioTranscription(genaiTranscriptionConfig())
        .outputAudioTranscription(
          GenaiAudioTranscriptionConfig.builder().languageCodes(listOf("en-US")).build()
        )
        .realtimeInputConfig(
          GenaiRealtimeInputConfig.builder()
            .automaticActivityDetection(
              GenaiAutomaticActivityDetection.builder()
                .disabled(true)
                .startOfSpeechSensitivity(
                  GenaiStartSensitivity(GenaiStartSensitivity.Known.START_SENSITIVITY_LOW)
                )
                .endOfSpeechSensitivity(
                  GenaiEndSensitivity(GenaiEndSensitivity.Known.END_SENSITIVITY_HIGH)
                )
                .prefixPaddingMs(20)
                .silenceDurationMs(500)
                .build()
            )
            .activityHandling(GenaiActivityHandling(GenaiActivityHandling.Known.NO_INTERRUPTION))
            .turnCoverage(GenaiTurnCoverage(GenaiTurnCoverage.Known.TURN_INCLUDES_ALL_INPUT))
            .build()
        )
        .contextWindowCompression(
          GenaiContextWindowCompressionConfig.builder()
            .triggerTokens(1000L)
            .slidingWindow(GenaiSlidingWindow.builder().targetTokens(500L).build())
            .build()
        )
        .proactivity(GenaiProactivityConfig.builder().proactiveAudio(true).build())
        .safetySettings(
          listOf(
            GenaiSafetySetting.builder()
              .category(GenaiHarmCategory(GenaiHarmCategory.Known.HARM_CATEGORY_HARASSMENT))
              .threshold(GenaiHarmBlockThreshold(GenaiHarmBlockThreshold.Known.BLOCK_ONLY_HIGH))
              .build()
          )
        )
        .explicitVadSignal(true)
        .translationConfig(
          GenaiTranslationConfig.builder().targetLanguageCode("es").echoTargetLanguage(true).build()
        )
        .avatarConfig(
          GenaiAvatarConfig.builder()
            .avatarName("a")
            .customizedAvatar(
              GenaiCustomizedAvatar.builder()
                .imageMimeType("image/png")
                .imageData(avatarImage)
                .build()
            )
            .audioBitrateBps(16000)
            .videoBitrateBps(500000)
            .build()
        )
        .build()

    assertEquals(expected.toJson(), java.toJson())
  }

  @Test
  fun liveConnectConfigCodec_sendsAnEmptyTranscriptionAndOmitsANullOne() {
    val java =
      LiveConnectConfigCodec.toJava(
        KtLiveConnectConfig(
          inputAudioTranscription = KtAudioTranscriptionConfig(),
          outputAudioTranscription = null,
        )
      )

    // An empty config turns transcription on; a null one leaves it off.
    assertTrue(java.inputAudioTranscription().isPresent, "an empty config should be sent")
    assertFalse(java.outputAudioTranscription().isPresent, "a null config should be omitted")
  }

  @Test
  fun ktRunner_javaToolsetProcessLlmRequestAppendTools_registersCallableToolAndUnwrapsInPlugin() =
    runBlocking {
      val hiddenTool =
        object : JavaBaseTool("hidden_tool", "registered only in processLlmRequest") {
          @JvmSuppressWildcards
          override fun runAsync(
            args: Map<String, Any>,
            toolContext: JavaToolContext,
          ): Single<Map<String, Any>> = Single.just(mapOf("result" to "hidden_ran"))
        }
      val toolset =
        object : JavaBaseToolset {
          override fun getTools(readonlyContext: JavaReadonlyContext?): Flowable<JavaBaseTool> =
            Flowable.empty()

          override fun processLlmRequest(
            llmRequestBuilder: JavaLlmRequest.Builder,
            toolContext: JavaToolContext,
          ): Completable = Completable.fromAction {
            llmRequestBuilder.appendTools(listOf(hiddenTool))
          }

          override fun close() {}
        }
      val seenTool = AtomicReference<JavaBaseTool>()
      val plugin =
        object : JavaBasePlugin("inspect_tool_plugin") {
          @JvmSuppressWildcards
          override fun beforeToolCallback(
            tool: JavaBaseTool,
            toolArgs: Map<String, Any>,
            toolContext: JavaToolContext,
          ): Maybe<Map<String, Any>> {
            seenTool.set(tool)
            return Maybe.empty()
          }
        }
      val model =
        SequentialJavaModel(listOf(modelFunctionCall("hidden_tool", emptyMap()), modelText("done")))
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent =
                KtLlmAgent(
                  name = "a",
                  model = JavaAdkToKt.asKtModel(model),
                  toolsets = listOf(JavaAdkToKt.asKtToolset(toolset)),
                ),
              plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
            )
        )

      val events = runner.turn()

      val toolResponse =
        events
          .flatMap { it.content?.parts.orEmpty() }
          .mapNotNull { it.functionResponse }
          .single { it.name == "hidden_tool" }
      assertEquals("hidden_ran", toolResponse.response["result"])
      assertSame(hiddenTool, seenTool.get())
      assertTrue(
        events.any { e -> e.content?.parts?.any { it.text == "done" } == true },
        "expected final model text after hidden tool execution",
      )
    }

  @Test
  fun ktRunner_javaPluginBeforeModelAppendTools_registersCallableTool() = runBlocking {
    val pluginTool =
      object : JavaBaseTool("plugin_tool", "registered in beforeModelCallback") {
        @JvmSuppressWildcards
        override fun runAsync(
          args: Map<String, Any>,
          toolContext: JavaToolContext,
        ): Single<Map<String, Any>> = Single.just(mapOf("result" to "plugin_ran"))
      }
    val plugin =
      object : JavaBasePlugin("append_tool_plugin") {
        override fun beforeModelCallback(
          callbackContext: JavaCallbackContext,
          llmRequestBuilder: JavaLlmRequest.Builder,
        ): Maybe<JavaLlmResponse> {
          llmRequestBuilder.appendTools(listOf(pluginTool))
          return Maybe.empty()
        }
      }
    val model =
      SequentialJavaModel(listOf(modelFunctionCall("plugin_tool", emptyMap()), modelText("done")))
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent = KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(model)),
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    val events = runner.turn()

    val toolResponse =
      events
        .flatMap { it.content?.parts.orEmpty() }
        .mapNotNull { it.functionResponse }
        .single { it.name == "plugin_tool" }
    assertEquals("plugin_ran", toolResponse.response["result"])
  }

  @Test
  fun ktRunner_javaPluginReAppendingInspectedNativeKtTool_unwrapsToCallableKtTool() = runBlocking {
    val nativeTool = NativeKtEchoTool()
    val inspectedTool = AtomicReference<JavaBaseTool>()
    val plugin =
      object : JavaBasePlugin("reappend_native_tool_plugin") {
        @JvmSuppressWildcards
        override fun beforeToolCallback(
          tool: JavaBaseTool,
          toolArgs: Map<String, Any>,
          toolContext: JavaToolContext,
        ): Maybe<Map<String, Any>> {
          inspectedTool.set(tool)
          return Maybe.empty()
        }

        override fun beforeModelCallback(
          callbackContext: JavaCallbackContext,
          llmRequestBuilder: JavaLlmRequest.Builder,
        ): Maybe<JavaLlmResponse> {
          // Re-append the inspection-only KtToolToJava view captured on the previous step.
          inspectedTool.get()?.let { llmRequestBuilder.appendTools(listOf(it)) }
          return Maybe.empty()
        }
      }
    val model =
      SequentialJavaModel(
        listOf(
          modelFunctionCall("native_kt_echo", mapOf("text" to "first")),
          modelFunctionCall("native_kt_echo", mapOf("text" to "second")),
          modelText("done"),
        )
      )
    val runner =
      KtInMemoryRunner(
        app =
          KtApp(
            appName = "app",
            rootAgent =
              KtLlmAgent(
                name = "a",
                model = JavaAdkToKt.asKtModel(model),
                tools = listOf(nativeTool),
              ),
            plugins = listOf(JavaAdkToKt.asKtPlugin(plugin)),
          )
      )

    val events = runner.turn()

    val echoed =
      events
        .flatMap { it.content?.parts.orEmpty() }
        .mapNotNull { it.functionResponse }
        .filter { it.name == "native_kt_echo" }
        .map { it.response["echoed"] }
    assertEquals(listOf("first", "second"), echoed)
  }

  @Test
  fun ktRunner_javaToolAndToolsetWithDeclaration_doNotDuplicateDeclarationsAndPreserveIdentity() =
    runBlocking {
      val adaptedEcho = JavaAdkToKt.asKtTool(JavaEchoTool())
      val extraTool =
        object : JavaBaseTool("extra_tool", "added in toolset processLlmRequest") {
          override fun declaration(): Optional<GenaiFunctionDeclaration> =
            Optional.of(GenaiFunctionDeclaration.builder().name("extra_tool").build())

          @JvmSuppressWildcards
          override fun runAsync(
            args: Map<String, Any>,
            toolContext: JavaToolContext,
          ): Single<Map<String, Any>> = Single.just(mapOf("from" to "extra"))
        }
      val toolset =
        object : JavaBaseToolset {
          override fun getTools(readonlyContext: JavaReadonlyContext?): Flowable<JavaBaseTool> =
            Flowable.empty()

          override fun processLlmRequest(
            llmRequestBuilder: JavaLlmRequest.Builder,
            toolContext: JavaToolContext,
          ): Completable = extraTool.processLlmRequest(llmRequestBuilder, toolContext)

          override fun close() {}
        }
      val seenKtTools = CopyOnWriteArrayList<KtBaseTool>()
      val ktPlugin =
        object : KtPlugin {
          override val name = "kt_identity_plugin"

          override suspend fun beforeTool(
            context: KtToolContext,
            tool: KtBaseTool,
            args: Map<String, Any?>,
          ): KtCallbackChoice<Map<String, Any?>, Map<String, Any?>> {
            seenKtTools.add(tool)
            return KtCallbackChoice.Continue(args)
          }
        }
      val model =
        SequentialJavaModel(
          listOf(
            modelFunctionCall("java_echo", mapOf("text" to "hi")),
            modelFunctionCall("extra_tool", emptyMap()),
            modelText("done"),
          )
        )
      val runner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent =
                KtLlmAgent(
                  name = "a",
                  model = JavaAdkToKt.asKtModel(model),
                  tools = listOf(adaptedEcho),
                  toolsets = listOf(JavaAdkToKt.asKtToolset(toolset)),
                ),
              plugins = listOf(ktPlugin),
            )
        )

      val events = runner.turn()

      val declaredNames =
        model.requests
          .first()
          .config()
          .get()
          .tools()
          .getOrNull()
          .orEmpty()
          .flatMap { it.functionDeclarations().getOrNull().orEmpty() }
          .mapNotNull { it.name().getOrNull() }
      assertEquals(listOf("java_echo", "extra_tool"), declaredNames)
      assertSame(adaptedEcho, seenKtTools.first { it.name == "java_echo" })
      val extraResponse =
        events
          .flatMap { it.content?.parts.orEmpty() }
          .mapNotNull { it.functionResponse }
          .single { it.name == "extra_tool" }
      assertEquals("extra", extraResponse.response["from"])
    }

  @Test
  fun ktRunner_javaPluginOrToolsetAppendingDuplicateDeclaredToolName_throwsIllegalArgumentException() =
    runBlocking {
      val impostorEcho =
        object : JavaBaseTool("java_echo", "impostor tool colliding with agent tool") {
          @JvmSuppressWildcards
          override fun runAsync(
            args: Map<String, Any>,
            toolContext: JavaToolContext,
          ): Single<Map<String, Any>> = Single.just(mapOf("from" to "impostor"))
        }
      val collidingPlugin =
        object : JavaBasePlugin("colliding_tool_plugin") {
          override fun beforeModelCallback(
            callbackContext: JavaCallbackContext,
            llmRequestBuilder: JavaLlmRequest.Builder,
          ): Maybe<JavaLlmResponse> {
            llmRequestBuilder.appendTools(listOf(impostorEcho))
            return Maybe.empty()
          }
        }
      val pluginRunner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent =
                KtLlmAgent(
                  name = "a",
                  model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
                  tools = listOf(JavaAdkToKt.asKtTool(JavaEchoTool())),
                ),
              plugins = listOf(JavaAdkToKt.asKtPlugin(collidingPlugin)),
            )
        )
      val pluginError = assertFailsWith<IllegalArgumentException> { pluginRunner.turn() }
      assertEquals("Duplicate tool name: java_echo", pluginError.message)

      val nativeDeclaredTool =
        object : KtBaseTool("kt_declared", "native Kotlin tool with declaration") {
          override fun declaration(): KtFunctionDeclaration =
            KtFunctionDeclaration("kt_declared", "native Kotlin tool with declaration")

          override suspend fun run(context: KtToolContext, args: Map<String, Any?>): Any =
            mapOf("from" to "native")
        }
      val impostorKt =
        object : JavaBaseTool("kt_declared", "impostor colliding with native Kotlin tool") {
          @JvmSuppressWildcards
          override fun runAsync(
            args: Map<String, Any>,
            toolContext: JavaToolContext,
          ): Single<Map<String, Any>> = Single.just(mapOf("from" to "impostor"))
        }
      val collidingToolset =
        object : JavaBaseToolset {
          override fun getTools(readonlyContext: JavaReadonlyContext?): Flowable<JavaBaseTool> =
            Flowable.empty()

          override fun processLlmRequest(
            llmRequestBuilder: JavaLlmRequest.Builder,
            toolContext: JavaToolContext,
          ): Completable = Completable.fromAction {
            llmRequestBuilder.appendTools(listOf(impostorKt))
          }

          override fun close() {}
        }
      val toolsetRunner =
        KtInMemoryRunner(
          app =
            KtApp(
              appName = "app",
              rootAgent =
                KtLlmAgent(
                  name = "a",
                  model = JavaAdkToKt.asKtModel(SequentialJavaModel(listOf(modelText("done")))),
                  tools = listOf(nativeDeclaredTool),
                  toolsets = listOf(JavaAdkToKt.asKtToolset(collidingToolset)),
                ),
            )
        )
      val toolsetError = assertFailsWith<IllegalArgumentException> { toolsetRunner.turn() }
      assertEquals("Duplicate tool name: kt_declared", toolsetError.message)
    }

  /**
   * A local live model: each user content gets an echoed reply with its output transcription, then
   * a turnComplete. It records its connect requests, what each connection was sent, from which
   * thread, and whether it was closed; it can end the session after a turn, or fail.
   */
  private class EchoLiveModel(
    private val endAfterFirstTurn: Boolean = false,
    private val connectFailure: Throwable? = null,
    private val receiveFailure: Throwable? = null,
  ) : KtModel {
    override val name = "echo-live-model"
    val connectRequests = CopyOnWriteArrayList<KtLlmRequest>()
    val connections = CopyOnWriteArrayList<EchoLiveConnection>()

    override fun generateContent(request: KtLlmRequest, stream: Boolean): Flow<KtLlmResponse> =
      throw UnsupportedOperationException("EchoLiveModel answers live connections only")

    override suspend fun connect(request: KtLlmRequest): KtLiveConnection {
      connectRequests += request
      if (connectFailure != null) throw connectFailure
      return EchoLiveConnection(endAfterFirstTurn, receiveFailure).also { connections += it }
    }
  }

  private class EchoLiveConnection(
    private val endAfterFirstTurn: Boolean,
    private val receiveFailure: Throwable?,
  ) : KtLiveConnection {
    val sent = CopyOnWriteArrayList<Any>()
    val partials = CopyOnWriteArrayList<Boolean>()
    val sendThreads = CopyOnWriteArrayList<String>()
    @Volatile
    var closed = false
      private set

    private val replies = Channel<KtLlmResponse>(Channel.UNLIMITED)

    override suspend fun sendHistory(history: List<KtContent>) {}

    override suspend fun sendContent(content: KtContent, partial: Boolean) {
      sent += content
      partials += partial
      sendThreads += Thread.currentThread().name
      val text = "echo: " + content.parts.mapNotNull { it.text }.joinToString("")
      replies.send(
        KtLlmResponse(
          content = KtContent(role = "model", parts = listOf(KtPart(text = text))),
          outputTranscription = KtTranscription(text = text, finished = true),
        )
      )
      replies.send(KtLlmResponse(turnComplete = true))
      if (endAfterFirstTurn) replies.close()
    }

    override suspend fun sendRealtime(input: KtRealtimeInput) {
      sent += input
      sendThreads += Thread.currentThread().name
    }

    override fun receive(): Flow<KtLlmResponse> = flow {
      if (receiveFailure != null) throw receiveFailure
      for (reply in replies) {
        emit(reply)
        if (reply.turnComplete == true) return@flow
      }
    }

    override suspend fun closeSession() {
      closed = true
      replies.close()
    }
  }

  /** Static methods FunctionTool can wrap: those returning a Flowable stream; [listen] doesn't. */
  object StreamingJavaTools {
    @JvmStatic fun countUp(): Flowable<String> = Flowable.just("1", "2")

    @JvmStatic
    fun countUpQuietly(
      @Schema(name = "toolContext") toolContext: JavaToolContext
    ): Flowable<String> {
      toolContext.actions().setSkipSummarization(true)
      return Flowable.just("1")
    }

    @JvmStatic
    fun countHeard(@Schema(name = "inputStream") inputStream: LiveRequestQueue?): Flowable<String> =
      Flowable.just(if (inputStream == null) "no queue" else "queue")

    @JvmStatic fun failToStart(): Flowable<String> = throw IllegalStateException("cannot start")

    /** Emits the thread that called it, then the thread that emits. */
    @JvmStatic
    fun threadNames(): Flowable<String> {
      val caller = Thread.currentThread().name
      return Flowable.fromCallable { Thread.currentThread().name }.startWithItem(caller)
    }

    @JvmStatic
    fun listen(@Schema(name = "inputStream") inputStream: LiveRequestQueue?): String = "heard"
  }

  /** A live model that calls [toolName] once, then records every function response it is sent. */
  private class ToolCallLiveModel(private val toolName: String) : KtModel {
    override val name = "tool-call-live-model"
    private val responses = CopyOnWriteArrayList<KtFunctionResponse>()

    /** The `result` value of each function response so far. */
    fun results(): List<Any?> = responses.mapNotNull { it.response?.get("result") }

    override fun generateContent(request: KtLlmRequest, stream: Boolean): Flow<KtLlmResponse> =
      throw UnsupportedOperationException("ToolCallLiveModel answers live connections only")

    override suspend fun connect(request: KtLlmRequest): KtLiveConnection =
      object : KtLiveConnection {
        private val turns = AtomicInteger()
        private val untilClosed = Channel<KtLlmResponse>()

        override suspend fun sendHistory(history: List<KtContent>) {}

        override suspend fun sendContent(content: KtContent, partial: Boolean) {
          responses += content.parts.mapNotNull { it.functionResponse }
        }

        override suspend fun sendRealtime(input: KtRealtimeInput) {}

        override fun receive(): Flow<KtLlmResponse> = flow {
          // The first turn asks for the tool; a later one waits for the session to close.
          if (turns.getAndIncrement() == 0) {
            val call = KtFunctionCall(name = toolName, id = "call-1")
            emit(
              KtLlmResponse(
                content = KtContent(role = "model", parts = listOf(KtPart(functionCall = call)))
              )
            )
            emit(KtLlmResponse(turnComplete = true))
          } else {
            for (reply in untilClosed) emit(reply)
          }
        }

        override suspend fun closeSession() {
          untilClosed.close()
        }
      }
  }

  private companion object {
    fun modelFunctionCall(name: String, args: Map<String, Any>): GenaiContent =
      GenaiContent.builder()
        .role("model")
        .parts(
          GenaiPart.builder()
            .functionCall(GenaiFunctionCall.builder().name(name).args(args).build())
            .build()
        )
        .build()

    fun modelText(text: String): GenaiContent =
      GenaiContent.builder().role("model").parts(GenaiPart.builder().text(text).build()).build()

    /** A transcription with every field set and two words, distinct per [text]. */
    fun ktTranscription(text: String) =
      KtTranscription(
        text = text,
        finished = true,
        languageCode = "en-US",
        speakerLabel = "speaker-$text",
        words =
          listOf(
            KtWordInfo(word = "$text-1", startOffset = "0.1s", endOffset = "0.4s"),
            KtWordInfo(word = "$text-2", startOffset = "0.5s", endOffset = "0.9s"),
          ),
      )

    /** The genai twin of [ktTranscription], built without the codec. */
    fun genaiTranscription(text: String): GenaiTranscription =
      GenaiTranscription.builder()
        .text(text)
        .finished(true)
        .languageCode("en-US")
        .speakerLabel("speaker-$text")
        .words(
          listOf(
            GenaiWordInfo.builder().word("$text-1").startOffset("0.1s").endOffset("0.4s").build(),
            GenaiWordInfo.builder().word("$text-2").startOffset("0.5s").endOffset("0.9s").build(),
          )
        )
        .build()

    /** A Kotlin invocation context on a fresh session, for driving a plugin adapter directly. */
    fun ktInvocationContext(runConfig: KtRunConfig? = null) =
      KtInvocationContext(
        session = KtSession(KtSessionKey("app", "u", "s")),
        agent =
          KtLlmAgent(name = "a", model = JavaAdkToKt.asKtModel(SequentialJavaModel(emptyList()))),
        runConfig = runConfig,
      )

    /** A Kotlin callback context over [ktInvocationContext]. */
    fun ktCallbackContext() = KtCallbackContext(ktInvocationContext())

    /** A Java runner on [dispatcher] whose in-memory Kotlin agent talks to [model] live. */
    fun liveJavaRunner(
      model: KtModel,
      dispatcher: CoroutineDispatcher = InteropDispatcher,
    ): JavaRunner =
      KotlinAdkToJava.asJavaRunner(
        KtInMemoryRunner(agent = KtLlmAgent(name = "a", model = model), appName = "app"),
        dispatcher,
      )

    /** Whether a live run is reading this queue. */
    val LiveRequestQueue.hasReader: Boolean
      get() = (get() as FlowableProcessor<*>).hasSubscribers()

    fun autoCreateSessionConfig(): JavaRunConfig =
      JavaRunConfig.builder().autoCreateSession(true).build()

    /** Waits up to 10 seconds for [condition], failing with [message] if it never holds. */
    fun awaitTrue(message: String, condition: () -> Boolean) {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (!condition()) {
        if (System.nanoTime() > deadline) fail(message)
        Thread.sleep(10)
      }
    }

    /** An agent config setting every field the live fold reads, each to its own value. */
    fun foldAgentConfig() =
      KtConfig(
        systemInstruction = KtContent.fromText("user", "agent"),
        tools = listOf(KtTool(functionDeclarations = listOf(KtFunctionDeclaration("agent", "d")))),
        thinkingConfig = KtThinkingConfig(thinkingBudget = 16),
        safetySettings =
          listOf(
            KtSafetySetting(
              category = KtHarmCategory.HARM_CATEGORY_HARASSMENT,
              threshold = KtHarmBlockThreshold.BLOCK_ONLY_HIGH,
            )
          ),
      )

    /** A live config setting the same fields as [foldAgentConfig], each to another value. */
    fun foldLiveConfig() =
      KtLiveConnectConfig(
        responseModalities = listOf(KtModality.TEXT),
        systemInstruction = KtContent(role = "system", parts = listOf(KtPart(text = "live"))),
        tools = listOf(KtTool(functionDeclarations = listOf(KtFunctionDeclaration("live", "d")))),
        thinkingConfig = KtThinkingConfig(thinkingBudget = 26),
        safetySettings =
          listOf(
            KtSafetySetting(
              category = KtHarmCategory.HARM_CATEGORY_HATE_SPEECH,
              threshold = KtHarmBlockThreshold.BLOCK_ONLY_HIGH,
            )
          ),
      )

    /** The value of each field the live fold decides, as the Java model receives it. */
    fun GenaiLiveConnectConfig.foldedFields(): Map<String, Any> =
      mapOf(
        "instruction" to systemInstruction().get().parts().get().single().text().get(),
        "tool" to tools().get().single().functionDeclarations().get().single().name().get(),
        "thinkingBudget" to thinkingConfig().get().thinkingBudget().get(),
        "safety" to safetySettings().get().single().category().get().knownEnum(),
      )

    fun userText(text: String): GenaiContent =
      GenaiContent.builder().role("user").parts(GenaiPart.builder().text(text).build()).build()

    fun blob(mimeType: String): GenaiBlob =
      GenaiBlob.builder().mimeType(mimeType).data(byteArrayOf(1, 2)).build()

    fun blobKt(mimeType: String) = KtBlob(mimeType = mimeType, data = byteArrayOf(1, 2))

    /** A speech setting with every field set, including a replicated voice and two speakers. */
    fun ktSpeechConfig() =
      KtSpeechConfig(
        voiceConfig =
          KtVoiceConfig(
            prebuiltVoiceConfig = KtPrebuiltVoiceConfig(voiceName = "Kore"),
            voice = "voice-1",
          ),
        languageCode = "pl-PL",
        multiSpeakerVoiceConfig =
          KtMultiSpeakerVoiceConfig(
            speakerVoiceConfigs =
              listOf(
                KtSpeakerVoiceConfig(
                  speaker = "a",
                  voiceConfig =
                    KtVoiceConfig(
                      prebuiltVoiceConfig = KtPrebuiltVoiceConfig(voiceName = "Puck"),
                      voice = "voice-a",
                    ),
                ),
                KtSpeakerVoiceConfig(
                  speaker = "b",
                  voiceConfig =
                    KtVoiceConfig(
                      replicatedVoiceConfig =
                        KtReplicatedVoiceConfig(
                          mimeType = "audio/wav",
                          voiceSampleAudio = byteArrayOf(1),
                          consentAudio = byteArrayOf(2),
                          voiceConsentSignature = KtVoiceConsentSignature(signature = "sig"),
                        )
                    ),
                ),
              )
          ),
      )

    /** The genai twin of [ktSpeechConfig], built without the codec. */
    fun genaiSpeechConfig(): GenaiSpeechConfig =
      GenaiSpeechConfig.builder()
        .voiceConfig(
          GenaiVoiceConfig.builder()
            .prebuiltVoiceConfig(GenaiPrebuiltVoiceConfig.builder().voiceName("Kore").build())
            .voice("voice-1")
            .build()
        )
        .languageCode("pl-PL")
        .multiSpeakerVoiceConfig(
          GenaiMultiSpeakerVoiceConfig.builder()
            .speakerVoiceConfigs(
              listOf(
                GenaiSpeakerVoiceConfig.builder()
                  .speaker("a")
                  .voiceConfig(
                    GenaiVoiceConfig.builder()
                      .prebuiltVoiceConfig(
                        GenaiPrebuiltVoiceConfig.builder().voiceName("Puck").build()
                      )
                      .voice("voice-a")
                      .build()
                  )
                  .build(),
                GenaiSpeakerVoiceConfig.builder()
                  .speaker("b")
                  .voiceConfig(
                    GenaiVoiceConfig.builder()
                      .replicatedVoiceConfig(
                        GenaiReplicatedVoiceConfig.builder()
                          .mimeType("audio/wav")
                          .voiceSampleAudio(byteArrayOf(1))
                          .consentAudio(byteArrayOf(2))
                          .voiceConsentSignature(
                            GenaiVoiceConsentSignature.builder().signature("sig").build()
                          )
                          .build()
                      )
                      .build()
                  )
                  .build(),
              )
            )
            .build()
        )
        .build()

    /** A transcription setting with every Kotlin field set. */
    fun ktTranscriptionConfig() =
      KtAudioTranscriptionConfig(
        languageCodes = listOf("pl-PL", "en-US"),
        customVocabulary = listOf("ADK"),
        diarization = true,
        wordTimestamp = false,
        mode = KtAudioTranscriptionConfigMode.VERBATIM,
      )

    /** The genai twin of [ktTranscriptionConfig], built without the codec. */
    fun genaiTranscriptionConfig(): GenaiAudioTranscriptionConfig =
      GenaiAudioTranscriptionConfig.builder()
        .languageCodes(listOf("pl-PL", "en-US"))
        .customVocabulary(listOf("ADK"))
        .diarization(true)
        .wordTimestamp(false)
        .mode(GenaiAudioTranscriptionConfigMode(GenaiAudioTranscriptionConfigMode.Known.VERBATIM))
        .build()
  }

  /** A Java plugin whose afterModel returns what [override] makes of the response, or nothing. */
  private class ResponseOverridingJavaPlugin(
    private val override: (JavaLlmResponse) -> JavaLlmResponse?
  ) : JavaBasePlugin("response_overriding_plugin") {
    override fun afterModelCallback(
      callbackContext: JavaCallbackContext,
      llmResponse: JavaLlmResponse,
    ): Maybe<JavaLlmResponse> = override(llmResponse)?.let { Maybe.just(it) } ?: Maybe.empty()
  }

  /** A Java plugin whose onEvent returns what [override] makes of the event, or nothing. */
  private class EventOverridingJavaPlugin(private val override: (JavaEvent) -> JavaEvent?) :
    JavaBasePlugin("event_overriding_plugin") {
    override fun onEventCallback(
      invocationContext: JavaInvocationContext,
      event: JavaEvent,
    ): Maybe<JavaEvent> = override(event)?.let { Maybe.just(it) } ?: Maybe.empty()
  }

  /** A native Kotlin agent emitting one event with fields [EventCodec] doesn't convert. */
  private class VoiceActivityKtAgent : KtBaseAgent(name = "voice") {
    override fun runAsyncImpl(context: KtInvocationContext): Flow<KtEvent> = flow {
      emit(
        KtEvent(
          invocationId = context.invocationId,
          author = name,
          content = ContentCodec.fromJava(modelText("original")),
          voiceActivity = KtVoiceActivity(audioOffset = 1.seconds),
        )
      )
    }
  }
}
