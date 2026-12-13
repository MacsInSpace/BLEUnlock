package com.github.macsinspace.bleunlockcompanion

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import java.util.concurrent.Executors

/**
 * Phone app setup: plugs the hotspot handler into the shared service, and (optional, for the
 * user's own convenience, unrelated to the hotspot) reopens adb on port 5555 whenever the phone
 * joins Wi-Fi while the port is closed — i.e. once after each reboot — when "Keep adb open on
 * port 5555" is on. The process is kept alive by CompanionService, which also starts at boot.
 */
class App : Application() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate() {
        super.onCreate()
        HotspotHook.handler = { ctx, on -> HotspotController.set(ctx, on) }

        val cm = getSystemService(ConnectivityManager::class.java)
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(wifi, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = maybeOpenAdbPort("joined Wi-Fi")
        })
    }

    fun maybeOpenAdbPort(why: String) {
        if (!AdbConfig.keepOpen(this)) return
        worker.execute {
            if (LocalAdb.isPortOpen()) return@execute
            val adb = LocalAdb.get(this)
            if (!adb.canWriteSecureSettings) return@execute // not paired yet
            Thread.sleep(3000) // let Wi-Fi settle before Wireless debugging starts
            Log.i("BLEUnlockAdb", "$why: ${adb.ensureTcpPort()}")
        }
    }
}

/** The optional "keep adb open on port 5555" feature (separate from the hotspot). */
object AdbConfig {
    private fun prefs(c: Context) = c.getSharedPreferences("adb", Context.MODE_PRIVATE)
    fun keepOpen(c: Context) = prefs(c).getBoolean("keepOpen", false)
    fun setKeepOpen(c: Context, on: Boolean) = prefs(c).edit().putBoolean("keepOpen", on).apply()
}
