package com.cordiact.core.composer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WorkbenchCommandTest {
    @Test
    fun parsesCommandsAndPreservesArguments() {
        assertEquals("tasks" to "", WorkbenchCommand.parse("/tasks"))
        assertEquals("tasks" to "stop abc123", WorkbenchCommand.parse("/tasks stop abc123"))
        assertEquals("plan" to "on", WorkbenchCommand.parse(" /plan on "))
        assertEquals("model" to "provider/model", WorkbenchCommand.parse("/model provider/model"))
    }

    @Test
    fun rejectsOrdinaryTextAndResolvesCaseInsensitiveVerbs() {
        assertNull(WorkbenchCommand.parse("status"))
        assertEquals(WorkbenchCommand.TASKS, WorkbenchCommand.fromVerb("TASKS"))
        assertNull(WorkbenchCommand.fromVerb("missing"))
    }

    @Test
    fun recognizesLegacyGoalDraftsWithEitherColonWithoutChangingOtherCommands() {
        assertEquals("目标" to "", WorkbenchCommand.parse("/目标"))
        for (prefix in listOf("/目标 ", "/目标:", "/目标：")) {
            assertEquals("目标" to "检查当前项目", WorkbenchCommand.parse("${prefix}检查当前项目"))
        }
        assertEquals("goal" to "检查当前项目", WorkbenchCommand.parse("/goal 检查当前项目"))
        assertNull(WorkbenchCommand.fromVerb("task"))
        assertNull(WorkbenchCommand.fromVerb("任务"))
        assertEquals("review:body" to "", WorkbenchCommand.parse("/review:body"))
    }
}
