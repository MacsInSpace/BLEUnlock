package com.github.macsinspace.bleunlockcompanion

import android.content.Context
import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * Turns the phone's Wi-Fi hotspot on/off for the Phone Hotspot Mac app.
 *
 * Routes, in order:
 *  1. Device Owner (Android 16+): public TetheringManager API with our own name/password,
 *     fixed channel and BSSID ([DeviceOwnerTether]). Reliable, survives reboots.
 *  2. Root: [TetherMain] as the shell user via `su 2000`.
 *  3. Popup: ask the user to switch the hotspot on ([HotspotAsk]).
 * Routes 2 and 3 use Android's own hotspot; the Mac reads its name and password once from
 * Android's hotspot share QR code (Phone Hotspot → Scan Phone's Hotspot Code…).
 * (A local-adb route was removed: it needs Wireless debugging, which needs Wi-Fi.)
 */
object HotspotConfig {
    private fun prefs(c: Context) = c.getSharedPreferences("hotspot", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean("enabled", on).apply()

    // Device Owner route only: the hotspot this app creates. Made up once and kept (stable,
    // so the Mac's saved network keeps matching); the Mac learns them over Bluetooth, so
    // nobody has to type them anywhere.
    // Keys "do_ssid"/"do_password": values typed in earlier test versions ("ssid"/"password")
    // are ignored and removed; the app's own generated ones are always used.
    fun ssid(c: Context): String = prefs(c).getString("do_ssid", null)
        ?: "${android.os.Build.MODEL} for Mac".take(32).also { save(c, "do_ssid", it) }
    fun password(c: Context): String = prefs(c).getString("do_password", null)
        ?: randomPassword().also { save(c, "do_password", it) }

    private fun save(c: Context, key: String, value: String) =
        prefs(c).edit().putString(key, value).remove("ssid").remove("password").apply()

    private fun randomPassword(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
        val r = java.security.SecureRandom()
        return (1..24).map { chars[r.nextInt(chars.length)] }.joinToString("")
    }
}

object HotspotController {
    private const val TAG = "BLEUnlockHotspot"
    private const val MIN_INTERVAL_MS = 3000L
    @Volatile private var lastRun = 0L

    /** Handles a request from the Mac (via [HotspotHook]). Blocking: call off the main thread. */
    @Synchronized
    fun set(context: Context, on: Boolean): HotspotHook.Result {
        if (!HotspotConfig.enabled(context)) {
            return HotspotHook.Result(Protocol.HOTSPOT_NO_PERMISSION, "Hotspot for Mac is turned off in the companion app")
        }
        val now = System.currentTimeMillis()
        if (now - lastRun < MIN_INTERVAL_MS) return HotspotHook.Result(Protocol.HOTSPOT_FAILED, "Too many requests")
        lastRun = now
        return apply(context, on)
    }

    /** Turns the hotspot on/off by the best route available. Blocking. */
    fun apply(context: Context, on: Boolean): HotspotHook.Result {
        if (DeviceOwnerTether.supported(context)) {
            return try {
                val (code, out) = DeviceOwnerTether.set(context, on)
                val r = result("device owner", code, out)
                // We set this hotspot up ourselves, so the Mac can be told how to join it.
                HotspotHook.Result(r.status, r.output, HotspotConfig.ssid(context) to HotspotConfig.password(context))
            } catch (e: Exception) {
                Log.w(TAG, "device owner tethering failed", e)
                HotspotHook.Result(Protocol.HOTSPOT_FAILED, "via device owner: ${e.message ?: e}")
            }
        }
        if (hasRoot()) {
            val (exit, out) = viaRoot(command(context, on))
            val r = result("root", exit, out)
            if (r.status == Protocol.HOTSPOT_OK) return HotspotHook.Result(r.status, r.output)
            Log.i(TAG, "root route failed; asking the user instead")
        }
        return askUser(context, on)
    }

    /** Popup route: ask the user to switch Android's hotspot on (nothing to do for off: Android
     *  turns an unused hotspot off by itself after a few minutes). */
    private fun askUser(context: Context, on: Boolean): HotspotHook.Result {
        DeviceOwnerTether.watch(context)
        if (!on) { HotspotAsk.cancel(context); return HotspotHook.Result(Protocol.HOTSPOT_OK, "popup route: Android turns the hotspot off when unused") }
        if (DeviceOwnerTether.wifiTethered == true) return HotspotHook.Result(Protocol.HOTSPOT_OK, "already on")
        HotspotAsk.show(context)
        Log.i(TAG, "asked the user to turn the hotspot on")
        return HotspotHook.Result(Protocol.HOTSPOT_ASK_USER, "asked the user (notification)")
    }

    /** The shell command that runs [TetherMain] from this app's APK. */
    fun command(context: Context, on: Boolean): String =
        "CLASSPATH=${quote(context.applicationInfo.sourceDir)} app_process /system/bin " +
        "${TetherMain::class.java.name} ${if (on) "on" else "off"}"

    /** True if an `su` binary exists. Cheap: no process is started. */
    fun hasRoot(): Boolean =
        (System.getenv("PATH") ?: "/system/bin:/system/xbin").split(':').plus("/sbin")
            .any { java.io.File(it, "su").exists() }

    private fun result(via: String, exit: Int, out: String): HotspotHook.Result {
        Log.i(TAG, "via $via exit=$exit: ${out.lines().firstOrNull { it.isNotBlank() } ?: ""}")
        return HotspotHook.Result(if (exit == 0) Protocol.HOTSPOT_OK else Protocol.HOTSPOT_FAILED,
                                  "via $via, exit $exit\n$out".trim())
    }

    private const val ROOT_DENIED = -1000

    /** As root, dropped to the shell user (the tethering service checks the caller package). Root denied or no answer to the su prompt within 10 s gives [ROOT_DENIED]. */
    private fun viaRoot(command: String): Pair<Int, String> = try {
        val p = ProcessBuilder("su", "2000", "-c", command).redirectErrorStream(true).start()
        if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroy(); ROOT_DENIED to "no answer" }
        else {
            val out = p.inputStream.bufferedReader().readText()
            if (p.exitValue() != 0 && out.contains("denied", ignoreCase = true)) ROOT_DENIED to "denied"
            else p.exitValue() to out
        }
    } catch (e: Exception) { ROOT_DENIED to (e.message ?: "su failed") }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
}
