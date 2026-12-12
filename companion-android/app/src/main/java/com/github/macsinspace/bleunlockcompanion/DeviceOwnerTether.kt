package com.github.macsinspace.bleunlockcompanion

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.net.TetheringManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiSsid
import android.os.Build
import android.util.Log
import android.util.SparseIntArray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Needed for Device Owner. Set once from a computer:
 *  adb shell dpm set-device-owner com.github.macsinspace.bleunlockcompanion/.AdminReceiver */
class AdminReceiver : DeviceAdminReceiver()

/**
 * Android 16+ lets the Device Owner start Wi-Fi tethering through the public
 * TetheringManager API, provided the request carries its own SoftApConfiguration
 * (TetheringService.isRequestAllowedForDOOrCarrierApp). No adb or root needed, and it
 * works after a reboot. The hotspot uses a fixed name, password and 5 GHz channel (the BSSID
 * stays stable via Android's persistent MAC randomization), so the Mac can join with its
 * saved network details without scanning.
 */
object DeviceOwnerTether {
    private const val TAG = "BLEUnlockHotspot"
    private const val CHANNEL_5GHZ = 36 // non-DFS, allowed almost everywhere
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile var wifiTethered: Boolean? = null; private set
    /** Called (on a background thread) whenever Wi-Fi tethering goes up or down. */
    @Volatile var onTetherChange: ((Boolean) -> Unit)? = null
    @Volatile private var watching = false

    /** Tracks whether Wi-Fi tethering is up, so "on" when already on (and "off" when off) succeed. */
    /** Starts tracking tethering state; works without Device Owner too. */
    fun watch(c: Context) {
        if (watching) return
        watching = true
        runCatching {
            c.getSystemService(TetheringManager::class.java).registerTetheringEventCallback(executor,
                object : TetheringManager.TetheringEventCallback {
                    override fun onTetheredInterfacesChanged(interfaces: Set<android.net.TetheringInterface>) {
                        wifiTethered = interfaces.any { it.type == TetheringManager.TETHERING_WIFI }
                        Log.i(TAG, "wifi tethered: $wifiTethered")
                        onTetherChange?.invoke(wifiTethered == true)
                    }
                })
        }.onFailure { Log.w(TAG, "can't watch tethering state: $it"); watching = false }
    }

    fun isDeviceOwner(c: Context): Boolean =
        c.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(c.packageName)

    fun supported(c: Context) = Build.VERSION.SDK_INT >= 36 && isDeviceOwner(c)

    /** Gives up Device Owner (the only way back short of a factory reset). */
    @Suppress("DEPRECATION")
    fun release(c: Context) = c.getSystemService(DevicePolicyManager::class.java).clearDeviceOwnerApp(c.packageName)

    private fun request(c: Context): TetheringManager.TetheringRequest {
        val ssid = HotspotConfig.ssid(c)
        val pass = HotspotConfig.password(c)
        require(ssid.isNotBlank()) { "set the hotspot name first" }
        require(pass.length >= 8) { "the hotspot password must be at least 8 characters" }
        val b = SoftApConfiguration.Builder()
            .setWifiSsid(WifiSsid.fromBytes(ssid.toByteArray()))
            .setPassphrase(pass, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
        // Fixed channel so the Mac's cached network matches every time. No fixed BSSID:
        // setBssid needs MAC randomization off (not settable by apps), and the default
        // "persistent" randomization already keeps the BSSID stable for the same SSID.
        runCatching { b.setChannels(SparseIntArray().apply { put(SoftApConfiguration.BAND_5GHZ, CHANNEL_5GHZ) }) }
            .onFailure { Log.w(TAG, "fixed channel refused: $it") }
        val config = runCatching { b.build() }.getOrElse {
            Log.w(TAG, "config refused ($it), trying without a fixed channel")
            SoftApConfiguration.Builder()
                .setWifiSsid(WifiSsid.fromBytes(ssid.toByteArray()))
                .setPassphrase(pass, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK).build()
        }
        return TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI)
            .setSoftApConfiguration(config).build()
    }

    /** Blocking. Returns exit-style code (0 ok) and a message. */
    fun set(c: Context, on: Boolean): Pair<Int, String> {
        watch(c)
        if (wifiTethered == null) Thread.sleep(300) // first callback arrives right after registering
        if (wifiTethered == on) return 0 to (if (on) "already on" else "already off")
        val tm = c.getSystemService(TetheringManager::class.java)
        val req = request(c)
        val done = CountDownLatch(1)
        var result = -1 to "no answer from the tethering service"
        if (on) {
            tm.startTethering(req, executor, object : TetheringManager.StartTetheringCallback {
                override fun onTetheringStarted() { result = 0 to "ok"; done.countDown() }
                override fun onTetheringFailed(error: Int) { result = 1 to "tethering error $error"; done.countDown() }
            })
        } else {
            tm.stopTethering(req, executor, object : TetheringManager.StopTetheringCallback {
                override fun onStopTetheringSucceeded() { result = 0 to "ok"; done.countDown() }
                override fun onStopTetheringFailed(error: Int) {
                    // 17 = TETHER_ERROR_UNKNOWN_REQUEST: no hotspot of ours running, i.e. already off.
                    result = if (error == 17) 0 to "already off" else 1 to "stop error $error"
                    done.countDown()
                }
            })
        }
        done.await(15, TimeUnit.SECONDS)
        return result
    }
}
