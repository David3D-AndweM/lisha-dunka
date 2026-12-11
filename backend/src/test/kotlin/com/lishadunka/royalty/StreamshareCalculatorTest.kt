package com.lishadunka.royalty

import com.lishadunka.shared.CurrencyCode
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class StreamshareCalculatorTest {

    private val usd = CurrencyCode.of("USD")
    private val periodStart = LocalDate.of(2027, 1, 1)
    private val periodEnd = LocalDate.of(2027, 1, 31)
    private val pool = PoolDefinition("ZM-2027-01-USD-SUB", "ZM", usd, periodStart, periodEnd)
    private val policy = RoyaltyPolicy("royalty-policy-test-v1", BigDecimal("0.60"))

    private fun party(n: Int) = UUID.nameUUIDFromBytes("party-$n".toByteArray())
    private fun recording(n: Int) = UUID.nameUUIDFromBytes("recording-$n".toByteArray())

    private fun approved(recordingId: UUID, vararg splits: Pair<UUID, Int>, territories: Set<String> = setOf("ZM")) =
        RightsSnapshot(
            recordingId = recordingId,
            status = RightsStatus.APPROVED,
            territories = territories,
            effectiveFrom = LocalDate.of(2026, 1, 1),
            effectiveTo = null,
            splits = splits.map { RightsSplit(it.first, it.second) },
            version = "rights-$recordingId-v1",
        )

    @Test
    fun `worked example from the architecture review allocates 600 dollars`() {
        val artist = recording(1)
        val everyoneElse = recording(2)
        val input = CalculationInput(
            pool = pool,
            policy = policy,
            netEligibleRevenueMinor = 10_000_000, // $100,000.00
            usages = listOf(RecordingUsage(artist, 100_000), RecordingUsage(everyoneElse, 9_900_000)),
            rights = listOf(approved(artist, party(1) to 10_000), approved(everyoneElse, party(2) to 10_000)),
        )

        val result = StreamshareCalculator.calculate(input)

        assertEquals(6_000_000, result.poolMinor)
        assertEquals(60_000, result.payables.single { it.partyId == party(1) }.amountMinor)
        assertEquals(0, result.residualMinor)
    }

    @Test
    fun `rights splits divide a recording's allocation between holders`() {
        val rec = recording(1)
        val input = CalculationInput(
            pool, policy, 1_000_000,
            listOf(RecordingUsage(rec, 10)),
            listOf(approved(rec, party(1) to 7_000, party(2) to 3_000)),
        )

        val result = StreamshareCalculator.calculate(input)

        assertEquals(600_000, result.poolMinor)
        assertEquals(420_000, result.payables.single { it.partyId == party(1) }.amountMinor)
        assertEquals(180_000, result.payables.single { it.partyId == party(2) }.amountMinor)
    }

    @Test
    fun `largest remainder rounding conserves the pool deterministically`() {
        val recs = (1..3).map { recording(it) }
        val input = CalculationInput(
            pool, RoyaltyPolicy("p", BigDecimal.ONE), 100,
            recs.map { RecordingUsage(it, 1) },
            recs.mapIndexed { i, r -> approved(r, party(i) to 10_000) },
        )

        val result = StreamshareCalculator.calculate(input)

        assertEquals(listOf(34L, 33L, 33L), result.payables.sortedByDescending { it.amountMinor }.map { it.amountMinor })
        assertEquals(100, result.payables.sumOf { it.amountMinor })
    }

    @Test
    fun `disputed rights are held and never reassigned to other holders (EV-07)`() {
        val clean = recording(1)
        val disputed = recording(2)
        val input = CalculationInput(
            pool, policy, 1_000_000,
            listOf(RecordingUsage(clean, 50), RecordingUsage(disputed, 50)),
            listOf(approved(clean, party(1) to 10_000), approved(disputed, party(2) to 10_000).copy(status = RightsStatus.DISPUTED)),
        )

        val result = StreamshareCalculator.calculate(input)

        assertEquals(300_000, result.payables.single().amountMinor)
        val hold = result.holds.single()
        assertEquals(disputed, hold.recordingId)
        assertEquals(HoldReason.RIGHTS_DISPUTED, hold.reason)
        assertEquals(300_000, hold.amountMinor)
    }

    @Test
    fun `missing, incomplete, out-of-territory, out-of-period and contradictory rights are held (INV-03)`() {
        val missing = recording(1)
        val incomplete = recording(2)
        val wrongTerritory = recording(3)
        val expired = recording(4)
        val contradictory = recording(5)
        val input = CalculationInput(
            pool, policy, 1_000_000,
            (1..5).map { RecordingUsage(recording(it), 10) },
            listOf(
                approved(incomplete, party(1) to 9_000),
                approved(wrongTerritory, party(1) to 10_000, territories = setOf("NA")),
                approved(expired, party(1) to 10_000).copy(effectiveTo = LocalDate.of(2027, 1, 15)),
                approved(contradictory, party(1) to 10_000),
                approved(contradictory, party(2) to 10_000).copy(version = "other"),
            ),
        )

        val result = StreamshareCalculator.calculate(input)

        assertTrue(result.payables.isEmpty())
        assertEquals(
            mapOf(
                missing to HoldReason.NO_RIGHTS,
                incomplete to HoldReason.INCOMPLETE_SPLIT,
                wrongTerritory to HoldReason.TERRITORY_NOT_COVERED,
                expired to HoldReason.PERIOD_NOT_COVERED,
                contradictory to HoldReason.CONTRADICTORY_RIGHTS,
            ),
            result.holds.associate { it.recordingId to it.reason },
        )
        assertEquals(result.poolMinor, result.holds.sumOf { it.amountMinor })
    }

    @Test
    fun `a pool with no eligible usage is entirely residual`() {
        val result = StreamshareCalculator.calculate(CalculationInput(pool, policy, 1_000, emptyList(), emptyList()))

        assertEquals(600, result.poolMinor)
        assertEquals(600, result.residualMinor)
        assertTrue(result.payables.isEmpty())
    }

    @Test
    fun `pool conservation holds for randomized inputs (INV-07)`() {
        val random = Random(20270101)
        repeat(300) {
            val recordingCount = random.nextInt(1, 40)
            val usages = (1..recordingCount).map { RecordingUsage(recording(it), random.nextLong(0, 5_000_000)) }
            val rights = (1..recordingCount).filter { random.nextInt(10) > 0 }.map { n ->
                val holders = random.nextInt(1, 5)
                val bps = splitBasisPoints(random, holders)
                approved(recording(n), *bps.mapIndexed { i, b -> party(n * 10 + i) to b }.toTypedArray())
            }
            val input = CalculationInput(
                pool,
                RoyaltyPolicy("p", BigDecimal(random.nextInt(1, 100)).movePointLeft(2)),
                random.nextLong(0, 10_000_000_000),
                usages,
                rights,
            )

            val result = StreamshareCalculator.calculate(input)

            val distributed = result.payables.sumOf { it.amountMinor } + result.holds.sumOf { it.amountMinor } + result.residualMinor
            assertEquals(result.poolMinor, distributed, "conservation failed for iteration $it")
            assertTrue(result.payables.all { it.amountMinor >= 0 } && result.holds.all { it.amountMinor >= 0 })
        }
    }

    @Test
    fun `identical inputs in any order produce the same checksum (EV-06)`() {
        val recs = (1..20).map { recording(it) }
        val usages = recs.mapIndexed { i, r -> RecordingUsage(r, (i + 1) * 1_000L) }
        val rights = recs.mapIndexed { i, r -> approved(r, party(i) to 5_000, party(i + 100) to 5_000) }
        val a = StreamshareCalculator.calculate(CalculationInput(pool, policy, 123_456_789, usages, rights))
        val b = StreamshareCalculator.calculate(CalculationInput(pool, policy, 123_456_789, usages.shuffled(Random(1)), rights.shuffled(Random(2))))
        val changed = StreamshareCalculator.calculate(CalculationInput(pool, policy, 123_456_790, usages, rights))

        assertEquals(a.checksum, b.checksum)
        assertEquals(a, b)
        assertNotEquals(a.checksum, changed.checksum)
    }

    @Test
    fun `invalid inputs are rejected`() {
        val rec = recording(1)
        assertFailsWith<IllegalArgumentException> { RoyaltyPolicy("p", BigDecimal("1.01")) }
        assertFailsWith<IllegalArgumentException> { RoyaltyPolicy("p", BigDecimal("-0.1")) }
        assertFailsWith<IllegalArgumentException> { RecordingUsage(rec, -1) }
        assertFailsWith<IllegalArgumentException> { CalculationInput(pool, policy, -1, emptyList(), emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            CalculationInput(pool, policy, 1, listOf(RecordingUsage(rec, 1), RecordingUsage(rec, 2)), emptyList())
        }
        assertFailsWith<IllegalArgumentException> { RightsSplit(party(1), 0) }
    }

    private fun splitBasisPoints(random: Random, holders: Int): List<Int> {
        val cuts = (1 until holders).map { random.nextInt(1, 10_000) }.distinct().sorted()
        val bounds = listOf(0) + cuts + listOf(10_000)
        return bounds.zipWithNext { a, b -> b - a }.filter { it > 0 }
    }
}
