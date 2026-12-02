package com.reproductor.audiolibros

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat

/** The worker handles screen-off volume hints and polling. Each checkpoint takes a fresh sample under the same lock. */
internal class ScreenOffVolumeSampler(private val context: Context, private val audio: AudioManager) {
    private val power = context.getSystemService(PowerManager::class.java)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var tick: Runnable? = null
    private var receiver: BroadcastReceiver? = null
    private var due = 0L
    private var lastLevel: Int? = null
    private var lowVolumeReported = false
    private var burstUntil = 0L
    private var failures = 0
    @Volatile private var epoch = 0L

    @Synchronized fun start() {
        if (tick != null) return
        if (thread == null) {
            val worker = HandlerThread("ScreenOffVolume", Process.THREAD_PRIORITY_FOREGROUND)
            worker.start()
            thread = worker
            handler = Handler(worker.looper)
        }
        val generation = ++epoch
        tick = Runnable {
            synchronized(this) {
                if (generation == epoch && due != 0L && due <= SystemClock.uptimeMillis()) {
                    due = 0L
                    sample(generation)
                }
            }
        }
        val listener = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return
                synchronized(this@ScreenOffVolumeSampler) {
                    if (generation == epoch) onVolumeHint(intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1), false)
                }
            }
        }
        try {
            ContextCompat.registerReceiver(context, listener, IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                null, handler, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = listener
        } catch (error: RuntimeException) {
            Log.w("ScreenOffVolume", "No se pudo observar el volumen multimedia", error)
        }
        schedule(SystemClock.uptimeMillis())
    }

    @Synchronized fun onVolumeHint(level: Int, muted: Boolean) {
        if (tick == null) return
        lowVolumeReported = level in 0 until MusicVolumeFloor.MINIMUM_INDEX && (muted || level != lastLevel)
        if (!muted && level == lastLevel) return
        schedule(SystemClock.uptimeMillis())
    }

    @Synchronized fun checkpoint(): Int? {
        val pending = tick ?: return null
        handler?.removeCallbacks(pending)
        due = 0L
        return sample(epoch)
    }

    private fun sample(generation: Long): Int? {
        val reportedLow = lowVolumeReported
        lowVolumeReported = false
        var wrote = false
        val level = MusicVolumeFloor.enforceScreenOff(
            audio, reportedLow, onFloorWrite = { wrote = true },
            screenOffSessionActive = { generation == epoch && !power.isInteractive },
            generationActive = { generation == epoch }
        )
        val now = SystemClock.uptimeMillis()
        lastLevel = level
        if (wrote) burstUntil = now + BURST_DURATION_MS
        failures = if (wrote && level != null && level < MusicVolumeFloor.MINIMUM_INDEX) failures + 1 else 0
        if (level == null || level > MusicVolumeFloor.MINIMUM_INDEX + 1 ||
            (level < MusicVolumeFloor.MINIMUM_INDEX && (!wrote || failures > MAX_UNCONFIRMED_RETRIES))) return level
        val delay = when {
            now < burstUntil -> REPEAT_CHECK_MS
            level == MusicVolumeFloor.MINIMUM_INDEX -> AT_FLOOR_CHECK_MS
            else -> NEAR_FLOOR_CHECK_MS
        }
        schedule(now + delay)
        return level
    }

    private fun schedule(whenMs: Long) {
        val work = tick ?: return
        val target = handler ?: return
        if (due != 0L && due <= whenMs) return
        if (due != 0L) target.removeCallbacks(work)
        due = whenMs
        target.postAtTime(work, whenMs)
    }

    // Main-thread lifecycle only. Invalidate before waiting on a worker that may be reading AudioManager.
    fun stop() {
        if (tick == null) return
        ++epoch
        synchronized(this) {
            tick?.let { handler?.removeCallbacks(it) }
            tick = null
            receiver?.let(context::unregisterReceiver)
            receiver = null
            due = 0L
            lastLevel = null
            lowVolumeReported = false
            burstUntil = 0L
            failures = 0
        }
    }

    fun release() {
        stop()
        synchronized(this) {
            thread?.quitSafely()
            thread = null
            handler = null
        }
    }

    private companion object {
        const val AT_FLOOR_CHECK_MS = 18L
        const val NEAR_FLOOR_CHECK_MS = 45L
        const val REPEAT_CHECK_MS = 6L
        const val BURST_DURATION_MS = 1_000L
        const val MAX_UNCONFIRMED_RETRIES = 2
    }
}
