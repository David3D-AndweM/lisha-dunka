package com.lishadunka.media

import com.lishadunka.monetization.StreamQuality
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

enum class UploadStatus { AWAITING_UPLOAD, UPLOADED, EXPIRED }

enum class UploadPurpose { RECORDING_AUDIO, RELEASE_ARTWORK }

data class UploadSession(
    val id: UUID,
    val purpose: UploadPurpose,
    /** Recording id for audio, release id for artwork. */
    val targetId: UUID,
    val accountId: UUID,
    val objectKey: String,
    val contentType: String,
    val sizeBytes: Long,
    val sha256: String,
    val status: UploadStatus,
    val expiresAt: Instant,
)

/** A claimed unit of work; the target decides which processor handles it. */
sealed interface ClaimedJob {
    val jobId: UUID
    val sourceKey: String
    val sha256: String
    val sizeBytes: Long
    val attempts: Int
    val maxAttempts: Int
}

data class AudioJob(
    override val jobId: UUID, val assetId: UUID, val recordingId: UUID, override val sourceKey: String, override val sha256: String,
    override val sizeBytes: Long, override val attempts: Int, override val maxAttempts: Int,
) : ClaimedJob

data class ArtworkJob(
    override val jobId: UUID, val artworkId: UUID, val releaseId: UUID, override val sourceKey: String, override val sha256: String,
    override val sizeBytes: Long, override val attempts: Int, override val maxAttempts: Int,
) : ClaimedJob

data class RenditionRecord(val quality: StreamQuality, val codec: String, val bitrateKbps: Int, val basePath: String, val segmentCount: Int,
                           val totalBytes: Long, val manifestSha256: String, val toolVersion: String, val parameters: String)

/** All SQL against the media schema. */
@Repository
class MediaRepository(private val jdbc: JdbcClient) {

    fun insertSession(session: UploadSession) {
        jdbc.sql(
            """
            insert into media.upload_sessions (id, purpose, recording_id, release_id, account_id, object_key, declared_content_type, declared_size_bytes, declared_sha256, status, expires_at)
            values (:id, :purpose, :rec, :rel, :acct, :key, :type, :size, :sha, 'AWAITING_UPLOAD', :expires)
            """,
        )
            .param("id", session.id).param("purpose", session.purpose.name)
            .param("rec", session.targetId.takeIf { session.purpose == UploadPurpose.RECORDING_AUDIO })
            .param("rel", session.targetId.takeIf { session.purpose == UploadPurpose.RELEASE_ARTWORK }).param("acct", session.accountId).param("key", session.objectKey)
            .param("type", session.contentType).param("size", session.sizeBytes).param("sha", session.sha256).param("expires", Timestamp.from(session.expiresAt))
            .update()
    }

    fun sessionForUpdate(id: UUID): UploadSession? =
        jdbc.sql("select * from media.upload_sessions where id = :id for update")
            .param("id", id)
            .query { rs, _ ->
                val purpose = UploadPurpose.valueOf(rs.getString("purpose"))
                val target = rs.getObject(if (purpose == UploadPurpose.RECORDING_AUDIO) "recording_id" else "release_id", UUID::class.java)
                UploadSession(
                    rs.getObject("id", UUID::class.java), purpose, target, rs.getObject("account_id", UUID::class.java),
                    rs.getString("object_key"), rs.getString("declared_content_type"), rs.getLong("declared_size_bytes"), rs.getString("declared_sha256"),
                    UploadStatus.valueOf(rs.getString("status")), rs.getTimestamp("expires_at").toInstant(),
                )
            }
            .optional().orElse(null)

    fun markSession(id: UUID, status: UploadStatus) {
        jdbc.sql("update media.upload_sessions set status = :status, completed_at = now() where id = :id").param("status", status.name).param("id", id).update()
    }

    fun insertAssetAndJob(assetId: UUID, session: UploadSession, maxAttempts: Int) {
        jdbc.sql(
            "insert into media.assets (id, recording_id, upload_session_id, source_key, sha256, size_bytes, status) values (:id, :rec, :session, :key, :sha, :size, 'QUARANTINED')",
        )
            .param("id", assetId).param("rec", session.targetId).param("session", session.id).param("key", session.objectKey)
            .param("sha", session.sha256).param("size", session.sizeBytes)
            .update()
        jdbc.sql("insert into media.processing_jobs (id, asset_id, status, max_attempts) values (:id, :asset, 'QUEUED', :max)")
            .param("id", UUID.randomUUID()).param("asset", assetId).param("max", maxAttempts).update()
    }

    fun insertArtworkAndJob(artworkId: UUID, session: UploadSession, maxAttempts: Int) {
        jdbc.sql(
            "insert into media.artwork (id, release_id, upload_session_id, source_key, sha256, size_bytes, status) values (:id, :rel, :session, :key, :sha, :size, 'QUARANTINED')",
        )
            .param("id", artworkId).param("rel", session.targetId).param("session", session.id).param("key", session.objectKey)
            .param("sha", session.sha256).param("size", session.sizeBytes)
            .update()
        jdbc.sql("insert into media.processing_jobs (id, artwork_id, status, max_attempts) values (:id, :art, 'QUEUED', :max)")
            .param("id", UUID.randomUUID()).param("art", artworkId).param("max", maxAttempts).update()
    }

    fun artworkIdForSession(sessionId: UUID): UUID? =
        jdbc.sql("select id from media.artwork where upload_session_id = :s").param("s", sessionId).query(UUID::class.java).optional().orElse(null)

    fun latestArtworkId(releaseId: UUID): UUID? =
        jdbc.sql("select id from media.artwork where release_id = :rel order by created_at desc, id desc limit 1")
            .param("rel", releaseId).query(UUID::class.java).optional().orElse(null)

    fun rejectArtwork(artworkId: UUID, reason: String) {
        jdbc.sql("update media.artwork set status = 'REJECTED', rejection_reason = :reason, decided_at = now() where id = :id")
            .param("reason", reason.take(1000)).param("id", artworkId).update()
    }

    fun validateArtwork(artworkId: UUID, width: Int, height: Int, basePath: String) {
        jdbc.sql("update media.artwork set status = 'VALIDATED', width = :w, height = :h, base_path = :path, decided_at = now() where id = :id")
            .param("w", width).param("h", height).param("path", basePath).param("id", artworkId).update()
    }

    /**
     * Expires upload sessions that were never completed and returns their object keys for deletion, so
     * quarantine does not accumulate unscanned files.
     */
    fun expireAbandonedSessions(olderThan: Instant, limit: Int): List<String> =
        jdbc.sql(
            """
            update media.upload_sessions set status = 'EXPIRED', completed_at = now()
             where id in (select id from media.upload_sessions where status = 'AWAITING_UPLOAD' and expires_at < :cutoff
                           order by expires_at limit :limit for update skip locked)
            returning object_key
            """,
        )
            .param("cutoff", Timestamp.from(olderThan)).param("limit", limit)
            .query(String::class.java).list().filterNotNull()

    /** Claims one runnable job (queued, or running with an expired lease from a crashed worker). Safe across workers. */
    fun claimNext(workerId: String, lease: Duration): ClaimedJob? {
        data class Claim(val jobId: UUID, val assetId: UUID?, val artworkId: UUID?, val attempts: Int, val maxAttempts: Int)
        val claim = jdbc.sql(
            """
            update media.processing_jobs j set status = 'RUNNING', attempts = attempts + 1, locked_by = :worker,
                   locked_until = now() + make_interval(secs => :leaseSeconds), updated_at = now()
             where j.id = (select id from media.processing_jobs
                            where (status = 'QUEUED' and available_at <= now()) or (status = 'RUNNING' and locked_until < now())
                            order by available_at limit 1 for update skip locked)
            returning j.id, j.asset_id, j.artwork_id, j.attempts, j.max_attempts
            """,
        )
            .param("worker", workerId).param("leaseSeconds", lease.seconds.toDouble())
            .query { rs, _ -> Claim(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getObject(3, UUID::class.java), rs.getInt(4), rs.getInt(5)) }
            .optional().orElse(null) ?: return null

        claim.assetId?.let { assetId ->
            return jdbc.sql("select recording_id, source_key, sha256, size_bytes from media.assets where id = :id")
                .param("id", assetId)
                .query { rs, _ -> AudioJob(claim.jobId, assetId, rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getLong(4), claim.attempts, claim.maxAttempts) }
                .single()
        }
        val artworkId = requireNotNull(claim.artworkId) { "job ${claim.jobId} has no target" }
        return jdbc.sql("select release_id, source_key, sha256, size_bytes from media.artwork where id = :id")
            .param("id", artworkId)
            .query { rs, _ -> ArtworkJob(claim.jobId, artworkId, rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getLong(4), claim.attempts, claim.maxAttempts) }
            .single()
    }

    fun retryLater(jobId: UUID, error: String, delay: Duration) {
        jdbc.sql("update media.processing_jobs set status = 'QUEUED', locked_by = null, locked_until = null, last_error = :err, available_at = now() + make_interval(secs => :s), updated_at = now() where id = :id")
            .param("err", error.take(1000)).param("s", delay.seconds.toDouble()).param("id", jobId).update()
    }

    fun finishJob(jobId: UUID, succeeded: Boolean, error: String?) {
        jdbc.sql("update media.processing_jobs set status = :status, locked_by = null, locked_until = null, last_error = :err, updated_at = now() where id = :id")
            .param("status", if (succeeded) "SUCCEEDED" else "FAILED").param("err", error?.take(1000)).param("id", jobId).update()
    }

    fun rejectAsset(assetId: UUID, reason: String) {
        jdbc.sql("update media.assets set status = 'REJECTED', rejection_reason = :reason, decided_at = now() where id = :id")
            .param("reason", reason.take(1000)).param("id", assetId).update()
    }

    fun validateAsset(assetId: UUID, masterKey: String, probe: ProbeResult, lufs: BigDecimal?) {
        jdbc.sql(
            """
            update media.assets set status = 'VALIDATED', master_key = :master, duration_ms = :duration, source_codec = :codec,
                   sample_rate_hz = :rate, channels = :channels, integrated_lufs = :lufs, decided_at = now()
             where id = :id
            """,
        )
            .param("master", masterKey).param("duration", probe.durationMs).param("codec", probe.codec).param("rate", probe.sampleRateHz)
            .param("channels", probe.channels).param("lufs", lufs).param("id", assetId)
            .update()
    }

    fun insertRendition(assetId: UUID, r: RenditionRecord) {
        jdbc.sql(
            """
            insert into media.renditions (id, asset_id, quality, codec, bitrate_kbps, base_path, segment_count, total_bytes, manifest_sha256, tool_version, parameters)
            values (:id, :asset, :q, :codec, :kbps, :path, :segments, :bytes, :sha, :tool, :params)
            """,
        )
            .param("id", UUID.randomUUID()).param("asset", assetId).param("q", r.quality.name).param("codec", r.codec).param("kbps", r.bitrateKbps)
            .param("path", r.basePath).param("segments", r.segmentCount).param("bytes", r.totalBytes).param("sha", r.manifestSha256)
            .param("tool", r.toolVersion).param("params", r.parameters)
            .update()
    }

    fun setCurrentAsset(recordingId: UUID, assetId: UUID) {
        jdbc.sql(
            "insert into media.current_assets (recording_id, asset_id) values (:rec, :asset) on conflict (recording_id) do update set asset_id = excluded.asset_id, updated_at = now()",
        ).param("rec", recordingId).param("asset", assetId).update()
    }

    fun assetIdForSession(sessionId: UUID): UUID? =
        jdbc.sql("select id from media.assets where upload_session_id = :s").param("s", sessionId).query(UUID::class.java).optional().orElse(null)

    /** The most recently uploaded asset for a recording; older assets must not overwrite newer outcomes. */
    fun latestAssetId(recordingId: UUID): UUID? =
        jdbc.sql("select id from media.assets where recording_id = :rec order by created_at desc, id desc limit 1")
            .param("rec", recordingId).query(UUID::class.java).optional().orElse(null)

    fun currentRenditionPath(recordingId: UUID, quality: StreamQuality): String? =
        jdbc.sql(
            """
            select r.base_path from media.current_assets c
              join media.renditions r on r.asset_id = c.asset_id and r.quality = :q
             where c.recording_id = :rec
            """,
        )
            .param("rec", recordingId).param("q", quality.name).query(String::class.java).optional().orElse(null)

    fun integratedLoudness(recordingId: UUID): BigDecimal? =
        jdbc.sql("select a.integrated_lufs from media.current_assets c join media.assets a on a.id = c.asset_id where c.recording_id = :rec")
            .param("rec", recordingId).query(BigDecimal::class.java).optional().orElse(null)
}
