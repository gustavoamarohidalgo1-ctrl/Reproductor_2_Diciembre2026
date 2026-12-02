package com.reproductor.audiolibros

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.container.Mp4Box
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.metadata.id3.CommentFrame
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.mp4.Mp4Extractor

/** Some M4As shorten the last packet's timestamp duration, but an AAC-LC decoder
 * still emits a full frame. Supply that exact remainder to Media3's gapless sink. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class GaplessAacMp4Extractor(delegate: Mp4Extractor) : ForwardingExtractor(delegate) {
    private var tables: AacTimingTables? = AacTimingTables()

    override fun init(output: ExtractorOutput) {
        super.init(object : ForwardingExtractorOutput(output) {
            override fun track(id: Int, type: Int): TrackOutput {
                val track = super.track(id, type)
                if (type != C.TRACK_TYPE_AUDIO) return track
                return object : ForwardingTrackOutput(track) {
                    override fun format(format: Format) {
                        super.format(tables?.applyTo(format) ?: format)
                    }
                }
            }

            override fun endTracks() {
                tables = null
                super.endTracks()
            }
        })
    }

    override fun seek(position: Long, timeUs: Long) {
        if (position == 0L) tables = AacTimingTables()
        super.seek(position, timeUs)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val timing = tables ?: return super.read(input, seekPosition)
        // Media3 reads 8-byte box headers and then complete leaf boxes into its
        // own arrays. Inspect only those reads. No extra I/O, seeks or copies.
        // A different read layout supplies insufficient evidence and falls back.
        val observer = object : ForwardingExtractorInput(input) {
            override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
                val read = super.readFully(target, offset, length, allowEndOfInput)
                if (read && offset == 0 && length == 8) timing.header(target, position)
                return read
            }

            override fun readFully(target: ByteArray, offset: Int, length: Int) {
                super.readFully(target, offset, length)
                if (offset == 8 && length == target.size - 8 && target.word(0) == target.size) {
                    timing.leaf(target, position)
                }
            }
        }
        return super.read(observer, seekPosition)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class AacTimingTables {
    private var moovStart = -1L
    private var moovEnd = -1L
    private var tracks = 0
    private var eligible = true
    private val seen = mutableSetOf<Int>()
    private var movieRate = 0
    private var movieDuration = 0
    private var trackDuration = 0
    private var mediaRate = 0
    private var mediaDuration = 0
    private var editDuration = 0
    private var editStart = 0
    private var completePackets = 0
    private var lastSamples = 0
    private var sizeCount = 0
    private var chunkSamples = 0
    private var singleChunk = false
    private var audioDescription = false

    fun header(bytes: ByteArray, payloadStart: Long) {
        when (bytes.word(4)) {
            Mp4Box.TYPE_moov -> {
                val size = bytes.word(0)
                if (moovStart >= 0 || size < 8) eligible = false
                moovStart = payloadStart
                moovEnd = payloadStart - 8 + size
            }
            Mp4Box.TYPE_trak -> if (payloadStart in moovStart..moovEnd) tracks++
            Mp4Box.TYPE_moof, Mp4Box.TYPE_mvex -> eligible = false
        }
    }

    fun leaf(box: ByteArray, end: Long) {
        if (!eligible || end - box.size < moovStart || end > moovEnd || box.size < 12) return
        val type = box.word(4)
        eligible = seen.add(type) && readTiming(type, box)
    }

    private fun readTiming(type: Int, box: ByteArray): Boolean {
        val versionFlags = box.word(8)
        return when (type) {
            Mp4Box.TYPE_mvhd, Mp4Box.TYPE_mdhd -> {
                if (versionFlags != 0 || box.size < 28) return false
                if (type == Mp4Box.TYPE_mvhd) {
                    movieRate = box.word(20)
                    movieDuration = box.word(24)
                } else {
                    mediaRate = box.word(20)
                    mediaDuration = box.word(24)
                }
                true
            }
            Mp4Box.TYPE_tkhd -> {
                if (box[8].toInt() != 0 || box.size < 32) return false
                trackDuration = box.word(28)
                true
            }
            Mp4Box.TYPE_elst -> {
                if (versionFlags != 0 || box.size != 28 || box.word(12) != 1 || box.word(24) != 0x10000) return false
                editDuration = box.word(16)
                editStart = box.word(20)
                true
            }
            Mp4Box.TYPE_stsd -> {
                audioDescription = versionFlags == 0 && box.size >= 24 && box.word(12) == 1 &&
                    box.word(16) == box.size - 16 && box.word(20) == Mp4Box.TYPE_mp4a
                audioDescription
            }
            Mp4Box.TYPE_stts -> {
                if (versionFlags != 0 || box.size != 32 || box.word(12) != 2 ||
                    box.word(20) != AAC_FRAME || box.word(24) != 1) return false
                completePackets = box.word(16)
                lastSamples = box.word(28)
                completePackets > 0 && lastSamples in 1 until AAC_FRAME
            }
            Mp4Box.TYPE_stsz -> {
                if (versionFlags != 0 || box.size < 20) return false
                sizeCount = box.word(16)
                sizeCount > 0 && box.word(12) == 0 && box.size.toLong() == 20L + 4L * sizeCount
            }
            Mp4Box.TYPE_stsc -> {
                if (versionFlags != 0 || box.size != 28 || box.word(12) != 1 ||
                    box.word(16) != 1 || box.word(24) != 1) return false
                chunkSamples = box.word(20)
                chunkSamples > 0
            }
            Mp4Box.TYPE_stco, Mp4Box.TYPE_co64 -> {
                val expectedSize = if (type == Mp4Box.TYPE_stco) 20 else 24
                if (singleChunk) return false
                singleChunk = versionFlags == 0 && box.size == expectedSize && box.word(12) == 1
                singleChunk
            }
            Mp4Box.TYPE_ctts, Mp4Box.TYPE_stss, Mp4Box.TYPE_stz2 -> false
            else -> true
        }
    }

    fun applyTo(format: Format): Format {
        if (!eligible || tracks != 1 || !audioDescription || !singleChunk ||
            format.sampleMimeType != MimeTypes.AUDIO_AAC || format.codecs != "mp4a.40.2" ||
            format.drmInitData != null || format.encoderPadding != 0 ||
            editStart != AAC_FRAME || format.encoderDelay != editStart ||
            movieRate != format.sampleRate || mediaRate != movieRate || editDuration <= 0 ||
            movieDuration != editDuration || trackDuration != editDuration ||
            editDuration.toLong() + editStart != mediaDuration.toLong() ||
            completePackets + 1L != sizeCount.toLong() || sizeCount != chunkSamples ||
            completePackets.toLong() * AAC_FRAME + lastSamples != mediaDuration.toLong() ||
            !hasStandardLcFrames(format)) return format
        if (hasGaplessTag(format.metadata)) return format
        return format.buildUpon().setEncoderPadding(AAC_FRAME - lastSamples).build()
    }

    // Explicit metadata, including an explicit zero or an unrecognized value,
    // takes precedence over a correction derived from the sample tables.
    private fun hasGaplessTag(metadata: Metadata?): Boolean {
        if (metadata == null) return false
        return (0 until metadata.length()).any { index ->
            when (val entry = metadata[index]) {
                is InternalFrame -> entry.description == "iTunSMPB"
                is CommentFrame -> entry.description == "iTunSMPB"
                is MdtaMetadataEntry -> entry.key.endsWith("iTunSMPB")
                else -> false
            }
        }
    }

    // Standard mono/stereo AudioSpecificConfig, frameLengthFlag = 0 (1024),
    // with either no extension or FFmpeg's explicit "SBR absent" extension.
    private fun hasStandardLcFrames(format: Format): Boolean {
        val asc = format.initializationData.singleOrNull() ?: return false
        if (asc.size != 2 && !(asc.size == 5 && asc[2] == 0x56.toByte() &&
                asc[3] == 0xe5.toByte() && asc[4].toInt() == 0)) return false
        val bits = ((asc[0].toInt() and 0xff) shl 8) or (asc[1].toInt() and 0xff)
        val rateIndex = (bits ushr 7) and 15
        return bits ushr 11 == 2 && bits and 7 == 0 && format.channelCount in 1..2 &&
            (bits ushr 3) and 15 == format.channelCount && SAMPLE_RATES.getOrNull(rateIndex) == format.sampleRate
    }

    companion object {
        private const val AAC_FRAME = 1024
        private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    }
}

private fun ByteArray.word(at: Int): Int =
    ((this[at].toInt() and 0xff) shl 24) or ((this[at + 1].toInt() and 0xff) shl 16) or
        ((this[at + 2].toInt() and 0xff) shl 8) or (this[at + 3].toInt() and 0xff)
