package com.reproductor.audiolibros

import android.content.Context
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter

@androidx.annotation.OptIn(UnstableApi::class)
internal open class ContinuousAudioRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    private val audioCodecs = DefaultMediaCodecAdapterFactory(
        context,
        { codecThread("ExoPlayer:MediaCodecAsyncAdapter:Audio") },
        { codecThread("ExoPlayer:MediaCodecQueueingThread:Audio") }
    )
    private val defaultCodecs = super.getCodecAdapterFactory()
    private val codecs = MediaCodecAdapter.Factory { configuration ->
        val factory = if (MimeTypes.isAudio(configuration.format.sampleMimeType)) audioCodecs else defaultCodecs
        factory.createAdapter(configuration)
    }

    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory = codecs

    // Media3 requests these workers only when its normal device policy selects an
    // asynchronous codec. Keep them below ExoPlayer:Playback and the system mixer.
    private fun codecThread(name: String): HandlerThread = object : HandlerThread(name) {
        override fun onLooperPrepared() {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND)
            } catch (denied: SecurityException) {
                Log.i("AudioCodec", "Using default thread priority for " + name)
            }
        }
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink = DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setAudioTrackBufferSizeProvider(continuousPcmBufferSizeProvider())
        .build()
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun continuousPcmBufferSizeProvider(): DefaultAudioTrackBufferSizeProvider =
    DefaultAudioTrackBufferSizeProvider.Builder()
        .setMinPcmBufferDurationUs(2_000_000)
        .setMaxPcmBufferDurationUs(3_000_000)
        .build()
