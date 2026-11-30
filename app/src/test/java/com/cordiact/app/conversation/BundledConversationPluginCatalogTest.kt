package com.cordiact.app.conversation

import com.cordiact.core.skill.skillPluginSpec
import android.content.Context
import com.cordiact.app.plugin.AndroidPluginLifecycleStore
import com.cordiact.app.plugin.AndroidPluginResourceLedger
import com.cordiact.app.plugin.AndroidPluginRuntimeResources
import com.cordiact.app.plugin.AndroidPluginStorage
import com.cordiact.core.conversation.modelAdapterPluginSpec
import com.cordiact.model.providers.modelProviderRegistryPluginSpec
import com.cordiact.app.model.AndroidModelProviderConfigStore
import com.cordiact.model.providers.ModelProviderPresets
import com.cordiact.core.conversation.sessionManagerPluginSpec
import com.cordiact.core.workspace.workspaceManagerPluginSpec
import com.cordiact.core.sandbox.sandboxManagerPluginSpec
import com.cordiact.core.plugin.BundledPluginVerifier
import com.cordiact.core.plugin.PluginLifecycleException
import com.cordiact.core.plugin.PluginLifecycleManager
import com.cordiact.core.plugin.PluginOrigin
import com.cordiact.core.plugin.PluginOwnedData
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.plugin.ExtensionPackageChange
import com.cordiact.core.plugin.ExtensionPackageInstaller
import com.cordiact.core.plugin.WorkspaceExtensionPackages
import com.cordiact.core.tool.ToolPluginStateLookup
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolManagerException
import com.cordiact.core.tool.ToolValue
import com.cordiact.app.file.DEVELOPMENT_SEARCH_TOOL_ID
import com.cordiact.app.file.DEVELOPMENT_READ_TOOL_ID
import com.cordiact.app.file.DEVELOPMENT_INSTRUCTIONS_TOOL_ID
import com.cordiact.app.file.PREPARE_PROJECT_PATCH_TOOL_ID
import com.cordiact.app.file.APPLY_PROJECT_PATCH_TOOL_ID
import com.cordiact.app.file.PROJECT_PATCH_STATUS_TOOL_ID
import com.cordiact.app.file.WORKSPACE_WRITE_TOOL_ID
import com.cordiact.core.action.ApprovalDecision
import com.cordiact.core.action.ApprovalGateway
import com.cordiact.core.action.ApprovalOwner
import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.action.DefaultApprovalGateway
import com.cordiact.app.tool.AndroidToolDispatcher
import com.cordiact.core.conversation.ModelToolCall
import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelAdapterService
import com.cordiact.core.conversation.ModelDescriptor
import com.cordiact.core.conversation.ModelGenerationRequest
import com.cordiact.core.development.DevelopmentException
import com.cordiact.core.development.CodeReviewSnapshot
import com.cordiact.core.development.HostTaskDiff
import com.cordiact.core.development.HostTaskReviewEvidence
import com.cordiact.core.development.PullRequestReviewEvidence
import com.cordiact.core.development.PullRequestReviewSource
import com.cordiact.core.development.ProjectInstructionRevision
import com.cordiact.core.development.codeReviewPullRequestInput
import com.cordiact.core.development.codeReviewHostTaskInput
import com.cordiact.core.file.WorkspaceFileBackend
import com.cordiact.core.file.WorkspaceFileContent
import com.cordiact.core.file.WorkspaceFileEntry
import com.cordiact.core.file.WorkspaceFilePage
import com.cordiact.core.security.EffectiveSecurityProfile
import com.cordiact.core.security.Principal
import com.cordiact.core.security.SecurityContext
import com.cordiact.interaction.InteractionContext
import com.cordiact.interaction.InteractionModelSubmitter
import com.cordiact.interaction.InMemoryFillValueStore
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.SessionManagerService
import com.cordiact.app.plugin.AndroidExtensionPackageStore
import com.cordiact.model.providers.ConversationTurnService
import org.junit.Assert.assertThrows
import com.cordiact.core.sandbox.SandboxLaunchRequest
import com.cordiact.core.sandbox.SandboxLimits
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BundledConversationPluginCatalogTest {
    private lateinit var context: Context
    private lateinit var lifecycleStore: AndroidPluginLifecycleStore
    private lateinit var conversationStore: AndroidConversationSessionStore
    private lateinit var manager: PluginLifecycleManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(LIFECYCLE_DB)
        context.deleteDatabase(CONVERSATION_DB)
        lifecycleStore = AndroidPluginLifecycleStore(context, LIFECYCLE_DB)
        conversationStore = AndroidConversationSessionStore(context, CONVERSATION_DB)
        val storage = AndroidPluginStorage(context)
        val ledger = AndroidPluginResourceLedger(lifecycleStore, emptyMap())
        val runtime = AndroidPluginRuntimeResources(storage, ledger, lifecycleStore)
        manager = PluginLifecycleManager(
            lifecycleStore,
            runtime,
            lifecycleStore,
            object : PluginOwnedData { override fun eraseAll(id: String) = Unit },
            BundledConversationPluginCatalog.verifier,
        )
    }

    @After
    fun tearDown() {
        lifecycleStore.close()
        conversationStore.close()
        context.deleteDatabase(LIFECYCLE_DB)
        context.deleteDatabase(CONVERSATION_DB)
    }

    @Test
    fun nativeFileBackendAndTitleAreUsedThroughAppConsumers() {
        val providerFile = WorkspaceFileEntry("provided.txt", false, 5, "rev")
        val backend = object : WorkspaceFileBackend {
            override fun list(root: java.io.File, relativeDirectory: String, cursor: String?, limit: Int): WorkspaceFilePage =
                WorkspaceFilePage(listOf(providerFile), null)

            override fun read(root: java.io.File, relativePath: String, offset: Long, maxBytes: Int): WorkspaceFileContent {
                assertEquals("provided.txt", relativePath)
                return WorkspaceFileContent("entry".encodeToByteArray(), "rev")
            }
            override fun write(root: java.io.File, relativePath: String, bytes: ByteArray, expectedRevision: String?) = error("Unexpected write")
            override fun delete(root: java.io.File, relativePath: String, expectedRevision: String) = error("Unexpected delete")
            override fun move(root: java.io.File, sourceRelativePath: String, destinationRelativePath: String, expectedRevision: String) =
                error("Unexpected move")
        }
        val titles = com.cordiact.core.conversation.SessionTitleProvider { "Native title" }
        val replacementStore = AndroidConversationSessionStore(context, CONVERSATION_DB, titleProvider = titles)
        replacementStore.use { store ->
            val catalog = BundledConversationPlugins.create(store, context.noBackupFilesDir, fileBackend = backend)
            val plugins = catalog.create(
                stateLookup = object : ToolPluginStateLookup {
                    override fun state(pluginId: String) = manager.get(pluginId)?.state
                },
                capabilityGate = com.cordiact.core.tool.ToolCapabilityGate { _, _ -> true },
            )
            plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
            val workspace = catalog.workspaceManager.create("Injected file workspace")
            val sessions = plugins.filterIsInstance<SessionManagerService>().single()
            val session = sessions.createSession(workspace.id, "Session")
            sessions.appendMessage(session.id, com.cordiact.core.conversation.MessageRole.USER, "original")
            sessions.updateFirstUserTitleFromOriginal(session.id, "original")
            assertEquals("Native title", store.get(session.id)?.title)
            assertEquals(listOf("provided.txt"),
                catalog.interactionDirectory.children(InteractionContext(session.id, workspace.id), workspace.id).map { it.label })
            val security = SecurityContext(workspace.id, session.id, "run", "turn", "call", listOf(Principal("main")),
                EffectiveSecurityProfile.fullAccess(workspace.id))
            val result = catalog.toolManagerService.invoke(ToolInvocationContext(workspace.id, sessionId = session.id, securityContext = security),
                "workspace.files.list", ToolArguments())
            val entries = result.values["entries"] as ToolValue.ArrayValue
            val file = entries.values.single() as ToolValue.ObjectValue
            assertEquals(ToolValue.StringValue("provided.txt"), file.values["name"])

            val activation = ToolActivationContext(workspace.id, sessionId = session.id)
            val search = catalog.toolManagerService.resolveForTurn(activation).single {
                it.descriptor.id == DEVELOPMENT_SEARCH_TOOL_ID
            }
            val invocation = ToolInvocationContext(workspace.id, sessionId = session.id, securityContext = security,
                toolRegistrations = mapOf(DEVELOPMENT_SEARCH_TOOL_ID to requireNotNull(search.registration)))
            val message = AndroidToolDispatcher(catalog.toolManagerService).dispatch(invocation,
                ModelToolCall("search", DEVELOPMENT_SEARCH_TOOL_ID, """{"query":"entry"}"""))
            assertEquals(true, message.toolSuccess)
            assertTrue(message.content.orEmpty().startsWith("<untrusted_external_content"))
            assertTrue(message.content.orEmpty().contains("provided.txt"))
        }
    }

    @Test
    fun developmentToolsUseTheSelectedDirectoryAndRejectRevokedRegistrations() {
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir)
        val plugins = catalog.create(stateLookup = object : ToolPluginStateLookup {
            override fun state(pluginId: String) = manager.get(pluginId)?.state
        })
        plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
        val workspace = catalog.workspaceManager.create("Development project workspace").id
        val sessions = plugins.filterIsInstance<SessionManagerService>().single()
        val session = sessions.createSession(workspace, "Project").id
        catalog.fileManager.write(workspace, "outside.txt", "needle outside".encodeToByteArray())
        catalog.fileManager.write(workspace, "p/root.kt", "needle at root".encodeToByteArray())
        catalog.fileManager.write(workspace, "p/src/item.kt", "needle here".encodeToByteArray())
        catalog.fileManager.write(workspace, "AGENTS.md", "workspace instruction".encodeToByteArray())
        catalog.fileManager.write(workspace, "p/AGENTS.md", "root instruction".encodeToByteArray())
        catalog.fileManager.write(workspace, "p/src/AGENTS.md", "nested instruction".encodeToByteArray())
        val project = requireNotNull(catalog.workspaceProjects.replace(workspace, null, "p"))
        val selection = catalog.sessionProjects.bind(workspace, session, null, project.id, "src", trustInstructions = false)
        val security = SecurityContext(workspace, session, "run", "turn", "call", listOf(Principal("main")),
            EffectiveSecurityProfile.fullAccess(workspace))
        val invocation = ToolInvocationContext(workspace, sessionId = session, securityContext = security, projectSelection = selection)
        fun call(id: String, vararg args: Pair<String, String>) =
            catalog.toolManagerService.invoke(invocation, id, ToolArguments(args.toMap().mapValues { ToolValue.StringValue(it.value) })).values
        fun paths(result: Map<String, ToolValue>, key: String) = (result.getValue(key) as ToolValue.ArrayValue).values.map {
            ((it as ToolValue.ObjectValue).values.getValue("path") as ToolValue.StringValue).value
        }
        assertEquals(listOf("src/item.kt"), paths(call(DEVELOPMENT_SEARCH_TOOL_ID, "query" to "needle"), "matches"))
        assertEquals(listOf("root.kt", "src/item.kt"),
            paths(call(DEVELOPMENT_SEARCH_TOOL_ID, "query" to "needle", "directory" to "."), "matches"))
        assertEquals(listOf("AGENTS.md", "src/AGENTS.md"), paths(call(DEVELOPMENT_INSTRUCTIONS_TOOL_ID), "instructions"))
        assertEquals(ToolValue.ArrayValue(listOf(ToolValue.StringValue("needle at root"))),
            call(DEVELOPMENT_READ_TOOL_ID, "path" to "root.kt").getValue("lines"))
        val outside = call(DEVELOPMENT_READ_TOOL_ID, "path" to "../outside.txt").getValue("error") as ToolValue.ObjectValue
        assertEquals(ToolValue.StringValue("INVALID_ARGUMENT"), outside.values["code"])

        catalog.workspaceProjects.replace(workspace, project, null)
        val revoked = call(DEVELOPMENT_SEARCH_TOOL_ID, "query" to "needle").getValue("error") as ToolValue.ObjectValue
        assertEquals(ToolValue.StringValue("STALE"), revoked.values["code"])
    }

    @Test
    fun projectPatchToolsRequireOneExactApprovalAndPersistTheWriteReceipt() {
        val requests = mutableListOf<ApprovalRequest>()
        val approval = object : ApprovalGateway by DefaultApprovalGateway() {
            override fun requestApproval(request: ApprovalRequest, timeoutMillis: Long): ApprovalDecision {
                requests += request
                return ApprovalDecision(approved = true)
            }
        }
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir)
        val plugins = catalog.create(approvalGateway = approval, mayWriteProject = { true },
            stateLookup = { manager.get(it)?.state })
        plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
        val workspace = catalog.workspaceManager.create("Patch project").id
        val session = plugins.filterIsInstance<SessionManagerService>().single().createSession(workspace, "Patch").id
        val path = "project/file.kt"
        val revision = checkNotNull(catalog.fileManager.write(workspace, path, "val version = 1\n".encodeToByteArray()).revision)
        val project = checkNotNull(catalog.workspaceProjects.replace(workspace, null, "project"))
        val selection = catalog.sessionProjects.bind(workspace, session, null, project.id, ".", trustInstructions = false)
        val security = SecurityContext(workspace, session, "run", "turn", "call", listOf(Principal("main")),
            EffectiveSecurityProfile.fullAccess(workspace))
        val activation = ToolActivationContext(workspace, sessionId = session)
        val toolDefinitions = catalog.toolManagerService.resolveForTurn(activation)
            .associate { it.descriptor.id to checkNotNull(it.registration) }
        val context = ToolInvocationContext(workspace, sessionId = session, securityContext = security,
            projectSelection = selection, foregroundCurrent = { true }, toolRegistrations = toolDefinitions)
        fun invoke(tool: String, vararg args: Pair<String, String>) = catalog.toolManagerService.invoke(context, tool,
            ToolArguments(args.toMap().mapValues { ToolValue.StringValue(it.value) })).values

        assertFalse(WORKSPACE_WRITE_TOOL_ID in toolDefinitions)
        assertThrows(ToolManagerException::class.java) {
            invoke(WORKSPACE_WRITE_TOOL_ID, "path" to path, "text" to "bypass", "expectedRevision" to revision)
        }
        val prepared = invoke(PREPARE_PROJECT_PATCH_TOOL_ID, "path" to "file.kt", "revision" to revision,
            "oldText" to "version = 1", "newText" to "version = 2")
        assertEquals(ToolValue.StringValue("PREPARED"), prepared["state"])
        val id = (prepared.getValue("operationId") as ToolValue.StringValue).value
        assertEquals("val version = 1\n", catalog.fileManager.read(workspace, path).bytes.decodeToString())
        val applied = invoke(APPLY_PROJECT_PATCH_TOOL_ID, "operationId" to id)
        assertEquals(ToolValue.StringValue("APPLIED"), applied["state"])
        assertEquals("val version = 2\n", catalog.fileManager.read(workspace, path).bytes.decodeToString())
        assertEquals(applied, invoke(APPLY_PROJECT_PATCH_TOOL_ID, "operationId" to id))
        assertEquals(applied, invoke(PROJECT_PATCH_STATUS_TOOL_ID, "operationId" to id))
        assertEquals(ApprovalOwner(workspace, session), requests.single().owner)
        assertEquals("\"version = 1\"", requests.single().details["替换前"])
        assertEquals("\"version = 2\"", requests.single().details["替换后"])
        catalog.sessionProjects.detach(workspace, session, selection)
        val receipt = checkNotNull(catalog.projectPatches).recent(workspace, session).single()
        assertEquals(id, receipt.id)
        assertEquals(null, receipt.oldText)
        assertEquals(catalog.fileManager.read(workspace, path).revision, receipt.resultRevision)
    }

    @Test
    fun reviewCommandReadsAndSubmitsTheCurrentWorkspacePatch() {
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir)
        val plugins = catalog.create(stateLookup = object : ToolPluginStateLookup {
            override fun state(pluginId: String) = manager.get(pluginId)?.state
        })
        plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
        val workspace = catalog.workspaceManager.create("Code review workspace")
        val other = catalog.workspaceManager.create("Other review workspace")
        val session = plugins.filterIsInstance<SessionManagerService>().single().createSession(workspace.id, "Review")
        val path = "review.patch"
        val patch = """
            diff --git a/example.txt b/example.txt
            --- a/example.txt
            +++ b/example.txt
            @@ -1 +1 @@
            -old content
            +new content
        """.trimIndent().plus("\n").encodeToByteArray()
        val revision = catalog.fileManager.write(workspace.id, path, patch).revision
        val interaction = catalog.interactionService
        val model = ModelId("test", "fixture")
        var submissions = 0
        var expectedPath = path
        var expectedProjectId: String? = null
        interaction.attachModelSubmitter(InteractionModelSubmitter { envelope, selectedModel, _, onEvent ->
            submissions++
            val review = requireNotNull(envelope.codeReview)
            assertEquals(model, selectedModel)
            assertEquals(workspace.id, review.workspaceId)
            assertEquals(expectedPath, review.path)
            assertEquals(expectedProjectId, review.projectId)
            assertEquals(revision, review.revision)
            onEvent(ModelEvent.Completed())
            ModelCall {}
        })
        val context = InteractionContext(session.id, workspace.id)
        val command = interaction.prepare("/review $path", context)
        assertTrue(command.valid)
        assertTrue(interaction.dispatch(command, model) {}.modelTerminalEvent)
        val wrongWorkspace = interaction.prepare("/review $path", InteractionContext(session.id, other.id))
        assertThrows(IllegalStateException::class.java) { interaction.dispatch(wrongWorkspace, model) {} }
        assertThrows(IllegalArgumentException::class.java) {
            interaction.dispatch(interaction.prepare("/review ../outside.patch", context), model) {}
        }
        catalog.fileManager.write(workspace.id, "projects/example/$path", patch)
        catalog.fileManager.write(workspace.id, "projects/example/src/main.txt", "source".encodeToByteArray())
        catalog.fileManager.write(workspace.id, ".cordiact/agent.toml",
            "[project]\nroot = \"projects/example\"".encodeToByteArray())
        val projectCommand = interaction.prepare("/review --project $path", context)
        assertThrows(IllegalStateException::class.java) { interaction.dispatch(projectCommand, model) {} }

        val project = requireNotNull(catalog.workspaceProjects.replace(workspace.id, null, "projects/example"))
        assertEquals(project, AndroidWorkspaceProjectStore(conversationStore).get(workspace.id))
        assertEquals(null, catalog.workspaceProjects.current(other.id))
        expectedPath = "projects/example/$path"
        expectedProjectId = project.id
        assertTrue(interaction.dispatch(projectCommand, model) {}.modelTerminalEvent)
        assertThrows(IllegalArgumentException::class.java) {
            interaction.dispatch(interaction.prepare("/review --project ../../$path", context), model) {}
        }
        val revisions = catalog.sessionProjects.previewInstructions(workspace.id, session.id, project.id, "src")
            .map { ProjectInstructionRevision(it.path, it.revision, it.status) }
        val selection = catalog.sessionProjects.bind(workspace.id, session.id, null, project.id, "src",
            trustInstructions = true, approvedInstructions = revisions)
        catalog.fileManager.write(workspace.id, "projects/example/AGENTS.md", "changed rules".encodeToByteArray())
        assertFalse(catalog.sessionProjects.status(workspace.id, session.id).instructionsCurrent)
        // Both spellings use the project root and do not require the isolated review to trust its rules.
        assertTrue(interaction.dispatch(command, model) {}.modelTerminalEvent)
        assertTrue(interaction.dispatch(projectCommand, model) {}.modelTerminalEvent)

        catalog.workspaceProjects.replace(workspace.id, project, null)
        for (prepared in listOf(command, projectCommand)) {
            val stale = assertThrows(DevelopmentException::class.java) { interaction.dispatch(prepared, model) {} }
            assertEquals(DevelopmentException.Code.STALE, stale.code)
        }
        catalog.sessionProjects.detach(workspace.id, session.id, selection)
        assertThrows(IllegalStateException::class.java) { interaction.dispatch(projectCommand, model) {} }
        expectedPath = path
        expectedProjectId = null
        assertTrue(interaction.dispatch(command, model) {}.modelTerminalEvent)
        assertEquals(5, submissions)
    }

    @Test
    fun reviewPullRequestUsesPinnedEvidenceInAnIsolatedTurnThroughTheCatalog() {
        val repository = "octo-org/example"
        val base = "a".repeat(40)
        val head = "b".repeat(40)
        val url = "https://github.com/$repository/pull/42"
        val patch = """
            diff --git a/example.kt b/example.kt
            --- a/example.kt
            +++ b/example.kt
            @@ -1 +1 @@
            -private const val LIMIT = 10
            +private const val LIMIT = 0
        """.trimIndent() + "\n"
        val fetchedTargets = mutableListOf<String>()
        val source = PullRequestReviewSource { workspaceId, target, maxBytes ->
            val requestedRepository = "${target.owner}/${target.repository}"
            fetchedTargets += "$requestedRepository#${target.number}"
            assertEquals(8192, maxBytes)
            codeReviewPullRequestInput(workspaceId, requestedRepository, target.number, base, head, patch.encodeToByteArray(),
                maxBytes, expectedFileCount = 1, expectedAdditions = 1, expectedDeletions = 1)
        }
        val fills = InMemoryFillValueStore(mapOf("42" to "99", "target" to "--pr $url"))
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir, fillValues = fills,
            providerCredentialFor = { error("GitHub review must not use stored model credentials") })
        val plugins = catalog.create(stateLookup = { manager.get(it)?.state }, pullRequestReviews = source)
        plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
        val workspace = catalog.workspaceManager.create("PR review workspace").id
        val otherWorkspace = catalog.workspaceManager.create("Other PR review workspace").id
        val sessions = plugins.filterIsInstance<SessionManagerService>().single()
        val session = sessions.createSession(workspace, "PR review").id
        val interactionContext = InteractionContext(session, workspace)
        val previous = "private conversation fixture"
        val instruction = "private project instructions fixture"
        sessions.appendMessage(session, MessageRole.USER, previous)
        catalog.fileManager.write(workspace, "project/AGENTS.md", instruction.encodeToByteArray())
        catalog.fileManager.write(workspace, ".cordiact/agent.toml", "[review]\nmaxPatchBytes = 8192\n".encodeToByteArray())
        val project = requireNotNull(catalog.workspaceProjects.replace(workspace, null, "project"))
        val approved = catalog.sessionProjects.previewInstructions(workspace, session, project.id, ".")
            .map { ProjectInstructionRevision(it.path, it.revision, it.status) }
        catalog.sessionProjects.bind(workspace, session, null, project.id, ".", true, approved)

        val model = ModelId("fixture", "review")
        val requests = mutableListOf<ModelGenerationRequest>()
        val service = ConversationTurnService(sessions, object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()

            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                requests += request
                onEvent(ModelEvent.Delta("A finding on line 1"))
                onEvent(ModelEvent.Completed())
                return ModelCall {}
            }
        })
        val interaction = catalog.interactionService
        interaction.attachModelSubmitter(InteractionModelSubmitter { envelope, selected, parameters, onEvent ->
            service.submitCodeReview(envelope.context.sessionId, selected, envelope.originalText,
                requireNotNull(envelope.codeReview), parameters, onEvent)
        })

        for (input in listOf("/review --pr $url", "/审查 --pr $repository#42")) {
            val command = interaction.prepare(input, interactionContext)
            assertTrue(command.valid)
            assertTrue(interaction.dispatch(command, model) {}.modelTerminalEvent)
            catalog.workspaceProjects.replace(workspace, catalog.workspaceProjects.current(workspace), null)
        }
        for (input in listOf("/review --pr https://github.com.example.test/$repository/pull/42", "/review #target")) {
            assertThrows(IllegalArgumentException::class.java) {
                interaction.dispatch(interaction.prepare(input, interactionContext), model) {}
            }
        }
        assertThrows(IllegalStateException::class.java) {
            interaction.dispatch(interaction.prepare("/review --pr $url", InteractionContext(session, otherWorkspace)), model) {}
        }
        assertEquals(listOf("$repository#42", "$repository#42"), fetchedTargets)
        assertEquals(2, requests.size)
        for (request in requests) {
            assertEquals(model, request.model)
            assertTrue(request.tools.isEmpty())
            assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER), request.messages.map { it.role })
            assertTrue(request.messages.none { previous in it.content || instruction in it.content })
            val body = JSONObject(request.messages.last().content)
            assertEquals(patch, body.getString("patch"))
            assertEquals(url, body.getString("path"))
            assertEquals("github_pull_request", body.getString("source"))
            assertEquals(repository, body.getString("repository"))
            assertEquals(base, body.getString("base_commit"))
            assertEquals(head, body.getString("head_commit"))
        }
        val stored = sessions.messages(session)
        assertEquals(listOf(previous, "/review --pr $url", "A finding on line 1",
            "/审查 --pr $repository#42", "A finding on line 1"), stored.map { it.content })
        for (turn in stored.filter { it.content.startsWith('/') }) {
            val raw = requireNotNull(turn.metadataJson)
            val receipt = JSONObject(raw).getJSONObject("code_review")
            val restored = requireNotNull(CodeReviewSnapshot.restore(raw) as? PullRequestReviewEvidence)
            assertFalse(receipt.has("patch"))
            assertFalse(receipt.has("project_id"))
            assertEquals(repository, restored.repository)
            assertEquals(42, restored.number)
            assertEquals(base, restored.baseCommit)
            assertEquals(head, restored.headCommit)
            assertEquals(1, restored.fileCount)
        }
    }

    @Test
    fun reviewHostTaskUsesCurrentSessionBudgetAndPersistsOnlySnapshotAttribution() {
        val patch = "diff --git a/file.txt b/file.txt\n--- a/file.txt\n+++ b/file.txt\n@@ -1 +1 @@\n-before\n+after\n"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(patch.encodeToByteArray()).toHexString()
        val diff = HostTaskDiff("repository", "task", "a".repeat(40), digest, patch)
        var captures = 0
        var boundTo: InteractionContext? = null
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir)
        val plugins = catalog.create(stateLookup = { manager.get(it)?.state }, reviewHostTask = { workspace, session, limit, submit ->
            check(InteractionContext(session, workspace) == boundTo)
            assertEquals(4096, limit)
            captures++
            submit(codeReviewHostTaskInput(workspace, diff, limit))
        })
        plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
        val workspace = catalog.workspaceManager.create("Host review workspace").id
        val sessions = plugins.filterIsInstance<SessionManagerService>().single()
        val session = sessions.createSession(workspace, "Host review").id
        val interactionContext = InteractionContext(session, workspace)
        catalog.fileManager.write(workspace, ".cordiact/agent.toml", "[review]\nmaxPatchBytes = 4096\n".encodeToByteArray())
        sessions.appendMessage(session, MessageRole.USER, "Unrelated local history")
        val model = ModelId("fixture", "review")
        val interaction = catalog.interactionService
        val service = ConversationTurnService(sessions, object : ModelAdapterService {
            override fun models() = emptyList<ModelDescriptor>()
            override fun generate(request: ModelGenerationRequest, onEvent: (ModelEvent) -> Unit): ModelCall {
                assertEquals(model, request.model)
                assertTrue(request.tools.isEmpty())
                assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER), request.messages.map { it.role })
                assertFalse(request.messages.any { "Unrelated local history" in it.content })
                val evidence = JSONObject(request.messages.last().content)
                assertEquals(patch, evidence.getString("patch"))
                assertEquals("task", evidence.getString("run_id"))
                onEvent(ModelEvent.Delta("No actionable findings"))
                onEvent(ModelEvent.Completed())
                return ModelCall {}
            }
        })
        interaction.attachModelSubmitter(InteractionModelSubmitter { envelope, selected, parameters, onEvent ->
            service.submitCodeReview(envelope.context.sessionId, selected, envelope.originalText,
                requireNotNull(envelope.codeReview), parameters, onEvent)
        })
        val command = interaction.prepare("/review --host", interactionContext)
        assertThrows(IllegalStateException::class.java) { interaction.dispatch(command, model) {} }
        boundTo = interactionContext
        assertThrows(IllegalArgumentException::class.java) {
            interaction.dispatch(interaction.prepare("/review --host other-task", interactionContext), model) {}
        }
        assertTrue(interaction.dispatch(command, model) {}.modelTerminalEvent)
        assertEquals(1, captures)
        val row = sessions.messages(session).single { it.content == "/review --host" }
        val metadata = requireNotNull(row.metadataJson)
        assertFalse(JSONObject(metadata).getJSONObject("code_review").has("patch"))
        val snapshot = requireNotNull(CodeReviewSnapshot.restore(metadata) as? HostTaskReviewEvidence)
        assertEquals(diff.projectId, snapshot.projectId)
        assertEquals(diff.runId, snapshot.runId)
        assertEquals(diff.baseline, snapshot.baseCommit)
        assertEquals(diff.revision, snapshot.patchSha256)
    }

    @Test
    fun searchToolAndSettingsProbeFollowTheSameReplacement() {
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir)
        val plugins = catalog.create(
            stateLookup = object : ToolPluginStateLookup {
                override fun state(pluginId: String) = manager.get(pluginId)?.state
            },
            capabilityGate = com.cordiact.core.tool.ToolCapabilityGate { _, _ -> true },
        )
        plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
        val workspace = catalog.workspaceManager.create("Search backend workspace")
        val sessions = plugins.filterIsInstance<SessionManagerService>().single()
        val session = sessions.createSession(workspace.id, "Search session")
        val security = SecurityContext(workspace.id, session.id, "run", "turn", "call", listOf(Principal("main")),
            EffectiveSecurityProfile.fullAccess(workspace.id))
        val invocation = ToolInvocationContext(workspace.id, sessionId = session.id, securityContext = security)
        val registry = requireNotNull(catalog.searchRegistry)
        val kernel = catalog.pluginKernel
        val owner = com.cordiact.core.plugin.PluginInstanceId("pkg.fixture-search", workspace.id)
        val providerId = "pkg.fixture-search.sample"
        catalog.searchPolicyStore.save(workspace.id, com.cordiact.core.search.WorkspaceSearchPolicy(
            mode = com.cordiact.core.search.SearchMode.TOOL, searchProviderId = providerId, enabledProviders = setOf(providerId),
        ))
        for (title in listOf("First implementation", "Replacement implementation")) {
            kernel.register(owner, object : com.cordiact.core.plugin.ContextPlugin {
                override fun start(context: com.cordiact.core.plugin.PluginContext) {
                    registry.registerSearch(context, object : com.cordiact.core.search.SearchProvider {
                        override val id = providerId
                        override fun available() = true
                        override fun ready(route: com.cordiact.core.search.ModelRoute?) = true
                        override fun search(request: com.cordiact.core.search.SearchRequest, signal: com.cordiact.core.search.CancellationSignal) =
                            com.cordiact.core.search.SearchResult(content = title,
                                sources = listOf(com.cordiact.core.search.SearchSource("https://example.test", title)))
                    })
                }
            })
            kernel.enable(owner)
            val arguments = ToolArguments(mapOf("queries" to ToolValue.ArrayValue(listOf(ToolValue.StringValue("fixture")))))
            val result = catalog.toolManagerService.invoke(invocation, com.cordiact.core.search.SEARCH_TOOL_ID, arguments)
            assertEquals(ToolValue.StringValue(title), result.values["answer"])
            assertEquals(listOf(title), com.cordiact.app.experience.settings.testSelectedSearchProvider(
                registry, catalog.searchPolicyStore, catalog.searchUsageStore, workspace.id, providerId,
            ))
            kernel.unregister(owner)
            assertEquals(null, registry.searchProvider(providerId, workspace.id))
        }
    }

    @Test
    fun nativeStorageProviderBindsOneStoreToWorkspaceSessionAndAttachmentConsumers() {
        var opens = 0
        var attachmentBindings = 0
        val storage = object : ConversationStorage by conversationStore {
            override fun attachments(
                blobs: com.cordiact.core.attachment.AttachmentBlobStore,
                audit: com.cordiact.core.attachment.AttachmentAuditSink,
            ): ConversationAttachmentStorage {
                attachmentBindings++
                return conversationStore.attachments(blobs, audit)
            }
        }
        val catalog = BundledConversationPlugins.create(context, storageProvider = { _, _ ->
            opens++
            storage
        })
        val plugins = catalog.create(stateLookup = object : ToolPluginStateLookup {
            override fun state(pluginId: String) = manager.get(pluginId)?.state
        })
        plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
        val workspace = catalog.workspaceManager.create("Provider workspace")
        val sessions = plugins.filterIsInstance<SessionManagerService>().single()
        val session = sessions.createSession(workspace.id, "Provider session")
        sessions.appendMessage(session.id, com.cordiact.core.conversation.MessageRole.USER, "Persisted through the selected store")
        assertEquals(session.id, conversationStore.list(workspace.id).single().id)
        assertEquals("Persisted through the selected store", catalog.conversationStore.messages(session.id).single().content)
        assertTrue(storage === catalog.conversationStore)
        assertEquals(1, opens)
        assertEquals(1, attachmentBindings)
    }

    @Test
    fun providerConfigurationPersistsWithoutApiCredentials() {
        val preferencesName = "model_provider_config"
        context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE).edit().clear().commit()
        val store = AndroidModelProviderConfigStore(context)
        val provider = ModelProviderPresets.openAiResponses(
            models = listOf("custom-model"),
            providerId = "custom-provider",
            displayName = "Private gateway",
            endpoint = "https://models.example.test/v1/responses",
        )
        store.save(provider)

        assertEquals(listOf(provider), AndroidModelProviderConfigStore(context).load())
        val raw = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE).getString("providers_json", "")
        assertFalse(raw.orEmpty().contains("apiKey"))
        assertFalse(raw.orEmpty().contains("secret"))

        store.remove(provider.providerId)
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun firstConversationPluginsRegisterEnableAndRemainProtected() {
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir)
        val plugins = catalog.create(
            stateLookup = { pluginId ->
                if (pluginId == "core.workspace-manager") PluginState.ENABLED else null
            },
        )
        assertEquals(
            listOf("core.workspace-manager", "core.file-manager", "core.skill", "core.tool-manager", "core.search", "core.search.provider.tavily", "core.search.provider.brave", "core.model-adapter", "core.session-manager", "model.providers", "core.interaction", "pkg.core-quick-notes", "core.workbench-tabs", "core.tool-result-cards"),
            plugins.map { it.spec.id },
        )

        plugins.forEachIndexed { index, plugin ->
            if (index == 3) assertEquals(PluginState.ENABLED, manager.get("core.workspace-manager")?.state)
            assertEquals(PluginState.REGISTERED, manager.registerBundledSystem(plugin).state)
            assertEquals(PluginState.ENABLED, manager.enable(plugin.spec.id).state)
            assertEquals(PluginOrigin.BUNDLED_SYSTEM, manager.get(plugin.spec.id)?.origin)
        }

        val search = requireNotNull(catalog.searchRegistry)
        val originalTavily = requireNotNull(search.searchProvider("tavily"))
        val originalBrave = requireNotNull(search.searchProvider("brave"))
        manager.disable("core.search.provider.tavily")
        assertEquals(null, search.searchProvider("tavily"))
        assertTrue(!originalTavily.ready(null))
        assertTrue(search.searchProvider("brave") === originalBrave)
        manager.enable("core.search.provider.tavily")
        assertTrue(search.searchProvider("tavily") !== originalTavily)
        assertTrue(!originalTavily.available())

        val directory = catalog.workbenchTabs
        val original = directory.snapshot.value.visible("workspace", "session")
        assertEquals(listOf("cordiact.trace", "cordiact.artifacts", "cordiact.git-tree"), original.map { it.id })
        manager.disable("core.workbench-tabs")
        assertTrue(directory.snapshot.value.visible("workspace", "session").isEmpty())
        manager.enable("core.workbench-tabs")
        assertTrue(!directory.isCurrent(original.first(), "workspace", "session"))
        assertEquals(original.map { it.id }, directory.snapshot.value.visible("workspace", "session").map { it.id })
        val cards = catalog.toolResultCards
        val keys = cards.snapshot.value.keys.toList()
        assertEquals(setOf("extension.pkg.core-quick-notes.checklist", "core.subagent.list-children"), keys.map { it.toolId }.toSet())
        manager.disable("core.tool-result-cards")
        assertTrue(cards.snapshot.value.isEmpty())
        assertTrue(keys.all { cards.resolve(it) == null })
        manager.enable("core.tool-result-cards")
        assertTrue(keys.all { cards.resolve(it) != null })

        plugins.forEach { plugin ->
            try {
                manager.uninstall(plugin.spec.id)
                throw AssertionError("Expected bundled plugin to be protected")
            } catch (_: PluginLifecycleException) {
                assertEquals(PluginState.ENABLED, manager.get(plugin.spec.id)?.state)
            }
        }
    }

    @Test
    fun installedWorkspacePackageDispatchesThroughAppRegistriesAndWithdrawsAllContributions() {
        val catalog = BundledConversationPlugins.create(conversationStore, context.noBackupFilesDir)
        AndroidExtensionPackageStore(context).use { store ->
            val service = WorkspaceExtensionPackages(
                ExtensionPackageInstaller(store),
                { id -> catalog.workspaceManager.findSessionWorkspace(id)?.let { EffectiveSecurityProfile.fullAccess(id) } },
                runtime = catalog.workspacePackageRuntime(),
            )
            val plugins = catalog.create(stateLookup = object : ToolPluginStateLookup {
                override fun state(pluginId: String) = manager.get(pluginId)?.state
                override fun scopedState(pluginId: String, workspaceId: String, sessionId: String?) =
                    service.scopedOwnerState(pluginId, workspaceId, sessionId)
            })
            plugins.forEach { manager.registerBundledSystem(it); manager.enable(it.spec.id) }
            val workspace = catalog.workspaceManager.create("Plugin smoke")
            val other = catalog.workspaceManager.create("Other workspace")
            val sessions = plugins.filterIsInstance<SessionManagerService>().single()
            val session = sessions.createSession(workspace.id, "Plugins")
            val otherSession = sessions.createSession(other.id, "Other")
            val owner = InteractionContext(session.id, workspace.id)
            val toolId = "extension.pkg.checkpoint.message"
            val tools = catalog.toolManagerPlugin
            val interaction = catalog.interactionService
            interaction.attachModelSubmitter(InteractionModelSubmitter { _, _, _, _ -> error("Local command must not submit a model call") })
            fun bindings(sessionId: String, workspaceId: String) = tools.resolveForTurn(ToolActivationContext(workspaceId, sessionId = sessionId))
                .filter { it.descriptor.id == toolId }.associate { it.descriptor.id to requireNotNull(it.registration) }
            fun commands(ctx: InteractionContext) = interaction.commandCandidates(ctx).map { it.name }
            val page = service.openPage(workspace.id)
            service.resume(Any())
            val preview = page.preview("""
                {"schemaVersion":3,"id":"checkpoint","version":"1.0.0","title":"Checkpoint","description":"Test fixture",
                 "host":{"api":1,"minVersion":"0.1.0"},"capabilities":["tool.publish","command.publish","ui.settings.publish","ui.session-action.publish","ui.workbench-panel.publish"],
                 "tools":[{"name":"message","description":"Read fixture","kind":"static_text","text":"fixture tool output"}],
                 "commands":[{"name":"package-checkpoint","aliases":[],"description":"Show fixture","text":"fixture command output"}],
                 "client":{"settingsPage":{"title":"Checkpoint guide","description":"Local fixture"},
                           "workbenchPanel":{"title":"Checkpoint panel","description":"Local fixture"},
                           "sessionActions":[{"id":"insert","label":"Insert command","command":"package-checkpoint"}]}}
            """.trimIndent().byteInputStream())
            val installed = page.approveInstall(preview).commit() as ExtensionPackageChange.Applied
            assertFalse(installed.record.enableIntent)
            assertTrue(bindings(session.id, workspace.id).isEmpty())
            assertFalse("package-checkpoint" in commands(owner))
            val client = catalog.workspaceClientContributions
            val tabs = catalog.workbenchTabs
            val panelId = "pkg.checkpoint"
            assertTrue(tabs.snapshot.value.visible(workspace.id, session.id).none { it.id == panelId })
            assertTrue(client.snapshot.value.settingsPages(workspace.id).isEmpty())
            val enabled = page.approveEnable(installed.record, true).commit() as ExtensionPackageChange.Applied
            assertEquals("Checkpoint guide", client.snapshot.value.settingsPages(workspace.id).single().description.title)
            assertTrue(client.snapshot.value.settingsPages(other.id).isEmpty())
            val panel = tabs.snapshot.value.visible(workspace.id, session.id).single { it.id == panelId }
            assertEquals("Checkpoint panel", panel.content.title)
            assertTrue(tabs.snapshot.value.visible(other.id, otherSession.id).none { it.id == panelId })
            val offer = client.snapshot.value.sessionActions(owner).single()
            assertEquals("/package-checkpoint", client.draftInsertion(offer, owner, "", false))
            val context = ToolInvocationContext(workspace.id, sessionId = session.id,
                toolRegistrations = bindings(session.id, workspace.id),
                securityContext = SecurityContext(workspace.id, session.id, "run", "turn", "call", listOf(Principal("main")), EffectiveSecurityProfile.fullAccess(workspace.id)))
            assertEquals(ToolValue.StringValue("fixture tool output"), tools.invoke(context, toolId, ToolArguments()).values["text"])
            val command = interaction.prepare("/package-checkpoint", owner)
            assertTrue(command.valid)
            assertEquals("fixture command output", interaction.dispatch(command, ModelId("test", "fixture")) { }.message)
            val local = requireNotNull(interaction.prepareLocalCommand("/package-checkpoint", owner))
            assertEquals("fixture command output", interaction.dispatchLocalCommand(local).message)
            assertTrue(bindings(otherSession.id, other.id).isEmpty())
            assertFalse("package-checkpoint" in commands(InteractionContext(otherSession.id, other.id)))
            page.approveEnable(enabled.record, false).commit()
            assertTrue(client.snapshot.value.settingsPages(workspace.id).isEmpty())
            assertTrue(client.snapshot.value.sessionActions(owner).isEmpty())
            assertTrue(tabs.snapshot.value.visible(workspace.id, session.id).none { it.id == panelId })
            assertFalse(tabs.isCurrent(panel, workspace.id, session.id))
            assertEquals(null, client.draftInsertion(offer, owner, "", false))
            assertTrue(bindings(session.id, workspace.id).isEmpty())
            assertFalse("package-checkpoint" in commands(owner))
            assertThrows(ToolManagerException::class.java) { tools.invoke(context, toolId, ToolArguments()) }
            assertThrows(IllegalStateException::class.java) { interaction.dispatch(command, ModelId("test", "fixture")) { } }
            assertThrows(IllegalStateException::class.java) { interaction.dispatchLocalCommand(local) }
        }
    }

    @Test
    fun sandboxManagerIsRegisteredAsProtectedButLocalExecutionRemainsClosed() {
        val sandboxManager = BundledConversationPluginCatalog.createSandboxManager(context.applicationInfo.uid)
        assertEquals(PluginState.REGISTERED, manager.registerBundledSystem(sandboxManager).state)
        assertEquals(PluginState.ENABLED, manager.enable(sandboxManager.spec.id).state)
        val launch = SandboxLaunchRequest(
            plugin = com.cordiact.core.sandbox.BundledPluginIdentity("plugin.example", "1.0.0", "a".repeat(64)),
            workspaceId = "workspace-1",
            requestedCapabilities = emptySet(),
            limits = SandboxLimits(1_000, 1024, 1024, 1),
        )
        try {
            sandboxManager.launch(launch)
            throw AssertionError("Local runtime must stay closed until isolated service is implemented")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("verified APK-bundled"))
        }
        assertEquals(PluginState.ENABLED, manager.get(sandboxManager.spec.id)?.state)
    }

    @Test
    fun catalogRejectsAlteredBundledManifest() {
        val modelSpec = modelAdapterPluginSpec()
        assertTrue(BundledConversationPluginCatalog.verifier.isTrustedBundled(modelSpec))
        assertFalse(BundledConversationPluginCatalog.verifier.isTrustedBundled(modelSpec.copy(version = "99.0")))
        assertFalse(BundledConversationPluginCatalog.verifier.isTrustedBundled(modelSpec.copy(requestedCapabilities = setOf("android.shell"))))
        val untrusted = BundledPluginVerifier { false }
        assertFalse(untrusted.isTrustedBundled(modelSpec))
        assertTrue(BundledConversationPluginCatalog.verifier.isTrustedBundled(skillPluginSpec()))
        assertTrue(BundledConversationPluginCatalog.verifier.isTrustedBundled(workspaceManagerPluginSpec()))
        assertTrue(BundledConversationPluginCatalog.verifier.isTrustedBundled(sessionManagerPluginSpec()))
        assertTrue(BundledConversationPluginCatalog.verifier.isTrustedBundled(modelProviderRegistryPluginSpec()))
        assertTrue(BundledConversationPluginCatalog.verifier.isTrustedBundled(sandboxManagerPluginSpec()))
    }

    private companion object {
        const val LIFECYCLE_DB = "cordiact-system-plugin-lifecycle-test.db"
        const val CONVERSATION_DB = "cordiact-system-plugin-conversation-test.db"
    }
}
