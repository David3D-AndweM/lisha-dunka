package com.lishadunka.monetization

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.NotFoundException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

data class RevenueClose(
    val id: UUID,
    val territory: String,
    val currency: CurrencyCode,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val version: Int,
    val grossMinor: Long,
    val taxMinor: Long,
    val refundsMinor: Long,
    val chargebacksMinor: Long,
    val feesMinor: Long,
    val netMinor: Long,
    val entryCount: Int,
    val checksum: String,
)

/**
 * Freezes the revenue that funds a royalty pool (BP-05: only collected and reconciled revenue). A close is refused
 * while any entry in its territory, currency and UTC period is unmatched by a settlement report. Entries are
 * assigned to periods by when the money moved (refunds reduce the period in which they occur).
 *
 * Proposed baseline deductions: tax, refunds, chargebacks and provider fees. The royalty policy's allocation rate
 * then applies to the net. Late adjustments produce a new version; earlier versions remain for audit.
 */
@Service
class RevenueCloseService(
    private val jdbc: JdbcClient,
    private val settlements: SettlementService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
    private val clock: Clock,
) {

    @Transactional
    fun close(actor: Actor, territory: String, currency: CurrencyCode, periodStart: LocalDate, periodEnd: LocalDate): RevenueClose {
        authorization.require(actor, Permission.CLOSE_REVENUE, ResourceRef.PLATFORM)
        require(territory.matches(Regex("^[A-Z]{2}$"))) { "territory must be ISO 3166-1 alpha-2" }
        require(!periodEnd.isBefore(periodStart)) { "periodEnd must not precede periodStart" }
        require(periodEnd.isBefore(LocalDate.now(clock.withZone(ZoneOffset.UTC)))) { "a period can only be closed after it has ended" }

        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", "revenue-close:$territory:$currency:$periodStart:$periodEnd").query().singleRow()
        val entries = jdbc.sql(
            """
            select id, kind, gross_minor, tax_minor from monetization.revenue_entries
             where territory = :t and currency = :c and occurred_at >= :from and occurred_at < :to
             order by id
            """,
        )
            .param("t", territory).param("c", currency.code)
            .param("from", Timestamp.from(periodStart.atStartOfDay().toInstant(ZoneOffset.UTC)))
            .param("to", Timestamp.from(periodEnd.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)))
            .query { rs, _ -> Entry(rs.getObject(1, UUID::class.java), RevenueKind.valueOf(rs.getString(2)), rs.getLong(3), rs.getLong(4)) }
            .list()

        val unreconciled = settlements.unmatched(entries.map { it.id })
        if (unreconciled.isNotEmpty()) {
            throw DomainException(ErrorCode.CONFLICT, "${unreconciled.size} revenue entries are not yet matched to a settlement report", mapOf("unreconciled" to unreconciled.size.toString()))
        }

        val captures = entries.filter { it.kind == RevenueKind.CAPTURE }
        val reversals = entries.filter { it.kind != RevenueKind.CAPTURE }
        val gross = captures.sumOf { it.gross }
        val tax = captures.sumOf { it.tax } - reversals.sumOf { it.tax }
        val refunds = entries.filter { it.kind == RevenueKind.REFUND }.sumOf { it.gross }
        val chargebacks = entries.filter { it.kind == RevenueKind.CHARGEBACK }.sumOf { it.gross }
        val fees = settlements.feesFor(entries.map { it.id })
        val net = gross - tax - refunds - chargebacks - fees
        if (net < 0) throw DomainException(ErrorCode.CONFLICT, "Net revenue for the period is negative ($net); finance must review before closing")

        val version = 1 + jdbc.sql(
            "select coalesce(max(version), 0) from monetization.revenue_closes where territory = :t and currency = :c and period_start = :s and period_end = :e",
        ).param("t", territory).param("c", currency.code).param("s", periodStart).param("e", periodEnd).query(Int::class.java).single()
        val checksum = Hashing.sha256Hex(
            "$territory|$currency|$periodStart|$periodEnd|$gross|$tax|$refunds|$chargebacks|$fees|" + entries.joinToString(",") { "${it.id}:${it.kind}:${it.gross}:${it.tax}" },
        )
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            insert into monetization.revenue_closes (id, territory, currency, period_start, period_end, version, gross_minor, tax_minor, refunds_minor,
                chargebacks_minor, fees_minor, net_minor, entry_count, checksum, closed_by)
            values (:id, :t, :c, :s, :e, :v, :g, :tax, :r, :cb, :f, :n, :count, :sum, :by)
            """,
        )
            .param("id", id).param("t", territory).param("c", currency.code).param("s", periodStart).param("e", periodEnd).param("v", version)
            .param("g", gross).param("tax", tax).param("r", refunds).param("cb", chargebacks).param("f", fees).param("n", net)
            .param("count", entries.size).param("sum", checksum).param("by", actor.accountId)
            .update()
        audit.succeeded(actor.accountId, "CLOSE_REVENUE", "REVENUE_CLOSE", id.toString(), "$territory $currency $periodStart..$periodEnd v$version net $net")
        return find(id)
    }

    fun find(id: UUID): RevenueClose =
        jdbc.sql("select * from monetization.revenue_closes where id = :id")
            .param("id", id)
            .query { rs, _ ->
                RevenueClose(
                    rs.getObject("id", UUID::class.java), rs.getString("territory").trim(), CurrencyCode.of(rs.getString("currency").trim()),
                    rs.getObject("period_start", LocalDate::class.java), rs.getObject("period_end", LocalDate::class.java), rs.getInt("version"),
                    rs.getLong("gross_minor"), rs.getLong("tax_minor"), rs.getLong("refunds_minor"), rs.getLong("chargebacks_minor"),
                    rs.getLong("fees_minor"), rs.getLong("net_minor"), rs.getInt("entry_count"), rs.getString("checksum"),
                )
            }
            .optional().orElseThrow { NotFoundException("Revenue close") }

    /** True if [close] is the newest version for its dimensions; older versions must not fund new royalty runs. */
    fun isLatest(close: RevenueClose): Boolean =
        jdbc.sql(
            "select max(version) from monetization.revenue_closes where territory = :t and currency = :c and period_start = :s and period_end = :e",
        ).param("t", close.territory).param("c", close.currency.code).param("s", close.periodStart).param("e", close.periodEnd)
            .query(Int::class.java).single() == close.version

    private data class Entry(val id: UUID, val kind: RevenueKind, val gross: Long, val tax: Long)
}
