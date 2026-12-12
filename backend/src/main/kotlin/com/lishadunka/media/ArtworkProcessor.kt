package com.lishadunka.media

import com.lishadunka.catalogue.ArtworkStatus
import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.identity.AuditLog
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Cover-art pipeline: verify checksum and size, sniff, malware-scan, probe dimensions, render metadata-free JPEG
 * derivatives, publish them under an artwork-scoped path, and report the outcome to the catalogue.
 */
@Component
class ArtworkProcessor(
    private val media: MediaRepository,
    private val storage: ObjectStorage,
    private val scanner: MalwareScanner,
    private val catalogue: CatalogueService,
    private val audit: AuditLog,
    properties: MediaProperties,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tools = ArtworkTools(properties.worker)
    private val buckets = properties.storage

    @OptIn(ExperimentalPathApi::class)
    fun process(job: ArtworkJob): JobOutcome {
        val workDir = Files.createTempDirectory("lisha-artwork-")
        return try {
            validateAndPublish(job, workDir)
            runCatching { storage.delete(buckets.quarantineBucket, job.sourceKey) }
                .onFailure { log.warn("Could not delete processed artwork upload {}", job.sourceKey, it) }
            JobOutcome.VALIDATED
        } catch (ex: MediaRejectedException) {
            reject(job, ex.reason)
            JobOutcome.REJECTED
        } catch (ex: Exception) {
            if (job.attempts >= job.maxAttempts) {
                log.error("Artwork job {} failed permanently after {} attempts", job.jobId, job.attempts, ex)
                reject(job, "processing failed after ${job.attempts} attempts")
                JobOutcome.FAILED
            } else {
                log.warn("Artwork job {} attempt {} failed; retrying", job.jobId, job.attempts, ex)
                tx.executeWithoutResult { media.retryLater(job.jobId, "${ex.javaClass.simpleName}: ${ex.message}", JobBackoff.delayAfter(job.attempts)) }
                JobOutcome.RETRY_SCHEDULED
            }
        } finally {
            runCatching { workDir.deleteRecursively() }.onFailure { log.warn("Could not delete artwork work dir {}", workDir, it) }
        }
    }

    private fun validateAndPublish(job: ArtworkJob, workDir: Path) {
        val source = workDir.resolve("source")
        storage.download(buckets.quarantineBucket, job.sourceKey, source)
        if (Files.size(source) != job.sizeBytes) throw MediaRejectedException("stored object size does not match the declared size")
        if (sha256Of(source) != job.sha256) throw MediaRejectedException("checksum does not match the declared sha256")
        val format = ImageFormat.sniff(source) ?: throw MediaRejectedException("file is not a supported image format")
        when (val scan = scanner.scan(source)) {
            is ScanResult.Infected -> throw MediaRejectedException("malware detected (${scan.signature})")
            ScanResult.Clean -> Unit
        }
        val probe = tools.probe(source, format)

        val basePath = "artwork/${job.releaseId}/${job.artworkId}"
        ArtworkTools.DERIVATIVE_EDGES.forEach { edge ->
            val rendered = tools.render(source, edge, workDir.resolve("$edge.jpg"))
            storage.upload(buckets.mediaBucket, "$basePath/$edge.jpg", rendered, "image/jpeg")
        }

        tx.executeWithoutResult {
            media.validateArtwork(job.artworkId, probe.width, probe.height, basePath)
            media.finishJob(job.jobId, succeeded = true, error = null)
            if (media.latestArtworkId(job.releaseId) == job.artworkId) {
                catalogue.recordArtworkOutcome(job.releaseId, ArtworkStatus.VALIDATED, basePath)
            }
            audit.succeeded(null, "ARTWORK_VALIDATED", "ARTWORK", job.artworkId.toString(), "${probe.width}x${probe.height} ${probe.codec}")
        }
    }

    private fun reject(job: ArtworkJob, reason: String) {
        log.info("Artwork {} rejected: {}", job.artworkId, reason)
        tx.executeWithoutResult {
            media.rejectArtwork(job.artworkId, reason)
            media.finishJob(job.jobId, succeeded = false, error = reason)
            if (media.latestArtworkId(job.releaseId) == job.artworkId) catalogue.recordArtworkOutcome(job.releaseId, ArtworkStatus.FAILED, null)
            audit.succeeded(null, "ARTWORK_REJECTED", "ARTWORK", job.artworkId.toString(), reason)
        }
        runCatching { storage.delete(buckets.quarantineBucket, job.sourceKey) }
            .onFailure { log.warn("Could not delete rejected artwork upload {}", job.sourceKey, it) }
    }
}
