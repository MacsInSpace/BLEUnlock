package com.github.macsinspace.bleunlockcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.net.InetAddress

/**
 * One-time pairing with Wireless debugging, done from a notification (like Shizuku):
 * Settings' "Pair device with pairing code" dialog closes if you switch apps, so the code
 * is typed into this notification's reply field instead. The pairing port is found via mDNS.
 */
object AdbPairing {
    private const val TAG = "BLEUnlockAdbPair"
    private const val CHANNEL = "adb-pairing"
    private const val NOTIFICATION_ID = 42
    const val ACTION_CODE = "com.github.macsinspace.bleunlockcompanion.ADB_PAIR_CODE"
    const val KEY_CODE = "code"

    @Volatile var lastResult: String = ""
        private set
    @Volatile private var pairing: Pair<InetAddress, Int>? = null
    private var mdns: AdbDiscovery? = null

    /** Starts looking for the pairing service and shows the "enter code" notification. */
    fun start(context: Context) {
        val app = context.applicationContext
        pairing = null
        lastResult = ""
        mdns?.stop()
        mdns = AdbDiscovery(app, AdbDiscovery.PAIRING) { host, port ->
            pairing = host to port
            Log.i(TAG, "pairing service at ${host.hostAddress}:$port")
            notify(app, "Found. Enter the 6-digit code shown in Settings.", reply = true)
        }.also { it.start() }
        notify(app, "Wireless debugging → Pair device with pairing code, then enter the code here.", reply = true)
    }

    fun stop(context: Context) {
        mdns?.stop(); mdns = null
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    internal fun onCode(context: Context, code: String) {
        val app = context.applicationContext
        notify(app, "Pairing…", reply = false)
        Thread {
            val target = pairing ?: AdbDiscovery.find(app, AdbDiscovery.PAIRING, 8000)
            if (target == null) {
                Log.w(TAG, "pairing service not found")
                notify(app, "Pairing service not found. Keep the pairing-code dialog open (Wi-Fi on) and try again.", reply = true)
                return@Thread
            }
            lastResult = try {
                LocalAdb.get(app).pairAndSetUp("127.0.0.1", target.second, code)
            } catch (e: Exception) {
                Log.w(TAG, "pairing failed", e)
                "Pairing failed: ${e.message ?: e.javaClass.simpleName}"
            }
            Log.i(TAG, lastResult)
            mdns?.stop(); mdns = null
            notify(app, lastResult.lines().filter { it.isNotBlank() }.joinToString(" "), reply = false, done = true)
        }.start()
    }

    private fun notify(context: Context, text: String, reply: Boolean, done: Boolean = false) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "adb pairing", NotificationManager.IMPORTANCE_HIGH))
        val b = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("BLEUnlock: pair with Wireless debugging")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setAutoCancel(done)
            .setOngoing(!done)
        if (reply) {
            val intent = Intent(ACTION_CODE).setPackage(context.packageName)
            val pi = PendingIntent.getBroadcast(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            val input = RemoteInput.Builder(KEY_CODE).setLabel("Pairing code").build()
            b.addAction(Notification.Action.Builder(null, "Enter code", pi).addRemoteInput(input).build())
        }
        nm.notify(NOTIFICATION_ID, b.build())
    }
}

class AdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AdbPairing.KEY_CODE)?.toString()?.trim()
        if (!code.isNullOrEmpty()) AdbPairing.onCode(context, code)
    }
}
