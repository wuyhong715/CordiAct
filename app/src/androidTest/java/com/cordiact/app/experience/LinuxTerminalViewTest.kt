package com.cordiact.app.experience

import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.WebViewFeature
import com.cordiact.app.RequiresWebViewBridge
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
@RequiresWebViewBridge
class LinuxTerminalViewTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun rendersAnsiAndSplitUtf8OverTheOfflineWebViewBridge() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
        val firstSize = CompletableDeferred<TerminalSize>()
        val written = AtomicBoolean()
        val rendered = AtomicReference<String>()
        val failure = AtomicReference<String>()
        lateinit var view: WebView
        var reading = false
        compose.setContent {
            val context = LocalContext.current
            val terminal = remember {
                LinuxTerminalView(context, 14, { firstSize.complete(it) }, {}, {}, failure::set)
            }
            DisposableEffect(terminal) { onDispose { terminal.close() } }
            AndroidView(factory = { terminal.view.also { view = it } }, modifier = Modifier.fillMaxSize())
            LaunchedEffect(terminal) {
                try {
                    firstSize.await()
                    val characters = "世界".encodeToByteArray()
                    terminal.write("\u001b[31m".encodeToByteArray() + characters.copyOfRange(0, 2))
                    terminal.write(characters.copyOfRange(2, characters.size) + "\u001b[0m".encodeToByteArray())
                    written.set(true)
                } catch (error: IllegalStateException) {
                    failure.set(error.message)
                }
            }
        }
        val expected = "\"世界\""
        // xterm acknowledges parsed writes before its DOM renderer updates on the next frame.
        compose.waitUntil(12_000) {
            if (written.get() && rendered.get() != expected && failure.get() == null) {
                compose.runOnUiThread {
                    if (!reading) {
                        reading = true
                        view.evaluateJavascript(
                            "document.querySelector('.xterm-rows').innerText.trim()",
                        ) {
                            rendered.set(it)
                            reading = false
                        }
                    }
                }
            }
            rendered.get() == expected || failure.get() != null
        }
        assertNull(failure.get())
        assertEquals(expected, rendered.get())
    }
}
