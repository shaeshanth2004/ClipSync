package com.example.clipsync

import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.net.SocketTimeoutException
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
    private lateinit var pairCard: LinearLayout
    private lateinit var ipInput: EditText
    private lateinit var pairBtn: TextView
    private lateinit var cancelBtn: TextView
    private lateinit var codeView: TextView
    private lateinit var pairHint: TextView

    @Volatile private var pairingCancelled = false
    private var pairing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // Dark mode makes dialogs match the dark blue theme
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false      // light icons on the dark background
            isAppearanceLightNavigationBars = false
        }

        if (Build.VERSION.SDK_INT >= 37) {
            requestPermissions(arrayOf(localNetPermission), 1)
        }

        ui = UiKit(this)
        store = DeviceStore(this)          // creates this phone's device ID on first launch
        client = ClipSyncClient(store)

        buildUi()
        render()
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
        }

        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val devicesCard = ui.card().apply {
            addView(ui.sectionLabel("Your laptops"))
            addView(deviceList)
        }

        ipInput = ui.input("Laptop IP, e.g. 192.168.1.7")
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
            addView(ipInput, ui.params(topDp = 12))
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

        // Keep content clear of the status bar, navigation bar and keyboard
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
                        setStatus("", Tone.NEUTRAL)
                        render()
                    },
                    onForget = { confirmForget(d) }
                )
            )
        }

        if (sel == null) {
            connectButton.setState(ConnState.NO_DEVICE)
            deviceLabel.text = "No laptop paired"
            deviceSub.text = "Tap the button to pair one"
        } else {
            connectButton.setState(ConnState.IDLE)
            deviceLabel.text = sel.name
            deviceSub.text = sel.ip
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
        if (d == null) focusPairing() else connectTo(d)
    }

    private fun focusPairing() {
        scroll.post { scroll.smoothScrollTo(0, pairCard.top) }
        ipInput.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(ipInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun connectTo(d: PairedDevice) {
        connectButton.setState(ConnState.CONNECTING)
        setStatus("Connecting to ${d.name}…", Tone.NEUTRAL)
        thread {
            val result = runCatching { client.hello(d) }
            runOnUiThread {
                result
                    .onSuccess { msg ->
                        connectButton.setState(ConnState.CONNECTED, autoResetMs = 4000)
                        setStatus(msg, Tone.OK)
                    }
                    .onFailure { e ->
                        connectButton.setState(ConnState.ERROR)
                        setStatus(describe(e), Tone.ERROR)
                    }
            }
        }
    }

    // ---------- pairing ----------
    private fun startPairing() {
        if (pairing) return
        val ip = ipInput.text.toString().trim()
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
                        pairHint.text = "Does this match the laptop? If yes, type y there. " +
                                "If not, tap Cancel."
                        pairHint.visibility = View.VISIBLE
                    }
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
                scroll.post { scroll.smoothScrollTo(0, 0) }   // bring the status into view
            }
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
        thread {
            try {
                client.forgetOnLaptop(d)
                store.remove(d)
                runOnUiThread {
                    setStatus("Forgot ${d.name} (removed on the laptop too)", Tone.OK)
                    render()
                }
            } catch (e: AuthRejectedException) {
                // The laptop already dropped this phone (e.g. --revoke): clean up here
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
        is SocketTimeoutException ->
            "Timed out. Is the laptop on, on the same Wi-Fi, and running the server?"
        else -> "Failed: ${e.message}"
    }
}