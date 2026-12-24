package com.example.clipsync

import android.Manifest
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

enum class SessionStatus { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING, ERROR }

data class SessionSnapshot(
    val status: SessionStatus = SessionStatus.DISCONNECTED,
    val deviceFp: String? = null,
    val message: String = ""
)

class ClipSyncService : Service() {

    companion object {
        const val ACTION_STOP = "com.example.clipsync.ACTION_STOP"
        private const val CHANNEL_ID = "clipsync_foreground"
        private const val CHANNEL_ALERTS_ID = "clipsync_alerts"
        private const val LEGACY_FILES_CHANNEL_ID = "clipsync_files"
        private const val NOTIFICATION_ID = 1
        private const val CONNECTED_NOTIF_ID = 2
        private val fileNotifIds = AtomicInteger(100)
        private const val TAG = "ClipSyncService"

        private const val PING_INTERVAL_MS = 15_000L
        private const val PONG_TIMEOUT_MS = 10_000L
        private const val SOCKET_TIMEOUT_MS = 45_000
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val SEND_REPLY_TIMEOUT_S = 10L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val listeners = CopyOnWriteArraySet<(SessionSnapshot) -> Unit>()

        @Volatile private var instance: ClipSyncService? = null
        @Volatile private var current = SessionSnapshot()

        fun snapshot(): SessionSnapshot = current

        fun addListener(listener: (SessionSnapshot) -> Unit) {
            listeners.add(listener)
        }

        fun removeListener(listener: (SessionSnapshot) -> Unit) {
            listeners.remove(listener)
        }

        private fun publish(next: SessionSnapshot) {
            current = next
            mainHandler.post {
                for (l in listeners) l(next)
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, ClipSyncService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ClipSyncService::class.java))
        }

        /**
         * Sends clipboard text over the open persistent session if it is connected to
         * [expectedFp]. Returns false if the caller should fall back to a one-shot connection.
         * [onResult] is always invoked on the main thread.
         */
        fun sendClipboard(
            expectedFp: String,
            text: String,
            onResult: (Result<Unit>) -> Unit
        ): Boolean {
            val svc = instance ?: return false
            return svc.sendOverSession(expectedFp, text, onResult)
        }

        private fun canPostNotifications(context: Context): Boolean =
            Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

        fun ensureAlertChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.deleteNotificationChannel(LEGACY_FILES_CHANNEL_ID)
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ALERTS_ID,
                        "ClipSync alerts",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Popup alerts when connected or when files finish transferring"
                    }
                )
            }
        }

        fun postAlertNotification(
            context: Context,
            notifId: Int,
            title: String,
            body: String,
            contentIntent: PendingIntent
        ) {
            if (!canPostNotifications(context)) return
            ensureAlertChannel(context)
            val n = NotificationCompat.Builder(context, CHANNEL_ALERTS_ID)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(contentIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(notifId, n)
        }

        fun notifyFileSent(context: Context, summary: String) {
            val notifId = fileNotifIds.incrementAndGet()
            val openIntent = PendingIntent.getActivity(
                context,
                notifId,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            postAlertNotification(context, notifId, "File transferred", summary, openIntent)
        }
    }

    private lateinit var store: DeviceStore
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered = false

    private val running = AtomicBoolean(false)
    private val waitLock = java.lang.Object()
    private val pending = ConcurrentHashMap<String, (Result<Unit>) -> Unit>()

    @Volatile private var activeConn: Conn? = null
    @Volatile private var targetFp: String? = null
    @Volatile private var awaitingPongSinceMs = 0L
    @Volatile private var backoffMs = INITIAL_BACKOFF_MS
    @Volatile private var lastRemoteHash: String? = null

    private var workerThread: Thread? = null
    private var scheduler: ScheduledExecutorService? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (running.get() && current.status == SessionStatus.RECONNECTING) {
                backoffMs = INITIAL_BACKOFF_MS
                wakeWorker()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = DeviceStore(this)
        connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager

        createNotificationChannel()
        startForegroundCompat("Starting…")

        runCatching {
            connectivity.registerDefaultNetworkCallback(networkCallback)
            networkRegistered = true
        }.onFailure { e ->
            Log.w(TAG, "NetworkCallback unavailable: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            publish(SessionSnapshot(SessionStatus.DISCONNECTED, null, ""))
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val sel = store.selected()
        if (sel == null) {
            publish(SessionSnapshot(SessionStatus.DISCONNECTED, null, ""))
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        if (running.get()) {
            if (targetFp != sel.fp) {
                targetFp = sel.fp
                backoffMs = INITIAL_BACKOFF_MS
                activeConn?.close()
                wakeWorker()
            }
            return START_STICKY
        }

        targetFp = sel.fp
        backoffMs = INITIAL_BACKOFF_MS
        running.set(true)
        scheduler = Executors.newSingleThreadScheduledExecutor()
        workerThread = thread(name = "ClipSyncSession") { sessionLoop() }
        return START_STICKY
    }

    private fun sessionLoop() {
        while (running.get()) {
            val d = store.selected()
            if (d == null) {
                stopSelf()
                break
            }
            targetFp = d.fp

            val initial = backoffMs == INITIAL_BACKOFF_MS && current.status != SessionStatus.RECONNECTING
            val connectingMsg = if (initial) "Connecting to ${d.name}…" else "Reconnecting to ${d.name}…"
            publish(
                SessionSnapshot(
                    if (initial) SessionStatus.CONNECTING else SessionStatus.RECONNECTING,
                    d.fp,
                    connectingMsg
                )
            )
            updateNotification(connectingMsg)

            var conn: Conn? = null
            var pingTask: ScheduledFuture<*>? = null
            try {
                conn = openTls(d.ip, d.fp, soTimeoutMs = SOCKET_TIMEOUT_MS)
                if (!running.get()) break

                conn.send(
                    JSONObject()
                        .put("type", "auth")
                        .put("device_id", store.deviceId)
                        .put("secret", d.secret)
                )
                val auth = conn.read()
                if (auth.optString("type") != "auth_ok") throw AuthRejectedException()

                val serverName = auth.optString("name", d.name)
                activeConn = conn
                backoffMs = INITIAL_BACKOFF_MS
                awaitingPongSinceMs = 0L

                publish(SessionSnapshot(SessionStatus.CONNECTED, d.fp, "Connected to $serverName"))
                updateNotification("Connected to $serverName")
                notifyConnected(serverName)

                val currentConn = conn
                pingTask = scheduler?.scheduleWithFixedDelay({
                    if (!running.get() || activeConn !== currentConn) return@scheduleWithFixedDelay
                    if (awaitingPongSinceMs != 0L) return@scheduleWithFixedDelay

                    val sentAt = SystemClock.elapsedRealtime()
                    awaitingPongSinceMs = sentAt
                    try {
                        currentConn.send(JSONObject().put("type", "ping"))
                    } catch (_: Exception) {
                        currentConn.close()
                        return@scheduleWithFixedDelay
                    }
                    runCatching {
                        scheduler?.schedule({
                            if (activeConn === currentConn && awaitingPongSinceMs == sentAt) {
                                Log.i(TAG, "Pong timeout; closing dead session")
                                currentConn.close()
                            }
                        }, PONG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }
                }, PING_INTERVAL_MS, PING_INTERVAL_MS, TimeUnit.MILLISECONDS)

                while (running.get() && activeConn === conn) {
                    val msg = conn.read()
                    when (msg.optString("type")) {
                        "pong" -> awaitingPongSinceMs = 0L
                        "clipboard" -> {
                            if (msg.has("text") && !msg.isNull("text")) {
                                val text = msg.getString("text")
                                if (text.length <= MAX_CLIPBOARD_CHARS) {
                                    mainHandler.post { applyClipboard(text) }
                                }
                            }
                        }
                        "clipboard_ok" -> {
                            val id = msg.optString("id", "")
                            if (id.isNotEmpty()) {
                                pending.remove(id)?.let { cb ->
                                    mainHandler.post { cb(Result.success(Unit)) }
                                }
                            }
                        }
                        "file_offer" -> {
                            val id = msg.optString("id", "")
                            val name = msg.optString("name", "file")
                            val size = msg.optLong("size", -1L)
                            if (id.isNotEmpty() && size in 0L..MAX_FILE_BYTES) {
                                handleIncomingFileOffer(d, id, name, size)
                            }
                        }
                        "auth_failed" -> throw AuthRejectedException()
                        "error" -> {
                            val id = msg.optString("id", "")
                            val reason = msg.optString("reason", "server error")
                            if (id.isNotEmpty()) {
                                pending.remove(id)?.let { cb ->
                                    mainHandler.post { cb(Result.failure(IOException(reason))) }
                                }
                            }
                        }
                    }
                }
            } catch (_: IdentityChangedException) {
                running.set(false)
                publish(
                    SessionSnapshot(
                        SessionStatus.ERROR,
                        d.fp,
                        "⚠ ${d.name}'s identity changed. Forget and pair again only if you trust the network."
                    )
                )
                updateNotification("Identity changed — stopped")
                stopSelf()
                break
            } catch (_: AuthRejectedException) {
                running.set(false)
                publish(
                    SessionSnapshot(
                        SessionStatus.ERROR,
                        d.fp,
                        "${d.name} no longer recognizes this phone. Forget and pair again."
                    )
                )
                updateNotification("Pairing revoked — stopped")
                stopSelf()
                break
            } catch (e: Exception) {
                if (!running.get()) break
                Log.i(TAG, "Session dropped (${e.javaClass.simpleName})")
            } finally {
                pingTask?.cancel(false)
                if (activeConn === conn) activeConn = null
                conn?.close()
                failAllPending(IOException("Disconnected from ${d.name}"))
            }

            if (running.get()) {
                val sleepMs = backoffMs
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                val waitSec = sleepMs / 1000
                publish(
                    SessionSnapshot(
                        SessionStatus.RECONNECTING,
                        d.fp,
                        "Reconnecting to ${d.name} in ${waitSec}s…"
                    )
                )
                updateNotification("Reconnecting to ${d.name}…")
                synchronized(waitLock) {
                    if (running.get()) {
                        try {
                            waitLock.wait(sleepMs)
                        } catch (_: InterruptedException) {
                        }
                    }
                }
            }
        }
    }

    private fun applyClipboard(text: String) {
        lastRemoteHash = Crypto.sha256Hex(text)
        runCatching {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ClipSync", text))
            Log.i(TAG, "Applied clipboard from laptop (${text.length} chars)")
            val snap = current
            if (snap.status == SessionStatus.CONNECTED) {
                publish(snap.copy(message = "Received ${text.length} chars from laptop"))
            }
        }.onFailure { e ->
            Log.w(TAG, "Could not write clipboard: ${e.message}")
        }
    }

    private fun handleIncomingFileOffer(d: PairedDevice, transferId: String, name: String, size: Long) {
        val appCtx = applicationContext
        thread(name = "ClipSyncFileDownload") {
            try {
                val snapStart = current
                if (snapStart.status == SessionStatus.CONNECTED) {
                    publish(snapStart.copy(message = "Receiving $name…"))
                }
                val received = ClipSyncClient(store).receiveFile(d, appCtx, transferId) { done, total ->
                    val pct = if (total > 0) ((done * 100) / total).toInt() else 100
                    val s = current
                    if (s.status == SessionStatus.CONNECTED) {
                        publish(s.copy(message = "Receiving $name… $pct%"))
                    }
                }
                val sizeStr = formatBytes(received.size)
                Log.i(TAG, "Saved file from laptop: ${received.name} (${received.size} bytes)")
                val snapDone = current
                if (snapDone.status == SessionStatus.CONNECTED) {
                    publish(snapDone.copy(message = "Saved ${received.name} ($sizeStr)"))
                }
                notifyFileReceived(received)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to receive $name ($size bytes): ${e.message}")
                val snapErr = current
                if (snapErr.status == SessionStatus.CONNECTED) {
                    publish(snapErr.copy(message = "Couldn't receive $name: ${e.message ?: "error"}"))
                }
            }
        }
    }

    private fun notifyConnected(serverName: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            CONNECTED_NOTIF_ID,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        postAlertNotification(
            this,
            CONNECTED_NOTIF_ID,
            "Connected",
            "Connected to $serverName",
            openIntent
        )
    }

    private fun notifyFileReceived(file: ReceivedFile) {
        val notifId = fileNotifIds.incrementAndGet()
        val viewIntent = if (file.uri != null) {
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(file.uri, file.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            this,
            notifId,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        postAlertNotification(
            this,
            notifId,
            "File transferred",
            "${file.name} (${formatBytes(file.size)}) saved to Downloads/ClipSync",
            pi
        )
    }

    private fun formatBytes(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
        n < 1024L * 1024 * 1024 -> "%.1f MB".format(n / (1024.0 * 1024.0))
        else -> "%.2f GB".format(n / (1024.0 * 1024.0 * 1024.0))
    }

    private fun sendOverSession(
        expectedFp: String,
        text: String,
        onResult: (Result<Unit>) -> Unit
    ): Boolean {
        val conn = activeConn
        val snap = current
        val sched = scheduler
        if (conn == null || sched == null ||
            snap.status != SessionStatus.CONNECTED ||
            snap.deviceFp != expectedFp
        ) {
            return false
        }

        val id = Crypto.randomHex(8)
        pending[id] = onResult
        val scheduled = runCatching {
            sched.schedule({
                pending.remove(id)?.let { cb ->
                    mainHandler.post { cb(Result.failure(IOException("Timed out waiting for laptop"))) }
                }
            }, SEND_REPLY_TIMEOUT_S, TimeUnit.SECONDS)
        }.isSuccess
        if (!scheduled) {
            pending.remove(id)
            return false
        }

        thread(name = "ClipSyncSend") {
            try {
                conn.send(
                    JSONObject()
                        .put("type", "clipboard")
                        .put("id", id)
                        .put("text", text)
                )
            } catch (e: Exception) {
                pending.remove(id)?.let { cb ->
                    mainHandler.post { cb(Result.failure(e)) }
                }
            }
        }
        return true
    }

    private fun failAllPending(error: Exception) {
        for (k in pending.keys.toList()) {
            pending.remove(k)?.let { cb ->
                mainHandler.post { cb(Result.failure(error)) }
            }
        }
    }

    private fun wakeWorker() {
        synchronized(waitLock) {
            waitLock.notifyAll()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "ClipSync connection",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            ensureAlertChannel(this)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val sendIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, ClipboardSendActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClipSyncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ClipSync")
            .setContentText(statusText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .addAction(0, "Send clipboard", sendIntent)
            .addAction(0, "Disconnect", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(statusText: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun startForegroundCompat(statusText: String) {
        val n = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running.set(false)
        if (networkRegistered) {
            runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
            networkRegistered = false
        }
        activeConn?.close()
        wakeWorker()
        workerThread?.interrupt()
        scheduler?.shutdownNow()
        scheduler = null
        failAllPending(IOException("Disconnected"))
        runCatching {
            getSystemService(NotificationManager::class.java).cancel(CONNECTED_NOTIF_ID)
        }
        if (current.status != SessionStatus.ERROR) {
            publish(SessionSnapshot(SessionStatus.DISCONNECTED, null, ""))
        }
        if (instance === this) instance = null
        super.onDestroy()
    }
}