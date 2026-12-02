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
}
