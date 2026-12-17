package com.lishadunka.finance

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

enum class TaxCode { VAT, WHT_RESIDENT, WHT_NON_RESIDENT }

data class TaxRate(val code: TaxCode, val rateBps: Int, val effectiveFrom: Instant, val reason: String)

/**
 * Tax rates with effective dates (ADR 0003). Rates are scheduled, never edited, so past calculations are
 * reproducible; only a finance controller may schedule one, and never with a past effective time.
 */
@Service
class TaxService(
    private val jdbc: JdbcClient,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
    private val clock: Clock,
) {
    /** The rate in force at [at], in basis points. */
    fun rateAt(code: TaxCode, at: Instant): Int =
        jdbc.sql("select rate_bps from finance.tax_rates where code = :c and effective_from <= :at order by effective_from desc limit 1")
            .param("c", code.name).param("at", Timestamp.from(at)).query(Int::class.java).optional()
            .orElseThrow { DomainException(ErrorCode.POLICY_NOT_APPROVED, "No $code rate is in force") }

    fun history(code: TaxCode): List<TaxRate> =
        jdbc.sql("select code, rate_bps, effective_from, reason from finance.tax_rates where code = :c order by effective_from")
            .param("c", code.name)
            .query { rs, _ -> TaxRate(TaxCode.valueOf(rs.getString(1)), rs.getInt(2), rs.getTimestamp(3).toInstant(), rs.getString(4)) }.list()

    @Transactional
    fun schedule(actor: Actor, code: TaxCode, rateBps: Int, effectiveFrom: Instant, reason: String): TaxRate {
        authorization.require(actor, Permission.MANAGE_TAX, ResourceRef.PLATFORM)
        if (rateBps !in 0..MAX_BPS) throw DomainException(ErrorCode.VALIDATION_FAILED, "Rate must be between 0 and $MAX_BPS basis points")
        if (reason.isBlank() || reason.length > MAX_REASON) throw DomainException(ErrorCode.VALIDATION_FAILED, "A reason (up to $MAX_REASON characters) is required")
        if (!effectiveFrom.isAfter(clock.instant())) throw DomainException(ErrorCode.VALIDATION_FAILED, "Tax rates can only change from a future time")
        jdbc.sql("insert into finance.tax_rates (code, rate_bps, effective_from, set_by, reason) values (:c, :r, :f, :by, :reason)")
            .param("c", code.name).param("r", rateBps).param("f", Timestamp.from(effectiveFrom)).param("by", actor.accountId).param("reason", reason.trim())
            .update()
        audit.succeeded(actor.accountId, "SCHEDULE_TAX_RATE", "TAX_RATE", code.name, "$rateBps bps from $effectiveFrom: ${reason.trim()}")
        return TaxRate(code, rateBps, effectiveFrom, reason.trim())
    }

    companion object {
        const val MAX_BPS = 10_000
        private const val MAX_REASON = 500

        /** VAT contained in a VAT-inclusive [grossMinor]: gross minus gross/(1+rate), net rounded half-up. */
        fun vatIncluded(grossMinor: Long, rateBps: Int): Long {
            if (grossMinor == 0L || rateBps == 0) return 0
            val net = BigDecimal.valueOf(grossMinor).multiply(BigDecimal.valueOf(MAX_BPS.toLong()))
                .divide(BigDecimal.valueOf(MAX_BPS.toLong() + rateBps), 0, RoundingMode.HALF_UP).longValueExact()
            return grossMinor - net
        }

        /** Withholding on a gross payout, rounded half-up. */
        fun withholding(grossMinor: Long, rateBps: Int): Long =
            BigDecimal.valueOf(grossMinor).multiply(BigDecimal.valueOf(rateBps.toLong()))
                .divide(BigDecimal.valueOf(MAX_BPS.toLong()), 0, RoundingMode.HALF_UP).longValueExact()
    }
}
