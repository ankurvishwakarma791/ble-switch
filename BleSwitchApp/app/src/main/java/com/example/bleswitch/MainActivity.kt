package com.example.bleswitch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import android.widget.*
import java.util.UUID

private val SERVICE = UUID.fromString("7b1e0001-5c3a-4f1d-9a2b-3c4d5e6f7a80")
private val SWITCH = UUID.fromString("7b1e0002-5c3a-4f1d-9a2b-3c4d5e6f7a80")
private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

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
    private var refreshing = false

    private lateinit var status: TextView
    private lateinit var connectButton: Button
    private val switches = mutableListOf<Switch>()
    private val allButtons = mutableListOf<Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        status = TextView(this).apply { textSize = 18f }
        connectButton = Button(this).apply {
            text = "Connect"
            setOnClickListener { if (gatt == null) start() else disconnect("Disconnected") }
        }
        root.addView(status)
        root.addView(connectButton)

        for (ch in 1..8) {
            val s = Switch(this).apply {
                text = "Relay $ch"
                textSize = 20f
                setPadding(0, pad / 2, 0, pad / 2)
                setOnCheckedChangeListener { _, on -> if (!refreshing) send(ch, on) }
            }
            switches.add(s)
            root.addView(s)
        }
        for ((label, on) in listOf("All on" to true, "All off" to false)) {
            val b = Button(this).apply {
                text = label
                setOnClickListener { send(0, on) }
            }
            allButtons.add(b)
            root.addView(b)
        }
        setContentView(ScrollView(this).apply { addView(root) })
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
        status.text = "Connected"
    }

    private fun show(value: ByteArray) {
        if (value.isEmpty()) return
        val mask = value[0].toInt()
        refreshing = true
        switches.forEachIndexed { i, s -> s.isChecked = mask and (1 shl i) != 0 }
        refreshing = false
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
        switches.forEach { it.isEnabled = enabled }
        allButtons.forEach { it.isEnabled = enabled }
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
        connectButton.text = "Connect"
    }

    override fun onDestroy() {
        stopScan()
        disconnect("Disconnected")
        super.onDestroy()
    }
}
