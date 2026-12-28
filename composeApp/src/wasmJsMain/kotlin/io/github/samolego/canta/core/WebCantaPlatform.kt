package io.github.samolego.canta.core

import io.github.samolego.canta.util.LogUtils
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js

/**
 * Web (WASM) [CantaPlatform], using browser APIs directly.
 */
class WebCantaPlatform : AdbCantaPlatform(TAG) {

    private companion object {
        const val TAG = "WebCantaPlatform"
    }

    override fun openUrl(url: String): Boolean {
        return try {
            jsWindowOpen(url)
            true
        } catch (e: Exception) {
            // Without the query, which can hold a crash report. The exception's message may repeat the URL.
            LogUtils.e(TAG, "Failed to open URL '${url.substringBefore('?')}' (${e::class.simpleName})")
            false
        }
    }

    /** The browser copies in the background; a rejection only shows up in its console. */
    override fun copyToClipboard(text: String): Boolean {
        return try {
            jsCopyText(text)
            true
        } catch (e: Exception) {
            LogUtils.e(TAG, "Failed to copy to clipboard", e)
            false
        }
    }

    override fun readClipboard(): String? = null
}

@OptIn(ExperimentalWasmJsInterop::class)
private fun jsWindowOpen(url: String) {
    js("window.open(url, '_blank', 'noopener')")
}

@OptIn(ExperimentalWasmJsInterop::class)
private fun jsCopyText(text: String) {
    // writeText returns a Promise; report rejections instead of dropping them.
    js("navigator.clipboard.writeText(text).catch(e => console.error('Clipboard write failed', e))")
}