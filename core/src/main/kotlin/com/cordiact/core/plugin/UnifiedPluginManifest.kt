package com.cordiact.core.plugin

/**
 * Product-level execution target. This is deliberately smaller than [PluginTarget]: the
 * latter is an implementation detail of the current Android host, while this enum is the
 * compatibility contract exposed by the Mission and plugin registries.
 */
enum class PluginExecutionTarget(val wireName: String) {
    MOBILE_NATIVE("mobile-native"),
    MOBILE_CORDIS("mobile-cordis"),
    HARNESS_HOSTED("harness-hosted"),
}

/** Risk is a routing hint, never an approval. The host policy still evaluates every call. */
enum class PluginRiskClass(val wireName: String) {
    READ_ONLY("read-only"),
    LOW("low"),
    ELEVATED("elevated"),
    HIGH("high"),
    CRITICAL("critical"),
}

enum class PluginDataClass(val wireName: String) {
    PUBLIC("public"),
    WORKSPACE("workspace"),
    USER_DATA("user-data"),
    CREDENTIAL("credential"),
    DEVICE("device"),
    EXTERNAL("external"),
}

/** Contribution kinds are the common seam for tools, agents, providers and UI surfaces. */
enum class PluginContributionKind(val wireName: String) {
    TOOL("tool"),
    COMMAND("command"),
    MODEL_PROVIDER("model-provider"),
    SEARCH_PROVIDER("search-provider"),
    MCP_CONNECTION("mcp-connection"),
    AGENT_PROFILE("agent-profile"),
    WORKFLOW("workflow"),
    UI_LENS("ui-lens"),
    ARTIFACT_RENDERER("artifact-renderer"),
    DEVICE_CAPABILITY("device-capability"),
}

/** A stable, display-safe reference to one contribution exported by a plugin. */
data class PluginContributionDescriptor(
    val id: String,
    val kind: PluginContributionKind,
    val readOnly: Boolean = false,
) {
    init {
        require(id.matches(CONTRIBUTION_ID)) { "Invalid contribution id: $id" }
    }
}

/** Signature metadata is provenance, not a grant of capabilities. */
data class PluginSignature(
    val algorithm: String,
    val keyId: String,
    val digest: String,
) {
    init {
        require(algorithm.isNotBlank()) { "Signature algorithm must not be blank" }
        require(keyId.isNotBlank()) { "Signature key id must not be blank" }
        require(digest.matches(HEX_DIGEST)) { "Signature digest must be hexadecimal" }
    }
}

/**
 * Unified manifest used by the Mission/plugin registry.
 *
 * The manifest is descriptive. [requestedCapabilities] and [dataClasses] are inputs to local
 * admission and consent checks, not grants. A remote plugin can therefore be visible in the
 * same registry without silently receiving Android capabilities.
 */
data class UnifiedPluginManifest(
    val id: String,
    val version: String,
    val apiVersion: Int,
    val executionTarget: PluginExecutionTarget,
    val entrypoint: String,
    val dependencies: Set<String> = emptySet(),
    val requestedCapabilities: Set<String> = emptySet(),
    val workspaceScopes: Set<String> = setOf("workspace"),
    val dataClasses: Set<PluginDataClass> = setOf(PluginDataClass.WORKSPACE),
    val riskClass: PluginRiskClass = PluginRiskClass.READ_ONLY,
    val contributions: List<PluginContributionDescriptor> = emptyList(),
    val configSchema: String? = null,
    val signature: PluginSignature? = null,
    val protectedPlugin: Boolean = false,
    val minHostVersion: String? = null,
) {
    init {
        require(id.matches(PLUGIN_ID)) { "Invalid plugin id: $id" }
        require(version.isNotBlank()) { "Plugin version must not be blank" }
        require(apiVersion > 0) { "Plugin API version must be positive" }
        require(entrypoint.isNotBlank()) { "Plugin entrypoint must not be blank" }
        require(dependencies.none { !it.matches(PLUGIN_ID) }) { "Invalid plugin dependency" }
        require(workspaceScopes.isNotEmpty()) { "At least one workspace scope is required" }
        require(contributions.map { it.id }.distinct().size == contributions.size) {
            "Contribution ids must be unique within a plugin"
        }
        if (protectedPlugin) {
            require(id.startsWith("core.")) { "Only core plugins may be protected" }
        }
    }

    /** Converts the product contract to the existing host lifecycle identity. */
    fun toPluginSpec(): PluginSpec = PluginSpec(
        id = id,
        version = version,
        target = executionTarget.toHostTarget(),
        requestedCapabilities = requestedCapabilities,
        dependencies = dependencies,
        config = configSchema.orEmpty(),
    )
}

data class PluginManifestAdmission(
    val manifest: UnifiedPluginManifest,
    val grantedCapabilities: Set<String>,
    val target: PluginExecutionTarget,
)

/**
 * Host-side checks that can be run before lifecycle registration. This does not replace the
 * per-call ToolExecutionAuthorizationPolicy. Unknown declarations fail closed.
 */
object UnifiedPluginManifestValidator {
    private val knownCapabilities = setOf(
        "tool.publish",
        "command.publish",
        "provider.model.publish",
        "provider.search.publish",
        "mcp.connect",
        "agent.profile.publish",
        "workflow.publish",
        "ui.lens.publish",
        "artifact.renderer.publish",
        "device.capability.publish",
    )

    fun validate(
        manifest: UnifiedPluginManifest,
        allowedTargets: Set<PluginExecutionTarget> = PluginExecutionTarget.entries.toSet(),
        grantedCapabilities: Set<String> = emptySet(),
        trustedSignature: Boolean = false,
    ): List<String> = buildList {
        if (manifest.executionTarget !in allowedTargets) add("execution target is unavailable")
        if (manifest.requestedCapabilities.any { it !in knownCapabilities }) {
            add("manifest requests an unknown capability")
        }
        if (!manifest.requestedCapabilities.all { it in grantedCapabilities }) {
            add("requested capabilities have not been granted")
        }
        if (manifest.executionTarget != PluginExecutionTarget.HARNESS_HOSTED &&
            manifest.dataClasses.contains(PluginDataClass.CREDENTIAL) &&
            manifest.riskClass == PluginRiskClass.READ_ONLY
        ) {
            add("credential data cannot be declared read-only")
        }
        if (manifest.executionTarget == PluginExecutionTarget.MOBILE_CORDIS && !trustedSignature) {
            add("mobile-cordis plugins require a verified signature")
        }
        if (manifest.protectedPlugin && !trustedSignature) {
            add("protected plugin provenance was not verified by the host")
        }
        manifest.contributions.forEach { contribution ->
            val required = contribution.kind.requiredCapability
            if (required !in manifest.requestedCapabilities) {
                add("contribution '${contribution.id}' lacks capability '$required'")
            }
        }
    }

    fun admit(
        manifest: UnifiedPluginManifest,
        allowedTargets: Set<PluginExecutionTarget> = PluginExecutionTarget.entries.toSet(),
        grantedCapabilities: Set<String> = emptySet(),
        trustedSignature: Boolean = false,
    ): PluginManifestAdmission {
        val errors = validate(manifest, allowedTargets, grantedCapabilities, trustedSignature)
        require(errors.isEmpty()) { "Plugin manifest rejected: ${errors.joinToString("; ")}" }
        return PluginManifestAdmission(manifest, grantedCapabilities, manifest.executionTarget)
    }
}

private val PLUGIN_ID = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*")
private val CONTRIBUTION_ID = Regex("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*")
private val HEX_DIGEST = Regex("[0-9a-fA-F]{32,128}")

private fun PluginExecutionTarget.toHostTarget(): PluginTarget = when (this) {
    PluginExecutionTarget.MOBILE_NATIVE -> PluginTarget.ANDROID_NATIVE
    // Cordis is only admitted through the isolated host boundary. There is no in-process
    // fallback from a product-level mobile-cordis declaration.
    PluginExecutionTarget.MOBILE_CORDIS -> PluginTarget.ANDROID_ISOLATED_JS
    PluginExecutionTarget.HARNESS_HOSTED -> PluginTarget.HARNESS_REMOTE
}

private val PluginContributionKind.requiredCapability: String
    get() = when (this) {
        PluginContributionKind.TOOL -> "tool.publish"
        PluginContributionKind.COMMAND -> "command.publish"
        PluginContributionKind.MODEL_PROVIDER -> "provider.model.publish"
        PluginContributionKind.SEARCH_PROVIDER -> "provider.search.publish"
        PluginContributionKind.MCP_CONNECTION -> "mcp.connect"
        PluginContributionKind.AGENT_PROFILE -> "agent.profile.publish"
        PluginContributionKind.WORKFLOW -> "workflow.publish"
        PluginContributionKind.UI_LENS -> "ui.lens.publish"
        PluginContributionKind.ARTIFACT_RENDERER -> "artifact.renderer.publish"
        PluginContributionKind.DEVICE_CAPABILITY -> "device.capability.publish"
    }
