package com.lishadunka.media

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.identity.Actor
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

enum class UploadState { PROCESSING, VALIDATED, REJECTED }

/** The latest upload's outcome. [message] is safe to show the uploader; it never carries scanner internals. */
data class UploadOutcome(val state: UploadState, val message: String?, val uploadedAt: Instant)

data class RecordingMediaStatus(val recordingId: UUID, val latest: UploadOutcome?)

data class ReleaseMediaStatus(val recordings: List<RecordingMediaStatus>, val artwork: UploadOutcome?)

/**
 * Upload outcomes for the artist portal (TDS §9.1 step 6: surface actionable errors). Read-only; authorization is the
 * catalogue's editor view, so foreign and unknown releases are FORBIDDEN and audited (INV-01).
 */
@Service
class MediaStatusService(private val jdbc: JdbcClient, private val catalogue: CatalogueService) {

    fun forRelease(actor: Actor, releaseId: UUID): ReleaseMediaStatus {
        val release = catalogue.releaseForEditor(actor, releaseId)
        val recordingIds = release.recordings.map { it.id }
        val latestAudio = if (recordingIds.isEmpty()) emptyMap() else jdbc.sql(
            """
            select distinct on (recording_id) recording_id, status, rejection_reason, created_at
              from media.assets where recording_id = any(:ids)
             order by recording_id, created_at desc, id
            """,
        )
            .param("ids", recordingIds.toTypedArray())
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to outcome(rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()) }
            .list()
            .toMap()
        val artwork = jdbc.sql(
            "select status, rejection_reason, created_at from media.artwork where release_id = :id order by created_at desc, id limit 1",
        )
            .param("id", releaseId)
            .query { rs, _ -> outcome(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()) }
            .optional()
            .orElse(null)
        return ReleaseMediaStatus(release.recordings.map { RecordingMediaStatus(it.id, latestAudio[it.id]) }, artwork)
    }

    private fun outcome(status: String, reason: String?, at: Instant): UploadOutcome = when (status) {
        "QUARANTINED" -> UploadOutcome(UploadState.PROCESSING, null, at)
        "VALIDATED" -> UploadOutcome(UploadState.VALIDATED, null, at)
        "REJECTED" -> UploadOutcome(UploadState.REJECTED, artistFacing(reason), at)
        else -> error("unknown media status $status")
    }

    companion object {
        /** Malware signature names describe the scanner, not the artist's problem, and help adversaries tune payloads. */
        private const val GENERIC = "We couldn't process this file. Try exporting it again; if it keeps failing, contact support."
        private const val INCOMPLETE = "The upload was incomplete or changed in transit. Upload the file again."

        /**
         * Pipeline reasons are written for operators and may carry tool output (paths, codec internals, scanner
         * signatures). Artists see only these allow-listed translations; anything else gets [GENERIC]. Patterns are
         * anchored so extra text appended to a known reason cannot slip through.
         */
        private val ALLOWED: List<Pair<Regex, (MatchResult) -> String>> = listOf(
            Regex("^file could not be decoded as audio$") to { _ -> "The file could not be read as audio." },
            Regex("^file could not be decoded as an image$") to { _ -> "The file could not be read as an image." },
            Regex("^file is not a supported (audio|image) format$") to { m -> "The file is not a supported ${m.groupValues[1]} format." },
            Regex("^exactly one audio stream is required \\(found \\d+\\)$") to { _ -> "The file must contain exactly one audio stream." },
            Regex("^video streams are not accepted$") to { _ -> "Video is not accepted; upload audio only." },
            Regex("^audio duration could not be determined$") to { _ -> "The track's length could not be determined." },
            Regex("^duration must be between 1 second and (\\d{1,4}) minutes$") to { m -> "The track must be between 1 second and ${m.groupValues[1]} minutes long." },
            Regex("^sample rate must be at least (\\d{4,6}) Hz$") to { m -> "The sample rate must be at least ${m.groupValues[1]} Hz." },
            Regex("^channel count must be 1-8$") to { _ -> "The file must have between 1 and 8 audio channels." },
            Regex("^artwork must be a single still image$") to { _ -> "Artwork must be a single still image." },
            Regex("^image content does not match its format$") to { _ -> "The image content does not match its file type." },
            Regex("^artwork must be square$") to { _ -> "Artwork must be square." },
            Regex("^artwork must be at (least|most) (\\d{2,5})x(\\d{2,5}) pixels$") to { m ->
                "Artwork must be at ${m.groupValues[1]} ${m.groupValues[2]}x${m.groupValues[3]} pixels."
            },
            Regex("^(checksum does not match the declared sha256|stored object size does not match the declared size)$") to { _ -> INCOMPLETE },
            Regex("^malware detected\\b.*") to { _ -> "The file failed the security scan." },
        )

        fun artistFacing(reason: String?): String {
            if (reason == null) return GENERIC
            return ALLOWED.firstNotNullOfOrNull { (pattern, render) -> pattern.matchEntire(reason)?.let(render) } ?: GENERIC
        }
    }
}
