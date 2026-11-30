package com.cordiact.app.conversation

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.app.attachment.AttachmentDatabaseSchema
import com.cordiact.app.attachment.AndroidAttachmentCatalog
import com.cordiact.core.attachment.AttachmentAuditSink
import com.cordiact.core.attachment.AttachmentBlobStore
import com.cordiact.core.attachment.AttachmentErrorCode
import com.cordiact.core.attachment.AttachmentException
import com.cordiact.core.attachment.AttachmentId
import com.cordiact.core.attachment.Interpretation
import com.cordiact.core.attachment.MessagePart
import com.cordiact.core.attachment.MessageParts
import com.cordiact.core.attachment.MessagePartsJson
import com.cordiact.core.context.CompactionRecord
import com.cordiact.core.conversation.AGENT_PRESET_SYSTEM_METADATA
import com.cordiact.core.conversation.AGENT_PRESET_ONLY_SYSTEM_METADATA
import com.cordiact.core.conversation.FORK_INHERITED_USER_METADATA
import com.cordiact.core.conversation.ConversationMessage
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.PersistedReplyFailure
import com.cordiact.core.conversation.normalizeSessionTitle
import com.cordiact.core.conversation.firstUserSentenceTitle
import com.cordiact.core.conversation.SessionTitleProvider
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.development.ProjectPatchReviewStore
import com.cordiact.core.subagent.AgentRunRecord
import com.cordiact.core.subagent.ChildRunState
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_NAME
import com.cordiact.core.workspace.Workspace
import java.util.UUID
import org.json.JSONObject

/** Shared durable source of truth for Workspace and conversation records. */
class AndroidConversationSessionStore(
    context: Context,
    databaseName: String = DATABASE_NAME,
    private val titleProvider: SessionTitleProvider = SessionTitleProvider(::firstUserSentenceTitle),
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DATABASE_VERSION),
    ConversationStorage {

    override val parentAgentInbox: com.cordiact.core.inbox.ParentAgentInbox = AndroidParentAgentInbox { writableDatabase }
    override val sessionProjectStore: com.cordiact.core.development.SessionProjectStore = AndroidSessionProjectStore { writableDatabase }
    override val projectPatchOperationStore: ProjectPatchReviewStore = AndroidProjectPatchOperationStore { writableDatabase }

    override fun attachments(blobs: AttachmentBlobStore, audit: AttachmentAuditSink): ConversationAttachmentStorage =
        AndroidAttachmentCatalog(this, blobs, audit)

    /**
     * Foreign keys are off by default in SQLite; the attachment tables rely on `RESTRICT` to stop a
     * message from losing its attachment silently, so they must stay enforced.
     */
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        createWorkspaceSchema(db)
        createSessionSchema(db, TABLE_SESSIONS, withDelegation = true)
        createMessageSchema(db, TABLE_MESSAGES, TABLE_SESSIONS, withOrder = true)
        createMessageOrderIndex(db)
        createToolPreferenceSchema(db)
        createPluginSettingsSchema(db)
        createAgentRunSchema(db)
        AndroidParentAgentInbox.create(db)
        AndroidSessionProjectStore.create(db)
        AndroidProjectPatchOperationStore.create(db)
        createContextCompactionSchema(db)
        createJobSchema(db)
        AttachmentDatabaseSchema.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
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
        if (newVersion > DATABASE_VERSION) throw IllegalStateException("Unsupported conversation database version $newVersion")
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
                insertWorkspaceIfMissing(db, DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, relativeRoot(DEFAULT_WORKSPACE_ID), now)
            }
            legacyIds.filter { it != DEFAULT_WORKSPACE_ID }.forEach { legacyId ->
                insertWorkspaceIfMissing(db, legacyId, "Migrated workspace", relativeRoot(legacyId), now)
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

    private fun insertWorkspaceIfMissing(db: SQLiteDatabase, id: String, name: String, root: String, now: Long) {
        val values = ContentValues().apply {
            put(COL_WORKSPACE_ID, id); put(COL_WORKSPACE_NAME, name); put(COL_WORKSPACE_ROOT, root)
            put(COL_WORKSPACE_CREATED, now); put(COL_WORKSPACE_UPDATED, now)
        }
        db.insertWithOnConflict(TABLE_WORKSPACES, null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override fun ensureDefault(nowMillis: Long): Workspace {
        val db = writableDatabase
        db.beginTransaction()
        try {
            insertWorkspaceIfMissing(db, DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, relativeRoot(DEFAULT_WORKSPACE_ID), nowMillis)
            db.execSQL("INSERT OR IGNORE INTO $TABLE_WORKSPACE_STATE(singleton,active_workspace_id) VALUES(1,?)", arrayOf(DEFAULT_WORKSPACE_ID))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return requireNotNull(getWorkspace(DEFAULT_WORKSPACE_ID))
    }

    override fun createWorkspace(id: String, name: String, rootRelativePath: String, nowMillis: Long): Workspace {
        require(id.isNotBlank() && name.isNotBlank())
        require(rootRelativePath == relativeRoot(id)) { "Workspace storage roots are host-assigned" }
        val values = ContentValues().apply {
            put(COL_WORKSPACE_ID, id); put(COL_WORKSPACE_NAME, name.trim()); put(COL_WORKSPACE_ROOT, rootRelativePath)
            put(COL_WORKSPACE_CREATED, nowMillis); put(COL_WORKSPACE_UPDATED, nowMillis)
        }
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
                    insertWorkspaceIfMissing(db, DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, relativeRoot(DEFAULT_WORKSPACE_ID), nowMillis)
                    val defaultValues = ContentValues().apply {
                        put(COL_WORKSPACE_ID, DEFAULT_WORKSPACE_ID)
                        put(COL_WORKSPACE_NAME, DEFAULT_WORKSPACE_NAME)
                        put(COL_WORKSPACE_ROOT, relativeRoot(DEFAULT_WORKSPACE_ID))
                        put(COL_WORKSPACE_CREATED, nowMillis)
                        put(COL_WORKSPACE_UPDATED, nowMillis)
                    }
                    db.insertWithOnConflict(TABLE_WORKSPACES, null, defaultValues, SQLiteDatabase.CONFLICT_IGNORE)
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
    override fun pluginSetting(workspaceId: String, pluginId: String, key: String): String? = readableDatabase.query(
        TABLE_PLUGIN_SETTINGS,
        arrayOf(COL_SETTING_VALUE),
        "$COL_WORKSPACE_ID = ? AND $COL_PLUGIN_ID = ? AND $COL_SETTING_KEY = ?",
        arrayOf(workspaceId, pluginId, key),
        null,
        null,
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    override fun putPluginSetting(workspaceId: String, pluginId: String, key: String, value: String?) {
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

    override fun create(
        id: String,
        workspaceId: String,
        title: String,
        nowMillis: Long,
        parentSessionId: String?,
        kind: SessionKind,
        agentLabel: String?,
        depth: Int,
    ): ConversationSession {
        require(id.isNotBlank() && workspaceId.isNotBlank() && title.isNotBlank())
        val db = writableDatabase
        db.beginTransaction()
        try {
            val exists = db.query(
                TABLE_WORKSPACES,
                arrayOf(COL_WORKSPACE_ID),
                "$COL_WORKSPACE_ID = ? AND $COL_WORKSPACE_ARCHIVED IS NULL",
                arrayOf(workspaceId),
                null,
                null,
                null,
            ).use { it.moveToFirst() }
            check(exists) { "Workspace '$workspaceId' does not exist or is archived" }
            val values = ContentValues().apply {
                put(COL_SESSION_ID, id)
                put(COL_WORKSPACE_ID, workspaceId)
                put(COL_TITLE, title)
                put(COL_CREATED_AT, nowMillis)
                put(COL_UPDATED_AT, nowMillis)
                // Null parent for a root conversation; SQLite keeps it NULL rather than "" so
                // the child lookup never matches a root by accident.
                put(COL_PARENT_SESSION_ID, parentSessionId)
                put(COL_SESSION_KIND, kind.name)
                put(COL_AGENT_LABEL, agentLabel)
                put(COL_DEPTH, depth)
            }
            db.insertOrThrow(TABLE_SESSIONS, null, values)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ConversationSession(
            id, workspaceId, title, nowMillis, nowMillis, parentSessionId, kind, agentLabel, depth,
        )
    }

    override fun get(sessionId: String): ConversationSession? = readableDatabase.query(
        TABLE_SESSIONS, SESSION_COLUMNS, "$COL_SESSION_ID = ?", arrayOf(sessionId), null, null, null,
    ).use { c -> if (c.moveToFirst()) c.toSession() else null }

    override fun list(workspaceId: String): List<ConversationSession> = readableDatabase.query(
        TABLE_SESSIONS,
        SESSION_COLUMNS,
        // Root conversations only: a Workspace's session list is what the user thinks of as
        // their conversations, and a fan-out would otherwise bury them under delegated tasks.
        "$COL_WORKSPACE_ID = ? AND $COL_SESSION_KIND = ?",
        arrayOf(workspaceId, SessionKind.USER.name),
        null,
        null,
        "$COL_UPDATED_AT DESC,$COL_SESSION_ID ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toSession()) } }

    override fun listChildren(parentSessionId: String): List<ConversationSession> = readableDatabase.query(
        TABLE_SESSIONS,
        SESSION_COLUMNS,
        "$COL_PARENT_SESSION_ID = ?",
        arrayOf(parentSessionId),
        null,
        null,
        "$COL_CREATED_AT ASC,$COL_SESSION_ID ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toSession()) } }

    private fun updateSessionMetadata(id: String, values: (ConversationSession) -> ContentValues): ConversationSession {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val session = requireNotNull(get(id)) { "会话不存在" }
            require(session.kind == SessionKind.USER) { "只能整理用户会话" }
            check(db.update(TABLE_SESSIONS, values(session), "$COL_SESSION_ID = ?", arrayOf(id)) == 1)
            val result = requireNotNull(get(id))
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private fun suggestedTitle(content: String): String =
        runCatching { normalizeSessionTitle(titleProvider.titleFor(content)) }.getOrElse { firstUserSentenceTitle(content) }

    override fun updateFirstUserTitleFromOriginal(sessionId: String, originalText: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val session = get(sessionId)
            if (session != null && session.kind == SessionKind.USER && !session.titleManuallySet) {
                val count = db.rawQuery("SELECT COUNT(*) FROM $TABLE_MESSAGES WHERE $COL_MESSAGE_SESSION_ID = ? AND $COL_ROLE = ?", arrayOf(sessionId, MessageRole.USER.name)).use { it.moveToFirst(); it.getLong(0) }
                if (count == 1L) db.update(TABLE_SESSIONS, ContentValues().apply { put(COL_TITLE, suggestedTitle(originalText)) }, "$COL_SESSION_ID = ?", arrayOf(sessionId))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    override fun renameSession(sessionId: String, title: String): ConversationSession {
        val normalized = normalizeSessionTitle(title)
        return updateSessionMetadata(sessionId) { ContentValues().apply { put(COL_TITLE, normalized); put(COL_TITLE_MANUAL, 1) } }
    }
    override fun archiveSession(sessionId: String, nowMillis: Long): ConversationSession =
        updateSessionMetadata(sessionId) { session -> ContentValues().apply { put(COL_SESSION_ARCHIVED, session.archivedAtMillis ?: nowMillis) } }
    override fun restoreSession(sessionId: String): ConversationSession =
        updateSessionMetadata(sessionId) { ContentValues().apply { putNull(COL_SESSION_ARCHIVED) } }
    override fun setSessionPinned(sessionId: String, pinned: Boolean, nowMillis: Long): ConversationSession =
        updateSessionMetadata(sessionId) { session -> ContentValues().apply {
            if (pinned) put(COL_SESSION_PINNED, session.pinnedAtMillis ?: nowMillis) else putNull(COL_SESSION_PINNED)
        } }

    override fun fork(
        sourceSessionId: String,
        workspaceId: String,
        id: String,
        nowMillis: Long,
        throughMessageId: String?,
    ): ConversationSession {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val source = requireNotNull(get(sourceSessionId)?.takeIf { it.workspaceId == workspaceId }) { "会话不存在" }
            require(source.kind == SessionKind.USER && source.archivedAtMillis == null) { "只能为未归档的用户会话创建分支" }
            val boundaryFilter = "$COL_MESSAGE_SESSION_ID = ? AND $COL_ROLE = ?"
            val boundaryArgs = arrayOf(sourceSessionId, MessageRole.ASSISTANT.name)
            val endOrder = db.query(
                TABLE_MESSAGES, arrayOf(COL_MESSAGE_ORDER, COL_MESSAGE_METADATA),
                if (throughMessageId == null) boundaryFilter else "$boundaryFilter AND $COL_MESSAGE_ID = ?",
                if (throughMessageId == null) boundaryArgs else boundaryArgs + throughMessageId,
                null, null, "$COL_MESSAGE_ORDER DESC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val raw = cursor.getString(1)
                    if (com.cordiact.model.providers.ConversationTurnService.isAppliedPatchReview(raw)) continue
                    val metadata = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val failure = PersistedReplyFailure.parse(metadata?.optString(PersistedReplyFailure.METADATA_FIELD))
                    if (failure == null) return@use cursor.getLong(0).toString()
                }
                throw IllegalArgumentException("会话分支需要一条已完成并保存的助手回复")
            }
            val title = "分支 · ${source.title}".take(120).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
            val result = create(id, workspaceId, title, nowMillis)
            sessionProjectStore.selection(sourceSessionId)?.let { selection ->
                sessionProjectStore.save(selection.copy(sessionId = id, trustInstructions = false,
                    approvedInstructions = emptyList(), selectionId = UUID.randomUUID().toString()))
            }
            db.query(
                TABLE_MESSAGES, arrayOf(COL_MESSAGE_ID, COL_ROLE, COL_MESSAGE_METADATA),
                "$COL_MESSAGE_SESSION_ID = ? AND $COL_ROLE IN (?, ?, ?) AND $COL_MESSAGE_ORDER <= ?",
                arrayOf(sourceSessionId, MessageRole.SYSTEM.name, MessageRole.USER.name, MessageRole.ASSISTANT.name, endOrder),
                null, null, "$COL_MESSAGE_ORDER ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val sourceMessageId = cursor.getString(0)
                    val targetMessageId = UUID.randomUUID().toString()
                    val raw = cursor.getString(2)
                    if (com.cordiact.model.providers.ConversationTurnService.isAppliedPatchReview(raw)) continue
                    val metadata = forkMessageMetadata(cursor.getString(1), raw)
                    db.execSQL(
                        "INSERT INTO $TABLE_MESSAGES (${MESSAGE_COLUMNS.joinToString()},$COL_MESSAGE_ORDER) " +
                            "SELECT ?, ?, $COL_ROLE, $COL_CONTENT, $COL_CREATED_AT, ?, $COL_MESSAGE_ORDER " +
                            "FROM $TABLE_MESSAGES WHERE $COL_MESSAGE_ID = ?",
                        arrayOf(targetMessageId, id, metadata, sourceMessageId),
                    )
                    copyForkMessageParts(db, sourceMessageId, targetMessageId)
                }
            }
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    /** Attachment references remain in the same Workspace. The original import stays the owner. */
    private fun copyForkMessageParts(db: SQLiteDatabase, sourceId: String, targetId: String) = with(AttachmentDatabaseSchema) {
        val parts = listOf(COL_ORDINAL, COL_KIND, COL_TEXT_VALUE, COL_ATTACHMENT_ID, COL_RENDITION_ID,
            COL_INTERPRETATION, COL_SCHEMA_VERSION).joinToString()
        db.execSQL(
            "INSERT INTO $TABLE_MESSAGE_PARTS ($COL_MESSAGE_ID, $parts) SELECT ?, $parts " +
                "FROM $TABLE_MESSAGE_PARTS WHERE $COL_MESSAGE_ID = ?", arrayOf(targetId, sourceId),
        )
    }

    /** Preserve how an inherited reply ended without publishing source execution evidence in the fork. */
    private fun forkMessageMetadata(role: String, raw: String?): String? {
        if (role == MessageRole.SYSTEM.name && (raw == AGENT_PRESET_SYSTEM_METADATA || raw == AGENT_PRESET_ONLY_SYSTEM_METADATA ||
                raw == com.cordiact.core.conversation.WORKSPACE_INSTRUCTIONS_SYSTEM_METADATA)) return raw
        if (role == MessageRole.USER.name) return FORK_INHERITED_USER_METADATA
        if (role != MessageRole.ASSISTANT.name || raw == null) return null
        val original = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val inherited = JSONObject()
        PersistedReplyFailure.parse(original.optString(PersistedReplyFailure.METADATA_FIELD))?.let {
            inherited.put(PersistedReplyFailure.METADATA_FIELD, it.name)
        }
        for (key in listOf("outputLimitReached", "toolLimitReached")) {
            if (original.optBoolean(key)) inherited.put(key, true)
        }
        return inherited.takeIf { it.length() != 0 }?.toString()
    }

    /** Called before inserting, under the same message transaction: metadata cannot race a rename. */
    private fun updateFirstUserTitle(db: SQLiteDatabase, id: String, role: MessageRole, content: String) {
        if (role != MessageRole.USER) return
        // A missing session must keep the caller's own "does not exist" failure path.
        val session = get(id) ?: return
        if (session.kind != SessionKind.USER || session.titleManuallySet) return
        val exists = db.rawQuery("SELECT 1 FROM $TABLE_MESSAGES WHERE $COL_MESSAGE_SESSION_ID = ? AND $COL_ROLE = ? LIMIT 1", arrayOf(id, MessageRole.USER.name)).use { it.moveToFirst() }
        if (!exists) db.update(TABLE_SESSIONS, ContentValues().apply { put(COL_TITLE, suggestedTitle(content)) }, "$COL_SESSION_ID = ?", arrayOf(id))
    }

    /** The session-order index serves the maximum lookup inside the message write transaction. */
    private fun insertMessage(
        db: SQLiteDatabase, id: String, sessionId: String, role: MessageRole, content: String,
        nowMillis: Long, metadataJson: String?,
    ) {
        val mostRecent = db.rawQuery(
            "SELECT $COL_MESSAGE_ORDER FROM $TABLE_MESSAGES WHERE $COL_MESSAGE_SESSION_ID = ? ORDER BY $COL_MESSAGE_ORDER DESC LIMIT 1",
            arrayOf(sessionId),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
        check(mostRecent < Long.MAX_VALUE) { "Conversation message order exhausted" }
        db.insertOrThrow(TABLE_MESSAGES, null, ContentValues().apply {
            put(COL_MESSAGE_ID, id)
            put(COL_MESSAGE_SESSION_ID, sessionId)
            put(COL_ROLE, role.name)
            put(COL_CONTENT, content)
            put(COL_CREATED_AT, nowMillis)
            put(COL_MESSAGE_ORDER, mostRecent + 1)
            if (metadataJson != null) put(COL_MESSAGE_METADATA, metadataJson)
        })
    }

    override fun append(
        sessionId: String,
        role: MessageRole,
        content: String,
        nowMillis: Long,
        metadataJson: String?,
    ): ConversationMessage {
        require(content.isNotBlank())
        val id = UUID.randomUUID().toString()
        val db = writableDatabase
        db.beginTransaction()
        try {
            updateFirstUserTitle(db, sessionId, role, content)
            val updated = ContentValues().apply { put(COL_UPDATED_AT, nowMillis) }
            check(db.update(TABLE_SESSIONS, updated, "$COL_SESSION_ID = ?", arrayOf(sessionId)) == 1) { "Conversation session does not exist" }
            insertMessage(db, id, sessionId, role, content, nowMillis, metadataJson)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return ConversationMessage(id, sessionId, role, content, nowMillis, metadataJson)
    }

    /**
     * Appends a message and its ordered parts in one transaction.
     *
     * The message row and the part rows are all-or-nothing: a failed part insert must not leave a
     * message that claims attachments it does not have. Attachment ids are checked against the
     * Session's Workspace inside the same transaction, so a cross-Workspace id cannot be stored.
     */
    override fun appendWithParts(
        sessionId: String,
        role: MessageRole,
        content: String,
        parts: List<MessagePart>,
        nowMillis: Long,
        metadataJson: String?,
    ): ConversationMessage {
        MessageParts.validate(parts)
        val id = UUID.randomUUID().toString()
        val db = writableDatabase
        db.beginTransaction()
        try {
            updateFirstUserTitle(db, sessionId, role, content)
            val updated = ContentValues().apply { put(COL_UPDATED_AT, nowMillis) }
            check(db.update(TABLE_SESSIONS, updated, "$COL_SESSION_ID = ?", arrayOf(sessionId)) == 1) {
                "Conversation session does not exist"
            }
            val workspaceId = db.query(
                TABLE_SESSIONS,
                arrayOf(COL_WORKSPACE_ID),
                "$COL_SESSION_ID = ?",
                arrayOf(sessionId),
                null,
                null,
                null,
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            checkNotNull(workspaceId) { "Conversation session does not exist" }

            for (part in parts.filterIsInstance<MessagePart.Attachment>()) {
                val owner = db.query(
                    AttachmentDatabaseSchema.TABLE_ATTACHMENTS,
                    arrayOf(AttachmentDatabaseSchema.COL_WORKSPACE_ID),
                    "${AttachmentDatabaseSchema.COL_ATTACHMENT_ID} = ?",
                    arrayOf(part.id.value),
                    null,
                    null,
                    null,
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                if (owner == null) {
                    throw AttachmentException(
                        AttachmentErrorCode.UNKNOWN_ATTACHMENT,
                        "Attachment ${part.id.value} was never imported",
                    )
                }
                if (owner != workspaceId) {
                    throw AttachmentException(
                        AttachmentErrorCode.CROSS_WORKSPACE,
                        "Attachment ${part.id.value} belongs to another Workspace",
                    )
                }
                val renditionId = part.renditionId
                if (renditionId != null) {
                    val renditionExists = db.query(
                        AttachmentDatabaseSchema.TABLE_RENDITIONS,
                        arrayOf(AttachmentDatabaseSchema.COL_RENDITION_ID),
                        "${AttachmentDatabaseSchema.COL_RENDITION_ID} = ? AND ${AttachmentDatabaseSchema.COL_ATTACHMENT_ID} = ?",
                        arrayOf(renditionId, part.id.value),
                        null,
                        null,
                        null,
                    ).use { it.moveToFirst() }
                    if (!renditionExists) {
                        throw AttachmentException(
                            AttachmentErrorCode.UNKNOWN_RENDITION,
                            "Rendition $renditionId does not belong to ${part.id.value}",
                        )
                    }
                }
            }

            insertMessage(db, id, sessionId, role, content, nowMillis, metadataJson)
            parts.forEachIndexed { ordinal, part ->
                val partValues = ContentValues().apply {
                    put(AttachmentDatabaseSchema.COL_MESSAGE_ID, id)
                    put(AttachmentDatabaseSchema.COL_ORDINAL, ordinal)
                    when (part) {
                        is MessagePart.Text -> {
                            put(AttachmentDatabaseSchema.COL_KIND, PART_KIND_TEXT)
                            put(AttachmentDatabaseSchema.COL_TEXT_VALUE, part.text)
                        }

                        is MessagePart.Attachment -> {
                            put(AttachmentDatabaseSchema.COL_KIND, PART_KIND_ATTACHMENT)
                            put(AttachmentDatabaseSchema.COL_ATTACHMENT_ID, part.id.value)
                            put(AttachmentDatabaseSchema.COL_INTERPRETATION, part.interpretation.name)
                            part.renditionId?.let { put(AttachmentDatabaseSchema.COL_RENDITION_ID, it) }
                        }
                    }
                    put(AttachmentDatabaseSchema.COL_SCHEMA_VERSION, MessagePartsJson.SCHEMA_VERSION)
                }
                db.insertOrThrow(AttachmentDatabaseSchema.TABLE_MESSAGE_PARTS, null, partValues)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ConversationMessage(id, sessionId, role, content, nowMillis, metadataJson, parts)
    }

    override fun messages(sessionId: String): List<ConversationMessage> {
        val parts = partsByMessage(sessionId)
        return readableDatabase.query(
            TABLE_MESSAGES, MESSAGE_COLUMNS, "$COL_MESSAGE_SESSION_ID = ?", arrayOf(sessionId), null, null,
            "$COL_MESSAGE_ORDER ASC",
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val message = c.toMessage()
                    add(message.copy(parts = parts[message.id].orEmpty()))
                }
            }
        }
    }

    /** All parts of one Session in a single query, grouped by message and kept in ordinal order. */
    private fun partsByMessage(sessionId: String): Map<String, List<MessagePart>> {
        val parts = LinkedHashMap<String, MutableList<MessagePart>>()
        readableDatabase.query(
            "${AttachmentDatabaseSchema.TABLE_MESSAGE_PARTS} p JOIN $TABLE_MESSAGES m " +
                "ON m.$COL_MESSAGE_ID = p.${AttachmentDatabaseSchema.COL_MESSAGE_ID}",
            arrayOf(
                "p.${AttachmentDatabaseSchema.COL_MESSAGE_ID}",
                "p.${AttachmentDatabaseSchema.COL_ORDINAL}",
                "p.${AttachmentDatabaseSchema.COL_KIND}",
                "p.${AttachmentDatabaseSchema.COL_TEXT_VALUE}",
                "p.${AttachmentDatabaseSchema.COL_ATTACHMENT_ID}",
                "p.${AttachmentDatabaseSchema.COL_RENDITION_ID}",
                "p.${AttachmentDatabaseSchema.COL_INTERPRETATION}",
                "p.${AttachmentDatabaseSchema.COL_SCHEMA_VERSION}",
            ),
            "m.$COL_MESSAGE_SESSION_ID = ?",
            arrayOf(sessionId),
            null,
            null,
            "p.${AttachmentDatabaseSchema.COL_MESSAGE_ID}, p.${AttachmentDatabaseSchema.COL_ORDINAL}",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val messageId = cursor.getString(0)
                val schemaVersion = cursor.getInt(7)
                if (schemaVersion > MessagePartsJson.SCHEMA_VERSION) {
                    throw AttachmentException(
                        AttachmentErrorCode.INVALID_MEDIA_TYPE,
                        "Message parts use schema $schemaVersion, newer than this app understands",
                    )
                }
                val kind = cursor.getString(2)
                val part = when (kind) {
                    PART_KIND_TEXT -> MessagePart.Text(cursor.getString(3).orEmpty())
                    PART_KIND_ATTACHMENT -> {
                        val attachmentId = cursor.getString(4)
                            ?: throw AttachmentException(
                                AttachmentErrorCode.UNKNOWN_ATTACHMENT,
                                "A stored attachment part has no attachment id",
                            )
                        val interpretationName = cursor.getString(6)
                            ?: throw AttachmentException(
                                AttachmentErrorCode.UNSUPPORTED_INTERPRETATION,
                                "A stored attachment part has no interpretation",
                            )
                        val interpretation = runCatching { Interpretation.valueOf(interpretationName) }
                            .getOrElse {
                                throw AttachmentException(
                                    AttachmentErrorCode.UNSUPPORTED_INTERPRETATION,
                                    "Unknown interpretation $interpretationName",
                                )
                            }
                        MessagePart.Attachment(
                            id = AttachmentId(attachmentId),
                            interpretation = interpretation,
                            renditionId = if (cursor.isNull(5)) null else cursor.getString(5),
                        )
                    }

                    else -> throw AttachmentException(
                        AttachmentErrorCode.INVALID_MEDIA_TYPE,
                        "Unknown stored message part kind $kind",
                    )
                }
                parts.getOrPut(messageId) { mutableListOf() }.add(part)
            }
        }
        return parts
    }

    private fun Cursor.toWorkspace() = Workspace(
        id = getString(getColumnIndexOrThrow(COL_WORKSPACE_ID)),
        name = getString(getColumnIndexOrThrow(COL_WORKSPACE_NAME)),
        createdAtMillis = getLong(getColumnIndexOrThrow(COL_WORKSPACE_CREATED)),
        updatedAtMillis = getLong(getColumnIndexOrThrow(COL_WORKSPACE_UPDATED)),
        archivedAtMillis = if (isNull(getColumnIndexOrThrow(COL_WORKSPACE_ARCHIVED))) null else getLong(getColumnIndexOrThrow(COL_WORKSPACE_ARCHIVED)),
    )

    private fun Cursor.toSession() = ConversationSession(
        id = getString(getColumnIndexOrThrow(COL_SESSION_ID)), workspaceId = getString(getColumnIndexOrThrow(COL_WORKSPACE_ID)),
        title = getString(getColumnIndexOrThrow(COL_TITLE)), createdAtMillis = getLong(getColumnIndexOrThrow(COL_CREATED_AT)),
        updatedAtMillis = getLong(getColumnIndexOrThrow(COL_UPDATED_AT)),
        archivedAtMillis = getColumnIndex(COL_SESSION_ARCHIVED).takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) },
        pinnedAtMillis = getColumnIndex(COL_SESSION_PINNED).takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) },
        titleManuallySet = getColumnIndex(COL_TITLE_MANUAL).takeIf { it >= 0 }?.let { getInt(it) != 0 } ?: false,
        parentSessionId = getColumnIndex(COL_PARENT_SESSION_ID).takeIf { it >= 0 && !isNull(it) }
            ?.let { getString(it) },
        // An unknown or missing value reads as USER: the migration default is USER, and a
        // Session whose kind cannot be parsed must stay visible rather than silently vanish
        // from the list it has always appeared in.
        kind = getColumnIndex(COL_SESSION_KIND).takeIf { it >= 0 && !isNull(it) }
            ?.let { runCatching { SessionKind.valueOf(getString(it)) }.getOrNull() }
            ?: SessionKind.USER,
        agentLabel = getColumnIndex(COL_AGENT_LABEL).takeIf { it >= 0 && !isNull(it) }?.let { getString(it) },
        depth = getColumnIndex(COL_DEPTH).takeIf { it >= 0 }?.let { getInt(it) } ?: 0,
    )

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
            $COL_RUN_DIAGNOSTIC TEXT
        )""".trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS conversation_agent_runs_parent " +
                "ON $TABLE_AGENT_RUNS($COL_RUN_PARENT_SESSION_ID,$COL_RUN_STARTED_AT)",
        )
    }

    private fun migrateV5ToV6(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            createAgentRunSchema(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun put(run: AgentRunRecord) {
        val values = ContentValues().apply {
            put(COL_RUN_SESSION_ID, run.sessionId)
            put(COL_RUN_PARENT_SESSION_ID, run.parentSessionId)
            put(COL_RUN_LABEL, run.label)
            put(COL_RUN_STATE, run.state.name)
            put(COL_RUN_STARTED_AT, run.startedAtMillis)
            put(COL_RUN_DIAGNOSTIC, run.diagnostic)
        }
        writableDatabase.insertWithOnConflict(
            TABLE_AGENT_RUNS, null, values, SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?) {
        val values = ContentValues().apply {
            put(COL_RUN_STATE, state.name)
            put(COL_RUN_DIAGNOSTIC, diagnostic)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update(TABLE_AGENT_RUNS, values, "$COL_RUN_SESSION_ID = ?", arrayOf(sessionId))
            if (state == ChildRunState.CLOSED) AndroidParentAgentInbox.discardQueued(db, sessionId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun runOf(sessionId: String): AgentRunRecord? = readableDatabase.query(
        TABLE_AGENT_RUNS, RUN_COLUMNS, "$COL_RUN_SESSION_ID = ?", arrayOf(sessionId),
        null, null, null,
    ).use { c -> if (c.moveToNext()) c.toAgentRun() else null }

    override fun runsOf(parentSessionId: String): List<AgentRunRecord> = readableDatabase.query(
        TABLE_AGENT_RUNS, RUN_COLUMNS, "$COL_RUN_PARENT_SESSION_ID = ?", arrayOf(parentSessionId),
        null, null, "$COL_RUN_STARTED_AT ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toAgentRun()) } }

    /**
     * Anything still RUNNING belongs to a process that is gone.
     *
     * There is exactly one app process, so at startup no run can legitimately be running yet.
     * Without this a child killed with the app would read as RUNNING forever and the parent would
     * wait on it indefinitely.
     */
    override fun abortRunning(): List<AgentRunRecord> {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val running = db.query(
                TABLE_AGENT_RUNS, RUN_COLUMNS, "$COL_RUN_STATE = ?", arrayOf(ChildRunState.RUNNING.name),
                null, null, "$COL_RUN_STARTED_AT ASC",
            ).use { c -> buildList { while (c.moveToNext()) add(c.toAgentRun()) } }
            running.forEach { record ->
                val values = ContentValues().apply {
                    put(COL_RUN_STATE, ChildRunState.ABORTED.name)
                    put(
                        COL_RUN_DIAGNOSTIC,
                        record.diagnostic ?: "the app was closed while this task was running",
                    )
                }
                db.update(
                    TABLE_AGENT_RUNS, values, "$COL_RUN_SESSION_ID = ?", arrayOf(record.sessionId),
                )
            }
            db.setTransactionSuccessful()
            return running.map { it.copy(state = ChildRunState.ABORTED) }
        } finally {
            db.endTransaction()
        }
    }

    override fun insert(record: CompactionRecord) {
        writableDatabase.insertOrThrow(TABLE_CONTEXT_COMPACTIONS, null, compactionValues(record))
    }

    override fun replaceActive(record: CompactionRecord, expectedIds: Set<String>): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = listActive(record.sessionId).mapTo(hashSetOf()) { it.id }
            if (current != expectedIds) return false
            db.insertOrThrow(TABLE_CONTEXT_COMPACTIONS, null, compactionValues(record))
            current.forEach { supersede(it, record.id) }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun compactionValues(record: CompactionRecord) = ContentValues().apply {
        put(COL_COMPACTION_ID, record.id)
        put(COL_COMPACTION_SESSION_ID, record.sessionId)
        put(COL_COMPACTION_START_MESSAGE_ID, record.startMessageId)
        put(COL_COMPACTION_END_MESSAGE_ID, record.endMessageId)
        put(COL_COMPACTION_SUMMARY, record.summary)
        put(COL_COMPACTION_TOKENS_BEFORE, record.tokensBefore)
        put(COL_COMPACTION_TOKENS_AFTER, record.tokensAfter)
        put(COL_COMPACTION_FALLBACK_LEVEL, record.fallbackLevel)
        put(COL_COMPACTION_CREATED_AT, record.createdAt)
        put(COL_COMPACTION_SUPERSEDED_BY, record.supersededBy)
        put(COL_COMPACTION_ACTIVE, if (record.active) 1 else 0)
    }

    override fun listActive(sessionId: String): List<CompactionRecord> = readableDatabase.query(
        TABLE_CONTEXT_COMPACTIONS, COMPACTION_COLUMNS,
        "$COL_COMPACTION_SESSION_ID = ? AND $COL_COMPACTION_ACTIVE = 1",
        arrayOf(sessionId),
        null, null, "$COL_COMPACTION_CREATED_AT ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toCompactionRecord()) } }

    override fun getCompaction(id: String): CompactionRecord? = readableDatabase.query(
        TABLE_CONTEXT_COMPACTIONS, COMPACTION_COLUMNS,
        "$COL_COMPACTION_ID = ?",
        arrayOf(id),
        null, null, null,
    ).use { c -> if (c.moveToNext()) c.toCompactionRecord() else null }

    override fun supersede(id: String, supersededBy: String) {
        val values = ContentValues().apply {
            put(COL_COMPACTION_ACTIVE, 0)
            put(COL_COMPACTION_SUPERSEDED_BY, supersededBy)
        }
        writableDatabase.update(
            TABLE_CONTEXT_COMPACTIONS, values, "$COL_COMPACTION_ID = ?", arrayOf(id),
        )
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
                FOREIGN KEY ($COL_JOB_OWNER) REFERENCES $TABLE_SESSIONS($COL_SESSION_ID) ON DELETE CASCADE
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS jobs_owner ON $TABLE_JOBS($COL_JOB_OWNER, $COL_JOB_STARTED_AT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS jobs_state ON $TABLE_JOBS($COL_JOB_STATE)")
    }

    override fun insert(snapshot: com.cordiact.core.jobs.JobSnapshot) {
        writableDatabase.insertWithOnConflict(
            TABLE_JOBS, null, snapshot.toJobValues(), SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun update(snapshot: com.cordiact.core.jobs.JobSnapshot) {
        writableDatabase.update(
            TABLE_JOBS, snapshot.toJobValues(), "$COL_JOB_ID = ?", arrayOf(snapshot.id),
        )
    }

    override fun find(jobId: String): com.cordiact.core.jobs.JobSnapshot? = readableDatabase.query(
        TABLE_JOBS, JOB_COLUMNS, "$COL_JOB_ID = ?", arrayOf(jobId), null, null, null,
    ).use { c -> if (c.moveToNext()) c.toJobSnapshot() else null }

    override fun listByOwner(ownerSessionId: String): List<com.cordiact.core.jobs.JobSnapshot> =
        readableDatabase.query(
            TABLE_JOBS, JOB_COLUMNS, "$COL_JOB_OWNER = ?", arrayOf(ownerSessionId),
            null, null, "$COL_JOB_STARTED_AT DESC",
        ).use { c -> buildList { while (c.moveToNext()) add(c.toJobSnapshot()) } }

    override fun listActive(): List<com.cordiact.core.jobs.JobSnapshot> = readableDatabase.query(
        TABLE_JOBS, JOB_COLUMNS,
        "$COL_JOB_STATE IN (?, ?, ?)",
        arrayOf(
            com.cordiact.core.jobs.JobState.PENDING.name,
            com.cordiact.core.jobs.JobState.RUNNING.name,
            com.cordiact.core.jobs.JobState.STOPPING.name,
        ),
        null, null, "$COL_JOB_STARTED_AT ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toJobSnapshot()) } }

    override fun updateHeartbeat(jobId: String, timestamp: Long) {
        val values = ContentValues().apply { put(COL_JOB_HEARTBEAT, timestamp) }
        writableDatabase.update(TABLE_JOBS, values, "$COL_JOB_ID = ?", arrayOf(jobId))
    }

    /**
     * Reconciles jobs left running by a previous process.
     *
     * A `PROCESS_LOCAL` job cannot have survived the restart, so it becomes ABORTED. A
     * `REMOTE_DETACHED` job may still be running on the far side, so it becomes
     * DETACHED_UNKNOWN: claiming either success or failure would be a guess.
     */
    override fun reconcileOnStartup(): List<com.cordiact.core.jobs.JobSnapshot> {
        val stranded = listActive()
        val reconciled = mutableListOf<com.cordiact.core.jobs.JobSnapshot>()
        val now = System.currentTimeMillis()
        for (job in stranded) {
            val updated = if (job.survival == com.cordiact.core.jobs.JobSurvival.PROCESS_LOCAL) {
                job.copy(
                    state = com.cordiact.core.jobs.JobState.ABORTED,
                    finishedAtMillis = now,
                    diagnostic = "The app was closed while this job was running; it did not survive.",
                )
            } else {
                job.copy(
                    state = com.cordiact.core.jobs.JobState.DETACHED_UNKNOWN,
                    finishedAtMillis = now,
                    diagnostic = "The app restarted. The remote process may still be running; " +
                        "use job_probe to check before assuming an outcome.",
                )
            }
            update(updated)
            reconciled.add(updated)
        }
        return reconciled
    }

    private fun com.cordiact.core.jobs.JobSnapshot.toJobValues(): ContentValues = ContentValues().apply {
        put(COL_JOB_ID, id)
        put(COL_JOB_KIND, kind.name)
        put(COL_JOB_SURVIVAL, survival.name)
        put(COL_JOB_OWNER, ownerSessionId)
        put(COL_JOB_LABEL, label)
        put(COL_JOB_STATE, state.name)
        put(COL_JOB_STARTED_AT, startedAtMillis)
        finishedAtMillis?.let { put(COL_JOB_FINISHED_AT, it) } ?: putNull(COL_JOB_FINISHED_AT)
        exitCode?.let { put(COL_JOB_EXIT_CODE, it) } ?: putNull(COL_JOB_EXIT_CODE)
        progressLine?.let { put(COL_JOB_PROGRESS, it) } ?: putNull(COL_JOB_PROGRESS)
        outputPath?.let { put(COL_JOB_OUTPUT_PATH, it) } ?: putNull(COL_JOB_OUTPUT_PATH)
        put(COL_JOB_OUTPUT_BYTES, outputBytes)
        remotePid?.let { put(COL_JOB_REMOTE_PID, it) } ?: putNull(COL_JOB_REMOTE_PID)
        remoteHostRef?.let { put(COL_JOB_REMOTE_HOST, it) } ?: putNull(COL_JOB_REMOTE_HOST)
        diagnostic?.let { put(COL_JOB_DIAGNOSTIC, it) } ?: putNull(COL_JOB_DIAGNOSTIC)
        put(COL_JOB_HEARTBEAT, lastHeartbeatAtMillis)
    }

    private fun Cursor.toJobSnapshot(): com.cordiact.core.jobs.JobSnapshot =
        com.cordiact.core.jobs.JobSnapshot(
            id = getString(getColumnIndexOrThrow(COL_JOB_ID)),
            kind = com.cordiact.core.jobs.JobKind.valueOf(getString(getColumnIndexOrThrow(COL_JOB_KIND))),
            survival = com.cordiact.core.jobs.JobSurvival.valueOf(getString(getColumnIndexOrThrow(COL_JOB_SURVIVAL))),
            state = com.cordiact.core.jobs.JobState.valueOf(getString(getColumnIndexOrThrow(COL_JOB_STATE))),
            label = getString(getColumnIndexOrThrow(COL_JOB_LABEL)),
            ownerSessionId = getString(getColumnIndexOrThrow(COL_JOB_OWNER)),
            startedAtMillis = getLong(getColumnIndexOrThrow(COL_JOB_STARTED_AT)),
            finishedAtMillis = getColumnIndex(COL_JOB_FINISHED_AT)
                .takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) },
            exitCode = getColumnIndex(COL_JOB_EXIT_CODE)
                .takeIf { it >= 0 && !isNull(it) }?.let { getInt(it) },
            progressLine = getColumnIndex(COL_JOB_PROGRESS)
                .takeIf { it >= 0 && !isNull(it) }?.let { getString(it) },
            outputPath = getColumnIndex(COL_JOB_OUTPUT_PATH)
                .takeIf { it >= 0 && !isNull(it) }?.let { getString(it) },
            outputBytes = getLong(getColumnIndexOrThrow(COL_JOB_OUTPUT_BYTES)),
            remotePid = getColumnIndex(COL_JOB_REMOTE_PID)
                .takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) },
            remoteHostRef = getColumnIndex(COL_JOB_REMOTE_HOST)
                .takeIf { it >= 0 && !isNull(it) }?.let { getString(it) },
            diagnostic = getColumnIndex(COL_JOB_DIAGNOSTIC)
                .takeIf { it >= 0 && !isNull(it) }?.let { getString(it) },
            lastHeartbeatAtMillis = getLong(getColumnIndexOrThrow(COL_JOB_HEARTBEAT)),
        )

    private fun Cursor.toCompactionRecord(): CompactionRecord = CompactionRecord(
        id = getString(getColumnIndexOrThrow(COL_COMPACTION_ID)),
        sessionId = getString(getColumnIndexOrThrow(COL_COMPACTION_SESSION_ID)),
        startMessageId = getString(getColumnIndexOrThrow(COL_COMPACTION_START_MESSAGE_ID)),
        endMessageId = getString(getColumnIndexOrThrow(COL_COMPACTION_END_MESSAGE_ID)),
        summary = getString(getColumnIndexOrThrow(COL_COMPACTION_SUMMARY)),
        tokensBefore = getInt(getColumnIndexOrThrow(COL_COMPACTION_TOKENS_BEFORE)),
        tokensAfter = getInt(getColumnIndexOrThrow(COL_COMPACTION_TOKENS_AFTER)),
        fallbackLevel = getInt(getColumnIndexOrThrow(COL_COMPACTION_FALLBACK_LEVEL)),
        createdAt = getLong(getColumnIndexOrThrow(COL_COMPACTION_CREATED_AT)),
        supersededBy = getColumnIndex(COL_COMPACTION_SUPERSEDED_BY)
            .takeIf { it >= 0 && !isNull(it) }?.let { getString(it) },
        active = getInt(getColumnIndexOrThrow(COL_COMPACTION_ACTIVE)) == 1,
    )

    private fun Cursor.toAgentRun() = AgentRunRecord(
        sessionId = getString(getColumnIndexOrThrow(COL_RUN_SESSION_ID)),
        parentSessionId = getString(getColumnIndexOrThrow(COL_RUN_PARENT_SESSION_ID)),
        label = getString(getColumnIndexOrThrow(COL_RUN_LABEL)),
        state = runCatching {
            ChildRunState.valueOf(getString(getColumnIndexOrThrow(COL_RUN_STATE)))
        }.getOrDefault(ChildRunState.UNTRACKED),
        startedAtMillis = getLong(getColumnIndexOrThrow(COL_RUN_STARTED_AT)),
        diagnostic = getColumnIndex(COL_RUN_DIAGNOSTIC)
            .takeIf { it >= 0 && !isNull(it) }
            ?.let { getString(it) },
    )

    private fun Cursor.toMessage(): ConversationMessage {
        val metadataIndex = getColumnIndex(COL_MESSAGE_METADATA)
        return ConversationMessage(
            id = getString(getColumnIndexOrThrow(COL_MESSAGE_ID)),
            sessionId = getString(getColumnIndexOrThrow(COL_MESSAGE_SESSION_ID)),
            role = MessageRole.valueOf(getString(getColumnIndexOrThrow(COL_ROLE))),
            content = getString(getColumnIndexOrThrow(COL_CONTENT)),
            createdAtMillis = getLong(getColumnIndexOrThrow(COL_CREATED_AT)),
            metadataJson = if (metadataIndex >= 0 && !isNull(metadataIndex)) getString(metadataIndex) else null,
        )
    }

    private fun relativeRoot(id: String): String = "workspaces/${UUID.nameUUIDFromBytes(id.toByteArray())}"

    private companion object {
        const val DATABASE_NAME = "cordiact-conversations.db"
        const val DATABASE_VERSION = 16
        const val TABLE_WORKSPACES = "workspaces"
        const val TABLE_TOOL_PREFERENCES = "workspace_tool_preferences"
        const val TABLE_PLUGIN_SETTINGS = "workspace_plugin_settings"
        const val COL_PLUGIN_ID = "plugin_id"
        const val COL_SETTING_KEY = "setting_key"
        const val COL_SETTING_VALUE = "setting_value"
        const val COL_MESSAGE_METADATA = "metadata_json"
        const val COL_TOOL_ID = "tool_id"
        const val COL_TOOL_ENABLED = "enabled"
        const val COL_TOOL_UPDATED = "updated_at"
        const val TABLE_WORKSPACE_STATE = "workspace_state"
        const val TABLE_SESSIONS = "conversation_sessions"
        const val TABLE_SESSIONS_NEW = "conversation_sessions_v2"
        const val TABLE_AGENT_RUNS = "conversation_agent_runs"
        const val TABLE_CONTEXT_COMPACTIONS = "context_compactions"
        const val COL_COMPACTION_ID = "id"
        const val COL_COMPACTION_SESSION_ID = "session_id"
        const val COL_COMPACTION_START_MESSAGE_ID = "start_message_id"
        const val COL_COMPACTION_END_MESSAGE_ID = "end_message_id"
        const val COL_COMPACTION_SUMMARY = "summary"
        const val COL_COMPACTION_TOKENS_BEFORE = "tokens_before"
        const val COL_COMPACTION_TOKENS_AFTER = "tokens_after"
        const val COL_COMPACTION_FALLBACK_LEVEL = "fallback_level"
        const val COL_COMPACTION_CREATED_AT = "created_at"
        const val COL_COMPACTION_SUPERSEDED_BY = "superseded_by"
        const val COL_COMPACTION_ACTIVE = "active"
        val COMPACTION_COLUMNS = arrayOf(
            COL_COMPACTION_ID, COL_COMPACTION_SESSION_ID,
            COL_COMPACTION_START_MESSAGE_ID, COL_COMPACTION_END_MESSAGE_ID,
            COL_COMPACTION_SUMMARY, COL_COMPACTION_TOKENS_BEFORE,
            COL_COMPACTION_TOKENS_AFTER, COL_COMPACTION_FALLBACK_LEVEL,
            COL_COMPACTION_CREATED_AT, COL_COMPACTION_SUPERSEDED_BY,
            COL_COMPACTION_ACTIVE,
        )
        const val TABLE_JOBS = "jobs"
        const val COL_JOB_ID = "id"
        const val COL_JOB_KIND = "kind"
        const val COL_JOB_SURVIVAL = "survival"
        const val COL_JOB_OWNER = "owner_session_id"
        const val COL_JOB_LABEL = "label"
        const val COL_JOB_STATE = "state"
        const val COL_JOB_STARTED_AT = "started_at"
        const val COL_JOB_FINISHED_AT = "finished_at"
        const val COL_JOB_EXIT_CODE = "exit_code"
        const val COL_JOB_PROGRESS = "progress_line"
        const val COL_JOB_OUTPUT_PATH = "output_path"
        const val COL_JOB_OUTPUT_BYTES = "output_bytes"
        const val COL_JOB_REMOTE_PID = "remote_pid"
        const val COL_JOB_REMOTE_HOST = "remote_host_ref"
        const val COL_JOB_DIAGNOSTIC = "diagnostic"
        const val COL_JOB_HEARTBEAT = "last_heartbeat_at"
        val JOB_COLUMNS = arrayOf(
            COL_JOB_ID, COL_JOB_KIND, COL_JOB_SURVIVAL, COL_JOB_OWNER, COL_JOB_LABEL,
            COL_JOB_STATE, COL_JOB_STARTED_AT, COL_JOB_FINISHED_AT, COL_JOB_EXIT_CODE,
            COL_JOB_PROGRESS, COL_JOB_OUTPUT_PATH, COL_JOB_OUTPUT_BYTES, COL_JOB_REMOTE_PID,
            COL_JOB_REMOTE_HOST,
            COL_JOB_DIAGNOSTIC, COL_JOB_HEARTBEAT,
        )
        const val TABLE_MESSAGES = "conversation_messages"
        const val TABLE_MESSAGES_NEW = "conversation_messages_v2"
        const val COL_SESSION_ID = "session_id"
        const val COL_WORKSPACE_ID = "workspace_id"
        const val COL_WORKSPACE_NAME = "name"
        const val COL_WORKSPACE_ROOT = "root_relative_path"
        const val COL_WORKSPACE_CREATED = "created_at"
        const val COL_WORKSPACE_UPDATED = "updated_at"
        const val COL_WORKSPACE_ARCHIVED = "archived_at"
        const val COL_SESSION_ARCHIVED = "session_archived_at"
        const val COL_SESSION_PINNED = "session_pinned_at"
        const val COL_TITLE_MANUAL = "title_manually_set"
        const val COL_TITLE = "title"
        const val COL_CREATED_AT = "created_at"
        const val COL_UPDATED_AT = "updated_at"
        const val COL_MESSAGE_ID = "message_id"
        const val COL_MESSAGE_ORDER = "message_order"
        const val COL_MESSAGE_SESSION_ID = "session_id"
        const val COL_ROLE = "role"
        const val COL_CONTENT = "content"
        const val COL_PARENT_SESSION_ID = "parent_session_id"
        const val COL_SESSION_KIND = "session_kind"
        const val COL_AGENT_LABEL = "agent_label"
        const val COL_DEPTH = "delegation_depth"
        val WORKSPACE_COLUMNS = arrayOf(COL_WORKSPACE_ID,COL_WORKSPACE_NAME,COL_WORKSPACE_CREATED,COL_WORKSPACE_UPDATED,COL_WORKSPACE_ARCHIVED)
        val SESSION_COLUMNS = arrayOf(
            COL_SESSION_ID,COL_WORKSPACE_ID,COL_TITLE,COL_CREATED_AT,COL_UPDATED_AT,
            COL_SESSION_ARCHIVED,COL_SESSION_PINNED,COL_TITLE_MANUAL,
            COL_PARENT_SESSION_ID,COL_SESSION_KIND,COL_AGENT_LABEL,COL_DEPTH,
        )
        const val COL_RUN_SESSION_ID = "session_id"
        const val COL_RUN_PARENT_SESSION_ID = "parent_session_id"
        const val COL_RUN_LABEL = "label"
        const val COL_RUN_STATE = "state"
        const val COL_RUN_STARTED_AT = "started_at"
        const val COL_RUN_DIAGNOSTIC = "diagnostic"
        val MESSAGE_COLUMNS = arrayOf(COL_MESSAGE_ID,COL_MESSAGE_SESSION_ID,COL_ROLE,COL_CONTENT,COL_CREATED_AT,COL_MESSAGE_METADATA)
        const val PART_KIND_TEXT = "text"
        const val PART_KIND_ATTACHMENT = "attachment"
        val RUN_COLUMNS = arrayOf(
            COL_RUN_SESSION_ID,COL_RUN_PARENT_SESSION_ID,COL_RUN_LABEL,
            COL_RUN_STATE,COL_RUN_STARTED_AT,COL_RUN_DIAGNOSTIC,
        )
    }
}
