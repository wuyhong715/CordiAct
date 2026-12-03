package com.cordiact.app.linux

import android.content.Context
import com.cordiact.core.linux.LinuxNetworkPolicy
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxWorkspace
import com.cordiact.core.linux.LinuxWorkspaceProfile
import com.cordiact.core.linux.LinuxWorkspaceState
import org.json.JSONObject

/** Durable association between a first-class CordiAct Workspace and its Linux runtime profile. */
class LinuxWorkspaceCatalog(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("linux_workspaces", Context.MODE_PRIVATE)

    fun get(workspaceId: String): LinuxWorkspace? = prefs.getString(key(workspaceId), null)?.let { raw ->
        runCatching { decode(JSONObject(raw)) }.getOrNull()
    }

    fun put(workspace: LinuxWorkspace) {
        prefs.edit().putString(key(workspace.id), encode(workspace).toString()).apply()
    }

    fun remove(workspaceId: String) { prefs.edit().remove(key(workspaceId)).apply() }

    private fun key(workspaceId: String) = "workspace:$workspaceId"

    private fun encode(workspace: LinuxWorkspace) = JSONObject().apply {
        put("id", workspace.id)
        put("state", workspace.state.name)
        put("runtime", workspace.profile.runtime.name)
        put("rootfs_id", workspace.profile.rootfs.id)
        put("rootfs_version", workspace.profile.rootfs.version)
        put("rootfs_abi", workspace.profile.rootfs.abi)
        put("rootfs_sha256", workspace.profile.rootfs.sha256)
        put("rootfs_size", workspace.profile.rootfs.sizeBytes)
        put("network", workspace.profile.network.name)
        put("disk_quota", workspace.profile.diskQuotaBytes)
        put("process_limit", workspace.profile.processLimit)
        put("memory_limit", workspace.profile.memoryLimitBytes)
        put("max_command_ms", workspace.profile.maxCommandMillis)
        put("runtime_session", workspace.runtimeSessionId)
        put("installed_at", workspace.installedAtMillis)
        put("started_at", workspace.lastStartedAtMillis)
        put("diagnostic", workspace.diagnostic)
    }

    private fun decode(json: JSONObject): LinuxWorkspace {
        val manifest = LinuxRootfsManifest(
            id = json.getString("rootfs_id"), version = json.getString("rootfs_version"),
            abi = json.getString("rootfs_abi"), sha256 = json.getString("rootfs_sha256"),
            sizeBytes = json.getLong("rootfs_size"),
        )
        val profile = LinuxWorkspaceProfile(
            workspaceId = json.getString("id"), runtime = LinuxRuntimeKind.valueOf(json.getString("runtime")),
            rootfs = manifest, network = LinuxNetworkPolicy.valueOf(json.optString("network", LinuxNetworkPolicy.OFF.name)),
            diskQuotaBytes = json.optLong("disk_quota", 4L * 1024 * 1024 * 1024),
            processLimit = json.optInt("process_limit", 128),
            memoryLimitBytes = json.optLong("memory_limit", 1L * 1024 * 1024 * 1024),
            maxCommandMillis = json.optLong("max_command_ms", 15 * 60 * 1000L),
        )
        return LinuxWorkspace(
            id = profile.workspaceId, profile = profile,
            state = LinuxWorkspaceState.valueOf(json.getString("state")),
            runtimeSessionId = json.optString("runtime_session").takeIf(String::isNotBlank),
            installedAtMillis = json.optLong("installed_at").takeIf { it > 0 },
            lastStartedAtMillis = json.optLong("started_at").takeIf { it > 0 },
            diagnostic = json.optString("diagnostic").takeIf(String::isNotBlank),
        )
    }
}
