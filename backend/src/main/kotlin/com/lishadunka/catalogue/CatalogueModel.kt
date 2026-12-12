package com.lishadunka.catalogue

import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import java.time.Instant
import java.util.UUID

enum class ReleaseType { SINGLE, EP, ALBUM }

enum class RightsReviewStatus { PENDING, APPROVED, DISPUTED }

enum class MediaStatus { PENDING, VALIDATED, FAILED }

enum class ArtworkStatus { MISSING, PENDING, VALIDATED, FAILED }

/**
 * Publication lifecycle (TDS §9.1). Upload/processing sub-states live on each recording's media status;
 * the release only becomes playable through an explicit, gated transition to PUBLISHED.
 */
enum class ReleaseStatus {
    DRAFT, IN_REVIEW, REJECTED, PUBLISHED, TAKEN_DOWN;

    fun canTransitionTo(target: ReleaseStatus): Boolean = target in ALLOWED.getValue(this)

    companion object {
        private val ALLOWED: Map<ReleaseStatus, Set<ReleaseStatus>> = mapOf(
            DRAFT to setOf(IN_REVIEW),
            IN_REVIEW to setOf(PUBLISHED, REJECTED),
            REJECTED to setOf(DRAFT),
            PUBLISHED to setOf(TAKEN_DOWN),
            TAKEN_DOWN to emptySet(),
        )
    }
}

data class Recording(
    val id: UUID,
    val trackNumber: Int,
    val title: String,
    val isrc: String?,
    val durationMs: Int?,
    val mediaStatus: MediaStatus,
)

data class Release(
    val id: UUID,
    val artistId: UUID,
    val title: String,
    val type: ReleaseType,
    val status: ReleaseStatus,
    val rightsStatus: RightsReviewStatus,
    val territories: Set<String>,
    val availableFrom: Instant?,
    val availableTo: Instant?,
    val recordings: List<Recording>,
    val artworkStatus: ArtworkStatus = ArtworkStatus.MISSING,
    /** Media-origin path prefix of the current artwork renditions (public once the release is published). */
    val artworkPath: String? = null,
) {
    /** Gates for leaving DRAFT; returns the failed gates so the artist gets actionable feedback. */
    fun submissionGateFailures(): List<String> = buildList {
        if (recordings.isEmpty()) add("release has no recordings")
        if (recordings.any { it.mediaStatus != MediaStatus.VALIDATED }) add("all recordings must have validated media")
        if (territories.isEmpty()) add("at least one territory is required")
        if (artworkStatus != ArtworkStatus.VALIDATED) add("validated cover artwork is required")
        if (type == ReleaseType.SINGLE && recordings.size > 3) add("a single may contain at most 3 recordings")
    }

    /** Publication gates (INV-02): submission gates plus approved rights. */
    fun publicationGateFailures(): List<String> = buildList {
        addAll(submissionGateFailures())
        if (rightsStatus != RightsReviewStatus.APPROVED) add("rights are not approved")
    }

    fun isPlayableAt(territory: String, at: Instant): Boolean =
        status == ReleaseStatus.PUBLISHED &&
            rightsStatus == RightsReviewStatus.APPROVED &&
            territory in territories &&
            (availableFrom == null || !at.isBefore(availableFrom)) &&
            (availableTo == null || at.isBefore(availableTo))
}

fun invalidTransition(from: ReleaseStatus, to: ReleaseStatus) =
    DomainException(ErrorCode.CONFLICT, "Release cannot move from $from to $to")

fun gatesFailed(failures: List<String>) =
    DomainException(ErrorCode.CONFLICT, "Release does not meet the required gates", failures.withIndex().associate { "gate${it.index}" to it.value })

val TERRITORY_CODE = Regex("^[A-Z]{2}$")
val ISRC_FORMAT = Regex("^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$")
