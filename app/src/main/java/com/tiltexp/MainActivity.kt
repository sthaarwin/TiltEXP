package com.tiltexp

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID

private const val MIDI_SERVICE_UUID = "03B80E5A-EDE8-4B33-A751-6CE34EC4C700"

data class DiscoveredDevice(val device: BluetoothDevice, val displayName: String)

class MainActivity : ComponentActivity() {
    private var bluetoothAdapter: BluetoothAdapter? = null
    private lateinit var midiManager: MidiManager
    private val devices = mutableStateListOf<DiscoveredDevice>()
    private val scanning = mutableStateOf(false)
    private val showAllDevices = mutableStateOf(false)
    private val scanMessage = mutableStateOf<String?>(null)
    private val scanHandler = Handler(Looper.getMainLooper())
    private var scanTimeout: Runnable? = null
    private var activeMidiDevice: MidiDevice? = null
    private var screenDimmed = false
    private var originalBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private val midiDeviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceRemoved(info: MidiDeviceInfo) {
            if (activeMidiDevice?.info?.id == info.id) disconnect("MIDI device disconnected.")
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.all { it }) {
            startScan()
        } else {
            scanMessage.value = "Bluetooth permissions are required to scan and connect."
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            addDevice(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach(::addDevice)
        }

        override fun onScanFailed(errorCode: Int) {
            if (errorCode == ScanCallback.SCAN_FAILED_ALREADY_STARTED) {
                scanning.value = true
                scanMessage.value = "A scan is already running; continuing it."
                scheduleScanTimeout()
            } else {
                cancelScanTimeout()
                scanning.value = false
                scanMessage.value = "Bluetooth scan failed (code $errorCode)."
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsStore.initialize(applicationContext)
        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        bluetoothAdapter = bluetoothManager.adapter
        midiManager = getSystemService(Context.MIDI_SERVICE) as MidiManager
        midiManager.registerDeviceCallback(midiDeviceCallback, Handler(Looper.getMainLooper()))
        originalBrightness = window.attributes.screenBrightness
        setContent {
            MaterialTheme {
                TiltExpScreen(
                    devices = devices,
                    scanning = scanning.value,
                    showAllDevices = showAllDevices.value,
                    scanMessage = scanMessage.value,
                    onScan = ::requestScan,
                    onStopScan = ::stopScan,
                    onShowAllDevicesChanged = { showAllDevices.value = it },
                    onConnect = ::connect,
                    onDisconnect = { disconnect("Disconnected by user.") },
                    onDimScreen = ::toggleDimScreen,
                )
            }
        }
    }

    override fun onDestroy() {
        stopScan()
        midiManager.unregisterDeviceCallback(midiDeviceCallback)
        if (screenDimmed) setScreenDimmed(false)
        super.onDestroy()
    }

    private fun requestScan() {
        val needed = requiredBluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray()) else startScan()
    }

    private fun requiredBluetoothPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun startScan() {
        if (scanning.value) return
        val adapter = bluetoothAdapter
        if (adapter == null) {
            scanMessage.value = "Bluetooth is not available on this device."
            return
        }
        if (!adapter.isEnabled) {
            scanMessage.value = "Turn on Bluetooth to scan for MIDI devices."
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            scanMessage.value = "Bluetooth LE scanning is unavailable on this device."
            return
        }
        devices.clear()
        scanMessage.value = null
        val filters = if (showAllDevices.value) {
            emptyList()
        } else {
            listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(UUID.fromString(MIDI_SERVICE_UUID)))
                    .build(),
            )
        }
        try {
            scanning.value = true
            scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
            scheduleScanTimeout()
        } catch (exception: SecurityException) {
            cancelScanTimeout()
            scanning.value = false
            scanMessage.value = "Bluetooth scan permission was denied."
        } catch (exception: IllegalStateException) {
            cancelScanTimeout()
            scanning.value = false
            scanMessage.value = "Bluetooth scanning could not be started: ${exception.message}"
        }
    }

    private fun stopScan() {
        cancelScanTimeout()
        if (!scanning.value) return
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (exception: SecurityException) {
            scanMessage.value = "Bluetooth permission was revoked while scanning."
        } finally {
            scanning.value = false
        }
    }

    private fun scheduleScanTimeout() {
        cancelScanTimeout()
        val timeout = Runnable {
            scanTimeout = null
            stopScan()
        }
        scanTimeout = timeout
        scanHandler.postDelayed(timeout, SCAN_DURATION_MS)
    }

    private fun cancelScanTimeout() {
        scanTimeout?.let(scanHandler::removeCallbacks)
        scanTimeout = null
    }

    private fun addDevice(result: ScanResult) {
        val device = result.device
        val advertisedName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
        val name = try {
            advertisedName ?: device.name?.takeIf { it.isNotBlank() } ?: "Unnamed BLE device"
        } catch (_: SecurityException) {
            advertisedName ?: "Unnamed BLE device"
        }
        val existingIndex = devices.indexOfFirst { it.device.address == device.address }
        if (existingIndex < 0) {
            devices.add(DiscoveredDevice(device, name))
        } else if (devices[existingIndex].displayName == "Unnamed BLE device" && name != "Unnamed BLE device") {
            devices[existingIndex] = DiscoveredDevice(device, name)
        }
    }

    private fun connect(entry: DiscoveredDevice) {
        stopScan()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(requiredBluetoothPermissions())
            return
        }
        scanMessage.value = "Connecting to ${entry.displayName}…"
        try {
            midiManager.openBluetoothDevice(entry.device, { midiDevice ->
                if (midiDevice == null) {
                    scanMessage.value = "Android did not recognize this device as BLE-MIDI. A Bluetooth Settings connection alone does not open an app MIDI port."
                    return@openBluetoothDevice
                }
                openMidiInput(midiDevice, entry.displayName)
            }, Handler(Looper.getMainLooper()))
        } catch (exception: SecurityException) {
            scanMessage.value = "Bluetooth permission is required to connect."
        } catch (exception: IllegalArgumentException) {
            scanMessage.value = "This device cannot be opened as a Bluetooth MIDI endpoint."
        }
    }

    private fun openMidiInput(device: MidiDevice, name: String) {
        val inputPortInfo = device.info.ports.firstOrNull { it.type == MidiDeviceInfo.PortInfo.TYPE_INPUT }
        if (inputPortInfo == null) {
            device.close()
            scanMessage.value = "The device does not expose a MIDI input port."
            return
        }
        try {
            val inputPort = device.openInputPort(inputPortInfo.portNumber)
            if (inputPort == null) {
                device.close()
                scanMessage.value = "Could not open the MIDI input port."
                return
            }
            activeMidiDevice?.close()
            activeMidiDevice = device
            PedalRuntime.attach(name, inputPort)
            ContextCompat.startForegroundService(this, Intent(this, PedalService::class.java))
            scanMessage.value = null
        } catch (exception: SecurityException) {
            device.close()
            scanMessage.value = "Could not access the MIDI input port."
        } catch (exception: IllegalStateException) {
            device.close()
            scanMessage.value = "The MIDI device is no longer available."
        }
    }

    private fun disconnect(message: String) {
        activeMidiDevice?.close()
        activeMidiDevice = null
        PedalRuntime.detach(message)
        stopService(Intent(this, PedalService::class.java))
    }

    private fun toggleDimScreen() {
        setScreenDimmed(!screenDimmed)
    }

    private fun setScreenDimmed(dimmed: Boolean) {
        screenDimmed = dimmed
        val attributes = window.attributes
        attributes.screenBrightness = if (dimmed) 0.01f else originalBrightness
        window.attributes = attributes
    }

    companion object {
        private const val SCAN_DURATION_MS = 12_000L
    }
}

@Composable
private fun TiltExpScreen(
    devices: List<DiscoveredDevice>,
    scanning: Boolean,
    showAllDevices: Boolean,
    scanMessage: String?,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onShowAllDevicesChanged: (Boolean) -> Unit,
    onConnect: (DiscoveredDevice) -> Unit,
    onDisconnect: () -> Unit,
    onDimScreen: () -> Unit,
) {
    val context = LocalContext.current
    val liveState by PedalRuntime.state.collectAsStateWithLifecycle()
    val settings by SettingsStore.settings.collectAsStateWithLifecycle()
    var dimmed by remember { mutableStateOf(false) }
    var midiTestMessage by remember { mutableStateOf<String?>(null) }
    var calibrationMessage by remember { mutableStateOf<String?>(null) }

    DisposableEffect(liveState.connectedDeviceName) {
        val activity = context as? Activity
        if (liveState.connectedDeviceName != null) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("TiltExp", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Wireless BLE-MIDI expression pedal", style = MaterialTheme.typography.bodyMedium)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("BLE-MIDI device", style = MaterialTheme.typography.titleLarge)
                    Text(if (liveState.connectedDeviceName == null) "Disconnected" else "Connected")
                }
                liveState.connectedDeviceName?.let { Text(it) }
                if (liveState.connectedDeviceName == null) {
                    Text(
                        "Connected here means TiltExp has opened a BLE-MIDI port. Pairing or connecting in Android Settings alone is not enough.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Show all nearby BLE devices", modifier = Modifier.weight(1f))
                    Switch(checked = showAllDevices, onCheckedChange = onShowAllDevicesChanged)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = if (scanning) onStopScan else onScan) {
                        Text(if (scanning) "Stop scan" else "Scan")
                    }
                    if (liveState.connectedDeviceName != null) {
                        OutlinedButton(onClick = onDisconnect) { Text("Disconnect") }
                    }
                    OutlinedButton(onClick = {
                        dimmed = !dimmed
                        onDimScreen()
                    }) { Text(if (dimmed) "Restore brightness" else "Dim screen") }
                }
                if (liveState.connectedDeviceName != null) {
                    OutlinedButton(
                        onClick = {
                            midiTestMessage = if (
                                PedalRuntime.sendControlChange(settings.channel, settings.ccNumber, 64)
                            ) {
                                "Test CC accepted by Android MIDI: channel ${settings.channel}, CC ${settings.ccNumber}, value 64. This does not confirm pedal receipt."
                            } else {
                                "No active MIDI output port. Reconnect to the pedal."
                            }
                        },
                    ) {
                        Text("Send test CC 64")
                    }
                    midiTestMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (scanning) Text("Scanning…")
                if (scanMessage != null) Text(scanMessage, color = MaterialTheme.colorScheme.error)
                if (devices.isEmpty()) Text("No devices found yet.")
                devices.forEach { device ->
                    OutlinedButton(onClick = { onConnect(device) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(device.displayName, fontWeight = FontWeight.SemiBold)
                            Text(device.device.address, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Live pedal", style = MaterialTheme.typography.titleLarge)
                Text("${liveState.ccValue}", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
                LinearProgressIndicator(
                    progress = { liveState.ccValue / 127f },
                    modifier = Modifier.fillMaxWidth().height(12.dp),
                )
                Text("CC output: ${liveState.ccValue} / 127")
                Text("MIDI channel ${settings.channel} · CC ${settings.ccNumber}")
                Text("Raw tilt: ${"%.1f".format(liveState.rawTiltDegrees)}°")
                Text("Filtered tilt: ${"%.1f".format(liveState.filteredTiltDegrees)}°")
                liveState.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Calibration & MIDI", style = MaterialTheme.typography.titleLarge)
                Text("Choose the tilt direction while holding the phone in portrait:")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = settings.tiltAxis == TiltAxis.Y,
                        onClick = {
                            if (settings.tiltAxis != TiltAxis.Y) {
                                SettingsStore.update {
                                    it.copy(
                                        tiltAxis = TiltAxis.Y,
                                        heelDownValue = -25f,
                                        toeDownValue = 25f,
                                    )
                                }
                                calibrationMessage = "Axis changed. Recalibrate heel and toe at opposite tilt limits."
                            }
                        },
                    )
                    Text("Top/bottom")
                    RadioButton(
                        selected = settings.tiltAxis == TiltAxis.X,
                        onClick = {
                            if (settings.tiltAxis != TiltAxis.X) {
                                SettingsStore.update {
                                    it.copy(
                                        tiltAxis = TiltAxis.X,
                                        heelDownValue = -25f,
                                        toeDownValue = 25f,
                                    )
                                }
                                calibrationMessage = "Axis changed. Recalibrate heel and toe at opposite tilt limits."
                            }
                        },
                    )
                    Text("Left/right")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (kotlin.math.abs(liveState.filteredTiltDegrees - settings.toeDownValue) < MIN_CALIBRATION_RANGE_DEGREES) {
                                calibrationMessage = "Move to the heel limit, at least ${MIN_CALIBRATION_RANGE_DEGREES.toInt()}° from the toe setting."
                            } else {
                                SettingsStore.update { it.copy(heelDownValue = liveState.filteredTiltDegrees) }
                                calibrationMessage = null
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Set Heel (0)") }
                    Button(
                        onClick = {
                            if (kotlin.math.abs(liveState.filteredTiltDegrees - settings.heelDownValue) < MIN_CALIBRATION_RANGE_DEGREES) {
                                calibrationMessage = "Move to the toe limit, at least ${MIN_CALIBRATION_RANGE_DEGREES.toInt()}° from the heel setting."
                            } else {
                                SettingsStore.update { it.copy(toeDownValue = liveState.filteredTiltDegrees) }
                                calibrationMessage = null
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Set Toe (127)") }
                }
                val calibrationRange = kotlin.math.abs(settings.toeDownValue - settings.heelDownValue)
                calibrationMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (calibrationRange < 8f) {
                    Text(
                        "Calibration range is only ${"%.1f".format(calibrationRange)}°. CC may stay at 0 or 127. Recalibrate at widely separated heel/toe angles.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = {
                            SettingsStore.update {
                                it.copy(heelDownValue = -25f, toeDownValue = 25f)
                            }
                        },
                    ) { Text("Reset calibration range") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Invert direction", modifier = Modifier.weight(1f))
                    Switch(
                        checked = settings.inverted,
                        onCheckedChange = { value -> SettingsStore.update { it.copy(inverted = value) } },
                    )
                }
                Text("Smoothing (EMA alpha): ${"%.2f".format(settings.smoothingAlpha)}")
                Slider(
                    value = settings.smoothingAlpha,
                    onValueChange = { value -> SettingsStore.update { it.copy(smoothingAlpha = value) } },
                    valueRange = 0.01f..1f,
                )
                Text("Deadband: ${settings.deadband} CC step${if (settings.deadband == 1) "" else "s"}")
                Slider(
                    value = settings.deadband.toFloat(),
                    onValueChange = { value -> SettingsStore.update { it.copy(deadband = value.toInt()) } },
                    valueRange = 1f..8f,
                    steps = 6,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NumberInput(
                        value = settings.channel,
                        label = "MIDI channel",
                        range = 1..16,
                        modifier = Modifier.weight(1f),
                    ) { value -> SettingsStore.update { it.copy(channel = value) } }
                    NumberInput(
                        value = settings.ccNumber,
                        label = "CC number",
                        range = 0..127,
                        modifier = Modifier.weight(1f),
                    ) { value -> SettingsStore.update { it.copy(ccNumber = value) } }
                }
                Text("Heel ${"%.1f".format(settings.heelDownValue)}°  →  0    ·    Toe ${"%.1f".format(settings.toeDownValue)}°  →  127")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

private const val MIN_CALIBRATION_RANGE_DEGREES = 8f

@Composable
private fun NumberInput(
    value: Int,
    label: String,
    range: IntRange,
    modifier: Modifier = Modifier,
    onValueChange: (Int) -> Unit,
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { newValue ->
            text = newValue.filter(Char::isDigit).take(3)
            text.toIntOrNull()?.takeIf { it in range }?.let(onValueChange)
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}
