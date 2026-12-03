package com.cordiact.app.linux

import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxRuntimeSession
import com.cordiact.core.linux.LinuxWorkspace
import com.cordiact.core.linux.LinuxWorkspaceProfile
import com.cordiact.core.linux.LinuxWorkspaceRuntime
import com.cordiact.core.linux.LinuxRootfsManifest

/** Explicit fail-closed AVF adapter until an AVF service is packaged. */
class AvfLinuxWorkspaceRuntime : LinuxWorkspaceRuntime {
    override val kind = LinuxRuntimeKind.AVF

    private fun unavailable(): Nothing = error("AVF Linux runtime is unavailable in this Android build")
    override fun install(profile: LinuxWorkspaceProfile, manifest: LinuxRootfsManifest): LinuxWorkspace = unavailable()
    override fun start(workspace: LinuxWorkspace): LinuxRuntimeSession = unavailable()
    override fun stop(session: LinuxRuntimeSession, gracePeriodMillis: Long): LinuxWorkspace = unavailable()
    override fun delete(workspace: LinuxWorkspace): Unit = unavailable()
}
