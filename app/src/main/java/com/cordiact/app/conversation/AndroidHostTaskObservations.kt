package com.cordiact.app.conversation

import android.content.Context
import android.util.Base64
import com.cordiact.app.security.AndroidVaultCrypto
import com.cordiact.core.conversation.ConversationSession
import com.cordiact.core.conversation.SessionKind
import com.cordiact.core.development.HostTaskDiff
import com.cordiact.core.development.HostTaskObservationGrant
import com.cordiact.core.development.HostTaskObserver
import com.cordiact.core.development.HostTaskStatus
import com.cordiact.core.vault.EncryptedValue
import com.cordiact.core.vault.VaultCrypto
import org.json.JSONArray
import java.util.UUID

internal data class HostTaskBinding(
    val workspaceId: String,
    val sessionId: String,
    internal val generation: String,
    val host: String,
    val port: Int,
    val projectId: String,
    val runId: String,
    val baseline: String,
    val expiresAtMillis: Long,
    val allowDiff: Boolean,
)

/** A user-selected host task belongs to exactly one ordinary Android session. */
internal class AndroidHostTaskObservations(
    context: Context,
    private val session: (String) -> ConversationSession?,
    private val workspaceActive: (String) -> Boolean,
    private val crypto: VaultCrypto = AndroidVaultCrypto(context, keyAlias = "cordiact.host-observation.v1"),
    private val readStatus: (HostTaskObservationGrant) -> HostTaskStatus = HostTaskObserver()::status,
    private val readDiff: (HostTaskObservationGrant) -> HostTaskDiff = HostTaskObserver()::diff,
) {
    private val preferences = context.applicationContext.getSharedPreferences("cordiact.host-observation", Context.MODE_PRIVATE)
    private val connecting = mutableMapOf<String, String>()

    @Synchronized
    fun get(workspaceId: String, sessionId: String): HostTaskBinding? {
        requireOwner(workspaceId, sessionId)
        return read(workspaceId, sessionId)?.first
    }

    fun bind(workspaceId: String, sessionId: String, grantJson: String): HostTaskBinding {
        require(grantJson.length in 1..MAX_GRANT_TEXT) { "宿主任务授权格式无效。" }
        val key = storageKey(workspaceId, sessionId)
        val generation = UUID.randomUUID().toString()
        synchronized(this) {
            requireOwner(workspaceId, sessionId)
            connecting[key] = generation
        }
        try {
            val grant = HostTaskObservationGrant.parse(grantJson)
            readStatus(grant)
            val keyVersion = crypto.currentKeyVersion
            val plaintext = JSONArray().put(generation).put(grantJson).toString().encodeToByteArray()
            val encrypted = try { crypto.encrypt(plaintext, key.encodeToByteArray(), keyVersion) } finally { plaintext.fill(0) }
            val encoded = JSONArray().put(keyVersion).put(encode(encrypted.nonce)).put(encode(encrypted.ciphertext)).toString()
            return synchronized(this) {
                requireNotInterrupted()
                requireOwner(workspaceId, sessionId)
                check(connecting[key] == generation) { "宿主任务绑定已变更，请重试。" }
                check(System.currentTimeMillis() < grant.expiresAtMillis) { "宿主任务授权已过期，请重新连接。" }
                check(preferences.edit().putString(key, encoded).commit()) { "无法保存宿主任务绑定。" }
                grant.binding(workspaceId, sessionId, generation)
            }
        } finally {
            synchronized(this) { if (connecting[key] == generation) connecting.remove(key) }
        }
    }

    @Synchronized
    fun disconnect(workspaceId: String, sessionId: String) {
        val key = storageKey(workspaceId, sessionId)
        connecting.remove(key)
        if (preferences.contains(key)) {
            check(preferences.edit().remove(key).commit()) { "无法移除宿主任务绑定。" }
        }
    }

    fun status(binding: HostTaskBinding): HostTaskStatus = fetch(binding, readStatus)

    fun diff(binding: HostTaskBinding): HostTaskDiff = fetch(binding, readDiff)

    @Synchronized
    fun <T> withCurrent(binding: HostTaskBinding, action: () -> T): T {
        currentGrant(binding)
        requireNotInterrupted()
        return action()
    }

    private fun <T> fetch(binding: HostTaskBinding, readRemote: (HostTaskObservationGrant) -> T): T {
        val grant = synchronized(this) { currentGrant(binding) }
        val result = readRemote(grant)
        return withCurrent(binding) { result }
    }

    private fun currentGrant(binding: HostTaskBinding): HostTaskObservationGrant {
        requireOwner(binding.workspaceId, binding.sessionId)
        val pair = read(binding.workspaceId, binding.sessionId)
        check(pair != null && pair.first == binding) { "宿主任务绑定已变更，请重新连接。" }
        check(System.currentTimeMillis() < binding.expiresAtMillis) { "宿主任务授权已过期，请重新连接。" }
        return pair.second
    }

    private fun requireOwner(workspaceId: String, sessionId: String) {
        val owner = session(sessionId)
        check(owner != null && owner.workspaceId == workspaceId && owner.archivedAtMillis == null &&
            owner.kind == SessionKind.USER && workspaceActive(workspaceId)) { "当前会话无法访问宿主任务。" }
    }

    private fun read(workspaceId: String, sessionId: String): Pair<HostTaskBinding, HostTaskObservationGrant>? {
        val key = storageKey(workspaceId, sessionId)
        val stored = preferences.getString(key, null) ?: return null
        return try {
            val value = JSONArray(stored)
            val decrypted = crypto.decrypt(EncryptedValue(decode(value.getString(1)), decode(value.getString(2))),
                key.encodeToByteArray(), value.getInt(0))
            try {
                val document = JSONArray(decrypted.decodeToString())
                val grant = HostTaskObservationGrant.parse(document.getString(1))
                grant.binding(workspaceId, sessionId, document.getString(0)) to grant
            } finally { decrypted.fill(0) }
        } catch (_: Exception) {
            throw IllegalStateException("宿主任务授权无法读取，请断开后重新连接。")
        }
    }

    private fun HostTaskObservationGrant.binding(workspaceId: String, sessionId: String, generation: String) =
        HostTaskBinding(workspaceId, sessionId, generation, host, port, projectId, runId, baseline, expiresAtMillis, allowDiff)

    private fun storageKey(workspaceId: String, sessionId: String) = JSONArray().put(workspaceId).put(sessionId).toString()
    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)

    private fun requireNotInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("宿主任务操作已取消。")
    }

    private companion object { const val MAX_GRANT_TEXT = 4_096 }
}
