package com.example.airlabcompanion

import androidx.lifecycle.lifecycleScope
import android.content.Intent
import com.example.airlabcompanion.ui.theme.AirLabCompanionTheme
import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGattDescriptor
import java.util.UUID

data class FoundDevice(
    val device: BluetoothDevice,
    val name: String,
    val address: String,
    val rssi: Int
)
@SuppressLint("MissingPermission")
class MainActivity : ComponentActivity() {

    private val AIRLAB_SERVICE_UUID =
        UUID.fromString("632fba1b-4861-4e4f-8103-ffee9d5033b5")

    private val AIRLAB_CHARACTERISTIC_UUID =
        UUID.fromString("0360744b-a61b-00ad-c945-37f3634130f3")

    private val CCCD_UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val handler = Handler(Looper.getMainLooper())

    private val found = mutableStateListOf<FoundDevice>()
    private val serviceLines = mutableStateListOf<String>()

    private val receivedData = mutableStateListOf<String>()

    private var status by mutableStateOf("Not connected")
    private var scanning by mutableStateOf(false)
    private var selectedName by mutableStateOf("")

    private var gatt: BluetoothGatt? = null
    private var airLabCharacteristic: BluetoothGattCharacteristic? = null
    private val history = mutableStateListOf<Reading>()
    private val settings = mutableStateMapOf<String, String>()
    private var settingMessage by mutableStateOf("")
    private val recordings = RecordingState()

    private val watch by lazy { PebbleLink(applicationContext, lifecycleScope) }

    private val protocol = AirLabProtocol(
        send = { writeAirLab(it) },
        onStatus = { status = it },
        onSamples = {
            history.addAll(it)
            if (history.size > 20000) history.removeRange(0, history.size - 20000)
        },
        onSetting = { name, value -> settings[name] = value },
        onSettingResult = { settingMessage = it },
        password = "" // only needed if you set a device password on the AirLab
    ).apply {
        onFiles = {
            recordings.files.clear()
            recordings.files.addAll(it)
        }
        onProgress = { recordings.progress = it }
        onRecording = { recordings.open = it }
        onClock = { DeviceClock.ahead = it - System.currentTimeMillis() }
        onZoneOffset = { DeviceClock.offset = it }
        onSynced = {
            history.clear()
            settingMessage = "Clock synced."
            readClock()
        }
        DeviceClock.refresh = { readClock() }
        DeviceClock.sync = { syncClock() }
    }

    private var pollCount = 0
    private var lastPacketMs = 0L

    private fun updateWatch() {
        val connected = airLabCharacteristic != null &&
            android.os.SystemClock.elapsedRealtime() - lastPacketMs < 15_000
        val battery = settings["battery"]?.toDoubleOrNull()?.let { (it * 100).toInt() } ?: -1
        watch.send(history, battery, connected)
    }

    private val poll = object : Runnable {
        override fun run() {
            protocol.tick()
            // The AirLab's battery level, refreshed about once a minute.
            if (pollCount++ % 12 == 0) protocol.read("battery")
            updateWatch()
            handler.postDelayed(this, 5000)
        }
    }

    private fun writeAirLab(frame: ByteArray, attempt: Int = 0) {
        val g = gatt ?: return
        val c = airLabCharacteristic ?: return
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, frame, type) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                c.writeType = type
                c.value = frame
                g.writeCharacteristic(c)
            }
        }

        // Android allows one GATT operation at a time, so retry if it was busy.
        if (!ok && attempt < 5) {
            handler.postDelayed({ writeAirLab(frame, attempt + 1) }, 50)
        }
    }

    private fun stopProtocol() {
        stopService(Intent(this, LinkService::class.java))
        handler.removeCallbacks(poll)
        protocol.stop()
        val wasConnected = airLabCharacteristic != null
        airLabCharacteristic = null
        pollCount = 0
        if (wasConnected) updateWatch() // turns the watch icon red
    }

    private fun handlePacket(value: ByteArray) {
        val hex = value.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

        runOnUiThread {
            val time = java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())
            receivedData.add(0, "$time  $hex")
            while (receivedData.size > 30) receivedData.removeAt(receivedData.lastIndex)
            lastPacketMs = android.os.SystemClock.elapsedRealtime()
            protocol.receive(value)
        }
    }

    private val bluetoothManager by lazy {
        getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    }

    private val scanner: BluetoothLeScanner?
        get() = bluetoothManager.adapter?.bluetoothLeScanner

    private fun enableAirLabIndications(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        val descriptor = characteristic.getDescriptor(CCCD_UUID)

        if (descriptor == null) {
            runOnUiThread {
                status = "AirLab CCCD descriptor not found."
            }
            return
        }

        val enabled = g.setCharacteristicNotification(
            characteristic,
            true
        )

        if (!enabled) {
            runOnUiThread {
                status = "Could not enable local indications."
            }
            return
        }

        val result = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(
                descriptor,
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            )
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE

            @Suppress("DEPRECATION")
            if (g.writeDescriptor(descriptor)) {
                BluetoothGatt.GATT_SUCCESS
            } else {
                BluetoothGatt.GATT_FAILURE
            }
        }

        runOnUiThread {
            status = if (result == BluetoothGatt.GATT_SUCCESS) {
                "Indication subscription requested..."
            } else {
                "Could not write CCCD (status $result)."
            }
        }
    }

    // Permissions required depend on Android version.
    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasPermissions(): Boolean =
        requiredPermissions().all {
            ContextCompat.checkSelfPermission(
                this,
                it
            ) == PackageManager.PERMISSION_GRANTED
        }

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { grants ->

            val granted = requiredPermissions().all {
                grants[it] == true ||
                        ContextCompat.checkSelfPermission(
                            this,
                            it
                        ) == PackageManager.PERMISSION_GRANTED
            }

            if (granted) {
                startScan()
            } else {
                status = "Bluetooth permissions were not granted."
            }
        }

    // Bluetooth scan callback.
    private val scanCallback = object : ScanCallback() {

        override fun onScanResult(
            callbackType: Int,
            result: ScanResult
        ) {
            val device = result.device

            val name =
                result.scanRecord?.deviceName
                    ?: try {
                        device.name
                    } catch (_: SecurityException) {
                        null
                    }
                    ?: "(Unnamed device)"

            val item = FoundDevice(
                device = device,
                name = name,
                address = device.address,
                rssi = result.rssi
            )

            runOnUiThread {

                val index = found.indexOfFirst {
                    it.address == item.address
                }

                if (index >= 0) {
                    found[index] = item
                } else {
                    found.add(item)
                }

                found.sortByDescending { it.rssi }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            runOnUiThread {
                scanning = false
                status = "Scan failed (code $errorCode)."
            }
        }
    }

    // Start scanning for BLE devices.
    private fun startScan() {

        if (!hasPermissions()) {
            permissionLauncher.launch(requiredPermissions())
            return
        }

        val adapter = bluetoothManager.adapter

        if (adapter == null || !adapter.isEnabled) {
            status = "Please turn on Bluetooth."
            return
        }

        try {
            val bleScanner = scanner

            if (bleScanner == null) {
                status = "Bluetooth scanner unavailable."
                return
            }

            found.clear()
            serviceLines.clear()

            bleScanner.startScan(scanCallback)

            scanning = true
            status = "Scanning for nearby BLE devices..."

            handler.postDelayed({
                if (scanning) {
                    stopScan()
                    status = "Scan finished."
                }
            }, 12000)

        } catch (e: SecurityException) {
            status = "Bluetooth permission error: ${e.message}"
        } catch (e: Exception) {
            status = "Could not start scan: ${e.message}"
        }
    }

    private fun stopScan() {
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }

        scanning = false
    }

    // Connect to a selected device.
    private fun connect(item: FoundDevice) {

        stopScan()

        try {
            stopProtocol()
            gatt?.close()
            gatt = null

            serviceLines.clear()
            receivedData.clear()
            history.clear()
            settings.clear()
            recordings.files.clear()
            recordings.progress = null
            recordings.open = null
            DeviceClock.ahead = null
            DeviceClock.offset = null
            settingMessage = ""

            selectedName = item.name
            status = "Connecting to ${item.name}..."

            gatt = item.device.connectGatt(
                this,
                false,
                gattCallback
            )

        } catch (e: Exception) {
            status = "Connection failed: ${e.message}"
        }
    }

    // Handle Bluetooth GATT events.
    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(
            g: BluetoothGatt,
            statusCode: Int,
            newState: Int
        ) {

            runOnUiThread {

                when (newState) {

                    BluetoothProfile.STATE_CONNECTED -> {

                        status = "Connected to $selectedName. Setting up link..."

                        try {
                            // A sample does not fit in the default 23-byte MTU.
                            if (!g.requestMtu(517)) g.discoverServices()
                        } catch (e: Exception) {
                            status = "Service discovery error: ${e.message}"
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {

                        status = if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                            "Disconnected."
                        } else {
                            "Disconnected (GATT status $statusCode)."
                        }

                        serviceLines.clear()

                        if (gatt === g) stopProtocol()

                        g.close()

                        if (gatt === g) {
                            gatt = null
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, statusCode: Int) {
            runOnUiThread { g.discoverServices() }
        }

        override fun onServicesDiscovered(
            g: BluetoothGatt,
            statusCode: Int
        ) {

            runOnUiThread {

                serviceLines.clear()

                if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                    status = "Service discovery failed: $statusCode"
                    return@runOnUiThread
                }

                g.services.forEach { service ->

                    serviceLines.add("SERVICE: ${service.uuid}")

                    if (service.characteristics.isEmpty()) {
                        serviceLines.add("  No characteristics found")
                    }

                    service.characteristics.forEach { characteristic ->

                        if (
                            service.uuid == AIRLAB_SERVICE_UUID &&
                            characteristic.uuid == AIRLAB_CHARACTERISTIC_UUID
                        ) {
                            airLabCharacteristic = characteristic
                            enableAirLabIndications(g, characteristic)
                        }

                        val p = characteristic.properties

                        val properties = buildList {
                            if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0)
                                add("READ")

                            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
                                add("WRITE")

                            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
                                add("WRITE_NO_RESPONSE")

                            if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                                add("NOTIFY")

                            if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)
                                add("INDICATE")
                        }.joinToString(", ").ifBlank {
                            "No common properties"
                        }

                        serviceLines.add("  CHARACTERISTIC: ${characteristic.uuid}")
                        serviceLines.add("    PROPERTIES: $properties")

                        characteristic.descriptors.forEach { descriptor ->
                            serviceLines.add(
                                "      DESCRIPTOR: ${descriptor.uuid}"
                            )
                        }
                    }
                }

                status = "Connected. Found ${g.services.size} service(s)."
            }
        }
        // Android 13 and newer
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == AIRLAB_CHARACTERISTIC_UUID) handlePacket(value)
        }

        // Android 12 and older
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT >= 33) return
            if (characteristic.uuid == AIRLAB_CHARACTERISTIC_UUID) {
                handlePacket(characteristic.value?.copyOf() ?: return)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            statusCode: Int
        ) {
            runOnUiThread {
                if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                    protocol.start()
                    // Keeps the connection running while the app is in the background.
                    startForegroundService(Intent(this@MainActivity, LinkService::class.java))
                    handler.removeCallbacks(poll)
                    handler.postDelayed(poll, 5000)
                } else {
                    status = "Indication setup failed: $statusCode"
                }
            }
        }

    }

    private fun disconnect() {
        try {
            gatt?.disconnect()
        } catch (_: SecurityException) {
            status = "Bluetooth permission error."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            AirLabCompanionTheme {
                AirLabApp(
                    history = history,
                    settings = settings,
                    message = settingMessage,
                    recordings = recordings,
                    onList = {
                        settingMessage = ""
                        protocol.listRecordings()
                    },
                    onOpen = {
                        settingMessage = ""
                        protocol.download(it)
                    },
                    onLoad = { keys ->
                        settingMessage = ""
                        keys.forEach { protocol.read(it) }
                    },
                    onSave = { changes ->
                        settingMessage = ""
                        changes.forEach { (key, value) ->
                            protocol.write(key, value)
                            // Read it back so the screen shows what the device kept.
                            if (!key.endsWith("-configure")) protocol.read(key)
                        }
                    }
                ) {
                AirLabScreen(
                    status = status,
                    scanning = scanning,
                    devices = found,
                    receivedData = receivedData,
                    selectedName = selectedName,
                    services = serviceLines,

                    onScan = {
                        if (hasPermissions()) {
                            startScan()
                        } else {
                            permissionLauncher.launch(
                                requiredPermissions()
                            )
                        }
                    },

                    onStopScan = {
                        stopScan()
                        status = "Scan stopped."
                    },

                    onConnect = { connect(it) },
                    onDisconnect = { disconnect() }
                )
                }
            }
        }
    }

    override fun onDestroy() {
        stopScan()
        stopProtocol()

        try {
            gatt?.close()
        } catch (_: Exception) {
        }

        gatt = null

        super.onDestroy()
    }
}

@Composable
fun AirLabScreen(
    status: String,
    scanning: Boolean,
    devices: List<FoundDevice>,
    selectedName: String,
    receivedData: List<String>,
    services: List<String>,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onConnect: (FoundDevice) -> Unit,
    onDisconnect: () -> Unit
) {

    Scaffold { padding ->

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),

            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {

            item {

                Text(
                    "AirLab Companion",
                    style = MaterialTheme.typography.headlineMedium
                )

                Spacer(Modifier.height(8.dp))

                Text(
                    "Bluetooth status",
                    style = MaterialTheme.typography.titleMedium
                )

                Text(
                    status,
                    style = MaterialTheme.typography.bodyMedium
                )

                Spacer(Modifier.height(12.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    Button(
                        onClick = onScan,
                        enabled = !scanning
                    ) {
                        Text("Scan")
                    }

                    OutlinedButton(
                        onClick = onStopScan,
                        enabled = scanning
                    ) {
                        Text("Stop")
                    }

                    OutlinedButton(
                        onClick = onDisconnect,
                        enabled = selectedName.isNotBlank()
                    ) {
                        Text("Disconnect")
                    }
                }
            }

            item {
                HorizontalDivider()

                Text(
                    "Nearby BLE devices (${devices.size})",
                    style = MaterialTheme.typography.titleMedium
                )

                Text(
                    "Select a device to connect and inspect its GATT services.",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            items(
                devices,
                key = { it.address }
            ) { item ->

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onConnect(item)
                        }
                ) {

                    Column(
                        Modifier.padding(12.dp)
                    ) {

                        Text(
                            item.name,
                            style = MaterialTheme.typography.titleSmall
                        )

                        Text(
                            item.address,
                            style = MaterialTheme.typography.bodySmall
                        )

                        Text(
                            "Signal: ${item.rssi} dBm  •  Tap to connect",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            if (services.isNotEmpty()) {

                item {

                    HorizontalDivider()

                    Text(
                        "GATT services and characteristics",
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                items(services) { line ->

                    Text(
                        line,
                        style = if (line.startsWith("SERVICE")) {
                            MaterialTheme.typography.titleSmall
                        } else {
                            MaterialTheme.typography.bodySmall
                        }
                    )
                }
            }

            item {

                Spacer(Modifier.height(12.dp))

                Text(
                    "Development build 0.1.0 • BLE inspection",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            item {
                HorizontalDivider()

                Text(
                    "Incoming AirLab data",
                    style = MaterialTheme.typography.titleMedium
                )
            }

            items(receivedData) { packet ->
                Text(
                    packet,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            if (receivedData.isEmpty()) {
                item {
                    Text(
                        "Waiting for incoming data...",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}