package com.cordiact.app.plugin

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.app.conversation.AndroidConversationSessionStore
import com.cordiact.app.conversation.BundledConversationPlugins
import com.cordiact.app.sandbox.AndroidPackageScriptRuntime
import com.cordiact.core.conversation.SessionManagerService
import com.cordiact.core.development.ProjectDirectoryEntry
import com.cordiact.core.development.ProjectDirectorySource
import com.cordiact.core.plugin.ExtensionPackageChange
import com.cordiact.core.plugin.ExtensionPackageInstaller
import com.cordiact.core.plugin.PluginState
import com.cordiact.core.plugin.VerificationViewReport
import com.cordiact.core.plugin.WorkspaceExtensionPackages
import com.cordiact.core.plugin.WorkspacePackageRuntime
import com.cordiact.core.security.EffectiveSecurityProfile
import com.cordiact.core.security.Principal
import com.cordiact.core.security.SecurityContext
import com.cordiact.core.tool.ToolActivationContext
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolManagerException
import com.cordiact.core.tool.ToolPluginStateLookup
import com.cordiact.core.tool.ToolValue
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SdkVerificationPluginAcceptanceTest {
    @Test
    fun publicSdkPackageRunsStatefulToolRendersVerificationAndWithdrawsOnDisable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "sdk-verification-plugin").toFile()
        val packageContext = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getNoBackupFilesDir() = File(root, "no_backup")
        }
        val active = mutableSetOf<String>()
        try {
            AndroidConversationSessionStore(context, File(root, "conversations.sqlite").absolutePath).use { storage ->
                AndroidExtensionPackageStore(packageContext).use { packageStore ->
                    val catalog = BundledConversationPlugins.create(storage, File(root, "workspace"))
                    val packageService = WorkspaceExtensionPackages(
                        ExtensionPackageInstaller(packageStore),
                        { id -> catalog.workspaceManager.findSessionWorkspace(id)?.let { EffectiveSecurityProfile.fullAccess(id) } },
                        runtime = catalog.workspacePackageRuntime(AndroidPackageScriptRuntime(context)),
                    )
                    val plugins = catalog.create(stateLookup = object : ToolPluginStateLookup {
                        override fun state(pluginId: String) = PluginState.ENABLED.takeIf { pluginId in active }
                        override fun scopedState(pluginId: String, workspaceId: String, sessionId: String?) =
                            if (pluginId == "pkg.test-report") packageService.scopedOwnerState(pluginId, workspaceId, sessionId)
                            else state(pluginId)
                    })
                    plugins.forEach { it.onRegister(); it.onEnable(); active += it.spec.id }
                    val workspace = catalog.workspaceManager.create("SDK package verification")
                    val sessions = plugins.filterIsInstance<SessionManagerService>().single()
                    val session = sessions.createSession(workspace.id, "SDK verification")
                    val source = FixtureSource(InstrumentationRegistry.getInstrumentation().context.assets)
                    val project = catalog.projectImports.importDirectory(workspace.id, null, source)
                    val selection = catalog.sessionProjects.bind(workspace.id, session.id, null, project.id, ".", false)
                    val foreground = Any()
                    packageService.resume(foreground)
                    try {
                        val page = packageService.openPage(workspace.id)
                        val installed = (page.approveInstall(page.preview(
                            InstrumentationRegistry.getInstrumentation().context.assets.open("sdk-test-report.json"),
                        )).commit() as ExtensionPackageChange.Applied).record
                        val enabled = (page.approveEnable(installed, true).commit() as ExtensionPackageChange.Applied).record
                        assertEquals("test-report", enabled.manifest.id)
                        assertEquals("1.0.0", enabled.manifest.version)
                        assertEquals(WorkspacePackageRuntime.Status.ACTIVE, page.status(enabled))

                        val toolId = "extension.pkg.test-report.record-note"
                        val registration = catalog.toolManagerPlugin.resolveForTurn(
                            ToolActivationContext(workspace.id, sessionId = session.id),
                        ).single { it.descriptor.id == toolId }.registration!!
                        val invocation = ToolInvocationContext(
                            workspace.id, sessionId = session.id, projectSelection = selection,
                            toolRegistrations = mapOf(toolId to registration),
                            securityContext = SecurityContext(
                                workspace.id, session.id, "run", "turn", "tool",
                                listOf(Principal("main")), EffectiveSecurityProfile.fullAccess(workspace.id),
                            ),
                        )
                        fun call(text: String) = catalog.toolManagerPlugin.invoke(
                            invocation, toolId, ToolArguments(mapOf("text" to ToolValue.StringValue(text))),
                        ).values.getValue("text") as ToolValue.StringValue
                        assertEquals("Note 1: first", call("first").value)
                        assertEquals("Note 2: second", call("second").value)

                        val view = catalog.workspaceClientContributions.snapshot.value.verificationViews(workspace.id)
                            .single { it.ownerPluginId == "pkg.test-report" }
                        val report = VerificationViewReport(
                            "FAILED", "fixture-revision", "test.js",
                            listOf(
                                com.cordiact.core.plugin.VerificationViewCase("first", true),
                                com.cordiact.core.plugin.VerificationViewCase("second", false),
                            ), project.id,
                        )
                        val initial = view.render(report, "", null)
                        assertEquals(listOf("Fail · second"), initial.lines)
                        val expanded = view.render(report, initial.state, "toggle-cases")
                        assertEquals(listOf("Pass · first", "Fail · second"), expanded.lines)
                        assertTrue(view.render(report, expanded.state, "view-source").openSource)
                        val sourceLines = catalog.sessionProjects.withExpected(workspace.id, session.id, selection) { boundProject ->
                            catalog.workspaceDevelopment.readLines(workspace.id, "test.js", 1, 20, null, requireNotNull(boundProject))
                        }
                        assertTrue(sourceLines.lines.first().contains("const { total }"))

                        val disabled = (page.approveEnable(enabled, false).commit() as ExtensionPackageChange.Applied).record
                        assertFalse(view.isCurrent())
                        assertEquals(WorkspacePackageRuntime.Status.INACTIVE, page.status(disabled))
                        assertTrue(catalog.workspaceClientContributions.snapshot.value.verificationViews(workspace.id).isEmpty())
                        assertThrowsAfterDisable(catalog, invocation, toolId)
                    } finally {
                        packageService.pause(foreground)
                    }
                    plugins.asReversed().forEach { it.onDisable() }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun assertThrowsAfterDisable(
        catalog: BundledConversationPlugins, invocation: ToolInvocationContext, toolId: String,
    ) {
        try {
            catalog.toolManagerPlugin.invoke(invocation, toolId, ToolArguments(mapOf("text" to ToolValue.StringValue("stale"))))
            fail("Expected disabled package tool to be rejected")
        } catch (failure: ToolManagerException) {
            assertEquals(ToolManagerException.Code.TOOL_NOT_REGISTERED, failure.code)
        }
    }

    private class FixtureSource(private val assets: android.content.res.AssetManager) : ProjectDirectorySource {
        override val rootId = "fixture"
        override val rootName = "sdk-test-project"
        override fun forEachChild(directoryId: String, visit: (ProjectDirectoryEntry) -> Unit) {
            if (directoryId == rootId) visit(ProjectDirectoryEntry("test", "test.js", false))
        }
        override fun openFile(id: String) = assets.open("test.js")
    }
}
