package com.lishadunka.catalogue

import com.lishadunka.identity.Actor
import com.lishadunka.identity.AuditLog
import com.lishadunka.identity.AuthorizationService
import com.lishadunka.identity.GrantService
import com.lishadunka.identity.Permission
import com.lishadunka.identity.ResourceRef
import com.lishadunka.identity.ResourceType
import com.lishadunka.identity.Role
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.ForbiddenException
import com.lishadunka.shared.NotFoundException
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class NewRelease(
    val artistId: UUID,
    val title: String,
    val type: ReleaseType,
    val territories: Set<String>,
    val availableFrom: Instant?,
    val availableTo: Instant?,
)

data class NewRecording(val trackNumber: Int, val title: String, val isrc: String?)

/**
 * Catalogue use cases. Every mutation checks the actor's grant on the owning artist (INV-01) or a platform
 * review permission, and every state transition is audited and recorded in status history.
 */
@Service
class CatalogueService(
    private val releases: ReleaseRepository,
    private val authorization: AuthorizationService,
    private val grants: GrantService,
    private val audit: AuditLog,
    private val events: ApplicationEventPublisher,
) {

    @Transactional
    fun createArtist(actor: Actor, name: String): UUID {
        val trimmed = name.trim()
        require(trimmed.length in 1..200) { "artist name must be 1-200 characters" }
        val id = UUID.randomUUID()
        releases.insertArtist(id, trimmed, actor.accountId)
        grants.grantOwnershipOfNewResource(actor, ResourceRef.artist(id), Role.ARTIST_OWNER)
        audit.succeeded(actor.accountId, "CREATE_ARTIST", "ARTIST", id.toString())
        return id
    }

    fun artistName(artistId: UUID): String = releases.findArtistName(artistId) ?: throw NotFoundException("Artist")

    @Transactional
    fun addArtistMember(actor: Actor, artistId: UUID, accountId: UUID, role: Role): UUID {
        artistName(artistId)
        return grants.grant(actor, accountId, ResourceRef.artist(artistId), role)
    }

    @Transactional
    fun createDraft(actor: Actor, request: NewRelease): UUID {
        authorization.require(actor, Permission.EDIT_CATALOGUE, ResourceRef.artist(request.artistId))
        val title = request.title.trim()
        require(title.length in 1..300) { "title must be 1-300 characters" }
        require(request.territories.all { TERRITORY_CODE.matches(it) }) { "territories must be ISO 3166-1 alpha-2 codes" }
        if (request.availableFrom != null && request.availableTo != null) {
            require(request.availableTo.isAfter(request.availableFrom)) { "availableTo must be after availableFrom" }
        }
        val release = Release(
            UUID.randomUUID(), request.artistId, title, request.type, ReleaseStatus.DRAFT, RightsReviewStatus.PENDING,
            request.territories, request.availableFrom, request.availableTo, emptyList(),
        )
        releases.insertRelease(release)
        audit.succeeded(actor.accountId, "CREATE_RELEASE", "RELEASE", release.id.toString())
        return release.id
    }

    @Transactional
    fun addRecording(actor: Actor, releaseId: UUID, request: NewRecording): UUID {
        val release = loadForEdit(actor, releaseId)
        if (release.status != ReleaseStatus.DRAFT) throw DomainException(ErrorCode.CONFLICT, "Recordings can only be added to a draft release")
        val title = request.title.trim()
        require(title.length in 1..300) { "title must be 1-300 characters" }
        require(request.isrc == null || ISRC_FORMAT.matches(request.isrc)) { "isrc must be a valid 12-character ISRC" }
        val recording = Recording(UUID.randomUUID(), request.trackNumber, title, request.isrc, null, MediaStatus.PENDING)
        releases.insertRecording(releaseId, recording)
        return recording.id
    }

    /**
     * Authorizes replacing a recording's audio: the actor must edit the owning artist's catalogue and the release must
     * still be a draft. A missing recording and a foreign one are indistinguishable (INV-01).
     */
    @Transactional
    fun requireEditableRecording(actor: Actor, recordingId: UUID) {
        val releaseId = releases.findRecordingRelease(recordingId) ?: run {
            audit.denied(actor.accountId, Permission.EDIT_CATALOGUE.name, "RECORDING", recordingId.toString())
            throw ForbiddenException()
        }
        val release = loadForEdit(actor, releaseId)
        if (release.status != ReleaseStatus.DRAFT) throw DomainException(ErrorCode.CONFLICT, "Audio can only be replaced while the release is a draft")
    }

    /** Authorizes replacing a release's cover artwork: catalogue editor on the artist, release still a draft. */
    @Transactional
    fun requireEditableRelease(actor: Actor, releaseId: UUID) {
        val release = loadForEdit(actor, releaseId)
        if (release.status != ReleaseStatus.DRAFT) throw DomainException(ErrorCode.CONFLICT, "Artwork can only be replaced while the release is a draft")
    }

    /**
     * Called by the media pipeline for cover artwork. A VALIDATED outcome carries the rendition path; PENDING and
     * FAILED keep any previously validated path so a failed replacement never removes working artwork.
     */
    @Transactional
    fun recordArtworkOutcome(releaseId: UUID, status: ArtworkStatus, path: String?) {
        require(status != ArtworkStatus.VALIDATED || path != null) { "validated artwork requires a path" }
        releases.load(releaseId, forUpdate = true)
        releases.updateArtwork(releaseId, status, path)
        audit.succeeded(null, "ARTWORK_$status", "RELEASE", releaseId.toString())
    }

    /**
     * Called by the media pipeline: PENDING when new audio is accepted for processing, then VALIDATED or FAILED.
     * Not exposed to clients.
     */
    @Transactional
    fun recordMediaOutcome(recordingId: UUID, status: MediaStatus, durationMs: Int?) {
        require(status != MediaStatus.VALIDATED || (durationMs != null && durationMs > 0)) { "validated media requires a duration" }
        val releaseId = releases.findRecordingRelease(recordingId) ?: throw NotFoundException("Recording")
        releases.load(releaseId, forUpdate = true)
        releases.updateRecordingMedia(recordingId, status, durationMs)
        audit.succeeded(null, "MEDIA_$status", "RECORDING", recordingId.toString())
    }

    @Transactional
    fun submitForReview(actor: Actor, releaseId: UUID): Release {
        val release = loadForEdit(actor, releaseId)
        val failures = release.submissionGateFailures()
        if (failures.isNotEmpty()) throw gatesFailed(failures)
        return transition(actor, release, ReleaseStatus.IN_REVIEW, null)
    }

    @Transactional
    fun recordRightsDecision(actor: Actor, releaseId: UUID, decision: RightsReviewStatus, reason: String): Release {
        require(decision != RightsReviewStatus.PENDING) { "decision must be APPROVED or DISPUTED" }
        require(reason.isNotBlank()) { "a reason is required" }
        authorization.require(actor, Permission.APPROVE_RIGHTS, ResourceRef.PLATFORM)
        val release = releases.load(releaseId, forUpdate = true)
        releases.updateRightsStatus(releaseId, decision)
        audit.succeeded(actor.accountId, "RIGHTS_$decision", "RELEASE", releaseId.toString(), reason)
        return release.copy(rightsStatus = decision)
    }

    /** Idempotent: publishing an already-published release returns it unchanged. */
    @Transactional
    fun publish(actor: Actor, releaseId: UUID): Release {
        authorization.require(actor, Permission.REVIEW_CATALOGUE, ResourceRef.PLATFORM)
        val release = releases.load(releaseId, forUpdate = true)
        if (release.status == ReleaseStatus.PUBLISHED) return release
        val failures = release.publicationGateFailures()
        if (failures.isNotEmpty()) throw gatesFailed(failures)
        return transition(actor, release, ReleaseStatus.PUBLISHED, null).also { events.publishEvent(ReleasePublished(releaseId)) }
    }

    @Transactional
    fun reject(actor: Actor, releaseId: UUID, reason: String): Release {
        require(reason.isNotBlank()) { "a reason is required" }
        authorization.require(actor, Permission.REVIEW_CATALOGUE, ResourceRef.PLATFORM)
        return transition(actor, releases.load(releaseId, forUpdate = true), ReleaseStatus.REJECTED, reason)
    }

    @Transactional
    fun takeDown(actor: Actor, releaseId: UUID, reason: String): Release {
        require(reason.isNotBlank()) { "a reason is required" }
        authorization.require(actor, Permission.REVIEW_CATALOGUE, ResourceRef.PLATFORM)
        return transition(actor, releases.load(releaseId, forUpdate = true), ReleaseStatus.TAKEN_DOWN, reason)
            .also { events.publishEvent(ReleaseWithdrawn(releaseId)) }
    }

    /** Current state of a release for projections, or null if it does not exist. Not an authorization-checked view. */
    fun releaseState(releaseId: UUID): Release? = releases.find(releaseId)

    /** Identifiers of every currently published release, for rebuilding projections. */
    fun publishedReleaseIds(): List<UUID> = releases.publishedReleaseIds()

    /** Listener-facing metadata for up to [MAX_RECORDING_LOOKUP] recordings; unpublished ones are simply absent. */
    fun recordingSummaries(recordingIds: Collection<UUID>): List<RecordingSummary> {
        require(recordingIds.size <= MAX_RECORDING_LOOKUP) { "at most $MAX_RECORDING_LOOKUP ids per request" }
        val order = recordingIds.withIndex().associate { it.value to it.index }
        return releases.publishedRecordingSummaries(recordingIds.toSet()).sortedBy { order[it.id] }
    }

    /** The subset of [recordingIds] that currently belong to published releases (one query). */
    fun publishedRecordings(recordingIds: Collection<UUID>): Set<UUID> = releases.publishedRecordings(recordingIds)

    /** True if the recording belongs to a currently published release (any territory). */
    fun isPublishedRecording(recordingId: UUID): Boolean =
        releases.findRecordingRelease(recordingId)?.let { releases.find(it)?.status == ReleaseStatus.PUBLISHED } ?: false

    fun publicRelease(releaseId: UUID): Release {
        val release = releases.load(releaseId)
        if (release.status != ReleaseStatus.PUBLISHED) throw NotFoundException("Release")
        return release
    }

    /** Draft view for authorized editors. Unauthorized callers get FORBIDDEN without existence disclosure. */
    fun releaseForEditor(actor: Actor, releaseId: UUID): Release {
        val release = releases.find(releaseId)
        val isEditor = release != null && authorization.isAllowed(actor, Permission.EDIT_CATALOGUE, ResourceRef.artist(release.artistId))
        if (!isEditor) authorization.require(actor, Permission.REVIEW_CATALOGUE, ResourceRef.PLATFORM)
        return release ?: throw NotFoundException("Release")
    }

    /** Editor view with the open submission gates and the latest reviewer note; same authorization as [releaseForEditor]. */
    fun draftView(actor: Actor, releaseId: UUID): ReleaseDraftView {
        val release = releaseForEditor(actor, releaseId)
        return ReleaseDraftView(release, release.submissionGateFailures(), releases.latestReviewNote(releaseId))
    }

    /** Artists the actor holds an active grant on, with the capabilities those grants confer. */
    fun myArtists(actor: Actor): List<ArtistMembership> {
        val grants = authorization.activeGrantsOn(actor.accountId, ResourceType.ARTIST)
        val names = releases.artistNames(grants.keys)
        return grants.mapNotNull { (artistId, roles) ->
            val name = names[artistId] ?: return@mapNotNull null
            val permissions = roles.flatMap { it.permissions }.toSet()
            ArtistMembership(
                artistId, name, roles.sortedBy { it.ordinal },
                canEditCatalogue = Permission.EDIT_CATALOGUE in permissions,
                canViewEarnings = Permission.VIEW_EARNINGS in permissions,
                canManageMembers = Permission.MANAGE_MEMBERS in permissions,
            )
        }.sortedBy { it.name.lowercase() }
    }

    /**
     * An artist's whole catalogue (every lifecycle state) for its editors and platform reviewers. An unknown artist
     * and someone else's artist are both FORBIDDEN and audited (INV-01).
     */
    fun releasesOfArtist(actor: Actor, artistId: UUID, after: UUID?, limit: Int): ReleasePage {
        require(limit in 1..MAX_RELEASE_PAGE) { "limit must be within 1..$MAX_RELEASE_PAGE" }
        authorization.requireOnResourceOrPlatform(actor, Permission.EDIT_CATALOGUE, ResourceRef.artist(artistId), Permission.REVIEW_CATALOGUE)
        val rows = releases.releasesOfArtist(artistId, after, limit + 1)
        val page = rows.take(limit)
        return ReleasePage(page, if (rows.size > limit) page.last().id else null)
    }

    /** REJECTED -> DRAFT, so the artist can address the reviewer's note and resubmit. Editors only. */
    @Transactional
    fun reopen(actor: Actor, releaseId: UUID): Release = transition(actor, loadForEdit(actor, releaseId), ReleaseStatus.DRAFT, null)

    /** A missing release and another artist's release produce the same FORBIDDEN response (INV-01). */
    private fun loadForEdit(actor: Actor, releaseId: UUID): Release {
        val release = releases.find(releaseId, forUpdate = true)
        if (release == null) {
            audit.denied(actor.accountId, Permission.EDIT_CATALOGUE.name, "RELEASE", releaseId.toString())
            throw ForbiddenException()
        }
        authorization.require(actor, Permission.EDIT_CATALOGUE, ResourceRef.artist(release.artistId))
        return release
    }

    private fun transition(actor: Actor, release: Release, to: ReleaseStatus, reason: String?): Release {
        if (!release.status.canTransitionTo(to)) throw invalidTransition(release.status, to)
        releases.updateStatus(release.id, release.status, to, actor.accountId, reason)
        audit.succeeded(actor.accountId, "RELEASE_$to", "RELEASE", release.id.toString(), reason)
        return release.copy(status = to)
    }

    companion object {
        const val MAX_RECORDING_LOOKUP = 100
        const val MAX_RELEASE_PAGE = 100
    }
}
