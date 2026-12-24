package com.example.clipsync

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val store = DeviceStore(applicationContext)
        val device = store.selected()
        if (device == null) {
            toast("Pair a laptop in ClipSync first")
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        val action = intent?.action
        if (action == Intent.ACTION_SEND_MULTIPLE) {
            val uris = extractUriList(intent)
            if (uris.isEmpty()) {
                toast("Nothing to send")
                finish()
                return
            }
            sendFiles(store, device, uris)
            return
        }

        if (action == Intent.ACTION_SEND) {
            val streamUri = extractSingleUri(intent)
            if (streamUri != null) {
                sendFiles(store, device, listOf(streamUri))
                return
            }

            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            when {
                text.isNullOrEmpty() -> {
                    toast("Nothing to send")
                    finish()
                }
                text.length > MAX_CLIPBOARD_CHARS -> {
                    toast("Text is too long (max 200,000 characters)")
                    finish()
                }
                else -> sendText(store, device, text)
            }
            return
        }

        toast("Nothing to send")
        finish()
    }

    private fun sendText(store: DeviceStore, device: PairedDevice, text: String) {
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

        thread(name = "ClipSyncShareText") {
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

    private fun sendFiles(store: DeviceStore, device: PairedDevice, uris: List<Uri>) {
        val count = uris.size
        toast(
            if (count == 1) "Sending file to ${device.name}…"
            else "Sending $count files to ${device.name}…"
        )
        val appCtx = applicationContext
        thread(name = "ClipSyncShareFiles") {
            val msg = try {
                val client = ClipSyncClient(store)
                var lastSaved = ""
                for (uri in uris) {
                    lastSaved = client.sendFile(device, appCtx, uri)
                }
                val summary = if (count == 1) "Sent $lastSaved to ${device.name}"
                else "Sent $count files to ${device.name}"
                ClipSyncService.notifyFileSent(appCtx, summary)
                summary
            } catch (e: Exception) {
                "Couldn't send: ${friendly(e)}"
            }
            runOnUiThread {
                toast(msg)
                finish()
            }
        }
    }

    private fun extractSingleUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }

    private fun extractUriList(intent: Intent): List<Uri> =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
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