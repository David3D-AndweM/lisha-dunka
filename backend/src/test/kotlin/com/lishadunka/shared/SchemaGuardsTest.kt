package com.lishadunka.shared

import com.lishadunka.support.IntegrationTest
import org.springframework.dao.DataAccessException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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

    private fun collection(purpose: String, plan: String?, territory: String?) =
        jdbc.sql(
            """
            insert into payments.collections (id, account_id, purpose, plan_code, provider, territory, currency, amount_minor, payer_hash, payer_hint,
                status, idempotency_key, request_hash)
            values (gen_random_uuid(), gen_random_uuid(), :purpose, :plan, 'sandbox', :t, 'ZMW', 100, 'h', '…0000', 'INITIATED', gen_random_uuid()::text, 'r')
            """,
        ).param("purpose", purpose).param("plan", plan).param("t", territory).update()

    @Test
    fun `a collection's purpose fixes its shape - subscriptions name a plan and territory, ticket orders neither`() {
        assertEquals(1, collection("SUBSCRIPTION", "PREMIUM", "ZM"))
        assertEquals(1, collection("TICKET_ORDER", null, null))
        assertFailsWith<DataAccessException>("subscription without a plan") { collection("SUBSCRIPTION", null, "ZM") }
        assertFailsWith<DataAccessException>("ticket order booked against a plan") { collection("TICKET_ORDER", "PREMIUM", "ZM") }
        assertFailsWith<DataAccessException>("unknown purpose") { collection("DONATION", null, null) }
    }


    @Test
    fun `V19 scrubs unkeyed payer and destination hashes and leaves keyed ones alone`() {
        fun row(payerHash: String): UUID = UUID.randomUUID().also { id ->
            jdbc.sql(
                """
                insert into payments.collections (id, account_id, purpose, plan_code, provider, territory, currency, amount_minor, payer_hash, payer_hint,
                    status, idempotency_key, request_hash)
                values (:id, gen_random_uuid(), 'SUBSCRIPTION', 'PREMIUM', 'sandbox', 'ZM', 'ZMW', 100, :ph, '…0000', 'SUCCEEDED', gen_random_uuid()::text, 'r')
                """,
            ).param("id", id).param("ph", payerHash).update()
        }
        val legacy = row(Hashing.sha256Hex("payer:0977000000"))
        val beneficiary = UUID.randomUUID().also { id ->
            jdbc.sql(
                """
                insert into payments.beneficiaries (id, party_id, account_id, provider, currency, destination_ciphertext, destination_hash, destination_hint, status)
                values (:id, gen_random_uuid(), gen_random_uuid(), 'sandbox', 'ZMW', 'v1:x', :h, '…0000', 'REVOKED')
                """,
            ).param("id", id).param("h", Hashing.sha256Hex("dest:0966000000")).update()
        }
        val keyed = row("v1:" + "a".repeat(64))

        val script = requireNotNull(javaClass.getResource("/db/migration/V19__scrub_unkeyed_payment_hashes.sql")).readText()
        script.lines().filterNot { it.trimStart().startsWith("--") || it.contains("lock_timeout") }.joinToString("\n")
            .split(';').map(String::trim).filter(String::isNotEmpty).forEach { jdbc.sql(it).update() }

        fun hashes(id: UUID) = jdbc.sql("select payer_hash, request_hash from payments.collections where id = :id").param("id", id)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.single()
        assertEquals("scrubbed:unkeyed" to "scrubbed:unkeyed", hashes(legacy))
        assertEquals("v1:" + "a".repeat(64) to "r", hashes(keyed))
        assertEquals("scrubbed:unkeyed", jdbc.sql("select destination_hash from payments.beneficiaries where id = :id").param("id", beneficiary).query(String::class.java).single())
    }


    @Test
    fun `every table the reconciler sweeps has an index for its unresolved rows`() {
        // The sweep runs every minute over each table; without these it degrades into repeated sequential scans.
        val expected = mapOf(
            "payments.collections" to "ix_collections_unresolved",
            "payments.payouts" to "ix_payouts_unresolved",
            "payments.refunds" to "ix_refunds_unresolved",
        )
        expected.forEach { (table, index) ->
            val definition = jdbc.sql("select indexdef from pg_indexes where schemaname = :s and tablename = :t and indexname = :i")
                .param("s", table.substringBefore('.')).param("t", table.substringAfter('.')).param("i", index)
                .query(String::class.java).optional().orElse(null)
            assertNotNull(definition, "$table has no $index")
            assertTrue("updated_at" in definition && "WHERE" in definition.uppercase(), "$index must be a partial index on updated_at: $definition")
        }
    }

    @Test
    fun `a payout's net and withholding always add up to the gross that left the payee's balance`() {
        val exists = jdbc.sql("select count(*) from pg_constraint where conname = 'ck_payout_net' and convalidated").query(Int::class.java).single()
        assertEquals(1, exists, "ck_payout_net must exist and be validated")
    }

}
