package com.cordiact.app.experience

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cordiact.app.experience.model.StoredMessage
import com.cordiact.app.experience.model.restoreTranscript
import com.cordiact.core.development.CodeReviewSource
import com.cordiact.core.development.PullRequestReviewEvidence
import com.cordiact.core.development.codeReviewPullRequestInput
import java.security.MessageDigest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PullRequestReviewDetailsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reopenedReviewDisplaysThePinnedPullRequestAndItsFullRevisions() {
        val repository = "octo/example"
        val number = 42
        val base = "0123456789abcdef0123456789abcdef01234567"
        val head = "fedcba9876543210fedcba9876543210fedcba98"
        val patch = """
            diff --git a/example.txt b/example.txt
            --- a/example.txt
            +++ b/example.txt
            @@ -1 +1 @@
            -old content
            +new content
        """.trimIndent().plus("\n").encodeToByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(patch).toHexString()
        val metadata = codeReviewPullRequestInput("workspace", repository, number, base, head, patch,
            CodeReviewSource.DEFAULT_PATCH_BYTES, expectedFileCount = 1, expectedAdditions = 1, expectedDeletions = 1).metadata()
        val receipt = requireNotNull(PullRequestReviewEvidence.restore(metadata))
        val turn = restoreTranscript(listOf(
            StoredMessage("request", "USER", "/review --pr $repository#$number", 1, pullRequestReview = receipt),
            StoredMessage("reply", "ASSISTANT", "No actionable findings.", 2),
        )).single()

        compose.setContent {
            MaterialTheme {
                Box(Modifier.padding(16.dp)) { TurnView(turn, onInspect = {}) }
            }
        }
        compose.onNodeWithText("审查快照 · $repository #$number").assertIsDisplayed().performClick()
        compose.onNodeWithText("GitHub PR 审查快照").assertIsDisplayed()
        compose.onNodeWithText("$repository #$number · 1 个文件").assertExists()
        compose.onNodeWithText("基准提交\n$base").assertExists()
        compose.onNodeWithText("变更提交\n$head").assertExists()
        compose.onNodeWithText("差异 SHA-256\n$digest").assertExists()
    }
}
