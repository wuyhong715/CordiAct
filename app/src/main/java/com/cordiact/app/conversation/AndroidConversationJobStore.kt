package com.cordiact.app.conversation

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.cordiact.core.jobs.JobKind
import com.cordiact.core.jobs.JobSnapshot
import com.cordiact.core.jobs.JobState
import com.cordiact.core.jobs.JobStore
import com.cordiact.core.jobs.JobSurvival

internal class AndroidConversationJobStore(private val database: SQLiteOpenHelper) : JobStore {
    private val readableDatabase get() = database.readableDatabase
    private val writableDatabase get() = database.writableDatabase

    override fun insert(snapshot: JobSnapshot) {
        writableDatabase.insertWithOnConflict(
            TABLE_JOBS, null, snapshot.toJobValues(), SQLiteDatabase.CONFLICT_REPLACE,
        )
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

    /**
     * Reconciles jobs left running by a previous process.
     *
     * A `PROCESS_LOCAL` job cannot have survived the restart, so it becomes ABORTED. A
     * `REMOTE_DETACHED` job may still be running on the far side, so it becomes
     * DETACHED_UNKNOWN: claiming either success or failure would be a guess.
     */
    override fun reconcileOnStartup(): List<JobSnapshot> {
        val stranded = listActive()
        val reconciled = mutableListOf<JobSnapshot>()
        val now = System.currentTimeMillis()
        for (job in stranded) {
            val updated = if (job.survival == JobSurvival.PROCESS_LOCAL) {
                job.copy(
                    state = JobState.ABORTED,
                    finishedAtMillis = now,
                    diagnostic = "The app was closed while this job was running; it did not survive.",
                )
            } else {
                job.copy(
                    state = JobState.DETACHED_UNKNOWN,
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
        )
}
