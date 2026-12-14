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

    fun publishedRecordings(ids: Collection<UUID>): Set<UUID> =
        if (ids.isEmpty()) emptySet() else jdbc.sql(
            "select r.id from catalogue.recordings r join catalogue.releases rel on rel.id = r.release_id where rel.status = 'PUBLISHED' and r.id = any(:ids)",
        ).param("ids", ids.toTypedArray()).query(UUID::class.java).list().filterNotNull().toSet()

    /** Public metadata for published recordings among [ids], in one query. */
    fun publishedRecordingSummaries(ids: Collection<UUID>): List<RecordingSummary> =
        if (ids.isEmpty()) emptyList() else jdbc.sql(
            """
            select r.id, r.title, r.duration_ms, rel.id, rel.title, rel.artwork_path, a.id, a.name, rel.territories
              from catalogue.recordings r
              join catalogue.releases rel on rel.id = r.release_id and rel.status = 'PUBLISHED'
              join catalogue.artists a on a.id = rel.artist_id
             where r.id = any(:ids)
            """,
        )
            .param("ids", ids.toTypedArray())
            .query { rs, _ ->
                @Suppress("UNCHECKED_CAST")
                RecordingSummary(
                    rs.getObject(1, UUID::class.java), rs.getString(2), rs.getObject(3) as Int?, rs.getObject(4, UUID::class.java), rs.getString(5),
                    rs.getString(6), rs.getObject(7, UUID::class.java), rs.getString(8), (rs.getArray(9).array as Array<String>).toSet(),
                )
            }
            .list()

    fun artistNames(ids: Collection<UUID>): Map<UUID, String> =
        if (ids.isEmpty()) emptyMap() else jdbc.sql("select id, name from catalogue.artists where id = any(:ids)")
            .param("ids", ids.toTypedArray())
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .list()
            .toMap()

    /**
     * One page of an artist's releases, newest first. The keyset is (created_at, id) of the [after] release, which
     * must belong to the same artist; a foreign or unknown cursor yields an empty page rather than another artist's rows.
     */
    fun releasesOfArtist(artistId: UUID, after: UUID?, limit: Int): List<ReleaseSummary> =
        jdbc.sql(
            """
            select r.id, r.title, r.release_type, r.status, r.rights_status, r.artwork_status, r.artwork_path, r.updated_at,
                   (select count(*) from catalogue.recordings rec where rec.release_id = r.id) as recording_count
              from catalogue.releases r
             where r.artist_id = :artist
               and (cast(:after as uuid) is null or (r.created_at, r.id) < (
                    select c.created_at, c.id from catalogue.releases c where c.id = :after and c.artist_id = :artist))
             order by r.created_at desc, r.id desc
             limit :limit
            """,
        )
            .param("artist", artistId).param("after", after).param("limit", limit)
            .query { rs, _ ->
                ReleaseSummary(
                    id = rs.getObject("id", UUID::class.java),
                    title = rs.getString("title"),
                    type = ReleaseType.valueOf(rs.getString("release_type")),
                    status = ReleaseStatus.valueOf(rs.getString("status")),
                    rightsStatus = RightsReviewStatus.valueOf(rs.getString("rights_status")),
                    artworkStatus = ArtworkStatus.valueOf(rs.getString("artwork_status")),
                    artworkPath = rs.getString("artwork_path"),
                    recordingCount = rs.getInt("recording_count"),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                )
            }
            .list()

    /** The most recent transition that carried a reviewer's reason, if any. */
    fun latestReviewNote(releaseId: UUID): ReviewNote? =
        jdbc.sql(
            """
            select to_status, reason, occurred_at from catalogue.release_status_history
             where release_id = :id and reason is not null
             order by id desc limit 1
            """,
        )
            .param("id", releaseId)
            .query { rs, _ -> ReviewNote(ReleaseStatus.valueOf(rs.getString(1)), rs.getString(2), rs.getTimestamp(3).toInstant()) }
            .optional()
            .orElse(null)

    fun publishedReleaseIds(): List<UUID> =
        jdbc.sql("select id from catalogue.releases where status = 'PUBLISHED' order by id").query(UUID::class.java).list().filterNotNull()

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
