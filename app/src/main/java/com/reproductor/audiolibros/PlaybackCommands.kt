package com.reproductor.audiolibros

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.session.SessionCommand

/** Private session messages exchanged by the player window and the playback service. */
internal object PlaybackCommands {
    const val EXTRA_QUEUE_REVISION = "com.reproductor.audiolibros.QUEUE_REVISION"
    val reportWindowFocus = SessionCommand("com.reproductor.audiolibros.REPORT_WINDOW_FOCUS", Bundle.EMPTY)
    const val ARG_WINDOW_FOCUSED = "windowFocused"
    fun attachQueueRevision(items: List<MediaItem>, revision: String): List<MediaItem> {
        if (items.isEmpty()) return items
        val first = items.first()
        val extras = Bundle(first.mediaMetadata.extras ?: Bundle.EMPTY).apply {
            putString(EXTRA_QUEUE_REVISION, revision)
        }
        return items.toMutableList().apply {
            this[0] = first.buildUpon().setMediaMetadata(
                first.mediaMetadata.buildUpon().setExtras(extras).build()
            ).build()
        }
    }

}
