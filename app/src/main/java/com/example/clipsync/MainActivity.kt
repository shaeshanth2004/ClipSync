package com.example.clipsync

import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private val localNetPermission = "android.permission.ACCESS_LOCAL_NETWORK"
    private val maxMsg = 1_000_000

    // Keep only hex digits, uppercase: "ab:cd ef" -> "ABCDEF"
    private fun normalizeFp(s: String): String =
        s.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }

    // Trust ONLY the certificate whose SHA-256 matches the fingerprint the user entered
    private fun pinnedFactory(expected: String): SSLSocketFactory {
        val want = normalizeFp(expected)
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (want.length != 64) {
                    throw CertificateException(
                        "entered fingerprint is not valid (need 64 hex characters, got ${want.length})"
                    )
                }
                val got = MessageDigest.getInstance("SHA-256")
                    .digest(chain[0].encoded)
                    .joinToString("") { "%02X".format(it) }
                if (got != want) {
                    val pretty = got.chunked(2).joinToString(":")
                    throw CertificateException("fingerprint mismatch: $pretty")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), null)
        return ctx.socketFactory
    }

    // Send one framed message: [4-byte big-endian length][UTF-8 JSON]
    private fun sendMsg(out: DataOutputStream, obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        out.writeInt(body.size)
        out.write(body)
        out.flush()
    }

    // Read one framed message
    private fun readMsg(input: DataInputStream): JSONObject {
        val len = input.readInt()
        require(len in 0..maxMsg) { "bad message length: $len" }
        val buf = ByteArray(len)
        input.readFully(buf)
        return JSONObject(String(buf, Charsets.UTF_8))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 37) {
            requestPermissions(arrayOf(localNetPermission), 1)
        }

        val prefs = getSharedPreferences("clipsync", MODE_PRIVATE)

        val ipInput = EditText(this).apply {
            hint = "Laptop IP"
            setText(prefs.getString("ip", "192.168.1.7"))
        }
        val fpInput = EditText(this).apply {
            hint = "Server fingerprint (from the server's startup line)"
            textSize = 12f
            setSingleLine(false)
            setText(prefs.getString("fp", ""))
        }
        val button = Button(this).apply { text = "Send hello" }
        val status = TextView(this)

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            addView(ipInput)
            addView(fpInput)
            addView(button)
            addView(status)
        })

        button.setOnClickListener {
            val ip = ipInput.text.toString().trim()
            val fp = fpInput.text.toString()

            // Remember the settings for next time
            prefs.edit().putString("ip", ip).putString("fp", fp).apply()

            status.text = "Connecting..."

            thread {
                val result = try {
                    Socket().use { plain ->
                        plain.connect(InetSocketAddress(ip, 7777), 3000)
                        val s = pinnedFactory(fp)
                            .createSocket(plain, ip, 7777, true) as SSLSocket
                        s.soTimeout = 3000
                        s.startHandshake()

                        val out = DataOutputStream(s.getOutputStream())
                        val input = DataInputStream(s.getInputStream())

                        sendMsg(out, JSONObject()
                            .put("type", "hello")
                            .put("version", 1)
                            .put("name", Build.MODEL))

                        "Reply: ${readMsg(input)}"
                    }
                } catch (e: Exception) {
                    "Failed: ${e.message}"
                }
                runOnUiThread { status.text = result }
            }
        }
    }
}