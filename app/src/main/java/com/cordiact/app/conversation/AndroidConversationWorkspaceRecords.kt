package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.tool.MutableToolPreferenceStore
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_NAME
import com.cordiact.core.workspace.Workspace
import com.cordiact.core.workspace.WorkspaceStore
import java.util.UUID

internal class AndroidConversationWorkspaceRecords(private val database: SQLiteOpenHelper) : WorkspaceStore, MutableToolPreferenceStore {
    private val readableDatabase get() = database.readableDatabase
    private val writableDatabase get() = database.writableDatabase

    override fun ensureDefault(nowMillis: Long): Workspace {
        val db = writableDatabase
        db.beginTransaction()
        try {
            insertWorkspaceIfMissing(db, DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, workspaceRelativeRoot(DEFAULT_WORKSPACE_ID), nowMillis)
            db.execSQL("INSERT OR IGNORE INTO $TABLE_WORKSPACE_STATE(singleton,active_workspace_id) VALUES(1,?)", arrayOf(DEFAULT_WORKSPACE_ID))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return requireNotNull(getWorkspace(DEFAULT_WORKSPACE_ID))
    }

    override fun createWorkspace(id: String, name: String, rootRelativePath: String, nowMillis: Long): Workspace {
        require(id.isNotBlank() && name.isNotBlank())
        require(rootRelativePath == workspaceRelativeRoot(id)) { "Workspace storage roots are host-assigned" }
        val values = workspaceValues(id, name.trim(), rootRelativePath, nowMillis)
        writableDatabase.insertOrThrow(TABLE_WORKSPACES, null, values)
        return requireNotNull(getWorkspace(id))
    }

    override fun getWorkspace(id: String): Workspace? = readableDatabase.query(
        TABLE_WORKSPACES, WORKSPACE_COLUMNS, "$COL_WORKSPACE_ID = ?", arrayOf(id), null, null, null,
    ).use { if (it.moveToFirst()) it.toWorkspace() else null }

    override fun listWorkspaces(includeArchived: Boolean): List<Workspace> {
        val where = if (includeArchived) null else "$COL_WORKSPACE_ARCHIVED IS NULL"
        return readableDatabase.query(TABLE_WORKSPACES, WORKSPACE_COLUMNS, where, null, null, null,
            "$COL_WORKSPACE_UPDATED DESC,$COL_WORKSPACE_ID ASC").use { c -> buildList { while (c.moveToNext()) add(c.toWorkspace()) } }
    }

    override fun renameWorkspace(id: String, name: String, nowMillis: Long): Workspace {
        require(name.isNotBlank())
        val values = ContentValues().apply { put(COL_WORKSPACE_NAME, name.trim()); put(COL_WORKSPACE_UPDATED, nowMillis) }
        check(writableDatabase.update(TABLE_WORKSPACES, values, "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NULL", arrayOf(id)) == 1) {
            "Workspace does not exist or is archived"
        }
        return requireNotNull(getWorkspace(id))
    }

    override fun archiveWorkspace(id: String, nowMillis: Long): Workspace {
        require(id != DEFAULT_WORKSPACE_ID) { "Default workspace cannot be archived" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val active = activeWorkspace()
            if (active?.id == id) {
                val replacement = listWorkspaces(false).firstOrNull { it.id != id }
                if (replacement != null) {
                    db.execSQL("INSERT OR REPLACE INTO $TABLE_WORKSPACE_STATE(singleton,active_workspace_id) VALUES(1,?)", arrayOf(replacement.id))
                } else {
                    insertWorkspaceIfMissing(db, DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, workspaceRelativeRoot(DEFAULT_WORKSPACE_ID), nowMillis)
                    db.execSQL("INSERT OR REPLACE INTO $TABLE_WORKSPACE_STATE(singleton,active_workspace_id) VALUES(1,?)", arrayOf(DEFAULT_WORKSPACE_ID))
                }
            }
            val values = ContentValues().apply { put(COL_WORKSPACE_ARCHIVED, nowMillis); put(COL_WORKSPACE_UPDATED, nowMillis) }
            check(db.update(TABLE_WORKSPACES, values, "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NULL", arrayOf(id)) == 1) {
                "Workspace does not exist or is already archived"
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return requireNotNull(getWorkspace(id))
    }

    override fun restoreWorkspace(id: String, nowMillis: Long): Workspace {
        val values = ContentValues().apply { putNull(COL_WORKSPACE_ARCHIVED); put(COL_WORKSPACE_UPDATED, nowMillis) }
        check(writableDatabase.update(TABLE_WORKSPACES, values, "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NOT NULL", arrayOf(id)) == 1) {
            "Workspace does not exist or is not archived"
        }
        return requireNotNull(getWorkspace(id))
    }

    override fun selectWorkspace(id: String, nowMillis: Long): Workspace {
        val db = writableDatabase
        db.beginTransaction()
        try {
            check(db.query(TABLE_WORKSPACES, arrayOf(COL_WORKSPACE_ID), "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NULL", arrayOf(id), null, null, null).use { it.moveToFirst() }) {
                "Workspace does not exist or is archived"
            }
            db.execSQL("INSERT OR REPLACE INTO $TABLE_WORKSPACE_STATE(singleton,active_workspace_id) VALUES(1,?)", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return requireNotNull(getWorkspace(id))
    }

    override fun activeWorkspace(): Workspace? = readableDatabase.rawQuery(
        "SELECT w.$COL_WORKSPACE_ID,w.$COL_WORKSPACE_NAME,w.$COL_WORKSPACE_CREATED,w.$COL_WORKSPACE_UPDATED,w.$COL_WORKSPACE_ARCHIVED " +
            "FROM $TABLE_WORKSPACES w JOIN $TABLE_WORKSPACE_STATE s ON w.$COL_WORKSPACE_ID=s.active_workspace_id WHERE s.singleton=1", null,
    ).use { if (it.moveToFirst()) it.toWorkspace() else null }

    override fun rootRelativePath(id: String): String? = readableDatabase.query(
        TABLE_WORKSPACES, arrayOf(COL_WORKSPACE_ROOT), "$COL_WORKSPACE_ID = ?", arrayOf(id), null, null, null,
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    override fun isEnabled(workspaceId: String, toolId: String): Boolean? = readableDatabase.query(
        TABLE_TOOL_PREFERENCES,
        arrayOf(COL_TOOL_ENABLED),
        "$COL_WORKSPACE_ID = ? AND $COL_TOOL_ID = ?",
        arrayOf(workspaceId, toolId), null, null, null,
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.getInt(0) != 0 else null
    }

    override fun setEnabled(workspaceId: String, toolId: String, enabled: Boolean?) {
        val db = writableDatabase
        val workspaceIsActive = db.query(
            TABLE_WORKSPACES,
            arrayOf(COL_WORKSPACE_ID),
            "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NULL",
            arrayOf(workspaceId),
            null,
            null,
            null,
        ).use { it.moveToFirst() }
        check(workspaceIsActive) { "Workspace does not exist or is archived" }
        if (enabled == null) {
            writableDatabase.delete(
                TABLE_TOOL_PREFERENCES,
                "$COL_WORKSPACE_ID = ? AND $COL_TOOL_ID = ?",
                arrayOf(workspaceId, toolId),
            )
            return
        }
        val values = ContentValues().apply {
            put(COL_WORKSPACE_ID, workspaceId)
            put(COL_TOOL_ID, toolId)
            put(COL_TOOL_ENABLED, if (enabled) 1 else 0)
            put(COL_TOOL_UPDATED, System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(TABLE_TOOL_PREFERENCES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Plugin-scoped Workspace setting. Secrets must never be stored here. */
    fun pluginSetting(workspaceId: String, pluginId: String, key: String): String? = readableDatabase.query(
        TABLE_PLUGIN_SETTINGS,
        arrayOf(COL_SETTING_VALUE),
        "$COL_WORKSPACE_ID = ? AND $COL_PLUGIN_ID = ? AND $COL_SETTING_KEY = ?",
        arrayOf(workspaceId, pluginId, key),
        null,
        null,
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    fun putPluginSetting(workspaceId: String, pluginId: String, key: String, value: String?) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val workspaceIsActive = db.query(
                TABLE_WORKSPACES, arrayOf(COL_WORKSPACE_ID),
                "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NULL", arrayOf(workspaceId),
                null, null, null,
            ).use { it.moveToFirst() }
            check(workspaceIsActive) { "Workspace does not exist or is archived" }
            if (value == null) db.delete(
                TABLE_PLUGIN_SETTINGS, "$COL_WORKSPACE_ID = ? AND $COL_PLUGIN_ID = ? AND $COL_SETTING_KEY = ?",
                arrayOf(workspaceId, pluginId, key),
            )
            else {
                val values = ContentValues().apply {
                    put(COL_WORKSPACE_ID, workspaceId)
                    put(COL_PLUGIN_ID, pluginId)
                    put(COL_SETTING_KEY, key)
                    put(COL_SETTING_VALUE, value)
                    put(COL_UPDATED_AT, System.currentTimeMillis())
                }
                check(db.insertWithOnConflict(TABLE_PLUGIN_SETTINGS, null, values, SQLiteDatabase.CONFLICT_REPLACE) >= 0) {
                    "Could not save workspace setting"
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun findSessionWorkspace(id: String): Workspace? = readableDatabase.query(
        TABLE_WORKSPACES, WORKSPACE_COLUMNS, "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NULL", arrayOf(id), null, null, null,
    ).use { if (it.moveToFirst()) it.toWorkspace() else null }

    private fun Cursor.toWorkspace() = Workspace(
        id = getString(getColumnIndexOrThrow(COL_WORKSPACE_ID)),
        name = getString(getColumnIndexOrThrow(COL_WORKSPACE_NAME)),
        createdAtMillis = getLong(getColumnIndexOrThrow(COL_WORKSPACE_CREATED)),
        updatedAtMillis = getLong(getColumnIndexOrThrow(COL_WORKSPACE_UPDATED)),
        archivedAtMillis = if (isNull(getColumnIndexOrThrow(COL_WORKSPACE_ARCHIVED))) null else getLong(getColumnIndexOrThrow(COL_WORKSPACE_ARCHIVED)),
    )
}

internal fun insertWorkspaceIfMissing(db: SQLiteDatabase, id: String, name: String, root: String, now: Long) {
    val values = workspaceValues(id, name, root, now)
    db.insertWithOnConflict(TABLE_WORKSPACES, null, values, SQLiteDatabase.CONFLICT_IGNORE)
}


private fun workspaceValues(id: String, name: String, root: String, now: Long) = ContentValues().apply {
    put(COL_WORKSPACE_ID, id)
    put(COL_WORKSPACE_NAME, name)
    put(COL_WORKSPACE_ROOT, root)
    put(COL_WORKSPACE_CREATED, now)
    put(COL_WORKSPACE_UPDATED, now)
}

internal fun workspaceRelativeRoot(id: String): String = "workspaces/${UUID.nameUUIDFromBytes(id.toByteArray())}"
