package com.cordiact.app.experience.composer

import com.cordiact.interaction.InputSyntax
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PromptEmphasisCompletionTest {
    @Test
    fun bareHashInsertsEditableTextAtTheCursor() {
        val draft = "请先读需求。\n#\n再补充验证步骤。"
        val cursor = draft.indexOf('#') + 1
        val target = checkNotNull(InputSyntax.completionTarget(draft, cursor))
        val candidate = checkNotNull(emphasisCompletion(target))

        assertEquals("标为重点", candidate.label)
        assertEquals("请先读需求。\n重点: \n再补充验证步骤。",
            draft.replaceRange(target.start, target.endExclusive, candidate.insertText))
    }

    @Test
    fun emphasisDoesNotReplaceSnippetNamesOrOtherTriggers() {
        for ((draft, cursor) in listOf("#VERIFY" to 1, "#VER" to 4, "#{VERIFY}" to 8, "/help" to 5, "@file" to 5)) {
            val target = checkNotNull(InputSyntax.completionTarget(draft, cursor))
            assertNull(emphasisCompletion(target))
        }
    }
}
