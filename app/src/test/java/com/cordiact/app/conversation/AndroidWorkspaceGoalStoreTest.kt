package com.cordiact.app.conversation

import android.content.Context
import com.cordiact.core.goal.GoalState
import com.cordiact.core.goal.GoalTurnReference
import com.cordiact.core.goal.WorkspaceGoals
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidWorkspaceGoalStoreTest {
    private lateinit var context: Context
    private val database = "workspace-goals-test.db"
    private val owners = mutableMapOf("phone" to "work", "review" to "work", "other" to "personal")

    @Before fun prepare() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(database)
    }

    @After fun cleanup() {
        context.deleteDatabase(database)
    }

    @Test fun goalSurvivesRestartAndRequiresAnExplicitSessionLink() {
        val original = AndroidWorkspaceGoalStore(context, database).use { store ->
            service(store).create("work", "phone", "Verify reconnect before release")
        }
        AndroidWorkspaceGoalStore(context, database).use { store ->
            val goals = service(store)
            assertEquals(original, goals.activeForTurn("work", "phone"))
            assertNull(goals.activeForTurn("work", "review"))
            assertNull(goals.activeForTurn("work", "other"))
            assertNull(goals.current("personal", "other"))
            val linked = goals.link(original, "review")
            assertEquals(linked, goals.activeForTurn("work", "review"))
            owners.remove("review") // Archive or revoke the session.
            assertNull(goals.activeForTurn("work", "review"))
            assertThrows(IllegalStateException::class.java) { goals.edit(linked, "review", "wrong owner") }
        }
    }

    @Test fun revisionsAndArchiveProtectTheCurrentGoal() {
        AndroidWorkspaceGoalStore(context, database).use { store ->
            val goals = service(store)
            val original = goals.create("work", "phone", "First objective")
            assertThrows(IllegalStateException::class.java) { goals.create("work", "phone", "Second objective") }
            val paused = goals.transition(original, "phone", GoalState.PAUSED)
            assertNull(goals.activeForTurn("work", "phone"))
            assertThrows(IllegalStateException::class.java) { goals.edit(original, "phone", "stale edit") }
            val active = goals.transition(paused, "phone", GoalState.ACTIVE)
            assertEquals(active, goals.activeForTurn("work", "phone"))
            val completed = goals.transition(active, "phone", GoalState.COMPLETED)
            assertNull(goals.activeForTurn("work", "phone"))
            assertThrows(IllegalStateException::class.java) { goals.transition(completed, "phone", GoalState.ACTIVE) }
            goals.transition(completed, "phone", GoalState.ARCHIVED)
            assertNull(goals.current("work", "phone"))
            assertNotEquals(original.id, goals.create("work", "phone", "A new objective").id)
        }
    }

    @Test fun remoteAndReplyActivityCannotSettleAgainstAnotherGoalRevision() {
        AndroidWorkspaceGoalStore(context, database).use { store ->
            val goals = service(store)
            val original = goals.create("work", "phone", "Original")
            val turn = GoalTurnReference("work", original.id, original.revision, "phone")
            store.recordActivity(turn, "reply", "saved reply")
            store.recordActivity(turn.copy(workspaceId = "personal"), "remote", "wrong workspace")
            assertEquals(listOf("saved reply"), store.activity(original))
            val edited = goals.edit(original, "phone", "Edited")
            store.recordActivity(turn, "remote", "stale send")
            assertEquals(listOf("此前活动 · saved reply"), store.activity(edited))
        }
    }

    private fun service(store: AndroidWorkspaceGoalStore) =
        WorkspaceGoals(store, isOpenUserSession = { workspace, session -> owners[session] == workspace })
}
