package com.cordiact.app.remote

import com.cordiact.core.remote.RemoteBackendKind
import com.cordiact.core.remote.RemoteEndpoint
import com.cordiact.core.remote.SessionBackend
import com.cordiact.core.remote.openRemoteBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RemoteConnector(
    val kind: RemoteBackendKind,
    val capability: String,
    val title: String,
    val open: (RemoteEndpoint) -> SessionBackend,
)

internal class RemoteConnectorRegistry(
    private val enabled: (String, String) -> Boolean,
    connectors: List<RemoteConnector> = builtinRemoteConnectors,
) {
    private val registered = connectors.associateBy { it.kind }
    private val active = mutableSetOf<Lease>()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    @Synchronized
    fun available(workspaceId: String): List<RemoteConnector> =
        registered.values.filter { enabled(workspaceId, it.capability) }

    @Synchronized
    fun open(workspaceId: String, endpoint: RemoteEndpoint): SessionBackend {
        val connector = registered[endpoint.kind]
        require(connector != null && enabled(workspaceId, connector.capability)) { "此工作区未启用这个远端连接器" }
        return Lease(workspaceId, connector.capability, connector.open(endpoint)).also(active::add)
    }

    @Synchronized
    fun capabilityChanged(workspaceId: String, capability: String) {
        if (registered.values.none { it.capability == capability }) return
        if (!enabled(workspaceId, capability)) {
            active.filter { it.workspaceId == workspaceId && it.capability == capability }.forEach(Lease::close)
        }
        changes.value++
    }

    private inner class Lease(
        val workspaceId: String,
        val capability: String,
        private val client: SessionBackend,
    ) : SessionBackend by client {
        override fun close() {
            synchronized(this@RemoteConnectorRegistry) {
                if (active.remove(this)) client.close()
            }
        }
    }
}

internal val builtinRemoteConnectors = listOf(
    RemoteConnector(RemoteBackendKind.CODEX, "remote-codex", "Codex CLI", ::openRemoteBackend),
    RemoteConnector(RemoteBackendKind.DEEPSEEK_HARNESS, "remote-harness", "DeepSeek Harness", ::openRemoteBackend),
    RemoteConnector(RemoteBackendKind.CLAUDE_CODE, "remote-claude", "Claude Code", ::openRemoteBackend),
)
