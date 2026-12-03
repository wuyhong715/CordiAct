package com.cordiact.model.providers

import com.cordiact.core.attachment.AttachmentInputCapability
import com.cordiact.core.conversation.GenerationParameters
import com.cordiact.core.conversation.ReasoningEffort
import com.cordiact.core.conversation.ResponseSpeed
import java.net.URI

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
