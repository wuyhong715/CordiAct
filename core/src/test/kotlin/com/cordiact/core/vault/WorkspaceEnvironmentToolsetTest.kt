package com.cordiact.core.vault

import com.cordiact.core.security.CredentialOperation
import com.cordiact.core.security.EffectiveSecurityProfile
import com.cordiact.core.security.HumanApprovalChannel
import com.cordiact.core.security.IntentCommitment
import com.cordiact.core.security.InvocationSource
import com.cordiact.core.security.Principal
import com.cordiact.core.security.SecurityApprovalCoordinator
import com.cordiact.core.security.SecurityApprovalDecision
import com.cordiact.core.security.SecurityApprovalResult
import com.cordiact.core.security.SecurityContext
import com.cordiact.core.security.SecurityDeniedException
import com.cordiact.core.security.SensitiveIntent
import com.cordiact.core.security.SensitiveOperationGate
import com.cordiact.core.security.TestAuditSupport
import com.cordiact.core.tool.InMemoryToolDefinitionRegistry
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceEnvironmentToolsetTest {
    @Test
    fun listShowsNamesAndPlainValuesAreReadOnDemandInTheOwningWorkspace() {
        val fixture = Fixture()
        fixture.put("one", "BUILD_CHANNEL", WorkspaceEnvironmentValue.Plain("staging\nreadonly"))
        fixture.put("two", "BUILD_CHANNEL", WorkspaceEnvironmentValue.Plain("production"))
        fixture.put("two", "OTHER_ENTRY", WorkspaceEnvironmentValue.Plain("private to workspace two"))
        val list = fixture.invoke(WorkspaceEnvironmentToolIds.LIST)
        assertEquals(ToolValue.ArrayValue(listOf(ToolValue.ObjectValue(mapOf(
            "name" to ToolValue.StringValue("BUILD_CHANNEL"),
            "kind" to ToolValue.StringValue("plain"),
        )))), list.values["entries"])
        assertEquals(ToolValue.StringValue("staging\nreadonly"),
            fixture.invoke(WorkspaceEnvironmentToolIds.READ, "BUILD_CHANNEL").values["value"])
        assertFalse(fixture.invoke(WorkspaceEnvironmentToolIds.READ, "OTHER_ENTRY").values.containsKey("value"))
        fixture.put("one", "BUILD_CHANNEL", WorkspaceEnvironmentValue.Plain("beta"))
        assertEquals(ToolValue.StringValue("beta"), fixture.invoke(WorkspaceEnvironmentToolIds.READ, "BUILD_CHANNEL").values["value"])
        fixture.entries.remove("one" to "BUILD_CHANNEL")
        assertFalse(fixture.invoke(WorkspaceEnvironmentToolIds.READ, "BUILD_CHANNEL").values.containsKey("value"))
        assertEquals(emptyList(), fixture.approvals)
        assertFalse(fixture.registry.isVisible(requireNotNull(fixture.registry.get(WorkspaceEnvironmentToolIds.LIST)),
            ToolActivationContext("two", sessionId = "session-one")))
    }

    @Test
    fun aliasOnlyUsesItsSavedHttpsTargetAndReturnsStatusWithoutResponseData() {
        val fixture = Fixture()
        val alias = fixture.bind()
        assertFalse(fixture.invoke(WorkspaceEnvironmentToolIds.READ, "SERVICE").values.containsKey("value"))
        assertTrue(fixture.approvals.isEmpty())
        val result = fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE")
        assertEquals(mapOf("statusCode" to ToolValue.NumberValue(204.0)), result.values)
        assertNull(result.sensitivePayload)
        val request = fixture.requests.single()
        assertEquals(alias.target, request.target)
        assertEquals(CredentialAuthMode.HEADER, request.authMode)
        assertNull(request.body)
        assertEquals("X-API-Key", request.headerName)
        assertFalse(request.includeResponseBody)
        val intent = fixture.approvals.single()
        assertEquals(alias.target, intent.canonicalTarget)
        assertEquals(alias.credentialRevision, intent.expectedRevision)
        assertEquals("SERVICE", intent.sanitizedArguments["credentialAlias"])
        assertEquals("1", intent.sanitizedArguments["bindingRevision"])
        assertEquals("HEADER", intent.sanitizedArguments["authMode"])
        assertTrue(fixture.audit.query().none { it.canonicalPayload().contains(Fixture.SECRET) })
    }

    @Test
    fun bearerAliasUsesAuthorizationAndAliasArgumentsNeverChooseAnEndpoint() {
        val fixture = Fixture()
        fixture.bind(CredentialType.BEARER_TOKEN)
        fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE")
        val request = fixture.requests.single()
        assertEquals(CredentialAuthMode.BEARER, request.authMode)
        assertNull(request.headerName)
        val parameters = requireNotNull(fixture.registry.get(WorkspaceEnvironmentToolIds.USE)).descriptor.inputSchema.parameters
        assertEquals(listOf("name", "purpose"), parameters.map { it.name })
    }

    @Test
    fun aliasEditsRevocationCredentialRotationAndDenialDoNotDispatch() {
        val fixture = Fixture()
        val alias = fixture.bind()
        fixture.onApproval = {
            fixture.put("one", "SERVICE", alias.copy(target = parseWorkspaceEnvironmentTarget("https://other.example/v1", "GET")), "2")
            SecurityApprovalDecision.ALLOW
        }
        assertEquals("ENVIRONMENT_ALIAS_CHANGED", fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE").error())
        assertTrue(fixture.requests.isEmpty())
        fixture.put("one", "SERVICE", alias)
        fixture.onApproval = { SecurityApprovalDecision.DENY }
        fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE")
        assertTrue(fixture.requests.isEmpty())

        fixture.onApproval = {
            fixture.live = false
            SecurityApprovalDecision.ALLOW
        }
        assertEquals("ENVIRONMENT_SESSION_UNAVAILABLE", fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE").error())
        assertTrue(fixture.requests.isEmpty())
        fixture.live = true
        fixture.onApproval = {
            val credential = requireNotNull(fixture.repository.find(alias.credentialId))
            fixture.repository.update(credential.copy(revision = credential.revision + 1), credential.revision)
            SecurityApprovalDecision.ALLOW
        }
        assertEquals("ENVIRONMENT_CREDENTIAL_REVISION_CHANGED", fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE").error())
        assertTrue(fixture.requests.isEmpty())
        assertEquals(4, fixture.approvals.size)
    }

    @Test
    fun readOnlyBackgroundAndCrossWorkspaceCallsCannotUseAlias() {
        val fixture = Fixture()
        val alias = fixture.bind()
        val readOnly = fixture.context("one").copy(profile = EffectiveSecurityProfile.readOnly("one"))
        assertEquals("READ_ONLY_NETWORK_DENIED", fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE", readOnly).error())
        val background = fixture.context("one").copy(source = InvocationSource.BACKGROUND_JOB)
        assertEquals("ENVIRONMENT_SESSION_UNAVAILABLE", fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE", background).error())
        assertEquals("ENVIRONMENT_SESSION_UNAVAILABLE",
            fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE", foreground = null).error())
        fixture.put("two", "SERVICE", alias)
        fixture.activeWorkspace = "two"
        assertEquals("ENVIRONMENT_OPERATION_FAILED",
            fixture.invoke(WorkspaceEnvironmentToolIds.USE, "SERVICE", fixture.context("two")).error())
        assertTrue(fixture.approvals.isEmpty())
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun environmentTargetsRejectUrlsWithCredentialsQueryOrFragmentsAndMutationMethods() {
        for (url in listOf("http://host.example/v1", "https://user@host.example/v1", "https://host.example/v1?key=value",
            "https://host.example/v1#fragment")) {
            assertFailsWith<IllegalArgumentException> { parseWorkspaceEnvironmentTarget(url, "GET") }
        }
        assertFailsWith<IllegalArgumentException> { parseWorkspaceEnvironmentTarget("https://host.example/v1", "POST") }
        assertEquals("https://host.example:443/v1 HEAD", parseWorkspaceEnvironmentTarget("https://HOST.example/v1", "HEAD").canonical())
    }

    @Test
    fun closedSettingsFormCannotCommitEvenWhenAnApprovalRacesWithClosure() {
        val fixture = Fixture()
        var formOpen = true
        fixture.onWriteApproval = { ticket ->
            assertEquals(true, ticket.isCurrent?.invoke())
            formOpen = false
            assertEquals(false, ticket.isCurrent?.invoke())
            assertFalse(Fixture.SECRET in ticket.intent.sanitizedArguments.values)
            SecurityApprovalDecision.ALLOW
        }
        val denied = assertFailsWith<SecurityDeniedException> {
            fixture.createCredential(CredentialType.API_KEY, isApprovalCurrent = { formOpen }) {
                if (!formOpen) throw SecurityDeniedException("WORKSPACE_CREDENTIAL_FORM_CLOSED")
            }
        }
        assertEquals("WORKSPACE_CREDENTIAL_FORM_CLOSED", denied.reasonCode)
        assertTrue(fixture.repository.all().isEmpty())
        assertTrue(fixture.audit.query().none { it.canonicalPayload().contains(Fixture.SECRET) })
    }

    private fun ToolResult.error(): String? = (values["error"] as? ToolValue.StringValue)?.value

    private class Fixture : WorkspaceEnvironmentStore {
        val entries = mutableMapOf<Pair<String, String>, WorkspaceEnvironmentEntry>()
        val requests = mutableListOf<CredentialUseRequest>()
        val approvals = mutableListOf<SensitiveIntent>()
        val audit = TestAuditSupport.log()
        val repository = InMemoryCredentialRepository()
        val registry = InMemoryToolDefinitionRegistry()
        var live = true
        var activeWorkspace = "one"
        var onApproval = { SecurityApprovalDecision.ALLOW }
        var onWriteApproval: (com.cordiact.core.security.PendingSecurityApproval) -> SecurityApprovalDecision = {
            SecurityApprovalDecision.ALLOW
        }
        private val service = CredentialVaultService(
            repository, TestVaultCrypto(),
            SensitiveOperationGate(approvals = SecurityApprovalCoordinator(
                humanChannel = HumanApprovalChannel { request ->
                    if (request.intent.operation == CredentialOperation.WRITE) {
                        SecurityApprovalResult(onWriteApproval(request), "SETTINGS_APPROVAL")
                    } else {
                        approvals += request.intent
                        SecurityApprovalResult(onApproval(), "TEST_APPROVAL")
                    }
                }), audit = audit),
            IntentCommitment("0123456789abcdef".toByteArray()),
            httpExecutor = ControlledHttpExecutor { payload, request ->
                assertEquals(SECRET, (payload as CredentialPayload.Secret).bytes.toString(Charsets.UTF_8))
                requests += request
                CredentialUseResult(204, "Echo $SECRET", SECRET.toByteArray())
            },
        )

        init {
            WorkspaceEnvironmentToolset(this, service, SecurityContextResolver { it.securityContext }) { workspace, session ->
                live && activeWorkspace == workspace && session == "session-$workspace"
            }.register(registry)
        }

        fun bind(type: CredentialType = CredentialType.API_KEY): WorkspaceEnvironmentValue.CredentialAlias {
            val credential = createCredential(type)
            return WorkspaceEnvironmentValue.CredentialAlias(credential.id, credential.revision,
                parseWorkspaceEnvironmentTarget("https://api.example/v1/health", "HEAD")).also { put("one", "SERVICE", it) }
        }

        fun createCredential(type: CredentialType, isApprovalCurrent: (() -> Boolean)? = null, requireCurrent: () -> Unit = {}) =
            service.write(context("one"), CredentialWriteRequest(
                type = type, metadata = CredentialMetadata("Example"),
                payload = CredentialPayload.Secret(SECRET.toByteArray()),
            ), isApprovalCurrent = isApprovalCurrent, requireCurrent = requireCurrent)

        fun context(workspace: String) = SecurityContext(
            workspace, "session-$workspace", "run", "turn", "call", listOf(Principal("test")),
            EffectiveSecurityProfile.workspaceOnly(workspace),
        )

        fun put(workspace: String, name: String, value: WorkspaceEnvironmentValue, revision: String = "1") {
            entries[workspace to name] = WorkspaceEnvironmentEntry(name, revision, value)
        }

        fun invoke(id: String, name: String = "", security: SecurityContext = context("one"),
                   foreground: (() -> Boolean)? = { true }): ToolResult =
            requireNotNull(registry.get(id)).executor.invoke(
                ToolInvocationContext(security.workspaceId, sessionId = security.sessionId, securityContext = security,
                    foregroundCurrent = foreground),
                ToolArguments(mapOf("name" to ToolValue.StringValue(name), "purpose" to ToolValue.StringValue("Check status"))),
            )

        override fun entries(workspaceId: String) = entries.filterKeys { it.first == workspaceId }.values.toList()
        override fun get(workspaceId: String, name: String) = entries[workspaceId to name]

        companion object { const val SECRET = "workspace-secret-must-not-reach-model" }
    }
}
