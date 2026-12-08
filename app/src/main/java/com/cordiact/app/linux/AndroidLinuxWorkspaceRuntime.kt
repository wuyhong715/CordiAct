package com.cordiact.app.linux

import android.content.Context
import android.os.Build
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
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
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
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : LinuxWorkspaceRuntime {
    override val kind: LinuxRuntimeKind = LinuxRuntimeKind.PROOT
    private val statusDetector = LinuxRuntimeStatusDetector(launcher) {
        directories.rootfsSlots().count { rootfsInstaller.installedManifest(it) != null }
    }

    fun status(): LinuxRuntimeStatus = statusDetector.probe(kind)
    fun availableManifests(): List<LinuxRootfsManifest> = rootfsInstaller.availableManifests()
    fun canInstallRootfs(): Boolean = availableManifests().isNotEmpty()

    fun canExecute(workspace: LinuxWorkspace): Boolean =
        workspace.state in setOf(LinuxWorkspaceState.READY, LinuxWorkspaceState.STOPPED) &&
            supportsInstalledWorkspace(workspace)

    fun supportsInstalledWorkspace(workspace: LinuxWorkspace): Boolean =
        launcher.supports(workspace.profile) && hasInstalledRootfs(workspace)

    private fun hasInstalledRootfs(workspace: LinuxWorkspace): Boolean =
        rootfsInstaller.installedManifest(directories.rootfs(workspace.id, workspace.profile.rootfs)) == workspace.profile.rootfs

    override fun install(profile: LinuxWorkspaceProfile, manifest: LinuxRootfsManifest): LinuxWorkspace {
        require(profile.runtime == kind) { "PRoot runtime cannot install ${profile.runtime} profile" }
        require(profile.rootfs == manifest) { "Rootfs manifest does not match workspace profile" }
        val rootfs = directories.rootfs(profile.workspaceId, manifest)
        require(rootfs.parentFile?.mkdirs() == true || rootfs.parentFile?.isDirectory == true) {
            "Unable to create Linux rootfs directory"
        }
        if (!rootfsInstaller.install(manifest, rootfs)) {
            throw IllegalStateException("Linux rootfs installer is unavailable")
        }
        check(rootfsInstaller.installedManifest(rootfs) == manifest) { "Linux rootfs installation has no trusted receipt" }
        directories.ensureWorkspace(profile.workspaceId)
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
        val slot = directories.rootfs(workspace.id, workspace.profile.rootfs)
        check(hasInstalledRootfs(workspace)) { "The workspace rootfs receipt is invalid or missing" }
        check(launcher.supports(workspace.profile)) { "Linux process launcher is unavailable for this workspace profile" }
        return Session(workspace, File(slot, SignedLinuxRootfsInstaller.ROOT))
    }

    override fun stop(session: LinuxRuntimeSession, gracePeriodMillis: Long): LinuxWorkspace {
        session.stop(gracePeriodMillis)
        val original = (session as? Session)?.workspace
        return requireNotNull(original) { "Unknown Linux runtime session" }
            .copy(state = LinuxWorkspaceState.STOPPED, runtimeSessionId = null)
    }

    override fun delete(workspace: LinuxWorkspace) {
        require(workspace.state != LinuxWorkspaceState.RUNNING) { "Stop the workspace before deleting it" }
        directories.deleteRootfs(workspace.id, workspace.profile.rootfs)
        directories.deleteWorkspace(workspace.id)
    }

    private inner class Session(
        baseWorkspace: LinuxWorkspace,
        private val rootfs: File,
    ) : LinuxRuntimeSession {
        override val id: String = "linux-${UUID.randomUUID()}"
        internal val workspace: LinuxWorkspace = baseWorkspace.copy(
            state = LinuxWorkspaceState.RUNNING,
            runtimeSessionId = id,
            lastStartedAtMillis = nowMillis(),
        )
        override val workspaceId: String = workspace.id
        override val kind: LinuxRuntimeKind = this@AndroidLinuxWorkspaceRuntime.kind
        private val alive = AtomicBoolean(true)
        override val isAlive: Boolean get() = alive.get()

        override fun execute(command: LinuxCommandSpec): LinuxExecResult {
            check(isAlive) { "Linux runtime session is stopped" }
            require(command.cwd == "/workspace" || command.cwd.startsWith("/workspace/")) {
                "Linux command cwd must remain inside /workspace"
            }
            return launcher.execute(
                rootfs = rootfs,
                workspace = directories.workspace(workspace.id),
                profile = workspace.profile,
                command = command,
                runtimeSessionId = id,
                canStart = { isAlive },
            )
        }

        override fun openPty(spec: LinuxPtySpec): LinuxPtyHandle {
            check(isAlive) { "Linux runtime session is stopped" }
            return launcher.openPty(rootfs, directories.workspace(workspace.id), workspace.profile, spec, id) { isAlive }
        }

        override fun signal(jobId: String, signal: LinuxSignal): Boolean =
            jobId == id && launcher.signal(id, signal)

        override fun stop(gracePeriodMillis: Long) {
            if (alive.compareAndSet(true, false)) {
                launcher.stop(id, gracePeriodMillis)
            }
        }

    }

    companion object {
        fun bundled(context: Context): AndroidLinuxWorkspaceRuntime {
            val app = context.applicationContext
            val launcher = app.applicationInfo.nativeLibraryDir?.let { path ->
                PRootLinuxProcessLauncher(
                    executable = File(path, "libcordiact_proot.so"),
                    loader = File(path, "libcordiact_proot_loader.so"),
                    offlineLauncher = File(path, "libcordiact_proot_offline.so"),
                    temporaryDirectory = File(app.cacheDir, "linux-runtime"),
                )
            } ?: UnavailableLinuxProcessLauncher()
            val publisher by lazy {
                runCatching {
                    val der = app.assets.open("linux/rootfs/publisher.der").use { it.readBounded(256) }
                    KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)) as ECPublicKey
                }.getOrNull()
            }
            return AndroidLinuxWorkspaceRuntime(
                directories = LinuxWorkspaceDirectories(app),
                launcher = launcher,
                rootfsInstaller = SignedLinuxRootfsInstaller(
                    key = { publisher },
                    availableAbis = Build.SUPPORTED_64_BIT_ABIS.take(1).toSet(),
                    listArtifacts = { app.assets.list("linux/rootfs").orEmpty().toList() },
                    openArtifact = { app.assets.open("linux/rootfs/$it") },
                ),
            )
        }
    }
}
