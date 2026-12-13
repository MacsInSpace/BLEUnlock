package com.github.macsinspace.bleunlockcompanion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * This app's own adb client, talking to the phone's adbd (like a computer would).
 *
 *  - One-time: pair with Wireless debugging ([pair]), which trusts this app's key, then
 *    grant ourselves WRITE_SECURE_SETTINGS so Wireless debugging can be switched on later.
 *  - After each reboot, as soon as the phone is on any Wi-Fi ([ensureTcpPort]): switch
 *    Wireless debugging on, find its port via mDNS, connect over TLS and send `tcpip:5555`.
 *    adbd then listens on port 5555 until the next reboot, also with no Wi-Fi at all.
 *  - Commands ([shell]) go to 127.0.0.1:5555.
 *
 * Based on how ADB Auto-Enable (github.com/mouldybread/adb-auto-enable) does it, but
 * triggered by joining Wi-Fi rather than only at boot.
 */
class LocalAdb private constructor(private val context: Context) : AbsAdbConnectionManager() {
    companion object {
        private const val TAG = "BLEUnlockAdb"
        const val TCP_PORT = 5555
        private const val WIFI_SETTING = "adb_wifi_enabled"

        @Volatile private var instance: LocalAdb? = null
        fun get(context: Context): LocalAdb =
            instance ?: synchronized(this) { instance ?: LocalAdb(context.applicationContext).also { instance = it } }

        /** True if something accepts connections on 127.0.0.1:[port]. */
        fun isPortOpen(port: Int = TCP_PORT): Boolean = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300); true }
        } catch (_: Exception) { false }
    }

    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val dir = File(context.filesDir, "adb-tls").apply { mkdirs() }
        val keyFile = File(dir, "private.key")
        val certFile = File(dir, "cert.der")
        if (keyFile.exists() && certFile.exists()) {
            privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            certificate = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        } else {
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500Name("CN=BLEUnlock Companion")
            val now = System.currentTimeMillis()
            val holder = JcaX509v3CertificateBuilder(
                name, BigInteger.valueOf(now), Date(now - 86_400_000L), Date(now + 30L * 365 * 86_400_000L), name, kp.public
            ).build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
            privateKey = kp.private
            certificate = JcaX509CertificateConverter().getCertificate(holder)
            keyFile.writeBytes(privateKey.encoded)
            certFile.writeBytes(certificate.encoded)
        }
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "BLEUnlock Companion"

    val canWriteSecureSettings: Boolean
        get() = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    val wirelessDebuggingOn: Boolean
        get() = Settings.Global.getInt(context.contentResolver, WIFI_SETTING, 0) == 1

    /**
     * Pairs with Wireless debugging ("Pair device with pairing code"), then uses the new
     * trust to grant ourselves WRITE_SECURE_SETTINGS and open port 5555. Blocking.
     */
    @Synchronized
    fun pairAndSetUp(host: String, port: Int, code: String): String {
        pair(host, port, code.trim())
        Log.i(TAG, "paired")
        val log = StringBuilder("Paired.\n")
        try {
            connectTls()
            val grant = shellOnCurrent("pm grant ${context.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
            log.append(if (grant.first == 0) "Permission to switch Wireless debugging on: granted.\n"
                       else "Could not grant WRITE_SECURE_SETTINGS (exit ${grant.first}): ${grant.second}\n")
            log.append(switchToTcp())
        } finally {
            runCatching { disconnect() }
        }
        return log.toString()
    }

    /**
     * Makes sure adbd listens on port 5555. Needs the phone on Wi-Fi (Wireless debugging only
     * runs there) unless the port is already open. Blocking; returns a status line.
     */
    @Synchronized
    fun ensureTcpPort(): String {
        if (isPortOpen()) return "Port $TCP_PORT is open."
        if (!wirelessDebuggingOn) {
            if (!canWriteSecureSettings) return "Port $TCP_PORT closed, and the app can't switch Wireless debugging on (pair first)."
            Settings.Global.putInt(context.contentResolver, WIFI_SETTING, 1)
            Log.i(TAG, "Wireless debugging switched on")
        }
        return try {
            connectTls()
            switchToTcp()
        } catch (e: Exception) {
            Log.w(TAG, "ensureTcpPort failed", e)
            "Could not open port $TCP_PORT: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { disconnect() }
        }
    }

    /** Connects to this phone's Wireless debugging (TLS) port, found via mDNS. */
    private fun connectTls() {
        val (host, port) = AdbDiscovery.find(context, AdbDiscovery.CONNECT, 20_000)
            ?: throw IllegalStateException("Wireless debugging not found (is the phone on Wi-Fi?)")
        Log.i(TAG, "Wireless debugging at ${host.hostAddress}:$port, connecting via loopback")
        connect("127.0.0.1", port)
    }

    /** On an open TLS connection: `adb tcpip 5555`, then wait for the port to come up. */
    private fun switchToTcp(): String {
        openStream("tcpip:$TCP_PORT").use { s ->
            val reply = s.openInputStream().readBytes().toString(Charsets.UTF_8).trim()
            Log.i(TAG, "tcpip: $reply")
        }
        runCatching { disconnect() } // adbd restarts
        repeat(20) {
            if (isPortOpen()) return "Port $TCP_PORT is open (stays open until the next reboot)."
            Thread.sleep(500)
        }
        return "Sent tcpip:$TCP_PORT but the port did not open."
    }

    /** Runs [command] as the shell user via 127.0.0.1:5555. Returns exit code and output. Blocking. */
    @Synchronized
    fun shell(command: String): Pair<Int, String> {
        if (!isPortOpen()) throw IllegalStateException(
            "adb port $TCP_PORT is closed. It opens automatically the next time this phone is on Wi-Fi " +
            "(after pairing), or tap \"Open port 5555 now\" while on Wi-Fi."
        )
        connect("127.0.0.1", TCP_PORT)
        try {
            return shellOnCurrent(command)
        } finally {
            runCatching { disconnect() }
        }
    }

    private fun shellOnCurrent(command: String): Pair<Int, String> {
        val marker = "__BLEUNLOCK_EXIT="
        val out = openStream("shell:$command 2>&1; echo $marker$?").use {
            it.openInputStream().readBytes().toString(Charsets.UTF_8)
        }
        val idx = out.lastIndexOf(marker)
        if (idx < 0) return -1 to out
        val exit = out.substring(idx + marker.length).trim().toIntOrNull() ?: -1
        return exit to out.substring(0, idx).trim()
    }
}
