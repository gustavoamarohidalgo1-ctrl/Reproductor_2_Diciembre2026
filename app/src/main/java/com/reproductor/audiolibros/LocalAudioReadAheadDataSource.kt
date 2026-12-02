package com.reproductor.audiolibros

import android.content.ContentResolver
import android.content.Context
import android.provider.MediaStore
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource

/** Groups the small reads made by progressive extractors on local audio files. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class LocalAudioReadAheadDataSource(
    private val upstream: DataSource,
    private val readProgress: LocalReadProgress? = null
) : DataSource by upstream {
    class Factory(context: Context, private val readProgress: LocalReadProgress) : DataSource.Factory {
        private val upstream = DefaultDataSource.Factory(context)

        override fun createDataSource(): DataSource =
            LocalAudioReadAheadDataSource(upstream.createDataSource(), readProgress)
    }

    private var useReadAhead = false
    private var selection: LocalReadProgress.Selection? = null
    private var upstreamPosition = 0L
    private var window: ByteArray? = null
    private var next = 0
    private var end = 0

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        useReadAhead = when (uri.scheme) {
            ContentResolver.SCHEME_FILE -> (uri.authority.isNullOrEmpty() || uri.authority == "localhost") &&
                uri.path?.startsWith("/android_asset/") != true
            ContentResolver.SCHEME_CONTENT -> uri.authority == MediaStore.AUTHORITY
            else -> false
        }
        selection = if (useReadAhead) readProgress?.forOpen(uri) else null
        upstreamPosition = dataSpec.position
        return upstream.open(dataSpec)
    }

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!useReadAhead) return upstream.read(buffer, offset, length)
        if (next == end) {
            if (length >= WINDOW_BYTES) return readLocal(buffer, offset, length)
            val bytes = window ?: ByteArray(WINDOW_BYTES).also { window = it }
            val count = readLocal(bytes, 0, bytes.size)
            if (count <= 0) return count
            next = 0
            end = count
        }
        val count = minOf(length, end - next)
        checkNotNull(window).copyInto(buffer, offset, next, next + count)
        next += count
        return count
    }

    private fun readLocal(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = upstream.read(buffer, offset, length)
        if (count > 0) {
            upstreamPosition += count
            selection?.record(upstreamPosition)
        }
        return count
    }

    override fun close() {
        window = null
        next = 0
        end = 0
        useReadAhead = false
        selection = null
        // Media3 requires close even if upstream.open threw after acquiring a resource.
        upstream.close()
    }

    private companion object {
        const val WINDOW_BYTES = 32 * 1024
    }
}
