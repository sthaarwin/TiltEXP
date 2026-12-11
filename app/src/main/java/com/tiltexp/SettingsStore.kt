package com.tiltexp

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TiltAxis {
    X,
    Y,
}

data class PedalSettings(
    val heelDownValue: Float = -25f,
    val toeDownValue: Float = 25f,
    val tiltAxis: TiltAxis = TiltAxis.Y,
    val inverted: Boolean = false,
    val smoothingAlpha: Float = 0.2f,
    val channel: Int = 1,
    val ccNumber: Int = 11,
    val deadband: Int = 1,
)

object SettingsStore {
    private const val PREFS_NAME = "tiltexp_settings"
    private const val KEY_HEEL = "heel"
    private const val KEY_TOE = "toe"
    private const val KEY_TILT_AXIS = "tilt_axis"
    private const val KEY_INVERTED = "inverted"
    private const val KEY_ALPHA = "alpha"
    private const val KEY_CHANNEL = "channel"
    private const val KEY_CC = "cc"
    private const val KEY_DEADBAND = "deadband"

    private val mutableSettings = MutableStateFlow(PedalSettings())
    val settings: StateFlow<PedalSettings> = mutableSettings.asStateFlow()
    private var initialized = false
    private lateinit var preferences: android.content.SharedPreferences

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        mutableSettings.value = PedalSettings(
            heelDownValue = preferences.getFloat(KEY_HEEL, -25f),
            toeDownValue = preferences.getFloat(KEY_TOE, 25f),
            tiltAxis = when (preferences.getString(KEY_TILT_AXIS, TiltAxis.Y.name)) {
                TiltAxis.X.name -> TiltAxis.X
                else -> TiltAxis.Y
            },
            inverted = preferences.getBoolean(KEY_INVERTED, false),
            smoothingAlpha = preferences.getFloat(KEY_ALPHA, 0.2f).coerceIn(0.01f, 1f),
            channel = preferences.getInt(KEY_CHANNEL, 1).coerceIn(1, 16),
            ccNumber = preferences.getInt(KEY_CC, 11).coerceIn(0, 127),
            deadband = preferences.getInt(KEY_DEADBAND, 1).coerceIn(1, 8),
        )
        initialized = true
    }

    @Synchronized
    fun update(transform: (PedalSettings) -> PedalSettings) {
        check(initialized) { "SettingsStore.initialize must be called before update" }
        val updated = transform(mutableSettings.value).let {
            it.copy(
                smoothingAlpha = it.smoothingAlpha.coerceIn(0.01f, 1f),
                channel = it.channel.coerceIn(1, 16),
                ccNumber = it.ccNumber.coerceIn(0, 127),
                deadband = it.deadband.coerceIn(1, 8),
            )
        }
        mutableSettings.value = updated
        preferences.edit()
            .putFloat(KEY_HEEL, updated.heelDownValue)
            .putFloat(KEY_TOE, updated.toeDownValue)
            .putString(KEY_TILT_AXIS, updated.tiltAxis.name)
            .putBoolean(KEY_INVERTED, updated.inverted)
            .putFloat(KEY_ALPHA, updated.smoothingAlpha)
            .putInt(KEY_CHANNEL, updated.channel)
            .putInt(KEY_CC, updated.ccNumber)
            .putInt(KEY_DEADBAND, updated.deadband)
            .apply()
    }
}
