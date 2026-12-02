package com.reproductor.audiolibros

import android.media.AudioManager
import android.util.Log

internal object MusicVolumeFloor {
    const val MINIMUM_INDEX = 4
    private const val STREAM = AudioManager.STREAM_MUSIC
    private const val TAG = "MusicVolumeFloor"

    private fun canAdjust(audio: AudioManager): Boolean =
        !audio.isVolumeFixed && audio.mode == AudioManager.MODE_NORMAL

    fun shouldBlockVolumeDown(audio: AudioManager): Boolean = try {
        audio.getStreamVolume(STREAM) in 0..MINIMUM_INDEX && canAdjust(audio)
    } catch (error: RuntimeException) {
        Log.w(TAG, "No se pudo consultar el volumen multimedia", error)
        false
    }

    /** Read the active output, correct a low level, and return the observed index for persistence. */
    fun enforce(
        audio: AudioManager, onFloorWrite: () -> Unit,
        reportedLow: Boolean = false
    ): Int? {
        return try {
            val current = if (reportedLow) null else audio.getStreamVolume(STREAM)
            if (current != null && current !in 0 until MINIMUM_INDEX) return current.takeIf { it >= 0 }
            if (!canAdjust(audio)) return current ?: audio.getStreamVolume(STREAM).takeIf { it >= 0 }
            correctActiveOutput(audio, onFloorWrite)
        } catch (error: RuntimeException) {
            Log.w(TAG, "No se pudo aplicar el mínimo de volumen multimedia", error)
            null
        }
    }

    /** A reported low index can replace the polling read. Always re-read immediately before correcting. */
    fun enforceScreenOff(
        audio: AudioManager,
        lowVolumeReported: Boolean,
        onFloorWrite: () -> Unit,
        screenOffSessionActive: () -> Boolean,
        generationActive: () -> Boolean
    ): Int? {
        return try {
            val current = if (lowVolumeReported) null else audio.getStreamVolume(STREAM)
            if (current != null && current !in 0 until MINIMUM_INDEX) return current.takeIf { it >= 0 }
            if (!canAdjust(audio)) return current ?: audio.getStreamVolume(STREAM).takeIf { it >= 0 }
            correctActiveOutput(audio, onFloorWrite, screenOffSessionActive, generationActive)
        } catch (error: RuntimeException) {
            Log.w(TAG, "No se pudo aplicar el mínimo de volumen multimedia", error)
            null
        }
    }

    private fun correctActiveOutput(
        audio: AudioManager,
        onFloorWrite: () -> Unit,
        beforeFinalRead: () -> Boolean = { true },
        allowWrite: () -> Boolean = { true }
    ): Int? {
        val floor = minOf(MINIMUM_INDEX, audio.getStreamMaxVolume(STREAM))
        if (!beforeFinalRead()) return null
        // Complete all other system calls before this read so a manual raise during them is respected.
        val latest = audio.getStreamVolume(STREAM)
        if (latest !in 0 until floor) return latest.takeIf { it >= 0 }
        if (!allowWrite()) return null
        audio.setStreamVolume(STREAM, floor, 0)
        if (floor == MINIMUM_INDEX) onFloorWrite()
        return audio.getStreamVolume(STREAM).takeIf { it >= 0 }
    }
}
