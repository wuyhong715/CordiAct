package com.cordiact.app.linux

import com.cordiact.core.linux.LinuxCommandSpec
import com.cordiact.core.linux.LinuxExecResult
import com.cordiact.core.linux.LinuxPtyHandle
import com.cordiact.core.linux.LinuxPtySpec
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxRuntimeSession
import com.cordiact.core.linux.LinuxSignal
import com.cordiact.core.linux.LinuxWorkspace
import com.cordiact.core.linux.LinuxWorkspaceProfile
import com.cordiact.core.linux.LinuxWorkspaceRuntime
import com.cordiact.core.linux.LinuxWorkspaceState
import com.cordiact.core.linux.LinuxRootfsManifest
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android PRoot workspace adapter.
 *
 * Rootfs installation is delegated to an injected verifier/unpacker. Starting a workspace fails
 * closed when that artifact or the launcher is absent. Commands are dispatched only through the
 * injected process launcher.
 */
class AndroidLinuxWorkspaceRuntime(
    private val directories: LinuxWorkspaceDirectories,
    private val launcher: LinuxProcessLauncher = UnavailableLinuxProcessLauncher(),
    private val rootfsInstaller: LinuxRootfsInstaller = UnavailableLinuxRootfsInstaller(),
    private val statusDetector: LinuxRuntimeStatusDetector = LinuxRuntimeStatusDetector(launcher, directories.rootfsDirectory()),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : LinuxWorkspaceRuntime {
    override val kind: LinuxRuntimeKind = LinuxRuntimeKind.PROOT

    fun status(): LinuxRuntimeStatus = statusDetector.probe(kind)

    override fun install(profile: LinuxWorkspaceProfile, manifest: LinuxRootfsManifest): LinuxWorkspace {
        require(profile.runtime == kind) { "PRoot runtime cannot install ${profile.runtime} profile" }
        require(profile.rootfs == manifest) { "Rootfs manifest does not match workspace profile" }
        val dir = directories.ensureWorkspace(profile.workspaceId)
        val rootfs = directories.rootfs(manifest.id)
        require(rootfs.parentFile?.mkdirs() == true || rootfs.parentFile?.isDirectory == true) {
            "Unable to create Linux rootfs directory"
        }
        if (!rootfsInstaller.install(manifest, rootfs)) {
            throw IllegalStateException("Linux rootfs installer is unavailable")
        }
        File(dir, MANIFEST_FILE).writeText(
            listOf(manifest.id, manifest.version, manifest.abi, manifest.sha256, manifest.sizeBytes).joinToString("\n"),
        )
        return LinuxWorkspace(
            id = profile.workspaceId,
            profile = profile,
            state = LinuxWorkspaceState.READY,
            installedAtMillis = nowMillis(),
        )
    }

    override fun start(workspace: LinuxWorkspace): LinuxRuntimeSession {
        require(workspace.profile.runtime == kind) { "Unsupported Linux runtime kind" }
        require(workspace.state == LinuxWorkspaceState.READY || workspace.state == LinuxWorkspaceState.STOPPED) {
            "Workspace is not startable from ${workspace.state}"
        }
        val rootfs = directories.rootfs(workspace.profile.rootfs.id)
        check(rootfs.isDirectory) {
            "Linux rootfs '${workspace.profile.rootfs.id}' is unavailable; refusing to execute outside a verified rootfs"
        }
        val status = statusDetector.probe(kind)
        check(status.available) { "PRoot runtime unavailable: ${status.reason}" }
        return Session(workspace, rootfs)
    }

    override fun stop(session: LinuxRuntimeSession, gracePeriodMillis: Long): LinuxWorkspace {
        session.stop(gracePeriodMillis)
        val original = (session as? Session)?.workspace
        return requireNotNull(original) { "Unknown Linux runtime session" }
            .copy(state = LinuxWorkspaceState.STOPPED, runtimeSessionId = null)
    }

    override fun delete(workspace: LinuxWorkspace) {
        require(workspace.state != LinuxWorkspaceState.RUNNING) { "Stop the workspace before deleting it" }
        directories.deleteWorkspace(workspace.id)
    }

    private inner class Session(
        internal val workspace: LinuxWorkspace,
        private val rootfs: File,
    ) : LinuxRuntimeSession {
        override val id: String = "linux-${UUID.randomUUID()}"
        override val workspaceId: String = workspace.id
        override val kind: LinuxRuntimeKind = this@AndroidLinuxWorkspaceRuntime.kind
        private val alive = AtomicBoolean(true)
        override val isAlive: Boolean get() = alive.get()

        override fun execute(command: LinuxCommandSpec): LinuxExecResult {
            check(isAlive) { "Linux runtime session is stopped" }
            val started = nowMillis()
            return launcher.execute(rootfs, command, id).copy(
                durationMillis = (nowMillis() - started).coerceAtLeast(0),
                runtimeSessionId = id,
            )
        }

        override fun openPty(spec: LinuxPtySpec): LinuxPtyHandle =
            throw UnsupportedOperationException("PRoot PTY is not available through this launcher")

        override fun signal(jobId: String, signal: LinuxSignal): Boolean = false

        override fun stop(gracePeriodMillis: Long) {
            alive.set(false)
        }

    }

    companion object {
        private const val MANIFEST_FILE = "rootfs.manifest"
    }
}
