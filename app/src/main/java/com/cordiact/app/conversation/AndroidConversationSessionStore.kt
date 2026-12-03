package com.cordiact.app.conversation

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.app.attachment.AndroidAttachmentCatalog
import com.cordiact.app.attachment.AttachmentDatabaseSchema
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
import com.cordiact.core.conversation.AGENT_PRESET_ONLY_SYSTEM_METADATA
import com.cordiact.core.conversation.AGENT_PRESET_SYSTEM_METADATA
import com.cordiact.core.conversation.ConversationMessage
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.FORK_INHERITED_USER_METADATA
import com.cordiact.core.conversation.MessageRole
import com.cordiact.core.conversation.PersistedReplyFailure
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.conversation.SessionTitleProvider
import com.cordiact.core.conversation.firstUserSentenceTitle
import com.cordiact.core.conversation.normalizeSessionTitle
import com.cordiact.core.development.ProjectPatchReviewStore
import com.cordiact.core.jobs.JobSnapshot
import com.cordiact.core.subagent.AgentRunRecord
import com.cordiact.core.subagent.ChildNotice
import com.cordiact.core.subagent.ChildRunState
import org.json.JSONObject
import java.util.UUID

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


    private val workspaceRecords = AndroidConversationWorkspaceRecords(this)
    private val agentRuns = AndroidConversationAgentRunStore(this)
    private val compactions = AndroidContextCompactionStore(this)
    private val jobs = AndroidConversationJobStore(this)

    override fun onCreate(db: SQLiteDatabase) = ConversationDatabaseSchema.create(db)

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        ConversationDatabaseSchema.upgrade(db, oldVersion, newVersion)

    override fun ensureDefault(nowMillis: Long) = workspaceRecords.ensureDefault(nowMillis)
    override fun createWorkspace(id: String, name: String, rootRelativePath: String, nowMillis: Long) =
        workspaceRecords.createWorkspace(id, name, rootRelativePath, nowMillis)
    override fun getWorkspace(id: String) = workspaceRecords.getWorkspace(id)
    override fun listWorkspaces(includeArchived: Boolean) = workspaceRecords.listWorkspaces(includeArchived)
    override fun renameWorkspace(id: String, name: String, nowMillis: Long) = workspaceRecords.renameWorkspace(id, name, nowMillis)
    override fun archiveWorkspace(id: String, nowMillis: Long) = workspaceRecords.archiveWorkspace(id, nowMillis)
    override fun restoreWorkspace(id: String, nowMillis: Long) = workspaceRecords.restoreWorkspace(id, nowMillis)
    override fun selectWorkspace(id: String, nowMillis: Long) = workspaceRecords.selectWorkspace(id, nowMillis)
    override fun activeWorkspace() = workspaceRecords.activeWorkspace()
    override fun rootRelativePath(id: String) = workspaceRecords.rootRelativePath(id)
    override fun isEnabled(workspaceId: String, toolId: String) = workspaceRecords.isEnabled(workspaceId, toolId)
    override fun setEnabled(workspaceId: String, toolId: String, enabled: Boolean?) = workspaceRecords.setEnabled(workspaceId, toolId, enabled)
    override fun pluginSetting(workspaceId: String, pluginId: String, key: String) = workspaceRecords.pluginSetting(workspaceId, pluginId, key)
    override fun putPluginSetting(workspaceId: String, pluginId: String, key: String, value: String?) =
        workspaceRecords.putPluginSetting(workspaceId, pluginId, key, value)
    override fun findSessionWorkspace(id: String) = workspaceRecords.findSessionWorkspace(id)

    override fun put(run: AgentRunRecord) = agentRuns.put(run)
    override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?) = agentRuns.updateState(sessionId, state, diagnostic)
    override fun updateState(sessionId: String, state: ChildRunState, diagnostic: String?, notice: ChildNotice?) =
        agentRuns.updateState(sessionId, state, diagnostic, notice)
    override fun runOf(sessionId: String) = agentRuns.runOf(sessionId)
    override fun runsOf(parentSessionId: String) = agentRuns.runsOf(parentSessionId)
    override fun pendingNotices() = agentRuns.pendingNotices()
    override fun acknowledgeNotices(parentSessionId: String, ids: List<String>) = agentRuns.acknowledgeNotices(parentSessionId, ids)
    override fun abortRunning() = agentRuns.abortRunning()

    override fun insert(record: CompactionRecord) = compactions.insert(record)
    override fun replaceActive(record: CompactionRecord, expectedIds: Set<String>) = compactions.replaceActive(record, expectedIds)
    override fun listActive(sessionId: String) = compactions.listActive(sessionId)
    override fun getCompaction(id: String) = compactions.getCompaction(id)
    override fun supersede(id: String, supersededBy: String) = compactions.supersede(id, supersededBy)

    override fun insert(snapshot: JobSnapshot) = jobs.insert(snapshot)
    override fun update(snapshot: JobSnapshot) = jobs.update(snapshot)
    override fun find(jobId: String) = jobs.find(jobId)
    override fun listByOwner(ownerSessionId: String) = jobs.listByOwner(ownerSessionId)
    override fun listActive() = jobs.listActive()
    override fun updateHeartbeat(jobId: String, timestamp: Long) = jobs.updateHeartbeat(jobId, timestamp)
    override fun reconcileOnStartup() = jobs.reconcileOnStartup()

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

    private fun touchSessionForMessage(
        db: SQLiteDatabase, sessionId: String, role: MessageRole, content: String, nowMillis: Long,
    ) {
        updateFirstUserTitle(db, sessionId, role, content)
        val updated = ContentValues().apply { put(COL_UPDATED_AT, nowMillis) }
        check(db.update(TABLE_SESSIONS, updated, "$COL_SESSION_ID = ?", arrayOf(sessionId)) == 1) {
            "Conversation session does not exist"
        }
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
            touchSessionForMessage(db, sessionId, role, content, nowMillis)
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
            touchSessionForMessage(db, sessionId, role, content, nowMillis)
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

    private companion object {
        const val DATABASE_NAME = "cordiact-conversations.db"
        const val PART_KIND_TEXT = "text"
        const val PART_KIND_ATTACHMENT = "attachment"
    }
}
