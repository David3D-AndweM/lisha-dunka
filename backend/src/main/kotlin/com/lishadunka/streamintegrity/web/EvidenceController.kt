package com.lishadunka.streamintegrity.web

import com.lishadunka.identity.Actor
import com.lishadunka.streamintegrity.EvidenceEvent
import com.lishadunka.streamintegrity.EvidenceKind
import com.lishadunka.streamintegrity.EvidenceResult
import com.lishadunka.streamintegrity.StreamIntegrityService
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class EvidenceEventRequest(
    @field:Pattern(regexp = "^[A-Za-z0-9._:-]{1,128}$") val eventKey: String,
    val kind: EvidenceKind,
    @field:Min(0) val positionMs: Int,
)

/** Batched so clients on intermittent mobile networks can flush buffered events in one request. */
data class EvidenceBatchRequest(@field:Size(min = 1, max = 50) @field:Valid val events: List<EvidenceEventRequest>)

data class EvidenceBatchResponse(val results: List<EvidenceResult>)

@RestController
class EvidenceController(private val integrity: StreamIntegrityService) {

    @PostMapping("/api/v1/playback-sessions/{sessionId}/evidence")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun ingest(actor: Actor, @PathVariable sessionId: UUID, @Valid @RequestBody body: EvidenceBatchRequest) =
        EvidenceBatchResponse(integrity.ingest(actor, sessionId, body.events.map { EvidenceEvent(it.eventKey, it.kind, it.positionMs) }))
}
