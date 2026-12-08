package com.cordiact.app.experience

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
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class LinuxTerminalViewTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun rendersAnsiAndSplitUtf8OverTheOfflineWebViewBridge() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
        val firstSize = CompletableDeferred<TerminalSize>()
        val rendered = AtomicReference<String>()
        val failure = AtomicReference<String>()
        compose.setContent {
            val context = LocalContext.current
            val terminal = remember {
                LinuxTerminalView(context, 14, { firstSize.complete(it) }, {}, {}, failure::set)
            }
            DisposableEffect(terminal) { onDispose { terminal.close() } }
            AndroidView(factory = { terminal.view }, modifier = Modifier.fillMaxSize())
            LaunchedEffect(terminal) {
                try {
                    firstSize.await()
                    val characters = "世界".encodeToByteArray()
                    terminal.write("\u001b[31m".encodeToByteArray() + characters.copyOfRange(0, 2))
                    terminal.write(characters.copyOfRange(2, characters.size) + "\u001b[0m".encodeToByteArray())
                    terminal.view.evaluateJavascript(
                        "document.querySelector('.xterm-rows').innerText.trim()",
                        rendered::set,
                    )
                } catch (error: IllegalStateException) {
                    failure.set(error.message)
                }
            }
        }
        compose.waitUntil(12_000) { rendered.get() != null || failure.get() != null }
        assertNull(failure.get())
        assertEquals("\"世界\"", rendered.get())
    }
}
