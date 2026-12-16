package com.example.clipsync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class PairedDevice(
    val name: String,
    val ip: String,
    val fp: String,       // laptop certificate fingerprint, saved automatically at pairing
    val secret: String,   // issued by the laptop at pairing
    val pairedAt: Long
)

class DeviceStore(context: Context) {
    private val prefs = context.getSharedPreferences("clipsync", Context.MODE_PRIVATE)

    // This phone's identity: generated once on first launch, then stable
    val deviceId: String = prefs.getString("device_id", null)
        ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }

    // Which laptop the big button connects to
    var selectedFp: String?
        get() = prefs.getString("selected_fp", null)
        set(value) {
            prefs.edit().putString("selected_fp", value).apply()
        }

    /** The selected laptop, or the first one if the selection is missing. */
    fun selected(): PairedDevice? {
        val all = list()
        return all.firstOrNull { it.fp == selectedFp } ?: all.firstOrNull()
    }

    fun list(): List<PairedDevice> {
        val arr = JSONArray(prefs.getString("devices", "[]"))
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            PairedDevice(
                o.getString("name"), o.getString("ip"), o.getString("fp"),
                o.getString("secret"), o.getLong("pairedAt")
            )
        }
    }

    fun add(d: PairedDevice) {
        save(list().filter { it.fp != d.fp } + d)
        selectedFp = d.fp               // a newly paired laptop becomes the selected one
    }

    fun remove(d: PairedDevice) {
        save(list().filter { it.fp != d.fp })
        if (selectedFp == d.fp) selectedFp = null
    }

    private fun save(devices: List<PairedDevice>) {
        val arr = JSONArray()
        devices.forEach { d ->
            arr.put(
                JSONObject()
                    .put("name", d.name).put("ip", d.ip).put("fp", d.fp)
                    .put("secret", d.secret).put("pairedAt", d.pairedAt)
            )
        }
        prefs.edit().putString("devices", arr.toString()).apply()
    }

    // Called by discovery when a paired laptop shows up at a new address
    fun updateIp(fp: String, ip: String) {
        val all = list()
        if (all.none { it.fp == fp && it.ip != ip }) return
        save(all.map { if (it.fp == fp) it.copy(ip = ip) else it })
    }
}