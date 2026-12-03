package com.cordiact.core.conversation

import com.cordiact.core.attachment.MessagePart
import com.cordiact.core.plugin.PluginEventKey
import com.cordiact.core.tool.ToolHistoryReceipt

/** Common typed model identity. Provider-specific configuration stays inside the adapter plugin. */
data class ModelId(val providerId: String, val modelId: String)

/** Post-turn notification for trusted host observers. The payload is the session ID. */
val CONVERSATION_TURN_COMPLETED = PluginEventKey("conversation/turn-completed", String::class.java)

data class ModelDescriptor(
    val id: ModelId,
    val displayName: String,
    val supportsStreaming: Boolean = true,
    /**
     * Total context window size in tokens, if known.
     *
     * When null, callers fall back to the provider default lookup table or conservative limits.
     */
    val contextWindowTokens: Int? = null,
    /** What this model declares it accepts; empty means "nothing adjustable / no attachments". */
    val capabilities: ModelCapabilities = ModelCapabilities.NONE,
    val defaultOutputTokens: Int? = null,
)

/**
 * User-facing capability declaration of one model. Only declared values may be offered by a UI;
 * AUTO is never listed because it is expressed by omitting the parameter.
 */
data class ModelCapabilities(
    val reasoningEfforts: Set<ReasoningEffort> = emptySet(),
    val responseSpeeds: Set<ResponseSpeed> = emptySet(),
    val attachments: com.cordiact.core.attachment.AttachmentInputCapability =
        com.cordiact.core.attachment.AttachmentInputCapability.UNSUPPORTED,
    val supportsStructuredOutput: Boolean = false,
    val supportsToolChoice: Boolean = false,
    val supportsParallelToolCalls: Boolean = false,
    val supportsThinkingControls: Boolean = false,
    val supportsPromptCaching: Boolean = false,
) {
    init {
        require(ReasoningEffort.AUTO !in reasoningEfforts) { "AUTO is implicit and must not be declared" }
        require(ResponseSpeed.AUTO !in responseSpeeds) { "AUTO is implicit and must not be declared" }
    }

    companion object {
        val NONE = ModelCapabilities()
    }
}

enum class MessageRole { SYSTEM, USER, ASSISTANT, TOOL }

/**
 * One tool the model may call.
 *
 * Providers use only the public name, description and schema. A host may attach opaque
 * registration identity so dispatch can reject a model response from a retired tool catalog.
 */
data class ModelToolSpec(
    val name: String,
    val description: String,
    /** JSON Schema object as a string; providers want it as-is. */
    val parametersJson: String,
    /** Local metadata only; deliberately absent from provider payloads and persisted messages. */
    @Transient val registration: com.cordiact.core.tool.ToolRegistration? = null,
    /**
     * Catalog-only loading hint. Providers must not serialize this marker. A deferred tool's
     * schema becomes model-visible only after the conversation runtime activates it.
     */
    @Transient val deferred: Boolean = false,
)

/**
 * A tool call the model asked for.
 *
 * [argumentsJson] is kept as raw JSON rather than a parsed map so each protocol can relay what
 * the model actually sent; parsing happens once, at dispatch, where failures can be reported
 * back to the model instead of aborting the turn.
 */
data class ModelToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    /** Opaque Gemini continuation data; other protocols must not send it. */
    val geminiCallId: String? = null,
    val geminiThoughtSignature: String? = null,
)

/** Native continuation scoped to the same provider and model within a tool turn. */
data class ModelContinuation(
    val model: ModelId,
    val format: String,
    val payload: String,
)

data class ModelMessage(
    val role: MessageRole,
    val content: String,
    /** Set on an assistant message that requested tools. */
    val toolCalls: List<ModelToolCall> = emptyList(),
    /** Set on a TOOL message, linking the result to the call it answers. */
    val toolCallId: String? = null,
    /**
     * The tool's name, set on a TOOL message.
     *
     * Carried because Gemini matches results to calls by name rather than id; a protocol that
     * only knows ids can ignore it.
     */
    val toolName: String? = null,
    /**
     * Host-only evidence produced by a tool call, as JSON.
     *
     * Never sent to a model: providers serialise role/content/toolCalls only. The session
     * layer persists it so the UI can show what a turn actually looked at (for example web
     * sources) after a restart.
     */
    val metadataJson: String? = null,
    /**
     * Ordered parts for a multimodal message; empty for every text-only message.
     *
     * When non-empty this is the only semantic source: [content] is then a text projection kept
     * for search, previews and old readers. Providers must encode [parts], never [content] alone.
     */
    val parts: List<MessagePart> = emptyList(),
    /** Host-only execution status; null for legacy dispatchers or non-tool messages. */
    val toolSuccess: Boolean? = null,
    /** One dispatch only; the tool loop strips these host fields before the next model round. */
    @Transient val toolHistoryReceipt: ToolHistoryReceipt? = null,
    /** Suppress the preview of a sensitive result without altering its model transport. */
    @Transient val suppressToolHistorySummary: Boolean = false,
    @Transient val continuation: ModelContinuation? = null,
) {
    init {
        require(role != MessageRole.TOOL || toolCallId != null) {
            "A tool result must carry the toolCallId it answers"
        }
    }
}

/** OpenAI-compatible reasoning effort. AUTO explicitly delegates to the model/server. */
enum class ReasoningEffort {
    NONE,
    AUTO,
    MINIMAL,
    LOW,
    MEDIUM,
    HIGH,
    XHIGH,
    MAX,
}

/** Processing-speed request, independent of reasoning effort. */
enum class ResponseSpeed {
    AUTO,
    FAST,
    ULTRAFAST,
}

/** Provider-neutral generation parameters. Null means "not specified at this layer". */
data class GenerationParameters(
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
    val topP: Double? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val responseSpeed: ResponseSpeed? = null,
    /** Provider-neutral stop sequences. Providers may reject them when unsupported. */
    val stopSequences: List<String> = emptyList(),
    /** Provider-neutral top-k sampling, supported by Gemini and selected gateways. */
    val topK: Int? = null,
) {
    init {
        require(temperature == null || temperature in 0.0..MAX_TEMPERATURE) {
            "temperature must be within 0..$MAX_TEMPERATURE"
        }
        require(topP == null || topP in 0.0..1.0) { "topP must be within 0..1" }
        require(topK == null || topK > 0) { "topK must be positive" }
        require(stopSequences.size <= 16 && stopSequences.all { it.isNotEmpty() && it.length <= 256 }) {
            "stopSequences must contain at most 16 non-empty values of 256 characters or fewer"
        }
        require(maxOutputTokens == null || maxOutputTokens in 1..MAX_OUTPUT_TOKENS) {
            "maxOutputTokens must be within 1..$MAX_OUTPUT_TOKENS"
        }
    }

    /** Per-request values win; nulls fall through to the provider defaults. */
    fun mergedWith(overrides: GenerationParameters?): GenerationParameters =
        if (overrides == null) this else GenerationParameters(
            temperature = overrides.temperature ?: temperature,
            maxOutputTokens = overrides.maxOutputTokens ?: maxOutputTokens,
            topP = overrides.topP ?: topP,
            reasoningEffort = overrides.reasoningEffort ?: reasoningEffort,
            responseSpeed = overrides.responseSpeed ?: responseSpeed,
            stopSequences = if (overrides.stopSequences.isEmpty()) stopSequences else overrides.stopSequences,
            topK = overrides.topK ?: topK,
        )

    companion object {
        const val MAX_TEMPERATURE = 2.0
        const val MAX_OUTPUT_TOKENS = 1_000_000
        val NONE = GenerationParameters()
    }
}

/** Structured output request shared by OpenAI and Gemini wire adapters. */
data class StructuredOutput(
    val name: String = "response",
    val schemaJson: String,
    val strict: Boolean = true,
) {
    init {
        require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_-]{0,63}"))) { "Invalid structured output name" }
        require(schemaJson.isNotBlank() && schemaJson.length <= 256 * 1024) { "Structured output schema is invalid" }
    }
}

/** Optional provider-specific knobs. Unknown knobs are rejected by the selected backend. */
sealed interface ProviderGenerationOptions {
    data object None : ProviderGenerationOptions

    data class OpenAi(
        val responseFormat: StructuredOutput? = null,
        val toolChoice: String? = null,
        val parallelToolCalls: Boolean? = null,
        val verbosity: String? = null,
        val promptCacheRetention: String? = null,
    ) : ProviderGenerationOptions

    data class Anthropic(
        val thinkingBudgetTokens: Int? = null,
        val toolChoice: String? = null,
        val cacheStablePrefix: Boolean = true,
    ) : ProviderGenerationOptions {
        init { require(thinkingBudgetTokens == null || thinkingBudgetTokens > 0) }
    }

    data class DeepSeek(
        val thinking: Boolean? = null,
        val toolChoice: String? = null,
        val outputEffort: String? = null,
    ) : ProviderGenerationOptions

    data class Gemini(
        val thinkingBudgetTokens: Int? = null,
        val includeThoughts: Boolean? = null,
        val responseMimeType: String? = null,
        val responseSchemaJson: String? = null,
    ) : ProviderGenerationOptions {
        init { require(thinkingBudgetTokens == null || thinkingBudgetTokens > 0) }
    }
}

enum class PromptCacheMode { AUTO, DISABLED, REQUIRE }

enum class PromptCacheRetention {
    DEFAULT,
    FIVE_MINUTES,
    ONE_HOUR,
    TWELVE_HOURS,
    TWENTY_FOUR_HOURS,
}

/** Stable identity supplied by context management to provider adapters. */
data class PromptCacheContext(
    val key: String? = null,
    val prefixDigest: String? = null,
    val prefixRevision: Long = 0,
    val windowId: String? = null,
    val mode: PromptCacheMode = PromptCacheMode.AUTO,
    val retention: PromptCacheRetention = PromptCacheRetention.DEFAULT,
    val cachedContentName: String? = null,
)

data class ModelGenerationRequest(
    val sessionId: String,
    val model: ModelId,
    val messages: List<ModelMessage>,
    /** Per-turn overrides; the provider's stored defaults fill any null field. */
    val parameters: GenerationParameters? = null,
    /** Tools the model may call this turn. Empty means a plain text completion. */
    val tools: List<ModelToolSpec> = emptyList(),
    /**
     * Workspace the turn belongs to; required only when a message carries attachment parts.
     *
     * Attachment reads are scoped by Workspace, so a request without this context must fail closed
     * instead of guessing a scope from the session id.
     */
    val workspaceId: String? = null,
    /** Budget fallback for protocols requiring a maximum; does not override model defaults. */
    val outputBudgetTokens: Int? = null,
    /** Provider-specific options validated by the selected protocol adapter. */
    val providerOptions: ProviderGenerationOptions = ProviderGenerationOptions.None,
    /** Stable prompt-cache identity. Null preserves legacy provider behavior. */
    val promptCache: PromptCacheContext? = null,
    /** Host-only route identity captured for a queued automatic review. */
    @Transient val routePin: ModelRoutePin? = null,
)

/** Opaque identity for one approved model backend route. Never serialized or supplied by models. */
class ModelRoutePin internal constructor(
    internal val workspaceId: String,
    internal val sessionId: String,
    internal val model: ModelId,
    internal val backend: ModelBackend,
    internal val scoped: Boolean,
    internal val routeToken: Any,
)

/** Durable attribution of a host-observed tool result, never an authorization or a payload claim. */
data class ToolHistoryProvenance(
    val ownerPluginId: String,
    val toolId: String,
    val source: ToolHistorySource,
    val format: ToolHistoryFormat,
    val packageSha256: String? = null,
)

enum class ToolHistorySource(val wireValue: String) {
    HOST_REGISTRATION("host-registration"),
}

enum class ToolHistoryFormat(val wireValue: String) {
    /** The existing bounded text preview; it is not a complete or trustworthy JSON document. */
    BOUNDED_SUMMARY_V1("bounded-summary-v1"),
}

sealed interface ModelEvent {
    data class Delta(val text: String) : ModelEvent

    /**
     * The model finished asking for tools instead of answering.
     *
     * Emitted once per response that contains tool calls, before [Completed]. Carrying them in
     * an event rather than on [Completed] keeps the streaming contract unchanged for callers
     * that only care about text.
     */
    data class ToolCallsRequested(
        val calls: List<ModelToolCall>,
        val continuation: ModelContinuation? = null,
    ) : ModelEvent
    data class Completed(
        val inputTokens: Long? = null,
        val outputTokens: Long? = null,
        val outputLimitReached: Boolean = false,
        val toolLimitReached: Boolean = false,
        val finishReason: String? = null,
        val cacheReadTokens: Long? = null,
        val cacheWriteTokens: Long? = null,
        val cacheMissTokens: Long? = null,
        val cacheResource: String? = null,
        /** Set by the host after persisting the final assistant message. */
        val savedReplyId: String? = null,
    ) : ModelEvent
    data class Failed(
        val code: String,
        val message: String,
        val retryable: Boolean = false,
        val providerCode: String? = null,
        val retryAfterSeconds: Long? = null,
    ) : ModelEvent

    /** DeepSeek-R1 / reasoning model chain-of-thought streaming chunk. */
    data class Thinking(val text: String) : ModelEvent

    /** Emitted before a tool begins executing so UI can render a progress card immediately. */
    data class ToolCallStarted(
        val callId: String,
        val toolName: String,
        val argumentsJson: String,
    ) : ModelEvent

    /** Emitted after a tool finishes execution. */
    data class ToolCallCompleted(
        val callId: String,
        val toolName: String,
        val success: Boolean,
        val durationMillis: Long,
        val summary: String? = null,
        /** Set by the host loop after a successful, precisely bound non-sensitive dispatch. */
        val provenance: ToolHistoryProvenance? = null,
    ) : ModelEvent

    /** Emitted when context compaction triggers, notifying UI of memory reduction. */
    data class ContextCompacted(
        val savedTokens: Long,
        val summary: String,
    ) : ModelEvent
}

fun interface ModelCall { fun cancel() }

/** Provider integration contract; concrete providers are separate plugins/adapters. */
interface ModelBackend {
    val providerId: String
    fun models(): List<ModelDescriptor>
    fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall
}

interface ModelAdapterService {
    fun models(): List<ModelDescriptor>
    fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall
    fun captureRoute(workspaceId: String, sessionId: String, model: ModelId): ModelRoutePin? = null
}
