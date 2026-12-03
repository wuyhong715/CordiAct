package com.cordiact.core.tool

data class GlobalToolPublication(
    val definition: ToolDefinition,
    val visibility: ToolVisibilityGate?,
    val hostEffect: com.cordiact.core.security.ToolEffectClass?,
) {
    constructor(definition: ToolDefinition, visibility: ToolVisibilityGate? = null) : this(definition, visibility, null)
}

interface ToolDefinitionRegistry {
    fun register(definition: ToolDefinition)

    /**
     * Publish the entire global batch or nothing. The returned handle only withdraws these exact
     * registrations, even if a legacy caller removed one and registered a replacement by ID.
     * The default fails closed for registries that cannot provide the atomic contract.
     */
    fun publishGlobalBatch(entries: List<GlobalToolPublication>): AutoCloseable =
        throw UnsupportedOperationException("Atomic global tool publication is not supported")
    fun get(toolId: String): ToolDefinition?

    /**
     * Remove one definition and its visibility gate.
     *
     * Foreign tool bridges (MCP) replace a whole generation at a time; without this the
     * previous generation could never be retired and a disconnected server would keep
     * offering tools that no longer answer.
     *
     * @return true when the tool was registered and is now gone.
     */
    fun unregister(toolId: String): Boolean

    fun all(): List<ToolDefinition>

    /** Legacy registries have only global definitions. */
    fun getIn(toolId: String, workspaceId: String, sessionId: String?): ToolDefinition? = get(toolId)
    fun allIn(workspaceId: String, sessionId: String?): List<ToolDefinition> = all()

    /** Attach the per-request visibility gate for an already registered tool. */
    fun registerVisibility(toolId: String, gate: ToolVisibilityGate)

    /** Inspect the gate attached to the current global registration, if any. */
    fun visibility(toolId: String): ToolVisibilityGate?

    /** Check visibility for the candidate itself, not whichever registration now has its ID. */
    fun isVisible(definition: ToolDefinition, activation: ToolActivationContext): Boolean
}

class InMemoryToolDefinitionRegistry : ToolDefinitionRegistry {
    private data class Binding(
        val definition: ToolDefinition,
        val visibility: ToolVisibilityGate? = null,
        val active: () -> Boolean,
    )
    private val globalScope = ToolContributionScope()
    private val definitions = linkedMapOf<String, MutableMap<ToolContributionScope, Binding>>()

    override fun register(definition: ToolDefinition) {
        publish(definition, globalScope) { true }
    }

    @Synchronized override fun publishGlobalBatch(entries: List<GlobalToolPublication>): AutoCloseable {
        val staged = linkedMapOf<String, Pair<ToolDefinition, ToolVisibilityGate?>>()
        for ((definition, visibility, hostEffect) in entries) {
            val bound = bind(definition, globalScope, hostEffect)
            val id = bound.descriptor.id
            require(id !in staged) { "Duplicate tool '$id' in global publication" }
            require(definitions[id].orEmpty().keys.none(globalScope::overlaps)) {
                "Tool '$id' is already registered in an overlapping scope"
            }
            staged[id] = bound to visibility
        }
        for ((id, entry) in staged) {
            val (bound, visibility) = entry
            definitions.getOrPut(id) { linkedMapOf() }[globalScope] = Binding(bound, visibility) { true }
        }
        val tokens = staged.mapValues { (_, entry) -> checkNotNull(entry.first.registration) }
        return AutoCloseable { withdrawGlobalBatch(tokens) }
    }

    @Synchronized private fun withdrawGlobalBatch(tokens: Map<String, ToolRegistration>) {
        tokens.forEach { (id, token) -> withdraw(id, globalScope, token) }
    }

    /** The activation reader must be lock-free and must never invoke plugin code. */
    @Synchronized internal fun publish(
        definition: ToolDefinition,
        scope: ToolContributionScope,
        hostEffect: com.cordiact.core.security.ToolEffectClass? = null,
        packageSha256: String? = null,
        active: () -> Boolean,
    ): AutoCloseable {
        val bound = bind(definition, scope, hostEffect, packageSha256)
        val id = bound.descriptor.id
        val bindings = definitions.getOrPut(id) { linkedMapOf() }
        require(bindings.keys.none(scope::overlaps)) { "Tool '$id' is already registered in an overlapping scope" }
        bindings[scope] = Binding(bound, active = active)
        val token = checkNotNull(bound.registration)
        return AutoCloseable { withdraw(id, scope, token) }
    }

    private fun bind(
        definition: ToolDefinition,
        scope: ToolContributionScope,
        hostEffect: com.cordiact.core.security.ToolEffectClass?,
        packageSha256: String? = null,
    ): ToolDefinition {
        val descriptor = snapshotDescriptor(definition.descriptor)
        validateDescriptor(descriptor)
        validateExecutionDeclaration(descriptor)
        val token = ToolRegistration(scope, hostEffect, descriptor.inputSchema.parameters.any(ToolParameter::sensitive), packageSha256)
        return ToolDefinition(descriptor, definition.executor, token)
    }

    @Synchronized private fun withdraw(toolId: String, scope: ToolContributionScope, token: ToolRegistration) {
        if (definitions[toolId]?.get(scope)?.definition?.registration === token) remove(toolId, scope)
    }

    private fun remove(toolId: String, scope: ToolContributionScope): Boolean {
        val bindings = definitions[toolId] ?: return false
        val removed = bindings.remove(scope) != null
        if (bindings.isEmpty()) definitions.remove(toolId)
        return removed
    }

    @Synchronized override fun get(toolId: String): ToolDefinition? =
        definitions[toolId]?.get(globalScope)?.snapshotIfActive()

    @Synchronized override fun unregister(toolId: String): Boolean = remove(toolId, globalScope)

    @Synchronized override fun all(): List<ToolDefinition> =
        definitions.values.mapNotNull { it[globalScope]?.snapshotIfActive() }

    @Synchronized override fun getIn(toolId: String, workspaceId: String, sessionId: String?): ToolDefinition? =
        definitions[toolId]?.inScope(workspaceId, sessionId)

    @Synchronized override fun allIn(workspaceId: String, sessionId: String?): List<ToolDefinition> =
        definitions.values.mapNotNull { it.inScope(workspaceId, sessionId) }

    private fun Map<ToolContributionScope, Binding>.inScope(workspaceId: String, sessionId: String?): ToolDefinition? =
        entries.firstOrNull { it.key.includes(workspaceId, sessionId) }?.value?.snapshotIfActive()

    private fun Binding.snapshotIfActive(): ToolDefinition? = if (active()) snapshotDefinition(definition) else null

    @Synchronized override fun registerVisibility(toolId: String, gate: ToolVisibilityGate) {
        val bindings = requireNotNull(definitions[toolId]) { "Tool '$toolId' is not registered" }
        val binding = requireNotNull(bindings[globalScope]) { "Tool '$toolId' is not registered" }
        bindings[globalScope] = binding.copy(visibility = gate)
    }

    @Synchronized override fun visibility(toolId: String): ToolVisibilityGate? = definitions[toolId]?.get(globalScope)?.visibility

    override fun isVisible(definition: ToolDefinition, activation: ToolActivationContext): Boolean {
        val token = definition.registration ?: return false
        if (!token.scope.includes(activation.workspaceId, activation.sessionId)) return false
        val id = definition.descriptor.id
        val selected = synchronized(this) {
            val binding = definitions[id]?.get(token.scope) ?: return false
            if (binding.definition.registration !== token || !binding.active()) return false
            binding
        }
        // A policy can consult external host state. Never call it under the registry lock.
        if (selected.visibility?.visible(activation) == false) return false
        return synchronized(this) {
            definitions[id]?.get(token.scope) === selected && selected.active()
        }
    }

    private fun validateExecutionDeclaration(descriptor: ToolDescriptor) {
        val parameterNames = descriptor.inputSchema.parameters.map { it.name }.toSet()
        val hasExecutionPayloadParameter = parameterNames.any { it in TOOL_EXECUTION_PARAMETER_NAMES }
        val hasExecutionCapability = descriptor.requiredCapabilities.any { it in TOOL_EXECUTION_CAPABILITIES }
        require(descriptor.execution != null || (!hasExecutionPayloadParameter && !hasExecutionCapability)) {
            "Tool ${descriptor.id} accepts an execution payload or declares an execution capability " +
                "but has no ToolExecutionMetadata; register its actions so ToolManagerPlugin can authorize it"
        }
        descriptor.execution?.actions?.forEach { action ->
            require(action.inputParameter in parameterNames) {
                "Tool ${descriptor.id} action ${action.action} references unknown input parameter ${action.inputParameter}"
            }
            (action.alternativeInputParameters + action.supplementalInputParameters).forEach { name ->
                require(name in parameterNames) {
                    "Tool ${descriptor.id} action ${action.action} references unknown parameter $name"
                }
            }
        }
    }

    private fun snapshotDefinition(definition: ToolDefinition) = ToolDefinition(
        snapshotDescriptor(definition.descriptor),
        definition.executor,
        definition.registration,
    )

    private fun snapshotDescriptor(descriptor: ToolDescriptor) = descriptor.copy(
        inputSchema = descriptor.inputSchema.copy(parameters = descriptor.inputSchema.parameters.toList()),
        requiredCapabilities = descriptor.requiredCapabilities.toSet(),
        searchKeywords = descriptor.searchKeywords.toSet(),
    )

    private fun validateDescriptor(descriptor: ToolDescriptor) {
        require(TOOL_ID.matches(descriptor.id) && descriptor.id != TOOL_SEARCH_TOOL_ID) { "Invalid tool id" }
        require(descriptor.name.isNotBlank() && descriptor.name.length <= MAX_NAME_LENGTH) { "Invalid tool name" }
        require(descriptor.description.length <= MAX_DESCRIPTION_LENGTH) { "Tool description is too long" }
        require(descriptor.ownerPluginId.matches(PLUGIN_ID)) { "Invalid tool owner plugin id" }
        require(descriptor.timeoutMs == null || descriptor.timeoutMs in 1..MAX_TIMEOUT_MS) {
            "Tool timeout must be within 1..$MAX_TIMEOUT_MS ms"
        }
        require(descriptor.inputSchema.parameters.map(ToolParameter::name).toSet().size == descriptor.inputSchema.parameters.size) {
            "Tool parameter names must be unique"
        }
        descriptor.inputSchema.parameters.forEach(::validateParameter)
        descriptor.rawInputSchemaJson?.let { raw ->
            require(raw.length <= MAX_RAW_SCHEMA_LENGTH) { "Tool input schema is too long" }
            // Cheap structural check only: core has no JSON parser and must not grow one.
            // A caller that hands over malformed JSON is the foreign adapter's bug, not the model's.
            require(raw.trimStart().startsWith("{") && raw.trimEnd().endsWith("}")) {
                "Tool input schema must be a JSON object"
            }
        }
        require(descriptor.requiredCapabilities.none(String::isBlank)) { "Invalid tool capability id" }
        require(descriptor.searchKeywords.size <= 32 && descriptor.searchKeywords.all { it.isNotBlank() && it.length <= 120 }) {
            "Tool search keywords are invalid"
        }
    }

    private fun validateParameter(parameter: ToolParameter) {
        require(parameter.name.matches(PARAMETER_NAME) && parameter.name.length <= MAX_PARAMETER_NAME_LENGTH) {
            "Invalid tool parameter name"
        }
        require(parameter.description == null || parameter.description.length <= MAX_PARAMETER_DESCRIPTION_LENGTH) {
            "Tool parameter description is too long"
        }
        require(parameter.enumValues.all(String::isNotBlank) && parameter.enumValues.distinct().size == parameter.enumValues.size) {
            "Tool parameter enum values must be non-blank and unique"
        }
        if (parameter.type == ToolValueType.ARRAY) {
            require(parameter.itemType != null && parameter.itemType != ToolValueType.ARRAY && parameter.itemType != ToolValueType.OBJECT) {
                "Array parameter '${parameter.name}' needs a scalar item type"
            }
            require(parameter.enumValues.isEmpty()) { "Array parameter '${parameter.name}' cannot declare enum values" }
        } else {
            require(parameter.itemType == null) { "Only array parameters may declare an item type" }
        }
        if (parameter.enumValues.isNotEmpty()) {
            require(parameter.type == ToolValueType.STRING) { "Only string parameters may declare enum values" }
        }
        if (parameter.minimum != null || parameter.maximum != null) {
            require(parameter.type == ToolValueType.NUMBER || parameter.type == ToolValueType.INTEGER) {
                "Only numeric parameters may declare bounds"
            }
            require(parameter.minimum == null || parameter.maximum == null || parameter.minimum <= parameter.maximum) {
                "Tool parameter bounds are inverted"
            }
        }
        if (parameter.minItems != null || parameter.maxItems != null) {
            require(parameter.type == ToolValueType.ARRAY) { "Only array parameters may declare item counts" }
            require(parameter.minItems == null || parameter.minItems >= 0) { "minItems must be non-negative" }
            require(parameter.maxItems == null || parameter.minItems == null || parameter.minItems <= parameter.maxItems) {
                "Tool parameter item counts are inverted"
            }
        }
        if (parameter.maxLength != null) {
            require(parameter.type == ToolValueType.STRING && parameter.maxLength > 0) { "maxLength applies to strings" }
        }
    }

    private companion object {
        val TOOL_ID = Regex("[a-z][a-z0-9._-]{1,127}")
        val PLUGIN_ID = Regex("[a-z0-9][a-z0-9._-]{1,127}")
        val PARAMETER_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
        const val MAX_NAME_LENGTH = 120
        const val MAX_DESCRIPTION_LENGTH = 2_000
        const val MAX_PARAMETER_NAME_LENGTH = 128
        const val MAX_PARAMETER_DESCRIPTION_LENGTH = 1_000
        const val MAX_RAW_SCHEMA_LENGTH = 32_000
        const val MAX_TIMEOUT_MS = 300_000L
    }
}
