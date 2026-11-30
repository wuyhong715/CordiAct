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

/** URLs, native session IDs and drafts are app-private. Tokens use the host credential vault. */
internal class RemoteConnectionStore(context: Context) {
    private val prefs = context.getSharedPreferences("remote-workbench-v1", Context.MODE_PRIVATE)
    private val credentials = AndroidSystemCredentials.get(context)

    fun lastUrl(workspace: String, kind: RemoteBackendKind): String =
        prefs.getString("url." + digest(workspace, kind.name), "").orEmpty()
    fun token(address: RemoteAddress) = credentials.read("remote", address.key)
    fun remember(address: RemoteAddress, newToken: String?) {
        if (newToken != null) credentials.set("remote", address.key, newToken)
        prefs.edit().putString("url." + digest(address.workspace, address.kind.name), address.url).apply()
    }
    fun lastSession(address: RemoteAddress) = prefs.getString("last." + address.key, null)
    fun select(address: RemoteAddress, sessionId: String?) {
        prefs.edit().putString("last." + address.key, sessionId).apply()
    }
    fun draft(key: String) = prefs.getString("draft.$key", "").orEmpty()
    fun edit(key: String, text: String) { prefs.edit().putString("draft.$key", text).apply() }
    fun uncertain(key: String) = prefs.getBoolean("pending.$key", false)
    /** Commit before sending. A killed process cannot cause a silent replay of this submission. */
    fun markSending(key: String) = check(prefs.edit().putBoolean("pending.$key", true).commit())
    fun settle(key: String, clearDraft: Boolean) {
        val editor = prefs.edit().remove("pending.$key")
        if (clearDraft) editor.remove("draft.$key")
        check(editor.commit())
    }
}
