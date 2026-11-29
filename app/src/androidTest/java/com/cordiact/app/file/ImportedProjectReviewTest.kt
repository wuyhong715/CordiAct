package com.cordiact.app.file

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.app.conversation.AndroidConversationSessionStore
import com.cordiact.app.conversation.BundledConversationPlugins
import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.SessionManagerService
import com.cordiact.core.development.CodeReviewInput
import com.cordiact.core.development.CodeReviewSnapshot
import com.cordiact.core.development.ImportedProjectReviewEvidence
import com.cordiact.core.development.ProjectDirectoryEntry
import com.cordiact.core.development.ProjectDirectorySource
import com.cordiact.core.file.WorkspaceFileException
import com.cordiact.core.plugin.PluginState
import com.cordiact.interaction.InteractionContext
import com.cordiact.interaction.InteractionModelSubmitter
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImportedProjectReviewTest {
    @Test
    fun importedWorkingCopyRetainsItsOwnBaselineAcrossRegistrationAndReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tempRoot = Files.createTempDirectory(context.cacheDir.toPath(), "project-import-test").toFile()
        val privateRoot = File(tempRoot, "data")
        val databasePath = File(tempRoot, "conversations.sqlite").absolutePath
        val unchanged = List(500) { index -> "// Fixture line for Android compatibility $index\n" }.joinToString("")
        val original = ("val version = 1\n" + unchanged).encodeToByteArray()
        val originalBytes = original.copyOf()
        val source = object : ProjectDirectorySource {
            override val rootId = "source"
            override val rootName = "fixture"

            override fun forEachChild(directoryId: String, visit: (ProjectDirectoryEntry) -> Unit) {
                when (directoryId) {
                    rootId -> {
                        visit(ProjectDirectoryEntry("src", "src", directory = true))
                        visit(ProjectDirectoryEntry("hidden", ".git", directory = true))
                    }
                    "src" -> visit(ProjectDirectoryEntry("file", "Version.kt", directory = false))
                    else -> error("Unexpected source subtree")
                }
            }

            override fun openFile(id: String) = original.inputStream().also { check(id == "file") }
        }

        try {
            val (workspaceId, firstBinding) = AndroidConversationSessionStore(context, databasePath).use { storage ->
                val catalog = BundledConversationPlugins.create(storage, privateRoot)
                val active = mutableSetOf<String>()
                val plugins = catalog.create(stateLookup = { id -> PluginState.ENABLED.takeIf { id in active } })
                try {
                    plugins.forEach { plugin -> plugin.onRegister(); plugin.onEnable(); active += plugin.spec.id }
                    val workspace = catalog.workspaceManager.create("Imported project")
                    val imported = catalog.projectImports.importDirectory(workspace.id, null, source)
                    val directory = File(catalog.workspaceManager.resolveRoot(workspace.id), imported.relativeRoot)
                    assertTrue(File(directory, ".cordiact-import-base").isDirectory)
                    assertFalse(File(directory, ".git").exists())
                    assertTrue(File(directory, ".cordiact-import-baseline").isFile)
                    assertEquals(listOf("src"), catalog.fileManager.list(workspace.id, imported.relativeRoot).entries.map { it.name })
                    for (hidden in listOf(".cordiact-import-base/src/Version.kt", ".cordiact-import-baseline")) {
                        val denied = assertThrows(WorkspaceFileException::class.java) {
                            catalog.fileManager.read(workspace.id, "${imported.relativeRoot}/$hidden")
                        }
                        assertEquals(WorkspaceFileException.Code.HIDDEN_PATH_NOT_ALLOWED, denied.code)
                    }
                    val path = "${imported.relativeRoot}/src/Version.kt"
                    val initial = catalog.fileManager.read(workspace.id, path)
                    assertArrayEquals(original, initial.bytes)
                    catalog.fileManager.write(workspace.id, path, ("val version = 2\n" + unchanged).encodeToByteArray(), initial.revision)
                    assertArrayEquals(original, File(directory, ".cordiact-import-base/src/Version.kt").readBytes())
                    workspace.id to imported
                } finally {
                    plugins.asReversed().forEach { it.onDisable() }
                }
            }

            AndroidConversationSessionStore(context, databasePath).use { storage ->
                val catalog = BundledConversationPlugins.create(storage, privateRoot)
                val active = mutableSetOf<String>()
                val plugins = catalog.create(stateLookup = { id -> PluginState.ENABLED.takeIf { id in active } })
                try {
                    plugins.forEach { plugin -> plugin.onRegister(); plugin.onEnable(); active += plugin.spec.id }
                    assertEquals(firstBinding, catalog.workspaceProjects.current(workspaceId))
                    catalog.workspaceProjects.replace(workspaceId, firstBinding, null)
                    val registered = requireNotNull(catalog.workspaceProjects.replace(workspaceId, null, firstBinding.relativeRoot))
                    assertNotEquals(firstBinding.id, registered.id)
                    val sessions = plugins.filterIsInstance<SessionManagerService>().single()
                    val session = sessions.createSession(workspaceId, "Review")
                    catalog.sessionProjects.bind(workspaceId, session.id, null, registered.id, ".", trustInstructions = false)
                    val interaction = catalog.interactionService
                    var submitted: CodeReviewInput? = null
                    interaction.attachModelSubmitter(InteractionModelSubmitter { envelope, _, _, events ->
                        submitted = requireNotNull(envelope.codeReview)
                        events(ModelEvent.Completed())
                        ModelCall {}
                    })
                    val prepared = interaction.prepare("/review --changes", InteractionContext(session.id, workspaceId))
                    assertTrue(prepared.valid)
                    assertTrue(interaction.dispatch(prepared, ModelId("test", "review")) {}.modelTerminalEvent)

                    val review = requireNotNull(submitted)
                    assertEquals(workspaceId, review.workspaceId)
                    assertEquals(registered.id, review.projectId)
                    val receipt = requireNotNull(CodeReviewSnapshot.restore(review.metadata()) as? ImportedProjectReviewEvidence)
                    assertEquals(registered.relativeRoot, receipt.path)
                    assertEquals(review.revision, receipt.patchSha256)
                    assertEquals(1, receipt.fileCount)
                    val patch = org.json.JSONObject(review.messages().last().content).getString("patch")
                    assertTrue(patch.contains("b/src/Version.kt"))
                    assertTrue(patch.contains("-val version = 1"))
                    assertTrue(patch.contains("+val version = 2"))
                    assertFalse(patch.contains(".cordiact-import-baseline"))
                    assertArrayEquals(originalBytes, source.openFile("file").use { it.readBytes() })
                } finally {
                    plugins.asReversed().forEach { it.onDisable() }
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
