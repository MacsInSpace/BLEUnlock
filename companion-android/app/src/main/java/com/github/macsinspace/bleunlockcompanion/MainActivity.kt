package com.github.macsinspace.bleunlockcompanion

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var toggle: Button
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 3, pad, pad)
        }
        statusView = TextView(this).apply { textSize = 18f; gravity = Gravity.START }
        root.addView(statusView)
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label; setOnClickListener { onClick() }; root.addView(this)
        }
        button("Scan pairing QR from Mac") { scanQr() }
        button("Paste pairing code") { pasteDialog() }
        toggle = button("Start") {
            if (CompanionService.instance != null) CompanionService.stop(this) else ensurePermissionsThenStart()
        }
        button("Unpair") {
            CompanionService.stop(this)
            KeyStorage.clear(this)
            render()
        }
        addHotspotSection(root, pad)
        setContentView(ScrollView(this).apply { addView(root) })
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }
    override fun onResume() { super.onResume(); handler.post(ticker) }
    override fun onPause() { handler.removeCallbacks(ticker); super.onPause() }

    /** `adb shell am start -n <pkg>/.MainActivity --es pair "bleunlock-companion:1:..."` for testing. */
    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra("pair")?.let { pair(it) }
    }

    private fun render() {
        val paired = KeyStorage.isPaired(this)
        val running = CompanionService.instance != null
        val id = KeyStorage.keyId(this)?.toHex() ?: "-"
        statusView.text = buildString {
            append(if (paired) "Paired (key id $id)\n" else "Not paired — scan the QR code shown by BLEUnlock on your Mac.\n")
            append("Service: ${if (running) CompanionService.status else "Stopped"}\n")
        }
        toggle.text = if (running) "Stop" else "Start"
        toggle.isEnabled = paired
        renderAccess()
    }

    private fun pair(text: String) {
        val k = Protocol.parsePairing(text)
        if (k == null) {
            Toast.makeText(this, "Not a BLEUnlock pairing code", Toast.LENGTH_LONG).show()
            return
        }
        val wasRunning = CompanionService.instance != null
        if (wasRunning) CompanionService.stop(this)
        KeyStorage.store(this, k)
        Toast.makeText(this, "Paired", Toast.LENGTH_SHORT).show()
        ensurePermissionsThenStart()
        render()
    }

    private fun scanQr() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { it.rawValue?.let(::pair) }
            .addOnFailureListener { Toast.makeText(this, "Scan failed: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    private fun pasteDialog() {
        val field = EditText(this).apply { hint = "bleunlock-companion:1:…" }
        AlertDialog.Builder(this)
            .setTitle("Pairing code")
            .setView(field)
            .setPositiveButton("Pair") { _, _ -> pair(field.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun ensurePermissionsThenStart() {
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            if (KeyStorage.isPaired(this)) CompanionService.start(this)
            render()
        } else {
            requestPermissions(missing.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, perms, results)
        val needed = setOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        val ok = needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (ok && KeyStorage.isPaired(this)) CompanionService.start(this)
        else if (!ok) Toast.makeText(this, "Bluetooth permissions are required", Toast.LENGTH_LONG).show()
        render()
    }

    // MARK: Hotspot for Mac (Phone Hotspot app)

    private lateinit var hsEnabled: Switch
    private lateinit var accessLine: TextView
    private lateinit var doGroup: LinearLayout
    private lateinit var hsOutput: TextView

    private fun addHotspotSection(root: LinearLayout, pad: Int) {
        fun label(text: String, size: Float = 14f) = TextView(this).apply {
            this.text = text; textSize = size; setPadding(0, pad / 2, 0, 0); root.addView(this)
        }
        label("Hotspot for Mac", 20f).setPadding(0, pad * 2, 0, 0)
        label("Lets your Mac ask this phone for its hotspot when it has no internet.")
        hsEnabled = Switch(this).apply {
            text = "Allow"; isChecked = HotspotConfig.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, _ -> saveHotspot() }
            root.addView(this)
        }
        accessLine = label("")
        // Device Owner route: this app sets the hotspot's name and password.
        doGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; root.addView(this) }
        doGroup.addView(Button(this).apply { text = "Release Device Owner"; setOnClickListener { confirmRelease() } })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; root.addView(this) }
        row.addView(Button(this).apply { text = "Test On"; setOnClickListener { testHotspot(true) } })
        row.addView(Button(this).apply { text = "Test Off"; setOnClickListener { testHotspot(false) } })
        hsOutput = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE; textSize = 12f; setTextIsSelectable(true)
            root.addView(this)
        }
    }

    private fun saveHotspot() = HotspotConfig.setEnabled(this, hsEnabled.isChecked)

    /** Turns the hotspot on/off directly (not via Bluetooth) and shows the result. */
    private fun testHotspot(on: Boolean) {
        hsOutput.text = "Running…"
        Thread {
            val r = HotspotController.apply(this, on)
            runOnUiThread { hsOutput.text = r.output }
        }.start()
    }

    private var lastAccessCheck = 0L

    /** Access line, refreshed every 5 s. */
    private fun renderAccess() {
        if (!::accessLine.isInitialized) return
        val now = System.currentTimeMillis()
        if (now - lastAccessCheck < 5000) return
        lastAccessCheck = now
        Thread {
            val owner = DeviceOwnerTether.supported(this)
            val text = when {
                owner -> "Access: Device Owner · hotspot \"${HotspotConfig.ssid(this)}\""
                HotspotController.hasRoot() -> "Access: root"
                else -> "Access: popup. The phone asks you to turn the hotspot on.\n" +
                    "Once, on your Mac: Phone Hotspot → Scan Phone's Hotspot Code…"
            }
            runOnUiThread {
                accessLine.text = text
                doGroup.visibility = if (owner) android.view.View.VISIBLE else android.view.View.GONE
            }
        }.start()
    }

    private fun confirmRelease() {
        AlertDialog.Builder(this)
            .setTitle("Release Device Owner?")
            .setMessage("The app stops managing this phone. The hotspot then needs a tap on the phone (or root).")
            .setPositiveButton("Release") { _, _ ->
                runCatching { DeviceOwnerTether.release(this) }
                    .onSuccess { toast("Released") }.onFailure { toast("Failed: ${it.message}") }
                lastAccessCheck = 0
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
