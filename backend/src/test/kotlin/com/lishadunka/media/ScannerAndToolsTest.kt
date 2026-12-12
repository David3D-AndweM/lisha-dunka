package com.lishadunka.media

import com.lishadunka.monetization.StreamQuality
import com.lishadunka.support.FakeClamd
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Real clamd protocol (against a protocol-faithful fake) and real FFmpeg against generated audio. */
class ScannerAndToolsTest {

    private val dir: Path = Files.createTempDirectory("media-tools-test-")
    private val tools = AudioTools(MediaProperties.Worker(processTimeout = Duration.ofMinutes(2)))

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private fun ffmpeg(vararg args: String): Path {
        val out = dir.resolve(args.last())
        val result = ProcessRunner.run(listOf("ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y") + args.dropLast(1) + out.toString(), dir, Duration.ofMinutes(1))
        check(result.exitCode == 0) { "ffmpeg fixture failed: ${result.stderr}" }
        return out
    }

    private fun sineWav(seconds: Int = 3, name: String = "tone.wav") =
        ffmpeg("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=$seconds", "-ac", "2", name)

    @Test
    fun `clamd reports clean, infected and unavailable correctly`() {
        FakeClamd().use { clamd ->
            val scanner = ClamdScanner("127.0.0.1", clamd.port, 5_000)
            val clean = Files.writeString(dir.resolve("clean.bin"), "just audio bytes")
            val eicar = Files.writeString(dir.resolve("eicar.bin"), FakeClamd.EICAR)

            assertEquals(ScanResult.Clean, scanner.scan(clean))
            assertIs<ScanResult.Infected>(scanner.scan(eicar))
        }
        val closedPort = ServerSocket(0).use { it.localPort }
        assertFailsWith<ScannerUnavailableException> { ClamdScanner("127.0.0.1", closedPort, 1_000).scan(dir.resolve("x").also { Files.writeString(it, "x") }) }
    }

    @Test
    fun `container sniffing trusts bytes, not names`() {
        assertEquals(AudioContainer.WAV, AudioContainer.sniff(sineWav()))
        assertEquals(AudioContainer.FLAC, AudioContainer.sniff(ffmpeg("-i", sineWav().toString(), "tone.flac")))
        assertEquals(null, AudioContainer.sniff(Files.writeString(dir.resolve("fake.wav"), "<html>not audio</html>")))
    }

    @Test
    fun `probe reports duration and format, loudness is measured`() {
        val wav = sineWav(seconds = 3)

        val probe = tools.probe(wav)

        assertTrue(probe.durationMs in 2_950..3_050, "duration was ${probe.durationMs}")
        assertEquals(48_000, probe.sampleRateHz)
        assertEquals(2, probe.channels)
        assertNotNull(tools.integratedLoudness(wav))
    }

    @Test
    fun `probe rejects video, too-short audio and undecodable files`() {
        val video = ffmpeg("-f", "lavfi", "-i", "testsrc=duration=2:size=64x64:rate=5", "-f", "lavfi", "-i", "sine=duration=2", "-shortest", "clip.mp4")
        assertEquals("video streams are not accepted", assertFailsWith<MediaRejectedException> { tools.probe(video) }.reason)

        val blip = ffmpeg("-f", "lavfi", "-i", "sine=duration=0.3", "blip.wav")
        assertTrue(assertFailsWith<MediaRejectedException> { tools.probe(blip) }.reason.startsWith("duration must be"))

        val garbage = Files.write(dir.resolve("garbage.wav"), "RIFF\u0000\u0000\u0000\u0000WAVEjunkjunkjunk".toByteArray())
        assertFailsWith<MediaRejectedException> { tools.probe(garbage) }
    }

    @Test
    fun `transcode produces a complete VOD HLS rendition without source metadata`() {
        val tagged = ffmpeg("-i", sineWav(seconds = 8).toString(), "-metadata", "artist=Private Uploader Name", "tagged.wav")

        val output = tools.transcode(tagged, RenditionSpec(StreamQuality.STANDARD, 128), dir.resolve("out"))

        val manifest = Files.readString(output.manifest)
        assertTrue(manifest.contains("#EXT-X-PLAYLIST-TYPE:VOD") && manifest.contains("#EXT-X-ENDLIST"))
        assertTrue(output.segments.size >= 2, "8s at 6s segments should give at least 2 segments")
        val segmentBytes = output.segments.joinToString("") { Files.readAllBytes(it).toString(Charsets.ISO_8859_1) }
        assertTrue("Private Uploader Name" !in segmentBytes, "uploader metadata must be stripped")
    }
}

class ScannerSafetyTest {
    @Test
    fun `disabling the scanner is refused when real object storage is configured`() {
        val unsafe = MediaProperties(
            storage = MediaProperties.Storage(kind = MediaProperties.StorageKind.S3),
            scanner = MediaProperties.Scanner(mode = MediaProperties.ScannerMode.DISABLED_UNSAFE),
        )
        assertFailsWith<IllegalStateException> { MalwareScannerConfig().malwareScanner(unsafe) }
    }
}
