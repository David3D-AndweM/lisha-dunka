package com.lishadunka.media

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.MediaStatus
import com.lishadunka.catalogue.NewRecording
import com.lishadunka.catalogue.NewRelease
import com.lishadunka.catalogue.ReleaseRepository
import com.lishadunka.catalogue.ReleaseType
import com.lishadunka.catalogue.RightsReviewStatus
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.playback.PlaybackService
import com.lishadunka.playback.StartPlayback
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.FakeClamd
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.post
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** EV-03: upload -> quarantine -> verify -> scan -> transcode -> publish, and every rejection path. */
class MediaPipelineTest : IntegrationTest() {

    @Autowired lateinit var uploads: UploadService
    @Autowired lateinit var media: MediaRepository
    @Autowired lateinit var dispatcher: MediaJobDispatcher
    @Autowired lateinit var catalogue: CatalogueService
    @Autowired lateinit var releases: ReleaseRepository
    @Autowired lateinit var fixtures: CatalogueFixtures
    @Autowired lateinit var playback: PlaybackService
    @Autowired lateinit var properties: MediaProperties
    @Autowired lateinit var storage: ObjectStorage
    @Autowired lateinit var audit: AuditLog
    @Autowired lateinit var tx: TransactionTemplate

    private val fixturesDir: Path = Files.createTempDirectory("pipeline-fixtures-")

    private data class Draft(val owner: Actor, val ownerUser: TestUser, val releaseId: UUID, val recordingId: UUID)

    private fun draft(): Draft {
        val user = newUser()
        val owner = actorOf(user)
        val artistId = catalogue.createArtist(owner, "Pipeline Artist")
        val releaseId = catalogue.createDraft(owner, NewRelease(artistId, "Pipeline Single", ReleaseType.SINGLE, setOf("ZM"), null, null))
        return Draft(owner, user, releaseId, catalogue.addRecording(owner, releaseId, NewRecording(1, "Song", null)))
    }

    private fun toneWav(seconds: Int = 7): Path {
        val out = fixturesDir.resolve("tone-${UUID.randomUUID()}.wav")
        val result = ProcessRunner.run(
            listOf("ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=330:sample_rate=44100:duration=$seconds", "-ac", "2", out.toString()),
            fixturesDir, Duration.ofMinutes(1),
        )
        check(result.exitCode == 0) { result.stderr }
        return out
    }

    private fun squareJpeg(edge: Int): Path {
        val out = fixturesDir.resolve("cover-${UUID.randomUUID()}.jpg")
        val result = ProcessRunner.run(
            listOf("ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=${edge}x$edge:duration=1", "-frames:v", "1", out.toString()),
            fixturesDir, Duration.ofMinutes(1),
        )
        check(result.exitCode == 0) { result.stderr }
        return out
    }

    private fun sha256(file: Path) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    /** Simulates the client's direct PUT to the presigned URL (filesystem storage returns a file: URL). */
    private fun clientPut(instructions: UploadInstructions, file: Path) {
        val target = Path.of(URI(instructions.uploadUrl))
        Files.createDirectories(target.parent)
        Files.copy(file, target)
    }

    private fun upload(d: Draft, file: Path, declaredSha: String = sha256(file), contentType: String = "audio/wav"): UploadAccepted {
        val instructions = uploads.start(d.owner, d.recordingId, UploadRequest(contentType, Files.size(file), declaredSha))
        clientPut(instructions, file)
        return uploads.complete(d.owner, instructions.uploadSessionId)
    }

    private fun runWorker(): JobOutcome = dispatcher.process(assertNotNull(media.claimNext("test-worker", Duration.ofMinutes(5))))

    private fun assetStatus(assetId: UUID) =
        jdbc.sql("select status, rejection_reason from media.assets where id = :id").param("id", assetId)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.single()

    private fun mediaStatus(recordingId: UUID) = releases.load(releases.findRecordingRelease(recordingId)!!).recordings.single().mediaStatus

    @Test
    fun `valid upload is processed into renditions and becomes playable after publication`() {
        val d = draft()
        val accepted = upload(d, toneWav(seconds = 7))
        assertEquals(MediaStatus.PENDING, mediaStatus(d.recordingId))

        assertEquals(JobOutcome.VALIDATED, runWorker())

        assertEquals("VALIDATED" to null, assetStatus(accepted.assetId))
        val recording = releases.load(d.releaseId).recordings.single()
        assertEquals(MediaStatus.VALIDATED, recording.mediaStatus)
        assertTrue(recording.durationMs!! in 6_900..7_100)
        StreamQuality.entries.forEach { quality ->
            val path = assertNotNull(media.currentRenditionPath(d.recordingId, quality))
            assertTrue(Files.exists(storageRoot.resolve(properties.storage.mediaBucket).resolve("$path/index.m3u8")), "$quality manifest stored")
        }
        val quarantined = jdbc.sql("select source_key from media.assets where id = :id").param("id", accepted.assetId).query(String::class.java).single()
        assertNull(storage.sizeOf(properties.storage.quarantineBucket, quarantined), "quarantine copy removed after processing")
        val master = jdbc.sql("select master_key from media.assets where id = :id").param("id", accepted.assetId).query(String::class.java).single()
        assertNotNull(storage.sizeOf(properties.storage.mastersBucket, master))

        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { catalogue.submitForReview(d.owner, d.releaseId) }.code, "artwork is required")
        val artwork = squareJpeg(1200)
        val art = uploads.startArtwork(d.owner, d.releaseId, UploadRequest("image/jpeg", Files.size(artwork), sha256(artwork)))
        clientPut(art, artwork)
        uploads.complete(d.owner, art.uploadSessionId)
        assertEquals(JobOutcome.VALIDATED, runWorker())

        val reviewer = fixtures.reviewer(actorOf(newUser(strongAuth = true)))
        catalogue.submitForReview(d.owner, d.releaseId)
        catalogue.recordRightsDecision(reviewer, d.releaseId, RightsReviewStatus.APPROVED, "verified")
        catalogue.publish(reviewer, d.releaseId)
        val listener = actorOf(newUser())
        jdbc.sql("insert into monetization.entitlements (id, account_id, plan_code, max_quality, valid_from, valid_to, source_ref) values (:id, :a, 'P', 'HIGH', now() - interval '1 hour', now() + interval '1 hour', :ref)")
            .param("id", UUID.randomUUID()).param("a", listener.accountId).param("ref", "t-${UUID.randomUUID()}").update()

        val grant = playback.start(listener, StartPlayback(d.recordingId, StreamQuality.STANDARD, null, "ZM", "play-${UUID.randomUUID()}"))
        assertTrue(grant.mediaUrl.endsWith("/recordings/${d.recordingId}/${accepted.assetId}/standard/index.m3u8"))
        assertNotNull(grant.integratedLufs)
    }

    @Test
    fun `checksum mismatch, non-audio content and malware are rejected and never playable`() {
        val checksum = draft()
        val wrongSha = upload(checksum, toneWav(), declaredSha = "a".repeat(64))
        val notAudio = draft()
        val html = upload(notAudio, Files.writeString(fixturesDir.resolve("page.wav"), "<html>${"x".repeat(2000)}</html>"))
        val infected = draft()
        val eicarWav = Files.write(fixturesDir.resolve("eicar.wav"), ("RIFF\u0000\u0000\u0000\u0000WAVE" + FakeClamd.EICAR).toByteArray(Charsets.ISO_8859_1))
        val malware = upload(infected, eicarWav)

        repeat(3) { assertEquals(JobOutcome.REJECTED, runWorker()) }

        assertEquals("checksum does not match the declared sha256", assetStatus(wrongSha.assetId).second)
        assertEquals("file is not a supported audio format", assetStatus(html.assetId).second)
        assertTrue(assetStatus(malware.assetId).second.startsWith("malware detected"))
        listOf(checksum, notAudio, infected).forEach { d ->
            assertEquals(MediaStatus.FAILED, mediaStatus(d.recordingId))
            assertNull(media.currentRenditionPath(d.recordingId, StreamQuality.STANDARD))
            assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { catalogue.submitForReview(d.owner, d.releaseId) }.code)
        }
    }

    @Test
    fun `only the artist's editors can upload, declared size must match, and published audio cannot be replaced`() {
        val d = draft()
        mockMvc.post("/api/v1/recordings/${d.recordingId}/upload-sessions") {
            with(asUser(newUser())); contentType = MediaType.APPLICATION_JSON
            content = """{"contentType":"audio/wav","sizeBytes":10,"sha256":"${"a".repeat(64)}"}"""
        }.andExpect { status { isForbidden() } }
        mockMvc.post("/api/v1/recordings/${d.recordingId}/upload-sessions") {
            with(asUser(d.ownerUser)); contentType = MediaType.APPLICATION_JSON
            content = """{"contentType":"application/x-msdownload","sizeBytes":10,"sha256":"${"a".repeat(64)}"}"""
        }.andExpect { status { isBadRequest() } }

        val file = toneWav()
        val instructions = uploads.start(d.owner, d.recordingId, UploadRequest("audio/wav", Files.size(file) + 1, sha256(file)))
        clientPut(instructions, file)
        assertEquals(ErrorCode.VALIDATION_FAILED, assertFailsWith<DomainException> { uploads.complete(d.owner, instructions.uploadSessionId) }.code)
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { uploads.complete(d.owner, instructions.uploadSessionId) }.code, "session is expired after a mismatch")
        val stranger = actorOf(newUser())
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { uploads.complete(stranger, instructions.uploadSessionId) }.code)
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { uploads.complete(stranger, java.util.UUID.randomUUID()) }.code)
        assertEquals(
            2,
            jdbc.sql("select count(*) from platform.audit_events where actor_id = :a and outcome = 'DENIED' and resource_type = 'UPLOAD_SESSION'")
                .param("a", stranger.accountId).query(Int::class.java).single(),
            "someone else's and unknown upload sessions are refused alike and audited (INV-01)",
        )

        val track = fixtures.publishedTrack(actorOf(newUser()), fixtures.reviewer(actorOf(newUser(strongAuth = true))))
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> {
            uploads.start(track.owner, track.recordingId, UploadRequest("audio/wav", 100, "a".repeat(64)))
        }.code)
    }

    @Test
    fun `an older upload finishing late never overwrites a newer one`() {
        val d = draft()
        val first = upload(d, toneWav(seconds = 3))
        val second = upload(d, toneWav(seconds = 5))

        // Process the newer upload first, then the older one.
        jdbc.sql("update media.processing_jobs set available_at = now() + interval '1 hour' where asset_id = :a").param("a", first.assetId).update()
        assertEquals(JobOutcome.VALIDATED, runWorker())
        jdbc.sql("update media.processing_jobs set available_at = now() where asset_id = :a").param("a", first.assetId).update()
        assertEquals(JobOutcome.VALIDATED, runWorker())

        assertTrue(media.currentRenditionPath(d.recordingId, StreamQuality.LOW)!!.contains(second.assetId.toString()))
        assertTrue(releases.load(d.releaseId).recordings.single().durationMs!! in 4_900..5_100)
    }

    @Test
    fun `scanner outage retries with backoff and finally fails closed`() {
        val d = draft()
        val accepted = upload(d, toneWav(seconds = 2))
        val outage = MediaProcessor(media, storage, { throw ScannerUnavailableException("clamd down") }, catalogue, audit, properties, tx)

        assertEquals(JobOutcome.RETRY_SCHEDULED, outage.process(media.claimNext("w", Duration.ofMinutes(5)) as AudioJob))
        val (status, availableLater) = jdbc.sql("select status, available_at > now() from media.processing_jobs where asset_id = :a").param("a", accepted.assetId)
            .query { rs, _ -> rs.getString(1) to rs.getBoolean(2) }.single()
        assertEquals("QUEUED" to true, status to availableLater)
        assertEquals(MediaStatus.PENDING, mediaStatus(d.recordingId), "an unscanned file is never treated as clean")

        jdbc.sql("update media.processing_jobs set available_at = now(), attempts = max_attempts - 1 where asset_id = :a").param("a", accepted.assetId).update()
        assertEquals(JobOutcome.FAILED, outage.process(media.claimNext("w", Duration.ofMinutes(5)) as AudioJob))
        assertEquals(MediaStatus.FAILED, mediaStatus(d.recordingId))
    }
}
