package com.lishadunka.playback

import com.lishadunka.catalogue.CatalogueAvailability
import com.lishadunka.catalogue.RecordingAvailability
import com.lishadunka.identity.Actor
import com.lishadunka.media.MediaDelivery
import com.lishadunka.monetization.EntitlementService
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.idempotencyKeyReused
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class StartPlayback(
    val recordingId: UUID,
    val requestedQuality: StreamQuality,
    val deviceId: String?,
    /** Resolved by the trusted edge, never from the request body. */
    val territory: String,
    val idempotencyKey: String,
)

data class PlaybackGrant(
    val playbackSessionId: UUID,
    val recordingId: UUID,
    val quality: StreamQuality,
    val playbackGrant: String,
    val mediaUrl: String,
    val expiresAt: Instant,
    /** EBU R128 integrated loudness for client-side normalization; null if not measured. */
    val integratedLufs: java.math.BigDecimal?,
)

/** Read model other modules (stream integrity) use to validate evidence against a server-issued session. */
data class PlaybackSessionView(
    val id: UUID,
    val accountId: UUID,
    val recordingId: UUID,
    val durationMs: Int,
    val territory: String,
    val createdAt: Instant,
)

/**
 * Authorizes playback (TDS §9.2): checks entitlement, publication, rights, territory and availability window,
 * then issues a short-lived grant. Audio is fetched from the CDN, never through this API.
 */
@Service
class PlaybackService(
    private val jdbc: JdbcClient,
    private val availability: CatalogueAvailability,
    private val entitlements: EntitlementService,
    private val delivery: MediaDelivery,
    private val signer: PlaybackGrantSigner,
    private val properties: PlaybackProperties,
    private val clock: Clock,
) {

    @Transactional
    fun start(actor: Actor, request: StartPlayback): PlaybackGrant {
        val requestHash = Hashing.sha256Hex("${request.recordingId}|${request.requestedQuality}|${request.deviceId}")
        existing(actor.accountId, request.idempotencyKey)?.let { (session, hash) ->
            if (hash != requestHash) throw idempotencyKeyReused()
            return grantFor(session)
        }

        val now = clock.instant()
        val playable = when (val result = availability.availabilityOf(request.recordingId, request.territory, now)) {
            is RecordingAvailability.Playable -> result
            RecordingAvailability.NotInTerritory -> throw DomainException(ErrorCode.NOT_AVAILABLE_IN_TERRITORY, "Not available in your region")
            RecordingAvailability.NotFound, RecordingAvailability.NotPlayable -> throw DomainException(ErrorCode.NOT_PLAYABLE, "Recording is not available")
        }
        val cap = entitlements.maxQuality(actor.accountId, now)
            ?: throw DomainException(ErrorCode.ENTITLEMENT_REQUIRED, "An active plan is required to stream")

        val session = Session(
            id = UUID.randomUUID(),
            recordingId = playable.recordingId,
            quality = request.requestedQuality.atMost(cap),
            expiresAt = now.plus(properties.grantTtl),
        )
        delivery.renditionPath(session.recordingId, session.quality)
            ?: throw DomainException(ErrorCode.NOT_PLAYABLE, "Recording is not available")
        jdbc.sql(
            """
            insert into playback.sessions (id, account_id, recording_id, quality, territory, duration_ms, device_id, idempotency_key, request_hash, created_at, grant_expires_at)
            values (:id, :account, :recording, :quality, :territory, :duration, :device, :key, :hash, :createdAt, :expiresAt)
            """,
        )
            .param("id", session.id).param("account", actor.accountId).param("recording", session.recordingId)
            .param("quality", session.quality.name).param("territory", request.territory).param("duration", playable.durationMs)
            .param("device", request.deviceId).param("key", request.idempotencyKey).param("hash", requestHash)
            .param("createdAt", Timestamp.from(now)).param("expiresAt", Timestamp.from(session.expiresAt))
            .update()
        return grantFor(session)
    }

    fun findSession(sessionId: UUID): PlaybackSessionView? =
        jdbc.sql("select id, account_id, recording_id, duration_ms, territory, created_at from playback.sessions where id = :id")
            .param("id", sessionId)
            .query { rs, _ ->
                PlaybackSessionView(
                    rs.getObject("id", UUID::class.java), rs.getObject("account_id", UUID::class.java),
                    rs.getObject("recording_id", UUID::class.java), rs.getInt("duration_ms"), rs.getString("territory").trim(),
                    rs.getTimestamp("created_at").toInstant(),
                )
            }
            .optional()
            .orElse(null)

    private data class Session(val id: UUID, val recordingId: UUID, val quality: StreamQuality, val expiresAt: Instant)

    private fun existing(accountId: UUID, key: String): Pair<Session, String>? =
        jdbc.sql("select id, recording_id, quality, grant_expires_at, request_hash from playback.sessions where account_id = :account and idempotency_key = :key")
            .param("account", accountId).param("key", key)
            .query { rs, _ ->
                Session(
                    rs.getObject("id", UUID::class.java), rs.getObject("recording_id", UUID::class.java),
                    StreamQuality.valueOf(rs.getString("quality")), rs.getTimestamp("grant_expires_at").toInstant(),
                ) to rs.getString("request_hash")
            }
            .optional()
            .orElse(null)

    private fun grantFor(session: Session): PlaybackGrant {
        val claims = GrantClaims(session.id, session.recordingId, session.quality, session.expiresAt)
        val token = signer.sign(claims)
        val path = delivery.renditionPath(session.recordingId, session.quality)
            ?: throw DomainException(ErrorCode.NOT_PLAYABLE, "Recording is not available")
        return PlaybackGrant(
            session.id, session.recordingId, session.quality, token, signer.mediaUrl(token, path), session.expiresAt,
            delivery.integratedLoudness(session.recordingId),
        )
    }
}
