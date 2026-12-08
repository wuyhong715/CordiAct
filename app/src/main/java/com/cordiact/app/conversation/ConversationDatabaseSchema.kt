package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.cordiact.app.attachment.AttachmentDatabaseSchema
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_NAME

/** Owns creation and ordered migrations for the shared conversation database. */
internal object ConversationDatabaseSchema {
    fun create(db: SQLiteDatabase) {
        createWorkspaceSchema(db)
        createSessionSchema(db, TABLE_SESSIONS, withDelegation = true)
        createMessageSchema(db, TABLE_MESSAGES, TABLE_SESSIONS, withOrder = true)
        createMessageOrderIndex(db)
        createToolPreferenceSchema(db)
        createPluginSettingsSchema(db)
        createAgentRunSchema(db)
        AndroidAgentRunNoticeStore.create(db)
        AndroidParentAgentInbox.create(db)
        AndroidSessionProjectStore.create(db)
        AndroidProjectPatchOperationStore.create(db)
        createContextCompactionSchema(db)
        createJobSchema(db)
        AttachmentDatabaseSchema.create(db)
    }

    fun upgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2 && newVersion >= 2) migrateV1ToV2(db)
        if (oldVersion < 3 && newVersion >= 3) migrateV2ToV3(db)
        if (oldVersion < 4 && newVersion >= 4) migrateV3ToV4(db)
        if (oldVersion < 5 && newVersion >= 5) migrateV4ToV5(db)
        if (oldVersion < 6 && newVersion >= 6) migrateV5ToV6(db)
        if (oldVersion < 7 && newVersion >= 7) migrateV6ToV7(db)
        if (oldVersion < 8 && newVersion >= 8) migrateV7ToV8(db)
        if (oldVersion < 9 && newVersion >= 9) migrateV8ToV9(db)
        if (oldVersion < 10 && newVersion >= 10) AttachmentDatabaseSchema.create(db)
        if (oldVersion < 11 && newVersion >= 11) {
            if (!db.hasColumn(TABLE_SESSIONS, COL_SESSION_ARCHIVED)) db.execSQL("ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_ARCHIVED INTEGER")
            if (!db.hasColumn(TABLE_SESSIONS, COL_SESSION_PINNED)) db.execSQL("ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_PINNED INTEGER")
            if (!db.hasColumn(TABLE_SESSIONS, COL_TITLE_MANUAL)) db.execSQL("ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_TITLE_MANUAL INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 12 && newVersion >= 12) AndroidParentAgentInbox.create(db)
        if (oldVersion < 13 && newVersion >= 13) AndroidSessionProjectStore.create(db)
        if (oldVersion < 14 && newVersion >= 14) AndroidProjectPatchOperationStore.create(db)
        if (oldVersion < 15 && newVersion >= 15) migrateV14ToV15(db)
        if (oldVersion < 16 && newVersion >= 16) AndroidProjectPatchOperationStore.addReviewColumns(db)
        if (oldVersion < 17 && newVersion >= 17) migrateV16ToV17(db)
        if (oldVersion < 18 && newVersion >= 18) {
            addJobColumn(db, COL_JOB_LINUX_ORIGIN, "TEXT")
            addJobColumn(db, COL_JOB_SIGNAL, "TEXT")
            addJobColumn(db, COL_JOB_OUTPUT_TRUNCATED, "INTEGER NOT NULL DEFAULT 0")
        }
        if (newVersion > DATABASE_VERSION) throw IllegalStateException("Unsupported conversation database version $newVersion")
    }

    private fun addJobColumn(db: SQLiteDatabase, column: String, definition: String) {
        if (!db.hasColumn(TABLE_JOBS, column)) {
            db.execSQL("ALTER TABLE $TABLE_JOBS ADD COLUMN $column $definition")
        }
    }

    private fun migrateV16ToV17(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            listOf(
                COL_RUN_NOTICE_ID to "TEXT",
                COL_RUN_NOTICE_PARENT to "TEXT",
                COL_RUN_NOTICE_CHILD to "TEXT",
                COL_RUN_NOTICE_LABEL to "TEXT",
                COL_RUN_NOTICE_STATE to "TEXT",
                COL_RUN_NOTICE_SUMMARY to "TEXT",
                COL_RUN_NOTICE_BODY to "TEXT",
                COL_RUN_NOTICE_ACKNOWLEDGED to "INTEGER NOT NULL DEFAULT 0",
            ).forEach { (column, type) ->
                if (!db.hasColumn(TABLE_AGENT_RUNS, column)) {
                    db.execSQL("ALTER TABLE $TABLE_AGENT_RUNS ADD COLUMN $column $type")
                }
            }
            // SQLite uses the same namespace for tables and indexes.
            db.execSQL("DROP INDEX IF EXISTS $TABLE_AGENT_RUN_NOTICES")
            createLegacyNoticeIndex(db)
            AndroidAgentRunNoticeStore.create(db)
            db.execSQL("""INSERT OR IGNORE INTO $TABLE_AGENT_RUN_NOTICES
                (notice_id,parent_session_id,child_session_id,label,state,summary,body,acknowledged,created_at)
                SELECT $COL_RUN_NOTICE_ID,$COL_RUN_NOTICE_PARENT,$COL_RUN_NOTICE_CHILD,$COL_RUN_NOTICE_LABEL,
                    $COL_RUN_NOTICE_STATE,$COL_RUN_NOTICE_SUMMARY,$COL_RUN_NOTICE_BODY,
                    $COL_RUN_NOTICE_ACKNOWLEDGED,$COL_RUN_STARTED_AT
                FROM $TABLE_AGENT_RUNS WHERE $COL_RUN_NOTICE_ID IS NOT NULL""".trimIndent())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun migrateV14ToV15(db: SQLiteDatabase) {
        if (!db.hasColumn(TABLE_MESSAGES, COL_MESSAGE_ORDER)) {
            db.execSQL("ALTER TABLE $TABLE_MESSAGES ADD COLUMN $COL_MESSAGE_ORDER INTEGER NOT NULL DEFAULT 0")
            // Message IDs are random. The legacy rowid retains insertion order and stays local to this migration.
            db.execSQL("UPDATE $TABLE_MESSAGES SET $COL_MESSAGE_ORDER = rowid")
            suspendReorderedCompactions(db)
        }
        db.execSQL("DROP INDEX IF EXISTS conversation_messages_session")
        createMessageOrderIndex(db)
    }

    /** A summary's two endpoint IDs may now bracket a different sequence of messages. */
    private fun suspendReorderedCompactions(db: SQLiteDatabase) {
        val reordered = db.rawQuery(
            "SELECT $COL_MESSAGE_SESSION_ID, $COL_MESSAGE_ORDER FROM $TABLE_MESSAGES " +
                "WHERE $COL_MESSAGE_SESSION_ID IN (SELECT $COL_COMPACTION_SESSION_ID FROM $TABLE_CONTEXT_COMPACTIONS " +
                "WHERE $COL_COMPACTION_ACTIVE = 1) ORDER BY $COL_MESSAGE_SESSION_ID, $COL_CREATED_AT, $COL_MESSAGE_ID",
            null,
        ).use { cursor ->
            buildSet {
                var priorSession: String? = null
                var priorOrder = 0L
                while (cursor.moveToNext()) {
                    val session = cursor.getString(0)
                    val order = cursor.getLong(1)
                    if (session == priorSession && order < priorOrder) add(session)
                    priorSession = session
                    priorOrder = order
                }
            }
        }
        val inactive = ContentValues().apply { put(COL_COMPACTION_ACTIVE, 0) }
        for (session in reordered) {
            db.update(TABLE_CONTEXT_COMPACTIONS, inactive, "$COL_COMPACTION_SESSION_ID = ? AND $COL_COMPACTION_ACTIVE = 1",
                arrayOf(session))
        }
    }

    /**
     * Adds the host reference a detached job needs in order to be probed later.
     *
     * Nullable and defaulted: every existing job row predates probing, and "no host recorded" is
     * exactly what those rows mean.
     */
    private fun migrateV8ToV9(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            if (!db.hasColumn(TABLE_JOBS, COL_JOB_REMOTE_HOST)) {
                db.execSQL("ALTER TABLE $TABLE_JOBS ADD COLUMN $COL_JOB_REMOTE_HOST TEXT")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun migrateV7ToV8(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            createJobSchema(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun migrateV6ToV7(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            createContextCompactionSchema(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Adds the Session tree.
     *
     * Columns only, no table rebuild: unlike the v1→v2 migration (which had to change a foreign
     * key), every new column has a default that describes an existing row correctly — every
     * Session that exists before this migration is a root conversation.
     */
    private fun migrateV4ToV5(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            if (!db.hasColumn(TABLE_SESSIONS, COL_PARENT_SESSION_ID)) {
                db.execSQL(
                    "ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_PARENT_SESSION_ID TEXT " +
                        "REFERENCES $TABLE_SESSIONS($COL_SESSION_ID) ON DELETE CASCADE",
                )
            }
            if (!db.hasColumn(TABLE_SESSIONS, COL_SESSION_KIND)) {
                db.execSQL("ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_KIND TEXT NOT NULL DEFAULT 'USER'")
            }
            if (!db.hasColumn(TABLE_SESSIONS, COL_AGENT_LABEL)) {
                db.execSQL("ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_AGENT_LABEL TEXT")
            }
            if (!db.hasColumn(TABLE_SESSIONS, COL_DEPTH)) {
                db.execSQL("ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_DEPTH INTEGER NOT NULL DEFAULT 0")
            }
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS conversation_sessions_parent " +
                    "ON $TABLE_SESSIONS($COL_PARENT_SESSION_ID,$COL_CREATED_AT)",
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun migrateV3ToV4(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            createPluginSettingsSchema(db)
            if (!db.hasColumn(TABLE_MESSAGES, COL_MESSAGE_METADATA)) {
                db.execSQL("ALTER TABLE $TABLE_MESSAGES ADD COLUMN $COL_MESSAGE_METADATA TEXT")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun SQLiteDatabase.hasColumn(table: String, column: String): Boolean =
        rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIndex) == column) return true
            }
            false
        }

    private fun migrateV2ToV3(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            createToolPreferenceSchema(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun createToolPreferenceSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE_TOOL_PREFERENCES (
            $COL_WORKSPACE_ID TEXT NOT NULL REFERENCES $TABLE_WORKSPACES($COL_WORKSPACE_ID) ON DELETE CASCADE,
            $COL_TOOL_ID TEXT NOT NULL,
            $COL_TOOL_ENABLED INTEGER NOT NULL CHECK($COL_TOOL_ENABLED IN (0,1)),
            $COL_TOOL_UPDATED INTEGER NOT NULL,
            PRIMARY KEY($COL_WORKSPACE_ID,$COL_TOOL_ID)
        )""".trimIndent())
    }

    private fun migrateV1ToV2(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            db.execSQL("DROP INDEX IF EXISTS conversation_sessions_workspace")
            db.execSQL("DROP INDEX IF EXISTS conversation_messages_session")
            createWorkspaceSchema(db)

            val legacyIds = db.rawQuery("SELECT DISTINCT $COL_WORKSPACE_ID FROM $TABLE_SESSIONS", null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0).orEmpty().ifBlank { DEFAULT_WORKSPACE_ID }) }
            }
            val now = System.currentTimeMillis()
            if (legacyIds.isEmpty() || DEFAULT_WORKSPACE_ID in legacyIds) {
                insertWorkspaceIfMissing(db, DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, workspaceRelativeRoot(DEFAULT_WORKSPACE_ID), now)
            }
            legacyIds.filter { it != DEFAULT_WORKSPACE_ID }.forEach { legacyId ->
                insertWorkspaceIfMissing(db, legacyId, "Migrated workspace", workspaceRelativeRoot(legacyId), now)
            }

            createSessionSchema(db, TABLE_SESSIONS_NEW)
            db.execSQL("""INSERT INTO $TABLE_SESSIONS_NEW ($COL_SESSION_ID,$COL_WORKSPACE_ID,$COL_TITLE,$COL_CREATED_AT,$COL_UPDATED_AT)
                SELECT $COL_SESSION_ID, CASE WHEN trim($COL_WORKSPACE_ID) = '' THEN ? ELSE $COL_WORKSPACE_ID END,
                $COL_TITLE,$COL_CREATED_AT,$COL_UPDATED_AT FROM $TABLE_SESSIONS""".trimIndent(), arrayOf(DEFAULT_WORKSPACE_ID))
            createMessageSchema(db, TABLE_MESSAGES_NEW, TABLE_SESSIONS_NEW)
            db.execSQL("""INSERT INTO $TABLE_MESSAGES_NEW ($COL_MESSAGE_ID,$COL_MESSAGE_SESSION_ID,$COL_ROLE,$COL_CONTENT,$COL_CREATED_AT)
                SELECT $COL_MESSAGE_ID,$COL_MESSAGE_SESSION_ID,$COL_ROLE,$COL_CONTENT,$COL_CREATED_AT FROM $TABLE_MESSAGES
                ORDER BY rowid""".trimIndent())
            db.execSQL("DROP TABLE $TABLE_MESSAGES")
            db.execSQL("DROP TABLE $TABLE_SESSIONS")
            db.execSQL("ALTER TABLE $TABLE_SESSIONS_NEW RENAME TO $TABLE_SESSIONS")
            db.execSQL("ALTER TABLE $TABLE_MESSAGES_NEW RENAME TO $TABLE_MESSAGES")
            db.execSQL("CREATE INDEX conversation_sessions_workspace ON $TABLE_SESSIONS($COL_WORKSPACE_ID,$COL_UPDATED_AT DESC)")
            db.execSQL("CREATE INDEX conversation_messages_session ON $TABLE_MESSAGES($COL_MESSAGE_SESSION_ID,$COL_CREATED_AT,$COL_MESSAGE_ID)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun createWorkspaceSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE_WORKSPACES (
            $COL_WORKSPACE_ID TEXT PRIMARY KEY NOT NULL,
            $COL_WORKSPACE_NAME TEXT NOT NULL,
            $COL_WORKSPACE_ROOT TEXT NOT NULL UNIQUE,
            $COL_WORKSPACE_CREATED INTEGER NOT NULL,
            $COL_WORKSPACE_UPDATED INTEGER NOT NULL,
            $COL_WORKSPACE_ARCHIVED INTEGER
        )""".trimIndent())
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE_WORKSPACE_STATE (
            singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
            active_workspace_id TEXT NOT NULL REFERENCES $TABLE_WORKSPACES($COL_WORKSPACE_ID) ON DELETE RESTRICT
        )""".trimIndent())
    }

    private fun createSessionSchema(db: SQLiteDatabase, table: String, withDelegation: Boolean = false) {
        val delegationColumns = if (withDelegation) """
            ,
            $COL_PARENT_SESSION_ID TEXT REFERENCES $TABLE_SESSIONS($COL_SESSION_ID) ON DELETE CASCADE,
            $COL_SESSION_KIND TEXT NOT NULL DEFAULT 'USER',
            $COL_AGENT_LABEL TEXT,
            $COL_DEPTH INTEGER NOT NULL DEFAULT 0
        """.trimIndent() else ""
        db.execSQL(
            """CREATE TABLE $table (
            $COL_SESSION_ID TEXT PRIMARY KEY NOT NULL,
            $COL_WORKSPACE_ID TEXT NOT NULL REFERENCES $TABLE_WORKSPACES($COL_WORKSPACE_ID) ON DELETE RESTRICT,
            $COL_TITLE TEXT NOT NULL,
            $COL_CREATED_AT INTEGER NOT NULL,
            $COL_UPDATED_AT INTEGER NOT NULL,
            $COL_SESSION_ARCHIVED INTEGER,
            $COL_SESSION_PINNED INTEGER,
            $COL_TITLE_MANUAL INTEGER NOT NULL DEFAULT 0$delegationColumns
        )""".trimIndent(),
        )
        if (withDelegation) {
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS conversation_sessions_parent " +
                    "ON $table($COL_PARENT_SESSION_ID,$COL_CREATED_AT)",
            )
        }
    }

    private fun createMessageSchema(db: SQLiteDatabase, table: String, sessionsTable: String, withOrder: Boolean = false) {
        val order = if (withOrder) ",\n$COL_MESSAGE_ORDER INTEGER NOT NULL DEFAULT 0" else ""
        db.execSQL("""CREATE TABLE $table (
            $COL_MESSAGE_ID TEXT PRIMARY KEY NOT NULL,
            $COL_MESSAGE_SESSION_ID TEXT NOT NULL REFERENCES $sessionsTable($COL_SESSION_ID) ON DELETE CASCADE,
            $COL_ROLE TEXT NOT NULL,
            $COL_CONTENT TEXT NOT NULL,
            $COL_CREATED_AT INTEGER NOT NULL,
            $COL_MESSAGE_METADATA TEXT$order
        )""".trimIndent())
    }

    private fun createMessageOrderIndex(db: SQLiteDatabase) = db.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS conversation_messages_order ON $TABLE_MESSAGES($COL_MESSAGE_SESSION_ID,$COL_MESSAGE_ORDER)",
    )

    private fun createPluginSettingsSchema(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS $TABLE_PLUGIN_SETTINGS (
            $COL_WORKSPACE_ID TEXT NOT NULL REFERENCES $TABLE_WORKSPACES($COL_WORKSPACE_ID) ON DELETE CASCADE,
            $COL_PLUGIN_ID TEXT NOT NULL,
            $COL_SETTING_KEY TEXT NOT NULL,
            $COL_SETTING_VALUE TEXT NOT NULL,
            $COL_UPDATED_AT INTEGER NOT NULL,
            PRIMARY KEY($COL_WORKSPACE_ID,$COL_PLUGIN_ID,$COL_SETTING_KEY)
        )""".trimIndent())
    }

    /**
     * Background agent runs.
     *
     * A separate table rather than columns on the Session: a Session can be driven more than
     * once, and process recovery must distinguish the run from its Session.
     */
    private fun createAgentRunSchema(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS $TABLE_AGENT_RUNS (
            $COL_RUN_SESSION_ID TEXT PRIMARY KEY NOT NULL,
            $COL_RUN_PARENT_SESSION_ID TEXT NOT NULL
                REFERENCES $TABLE_SESSIONS($COL_SESSION_ID) ON DELETE CASCADE,
            $COL_RUN_LABEL TEXT NOT NULL,
            $COL_RUN_STATE TEXT NOT NULL,
            $COL_RUN_STARTED_AT INTEGER NOT NULL,
            $COL_RUN_DIAGNOSTIC TEXT,
            $COL_RUN_NOTICE_ID TEXT,
            $COL_RUN_NOTICE_PARENT TEXT,
            $COL_RUN_NOTICE_CHILD TEXT,
            $COL_RUN_NOTICE_LABEL TEXT,
            $COL_RUN_NOTICE_STATE TEXT,
            $COL_RUN_NOTICE_SUMMARY TEXT,
            $COL_RUN_NOTICE_BODY TEXT,
            $COL_RUN_NOTICE_ACKNOWLEDGED INTEGER NOT NULL DEFAULT 0
        )""".trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS conversation_agent_runs_parent " +
                "ON $TABLE_AGENT_RUNS($COL_RUN_PARENT_SESSION_ID,$COL_RUN_STARTED_AT)",
        )
        createLegacyNoticeIndex(db)
    }

    private fun createLegacyNoticeIndex(db: SQLiteDatabase) = db.execSQL(
        "CREATE INDEX IF NOT EXISTS conversation_agent_runs_notice_owner " +
            "ON $TABLE_AGENT_RUNS($COL_RUN_NOTICE_PARENT,$COL_RUN_NOTICE_ACKNOWLEDGED,$COL_RUN_STARTED_AT)",
    )

    private fun migrateV5ToV6(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            createAgentRunSchema(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun createContextCompactionSchema(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS $TABLE_CONTEXT_COMPACTIONS (
                $COL_COMPACTION_ID TEXT PRIMARY KEY NOT NULL,
                $COL_COMPACTION_SESSION_ID TEXT NOT NULL,
                $COL_COMPACTION_START_MESSAGE_ID TEXT NOT NULL,
                $COL_COMPACTION_END_MESSAGE_ID TEXT NOT NULL,
                $COL_COMPACTION_SUMMARY TEXT NOT NULL,
                $COL_COMPACTION_TOKENS_BEFORE INTEGER NOT NULL,
                $COL_COMPACTION_TOKENS_AFTER INTEGER NOT NULL,
                $COL_COMPACTION_FALLBACK_LEVEL INTEGER NOT NULL,
                $COL_COMPACTION_CREATED_AT INTEGER NOT NULL,
                $COL_COMPACTION_SUPERSEDED_BY TEXT,
                $COL_COMPACTION_ACTIVE INTEGER NOT NULL DEFAULT 1,
                FOREIGN KEY ($COL_COMPACTION_SESSION_ID) REFERENCES $TABLE_SESSIONS($COL_SESSION_ID) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS context_compactions_session ON $TABLE_CONTEXT_COMPACTIONS($COL_COMPACTION_SESSION_ID, $COL_COMPACTION_CREATED_AT)",
        )
    }

    private fun createJobSchema(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS $TABLE_JOBS (
                $COL_JOB_ID TEXT PRIMARY KEY NOT NULL,
                $COL_JOB_KIND TEXT NOT NULL,
                $COL_JOB_SURVIVAL TEXT NOT NULL,
                $COL_JOB_OWNER TEXT NOT NULL,
                $COL_JOB_LABEL TEXT NOT NULL,
                $COL_JOB_STATE TEXT NOT NULL,
                $COL_JOB_STARTED_AT INTEGER NOT NULL,
                $COL_JOB_FINISHED_AT INTEGER,
                $COL_JOB_EXIT_CODE INTEGER,
                $COL_JOB_PROGRESS TEXT,
                $COL_JOB_OUTPUT_PATH TEXT,
                $COL_JOB_OUTPUT_BYTES INTEGER NOT NULL DEFAULT 0,
                $COL_JOB_REMOTE_PID INTEGER,
                $COL_JOB_REMOTE_HOST TEXT,
                $COL_JOB_DIAGNOSTIC TEXT,
                $COL_JOB_HEARTBEAT INTEGER NOT NULL,
                $COL_JOB_LINUX_ORIGIN TEXT,
                $COL_JOB_SIGNAL TEXT,
                $COL_JOB_OUTPUT_TRUNCATED INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY ($COL_JOB_OWNER) REFERENCES $TABLE_SESSIONS($COL_SESSION_ID) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS jobs_owner ON $TABLE_JOBS($COL_JOB_OWNER, $COL_JOB_STARTED_AT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS jobs_state ON $TABLE_JOBS($COL_JOB_STATE)")
    }
}

internal const val DATABASE_VERSION = 18
internal const val TABLE_WORKSPACES = "workspaces"
internal const val TABLE_TOOL_PREFERENCES = "workspace_tool_preferences"
internal const val TABLE_PLUGIN_SETTINGS = "workspace_plugin_settings"
internal const val COL_PLUGIN_ID = "plugin_id"
internal const val COL_SETTING_KEY = "setting_key"
internal const val COL_SETTING_VALUE = "setting_value"
internal const val COL_MESSAGE_METADATA = "metadata_json"
internal const val COL_TOOL_ID = "tool_id"
internal const val COL_TOOL_ENABLED = "enabled"
internal const val COL_TOOL_UPDATED = "updated_at"
internal const val TABLE_WORKSPACE_STATE = "workspace_state"
internal const val TABLE_SESSIONS = "conversation_sessions"
private const val TABLE_SESSIONS_NEW = "conversation_sessions_v2"
internal const val TABLE_AGENT_RUNS = "conversation_agent_runs"
internal const val TABLE_AGENT_RUN_NOTICES = "conversation_agent_run_notices"
internal const val TABLE_CONTEXT_COMPACTIONS = "context_compactions"
internal const val COL_COMPACTION_ID = "id"
internal const val COL_COMPACTION_SESSION_ID = "session_id"
internal const val COL_COMPACTION_START_MESSAGE_ID = "start_message_id"
internal const val COL_COMPACTION_END_MESSAGE_ID = "end_message_id"
internal const val COL_COMPACTION_SUMMARY = "summary"
internal const val COL_COMPACTION_TOKENS_BEFORE = "tokens_before"
internal const val COL_COMPACTION_TOKENS_AFTER = "tokens_after"
internal const val COL_COMPACTION_FALLBACK_LEVEL = "fallback_level"
internal const val COL_COMPACTION_CREATED_AT = "created_at"
internal const val COL_COMPACTION_SUPERSEDED_BY = "superseded_by"
internal const val COL_COMPACTION_ACTIVE = "active"
internal val COMPACTION_COLUMNS = arrayOf(
    COL_COMPACTION_ID, COL_COMPACTION_SESSION_ID,
    COL_COMPACTION_START_MESSAGE_ID, COL_COMPACTION_END_MESSAGE_ID,
    COL_COMPACTION_SUMMARY, COL_COMPACTION_TOKENS_BEFORE,
    COL_COMPACTION_TOKENS_AFTER, COL_COMPACTION_FALLBACK_LEVEL,
    COL_COMPACTION_CREATED_AT, COL_COMPACTION_SUPERSEDED_BY,
    COL_COMPACTION_ACTIVE,
)
internal const val TABLE_JOBS = "jobs"
internal const val COL_JOB_ID = "id"
internal const val COL_JOB_KIND = "kind"
internal const val COL_JOB_SURVIVAL = "survival"
internal const val COL_JOB_OWNER = "owner_session_id"
internal const val COL_JOB_LABEL = "label"
internal const val COL_JOB_STATE = "state"
internal const val COL_JOB_STARTED_AT = "started_at"
internal const val COL_JOB_FINISHED_AT = "finished_at"
internal const val COL_JOB_EXIT_CODE = "exit_code"
internal const val COL_JOB_PROGRESS = "progress_line"
internal const val COL_JOB_OUTPUT_PATH = "output_path"
internal const val COL_JOB_OUTPUT_BYTES = "output_bytes"
internal const val COL_JOB_REMOTE_PID = "remote_pid"
internal const val COL_JOB_REMOTE_HOST = "remote_host_ref"
internal const val COL_JOB_DIAGNOSTIC = "diagnostic"
internal const val COL_JOB_HEARTBEAT = "last_heartbeat_at"
internal const val COL_JOB_LINUX_ORIGIN = "linux_origin_json"
internal const val COL_JOB_SIGNAL = "termination_signal"
internal const val COL_JOB_OUTPUT_TRUNCATED = "output_truncated"
internal val JOB_COLUMNS = arrayOf(
    COL_JOB_ID, COL_JOB_KIND, COL_JOB_SURVIVAL, COL_JOB_OWNER, COL_JOB_LABEL,
    COL_JOB_STATE, COL_JOB_STARTED_AT, COL_JOB_FINISHED_AT, COL_JOB_EXIT_CODE,
    COL_JOB_PROGRESS, COL_JOB_OUTPUT_PATH, COL_JOB_OUTPUT_BYTES, COL_JOB_REMOTE_PID,
    COL_JOB_REMOTE_HOST,
    COL_JOB_DIAGNOSTIC, COL_JOB_HEARTBEAT, COL_JOB_LINUX_ORIGIN, COL_JOB_SIGNAL, COL_JOB_OUTPUT_TRUNCATED,
)
internal const val TABLE_MESSAGES = "conversation_messages"
private const val TABLE_MESSAGES_NEW = "conversation_messages_v2"
internal const val COL_SESSION_ID = "session_id"
internal const val COL_WORKSPACE_ID = "workspace_id"
internal const val COL_WORKSPACE_NAME = "name"
internal const val COL_WORKSPACE_ROOT = "root_relative_path"
internal const val COL_WORKSPACE_CREATED = "created_at"
internal const val COL_WORKSPACE_UPDATED = "updated_at"
internal const val COL_WORKSPACE_ARCHIVED = "archived_at"
internal const val COL_SESSION_ARCHIVED = "session_archived_at"
internal const val COL_SESSION_PINNED = "session_pinned_at"
internal const val COL_TITLE_MANUAL = "title_manually_set"
internal const val COL_TITLE = "title"
internal const val COL_CREATED_AT = "created_at"
internal const val COL_UPDATED_AT = "updated_at"
internal const val COL_MESSAGE_ID = "message_id"
internal const val COL_MESSAGE_ORDER = "message_order"
internal const val COL_MESSAGE_SESSION_ID = "session_id"
internal const val COL_ROLE = "role"
internal const val COL_CONTENT = "content"
internal const val COL_PARENT_SESSION_ID = "parent_session_id"
internal const val COL_SESSION_KIND = "session_kind"
internal const val COL_AGENT_LABEL = "agent_label"
internal const val COL_DEPTH = "delegation_depth"
internal val WORKSPACE_COLUMNS = arrayOf(COL_WORKSPACE_ID,COL_WORKSPACE_NAME,COL_WORKSPACE_CREATED,COL_WORKSPACE_UPDATED,COL_WORKSPACE_ARCHIVED)
internal val SESSION_COLUMNS = arrayOf(
    COL_SESSION_ID,COL_WORKSPACE_ID,COL_TITLE,COL_CREATED_AT,COL_UPDATED_AT,
    COL_SESSION_ARCHIVED,COL_SESSION_PINNED,COL_TITLE_MANUAL,
    COL_PARENT_SESSION_ID,COL_SESSION_KIND,COL_AGENT_LABEL,COL_DEPTH,
)
internal const val COL_RUN_SESSION_ID = "session_id"
internal const val COL_RUN_PARENT_SESSION_ID = "parent_session_id"
internal const val COL_RUN_LABEL = "label"
internal const val COL_RUN_STATE = "state"
internal const val COL_RUN_STARTED_AT = "started_at"
internal const val COL_RUN_DIAGNOSTIC = "diagnostic"
internal const val COL_RUN_NOTICE_ID = "notice_id"
internal const val COL_RUN_NOTICE_PARENT = "notice_parent_session_id"
internal const val COL_RUN_NOTICE_CHILD = "notice_child_session_id"
internal const val COL_RUN_NOTICE_LABEL = "notice_label"
internal const val COL_RUN_NOTICE_STATE = "notice_state"
internal const val COL_RUN_NOTICE_SUMMARY = "notice_summary"
internal const val COL_RUN_NOTICE_BODY = "notice_body"
internal const val COL_RUN_NOTICE_ACKNOWLEDGED = "notice_acknowledged"
internal val MESSAGE_COLUMNS = arrayOf(COL_MESSAGE_ID,COL_MESSAGE_SESSION_ID,COL_ROLE,COL_CONTENT,COL_CREATED_AT,COL_MESSAGE_METADATA)
internal val RUN_COLUMNS = arrayOf(
    COL_RUN_SESSION_ID,COL_RUN_PARENT_SESSION_ID,COL_RUN_LABEL,
    COL_RUN_STATE,COL_RUN_STARTED_AT,COL_RUN_DIAGNOSTIC,
    COL_RUN_NOTICE_ID,COL_RUN_NOTICE_PARENT,COL_RUN_NOTICE_CHILD,COL_RUN_NOTICE_LABEL,
    COL_RUN_NOTICE_STATE,COL_RUN_NOTICE_SUMMARY,COL_RUN_NOTICE_BODY,COL_RUN_NOTICE_ACKNOWLEDGED,
)
