package com.example.clipsync

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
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
        private const val TAG = "ClipSyncDiscovery"
    }

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }

    private val found = java.util.LinkedHashMap<String, FoundLaptop>()
    private val callbacks = java.util.HashMap<String, NsdManager.ServiceInfoCallback>()
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "onStartDiscoveryFailed($serviceType): errorCode=$errorCode")
                main.post {
                    if (listener === this) listener = null
                }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "onStopDiscoveryFailed($serviceType): errorCode=$errorCode")
            }
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "Discovery started for $serviceType")
            }
            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "Discovery stopped for $serviceType")
            }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "Service found: ${serviceInfo.serviceName}")
                main.post { track(serviceInfo) }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "Service lost: ${serviceInfo.serviceName}")
                main.post { drop(serviceInfo.serviceName) }
            }
        }
        listener = l
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            Log.w(TAG, "discoverServices failed", e)
            listener = null
        }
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
        if (listener == null) return
        val key = info.serviceName
        if (callbacks.containsKey(key)) return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "ServiceInfoCallback registration failed for $key: errorCode=$errorCode")
                callbacks.remove(key)
            }
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) = update(serviceInfo)
            override fun onServiceLost() = drop(key)
            override fun onServiceInfoCallbackUnregistered() {}
        }
        callbacks[key] = cb
        try {
            nsd.registerServiceInfoCallback(info, mainExecutor, cb)
        } catch (e: Exception) {
            Log.w(TAG, "registerServiceInfoCallback failed for $key", e)
            callbacks.remove(key)
        }
    }

    private fun update(info: NsdServiceInfo) {
        if (listener == null) return
        val v4 = pickBestIpv4(info.hostAddresses) ?: run {
            Log.d(TAG, "No reachable IPv4 for ${info.serviceName} in ${info.hostAddresses}")
            return
        }
        val ip = v4.hostAddress ?: return
        val txt = info.attributes
        fun attr(k: String) = txt[k]?.toString(StandardCharsets.UTF_8) ?: ""
        Log.d(TAG, "Updated ${info.serviceName}: $ip:${info.port} (all=${info.hostAddresses})")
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
        if (listener == null) return
        callbacks.remove(key)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        if (found.remove(key) != null) onChange(found.values.toList())
    }

    /**
     * Avahi announces every interface (including lo 127.0.0.1 and Docker bridges 172.17/18.x).
     * Pick the IPv4 most likely to be reachable from this phone.
     */
    private fun pickBestIpv4(addresses: List<InetAddress>): Inet4Address? {
        val candidates = addresses
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        if (candidates.isEmpty()) return null

        val localLinks = activeIpv4Links()
        return candidates.minByOrNull { addr ->
            when {
                localLinks.any { sameSubnet(addr, it) } -> 0
                isPreferredPrivate(addr) -> 1
                addr.isSiteLocalAddress -> 2 // e.g. Docker 172.16-31.x.x
                else -> 3
            }
        }
    }

    private fun activeIpv4Links(): List<LinkAddress> {
        val net = connectivity.activeNetwork ?: return emptyList()
        val lp = connectivity.getLinkProperties(net) ?: return emptyList()
        return lp.linkAddresses.filter { it.address is Inet4Address }
    }

    private fun sameSubnet(candidate: Inet4Address, local: LinkAddress): Boolean {
        val localAddr = local.address as? Inet4Address ?: return false
        val prefix = local.prefixLength.coerceIn(0, 32)
        if (prefix == 0) return false
        val mask = (-1 shl (32 - prefix))
        return (ipv4ToInt(candidate) and mask) == (ipv4ToInt(localAddr) and mask)
    }

    private fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
                ((b[1].toInt() and 0xFF) shl 16) or
                ((b[2].toInt() and 0xFF) shl 8) or
                (b[3].toInt() and 0xFF)
    }

    private fun isPreferredPrivate(addr: Inet4Address): Boolean {
        val b = addr.address
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 10 || (b0 == 192 && b1 == 168)
    }
}