package com.example.airlabcompanion

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem.Bytes
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem.Int32
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// Must match the uuid in the watch app's package.json.
private val WATCH_APP = UUID.fromString("bd451bf9-b749-41fb-8843-cd300bd25d06")

class PebbleLink(context: Context, private val scope: CoroutineScope) {
    private val sender = DefaultPebbleSender(context)

    fun send(history: List<Reading>, battery: Int, connected: Boolean) {
        // Keys follow the order of messageKeys on the watch.
        val message = mutableMapOf<UInt, PebbleDictionaryItem>(
            10000.toUInt() to Int32(if (connected) 1 else 0),
            10001.toUInt() to Int32(battery)
        )
        val last = history.lastOrNull()
        if (connected && last != null) {
            // Graphs cover up to the last hour, thinned to 48 points.
            val recent = history.takeLastWhile { last.timeMs - it.timeMs <= 3_600_000 }
            val count = minOf(48, recent.size)
            val points = List(count) { i ->
                recent[if (count == 1) 0 else i * (recent.size - 1) / (count - 1)]
            }
            message[10002.toUInt()] = Int32(((last.timeMs - recent.first().timeMs) / 60_000).toInt())
            message[10003.toUInt()] = Bytes(pack(listOf(last)))
            message[10004.toUInt()] = Bytes(pack(points))
        }
        scope.launch { sender.sendDataToPebble(WATCH_APP, message) }
    }

    // All points of one measurement, then the next, as 16-bit numbers.
    private fun pack(points: List<Reading>): ByteArray {
        val metrics: List<(Reading) -> Int?> = listOf(
            { it.co2 },
            { (it.temperature * 10).roundToInt() },
            { (it.humidity * 10).roundToInt() },
            { it.voc },
            { it.nox },
            { it.pressure },
            { r -> r.pm25?.let { (it * 10).roundToInt() } }
        )
        val buffer = ByteBuffer.allocate(metrics.size * points.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        metrics.forEach { metric ->
            points.forEach { buffer.putShort((metric(it) ?: -32768).toShort()) }
        }
        return buffer.array()
    }
}

// A foreground service so Android keeps the app alive while connected.
class LinkService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("link", "AirLab connection", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, "link")
            .setContentTitle("Connected to AirLab")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
        startForeground(1, notification)

        if (wakeLock == null) {
            // Without this the 5 second polling can stall when the screen is off.
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airlab:link")
                .apply { acquire() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.release()
        wakeLock = null
    }
}