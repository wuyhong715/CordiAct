package com.cordiact.model.providers

import com.cordiact.core.attachment.AttachmentAuditSink
import com.cordiact.core.attachment.AttachmentException
import com.cordiact.core.attachment.AttachmentInputCapability
import com.cordiact.core.attachment.AttachmentLimits
import com.cordiact.core.attachment.AttachmentReader
import com.cordiact.core.attachment.NoopAttachmentAuditSink
import com.cordiact.core.attachment.TransmissionPlan
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelBackend
import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelDescriptor
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.PromptCacheMode
import com.cordiact.core.conversation.ReasoningEffort
import com.cordiact.core.conversation.ResponseSpeed
import com.google.gson.JsonObject
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Cancellable streaming adapter for the supported text-only model protocols. */
class ConfigurableModelBackend(
    private val config: ModelProviderConfig,
    private val credentials: ApiKeyProvider,
    private val executor: ExecutorService = Executors.newCachedThreadPool(),
    /**
     * Attachment storage. When null, a message carrying attachment parts is refused instead of
     * being sent without its media.
     */
    attachmentReader: AttachmentReader? = null,
    attachmentLimits: AttachmentLimits = AttachmentLimits(),
    attachmentPolicy: com.cordiact.core.attachment.AttachmentPolicyProvider? = null,
    /**
     * Audit trail for attachment decisions. An allowed send is recorded before the body is built;
     * a refused plan is recorded as DENIED; an unavailable audit log aborts the send.
     */
    attachmentAudit: AttachmentAuditSink = NoopAttachmentAuditSink,
    promptCacheResources: PromptCacheResourceStore? = null,
) : ModelBackend, AutoCloseable {

    private val endpointHost = URI(config.endpoint.replace("{model}", "model")).host.lowercase()
    private val isDeepSeek = endpointHost == "api.deepseek.com" ||
        (config.allowInsecureLoopbackForTests && config.providerId.startsWith("deepseek"))
    private val attachments = ProviderAttachmentTransmission(
        config, attachmentReader, attachmentLimits, attachmentPolicy, attachmentAudit,
    )
    private val requestEncoder = ProviderRequestBody(config, attachments, endpointHost, isDeepSeek)
    private val responseReader = ProviderResponseReader(config, isDeepSeek)
    private val geminiCache = GeminiPromptCache(config, promptCacheResources, endpointHost)

    private val activeCalls = ConcurrentHashMap.newKeySet<RunningProviderCall>()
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
        val running = RunningProviderCall()
        fun emitEvent(event: ModelEvent) = running.emit(onEvent, event)
        try {
            requestEncoder.validateProviderOptions(request)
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
                            !cache.prefixDigest.isNullOrBlank() && geminiCache.supported) {
                            geminiCache.ensure(request, key, cache, running)
                        } else null
                        return request.copy(promptCache = cache?.copy(cachedContentName = name))
                    }
                    fun send(wireRequest: ModelGenerationRequest): HttpURLConnection? {
                        if (running.cancelled.get()) return null
                        val body = requestBody(wireRequest, attachmentPlans).toString().toByteArray(StandardCharsets.UTF_8)
                        val connection = URI(config.requestUrl(request.model.modelId)).toURL().openConnection() as HttpURLConnection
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
                        geminiCache.invalidate(request, key)
                        wireRequest = requestWithCache()
                        connection = send(wireRequest) ?: return@submit
                        status = connection.responseCode
                    }
                    if (status !in 200..299) {
                        val failure = readHttpFailure(connection, status, key, config.displayName)
                        if (!running.cancelled.get()) {
                            emitEvent(failure)
                            terminal = true
                        }
                        return@submit
                    }
                    terminal = responseReader.read(connection, wireRequest, running.cancelled::get, ::emitEvent)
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

    internal fun preflightAttachments(request: ModelGenerationRequest): Map<ModelMessage, TransmissionPlan> =
        attachments.preflightAttachments(request)

    internal fun requestBody(
        request: ModelGenerationRequest,
        attachmentPlans: Map<ModelMessage, TransmissionPlan> = emptyMap(),
    ): JsonObject = requestEncoder.encode(request, attachmentPlans)
}

internal class RunningProviderCall {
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
