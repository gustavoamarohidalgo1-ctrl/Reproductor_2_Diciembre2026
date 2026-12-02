package com.reproductor.audiolibros

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat

/** Checks media volume when the player's own window cannot handle volume keys. */
internal class ScreenOffVolumeGuard(
    private val context: Context,
    private val handler: Handler,
    private val audio: AudioManager,
    private val isPlaying: () -> Boolean
) {
    private val offSampler = ScreenOffVolumeSampler(context, audio)
    private var registered = false
    private var screenOff = false
    private var playerWindowFocused = false
    private val needsChecks get() = registered && (screenOff || !playerWindowFocused)
    private var nextCheckAt = 0L
    private var fastUntil = 0L

    private var lastObservedLevel: Int? = null
    private var requestedFloor = false
    private var unconfirmedRetries = 0
    private val onFloorWrite: () -> Unit = { requestedFloor = true }
    private val check = Runnable {
        nextCheckAt = 0L
        if (needsChecks && isPlaying()) checkVolume()
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == VOLUME_CHANGED_ACTION) {
                if (!screenOff && needsChecks && isPlaying() &&
                    intent.getIntExtra(EXTRA_STREAM, -1) == AudioManager.STREAM_MUSIC) {
                    onBackgroundVolumeHint(intent.getIntExtra(EXTRA_VOLUME, -1))
                }
                return
            }
            val off = !context.getSystemService(PowerManager::class.java).isInteractive
            if (off != screenOff) stopChecks()
            screenOff = off
            updateChecks()
        }
    }

    fun setPlayerWindowFocused(focused: Boolean) {
        if (playerWindowFocused == focused) return
        playerWindowFocused = focused
        if (!screenOff) updateChecks()
    }

    private fun updateChecks() {
        if (needsChecks && isPlaying()) checkVolume() else stopChecks()
    }

    fun start() {
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(VOLUME_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(context, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
            screenOff = !context.getSystemService(PowerManager::class.java).isInteractive
        } catch (error: RuntimeException) {
            // The player's volume callbacks and checkpoint heartbeat still protect playback.
            Log.w("ScreenOffVolumeGuard", "No se pudo observar el estado de la pantalla", error)
        }
    }

    fun onDeviceVolumeChanged(volume: Int, muted: Boolean) {
        if (!isPlaying()) return
        if (screenOff) {
            offSampler.start()
            offSampler.onVolumeHint(volume, muted)
            return
        }
        if (needsChecks && !muted) {
            onBackgroundVolumeHint(volume)
            return
        }
        if (muted || volume < MusicVolumeFloor.MINIMUM_INDEX ||
            (needsChecks && (volume <= NEAR_FLOOR || nextCheckAt != 0L))) {
            checkVolume()
        }
    }

    private fun onBackgroundVolumeHint(volume: Int) {
        if (volume < 0) return
        if (volume < MusicVolumeFloor.MINIMUM_INDEX) {
            checkVolume(reportedLow = true)
        } else if (volume <= NEAR_FLOOR && volume != lastObservedLevel) {
            scheduleAt(SystemClock.uptimeMillis())
        }
    }

    /** Persist only a confirmed level, even when a correction overlaps a checkpoint. */
    fun enforce(): Int? = checkVolume(readForCheckpoint = true)

    private fun checkVolume(readForCheckpoint: Boolean = false, reportedLow: Boolean = false): Int? {
        if (screenOff) {
            offSampler.start()
            return if (readForCheckpoint) offSampler.checkpoint() else null
        }
        if (!isPlaying()) return null
        requestedFloor = false
        val level = MusicVolumeFloor.enforce(audio, onFloorWrite, reportedLow)
        val now = SystemClock.uptimeMillis()
        lastObservedLevel = level
        // A held key can win the race between writing the floor and checking the result.
        // Allow two short retries, but do not keep trying an ineffective write indefinitely.
        val retryLow = requestedFloor && level != null && level in 0 until MusicVolumeFloor.MINIMUM_INDEX &&
            unconfirmedRetries < MAX_UNCONFIRMED_RETRIES
        if (!needsChecks || level == null || (level < MusicVolumeFloor.MINIMUM_INDEX && !retryLow)) {
            stopChecks()
        } else {
            unconfirmedRetries = if (retryLow) unconfirmedRetries + 1 else 0
            if (requestedFloor) fastUntil = now + BURST_DURATION_MS
            val delay = when {
                // Keep watching a descent from a higher starting level on Home or in another app.
                level > NEAR_FLOOR -> BACKGROUND_HIGH_CHECK_MS
                now < fastUntil -> REPEAT_CHECK_MS
                level == MusicVolumeFloor.MINIMUM_INDEX -> BACKGROUND_FLOOR_CHECK_MS
                else -> BACKGROUND_NEAR_CHECK_MS
            }
            scheduleAt(now + delay)
        }
        return level
    }

    private fun scheduleAt(due: Long) {
        if (nextCheckAt == 0L || due < nextCheckAt) {
            if (nextCheckAt != 0L) handler.removeCallbacks(check)
            nextCheckAt = due
            handler.postAtTime(check, due)
        }
    }

    fun stopChecks() {
        offSampler.stop()
        lastObservedLevel = null
        if (nextCheckAt != 0L) handler.removeCallbacks(check)
        nextCheckAt = 0L
        fastUntil = 0L
        unconfirmedRetries = 0
    }

    fun release() {
        stopChecks()
        offSampler.release()
        if (registered) context.unregisterReceiver(screenReceiver)
    }

    private companion object {
        const val NEAR_FLOOR = MusicVolumeFloor.MINIMUM_INDEX + 1
        const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        const val EXTRA_VOLUME = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        const val BACKGROUND_FLOOR_CHECK_MS = 18L
        const val BACKGROUND_NEAR_CHECK_MS = 55L
        const val BACKGROUND_HIGH_CHECK_MS = 240L
        const val MAX_UNCONFIRMED_RETRIES = 2
        const val REPEAT_CHECK_MS = 8L
        const val BURST_DURATION_MS = 1_000L
    }
}
