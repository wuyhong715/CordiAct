package com.cordiact.model.providers

import com.cordiact.core.attachment.AttachmentAuditAction
import com.cordiact.core.attachment.AttachmentAuditDecision
import com.cordiact.core.attachment.AttachmentAuditEvent
import com.cordiact.core.attachment.AttachmentAuditSink
import com.cordiact.core.attachment.AttachmentErrorCode
import com.cordiact.core.attachment.AttachmentException
import com.cordiact.core.attachment.AttachmentInputCapability
import com.cordiact.core.attachment.AttachmentLimits
import com.cordiact.core.attachment.AttachmentPlanner
import com.cordiact.core.attachment.AttachmentReader
import com.cordiact.core.attachment.MessagePart
import com.cordiact.core.attachment.MessageParts
import com.cordiact.core.attachment.NoopAttachmentAuditSink
import com.cordiact.core.attachment.TransmissionPlan
import com.cordiact.core.attachment.TransmissionRequest
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ModelContinuation
import com.cordiact.core.conversation.GenerationParameters
import com.cordiact.core.conversation.ModelBackend
import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelDescriptor
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelToolSpec
import com.cordiact.core.context.OverflowClassifier
import com.cordiact.core.conversation.ModelToolCall
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.PromptCacheMode
import com.cordiact.core.conversation.ProviderGenerationOptions
import com.cordiact.core.conversation.ReasoningEffort
import com.cordiact.core.conversation.ResponseSpeed
import com.cordiact.model.providers.attachment.AttachmentWireEncoder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Whether a protocol can carry tool definitions and results.
 *
 * Every supported protocol has an explicit request and stream shape below. A future protocol must
 * be added here before it can expose tools, instead of silently accepting a partial transcript.
 */
internal fun supportsToolCalls(protocol: ModelProtocol): Boolean = when (protocol) {
    ModelProtocol.OPENAI_IMAGES -> false
    // All four carry tools; only the wire shape differs, and each branch of the request and
    // stream builders handles its own. The function stays so a future protocol has to declare
    // support explicitly instead of silently half-working.
    ModelProtocol.OPENAI_CHAT_COMPLETIONS,
    ModelProtocol.ANTHROPIC_MESSAGES,
    ModelProtocol.GEMINI_GENERATE_CONTENT,
    ModelProtocol.OPENAI_RESPONSES,
    -> true
}

/** Accumulates one streamed tool call; the name arrives once, arguments in fragments. */
private class MutableToolCallFragment {
    var id: String = ""
    var name: String = ""
    val arguments = StringBuilder()
    var providerCallId: String? = null
    var thoughtSignature: String? = null
}

private val publicErrorCodes = setOf(
    "context_length_exceeded", "invalid_request_error", "invalid_api_key", "authentication_error",
    "permission_error", "not_found_error", "rate_limit_error", "rate_limit_exceeded",
    "insufficient_quota", "overloaded_error", "api_error", "unknown_parameter", "unsupported_parameter",
    "INVALID_ARGUMENT", "RESOURCE_EXHAUSTED", "UNAUTHENTICATED", "PERMISSION_DENIED", "NOT_FOUND",
    "UNAVAILABLE", "FAILED_PRECONDITION", "INTERNAL",
)
private val publicErrorField = Regex(
    "(?:tools|functionDeclarations|function_declarations|function|name|parameters|parametersJsonSchema|" +
        "parameters_json_schema|additionalProperties|input_schema|messages|input|contents|content|parts|" +
        "role|model|stream_options|include_usage|max_tokens|max_output_tokens|store|temperature|top_p|generationConfig)" +
        "(?:\\[\\d{1,5}])?(?:\\.(?:function|name|parameters|parametersJsonSchema|parameters_json_schema|" +
        "additionalProperties|functionDeclarations|function_declarations|input_schema|content|parts|role|" +
        "include_usage|maxOutputTokens|temperature|topP)(?:\\[\\d{1,5}])?)*",
)

private val portableName = Regex("[A-Za-z_][A-Za-z0-9_-]{0,63}")

// Reserve the alias prefix even for legal internal IDs so aliases cannot shadow a tool.
internal fun wireName(id: String): String {
    if (portableName.matches(id) && !id.startsWith("ca_")) return id
    val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(StandardCharsets.UTF_8))
    return "ca_" + hash.take(24).joinToString("") { "%02x".format(it) }
}

/** Validate the whole batch before emitting it; never dispatch a partial or undeclared call. */
private fun emitToolCalls(
    pending: Map<Int, MutableToolCallFragment>,
    tools: List<ModelToolSpec>,
    emit: (ModelEvent) -> Unit,
    continuation: ModelContinuation? = null,
) {
    if (pending.isEmpty()) return
    val names = tools.distinctBy { it.name }.associate { wireName(it.name) to it.name }
    require(names.size == tools.map { it.name }.distinct().size) { "Ambiguous provider tool alias" }
    val calls = pending.entries
        .sortedBy { it.key }
        .map { (index, fragment) ->
            val name = fragment.name.also { require(it.isNotBlank()) { "Provider tool call has no name" } }
            val id = fragment.id.ifBlank { "call_$index" }
            ModelToolCall(id = id, name = requireNotNull(names[name]) { "Undeclared tool in provider response" }, argumentsJson = fragment.arguments.toString().ifBlank { "{}" },
                geminiCallId = fragment.providerCallId, geminiThoughtSignature = fragment.thoughtSignature)
        }
    if (calls.isNotEmpty()) emit(ModelEvent.ToolCallsRequested(calls, continuation))
}

enum class ModelProtocol {
    OPENAI_CHAT_COMPLETIONS,
    ANTHROPIC_MESSAGES,
    GEMINI_GENERATE_CONTENT,
    OPENAI_RESPONSES,
    OPENAI_IMAGES,
}

/** Public, non-secret provider settings. API keys must be supplied separately. */
class ModelProviderConfig private constructor(
    val providerId: String,
    val displayName: String,
    val protocol: ModelProtocol,
    /** Full request URL; Gemini URLs must include a `{model}` path placeholder. */
    val endpoint: String,
    val models: List<String>,
    val connectTimeoutMillis: Int,
    val readTimeoutMillis: Int,
    internal val allowInsecureLoopbackForTests: Boolean,
    /** Sampling defaults for this provider; per-request values override them field by field. */
    val defaults: GenerationParameters,
    /** Explicit per-model wire mappings. Missing model/parameter entries are unsupported. */
    val parameterCapabilities: Map<String, ModelParameterCapabilities>,
    /**
     * Explicit per-model media input capability.
     *
     * A model that is absent here accepts no attachments at all: nothing is inferred from the model
     * name, the protocol name or the endpoint shape.
     */
    val attachmentCapabilities: Map<String, AttachmentInputCapability>,
    val discoveredModels: List<String>,
    val modelDefaults: Map<String, GenerationParameters>,
    val contextWindows: Map<String, Int>,
) {
    constructor(
        providerId: String,
        displayName: String,
        protocol: ModelProtocol,
        endpoint: String,
        models: List<String>,
        connectTimeoutMillis: Int = 15_000,
        readTimeoutMillis: Int = 120_000,
        defaults: GenerationParameters = GenerationParameters.NONE,
        parameterCapabilities: Map<String, ModelParameterCapabilities> = emptyMap(),
        attachmentCapabilities: Map<String, AttachmentInputCapability> = emptyMap(),
        discoveredModels: List<String> = models,
        modelDefaults: Map<String, GenerationParameters> = emptyMap(),
        contextWindows: Map<String, Int> = emptyMap(),
    ) : this(
        providerId,
        displayName,
        protocol,
        endpoint,
        models.toList(),
        connectTimeoutMillis,
        readTimeoutMillis,
        false,
        defaults.copy(),
        parameterCapabilities.mapValues { (_, capabilities) ->
            capabilities.copy(
                reasoningEffortValues = capabilities.reasoningEffortValues.toMap(),
                responseSpeedValues = capabilities.responseSpeedValues.toMap(),
            )
        },
        attachmentCapabilities.toMap(),
        discoveredModels.toList(),
        modelDefaults.toMap(),
        contextWindows.toMap(),
    )

    fun effectiveParameterCapabilities(model: String): ModelParameterCapabilities? {
        val declared = parameterCapabilities[model]
        val documented = documentedParameters(protocol, endpoint, listOf(model))[model] ?: return declared
        if (declared == null) return documented
        // Released OpenAI configurations can have user-authored restrictions and tier mappings.
        if (URI(endpoint.replace("{model}", "model")).host.equals("api.openai.com", ignoreCase = true)) return declared
        return documented
    }

    internal fun duplicate(
        providerId: String = this.providerId,
        models: List<String> = this.models,
        allowInsecureLoopbackForTests: Boolean = false,
        parameterCapabilities: Map<String, ModelParameterCapabilities> = this.parameterCapabilities,
        attachmentCapabilities: Map<String, AttachmentInputCapability>? = null,
        discoveredModels: List<String> = this.discoveredModels,
        modelDefaults: Map<String, GenerationParameters> = this.modelDefaults,
        contextWindows: Map<String, Int> = this.contextWindows,
    ) = ModelProviderConfig(
        providerId, displayName, protocol, endpoint, models.toList(), connectTimeoutMillis, readTimeoutMillis, allowInsecureLoopbackForTests, defaults.copy(),
        parameterCapabilities.mapValues { (_, capabilities) ->
            capabilities.copy(
                reasoningEffortValues = capabilities.reasoningEffortValues.toMap(),
                responseSpeedValues = capabilities.responseSpeedValues.toMap(),
            )
        },
        // A duplicate keeps the same endpoint and protocol, so its media declaration still holds.
        (attachmentCapabilities ?: this.attachmentCapabilities).toMap(),
        discoveredModels.toList(),
        modelDefaults.toMap(),
        contextWindows.filterKeys { it in discoveredModels },
    )

    override fun equals(other: Any?): Boolean = other is ModelProviderConfig &&
        providerId == other.providerId && displayName == other.displayName && protocol == other.protocol &&
        endpoint == other.endpoint && models == other.models && connectTimeoutMillis == other.connectTimeoutMillis &&
        readTimeoutMillis == other.readTimeoutMillis && allowInsecureLoopbackForTests == other.allowInsecureLoopbackForTests &&
        defaults == other.defaults && parameterCapabilities == other.parameterCapabilities &&
        attachmentCapabilities == other.attachmentCapabilities && discoveredModels == other.discoveredModels && modelDefaults == other.modelDefaults && contextWindows == other.contextWindows

    override fun hashCode(): Int = listOf(
        providerId, displayName, protocol, endpoint, models, connectTimeoutMillis, readTimeoutMillis,
        allowInsecureLoopbackForTests, defaults, parameterCapabilities, attachmentCapabilities, discoveredModels, modelDefaults, contextWindows,
    ).hashCode()

    companion object {
        internal fun forLoopbackTest(
            providerId: String,
            displayName: String,
            protocol: ModelProtocol,
            endpoint: String,
            models: List<String>,
            connectTimeoutMillis: Int = 15_000,
            readTimeoutMillis: Int = 120_000,
            defaults: GenerationParameters = GenerationParameters.NONE,
            parameterCapabilities: Map<String, ModelParameterCapabilities> = emptyMap(),
            attachmentCapabilities: Map<String, AttachmentInputCapability> = emptyMap(),
        ) = ModelProviderConfig(
            providerId, displayName, protocol, endpoint, models, connectTimeoutMillis, readTimeoutMillis, true, defaults,
            parameterCapabilities.toMap(), attachmentCapabilities.toMap(), models.toList(), emptyMap(), emptyMap(),
        )
    }
    fun withModelDefaults(values: Map<String, GenerationParameters>): ModelProviderConfig {
        require(values.keys.all { it in discoveredModels })
        values.forEach { (id, params) ->
            val caps = effectiveParameterCapabilities(id)
            require(params.reasoningEffort == null || params.reasoningEffort == ReasoningEffort.AUTO || caps?.reasoningEffortValues?.containsKey(params.reasoningEffort) == true)
            require(params.responseSpeed == null || params.responseSpeed == ResponseSpeed.AUTO || caps?.responseSpeedValues?.containsKey(params.responseSpeed) == true)
        }
        return duplicate(modelDefaults = values, allowInsecureLoopbackForTests = allowInsecureLoopbackForTests)
    }

    fun withModels(enabled: List<String>, discovered: List<String> = discoveredModels): ModelProviderConfig =
        duplicate(models = enabled, discoveredModels = discovered, allowInsecureLoopbackForTests = allowInsecureLoopbackForTests)

    init {
        require(discoveredModels.isNotEmpty() && discoveredModels.size <= HttpModelDiscoveryService.MAX_MODELS)
        require(discoveredModels.distinct().size == discoveredModels.size && models.distinct().size == models.size)
        require(discoveredModels.all { it.isNotBlank() && it.length <= 200 })
        require(discoveredModels.containsAll(models)) { "Enabled models must be discovered" }

        require(providerId.matches(Regex("[a-z0-9][a-z0-9._-]{1,127}"))) { "Invalid provider id" }
        require(displayName.isNotBlank() && displayName.length <= 160) { "Provider name is required" }
        require(endpoint.length <= 2048) { "Provider endpoint is too long" }
        require(models.size <= HttpModelDiscoveryService.MAX_MODELS) { "Too many models configured per provider" }
        val uri = runCatching { URI(endpoint.replace("{model}", "model")) }.getOrNull()
        val host = uri?.host?.removePrefix("[")?.removeSuffix("]")
        require(uri != null && host != null && uri.rawUserInfo == null && uri.rawFragment == null && (uri.scheme == "https" ||
            (allowInsecureLoopbackForTests && uri.scheme == "http" && host in setOf("127.0.0.1", "localhost", "::1")))) {
            "Provider endpoint must use HTTPS without embedded credentials (loopback HTTP is test-only)"
        }
        val queryNames = uri.rawQuery.orEmpty().split('&').mapNotNull { it.substringBefore('=').takeIf(String::isNotBlank) }
            .map { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it).lowercase() }
        require(queryNames.none {
            it in setOf("key", "api_key", "apikey", "x-api-key", "x-goog-api-key", "api-key", "token", "access_token", "authorization", "auth", "secret", "password")
        }) {
            "Provider credentials must be supplied through the secure key store, not endpoint query parameters"
        }
        require(discoveredModels.isNotEmpty() && models.all { it.isNotBlank() && it.length <= 256 }) { "At least one model is required" }
        require(models.distinct().size == models.size) { "Model ids must be unique" }
        require(parameterCapabilities.keys.all { it in discoveredModels }) {
            "Parameter capabilities may only be declared for configured models"
        }
        require(attachmentCapabilities.keys.all { it in discoveredModels }) {
            "Attachment capabilities may only be declared for configured models"
        }
        require(connectTimeoutMillis > 0 && readTimeoutMillis > 0)
        if (protocol == ModelProtocol.GEMINI_GENERATE_CONTENT) {
            require(endpoint.contains("{model}")) { "Gemini endpoint must include a {model} placeholder" }
        }
    }
}

data class PromptCacheResource(val name: String, val expiresAtMillis: Long)

/** Host storage for opaque provider resource handles, indexed by a scoped digest. */
interface PromptCacheResourceStore {
    fun get(digest: String): PromptCacheResource?
    fun put(digest: String, resource: PromptCacheResource)
    fun deleteResource(digest: String)
}

/** Cancellable streaming adapter for the supported text-only model protocols. */
private class StreamLimitException : IllegalStateException()

class ConfigurableModelBackend(
    private val config: ModelProviderConfig,
    private val credentials: ApiKeyProvider,
    private val executor: ExecutorService = Executors.newCachedThreadPool(),
    /**
     * Attachment storage. When null, a message carrying attachment parts is refused instead of
     * being sent without its media.
     */
    private val attachmentReader: AttachmentReader? = null,
    private val attachmentLimits: AttachmentLimits = AttachmentLimits(),
    private val attachmentPolicy: com.cordiact.core.attachment.AttachmentPolicyProvider? = null,
    /**
     * Audit trail for attachment decisions. An allowed send is recorded before the body is built;
     * a refused plan is recorded as DENIED; an unavailable audit log aborts the send.
     */
    private val attachmentAudit: AttachmentAuditSink = NoopAttachmentAuditSink,
    private val promptCacheResources: PromptCacheResourceStore? = null,
) : ModelBackend, AutoCloseable {
    private val geminiCaches = linkedMapOf<String, GeminiCache>()
    private data class GeminiCache(val name: String?, val expiresAtMillis: Long)
    private class RunningCall {
        val cancelled = AtomicBoolean(false)
        val connection = AtomicReference<HttpURLConnection?>()
        val future = AtomicReference<Future<*>?>()
        private val callbackLock = Any()

        fun emit(callback: (ModelEvent) -> Unit, event: ModelEvent) {
            synchronized(callbackLock) {
                if (cancelled.get()) return
                try { callback(event) } catch (_: Exception) { }
            }
        }

        fun attachFuture(value: Future<*>) {
            synchronized(callbackLock) {
                if (cancelled.get()) value.cancel(true) else future.set(value)
            }
        }

        fun attachConnection(value: HttpURLConnection): Boolean = synchronized(callbackLock) {
            if (cancelled.get()) {
                value.disconnect()
                false
            } else {
                connection.set(value)
                true
            }
        }

        fun cancel() {
            synchronized(callbackLock) {
                if (cancelled.compareAndSet(false, true)) {
                    connection.get()?.disconnect()
                    future.get()?.cancel(true)
                }
            }
        }
    }

    private val activeCalls = ConcurrentHashMap.newKeySet<RunningCall>()
    override val providerId: String get() = config.providerId

    override fun models(): List<ModelDescriptor> = (if (config.protocol == ModelProtocol.OPENAI_IMAGES) emptyList() else config.models).map {
        val parameters = config.effectiveParameterCapabilities(it)
        ModelDescriptor(
            ModelId(providerId, it), "${config.displayName} - $it", supportsStreaming = true,
            contextWindowTokens = config.contextWindows[it],
            defaultOutputTokens = config.modelDefaults[it]?.maxOutputTokens ?: config.defaults.maxOutputTokens,
            capabilities = com.cordiact.core.conversation.ModelCapabilities(
                reasoningEfforts = parameters?.reasoningEffortValues?.keys.orEmpty() - ReasoningEffort.AUTO,
                responseSpeeds = parameters?.responseSpeedValues?.keys.orEmpty() - ResponseSpeed.AUTO,
                attachments = config.attachmentCapabilities[it] ?: AttachmentInputCapability.UNSUPPORTED,
                supportsStructuredOutput = config.protocol in setOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES, ModelProtocol.GEMINI_GENERATE_CONTENT),
                supportsToolChoice = config.protocol != ModelProtocol.OPENAI_IMAGES,
                supportsParallelToolCalls = config.protocol in setOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES),
                supportsThinkingControls = config.protocol in setOf(ModelProtocol.ANTHROPIC_MESSAGES, ModelProtocol.GEMINI_GENERATE_CONTENT) ||
                    config.providerId.contains("deepseek", ignoreCase = true),
                supportsPromptCaching = config.protocol in setOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES, ModelProtocol.ANTHROPIC_MESSAGES, ModelProtocol.GEMINI_GENERATE_CONTENT),
            ),
        )
    }

    override fun generate(original: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
        // LOCAL_ONLY carries explicit consent to store without transmitting bytes. All other
        // attachments (including prior turns) retain full preflight validation.
        val request = original.copy(
            messages = com.cordiact.core.attachment.AttachmentHistoryPolicy.normalize(
                original.messages,
            ),
        )
        val running = RunningCall()
        fun emitEvent(event: ModelEvent) = running.emit(onEvent, event)
        try {
            validateProviderOptions(request)
        } catch (_: IllegalArgumentException) {
            emitEvent(ModelEvent.Failed("unsupported_generation_options", "The selected model route does not support these options"))
            return ModelCall {}
        }
        val key = try {
            credentials.apiKey()?.trim().orEmpty()
        } catch (_: Exception) {
            emitEvent(ModelEvent.Failed("credentials_unavailable", "${config.displayName} credentials are unavailable"))
            return ModelCall {}
        }
        if (key.isEmpty()) {
            emitEvent(ModelEvent.Failed("missing_credentials", "${config.displayName} API key is not configured"))
            return ModelCall {}
        }
        if (request.model.providerId != providerId || config.models.none { it == request.model.modelId }) {
            emitEvent(ModelEvent.Failed("unsupported_model", "The requested ${config.displayName} model is not configured"))
            return ModelCall {}
        }
        if (request.messages.isEmpty()) {
            emitEvent(ModelEvent.Failed("invalid_request", "At least one message is required"))
            return ModelCall {}
        }
        if (config.protocol in setOf(ModelProtocol.ANTHROPIC_MESSAGES, ModelProtocol.GEMINI_GENERATE_CONTENT) &&
            request.messages.none { it.role != MessageRole.SYSTEM }
        ) {
            emitEvent(ModelEvent.Failed("invalid_request", "${config.displayName} requires at least one non-system message"))
            return ModelCall {}
        }
        if (request.messages.any { it.role == MessageRole.TOOL } && !supportsToolCalls(config.protocol)) {
            // Rejecting here rather than dropping the messages: silently stripping tool results
            // would send a request the model cannot make sense of, and the failure would look
            // like a bad answer instead of an unsupported protocol.
            emitEvent(
                ModelEvent.Failed(
                    "unsupported_message",
                    "${config.displayName} does not support tool messages for protocol ${config.protocol}",
                ),
            )
            return ModelCall {}
        }

        // Attachment checks happen before the connection is opened: an unsupported model, a
        // missing object or an over-budget request must never reach the network, and must never be
        // silently downgraded to "text only".
        val attachmentPlans = try {
            preflightAttachments(request)
        } catch (failure: AttachmentException) {
            emitEvent(
                ModelEvent.Failed(
                    "attachment_rejected",
                    failure.message ?: "The attachments cannot be sent to ${config.displayName}",
                ),
            )
            return ModelCall {}
        }

        activeCalls.add(running)
        try {
            val future = executor.submit {
                var terminal = false
                try {
                    if (running.cancelled.get()) return@submit
                    fun requestWithCache(): ModelGenerationRequest {
                        val cache = request.promptCache
                        val name = if (cache != null && cache.mode != PromptCacheMode.DISABLED &&
                            !cache.prefixDigest.isNullOrBlank() && supportsGeminiResourceCache) {
                            ensureGeminiCache(request, key, cache, running)
                        } else null
                        return request.copy(promptCache = cache?.copy(cachedContentName = name))
                    }
                    fun send(wireRequest: ModelGenerationRequest): HttpURLConnection? {
                        if (running.cancelled.get()) return null
                        val body = requestBody(wireRequest, attachmentPlans).toString().toByteArray(StandardCharsets.UTF_8)
                        val connection = URI(requestUrl(request.model.modelId)).toURL().openConnection() as HttpURLConnection
                        if (!running.attachConnection(connection)) return null
                        connection.requestMethod = "POST"
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = config.connectTimeoutMillis
                        connection.readTimeout = config.readTimeoutMillis
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.setRequestProperty("Accept", "text/event-stream")
                        setAuthHeaders(connection, key)
                        connection.outputStream.use { it.write(body) }
                        return connection
                    }
                    var wireRequest = requestWithCache()
                    var connection = send(wireRequest) ?: return@submit
                    var status = connection.responseCode
                    if (status == 404 && wireRequest.promptCache?.cachedContentName != null) {
                        connection.disconnect()
                        val digest = geminiCacheKey(request, key, checkNotNull(request.promptCache))
                        synchronized(geminiCaches) {
                            geminiCaches.remove(digest)
                            runCatching { promptCacheResources?.deleteResource(digest) }
                        }
                        wireRequest = requestWithCache()
                        connection = send(wireRequest) ?: return@submit
                        status = connection.responseCode
                    }
                    if (status !in 200..299) {
                        val failure = readHttpFailure(connection, status, key)
                        if (!running.cancelled.get()) {
                            emitEvent(failure)
                            terminal = true
                        }
                        return@submit
                    }
                    if (!connection.contentType.orEmpty().contains("text/event-stream", ignoreCase = true)) {
                        if (config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT) {
                            val body = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { readBoundedBody(it, MAX_RESPONSE_CHARS) }
                            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                            if (!running.cancelled.get()) {
                                if (json == null) {
                                    emitEvent(ModelEvent.Failed("invalid_response", "${config.displayName} returned an invalid response"))
                                } else if (json.has("error") && !json.get("error").isJsonNull) {
                                    emitEvent(ModelEvent.Failed("provider_error", "${config.displayName} returned an error"))
                                } else {
                                    val calls = linkedMapOf<Int, MutableToolCallFragment>()
                                    var hasText = false
                                    geminiCandidate(json)?.getAsJsonObject("content")?.getAsJsonArray("parts")?.forEach {
                                        collectGeminiPart(it.asJsonObject, calls) { text ->
                                            hasText = hasText || text.isNotBlank()
                                            emitEvent(ModelEvent.Delta(text))
                                        }
                                    }
                                    if (hasText || calls.isNotEmpty()) {
                                        emitToolCalls(calls, request.tools, ::emitEvent)
                                        val usage = json.getAsJsonObject("usageMetadata")
                                        emitEvent(ModelEvent.Completed(
                                            inputTokens = usage?.longOrNull("promptTokenCount"),
                                            outputTokens = usage?.longOrNull("candidatesTokenCount")?.let {
                                                it + (usage.longOrNull("thoughtsTokenCount") ?: 0L)
                                            },
                                            cacheReadTokens = usage?.longOrNull("cachedContentTokenCount"),
                                            cacheResource = wireRequest.promptCache?.cachedContentName,
                                        ))
                                    } else {
                                        emitEvent(ModelEvent.Failed("empty_completion", "Gemini returned no text or tool calls"))
                                    }
                                }
                                terminal = true
                            }
                        } else {
                            connection.inputStream.close()
                            if (!running.cancelled.get()) {
                                emitEvent(ModelEvent.Failed("invalid_content_type", "${config.displayName} did not return an event stream"))
                                terminal = true
                            }
                        }
                        return@submit
                    }

                    var completed = false
                    var finishReason: String? = null
                    var hasVisibleText = false
                    var failed = false
                    var streamedTextChars = 0
                    var inputTokens: Long? = null
                    var outputTokens: Long? = null
                    var cacheReadTokens: Long? = null
                    var cacheWriteTokens: Long? = null
                    var cacheMissTokens: Long? = null
                    var outputLimitReached = false
                    var eventName = ""
                    var data = StringBuilder()
                    // OpenAI streams tool calls as fragments keyed by index: the name arrives on
                    // the first fragment and the arguments accumulate across later ones. They are
                    // gathered here and emitted once at the end, because a half-parsed argument
                    // string is not a callable tool call.
                    val pendingCalls = linkedMapOf<Int, MutableToolCallFragment>()
                    val nativeThinking = sortedMapOf<Int, JsonObject>()
                    val reasoningText = StringBuilder()
                    var reasoningChars = 0
                    fun boundedReasoning(value: String, visible: Boolean = false) {
                        if (value.length > MAX_STREAM_TEXT_CHARS - reasoningChars) throw StreamLimitException()
                        reasoningChars += value.length
                        if (visible && value.isNotEmpty()) emitEvent(ModelEvent.Thinking(value))
                    }
                    fun emitDelta(text: String) {
                        if (text.length > MAX_STREAM_TEXT_CHARS - streamedTextChars) throw StreamLimitException()
                        streamedTextChars += text.length
                        hasVisibleText = hasVisibleText || text.isNotBlank()
                        emitEvent(ModelEvent.Delta(text))
                    }
                    connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                        fun dispatch() {
                            val payload = data.toString().trim()
                            val event = eventName
                            data = StringBuilder()
                            eventName = ""
                            if (payload.isEmpty()) return
                            if (payload == "[DONE]") {
                                completed = true
                                return
                            }
                            val json = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
                            if (json == null) {
                                failed = true
                                emitEvent(ModelEvent.Failed("invalid_stream", "${config.displayName} sent an invalid event"))
                                return
                            }
                            val type = json.string("type") ?: event
                            when (config.protocol) {
                                ModelProtocol.OPENAI_IMAGES -> error("Use generate_image for image models")
                                ModelProtocol.OPENAI_CHAT_COMPLETIONS -> {
                                    // DeepSeek and other OpenAI-compatible providers report usage in the
                                    // final chunk, with an empty `choices` array.
                                    json.getAsJsonObject("usage")?.let { usage ->
                                        usage.longOrNull("prompt_tokens")?.let { inputTokens = it }
                                        usage.longOrNull("completion_tokens")?.let { outputTokens = it }
                                        usage.getAsJsonObject("prompt_tokens_details")?.longOrNull("cached_tokens")?.let { cacheReadTokens = it }
                                        usage.getAsJsonObject("prompt_tokens_details")?.longOrNull("cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                                        usage.longOrNull("prompt_cache_hit_tokens")?.let { cacheReadTokens = it }
                                        usage.longOrNull("prompt_cache_miss_tokens")?.let { cacheMissTokens = it }
                                    }
                                }
                                else -> Unit
                            }
                            when (config.protocol) {
                                ModelProtocol.OPENAI_IMAGES -> error("Use generate_image for image models")
                                ModelProtocol.OPENAI_CHAT_COMPLETIONS -> {
                                    val choice = json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                                    if (choice?.string("finish_reason") == "length") outputLimitReached = true
                                    choice?.string("finish_reason")?.let { finishReason = it }
                                    val deltaObject = choice?.getAsJsonObject("delta")
                                    if (isDeepSeek) deltaObject?.string("reasoning_content")?.let {
                                        boundedReasoning(it, visible = true)
                                        reasoningText.append(it)
                                    }
                                    val delta = deltaObject?.get("content")
                                    if (delta?.isJsonPrimitive == true && delta.asJsonPrimitive.isString) {
                                        delta.asString.takeIf(String::isNotEmpty)?.let(::emitDelta)
                                    }
                                    deltaObject?.getAsJsonArray("tool_calls")?.forEach { element ->
                                        val fragment = element.asJsonObject
                                        val index = fragment.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                        val target = pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                        fragment.string("id")?.takeIf(String::isNotBlank)?.let { target.id = it }
                                        val function = fragment.getAsJsonObject("function")
                                        function?.string("name")?.takeIf(String::isNotBlank)?.let { target.name = it }
                                        function?.get("arguments")?.takeIf { it.isJsonPrimitive }?.asString
                                            ?.let { target.arguments.append(it) }
                                    }
                                }
                                ModelProtocol.ANTHROPIC_MESSAGES -> when (type) {
                                    // A tool_use block announces id and name once; the arguments
                                    // then arrive as input_json_delta fragments keyed by block
                                    // index, the same shape as OpenAI but under different names.
                                    "content_block_start" -> {
                                        val block = json.getAsJsonObject("content_block")
                                        val index = json.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                        when (block?.string("type")) {
                                            "thinking", "redacted_thinking" -> {
                                                val native = checkNotNull(block).deepCopy()
                                                boundedReasoning(native.toString())
                                                nativeThinking[index] = native
                                            }
                                            "text" -> block?.string("text")?.takeIf(String::isNotEmpty)?.let(::emitDelta)
                                        }
                                        if (block?.string("type") == "tool_use") {
                                            val target = pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                            block.string("id")?.takeIf(String::isNotBlank)?.let { target.id = it }
                                            block.string("name")?.takeIf(String::isNotBlank)?.let { target.name = it }
                                            block.getAsJsonObject("input")?.takeIf { it.size() > 0 }
                                                ?.let { target.arguments.append(it.toString()) }
                                        }
                                    }
                                    "content_block_delta" -> {
                                        val delta = json.getAsJsonObject("delta")
                                        when (delta?.string("type")) {
                                            "text_delta" -> delta.string("text")
                                                ?.takeIf(String::isNotEmpty)?.let(::emitDelta)
                                            "thinking_delta", "signature_delta" -> {
                                                val field = if (delta.string("type") == "thinking_delta") "thinking" else "signature"
                                                val index = json.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                                val native = nativeThinking[index]
                                                delta.string(field)?.let { value ->
                                                    boundedReasoning(value, visible = field == "thinking")
                                                    native?.addProperty(field, native.string(field).orEmpty() + value)
                                                }
                                            }
                                            "input_json_delta" -> {
                                                val index = json.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                                delta.string("partial_json")?.let {
                                                    pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                                        .arguments.append(it)
                                                }
                                            }
                                        }
                                    }
                                    "message_start" -> json.getAsJsonObject("message")?.getAsJsonObject("usage")?.let { usage ->
                                        usage.longOrNull("output_tokens")?.let { outputTokens = it }
                                        // Anthropic splits cached and uncached prompt tokens into separate counts.
                                        val input = listOf("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")
                                            .mapNotNull { usage.longOrNull(it) }
                                        if (input.isNotEmpty()) inputTokens = input.sum()
                                        usage.longOrNull("cache_creation_input_tokens")?.let { cacheWriteTokens = it }
                                        usage.longOrNull("cache_read_input_tokens")?.let { cacheReadTokens = it }
                                    }
                                    "message_delta" -> {
                                        finishReason = json.getAsJsonObject("delta")?.string("stop_reason")
                                        if (finishReason == "max_tokens") outputLimitReached = true
                                        json.getAsJsonObject("usage")?.longOrNull("output_tokens")?.let { outputTokens = it }
                                    }
                                    "message_stop" -> completed = true
                                    "error" -> {
                                        failed = true
                                        emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported a stream error", true))
                                    }
                                }
                                ModelProtocol.GEMINI_GENERATE_CONTENT -> {
                                    json.getAsJsonObject("usageMetadata")?.let { usage ->
                                        usage.longOrNull("promptTokenCount")?.let { inputTokens = it }
                                        usage.longOrNull("cachedContentTokenCount")?.let { cacheReadTokens = it }
                                        usage.longOrNull("candidatesTokenCount")?.let { count ->
                                            outputTokens = count + (usage.longOrNull("thoughtsTokenCount") ?: 0L)
                                        }
                                    }
                                    json.getAsJsonArray("candidates")?.forEach { candidate ->
                                        val candidateObject = candidate.asJsonObject
                                        candidateObject.getAsJsonObject("content")?.getAsJsonArray("parts")?.forEach { part ->
                                            collectGeminiPart(part.asJsonObject, pendingCalls, ::emitDelta)
                                        }
                                        candidateObject.string("finishReason")?.let {
                                            finishReason = it
                                            if (it == "MAX_TOKENS") outputLimitReached = true
                                            if (it != "FINISH_REASON_UNSPECIFIED") completed = true
                                        }
                                    }
                                    if (json.has("error") && !json.get("error").isJsonNull) {
                                        failed = true
                                        emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported a stream error", true))
                                    }
                                }
                                ModelProtocol.OPENAI_RESPONSES -> when (type) {
                                    "response.output_text.delta" -> json.string("delta")?.takeIf(String::isNotEmpty)
                                        ?.let(::emitDelta)
                                    // A function call is announced as an output item, then its
                                    // arguments stream in pieces.
                                    "response.output_item.added" -> {
                                        val item = json.getAsJsonObject("item")
                                        if (item?.string("type") == "function_call") {
                                            val index = json.get("output_index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                            val target = pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                            item.string("call_id")?.takeIf(String::isNotBlank)?.let { target.id = it }
                                            item.string("name")?.takeIf(String::isNotBlank)?.let { target.name = it }
                                            item.string("arguments")?.takeIf(String::isNotBlank)
                                                ?.let { target.arguments.append(it) }
                                        }
                                    }
                                    "response.function_call_arguments.delta" -> {
                                        val index = json.get("output_index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                        json.string("delta")?.let {
                                            pendingCalls.getOrPut(index) { MutableToolCallFragment() }
                                                .arguments.append(it)
                                        }
                                    }
                                    "response.completed", "response.incomplete" -> {
                                        val response = json.getAsJsonObject("response")
                                        response?.getAsJsonObject("usage")?.let { usage ->
                                            inputTokens = usage.longOrNull("input_tokens")
                                            outputTokens = usage.longOrNull("output_tokens")
                                            usage.getAsJsonObject("input_tokens_details")?.longOrNull("cached_tokens")?.let { cacheReadTokens = it }
                                        }
                                        when {
                                            type == "response.completed" -> completed = true
                                            response?.getAsJsonObject("incomplete_details")?.string("reason") == "max_output_tokens" -> {
                                                outputLimitReached = true
                                                completed = true
                                            }
                                            else -> {
                                                failed = true
                                                emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported an incomplete response", true))
                                            }
                                        }
                                    }
                                    "response.failed", "error" -> {
                                        failed = true
                                        emitEvent(ModelEvent.Failed("provider_stream_error", "${config.displayName} reported a stream error", true))
                                    }
                                }
                            }
                        }
                        while (!running.cancelled.get() && !failed && (!completed || config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT)) {
                            val line = readBoundedLine(reader, MAX_SSE_EVENT_CHARS + "data: ".length + 1) ?: break
                            if (line.isEmpty()) dispatch()
                            else if (line.startsWith("data:")) {
                                val payload = line.substring(5).removePrefix(" ")
                                val separator = if (data.isEmpty()) 0 else 1
                                if (data.length + separator + payload.length > MAX_SSE_EVENT_CHARS) throw StreamLimitException()
                                if (separator != 0) data.append('\n')
                                data.append(payload)
                            } else if (line.startsWith("event:")) eventName = line.substringAfter(':').trim()
                        }
                        if (data.isNotEmpty() && !failed && (!completed || config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT)) dispatch()
                    }
                    if (!running.cancelled.get()) {
                        when {
                            failed -> terminal = true
                            completed -> {
                                // Emit before Completed: the loop must learn what to run before
                                // the round is considered finished, otherwise it would treat a
                                // tool request as a final answer.
                                if (config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT && !outputLimitReached && !hasVisibleText && pendingCalls.isEmpty()) {
                                    emitEvent(ModelEvent.Failed("empty_completion", "Gemini returned no text or tool calls"))
                                } else {
                                    if (!outputLimitReached) {
                                        val continuation = when {
                                            config.protocol == ModelProtocol.ANTHROPIC_MESSAGES && nativeThinking.isNotEmpty() ->
                                                ModelContinuation(request.model, config.protocol.name,
                                                    JsonArray().apply { nativeThinking.values.forEach(::add) }.toString())
                                            config.protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS && reasoningText.isNotEmpty() ->
                                                ModelContinuation(request.model, config.protocol.name, reasoningText.toString())
                                            else -> null
                                        }
                                        emitToolCalls(pendingCalls, request.tools, ::emitEvent, continuation)
                                    }
                                    emitEvent(ModelEvent.Completed(inputTokens, outputTokens, outputLimitReached, finishReason = finishReason,
                                        cacheReadTokens = cacheReadTokens, cacheWriteTokens = cacheWriteTokens, cacheMissTokens = cacheMissTokens,
                                        cacheResource = wireRequest.promptCache?.cachedContentName))
                                }
                                terminal = true
                            }
                            else -> {
                                val dropped = pendingCalls.size
                                val detail = if (dropped == 0) "stream ended before completion"
                                else "stream ended before completion; $dropped incomplete tool call(s) were not executed"
                                emitEvent(ModelEvent.Failed("incomplete_stream", "${config.displayName} $detail", true))
                                terminal = true
                            }
                        }
                    }
                } catch (failure: Exception) {
                    if (!running.cancelled.get()) {
                        if (failure is StreamLimitException) {
                            emitEvent(ModelEvent.Failed("stream_limit_exceeded", "${config.displayName} sent an oversized stream event"))
                        } else {
                            emitEvent(ModelEvent.Failed("transport_error", "${config.displayName} request failed", true))
                        }
                        terminal = true
                    }
                } finally {
                    running.connection.getAndSet(null)?.disconnect()
                    activeCalls.remove(running)
                    if (!terminal && !running.cancelled.get()) {
                        emitEvent(ModelEvent.Failed("incomplete_stream", "${config.displayName} stream ended before completion", true))
                    }
                }
            }
            running.attachFuture(future)
        } catch (_: Exception) {
            activeCalls.remove(running)
            emitEvent(ModelEvent.Failed("backend_unavailable", "${config.displayName} backend is unavailable", true))
            return ModelCall {}
        }
        return ModelCall {
            running.cancel()
            activeCalls.remove(running)
        }
    }

    fun cancelActiveCalls() = activeCalls.toList().forEach { it.cancel() }

    override fun close() {
        cancelActiveCalls()
        executor.shutdownNow()
    }

    private fun requestUrl(modelId: String): String = when (config.protocol) {
        ModelProtocol.GEMINI_GENERATE_CONTENT -> config.endpoint
            .replace("{model}", URLEncoder.encode(modelId, "UTF-8").replace("+", "%20"))
        else -> config.endpoint
    }

    private fun setAuthHeaders(connection: HttpURLConnection, key: String) {
        when (config.protocol) {
            ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES, ModelProtocol.OPENAI_IMAGES -> connection.setRequestProperty("Authorization", "Bearer $key")
            ModelProtocol.ANTHROPIC_MESSAGES -> {
                connection.setRequestProperty("x-api-key", key)
                connection.setRequestProperty("anthropic-version", "2023-06-01")
            }
            ModelProtocol.GEMINI_GENERATE_CONTENT -> connection.setRequestProperty("x-goog-api-key", key)
        }
    }

    private fun validateProviderOptions(request: ModelGenerationRequest) {
        val options = request.providerOptions
        val valid = when (config.protocol) {
            ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES ->
                options is ProviderGenerationOptions.None || options is ProviderGenerationOptions.OpenAi ||
                    (config.protocol == ModelProtocol.OPENAI_CHAT_COMPLETIONS && isDeepSeek && options is ProviderGenerationOptions.DeepSeek)
            ModelProtocol.ANTHROPIC_MESSAGES ->
                options is ProviderGenerationOptions.None || options is ProviderGenerationOptions.Anthropic ||
                    (options is ProviderGenerationOptions.DeepSeek && isDeepSeek)
            ModelProtocol.GEMINI_GENERATE_CONTENT -> options is ProviderGenerationOptions.None || options is ProviderGenerationOptions.Gemini
            ModelProtocol.OPENAI_IMAGES -> options is ProviderGenerationOptions.None
        }
        require(valid) { "Unsupported provider options" }
        when (options) {
            is ProviderGenerationOptions.OpenAi -> {
                require(options.verbosity == null || (config.protocol == ModelProtocol.OPENAI_RESPONSES &&
                    options.verbosity in setOf("low", "medium", "high")))
                require(options.promptCacheRetention == null || (isPublicOpenAi && !isDeepSeek &&
                    options.promptCacheRetention in setOf("in_memory", "24h")))
            }
            is ProviderGenerationOptions.DeepSeek -> {
                require(options.outputEffort == null || (options.thinking != false &&
                    options.outputEffort in setOf("low", "high", "max")))
            }
            else -> Unit
        }
    }

    private val supportsGeminiResourceCache get() = config.protocol == ModelProtocol.GEMINI_GENERATE_CONTENT &&
        (endpointHost == "generativelanguage.googleapis.com" || config.allowInsecureLoopbackForTests)
    private val endpointHost = URI(config.endpoint.replace("{model}", "model")).host.lowercase()
    private val isDeepSeek = endpointHost == "api.deepseek.com" ||
        (config.allowInsecureLoopbackForTests && config.providerId.startsWith("deepseek"))
    private val isPublicOpenAi = endpointHost == "api.openai.com" || config.allowInsecureLoopbackForTests

    private fun usesMaxCompletionTokens(modelId: String): Boolean {
        val id = modelId.lowercase()
        val family = id.substringBefore('-')
        return family in setOf("o1", "o3", "o4") || id == "gpt-5" || id.startsWith("gpt-5-") ||
            id.startsWith("gpt-5.")
    }

    private fun mappedValue(value: ReasoningEffort?, mappings: Map<ReasoningEffort, String>?, label: String): String? {
        if (value == null || value == ReasoningEffort.AUTO) return null
        return mappings?.get(value) ?: throw IllegalArgumentException(
            "${config.providerId}/${label}: ${value.name.lowercase()} is not declared for this model",
        )
    }

    private fun mappedValue(value: ResponseSpeed?, mappings: Map<ResponseSpeed, String>?, label: String): String? {
        if (value == null || value == ResponseSpeed.AUTO) return null
        return mappings?.get(value) ?: throw IllegalArgumentException(
            "${config.providerId}/${label}: ${value.name.lowercase()} is not declared for this model",
        )
    }

    /**
     * Validates every message that carries attachment parts, before any network work.
     *
     * Returns one immutable plan per attachment message, keyed by the message itself so the body
     * builder can attach the exact plan that was approved.
     */
    internal fun preflightAttachments(request: ModelGenerationRequest): Map<ModelMessage, TransmissionPlan> {
        val withAttachments = request.messages.filter { hasAttachmentParts(it) }
        if (withAttachments.isEmpty()) return emptyMap()

        val workspaceId = request.workspaceId ?: throw AttachmentException(
            AttachmentErrorCode.CROSS_WORKSPACE,
            "Attachment messages need a Workspace context",
        )
        val reader = attachmentReader ?: throw AttachmentException(
            AttachmentErrorCode.STORAGE_FAILURE,
            "No attachment store is wired into ${config.providerId}",
        )
        val capability = config.attachmentCapabilities[request.model.modelId]
            ?: AttachmentInputCapability.UNSUPPORTED
        val planner = AttachmentPlanner(reader, com.cordiact.core.attachment.AttachmentPolicy.validate(attachmentPolicy?.limits() ?: attachmentLimits))
        val plans = LinkedHashMap<ModelMessage, TransmissionPlan>(withAttachments.size)
        for (message in withAttachments) {
            val plan = try {
                if (message.role != MessageRole.USER) {
                    throw AttachmentException(
                        AttachmentErrorCode.UNSUPPORTED_INTERPRETATION,
                        "Only user messages may carry attachments",
                    )
                }
                // `content` is only a projection of the parts. If it says something the parts do
                // not, sending the parts would silently drop the user's words.
                val projection = MessageParts.plainText(message.parts)
                if (message.content.isNotBlank() && message.content != projection) {
                    throw AttachmentException(
                        AttachmentErrorCode.EMPTY_MESSAGE,
                        "The message text is not represented in its parts; rebuild the message before sending",
                    )
                }
                planner.plan(
                    TransmissionRequest(
                        workspaceId = workspaceId,
                        sessionId = request.sessionId,
                        providerId = config.providerId,
                        modelId = request.model.modelId,
                        protocol = config.protocol.name,
                        endpointRevision = endpointRevision(),
                        policyRevision = ATTACHMENT_POLICY_REVISION,
                        capability = capability,
                        parts = message.parts,
                    ),
                )
            } catch (failure: AttachmentException) {
                recordDenied(
                    workspaceId = workspaceId,
                    request = request,
                    attachmentId = message.parts.filterIsInstance<MessagePart.Attachment>().firstOrNull()?.id?.value,
                    reasonCode = failure.code.name,
                )
                throw failure
            }

            for (attachment in plan.attachments) {
                try {
                    attachmentAudit.record(
                        AttachmentAuditEvent(
                            action = AttachmentAuditAction.SEND,
                            decision = AttachmentAuditDecision.ALLOWED,
                            workspaceId = workspaceId,
                            sessionId = request.sessionId,
                            attachmentId = attachment.attachmentId.value,
                            renditionId = attachment.renditionId,
                            mimeType = attachment.mimeType,
                            byteSize = attachment.byteSize,
                            sha256 = attachment.sha256,
                            endpointFingerprint = plan.fingerprint.take(16),
                            interpretation = attachment.interpretation,
                            policyRevision = plan.policyRevision,
                        ),
                    )
                } catch (failure: Exception) {
                    throw AttachmentException(
                        AttachmentErrorCode.STORAGE_FAILURE,
                        "The attachment audit log is unavailable; the request was not sent",
                        failure,
                    )
                }
            }
            plans[message] = plan
        }
        return plans
    }

    /** A denied send is refused regardless of whether the audit sink itself is healthy. */
    private fun recordDenied(
        workspaceId: String,
        request: ModelGenerationRequest,
        attachmentId: String?,
        reasonCode: String,
    ) {
        runCatching {
            attachmentAudit.record(
                AttachmentAuditEvent(
                    action = AttachmentAuditAction.SEND,
                    decision = AttachmentAuditDecision.DENIED,
                    workspaceId = workspaceId,
                    sessionId = request.sessionId,
                    attachmentId = attachmentId,
                    reasonCode = reasonCode,
                    policyRevision = ATTACHMENT_POLICY_REVISION,
                ),
            )
        }
    }

    private fun hasAttachmentParts(message: ModelMessage): Boolean =
        message.parts.any { part -> part is MessagePart.Attachment }

    /**
     * Returns the approved plan for [message], or null for a text-only message.
     *
     * A message that carries attachment parts but has no plan is a bug in the caller, and is
     * refused here rather than encoded as text: dropping media silently is the one outcome this
     * feature must never produce.
     */
    private fun planFor(
        plans: Map<ModelMessage, TransmissionPlan>,
        message: ModelMessage,
    ): TransmissionPlan? {
        val plan = plans[message]
        if (plan == null && hasAttachmentParts(message)) {
            throw AttachmentException(
                AttachmentErrorCode.UNSUPPORTED_CAPABILITY,
                "An attachment message reached the request body without an approved plan",
            )
        }
        return plan
    }

    /** Content blocks for one planned message, in the order the user selected them. */
    private fun attachmentBlocks(request: ModelGenerationRequest, plan: TransmissionPlan): JsonArray {
        val workspaceId = request.workspaceId ?: throw AttachmentException(
            AttachmentErrorCode.CROSS_WORKSPACE,
            "Attachment messages need a Workspace context",
        )
        val reader = attachmentReader ?: throw AttachmentException(
            AttachmentErrorCode.STORAGE_FAILURE,
            "No attachment store is wired into ${config.providerId}",
        )
        val encoder = AttachmentWireEncoder { planned ->
            reader.open(workspaceId, planned.attachmentId, planned.renditionId).use { it.readBytes() }
        }
        return JsonArray().apply {
            encoder.encodeOrdered(config.protocol, plan).forEach(::add)
        }
    }

    /** Stable identifier for the endpoint, so a plan cannot be reused after the URL changes. */
    private fun endpointRevision(): String = MessageDigest.getInstance("SHA-256")
        .digest(config.endpoint.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(16)

    private fun ensureGeminiCache(
        request: ModelGenerationRequest,
        credential: String,
        cache: com.cordiact.core.conversation.PromptCacheContext,
        running: RunningCall,
    ): String? {
        val key = geminiCacheKey(request, credential, cache)
        val now = System.currentTimeMillis()
        synchronized(geminiCaches) {
            geminiCaches.entries.removeIf { it.value.expiresAtMillis <= now }
            geminiCaches[key]?.let {
                check(it.name != null || cache.mode != PromptCacheMode.REQUIRE) { "Gemini cached content creation failed" }
                return it.name
            }
        }
        val stored = runCatching { promptCacheResources?.get(key) }.getOrNull()
        if (stored != null && stored.expiresAtMillis > now && stored.name.matches(geminiResourceName)) {
            return stored.name
        }
        val base = URI(requestUrl(request.model.modelId))
        val marker = "/models/"
        val path = base.rawPath.orEmpty().substringBefore(marker).ifBlank { "/v1beta" }
        val address = URI(base.scheme, base.rawAuthority, path + "/cachedContents", null, null).toURL()
        val body = JsonObject().apply {
            addProperty("model", "models/${request.model.modelId}")
            val system = request.messages.filter { it.role == MessageRole.SYSTEM }.joinToString("\n") { it.content }
            if (system.isNotBlank()) add("systemInstruction", JsonObject().apply {
                add("parts", JsonArray().apply { add(JsonObject().apply { addProperty("text", system) }) })
            })
            if (request.tools.isNotEmpty()) add("tools", JsonArray().apply {
                add(JsonObject().apply {
                    add("functionDeclarations", JsonArray().apply {
                        request.tools.forEach { tool -> add(JsonObject().apply {
                            addProperty("name", wireName(tool.name))
                            addProperty("description", tool.description)
                            add("parametersJsonSchema", JsonParser.parseString(tool.parametersJson))
                        }) }
                    })
                })
            })
            when (cache.retention) {
                com.cordiact.core.conversation.PromptCacheRetention.DEFAULT -> Unit
                com.cordiact.core.conversation.PromptCacheRetention.FIVE_MINUTES -> addProperty("ttl", "300s")
                com.cordiact.core.conversation.PromptCacheRetention.ONE_HOUR -> addProperty("ttl", "3600s")
                com.cordiact.core.conversation.PromptCacheRetention.TWELVE_HOURS -> addProperty("ttl", "43200s")
                com.cordiact.core.conversation.PromptCacheRetention.TWENTY_FOUR_HOURS -> addProperty("ttl", "86400s")
            }
        }
        val connection = address.openConnection() as HttpURLConnection
        check(running.attachConnection(connection))
        val result = try {
            check(!running.cancelled.get())
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = config.connectTimeoutMillis
            connection.readTimeout = config.readTimeoutMillis
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("x-goog-api-key", credential)
            connection.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            check(connection.responseCode in 200..299)
            val response = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { readBoundedBody(it, 64 * 1024) }
            val json = JsonParser.parseString(response).asJsonObject
            val name = requireNotNull(json.string("name")).also {
                require(it.matches(geminiResourceName))
            }
            val expiry = java.time.Instant.parse(requireNotNull(json.string("expireTime"))).toEpochMilli()
            check(expiry > now)
            GeminiCache(name, expiry)
        } catch (_: Exception) {
            GeminiCache(null, now + 60_000L)
        } finally {
            connection.disconnect()
            running.connection.compareAndSet(connection, null)
        }
        if (running.cancelled.get()) return null
        val retained = synchronized(geminiCaches) {
            val concurrent = geminiCaches[key]?.takeIf { it.name != null && it.expiresAtMillis > now }
            concurrent ?: result.also {
                if (geminiCaches.size >= 64) geminiCaches.remove(geminiCaches.keys.first())
                geminiCaches[key] = it
            }
        }
        retained.name?.let { name ->
            runCatching { promptCacheResources?.put(key, PromptCacheResource(name, retained.expiresAtMillis)) }
        }
        check(retained.name != null || cache.mode != PromptCacheMode.REQUIRE) { "Gemini cached content creation failed" }
        return retained.name
    }

    private val geminiResourceName = Regex("cachedContents/[A-Za-z0-9_-]+")

    private fun geminiCacheKey(
        request: ModelGenerationRequest,
        credential: String,
        cache: com.cordiact.core.conversation.PromptCacheContext,
    ): String {
        val scope = listOf(config.endpoint, config.providerId, request.workspaceId.orEmpty(), request.sessionId,
            request.model.modelId, checkNotNull(cache.prefixDigest), cache.retention.name, credential)
        val framed = scope.joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256")
            .digest(framed.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    internal fun requestBody(
        request: ModelGenerationRequest,
        attachmentPlans: Map<ModelMessage, TransmissionPlan> = emptyMap(),
    ): JsonObject {
        validateProviderOptions(request)
        val parameters = config.defaults.mergedWith(config.modelDefaults[request.model.modelId] ?: GenerationParameters.NONE).mergedWith(request.parameters)
        val capabilities = config.effectiveParameterCapabilities(request.model.modelId)
        val effort = mappedValue(parameters.reasoningEffort, capabilities?.reasoningEffortValues, "reasoning effort")
        if (config.protocol !in setOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES)) {
            require(parameters.responseSpeed == null || parameters.responseSpeed == ResponseSpeed.AUTO) {
                "${config.providerId} does not support response speed parameters"
            }
        }
        return when (config.protocol) {
            ModelProtocol.OPENAI_IMAGES -> error("Use generate_image for image models")
            ModelProtocol.OPENAI_CHAT_COMPLETIONS -> chatCompletionsBody(request, parameters, attachmentPlans, effort, capabilities)
            ModelProtocol.ANTHROPIC_MESSAGES -> messagesBody(request, parameters, attachmentPlans, effort)
            ModelProtocol.GEMINI_GENERATE_CONTENT -> geminiBody(request, parameters, attachmentPlans, effort)
            ModelProtocol.OPENAI_RESPONSES -> responsesBody(request, parameters, attachmentPlans, effort, capabilities)
        }
    }

    private fun chatCompletionsBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
        capabilities: ModelParameterCapabilities?,
    ): JsonObject = JsonObject().apply {
        if (URI(config.endpoint).host.equals("api.openai.com", ignoreCase = true)) {
            add("stream_options", JsonObject().apply { addProperty("include_usage", true) })
        }
        addProperty("model", request.model.modelId)
        addProperty("stream", true)
        parameters.temperature?.let { addProperty("temperature", it) }
        val outputField = if (endpointHost == "api.openai.com" && usesMaxCompletionTokens(request.model.modelId)) {
            "max_completion_tokens"
        } else "max_tokens"
        (parameters.maxOutputTokens ?: request.outputBudgetTokens)?.let { addProperty(outputField, it) }
        parameters.topP?.let { addProperty("top_p", it) }
        parameters.stopSequences.takeIf { it.isNotEmpty() }?.let { add("stop", JsonArray().apply { it.forEach(::add) }) }
        val options = request.providerOptions as? ProviderGenerationOptions.OpenAi
        val deepSeekOptions = request.providerOptions as? ProviderGenerationOptions.DeepSeek
        val deepSeekThinking = deepSeekOptions?.thinking ?: effort?.let { it != "off" }.takeIf { isDeepSeek }
        deepSeekThinking?.let { enabled ->
            add("thinking", JsonObject().apply { addProperty("type", if (enabled) "enabled" else "disabled") })
        }
        (deepSeekOptions?.outputEffort ?: effort?.takeIf { isDeepSeek && it != "off" })
            ?.let { addProperty("reasoning_effort", it) }
        (options?.toolChoice ?: deepSeekOptions?.toolChoice)?.let { add("tool_choice", JsonParser.parseString(it)) }
        options?.parallelToolCalls?.let { addProperty("parallel_tool_calls", it) }
        options?.promptCacheRetention?.let { addProperty("prompt_cache_retention", it) }
        if (isPublicOpenAi && !isDeepSeek) request.promptCache?.takeUnless { it.mode == PromptCacheMode.DISABLED }
            ?.key?.let { addProperty("prompt_cache_key", it) }
        options?.responseFormat?.let { format -> add("response_format", JsonObject().apply {
            addProperty("type", "json_schema")
            add("json_schema", JsonObject().apply {
                addProperty("name", format.name)
                addProperty("strict", format.strict)
                add("schema", JsonParser.parseString(format.schemaJson))
            })
        }) }
        if (!isDeepSeek) effort?.let { addProperty("reasoning_effort", it) }
        mappedValue(parameters.responseSpeed, capabilities?.responseSpeedValues, "response speed")
            ?.let { addProperty("service_tier", it) }
        if (request.tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                request.tools.forEach { tool -> add(JsonObject().apply {
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", wireName(tool.name))
                        addProperty("description", tool.description)
                        add("parameters", JsonParser.parseString(tool.parametersJson))
                    })
                }) }
            })
        }
        add("messages", JsonArray().apply {
            request.messages.forEach { message -> add(JsonObject().apply {
                addProperty("role", openAiRole(message.role))
                when (message.role) {
                    MessageRole.TOOL -> {
                        // A tool result carries no prose, only the id it answers.
                        addProperty("content", message.content)
                        addProperty("tool_call_id", message.toolCallId)
                    }
                    else -> {
                        val plan = planFor(attachmentPlans, message)
                        if (plan != null) {
                            add("content", attachmentBlocks(request, plan))
                        } else {
                            addProperty("content", message.content)
                        }
                        if (isDeepSeek) message.continuation?.takeIf {
                            it.model == request.model && it.format == config.protocol.name
                        }?.let { addProperty("reasoning_content", it.payload) }
                        if (message.toolCalls.isNotEmpty()) {
                            add("tool_calls", JsonArray().apply {
                                message.toolCalls.forEach { call -> add(JsonObject().apply {
                                    addProperty("id", call.id)
                                    addProperty("type", "function")
                                    add("function", JsonObject().apply {
                                        addProperty("name", wireName(call.name))
                                        addProperty("arguments", call.argumentsJson)
                                    })
                                }) }
                            })
                        }
                    }
                }
            }) }
        })
    }

    private fun messagesBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
    ): JsonObject = JsonObject().apply {
        addProperty("model", request.model.modelId)
        val maxTokens = parameters.maxOutputTokens ?: request.outputBudgetTokens ?: DEFAULT_MAX_OUTPUT_TOKENS
        addProperty("max_tokens", maxTokens)
        addProperty("stream", true)
        val system = request.messages.filter { it.role == MessageRole.SYSTEM }.joinToString("\n") { it.content }
        val anthropicOptions = request.providerOptions as? ProviderGenerationOptions.Anthropic
        val deepSeekOptions = request.providerOptions as? ProviderGenerationOptions.DeepSeek
        val cacheStablePrefix = !isDeepSeek && (endpointHost == "api.anthropic.com" || config.allowInsecureLoopbackForTests) &&
            request.promptCache?.mode != PromptCacheMode.DISABLED &&
            (anthropicOptions?.cacheStablePrefix ?: (request.promptCache != null))
        if (system.isNotEmpty()) {
            if (cacheStablePrefix) add("system", JsonArray().apply { add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", system)
                add("cache_control", JsonObject().apply {
                    addProperty("type", "ephemeral")
                    if (request.promptCache?.retention == com.cordiact.core.conversation.PromptCacheRetention.ONE_HOUR) {
                        addProperty("ttl", "1h")
                    }
                })
            }) }) else addProperty("system", system)
        }
        parameters.temperature?.let { addProperty("temperature", it) }
        parameters.topP?.let { addProperty("top_p", it) }
        parameters.stopSequences.takeIf { it.isNotEmpty() }?.let { add("stop_sequences", JsonArray().apply { it.forEach(::add) }) }
        (anthropicOptions?.toolChoice ?: deepSeekOptions?.toolChoice)?.let { add("tool_choice", JsonParser.parseString(it)) }
        if (isDeepSeek) {
            val enabled = deepSeekOptions?.thinking ?: effort?.let { it != "off" }
            enabled?.let { add("thinking", JsonObject().apply { addProperty("type", if (it) "enabled" else "disabled") }) }
            (deepSeekOptions?.outputEffort ?: effort?.takeUnless { it == "off" })?.let { value ->
                add("output_config", JsonObject().apply { addProperty("effort", value) })
            }
        } else {
            val budget = anthropicOptions?.thinkingBudgetTokens ?: effort?.toIntOrNull()
            if (budget != null) {
                require(budget in 1024 until maxTokens) { "Claude thinking budget must be at least 1024 and less than max_tokens" }
                add("thinking", JsonObject().apply {
                    addProperty("type", "enabled")
                    addProperty("budget_tokens", budget)
                })
            } else if (effort == "off") {
                add("thinking", JsonObject().apply { addProperty("type", "disabled") })
            }
        }
        if (request.tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                request.tools.forEach { tool -> add(JsonObject().apply {
                    addProperty("name", wireName(tool.name))
                    addProperty("description", tool.description)
                    // Anthropic calls the schema input_schema, not parameters.
                    add("input_schema", JsonParser.parseString(tool.parametersJson))
                }) }
            })
        }
        add("messages", JsonArray().apply {
            request.messages.filter { it.role != MessageRole.SYSTEM }.forEach { message ->
                val previous = if (size() > 0) get(size() - 1).asJsonObject else null
                val previousBlocks = previous?.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
                val turn = JsonObject().apply {
                    // A tool result is a *user* turn in this protocol, and its content is an array
                    // of blocks rather than a string.
                    addProperty("role", if (message.role == MessageRole.ASSISTANT) "assistant" else "user")
                    when (message.role) {
                        MessageRole.TOOL -> add("content", JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("type", "tool_result")
                                addProperty("tool_use_id", message.toolCallId)
                                addProperty("content", message.content)
                                if (message.toolSuccess == false) addProperty("is_error", true)
                            })
                        })
                        else -> if (message.toolCalls.isEmpty() && !hasAttachmentParts(message)) {
                            addProperty("content", message.content)
                        } else {
                            add("content", JsonArray().apply {
                                message.continuation?.takeIf {
                                    it.model == request.model && it.format == config.protocol.name
                                }?.let { replay ->
                                    JsonParser.parseString(replay.payload).asJsonArray.forEach(::add)
                                }
                                val plan = planFor(attachmentPlans, message)
                                if (plan != null) {
                                    attachmentBlocks(request, plan).forEach(::add)
                                } else if (message.content.isNotBlank()) {
                                    add(JsonObject().apply {
                                        addProperty("type", "text")
                                        addProperty("text", message.content)
                                    })
                                }
                                message.toolCalls.forEach { call -> add(JsonObject().apply {
                                    addProperty("type", "tool_use")
                                    addProperty("id", call.id)
                                    addProperty("name", wireName(call.name))
                                    add("input", JsonParser.parseString(call.argumentsJson.ifBlank { "{}" }))
                                }) }
                            })
                        }
                    }
                }
                if (message.role == MessageRole.TOOL && previous?.string("role") == "user" &&
                    previousBlocks?.firstOrNull()?.asJsonObject?.string("type") == "tool_result") {
                    checkNotNull(previousBlocks).addAll(turn.getAsJsonArray("content"))
                } else add(turn)
            }
        })
    }

    private fun geminiBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
    ): JsonObject = JsonObject().apply {
        val cached = request.promptCache?.cachedContentName
        val system = request.messages.filter { it.role == MessageRole.SYSTEM }
        if (cached == null && system.isNotEmpty()) add("systemInstruction", JsonObject().apply {
            add("parts", JsonArray().apply { system.forEach { add(JsonObject().apply { addProperty("text", it.content) }) } })
        })
        if (cached == null && request.tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                add(JsonObject().apply {
                    add("functionDeclarations", JsonArray().apply {
                        request.tools.forEach { tool -> add(JsonObject().apply {
                            addProperty("name", wireName(tool.name))
                            addProperty("description", tool.description)
                            add("parametersJsonSchema", JsonParser.parseString(tool.parametersJson))
                        }) }
                    })
                })
            })
        }
        cached?.let { addProperty("cachedContent", it) }
        val historicalCalls = mutableMapOf<String, ModelToolCall>()
        add("contents", JsonArray().apply {
            request.messages.filter { it.role != MessageRole.SYSTEM }.forEach { message ->
                val turn = JsonObject().apply {
                    message.toolCalls.forEach { historicalCalls[it.id] = it }
                    // A function result is a user turn here as well, as a functionResponse part.
                    addProperty("role", if (message.role == MessageRole.ASSISTANT) "model" else "user")
                    when (message.role) {
                        MessageRole.TOOL -> add("parts", JsonArray().apply {
                            add(JsonObject().apply {
                                add("functionResponse", JsonObject().apply {
                                    val call = historicalCalls[message.toolCallId]
                                    addProperty("name", wireName(requireNotNull(message.toolName ?: call?.name)))
                                    call?.geminiCallId?.let { addProperty("id", it) }
                                    add("response", JsonObject().apply {
                                        addProperty("content", message.content)
                                    })
                                })
                            })
                        })
                        else -> add("parts", JsonArray().apply {
                            val plan = planFor(attachmentPlans, message)
                            if (plan != null) {
                                attachmentBlocks(request, plan).forEach(::add)
                            } else if (message.content.isNotBlank() || message.toolCalls.isEmpty()) {
                                add(JsonObject().apply { addProperty("text", message.content) })
                            }
                            message.toolCalls.forEach { call -> add(JsonObject().apply {
                                call.geminiThoughtSignature?.let { addProperty("thoughtSignature", it) }
                                add("functionCall", JsonObject().apply {
                                    addProperty("name", wireName(call.name))
                                    call.geminiCallId?.let { addProperty("id", it) }
                                    add("args", JsonParser.parseString(call.argumentsJson.ifBlank { "{}" }))
                                })
                            }) }
                        })
                    }
                }
                val previous = if (size() > 0) get(size() - 1).asJsonObject else null
                if (previous != null && previous.get("role") == turn.get("role")) {
                    previous.getAsJsonArray("parts").addAll(turn.getAsJsonArray("parts"))
                } else add(turn)
            }
        })
        val options = request.providerOptions as? ProviderGenerationOptions.Gemini
        val thinkingBudget = options?.thinkingBudgetTokens ?: effort?.toIntOrNull()
        if (parameters.temperature != null || parameters.maxOutputTokens != null || request.outputBudgetTokens != null ||
            parameters.topP != null || parameters.topK != null || parameters.stopSequences.isNotEmpty() ||
            options != null || thinkingBudget != null) {
            add("generationConfig", JsonObject().apply {
                parameters.temperature?.let { addProperty("temperature", it) }
                (parameters.maxOutputTokens ?: request.outputBudgetTokens)?.let { addProperty("maxOutputTokens", it) }
                parameters.topP?.let { addProperty("topP", it) }
                parameters.topK?.let { addProperty("topK", it) }
                parameters.stopSequences.takeIf { it.isNotEmpty() }?.let { add("stopSequences", JsonArray().apply { it.forEach(::add) }) }
                if (thinkingBudget != null || options?.includeThoughts != null) add("thinkingConfig", JsonObject().apply {
                    thinkingBudget?.let { addProperty("thinkingBudget", it) }
                    options?.includeThoughts?.let { addProperty("includeThoughts", it) }
                })
                options?.responseMimeType?.let { addProperty("responseMimeType", it) }
                options?.responseSchemaJson?.let { add("responseSchema", JsonParser.parseString(it)) }
            })
        }
    }

    private fun responsesBody(
        request: ModelGenerationRequest,
        parameters: GenerationParameters,
        attachmentPlans: Map<ModelMessage, TransmissionPlan>,
        effort: String?,
        capabilities: ModelParameterCapabilities?,
    ): JsonObject = JsonObject().apply {
        addProperty("store", false)
        addProperty("model", request.model.modelId)
        addProperty("stream", true)
        val instructionPrefix = request.messages.takeWhile { it.role == MessageRole.SYSTEM }
        val instructions = instructionPrefix.joinToString("\n") { it.content }
        if (instructions.isNotBlank()) addProperty("instructions", instructions)
        (parameters.maxOutputTokens ?: request.outputBudgetTokens)?.let { addProperty("max_output_tokens", it) }
        parameters.temperature?.let { addProperty("temperature", it) }
        parameters.topP?.let { addProperty("top_p", it) }
        val options = request.providerOptions as? ProviderGenerationOptions.OpenAi
        options?.parallelToolCalls?.let { addProperty("parallel_tool_calls", it) }
        options?.toolChoice?.let { add("tool_choice", JsonParser.parseString(it)) }
        options?.promptCacheRetention?.let { addProperty("prompt_cache_retention", it) }
        if (isPublicOpenAi) request.promptCache?.takeUnless { it.mode == PromptCacheMode.DISABLED }
            ?.key?.let { addProperty("prompt_cache_key", it) }
        effort?.let { add("reasoning", JsonObject().apply { addProperty("effort", it) }) }
        mappedValue(parameters.responseSpeed, capabilities?.responseSpeedValues, "response speed")
            ?.let { addProperty("service_tier", it) }
        if (options?.verbosity != null || options?.responseFormat != null) add("text", JsonObject().apply {
            options?.verbosity?.let { addProperty("verbosity", it) }
            options?.responseFormat?.let { format -> add("format", JsonObject().apply {
                addProperty("type", "json_schema")
                addProperty("name", format.name)
                addProperty("strict", format.strict)
                add("schema", JsonParser.parseString(format.schemaJson))
            }) }
        })
        if (request.tools.isNotEmpty()) {
            add("tools", JsonArray().apply {
                request.tools.forEach { tool -> add(JsonObject().apply {
                    // Flat here: type, name and parameters sit at the top level rather than
                    // nested under "function" as in chat completions.
                    addProperty("type", "function")
                    addProperty("name", wireName(tool.name))
                    addProperty("description", tool.description)
                    add("parameters", JsonParser.parseString(tool.parametersJson))
                }) }
            })
        }
        add("input", JsonArray().apply {
            request.messages.drop(instructionPrefix.size).forEach { message -> when (message.role) {
                // A tool result is its own top-level item, not a message with a role.
                MessageRole.TOOL -> add(JsonObject().apply {
                    addProperty("type", "function_call_output")
                    addProperty("call_id", message.toolCallId)
                    addProperty("output", message.content)
                })
                else -> {
                    add(JsonObject().apply {
                        addProperty("role", when (message.role) {
                            MessageRole.SYSTEM -> "system"
                            MessageRole.USER -> "user"
                            MessageRole.ASSISTANT -> "assistant"
                            MessageRole.TOOL -> "user"
                        })
                        val plan = planFor(attachmentPlans, message)
                        if (plan != null) {
                            add("content", attachmentBlocks(request, plan))
                        } else {
                            addProperty("content", message.content)
                        }
                    })
                    // An assistant tool request is also a top-level item, keyed by call_id.
                    message.toolCalls.forEach { call -> add(JsonObject().apply {
                        addProperty("type", "function_call")
                        addProperty("call_id", call.id)
                        addProperty("name", wireName(call.name))
                        addProperty("arguments", call.argumentsJson.ifBlank { "{}" })
                    }) }
                }
            } }
        })
    }

    private fun openAiRole(role: MessageRole): String = when (role) {
        MessageRole.SYSTEM -> "system"
        MessageRole.USER -> "user"
        MessageRole.ASSISTANT -> "assistant"
        MessageRole.TOOL -> "tool"
    }

    private fun JsonObject.string(name: String): String? = get(name)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString

    private fun JsonObject.longOrNull(name: String): Long? = get(name)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
        ?.asLong

    private fun geminiCandidate(json: JsonObject): JsonObject? =
        json.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject

    private fun collectGeminiPart(
        part: JsonObject,
        pending: MutableMap<Int, MutableToolCallFragment>,
        emitText: (String) -> Unit,
    ) {
        if (part.get("thought")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) {
            part.string("text")?.takeIf(String::isNotEmpty)?.let(emitText)
        }
        part.getAsJsonObject("functionCall")?.let { call ->
            val index = pending.size
            pending[index] = MutableToolCallFragment().apply {
                name = requireNotNull(call.string("name")) { "Gemini functionCall has no name" }
                providerCallId = call.string("id")
                id = providerCallId ?: "gemini_${name}_$index"
                thoughtSignature = part.string("thoughtSignature")
                arguments.append(call.get("args")?.toString() ?: "{}")
            }
        }
    }

    private fun readHttpFailure(connection: HttpURLConnection, status: Int, credential: String): ModelEvent.Failed {
        val error = runCatching {
            val body = connection.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use {
                readBoundedBody(it, 64 * 1024)
            } ?: return@runCatching null
            JsonParser.parseString(body).asJsonObject.getAsJsonObject("error")
        }.getOrNull()
        val providerCode = sequenceOf("code", "type", "status").mapNotNull { error?.string(it) }
            .firstOrNull { it in publicErrorCodes && (credential.isBlank() || !it.contains(credential)) }
        // Classify raw prose locally, but never display it: providers can echo prompts, files,
        // arguments or credentials in both messages and field violation descriptions.
        val rawMessage = error?.string("message").orEmpty()
        val overflow = status in setOf(400, 413, 422) &&
            OverflowClassifier.classify("http_$status", providerCode.orEmpty() + " " + rawMessage) is
            com.cordiact.core.context.ModelFailure.ContextOverflow
        val param = sequence {
            error?.string("param")?.let { yield(it) }
            error?.get("details")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { detail ->
                detail.takeIf { it.isJsonObject }?.asJsonObject?.get("fieldViolations")
                    ?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { violation ->
                        violation.takeIf { it.isJsonObject }?.asJsonObject?.string("field")?.let { yield(it) }
                    }
            }
        }.firstOrNull { value ->
            value.length <= 120 && publicErrorField.matches(value) &&
                (credential.isBlank() || !value.contains(credential))
        }
        val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.let { value ->
            value.toLongOrNull() ?: runCatching {
                val deadline = java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                java.time.Duration.between(java.time.Instant.now(), deadline.toInstant()).seconds
            }.getOrNull()
        }?.coerceAtLeast(0)
        val safeCode = if (overflow) "context_length_exceeded" else providerCode
        val message = buildString {
            append("${config.displayName} returned HTTP $status")
            safeCode?.let { append(" ($it)") }
            param?.let { append("; field: $it") }
        }
        return ModelEvent.Failed("http_$status", message, status == 429 || status >= 500, safeCode, retryAfter)
    }

    private fun readBoundedBody(reader: java.io.BufferedReader, maxChars: Int): String {
        val body = StringBuilder()
        val buffer = CharArray(4096)
        while (body.length <= maxChars) {
            val count = reader.read(buffer, 0, minOf(buffer.size, maxChars + 1 - body.length))
            if (count < 0) return body.toString()
            body.append(buffer, 0, count)
        }
        throw StreamLimitException()
    }

    private fun readBoundedLine(reader: java.io.BufferedReader, maxChars: Int): String? {
        val line = StringBuilder()
        while (true) {
            val next = reader.read()
            if (next < 0) return if (line.isEmpty()) null else line.toString()
            if (next == '\n'.code) return line.toString().removeSuffix(13.toChar().toString())
            if (line.length >= maxChars) throw StreamLimitException()
            line.append(next.toChar())
        }
    }

    private fun emit(onEvent: (ModelEvent) -> Unit, event: ModelEvent) {
        try { onEvent(event) } catch (_: Exception) { }
    }

    companion object {
        /** Bumped when the attachment policy (limits, interpretations) changes materially. */
        private const val ATTACHMENT_POLICY_REVISION = "p0-1"
        private const val DEFAULT_MAX_OUTPUT_TOKENS = 8192
        private const val MAX_SSE_EVENT_CHARS = 4 * 1024 * 1024
        private const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024
        private const val MAX_STREAM_TEXT_CHARS = 16 * 1024 * 1024
    }
}
