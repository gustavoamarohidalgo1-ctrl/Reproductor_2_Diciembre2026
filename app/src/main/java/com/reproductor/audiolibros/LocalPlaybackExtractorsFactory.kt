package com.reproductor.audiolibros

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.media3.common.FileTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import java.io.File
import java.io.IOException

@androidx.annotation.OptIn(UnstableApi::class)
internal class LocalPlaybackExtractorsFactory(context: Context) : ExtractorsFactory {
    private val resolver = context.applicationContext.contentResolver
    private val defaults = DefaultExtractorsFactory()
    @Volatile private var lastDecision: Pair<Source, Boolean>? = null

    private data class Source(
        val uri: Uri, val device: Long, val inode: Long, val size: Long, val start: Long,
        val length: Long, val modified: Long, val modifiedNs: Long, val changed: Long, val changedNs: Long
    )

    override fun createExtractors(): Array<Extractor> = adapt(defaults.createExtractors(), false)

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        adapt(defaults.createExtractors(uri, responseHeaders), shouldIndexMp3(uri))

    private fun adapt(extractors: Array<Extractor>, indexMp3: Boolean): Array<Extractor> {
        for ((i, extractor) in extractors.withIndex()) {
            if (extractor is Mp4Extractor) extractors[i] = GaplessAacMp4Extractor(extractor)
            if (indexMp3 && extractor is Mp3Extractor) {
                extractors[i] = Mp3Extractor(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
            }
        }
        return extractors
    }

    private fun shouldIndexMp3(uri: Uri): Boolean {
        val type = FileTypes.inferFileTypeFromUri(uri)
        if (type != FileTypes.MP3 && type != FileTypes.UNKNOWN) return false
        try {
            when (uri.scheme) {
                ContentResolver.SCHEME_CONTENT -> if (uri.authority != MediaStore.AUTHORITY) return false
                ContentResolver.SCHEME_FILE -> {
                    val path = uri.path ?: return false
                    if (!uri.authority.isNullOrEmpty() || path.startsWith("/android_asset/") || !File(path).isFile) return false
                }
                else -> return false
            }
            resolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
                val stat = Os.fstat(asset.fileDescriptor)
                if (!OsConstants.S_ISREG(stat.st_mode)) return false
                val available = stat.st_size - asset.startOffset
                val length = asset.declaredLength.takeIf { it >= 0 } ?: available
                if (length !in 1..available) return false
                val source = cacheIdentity(uri, stat, asset.startOffset, length)
                val cached = lastDecision
                if (source != null && cached?.first == source) return cached.second
                // Positional reads on a separate descriptor leave the playback stream untouched.
                val index = Mp3IndexProbe.shouldIndex(length) { offset, bytes ->
                    Os.pread(asset.fileDescriptor, bytes, 0, bytes.size, asset.startOffset + offset) == bytes.size
                }
                if (source != null) lastDecision = source to index
                return index
            }
        } catch (_: IOException) {
            // The normal playback data source handles inaccessible files and reports its own errors.
        } catch (_: ErrnoException) {
            // Some local providers cannot perform positional reads.
        } catch (_: RuntimeException) {
            // A revoked grant, closing provider or malformed header must not prevent playback.
        }
        return false
    }

    private fun cacheIdentity(uri: Uri, stat: StructStat, start: Long, length: Long): Source? {
        if (Build.VERSION.SDK_INT < 27 || stat.st_ino == 0L) return null
        val modified = stat.st_mtim
        val changed = stat.st_ctim
        if (modified.tv_nsec == 0L && changed.tv_nsec == 0L) return null
        return Source(uri, stat.st_dev, stat.st_ino, stat.st_size, start, length,
            modified.tv_sec, modified.tv_nsec, changed.tv_sec, changed.tv_nsec)
    }
}
