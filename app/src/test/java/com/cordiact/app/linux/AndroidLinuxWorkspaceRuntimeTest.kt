package com.cordiact.app.linux

import android.app.Application
import android.content.Context
import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxExecResult
import com.cordiact.core.linux.LinuxNetworkPolicy
import com.cordiact.core.linux.LinuxPtyExit
import com.cordiact.core.linux.LinuxPtyHandle
import com.cordiact.core.linux.LinuxPtySpec
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxSignal
import com.cordiact.core.linux.LinuxWorkspaceProfile
import com.cordiact.core.linux.LinuxWorkspaceState
import com.cordiact.core.context.StandardSpillStore
import com.cordiact.core.jobs.DefaultJobRegistry
import com.cordiact.core.jobs.JobState
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [35])
class AndroidLinuxWorkspaceRuntimeTest {
    private val manifest = LinuxRootfsManifest(
        id = "alpine",
        version = "3.20",
        abi = "arm64-v8a",
        sha256 = "a".repeat(64),
        sizeBytes = 128,
    )

    private fun profile() = LinuxWorkspaceProfile("workspace", LinuxRuntimeKind.PROOT, manifest)

    @Test
    fun `default launcher fails closed before executing`() {
        val directories = LinuxWorkspaceDirectories(RuntimeEnvironment.getApplication())
        val installer = fixtureInstaller()
        val runtime = AndroidLinuxWorkspaceRuntime(directories, rootfsInstaller = installer)
        val workspace = runtime.install(profile(), manifest)
        val error = assertThrows(IllegalStateException::class.java) { runtime.start(workspace) }
        assertTrue(error.message!!.contains("launcher is unavailable"))
    }

    @Test
    fun `directory manager rejects traversal`() {
        val directories = LinuxWorkspaceDirectories(RuntimeEnvironment.getApplication())
        assertThrows(IllegalArgumentException::class.java) { directories.workspace("../escape") }
        assertThrows(IllegalArgumentException::class.java) { directories.rootfs("bad/id", manifest) }
    }

    @Test
    fun `fake installer and launcher run an argv command`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val directories = LinuxWorkspaceDirectories(context)
        val installer = fixtureInstaller()
        val launcher = object : LinuxProcessLauncher {
            override val kind = LinuxRuntimeKind.PROOT
            override fun isAvailable() = true
            override fun execute(
                rootfs: File,
                workspace: File,
                profile: LinuxWorkspaceProfile,
                command: LinuxCommandSpec,
                runtimeSessionId: String,
                canStart: () -> Boolean,
            ) = LinuxExecResult(exitCode = 0, stdout = command.argv.joinToString(" "), runtimeSessionId = runtimeSessionId)
        }
        val runtime = AndroidLinuxWorkspaceRuntime(directories, launcher, installer)
        val workspace = runtime.install(profile(), manifest)
        val session = runtime.start(workspace)
        val running = workspace.copy(state = LinuxWorkspaceState.RUNNING, runtimeSessionId = session.id)
        assertTrue(runtime.supportsInstalledWorkspace(running))
        assertFalse(runtime.canExecute(running))
        val result = session.execute(LinuxCommandSpec(listOf("echo", "hello")))
        assertEquals("echo hello", result.stdout)
        assertTrue(result.isSuccess)
        runtime.stop(session)
        assertFalse(session.isAlive)
    }

    @Test
    fun installationReservesTheWorkspaceAndRestoresItsPreviousProfileOnFailure() {
        val catalog = LinuxWorkspaceCatalog(RuntimeEnvironment.getApplication())
        val runtime = AndroidLinuxWorkspaceRuntime(
            LinuxWorkspaceDirectories(RuntimeEnvironment.getApplication()), rootfsInstaller = fixtureInstaller(),
        )
        val installed = catalog.install(profile()) { runtime.install(profile(), manifest) }
        val online = profile().copy(network = LinuxNetworkPolicy.FULL)
        assertThrows(IllegalStateException::class.java) {
            catalog.install(online) {
                assertEquals(LinuxWorkspaceState.INSTALLING, catalog.get(installed.id)?.state)
                assertThrows(IllegalStateException::class.java) { catalog.beginRun(installed, "competing-command") }
                assertThrows(IllegalStateException::class.java) { catalog.install(profile()) { error("already reserved") } }
                error("fixture publication failure")
            }
        }
        assertEquals(installed, catalog.get(installed.id))
    }

    @Test
    fun terminalReservesWorkspaceAndRecordsExitWithoutRecordingTheTranscript() {
        val context = RuntimeEnvironment.getApplication()
        val catalog = LinuxWorkspaceCatalog(context)
        val jobs = DefaultJobRegistry(StandardSpillStore(File(context.cacheDir, "terminal-receipts")))
        val launcher = object : LinuxProcessLauncher {
            override val kind = LinuxRuntimeKind.PROOT
            override fun isAvailable() = true
            override fun execute(
                rootfs: File,
                workspace: File,
                profile: LinuxWorkspaceProfile,
                command: LinuxCommandSpec,
                runtimeSessionId: String,
                canStart: () -> Boolean,
            ): LinuxExecResult = error("PTY expected")

            override fun openPty(
                rootfs: File,
                workspace: File,
                profile: LinuxWorkspaceProfile,
                spec: LinuxPtySpec,
                runtimeSessionId: String,
                canStart: () -> Boolean,
            ): LinuxPtyHandle = object : LinuxPtyHandle {
                override val id = "fixture-terminal"
                override val runtimeSessionId: String = runtimeSessionId
                override val exit = LinuxPtyExit.Exited(0)
                override val isAlive = false
                override fun read(maxBytes: Int) = "private terminal text".encodeToByteArray()
                override fun write(input: ByteArray) = input.size
                override fun resize(columns: Int, rows: Int) = Unit
                override fun close(gracePeriodMillis: Long) = Unit
                override fun signal(signal: LinuxSignal) = Unit
            }
        }
        val runtime = AndroidLinuxWorkspaceRuntime(LinuxWorkspaceDirectories(context), launcher, fixtureInstaller())
        val workspace = catalog.install(profile()) { runtime.install(profile(), manifest) }
        val spec = LinuxPtySpec(listOf("/usr/bin/bash", "-i"))
        val run = LinuxTerminalSession.open(runtime, catalog, jobs, workspace, "owner", spec) { true }
        val jobId = run.use {
            val receipt = jobs.listActive().single()
            assertEquals(LinuxWorkspaceState.RUNNING, catalog.get(workspace.id)?.state)
            assertEquals(it.terminal.runtimeSessionId, receipt.linuxOrigin?.runtimeSessionId)
            assertEquals(spec.argv, receipt.linuxOrigin?.argv)
            assertEquals("private terminal text", it.terminal.read().decodeToString())
            assertThrows(IllegalStateException::class.java) {
                LinuxTerminalSession.open(runtime, catalog, jobs, workspace, "another-owner", spec) { true }
            }
            receipt.id
        }
        assertEquals(LinuxWorkspaceState.STOPPED, catalog.get(workspace.id)?.state)
        assertEquals(JobState.SUCCEEDED, jobs.get(jobId)?.state)
        assertFalse(jobs.read(jobId)?.text.orEmpty().contains("private terminal text"))
    }

    @Test
    fun `proot launcher binds workspace and starts with an isolated environment`() {
        val rootfs = Files.createTempDirectory("cordiact-rootfs").toFile()
        val workspace = Files.createTempDirectory("cordiact-workspace").toFile()
        val executable = shellScript(
            """
            printf 'HOME=%s\n' "${'$'}HOME"
            printf 'EXPLICIT=%s\n' "${'$'}EXPLICIT"
            printf 'SECRET=%s\n' "${'$'}CORDIACT_HOST_SECRET"
            printf 'LOADER=%s\n' "${'$'}PROOT_LOADER"
            printf 'TEMP=%s\n' "${'$'}PROOT_TMP_DIR"
            printf 'TRACE=%s\n' "${'$'}PROOT_NO_SECCOMP"
            printf 'ARGS=%s\n' "${'$'}*"
            """.trimIndent(),
        )
        val offlineLauncher = shellScript("printf 'offline\\n'; exec \"${'$'}@\"")
        try {
            val launcher = PRootLinuxProcessLauncher(
                executable = executable,
                loader = executable,
                offlineLauncher = offlineLauncher,
                temporaryDirectory = File(rootfs, "runtime-temp"),
            )
            val result = launcher.execute(
                rootfs,
                workspace,
                profile().copy(network = LinuxNetworkPolicy.FULL),
                LinuxCommandSpec(listOf("echo", "hello"), environment = mapOf("EXPLICIT" to "yes")),
                "runtime-test",
            )
            assertTrue(result.isSuccess)
            assertTrue(result.stdout.lineSequence().any { it == "HOME=" })
            assertTrue(result.stdout.lineSequence().any { it == "EXPLICIT=" })
            assertTrue(result.stdout.lineSequence().any { " /usr/bin/env -i -- PATH=" in it })
            assertTrue(result.stdout.contains(" HOME=/root "))
            assertTrue(result.stdout.contains(" EXPLICIT=yes echo hello"))
            assertTrue(result.stdout.contains("SECRET="))
            assertTrue(result.stdout.contains("LOADER=${executable.absolutePath}"))
            assertTrue(result.stdout.contains("TEMP=${rootfs.absolutePath}/runtime-temp"))
            assertTrue(result.stdout.contains("--kill-on-exit"))
            assertTrue(result.stdout.contains("${workspace.absolutePath}:/workspace"))
            assertTrue(result.stdout.contains("/workspace"))
            assertFalse(result.stdout.startsWith("offline\n"))
            assertTrue(result.stdout.lineSequence().any { it == "TRACE=" })

            val offline = launcher.execute(
                rootfs, workspace, profile(), LinuxCommandSpec(listOf("echo", "hello")), "runtime-offline",
            )
            assertTrue(offline.isSuccess)
            assertTrue(offline.stdout.startsWith("offline\n"))
            assertTrue(offline.stdout.lineSequence().any { it == "TRACE=1" })
            assertFalse(launcher.supports(profile().copy(network = LinuxNetworkPolicy.PACKAGE_MIRROR)))

            assertThrows(IllegalArgumentException::class.java) {
                launcher.execute(
                    rootfs, workspace, profile(),
                    LinuxCommandSpec(listOf("echo"), network = LinuxNetworkPolicy.FULL), "runtime-denied",
                )
            }
        } finally {
            executable.delete()
            offlineLauncher.delete()
            rootfs.deleteRecursively()
            workspace.deleteRecursively()
        }
    }

    @Test
    fun `proot launcher terminates a command at the bounded timeout`() {
        val rootfs = Files.createTempDirectory("cordiact-rootfs-timeout").toFile()
        val workspace = Files.createTempDirectory("cordiact-workspace-timeout").toFile()
        val executable = shellScript("exec sleep 3")
        try {
            val launcher = PRootLinuxProcessLauncher(executable, executable, executable, File(rootfs, "runtime-temp"))
            val result = launcher.execute(
                rootfs,
                workspace,
                profile().copy(network = LinuxNetworkPolicy.FULL),
                LinuxCommandSpec(listOf("sleep", "3"), stdin = "A".repeat(512 * 1024), timeoutMillis = 1_000),
                "runtime-timeout",
            )
            assertTrue(result.timedOut)
            assertFalse(result.isSuccess)
        } finally {
            executable.delete()
            rootfs.deleteRecursively()
            workspace.deleteRecursively()
        }
    }

    @Test
    fun `proot launcher stops a command when the workspace quota is exceeded`() {
        val rootfs = Files.createTempDirectory("cordiact-rootfs-quota").toFile()
        val workspace = Files.createTempDirectory("cordiact-workspace-quota").toFile()
        val executable = shellScript(
            """
            host=""
            for arg in "${'$'}@"; do
                case "${'$'}arg" in
                    *:/workspace) host="${'$'}{arg%:/workspace}" ;;
                esac
            done
            test -n "${'$'}host"
            dd if=/dev/zero of="${'$'}host/growth" bs=1M count=2 status=none
            sleep 2
            """.trimIndent(),
        )
        try {
            java.io.RandomAccessFile(File(workspace, "preallocation"), "rw").use {
                it.setLength(LinuxWorkspaceProfile.MIN_DISK_QUOTA_BYTES - 1L * 1024 * 1024)
            }
            val launcher = PRootLinuxProcessLauncher(executable, executable, executable, File(rootfs, "runtime-temp"))
            val result = launcher.execute(
                rootfs,
                workspace,
                profile().copy(
                    network = LinuxNetworkPolicy.FULL,
                    diskQuotaBytes = LinuxWorkspaceProfile.MIN_DISK_QUOTA_BYTES,
                ),
                LinuxCommandSpec(listOf("quota-fixture"), timeoutMillis = 5_000),
                "runtime-quota",
            )
            assertTrue(result.resourceLimitExceeded)
            assertFalse(result.isSuccess)
        } finally {
            executable.delete()
            rootfs.deleteRecursively()
            workspace.deleteRecursively()
        }
    }

    @Test
    fun `proot launcher stops a command when its process tree exceeds the profile`() {
        val rootfs = Files.createTempDirectory("cordiact-rootfs-processes").toFile()
        val workspace = Files.createTempDirectory("cordiact-workspace-processes").toFile()
        val executable = shellScript("sleep 2")
        try {
            val launcher = PRootLinuxProcessLauncher(executable, executable, executable, File(rootfs, "runtime-temp"))
            val result = launcher.execute(
                rootfs,
                workspace,
                profile().copy(
                    network = LinuxNetworkPolicy.FULL,
                    processLimit = 1,
                ),
                LinuxCommandSpec(listOf("process-fixture"), timeoutMillis = 5_000),
                "runtime-process-limit",
            )
            assertTrue(result.resourceLimitExceeded)
            assertFalse(result.isSuccess)
        } finally {
            executable.delete()
            rootfs.deleteRecursively()
            workspace.deleteRecursively()
        }
    }

    private fun fixtureInstaller() = object : LinuxRootfsInstaller {
        override fun install(manifest: LinuxRootfsManifest, slot: File): Boolean = File(slot, "root").mkdirs()
        override fun installedManifest(slot: File): LinuxRootfsManifest? =
            manifest.takeIf { File(slot, "root").isDirectory }
    }

    private fun shellScript(body: String): File {
        val file = Files.createTempFile("cordiact-proot-launcher", ".sh").toFile()
        file.writeText("#!/bin/sh\n$body\n")
        check(file.setExecutable(true))
        return file
    }
}
