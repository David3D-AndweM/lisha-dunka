package com.lishadunka.finance

import com.lishadunka.identity.Role
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.support.IntegrationTest
import com.lishadunka.support.RevenueFixtures
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** ADR 0003: VAT 16% inclusive on sales; withholding 15% resident / 20% non-resident on payouts; rates prospective. */
class TaxServiceTest : IntegrationTest() {
    @Autowired lateinit var tax: TaxService
    @Autowired lateinit var fixtures: RevenueFixtures

    @Test
    fun `the owner's rates are in force`() {
        val now = Instant.now()
        assertEquals(1_600, tax.rateAt(TaxCode.VAT, now))
        assertEquals(1_500, tax.rateAt(TaxCode.WHT_RESIDENT, now))
        assertEquals(2_000, tax.rateAt(TaxCode.WHT_NON_RESIDENT, now))
    }

    @Test
    fun `VAT is taken out of an inclusive price, rounding to the nearest ngwee`() {
        assertEquals(1_600, TaxService.vatIncluded(11_600, 1_600))
        assertEquals(352, TaxService.vatIncluded(2_550, 1_600)) // net 2198.28 -> 2198
        assertEquals(0, TaxService.vatIncluded(0, 1_600))
        assertEquals(0, TaxService.vatIncluded(5_000, 0))
    }

    @Test
    fun `withholding is a share of the gross payout, rounding to the nearest ngwee`() {
        assertEquals(1_500, TaxService.withholding(10_000, 1_500))
        assertEquals(1_001, TaxService.withholding(5_003, 2_000)) // 1000.6 -> 1001
    }

    @Test
    fun `a finance controller can schedule a new rate, which applies only from its effective time`() {
        val controller = fixtures.platformActor(Role.FINANCE_CONTROLLER)
        val from = Instant.now().plus(30, ChronoUnit.DAYS)
        tax.schedule(controller, TaxCode.VAT, 1_700, from, "test: budget change")

        assertEquals(1_600, tax.rateAt(TaxCode.VAT, from.minusSeconds(1)))
        assertEquals(1_700, tax.rateAt(TaxCode.VAT, from))
        assertEquals(1, jdbc.sql("select count(*) from platform.audit_events where action = 'SCHEDULE_TAX_RATE' and outcome = 'SUCCEEDED' and reason like '%test: budget change%'").query(Int::class.java).single())
    }

    @Test
    fun `rates cannot be backdated, out of range, or set by anyone else`() {
        val controller = fixtures.platformActor(Role.FINANCE_CONTROLLER)
        val past = assertFailsWith<DomainException> { tax.schedule(controller, TaxCode.VAT, 1_700, Instant.now().minusSeconds(60), "backdate") }
        assertEquals(ErrorCode.VALIDATION_FAILED, past.code)
        assertFailsWith<DomainException> { tax.schedule(controller, TaxCode.VAT, 10_001, Instant.now().plusSeconds(3600), "too high") }
        assertFailsWith<DomainException> { tax.schedule(controller, TaxCode.VAT, 1_700, Instant.now().plusSeconds(3600), " ") }
        assertFailsWith<ForbiddenException> {
            tax.schedule(fixtures.platformActor(Role.FINANCE_OPERATOR), TaxCode.VAT, 1_700, Instant.now().plusSeconds(3600), "not allowed")
        }
    }
}
