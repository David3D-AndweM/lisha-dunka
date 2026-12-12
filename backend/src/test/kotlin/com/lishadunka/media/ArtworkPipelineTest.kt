package com.lishadunka.media

import com.lishadunka.catalogue.ArtworkStatus
import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.NewRelease
import com.lishadunka.catalogue.ReleaseRepository
import com.lishadunka.catalogue.ReleaseType
import com.lishadunka.identity.Actor
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Cover artwork through the quarantine pipeline, plus abandoned-upload expiry. */
class ArtworkPipelineTest : IntegrationTest() {

    @Autowired lateinit var uploads: UploadService
    @Autowired lateinit var media: MediaRepository
    @Autowired lateinit var dispatcher: MediaJobDispatcher
    @Autowired lateinit var catalogue: CatalogueService
    @Autowired lateinit var releases: ReleaseRepository
    @Autowired lateinit var storage: ObjectStorage
    @Autowired lateinit var properties: MediaProperties

    private val dir: Path = Files.createTempDirectory("artwork-fixtures-")

    private fun draftRelease(): Pair<Actor, UUID> {
        val owner = actorOf(newUser())
        val artistId = catalogue.createArtist(owner, "Cover Artist")
        return owner to catalogue.createDraft(owner, NewRelease(artistId, "Covers", ReleaseType.EP, setOf("ZM"), null, null))
    }

    private fun image(width: Int, height: Int, ext: String = "jpg"): Path {
        val out = dir.resolve("img-${UUID.randomUUID()}.$ext")
        val result = ProcessRunner.run(
            listOf("ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=${width}x$height:duration=1", "-frames:v", "1", out.toString()),
            dir, Duration.ofMinutes(1),
        )
        check(result.exitCode == 0) { result.stderr }
        return out
    }

    /** Inserts an APP1/EXIF segment carrying a recognisable private marker right after the JPEG SOI marker. */
    private fun withExifMarker(jpeg: Path): Path {
        val bytes = Files.readAllBytes(jpeg)
        val payload = "Exif\u0000\u0000PRIVATE-GPS-MARKER-15.4167S-28.2833E".toByteArray(Charsets.ISO_8859_1)
        val segmentLength = payload.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (segmentLength shr 8).toByte(), segmentLength.toByte()) + payload
        val out = dir.resolve("exif-${UUID.randomUUID()}.jpg")
        Files.write(out, bytes.copyOfRange(0, 2) + app1 + bytes.copyOfRange(2, bytes.size))
        return out
    }

    private fun uploadArtwork(owner: Actor, releaseId: UUID, file: Path, contentType: String = "image/jpeg"): UploadAccepted {
        val instructions = uploads.startArtwork(owner, releaseId, UploadRequest(contentType, Files.size(file), sha256Of(file)))
        val target = Path.of(URI(instructions.uploadUrl))
        Files.createDirectories(target.parent)
        Files.copy(file, target)
        return uploads.complete(owner, instructions.uploadSessionId)
    }

    private fun runWorker() = dispatcher.process(assertNotNull(media.claimNext("artwork-test", Duration.ofMinutes(5))))

    private fun rejection(artworkId: UUID) =
        jdbc.sql("select rejection_reason from media.artwork where id = :id").param("id", artworkId).query(String::class.java).single()

    @Test
    fun `valid artwork produces metadata-free derivatives and satisfies the artwork gate`() {
        val (owner, releaseId) = draftRelease()
        uploadArtwork(owner, releaseId, withExifMarker(image(1400, 1400)))
        assertEquals(ArtworkStatus.PENDING, releases.load(releaseId).artworkStatus)

        assertEquals(JobOutcome.VALIDATED, runWorker())

        val release = releases.load(releaseId)
        assertEquals(ArtworkStatus.VALIDATED, release.artworkStatus)
        val base = assertNotNull(release.artworkPath)
        ArtworkTools.DERIVATIVE_EDGES.forEach { edge ->
            val file = storageRoot.resolve(properties.storage.mediaBucket).resolve("$base/$edge.jpg")
            val bytes = Files.readAllBytes(file).toString(Charsets.ISO_8859_1)
            assertTrue("PRIVATE-GPS-MARKER" !in bytes && "Exif" !in bytes, "derivative $edge must carry no EXIF")
        }
        assertTrue("validated cover artwork is required" !in release.submissionGateFailures())
    }

    @Test
    fun `non-square, too-small, oversized-type and non-image artwork are rejected`() {
        val cases = listOf(
            image(1600, 1000) to "artwork must be square",
            image(600, 600) to "artwork must be at least 1000x1000 pixels",
            Files.writeString(dir.resolve("note.jpg"), "<svg onload=alert(1)>${"x".repeat(100)}</svg>") to "file is not a supported image format",
        )
        val results = cases.map { (file, expected) ->
            val (owner, releaseId) = draftRelease()
            Triple(uploadArtwork(owner, releaseId, file), releaseId, expected)
        }

        repeat(results.size) { assertEquals(JobOutcome.REJECTED, runWorker()) }

        results.forEach { (accepted, releaseId, expected) ->
            assertEquals(expected, rejection(accepted.assetId))
            assertEquals(ArtworkStatus.FAILED, releases.load(releaseId).artworkStatus)
        }
        val (owner, releaseId) = draftRelease()
        val gif = assertFailsWith<DomainException> { uploads.startArtwork(owner, releaseId, UploadRequest("image/gif", 10, "a".repeat(64))) }
        assertEquals(ErrorCode.VALIDATION_FAILED, gif.code)
    }

    @Test
    fun `a failed replacement keeps the previously validated artwork path`() {
        val (owner, releaseId) = draftRelease()
        uploadArtwork(owner, releaseId, image(1200, 1200))
        assertEquals(JobOutcome.VALIDATED, runWorker())
        val goodPath = releases.load(releaseId).artworkPath

        uploadArtwork(owner, releaseId, image(1200, 900))
        assertEquals(JobOutcome.REJECTED, runWorker())

        val release = releases.load(releaseId)
        assertEquals(ArtworkStatus.FAILED, release.artworkStatus, "the release still needs valid artwork before submission")
        assertEquals(goodPath, release.artworkPath)
    }

    @Test
    fun `only the artist's editors can upload artwork`() {
        val (_, releaseId) = draftRelease()
        val ex = assertFailsWith<DomainException> { uploads.startArtwork(actorOf(newUser()), releaseId, UploadRequest("image/png", 10, "a".repeat(64))) }
        assertEquals(ErrorCode.FORBIDDEN, ex.code)
    }

    @Test
    fun `abandoned upload sessions expire and their quarantine objects are deleted`() {
        val (owner, releaseId) = draftRelease()
        val file = image(1100, 1100)
        val instructions = uploads.startArtwork(owner, releaseId, UploadRequest("image/jpeg", Files.size(file), sha256Of(file)))
        val target = Path.of(URI(instructions.uploadUrl))
        Files.createDirectories(target.parent)
        Files.copy(file, target)
        jdbc.sql("update media.upload_sessions set expires_at = now() - interval '2 hours' where id = :id").param("id", instructions.uploadSessionId).update()

        assertTrue(uploads.expireAbandoned() >= 1)

        assertEquals("EXPIRED", jdbc.sql("select status from media.upload_sessions where id = :id").param("id", instructions.uploadSessionId).query(String::class.java).single())
        assertTrue(!Files.exists(target), "unscanned upload must be deleted")
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { uploads.complete(owner, instructions.uploadSessionId) }.code)
        assertNull(media.artworkIdForSession(instructions.uploadSessionId))
        assertNull(storage.sizeOf(properties.storage.quarantineBucket, "artwork-uploads/$releaseId/${instructions.uploadSessionId}"))
    }
}
