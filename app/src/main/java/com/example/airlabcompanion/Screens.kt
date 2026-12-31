package com.example.airlabcompanion

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import java.util.TimeZone
import kotlin.math.abs

object DeviceClock {
    var ahead by mutableStateOf<Long?>(null) // device minus phone, in ms
    var offset by mutableStateOf<Int?>(null) // device zone, seconds from UTC
    var refresh: () -> Unit = {}
    var sync: () -> Unit = {}
}

class RecordingState {
    val files = mutableStateListOf<RecordFile>()
    var progress by mutableStateOf<Float?>(null) // null when nothing is loading
    var open by mutableStateOf<Recording?>(null)
}

private class Metric(val title: String, val unit: String, val digits: Int, val value: (Reading) -> Double?)

private val metrics = listOf(
    Metric("CO2", "ppm", 0) { it.co2.toDouble() },
    Metric("Temperature", "°C", 1) { it.temperature },
    Metric("Humidity", "%", 1) { it.humidity },
    Metric("VOC index", "", 0) { it.voc?.toDouble() },
    Metric("NOx index", "", 0) { it.nox?.toDouble() },
    Metric("Pressure", "hPa", 0) { it.pressure.toDouble() },
    Metric("PM2.5", "µg/m³", 1) { it.pm25 }
)

@Composable
fun AirLabApp(
    history: List<Reading>,
    settings: Map<String, String>,
    message: String,
    recordings: RecordingState,
    onList: () -> Unit,
    onOpen: (RecordFile) -> Unit,
    onLoad: (List<String>) -> Unit,
    onSave: (List<Pair<String, String>>) -> Unit,
    bluetooth: @Composable () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }

    Scaffold(
        topBar = {
            ScrollableTabRow(
                selectedTabIndex = tab,
                edgePadding = 0.dp,
                modifier = Modifier.statusBarsPadding()
            ) {
                listOf("Readings", "Measurements", "Status", "Power", "Device", "Bluetooth").forEachIndexed { i, title ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding)) {
            when (tab) {
                0 -> Readings(history)
                1 -> Measurements(recordings, message, onList, onOpen)
                2 -> Status(settings, onLoad)
                3 -> Power(settings, message, onLoad, onSave)
                4 -> DeviceSettings(settings, message, { onLoad(SETTING_KEYS) }, onSave)
                else -> bluetooth()
            }
        }
    }
}

@Composable
private fun Readings(history: List<Reading>) {
    if (history.isEmpty()) {
        Text("No readings yet. Connect on the Bluetooth tab.", Modifier.padding(16.dp))
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(metrics) { MetricCard(it, history) }
    }
}

@Composable
private fun MetricCard(metric: Metric, history: List<Reading>) {
    val points = history.mapNotNull { r -> metric.value(r)?.let { r.timeMs to it } }
    fun show(v: Double) = "%.${metric.digits}f".format(v)
    val current = metric.value(history.last())?.let { "${show(it)} ${metric.unit}" } ?: "--"

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(metric.title, style = MaterialTheme.typography.titleMedium)
            Text(current, style = MaterialTheme.typography.headlineLarge)
            if (points.size < 2) return@Column

            val low = points.minOf { it.second }
            val high = points.maxOf { it.second }
            val start = points.first().first
            val span = (points.last().first - start).coerceAtLeast(1)
            val color = MaterialTheme.colorScheme.primary
            val small = MaterialTheme.typography.labelSmall

            Text("High ${show(high)}", style = small)
            Canvas(Modifier.fillMaxWidth().height(90.dp).padding(vertical = 4.dp)) {
                val path = Path()
                points.forEachIndexed { i, (time, v) ->
                    val x = size.width * (time - start) / span
                    val y = if (high == low) size.height / 2
                    else (size.height * (1 - (v - low) / (high - low))).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
            }
            Text("Low ${show(low)}", style = small)

            val format = SimpleDateFormat("MMM d HH:mm")
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text(format.format(Date(start)), style = small)
                Text(format.format(Date(points.last().first)), style = small)
            }
        }
    }
}

val SETTING_KEYS = listOf(
    "device-name", "long-interval", "main-rate", "time-tz-name",
    "wifi-ssid", "wifi-password",
    "mqtt-host", "mqtt-port", "mqtt-tls", "mqtt-username", "mqtt-password",
    "mqtt-client-id", "mqtt-prev-sleep", "mqtt-ha", "mqtt-ha-topic",
    "ble-pairing", "ble-bonding", "ble-prev-sleep",
    "power-light", "co2-light", "developer", "fahrenheit", "altitude", "clock-cal"
)

private class Field(
    val key: String,
    val label: String,
    val range: LongRange? = null, // set for number fields
    val secret: Boolean = false
)

@Composable
private fun DeviceSettings(
    settings: Map<String, String>,
    message: String,
    onLoad: () -> Unit,
    onSave: (List<Pair<String, String>>) -> Unit
) {
    LaunchedEffect(Unit) { onLoad() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(onClick = onLoad) { Text("Reload from device") }
        if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)

        @Composable
        fun choice(key: String, label: String, vararg options: Pair<String, String>) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                options.forEach { (value, title) ->
                    FilterChip(
                        selected = settings[key] == value,
                        onClick = { onSave(listOf(key to value)) },
                        enabled = settings.containsKey(key),
                        label = { Text(title) }
                    )
                }
            }
        }

        fun toggle(on: String, off: String) = arrayOf("1" to on, "0" to off)

        Heading("General")
        Group(settings, onSave, Field("device-name", "Device name"))

        Heading("Measurement")
        Group(settings, onSave, Field("long-interval", "Long-term interval (10-900 seconds)", 10L..900L))
        choice("main-rate", "Awake sample rate",
            "5" to "5 s", "30" to "30 s", "60" to "1 min", "120" to "2 min", "300" to "5 min")

        Heading("Time zone")
        ClockRow(settings["time-tz-name"])
        Group(settings, onSave, Field("time-tz-name", "Time zone, e.g. America/Vancouver"))
        val phoneZone = TimeZone.getDefault().id
        TextButton(onClick = { onSave(listOf("time-tz-name" to phoneZone)) }) {
            Text("Use this phone's ($phoneZone)")
        }

        Heading("WiFi")
        Group(settings, onSave,
            Field("wifi-ssid", "Network"), Field("wifi-password", "Password", secret = true),
            action = "wifi-configure")

        Heading("MQTT")
        Group(settings, onSave,
            Field("mqtt-host", "Host"), Field("mqtt-port", "Port"),
            Field("mqtt-username", "Username"), Field("mqtt-password", "Password", secret = true),
            Field("mqtt-client-id", "Client ID"),
            action = "mqtt-configure")
        choice("mqtt-tls", "TLS", *toggle("Enabled", "Disabled"))
        choice("mqtt-prev-sleep", "Deep sleep", *toggle("Prevent when connected", "Always allow"))

        Heading("Home Assistant")
        choice("mqtt-ha", "Discovery", *toggle("Enabled", "Disabled"))
        Group(settings, onSave, Field("mqtt-ha-topic", "Discovery topic"))

        Heading("Bluetooth")
        Text("Restart the AirLab to apply pairing or bonding. Changing them can affect how this phone connects.")
        choice("ble-pairing", "Pairing", *toggle("Required", "Not required"))
        choice("ble-bonding", "Bonding", *toggle("Required", "Not required"))
        choice("ble-prev-sleep", "Deep sleep", *toggle("Prevent when connected", "Always allow"))

        Heading("Advanced")
        choice("power-light", "Power light", *toggle("Show status", "Hidden"))
        choice("co2-light", "CO2 light", *toggle("Show on high CO2", "Hidden"))
        choice("developer", "Developer menu", *toggle("Visible", "Hidden"))
        choice("fahrenheit", "Temperature on device", *toggle("°F", "°C"))
        Group(settings, onSave, Field("altitude", "Altitude (metres)", -500L..9000L))
        Group(settings, onSave, Field("clock-cal", "Clock compensation (-63 to 126 ppm)", -63L..126L))
    }
}

@Composable
private fun Heading(title: String) {
    HorizontalDivider()
    Text(title, style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun ClockRow(zone: String?) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(200)
        }
    }
    // Ask the device again every 10 seconds, and when the zone changes.
    LaunchedEffect(zone) {
        while (true) {
            DeviceClock.refresh()
            delay(10_000)
        }
    }

    val ahead = DeviceClock.ahead
    val offset = DeviceClock.offset
    if (ahead == null || offset == null) {
        Text("Device time: --")
    } else {
        // Shift by the device's own offset so this matches its screen.
        val format = SimpleDateFormat("MMM d, yyyy, HH:mm:ss", Locale.getDefault())
        format.timeZone = TimeZone.getTimeZone("UTC")
        val sign = if (offset < 0) "-" else "+"
        val zoneText = "UTC%s%02d:%02d".format(sign, abs(offset) / 3600, abs(offset) % 3600 / 60)
        Text("Device time: ${format.format(Date(now + ahead + offset * 1000L))} $zoneText")
        if (abs(ahead) > 2000) Text("About ${abs(ahead) / 1000} s off your phone's clock")
    }
    Button(onClick = { DeviceClock.sync() }, enabled = ahead != null) { Text("Sync time") }
}

// Text fields that are saved together, optionally followed by a device action.
@Composable
private fun Group(
    settings: Map<String, String>,
    onSave: (List<Pair<String, String>>) -> Unit,
    vararg fields: Field,
    action: String? = null
) {
    val values = fields.map { field ->
        var text by remember(settings[field.key]) { mutableStateOf(settings[field.key] ?: "") }
        var visible by remember { mutableStateOf(false) }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(field.label) },
            singleLine = true,
            enabled = settings.containsKey(field.key),
            keyboardOptions = KeyboardOptions(
                keyboardType = if (field.secret) KeyboardType.Password else KeyboardType.Text
            ),
            visualTransformation =
                if (field.secret && !visible) PasswordVisualTransformation() else VisualTransformation.None,
            trailingIcon = if (field.secret) {
                { TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } }
            } else null
        )
        field to text
    }

    val valid = values.all { (field, text) ->
        settings.containsKey(field.key) &&
            (field.range == null || text.toLongOrNull()?.let { it in field.range } == true)
    }

    Button(
        enabled = valid,
        onClick = {
            val changes = values.map { it.first.key to it.second }
            onSave(if (action == null) changes else changes + (action to ""))
        }
    ) { Text(if (action == null) "Save" else "Configure") }
}

private val STATUS_KEYS = listOf(
    "power-state", "battery", "int-storage", "ext-storage", "connection-status", "app-version"
)

private val POWER_KEYS = listOf("sleep-rate", "display-rate", "gas-window", "gas-grace", "record-rate")

@Composable
private fun Status(settings: Map<String, String>, onLoad: (List<String>) -> Unit) {
    // Refresh every 10 seconds while this tab is open.
    LaunchedEffect(Unit) {
        while (true) {
            onLoad(STATUS_KEYS)
            delay(10_000)
        }
    }

    @Composable
    fun value(title: String, key: String) {
        Column {
            Text(title, style = MaterialTheme.typography.labelLarge)
            Text(
                settings[key]?.replaceFirstChar { it.uppercase() } ?: "--",
                style = MaterialTheme.typography.titleLarge
            )
        }
    }

    @Composable
    fun bar(title: String, key: String) {
        // These arrive as a fraction from 0 to 1.
        val level = settings[key]?.toFloatOrNull()?.coerceIn(0f, 1f)
        Column {
            Text("$title: ${level?.let { "%.0f %%".format(it * 100) } ?: "--"}")
            LinearProgressIndicator(progress = { level ?: 0f }, modifier = Modifier.fillMaxWidth())
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        value("Power state", "power-state")
        bar("Battery", "battery")
        bar("Internal storage used", "int-storage")
        bar("External storage used", "ext-storage")
        value("WiFi/MQTT status", "connection-status")
        value("Firmware version", "app-version")
    }
}

// The firmware's battery-life presets: days, sleep rate, screen rate, VOC window.
private val PRESETS = listOf(
    listOf("3.3", "5", "60", "0"),
    listOf("8.6", "30", "60", "0"),
    listOf("10", "60", "60", "0"),
    listOf("14", "180", "180", "0"),
    listOf("16.7", "600", "300", "0"),
    listOf("25.9", "600", "300", "300"),
    listOf("33.9", "600", "300", "180"),
    listOf("40.2", "600", "300", "120"),
    listOf("47.5", "600", "300", "70"),
    listOf("56.7", "600", "300", "25"),
    listOf("71.3", "600", "300", "-1")
)

@Composable
private fun Power(
    settings: Map<String, String>,
    message: String,
    onLoad: (List<String>) -> Unit,
    onSave: (List<Pair<String, String>>) -> Unit
) {
    LaunchedEffect(Unit) { onLoad(POWER_KEYS) }

    val current = listOf("sleep-rate", "display-rate", "gas-window").map { settings[it] }
    val preset = PRESETS.indexOfFirst { it.drop(1) == current }
    var position by remember(preset) { mutableFloatStateOf(if (preset < 0) 2f else preset.toFloat()) }
    val gas = settings["gas-window"]?.toLongOrNull()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(onClick = { onLoad(POWER_KEYS) }) { Text("Reload from device") }
        if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.primary)

        Text(
            if (preset < 0) "Custom settings" else "${PRESETS[preset][0]} days",
            style = MaterialTheme.typography.headlineLarge
        )
        Slider(
            value = position,
            onValueChange = { position = it },
            valueRange = 0f..PRESETS.lastIndex.toFloat(),
            steps = PRESETS.size - 2,
            enabled = current.none { it == null }
        )
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            Text("Responsive")
            Text("Long lasting")
        }
        val chosen = PRESETS[position.roundToInt()]
        Button(
            enabled = current.none { it == null } && position.roundToInt() != preset,
            onClick = {
                onSave(listOf("sleep-rate" to chosen[1], "display-rate" to chosen[2], "gas-window" to chosen[3]))
            }
        ) { Text("Apply ${chosen[0]} day preset") }
        Text("Estimates are for a sleeping device on a full charge.", style = MaterialTheme.typography.bodySmall)

        Heading("Fine tuning")
        Group(settings, onSave, Field("display-rate", "Screen refresh while asleep (60-300 seconds)", 60L..300L))
        Group(settings, onSave, Field("sleep-rate", "Sleep sample rate (seconds)", 5L..3600L))

        Text("VOC/NOx sensor", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                Triple("Continuous", "0", gas == 0L),
                Triple("Duty cycled", "300", gas != null && gas > 0),
                Triple("Off", "-1", gas != null && gas < 0)
            ).forEach { (title, value, selected) ->
                FilterChip(
                    selected = selected,
                    onClick = { if (!selected) onSave(listOf("gas-window" to value)) },
                    enabled = gas != null,
                    label = { Text(title) }
                )
            }
        }
        if (gas != null && gas > 0) {
            Group(settings, onSave, Field("gas-window", "VOC/NOx active window (seconds)", 1L..3600L))
        }

        Heading("Advanced")
        Group(settings, onSave, Field("record-rate", "Record sample rate (seconds)", 5L..3600L))
        if (gas != 0L) {
            Group(settings, onSave, Field("gas-grace", "VOC/NOx grace period (seconds, 0 = none)", 0L..86400L))
        }
    }
}

@Composable
private fun Measurements(
    state: RecordingState,
    message: String,
    onList: () -> Unit,
    onOpen: (RecordFile) -> Unit
) {
    LaunchedEffect(Unit) { onList() }

    val context = LocalContext.current
    val open = state.open
    val progress = state.progress

    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        val recording = state.open
        if (uri != null && recording != null) {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { out ->
                out.write("time,co2,tmp,hum,voc,nox,prs,pm\n")
                recording.readings.forEach { r ->
                    out.write(
                        String.format(
                            Locale.US, "%d,%d,%.2f,%.2f,%s,%s,%d,%s\n",
                            r.timeMs, r.co2, r.temperature, r.humidity,
                            r.voc ?: "", r.nox ?: "", r.pressure, r.pm25 ?: ""
                        )
                    )
                }
            }
        }
    }

    BackHandler(enabled = open != null) { state.open = null }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (message.isNotEmpty()) item { Text(message, color = MaterialTheme.colorScheme.primary) }

        if (progress != null) {
            item {
                Text("Downloading: ${(progress * 100).toInt()} %")
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        }

        if (open == null) {
            item { OutlinedButton(onClick = onList, enabled = progress == null) { Text("Refresh list") } }
            if (state.files.isEmpty()) item { Text("No recordings to show.") }
            items(state.files) { file ->
                Card(onClick = { onOpen(file) }, enabled = progress == null, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(file.name.removeSuffix(".bin"), style = MaterialTheme.typography.titleMedium)
                        // 412-byte header, then 18 bytes per sample.
                        Text("${((file.size - 412) / 18).coerceAtLeast(0)} samples")
                    }
                }
            }
        } else {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { state.open = null }) { Text("Back") }
                    Button(onClick = { export.launch(open.name.removeSuffix(".bin") + ".csv") }) {
                        Text("Export CSV")
                    }
                }
                Text(open.name.removeSuffix(".bin"), style = MaterialTheme.typography.headlineSmall)
                Text("${open.readings.size} samples. The large values are the last ones recorded.")
            }
            if (open.readings.isNotEmpty()) {
                items(metrics) { MetricCard(it, open.readings) }
            }
        }
    }
}