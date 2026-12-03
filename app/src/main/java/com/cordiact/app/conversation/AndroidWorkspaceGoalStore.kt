package com.cordiact.app.conversation

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.goal.GoalState
import com.cordiact.core.goal.GoalTurnReference
import com.cordiact.core.goal.WorkspaceGoal
import com.cordiact.core.goal.WorkspaceGoalStore
import org.json.JSONArray

internal class AndroidWorkspaceGoalStore(context: Context, database: String = "workspace-goals.db") :
    SQLiteOpenHelper(context.applicationContext, database, null, 1), WorkspaceGoalStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE goals (
                id TEXT PRIMARY KEY,
                workspace_id TEXT NOT NULL,
                objective TEXT NOT NULL,
                state TEXT NOT NULL,
                session_ids TEXT NOT NULL,
                revision INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX current_workspace_goal ON goals(workspace_id) WHERE state <> 'ARCHIVED'")
        db.execSQL(
            """
            CREATE TABLE goal_activity (
                goal_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                activity_key TEXT NOT NULL,
                summary TEXT NOT NULL,
                revision INTEGER NOT NULL,
                received_at INTEGER NOT NULL,
                PRIMARY KEY (goal_id, session_id, activity_key)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported workspace goal database upgrade from $oldVersion to $newVersion")
    }

    override fun current(workspaceId: String): WorkspaceGoal? = readableDatabase.query(
        "goals", null, "workspace_id = ? AND state <> ?", arrayOf(workspaceId, GoalState.ARCHIVED.name),
        null, null, null,
    ).use { rows -> if (rows.moveToFirst()) rows.goal() else null }

    override fun insert(goal: WorkspaceGoal): Boolean =
        writableDatabase.insertWithOnConflict("goals", null, goal.values(), SQLiteDatabase.CONFLICT_IGNORE) != -1L

    override fun update(expectedRevision: Long, goal: WorkspaceGoal): Boolean = writableDatabase.update(
        "goals", goal.values(), "id = ? AND workspace_id = ? AND revision = ? AND state <> ?",
        arrayOf(goal.id, goal.workspaceId, expectedRevision.toString(), GoalState.ARCHIVED.name),
    ) == 1

    fun recordActivity(reference: GoalTurnReference, key: String, summary: String) {
        writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO goal_activity (goal_id, session_id, activity_key, summary, revision, received_at)
            SELECT id, ?, ?, ?, revision, ? FROM goals
            WHERE id = ? AND workspace_id = ? AND revision = ? AND state = 'ACTIVE'
            """.trimIndent(),
            arrayOf<Any>(reference.sessionId, key, summary, System.currentTimeMillis(),
                reference.goalId, reference.workspaceId, reference.revision),
        )
    }

    fun activity(goal: WorkspaceGoal): List<String> = readableDatabase.rawQuery(
        """
        SELECT goal_activity.summary, goal_activity.revision FROM goal_activity JOIN goals ON goals.id = goal_activity.goal_id
        WHERE goals.id = ? AND goals.workspace_id = ? ORDER BY goal_activity.received_at DESC LIMIT 12
        """.trimIndent(),
        arrayOf(goal.id, goal.workspaceId),
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val summary = rows.getString(0)
                add(if (rows.getLong(1) == goal.revision) summary else "此前活动 · $summary")
            }
        }
    }

    private fun WorkspaceGoal.values() = ContentValues().apply {
        put("id", id)
        put("workspace_id", workspaceId)
        put("objective", objective)
        put("state", state.name)
        put("session_ids", JSONArray(sessionIds.toList()).toString())
        put("revision", revision)
        put("created_at", createdAtMillis)
        put("updated_at", updatedAtMillis)
    }

    private fun Cursor.goal(): WorkspaceGoal {
        fun string(column: String) = getString(getColumnIndexOrThrow(column))
        fun long(column: String) = getLong(getColumnIndexOrThrow(column))
        val sessions = JSONArray(string("session_ids"))
        return WorkspaceGoal(
            id = string("id"),
            workspaceId = string("workspace_id"),
            objective = string("objective"),
            state = GoalState.valueOf(string("state")),
            sessionIds = (0 until sessions.length()).mapTo(linkedSetOf()) { sessions.getString(it) },
            revision = long("revision"),
            createdAtMillis = long("created_at"),
            updatedAtMillis = long("updated_at"),
        )
    }
}
