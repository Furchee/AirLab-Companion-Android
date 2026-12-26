package com.example.airlabcompanion

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem.Int32
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// Must match the uuid in the watch app's package.json.
private val WATCH_APP = UUID.fromString("bd451bf9-b749-41fb-8843-cd300bd25d06")

class PebbleLink(context: Context, private val scope: CoroutineScope) {
    private val sender = DefaultPebbleSender(context)

    fun send(r: Reading) {
        // Keys follow the order of messageKeys on the watch. -1 means no value.
        val values = listOf(
            r.co2,
            (r.temperature * 10).roundToInt(),
            (r.humidity * 10).roundToInt(),
            r.voc ?: -1,
            r.nox ?: -1,
            r.pressure,
            r.pm25?.let { (it * 10).roundToInt() } ?: -1
        )
        val message = values.mapIndexed { i, v -> (10000 + i).toUInt() to Int32(v) }.toMap()
        scope.launch { sender.sendDataToPebble(WATCH_APP, message) }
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