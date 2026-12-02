package com.reproductor.audiolibros

import android.net.Uri
import android.os.HandlerThread
import android.os.Process
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class AudioCodecSchedulingInstrumentedTest {
    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun playingMp3UsesForegroundPriorityForBothAsynchronousCodecWorkers() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("codec-scheduling-", ".mp3", context.cacheDir)
        val workerNames = setOf("ExoPlayer:MediaCodecAsyncAdapter:Audio", "ExoPlayer:MediaCodecQueueingThread:Audio")
        val existingThreads = Thread.getAllStackTraces().keys
        val advancing = CountDownLatch(1)
        val error = AtomicReference<PlaybackException>()
        var player: ExoPlayer? = null
        try {
            instrumentation.context.assets.open("silence-320kbps.mp3").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            instrumentation.runOnMainSync {
                val active = ExoPlayer.Builder(context, ContinuousAudioRenderersFactory(context)).build()
                player = active
                active.addAnalyticsListener(object : AnalyticsListener {
                    override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                        advancing.countDown()
                    }

                    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, playbackException: PlaybackException) {
                        error.set(playbackException)
                        advancing.countDown()
                    }
                })
                active.repeatMode = Player.REPEAT_MODE_ONE
                active.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                active.prepare()
                active.play()
            }
            assertTrue("MP3 output did not advance", advancing.await(15, TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError("MP3 playback failed", it) }
            val workers = Thread.getAllStackTraces().keys.filterIsInstance<HandlerThread>()
                .filter { it !in existingThreads && it.name in workerNames }
            assertEquals(workerNames, workers.map { it.name }.toSet())
            workers.forEach {
                assertEquals(it.name, Process.THREAD_PRIORITY_FOREGROUND, Process.getThreadPriority(it.threadId))
            }
        } finally {
            instrumentation.runOnMainSync { player?.release() }
            file.delete()
        }
    }
}
