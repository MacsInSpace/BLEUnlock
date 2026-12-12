package com.github.macsinspace.bleunlockcompanion

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs outside the app, as the shell user (uid 2000, which holds TETHER_PRIVILEGED):
 *
 *   CLASSPATH=<this apk> app_process /system/bin com.github.macsinspace.bleunlockcompanion.TetherMain on|off
 *
 * Starts or stops Wi-Fi tethering through the tethering service, like the Settings
 * hotspot switch: the phone's saved hotspot name/password, mobile data shared.
 * Hidden APIs are reached by reflection (no hidden-API checks outside app processes).
 */
object TetherMain {
    private const val TETHERING_WIFI = 0
    private const val CALLER = "com.android.shell"
    private const val LISTENER = "android.net.IIntResultListener"

    @JvmStatic
    fun main(args: Array<String>) {
        val on = when (args.firstOrNull()) { "on" -> true; "off" -> false; else -> { println("usage: on|off"); exitProcess(2) } }
        val code = try { run(on) } catch (e: Throwable) {
            println("error: ${e.cause ?: e}")
            exitProcess(3)
        }
        println(if (code == 0) "ok" else "tethering error $code")
        exitProcess(if (code == 0) 0 else 1)
    }

    private fun run(on: Boolean): Int {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "tethering") as IBinder?
            ?: error("tethering service not found")
        val connector = Class.forName("android.net.ITetheringConnector\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!

        val done = CountDownLatch(1)
        var result = -1
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(LISTENER)
                result = data.readInt()
                done.countDown()
                return true
            }
        }
        val listenerType = Class.forName(LISTENER)
        val listener = java.lang.reflect.Proxy.newProxyInstance(listenerType.classLoader, arrayOf(listenerType)) { _, m, a ->
            when (m.name) {
                "asBinder" -> callback
                "onResult" -> { result = a!![0] as Int; done.countDown(); null }
                else -> null
            }
        }

        if (on) {
            val builder = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
                .getConstructor(Int::class.javaPrimitiveType).newInstance(TETHERING_WIFI)
            builder.javaClass.getMethod("setExemptFromEntitlementCheck", Boolean::class.javaPrimitiveType).invoke(builder, true)
            builder.javaClass.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType).invoke(builder, false)
            val request = builder.javaClass.getMethod("build").invoke(builder)!!
            val parcel = request.javaClass.getMethod("getParcel").invoke(request)!!
            connector.javaClass.getMethod("startTethering", parcel.javaClass, String::class.java, String::class.java, listenerType)
                .invoke(connector, parcel, CALLER, null, listener)
        } else {
            connector.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType, String::class.java, String::class.java, listenerType)
                .invoke(connector, TETHERING_WIFI, CALLER, null, listener)
        }
        if (!done.await(15, TimeUnit.SECONDS)) error("no answer from the tethering service")
        return result
    }
}
