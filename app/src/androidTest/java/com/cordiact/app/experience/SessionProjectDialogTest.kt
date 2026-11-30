package com.cordiact.app.experience

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cordiact.core.development.ProjectInstructionRevision
import com.cordiact.core.development.RepositoryInstruction
import com.cordiact.core.development.SessionProjectSelection
import com.cordiact.core.development.SessionProjectStatus
import com.cordiact.core.development.WorkspaceProjectBinding
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionProjectDialogTest {
    @get:Rule val compose = createComposeRule()

    private data class Binding(
        val previous: SessionProjectSelection?,
        val projectId: String,
        val cwd: String,
        val trust: Boolean,
        val revisions: List<ProjectInstructionRevision>?,
    )

    @Test fun staleSessionProjectCanBindCurrentRegistrationWithoutInheritingTrust() {
        val old = SessionProjectSelection("workspace", "session", "old", "archived", trustInstructions = true)
        val current = WorkspaceProjectBinding("workspace", "current", "projects/source")
        val request = AtomicReference<Binding>()
        compose.setContent {
            MaterialTheme {
                SessionProjectDialog(
                    editable = true,
                    read = { SessionProjectStatus(old, current, false, false) },
                    previewInstructions = { _, _ -> error("Untrusted binding needs no preview") },
                    bind = { previous, projectId, cwd, trust, revisions -> request.set(Binding(previous, projectId, cwd, trust, revisions)) },
                    detach = { error("Unexpected detach") },
                    onDismiss = {},
                )
            }
        }
        awaitText("绑定已失效 · 原工作目录 archived")
        compose.onNodeWithTag("session-project-cwd").performTextReplacement("src/main")
        compose.onNodeWithText("绑定项目").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { request.get() != null }
        assertEquals(Binding(old, current.id, "src/main", false, null), request.get())
    }

    @Test fun changedSessionInstructionsRequireNewConfirmationWithoutChangingPath() {
        val previous = SessionProjectSelection("workspace", "session", "current", ".", trustInstructions = true)
        val current = WorkspaceProjectBinding("workspace", "current", "projects/source")
        val instruction = RepositoryInstruction("AGENTS.md", "preview-1", "Run the focused check.", RepositoryInstruction.Status.AVAILABLE)
        val omitted = RepositoryInstruction("src/AGENTS.md", "preview-2", null, RepositoryInstruction.Status.TOTAL_LIMIT)
        val request = AtomicReference<Binding>()
        compose.setContent {
            MaterialTheme {
                SessionProjectDialog(
                    editable = true,
                    read = { SessionProjectStatus(previous, current, true, false) },
                    previewInstructions = { projectId, cwd ->
                        check(projectId == current.id && cwd == ".")
                        listOf(instruction, omitted)
                    },
                    bind = { selection, projectId, cwd, trust, revisions -> request.set(Binding(selection, projectId, cwd, trust, revisions)) },
                    detach = { error("Unexpected detach") },
                    onDismiss = {},
                )
            }
        }
        awaitText("预览项目指令")
        compose.onNodeWithText("预览项目指令").assertIsEnabled().performClick()
        awaitText("确认项目指令")
        compose.onNodeWithText("版本 preview-1").assertExists()
        compose.onNodeWithText("Run the focused check.").assertExists()
        compose.onNodeWithText("已跳过，超出指令总预算").assertExists()
        assertNull(request.get())
        compose.onNodeWithText("返回").performClick()
        assertNull(request.get())
        awaitText("预览项目指令")
        compose.onNodeWithText("预览项目指令").performClick()
        awaitText("确认并信任")
        compose.onNodeWithText("确认并信任").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { request.get() != null }
        assertEquals(Binding(previous, current.id, ".", true, listOf(
            ProjectInstructionRevision(instruction.path, instruction.revision, instruction.status),
            ProjectInstructionRevision(omitted.path, omitted.revision, omitted.status),
        )), request.get())
    }

    private fun awaitText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
