package com.reproductor.audiolibros

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import java.util.concurrent.atomic.AtomicLong

/** Shared between the playback service and the loader threads of a single player. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class LocalReadProgress : AnalyticsListener {
    internal class Selection(val uri: Uri) {
        private val furthest = AtomicLong(0L)
        private var observed = 0L

        fun record(endExclusive: Long) {
            var previous = furthest.get()
            while (endExclusive > previous && !furthest.compareAndSet(previous, endExclusive)) {
                previous = furthest.get()
            }
        }

        fun pollAdvanced(): Boolean {
            val position = furthest.get()
            val advanced = position > observed
            observed = position
            return advanced
        }
    }

    @Volatile private var selected: Selection? = null

    // beginSelection() and pollAdvanced() are called on the player's application thread.
    fun beginSelection(uri: Uri?) {
        selected = uri?.let { Selection(it) }
    }

    fun selectIfUnset(uri: Uri?) {
        if (selected == null) beginSelection(uri)
    }

    // Media3 1.8.1 sends this on the application thread before it queues the seek.
    // Waiting for the discontinuity event would invalidate a load opened by a fast loader.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onSeekStarted(eventTime: AnalyticsListener.EventTime) {
        beginSelection(selected?.uri)
    }

    // Bind at open: a late read from a cancelled load cannot update a newer selection.
    fun forOpen(uri: Uri): Selection? = selected?.takeIf { it.uri == uri }

    fun pollAdvanced(uri: Uri?): Boolean =
        selected?.takeIf { it.uri == uri }?.pollAdvanced() == true
}
