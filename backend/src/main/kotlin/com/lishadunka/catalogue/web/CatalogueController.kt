package com.lishadunka.catalogue.web

import com.lishadunka.catalogue.ArtistMembership
import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.NewRecording
import com.lishadunka.catalogue.NewRelease
import com.lishadunka.catalogue.RecordingSummary
import com.lishadunka.catalogue.Release
import com.lishadunka.catalogue.ReleaseDraftView
import com.lishadunka.catalogue.ReleasePage
import com.lishadunka.catalogue.ReleaseType
import com.lishadunka.catalogue.RightsReviewStatus
import com.lishadunka.identity.Actor
import com.lishadunka.identity.Role
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

data class CreateArtistRequest(@field:NotBlank @field:Size(max = 200) val name: String)
data class CreatedResponse(val id: UUID)
data class ArtistResponse(val id: UUID, val name: String)
data class AddMemberRequest(val accountId: UUID, val role: Role)

data class CreateReleaseRequest(
    val artistId: UUID,
    @field:NotBlank @field:Size(max = 300) val title: String,
    val type: ReleaseType,
    @field:Size(max = 250) val territories: Set<String> = emptySet(),
    val availableFrom: Instant? = null,
    val availableTo: Instant? = null,
)

data class AddRecordingRequest(
    @field:Min(1) @field:Max(500) val trackNumber: Int,
    @field:NotBlank @field:Size(max = 300) val title: String,
    val isrc: String? = null,
)

data class ReasonRequest(@field:NotBlank @field:Size(max = 1000) val reason: String)
data class RightsDecisionRequest(val decision: RightsReviewStatus, @field:NotBlank @field:Size(max = 1000) val reason: String)

@RestController
@RequestMapping("/api/v1")
class CatalogueController(private val catalogue: CatalogueService) {

    @PostMapping("/artists")
    @ResponseStatus(HttpStatus.CREATED)
    fun createArtist(actor: Actor, @Valid @RequestBody body: CreateArtistRequest) = CreatedResponse(catalogue.createArtist(actor, body.name))

    @GetMapping("/artists/{artistId}")
    fun artist(@PathVariable artistId: UUID) = ArtistResponse(artistId, catalogue.artistName(artistId))

    @PostMapping("/artists/{artistId}/members")
    @ResponseStatus(HttpStatus.CREATED)
    fun addMember(actor: Actor, @PathVariable artistId: UUID, @RequestBody body: AddMemberRequest) =
        CreatedResponse(catalogue.addArtistMember(actor, artistId, body.accountId, body.role))

    @PostMapping("/releases")
    @ResponseStatus(HttpStatus.CREATED)
    fun createRelease(actor: Actor, @Valid @RequestBody body: CreateReleaseRequest) = CreatedResponse(
        catalogue.createDraft(actor, NewRelease(body.artistId, body.title, body.type, body.territories, body.availableFrom, body.availableTo)),
    )

    /** Batch lookup of published recordings, in request order; unknown or unpublished ids are omitted. */
    @GetMapping("/recordings")
    fun recordings(@RequestParam ids: List<UUID>): List<RecordingSummary> = catalogue.recordingSummaries(ids)

    /** Public view: only published releases are visible. */
    @GetMapping("/releases/{releaseId}")
    fun release(@PathVariable releaseId: UUID): Release = catalogue.publicRelease(releaseId)

    @GetMapping("/releases/{releaseId}/draft")
    fun draft(actor: Actor, @PathVariable releaseId: UUID): ReleaseDraftView = catalogue.draftView(actor, releaseId)

    /** Artists the caller is a member of, with what their grants allow. */
    @GetMapping("/me/artists")
    fun myArtists(actor: Actor): List<ArtistMembership> = catalogue.myArtists(actor)

    /** The artist's whole catalogue in every state, newest first; members and platform reviewers only. */
    @GetMapping("/artists/{artistId}/releases")
    fun artistReleases(
        actor: Actor,
        @PathVariable artistId: UUID,
        @RequestParam(required = false) after: UUID?,
        @RequestParam(defaultValue = "25") limit: Int,
    ): ReleasePage = catalogue.releasesOfArtist(actor, artistId, after, limit)

    /** Moves a rejected release back to draft so the artist can address the review note. */
    @PostMapping("/releases/{releaseId}/reopen")
    fun reopen(actor: Actor, @PathVariable releaseId: UUID): Release = catalogue.reopen(actor, releaseId)

    @PostMapping("/releases/{releaseId}/recordings")
    @ResponseStatus(HttpStatus.CREATED)
    fun addRecording(actor: Actor, @PathVariable releaseId: UUID, @Valid @RequestBody body: AddRecordingRequest) =
        CreatedResponse(catalogue.addRecording(actor, releaseId, NewRecording(body.trackNumber, body.title, body.isrc)))

    @PostMapping("/releases/{releaseId}/submit-review")
    fun submit(actor: Actor, @PathVariable releaseId: UUID): Release = catalogue.submitForReview(actor, releaseId)

    @PostMapping("/releases/{releaseId}/rights-decision")
    fun rightsDecision(actor: Actor, @PathVariable releaseId: UUID, @Valid @RequestBody body: RightsDecisionRequest): Release =
        catalogue.recordRightsDecision(actor, releaseId, body.decision, body.reason)

    @PostMapping("/releases/{releaseId}/publish")
    fun publish(actor: Actor, @PathVariable releaseId: UUID): Release = catalogue.publish(actor, releaseId)

    @PostMapping("/releases/{releaseId}/reject")
    fun reject(actor: Actor, @PathVariable releaseId: UUID, @Valid @RequestBody body: ReasonRequest): Release =
        catalogue.reject(actor, releaseId, body.reason)

    @PostMapping("/releases/{releaseId}/takedown")
    fun takeDown(actor: Actor, @PathVariable releaseId: UUID, @Valid @RequestBody body: ReasonRequest): Release =
        catalogue.takeDown(actor, releaseId, body.reason)
}
