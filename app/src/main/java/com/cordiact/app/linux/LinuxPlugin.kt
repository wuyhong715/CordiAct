package com.cordiact.app.linux

import com.cordiact.core.automation.AutomationCapabilities
import com.cordiact.core.automation.AutomationPlugins
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.plugin.ManagedPlugin
import com.cordiact.core.plugin.PluginSpec
import com.cordiact.core.plugin.PluginTarget

fun linuxPluginSpec(): PluginSpec = PluginSpec(
    id = AutomationPlugins.LINUX,
    version = "0.1.0",
    target = PluginTarget.ANDROID_NATIVE,
    requestedCapabilities = setOf(AutomationCapabilities.LINUX_EXEC),
)

/** Fail-closed host for the built-in Linux workspace runtime. */
class LinuxPlugin(
    val runtime: AndroidLinuxWorkspaceRuntime,
    val avfRuntime: AvfLinuxWorkspaceRuntime = AvfLinuxWorkspaceRuntime(),
) : ManagedPlugin {
    override val spec: PluginSpec = linuxPluginSpec()
    @Volatile var isEnabled: Boolean = false
        private set

    override fun onEnable() { isEnabled = true }
    override fun onDisable() { isEnabled = false }

    fun status(kind: LinuxRuntimeKind = runtime.kind): LinuxRuntimeStatus =
        if (kind == runtime.kind) runtime.status() else LinuxRuntimeStatus(kind, false, false, "AVF runtime is unavailable")
}
