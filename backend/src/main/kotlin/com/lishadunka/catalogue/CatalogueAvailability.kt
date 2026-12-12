package com.lishadunka.catalogue

import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

sealed interface RecordingAvailability {
    data class Playable(val recordingId: UUID, val releaseId: UUID, val artistId: UUID, val durationMs: Int) : RecordingAvailability
    data object NotFound : RecordingAvailability
    data object NotPlayable : RecordingAvailability
    data object NotInTerritory : RecordingAvailability
}

/** Read-only API other modules (playback) use to decide whether a recording may be played. */
@Service
class CatalogueAvailability(private val releases: ReleaseRepository) {

    /** The artist whose catalogue contains the recording, or null if the recording does not exist. */
    fun owningArtist(recordingId: UUID): UUID? = releases.findRecordingRelease(recordingId)?.let { releases.load(it).artistId }

    fun availabilityOf(recordingId: UUID, territory: String, at: Instant): RecordingAvailability {
        val releaseId = releases.findRecordingRelease(recordingId) ?: return RecordingAvailability.NotFound
        val release = releases.load(releaseId)
        val recording = release.recordings.single { it.id == recordingId }
        val blockedOnlyByTerritory = territory !in release.territories &&
            release.copy(territories = release.territories + territory).isPlayableAt(territory, at)
        return when {
            recording.mediaStatus != MediaStatus.VALIDATED || recording.durationMs == null -> RecordingAvailability.NotPlayable
            release.isPlayableAt(territory, at) -> RecordingAvailability.Playable(recordingId, release.id, release.artistId, recording.durationMs)
            blockedOnlyByTerritory -> RecordingAvailability.NotInTerritory
            else -> RecordingAvailability.NotPlayable
        }
    }
}
