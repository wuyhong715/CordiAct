package com.cordiact.core.tool

import com.cordiact.core.conversation.ToolHistoryFormat
import com.cordiact.core.conversation.ToolHistoryProvenance
import com.cordiact.core.conversation.ToolHistorySource
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.plugin.PluginTarget
import com.cordiact.core.workspace.WorkspaceManagerService
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

const val TOOL_MANAGER_PLUGIN_ID = "core.tool-manager"
const val TOOL_MANAGER_VERSION = "0.1.0"
const val TOOL_MANAGER_CAPABILITY = "core.tools.manage"

fun toolManagerPluginSpec() = PluginSpec(
    id = TOOL_MANAGER_PLUGIN_ID,
    version = TOOL_MANAGER_VERSION,
    target = PluginTarget.ANDROID_NATIVE,
    dependencies = setOf("core.workspace-manager"),
)

/** Protected system plugin. Every read and dispatch revalidates workspace and current plugin state. */
class ToolManagerPlugin(
    private val registry: ToolDefinitionRegistry,
    private val preferences: MutableToolPreferenceStore,
    private val workspaces: WorkspaceManagerService,
    private val pluginStates: ToolPluginStateLookup,
    private val capabilities: ToolCapabilityGate = ToolCapabilityGate { _, required -> required.isEmpty() },
    private val executionPolicy: ToolExecutionAuthorizationPolicy = ToolExecutionAuthorizationPolicy(null),
    private val accessPolicy: com.cordiact.core.security.EnvelopeToolAccessPolicy? = null,
    private val autoReview: ((com.cordiact.core.security.SecurityContext, String, com.cordiact.core.security.ToolEffectClass, ToolArguments, () -> ToolResult) -> ToolResult)? = null,
    /** Optional workspace veto. The returned guard checks the policy used by this attempt. */
    private val toolPreflight: ((String, ToolDescriptor, ToolArguments) -> (() -> Unit))? = null,
    /** Authoritative host lookup. Without it no session-scoped contribution is visible. */
    private val sessionWorkspace: (String) -> String? = { null },
    /** Workspace-configurable direct/deferred policy. The default keeps every tool direct. */
    private val catalogPolicy: (String) -> ToolCatalogPolicy = { ToolCatalogPolicy() },
    private val sessionToolAdmission: (String, String?, ToolDefinition) -> Boolean = { _, _, _ -> true },
) : ManagedPlugin, ToolManagerService {
    override val spec: PluginSpec = toolManagerPluginSpec()
    @Volatile private var enabled = false
    @Volatile private var generation = 0L
    private val dispatchLock = Any()
    @Volatile private var workspaceVisibility: (String, ToolDescriptor) -> Boolean = { _, _ -> true }
    fun setWorkspaceVisibilityPolicy(policy: (String, ToolDescriptor) -> Boolean) {
        synchronized(dispatchLock) {
            workspaceVisibility = policy
            generation++
        }
    }

    /**
     * Preserves the old global serialization for tools that did not opt into
     * concurrent execution. Network tools declare `concurrencySafe` and bypass
     * it, so a slow search never blocks a file tool.
     */
    private val serializedExecution = Any()
    private val timeoutExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "cordiact-tool-timeout").apply { isDaemon = true }
    }

    override fun onEnable() {
        synchronized(dispatchLock) {
            enabled = true
            generation++
        }
    }

    override fun onDisable() {
        synchronized(dispatchLock) {
            enabled = false
            generation++
        }
    }

    override fun list(workspaceId: String): List<ToolAvailability> {
        validateWorkspace(workspaceId)
        checkManagerEnabled()
        return registry.all().map { definition -> availability(workspaceId, definition) }
    }

    override fun setEnabled(workspaceId: String, toolId: String, enabled: Boolean) {
        validateWorkspace(workspaceId)
        checkManagerEnabled()
        val definition = registry.get(toolId) ?: throw failure(
            ToolManagerException.Code.TOOL_NOT_REGISTERED,
            "Tool is not registered",
        )
        preferences.setEnabled(
            workspaceId,
            toolId,
            enabled.takeUnless { it == definition.descriptor.defaultEnabled },
        )
        synchronized(dispatchLock) { generation++ }
    }

    override fun resolveEnabled(
        workspaceId: String,
        activation: ToolActivationContext?,
    ): List<ToolDescriptor> = if (activation == null) {
        // Keep legacy Settings and inventory global; scoped preferences are not stored by tool id.
        list(workspaceId).filter(ToolAvailability::dispatchable).map(ToolAvailability::descriptor)
    } else {
        require(activation.workspaceId == workspaceId) { "Tool activation belongs to another workspace" }
        resolveForTurn(activation).map(ToolDefinition::descriptor)
    }

    override fun resolveForTurn(activation: ToolActivationContext): List<ToolDefinition> {
        val workspace = activation.workspaceId
        validateWorkspace(workspace)
        checkManagerEnabled()
        val session = activation.sessionId?.takeIf { sessionWorkspace(it) == workspace }
        val candidates = if (session == null) registry.all() else registry.allIn(workspace, session)
        return candidates.filter { definition ->
            availability(workspace, definition).dispatchable &&
                registry.isVisible(definition, activation) && sessionToolAdmission(workspace, session, definition)
        }
    }

    override fun resolveCatalog(activation: ToolActivationContext): ToolCatalogSnapshot {
        val policy = catalogPolicy(activation.workspaceId)
        val (direct, deferred) = resolveForTurn(activation).partition {
            policy.loadingFor(it.descriptor) == ToolLoadingMode.DIRECT
        }
        return ToolCatalogSnapshot(direct, deferred)
    }

    override fun searchCatalog(
        activation: ToolActivationContext,
        query: String,
        eligible: (ToolDefinition) -> Boolean,
    ): List<ToolDefinition> {
        val policy = catalogPolicy(activation.workspaceId)
        return rankToolSearch(
            resolveForTurn(activation).asSequence().filter {
                eligible(it) && policy.loadingFor(it.descriptor) == ToolLoadingMode.DEFERRED
            },
            query,
            policy.searchResultLimit,
        )
    }

    override fun invoke(context: ToolInvocationContext, toolId: String, arguments: ToolArguments): ToolResult =
        invokeFrozen(context, toolId, ToolArguments(arguments.values.mapValues { freezeValue(it.value) }))

    private fun freezeValue(value: ToolValue): ToolValue = when (value) {
        is ToolValue.ObjectValue -> ToolValue.ObjectValue(value.values.mapValues { freezeValue(it.value) })
        is ToolValue.ArrayValue -> ToolValue.ArrayValue(value.values.map(::freezeValue))
        else -> value
    }

    private fun invokeFrozen(context: ToolInvocationContext, toolId: String, arguments: ToolArguments): ToolResult {
        validateWorkspace(context.workspaceId)
        // Every granted scope must still be a live Workspace. A grant captured when the turn
        // started must not survive the Workspace being archived mid-turn.
        for (scope in context.grantedScopes) {
            validateWorkspace(scope.workspaceId)
        }
        checkManagerEnabled()
        val generationAtStart = synchronized(dispatchLock) {
            checkManagerLocallyEnabled()
            generation
        }
        val definition = currentDefinition(context, toolId) ?: throw failure(
            ToolManagerException.Code.TOOL_NOT_REGISTERED, "Tool is not registered for this turn",
        )
        val descriptor = definition.descriptor
        if (!isOwnerEnabled(definition)) {
            throw failure(ToolManagerException.Code.OWNER_PLUGIN_UNAVAILABLE, "Tool owner plugin is unavailable")
        }
        if (!capabilities.grantsTool(context.workspaceId, descriptor)) {
            throw failure(ToolManagerException.Code.CAPABILITY_DENIED, "Required capability is not granted")
        }
        if (!isEnabled(context.workspaceId, definition)) {
            throw failure(ToolManagerException.Code.TOOL_DISABLED, "Tool is disabled for this workspace")
        }
        validateArguments(descriptor.inputSchema, arguments)

        // Envelope check for non-credential tools. Credential tools still run their own
        // SensitiveOperationGate inside the executor; this check prevents a read-only or
        // workspace-only profile from reaching device/command effects through another tool.
        val securityContext = context.securityContext
        if (accessPolicy != null && securityContext == null) {
            throw failure(ToolManagerException.Code.APPROVAL_DENIED, "SECURITY_CONTEXT_REQUIRED")
        }
        val hostEffect = definition.registration?.hostEffect
        var reviewEffect: com.cordiact.core.security.ToolEffectClass? = null
        if (accessPolicy != null && securityContext != null) {
            when (val access = accessPolicy.evaluate(
                securityContext, descriptor.id, descriptor.ownerPluginId, hostEffect,
            )) {
                is com.cordiact.core.security.ToolAccessDecision.Deny -> throw failure(
                    ToolManagerException.Code.APPROVAL_DENIED,
                    access.reasonCode,
                )
                com.cordiact.core.security.ToolAccessDecision.Allow -> Unit
                is com.cordiact.core.security.ToolAccessDecision.RequireReview -> reviewEffect = access.effect
            }
        }

        fun recheck() {
            checkManagerEnabled()
            validateWorkspace(context.workspaceId)
            if (!isOwnerEnabled(definition)) {
                throw failure(ToolManagerException.Code.OWNER_PLUGIN_UNAVAILABLE, "Tool owner plugin is unavailable")
            }
            if (!capabilities.grantsTool(context.workspaceId, descriptor)) {
                throw failure(ToolManagerException.Code.CAPABILITY_DENIED, "Required capability is not granted")
            }
            if (!isEnabled(context.workspaceId, definition)) {
                throw failure(ToolManagerException.Code.TOOL_DISABLED, "Tool is disabled for this workspace")
            }
            synchronized(dispatchLock) {
                checkManagerLocallyEnabled()
                if (generation != generationAtStart) {
                    throw failure(ToolManagerException.Code.TOOL_DISABLED, "Tool authorization changed")
                }
            }
            if (!sessionToolAdmission(context.workspaceId, context.sessionId, definition)) {
                throw failure(ToolManagerException.Code.APPROVAL_DENIED, "此会话处于只读计划模式")
            }
            val current = currentDefinition(context, toolId)
            if (current == null || current.registration !== definition.registration ||
                current.descriptor != descriptor || current.executor !== definition.executor) {
                throw failure(ToolManagerException.Code.APPROVAL_DENIED, "Tool registration changed")
            }
        }

        // No stale registration should even open an approval card. All execution backends share
        // this check, then recheck inside the serial queue or timeout worker at admission.
        recheck()
        val policyGuard = toolPreflight?.invoke(context.workspaceId, descriptor, arguments)
        recheck()
        policyGuard?.invoke()
        when (val authorization = executionPolicy.authorize(
            descriptor, arguments, com.cordiact.core.action.ApprovalOwner(context.workspaceId, context.sessionId),
        )) {
            is ToolExecutionAuthorization.Denied -> throw failure(
                ToolManagerException.Code.APPROVAL_DENIED, authorization.reason,
            )
            is ToolExecutionAuthorization.Allowed, is ToolExecutionAuthorization.Approved -> Unit
        }
        recheck()
        // An admitted action may have side effects; withdrawal invalidates its publication, not history.
        val invokeExecutor = {
            recheck()
            policyGuard?.invoke()
            // The executor receives its authorization context, never the loop's event channel
            // or receipt identity. A nested call is not the tool shown on this trace row.
            definition.executor.invoke(context.copy(onEvent = null, historyInvocation = null,
                appliedPatchReviewInput = context.appliedPatchReviewInput.takeIf {
                    hostEffect == com.cordiact.core.security.ToolEffectClass.APPROVED_WORKSPACE_WRITE
                },
                recheckApprovedWrite = if (hostEffect == com.cordiact.core.security.ToolEffectClass.APPROVED_WORKSPACE_WRITE) {
                    { recheck(); policyGuard?.invoke() }
                } else null,
            ), arguments)
        }
        val executedResult = java.util.concurrent.atomic.AtomicReference<ToolResult?>()
        val execute = {
            (if (descriptor.concurrencySafe) executeWithTimeout(descriptor.timeoutMs, invokeExecutor)
            else synchronized(serializedExecution) { executeWithTimeout(descriptor.timeoutMs, invokeExecutor) })
                .also(executedResult::set)
        }
        val result = if (reviewEffect != null) {
            val reviewer = autoReview ?: throw failure(ToolManagerException.Code.APPROVAL_DENIED, "AUTO_REVIEW_UNAVAILABLE")
            reviewer(requireNotNull(securityContext), descriptor.id, reviewEffect, arguments, execute)
        } else execute()
        try {
            recheck()
        } catch (refused: Exception) {
            result.sensitivePayload?.close()
            throw refused
        }
        val registration = definition.registration
        val invocation = context.historyInvocation
        val receipt = if (invocation != null && registration != null &&
            registration === context.toolRegistrations[toolId] && result === executedResult.get() &&
            result.sensitivePayload == null && !registration.hasSensitiveArguments &&
            (result.values["ok"] as? ToolValue.BooleanValue)?.value != false && "error" !in result.values
        ) {
            ToolHistoryReceipt(invocation, registration, ToolHistoryProvenance(
                ownerPluginId = descriptor.ownerPluginId,
                toolId = descriptor.id,
                source = ToolHistorySource.HOST_REGISTRATION,
                format = ToolHistoryFormat.BOUNDED_SUMMARY_V1,
                packageSha256 = registration.packageSha256,
            ))
        } else null
        return if (receipt == null && result.historyReceipt == null) result else result.copy(historyReceipt = receipt)
    }

    private fun currentDefinition(context: ToolInvocationContext, toolId: String): ToolDefinition? {
        val binding = context.toolRegistrations[toolId]
        if (context.delegatedToolAdmission?.let { binding == null || !it(toolId) } == true) return null
        if (binding == null || binding.scope.global) {
            // Legacy host calls can resolve only global definitions. A bound turn cannot silently
            // switch to a replacement, even when the public schema is unchanged.
            return registry.get(toolId)?.takeIf { binding == null || binding === it.registration }
        }
        // @ read grants and caller-provided tool arguments never imply publication scope.
        val workspace = context.workspaceId
        val session = context.sessionId ?: return null
        if (!binding.scope.includes(workspace, session) || sessionWorkspace(session) != workspace) return null
        val security = context.securityContext
        if (security != null && (security.workspaceId != workspace || security.sessionId != session)) return null
        return registry.getIn(toolId, workspace, session)?.takeIf { binding === it.registration }
    }

    private fun executeWithTimeout(timeoutMs: Long?, block: () -> ToolResult): ToolResult {
        if (timeoutMs == null) return block()
        val task = FutureTask(block)
        timeoutExecutor.execute(task)
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            task.cancel(true)
            throw failure(ToolManagerException.Code.TOOL_TIMEOUT, "Tool execution timed out")
        } catch (failure: ExecutionException) {
            when (val cause = failure.cause) {
                is RuntimeException -> throw cause
                else -> throw ToolManagerException(
                    ToolManagerException.Code.INVALID_ARGUMENT,
                    cause?.message ?: "Tool execution failed",
                )
            }
        }
    }

    private fun validateArguments(schema: ToolInputSchema, arguments: ToolArguments) {
        val declared = schema.parameters.associateBy(ToolParameter::name)
        if (!schema.allowAdditional && arguments.values.keys.any { it !in declared }) {
            throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool arguments contain unknown fields")
        }
        schema.parameters.forEach { parameter ->
            val value = arguments.values[parameter.name]
            if (value == null && parameter.required) {
                throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Required tool argument is missing")
            }
            if (value == null) return@forEach
            if (!matchesType(parameter, value)) {
                throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool argument has the wrong type")
            }
            validateConstraints(parameter, value)
        }
    }

    private fun validateConstraints(parameter: ToolParameter, value: ToolValue) {
        when (value) {
            is ToolValue.StringValue -> {
                if (parameter.enumValues.isNotEmpty() && value.value !in parameter.enumValues) {
                    throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool argument is not an allowed value")
                }
                if (parameter.maxLength != null && value.value.length > parameter.maxLength) {
                    throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool argument is too long")
                }
            }
            is ToolValue.NumberValue -> {
                if (parameter.minimum != null && value.value < parameter.minimum) {
                    throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool argument is below the minimum")
                }
                if (parameter.maximum != null && value.value > parameter.maximum) {
                    throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool argument is above the maximum")
                }
            }
            is ToolValue.ArrayValue -> {
                if (parameter.minItems != null && value.values.size < parameter.minItems) {
                    throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool argument has too few items")
                }
                if (parameter.maxItems != null && value.values.size > parameter.maxItems) {
                    throw failure(ToolManagerException.Code.INVALID_ARGUMENT, "Tool argument has too many items")
                }
            }
            else -> Unit
        }
    }

    private fun matchesType(parameter: ToolParameter, value: ToolValue): Boolean = when (parameter.type) {
        ToolValueType.STRING -> value is ToolValue.StringValue
        ToolValueType.NUMBER -> value is ToolValue.NumberValue && value.value.isFinite()
        ToolValueType.INTEGER -> value is ToolValue.NumberValue &&
            value.value.isFinite() && value.value == Math.floor(value.value)
        ToolValueType.BOOLEAN -> value is ToolValue.BooleanValue
        ToolValueType.ARRAY -> value is ToolValue.ArrayValue &&
            parameter.itemType != null && value.values.all { matchesType(parameter.itemType, it) }
        ToolValueType.OBJECT -> value is ToolValue.ObjectValue
    }

    private fun matchesType(type: ToolValueType, value: ToolValue): Boolean = matchesType(
        ToolParameter(name = "item", type = type),
        value,
    )

    private fun isOwnerEnabled(definition: ToolDefinition): Boolean {
        val owner = definition.descriptor.ownerPluginId
        val scope = definition.registration?.scope
        val workspace = scope?.workspaceId
        val state = if (workspace == null) pluginStates.state(owner) else pluginStates.scopedState(owner, workspace, scope.sessionId)
        return state == PluginState.ENABLED
    }

    private fun availability(workspaceId: String, definition: ToolDefinition): ToolAvailability {
        val descriptor = definition.descriptor
        return ToolAvailability(
            descriptor = descriptor,
            enabledForWorkspace = isEnabled(workspaceId, definition),
            ownerEnabled = isOwnerEnabled(definition),
            capabilitiesGranted = capabilities.grantsTool(workspaceId, descriptor),
        )
    }

    private fun isEnabled(workspaceId: String, definition: ToolDefinition): Boolean {
        val descriptor = definition.descriptor
        if (!workspaceVisibility(workspaceId, descriptor)) return false
        // A stale global preference must not grant a future scoped registration the same id.
        if (definition.registration?.scope?.global == false) return descriptor.defaultEnabled
        return preferences.isEnabled(workspaceId, descriptor.id) ?: descriptor.defaultEnabled
    }

    private fun validateWorkspace(workspaceId: String) {
        try {
            val workspace = workspaces.get(workspaceId)
                ?: throw failure(ToolManagerException.Code.WORKSPACE_NOT_FOUND, "Workspace is unavailable")
            if (workspace.archivedAtMillis != null) {
                throw failure(ToolManagerException.Code.WORKSPACE_ARCHIVED, "Workspace is archived")
            }
            workspaces.resolveSessionWorkspace(workspaceId)
        } catch (failure: ToolManagerException) {
            throw failure
        } catch (failure: Exception) {
            throw ToolManagerException(ToolManagerException.Code.WORKSPACE_NOT_FOUND, "Workspace is unavailable")
        }
    }

    private fun checkManagerEnabled() {
        if (!enabled || pluginStates.state(spec.id) != PluginState.ENABLED) {
            throw failure(ToolManagerException.Code.TOOL_MANAGER_DISABLED, "Tool Manager is unavailable")
        }
    }

    private fun checkManagerLocallyEnabled() {
        if (!enabled) throw failure(ToolManagerException.Code.TOOL_MANAGER_DISABLED, "Tool Manager is unavailable")
    }

    private fun failure(code: ToolManagerException.Code, message: String) = ToolManagerException(code, message)
}
