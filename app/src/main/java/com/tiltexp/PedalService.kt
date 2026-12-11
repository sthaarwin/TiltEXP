package com.tiltexp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat

class PedalService : Service(), SensorEventListener {
    private lateinit var sensorManager: SensorManager
    private var accelerometer: Sensor? = null
    private var filteredPitch: Float? = null
    private var lastSentValue: Int? = null
    private var midiAttachedAtMillis = 0L
    private var lastStartupRefreshAtMillis = 0L

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (PedalRuntime.state.value.connectedDeviceName == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        val sensor = accelerometer
        if (sensor == null) {
            PedalRuntime.detach("This device has no accelerometer")
            stopSelf()
            return START_NOT_STICKY
        }
        sensorManager.unregisterListener(this)
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        filteredPitch = null
        lastSentValue = null
        midiAttachedAtMillis = SystemClock.elapsedRealtime()
        lastStartupRefreshAtMillis = 0L
        return START_STICKY
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER || event.values.size < 3) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val settings = SettingsStore.settings.value
        val tiltAxisGravity = when (settings.tiltAxis) {
            TiltAxis.X -> -x
            TiltAxis.Y -> y
        }
        val perpendicularMagnitude = when (settings.tiltAxis) {
            TiltAxis.X -> kotlin.math.sqrt((y * y + z * z).toDouble())
            TiltAxis.Y -> kotlin.math.sqrt((x * x + z * z).toDouble())
        }
        val pitchDegrees = Math.toDegrees(
            kotlin.math.atan2(tiltAxisGravity.toDouble(), perpendicularMagnitude),
        ).toFloat()
        val previous = filteredPitch
        val filtered = if (previous == null) pitchDegrees else {
            previous + settings.smoothingAlpha * (pitchDegrees - previous)
        }
        filteredPitch = filtered

        val range = settings.toeDownValue - settings.heelDownValue
        val normalized = if (kotlin.math.abs(range) < 0.001f) {
            0f
        } else {
            ((filtered - settings.heelDownValue) / range).coerceIn(0f, 1f)
        }
        val mappedValue = (normalized * 127f).toInt().let {
            if (settings.inverted) 127 - it else it
        }
        PedalRuntime.updateSensor(pitchDegrees, filtered, mappedValue)
        val now = SystemClock.elapsedRealtime()
        val connectedFor = now - midiAttachedAtMillis
        if (connectedFor < STARTUP_SEND_DELAY_MS) return

        val previousSent = lastSentValue
        val valueChanged = previousSent == null ||
            kotlin.math.abs(mappedValue - previousSent) >= settings.deadband
        val startupRefreshDue = connectedFor < STARTUP_RETRY_WINDOW_MS &&
            (lastStartupRefreshAtMillis == 0L ||
                now - lastStartupRefreshAtMillis >= STARTUP_REFRESH_INTERVAL_MS)
        if (valueChanged || startupRefreshDue) {
            if (PedalRuntime.sendControlChange(settings.channel, settings.ccNumber, mappedValue)) {
                lastSentValue = mappedValue
                if (connectedFor < STARTUP_RETRY_WINDOW_MS) {
                    lastStartupRefreshAtMillis = now
                }
            } else if (PedalRuntime.state.value.connectedDeviceName != null) {
                val error = PedalRuntime.state.value.error ?: "MIDI output failed."
                PedalRuntime.detach(error)
                stopSelf()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onDestroy() {
        sensorManager.unregisterListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TiltExp pedal connection",
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("TiltExp is active")
            .setContentText("Sending expression MIDI from motion")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    companion object {
        private const val CHANNEL_ID = "tiltexp_pedal"
        private const val NOTIFICATION_ID = 101
        private const val STARTUP_SEND_DELAY_MS = 1_200L
        private const val STARTUP_REFRESH_INTERVAL_MS = 250L
        private const val STARTUP_RETRY_WINDOW_MS = 4_000L
    }
}
