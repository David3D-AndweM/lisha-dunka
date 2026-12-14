package com.lishadunka.media

import com.lishadunka.catalogue.ArtworkStatus
import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.MediaStatus
import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class UploadRequest(val contentType: String, val sizeBytes: Long, val sha256: String)

data class UploadInstructions(
    val uploadSessionId: UUID,
    val method: String,
    val uploadUrl: String,
    val requiredHeaders: Map<String, String>,
    val expiresAt: Instant,
)

data class UploadAccepted(val uploadSessionId: UUID, val assetId: UUID, val status: String)

/**
 * Upload authorization (TDS §9.1 steps 2-3). The API never relays audio bytes: it issues a short-lived URL for a
 * single server-chosen key in the private quarantine bucket, then verifies the stored object on completion and
 * queues it for isolated processing.
 */
@Service
class UploadService(
    private val media: MediaRepository,
    private val storage: ObjectStorage,
    private val catalogue: CatalogueService,
    private val audit: AuditLog,
    private val properties: MediaProperties,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Audio for one recording in a draft release. */
    @Transactional
    fun start(actor: Actor, recordingId: UUID, request: UploadRequest): UploadInstructions {
        catalogue.requireEditableRecording(actor, recordingId)
        return open(actor, UploadPurpose.RECORDING_AUDIO, recordingId, request, AudioContainer.acceptedContentTypes, properties.maxUploadBytes)
    }

    /** Cover artwork for a draft release. */
    @Transactional
    fun startArtwork(actor: Actor, releaseId: UUID, request: UploadRequest): UploadInstructions {
        catalogue.requireEditableRelease(actor, releaseId)
        return open(actor, UploadPurpose.RELEASE_ARTWORK, releaseId, request, ImageFormat.acceptedContentTypes, ArtworkTools.MAX_UPLOAD_BYTES)
    }

    private fun open(actor: Actor, purpose: UploadPurpose, targetId: UUID, request: UploadRequest, acceptedTypes: Set<String>, maxBytes: Long): UploadInstructions {
        val contentType = request.contentType.trim().lowercase()
        if (contentType !in acceptedTypes) {
            throw DomainException(ErrorCode.VALIDATION_FAILED, "Unsupported file type", mapOf("contentType" to "one of ${acceptedTypes.sorted()}"))
        }
        require(request.sizeBytes in 1..maxBytes) { "sizeBytes must be within 1..$maxBytes" }
        val sha256 = request.sha256.trim().lowercase()
        require(SHA256.matches(sha256)) { "sha256 must be 64 hex characters" }

        val sessionId = UUID.randomUUID()
        val prefix = if (purpose == UploadPurpose.RECORDING_AUDIO) "uploads" else "artwork-uploads"
        val session = UploadSession(
            id = sessionId,
            purpose = purpose,
            targetId = targetId,
            accountId = actor.accountId,
            objectKey = "$prefix/$targetId/$sessionId",
            contentType = contentType,
            sizeBytes = request.sizeBytes,
            sha256 = sha256,
            status = UploadStatus.AWAITING_UPLOAD,
            expiresAt = clock.instant().plus(properties.uploadUrlTtl),
        )
        media.insertSession(session)
        val url = storage.presignedPut(properties.storage.quarantineBucket, session.objectKey, properties.uploadUrlTtl)
        audit.succeeded(actor.accountId, "START_UPLOAD_$purpose", purpose.resourceType, targetId.toString(), "session $sessionId")
        return UploadInstructions(sessionId, "PUT", url, mapOf("Content-Type" to contentType), session.expiresAt)
    }

    /**
     * Confirms the object landed with the declared size and queues processing. Checksum and content checks happen
     * in the worker, because they require reading the whole file. Idempotent for the same uploader.
     * Domain rejections commit the session's EXPIRED state instead of rolling it back.
     */
    @Transactional(noRollbackFor = [DomainException::class])
    fun complete(actor: Actor, sessionId: UUID): UploadAccepted {
        val session = media.sessionForUpdate(sessionId)
        if (session == null || session.accountId != actor.accountId) {
            audit.denied(actor.accountId, "COMPLETE_UPLOAD", "UPLOAD_SESSION", sessionId.toString()) // unknown and foreign alike
            throw ForbiddenException()
        }
        if (session.status == UploadStatus.UPLOADED) {
            val id = when (session.purpose) {
                UploadPurpose.RECORDING_AUDIO -> media.assetIdForSession(sessionId)
                UploadPurpose.RELEASE_ARTWORK -> media.artworkIdForSession(sessionId)
            }
            return UploadAccepted(sessionId, requireNotNull(id) { "uploaded session $sessionId has no target row" }, "PROCESSING")
        }
        if (session.status == UploadStatus.EXPIRED || clock.instant().isAfter(session.expiresAt.plus(COMPLETION_GRACE))) {
            media.markSession(sessionId, UploadStatus.EXPIRED)
            throw DomainException(ErrorCode.CONFLICT, "Upload session expired; start a new upload")
        }
        when (session.purpose) {
            UploadPurpose.RECORDING_AUDIO -> catalogue.requireEditableRecording(actor, session.targetId)
            UploadPurpose.RELEASE_ARTWORK -> catalogue.requireEditableRelease(actor, session.targetId)
        }

        val stored = storage.sizeOf(properties.storage.quarantineBucket, session.objectKey)
            ?: throw DomainException(ErrorCode.CONFLICT, "No uploaded object found for this session")
        if (stored != session.sizeBytes) {
            storage.delete(properties.storage.quarantineBucket, session.objectKey)
            media.markSession(sessionId, UploadStatus.EXPIRED)
            throw DomainException(ErrorCode.VALIDATION_FAILED, "Uploaded size does not match the declared size")
        }

        val id = UUID.randomUUID()
        media.markSession(sessionId, UploadStatus.UPLOADED)
        when (session.purpose) {
            UploadPurpose.RECORDING_AUDIO -> {
                media.insertAssetAndJob(id, session, properties.worker.maxAttempts)
                catalogue.recordMediaOutcome(session.targetId, MediaStatus.PENDING, null)
            }
            UploadPurpose.RELEASE_ARTWORK -> {
                media.insertArtworkAndJob(id, session, properties.worker.maxAttempts)
                catalogue.recordArtworkOutcome(session.targetId, ArtworkStatus.PENDING, null)
            }
        }
        audit.succeeded(actor.accountId, "COMPLETE_UPLOAD", session.purpose.resourceType, session.targetId.toString(), "session $sessionId -> $id")
        return UploadAccepted(sessionId, id, "PROCESSING")
    }

    /** Expires sessions never completed (an hour past URL expiry) and deletes their unscanned quarantine objects. */
    fun expireAbandoned(): Int {
        val keys = media.expireAbandonedSessions(clock.instant().minus(COMPLETION_GRACE), ABANDON_BATCH)
        keys.forEach { key ->
            runCatching { storage.delete(properties.storage.quarantineBucket, key) }
                .onFailure { log.warn("Could not delete abandoned upload {}", key, it) }
        }
        return keys.size
    }

    private val UploadPurpose.resourceType: String
        get() = if (this == UploadPurpose.RECORDING_AUDIO) "RECORDING" else "RELEASE"

    private companion object {
        val SHA256 = Regex("^[0-9a-f]{64}$")
        /** Lets a large upload that started before expiry finish and be confirmed. */
        val COMPLETION_GRACE: java.time.Duration = java.time.Duration.ofHours(1)
        const val ABANDON_BATCH = 500
    }
}
