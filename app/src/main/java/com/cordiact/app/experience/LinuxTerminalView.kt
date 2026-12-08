package com.cordiact.app.experience

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Base64
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayInputStream

internal data class TerminalSize(val columns: Int, val rows: Int)

/** Displays PTY bytes in the bundled xterm page. The bridge is scoped to that page's origin. */
internal class LinuxTerminalView(
    context: Context,
    private val fontSize: Int,
    private val onSize: (TerminalSize) -> Unit,
    private val onInput: (ByteArray) -> Unit,
    private val onInputLimit: () -> Unit,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    val view = WebView(context)
    private var bridge: JavaScriptReplyProxy? = null
    private var pendingAck: Pair<Int, CompletableDeferred<Unit>>? = null
    private var nextId = 0

    init {
        configure()
        WebViewCompat.addWebMessageListener(view, "CordiActTerminal", setOf(ORIGIN)) { _, message, origin, main, reply ->
            if (!main || origin.scheme != "https" || origin.host != DOMAIN || origin.port !in setOf(-1, 443)) return@addWebMessageListener
            val data = message.data?.takeIf { it.length <= 64 * 1024 } ?: return@addWebMessageListener
            val event = runCatching { JSONObject(data) }.getOrNull() ?: return@addWebMessageListener
            when (event.optString("type")) {
                "size" -> {
                    if (bridge == null) {
                        bridge = reply
                        reply.postMessage(JSONObject().put("type", "font").put("size", fontSize).toString())
                    }
                    onSize(TerminalSize(event.optInt("columns").coerceIn(1, 500), event.optInt("rows").coerceIn(1, 500)))
                }
                "input" -> event.optString("text").takeIf { it.length <= 8192 }?.encodeToByteArray()?.let(onInput)
                "binary" -> runCatching { Base64.decode(event.optString("text"), Base64.DEFAULT) }.getOrNull()
                    ?.takeIf { it.size <= 8192 }?.let(onInput)
                "input-limit" -> onInputLimit()
                "ack" -> pendingAck?.takeIf { it.first == event.optInt("id") }?.second?.complete(Unit)
            }
        }
        view.loadUrl(PAGE)
    }

    suspend fun write(bytes: ByteArray) {
        check(pendingAck == null)
        val id = ++nextId
        val ack = CompletableDeferred<Unit>()
        pendingAck = id to ack
        try {
            checkNotNull(bridge).postMessage(
                JSONObject().put("type", "output").put("id", id)
                    .put("bytes", Base64.encodeToString(bytes, Base64.NO_WRAP)).toString(),
            )
            check(withTimeoutOrNull(5_000) { ack.await() } != null) { "终端显示响应超时。" }
        } finally {
            pendingAck = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure() {
        val assets = WebViewAssetLoader.Builder().setDomain(DOMAIN)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(view.context))
            .build()
        with(view.settings) {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.setBackgroundColor(android.graphics.Color.rgb(29, 29, 36))
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                if (request.url.toString() in ASSET_URLS) assets.shouldInterceptRequest(request.url)?.let { return it }
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onFailure("无法加载终端。")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onFailure("终端显示进程已退出。")
                return true
            }
        }
    }

    override fun close() {
        pendingAck?.second?.cancel()
        bridge = null
        view.stopLoading()
        view.destroy()
    }

    private companion object {
        const val DOMAIN = "terminal.cordiact.invalid"
        const val ORIGIN = "https://$DOMAIN"
        const val ROOT = "$ORIGIN/assets/linux-terminal"
        const val PAGE = "$ROOT/index.html"
        val ASSET_URLS = setOf(PAGE, "$ROOT/xterm.css", "$ROOT/xterm.js", "$ROOT/addon-fit.js", "$ROOT/terminal.css", "$ROOT/terminal.js")
    }
}
