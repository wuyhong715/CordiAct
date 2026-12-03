package com.cordiact.app.linux

import android.content.Context
import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxExecResult
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxWorkspaceProfile
import java.io.File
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
@Config(manifest = Config.NONE)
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
        val installer = object : LinuxRootfsInstaller {
            override fun install(manifest: LinuxRootfsManifest, destination: File): Boolean = destination.mkdirs()
        }
        val runtime = AndroidLinuxWorkspaceRuntime(directories, rootfsInstaller = installer)
        val workspace = runtime.install(profile(), manifest)
        val error = assertThrows(IllegalStateException::class.java) { runtime.start(workspace) }
        assertTrue(error.message!!.contains("launcher is unavailable"))
    }

    @Test
    fun `directory manager rejects traversal`() {
        val directories = LinuxWorkspaceDirectories(RuntimeEnvironment.getApplication())
        assertThrows(IllegalArgumentException::class.java) { directories.workspace("../escape") }
        assertThrows(IllegalArgumentException::class.java) { directories.rootfs("bad/id") }
    }

    @Test
    fun `fake installer and launcher run an argv command`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val directories = LinuxWorkspaceDirectories(context)
        val installer = object : LinuxRootfsInstaller {
            override fun install(manifest: LinuxRootfsManifest, destination: File): Boolean =
                destination.mkdirs()
        }
        val launcher = object : LinuxProcessLauncher {
            override val kind = LinuxRuntimeKind.PROOT
            override fun isAvailable() = true
            override fun execute(rootfs: File, command: LinuxCommandSpec, runtimeSessionId: String) =
                LinuxExecResult(exitCode = 0, stdout = command.argv.joinToString(" "), runtimeSessionId = runtimeSessionId)
        }
        val runtime = AndroidLinuxWorkspaceRuntime(directories, launcher, installer)
        val workspace = runtime.install(profile(), manifest)
        val session = runtime.start(workspace)
        val result = session.execute(LinuxCommandSpec(listOf("echo", "hello")))
        assertEquals("echo hello", result.stdout)
        assertTrue(result.isSuccess)
        runtime.stop(session)
        assertFalse(session.isAlive)
    }
}
