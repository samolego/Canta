package io.github.samolego.canta.core

import io.github.samolego.canta.util.LogUtils
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection

/** Desktop [CantaPlatform], using AWT for the browser and clipboard. */
class DesktopCantaPlatform : AdbCantaPlatform(TAG) {

    private companion object {
        const val TAG = "DesktopCantaPlatform"
    }

    override fun openUrl(url: String): Boolean {
        return try {
            if (!Desktop.isDesktopSupported()) return false
            Desktop.getDesktop().browse(java.net.URI(url))
            true
        } catch (e: Exception) {
            // Without the query, which can hold a crash report. The exception's message repeats the URL.
            LogUtils.e(TAG, "Failed to open URL '${url.substringBefore('?')}' (${e::class.simpleName})")
            false
        }
    }

    override fun copyToClipboard(text: String): Boolean {
        return try {
            Toolkit.getDefaultToolkit()
                .systemClipboard
                .setContents(StringSelection(text), null)
            true
        } catch (e: Exception) {
            LogUtils.e(TAG, "Failed to copy to clipboard", e)
            false
        }
    }

    override fun readClipboard(): String? {
        return try {
            Toolkit.getDefaultToolkit()
                .systemClipboard
                .getData(DataFlavor.stringFlavor) as? String
        } catch (e: Exception) {
            null
        }
    }
}