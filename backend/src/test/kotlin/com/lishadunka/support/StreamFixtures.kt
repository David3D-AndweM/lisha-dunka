package com.lishadunka.support

import com.lishadunka.identity.Actor
import com.lishadunka.identity.Role
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.playback.PlaybackService
import com.lishadunka.playback.StartPlayback
import com.lishadunka.streamintegrity.EvidenceEvent
import com.lishadunka.streamintegrity.EvidenceKind
import com.lishadunka.streamintegrity.QualificationPolicy
import com.lishadunka.streamintegrity.StreamIntegrityService
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** Qualified streams through the real path: entitlement -> playback grant -> evidence -> qualification. */
@Component
class StreamFixtures(
    private val playback: PlaybackService,
    private val integrity: StreamIntegrityService,
    private val revenueFixtures: RevenueFixtures,
    private val jdbc: JdbcClient,
) {
    private fun ensureStreamPolicy() {
        if (integrity.policyAt(Instant.parse("2019-06-01T00:00:00Z")) != null) return
        integrity.approvePolicy(revenueFixtures.platformActor(Role.INTEGRITY_OWNER), QualificationPolicy("fixture-stream-policy", 30_000, 2_000), Instant.parse("2019-01-01T00:00:00Z"))
    }

    fun entitledListener(listener: Actor): Actor {
        jdbc.sql("insert into monetization.entitlements (id, account_id, plan_code, max_quality, valid_from, valid_to, source_ref) values (:id, :a, 'PREMIUM', 'HIGH', now() - interval '1 hour', now() + interval '1 hour', :ref)")
            .param("id", UUID.randomUUID()).param("a", listener.accountId).param("ref", "fixture-${UUID.randomUUID()}").update()
        return listener
    }

    /** One qualified stream by [listener] of [recordingId], attributed to [day] (UTC) in [territory]. */
    fun qualifiedStream(listener: Actor, recordingId: UUID, day: LocalDate, territory: String = "ZM", hour: Int = 12) {
        ensureStreamPolicy()
        val grant = playback.start(listener, StartPlayback(recordingId, StreamQuality.STANDARD, null, territory, "play-${UUID.randomUUID()}"))
        integrity.ingest(listener, grant.playbackSessionId, listOf(EvidenceEvent("s", EvidenceKind.START, 0), EvidenceEvent("p", EvidenceKind.PROGRESS, 31_000)))
        jdbc.sql("update playback.sessions set created_at = :at where id = :id")
            .param("at", Timestamp.from(day.atTime(hour, 0).toInstant(ZoneOffset.UTC))).param("id", grant.playbackSessionId).update()
        check(integrity.evaluate(grant.playbackSessionId).qualified) { "fixture stream did not qualify" }
    }
}
