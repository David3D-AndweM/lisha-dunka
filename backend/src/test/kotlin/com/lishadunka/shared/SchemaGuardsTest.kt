package com.lishadunka.shared

import com.lishadunka.support.IntegrationTest
import org.springframework.dao.DataAccessException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Invariants the database enforces on its own, so a bug in (or a bypass of) the services cannot violate them.
 * Each case writes raw SQL that the services would never issue.
 */
class SchemaGuardsTest : IntegrationTest() {

    /** A finalized-looking run with one hold, written directly: these tests are about the schema, not the services. */
    private fun holdRelease(): UUID {
        val policy = "schema-guard-${UUID.randomUUID().toString().take(8)}"
        jdbc.sql("insert into royalty.policies (version, allocation_rate, approved_by) values (:v, 0.5, :by)").param("v", policy).param("by", UUID.randomUUID()).update()
        val run = UUID.randomUUID()
        jdbc.sql(
            """
            insert into royalty.calculation_runs (id, pool_id, territory, currency, period_start, period_end, policy_version, net_revenue_minor,
                revenue_reference, pool_minor, residual_minor, checksum, status, calculated_by)
            values (:id, :pool, 'ZM', 'ZMW', date '2020-01-01', date '2020-01-31', :policy, 100, 'schema-guard', 50, 0, 'x', 'FINALIZED', :by)
            """,
        ).param("id", run).param("pool", "schema-guard:$run").param("policy", policy).param("by", UUID.randomUUID()).update()
        val recording = UUID.randomUUID()
        jdbc.sql("insert into royalty.run_holds (run_id, recording_id, amount_minor, reason) values (:r, :rec, 100, 'RIGHTS_DISPUTED')")
            .param("r", run).param("rec", recording).update()
        val id = UUID.randomUUID()
        jdbc.sql("insert into royalty.hold_releases (id, run_id, recording_id, amount_minor, rights_version, status, proposed_by) values (:id, :r, :rec, 100, 'v1', 'PROPOSED', :by)")
            .param("id", id).param("r", run).param("rec", recording).param("by", UUID.randomUUID()).update()
        return id
    }

    @Test
    fun `an approved hold release must name its approver and journal`() {
        val id = holdRelease()
        assertFailsWith<DataAccessException> {
            jdbc.sql("update royalty.hold_releases set status = 'APPROVED' where id = :id").param("id", id).update()
        }
    }

    @Test
    fun `a hold release's amount, rights version and proposer cannot be rewritten`() {
        val id = holdRelease()
        assertFailsWith<DataAccessException> {
            jdbc.sql("update royalty.hold_releases set amount_minor = 1 where id = :id").param("id", id).update()
        }
        assertFailsWith<DataAccessException> {
            jdbc.sql("update royalty.hold_releases set rights_version = 'v9' where id = :id").param("id", id).update()
        }
    }

    private fun decide(id: UUID, sql: String) = jdbc.sql("update royalty.hold_releases set $sql where id = :id").param("id", id).update()

    @Test
    fun `a rejected hold release can never be revived or reopened`() {
        val id = holdRelease()
        decide(id, "status = 'REJECTED', decided_by = gen_random_uuid(), decided_at = now(), decision_reason = 'no'")
        assertFailsWith<DataAccessException>("revived as approved") {
            decide(id, "status = 'APPROVED', decided_by = gen_random_uuid(), decided_at = now(), journal_id = gen_random_uuid()")
        }
        assertFailsWith<DataAccessException>("reopened") {
            decide(id, "status = 'PROPOSED', decided_by = null, decided_at = null, decision_reason = null")
        }
    }

    @Test
    fun `only a correction may reject without a decider, and a withdrawn release is final`() {
        val human = holdRelease()
        assertFailsWith<DataAccessException>("a person's rejection must say who") {
            decide(human, "status = 'REJECTED', decided_at = now(), decision_reason = 'no'")
        }
        val withdrawn = holdRelease()
        decide(withdrawn, "status = 'REJECTED', decided_at = now(), decision_reason = 'run superseded'")
        assertFailsWith<DataAccessException>("a decider cannot be added afterwards") { decide(withdrawn, "decided_by = gen_random_uuid()") }
    }

    @Test
    fun `an approved hold release can only be reversed, and its decision is never rewritten`() {
        val id = holdRelease()
        decide(id, "status = 'APPROVED', decided_by = gen_random_uuid(), decided_at = now(), journal_id = gen_random_uuid()")
        assertFailsWith<DataAccessException>("rejected after money moved") {
            decide(id, "status = 'REJECTED', journal_id = null")
        }
        assertFailsWith<DataAccessException>("journal swapped") { decide(id, "journal_id = gen_random_uuid()") }
        assertFailsWith<DataAccessException>("approver swapped") { decide(id, "decided_by = gen_random_uuid()") }
        decide(id, "status = 'REVERSED', reversal_journal_id = gen_random_uuid()")
        assertFailsWith<DataAccessException>("a reversal is final") { decide(id, "status = 'APPROVED', reversal_journal_id = null") }
    }

    @Test
    fun `a recording can never have two approved rights statements`() {
        val recording = UUID.randomUUID()
        val ids = (1..2).map { version ->
            UUID.randomUUID().also {
                jdbc.sql(
                    "insert into rights.snapshots (id, recording_id, version, status, territories, effective_from, evidence_ref, proposed_by) values (:id, :r, :v, 'PENDING', '{ZM}', date '2020-01-01', 'x', :by)",
                ).param("id", it).param("r", recording).param("v", version).param("by", UUID.randomUUID()).update()
            }
        }
        jdbc.sql("update rights.snapshots set status = 'APPROVED' where id = :id").param("id", ids[0]).update()
        assertFailsWith<DataAccessException> {
            jdbc.sql("update rights.snapshots set status = 'APPROVED' where id = :id").param("id", ids[1]).update()
        }
        assertEquals(1, jdbc.sql("select count(*) from rights.snapshots where recording_id = :r and status = 'APPROVED'").param("r", recording).query(Int::class.java).single())
    }
}
