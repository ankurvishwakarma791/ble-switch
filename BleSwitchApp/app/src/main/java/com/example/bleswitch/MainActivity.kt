package com.example.bleswitch

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.*
import android.view.Gravity
import android.view.View
import android.widget.*
import java.util.UUID

private val SERVICE = UUID.fromString("7b1e0001-5c3a-4f1d-9a2b-3c4d5e6f7a80")
private val SWITCH = UUID.fromString("7b1e0002-5c3a-4f1d-9a2b-3c4d5e6f7a80")
private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

private val BACKGROUND = Color.parseColor("#0F1220")
private val CARD = Color.parseColor("#1A1F33")
private val TILE = Color.parseColor("#262D47")
private val ACCENT = Color.parseColor("#3D7BFF")
private val GREEN = Color.parseColor("#2ECC71")
private val MUTED = Color.parseColor("#9AA3BF")

private val BACKGROUND = Color.parseColor("#0F172A")
private val CARD = Color.parseColor("#1E293B")
private val MUTED = Color.parseColor("#94A3B8")
private val ACCENT = Color.parseColor("#2563EB")

@SuppressLint("MissingPermission") // permissions are checked in start()
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var characteristic: BluetoothGattCharacteristic? = null
    private val queue = ArrayDeque<ByteArray>()
    private var writing = false
    private var mask = 0 // relay states reported by the board

    private lateinit var status: TextView
    private lateinit var connectButton: Button
    private val cards = mutableListOf<Card>()      // index 0 = relay 1
    private val groupButtons = mutableListOf<Button>()
    private var mask = 0

    private class Card(
        val view: LinearLayout, val icon: ImageView, val label: TextView,
        val state: TextView, val onColor: Int, val spin: ObjectAnimator?
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int = 20) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    private fun pill(value: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = rounded(color, 24)
        stateListAnimator = null
        setOnClickListener { action() }
    }

    private fun card(name: String, iconRes: Int, onColor: Int, channel: Int, spins: Boolean): Card {
        val icon = ImageView(this).apply { setImageResource(iconRes) }
        val title = label(name, 16f, Color.WHITE).apply { typeface = Typeface.DEFAULT_BOLD }
        val state = label("Off", 13f, MUTED)
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(18), dp(8), dp(16))
            addView(icon, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            addView(state, LinearLayout.LayoutParams(-1, -2))
            setOnClickListener { send(channel, mask and (1 shl (channel - 1)) == 0) }
        }
        val spin = if (!spins) null else
            ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
                duration = 900
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
            }
        return Card(view, icon, title, state, onColor, spin)
    }

    private fun addRow(parent: LinearLayout, row: List<Card>) {
        val line = LinearLayout(this)
        for (c in row) {
            line.addView(c.view, LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(6), dp(6), dp(6), dp(6))
            })
        }
        parent.addView(line)
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(label(title, 14f, MUTED).apply {
            gravity = Gravity.START
            setPadding(dp(6), dp(22), 0, dp(6))
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BACKGROUND
        window.navigationBarColor = BACKGROUND
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(20), dp(14), dp(24))
        }
        root.addView(label("Smart Home", 28f, Color.WHITE).apply {
            gravity = Gravity.START
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), 0, 0, 0)
        })
        status = label("", 14f, MUTED).apply {
            gravity = Gravity.START
            setPadding(dp(6), dp(4), 0, dp(12))
        }
        root.addView(status)
        connectButton = pill("Connect", ACCENT) {
            if (gatt == null) start() else disconnect("Disconnected")
        }
        root.addView(connectButton)

        cards.add(card("Fan", R.drawable.ic_fan, Color.parseColor("#0E7490"), 1, true))
        cards.add(card("Night Light", R.drawable.ic_bulb, Color.parseColor("#6D28D9"), 2, false))
        for (n in 1..6) {
            cards.add(card("Light $n", R.drawable.ic_bulb, Color.parseColor("#B45309"), n + 2, false))
        }

        section(root, "FAN AND NIGHT LIGHT")
        addRow(root, cards.subList(0, 2))
        section(root, "LIGHTS")
        cards.subList(2, 8).chunked(2).forEach { addRow(root, it) }

        val buttons = LinearLayout(this)
        for ((text, on) in listOf("All lights on" to true, "All lights off" to false)) {
            val b = pill(text, CARD) { for (ch in 3..8) send(ch, on) }
            groupButtons.add(b)
            buttons.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(6), dp(12), dp(6), 0)
            })
        }
        root.addView(buttons)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            addView(root)
        })
        show(byteArrayOf(0))
        setControls(false)
        status.text = "Not connected"
    }

    private fun neededPermissions() =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun start() {
        val missing = neededPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        if (adapter == null || !adapter.isEnabled) {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        scanner = adapter.bluetoothLeScanner
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        status.text = "Scanning..."
        connectButton.isEnabled = false
        scanner?.startScan(listOf(filter), settings, scanCallback)
        main.postDelayed(scanTimeout, 10_000)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else status.text = "Permission denied. Allow it in the app's settings."
    }

    private val scanTimeout = Runnable {
        stopScan()
        status.text = "No switch found"
        connectButton.isEnabled = true
    }

    private fun stopScan() {
        main.removeCallbacks(scanTimeout)
        if (adapter?.isEnabled == true) scanner?.stopScan(scanCallback)
        scanner = null
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            if (scanner == null || gatt != null) return
            stopScan()
            status.text = "Connecting..."
            connectButton.isEnabled = true
            connectButton.text = "Disconnect"
            gatt = result.device.connectGatt(
                this@MainActivity, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            stopScan()
            status.text = "Scan failed ($errorCode)"
            connectButton.isEnabled = true
        }
    }

    // GATT callbacks arrive on a background thread, so each one hops to the main thread
    private fun onMain(g: BluetoothGatt, block: () -> Unit) {
        main.post { if (g === gatt) block() }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, code: Int, state: Int) = onMain(g) {
            if (code == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED)
                g.discoverServices()
            else disconnect("Connection lost")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, code: Int) = onMain(g) {
            val c = g.getService(SERVICE)?.getCharacteristic(SWITCH)
            val d = c?.getDescriptor(CCCD)
            if (c == null || d == null) {
                disconnect("Switch service not found")
            } else {
                characteristic = c
                g.setCharacteristicNotification(c, true)
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(d)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, code: Int) =
            onMain(g) { g.readCharacteristic(d.characteristic) }

        // Android 12 and older
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) {
            val v = c.value?.clone() ?: return
            if (code == BluetoothGatt.GATT_SUCCESS) onMain(g) { ready(v) }
        }

        // Android 13 and newer
        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, code: Int
        ) {
            if (code == BluetoothGatt.GATT_SUCCESS) onMain(g) { ready(value) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value?.clone() ?: return
            onMain(g) { show(v) }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray
        ) = onMain(g) { show(value) }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) =
            onMain(g) {
                writing = false
                writeNext()
            }
    }

    private fun ready(value: ByteArray) {
        show(value)
        setControls(true)
        status.text = "\u25CF Connected"
        status.setTextColor(GREEN)
    }

    private fun show(value: ByteArray) {
        if (value.isEmpty()) return
        mask = value[0].toInt() and 0xFF
        cards.forEachIndexed { i, c ->
            val on = mask and (1 shl i) != 0
            c.view.background = rounded(if (on) c.onColor else CARD)
            c.icon.setColorFilter(if (on) Color.WHITE else MUTED)
            c.state.text = if (on) "On" else "Off"
            c.state.setTextColor(if (on) Color.WHITE else MUTED)
            c.spin?.let {
                if (on && !it.isStarted) it.start()
                if (!on) { it.cancel(); c.icon.rotation = 0f }
            }
        }
    }

    private fun send(channel: Int, on: Boolean) {
        queue.add(byteArrayOf(channel.toByte(), if (on) 1 else 0))
        writeNext()
    }

    // Android allows only one GATT operation at a time
    private fun writeNext() {
        val g = gatt ?: return
        val c = characteristic ?: return
        if (writing) return
        val data = queue.removeFirstOrNull() ?: return
        c.value = data
        writing = g.writeCharacteristic(c)
        if (!writing) disconnect("Write failed")
    }

    private fun setControls(enabled: Boolean) {
        val views = cards.map { it.view } + groupButtons
        views.forEach {
            it.isEnabled = enabled
            it.alpha = if (enabled) 1f else 0.45f
        }
    }

    private fun disconnect(message: String) {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        characteristic = null
        queue.clear()
        writing = false
        setControls(false)
        status.text = message
        status.setTextColor(MUTED)
        connectButton.text = "Connect"
    }

    override fun onDestroy() {
        stopScan()
        disconnect("Disconnected")
        super.onDestroy()
    }
}
