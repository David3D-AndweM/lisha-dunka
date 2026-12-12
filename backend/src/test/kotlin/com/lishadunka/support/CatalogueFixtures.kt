package com.lishadunka.support

import com.lishadunka.catalogue.ArtworkStatus
import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.MediaStatus
import com.lishadunka.catalogue.NewRecording
import com.lishadunka.catalogue.NewRelease
import com.lishadunka.catalogue.ReleaseType
import com.lishadunka.catalogue.RightsReviewStatus
import com.lishadunka.identity.Actor
import com.lishadunka.identity.GrantService
import com.lishadunka.identity.Role
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/** Builds catalogue state through the real use cases, so fixtures obey the same invariants as production. */
@Component
class CatalogueFixtures(private val catalogue: CatalogueService, private val grants: GrantService, private val jdbc: JdbcClient) {

    data class PublishedTrack(val artistId: UUID, val releaseId: UUID, val recordingId: UUID, val owner: Actor)

    fun reviewer(actor: Actor): Actor {
        grants.grantPlatformRoleBySystem(actor.accountId, Role.CONTENT_REVIEWER, "test fixture")
        grants.grantPlatformRoleBySystem(actor.accountId, Role.RIGHTS_REVIEWER, "test fixture")
        return actor
    }

    fun draftWithValidatedTrack(owner: Actor, territories: Set<String> = setOf("ZM"), availableTo: Instant? = null): Triple<UUID, UUID, UUID> {
        val artistId = catalogue.createArtist(owner, "Artist ${UUID.randomUUID().toString().take(6)}")
        val releaseId = catalogue.createDraft(owner, NewRelease(artistId, "Debut", ReleaseType.SINGLE, territories, null, availableTo))
        val recordingId = catalogue.addRecording(owner, releaseId, NewRecording(1, "Track One", null))
        catalogue.recordMediaOutcome(recordingId, MediaStatus.VALIDATED, 180_000)
        registerRenditions(recordingId)
        catalogue.recordArtworkOutcome(releaseId, ArtworkStatus.VALIDATED, "artwork/$releaseId/fixture")
        return Triple(artistId, releaseId, recordingId)
    }

    fun publishedTrack(owner: Actor, reviewer: Actor, territories: Set<String> = setOf("ZM")): PublishedTrack {
        val (artistId, releaseId, recordingId) = draftWithValidatedTrack(owner, territories)
        catalogue.submitForReview(owner, releaseId)
        catalogue.recordRightsDecision(reviewer, releaseId, RightsReviewStatus.APPROVED, "evidence verified")
        catalogue.publish(reviewer, releaseId)
        return PublishedTrack(artistId, releaseId, recordingId, owner)
    }

    /**
     * Registers media rows as the pipeline would after processing, without running FFmpeg. Pipeline behaviour
     * itself is covered by MediaPipelineTest; other tests only need a playable rendition.
     */
    private fun registerRenditions(recordingId: UUID) {
        val sessionId = UUID.randomUUID()
        val assetId = UUID.randomUUID()
        jdbc.sql(
            """insert into media.upload_sessions (id, recording_id, account_id, object_key, declared_content_type, declared_size_bytes, declared_sha256, status, expires_at)
               values (:s, :r, :r, :k, 'audio/wav', 1, :sha, 'UPLOADED', now())""",
        ).param("s", sessionId).param("r", recordingId).param("k", "fixture/$sessionId").param("sha", "0".repeat(64)).update()
        jdbc.sql(
            """insert into media.assets (id, recording_id, upload_session_id, source_key, sha256, size_bytes, status, duration_ms, integrated_lufs)
               values (:a, :r, :s, :k, :sha, 1, 'VALIDATED', 180000, -14.0)""",
        ).param("a", assetId).param("r", recordingId).param("s", sessionId).param("k", "fixture/$sessionId").param("sha", "0".repeat(64)).update()
        listOf("LOW" to 64, "STANDARD" to 128, "HIGH" to 256).forEach { (quality, kbps) ->
            jdbc.sql(
                """insert into media.renditions (id, asset_id, quality, codec, bitrate_kbps, base_path, segment_count, total_bytes, manifest_sha256, tool_version, parameters)
                   values (:id, :a, :q, 'aac', :kbps, :path, 1, 1, :sha, 'fixture', 'fixture')""",
            ).param("id", UUID.randomUUID()).param("a", assetId).param("q", quality).param("kbps", kbps)
                .param("path", "recordings/$recordingId/$assetId/${quality.lowercase()}").param("sha", "0".repeat(64)).update()
        }
        jdbc.sql("insert into media.current_assets (recording_id, asset_id) values (:r, :a)").param("r", recordingId).param("a", assetId).update()
    }
}
