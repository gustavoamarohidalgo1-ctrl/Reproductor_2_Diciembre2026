package com.reproductor.audiolibros

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class AacTimingExtractionInstrumentedTest {
    @Test
    fun changesOnlyPaddingAndPreservesReadCountAndSeekMap() {
        val original = asset("aac-gapless/short-final-packet.m4a")
        val before = extract(original, Mp4Extractor())
        val after = extract(original, GaplessAacMp4Extractor(Mp4Extractor()))
        assertEquals(0, before.formats.single().encoderPadding)
        assertEquals(956, after.formats.single().encoderPadding)
        assertEquals(before.copy(formats = before.formats.map { it.buildUpon().setEncoderPadding(956).build() }), after)

        val controls = listOf(
            asset("audio-with-video.m4a"),
            asset("aac-gapless/full-final-packet.m4a"),
            edited(original, "mdhd", 24, 45_125), // timing table and media duration disagree
            edited(original, "mvhd", 20, 44_101), // different movie time base
            edited(original, "tkhd", 28, 44_101), // track and edit durations disagree
            edited(original, "elst", 20, 1023),   // different encoder priming
            edited(original, "elst", 4, 0x66726565) // 'free' box instead of an edit list
        )
        for ((index, bytes) in controls.withIndex()) {
            assertEquals("Control $index", extract(bytes, Mp4Extractor()),
                extract(bytes, GaplessAacMp4Extractor(Mp4Extractor())))
        }
    }

    private fun asset(name: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }

    // The named box occurs exactly once in this known fixture.
    private fun edited(source: ByteArray, box: String, offset: Int, word: Int): ByteArray {
        val name = box.toByteArray(Charsets.US_ASCII)
        val typeAt = (4..source.size - 4).single { i -> name.indices.all { source[i + it] == name[it] } }
        return source.copyOf().also { ByteBuffer.wrap(it).putInt(typeAt - 4 + offset, word) }
    }

    private data class Result(val formats: List<Format>, val seeks: List<SeekMap.SeekPoints>, val readBytes: Int)

    private fun extract(bytes: ByteArray, extractor: Extractor): Result {
        val formats = mutableListOf<Format>()
        lateinit var seekMap: SeekMap
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : ForwardingTrackOutput(DiscardingTrackOutput()) {
                override fun format(format: Format) { formats.add(format) }
            }
            override fun endTracks() {}
            override fun seekMap(map: SeekMap) { seekMap = map }
        })
        val next = PositionHolder()
        var result = Extractor.RESULT_SEEK
        lateinit var input: DefaultExtractorInput
        var readBytes = 0
        try {
            while (result != Extractor.RESULT_END_OF_INPUT) {
                if (result == Extractor.RESULT_SEEK) {
                    val position = next.position.toInt()
                    val stream = ByteArrayInputStream(bytes, position, bytes.size - position)
                    input = DefaultExtractorInput({ target, offset, length ->
                        stream.read(target, offset, length).also { if (it > 0) readBytes += it }
                    }, next.position, bytes.size.toLong())
                }
                result = extractor.read(input, next)
            }
            val seeks = listOf(0L, 100_000L, 500_000L, 999_999L).map { seekMap.getSeekPoints(it) }
            return Result(formats, seeks, readBytes)
        } finally {
            extractor.release()
        }
    }
}
