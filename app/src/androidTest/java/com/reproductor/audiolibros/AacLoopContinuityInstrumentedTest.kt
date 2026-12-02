package com.reproductor.audiolibros

import android.content.Context
import android.media.AudioFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class AacLoopContinuityInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun shortLastPacketMatchesNormallyPaddedFileAtThreeRealAudioTrackBoundaries() {
        val stock = DefaultExtractorsFactory()
        val production = LocalPlaybackExtractorsFactory(instrumentation.targetContext)
        // Both containers carry the exact same 45 AAC packets. Their timing tables
        // describe the same one-second edit in two ways (see fixtures' README).
        val before = play("short-final-packet", stock)
        val after = play("short-final-packet", production)
        val reference = play("full-final-packet", stock)
        val control = play("full-final-packet", production)
        assertEquals(listOf(45_056, 45_056, 45_056), loopPeriods(before))
        for (recording in listOf(after, reference, control)) {
            assertEquals(listOf(44_100, 44_100, 44_100), loopPeriods(recording))
            // Compare a complete repeat, including both edges, against the
            // normal AAC path. Allow small decoder rounding differences.
            var error = 0.0
            var energy = 0.0
            for (i in 2 * 44_100 until 4 * 44_100) {
                val difference = (reference[i] - recording[i]).toDouble()
                error += difference * difference
                energy += reference[i].toDouble() * reference[i]
            }
            assertTrue("A complete decoded repeat diverged: error/energy=${error / energy}", error < energy * 1e-6)
        }
    }

    private fun play(name: String, factory: ExtractorsFactory): ShortArray {
        val bytes = ByteArrayOutputStream()
        val finished = CountDownLatch(1)
        val repeats = AtomicInteger()
        val failure = AtomicReference<PlaybackException>()
        val context = instrumentation.targetContext
        val renderers = object : ContinuousAudioRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioTrackBufferSizeProvider(continuousPcmBufferSizeProvider())
                .setAudioTrackProvider { config, attributes, id, _ ->
                    check(config.encoding == C.ENCODING_PCM_16BIT && config.sampleRate == 44_100)
                    check(config.channelConfig == AudioFormat.CHANNEL_OUT_STEREO)
                    FloatGaplessAudioSinkInstrumentedTest.RecordingAudioTrack(config, attributes, id, bytes)
                }.build()
        }
        val file = File.createTempFile("aac-loop-", ".m4a", context.cacheDir)
        instrumentation.context.assets.open("aac-gapless/$name.m4a").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        lateinit var player: ExoPlayer
        instrumentation.runOnMainSync {
            val sources = DefaultMediaSourceFactory(DefaultDataSource.Factory(context), factory)
            player = ExoPlayer.Builder(context, renderers, sources).build()
            player.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT && repeats.incrementAndGet() == 4) {
                        finished.countDown()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    failure.set(error)
                    finished.countDown()
                }
            })
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            player.prepare()
            player.play()
        }
        try {
            assertTrue("Playback timed out for $name", finished.await(25, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { player.release() }
            file.delete()
        }
        assertNull(failure.get()?.stackTraceToString(), failure.get())
        val pcm = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.nativeOrder()).asShortBuffer()
        return ShortArray(pcm.remaining()).also { pcm.get(it) }
    }

    /** Locate the same interior waveform in each repeat. Frame indexes count stereo pairs. */
    private fun loopPeriods(samples: ShortArray): List<Int> {
        val anchor = 14_000
        val window = 512
        var anchorEnergy = 0.0
        for (i in 0 until window) {
            val sample = samples[2 * (anchor + i)].toDouble()
            anchorEnergy += sample * sample
        }
        val periods = mutableListOf<Int>()
        var last = anchor
        repeat(3) {
            var bestPosition = -1
            var bestScore = 0.0
            for (position in last + 44_000..last + 45_100) {
                var dot = 0.0
                var energy = 0.0
                for (i in 0 until window) {
                    val sample = samples[2 * (position + i)].toDouble()
                    dot += samples[2 * (anchor + i)] * sample
                    energy += sample * sample
                }
                val score = dot / sqrt(anchorEnergy * energy)
                if (score > bestScore) {
                    bestScore = score
                    bestPosition = position
                }
            }
            assertTrue("Couldn't identify the waveform in repeat; correlation=$bestScore", bestScore > 0.995)
            periods.add(bestPosition - last)
            last = bestPosition
        }
        return periods
    }
}
