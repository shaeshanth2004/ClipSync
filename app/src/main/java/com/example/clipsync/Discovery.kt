package com.example.clipsync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.util.concurrent.Executor

data class FoundLaptop(
    val serviceName: String,
    val name: String,
    val fpPrefix: String,   // first 16 hex chars of the laptop's fingerprint (from the TXT record)
    val ip: String,
    val port: Int
)

/** Finds laptops announcing "_clipsync._tcp". All state changes happen on the main thread. */
@RequiresApi(34)
class Discovery(context: Context, private val onChange: (List<FoundLaptop>) -> Unit) {

    companion object {
        const val SERVICE_TYPE = "_clipsync._tcp"
    }

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }

    private val found = java.util.LinkedHashMap<String, FoundLaptop>()
    private val callbacks = java.util.HashMap<String, NsdManager.ServiceInfoCallback>()
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                main.post { track(serviceInfo) }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                main.post { drop(serviceInfo.serviceName) }
            }
        }
        listener = l
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        callbacks.values.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        callbacks.clear()
        found.clear()
        onChange(emptyList())
    }

    // A service was found: watch it so we get its addresses and TXT records, and any later changes
    private fun track(info: NsdServiceInfo) {
        val key = info.serviceName
        if (callbacks.containsKey(key)) return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                callbacks.remove(key)
            }
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) = update(serviceInfo)
            override fun onServiceLost() = drop(key)
            override fun onServiceInfoCallbackUnregistered() {}
        }
        callbacks[key] = cb
        nsd.registerServiceInfoCallback(info, mainExecutor, cb)
    }

    private fun update(info: NsdServiceInfo) {
        val v4 = info.hostAddresses.firstOrNull { it is Inet4Address } ?: return
        val ip = v4.hostAddress ?: return
        val txt = info.attributes
        fun attr(k: String) = txt[k]?.toString(java.nio.charset.StandardCharsets.UTF_8) ?: ""
        found[info.serviceName] = FoundLaptop(
            serviceName = info.serviceName,
            name = attr("name").ifEmpty { info.serviceName },
            fpPrefix = attr("fp").uppercase(),
            ip = ip,
            port = info.port
        )
        onChange(found.values.toList())
    }

    private fun drop(key: String) {
        callbacks.remove(key)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        if (found.remove(key) != null) onChange(found.values.toList())
    }
}