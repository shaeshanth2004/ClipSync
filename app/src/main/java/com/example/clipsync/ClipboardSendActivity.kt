package com.example.clipsync

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/**
 * Invisible trampoline activity launched from the persistent notification's
 * "Send clipboard" button. Android 10+ only allows reading the clipboard while
 * an app has window focus, so this gains focus briefly, sends, and finishes.
 */
class ClipboardSendActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        sendCurrentClipboard()
    }

    private fun sendCurrentClipboard() {
        val store = DeviceStore(this)
        val device = store.selected()
        if (device == null) {
            toast("Pair a laptop in ClipSync first")
            finish()
            return
        }

        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val desc = cm.primaryClipDescription
        if (Build.VERSION.SDK_INT >= 33 &&
            desc?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        ) {
            toast("Skipped: clipboard is marked sensitive")
            finish()
            return
        }

        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            toast("Clipboard is empty")
            finish()
            return
        }
        if (text.length > MAX_CLIPBOARD_CHARS) {
            toast("Text is too long (max 200,000 characters)")
            finish()
            return
        }

        toast("Sending to ${device.name}…")
        val sentLive = ClipSyncService.sendClipboard(device.fp, text) { result ->
            val msg = result.fold(
                onSuccess = { "Sent to ${device.name}" },
                onFailure = { e -> "Couldn't send: ${friendly(e)}" }
            )
            toast(msg)
            finish()
        }
        if (sentLive) return

        thread {
            val msg = try {
                ClipSyncClient(store).sendClipboard(device, text)
                "Sent to ${device.name}"
            } catch (e: Exception) {
                "Couldn't send: ${friendly(e)}"
            }
            runOnUiThread {
                toast(msg)
                finish()
            }
        }
    }

    private fun toast(s: String) =
        Toast.makeText(applicationContext, s, Toast.LENGTH_SHORT).show()

    private fun friendly(e: Throwable): String = when (e) {
        is IdentityChangedException -> "the laptop's identity changed (open ClipSync)"
        is AuthRejectedException -> "the laptop no longer recognizes this phone"
        is SocketTimeoutException -> "timed out (is the laptop on, on the same Wi-Fi?)"
        else -> e.message ?: "unknown error"
    }
}