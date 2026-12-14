package com.lishadunka.discovery

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.identity.Role
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.support.CatalogueFixtures
import com.lishadunka.support.IntegrationTest
import com.lishadunka.support.RevenueFixtures
import com.lishadunka.support.StreamFixtures
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.get
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Outbox-driven search projection, charts from qualified listener-days, and the published API contract. */
class DiscoveryTest : IntegrationTest() {

    @Autowired lateinit var fixtures: CatalogueFixtures
    @Autowired lateinit var catalogue: CatalogueService
    @Autowired lateinit var search: SearchService
    @Autowired lateinit var projector: SearchProjector
    @Autowired lateinit var charts: ChartService
    @Autowired lateinit var streams: StreamFixtures
    @Autowired lateinit var revenueFixtures: RevenueFixtures

    private fun reviewer() = fixtures.reviewer(actorOf(newUser(strongAuth = true)))

    private fun artistNameOf(releaseId: UUID) = catalogue.artistName(catalogue.publicRelease(releaseId).artistId)

    /** Events are delivered asynchronously after commit; wait (bounded) for the projection to converge. */
    private fun eventually(timeoutMs: Long = 10_000, assertion: () -> Unit) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                return assertion()
            } catch (e: AssertionError) {
                if (System.currentTimeMillis() > deadline) throw e
                Thread.sleep(50)
            }
        }
    }

    @Test
    fun `publishing indexes the release through the outbox and takedown removes it`() {
        val track = fixtures.publishedTrack(actorOf(newUser()), reviewer())
        val artist = artistNameOf(track.releaseId)

        eventually {
            val hits = search.search(artist, null, null, 10, 0).hits
            assertEquals(setOf(SearchType.ARTIST, SearchType.RELEASE, SearchType.RECORDING), hits.map { it.type }.toSet())
        }
        assertEquals(1, search.search(artist, SearchType.RECORDING, "ZM", 10, 0).hits.size)
        assertEquals(0, search.search(artist, SearchType.RECORDING, "NA", 10, 0).hits.size, "not available in that territory")
        assertEquals(1, search.search(artist.lowercase().take(9), SearchType.ARTIST, null, 50, 0).hits.count { it.artistId == track.artistId }, "prefix match")

        catalogue.takeDown(reviewer(), track.releaseId, "rights complaint")
        eventually { assertTrue(search.search(artist, null, null, 10, 0).hits.isEmpty()) }

        val pending = jdbc.sql("select count(*) from platform.event_publication where completion_date is null").query(Int::class.java).single()
        assertEquals(0, pending, "every outbox event was delivered and completed")
    }

    @Test
    fun `search input cannot inject query syntax, and the projection rebuilds from the catalogue`() {
        listOf("a' | !b & (", "&&&", ":*", "\\", "''", "名前").forEach { search.search(it, null, null, 10, 0) }
        assertTrue(search.search("   ", null, null, 10, 0).hits.isEmpty())

        val track = fixtures.publishedTrack(actorOf(newUser()), reviewer())
        val artist = artistNameOf(track.releaseId)
        eventually { assertTrue(search.search(artist, null, null, 10, 0).hits.isNotEmpty()) }
        jdbc.sql("delete from discovery.search_documents where artist_id = :a").param("a", track.artistId).update()

        projector.rebuild()

        assertEquals(3, search.search(artist, null, null, 10, 0).hits.size)
    }

    @Test
    fun `charts count qualified listener-days, exclude below-threshold and withdrawn tracks, and are reproducible`() {
        val day = LocalDate.of(2023, 5, 7)
        if (charts.currentMethodology() == null) {
            // Without an approved methodology nothing can be charted (BP-11).
            assertEquals(ErrorCode.POLICY_NOT_APPROVED, assertFailsWith<DomainException> { charts.generate("ZM", day) }.code)
            charts.approveMethodology(revenueFixtures.platformActor(Role.PRODUCT_OWNER),
                ChartMethodology("top20-test-v1", 7, 2, 20, "Distinct listener-days of qualified streams over 7 days; at least 2 listener-days to chart."))
        }
        val owner = actorOf(newUser())
        val hit = fixtures.publishedTrack(owner, reviewer())
        val niche = fixtures.publishedTrack(owner, reviewer())
        val withdrawn = fixtures.publishedTrack(owner, reviewer())
        val loyalFan = streams.entitledListener(actorOf(newUser()))
        val casualFan = streams.entitledListener(actorOf(newUser()))

        repeat(5) { streams.qualifiedStream(loyalFan, hit.recordingId, day, hour = 8 + it) }   // one listener-day, however many plays
        streams.qualifiedStream(casualFan, hit.recordingId, day.minusDays(2))
        streams.qualifiedStream(loyalFan, niche.recordingId, day)                               // 1 listener-day: below threshold
        listOf(loyalFan, casualFan).forEach { streams.qualifiedStream(it, withdrawn.recordingId, day) }
        catalogue.takeDown(reviewer(), withdrawn.releaseId, "withdrawn")

        val chart = charts.generate("ZM", day)

        val ours = chart.entries.filter { it.recordingId in setOf(hit.recordingId, niche.recordingId, withdrawn.recordingId) }
        assertEquals(listOf(hit.recordingId to 2L), ours.map { it.recordingId to it.score })
        assertEquals(LocalDate.of(2023, 5, 1), chart.periodStart)
        assertEquals(chart.id, charts.generate("ZM", day).id, "same period and methodology returns the same snapshot")
        mockMvc.get("/api/v1/charts/ZM/top").andExpect { status { isOk() }; jsonPath("$.methodology.description") { exists() } }
    }

    @Autowired lateinit var transactionManager: org.springframework.transaction.PlatformTransactionManager

    @Test
    fun `refreshes of one release are serialized, so a late publish cannot resurrect a takedown`() {
        val track = fixtures.publishedTrack(actorOf(newUser()), reviewer())
        val tx = org.springframework.transaction.support.TransactionTemplate(transactionManager)
        val held = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val holder = pool.submit {
                tx.executeWithoutResult {
                    jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", SearchProjector.releaseLockKey(track.releaseId)).query().singleRow()
                    held.countDown()
                    letGo.await(30, TimeUnit.SECONDS)
                }
            }
            held.await(30, TimeUnit.SECONDS)
            val refresh = pool.submit { projector.refresh(track.releaseId) }
            val blocked = waitedOnAdvisoryLock()
            letGo.countDown()
            holder.get(30, TimeUnit.SECONDS)
            refresh.get(30, TimeUnit.SECONDS)
            assertEquals(true, blocked, "refresh must wait for the release's projection lock before reading catalogue state")
        } finally {
            letGo.countDown()
            pool.shutdownNow()
        }
    }

    private fun waitedOnAdvisoryLock(): Boolean {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val waiting = jdbc.sql("select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock' and wait_event = 'advisory'")
                .query(Int::class.java).single()
            if (waiting > 0) return true
            Thread.sleep(20)
        }
        return false
    }

    private fun ensureMethodology(): ChartMethodology =
        charts.currentMethodology() ?: ChartMethodology("top20-test-v1", 7, 2, 20, "Distinct listener-days of qualified streams over 7 days; at least 2 listener-days to chart.")
            .also { charts.approveMethodology(revenueFixtures.platformActor(Role.PRODUCT_OWNER), it) }

    private fun chartsEnding(day: LocalDate) =
        jdbc.sql("select count(*) from discovery.charts where territory = 'ZM' and period_end = :d").param("d", day).query(Int::class.java).single()

    @Test
    fun `the scheduled daily chart is written atomically, so a failure leaves no partial snapshot`() {
        val methodology = ensureMethodology()
        val yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1)
        assertEquals(0, chartsEnding(yesterday), "precondition: no chart for yesterday yet")
        val track = fixtures.publishedTrack(actorOf(newUser()), reviewer())
        repeat(methodology.minListenerDays) { streams.qualifiedStream(streams.entitledListener(actorOf(newUser())), track.recordingId, yesterday) }

        jdbc.sql(
            """
            create function discovery.test_fail_entries() returns trigger language plpgsql as
            ${'$'}${'$'} begin raise exception 'simulated failure while writing chart entries'; end ${'$'}${'$'};
            create trigger test_fail_entries before insert on discovery.chart_entries for each row execute function discovery.test_fail_entries();
            """,
        ).update()
        try {
            charts.generateDaily() // logs the failure, as the scheduler would
        } finally {
            jdbc.sql("drop trigger test_fail_entries on discovery.chart_entries; drop function discovery.test_fail_entries();").update()
        }

        assertEquals(0, chartsEnding(yesterday), "the chart header must roll back with its entries")
        charts.generateDaily()
        assertEquals(1, chartsEnding(yesterday))
        assertEquals(listOf(track.recordingId), charts.latest("ZM").entries.map { it.recordingId }.filter { it == track.recordingId })
    }

    @Test
    fun `concurrent generation of the same chart returns one snapshot instead of failing`() {
        ensureMethodology()
        val day = LocalDate.of(2023, 6, 30)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val start = CountDownLatch(1)
            val results = (1..8).map { pool.submit<UUID> { start.await(); charts.generate("ZM", day).id } }
            start.countDown()
            assertEquals(1, results.map { it.get(30, TimeUnit.SECONDS) }.toSet().size)
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, chartsEnding(day))
    }

    @Test
    fun `only a product owner can publish a chart methodology`() {
        val ex = assertFailsWith<DomainException> {
            charts.approveMethodology(actorOf(newUser(strongAuth = true)), ChartMethodology("nope-${UUID.randomUUID().toString().take(8)}", 7, 1, 20, "x"))
        }
        assertEquals(ErrorCode.FORBIDDEN, ex.code)
    }

    @Test
    fun `the OpenAPI contract is published for client generation`() {
        mockMvc.get("/v3/api-docs").andExpect {
            status { isOk() }
            jsonPath("$.paths['/api/v1/search']") { exists() }
            jsonPath("$.paths['/api/v1/playback-sessions']") { exists() }
            jsonPath("$.paths['/api/v1/playlists/{id}']") { exists() }
        }
    }
}
