package io.github.oberlellek.snapcrack.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface Capture {
    val file: File

    data class Photo(override val file: File) : Capture
    data class Video(override val file: File) : Capture
}

object CaptureFiles {
    private fun dir(context: Context) = File(context.cacheDir, "captures").apply { mkdirs() }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date())

    fun newPhoto(context: Context) = File(dir(context), "IMG_${stamp()}.jpg")
    fun newVideo(context: Context) = File(dir(context), "VID_${stamp()}.mp4")

    /** Captures are only kept until they are saved or discarded. */
    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }
}

object Gallery {
    /** Copies the capture into the public gallery (Pictures/Snapcrack or Movies/Snapcrack). */
    fun save(context: Context, capture: Capture): Result<Unit> = runCatching {
        val isVideo = capture is Capture.Video
        val collection = if (isVideo) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, capture.file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (isVideo) "video/mp4" else "image/jpeg")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/Snapcrack",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(collection, values)) { "MediaStore insert failed" }
        try {
            resolver.openOutputStream(uri).use { out ->
                checkNotNull(out) { "Cannot open gallery file" }
                capture.file.inputStream().use { it.copyTo(out) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}

/** Technical details of a recorded video, to check quality on the device. */
data class VideoInfo(
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val fps: Float?,
    val videoCodec: String?,
    val videoBitrate: Int?,
    val audioCodec: String?,
    val audioBitrate: Int?,
    val audioChannels: Int?,
    val audioSampleRate: Int?,
    val fileBytes: Long,
) {
    fun summary(): String = buildString {
        append("${width}×${height}")
        fps?.let { append(" · %.1f fps".format(Locale.GERMANY, it)) }
        append(" · %.1f s".format(Locale.GERMANY, durationMs / 1000f))
        append(" · %.1f MB".format(Locale.GERMANY, fileBytes / 1_000_000f))
        videoBitrate?.let { append(" · Video %.1f Mbit/s".format(Locale.GERMANY, it / 1_000_000f)) }
        append('\n')
        if (audioCodec == null) {
            append("Kein Ton")
        } else {
            append("Ton: ${audioCodec.removePrefix("audio/").uppercase(Locale.ROOT)}")
            audioBitrate?.let { append(" · ${it / 1000} kbit/s") }
            audioSampleRate?.let { append(" · ${it / 1000.0} kHz".replace('.', ',')) }
            audioChannels?.let { append(if (it >= 2) " · Stereo" else " · Mono") }
        }
    }

    companion object {
        fun read(file: File): VideoInfo? = runCatching {
            val retriever = MediaMetadataRetriever()
            val width: Int
            val height: Int
            val duration: Long
            val frames: Int?
            try {
                retriever.setDataSource(file.absolutePath)
                val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                if (rotation % 180 != 0) {
                    width = h; height = w
                } else {
                    width = w; height = h
                }
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                frames = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                    ?.toIntOrNull()
            } finally {
                retriever.release()
            }

            var videoCodec: String? = null
            var videoBitrate: Int? = null
            var audioCodec: String? = null
            var audioBitrate: Int? = null
            var channels: Int? = null
            var sampleRate: Int? = null
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        videoCodec = mime
                        videoBitrate = format.intOrNull(MediaFormat.KEY_BIT_RATE)
                    } else if (mime.startsWith("audio/")) {
                        audioCodec = mime
                        audioBitrate = format.intOrNull(MediaFormat.KEY_BIT_RATE)
                        channels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT)
                        sampleRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE)
                    }
                }
            } finally {
                extractor.release()
            }

            val fps = if (frames != null && duration > 0) frames * 1000f / duration else null
            VideoInfo(
                width, height, duration, fps, videoCodec,
                videoBitrate ?: estimateBitrate(file.length(), duration),
                audioCodec, audioBitrate, channels, sampleRate, file.length(),
            )
        }.getOrNull()

        private fun MediaFormat.intOrNull(key: String): Int? =
            if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

        private fun estimateBitrate(bytes: Long, durationMs: Long): Int? =
            if (durationMs > 0) (bytes * 8_000 / durationMs).toInt() else null
    }
}
