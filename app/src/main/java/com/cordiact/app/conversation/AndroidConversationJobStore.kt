package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.jobs.JobKind
import com.cordiact.core.jobs.JobSnapshot
import com.cordiact.core.jobs.JobState
import com.cordiact.core.jobs.JobStore
import com.cordiact.core.jobs.JobSurvival
import com.cordiact.core.jobs.LinuxJobOrigin
import com.cordiact.core.jobs.afterWorkerLost
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxSignal
import org.json.JSONArray
import org.json.JSONObject

internal class AndroidConversationJobStore(private val database: SQLiteOpenHelper) : JobStore {
    private val readableDatabase get() = database.readableDatabase
    private val writableDatabase get() = database.writableDatabase

    override fun insert(snapshot: JobSnapshot) {
        writableDatabase.insertOrThrow(TABLE_JOBS, null, snapshot.toJobValues())
    }

    override fun update(snapshot: JobSnapshot) {
        writableDatabase.update(
            TABLE_JOBS, snapshot.toJobValues(), "$COL_JOB_ID = ?", arrayOf(snapshot.id),
        )
    }

    override fun find(jobId: String): JobSnapshot? = readableDatabase.query(
        TABLE_JOBS, JOB_COLUMNS, "$COL_JOB_ID = ?", arrayOf(jobId), null, null, null,
    ).use { c -> if (c.moveToNext()) c.toJobSnapshot() else null }

    override fun listByOwner(ownerSessionId: String): List<JobSnapshot> =
        readableDatabase.query(
            TABLE_JOBS, JOB_COLUMNS, "$COL_JOB_OWNER = ?", arrayOf(ownerSessionId),
            null, null, "$COL_JOB_STARTED_AT DESC",
        ).use { c -> buildList { while (c.moveToNext()) add(c.toJobSnapshot()) } }

    override fun listActive(): List<JobSnapshot> = readableDatabase.query(
        TABLE_JOBS, JOB_COLUMNS,
        "$COL_JOB_STATE IN (?, ?, ?)",
        arrayOf(
            JobState.PENDING.name,
            JobState.RUNNING.name,
            JobState.STOPPING.name,
        ),
        null, null, "$COL_JOB_STARTED_AT ASC",
    ).use { c -> buildList { while (c.moveToNext()) add(c.toJobSnapshot()) } }

    override fun updateHeartbeat(jobId: String, timestamp: Long) {
        val values = ContentValues().apply { put(COL_JOB_HEARTBEAT, timestamp) }
        writableDatabase.update(TABLE_JOBS, values, "$COL_JOB_ID = ?", arrayOf(jobId))
    }

    override fun reconcileOnStartup(): List<JobSnapshot> {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val reconciled = listActive().map { job -> job.afterWorkerLost(now).also(::update) }
            db.setTransactionSuccessful()
            return reconciled
        } finally {
            db.endTransaction()
        }
    }

    private fun JobSnapshot.toJobValues(): ContentValues = ContentValues().apply {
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
        put(COL_JOB_LINUX_ORIGIN, linuxOrigin?.toJson())
        put(COL_JOB_SIGNAL, signal?.name)
        put(COL_JOB_OUTPUT_TRUNCATED, if (outputTruncated) 1 else 0)
    }

    private fun Cursor.toJobSnapshot(): JobSnapshot =
        JobSnapshot(
            id = getString(getColumnIndexOrThrow(COL_JOB_ID)),
            kind = JobKind.valueOf(getString(getColumnIndexOrThrow(COL_JOB_KIND))),
            survival = JobSurvival.valueOf(getString(getColumnIndexOrThrow(COL_JOB_SURVIVAL))),
            state = JobState.valueOf(getString(getColumnIndexOrThrow(COL_JOB_STATE))),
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
            linuxOrigin = getString(getColumnIndexOrThrow(COL_JOB_LINUX_ORIGIN))?.let(::readLinuxOrigin),
            signal = getString(getColumnIndexOrThrow(COL_JOB_SIGNAL))?.let(LinuxSignal::valueOf),
            outputTruncated = getInt(getColumnIndexOrThrow(COL_JOB_OUTPUT_TRUNCATED)) != 0,
        )

    private fun LinuxJobOrigin.toJson(): String = JSONObject()
        .put("workspace", workspaceId)
        .put("runtime", runtimeKind.name)
        .put("runtimeSession", runtimeSessionId)
        .put("rootfsSha256", rootfsSha256)
        .put("argv", JSONArray(argv))
        .put("cwd", cwd)
        .put("operation", operation.name)
        .put("background", background)
        .put("projectId", projectId)
        .put("projectCwd", projectCwd)
        .toString()

    private fun readLinuxOrigin(value: String): LinuxJobOrigin {
        val json = JSONObject(value)
        val argv = json.getJSONArray("argv")
        return LinuxJobOrigin(
            workspaceId = json.getString("workspace"),
            runtimeKind = LinuxRuntimeKind.valueOf(json.getString("runtime")),
            runtimeSessionId = json.getString("runtimeSession"),
            rootfsSha256 = json.getString("rootfsSha256"),
            argv = List(argv.length()) { argv.getString(it) },
            cwd = json.getString("cwd"),
            operation = json.optString("operation", com.cordiact.core.jobs.LinuxJobOperation.COMMAND.name)
                .let(com.cordiact.core.jobs.LinuxJobOperation::valueOf),
            background = json.optBoolean("background", false),
            projectId = json.takeUnless { it.isNull("projectId") }?.optString("projectId")?.takeIf { it.isNotBlank() },
            projectCwd = json.takeUnless { it.isNull("projectCwd") }?.optString("projectCwd")?.takeIf { it.isNotBlank() },
        )
    }
}
