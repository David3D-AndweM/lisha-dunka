package com.lishadunka.rights

import com.lishadunka.catalogue.CatalogueAvailability
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

enum class RightsSnapshotStatus { PENDING, APPROVED, DISPUTED, SUPERSEDED }

data class SplitShare(val partyId: UUID, val basisPoints: Int)

data class RightsProposal(
    val territories: Set<String>,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val evidenceRef: String,
    val splits: List<SplitShare>,
) {
    init {
        require(territories.isNotEmpty() && territories.all { it.matches(Regex("^[A-Z]{2}$")) }) { "territories must be ISO 3166-1 alpha-2 codes" }
        require(effectiveTo == null || !effectiveTo.isBefore(effectiveFrom)) { "effectiveTo must not precede effectiveFrom" }
        require(evidenceRef.isNotBlank() && evidenceRef.length <= 500) { "evidenceRef is required (max 500 chars)" }
        require(splits.isNotEmpty()) { "at least one split is required" }
        require(splits.map { it.partyId }.toSet().size == splits.size) { "a party may appear only once" }
        require(splits.all { it.basisPoints in 1..TOTAL_BASIS_POINTS }) { "each split must be 1..$TOTAL_BASIS_POINTS basis points" }
        require(splits.sumOf { it.basisPoints } == TOTAL_BASIS_POINTS) { "splits must total exactly $TOTAL_BASIS_POINTS basis points" }
    }
}

/** Read model consumed by the royalty module. */
data class RecordingRights(
    val snapshotId: UUID,
    val recordingId: UUID,
    val version: Int,
    val status: RightsSnapshotStatus,
    val territories: Set<String>,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val splits: List<SplitShare>,
)

const val TOTAL_BASIS_POINTS = 10_000

/**
 * Who is owed what for each recording (BP-02, INV-03). Artists propose versioned splits with evidence;
 * an independent rights reviewer approves or disputes. Approving a version supersedes older approved versions.
 * Nothing here ever defaults an uploader to 100%.
 */
@Service
class RightsService(
    private val jdbc: JdbcClient,
    private val catalogue: CatalogueAvailability,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
) {

    /** Creates a payee. An actor may link a party only to their own account; others are linked later by invitation. */
    @Transactional
    fun createParty(actor: Actor, displayName: String, linkToSelf: Boolean): UUID {
        val name = displayName.trim()
        require(name.length in 1..200) { "displayName must be 1-200 characters" }
        val id = UUID.randomUUID()
        jdbc.sql("insert into rights.parties (id, display_name, account_id, created_by) values (:id, :name, :account, :by)")
            .param("id", id).param("name", name).param("account", if (linkToSelf) actor.accountId else null).param("by", actor.accountId)
            .update()
        audit.succeeded(actor.accountId, "CREATE_PARTY", "RIGHTS_PARTY", id.toString())
        return id
    }

    @Transactional
    fun propose(actor: Actor, recordingId: UUID, proposal: RightsProposal): UUID {
        val artistId = catalogue.owningArtist(recordingId) ?: run {
            audit.denied(actor.accountId, "PROPOSE_RIGHTS", "RECORDING", recordingId.toString())
            throw ForbiddenException()
        }
        authorization.require(actor, Permission.EDIT_CATALOGUE, ResourceRef.artist(artistId))
        requirePartiesExist(proposal.splits.map { it.partyId })

        // Serialize version allocation per recording.
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))").param("key", "rights:$recordingId").query().singleRow()
        val version = 1 + jdbc.sql("select coalesce(max(version), 0) from rights.snapshots where recording_id = :id")
            .param("id", recordingId).query(Int::class.java).single()

        val id = UUID.randomUUID()
        jdbc.sql(
            """
            insert into rights.snapshots (id, recording_id, version, status, territories, effective_from, effective_to, evidence_ref, proposed_by)
            values (:id, :recording, :version, 'PENDING', :territories, :from, :to, :evidence, :by)
            """,
        )
            .param("id", id).param("recording", recordingId).param("version", version)
            .param("territories", proposal.territories.sorted().toTypedArray()).param("from", proposal.effectiveFrom)
            .param("to", proposal.effectiveTo).param("evidence", proposal.evidenceRef.trim()).param("by", actor.accountId)
            .update()
        proposal.splits.forEach { split ->
            jdbc.sql("insert into rights.splits (snapshot_id, party_id, basis_points) values (:s, :p, :bps)")
                .param("s", id).param("p", split.partyId).param("bps", split.basisPoints).update()
        }
        audit.succeeded(actor.accountId, "PROPOSE_RIGHTS", "RIGHTS_SNAPSHOT", id.toString(), "recording $recordingId v$version")
        return id
    }

    @Transactional
    fun decide(actor: Actor, snapshotId: UUID, decision: RightsSnapshotStatus, reason: String): RecordingRights {
        require(decision == RightsSnapshotStatus.APPROVED || decision == RightsSnapshotStatus.DISPUTED) { "decision must be APPROVED or DISPUTED" }
        require(reason.isNotBlank() && reason.length <= 1000) { "a reason (max 1000 chars) is required" }
        authorization.require(actor, Permission.APPROVE_RIGHTS, ResourceRef.PLATFORM)

        val (status, proposedBy, recordingId) = jdbc.sql("select status, proposed_by, recording_id from rights.snapshots where id = :id for update")
            .param("id", snapshotId)
            .query { rs, _ -> Triple(RightsSnapshotStatus.valueOf(rs.getString(1)), rs.getObject(2, UUID::class.java), rs.getObject(3, UUID::class.java)) }
            .optional()
            .orElseThrow { NotFoundException("Rights snapshot") }

        if (proposedBy == actor.accountId) throw DomainException(ErrorCode.FORBIDDEN, "A proposer cannot review their own rights statement")
        val allowed = status == RightsSnapshotStatus.PENDING || (status == RightsSnapshotStatus.APPROVED && decision == RightsSnapshotStatus.DISPUTED)
        if (!allowed) throw DomainException(ErrorCode.CONFLICT, "Rights snapshot cannot move from $status to $decision")

        jdbc.sql("update rights.snapshots set status = :status, reviewed_by = :by, reviewed_at = now(), review_reason = :reason where id = :id")
            .param("status", decision.name).param("by", actor.accountId).param("reason", reason.trim()).param("id", snapshotId).update()
        if (decision == RightsSnapshotStatus.APPROVED) {
            jdbc.sql(
                "update rights.snapshots set status = 'SUPERSEDED' where recording_id = :recording and status = 'APPROVED' and id <> :id",
            ).param("recording", recordingId).param("id", snapshotId).update()
        }
        audit.succeeded(actor.accountId, "RIGHTS_$decision", "RIGHTS_SNAPSHOT", snapshotId.toString(), reason)
        return snapshotsFor(setOf(recordingId)).single { it.snapshotId == snapshotId }
    }

    /** Live (non-superseded) rights statements for the given recordings. */
    fun snapshotsFor(recordingIds: Collection<UUID>): List<RecordingRights> {
        if (recordingIds.isEmpty()) return emptyList()
        val splits = jdbc.sql(
            """
            select sp.snapshot_id, sp.party_id, sp.basis_points from rights.splits sp
              join rights.snapshots s on s.id = sp.snapshot_id
             where s.recording_id = any(:ids) and s.status <> 'SUPERSEDED'
            """,
        )
            .param("ids", recordingIds.toTypedArray())
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to SplitShare(rs.getObject(2, UUID::class.java), rs.getInt(3)) }
            .list()
            .groupBy({ it.first }, { it.second })

        return jdbc.sql(
            """
            select id, recording_id, version, status, territories, effective_from, effective_to
              from rights.snapshots where recording_id = any(:ids) and status <> 'SUPERSEDED'
             order by recording_id, version
            """,
        )
            .param("ids", recordingIds.toTypedArray())
            .query { rs, _ ->
                val id = rs.getObject("id", UUID::class.java)
                @Suppress("UNCHECKED_CAST")
                RecordingRights(
                    snapshotId = id,
                    recordingId = rs.getObject("recording_id", UUID::class.java),
                    version = rs.getInt("version"),
                    status = RightsSnapshotStatus.valueOf(rs.getString("status")),
                    territories = (rs.getArray("territories").array as Array<String>).toSet(),
                    effectiveFrom = rs.getObject("effective_from", LocalDate::class.java),
                    effectiveTo = rs.getObject("effective_to", LocalDate::class.java),
                    splits = splits[id].orEmpty().sortedBy { it.partyId },
                )
            }
            .list()
    }

    /** Payee parties linked to an account, used to scope royalty statements. */
    fun partiesOf(accountId: UUID): Set<UUID> =
        jdbc.sql("select id from rights.parties where account_id = :a").param("a", accountId).query(UUID::class.java).list().filterNotNull().toSet()

    private fun requirePartiesExist(partyIds: List<UUID>) {
        val found = jdbc.sql("select count(*) from rights.parties where id = any(:ids)")
            .param("ids", partyIds.toTypedArray()).query(Int::class.java).single()
        if (found != partyIds.size) throw DomainException(ErrorCode.VALIDATION_FAILED, "Every split must reference an existing party")
    }
}
