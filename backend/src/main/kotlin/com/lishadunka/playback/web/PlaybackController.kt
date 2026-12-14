package com.lishadunka.playback.web

import com.lishadunka.identity.Actor
import com.lishadunka.monetization.StreamQuality
import com.lishadunka.playback.PlaybackGrant
import com.lishadunka.playback.PlaybackService
import com.lishadunka.playback.StartPlayback
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.IDEMPOTENCY_KEY_HEADER
import com.lishadunka.shared.TrustedEdge
import com.lishadunka.shared.requireIdempotencyKey
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import jakarta.validation.constraints.Pattern
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class StartPlaybackRequest(
    val recordingId: UUID,
    val requestedQuality: StreamQuality = StreamQuality.STANDARD,
    @field:Pattern(regexp = "^[A-Za-z0-9._:-]{1,128}$") val deviceId: String? = null,
)

@RestController
@RequestMapping("/api/v1/playback-sessions")
class PlaybackController(private val playback: PlaybackService, private val edge: TrustedEdge) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun start(
        actor: Actor,
        @RequestHeader(IDEMPOTENCY_KEY_HEADER, required = false) idempotencyKey: String?,
        @Valid @RequestBody body: StartPlaybackRequest,
        request: HttpServletRequest,
    ): PlaybackGrant = playback.start(
        actor,
        StartPlayback(body.recordingId, body.requestedQuality, body.deviceId, trustedTerritory(request), requireIdempotencyKey(idempotencyKey)),
    )

    /**
     * The viewer country is asserted by the edge (see [TrustedEdge]). Missing, malformed or unproven means the
     * edge contract is broken or a client tried to claim a territory; fail closed rather than guess.
     */
    private fun trustedTerritory(request: HttpServletRequest): String =
        edge.territoryOf(request)
            ?: throw DomainException(ErrorCode.NOT_AVAILABLE_IN_TERRITORY, "Region could not be determined")
}
