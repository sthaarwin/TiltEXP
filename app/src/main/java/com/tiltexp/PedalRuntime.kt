package com.tiltexp

import android.media.midi.MidiInputPort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

data class PedalLiveState(
    val connectedDeviceName: String? = null,
    val error: String? = null,
    val rawTiltDegrees: Float = 0f,
    val filteredTiltDegrees: Float = 0f,
    val ccValue: Int = 0,
)

object PedalRuntime {
    private val mutableState = MutableStateFlow(PedalLiveState())
    val state = mutableState.asStateFlow()
    @Volatile private var outputPort: MidiInputPort? = null

    @Synchronized
    fun attach(name: String, port: MidiInputPort) {
        outputPort?.close()
        outputPort = port
        mutableState.value = mutableState.value.copy(connectedDeviceName = name, error = null)
    }

    @Synchronized
    fun detach(message: String? = null) {
        outputPort?.close()
        outputPort = null
        mutableState.value = mutableState.value.copy(connectedDeviceName = null, error = message)
    }

    fun updateSensor(rawTilt: Float, filteredTilt: Float, cc: Int) {
        mutableState.value = mutableState.value.copy(
            rawTiltDegrees = rawTilt,
            filteredTiltDegrees = filteredTilt,
            ccValue = cc,
        )
    }

    fun sendControlChange(channel: Int, controller: Int, value: Int): Boolean {
        val port = outputPort ?: return false
        val message = byteArrayOf(
            (0xB0 or (channel - 1)).toByte(),
            controller.toByte(),
            value.coerceIn(0, 127).toByte(),
        )
        return try {
            port.send(message, 0, message.size)
            true
        } catch (exception: IOException) {
            mutableState.value = mutableState.value.copy(error = "MIDI send failed: ${exception.message}")
            false
        } catch (exception: IllegalStateException) {
            mutableState.value = mutableState.value.copy(error = "MIDI connection is no longer available")
            false
        }
    }
}
