package com.reproductor.audiolibros

import android.content.ContentValues
import android.media.MediaFormat
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class LocalAudioReadAheadInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun watchdogCreditsOnlyNewSourceBytesFromTheSelectedLoad() {
        val file = DataSpec(Uri.parse("file:///current.mp3"))
        val other = DataSpec(Uri.parse("file:///next.mp3"))
        val progress = LocalReadProgress()
        progress.beginSelection(file.uri)
        val bytes = ByteArray(128 * 1024)
        val source = LocalAudioReadAheadDataSource(ByteArrayDataSource(bytes), progress)
        val output = ByteArray(32 * 1024)
        try {
            source.open(file)
            assertFalse(progress.pollAdvanced(file.uri))
            source.read(output, 0, 1)
            assertTrue(progress.pollAdvanced(file.uri))
            source.read(output, 0, 1) // Served from the same read-ahead window.
            assertFalse(progress.pollAdvanced(file.uri))
            source.close()

            source.open(file)
            source.read(output, 0, output.size) // A retry rereads exactly the same range.
            assertFalse(progress.pollAdvanced(file.uri))
            source.read(output, 0, output.size)
            assertTrue(progress.pollAdvanced(file.uri))

            progress.onSeekStarted(AnalyticsListener.EventTime(
                0, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, C.TIME_UNSET
            ))
            source.read(output, 0, output.size)
            assertFalse(progress.pollAdvanced(file.uri))
            source.close()

            source.open(other) // Concurrent prefetch must not protect the current track.
            source.read(output, 0, output.size)
            assertFalse(progress.pollAdvanced(file.uri))
            source.close()

            // A new loader may open during the seek before the discontinuity callback.
            source.open(file.subrange(4, 8))
            progress.selectIfUnset(file.uri) // The later callback must retain that loader's generation.
            assertFalse(progress.pollAdvanced(file.uri))
            assertEquals(8, source.read(output, 0, output.size))
            assertFalse(progress.pollAdvanced(other.uri))
            assertTrue(progress.pollAdvanced(file.uri))
            assertEquals(C.RESULT_END_OF_INPUT, source.read(output, 0, output.size))
            assertFalse(progress.pollAdvanced(file.uri))
        } finally {
            source.close()
        }
    }

    @Test fun mp3FileRequiresFewerSourceReadsWithIdenticalFrames() {
        val file = File.createTempFile("read-ahead-", ".mp3", context.cacheDir)
        try {
            instrumentation.context.assets.open("silence-320kbps.mp3").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            compareExtraction(Uri.fromFile(file))
        } finally {
            file.delete()
        }
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun mediaStoreMp3RequiresFewerSourceReadsWithIdenticalFrames() {
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "read-ahead-${System.nanoTime()}.mp3")
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
        try {
            instrumentation.context.assets.open("silence-320kbps.mp3").use { input ->
                checkNotNull(resolver.openOutputStream(uri)).use { input.copyTo(it) }
            }
            compareExtraction(uri)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test fun closeAndReopenDiscardsUnreadBytesAndHonorsRangeAndEof() {
        val bytes = ByteArray(90_000) { (it % 251).toByte() }
        val spec = DataSpec.Builder().setUri("file:///fixture").build()
        val source = LocalAudioReadAheadDataSource(ByteArrayDataSource(bytes))
        val output = ByteArray(40_000)
        assertEquals(bytes.size.toLong(), source.open(spec))
        try {
            // A large first read should pass straight through. The following tiny read
            // leaves unread data in the window when we close and seek backwards.
            assertEquals(output.size, source.read(output, 0, output.size))
            assertArrayEquals(bytes.copyOf(output.size), output)
            assertEquals(1, source.read(output, 0, 1))
        } finally {
            source.close()
        }
        assertEquals(17L, source.open(spec.subrange(101, 17)))
        try {
            assertEquals(17, source.read(output, 3, 32))
            assertArrayEquals(bytes.copyOfRange(101, 118), output.copyOfRange(3, 20))
            assertEquals(0, source.read(output, 1, 0))
            assertEquals(C.RESULT_END_OF_INPUT, source.read(output, 0, 1))
        } finally {
            source.close()
        }
        try {
            source.open(spec.subrange(bytes.size + 1L))
            fail("Expected out-of-range open to fail")
        } catch (expected: IOException) {
            assertTrue(androidx.media3.datasource.DataSourceException.isCausedByPositionOutOfRange(expected))
        } finally {
            source.close()
        }
        assertEquals(1L, source.open(spec.subrange(bytes.lastIndex.toLong())))
        try {
            assertEquals(1, source.read(output, 0, 8))
            assertEquals(bytes.last(), output.first())
        } finally {
            source.close()
        }
    }

    @Test fun otherContentProvidersAndApkAssetsReceiveTheOriginalReadSize() {
        for (uri in listOf("content://example.documents/book", "file:///android_asset/book", "data:audio/mpeg,test")) {
            val upstream = ByteArrayDataSource(ByteArray(80))
            var requested = 0
            val probe = object : DataSource by upstream {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    requested = length
                    return upstream.read(buffer, offset, length)
                }
            }
            val source = LocalAudioReadAheadDataSource(probe)
            try {
                source.open(DataSpec(Uri.parse(uri)))
                assertEquals(3, source.read(ByteArray(7), 4, 3))
                assertEquals(uri, 3, requested)
            } finally {
                source.close()
            }
        }
    }

    private data class Extraction(
        val reads: Int, val sourceBytes: Long, val digest: ByteArray,
        val frames: List<Triple<Long, Int, Int>>, val sampleRate: Int, val channels: Int
    )

    private fun compareExtraction(uri: Uri) {
        val baseline = extract(uri, readAhead = false)
        val buffered = extract(uri, readAhead = true)
        Log.i("AudioReadAhead", "scheme=${uri.scheme} frames=${buffered.frames.size} bytes=${buffered.sourceBytes} " +
            "upstreamReadsBefore=${baseline.reads} upstreamReadsAfter=${buffered.reads}")
        assertTrue(baseline.frames.size > 400)
        assertEquals(baseline.sourceBytes, buffered.sourceBytes)
        assertEquals(baseline.frames, buffered.frames)
        assertEquals(baseline.channels, buffered.channels)
        assertEquals(baseline.sampleRate, buffered.sampleRate)
        assertArrayEquals(baseline.digest, buffered.digest)
        assertTrue("Expected at least four times fewer upstream reads", buffered.reads * 4 < baseline.reads)
    }

    private fun extract(uri: Uri, readAhead: Boolean): Extraction {
        val upstreamFactory = DefaultDataSource.Factory(context)
        var reads = 0
        var sourceBytes = 0L
        val factory = DataSource.Factory {
            val upstream = upstreamFactory.createDataSource()
            val counted = object : DataSource by upstream {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    reads++
                    val count = upstream.read(buffer, offset, length)
                    if (count > 0) sourceBytes += count
                    return count
                }
            }
            if (readAhead) LocalAudioReadAheadDataSource(counted) else counted
        }
        val extractor = MediaExtractorCompat(DefaultExtractorsFactory(), factory)
        try {
            extractor.setDataSource(uri, 0L)
            val format = extractor.getTrackFormat(0)
            assertEquals("audio/mpeg", format.getString(MediaFormat.KEY_MIME))
            extractor.selectTrack(0)
            val digest = MessageDigest.getInstance("SHA-256")
            val sample = ByteBuffer.allocate(8 * 1024)
            val frames = mutableListOf<Triple<Long, Int, Int>>()
            do {
                sample.clear()
                val size = extractor.readSampleData(sample, 0)
                if (size < 0) break
                assertEquals(size, sample.remaining())
                digest.update(sample)
                frames += Triple(extractor.sampleTime, size, extractor.sampleFlags)
            } while (extractor.advance())
            return Extraction(reads, sourceBytes, digest.digest(), frames,
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        } finally {
            extractor.release()
        }
    }
}
