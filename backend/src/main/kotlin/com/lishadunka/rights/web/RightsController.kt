package com.lishadunka.rights.web

import com.lishadunka.identity.Actor
import com.lishadunka.rights.RecordingRights
import com.lishadunka.rights.RightsParty
import com.lishadunka.rights.RightsProposal
import com.lishadunka.rights.RightsService
import com.lishadunka.rights.RightsSnapshotStatus
import com.lishadunka.rights.RightsStatement
import com.lishadunka.rights.SplitShare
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
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.util.UUID

data class RightsIdResponse(val id: UUID)
data class CreatePartyRequest(@field:NotBlank @field:Size(max = 200) val displayName: String, val linkToMe: Boolean = false)
data class SplitRequest(val partyId: UUID, @field:Min(1) @field:Max(10_000) val basisPoints: Int)
data class ProposeRightsRequest(
    @field:Size(min = 1, max = 250) val territories: Set<String>,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate? = null,
    @field:NotBlank @field:Size(max = 500) val evidenceRef: String,
    @field:Size(min = 1, max = 50) @field:Valid val splits: List<SplitRequest>,
)
data class RightsDecisionBody(val decision: RightsSnapshotStatus, @field:NotBlank @field:Size(max = 1000) val reason: String)

@RestController
@RequestMapping("/api/v1")
class RightsController(private val rights: RightsService) {

    @PostMapping("/rights-parties")
    @ResponseStatus(HttpStatus.CREATED)
    fun createParty(actor: Actor, @Valid @RequestBody body: CreatePartyRequest) = RightsIdResponse(rights.createParty(actor, body.displayName, body.linkToMe))

    /** Parties the caller created or is linked to. */
    @GetMapping("/rights-parties")
    fun myParties(actor: Actor): List<RightsParty> = rights.myParties(actor)

    /** Live rights statements for a recording; editors of the owning artist and rights reviewers only. */
    @GetMapping("/recordings/{recordingId}/rights")
    fun statements(actor: Actor, @PathVariable recordingId: UUID): List<RightsStatement> = rights.statementsForEditor(actor, recordingId)

    @PostMapping("/recordings/{recordingId}/rights")
    @ResponseStatus(HttpStatus.CREATED)
    fun propose(actor: Actor, @PathVariable recordingId: UUID, @Valid @RequestBody body: ProposeRightsRequest) = RightsIdResponse(
        rights.propose(
            actor, recordingId,
            RightsProposal(body.territories, body.effectiveFrom, body.effectiveTo, body.evidenceRef, body.splits.map { SplitShare(it.partyId, it.basisPoints) }),
        ),
    )

    @PostMapping("/rights/{snapshotId}/decision")
    fun decide(actor: Actor, @PathVariable snapshotId: UUID, @Valid @RequestBody body: RightsDecisionBody): RecordingRights =
        rights.decide(actor, snapshotId, body.decision, body.reason)
}
