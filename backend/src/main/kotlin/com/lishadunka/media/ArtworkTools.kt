package com.lishadunka.media

import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.max

enum class ImageFormat(val contentType: String, val codecs: Set<String>) {
    JPEG("image/jpeg", setOf("mjpeg")),
    PNG("image/png", setOf("png")),
    WEBP("image/webp", setOf("webp")),
    ;

    companion object {
        val acceptedContentTypes: Set<String> = entries.map { it.contentType }.toSet()

        fun sniff(file: Path): ImageFormat? {
            val head = Files.newInputStream(file).use { it.readNBytes(12) }
            if (head.size < 12) return null
            fun ascii(from: Int, to: Int) = String(head, from, to - from, Charsets.US_ASCII)
            return when {
                head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> JPEG
                head[0] == 0x89.toByte() && ascii(1, 4) == "PNG" -> PNG
                ascii(0, 4) == "RIFF" && ascii(8, 12) == "WEBP" -> WEBP
                else -> null
            }
        }
    }
}

data class ImageProbe(val width: Int, val height: Int, val codec: String)

/**
 * Cover-art validation and derivatives via FFmpeg, under the same no-shell, file-only, time-limited rules as audio.
 * Dimensions come from ffprobe (header only) and are bounded before any full decode, so oversized "pixel bombs"
 * are rejected cheaply. Outputs are re-encoded JPEGs with all metadata (EXIF, GPS, XMP) removed.
 */
class ArtworkTools(private val worker: MediaProperties.Worker) {
    private val json = JsonMapper.builder().build()

    fun probe(file: Path, format: ImageFormat): ImageProbe {
        val result = ProcessRunner.run(
            listOf(worker.ffprobePath, "-v", "error", "-protocol_whitelist", "file", "-print_format", "json", "-show_streams", "file:$file"),
            file.parent, worker.processTimeout,
        )
        if (result.exitCode != 0) throw MediaRejectedException("file could not be decoded as an image")
        val streams = json.readTree(result.stdout).get("streams")?.let { node -> (0 until node.size()).map { node.get(it) } }.orEmpty()
        if (streams.size != 1 || streams.single().get("codec_type")?.asString() != "video") throw MediaRejectedException("artwork must be a single still image")
        val stream = streams.single()
        val codec = stream.get("codec_name")?.asString().orEmpty()
        if (codec !in format.codecs) throw MediaRejectedException("image content does not match its format")
        val width = stream.get("width")?.asInt() ?: 0
        val height = stream.get("height")?.asInt() ?: 0
        if (width < MIN_EDGE || height < MIN_EDGE) throw MediaRejectedException("artwork must be at least ${MIN_EDGE}x$MIN_EDGE pixels")
        if (width > MAX_EDGE || height > MAX_EDGE) throw MediaRejectedException("artwork must be at most ${MAX_EDGE}x$MAX_EDGE pixels")
        if (abs(width - height) * 100 > max(width, height)) throw MediaRejectedException("artwork must be square")
        return ImageProbe(width, height, codec)
    }

    /** Renders one square JPEG derivative of [edge] pixels with metadata stripped. */
    fun render(source: Path, edge: Int, target: Path): Path {
        val result = ProcessRunner.run(
            listOf(
                worker.ffmpegPath, "-nostdin", "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "file",
                "-i", "file:$source", "-map", "0:v:0", "-frames:v", "1", "-map_metadata", "-1",
                "-vf", "scale=$edge:$edge:flags=lanczos,format=yuvj420p", "-q:v", "3", "-y", target.toString(),
            ),
            source.parent, worker.processTimeout,
        )
        if (result.exitCode != 0 || !Files.exists(target)) throw MediaRejectedException("artwork could not be processed")
        return target
    }

    companion object {
        const val MIN_EDGE = 1000
        const val MAX_EDGE = 6000
        const val MAX_UPLOAD_BYTES = 20L * 1024 * 1024
        /** Display sizes for web, mobile and lists. */
        val DERIVATIVE_EDGES = listOf(1000, 640, 300, 64)
    }
}
