package com.reproductor.audiolibros

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ConstantBitrateSeekMap
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.MpegAudioUtil
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class Mp3IndexInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val selected = LocalPlaybackExtractorsFactory(context)

    @Test fun lateBitrateChangeSeeksToTheActualFrameAndRetainsSequentialAudio() {
        // First minute is CBR, second minute has six times the bitrate. Frame numbers in the
        // payload independently identify each delivered packet, even if its reported PTS is wrong.
        val bytes = book(variable = true)
        val file = File.createTempFile("seek-", ".mp3", context.cacheDir)
        try {
            file.writeBytes(bytes)
            val uri = Uri.fromFile(file)
            val before = extract(DefaultExtractorsFactory(), uri, bytes)
            val after = extract(selected, uri, bytes)
            assertEquals(before.sequential, after.sequential)
            assertEquals((0 until FRAME_COUNT).toList(), after.sequential)
            val beforeUs = timeOf(before.positions.first())
            val afterUs = timeOf(after.positions.first())
            Log.i("AudioMp3Seek", "targetUs=90000000 actualBeforeUs=$beforeUs actualAfterUs=$afterUs")
            assertTrue(abs(beforeUs - 90_000_000L) > 10_000_000L)
            assertTrue(abs(afterUs - 90_000_000L) < 27_000L)
            assertTrue(abs(timeOf(after.positions.last()) - 10_000_000L) < 27_000L)
        } finally {
            file.delete()
        }
    }

    @Test fun paddedCbrAndVbrWithXingKeepNativeSeekingAndProbesStayBounded() {
        fun decision(bytes: ByteArray): Boolean {
            var inspected = 0
            val result = Mp3IndexProbe.shouldIndex(bytes.size.toLong()) { position, buffer ->
                bytes.copyInto(buffer, 0, position.toInt(), position.toInt() + buffer.size)
                inspected += buffer.size
                true
            }
            assertTrue(inspected <= 10 + 16 * 1024 + 3 * 8 * 1024)
            return result
        }
        assertFalse(decision(book(variable = false)))
        val variable = book(variable = true)
        assertTrue(decision(variable))
        val xing = frame(9, false, 0)
        ByteBuffer.wrap(xing).apply {
            position(36)
            putInt(0x58696e67) // Xing
            putInt(7) // Frames, bytes and table of contents.
            putInt(FRAME_COUNT)
            putInt(xing.size + variable.size)
            repeat(100) { put((it * 256 / 100).toByte()) }
        }
        assertFalse(decision(xing + variable))
        assertFalse(decision(byteArrayOf(0x49, 0x44, 0x33) + ByteArray(99_997)))
        assertFalse(Mp3IndexProbe.shouldIndex(9L * 1024 * 1024) { _, _ -> error("unexpected probe") })
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun mediaStoreNumericUriSelectsTheIndexAndRechecksReplacedContent() {
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "mp3-seek-${System.nanoTime()}.mp3")
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
        try {
            assertNotNull(uri.lastPathSegment?.toLongOrNull())
            fun writeAndOpen(bytes: ByteArray): Observed {
                checkNotNull(resolver.openOutputStream(uri, "rwt")).use { it.write(bytes) }
                val reopened = checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
                return extract(selected, uri, reopened)
            }
            val vbr = writeAndOpen(book(variable = true))
            assertFalse(vbr.nativeCbr)
            assertTrue(abs(timeOf(vbr.positions.first()) - 90_000_000L) < 27_000L)
            assertTrue(writeAndOpen(book(variable = false)).nativeCbr)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private data class Observed(val positions: List<Int>, val sequential: List<Int>, val nativeCbr: Boolean)

    private fun extract(factory: ExtractorsFactory, uri: Uri, bytes: ByteArray): Observed {
        fun open(position: Long): DefaultExtractorInput {
            val start = position.toInt()
            val source = ByteArrayInputStream(bytes, start, bytes.size - start)
            // Exercise partial reads from the data source too.
            return DefaultExtractorInput({ target, offset, size ->
                source.read(target, offset, minOf(97, size))
            }, position, bytes.size.toLong())
        }
        val extractor = factory.createExtractors(uri, emptyMap()).filterIsInstance<Mp3Extractor>().single()
        try {
            val output = Output()
            val holder = PositionHolder()
            var input = open(0)
            assertTrue(extractor.sniff(input))
            input.resetPeekPosition()
            extractor.init(output)
            fun read(): Boolean {
                val result = extractor.read(input, holder)
                if (result == Extractor.RESULT_SEEK) input = open(holder.position)
                return result != Extractor.RESULT_END_OF_INPUT
            }
            while (output.map == null) assertTrue(read())
            val nativeCbr = output.map is ConstantBitrateSeekMap
            fun seek(us: Long) {
                val point = checkNotNull(output.map).getSeekPoints(us).first
                extractor.seek(point.position, us)
                input = open(point.position)
                output.pts = -1
                output.frameStart = -1
            }
            fun number(): Int = ByteBuffer.wrap(bytes, output.lastStart.toInt() + 4, 4).int
            val positions = listOf(90_000_000L, 10_000_000L).map { target ->
                seek(target)
                while (output.pts < target) assertTrue(read())
                number()
            }
            seek(0)
            val sequential = mutableListOf<Int>()
            while (read()) {
                if (output.pts >= 0) {
                    sequential.add(number())
                    output.pts = -1
                }
            }
            return Observed(positions, sequential, nativeCbr)
        } finally {
            extractor.release()
        }
    }

    private class Output : ExtractorOutput, TrackOutput {
        private val discard = DiscardingTrackOutput()
        var map: SeekMap? = null
        var pts = -1L
        var frameStart = -1L
        var lastStart = -1L
        override fun endTracks() = Unit
        override fun track(id: Int, type: Int): TrackOutput = this
        override fun seekMap(seekMap: SeekMap) { map = seekMap }
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            if (frameStart < 0) frameStart = (input as ExtractorInput).position
            return discard.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            discard.sampleData(data, length, sampleDataPart)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            lastStart = frameStart
            frameStart = -1
            pts = timeUs
        }
    }

    private fun book(variable: Boolean): ByteArray = ByteArrayOutputStream().use { output ->
        repeat(FRAME_COUNT) { index ->
            val rate = if (variable && index >= FRAME_COUNT / 2) 11 else 1
            output.write(frame(rate, index % 2 == 0, index))
        }
        output.toByteArray()
    }

    private fun frame(rateIndex: Int, padding: Boolean, number: Int): ByteArray {
        val header = 0xfffb0000.toInt() or (rateIndex shl 12) or (if (padding) 512 else 0)
        return ByteArray(MpegAudioUtil.getFrameSize(header)).also {
            ByteBuffer.wrap(it).putInt(header).putInt(number)
        }
    }

    private fun timeOf(frame: Int): Long = frame * 1_152_000_000L / 44_100

    private companion object { const val FRAME_COUNT = 4_600 }
}
