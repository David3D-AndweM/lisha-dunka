package com.lishadunka.media

import com.lishadunka.monetization.StreamQuality
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.net.InetAddress
import java.util.UUID

/** Routes a claimed job to the processor for its target type. */
@Component
class MediaJobDispatcher(private val audio: MediaProcessor, private val artwork: ArtworkProcessor) {
    fun process(job: ClaimedJob): JobOutcome = when (job) {
        is AudioJob -> audio.process(job)
        is ArtworkJob -> artwork.process(job)
    }
}

/**
 * Polls the durable job table and expires abandoned uploads. Enabled only on worker deployments
 * (`lisha.media.worker.enabled=true`) so that FFmpeg never runs inside request-serving API processes (TDS §1).
 */
@Component
@ConditionalOnProperty("lisha.media.worker.enabled", havingValue = "true")
class MediaWorker(
    private val media: MediaRepository,
    private val dispatcher: MediaJobDispatcher,
    private val uploads: UploadService,
    private val properties: MediaProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val workerId = "${runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("worker")}-${UUID.randomUUID().toString().take(8)}"

    @Scheduled(fixedDelayString = "\${lisha.media.worker.poll-interval-ms:5000}")
    fun poll() {
        repeat(MAX_JOBS_PER_TICK) {
            val job = media.claimNext(workerId, properties.worker.lease) ?: return
            dispatcher.process(job)
        }
    }

    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT1M")
    fun expireAbandonedUploads() {
        val expired = uploads.expireAbandoned()
        if (expired > 0) log.info("Expired {} abandoned upload sessions", expired)
    }

    private companion object {
        const val MAX_JOBS_PER_TICK = 10
    }
}

/** Read API used by playback to locate the current rendition of a recording. */
@Service
class MediaDelivery(private val media: MediaRepository) {

    /** Path of the current rendition directory (relative to the media origin), or null if none is published. */
    fun renditionPath(recordingId: UUID, quality: StreamQuality): String? = media.currentRenditionPath(recordingId, quality)

    /** EBU R128 integrated loudness of the current asset, for client-side volume normalization. */
    fun integratedLoudness(recordingId: UUID): BigDecimal? = media.integratedLoudness(recordingId)
}
