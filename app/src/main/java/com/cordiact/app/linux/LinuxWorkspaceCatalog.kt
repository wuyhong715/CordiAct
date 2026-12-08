package com.cordiact.app.linux

import android.content.Context
import com.cordiact.core.jobs.JobState
import com.cordiact.core.linux.LinuxNetworkPolicy
import com.cordiact.core.linux.LinuxRootfsManifest
import com.cordiact.core.linux.LinuxRuntimeKind
import com.cordiact.core.linux.LinuxWorkspace
import com.cordiact.core.linux.LinuxWorkspaceProfile
import com.cordiact.core.linux.LinuxWorkspaceState
import org.json.JSONObject

/** Durable association between a first-class CordiAct Workspace and its Linux runtime profile. */
class LinuxWorkspaceCatalog(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("linux_workspaces_v2", Context.MODE_PRIVATE)

    @Synchronized
    fun get(workspaceId: String): LinuxWorkspace? = prefs.getString(key(workspaceId), null)?.let { raw ->
        runCatching { decode(JSONObject(raw)) }.getOrNull()
    }

    @Synchronized
    fun put(workspace: LinuxWorkspace) {
        check(prefs.edit().putString(key(workspace.id), encode(workspace).toString()).commit()) {
            "Could not save the Linux workspace"
        }
    }

    fun install(
        profile: LinuxWorkspaceProfile,
        installImage: () -> LinuxWorkspace,
    ): LinuxWorkspace {
        val reservation = LinuxWorkspace(profile.workspaceId, profile, state = LinuxWorkspaceState.INSTALLING)
        val previous = synchronized(this) {
            val current = get(profile.workspaceId)
            check(current?.state !in BUSY_STATES) { "Linux workspace is already in use" }
            put(reservation)
            current
        }
        try {
            val result = installImage()
            check(result.id == reservation.id && result.profile == profile && result.state == LinuxWorkspaceState.READY)
            synchronized(this) {
                check(get(reservation.id) == reservation) { "Linux workspace installation was superseded" }
                put(result)
            }
            return result
        } catch (failure: Exception) {
            synchronized(this) {
                if (get(reservation.id) == reservation) {
                    if (previous == null) remove(reservation.id) else put(previous)
                }
            }
            throw failure
        }
    }

    @Synchronized
    fun beginRun(expected: LinuxWorkspace, runtimeSessionId: String) {
        check(get(expected.id) == expected && expected.state in listOf(LinuxWorkspaceState.READY, LinuxWorkspaceState.STOPPED)) {
            "Linux workspace changed before launch"
        }
        put(expected.copy(
            state = LinuxWorkspaceState.RUNNING,
            runtimeSessionId = runtimeSessionId,
            lastStartedAtMillis = System.currentTimeMillis(),
            diagnostic = null,
        ))
    }

    @Synchronized
    fun finishRun(workspaceId: String, runtimeSessionId: String, state: JobState) {
        val current = get(workspaceId)?.takeIf { it.runtimeSessionId == runtimeSessionId } ?: return
        put(current.copy(
            state = if (state == JobState.UNKNOWN) LinuxWorkspaceState.FAILED else LinuxWorkspaceState.STOPPED,
            runtimeSessionId = null,
            diagnostic = if (state == JobState.UNKNOWN) LOST_WORKER else null,
        ))
    }

    @Synchronized
    fun reconcileOnStartup() {
        val editor = prefs.edit()
        for (name in prefs.all.keys) {
            if (!name.startsWith("workspace:")) continue
            val workspace = get(name.removePrefix("workspace:")) ?: continue
            if (workspace.state in BUSY_STATES) {
                val recovered = workspace.copy(state = LinuxWorkspaceState.FAILED, runtimeSessionId = null, diagnostic = LOST_WORKER)
                editor.putString(name, encode(recovered).toString())
            }
        }
        check(editor.commit()) { "Could not reconcile Linux workspaces" }
    }

    @Synchronized
    fun remove(workspaceId: String) { check(prefs.edit().remove(key(workspaceId)).commit()) }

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
            memoryLimitBytes = json.optLong("memory_limit", LinuxWorkspaceProfile.DEFAULT_ADDRESS_SPACE_BYTES),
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

    private companion object {
        const val LOST_WORKER = "Linux execution could not be confirmed. Inspect the workspace before reconfiguring it."
        val BUSY_STATES = setOf(
            LinuxWorkspaceState.INSTALLING, LinuxWorkspaceState.STARTING, LinuxWorkspaceState.RUNNING, LinuxWorkspaceState.STOPPING,
        )
    }
}
