package com.cordiact.app.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cordiact.core.vault.WorkspaceEnvironmentValue
import com.cordiact.core.vault.parseWorkspaceEnvironmentTarget
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceEnvironmentStoreTest {
    @Test
    fun persistsEachWorkspaceIndependentlyAndRefusesStaleEdits() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val workspace = UUID.randomUUID().toString()
        val otherWorkspace = UUID.randomUUID().toString()
        val initial = AndroidWorkspaceEnvironment(context)
        try {
            val plain = WorkspaceEnvironmentValue.Plain("preview\ncanary")
            initial.update(workspace, "TARGET", null, plain)
            val entry = requireNotNull(initial.get(workspace, "TARGET"))

            val reopened = AndroidWorkspaceEnvironment(context)
            assertEquals(entry, reopened.get(workspace, "TARGET"))
            assertNull(reopened.get(otherWorkspace, "TARGET"))
            reopened.update(otherWorkspace, "TARGET", null, WorkspaceEnvironmentValue.Plain("other"))

            val alias = WorkspaceEnvironmentValue.CredentialAlias("fixture-credential", 7,
                parseWorkspaceEnvironmentTarget("https://workspace.example:8443/v1/check", "HEAD"))
            reopened.update(workspace, "TARGET", entry.revision, alias)
            assertTrue(runCatching { initial.update(workspace, "TARGET", entry.revision, null) }.isFailure)
            val current = requireNotNull(AndroidWorkspaceEnvironment(context).get(workspace, "TARGET"))
            assertNotEquals(entry.revision, current.revision)
            assertEquals(alias, current.value)
            assertEquals(WorkspaceEnvironmentValue.Plain("other"), reopened.get(otherWorkspace, "TARGET")?.value)
        } finally {
            for (scope in listOf(workspace, otherWorkspace)) {
                initial.get(scope, "TARGET")?.let { initial.update(scope, it.name, it.revision, null) }
            }
        }
    }
}
