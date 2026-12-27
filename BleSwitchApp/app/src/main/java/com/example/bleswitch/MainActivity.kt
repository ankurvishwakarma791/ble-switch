package com.example.bleswitch

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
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
import android.view.animation.LinearInterpolator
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
    private var stoppedByUser = false // true after tapping Disconnect
    private var mask = 0 // relay states reported by the board

    private lateinit var status: TextView
    private lateinit var connectButton: Button
    private val tiles = mutableMapOf<Int, Tile>()

    private class Tile(
        val view: LinearLayout, val icon: ImageView, val state: TextView, val spin: ObjectAnimator?
    )
    private val actions = mutableListOf<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BACKGROUND
        window.navigationBarColor = BACKGROUND

        val root = column().apply { setPadding(dp(16), dp(24), dp(16), dp(24)) }
        root.addView(label("Smart Switch", 28f, Color.WHITE, true))
        status = label("Not connected", 15f, MUTED, false)
        root.addView(status, spaced(4))
        connectButton = Button(this).apply {
            text = "Connect"
            textSize = 16f
            isAllCaps = false
            stateListAnimator = null
            setTextColor(Color.WHITE)
            background = rounded(ACCENT, 28)
            setOnClickListener {
                if (gatt == null) {
                    stoppedByUser = false
                    start()
                } else {
                    stoppedByUser = true
                    disconnect("Disconnected")
                }
            }
        }
        root.addView(connectButton, spaced(16, dp(56)))

        // Relays 1 and 2
        val main = card("Fan and night light")
        main.addView(tileRow(1, 2), spaced(12))
        root.addView(main, spaced(20))

        // Relays 3 to 8, with their own all on / all off
        val group = card("Lights")
        for (ch in 3..7 step 2) group.addView(tileRow(ch + 1, ch), spaced(12))
        val row = LinearLayout(this)
        row.addView(action("All lights on") { (3..8).forEach { send(it, true) } }, half(true))
        row.addView(action("All lights off") { (3..8).forEach { send(it, false) } }, half(false))
        group.addView(row, spaced(16))
        root.addView(group, spaced(16))

        root.addView(action("Turn everything off") { send(0, false) }, spaced(16, dp(52)))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            addView(root)
        })
        setControls(false)
        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
    }

    // Android shows the PIN box itself and remembers the phone once paired
    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val g = gatt ?: return
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            if (device?.address != g.device.address) return
            val before = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
            val now = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
            if (now == BluetoothDevice.BOND_BONDED) {
                status.text = "Connecting..."
                g.discoverServices()
            } else if (now == BluetoothDevice.BOND_NONE && before == BluetoothDevice.BOND_BONDING) {
                stoppedByUser = true
                disconnect("Pairing failed. Check the PIN and tap Connect.")
            }
        }
    }

    // Connect automatically when the app is opened or brought back
    override fun onStart() {
        super.onStart()
        if (!stoppedByUser && gatt == null && scanner == null) start()
    }

    // Carry on connecting once the user has turned Bluetooth on
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 2) return
        if (resultCode == RESULT_OK) start() else status.text = "Bluetooth is off"
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(value: String, size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rounded(color: Int, radius: Int) = RippleDrawable(
        ColorStateList.valueOf(0x33FFFFFF),
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        },
        null
    )

    private fun spaced(top: Int, height: Int = LinearLayout.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height).apply {
            topMargin = dp(top)
        }

    private fun half(left: Boolean, height: Int = dp(48)) =
        LinearLayout.LayoutParams(0, height, 1f).apply {
            if (left) rightMargin = dp(6) else leftMargin = dp(6)
        }

    private fun card(title: String) = column().apply {
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = GradientDrawable().apply {
            setColor(CARD)
            cornerRadius = dp(20).toFloat()
        }
        addView(label(title, 17f, Color.WHITE, true))
    }

    private fun tileRow(first: Int, second: Int) = LinearLayout(this).apply {
        addView(tile(first), half(true, dp(128)))
        addView(tile(second), half(false, dp(128)))
    }

    // Relay 1 is the fan, relay 2 the night light, relays 3-8 are lights 2,1,4,3,6,5
    private fun nameOf(channel: Int) = when (channel) {
        1 -> "Fan"
        2 -> "Night Light"
        else -> "Light ${((channel - 3) xor 1) + 1}" // numbered left to right
    }

    private fun tile(channel: Int): View {
        val icon = ImageView(this).apply {
            setImageResource(if (channel == 1) R.drawable.ic_fan else R.drawable.ic_bulb)
        }
        val name = label(nameOf(channel), 16f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
        val state = label("", 13f, MUTED, false).apply { gravity = Gravity.CENTER }
        val view = column().apply {
            gravity = Gravity.CENTER
            addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(name, spaced(8))
            addView(state, spaced(2))
            setOnClickListener { send(channel, mask and (1 shl (channel - 1)) == 0) }
        }
        val spin = if (channel != 1) null else
            ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
                duration = 900
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
            }
        val tile = Tile(view, icon, state, spin)
        tiles[channel] = tile
        paint(tile, channel)
        return view
    }

    private fun action(title: String, onClick: () -> Unit) =
        label(title, 15f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = rounded(TILE, 24)
            setOnClickListener(View.OnClickListener { onClick() })
            actions.add(this)
        }

    private fun paint(tile: Tile, channel: Int) {
        val on = mask and (1 shl (channel - 1)) != 0
        val onColor = when (channel) {
            1 -> "#0E7490"      // fan: teal
            2 -> "#6D28D9"      // night light: violet
            else -> "#B45309"   // lights: amber
        }
        tile.view.background = rounded(if (on) Color.parseColor(onColor) else TILE, 16)
        tile.icon.setColorFilter(if (on) Color.WHITE else MUTED)
        tile.state.text = if (on) "On" else "Off"
        tile.state.setTextColor(if (on) Color.WHITE else MUTED)
        tile.spin?.let {
            if (on && !it.isStarted) it.start()
            if (!on) {
                it.cancel()
                tile.icon.rotation = 0f
            }
        }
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
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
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
                pairThenDiscover(g)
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
            val v = c.value?.clone() ?: ByteArray(0)
            onMain(g) { if (code == BluetoothGatt.GATT_SUCCESS) ready(v) else readFailed() }
        }

        // Android 13 and newer
        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, code: Int
        ) {
            onMain(g) { if (code == BluetoothGatt.GATT_SUCCESS) ready(value) else readFailed() }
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

    private fun pairThenDiscover(g: BluetoothGatt) {
        when (g.device.bondState) {
            BluetoothDevice.BOND_BONDED -> g.discoverServices()
            BluetoothDevice.BOND_BONDING -> status.text = "Enter the PIN to pair"
            else -> {
                status.text = "Enter the PIN to pair"
                if (!g.device.createBond()) disconnect("Could not start pairing")
            }
        }
    }

    private fun readFailed() {
        stoppedByUser = true
        disconnect("Not allowed. Forget C3-Switch in Bluetooth settings, then connect.")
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
        tiles.forEach { (channel, tile) -> paint(tile, channel) }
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
        (tiles.values.map { it.view } + actions).forEach {
            it.isEnabled = enabled
            it.alpha = if (enabled) 1f else 0.4f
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
        unregisterReceiver(bondReceiver)
        stopScan()
        disconnect("Disconnected")
        super.onDestroy()
    }
}
