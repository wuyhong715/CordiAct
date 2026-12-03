package com.cordiact.core.tool

import com.cordiact.core.conversation.ModelMessage
import com.cordiact.core.conversation.ToolHistoryProvenance
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.security.SensitivePayload

enum class ToolValueType { STRING, NUMBER, INTEGER, BOOLEAN, ARRAY, OBJECT }

/** JSON-like primitive input values. Object parsing and schema validation belong to the runtime adapter. */
sealed interface ToolValue {
    data class StringValue(val value: String) : ToolValue
    data class NumberValue(val value: Double) : ToolValue
    data class BooleanValue(val value: Boolean) : ToolValue
    data object NullValue : ToolValue
    data class ArrayValue(val values: List<ToolValue>) : ToolValue
    data class ObjectValue(val values: Map<String, ToolValue>) : ToolValue
}

data class ToolArguments(val values: Map<String, ToolValue> = emptyMap())

/**
 * One tool result.
 *
 * [values] is what the model sees. [metadata] is host-only structured data (for
 * example web sources) that must not be rendered into the prompt; the session
 * store persists it for UI replay.
 */
data class ToolResult(
    val values: Map<String, ToolValue> = emptyMap(),
    val metadata: Map<String, ToolValue> = emptyMap(),
    /**
     * Host-only sensitive result for an explicitly approved raw read. Normal tool serializers must
     * never render this field into the prompt, history, trace or audit. A model adapter that has no
     * approved sensitive transport must refuse to consume it instead of falling back to String.
     */
    val sensitivePayload: SensitivePayload? = null,
    /** Issued (or cleared) by the manager, not copied from an executor's result. */
    @Transient val historyReceipt: ToolHistoryReceipt? = null,
)

/**
 * One declared input parameter.
 *
 * The optional fields are part of the model-facing JSON Schema; they are not
 * cosmetic. Without enum values and array item types a model has to guess
 * accepted values, which makes tools like web search call incorrectly.
 */
data class ToolParameter(
    val name: String,
    val type: ToolValueType,
    val required: Boolean = false,
    val description: String? = null,
    val enumValues: List<String> = emptyList(),
    val itemType: ToolValueType? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val minItems: Int? = null,
    val maxItems: Int? = null,
    val maxLength: Int? = null,
    /** True for a value that must be scrubbed from traces before execution and never audited. */
    val sensitive: Boolean = false,
)

/**
 * Per-request context used to decide whether a tool is offered at all.
 *
 * It deliberately carries neutral identifiers only, so `core.tool` does not
 * depend on a search or model module.
 */
data class ToolActivationContext(
    val workspaceId: String,
    val modelProviderId: String? = null,
    val modelId: String? = null,
    val sessionId: String? = null,
)

/** Host-side gate evaluated when a turn's tool list is assembled. */
fun interface ToolVisibilityGate {
    fun visible(context: ToolActivationContext): Boolean
}

data class ToolInputSchema(val parameters: List<ToolParameter> = emptyList(), val allowAdditional: Boolean = false)

data class ToolDescriptor(
    val id: String,
    val name: String,
    val description: String,
    val inputSchema: ToolInputSchema,
    val ownerPluginId: String,
    val defaultEnabled: Boolean = false,
    val requiredCapabilities: Set<String> = emptySet(),
    /** Host-enforced execution budget; null means no host timeout. */
    val timeoutMs: Long? = null,
    /** True when calls may run alongside other tools without sharing state. */
    val concurrencySafe: Boolean = false,
    /**
     * A complete JSON Schema object used verbatim instead of [inputSchema].
     *
     * Foreign tools (MCP) carry nested schemas that [ToolInputSchema] cannot express;
     * flattening them would silently drop `oneOf`, `$ref` and nested properties, so
     * their authors pass the schema through untouched. When non-null the model-facing
     * declaration uses this string and [inputSchema] is ignored for rendering.
     */
    val rawInputSchemaJson: String? = null,
    /**
     * Declares every executable action of this tool (shell, SSH, Termux,
     * outbound file transfer). ToolManagerPlugin denies calls for tools that
     * declare execution metadata without a matching action, and never lets a
     * command-bearing tool bypass the human approval gate. Null means the tool
     * cannot reach an execution backend.
     */
    val execution: ToolExecutionMetadata? = null,
    /** Controls whether the schema is sent on the first model request. */
    val loading: ToolLoadingMode = ToolLoadingMode.DIRECT,
    /** Additional terms exposed to the host-only tool catalog search. */
    val searchKeywords: Set<String> = emptySet(),
)

/** Model-facing tool loading policy. DIRECT preserves the legacy full catalog behavior. */
enum class ToolLoadingMode { DIRECT, DEFERRED }

/** Reserved model-visible discovery tool. It is synthesized by the conversation host. */
const val TOOL_SEARCH_TOOL_ID = "tool_search"
const val MAX_TOOL_SEARCH_QUERY_CHARS = 256

/**
 * Selects which registered tools are initially advertised to a model.
 *
 * The policy is deliberately data-only so a workspace configuration file can construct it
 * without depending on the registry or provider modules. Explicit [directToolIds] take
 * precedence over every deferred rule, which makes a small always-available core possible
 * when [deferByDefault] is enabled.
 */
data class ToolCatalogPolicy(
    val deferByDefault: Boolean = false,
    val deferredToolIds: Set<String> = emptySet(),
    val deferredOwnerPluginIds: Set<String> = emptySet(),
    val directToolIds: Set<String> = emptySet(),
    val searchResultLimit: Int = 8,
) {
    init {
        require(searchResultLimit in SEARCH_RESULT_RANGE) { "Invalid tool catalog search limit" }
        require(sequenceOf(deferredToolIds, directToolIds, deferredOwnerPluginIds).flatten().all(ID::matches)) {
            "Invalid tool catalog ID"
        }
    }

    fun loadingFor(descriptor: ToolDescriptor): ToolLoadingMode = when {
        descriptor.id in directToolIds -> ToolLoadingMode.DIRECT
        descriptor.loading == ToolLoadingMode.DEFERRED || deferByDefault ||
            descriptor.id in deferredToolIds || descriptor.ownerPluginId in deferredOwnerPluginIds ->
            ToolLoadingMode.DEFERRED
        else -> ToolLoadingMode.DIRECT
    }

    internal companion object {
        val SEARCH_RESULT_RANGE = 1..64
        private val ID = Regex("[a-z0-9][a-z0-9._-]{1,127}")
    }
}

/** Host-only snapshot of the definitions available to this turn. */
data class ToolCatalogSnapshot(
    val direct: List<ToolDefinition>,
    val deferred: List<ToolDefinition>,
)

data class ToolAvailability(
    val descriptor: ToolDescriptor,
    val enabledForWorkspace: Boolean,
    val ownerEnabled: Boolean,
    val capabilitiesGranted: Boolean,
) {
    val dispatchable: Boolean get() = enabledForWorkspace && ownerEnabled && capabilitiesGranted
}

/**
 * A Workspace the current turn may read from, and how much of it.
 *
 * `@` is an authorization, not an attachment: it grants a range and the model then decides
 * what to read through tools. Nothing is pre-loaded, so the grant has to travel with the tool
 * call rather than being applied once when the turn starts.
 */
data class GrantedScope(
    val workspaceId: String,
    /** Workspace-relative subtree, or null for the whole Workspace. */
    val prefix: String? = null,
) {
    init {
        require(workspaceId.isNotBlank()) { "Granted Workspace must not be blank" }
        require(prefix == null || !prefix.startsWith("/")) { "Scope prefix must be relative: $prefix" }
    }
}

data class ToolInvocationContext(
    /** The Workspace the session belongs to. Always readable. */
    val workspaceId: String,
    val requestId: String? = null,
    /**
     * The Session that issued this call, when the host knows it.
     *
     * Added for delegation: a subagent tool must address its own calling Session to read its
     * depth and to attach a child to it. Null means "no Session context", in which case tools
     * that require one refuse rather than guess.
     */
    val sessionId: String? = null,
    /**
     * Additional Workspaces this turn may read.
     *
     * Empty for an ordinary turn. Populated from `@` references, and only with what the
     * authorization step approved. Tools that do not read files ignore it.
     */
    val grantedScopes: List<GrantedScope> = emptyList(),
    /** The model route this turn runs on, when known. */
    val modelProviderId: String? = null,
    val modelId: String? = null,
    /** The user text that triggered this turn, when known. */
    val requestText: String? = null,
    /** Host-issued security context for sensitive tools; never populated from tool JSON. */
    val securityContext: com.cordiact.core.security.SecurityContext? = null,
    /** Optional event callback to emit real-time tool lifecycle events to the caller/UI. */
    val onEvent: ((com.cordiact.core.conversation.ModelEvent) -> Unit)? = null,
    /** Identities from the actual turn's tool catalog. Never populated from model arguments. */
    @Transient val toolRegistrations: Map<String, ToolRegistration> = emptyMap(),
    /** Set by the host only for ordinary turns started from the foreground composer. */
    @Transient val allowsPluginAuthoring: Boolean = false,
    /** Never serialized, delegated, or populated from model-supplied tool arguments. */
    @Transient val authoredPluginTurn: com.cordiact.core.plugin.AuthoredPluginTurn? = null,
    /** One host loop dispatch; deliberately separate from the model's call ID. */
    @Transient internal val historyInvocation: ToolHistoryInvocation? = null,
    /** Host-only gate for a child whose tool catalog was explicitly narrowed by a preset. */
    @Transient val delegatedToolAdmission: ((String) -> Boolean)? = null,
    /** Persisted input ID used by the delegated loop to bind parent guidance receipts. */
    @Transient val delegatedInputMessageId: String? = null,
    /** Host budget check for a delegated request including candidate parent guidance. */
    @Transient val fitsModelInput: ((messages: List<ModelMessage>, includeTools: Boolean) -> Boolean)? = null,
    /** Remaining model input allocated to new tool output in this turn. */
    @Transient val toolOutputContextTokens: Int? = null,
    /** Host-selected developer tool scope, frozen for this turn. */
    @Transient val projectSelection: com.cordiact.core.development.SessionProjectSelection? = null,
    /** Lock-free foreground turn liveness, supplied by the host and cleared upon delegation. */
    @Transient val foregroundCurrent: (() -> Boolean)? = null,
    /** Revalidates this invocation after its own approval. Issued only to host-approved writes. */
    @Transient val recheckApprovedWrite: (() -> Unit)? = null,
    /** Exact patch evidence stays in the foreground turn until its reply settles. */
    @Transient val appliedPatchReviewInput: ((com.cordiact.core.development.CodeReviewInput) -> Unit)? = null,
    @Transient val appliedPatchReviewMaxBytes: Int = com.cordiact.core.development.CodeReviewSource.DEFAULT_PATCH_BYTES,
    /** Associates verified foreground activity with the exact goal used in this turn. */
    @Transient val goalTurn: com.cordiact.core.goal.GoalTurnReference? = null,
) {
    /** The grant covering [targetWorkspaceId], or null when it is not readable this turn. */
    fun scopeFor(targetWorkspaceId: String): GrantedScope? =
        grantedScopes.firstOrNull { it.workspaceId == targetWorkspaceId }

    /** True when this turn may read from [targetWorkspaceId] at all. */
    fun canRead(targetWorkspaceId: String): Boolean =
        targetWorkspaceId == workspaceId || scopeFor(targetWorkspaceId) != null
}

/** Host-only identity of one published definition. Never serialize it to a model or a log. */
class ToolRegistration internal constructor(
    internal val scope: ToolContributionScope,
    internal val hostEffect: com.cordiact.core.security.ToolEffectClass? = null,
    internal val hasSensitiveArguments: Boolean,
    internal val packageSha256: String? = null,
)

/** Identity of one dispatch, even if a model reuses the same public call ID. */
class ToolHistoryInvocation internal constructor()

/** Opaque manager receipt. Neither a model call nor tool-result JSON can mint or replay one. */
class ToolHistoryReceipt internal constructor(
    internal val invocation: ToolHistoryInvocation,
    internal val registration: ToolRegistration,
    internal val provenance: ToolHistoryProvenance,
)

/** Explicit publication scope, separate from @ grants and other data-read permissions. */
internal data class ToolContributionScope(val workspaceId: String? = null, val sessionId: String? = null) {
    fun includes(workspace: String, session: String?): Boolean =
        (workspaceId == null || workspaceId == workspace) && (sessionId == null || sessionId == session)

    fun overlaps(other: ToolContributionScope): Boolean =
        (workspaceId == null || other.workspaceId == null || workspaceId == other.workspaceId) &&
            (sessionId == null || other.sessionId == null || sessionId == other.sessionId)

    val global: Boolean get() = workspaceId == null
}

@ExposedCopyVisibility // Preserve existing host adapters that copy a definition to wrap its executor.
data class ToolDefinition internal constructor(
    val descriptor: ToolDescriptor,
    val executor: ToolExecutor,
    @Transient val registration: ToolRegistration?,
) {
    constructor(descriptor: ToolDescriptor, executor: ToolExecutor) : this(descriptor, executor, null)
}

fun interface ToolExecutor {
    fun invoke(context: ToolInvocationContext, arguments: ToolArguments): ToolResult
}

fun interface ToolPreferenceStore {
    fun isEnabled(workspaceId: String, toolId: String): Boolean?
}

interface MutableToolPreferenceStore : ToolPreferenceStore {
    fun setEnabled(workspaceId: String, toolId: String, enabled: Boolean?)
}

fun interface ToolPluginStateLookup {
    fun state(pluginId: String): PluginState?

    /** Only registrations already verified by the manager can select an exact scoped owner. */
    fun scopedState(pluginId: String, workspaceId: String, sessionId: String?): PluginState? = state(pluginId)
}

fun interface ToolCapabilityGate {
    fun grantsAll(workspaceId: String, capabilityIds: Set<String>): Boolean

    /** Owner-aware hook; legacy gates retain their existing capability-only behavior. */
    fun grantsTool(workspaceId: String, descriptor: ToolDescriptor): Boolean =
        grantsAll(workspaceId, descriptor.requiredCapabilities)
}

/** One global definition and its optional per-turn policy, installed together by the host. */
interface ToolManagerService {
    fun list(workspaceId: String): List<ToolAvailability>
    fun setEnabled(workspaceId: String, toolId: String, enabled: Boolean)

    /**
     * Tools this workspace may offer on a turn.
     *
     * When [activation] is supplied, tools whose visibility gate rejects the
     * request are omitted. Omitting the argument keeps the workspace-wide view.
     */
    fun resolveEnabled(workspaceId: String, activation: ToolActivationContext? = null): List<ToolDescriptor>

    /** Host-only catalog; use these identities when dispatching calls from the advertised turn. */
    fun resolveForTurn(activation: ToolActivationContext): List<ToolDefinition>

    /** Returns the direct and deferred definitions from one authorization snapshot. */
    fun resolveCatalog(activation: ToolActivationContext): ToolCatalogSnapshot =
        ToolCatalogSnapshot(resolveForTurn(activation), emptyList())

    /** Searches the authorized catalog without exposing deferred schemas to the model. */
    fun searchCatalog(
        activation: ToolActivationContext,
        query: String,
        eligible: (ToolDefinition) -> Boolean = { true },
    ): List<ToolDefinition> = emptyList()
    fun invoke(context: ToolInvocationContext, toolId: String, arguments: ToolArguments): ToolResult
}

class ToolManagerException(val code: Code, message: String) : RuntimeException(message) {
    enum class Code {
        WORKSPACE_NOT_FOUND,
        WORKSPACE_ARCHIVED,
        TOOL_MANAGER_DISABLED,
        TOOL_NOT_REGISTERED,
        TOOL_DISABLED,
        OWNER_PLUGIN_UNAVAILABLE,
        CAPABILITY_DENIED,
        INVALID_ARGUMENT,
        TOOL_TIMEOUT,
        APPROVAL_DENIED,
    }
}
