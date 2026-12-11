package com.lishadunka.support

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.MediaStatus
import com.lishadunka.catalogue.NewRecording
import com.lishadunka.catalogue.NewRelease
import com.lishadunka.catalogue.ReleaseType
import com.lishadunka.catalogue.RightsReviewStatus
import com.lishadunka.identity.Actor
import com.lishadunka.identity.GrantService
import com.lishadunka.identity.Role
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/** Builds catalogue state through the real use cases, so fixtures obey the same invariants as production. */
@Component
class CatalogueFixtures(private val catalogue: CatalogueService, private val grants: GrantService) {

    data class PublishedTrack(val artistId: UUID, val releaseId: UUID, val recordingId: UUID, val owner: Actor)

    fun reviewer(actor: Actor): Actor {
        grants.grantPlatformRoleBySystem(actor.accountId, Role.CONTENT_REVIEWER, "test fixture")
        grants.grantPlatformRoleBySystem(actor.accountId, Role.RIGHTS_REVIEWER, "test fixture")
        return actor
    }

    fun draftWithValidatedTrack(owner: Actor, territories: Set<String> = setOf("ZM"), availableTo: Instant? = null): Triple<UUID, UUID, UUID> {
        val artistId = catalogue.createArtist(owner, "Artist ${UUID.randomUUID().toString().take(6)}")
        val releaseId = catalogue.createDraft(owner, NewRelease(artistId, "Debut", ReleaseType.SINGLE, territories, null, availableTo))
        val recordingId = catalogue.addRecording(owner, releaseId, NewRecording(1, "Track One", null))
        catalogue.recordMediaOutcome(recordingId, MediaStatus.VALIDATED, 180_000)
        return Triple(artistId, releaseId, recordingId)
    }

    fun publishedTrack(owner: Actor, reviewer: Actor, territories: Set<String> = setOf("ZM")): PublishedTrack {
        val (artistId, releaseId, recordingId) = draftWithValidatedTrack(owner, territories)
        catalogue.submitForReview(owner, releaseId)
        catalogue.recordRightsDecision(reviewer, releaseId, RightsReviewStatus.APPROVED, "evidence verified")
        catalogue.publish(reviewer, releaseId)
        return PublishedTrack(artistId, releaseId, recordingId, owner)
    }
}
