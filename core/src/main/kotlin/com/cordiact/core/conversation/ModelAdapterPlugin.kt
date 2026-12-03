package com.cordiact.core.conversation

import com.cordiact.core.plugin.ContextManagedPlugin
import com.cordiact.core.plugin.ContextPlugin
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginContext
import com.cordiact.core.plugin.PluginKernel
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget
import com.cordiact.core.plugin.ServiceKey
import java.util.UUID

const val MODEL_ADAPTER_PLUGIN_ID = "core.model-adapter"
const val CORE_CONVERSATION_PLUGIN_VERSION = "0.1.0"

fun modelAdapterPluginSpec() = PluginSpec(
    id = MODEL_ADAPTER_PLUGIN_ID,
    version = CORE_CONVERSATION_PLUGIN_VERSION,
    target = PluginTarget.ANDROID_NATIVE,
)

/** Trusted ContextPlugin API for publishing a concrete model implementation. */
fun interface ModelBackendContributions {
    fun register(context: PluginContext, backend: ModelBackend): AutoCloseable
}

val MODEL_BACKEND_CONTRIBUTIONS =
    ServiceKey("conversation.model-backends", ModelBackendContributions::class.java)

/** Lifecycle-managed, protected system plugin. Provider plugins register backends through the host. */
class ModelAdapterPlugin(kernel: PluginKernel? = null) : ManagedPlugin, ModelAdapterService {
    /** Optional local accounting observer. Must not throw or block model delivery. */
    @Volatile var usageObserver: ((ModelUsage) -> Unit)? = null
    override val spec = modelAdapterPluginSpec()
    private class OwnedBackend(
        val ownerPluginId: String, val providerId: String, val backend: ModelBackend, val active: () -> Boolean,
    )
    private val backends = linkedMapOf<String, OwnedBackend>()
    private val activeCalls = linkedMapOf<String, PendingCall>()
    private var enabled = false

    private val bridge = kernel?.let {
        ContextManagedPlugin(spec, it, object : ContextPlugin {
            override fun start(context: PluginContext) {
                context.provide(MODEL_BACKEND_CONTRIBUTIONS, ModelBackendContributions { owner, backend ->
                    check(context.isContributionActive()) { "Model backend registry is no longer active" }
                    require(owner.id.workspaceId == null) { "Native model backends are registered at application scope" }
                    owner.scope.requireOpen()
                    val binding = addBackend(owner.id.pluginId, backend, owner::isContributionActive)
                    try {
                        owner.effect { withdrawBackend(binding) }
                    } catch (failure: Exception) {
                        withdrawBackend(binding)
                        throw failure
                    }
                })
            }
        })
    }

    private class ScopedBackends(val owns: (String) -> Boolean, val resolve: (ModelGenerationRequest) -> ModelBackend?)
    @Volatile private var scopedBackends: ScopedBackends? = null

    fun setScopedBackendResolver(owns: (String) -> Boolean, resolver: (ModelGenerationRequest) -> ModelBackend?) {
        scopedBackends = ScopedBackends(owns, resolver)
    }

    /** Host-managed providers receive a handle for the exact backend they attached. */
    fun attachBackend(ownerPluginId: String, backend: ModelBackend): AutoCloseable {
        val binding = addBackend(ownerPluginId, backend, active = null)
        return AutoCloseable { withdrawBackend(binding) }
    }

    @Synchronized
    private fun addBackend(ownerPluginId: String, backend: ModelBackend, active: (() -> Boolean)?): OwnedBackend {
        check(enabled) { "Model Adapter plugin is not enabled" }
        require(ownerPluginId.isNotBlank()) { "Backend owner plugin id is required" }
        val providerId = backend.providerId
        require(providerId.matches(Regex("[a-z0-9][a-z0-9._-]{1,127}"))) { "Invalid provider id" }
        val descriptors = backend.models()
        require(descriptors.all { it.id.providerId == providerId && it.id.modelId.isNotBlank() }) {
            "Backend '$providerId' returned invalid model descriptors"
        }
        val previous = backends[providerId]
        if (previous != null) {
            check(active == null && previous.ownerPluginId == ownerPluginId && previous.backend === backend) {
                "A backend for provider '$providerId' is already attached"
            }
            return previous
        }
        return OwnedBackend(ownerPluginId, providerId, backend, active ?: { true }).also { backends[providerId] = it }
    }

    fun detachBackend(ownerPluginId: String, providerId: String) {
        val binding = synchronized(this) {
            backends[providerId]?.also {
                check(it.ownerPluginId == ownerPluginId) { "Plugin '$ownerPluginId' does not own provider '$providerId'" }
            }
        } ?: return
        withdrawBackend(binding)
    }

    private fun withdrawBackend(binding: OwnedBackend) {
        val calls = synchronized(this) {
            if (!backends.remove(binding.providerId, binding)) return
            activeCalls.values.filter { it.binding === binding }
        }
        calls.forEach(PendingCall::retire)
    }

    override fun onRegister() { bridge?.onRegister() }

    override fun onEnable() {
        synchronized(this) { enabled = true }
        try {
            // Recovery rebinds durable system records without calling onRegister again.
            onRegister()
            bridge?.onEnable()
        } catch (failure: Exception) {
            onDisable()
            throw failure
        }
    }

    override fun onDisable() {
        val calls = synchronized(this) {
            enabled = false
            backends.clear()
            activeCalls.values.toList()
        }
        try { bridge?.onDisable() } finally { calls.forEach(PendingCall::retire) }
    }

    override fun onUninstall() {
        try { onDisable() } finally { bridge?.onUninstall() }
    }

    override fun models(): List<ModelDescriptor> {
        val snapshot = synchronized(this) {
            check(enabled) { "Model Adapter plugin is not enabled" }
            backends.values.toList()
        }
        return snapshot.filter { current(it) }.flatMap { binding ->
            binding.backend.models().takeIf { current(binding) }.orEmpty()
        }.distinctBy { it.id }
    }

    override fun captureRoute(workspaceId: String, sessionId: String, model: ModelId): ModelRoutePin? = synchronized(this) {
        require(workspaceId.isNotBlank() && sessionId.isNotBlank()) { "Model route scope is required" }
        if (!enabled) return@synchronized null
        val scope = scopedBackends
        val scoped = scope?.owns?.invoke(model.providerId) == true
        val binding = if (scoped) null else backends[model.providerId]?.takeIf { current(it) }
        val backend = if (scoped) scope?.resolve?.invoke(ModelGenerationRequest(sessionId, model, emptyList(), workspaceId = workspaceId))
            else binding?.backend
        if (backend == null || backend.models().none { it.id == model }) return@synchronized null
        ModelRoutePin(workspaceId, sessionId, model, backend, scoped, binding ?: backend)
    }

    private fun current(binding: OwnedBackend?): Boolean = synchronized(this) {
        enabled && (binding == null || (backends[binding.providerId] === binding && binding.active()))
    }

    override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
        fun fail(code: String, message: String): ModelCall {
            onEvent(ModelEvent.Failed(code, message))
            return ModelCall {}
        }
        if (!current(null)) return fail("plugin_disabled", "Model Adapter is not enabled")
        val pin = request.routePin
        if (pin != null && (pin.workspaceId != request.workspaceId || pin.sessionId != request.sessionId || pin.model != request.model)) {
            return fail("route_changed", "The selected model route changed before dispatch")
        }
        val scope = scopedBackends
        val scoped = scope?.owns?.invoke(request.model.providerId) == true
        val binding = if (scoped) null else synchronized(this) { backends[request.model.providerId] }
        val selected = if (scoped) scope?.resolve?.invoke(request) else binding?.takeIf { current(it) }?.backend
        val selectedBinding = if (scoped) null else binding
        if (pin != null && (selected == null || selected !== pin.backend || scoped != pin.scoped ||
                (if (scoped) selected else selectedBinding) !== pin.routeToken)) {
            return fail("route_changed", "The selected model route changed before dispatch")
        }
        if (selected == null) {
            return fail("provider_unavailable", "No adapter is available for '${request.model.providerId}'")
        }
        if (selected.models().none { it.id == request.model }) {
            return fail("model_unavailable", "Model '${request.model.modelId}' is not available")
        }
        val pending = PendingCall(binding, request, onEvent)
        val admitted = synchronized(this) {
            if (!current(binding)) false else { activeCalls[pending.id] = pending; true }
        }
        if (!admitted) return fail("provider_unavailable", "Model provider is no longer available")
        try {
            // The pin is a host capability. Validate it here, then strip it before any provider
            // adapter sees the request so it cannot enter wire payloads, logs, or provider state.
            val backendRequest = request.routePin?.let { request.copy(routePin = null) } ?: request
            if (current(binding)) pending.attach(selected.generate(backendRequest, pending::deliver)) else pending.retire()
        } catch (failure: Exception) {
            pending.deliver(ModelEvent.Failed("provider_error", failure.message ?: "Model request failed", retryable = true))
        }
        return ModelCall(pending::cancel)
    }

    private inner class PendingCall(
        val binding: OwnedBackend?,
        private val request: ModelGenerationRequest,
        private val onEvent: (ModelEvent) -> Unit,
    ) {
        val id = UUID.randomUUID().toString()
        private val startedAt = System.currentTimeMillis()
        private val observer = usageObserver
        private var terminal = false
        private var cancelOnAttach = false
        private var delegate: ModelCall? = null

        fun attach(call: ModelCall) {
            val cancel = synchronized(this) {
                if (terminal) cancelOnAttach else { delegate = call; false }
            }
            if (cancel) runCatching { call.cancel() }
            if (!current(binding)) retire()
        }

        fun deliver(event: ModelEvent) {
            val cancel = synchronized(this) {
                if (terminal) return
                if (!current(binding)) {
                    finish(ModelUsage.Status.CANCELLED, revokedEvent())
                } else {
                    when (event) {
                        is ModelEvent.Completed -> finish(ModelUsage.Status.COMPLETED, event)
                        is ModelEvent.Failed -> finish(ModelUsage.Status.FAILED, event)
                        else -> onEvent(event)
                    }
                    null
                }
            }
            cancel?.let { runCatching { it.cancel() } }
        }

        fun retire() = stop(revokedEvent())
        fun cancel() = stop(null)

        private fun stop(event: ModelEvent?) {
            val call = synchronized(this) {
                if (terminal) return
                finish(ModelUsage.Status.CANCELLED, event)
            }
            call?.let { runCatching { it.cancel() } }
        }

        private fun finish(status: ModelUsage.Status, event: ModelEvent?): ModelCall? {
            terminal = true
            cancelOnAttach = status == ModelUsage.Status.CANCELLED
            synchronized(this@ModelAdapterPlugin) { activeCalls.remove(id) }
            val call = delegate
            delegate = null
            val completed = event as? ModelEvent.Completed
            if (observer != null) runCatching {
                observer(ModelUsage(id, request.workspaceId, request.sessionId, request.model, startedAt, status,
                    completed?.inputTokens?.takeIf { it >= 0 }, completed?.outputTokens?.takeIf { it >= 0 },
                    completed?.cacheReadTokens?.takeIf { it >= 0 }, completed?.cacheWriteTokens?.takeIf { it >= 0 },
                    completed?.cacheMissTokens?.takeIf { it >= 0 }))
            }
            event?.let { runCatching { onEvent(it) } }
            return call
        }

        private fun revokedEvent() = ModelEvent.Failed("provider_revoked", "Model provider was withdrawn")
    }
}
