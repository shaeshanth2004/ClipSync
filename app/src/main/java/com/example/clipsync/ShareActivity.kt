package com.example.clipsync

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        val store = DeviceStore(this)
        val device = store.selected()

        when {
            text.isNullOrEmpty() -> { toast("Nothing to send"); finish(); return }
            text.length > 200_000 -> { toast("Text is too long (max 200,000 characters)"); finish(); return }
            device == null -> {
                toast("Pair a laptop in ClipSync first")
                startActivity(Intent(this, MainActivity::class.java))
                finish()
                return
            }
        }

        toast("Sending to ${device.name}…")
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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun friendly(e: Throwable): String = when (e) {
        is IdentityChangedException -> "the laptop's identity changed (open ClipSync)"
        is AuthRejectedException -> "the laptop no longer recognizes this phone"
        is SocketTimeoutException -> "timed out (is the laptop on, on the same Wi-Fi?)"
        else -> e.message ?: "unknown error"
    }
}