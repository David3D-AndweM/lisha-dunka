package com.lishadunka.monetization

import com.lishadunka.finance.AccountType
import com.lishadunka.finance.LedgerService
import com.lishadunka.identity.Role
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.IntegrationTest
import com.lishadunka.support.RevenueFixtures
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Captures -> entitlements and journals; settlement matching; period close (BP-05, BP-07, payment reconciliation SLO). */
class RevenueReconciliationTest : IntegrationTest() {

    @Autowired lateinit var revenue: RevenueService
    @Autowired lateinit var settlements: SettlementService
    @Autowired lateinit var closes: RevenueCloseService
    @Autowired lateinit var entitlements: EntitlementService
    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var fixtures: RevenueFixtures

    private val zmw = CurrencyCode.of("ZMW")
    private val provider = "mobilepay"

    private fun plan(): String {
        val code = "PREMIUM_${UUID.randomUUID().toString().take(6).uppercase()}"
        revenue.createPlan(fixtures.platformActor(Role.FINANCE_CONTROLLER), code, "Premium", "ZM", zmw, 11_600, 30, StreamQuality.HIGH)
        return code
    }

    private fun at(day: LocalDate, hour: Int = 10): Instant = day.atTime(hour, 0).toInstant(ZoneOffset.UTC)

    private fun capture(day: LocalDate, plan: String?, account: UUID?, gross: Long = 11_600, tax: Long = 1_600, ref: String = "pay-${UUID.randomUUID()}", occurredAt: Instant = at(day)) =
        revenue.recordCapture(
            CaptureCommand(provider, ref, if (plan != null) RevenueSource.SUBSCRIPTION else RevenueSource.OTHER, account, plan, "ZM", zmw, gross, tax, occurredAt),
            "test-adapter",
        )

    private fun balance(code: String, type: AccountType) = ledger.balance(ledger.openOrGet(code, code, type, zmw).id)

    @Test
    fun `a subscription capture grants the plan entitlement and posts clearing, revenue and tax`() {
        val listener = actorOf(newUser())
        val ref = "pay-${UUID.randomUUID()}"
        val clearingBefore = balance("PAYMENT_CLEARING:$provider:ZMW", AccountType.ASSET).amountMinor
        val taxBefore = balance("TAX_PAYABLE:ZMW", AccountType.LIABILITY).amountMinor

        capture(LocalDate.now(ZoneOffset.UTC), plan(), listener.accountId, ref = ref, occurredAt = Instant.now().minusSeconds(5))

        assertEquals(StreamQuality.HIGH, entitlements.maxQuality(listener.accountId, Instant.now()))
        assertEquals(clearingBefore + 11_600, balance("PAYMENT_CLEARING:$provider:ZMW", AccountType.ASSET).amountMinor)
        assertEquals(taxBefore + 1_600, balance("TAX_PAYABLE:ZMW", AccountType.LIABILITY).amountMinor)

        revenue.recordReversal(ReversalCommand(provider, "rf-$ref", RevenueKind.REFUND, ref, 11_600, 1_600, Instant.now()), "test-adapter")
        assertNull(entitlements.maxQuality(listener.accountId, Instant.now().plusSeconds(1)), "refund ends the entitlement")
    }

    @Test
    fun `provider retries are idempotent and over-refunds are refused`() {
        val ref = "pay-${UUID.randomUUID()}"
        val first = capture(LocalDate.of(2025, 5, 1), null, null, ref = ref)
        assertEquals(first.id, capture(LocalDate.of(2025, 5, 1), null, null, ref = ref).id)
        assertEquals(ErrorCode.IDEMPOTENCY_KEY_REUSED, assertFailsWith<DomainException> { capture(LocalDate.of(2025, 5, 1), null, null, gross = 11_700, ref = ref) }.code)

        revenue.recordReversal(ReversalCommand(provider, "rf1-$ref", RevenueKind.REFUND, ref, 10_000, 0, at(LocalDate.of(2025, 5, 2))), "t")
        val over = assertFailsWith<DomainException> {
            revenue.recordReversal(ReversalCommand(provider, "rf2-$ref", RevenueKind.CHARGEBACK, ref, 1_601, 0, at(LocalDate.of(2025, 5, 2))), "t")
        }
        assertEquals(ErrorCode.CONFLICT, over.code)
        // An all-tax reversal is valid and posts no zero-amount revenue line.
        val taxOnly = revenue.recordReversal(ReversalCommand(provider, "rf3-$ref", RevenueKind.REFUND, ref, 1_600, 1_600, at(LocalDate.of(2025, 5, 2))), "t")
        assertEquals(2, ledger.journal(taxOnly.journalId).lines.size)
    }

    @Test
    fun `settlement classifies every line and moves matched money to the bank net of fees`() {
        val day = LocalDate.of(2025, 6, 1)
        val a = capture(day, null, null)
        val b = capture(day, null, null)
        val operator = fixtures.platformActor(Role.FINANCE_OPERATOR)
        val bankBefore = balance("BANK:$provider:ZMW", AccountType.ASSET).amountMinor

        val result = settlements.import(
            operator,
            SettlementReport(provider, "rpt-${UUID.randomUUID()}", zmw, at(day.plusDays(1)), listOf(
                SettlementLine(a.providerReference, RevenueKind.CAPTURE, 11_600, 300),
                SettlementLine(a.providerReference, RevenueKind.CAPTURE, 11_600, 300),
                SettlementLine(b.providerReference, RevenueKind.CAPTURE, 11_000, 300),
                SettlementLine("not-ours", RevenueKind.CAPTURE, 500, 0),
            )),
        )

        assertEquals(1, result.matched)
        assertEquals(listOf(LineOutcome.DUPLICATE, LineOutcome.AMOUNT_MISMATCH, LineOutcome.UNKNOWN_REFERENCE), result.exceptions.map { it.second })
        assertEquals(11_300, result.settledNetMinor)
        assertEquals(bankBefore + 11_300, balance("BANK:$provider:ZMW", AccountType.ASSET).amountMinor)
        assertEquals(setOf(b.id), settlements.unmatched(listOf(a.id, b.id)), "a mismatched line never counts as reconciled")
    }

    @Test
    fun `close is refused until every entry is reconciled, then freezes the net with deductions`() {
        val day = LocalDate.of(2025, 7, 1)
        val controller = fixtures.platformActor(Role.FINANCE_CONTROLLER)
        val sale = capture(day, null, null, gross = 11_600, tax = 1_600)
        val refund = revenue.recordReversal(ReversalCommand(provider, "rf-${sale.providerReference}", RevenueKind.REFUND, sale.providerReference, 5_800, 800, at(day, 15)), "t")

        val blocked = assertFailsWith<DomainException> { closes.close(controller, "ZM", zmw, day, day) }
        assertEquals("2", blocked.details["unreconciled"])

        settlements.import(fixtures.platformActor(Role.FINANCE_OPERATOR), SettlementReport(provider, "rpt-${UUID.randomUUID()}", zmw, at(day.plusDays(1)), listOf(
            SettlementLine(sale.providerReference, RevenueKind.CAPTURE, 11_600, 300),
            SettlementLine(refund.providerReference, RevenueKind.REFUND, 5_800, 0),
        )))
        val close = closes.close(controller, "ZM", zmw, day, day)

        assertEquals(11_600, close.grossMinor)
        assertEquals(800, close.taxMinor)
        assertEquals(5_800, close.refundsMinor)
        assertEquals(300, close.feesMinor)
        assertEquals(4_700, close.netMinor)
        assertEquals(1, close.version)
        assertTrue(closes.isLatest(close))
        assertEquals(2, closes.close(controller, "ZM", zmw, day, day).version, "re-closing creates a new version")
        assertTrue(!closes.isLatest(close))
    }

    @Test
    fun `only finance can record manual revenue, and never subscription revenue`() {
        val command = CaptureCommand("adnet", "ad-${UUID.randomUUID()}", RevenueSource.ADVERTISING, null, null, "ZM", zmw, 1_000, 0, Instant.now())
        assertEquals(ErrorCode.FORBIDDEN, assertFailsWith<DomainException> { revenue.recordManualCapture(actorOf(newUser()), command) }.code)
        val subscription = command.copy(source = RevenueSource.SUBSCRIPTION, accountId = UUID.randomUUID(), planCode = plan())
        assertEquals(ErrorCode.VALIDATION_FAILED, assertFailsWith<DomainException> {
            revenue.recordManualCapture(fixtures.platformActor(Role.FINANCE_OPERATOR), subscription)
        }.code)
    }
}
