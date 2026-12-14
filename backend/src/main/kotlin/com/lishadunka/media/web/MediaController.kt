package com.lishadunka.media.web

import com.lishadunka.identity.Actor
import com.lishadunka.media.MediaStatusService
import com.lishadunka.media.ReleaseMediaStatus
import com.lishadunka.media.UploadAccepted
import com.lishadunka.media.UploadInstructions
import com.lishadunka.media.UploadRequest
import com.lishadunka.media.UploadService
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class StartUploadRequest(
    @field:NotBlank val contentType: String,
    @field:Min(1) val sizeBytes: Long,
    @field:Pattern(regexp = "^[0-9a-fA-F]{64}$") val sha256: String,
)

@RestController
@RequestMapping("/api/v1")
class MediaController(private val uploads: UploadService, private val status: MediaStatusService) {

    /** Latest upload outcome for each recording and for the artwork of a release; editors and reviewers only. */
    @GetMapping("/releases/{releaseId}/media-status")
    fun mediaStatus(actor: Actor, @PathVariable releaseId: UUID): ReleaseMediaStatus = status.forRelease(actor, releaseId)


    /** Returns a short-lived URL for uploading one audio file directly to private storage. */
    @PostMapping("/recordings/{recordingId}/upload-sessions")
    @ResponseStatus(HttpStatus.CREATED)
    fun start(actor: Actor, @PathVariable recordingId: UUID, @Valid @RequestBody body: StartUploadRequest): UploadInstructions =
        uploads.start(actor, recordingId, UploadRequest(body.contentType, body.sizeBytes, body.sha256))

    /** Returns a short-lived URL for uploading the release's cover artwork (JPEG, PNG or WebP; square, >= 1000px). */
    @PostMapping("/releases/{releaseId}/artwork-upload-sessions")
    @ResponseStatus(HttpStatus.CREATED)
    fun startArtwork(actor: Actor, @PathVariable releaseId: UUID, @Valid @RequestBody body: StartUploadRequest): UploadInstructions =
        uploads.startArtwork(actor, releaseId, UploadRequest(body.contentType, body.sizeBytes, body.sha256))

    @PostMapping("/upload-sessions/{sessionId}/complete")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun complete(actor: Actor, @PathVariable sessionId: UUID): UploadAccepted = uploads.complete(actor, sessionId)
}
