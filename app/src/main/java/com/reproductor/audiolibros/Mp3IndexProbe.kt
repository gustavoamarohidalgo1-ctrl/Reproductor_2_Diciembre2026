package com.reproductor.audiolibros

import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ConstantBitrateSeekMap
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.MpegAudioUtil
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import java.io.ByteArrayInputStream

/** Selects the frame index only when independent frames contradict Media3's CBR approximation. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object Mp3IndexProbe {
    private const val PREFIX_BYTES = 16 * 1024
    private const val WINDOW_BYTES = 8 * 1024
    // Media3 may scan up to the requested time for a cold seek. Bound that work for saved bookmarks.
    private const val MAX_INDEXED_FILE_BYTES = 8L * 1024 * 1024
    private const val HEADER_MASK = 0xFFFE0C00.toInt() // Sync, MPEG version, layer and sample rate.

    fun shouldIndex(length: Long, readAt: (Long, ByteArray) -> Boolean): Boolean {
        if (length !in 4L * PREFIX_BYTES..MAX_INDEXED_FILE_BYTES) return false
        val lead = ByteArray(10)
        if (!readAt(0, lead)) return false
        if (!isId3(lead, 0) && !isLayer3(header(lead, 0))) return false
        val prefix = ByteArray(PREFIX_BYTES)
        if (!readAt(0, prefix)) return false
        val first = firstAudioOffset(prefix) ?: return false
        val firstHeader = header(prefix, first)
        if (!isLayer3(firstHeader)) return false
        val signature = firstHeader and HEADER_MASK
        var rates = frameRates(prefix, first, signature)
        if (rates == 0) return false
        val window = ByteArray(WINDOW_BYTES)
        for (quarter in 1..3) {
            if (Integer.bitCount(rates) > 1) break
            if (!readAt(length / 4 * quarter, window)) continue
            for (offset in 0..window.size - 4) {
                if (window[offset] != (-1).toByte()) continue
                val other = frameRates(window, offset, signature)
                if (other != 0) {
                    rates = rates or other
                    break
                }
            }
        }
        if (Integer.bitCount(rates) < 2) return false

        // Ask the stock extractor which map it would publish, including ID3 MLLT and Xing/VBRI.
        // The private prefix is bounded, while the input length describes the actual media.
        val stock = Mp3Extractor()
        var usesConstantBitrate = false
        val discard = DiscardingTrackOutput()
        stock.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = discard
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) {
                usesConstantBitrate = seekMap is ConstantBitrateSeekMap
            }
        })
        try {
            val stream = ByteArrayInputStream(prefix)
            stock.read(DefaultExtractorInput(stream::read, 0, length), PositionHolder())
        } finally {
            stock.release()
        }
        return usesConstantBitrate
    }

    private fun firstAudioOffset(bytes: ByteArray): Int? {
        var offset = 0
        while (isId3(bytes, offset)) {
            if (offset + 10 > bytes.size) return null
            var size = 0
            for (i in offset + 6..offset + 9) {
                val part = bytes[i].toInt()
                if (part < 0) return null
                size = (size shl 7) or part
            }
            if (size > bytes.size - offset - 10) return null
            offset += 10 + size
        }
        return offset.takeIf { it <= bytes.size - 4 }
    }

    private fun isId3(bytes: ByteArray, offset: Int): Boolean =
        offset + 3 <= bytes.size && bytes[offset] == 0x49.toByte() &&
            bytes[offset + 1] == 0x44.toByte() && bytes[offset + 2] == 0x33.toByte()

    private fun isLayer3(header: Int): Boolean =
        (header ushr 17 and 3) == 1 && MpegAudioUtil.getFrameSize(header) > 0

    // A rate counts only after four contiguous, complete frames match the original stream.
    // MPEG padding changes the frame size at constant bitrate and must not select the index.
    private fun frameRates(bytes: ByteArray, start: Int, signature: Int): Int {
        var offset = start
        var frames = 0
        var rates = 0
        while (offset <= bytes.size - 4) {
            val value = header(bytes, offset)
            if (value and HEADER_MASK != signature) break
            val size = MpegAudioUtil.getFrameSize(value)
            if (size <= 0 || size > bytes.size - offset) break
            rates = rates or (1 shl (value ushr 12 and 15))
            frames++
            offset += size
        }
        return if (frames >= 4) rates else 0
    }

    private fun header(bytes: ByteArray, p: Int): Int =
        (bytes[p].toInt() shl 24) or ((bytes[p + 1].toInt() and 255) shl 16) or
            ((bytes[p + 2].toInt() and 255) shl 8) or (bytes[p + 3].toInt() and 255)
}
