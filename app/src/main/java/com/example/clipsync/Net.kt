package com.example.clipsync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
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
const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
private const val MAX_MSG = 1_000_000
private const val FILE_CHUNK_SIZE = 65_536
private const val FILE_SOCKET_TIMEOUT_MS = 60_000

data class ReceivedFile(
    val name: String,
    val size: Long,
    val mime: String,
    val uri: Uri?
)

class IdentityChangedException : Exception("The laptop's identity changed")
class AuthRejectedException : Exception("The laptop no longer recognizes this phone")
class CodeRejectedException : Exception("The codes did not match")

object Crypto {
    private val rng = SecureRandom()

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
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

    fun writeRaw(buf: ByteArray, offset: Int, len: Int) {
        synchronized(writeLock) {
            out.write(buf, offset, len)
        }
    }

    fun flush() {
        synchronized(writeLock) {
            out.flush()
        }
    }

    fun readRaw(buf: ByteArray, offset: Int, len: Int): Int = input.read(buf, offset, len)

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

    /**
     * Streams a content [uri] to [d] over a dedicated transfer TLS connection (so the
     * persistent clipboard session stays open). Returns the saved filename on the laptop.
     */
    fun sendFile(
        d: PairedDevice,
        context: Context,
        uri: Uri,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null
    ): String {
        val resolver = context.contentResolver
        val (name, queriedSize) = queryUriNameAndSize(context, uri)
        val mime = resolver.getType(uri) ?: "application/octet-stream"

        // If the content provider does not report a size upfront, spool once to cache so
        // we can send an exact byte count in file_offer.
        var tempFile: File? = null
        val size: Long
        val openStream: () -> InputStream
        if (queriedSize != null && queriedSize >= 0) {
            size = queriedSize
            openStream = {
                resolver.openInputStream(uri)
                    ?: throw IOException("Could not open selected file")
            }
        } else {
            val tmp = File.createTempFile("clipsync-upload-", ".tmp", context.cacheDir)
            tempFile = tmp
            val src = resolver.openInputStream(uri)
                ?: throw IOException("Could not open selected file")
            src.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(FILE_CHUNK_SIZE)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_FILE_BYTES) {
                            throw IOException("File is too large (max 2 GB)")
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            size = tmp.length()
            openStream = { tmp.inputStream() }
        }

        try {
            if (size > MAX_FILE_BYTES) {
                throw IOException("File is too large (max 2 GB)")
            }

            val transferId = Crypto.randomHex(8)
            return openTls(d.ip, d.fp, soTimeoutMs = FILE_SOCKET_TIMEOUT_MS).use { conn ->
                conn.send(
                    JSONObject()
                        .put("type", "auth")
                        .put("role", "transfer")
                        .put("device_id", store.deviceId)
                        .put("secret", d.secret)
                )
                if (conn.read().optString("type") != "auth_ok") throw AuthRejectedException()

                conn.send(
                    JSONObject()
                        .put("type", "file_offer")
                        .put("id", transferId)
                        .put("name", name)
                        .put("size", size)
                        .put("mime", mime)
                )

                val decision = conn.read()
                when (decision.optString("type")) {
                    "file_accept" -> Unit
                    "auth_failed" -> throw AuthRejectedException()
                    "file_reject" -> throw IOException(
                        decision.optString("reason", "The laptop rejected the file")
                    )
                    else -> throw IOException(
                        decision.optString("reason", "Unexpected reply from laptop")
                    )
                }

                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(FILE_CHUNK_SIZE)
                var sent = 0L
                var lastReportMs = 0L

                openStream().use { input ->
                    while (sent < size) {
                        val toRead = minOf(buf.size.toLong(), size - sent).toInt()
                        val n = input.read(buf, 0, toRead)
                        if (n <= 0) {
                            throw IOException("File ended early ($sent of $size bytes)")
                        }
                        conn.writeRaw(buf, 0, n)
                        digest.update(buf, 0, n)
                        sent += n
                        val nowMs = System.currentTimeMillis()
                        if (onProgress != null && (nowMs - lastReportMs >= 100 || sent == size)) {
                            lastReportMs = nowMs
                            onProgress(sent, size)
                        }
                    }
                }
                conn.flush()

                conn.send(
                    JSONObject()
                        .put("type", "file_done")
                        .put("id", transferId)
                        .put("sha256", Crypto.hex(digest.digest()))
                )

                val doneResp = conn.read()
                if (doneResp.optString("type") != "file_ok") {
                    throw IOException(doneResp.optString("reason", "The laptop could not save the file"))
                }
                doneResp.optString("saved_as", name)
            }
        } finally {
            tempFile?.delete()
        }
    }

    private fun queryUriNameAndSize(context: Context, uri: Uri): Pair<String, Long?> {
        var name: String? = null
        var size: Long? = null
        val resolver = context.contentResolver
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        val s = cursor.getLong(sizeIdx)
                        if (s >= 0) size = s
                    }
                }
            }
        }
        if (size == null) {
            runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) size = afd.length
                }
            }
        }
        val cleanName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "file"
        return cleanName to size
    }

    /**
     * Pulls an offered file from [d] over a dedicated transfer TLS connection, verifies
     * its SHA-256 digest, and commits it atomically into Downloads/ClipSync.
     */
    fun receiveFile(
        d: PairedDevice,
        context: Context,
        transferId: String,
        onProgress: ((receivedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): ReceivedFile {
        return openTls(d.ip, d.fp, soTimeoutMs = FILE_SOCKET_TIMEOUT_MS).use { conn ->
            conn.send(
                JSONObject()
                    .put("type", "auth")
                    .put("role", "transfer")
                    .put("device_id", store.deviceId)
                    .put("secret", d.secret)
            )
            if (conn.read().optString("type") != "auth_ok") throw AuthRejectedException()

            conn.send(
                JSONObject()
                    .put("type", "file_pull")
                    .put("id", transferId)
            )

            val meta = conn.read()
            when (meta.optString("type")) {
                "file_data" -> Unit
                "auth_failed" -> throw AuthRejectedException()
                else -> throw IOException(meta.optString("reason", "Could not download file"))
            }

            val safeName = sanitizeFileName(meta.optString("name", "file"))
            val size = meta.optLong("size", -1L)
            if (size < 0L || size > MAX_FILE_BYTES) {
                throw IOException("Invalid file size: $size")
            }
            val mime = meta.optString("mime", "application/octet-stream")
                .ifBlank { "application/octet-stream" }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                receiveViaMediaStore(conn, context, transferId, safeName, size, mime, onProgress)
            } else {
                receiveToAppDownloads(conn, context, transferId, safeName, size, mime, onProgress)
            }
        }
    }

    private fun receiveViaMediaStore(
        conn: Conn,
        context: Context,
        transferId: String,
        safeName: String,
        size: Long,
        mime: String,
        onProgress: ((Long, Long) -> Unit)?
    ): ReceivedFile {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ClipSync")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create file in Downloads/ClipSync")

        var committed = false
        try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("Could not open Downloads output stream")
            val actualHex = out.use { stream ->
                readExactAndHash(conn, size, stream, onProgress)
            }
            verifyFileDone(conn, transferId, actualHex)

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            committed = true

            val finalName = queryUriNameAndSize(context, uri).first
            conn.send(JSONObject().put("type", "file_ok").put("id", transferId))
            return ReceivedFile(finalName, size, mime, uri)
        } finally {
            if (!committed) {
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }

    private fun receiveToAppDownloads(
        conn: Conn,
        context: Context,
        transferId: String,
        safeName: String,
        size: Long,
        mime: String,
        onProgress: ((Long, Long) -> Unit)?
    ): ReceivedFile {
        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val dir = File(baseDir, "ClipSync").apply { mkdirs() }
        val part = File(dir, ".clipsync-${Crypto.randomHex(8)}.part")
        var committed = false
        try {
            val actualHex = part.outputStream().use { stream ->
                readExactAndHash(conn, size, stream, onProgress)
            }
            verifyFileDone(conn, transferId, actualHex)

            val dest = uniqueFile(dir, safeName)
            if (!part.renameTo(dest)) {
                throw IOException("Could not finalize downloaded file")
            }
            committed = true
            conn.send(JSONObject().put("type", "file_ok").put("id", transferId))
            return ReceivedFile(dest.name, size, mime, null)
        } finally {
            if (!committed) {
                runCatching { part.delete() }
            }
        }
    }

    private fun readExactAndHash(
        conn: Conn,
        size: Long,
        out: java.io.OutputStream,
        onProgress: ((Long, Long) -> Unit)?
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(FILE_CHUNK_SIZE)
        var received = 0L
        var lastReportMs = 0L
        while (received < size) {
            val toRead = minOf(buf.size.toLong(), size - received).toInt()
            val n = conn.readRaw(buf, 0, toRead)
            if (n <= 0) throw IOException("Connection closed early ($received of $size bytes)")
            out.write(buf, 0, n)
            digest.update(buf, 0, n)
            received += n
            val nowMs = System.currentTimeMillis()
            if (onProgress != null && (nowMs - lastReportMs >= 100 || received == size)) {
                lastReportMs = nowMs
                onProgress(received, size)
            }
        }
        out.flush()
        return Crypto.hex(digest.digest())
    }

    private fun verifyFileDone(conn: Conn, transferId: String, actualHex: String) {
        val done = conn.read()
        if (done.optString("type") != "file_done" || done.optString("id") != transferId) {
            throw IOException("Expected file_done from laptop")
        }
        val expectedHex = done.optString("sha256", "").lowercase()
        val match = expectedHex.length == 64 && MessageDigest.isEqual(
            actualHex.toByteArray(Charsets.US_ASCII),
            expectedHex.toByteArray(Charsets.US_ASCII)
        )
        if (!match) {
            throw IOException("Checksum mismatch — discarded corrupted download")
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/')
        val cleaned = buildString {
            for (ch in base) {
                if (ch.code >= 32 && ch.code != 127 && ch != '/' && ch != '\\') append(ch)
            }
        }.trim().trimStart('.')
        val limited = if (cleaned.length > 180) {
            val dot = cleaned.lastIndexOf('.')
            if (dot in 1 until cleaned.length - 1) {
                val ext = cleaned.substring(dot).take(20)
                cleaned.substring(0, 180 - ext.length) + ext
            } else {
                cleaned.take(180)
            }
        } else {
            cleaned
        }
        return if (limited.isEmpty() || limited == "." || limited == "..") "file" else limited
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (true) {
            candidate = File(dir, "$stem ($n)$ext")
            if (!candidate.exists()) return candidate
            n++
        }
    }
}