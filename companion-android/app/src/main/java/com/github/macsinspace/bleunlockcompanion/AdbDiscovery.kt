package com.github.macsinspace.bleunlockcompanion

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * Finds this phone's own Wireless debugging services via mDNS:
 * "_adb-tls-pairing._tcp" (only while the pairing-code dialog is open) and
 * "_adb-tls-connect._tcp". Services from other devices on the network are ignored.
 */
class AdbDiscovery(
    context: Context,
    private val type: String,
    private val onFound: (InetAddress, Int) -> Unit,
) {
    companion object {
        private const val TAG = "BLEUnlockAdbMdns"
        const val PAIRING = "_adb-tls-pairing._tcp"
        const val CONNECT = "_adb-tls-connect._tcp"

        private fun isLocal(addr: InetAddress?): Boolean {
            if (addr == null) return false
            if (addr.isLoopbackAddress) return true
            return NetworkInterface.getNetworkInterfaces().toList()
                .any { nif -> nif.inetAddresses.toList().any { it == addr } }
        }

        /** Blocking: the port of this phone's [type] service, or null after [timeoutMs]. */
        fun find(context: Context, type: String, timeoutMs: Long): Pair<InetAddress, Int>? {
            val lock = Object()
            var found: Pair<InetAddress, Int>? = null
            val d = AdbDiscovery(context, type) { h, p -> synchronized(lock) { found = h to p; lock.notifyAll() } }
            d.start()
            try {
                synchronized(lock) {
                    val end = System.currentTimeMillis() + timeoutMs
                    while (found == null) {
                        val left = end - System.currentTimeMillis()
                        if (left <= 0) break
                        lock.wait(left)
                    }
                }
            } finally { d.stop() }
            return found
        }
    }

    private val nsd = context.getSystemService(NsdManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var running = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t: String) { Log.i(TAG, "discovering $t") }
        override fun onDiscoveryStopped(t: String) { Log.i(TAG, "stopped $t") }
        override fun onStartDiscoveryFailed(t: String, code: Int) { Log.w(TAG, "start failed $t: $code") }
        override fun onStopDiscoveryFailed(t: String, code: Int) {}
        override fun onServiceLost(info: NsdServiceInfo) { Log.i(TAG, "lost ${info.serviceName}") }
        override fun onServiceFound(info: NsdServiceInfo) {
            Log.i(TAG, "found ${info.serviceName} (${info.serviceType})")
            resolve(info)
        }
    }

    fun start() {
        if (running) return
        running = true
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { nsd.stopServiceDiscovery(listener) }
    }

    private fun resolved(info: NsdServiceInfo) {
        val addrs = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
        val local = addrs.firstOrNull(::isLocal)
        Log.i(TAG, "resolved ${info.serviceName}: ${addrs.joinToString()} port ${info.port} local=${local != null}")
        if (running && local != null && info.port > 0) onFound(local, info.port)
    }

    @Suppress("DEPRECATION")
    private fun resolve(info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= 34) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(code: Int) { Log.w(TAG, "resolve failed: $code") }
                override fun onServiceUpdated(updated: NsdServiceInfo) {
                    resolved(updated)
                    runCatching { nsd.unregisterServiceInfoCallback(this) }
                }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            nsd.registerServiceInfoCallback(info, executor, cb)
        } else {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) { Log.w(TAG, "resolve failed: $code") }
                override fun onServiceResolved(i: NsdServiceInfo) = resolved(i)
            })
        }
    }
}
