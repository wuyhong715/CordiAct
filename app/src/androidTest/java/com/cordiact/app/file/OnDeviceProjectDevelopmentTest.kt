package com.cordiact.app.file

import android.content.res.AssetManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.app.conversation.AndroidConversationSessionStore
import com.cordiact.app.conversation.BundledConversationPlugins
import com.cordiact.core.action.ApprovalDecision
import com.cordiact.core.action.ApprovalGateway
import com.cordiact.core.action.ApprovalOwner
import com.cordiact.core.action.ApprovalRequest
import com.cordiact.core.conversation.SessionManagerService
import com.cordiact.core.development.ChangeSetState
import com.cordiact.core.development.ProjectDirectoryEntry
import com.cordiact.core.development.ProjectDirectorySource
import com.cordiact.core.development.ProjectTaskState
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.security.EffectiveSecurityProfile
import com.cordiact.core.security.Principal
import com.cordiact.core.security.SecurityContext
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OnDeviceProjectDevelopmentTest {
    @Test
    fun importedProjectFailsThenPassesAfterApprovedBatchAndRetainsExportAfterReopen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "project-development-test").toFile()
        val privateRoot = File(root, "data")
        val databasePath = File(root, "conversations.sqlite").absolutePath
        val approvals = RecordingApproval()
        val source = SampleProject(instrumentation.context.assets)
        try {
            val result = AndroidConversationSessionStore(context, databasePath).use { storage ->
                val catalog = BundledConversationPlugins.create(storage, privateRoot, context = context)
                catalog.withDevelopmentPlugins(approvals) { sessions ->
                    val workspace = catalog.workspaceManager.create("On-device project development")
                    val project = catalog.projectImports.importDirectory(workspace.id, null, source)
                    val session = sessions.createSession(workspace.id, "Fix cart")
                    val selection = catalog.sessionProjects.bind(workspace.id, session.id, null, project.id, ".", false)
                    val registrations = catalog.toolManagerPlugin.resolveForTurn(
                        ToolActivationContext(workspace.id, sessionId = session.id),
                    ).associate { it.descriptor.id to requireNotNull(it.registration) }
                    val owner = ApprovalOwner(workspace.id, session.id)
                    var foreground = false
                    fun tool(name: String, vararg args: Pair<String, ToolValue>): ToolResult =
                        catalog.toolManagerPlugin.invoke(
                            ToolInvocationContext(
                                workspace.id, sessionId = session.id, projectSelection = selection,
                                toolRegistrations = registrations, foregroundCurrent = { foreground },
                                securityContext = SecurityContext(
                                    workspace.id, session.id, "run", "turn", name,
                                    listOf(Principal("main")), EffectiveSecurityProfile.workspaceOnly(workspace.id),
                                ),
                            ),
                            "workspace.development.$name",
                            ToolArguments(mapOf(*args)),
                        ).also { check("error" !in it.values || name == "verify_javascript") { it.values.toString() } }

                    val paths = listOf("src/cart.js", "src/subtotal.js")
                    val authorization = arrayOf(
                        "paths" to ToolValue.ArrayValue(paths.map(::str)),
                        "applications" to ToolValue.NumberValue(1.0),
                        "plan" to str("Fix quantity calculations and skip the empty cart fee"),
                        "verificationEntry" to str("test.js"),
                    )
                    assertEquals("NOT_AUTHORIZED", tool("authorize_project_task", *authorization).values.text("status"))
                    assertTrue(approvals.requests.isEmpty())
                    foreground = true
                    val task = tool("authorize_project_task", *authorization).values.text("taskId")
                    assertEquals(owner, approvals.requests.single().owner)
                    assertEquals("test.js", approvals.requests.single().details["验证入口"])

                    val before = tool("verify_javascript", "entry" to str("test.js"), "taskId" to str(task))
                    assertVerification(before, "FAILED", project.id, false)

                    val replacements = listOf(
                        "subtotal(items) + 2" to "subtotal(items) + (items.length > 0 ? 2 : 0)",
                        "sum + item.unitPrice" to "sum + item.unitPrice * item.quantity",
                    )
                    val edits = paths.zip(replacements).associate { (path, replacement) ->
                        val revision = tool("read_lines", "path" to str(path)).values.text("revision")
                        path to ToolValue.ObjectValue(mapOf(
                            "revision" to str(revision),
                            "oldText" to str(replacement.first),
                            "newText" to str(replacement.second),
                        ))
                    }
                    val prepared = tool("prepare_change_set", "edits" to ToolValue.ObjectValue(edits))
                    assertEquals("PREPARED", prepared.values.text("state"))
                    for (path in paths) assertTrue(prepared.values.text("diff").contains("diff --git a/$path b/$path"))
                    val change = prepared.values.text("changeId")
                    val applied = tool("apply_change_set", "changeId" to str(change), "taskId" to str(task))
                    assertEquals("APPLIED", applied.values.text("state"))
                    assertEquals(1, approvals.requests.size)

                    val after = tool("verify_javascript", "entry" to str("test.js"), "taskId" to str(task))
                    assertVerification(after, "PASSED", project.id, true)
                    assertNotEquals(before.metadata.text("revision"), after.metadata.text("revision"))
                    val patch = catalog.projectImports.exportChanges(project).decodeToString()
                    for (path in paths) {
                        assertTrue(patch.contains("diff --git a/$path b/$path"))
                    }
                    assertTrue(patch.contains("+exports.total = items => subtotal(items) + (items.length > 0 ? 2 : 0);"))
                    assertTrue(patch.contains("+exports.subtotal = items => items.reduce((sum, item) => sum + item.unitPrice * item.quantity, 0);"))
                    assertTrue(source.openFile(paths.first()).bufferedReader().use { it.readText() }.contains("subtotal(items) + 2"))
                    Receipt(workspace.id, session.id, change, task, after.metadata.text("revision"), patch)
                }
            }
            AndroidConversationSessionStore(context, databasePath).use { storage ->
                val catalog = BundledConversationPlugins.create(storage, privateRoot, context = context)
                catalog.withDevelopmentPlugins(approvals) {
                    val selection = requireNotNull(catalog.sessionProjects.currentSelection(result.workspaceId, result.sessionId))
                    val status = requireNotNull(catalog.projectChangeSets).developmentStatus(selection)
                    val task = requireNotNull(status.task)
                    assertEquals(result.taskId, task.id)
                    assertEquals(ProjectTaskState.PAUSED, task.state)
                    assertEquals(0, task.applicationsRemaining)
                    assertEquals(result.revision, task.latestVerification?.revision)
                    assertEquals(ChangeSetState.APPLIED, status.changes.single { it.id == result.changeId }.state)
                    val project = requireNotNull(catalog.workspaceProjects.current(result.workspaceId))
                    assertEquals(result.patch, catalog.projectImports.exportChanges(project).decodeToString())
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun <T> BundledConversationPlugins.withDevelopmentPlugins(
        approvals: RecordingApproval,
        run: (SessionManagerService) -> T,
    ): T {
        val active = mutableSetOf<String>()
        val plugins = create(
            approvalGateway = approvals,
            stateLookup = { id -> PluginState.ENABLED.takeIf { id in active } },
            mayWriteProject = { it.source == com.cordiact.core.security.InvocationSource.MAIN_AGENT },
        )
        try {
            plugins.forEach { plugin -> plugin.onRegister(); plugin.onEnable(); active += plugin.spec.id }
            return run(plugins.filterIsInstance<SessionManagerService>().single())
        } finally {
            plugins.asReversed().filter { it.spec.id in active }.forEach { it.onDisable() }
        }
    }

    private fun assertVerification(report: ToolResult, status: String, projectId: String, passed: Boolean) {
        assertEquals(status, report.values.text("status"))
        assertEquals(status, report.metadata.text("status"))
        assertEquals("test.js", report.metadata.text("entry"))
        assertEquals(projectId, report.metadata.text("projectId"))
        assertTrue(report.metadata.text("revision").matches(Regex("[0-9a-f]{64}")))
        val cases = (report.metadata.getValue("cases") as ToolValue.ArrayValue).values
        assertEquals(2, cases.size)
        assertTrue(cases.all { (it as ToolValue.ObjectValue).values["passed"] == ToolValue.BooleanValue(passed) })
    }

    private fun str(value: String) = ToolValue.StringValue(value)

    private fun Map<String, ToolValue>.text(key: String) = (getValue(key) as ToolValue.StringValue).value

    private data class Receipt(
        val workspaceId: String, val sessionId: String, val changeId: String, val taskId: String, val revision: String, val patch: String,
    )

    private class RecordingApproval : ApprovalGateway {
        val requests = mutableListOf<ApprovalRequest>()

        override fun requestApproval(request: ApprovalRequest, timeoutMillis: Long): ApprovalDecision {
            requests += request
            return ApprovalDecision(approved = request.isCurrent?.invoke() == true)
        }

        override fun respond(requestId: String, decision: ApprovalDecision) = error("Test approval is synchronous")
        override fun pendingRequests(): List<ApprovalRequest> = emptyList()
        override fun clear() = Unit
    }

    private class SampleProject(private val assets: AssetManager) : ProjectDirectorySource {
        override val rootId = "fixture"
        override val rootName = "mobile-javascript-project"

        override fun forEachChild(directoryId: String, visit: (ProjectDirectoryEntry) -> Unit) {
            when (directoryId) {
                rootId -> {
                    visit(ProjectDirectoryEntry("src", "src", directory = true))
                    visit(ProjectDirectoryEntry("test.js", "test.js", directory = false))
                }
                "src" -> {
                    visit(ProjectDirectoryEntry("src/cart.js", "cart.js", directory = false))
                    visit(ProjectDirectoryEntry("src/subtotal.js", "subtotal.js", directory = false))
                }
                else -> error("Unknown fixture directory")
            }
        }

        override fun openFile(id: String) = assets.open(id)
    }
}
