package com.lishadunka.streamintegrity

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.playback.PlaybackService
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.Hashing
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

@ConfigurationProperties("lisha.integrity")
data class IntegrityProperties(
    val evidenceWindow: Duration = Duration.ofHours(6),
    val maxEventsPerRequest: Int = 50,
    val evaluationSweepIntervalMs: Long = 60_000,
)

data class EvidenceEvent(val eventKey: String, val kind: EvidenceKind, val positionMs: Int)

enum class EvidenceResult { ACCEPTED, DUPLICATE }

data class QualificationDecision(val sessionId: UUID, val policyVersion: String, val qualified: Boolean, val reason: String)

/**
 * Idempotent playback-evidence intake (INV-05, EV-05) and versioned qualification (INV-06, BP-04).
 * One decision per session per policy version means replayed evidence can never be counted twice.
 */
@Service
class StreamIntegrityService(
    private val jdbc: JdbcClient,
    private val playback: PlaybackService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
    private val properties: IntegrityProperties,
    private val clock: Clock,
) {

    @Transactional
    fun ingest(actor: Actor, sessionId: UUID, events: List<EvidenceEvent>): List<EvidenceResult> {
        require(events.isNotEmpty() && events.size <= properties.maxEventsPerRequest) { "between 1 and ${properties.maxEventsPerRequest} events per request" }
        val session = playback.findSession(sessionId)
        if (session == null || session.accountId != actor.accountId) throw ForbiddenException()

        val now = clock.instant()
        if (now.isAfter(session.createdAt.plus(properties.evidenceWindow))) {
            throw DomainException(ErrorCode.CONFLICT, "Evidence window for this session has closed")
        }
        return events.map { event ->
            require(event.eventKey.length in 1..128) { "eventKey must be 1-128 characters" }
            require(event.positionMs in 0..session.durationMs + POSITION_SLACK_MS) { "positionMs is outside the recording duration" }
            insertEvidence(sessionId, event, now)
        }
    }

    private fun insertEvidence(sessionId: UUID, event: EvidenceEvent, now: Instant): EvidenceResult {
        val hash = Hashing.sha256Hex("${event.kind}|${event.positionMs}")
        val inserted = jdbc.sql(
            """
            insert into stream_integrity.evidence (id, session_id, event_key, payload_hash, kind, position_ms, received_at)
            values (:id, :session, :key, :hash, :kind, :position, :receivedAt)
            on conflict (session_id, event_key) do nothing
            """,
        )
            .param("id", UUID.randomUUID()).param("session", sessionId).param("key", event.eventKey).param("hash", hash)
            .param("kind", event.kind.name).param("position", event.positionMs).param("receivedAt", Timestamp.from(now))
            .update()
        if (inserted == 1) return EvidenceResult.ACCEPTED

        val existingHash = jdbc.sql("select payload_hash from stream_integrity.evidence where session_id = :session and event_key = :key")
            .param("session", sessionId).param("key", event.eventKey).query(String::class.java).single()
        if (existingHash != hash) {
            throw DomainException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "eventKey was already used with different content", mapOf("eventKey" to event.eventKey))
        }
        return EvidenceResult.DUPLICATE
    }

    /** Records an approved policy version. Policies are append-only; changes are new versions (BP-04). */
    @Transactional
    fun approvePolicy(actor: Actor, policy: QualificationPolicy, effectiveFrom: Instant) {
        authorization.require(actor, Permission.MANAGE_STREAM_POLICY, ResourceRef.PLATFORM)
        jdbc.sql(
            "insert into stream_integrity.qualification_policies (version, min_played_ms, clock_tolerance_ms, effective_from, approved_by) values (:v, :min, :tol, :from, :by)",
        )
            .param("v", policy.version).param("min", policy.minPlayedMs).param("tol", policy.clockToleranceMs)
            .param("from", Timestamp.from(effectiveFrom)).param("by", actor.accountId.toString())
            .update()
        audit.succeeded(actor.accountId, "APPROVE_STREAM_POLICY", "QUALIFICATION_POLICY", policy.version)
    }

    /** The policy in force at [at]; null means no approved policy and therefore no qualification. */
    fun policyAt(at: Instant): QualificationPolicy? =
        jdbc.sql(
            "select version, min_played_ms, clock_tolerance_ms from stream_integrity.qualification_policies where effective_from <= :at order by effective_from desc, version desc limit 1",
        )
            .param("at", Timestamp.from(at))
            .query { rs, _ -> QualificationPolicy(rs.getString("version"), rs.getInt("min_played_ms"), rs.getInt("clock_tolerance_ms")) }
            .optional()
            .orElse(null)

    /**
     * Evaluates a session under the policy in force when the session started. Idempotent per (session, policy):
     * re-evaluation returns the original decision.
     */
    @Transactional
    fun evaluate(sessionId: UUID): QualificationDecision {
        val session = playback.findSession(sessionId) ?: throw DomainException(ErrorCode.NOT_FOUND, "Session not found")
        val policy = policyAt(session.createdAt)
            ?: throw DomainException(ErrorCode.POLICY_NOT_APPROVED, "No approved qualification policy is in force")
        val evidence = jdbc.sql("select kind, position_ms, received_at from stream_integrity.evidence where session_id = :id")
            .param("id", sessionId)
            .query { rs, _ -> EvidenceRecord(EvidenceKind.valueOf(rs.getString("kind")), rs.getInt("position_ms"), rs.getTimestamp("received_at").toInstant()) }
            .list()
        val outcome = QualificationEvaluator.evaluate(policy, session.createdAt, session.durationMs, evidence)

        jdbc.sql(
            """
            insert into stream_integrity.qualification_decisions
                (id, session_id, recording_id, policy_version, qualified, reason, territory, session_started_at, account_id)
            values (:id, :session, :recording, :policy, :qualified, :reason, :territory, :startedAt, :account)
            on conflict (session_id, policy_version) do nothing
            """,
        )
            .param("id", UUID.randomUUID()).param("session", sessionId).param("recording", session.recordingId)
            .param("policy", policy.version).param("qualified", outcome.qualified).param("reason", outcome.reason.name)
            .param("territory", session.territory).param("startedAt", Timestamp.from(session.createdAt)).param("account", session.accountId)
            .update()
        return decision(sessionId, policy.version)
    }

    /**
     * Qualified streams per recording for a royalty pool: sessions authorized in [territory] within
     * [fromInclusive, toExclusive). Each session counts at most once (unique decision per session and policy,
     * and only the policy in force at session start produces a decision).
     */
    fun qualifiedUsage(territory: String, fromInclusive: Instant, toExclusive: Instant): Map<UUID, Long> =
        jdbc.sql(
            """
            select recording_id, count(distinct session_id) as streams from stream_integrity.qualification_decisions
             where qualified and territory = :territory and session_started_at >= :from and session_started_at < :to
             group by recording_id
            """,
        )
            .param("territory", territory).param("from", Timestamp.from(fromInclusive)).param("to", Timestamp.from(toExclusive))
            .query { rs, _ -> rs.getObject("recording_id", UUID::class.java) to rs.getLong("streams") }
            .list()
            .toMap()

    /**
     * Chart signal: distinct (listener, UTC day) pairs with a qualified stream of each recording, so one listener
     * contributes at most one count per recording per day however often they replay it.
     */
    fun listenerDays(territory: String, fromInclusive: Instant, toExclusive: Instant): Map<UUID, Long> =
        jdbc.sql(
            """
            select recording_id, count(distinct (account_id, (session_started_at at time zone 'UTC')::date)) as listener_days
              from stream_integrity.qualification_decisions
             where qualified and territory = :territory and session_started_at >= :from and session_started_at < :to
             group by recording_id
            """,
        )
            .param("territory", territory).param("from", Timestamp.from(fromInclusive)).param("to", Timestamp.from(toExclusive))
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getLong(2) }
            .list().toMap()

    fun qualifiedCount(recordingId: UUID): Int =
        jdbc.sql("select count(*) from stream_integrity.qualification_decisions where recording_id = :id and qualified")
            .param("id", recordingId).query(Int::class.java).single()

    private fun decision(sessionId: UUID, policyVersion: String): QualificationDecision =
        jdbc.sql("select qualified, reason from stream_integrity.qualification_decisions where session_id = :s and policy_version = :p")
            .param("s", sessionId).param("p", policyVersion)
            .query { rs, _ -> QualificationDecision(sessionId, policyVersion, rs.getBoolean("qualified"), rs.getString("reason")) }
            .single()

    private companion object {
        /** Players may report a final position marginally past the nominal duration. */
        const val POSITION_SLACK_MS = 5_000
    }
}
