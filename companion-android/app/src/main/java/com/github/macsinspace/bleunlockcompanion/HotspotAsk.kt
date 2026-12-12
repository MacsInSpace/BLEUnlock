package com.github.macsinspace.bleunlockcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * The popup route: a heads-up notification asking the user to switch the hotspot on. Tapping it
 * opens Android's hotspot screen. It goes away by itself once the hotspot is up.
 */
object HotspotAsk {
    private const val CHANNEL = "hotspot-ask"
    private const val ID = 4242

    fun show(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Mac needs the hotspot", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(c, 0, settingsIntent(c),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        nm.notify(ID, Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Your Mac needs internet")
            .setContentText("Tap to turn on the hotspot")
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(null, "Turn on hotspot", pi).build())
            .setAutoCancel(true)
            .setTimeoutAfter(2 * 60_000L)
            .build())
        DeviceOwnerTether.onTetherChange = { up -> if (up) cancel(c) }
    }

    fun cancel(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(ID)

    /** Android's Wi-Fi hotspot screen (falls back to the tethering screen). */
    fun settingsIntent(c: Context): Intent {
        val wifi = Intent("com.android.settings.WIFI_TETHER_SETTINGS")
        val i = if (wifi.resolveActivity(c.packageManager) != null) wifi else Intent("android.settings.TETHER_SETTINGS")
        return i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
