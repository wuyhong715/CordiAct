package com.cordiact.app.security

import android.content.Context
import com.cordiact.core.security.CredentialOperation
import com.cordiact.core.security.CredentialScopeRef
import com.cordiact.core.security.CredentialVaultPlugin
import com.cordiact.core.security.InvocationSource
import com.cordiact.core.security.SecurityClock
import com.cordiact.core.security.IntentCommitment
import com.cordiact.core.security.Principal
import com.cordiact.core.security.PrincipalType
import com.cordiact.core.security.SecurityApprovalCoordinator
import com.cordiact.core.security.SecurityAuditPlugin
import com.cordiact.core.security.SecurityContext
import com.cordiact.core.security.SensitiveIntent
import com.cordiact.core.security.SensitiveOperationGate
import com.cordiact.core.security.ToolEffectClass
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolDefinitionRegistry
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.vault.CredentialToolset
import com.cordiact.core.vault.CredentialMetadata
import com.cordiact.core.vault.CredentialPayload
import com.cordiact.core.vault.CredentialScope
import com.cordiact.core.vault.CredentialType
import com.cordiact.core.vault.CredentialVaultService
import com.cordiact.core.vault.CredentialWriteRequest
import com.cordiact.core.vault.SecurityContextResolver
import com.cordiact.core.vault.WorkspaceEnvironmentToolset
import com.cordiact.core.vault.WorkspaceEnvironmentValue
import java.security.SecureRandom
import java.util.UUID

/**
 * Android composition root for the credential vault and audit plugin.
 *
 * It is intentionally created once at application scope. The vault database, Keystore crypto and
 * audit HMAC key are all separate dependencies; no caller gets a raw repository or crypto handle
 * through the tool surface.
 */
class CredentialVaultRuntime private constructor(
    context: Context,
    approvalGateway: com.cordiact.core.action.ApprovalGateway,
) {
    val profileStore = SecurityProfileStore(context)
    internal val environmentStore = AndroidWorkspaceEnvironment(context)
    val sensitivePayloads = com.cordiact.core.security.SensitivePayloadRegistry()
    val auditSigner = AndroidAuditSigner()
    val database = AndroidSecurityDatabase(context.applicationContext, auditSigner)
    // Migration downgrade commits before audit availability; durable outbox retries in settings.
    init { runCatching { profileStore.flushMigrationAudit(database) } }
    private val crypto = AndroidVaultCrypto(context.applicationContext)
    val humanApprovals = ApprovalGatewayHumanChannel(approvalGateway)

    @Volatile
    private var reviewerClient: com.cordiact.core.security.ReviewerClient? = null
    private val reviewerDelegate = com.cordiact.core.security.CurrentReviewerGuard(
        current = { workspace -> profileStore.profileFor(workspace).reviewer },
        delegate = com.cordiact.core.security.ReviewerClient { snapshot ->
            reviewerClient?.review(snapshot) ?: throw IllegalStateException("REVIEWER_NOT_CONFIGURED")
        },
    )

    private val approvals = SecurityApprovalCoordinator(
        humanChannel = humanApprovals,
        reviewerClient = reviewerDelegate,
    )

    fun attachReviewerClient(client: com.cordiact.core.security.ReviewerClient) {
        reviewerClient = client
    }

    private val privilegeSettings = com.cordiact.app.privilege.PrivilegeSettingsStore(context)

    private fun effectiveProfile(workspaceId: String, provider: String?, model: String?): com.cordiact.core.security.EffectiveSecurityProfile {
        val configured = profileStore.profileFor(workspaceId)
        return if (configured.reviewer?.let { it.providerId == provider && it.modelId == model } == true)
            com.cordiact.core.security.EffectiveSecurityProfile.workspaceOnly(workspaceId, configured.profileRevision, configured.policyEpoch)
        else configured
    }

    /** Host-issued context for one turn; tools never construct or widen it themselves. */
    fun newSecurityContext(
        workspaceId: String,
        sessionId: String,
        modelProviderId: String?,
        modelId: String?,
    ): SecurityContext {
        val profile = effectiveProfile(workspaceId, modelProviderId, modelId)
        return SecurityContext(
            workspaceId = workspaceId,
            sessionId = sessionId,
            runId = "run-$sessionId",
            turnId = "turn-$sessionId",
            toolCallId = UUID.randomUUID().toString(),
            principalChain = listOf(Principal("main-agent")),
            profile = profile,
            modelProviderId = modelProviderId,
            modelId = modelId,
            securitySettingsRevision = privilegeSettings.read().revision,
        )
    }

    /** A decision for an older permission preset must not authorize plugin publication. */
    internal fun permitsAuthoredPluginChanges(context: SecurityContext): Boolean = hasCurrentWriteProfile(context)

    internal fun permitsWorkspaceWrite(context: SecurityContext): Boolean =
        hasCurrentWriteProfile(context) && privilegeSettings.read().revision == context.securitySettingsRevision

    private fun hasCurrentWriteProfile(context: SecurityContext): Boolean {
        val live = effectiveProfile(context.workspaceId, context.modelProviderId, context.modelId)
        return live == context.profile && live.accessEnvelope != com.cordiact.core.security.AccessEnvelope.READ_ONLY
    }

    private val operationCommitment = IntentCommitment(ByteArray(32).also(SecureRandom()::nextBytes))

    private val gate = SensitiveOperationGate(
        approvals = approvals,
        audit = database,
        isContextCurrent = { current ->
            effectiveProfile(current.workspaceId, current.modelProviderId, current.modelId) == current.profile &&
                privilegeSettings.read().revision == current.securitySettingsRevision
        },
    )

    private val commitmentKey = ByteArray(32).also { SecureRandom().nextBytes(it) }

    val service = CredentialVaultService(
        repository = database,
        crypto = crypto,
        gate = gate,
        commitment = IntentCommitment(commitmentKey),
        httpExecutor = HttpsCredentialExecutor(),
    )

    val credentialPlugin = CredentialVaultPlugin(service)
    val auditPlugin = SecurityAuditPlugin(database)

    private val resolver = SecurityContextResolver { invocation ->
        val context = invocation.securityContext ?: error("SECURITY_CONTEXT_REQUIRED")
        check(context.workspaceId == invocation.workspaceId) { "WORKSPACE_MISMATCH" }
        context.copy(toolCallId = UUID.randomUUID().toString())
    }

    fun reviewTool(
        context: SecurityContext,
        toolId: String,
        effect: ToolEffectClass,
        arguments: ToolArguments,
        execute: () -> ToolResult,
    ): ToolResult {
        val now = SecurityClock.system().now()
        val possibleTargets = listOf("targetWorkspaceId", "workspace").mapNotNull { name ->
            (arguments.values[name] as? ToolValue.StringValue)?.value
        }
        check(possibleTargets.all { it == context.workspaceId }) { "CROSS_WORKSPACE_DENIED" }
        val safeArguments = arguments.values.filterKeys {
            it in setOf("path", "directory", "offset", "maxBytes", "expectedRevision", "targetWorkspaceId", "workspace")
        }.mapValues { (_, value) -> value.toString().take(512) }
        val intent = SensitiveIntent(
            workspaceId = context.workspaceId,
            operation = CredentialOperation.TOOL_EXECUTION,
            scope = CredentialScopeRef.Workspace(context.workspaceId),
            principalChain = context.principalChain,
            sessionId = context.sessionId, runId = context.runId, turnId = context.turnId,
            toolCallId = UUID.randomUUID().toString(),
            payloadCommitment = operationCommitment.commit(toolId, arguments.values.toString()),
            policyEpoch = context.profile.policyEpoch,
            sanitizedArguments = safeArguments + mapOf("toolId" to toolId, "argumentNames" to arguments.values.keys.sorted().joinToString(",")),
            issuedAt = now, expiresAt = now.plusSeconds(120),
            toolEffect = effect,
            toolId = toolId,
        )
        return gate.run(context.copy(toolCallId = intent.toolCallId), intent, toolId = toolId, transactional = false) {
            check(intent.payloadCommitment == operationCommitment.commit(toolId, arguments.values.toString())) { "APPROVED_ARGUMENTS_CHANGED" }
            execute()
        }
    }

    val toolset = CredentialToolset(
        service = service,
        contextResolver = resolver,
    )
    val auditToolset = com.cordiact.core.security.SecurityAuditToolset(database, resolver)

    fun registerTools(registry: ToolDefinitionRegistry, isCurrentEnvironmentSession: (String, String) -> Boolean) {
        toolset.register(registry)
        auditToolset.register(registry)
        WorkspaceEnvironmentToolset(environmentStore, service, resolver, isCurrentEnvironmentSession).register(registry)
    }

    internal data class EnvironmentCredential(val id: String, val revision: Long, val type: CredentialType)

    /** Metadata needed by the settings picker. No protected record labels, notes or payloads. */
    internal fun environmentCredentials(workspaceId: String): List<EnvironmentCredential> {
        val now = java.time.Instant.now()
        return database.list(CredentialScope.Workspace(workspaceId)).filter {
            it.type in setOf(CredentialType.API_KEY, CredentialType.BEARER_TOKEN) &&
                it.disabledAt == null && it.expiresAt?.isAfter(now) != false
        }.map { EnvironmentCredential(it.id, it.revision, it.type) }
    }

    /** The user enters the value in settings. The bytes never become a tool argument. */
    internal fun createEnvironmentCredential(
        workspaceId: String,
        sessionId: String,
        formId: String,
        type: CredentialType,
        label: String,
        secret: ByteArray,
        isApprovalCurrent: () -> Boolean,
        requireCurrent: () -> Unit,
    ): EnvironmentCredential = try {
        require(type == CredentialType.API_KEY || type == CredentialType.BEARER_TOKEN)
        require(secret.isNotEmpty() && secret.none { it.toInt() in 0..31 || it == 127.toByte() })
        val owner = newSecurityContext(workspaceId, sessionId, null, null).copy(
            toolCallId = formId,
            principalChain = listOf(Principal(WORKSPACE_CREDENTIAL_SETTINGS, PrincipalType.USER)),
            source = InvocationSource.COMMAND,
        )
        val saved = service.write(owner, CredentialWriteRequest(
            type = type,
            metadata = CredentialMetadata(label),
            payload = CredentialPayload.Secret(secret),
        ), purpose = "从工作区设置添加凭据", isApprovalCurrent = isApprovalCurrent, requireCurrent = requireCurrent)
        EnvironmentCredential(saved.id, saved.revision, saved.type)
    } finally {
        secret.fill(0)
    }

    internal fun updateEnvironment(workspaceId: String, name: String, expectedRevision: String?, value: WorkspaceEnvironmentValue?) {
        if (value is WorkspaceEnvironmentValue.CredentialAlias) {
            require(environmentCredentials(workspaceId).any { it.id == value.credentialId && it.revision == value.credentialRevision }) {
                "ENVIRONMENT_CREDENTIAL_REVISION_CHANGED"
            }
        }
        environmentStore.update(workspaceId, name, expectedRevision, value)
    }

    /**
     * Trusted management entry point. The old key version is retained so a crash mid-rotation
     * leaves every record readable and rerunnable.
     */
    fun rotateWorkspaceKey(workspaceId: String, toVersion: Int): Int {
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        val fromVersion = crypto.currentKeyVersion
        require(toVersion > fromVersion) { "toVersion must be greater than the current key version" }
        crypto.currentKeyVersion = toVersion
        return com.cordiact.core.vault.CredentialVaultKeyRotation(
            repository = database,
            crypto = crypto,
            audit = database,
        ).rotate(
            scope = com.cordiact.core.vault.CredentialScope.Workspace(workspaceId),
            fromVersion = fromVersion,
            toVersion = toVersion,
        )
    }

    companion object {
        @Volatile
        private var instance: CredentialVaultRuntime? = null

        fun get(
            context: Context,
            approvalGateway: com.cordiact.core.action.ApprovalGateway,
        ): CredentialVaultRuntime =
            instance ?: synchronized(this) {
                instance ?: CredentialVaultRuntime(context.applicationContext, approvalGateway).also { instance = it }
            }
    }
}

internal const val WORKSPACE_CREDENTIAL_SETTINGS = "workspace_credential_settings"
