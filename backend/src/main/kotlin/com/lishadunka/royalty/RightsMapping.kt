package com.lishadunka.royalty

import com.lishadunka.rights.RecordingRights
import com.lishadunka.rights.RightsSnapshotStatus

/**
 * Maps the Rights module's statements to calculator snapshots. Pending, approved and disputed statements all reach
 * the calculator, which decides what is payable or held; superseded ones are history.
 */
internal fun toCalculatorRights(r: RecordingRights): RightsSnapshot? {
    val status = when (r.status) {
        RightsSnapshotStatus.PENDING -> RightsStatus.PENDING
        RightsSnapshotStatus.APPROVED -> RightsStatus.APPROVED
        RightsSnapshotStatus.DISPUTED -> RightsStatus.DISPUTED
        RightsSnapshotStatus.SUPERSEDED -> return null
    }
    return RightsSnapshot(
        recordingId = r.recordingId,
        status = status,
        territories = r.territories,
        effectiveFrom = r.effectiveFrom,
        effectiveTo = r.effectiveTo,
        splits = r.splits.map { RightsSplit(it.partyId, it.basisPoints) },
        version = "${r.snapshotId}@v${r.version}",
    )
}

/** Exact split of [amountMinor] by basis points: floor each share, then largest remainder with a stable tie-break. */
internal fun apportionByBasisPoints(amountMinor: Long, splits: List<RightsSplit>): Map<java.util.UUID, Long> {
    require(splits.sumOf { it.basisPoints } == BASIS_POINTS_TOTAL) { "splits must total $BASIS_POINTS_TOTAL basis points" }
    val ordered = splits.sortedBy { it.partyId }
    val exact = ordered.map { Math.multiplyExact(amountMinor, it.basisPoints.toLong()).let { v -> v / BASIS_POINTS_TOTAL to v % BASIS_POINTS_TOTAL } }
    val shares = exact.map { it.first }.toMutableList()
    val leftover = amountMinor - shares.sum()
    ordered.indices.sortedWith(compareByDescending<Int> { exact[it].second }.thenBy { ordered[it].partyId })
        .take(leftover.toInt()).forEach { shares[it] = shares[it] + 1 }
    return ordered.indices.associate { ordered[it].partyId to shares[it] }
}
