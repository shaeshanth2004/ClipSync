package com.example.clipsync

import android.os.Build
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

const val PORT = 7777
const val MAX_CLIPBOARD_CHARS = 200_000
private const val MAX_MSG = 1_000_000

class IdentityChangedException : Exception("The laptop's identity changed")
class AuthRejectedException : Exception("The laptop no longer recognizes this phone")
class CodeRejectedException : Exception("The codes did not match")

object Crypto {
    private val rng = SecureRandom()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    fun sha256Hex(s: String) = hex(sha256(s.toByteArray(Charsets.UTF_8)))
    fun fingerprintOf(cert: X509Certificate) = hex(sha256(cert.encoded)).uppercase()
    fun randomHex(nBytes: Int): String =
        hex(ByteArray(nBytes).also { rng.nextBytes(it) })

    // MUST build the exact same string as the server's sas_code()
    fun sasCode(fp: String, nonceP: String, nonceS: String, deviceId: String): String {
        val d = sha256("$fp|$nonceP|$nonceS|$deviceId".toByteArray(Charsets.UTF_8))
        val n = ((d[0].toLong() and 0xFF) shl 24) or ((d[1].toLong() and 0xFF) shl 16) or
                ((d[2].toLong() and 0xFF) shl 8) or (d[3].toLong() and 0xFF)
        return "%06d".format(n % 1_000_000)
    }
}

// One TLS connection speaking [4-byte length][JSON].
// send() is safe to call from multiple threads; read() must be called from one thread only.
class Conn(val socket: SSLSocket, val fingerprint: String) : Closeable {
    private val out = DataOutputStream(socket.outputStream)
    private val input = DataInputStream(socket.inputStream)
    private val writeLock = Any()

    fun send(obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {
            out.writeInt(body.size)
            out.write(body)
            out.flush()
        }
    }

    fun read(): JSONObject {
        val len = input.readInt()
        if (len < 0 || len > MAX_MSG) throw IOException("bad message length: $len")
        val buf = ByteArray(len)
        input.readFully(buf)
        return JSONObject(String(buf, Charsets.UTF_8))
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * pinnedFp != null -> normal connection: abort unless the laptop's certificate matches.
 * pinnedFp == null -> pairing: just record the fingerprint (the 6-digit code is what
 *                     lets the human verify it; no secrets are sent in this mode).
 */
fun openTls(ip: String, pinnedFp: String?, soTimeoutMs: Int = 5000): Conn {
    var seen: String? = null
    var mismatch = false

    val tm = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val fp = Crypto.fingerprintOf(chain[0])
            seen = fp
            if (pinnedFp != null && fp != pinnedFp) {
                mismatch = true
                throw CertificateException("fingerprint mismatch")
            }
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(null, arrayOf(tm), null)

    val plain = Socket()
    try {
        plain.connect(InetSocketAddress(ip, PORT), 3000)
        val ssl = ctx.socketFactory.createSocket(plain, ip, PORT, true) as SSLSocket
        ssl.soTimeout = soTimeoutMs
        ssl.startHandshake()
        return Conn(ssl, seen!!)
    } catch (e: Exception) {
        runCatching { plain.close() }
        if (mismatch) throw IdentityChangedException()
        throw e
    }
}

class ClipSyncClient(private val store: DeviceStore) {

    @Volatile private var pairingConn: Conn? = null

    fun sendClipboard(d: PairedDevice, text: String) {
        authenticated(d) { c ->
            c.send(
                JSONObject()
                    .put("type", "clipboard")
                    .put("id", Crypto.randomHex(8))
                    .put("text", text)
            )
            val r = c.read()
            if (r.optString("type") != "clipboard_ok") {
                throw IOException(r.optString("reason", "the laptop did not accept the text"))
            }
        }
    }

    fun cancelPairing() {
        pairingConn?.close()
    }

    /**
     * Pairs with the laptop at [ip]. [confirmCode] is called with the 6-digit code and must
     * return true only if the user says it matches the laptop. It may block (it runs on a
     * background thread).
     */
    fun pair(ip: String, confirmCode: (String) -> Boolean): PairedDevice {
        val conn = openTls(ip, null)
        pairingConn = conn
        try {
            val nonceP = Crypto.randomHex(16)
            // Commit first (hash of our nonce), reveal later: this is what stops
            // a man-in-the-middle from grinding for a matching code
            conn.send(
                JSONObject()
                    .put("type", "pair_request")
                    .put("device_id", store.deviceId)
                    .put("name", Build.MODEL)
                    .put("commit", Crypto.sha256Hex(nonceP))
            )

            val challenge = conn.read()
            if (challenge.optString("type") != "pair_challenge") {
                throw IOException(challenge.optString("reason", "pairing refused"))
            }
            val nonceS = challenge.getString("nonce")
            conn.send(JSONObject().put("type", "pair_reveal").put("nonce", nonceP))

            val code = Crypto.sasCode(conn.fingerprint, nonceP, nonceS, store.deviceId)

            // Block until the user says whether the code matches the laptop's
            val matches = confirmCode("${code.take(3)} ${code.drop(3)}")
            conn.send(JSONObject().put("type", "pair_confirm").put("match", matches))
            if (!matches) throw CodeRejectedException()

            conn.socket.soTimeout = 120_000  // now a human has to type "y" on the laptop
            val resp = conn.read()
            return when (resp.optString("type")) {
                "pair_ok" -> PairedDevice(
                    name = resp.optString("server_name", "laptop"),
                    ip = ip,
                    fp = conn.fingerprint,
                    secret = resp.getString("secret"),
                    pairedAt = System.currentTimeMillis()
                )
                "pair_denied" -> throw IOException("The laptop denied the pairing")
                else -> throw IOException(resp.optString("reason", "pairing failed"))
            }
        } finally {
            pairingConn = null
            conn.close()
        }
    }

    // Connect with the saved fingerprint, authenticate, then run [block]
    private fun <T> authenticated(d: PairedDevice, block: (Conn) -> T): T =
        openTls(d.ip, d.fp).use { conn ->
            conn.send(
                JSONObject()
                    .put("type", "auth")
                    .put("device_id", store.deviceId)
                    .put("secret", d.secret)
            )
            if (conn.read().optString("type") != "auth_ok") throw AuthRejectedException()
            block(conn)
        }

    fun hello(d: PairedDevice): String = authenticated(d) { c ->
        c.send(JSONObject().put("type", "hello").put("version", 1).put("name", Build.MODEL))
        "Connected to ${c.read().optString("name", d.name)}"
    }

    fun forgetOnLaptop(d: PairedDevice) {
        authenticated(d) { c ->
            c.send(JSONObject().put("type", "forget"))
            if (c.read().optString("type") != "forget_ok") {
                throw IOException("The laptop did not confirm")
            }
        }
    }
}