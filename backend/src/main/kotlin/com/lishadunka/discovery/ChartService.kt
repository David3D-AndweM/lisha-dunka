package com.lishadunka.discovery

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Hashing
import com.lishadunka.shared.NotFoundException
import com.lishadunka.streamintegrity.StreamIntegrityService
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@ConfigurationProperties("lisha.discovery")
data class DiscoveryProperties(val chartTerritories: List<String> = emptyList())

data class ChartMethodology(val version: String, val windowDays: Int, val minListenerDays: Int, val chartSize: Int, val description: String)

data class ChartEntry(val rank: Int, val recordingId: UUID, val score: Long, val title: String?, val subtitle: String?, val artworkPath: String?)

data class Chart(
    val id: UUID,
    val territory: String,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val methodology: ChartMethodology,
    val generatedAt: Instant,
    val entries: List<ChartEntry>,
)

/**
 * Top-N charts (TDS §11.1, BP-11). Inputs are qualified streams only, counted as distinct listener-days, so replay
 * loops and bot farms gain nothing beyond one count per account per day. Recordings no longer published are
 * excluded. Ranking is deterministic (score, then recording id). Every chart is an immutable snapshot that names its
 * methodology version and an input checksum; regenerating the same period under the same methodology returns the
 * existing chart.
 */
@Service
class ChartService(
    private val jdbc: JdbcClient,
    private val streams: StreamIntegrityService,
    private val catalogue: CatalogueService,
    private val authorization: AuthorizationService,
    private val audit: AuditLog,
    private val properties: DiscoveryProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** The scheduler calls [generate] on `this`, bypassing the proxy, so each territory gets an explicit transaction. */
    private val transactions = TransactionTemplate(transactionManager)

    @Transactional
    fun approveMethodology(actor: Actor, methodology: ChartMethodology) {
        authorization.require(actor, Permission.MANAGE_CHARTS, ResourceRef.PLATFORM)
        require(methodology.description.isNotBlank() && methodology.description.length <= 2000) { "a published description is required" }
        jdbc.sql(
            "insert into discovery.chart_methodologies (version, window_days, min_listener_days, chart_size, description, approved_by) values (:v, :w, :m, :s, :d, :by)",
        )
            .param("v", methodology.version).param("w", methodology.windowDays).param("m", methodology.minListenerDays)
            .param("s", methodology.chartSize).param("d", methodology.description).param("by", actor.accountId)
            .update()
        audit.succeeded(actor.accountId, "APPROVE_CHART_METHODOLOGY", "CHART_METHODOLOGY", methodology.version)
    }

    fun currentMethodology(): ChartMethodology? =
        jdbc.sql("select version, window_days, min_listener_days, chart_size, description from discovery.chart_methodologies order by approved_at desc, version desc limit 1")
            .query { rs, _ -> ChartMethodology(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getString(5)) }
            .optional().orElse(null)

    /** Generates (or returns the existing) chart for the window ending on [periodEnd], a completed UTC day. */
    @Transactional
    fun generate(territory: String, periodEnd: LocalDate): Chart {
        require(territory.matches(Regex("^[A-Z]{2}$"))) { "territory must be ISO 3166-1 alpha-2" }
        require(periodEnd.isBefore(LocalDate.now(clock.withZone(ZoneOffset.UTC)))) { "a chart can only cover completed days" }
        val methodology = currentMethodology() ?: throw DomainException(ErrorCode.POLICY_NOT_APPROVED, "No chart methodology has been approved")
        val periodStart = periodEnd.minusDays(methodology.windowDays - 1L)
        // Concurrent generators of the same snapshot (scheduler on several instances, or an operator) queue here; the
        // second one then finds the first one's committed chart instead of violating ux_chart.
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "chart:$territory:$periodStart:$periodEnd:${methodology.version}").query { _, _ -> Unit }.single()
        existing(territory, periodStart, periodEnd, methodology.version)?.let { return load(it) }

        val counts = streams.listenerDays(
            territory, periodStart.atStartOfDay().toInstant(ZoneOffset.UTC), periodEnd.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC),
        )
        val published = catalogue.publishedRecordings(counts.keys)
        val ranked = counts
            .filter { (recording, score) -> recording in published && score >= methodology.minListenerDays }
            .entries
            .sortedWith(compareByDescending<Map.Entry<UUID, Long>> { it.value }.thenBy { it.key })
            .take(methodology.chartSize)
        val checksum = Hashing.sha256Hex(counts.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" } + "|" + published.sorted().joinToString(","))

        val id = UUID.randomUUID()
        jdbc.sql("insert into discovery.charts (id, territory, period_start, period_end, methodology_version, input_checksum) values (:id, :t, :s, :e, :m, :c)")
            .param("id", id).param("t", territory).param("s", periodStart).param("e", periodEnd).param("m", methodology.version).param("c", checksum).update()
        if (ranked.isNotEmpty()) {
            jdbc.sql(
                "insert into discovery.chart_entries (chart_id, rank, recording_id, score) select :c, e.rank, e.recording, e.score from unnest(:ranks, :recordings, :scores) as e(rank, recording, score)",
            )
                .param("c", id)
                .param("ranks", IntArray(ranked.size) { it + 1 }.toTypedArray())
                .param("recordings", ranked.map { it.key }.toTypedArray())
                .param("scores", ranked.map { it.value }.toTypedArray())
                .update()
        }
        return load(id)
    }

    /** Daily generation for configured territories, covering the window that ended yesterday. */
    @Scheduled(cron = "\${lisha.discovery.chart-cron:0 15 2 * * *}", zone = "UTC")
    fun generateDaily() {
        if (currentMethodology() == null) {
            if (properties.chartTerritories.isNotEmpty()) log.warn("Charts not generated: no approved chart methodology")
            return
        }
        val yesterday = LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(1)
        properties.chartTerritories.forEach { territory ->
            runCatching { transactions.execute { generate(territory, yesterday) } }
                .onFailure { log.error("Chart generation failed for {}", territory, it) }
        }
    }

    fun latest(territory: String): Chart {
        val id = jdbc.sql("select id from discovery.charts where territory = :t order by period_end desc, generated_at desc limit 1")
            .param("t", territory).query(UUID::class.java).optional().orElseThrow { NotFoundException("Chart") }
        return load(id)
    }

    private fun existing(territory: String, start: LocalDate, end: LocalDate, version: String): UUID? =
        jdbc.sql("select id from discovery.charts where territory = :t and period_start = :s and period_end = :e and methodology_version = :m")
            .param("t", territory).param("s", start).param("e", end).param("m", version).query(UUID::class.java).optional().orElse(null)

    private fun load(id: UUID): Chart {
        // Titles come from the search projection; a recording taken down since generation shows without metadata.
        val entries = jdbc.sql(
            """
            select e.rank, e.recording_id, e.score, d.title, d.subtitle, d.artwork_path
              from discovery.chart_entries e
              left join discovery.search_documents d on d.entity_type = 'RECORDING' and d.entity_id = e.recording_id
             where e.chart_id = :id order by e.rank
            """,
        )
            .param("id", id)
            .query { rs, _ -> ChartEntry(rs.getInt(1), rs.getObject(2, UUID::class.java), rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6)) }
            .list()
        return jdbc.sql(
            """
            select c.id, c.territory, c.period_start, c.period_end, c.generated_at, m.version, m.window_days, m.min_listener_days, m.chart_size, m.description
              from discovery.charts c join discovery.chart_methodologies m on m.version = c.methodology_version where c.id = :id
            """,
        )
            .param("id", id)
            .query { rs, _ ->
                Chart(
                    rs.getObject(1, UUID::class.java), rs.getString(2).trim(), rs.getObject(3, LocalDate::class.java), rs.getObject(4, LocalDate::class.java),
                    ChartMethodology(rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getInt(9), rs.getString(10)), rs.getTimestamp(5).toInstant(), entries,
                )
            }
            .single()
    }
}
