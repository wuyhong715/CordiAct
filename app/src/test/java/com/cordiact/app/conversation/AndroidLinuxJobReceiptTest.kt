package com.cordiact.app.conversation

import android.app.Application
import com.cordiact.core.context.StandardSpillStore
import com.cordiact.core.jobs.DefaultJobRegistry
import com.cordiact.core.jobs.JobKind
import com.cordiact.core.jobs.JobSpec
import com.cordiact.core.jobs.JobState
import com.cordiact.core.jobs.JobSurvival
import com.cordiact.core.jobs.LinuxJobOrigin
import com.cordiact.core.jobs.LinuxJobOperation
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxSignal
import com.cordiact.core.workspace.DEFAULT_WORKSPACE_ID
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AndroidLinuxJobReceiptTest {
    @Test
    fun migrationKeepsEarlierReceiptsAndFreesTheNoticeTableName() {
        val context: Application = RuntimeEnvironment.getApplication()
        val name = "legacy-job-test.db"
        val spill = StandardSpillStore(File(context.filesDir, "legacy-job-output"))
        val id = AndroidConversationSessionStore(context, name).use { store ->
            store.ensureDefault(1)
            store.create("dev-session", DEFAULT_WORKSPACE_ID, "Linux development", 2)
            val origin = LinuxJobOrigin(
                DEFAULT_WORKSPACE_ID, LinuxRuntimeKind.PROOT, "linux-session", "a".repeat(64), listOf("make"), "/workspace",
            )
            val spec = JobSpec(JobKind.LINUX, JobSurvival.PROCESS_LOCAL, "linux", "dev-session", linuxOrigin = origin)
            val registry = DefaultJobRegistry(spill, store)
            val id = registry.start(spec).id
            store.writableDatabase.apply {
                execSQL("DROP TABLE $TABLE_AGENT_RUN_NOTICES")
                execSQL("CREATE INDEX $TABLE_AGENT_RUN_NOTICES ON $TABLE_AGENT_RUNS($COL_RUN_NOTICE_PARENT)")
                for (column in listOf(COL_JOB_LINUX_ORIGIN, COL_JOB_SIGNAL, COL_JOB_OUTPUT_TRUNCATED)) {
                    execSQL("ALTER TABLE $TABLE_JOBS DROP COLUMN $column")
                }
                version = 16
            }
            id
        }
        AndroidConversationSessionStore(context, name).use { store ->
            assertEquals(DATABASE_VERSION, store.writableDatabase.version)
            assertTrue(store.pendingNotices().isEmpty())
            val recovered = store.reconcileOnStartup().single()
            assertEquals(id, recovered.id)
            assertEquals(JobState.UNKNOWN, recovered.state)
            assertNull(recovered.linuxOrigin)
        }
    }

    @Test
    fun sqliteReopensTheLinuxReceiptAndReconcilesOnlyTheInterruptedJob() {
        val context: Application = RuntimeEnvironment.getApplication()
        val spill = StandardSpillStore(File(context.filesDir, "job-output"))
        val origin = LinuxJobOrigin(
            DEFAULT_WORKSPACE_ID, LinuxRuntimeKind.PROOT, "linux-session", "a".repeat(64),
            listOf("gdb", "--batch"), "/workspace/src", LinuxJobOperation.DEBUG, true,
            projectId = "project-generation", projectCwd = "/workspace/src",
        )
        val spec = JobSpec(JobKind.LINUX, JobSurvival.PROCESS_LOCAL, "linux", "dev-session", linuxOrigin = origin)
        lateinit var interruptedId: String
        lateinit var doneId: String
        AndroidConversationSessionStore(context, "linux-job-test.db").use { store ->
            store.ensureDefault(1)
            store.create("dev-session", DEFAULT_WORKSPACE_ID, "Linux development", 2)
            val registry = DefaultJobRegistry(spill, store)
            val run = registry.start(spec)
            interruptedId = run.id
            run.append("compile output")
            val done = registry.start(spec)
            doneId = done.id
            done.settle(JobState.FAILED, signal = LinuxSignal.TERM, outputTruncated = true)
        }

        AndroidConversationSessionStore(context, "linux-job-test.db").use { store ->
            val registry = DefaultJobRegistry(spill, store)
            val recovered = registry.reconcileOnStartup().single()
            assertEquals(interruptedId, recovered.id)
            assertEquals(JobState.UNKNOWN, recovered.state)
            assertEquals(origin, recovered.linuxOrigin)
            assertEquals(LinuxJobOperation.DEBUG, recovered.linuxOrigin?.operation)
            assertTrue(recovered.linuxOrigin?.background == true)
            assertEquals("project-generation", recovered.linuxOrigin?.projectId)
            assertEquals("/workspace/src", recovered.linuxOrigin?.projectCwd)
            assertEquals("compile output", registry.read(interruptedId)?.text)
            assertTrue(registry.reconcileOnStartup().isEmpty())
            val done = requireNotNull(registry.get(doneId))
            assertEquals(JobState.FAILED, done.state)
            assertEquals(LinuxSignal.TERM, done.signal)
            assertTrue(done.outputTruncated)
        }
    }
}
