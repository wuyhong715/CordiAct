package com.cordiact.app.browser

import android.content.Context
import android.graphics.Bitmap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

interface BrowserPage {
    val id: String
    val currentUrl: String
    val pageTitle: String?
    val lastError: String?
    fun awaitLoaded(timeoutMs: Long): Boolean
    fun evaluate(script: String, timeoutMs: Long = BrowserSession.DEFAULT_SCRIPT_TIMEOUT_MS): String?
    fun capture(): Bitmap?
}

interface BrowserSessions {
    fun open(url: String, width: Int = BrowserSession.DEFAULT_WIDTH, height: Int = BrowserSession.DEFAULT_HEIGHT): Result<BrowserPage>
    fun get(id: String): BrowserPage?
    fun close(id: String): Boolean
    fun closeAll()
}

/**
 * Owns browser sessions.
 *
 * Sessions are independent WebViews; they are closed explicitly by
 * `browser_close`, and the pool refuses to grow past [maxSessions] so a runaway
 * model cannot exhaust memory with WebViews.
 */
class BrowserSessionPool(private val context: Context) : BrowserSessions {

    private val sessions = ConcurrentHashMap<String, BrowserSession>()
    private val counter = AtomicInteger(0)
    val maxSessions: Int = 3

    override fun open(
        url: String,
        width: Int,
        height: Int,
    ): Result<BrowserSession> {
        if (sessions.size >= maxSessions) {
            return Result.failure(IllegalStateException("Too many browser sessions; close one first"))
        }
        val id = "w${counter.incrementAndGet()}"
        val session = BrowserSession(context, id)
        session.start(initialUrl = url, width = width, height = height)
        sessions[id] = session
        return Result.success(session)
    }

    override fun get(id: String): BrowserSession? = sessions[id]

    override fun close(id: String): Boolean {
        val session = sessions.remove(id) ?: return false
        session.destroy()
        return true
    }

    override fun closeAll() {
        sessions.keys.toList().forEach(::close)
    }

    fun ids(): List<String> = sessions.keys.sortedBy { it.removePrefix("w").toIntOrNull() ?: 0 }
}
