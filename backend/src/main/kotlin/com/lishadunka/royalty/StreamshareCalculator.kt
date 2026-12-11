package com.lishadunka.royalty

import com.lishadunka.shared.Hashing
import java.math.BigInteger
import java.math.RoundingMode
import java.util.UUID

/**
 * Deterministic, pure Streamshare calculation (TDS §10.2).
 *
 * Arithmetic is exact: every allocation line is the rational
 *   pool * streams(recording) * basisPoints / (totalStreams * 10_000)
 * floored to minor units, after which the leftover units (fewer than the number of lines)
 * are apportioned by largest remainder with a stable tie-break. Therefore
 *   sum(payables) + sum(holds) + residual == pool
 * holds by construction (INV-07), and identical inputs give identical output in any order (EV-06).
 *
 * Recordings whose rights cannot be resolved are held, never reassigned to other holders (BP-02, INV-03).
 */
object StreamshareCalculator {

    fun calculate(input: CalculationInput): CalculationResult {
        val poolMinor = poolAmount(input)
        val usages = input.usages.filter { it.eligibleWeightedStreams > 0 }.sortedBy { it.recordingId }
        val totalStreams = usages.sumOf { BigInteger.valueOf(it.eligibleWeightedStreams) }

        if (poolMinor == 0L || totalStreams.signum() == 0) {
            return finish(input, poolMinor, emptyList(), emptyList(), residual = poolMinor)
        }

        val rightsByRecording = input.rights.groupBy { it.recordingId }
        val lines = usages.flatMap { usage -> linesFor(usage, rightsByRecording[usage.recordingId].orEmpty(), input.pool) }
        val amounts = apportion(lines, BigInteger.valueOf(poolMinor), totalStreams)

        val payables = lines.zip(amounts).mapNotNull { (line, amount) ->
            (line.target as? Target.Party)?.let { PayableAllocation(it.partyId, line.recordingId, it.rightsVersion, amount) }
        }
        val holds = lines.zip(amounts).mapNotNull { (line, amount) ->
            (line.target as? Target.Hold)?.let { HeldAllocation(line.recordingId, it.reason, amount) }
        }
        return finish(input, poolMinor, payables, holds, residual = 0)
    }

    private fun poolAmount(input: CalculationInput): Long =
        input.policy.allocationRate
            .multiply(input.netEligibleRevenueMinor.toBigDecimal())
            .setScale(0, RoundingMode.DOWN)
            .longValueExact()

    private sealed interface Target {
        val sortKey: String

        data class Party(val partyId: UUID, val rightsVersion: String) : Target {
            override val sortKey get() = "P:$partyId"
        }

        data class Hold(val reason: HoldReason) : Target {
            override val sortKey get() = "H:$reason"
        }
    }

    private data class Line(val recordingId: UUID, val streams: Long, val basisPoints: Int, val target: Target)

    private fun linesFor(usage: RecordingUsage, snapshots: List<RightsSnapshot>, pool: PoolDefinition): List<Line> =
        when (val resolution = RightsResolver.resolve(snapshots, pool)) {
            is RightsResolution.Resolved -> resolution.snapshot.splits
                .sortedBy { it.partyId }
                .map { Line(usage.recordingId, usage.eligibleWeightedStreams, it.basisPoints, Target.Party(it.partyId, resolution.snapshot.version)) }
            is RightsResolution.Held ->
                listOf(Line(usage.recordingId, usage.eligibleWeightedStreams, BASIS_POINTS_TOTAL, Target.Hold(resolution.reason)))
        }

    private fun apportion(lines: List<Line>, pool: BigInteger, totalStreams: BigInteger): List<Long> {
        val denominator = totalStreams.multiply(BigInteger.valueOf(BASIS_POINTS_TOTAL.toLong()))
        val exact = lines.map { pool.multiply(BigInteger.valueOf(it.streams)).multiply(BigInteger.valueOf(it.basisPoints.toLong())).divideAndRemainder(denominator) }
        val floors = exact.map { it[0].longValueExact() }.toMutableList()
        val leftover = pool.toLong() - floors.sum()
        check(leftover in 0..lines.size.toLong()) { "apportionment leftover out of range: $leftover" }

        lines.indices
            .sortedWith(compareByDescending<Int> { exact[it][1] }.thenBy { lines[it].recordingId }.thenBy { lines[it].target.sortKey })
            .take(leftover.toInt())
            .forEach { floors[it] = floors[it] + 1 }
        return floors
    }

    private fun finish(
        input: CalculationInput,
        poolMinor: Long,
        payables: List<PayableAllocation>,
        holds: List<HeldAllocation>,
        residual: Long,
    ): CalculationResult {
        val sortedPayables = payables.sortedWith(compareBy({ it.recordingId }, { it.partyId }))
        val sortedHolds = holds.sortedBy { it.recordingId }
        val total = sortedPayables.sumOf { it.amountMinor } + sortedHolds.sumOf { it.amountMinor } + residual
        check(total == poolMinor) { "pool conservation violated: $total != $poolMinor" }
        return CalculationResult(
            poolId = input.pool.poolId,
            policyVersion = input.policy.version,
            currency = input.pool.currency,
            poolMinor = poolMinor,
            payables = sortedPayables,
            holds = sortedHolds,
            residualMinor = residual,
            checksum = checksum(input, poolMinor, sortedPayables, sortedHolds, residual),
        )
    }

    /** Canonical, order-independent serialization of inputs and outputs. */
    private fun checksum(
        input: CalculationInput,
        poolMinor: Long,
        payables: List<PayableAllocation>,
        holds: List<HeldAllocation>,
        residual: Long,
    ): String {
        val canonical = buildString {
            with(input.pool) { append("pool|$poolId|$territory|$currency|$periodStart|$periodEnd\n") }
            append("policy|${input.policy.version}|${input.policy.allocationRate.stripTrailingZeros().toPlainString()}\n")
            append("revenue|${input.netEligibleRevenueMinor}|pool|$poolMinor|residual|$residual\n")
            input.usages.sortedBy { it.recordingId }.forEach { append("usage|${it.recordingId}|${it.eligibleWeightedStreams}\n") }
            input.rights.sortedWith(compareBy({ it.recordingId }, { it.version })).forEach { append("rights|${it.recordingId}|${it.version}|${it.status}\n") }
            payables.forEach { append("pay|${it.recordingId}|${it.partyId}|${it.rightsVersion}|${it.amountMinor}\n") }
            holds.forEach { append("hold|${it.recordingId}|${it.reason}|${it.amountMinor}\n") }
        }
        return Hashing.sha256Hex(canonical)
    }
}
