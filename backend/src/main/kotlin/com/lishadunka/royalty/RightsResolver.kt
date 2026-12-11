package com.lishadunka.royalty

sealed interface RightsResolution {
    data class Resolved(val snapshot: RightsSnapshot) : RightsResolution
    data class Held(val reason: HoldReason) : RightsResolution
}

/**
 * Resolves the single approved rights snapshot that governs a recording for a pool.
 * Any ambiguity results in a hold; there is no implicit "uploader owns 100%" default (BP-02).
 */
object RightsResolver {

    fun resolve(snapshots: List<RightsSnapshot>, pool: PoolDefinition): RightsResolution {
        if (snapshots.isEmpty()) return RightsResolution.Held(HoldReason.NO_RIGHTS)
        if (snapshots.any { it.status == RightsStatus.DISPUTED }) return RightsResolution.Held(HoldReason.RIGHTS_DISPUTED)

        val approved = snapshots.filter { it.status == RightsStatus.APPROVED }
        if (approved.isEmpty()) return RightsResolution.Held(HoldReason.RIGHTS_NOT_APPROVED)

        val inTerritory = approved.filter { it.coversTerritory(pool.territory) }
        if (inTerritory.isEmpty()) return RightsResolution.Held(HoldReason.TERRITORY_NOT_COVERED)

        val inPeriod = inTerritory.filter { it.coversPeriod(pool.periodStart, pool.periodEnd) }
        if (inPeriod.isEmpty()) return RightsResolution.Held(HoldReason.PERIOD_NOT_COVERED)
        if (inPeriod.size > 1) return RightsResolution.Held(HoldReason.CONTRADICTORY_RIGHTS)

        val snapshot = inPeriod.single()
        if (snapshot.splits.sumOf { it.basisPoints } != BASIS_POINTS_TOTAL) return RightsResolution.Held(HoldReason.INCOMPLETE_SPLIT)
        return RightsResolution.Resolved(snapshot)
    }
}
