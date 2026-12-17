package com.lishadunka.payments

import com.lishadunka.finance.AccountType
import com.lishadunka.finance.JournalLine
import com.lishadunka.finance.JournalRequest
import com.lishadunka.finance.LedgerService
import com.lishadunka.finance.Side
import com.lishadunka.identity.Actor
import com.lishadunka.identity.Role
import com.lishadunka.rights.RightsService
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.IntegrationTest
import com.lishadunka.support.RevenueFixtures
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.post
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Payout lifecycle, separation of duties, ledger effects and provider failure modes (BP-08, EV-09, EV-13). */
class PayoutTest : IntegrationTest() {

    @Autowired lateinit var beneficiaries: BeneficiaryService
    @Autowired lateinit var payouts: PayoutService
    @Autowired lateinit var reconciler: PaymentReconciler
    @Autowired lateinit var providers: PaymentProviders
    @Autowired lateinit var rights: RightsService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var fixtures: RevenueFixtures

    private val sandbox get() = providers.get("sandbox") as SandboxPaymentProvider
    private val zmw = CurrencyCode.of("ZMW")

    private data class Payee(val actor: Actor, val partyId: UUID)

    /** A payee whose party is owed [owed] ngwee, with a verified beneficiary whose destination ends in [lastDigit]. */
    private fun payee(owed: Long = 100_000, lastDigit: Char = '0', residency: TaxResidency = TaxResidency.RESIDENT): Payee {
        val actor = actorOf(newUser())
        val party = rights.createParty(actor, "Payee", linkToSelf = true)
        val expense = ledger.openOrGet("ROYALTY_EXPENSE:ZMW", "ROYALTY_EXPENSE:ZMW", AccountType.EXPENSE, zmw).id
        ledger.post(JournalRequest("TEST-ACCRUAL", "accrual-$party", "test accrual", "test", listOf(
            JournalLine(expense, zmw, Side.DEBIT, owed),
            JournalLine(payable(party), zmw, Side.CREDIT, owed),
        )))
        val beneficiary = beneficiaries.register(actor, party, "sandbox", zmw, "096600000$lastDigit")
        beneficiaries.decide(fixtures.platformActor(Role.FINANCE_OPERATOR), beneficiary.id, approve = true, verificationRef = "KYC-${UUID.randomUUID()}", taxResidency = residency)
        return Payee(actor, party)
    }

    private fun payable(party: UUID) = ledger.openOrGet("ARTIST_PAYABLE:$party:ZMW", "p", AccountType.LIABILITY, zmw).id
    private fun owed(party: UUID) = ledger.balance(payable(party)).amountMinor

    private fun reviewedPayout(p: Payee, amount: Long): UUID {
        val payout = payouts.request(p.actor, p.partyId, zmw, amount, "po-${UUID.randomUUID()}")
        payouts.review(fixtures.platformActor(Role.FINANCE_OPERATOR), payout.id, approve = true, reason = "balance and KYC checked")
        return payout.id
    }

    private fun agePayout(id: UUID) =
        jdbc.sql("update payments.payouts set updated_at = now() - interval '10 minutes', last_checked_at = null where id = :id").param("id", id).update()

    @Test
    fun `reviewed and approved payout moves funds to transit, then to bank on settlement`() {
        val p = payee()
        val bankBefore = ledger.balance(ledger.openOrGet("BANK:sandbox:ZMW", "BANK:sandbox:ZMW", AccountType.ASSET, zmw).id).amountMinor

        val id = reviewedPayout(p, 60_000)
        assertEquals(PayoutStatus.SUBMITTED, payouts.approveAndSubmit(fixtures.platformActor(Role.FINANCE_CONTROLLER), id).status)
        assertEquals(40_000, owed(p.partyId))

        sandbox.settle(WebhookSubject.PAYOUT, id, Instant.now())
        val (headers, body) = sandbox.signedWebhook(WebhookSubject.PAYOUT, id, "evt-${UUID.randomUUID()}", Instant.now())
        mockMvc.post("/api/v1/webhooks/sandbox") { headers.forEach { (k, v) -> header(k, v) }; content = body }
            .andExpect { status { isOk() }; jsonPath("$.outcome") { value("APPLIED") } }

        assertEquals(PayoutStatus.SETTLED, payouts.view(id).status)
        assertEquals(bankBefore - 51_000, ledger.balance(ledger.openOrGet("BANK:sandbox:ZMW", "BANK:sandbox:ZMW", AccountType.ASSET, zmw).id).amountMinor,
            "the payee receives the payout less 15% withholding (resident)")
    }

    @Test
    fun `requests cannot exceed what is owed, including other open requests`() {
        val p = payee(owed = 100_000)
        payouts.request(p.actor, p.partyId, zmw, 60_000, "po-${UUID.randomUUID()}")
        val over = assertFailsWith<DomainException> { payouts.request(p.actor, p.partyId, zmw, 50_000, "po-${UUID.randomUUID()}") }
        assertEquals(ErrorCode.CONFLICT, over.code)
        assertEquals("40000", over.details["availableMinor"])
    }

    @Test
    fun `concurrent requests cannot overdraw the balance`() {
        val p = payee(owed = 100_000)
        val pool = Executors.newFixedThreadPool(10)
        val go = CountDownLatch(1)
        val results = (1..10).map {
            pool.submit<Result<PayoutView>> { go.await(); runCatching { payouts.request(p.actor, p.partyId, zmw, 20_000, "po-${UUID.randomUUID()}") } }
        }
        go.countDown()
        val outcomes = results.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(5, outcomes.count { it.isSuccess })
        assertEquals(0L, payouts.availableMinor(p.partyId, zmw))
    }

    @Test
    fun `payee, reviewer and approver must be three different people`() {
        val p = payee()
        grantsFor(p.actor, Role.FINANCE_OPERATOR, Role.FINANCE_CONTROLLER)
        val strongPayee = p.actor.copy(strongAuthentication = true)
        val payout = payouts.request(p.actor, p.partyId, zmw, 10_000, "po-${UUID.randomUUID()}")
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { payouts.review(strongPayee, payout.id, true, "self") }.code)

        val both = fixtures.platformActor(Role.FINANCE_OPERATOR, Role.FINANCE_CONTROLLER)
        payouts.review(both, payout.id, true, "checked")
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { payouts.approveAndSubmit(both, payout.id) }.code)
        assertEquals(PayoutStatus.REVIEWED, payouts.view(payout.id).status, "a refused approval changes nothing")
    }

    @Test
    fun `provider rejection reverses the transit journal and restores the balance`() {
        val p = payee(lastDigit = '5')
        val id = reviewedPayout(p, 30_000)

        val result = payouts.approveAndSubmit(fixtures.platformActor(Role.FINANCE_CONTROLLER), id)

        assertEquals(PayoutStatus.FAILED, result.status)
        assertEquals(100_000, owed(p.partyId))
    }

    @Test
    fun `an unknown outcome is never resubmitted and resolves by query`() {
        val p = payee(lastDigit = '7')
        val id = reviewedPayout(p, 30_000)
        assertEquals(PayoutStatus.UNKNOWN, payouts.approveAndSubmit(fixtures.platformActor(Role.FINANCE_CONTROLLER), id).status)
        assertEquals(70_000, owed(p.partyId), "funds stay in transit while the outcome is unknown")

        agePayout(id)
        reconciler.reconcilePayouts()

        assertEquals(PayoutStatus.FAILED, payouts.view(id).status)
        assertEquals(100_000, owed(p.partyId))
    }

    @Test
    fun `minimums, currency enablement and beneficiary ownership are enforced`() {
        val p = payee()
        assertEquals(ErrorCode.VALIDATION_FAILED, assertFailsWith<DomainException> { payouts.request(p.actor, p.partyId, zmw, 4_999, "po-${UUID.randomUUID()}") }.code)
        assertEquals(ErrorCode.POLICY_NOT_APPROVED, assertFailsWith<DomainException> {
            payouts.request(p.actor, p.partyId, CurrencyCode.of("USD"), 10_000, "po-${UUID.randomUUID()}")
        }.code)
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { payouts.request(actorOf(newUser()), p.partyId, zmw, 10_000, "po-${UUID.randomUUID()}") }.code)
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { beneficiaries.register(actorOf(newUser()), p.partyId, "sandbox", zmw, "0966111111") }.code)
        assertEquals(ErrorCode.CONFLICT, assertFailsWith<DomainException> { beneficiaries.register(p.actor, p.partyId, "sandbox", zmw, "0966222222") }.code)

        val stored = jdbc.sql("select destination_ciphertext from payments.beneficiaries where party_id = :p").param("p", p.partyId).query(String::class.java).single()
        assertTrue(stored.startsWith("v1:") && "0966000000" !in stored, "destination is encrypted at rest")
    }

    @Test
    fun `approval is refused and committed as rejected if the payable shrank`() {
        val p = payee(owed = 50_000)
        val id = reviewedPayout(p, 40_000)
        val expense = ledger.openOrGet("ROYALTY_EXPENSE:ZMW", "ROYALTY_EXPENSE:ZMW", AccountType.EXPENSE, zmw).id
        ledger.post(JournalRequest("TEST-CORRECTION", "corr-$id", "royalty correction", "test", listOf(
            JournalLine(payable(p.partyId), zmw, Side.DEBIT, 20_000),
            JournalLine(expense, zmw, Side.CREDIT, 20_000),
        )))

        assertEquals(PayoutStatus.REJECTED, payouts.approveAndSubmit(fixtures.platformActor(Role.FINANCE_CONTROLLER), id).status)
        assertEquals(30_000, owed(p.partyId))
    }

    @Autowired lateinit var grants: com.lishadunka.identity.GrantService

    private fun grantsFor(actor: Actor, vararg roles: Role) = roles.forEach { grants.grantPlatformRoleBySystem(actor.accountId, it, "test fixture") }

    @Test
    fun `a payout destination is stored encrypted and fingerprinted with a key, never as a reversible hash`() {
        val actor = actorOf(newUser())
        val party = rights.createParty(actor, "Payee", linkToSelf = true)
        val registered = beneficiaries.register(actor, party, "sandbox", zmw, "0966000123")
        val (ciphertext, hash) = jdbc.sql("select destination_ciphertext, destination_hash from payments.beneficiaries where id = :id").param("id", registered.id)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.single()

        assertTrue("0966000123" !in ciphertext)
        assertTrue(hash.startsWith("v1:"), hash)
        assertTrue(com.lishadunka.shared.Hashing.sha256Hex("dest:0966000123") !in hash)
    }


    private fun whtPayable() = ledger.balance(ledger.openOrGet("WHT_PAYABLE:ZMW", "WHT_PAYABLE:ZMW", AccountType.LIABILITY, zmw).id).amountMinor

    @Test
    fun `withholding is deducted at the payee's rate and owed to the tax authority (ADR 0003)`() {
        val resident = payee()
        val nonResident = payee(residency = TaxResidency.NON_RESIDENT)
        val before = whtPayable()

        val r = reviewedPayout(resident, 10_000)
        val n = reviewedPayout(nonResident, 10_000)
        val controller = fixtures.platformActor(Role.FINANCE_CONTROLLER)
        val rv = payouts.approveAndSubmit(controller, r)
        val nv = payouts.approveAndSubmit(controller, n)

        assertEquals(listOf(1_500L, 8_500L), listOf(rv.withholdingMinor, rv.netMinor))
        assertEquals(listOf(2_000L, 8_000L), listOf(nv.withholdingMinor, nv.netMinor))
        assertEquals(before + 3_500, whtPayable())
        assertEquals(90_000, owed(resident.partyId), "the full gross leaves the payee's balance")

        sandbox.settle(WebhookSubject.PAYOUT, r, Instant.now())
        agePayout(r)
        reconciler.reconcilePayouts()
        assertEquals(PayoutStatus.SETTLED, payouts.view(r).status, "the provider paid the net amount, which is what was sent")
    }

    @Test
    fun `a failed payout restores the whole gross to the payee and takes the withholding back`() {
        val p = payee(lastDigit = '5') // the sandbox refuses this destination at submission
        val before = whtPayable()
        val id = reviewedPayout(p, 10_000)
        assertEquals(PayoutStatus.FAILED, payouts.approveAndSubmit(fixtures.platformActor(Role.FINANCE_CONTROLLER), id).status)
        assertEquals(100_000, owed(p.partyId))
        assertEquals(before, whtPayable())
    }

    @Test
    fun `a beneficiary cannot be verified without recording the payee's tax residency`() {
        val actor = actorOf(newUser())
        val party = rights.createParty(actor, "Payee", linkToSelf = true)
        val b = beneficiaries.register(actor, party, "sandbox", zmw, "0966000777")
        val ex = assertFailsWith<DomainException> {
            beneficiaries.decide(fixtures.platformActor(Role.FINANCE_OPERATOR), b.id, approve = true, verificationRef = "KYC-1", taxResidency = null)
        }
        assertEquals(ErrorCode.VALIDATION_FAILED, ex.code)
    }


    @Test
    fun `a beneficiary verified before residency was recorded is withheld at the higher rate, never under-withheld`() {
        val p = payee()
        jdbc.sql("update payments.beneficiaries set tax_residency = null where party_id = :p").param("p", p.partyId).update()
        val id = reviewedPayout(p, 10_000)

        val view = payouts.approveAndSubmit(fixtures.platformActor(Role.FINANCE_CONTROLLER), id)

        assertEquals(listOf(2_000L, 8_000L), listOf(view.withholdingMinor, view.netMinor), "the non-resident rate applies until finance records a residency")
    }

}
