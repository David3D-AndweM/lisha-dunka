package com.lishadunka.catalogue

import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** Owns all SQL against the catalogue schema. No other module touches these tables. */
@Repository
class ReleaseRepository(private val jdbc: JdbcClient) {

    fun insertArtist(id: UUID, name: String, createdBy: UUID) {
        jdbc.sql("insert into catalogue.artists (id, name, created_by) values (:id, :name, :createdBy)")
            .param("id", id).param("name", name).param("createdBy", createdBy).update()
    }

    fun findArtistName(id: UUID): String? =
        jdbc.sql("select name from catalogue.artists where id = :id").param("id", id).query(String::class.java).optional().orElse(null)

    fun insertRelease(release: Release) {
        jdbc.sql(
            """
            insert into catalogue.releases (id, artist_id, title, release_type, status, territories, available_from, available_to)
            values (:id, :artistId, :title, :type, :status, :territories, :from, :to)
            """,
        )
            .param("id", release.id).param("artistId", release.artistId).param("title", release.title)
            .param("type", release.type.name).param("status", release.status.name)
            .param("territories", release.territories.sorted().toTypedArray())
            .param("from", release.availableFrom?.let(Timestamp::from)).param("to", release.availableTo?.let(Timestamp::from))
            .update()
    }

    /** Loads a release; with [forUpdate] the row is locked so state transitions are serialized. */
    fun load(id: UUID, forUpdate: Boolean = false): Release = find(id, forUpdate) ?: throw NotFoundException("Release")

    fun find(id: UUID, forUpdate: Boolean = false): Release? {
        val lock = if (forUpdate) " for update" else ""
        val header = jdbc.sql(
            "select id, artist_id, title, release_type, status, rights_status, territories, available_from, available_to, artwork_status, artwork_path from catalogue.releases where id = :id$lock",
        )
            .param("id", id)
            .query { rs, _ -> mapRelease(rs) }
            .optional()
            .orElse(null) ?: return null
        return header.copy(recordings = recordings(id))
    }

    fun findRecordingRelease(recordingId: UUID): UUID? =
        jdbc.sql("select release_id from catalogue.recordings where id = :id")
            .param("id", recordingId).query(UUID::class.java).optional().orElse(null)

    fun insertRecording(releaseId: UUID, recording: Recording) {
        jdbc.sql(
            "insert into catalogue.recordings (id, release_id, track_number, title, isrc) values (:id, :releaseId, :track, :title, :isrc)",
        )
            .param("id", recording.id).param("releaseId", releaseId).param("track", recording.trackNumber)
            .param("title", recording.title).param("isrc", recording.isrc)
            .update()
    }

    fun updateRecordingMedia(recordingId: UUID, status: MediaStatus, durationMs: Int?) {
        jdbc.sql("update catalogue.recordings set media_status = :status, duration_ms = :duration where id = :id")
            .param("status", status.name).param("duration", durationMs).param("id", recordingId).update()
    }

    fun updateStatus(id: UUID, from: ReleaseStatus, to: ReleaseStatus, actorId: UUID, reason: String?) {
        jdbc.sql("update catalogue.releases set status = :to, updated_at = now() where id = :id")
            .param("to", to.name).param("id", id).update()
        jdbc.sql("insert into catalogue.release_status_history (release_id, from_status, to_status, actor_id, reason) values (:id, :from, :to, :actor, :reason)")
            .param("id", id).param("from", from.name).param("to", to.name).param("actor", actorId).param("reason", reason)
            .update()
    }

    fun updateArtwork(id: UUID, status: ArtworkStatus, path: String?) {
        jdbc.sql("update catalogue.releases set artwork_status = :status, artwork_path = coalesce(:path, artwork_path), updated_at = now() where id = :id")
            .param("status", status.name).param("path", path).param("id", id).update()
    }

    fun updateRightsStatus(id: UUID, status: RightsReviewStatus) {
        jdbc.sql("update catalogue.releases set rights_status = :status, updated_at = now() where id = :id")
            .param("status", status.name).param("id", id).update()
    }

    private fun recordings(releaseId: UUID): List<Recording> =
        jdbc.sql("select id, track_number, title, isrc, duration_ms, media_status from catalogue.recordings where release_id = :id order by track_number")
            .param("id", releaseId)
            .query { rs, _ ->
                Recording(
                    rs.getObject("id", UUID::class.java), rs.getInt("track_number"), rs.getString("title"), rs.getString("isrc"),
                    rs.getObject("duration_ms") as Int?, MediaStatus.valueOf(rs.getString("media_status")),
                )
            }
            .list()

    @Suppress("UNCHECKED_CAST")
    private fun mapRelease(rs: ResultSet) = Release(
        id = rs.getObject("id", UUID::class.java),
        artistId = rs.getObject("artist_id", UUID::class.java),
        title = rs.getString("title"),
        type = ReleaseType.valueOf(rs.getString("release_type")),
        status = ReleaseStatus.valueOf(rs.getString("status")),
        rightsStatus = RightsReviewStatus.valueOf(rs.getString("rights_status")),
        territories = (rs.getArray("territories").array as Array<String>).toSet(),
        availableFrom = rs.getTimestamp("available_from")?.toInstant(),
        availableTo = rs.getTimestamp("available_to")?.toInstant(),
        recordings = emptyList(),
        artworkStatus = ArtworkStatus.valueOf(rs.getString("artwork_status")),
        artworkPath = rs.getString("artwork_path"),
    )
}
