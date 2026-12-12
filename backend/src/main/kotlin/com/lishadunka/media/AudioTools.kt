package com.lishadunka.media

import com.lishadunka.monetization.StreamQuality
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** A content problem with the upload itself. Terminal: retrying cannot fix it. */
class MediaRejectedException(val reason: String) : RuntimeException(reason)

enum class AudioContainer(val contentTypes: Set<String>) {
    WAV(setOf("audio/wav", "audio/x-wav", "audio/wave")),
    FLAC(setOf("audio/flac", "audio/x-flac")),
    AIFF(setOf("audio/aiff", "audio/x-aiff")),
    MP3(setOf("audio/mpeg")),
    MP4(setOf("audio/mp4", "audio/x-m4a")),
    ;

    companion object {
        val acceptedContentTypes: Set<String> = entries.flatMap { it.contentTypes }.toSet()

        /** Identifies the container from its leading bytes; the declared content type is never trusted alone. */
        fun sniff(file: Path): AudioContainer? {
            val head = Files.newInputStream(file).use { it.readNBytes(12) }
            fun ascii(from: Int, to: Int) = if (head.size >= to) String(head, from, to - from, Charsets.US_ASCII) else ""
            return when {
                ascii(0, 4) == "RIFF" && ascii(8, 12) == "WAVE" -> WAV
                ascii(0, 4) == "fLaC" -> FLAC
                ascii(0, 4) == "FORM" && ascii(8, 12) in setOf("AIFF", "AIFC") -> AIFF
                ascii(0, 3) == "ID3" -> MP3
                head.size >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 -> MP3
                ascii(4, 8) == "ftyp" -> MP4
                else -> null
            }
        }
    }
}

data class ProbeResult(val durationMs: Int, val codec: String, val sampleRateHz: Int, val channels: Int)

data class RenditionSpec(val quality: StreamQuality, val bitrateKbps: Int) {
    val parameters: String get() = "aac-lc ${bitrateKbps}k 44.1kHz stereo; hls vod 6s mpegts"
}

data class RenditionOutput(val spec: RenditionSpec, val directory: Path, val segments: List<Path>, val manifest: Path)

/**
 * FFmpeg/ffprobe wrapper. Inputs are local quarantine copies only, addressed with the `file:` protocol and a
 * file-only protocol whitelist, so crafted playlists or URLs inside media cannot make FFmpeg reach the network.
 */
class AudioTools(private val worker: MediaProperties.Worker) {
    private val json = JsonMapper.builder().build()

    val toolVersion: String by lazy {
        ProcessRunner.run(listOf(worker.ffmpegPath, "-version"), Path.of(System.getProperty("java.io.tmpdir")), Duration.ofSeconds(30))
            .stdout.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { "ffmpeg (unknown version)" }
    }

    fun probe(file: Path): ProbeResult {
        val result = ProcessRunner.run(
            listOf(worker.ffprobePath, "-v", "error", "-protocol_whitelist", "file", "-print_format", "json", "-show_format", "-show_streams", "file:$file"),
            file.parent, worker.processTimeout,
        )
        if (result.exitCode != 0) throw MediaRejectedException("file could not be decoded as audio")
        val root = json.readTree(result.stdout)
        val streams = root.get("streams")?.let { node -> (0 until node.size()).map { node.get(it) } }.orEmpty()
        val audio = streams.filter { it.text("codec_type") == "audio" }
        val video = streams.filter { it.text("codec_type") == "video" && it.get("disposition")?.get("attached_pic")?.asInt() != 1 }

        if (audio.size != 1) throw MediaRejectedException("exactly one audio stream is required (found ${audio.size})")
        if (video.isNotEmpty()) throw MediaRejectedException("video streams are not accepted")
        val stream = audio.single()
        val seconds = (root.get("format")?.text("duration") ?: stream.text("duration"))?.toBigDecimalOrNull()
            ?: throw MediaRejectedException("audio duration could not be determined")
        val durationMs = seconds.movePointRight(3).toLong()
        if (durationMs < MIN_DURATION_MS || durationMs > worker.maxDuration.toMillis()) {
            throw MediaRejectedException("duration must be between 1 second and ${worker.maxDuration.toMinutes()} minutes")
        }
        val sampleRate = stream.text("sample_rate")?.toIntOrNull() ?: 0
        val channels = stream.get("channels")?.asInt() ?: 0
        if (sampleRate < MIN_SAMPLE_RATE) throw MediaRejectedException("sample rate must be at least $MIN_SAMPLE_RATE Hz")
        if (channels !in 1..8) throw MediaRejectedException("channel count must be 1-8")
        return ProbeResult(durationMs.toInt(), stream.text("codec_name") ?: "unknown", sampleRate, channels)
    }

    /** Integrated loudness (EBU R128). Measured for client-side normalization; the audio itself is not altered. */
    fun integratedLoudness(file: Path): BigDecimal? {
        val result = ProcessRunner.run(
            listOf(worker.ffmpegPath, "-nostdin", "-hide_banner", "-protocol_whitelist", "file", "-i", "file:$file",
                "-map", "0:a:0", "-af", "ebur128=framelog=quiet", "-f", "null", "-"),
            file.parent, worker.processTimeout,
        )
        if (result.exitCode != 0) return null
        return LUFS.findAll(result.stderr).lastOrNull()?.groupValues?.get(1)?.toBigDecimalOrNull()
    }

    fun transcode(source: Path, spec: RenditionSpec, outputDir: Path): RenditionOutput {
        Files.createDirectories(outputDir)
        val manifest = outputDir.resolve("index.m3u8")
        val result = ProcessRunner.run(
            listOf(
                worker.ffmpegPath, "-nostdin", "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "file",
                "-i", "file:$source", "-map", "0:a:0", "-vn", "-sn", "-dn", "-map_metadata", "-1", "-threads", "2",
                "-c:a", "aac", "-b:a", "${spec.bitrateKbps}k", "-ar", "44100", "-ac", "2",
                "-f", "hls", "-hls_time", "6", "-hls_playlist_type", "vod", "-hls_segment_type", "mpegts",
                "-hls_segment_filename", outputDir.resolve("seg_%05d.ts").toString(), manifest.toString(),
            ),
            outputDir, worker.processTimeout,
        )
        if (result.exitCode != 0) throw MediaRejectedException("transcoding failed: ${result.stderr.lineSequence().firstOrNull()?.take(200)}")
        val segments = Files.list(outputDir).use { s -> s.filter { it.fileName.toString().endsWith(".ts") }.sorted().toList() }
        val manifestText = if (Files.exists(manifest)) Files.readString(manifest) else ""
        if (segments.isEmpty() || !manifestText.contains("#EXT-X-ENDLIST")) throw MediaRejectedException("transcoder produced an incomplete rendition")
        return RenditionOutput(spec, outputDir, segments, manifest)
    }

    private fun JsonNode.text(field: String): String? = get(field)?.takeUnless { it.isNull }?.asString()

    companion object {
        const val MIN_DURATION_MS = 1_000L
        const val MIN_SAMPLE_RATE = 22_050
        private val LUFS = Regex("""I:\s+(-?\d+(?:\.\d+)?)\s+LUFS""")

        /** Starting profiles from the architecture review; codec and bitrates are adjustable per device data. */
        val RENDITIONS = listOf(
            RenditionSpec(StreamQuality.LOW, 64),
            RenditionSpec(StreamQuality.STANDARD, 128),
            RenditionSpec(StreamQuality.HIGH, 256),
        )
    }
}
