package com.example.clipsync

import android.Manifest
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private enum class Tone { NEUTRAL, OK, ERROR }

    private val localNetPermission = "android.permission.ACCESS_LOCAL_NETWORK"

    private lateinit var ui: UiKit
    private lateinit var store: DeviceStore
    private lateinit var client: ClipSyncClient

    private lateinit var scroll: ScrollView
    private lateinit var connectButton: ConnectButton
    private lateinit var deviceLabel: TextView
    private lateinit var deviceSub: TextView
    private lateinit var statusView: TextView
    private lateinit var deviceList: LinearLayout
    private lateinit var nearbyList: LinearLayout
    private lateinit var pairCard: LinearLayout
    private lateinit var ipInput: EditText
    private lateinit var pairBtn: TextView
    private lateinit var cancelBtn: TextView
    private lateinit var codeView: TextView
    private lateinit var pairHint: TextView

    private var discovery: Discovery? = null
    private var nearby: List<FoundLaptop> = emptyList()

    @Volatile private var pairingCancelled = false
    private var pairing = false
    @Volatile private var sendingFile = false

    private val sessionListener: (SessionSnapshot) -> Unit = { snap ->
        applySessionUi(snap, updateStatus = true)
    }

    // Request local-network access (Android 17+) and notification display (Android 13+)
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results[localNetPermission] == true) startDiscoveryIfAllowed()
        }

    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) sendFiles(uris)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 37 &&
            checkSelfPermission(localNetPermission) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(localNetPermission)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }

        ui = UiKit(this)
        store = DeviceStore(this)
        client = ClipSyncClient(store)

        buildUi()
        render()
    }

    override fun onStart() {
        super.onStart()
        ClipSyncService.addListener(sessionListener)
        applySessionUi(ClipSyncService.snapshot(), updateStatus = true)
        startDiscoveryIfAllowed()
    }

    override fun onStop() {
        ClipSyncService.removeListener(sessionListener)
        discovery?.stop()
        super.onStop()
    }

    // Reads the phone's clipboard (allowed while the app is on screen) and sends it.
    // Uses the persistent session if connected, otherwise falls back to a one-shot connection.
    private fun sendClipboard() {
        val d = store.selected()
        if (d == null) {
            setStatus("Pair a laptop first", Tone.ERROR)
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val desc = cm.primaryClipDescription
        if (Build.VERSION.SDK_INT >= 33 &&
            desc?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        ) {
            setStatus("Skipped: clipboard is marked sensitive", Tone.NEUTRAL)
            return
        }
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            setStatus("The phone's clipboard is empty", Tone.NEUTRAL)
            return
        }
        if (text.length > MAX_CLIPBOARD_CHARS) {
            setStatus("Text is too long (max 200,000 characters)", Tone.ERROR)
            return
        }

        setStatus("Sending to ${d.name}…", Tone.NEUTRAL)
        val sentLive = ClipSyncService.sendClipboard(d.fp, text) { result ->
            result
                .onSuccess { setStatus("Sent to ${d.name}'s clipboard", Tone.OK) }
                .onFailure { e -> setStatus(describe(e), Tone.ERROR) }
        }
        if (sentLive) return

        thread {
            val result = runCatching { client.sendClipboard(d, text) }
            runOnUiThread {
                result
                    .onSuccess { setStatus("Sent to ${d.name}'s clipboard", Tone.OK) }
                    .onFailure { e -> setStatus(describe(e), Tone.ERROR) }
            }
        }
    }

    private fun pickFilesToSend() {
        if (store.selected() == null) {
            setStatus("Pair a laptop first", Tone.ERROR)
            return
        }
        if (sendingFile) {
            setStatus("A file transfer is already in progress", Tone.NEUTRAL)
            return
        }
        filePickerLauncher.launch(arrayOf("*/*"))
    }

    private fun sendFiles(uris: List<Uri>) {
        val d = store.selected()
        if (d == null) {
            setStatus("Pair a laptop first", Tone.ERROR)
            return
        }
        if (sendingFile) return
        sendingFile = true

        val appCtx = applicationContext
        val totalFiles = uris.size
        setStatus(
            if (totalFiles == 1) "Sending file to ${d.name}…"
            else "Sending $totalFiles files to ${d.name}…",
            Tone.NEUTRAL
        )

        thread(name = "ClipSyncFileUpload") {
            var lastSaved = ""
            val result = runCatching {
                uris.forEachIndexed { index, uri ->
                    val prefix = if (totalFiles > 1) "(${index + 1}/$totalFiles) " else ""
                    lastSaved = client.sendFile(d, appCtx, uri) { sent, total ->
                        val pct = if (total > 0) ((sent * 100) / total).toInt() else 100
                        runOnUiThread {
                            setStatus("Sending ${prefix}to ${d.name}… $pct%", Tone.NEUTRAL)
                        }
                    }
                }
            }
            sendingFile = false
            runOnUiThread {
                result
                    .onSuccess {
                        val msg = if (totalFiles == 1) "Sent $lastSaved to ${d.name}"
                        else "Sent $totalFiles files to ${d.name}"
                        setStatus(msg, Tone.OK)
                        ClipSyncService.notifyFileSent(appCtx, msg)
                    }
                    .onFailure { e -> setStatus(describe(e), Tone.ERROR) }
            }
        }
    }

    // ---------- discovery ----------
    private fun startDiscoveryIfAllowed() {
        if (Build.VERSION.SDK_INT < 34) return
        val allowed = Build.VERSION.SDK_INT < 37 ||
                checkSelfPermission(localNetPermission) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return
        val d = discovery ?: Discovery(this) { list -> onFound(list) }.also { discovery = it }
        d.start()
    }

    private fun onFound(list: List<FoundLaptop>) {
        nearby = list
        var changed = false
        for (f in list) {
            if (f.fpPrefix.isEmpty()) continue
            val d = store.list().firstOrNull { it.fp.startsWith(f.fpPrefix) } ?: continue
            if (d.ip != f.ip) {
                store.updateIp(d.fp, f.ip)
                changed = true
            }
        }
        if (changed) render() else renderNearby()
    }

    private fun renderNearby() {
        nearbyList.removeAllViews()
        val pairedFps = store.list().map { it.fp }
        val fresh = nearby.filter { f ->
            f.fpPrefix.isEmpty() || pairedFps.none { it.startsWith(f.fpPrefix) }
        }
        if (fresh.isEmpty()) {
            val msg = if (Build.VERSION.SDK_INT >= 34) "Looking for laptops running the server…"
            else "Discovery needs Android 14 or newer"
            nearbyList.addView(ui.caption(msg), ui.params(topDp = 6))
            return
        }
        for (f in fresh) {
            nearbyList.addView(ui.nearbyRow(f.name, f.ip) { startPairing(f.ip) })
        }
    }

    // ---------- layout ----------
    private fun buildUi() {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ui.title("ClipSync"))
            addView(ui.caption("Linux ↔ Android, on your own network"))
        }

        connectButton = ConnectButton(this).apply { onTap { onCircleTapped() } }
        deviceLabel = ui.text("", 17f, Palette.textPrimary, true).apply { gravity = Gravity.CENTER }
        deviceSub = ui.caption("").apply { gravity = Gravity.CENTER }
        statusView = ui.text("", 14f, Palette.textSecondary).apply { gravity = Gravity.CENTER }

        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, ui.dp(28), 0, ui.dp(12))
            addView(
                connectButton,
                LinearLayout.LayoutParams(UiKit.WRAP, UiKit.WRAP).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            )
            addView(deviceLabel, ui.params(topDp = 16))
            addView(deviceSub, ui.params())
            addView(statusView, ui.params(topDp = 12))
            addView(
                ui.button("Send clipboard to laptop", ButtonStyle.SECONDARY) { sendClipboard() },
                ui.params(topDp = 16)
            )
            addView(
                ui.button("Send file to laptop", ButtonStyle.SECONDARY) { pickFilesToSend() },
                ui.params(topDp = 10)
            )
        }

        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val devicesCard = ui.card().apply {
            addView(ui.sectionLabel("Your laptops"))
            addView(deviceList)
        }

        nearbyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ipInput = ui.input("Laptop IP, e.g. 192.168.xx.xx")
        pairBtn = ui.button("Pair new laptop") { startPairing() }
        cancelBtn = ui.button("Cancel", ButtonStyle.SECONDARY) {
            pairingCancelled = true
            client.cancelPairing()
        }.apply { visibility = View.GONE }
        codeView = ui.text("", 38f, Palette.primary, true).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.12f
            visibility = View.GONE
        }
        pairHint = ui.caption("").apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        pairCard = ui.card().apply {
            addView(ui.sectionLabel("Add a laptop"))
            addView(ui.caption("On the laptop run:  python3 server.py --pair"), ui.params(topDp = 6))
            addView(ui.caption("Nearby laptops"), ui.params(topDp = 14))
            addView(nearbyList)
            addView(ui.caption("Or enter an IP address"), ui.params(topDp = 14))
            addView(ipInput, ui.params(topDp = 6))
            addView(pairBtn, ui.params(topDp = 12))
            addView(cancelBtn, ui.params(topDp = 8))
            addView(codeView, ui.params(topDp = 12))
            addView(pairHint, ui.params(topDp = 4))
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(center)
            addView(devicesCard)
            addView(pairCard)
        }
        scroll = ScrollView(this).apply {
            setBackgroundColor(Palette.bg)
            isFillViewport = true
            addView(content)
        }
        setContentView(scroll)

        val pad = ui.dp(20)
        content.setPadding(pad, pad, pad, pad)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            content.setPadding(
                pad + bars.left, pad + bars.top, pad + bars.right,
                pad + max(bars.bottom, ime.bottom)
            )
            insets
        }
    }

    // ---------- drawing the current state ----------
    private fun render() {
        val sel = store.selected()

        deviceList.removeAllViews()
        val devices = store.list()
        if (devices.isEmpty()) {
            deviceList.addView(ui.caption("No paired laptops yet"), ui.params(topDp = 8))
        }
        for (d in devices) {
            deviceList.addView(
                ui.deviceRow(
                    d, d.fp == sel?.fp,
                    onSelect = {
                        store.selectedFp = d.fp
                        val snap = ClipSyncService.snapshot()
                        if (snap.deviceFp != null && snap.deviceFp != d.fp &&
                            snap.status != SessionStatus.DISCONNECTED
                        ) {
                            ClipSyncService.stop(this)
                        }
                        setStatus("", Tone.NEUTRAL)
                        render()
                    },
                    onForget = { confirmForget(d) }
                )
            )
        }

        applySessionUi(ClipSyncService.snapshot(), updateStatus = false)
        renderNearby()
    }

    private fun applySessionUi(snap: SessionSnapshot, updateStatus: Boolean) {
        val sel = store.selected()
        if (sel == null) {
            connectButton.setState(ConnState.NO_DEVICE)
            deviceLabel.text = "No laptop paired"
            deviceSub.text = "Tap the button to pair one"
            return
        }
        deviceLabel.text = sel.name
        deviceSub.text = sel.ip

        if (snap.deviceFp != null && snap.deviceFp != sel.fp &&
            snap.status != SessionStatus.DISCONNECTED
        ) {
            connectButton.setState(ConnState.IDLE)
            return
        }

        when (snap.status) {
            SessionStatus.DISCONNECTED -> connectButton.setState(ConnState.IDLE)
            SessionStatus.CONNECTING, SessionStatus.RECONNECTING -> {
                connectButton.setState(ConnState.CONNECTING)
                if (updateStatus && snap.message.isNotEmpty()) {
                    setStatus(snap.message, Tone.NEUTRAL)
                }
            }
            SessionStatus.CONNECTED -> {
                // Stays green for as long as the background session is alive
                connectButton.setState(ConnState.CONNECTED)
                if (updateStatus && snap.message.isNotEmpty()) {
                    setStatus(snap.message, Tone.OK)
                }
            }
            SessionStatus.ERROR -> {
                connectButton.setState(ConnState.ERROR)
                if (updateStatus && snap.message.isNotEmpty()) {
                    setStatus(snap.message, Tone.ERROR)
                }
            }
        }
    }

    private fun setStatus(text: String, tone: Tone) {
        statusView.text = text
        statusView.setTextColor(
            when (tone) {
                Tone.NEUTRAL -> Palette.textSecondary
                Tone.OK -> Palette.success
                Tone.ERROR -> Palette.danger
            }
        )
    }

    // ---------- the big button ----------
    private fun onCircleTapped() {
        if (pairing) return
        val d = store.selected()
        if (d == null) {
            focusPairing()
            return
        }
        val snap = ClipSyncService.snapshot()
        val activeForSelected = snap.deviceFp == d.fp && (
                snap.status == SessionStatus.CONNECTED ||
                        snap.status == SessionStatus.CONNECTING ||
                        snap.status == SessionStatus.RECONNECTING
                )
        if (activeForSelected) {
            ClipSyncService.stop(this)
            setStatus("Disconnected from ${d.name}", Tone.NEUTRAL)
        } else {
            ClipSyncService.start(this)
        }
    }

    private fun focusPairing() {
        scroll.post { scroll.smoothScrollTo(0, pairCard.top) }
        if (nearby.isEmpty()) {
            ipInput.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(ipInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // ---------- pairing ----------
    private fun startPairing(ipOverride: String? = null) {
        if (pairing) return
        if (ipOverride != null) ipInput.setText(ipOverride)
        val ip = (ipOverride ?: ipInput.text.toString()).trim()
        if (ip.isEmpty()) {
            setStatus("Enter the laptop's IP first", Tone.ERROR)
            scroll.post { scroll.smoothScrollTo(0, 0) }
            return
        }
        pairingCancelled = false
        setPairingUi(true)
        setStatus("Connecting…", Tone.NEUTRAL)

        thread {
            val result = runCatching {
                client.pair(ip) { code ->
                    runOnUiThread {
                        codeView.text = code
                        codeView.visibility = View.VISIBLE
                        pairHint.text = "Compare this code with the one on your laptop."
                        pairHint.visibility = View.VISIBLE
                    }
                    val matches = askCodeMatches(code)
                    runOnUiThread {
                        pairHint.text = if (matches) "Now type y on the laptop to finish pairing."
                        else "Cancelling…"
                    }
                    matches
                }
            }
            result.onSuccess { store.add(it) }

            runOnUiThread {
                setPairingUi(false)
                codeView.visibility = View.GONE
                codeView.text = ""
                pairHint.visibility = View.GONE
                result
                    .onSuccess {
                        setStatus("Paired with ${it.name}", Tone.OK)
                        render()
                    }
                    .onFailure { e ->
                        if (pairingCancelled) setStatus("Pairing cancelled", Tone.NEUTRAL)
                        else setStatus(describe(e), Tone.ERROR)
                    }
                scroll.post { scroll.smoothScrollTo(0, 0) }
            }
        }
    }

    private fun askCodeMatches(code: String): Boolean {
        val answer = CompletableFuture<Boolean>()
        runOnUiThread {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0)
                addView(ui.text(code, 40f, Palette.primary, true).apply {
                    letterSpacing = 0.12f
                    gravity = Gravity.CENTER
                })
                addView(
                    ui.caption("Look at your laptop's screen. Is it showing exactly the same code?")
                        .apply { gravity = Gravity.CENTER },
                    ui.params(topDp = 8)
                )
            }
            AlertDialog.Builder(this)
                .setTitle("Does this match the code on your laptop?")
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("Yes, it matches") { _, _ -> answer.complete(true) }
                .setNegativeButton("No") { _, _ -> answer.complete(false) }
                .show()
        }
        return try {
            answer.get(80, TimeUnit.SECONDS)
        } catch (_: Exception) {
            false
        }
    }

    private fun setPairingUi(on: Boolean) {
        pairing = on
        pairBtn.isEnabled = !on
        pairBtn.alpha = if (on) 0.5f else 1f
        ipInput.isEnabled = !on
        cancelBtn.visibility = if (on) View.VISIBLE else View.GONE
        connectButton.alpha = if (on) 0.4f else 1f
    }

    // ---------- forget ----------
    private fun confirmForget(d: PairedDevice) {
        AlertDialog.Builder(this)
            .setTitle("Forget ${d.name}?")
            .setMessage("This phone will be removed from the laptop too. You'll need to pair again.")
            .setPositiveButton("Forget") { _, _ -> forget(d) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun forget(d: PairedDevice) {
        setStatus("Forgetting ${d.name}…", Tone.NEUTRAL)
        val wasActive = ClipSyncService.snapshot().deviceFp == d.fp
        if (wasActive) ClipSyncService.stop(this)

        thread {
            if (wasActive) Thread.sleep(200)
            try {
                client.forgetOnLaptop(d)
                store.remove(d)
                runOnUiThread {
                    setStatus("Forgot ${d.name} (removed on the laptop too)", Tone.OK)
                    render()
                }
            } catch (_: AuthRejectedException) {
                store.remove(d)
                runOnUiThread {
                    setStatus("The laptop had already removed this phone. Forgotten.", Tone.NEUTRAL)
                    render()
                }
            } catch (e: Exception) {
                runOnUiThread { offerLocalRemoval(d, describe(e)) }
            }
        }
    }

    private fun offerLocalRemoval(d: PairedDevice, reason: String) {
        AlertDialog.Builder(this)
            .setTitle("Couldn't reach the laptop")
            .setMessage(
                "$reason\n\nRemove it from this phone anyway? The laptop will keep listing " +
                        "this phone until you run:\npython3 server.py --revoke ${store.deviceId.take(8)}"
            )
            .setPositiveButton("Remove here") { _, _ ->
                store.remove(d)
                setStatus("Removed from this phone only", Tone.NEUTRAL)
                render()
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    // ---------- error messages ----------
    private fun describe(e: Throwable): String = when (e) {
        is IdentityChangedException ->
            "⚠ This laptop's identity changed. It may have been reinstalled, or someone " +
                    "is impersonating it. Forget it and pair again only if you trust the network."
        is AuthRejectedException ->
            "The laptop no longer recognizes this phone. Forget it and pair again."
        is CodeRejectedException ->
            "Nothing was paired because you said the codes don't match. If they should have " +
                    "matched, someone on the network may be interfering."
        is SocketTimeoutException ->
            "Timed out. Is the laptop on, on the same Wi-Fi, and running the server?"
        else -> "Failed: ${e.message}"
    }
}