package com.cordiact.app.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal data class MemoryEntry(
    val id: String,
    val text: String,
    val sources: Set<String> = emptySet(),
    val name: String = "",
    val approved: Boolean = false,
    val correctionFor: String = "",
    val correctionSources: Set<String> = emptySet(),
)

internal data class MemoryEvidence(
    val sessionId: String,
    val revision: String,
    val title: String,
    val text: String,
    val generated: Long,
    val uses: Int = 0,
    val lastUsed: Long = 0,
)

internal data class MemoryWorkspace(
    val enabled: Boolean = false,
    val allowExternal: Boolean = false,
    val since: Long = 0,
    val revision: Long = 0,
    val dirty: Boolean = false,
    val evidence: Map<String, MemoryEvidence> = emptyMap(),
    val publishedEvidence: Map<String, MemoryEvidence> = emptyMap(),
    val entries: List<MemoryEntry> = emptyList(),
    val notes: List<MemoryEntry> = emptyList(),
    val skills: List<MemoryEntry> = emptyList(),
) {
    fun withoutSources(sources: Set<String>) = copy(
        dirty = dirty || sources.any(evidence::containsKey),
        evidence = evidence - sources,
        publishedEvidence = publishedEvidence - sources,
        entries = entries.filter { entry -> entry.sources.none(sources::contains) },
        skills = skills.filter { entry -> entry.sources.none(sources::contains) },
    )

    fun visibleEntries(): List<MemoryEntry> {
        val corrected = notes.mapNotNull { it.correctionFor.takeIf(String::isNotEmpty) }.toSet()
        return notes + entries.filterNot { it.id in corrected }
    }
}

internal data class MemorySession(
    val read: Boolean = true,
    val contribute: Boolean = true,
    val external: Boolean = false,
    val crossWorkspace: Boolean = false,
    val completed: Long = 0,
    val attempted: String = "",
    val observations: List<String> = emptyList(),
)

internal data class MemoryProposal(
    val id: String,
    val sessionId: String,
    val action: String,
    val target: String,
    val text: String,
)

internal class WorkspaceMemoryDatabase(context: Context, path: String) :
    SQLiteOpenHelper(context.applicationContext, path, null, 1) {
    private val changes = MutableStateFlow(0L)
    val updates = changes.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE memory_workspace (id TEXT PRIMARY KEY, payload TEXT NOT NULL, staged TEXT NOT NULL, published TEXT NOT NULL)")
        db.execSQL("CREATE TABLE memory_session (workspace TEXT NOT NULL, id TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(workspace,id))")
        db.execSQL("CREATE TABLE memory_proposal (workspace TEXT NOT NULL, id TEXT NOT NULL, session TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(workspace,id))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Unsupported workspace memory migration: $oldVersion to $newVersion")

    fun workspace(id: String) = read { workspace(id) }
    fun session(workspace: String, id: String) = read { session(workspace, id) }
    fun proposals(workspace: String, session: String) = read { proposals(workspace, session) }

    fun workspaceIds(): List<String> = readableDatabase.rawQuery("SELECT id FROM memory_workspace", null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    private fun <T> read(block: Transaction.() -> T): T = Transaction(readableDatabase).block()

    @Synchronized
    fun <T> change(block: Transaction.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        val result = try {
            Transaction(db).block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
        changes.value += 1
        return result
    }

    internal class Transaction(private val db: SQLiteDatabase) {
        fun workspace(id: String): MemoryWorkspace = db.rawQuery(
            "SELECT payload FROM memory_workspace WHERE id=? UNION ALL " +
                "SELECT staged FROM memory_workspace WHERE id=? UNION ALL SELECT published FROM memory_workspace WHERE id=?",
            arrayOf(id, id, id),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use MemoryWorkspace()
            val state = decodeWorkspace(JSONObject(cursor.getString(0)))
            check(cursor.moveToNext())
            val staged = decodeEvidence(JSONArray(cursor.getString(0)))
            check(cursor.moveToNext())
            state.copy(evidence = staged, publishedEvidence = decodeEvidence(JSONArray(cursor.getString(0))))
        }

        fun save(id: String, state: MemoryWorkspace) {
            val values = ContentValues().apply {
                put("id", id)
                put("payload", encodeWorkspace(state).toString())
                put("staged", encodeEvidence(state.evidence).toString())
                put("published", encodeEvidence(state.publishedEvidence).toString())
            }
            check(db.insertWithOnConflict("memory_workspace", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
        }

        fun session(workspace: String, id: String): MemorySession =
            get("memory_session", "workspace=? AND id=?", arrayOf(workspace, id))?.let(::decodeSession) ?: MemorySession()

        fun save(workspace: String, id: String, session: MemorySession) =
            put("memory_session", encodeSession(session), "workspace" to workspace, "id" to id)

        fun externalSessions(workspace: String): Set<String> =
            db.query("memory_session", arrayOf("id", "payload"), "workspace=?", arrayOf(workspace), null, null, null).use { cursor ->
                buildSet {
                    while (cursor.moveToNext()) if (decodeSession(JSONObject(cursor.getString(1))).external) add(cursor.getString(0))
                }
            }

        fun proposals(workspace: String, session: String): List<MemoryProposal> =
            db.query("memory_proposal", arrayOf("id", "payload"), "workspace=? AND session=?",
                arrayOf(workspace, session), null, null, "rowid DESC", "10").use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val data = JSONObject(cursor.getString(1))
                        add(MemoryProposal(cursor.getString(0), session, data.getString("action"), data.getString("target"), data.getString("text")))
                    }
                }
            }

        fun save(workspace: String, proposal: MemoryProposal) = put(
            "memory_proposal", JSONObject().put("action", proposal.action).put("target", proposal.target).put("text", proposal.text),
            "workspace" to workspace, "id" to proposal.id, "session" to proposal.sessionId,
        )

        fun removeProposal(workspace: String, id: String) {
            db.delete("memory_proposal", "workspace=? AND id=?", arrayOf(workspace, id))
        }

        fun clearObservations(workspace: String) {
            val sessions = db.query("memory_session", arrayOf("id", "payload"), "workspace=?", arrayOf(workspace),
                null, null, null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0) to decodeSession(JSONObject(cursor.getString(1))))
                }
            }
            for ((id, session) in sessions) {
                if (session.observations.isNotEmpty()) save(workspace, id, session.copy(observations = emptyList()))
            }
        }

        fun removeProposals(workspace: String, session: String? = null) {
            if (session == null) db.delete("memory_proposal", "workspace=?", arrayOf(workspace))
            else db.delete("memory_proposal", "workspace=? AND session=?", arrayOf(workspace, session))
        }

        private fun get(table: String, where: String, args: Array<String>): JSONObject? =
            db.query(table, arrayOf("payload"), where, args, null, null, null).use { cursor ->
                if (cursor.moveToFirst()) JSONObject(cursor.getString(0)) else null
            }

        private fun put(table: String, data: JSONObject, vararg keys: Pair<String, String>) {
            val values = ContentValues().apply {
                keys.forEach { (key, value) -> put(key, value) }
                put("payload", data.toString())
            }
            check(db.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
        }
    }
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)
internal fun JSONArray.strings(): List<String> = (0 until length()).map { index ->
    get(index) as? String ?: error("Expected a string")
}

private fun encodeEntry(entry: MemoryEntry) = JSONObject().put("id", entry.id).put("text", entry.text)
    .put("sources", JSONArray(entry.sources.toList())).put("name", entry.name)
    .put("approved", entry.approved).put("correctionFor", entry.correctionFor)
    .put("correctionSources", JSONArray(entry.correctionSources.toList()))

private fun decodeEntry(data: JSONObject) = MemoryEntry(
    data.getString("id"), data.getString("text"), data.getJSONArray("sources").strings().toSet(),
    data.getString("name"), data.getBoolean("approved"), data.optString("correctionFor"),
    data.optJSONArray("correctionSources")?.strings().orEmpty().toSet(),
)

private fun encodeWorkspace(state: MemoryWorkspace) = JSONObject()
    .put("enabled", state.enabled).put("external", state.allowExternal).put("since", state.since)
    .put("revision", state.revision).put("dirty", state.dirty)
    .put("entries", JSONArray(state.entries.map(::encodeEntry)))
    .put("notes", JSONArray(state.notes.map(::encodeEntry)))
    .put("skills", JSONArray(state.skills.map(::encodeEntry)))

private fun encodeEvidence(evidence: Map<String, MemoryEvidence>) = JSONArray(evidence.values.map {
    JSONObject().put("id", it.sessionId).put("rev", it.revision).put("title", it.title).put("text", it.text)
        .put("generated", it.generated).put("uses", it.uses).put("used", it.lastUsed)
})

private fun decodeEvidence(data: JSONArray) = data.objects().map {
    MemoryEvidence(it.getString("id"), it.getString("rev"), it.getString("title"), it.getString("text"),
        it.getLong("generated"), it.getInt("uses"), it.getLong("used"))
}.associateBy { it.sessionId }

private fun decodeWorkspace(data: JSONObject) = MemoryWorkspace(
    enabled = data.getBoolean("enabled"),
    allowExternal = data.getBoolean("external"),
    since = data.getLong("since"),
    revision = data.getLong("revision"),
    dirty = data.getBoolean("dirty"),
    entries = data.getJSONArray("entries").objects().map(::decodeEntry),
    notes = data.getJSONArray("notes").objects().map(::decodeEntry),
    skills = data.getJSONArray("skills").objects().map(::decodeEntry),
)

private fun encodeSession(session: MemorySession) = JSONObject()
    .put("read", session.read).put("contribute", session.contribute).put("external", session.external)
    .put("cross", session.crossWorkspace).put("completed", session.completed).put("attempted", session.attempted)
    .put("observations", JSONArray(session.observations))

private fun decodeSession(data: JSONObject) = MemorySession(
    data.getBoolean("read"), data.getBoolean("contribute"), data.getBoolean("external"),
    data.getBoolean("cross"), data.getLong("completed"), data.getString("attempted"),
    data.getJSONArray("observations").strings(),
)
