package com.example.clipsync

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val ipInput = EditText(this).apply {
            hint = "Laptop IP"
            setText("192.168.1.")
        }
        val button = Button(this).apply { text = "Send Hello World!" }
        val status = TextView(this)

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            addView(ipInput)
            addView(button)
            addView(status)
        })

        button.setOnClickListener {
            val ip = ipInput.text.toString().trim()
            // Network calls must run off the main thread
            thread {
                val result = try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(ip, 7777), 3000)
                        val msg = "Hello World!".toByteArray(Charsets.UTF_8)
                        val out = DataOutputStream(s.getOutputStream())
                        out.writeInt(msg.size) // big-endian, matches the server
                        out.write(msg)
                        out.flush()
                    }
                    "Sent!"
                } catch (e: Exception) {
                    "Failed: ${e.message}"
                }
                runOnUiThread { status.text = result }
            }
        }
    }
}