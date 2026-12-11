package com.lishadunka.royalty

import com.lishadunka.shared.CurrencyCode
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A single royalty pool: one period x territory x currency x revenue source (TDS §10.2).
 * Cross-currency or cross-territory pooling is intentionally not representable (BP-05).
 */
data class PoolDefinition(
    val poolId: String,
    val territory: String,
    val currency: CurrencyCode,
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
) {
    init {
        require(poolId.isNotBlank()) { "poolId is required" }
        require(territory.matches(Regex("^[A-Z]{2}$"))) { "territory must be an ISO 3166-1 alpha-2 code" }
        require(!periodEnd.isBefore(periodStart)) { "periodEnd must not precede periodStart" }
    }
}

/**
 * Approved, versioned commercial policy. The allocation rate is a finance/legal decision (D-03);
 * this type only guarantees it is a valid fraction.
 */
data class RoyaltyPolicy(val version: String, val allocationRate: BigDecimal) {
    init {
        require(version.isNotBlank()) { "policy version is required" }
        require(allocationRate.signum() >= 0 && allocationRate <= BigDecimal.ONE) { "allocationRate must be within [0, 1]" }
    }
}

data class RecordingUsage(val recordingId: UUID, val eligibleWeightedStreams: Long) {
    init {
        require(eligibleWeightedStreams >= 0) { "eligibleWeightedStreams must be non-negative" }
    }
}

enum class RightsStatus { PENDING, APPROVED, DISPUTED, EXPIRED }

data class RightsSplit(val partyId: UUID, val basisPoints: Int) {
    init {
        require(basisPoints in 1..BASIS_POINTS_TOTAL) { "basisPoints must be within 1..$BASIS_POINTS_TOTAL" }
    }
}

data class RightsSnapshot(
    val recordingId: UUID,
    val status: RightsStatus,
    val territories: Set<String>,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val splits: List<RightsSplit>,
    val version: String,
) {
    init {
        require(version.isNotBlank()) { "rights snapshot version is required" }
        require(splits.map { it.partyId }.toSet().size == splits.size) { "a party may appear only once in a split" }
    }

    fun coversTerritory(territory: String) = territory in territories

    fun coversPeriod(start: LocalDate, end: LocalDate) =
        !effectiveFrom.isAfter(start) && (effectiveTo == null || !effectiveTo.isBefore(end))
}

data class CalculationInput(
    val pool: PoolDefinition,
    val policy: RoyaltyPolicy,
    val netEligibleRevenueMinor: Long,
    val usages: List<RecordingUsage>,
    val rights: List<RightsSnapshot>,
) {
    init {
        require(netEligibleRevenueMinor >= 0) { "netEligibleRevenueMinor must be non-negative" }
        require(usages.map { it.recordingId }.toSet().size == usages.size) { "each recording may appear once per pool" }
    }
}

enum class HoldReason {
    NO_RIGHTS,
    RIGHTS_NOT_APPROVED,
    RIGHTS_DISPUTED,
    TERRITORY_NOT_COVERED,
    PERIOD_NOT_COVERED,
    CONTRADICTORY_RIGHTS,
    INCOMPLETE_SPLIT,
}

data class PayableAllocation(val partyId: UUID, val recordingId: UUID, val rightsVersion: String, val amountMinor: Long)

data class HeldAllocation(val recordingId: UUID, val reason: HoldReason, val amountMinor: Long)

data class CalculationResult(
    val poolId: String,
    val policyVersion: String,
    val currency: CurrencyCode,
    val poolMinor: Long,
    val payables: List<PayableAllocation>,
    val holds: List<HeldAllocation>,
    /** Unallocated amount, e.g. a pool with no eligible usage. Explicit so conservation is checkable (INV-07). */
    val residualMinor: Long,
    val checksum: String,
)

const val BASIS_POINTS_TOTAL = 10_000
