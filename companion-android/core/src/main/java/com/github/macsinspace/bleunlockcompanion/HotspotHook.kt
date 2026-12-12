package com.github.macsinspace.bleunlockcompanion

import android.content.Context

/**
 * Set by the phone app (see App.kt) to run hotspot on/off requests from the Mac. Unset on
 * the watch, which then answers HOTSPOT_NO_PERMISSION. Keeps the adb/TLS dependencies out
 * of the shared module.
 */
object HotspotHook {
    /** [wifi] = (ssid, password) of the hotspot that is now up, when the phone set it up itself. */
    class Result(val status: Byte, val output: String, val wifi: Pair<String, String>? = null)

    @Volatile var handler: ((Context, Boolean) -> Result)? = null
}
