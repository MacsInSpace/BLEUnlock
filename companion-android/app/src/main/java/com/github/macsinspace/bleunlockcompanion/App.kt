package com.github.macsinspace.bleunlockcompanion

import android.app.Application

/** Phone app setup: plugs the hotspot handler into the shared service. The process is kept
 *  alive by CompanionService, which also starts at boot. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        HotspotHook.handler = { ctx, on -> HotspotController.set(ctx, on) }
    }
}
