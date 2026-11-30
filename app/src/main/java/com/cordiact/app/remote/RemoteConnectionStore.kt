package com.cordiact.app.remote

import android.content.Context
import com.cordiact.app.security.AndroidSystemCredentials
import com.cordiact.core.remote.RemoteBackendKind
import java.security.MessageDigest

internal data class RemoteAddress(val workspace: String, val kind: RemoteBackendKind, val url: String) {
    val key: String = digest(workspace, kind.name, url)
    fun sessionKey(id: String) = "session." + digest(key, id)
}

private fun digest(vararg parts: String): String {
    val hash = MessageDigest.getInstance("SHA-256")
    parts.forEach { part ->
        val bytes = part.toByteArray(Charsets.UTF_8)
        hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
        hash.update(bytes)
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

internal interface RemoteWorkbenchStore {
    fun token(address: RemoteAddress): String?
    fun remember(address: RemoteAddress, newToken: String?)
    fun lastSession(address: RemoteAddress): String?
    fun select(address: RemoteAddress, sessionId: String?)
    fun draft(key: String): String
    fun edit(key: String, text: String)
    fun uncertain(key: String): Boolean
    fun markSending(key: String)
    fun settle(key: String, clearDraft: Boolean)
}

/** URLs, native session IDs and drafts are app-private. Tokens use the host credential vault. */
internal class RemoteConnectionStore(context: Context) : RemoteWorkbenchStore {
    private val prefs = context.getSharedPreferences("remote-workbench-v1", Context.MODE_PRIVATE)
    private val credentials = AndroidSystemCredentials.get(context)

    fun lastUrl(workspace: String, kind: RemoteBackendKind): String =
        prefs.getString("url." + digest(workspace, kind.name), "").orEmpty()
    override fun token(address: RemoteAddress) = credentials.read("remote", address.key)
    override fun remember(address: RemoteAddress, newToken: String?) {
        val url = com.cordiact.core.remote.RemoteEndpoint(
            address.kind, address.url, allowLoopbackCleartext = true,
        ).validatedUrl()
        if (newToken != null) credentials.set("remote", address.key, newToken)
        prefs.edit().putString("url." + digest(address.workspace, address.kind.name), url).apply()
    }
    override fun lastSession(address: RemoteAddress) = prefs.getString("last." + address.key, null)
    override fun select(address: RemoteAddress, sessionId: String?) {
        prefs.edit().putString("last." + address.key, sessionId).apply()
    }
    override fun draft(key: String) = prefs.getString("draft.$key", "").orEmpty()
    override fun edit(key: String, text: String) { prefs.edit().putString("draft.$key", text).apply() }
    override fun uncertain(key: String) = prefs.getBoolean("pending.$key", false)
    /** Commit before sending. A killed process cannot cause a silent replay of this submission. */
    override fun markSending(key: String) = check(prefs.edit().putBoolean("pending.$key", true).commit())
    override fun settle(key: String, clearDraft: Boolean) {
        val editor = prefs.edit().remove("pending.$key")
        if (clearDraft) editor.remove("draft.$key")
        check(editor.commit())
    }
}
