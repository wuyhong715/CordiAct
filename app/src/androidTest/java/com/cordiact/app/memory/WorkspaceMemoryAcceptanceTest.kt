package com.cordiact.app.memory

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.app.conversation.AndroidConversationSessionStore
import com.cordiact.app.experience.settings.MemorySessionDialog
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.ModelCall
import com.cordiact.core.conversation.ModelEvent
import com.cordiact.core.conversation.ModelId
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.conversation.SessionManagerPlugin
import com.cordiact.core.memory.DeviceConditions
import com.cordiact.core.tool.GrantedScope
import com.cordiact.core.tool.ToolArguments
import com.cordiact.core.tool.ToolInvocationContext
import com.cordiact.core.tool.ToolResult
import com.cordiact.core.tool.ToolValue
import com.cordiact.core.workspace.WorkspaceManagerPlugin
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceMemoryAcceptanceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun conversationControlsCanBeChangedIndependentlyFromTheDialog() = withFixture {
        memory.enable(a, true)
        val session = sessions.createSession(a).id
        compose.setContent {
            MaterialTheme { MemorySessionDialog(memory, a, session) {} }
        }
        val toggles = SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)
        compose.waitUntil(5_000L) { compose.onAllNodes(toggles).fetchSemanticsNodes().size == 2 }
        compose.onAllNodes(toggles)[0].performClick()
        compose.waitUntil(5_000L) { !memory.controls(a, session).read }
        assertTrue(memory.controls(a, session).contribute)
        compose.onAllNodes(toggles)[1].performClick()
        compose.waitUntil(5_000L) { !memory.controls(a, session).contribute }
        assertFalse(memory.controls(a, session).read)
    }

    @Test fun remembersAcrossSessionsAndKeepsWorkspacesSeparate() = withFixture {
        val legacy = File(workspaces.resolveRoot(a), "memory/MEMORY.md")
        check(legacy.parentFile!!.mkdirs())
        legacy.writeText("Legacy workspace instructions")
        val old = sessions.createSession(a)
        clock++
        memory.enable(a, true)
        memory.enable(b, true)
        assertFalse(legacy.exists())
        assertTrue(memory.legacyFiles(a).any { it.second == "Legacy workspace instructions" })

        sessions.appendMessage(old.id, MessageRole.USER, "legacy source")
        memory.turnCompleted(old.id)
        val first = contribute(a, "Use Gradle from the project root")
        clock += WorkspaceMemory.IDLE_MILLIS
        memory.run(a, device)
        assertEquals(setOf(first), memory.state(a).publishedEvidence.keys)

        val later = contribute(a, "Use Gradle for repeat project checks")
        clock += WorkspaceMemory.IDLE_MILLIS
        assertTrue(memory.run(a, device))
        val fresh = sessions.createSession(a).id
        val other = sessions.createSession(b).id
        assertTrue(memory.summary(a, fresh).orEmpty().contains("Gradle"))
        assertNull(memory.summary(b, other))
        assertNull(memory.summary(a, other))
        assertEquals(setOf(first, later), memory.state(a).publishedEvidence.keys)

        val projection = MemoryFileProjection(memory)
        val summary = projection.read(a, "memory/memory_summary.md", 0, 8192).bytes.decodeToString()
        assertTrue(summary.contains("Gradle"))
        assertFalse(projection.read(b, "memory/memory_summary.md", 0, 8192).bytes.decodeToString().contains("Gradle"))
        val tools = MemoryTools(memory, { _, _ -> false }, { "core.file-manager" })
        val arguments = ToolArguments(mapOf(
            "workspace" to ToolValue.StringValue(a), "path" to ToolValue.StringValue("memory/memory_summary.md"),
        ))
        val context = ToolInvocationContext(b, sessionId = other)
        assertTrue(runCatching { tools.authorize(context, "workspace.files.read_text", arguments) }.isFailure)
        val authorized = context.copy(grantedScopes = listOf(GrantedScope(a, "memory/")))
        tools.authorize(authorized, "workspace.files.read_text", arguments)
        assertTrue(tools.observe(authorized, "workspace.files.read_text", arguments,
            ToolResult(mapOf("text" to ToolValue.StringValue(summary)))))
        assertTrue(memory.controls(b, other).crossWorkspace)

        val draft = memory.state(a).skills.single()
        assertFalse(draft.approved)
        memory.reviewSkill(a, draft, draft.text, true)
        assertTrue(projection.read(a, "memory/skills/gradle/SKILL.md", 0, 8192).bytes.decodeToString().contains("Gradle"))
        memory.setControls(a, fresh, read = false, contribute = true)
        assertNull(memory.summary(a, fresh))
        val child = sessions.createChildSession(a, fresh, "Reader", SessionKind.SUBAGENT, 1).id
        assertFalse(memory.canRead(a, child))
        memory.setControls(a, later, read = true, contribute = false)
        assertNull(memory.summary(a, sessions.createSession(a).id))
        assertTrue(memory.state(a).skills.isEmpty())
        assertEquals(setOf(first), memory.state(a).publishedEvidence.keys)

        memory.clear(a)
        assertTrue(memory.state(a).publishedEvidence.isEmpty())
        assertTrue(sessions.messages(first).any { it.content.contains("Gradle") })
    }

    @Test fun crossWorkspaceObservationAndConcurrentClearBlockPublishing() = withFixture {
        memory.enable(a, true)
        val cross = contribute(a, "foreign notes")
        memory.observe(cross, external = false, crossWorkspace = true, content = "Do not import")
        val external = contribute(a, "external notes")
        memory.observe(external, external = true, crossWorkspace = false, content = "Remote result")
        clock += WorkspaceMemory.IDLE_MILLIS
        assertTrue(memory.run(a, device))
        assertTrue(memory.state(a).evidence.isEmpty())
        assertTrue(runCatching { memory.propose(a, cross, "remember", "", "foreign notes") }.isFailure)
        val clean = contribute(a, "remember workflow")
        memory.propose(a, clean, "remember", "", "Manually confirmed note")
        assertTrue(memory.state(a).notes.isEmpty())
        memory.resolveProposal(a, clean, memory.proposals(a, clean).single().id, true)
        assertEquals("Manually confirmed note", memory.state(a).notes.single().text)
        clock += WorkspaceMemory.IDLE_MILLIS
        onConsolidate = { memory.clear(a) }
        assertFalse(memory.run(a, device))
        assertTrue(memory.state(a).visibleEntries().isEmpty())
        assertTrue(memory.state(a).evidence.isEmpty())
    }

    private fun withFixture(test: Fixture.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "workspace-memory-test").toFile()
        try {
            AndroidConversationSessionStore(context, File(root, "conversations.sqlite").absolutePath).use { store ->
                val fixture = Fixture(context, root, store)
                fixture.memory.use { fixture.test() }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private class Fixture(
        context: android.content.Context,
        root: File,
        store: AndroidConversationSessionStore,
    ) {
        var clock = 100_000L
        var onConsolidate: (() -> Unit)? = null
        val workspaces = WorkspaceManagerPlugin(store, File(root, "workspaces"), clockMillis = { clock }).apply { onEnable() }
        val sessions = SessionManagerPlugin(store, workspaces, clockMillis = { clock }).apply { onEnable() }
        val a = workspaces.create("One").id
        val b = workspaces.create("Two").id
        val device = DeviceConditions(freeBytes = Long.MAX_VALUE)
        val memory = WorkspaceMemory(context, { workspaces }, { sessions }, { false }, { ModelId("fake", "memory") },
            { request, emit ->
                val text = if (request.sessionId.startsWith("workspace-memory-")) {
                    onConsolidate?.invoke()
                    val sources = JSONObject(request.messages.last().content).getJSONArray("sources")
                    if (sources.length() == 2) {
                        """{"entries":[{"id":"build","text":"Use Gradle","sources":["s1","s2"]}],"skills":[{"id":"gradle","text":"Run Gradle project checks.","sources":["s1","s2"]}]}"""
                    } else """{"entries":[{"id":"build","text":"Use Gradle","sources":["s1"]}],"skills":[]}"""
                } else """{"raw_memory":"Use Gradle for project checks","rollout_summary":"Gradle project checks"}"""
                emit(ModelEvent.Delta(text))
                emit(ModelEvent.Completed())
                ModelCall {}
            }, now = { clock }, enqueue = { _, _ -> }, databasePath = File(root, "memory.sqlite").absolutePath,
            archiveRoot = File(root, "archive"),
        )

        fun contribute(workspace: String, text: String): String {
            clock++
            val source = sessions.createSession(workspace)
            sessions.appendMessage(source.id, MessageRole.USER, text)
            memory.turnCompleted(source.id)
            return source.id
        }
    }
}
