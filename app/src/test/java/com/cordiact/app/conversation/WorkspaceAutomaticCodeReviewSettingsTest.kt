package com.cordiact.app.conversation

import android.app.Application
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class WorkspaceAutomaticCodeReviewSettingsTest {
    @Test
    fun authorizationIsExplicitWorkspaceScopedAndRotatesAfterWithdrawal() {
        val context = RuntimeEnvironment.getApplication()
        val database = "automatic-review-settings.db"
        context.deleteDatabase(database)
        try {
            val first = AndroidConversationSessionStore(context, database).use { store ->
                store.ensureDefault(1L)
                store.createWorkspace("other", "Other",
                    "workspaces/${java.util.UUID.nameUUIDFromBytes("other".encodeToByteArray())}", 2L)
                val settings = WorkspaceAutomaticCodeReviewSettings(store)
                assertFalse(settings.enabled(DEFAULT_WORKSPACE_ID))
                settings.setEnabled(DEFAULT_WORKSPACE_ID, true)
                assertTrue(settings.enabled(DEFAULT_WORKSPACE_ID))
                assertNull(settings.authorization("other"))
                requireNotNull(settings.authorization(DEFAULT_WORKSPACE_ID))
            }
            AndroidConversationSessionStore(context, database).use { store ->
                val settings = WorkspaceAutomaticCodeReviewSettings(store)
                assertEquals(first, settings.authorization(DEFAULT_WORKSPACE_ID))
                settings.setEnabled(DEFAULT_WORKSPACE_ID, false)
                assertNull(settings.authorization(DEFAULT_WORKSPACE_ID))
                settings.setEnabled(DEFAULT_WORKSPACE_ID, true)
                assertNotEquals(first, requireNotNull(settings.authorization(DEFAULT_WORKSPACE_ID)))
                assertFalse(settings.enabled("other"))
            }
        } finally {
            context.deleteDatabase(database)
        }
    }
}
