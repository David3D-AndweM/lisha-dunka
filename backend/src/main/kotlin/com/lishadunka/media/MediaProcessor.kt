package com.lishadunka.media

import com.lishadunka.catalogue.CatalogueService
import com.lishadunka.catalogue.MediaStatus
import com.lishadunka.identity.AuditLog
import com.lishadunka.shared.Hashing
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

enum class JobOutcome { VALIDATED, REJECTED, RETRY_SCHEDULED, FAILED }

/**
 * Processes one claimed job (TDS §9.1 steps 3-8): download from quarantine, verify checksum and size, sniff the
 * container, malware-scan, probe, measure loudness, transcode immutable HLS renditions, store the master, and
 * only then mark the recording's media VALIDATED. Long-running work happens outside database transactions.
 */
@Component
class MediaProcessor(
    private val media: MediaRepository,
    private val storage: ObjectStorage,
    private val scanner: MalwareScanner,
    private val catalogue: CatalogueService,
    private val audit: AuditLog,
    private val properties: MediaProperties,
    private val tx: TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tools = AudioTools(properties.worker)
    private val buckets = properties.storage

    @OptIn(ExperimentalPathApi::class)
    fun process(job: AudioJob): JobOutcome {
        val workDir = Files.createTempDirectory("lisha-media-")
        return try {
            val outcome = validateAndPublish(job, workDir)
            // Committed already; a failed cleanup must not re-queue a succeeded job. Lifecycle rules sweep leftovers.
            runCatching { storage.delete(buckets.quarantineBucket, job.sourceKey) }
                .onFailure { log.warn("Could not delete processed upload {}", job.sourceKey, it) }
            outcome
        } catch (ex: MediaRejectedException) {
            reject(job, ex.reason)
            JobOutcome.REJECTED
        } catch (ex: Exception) {
            retryOrFail(job, ex)
        } finally {
            runCatching { workDir.deleteRecursively() }.onFailure { log.warn("Could not delete media work dir {}", workDir, it) }
        }
    }

    private fun validateAndPublish(job: AudioJob, workDir: Path): JobOutcome {
        val source = workDir.resolve("source")
        storage.download(buckets.quarantineBucket, job.sourceKey, source)
        if (Files.size(source) != job.sizeBytes) throw MediaRejectedException("stored object size does not match the declared size")
        if (sha256Of(source) != job.sha256) throw MediaRejectedException("checksum does not match the declared sha256")
        val container = AudioContainer.sniff(source) ?: throw MediaRejectedException("file is not a supported audio format")

        when (val scan = scanner.scan(source)) {
            is ScanResult.Infected -> throw MediaRejectedException("malware detected (${scan.signature})")
            ScanResult.Clean -> Unit
        }

        val probe = tools.probe(source)
        val loudness = tools.integratedLoudness(source)
        val outputs = AudioTools.RENDITIONS.map { spec -> tools.transcode(source, spec, workDir.resolve("out").resolve(spec.quality.name.lowercase())) }

        val records = outputs.map { output -> publishRendition(job, output) }
        val masterKey = "masters/${job.recordingId}/${job.assetId}.${container.name.lowercase()}"
        storage.upload(buckets.mastersBucket, masterKey, source, container.contentTypes.first())

        tx.executeWithoutResult {
            media.validateAsset(job.assetId, masterKey, probe, loudness)
            records.forEach { media.insertRendition(job.assetId, it) }
            media.finishJob(job.jobId, succeeded = true, error = null)
            if (media.latestAssetId(job.recordingId) == job.assetId) {
                media.setCurrentAsset(job.recordingId, job.assetId)
                catalogue.recordMediaOutcome(job.recordingId, MediaStatus.VALIDATED, probe.durationMs)
            }
            audit.succeeded(null, "MEDIA_VALIDATED", "MEDIA_ASSET", job.assetId.toString(), "${probe.codec} ${probe.durationMs}ms")
        }
        return JobOutcome.VALIDATED
    }

    /** Uploads one rendition under an asset-scoped path, so a re-upload never overwrites cached CDN objects. */
    private fun publishRendition(job: AudioJob, output: RenditionOutput): RenditionRecord {
        val basePath = "recordings/${job.recordingId}/${job.assetId}/${output.spec.quality.name.lowercase()}"
        output.segments.forEach { storage.upload(buckets.mediaBucket, "$basePath/${it.fileName}", it, "video/mp2t") }
        storage.upload(buckets.mediaBucket, "$basePath/index.m3u8", output.manifest, "application/vnd.apple.mpegurl")
        return RenditionRecord(
            quality = output.spec.quality,
            codec = "aac",
            bitrateKbps = output.spec.bitrateKbps,
            basePath = basePath,
            segmentCount = output.segments.size,
            totalBytes = output.segments.sumOf { Files.size(it) } + Files.size(output.manifest),
            manifestSha256 = Hashing.sha256Hex(Files.readString(output.manifest)),
            toolVersion = tools.toolVersion,
            parameters = output.spec.parameters,
        )
    }

    private fun reject(job: AudioJob, reason: String) {
        log.info("Media asset {} rejected: {}", job.assetId, reason)
        tx.executeWithoutResult {
            media.rejectAsset(job.assetId, reason)
            media.finishJob(job.jobId, succeeded = false, error = reason)
            if (media.latestAssetId(job.recordingId) == job.assetId) catalogue.recordMediaOutcome(job.recordingId, MediaStatus.FAILED, null)
            audit.succeeded(null, "MEDIA_REJECTED", "MEDIA_ASSET", job.assetId.toString(), reason)
        }
        runCatching { storage.delete(buckets.quarantineBucket, job.sourceKey) }
            .onFailure { log.warn("Could not delete rejected upload {}", job.sourceKey, it) }
    }

    /** Infrastructure failures (scanner down, storage errors, timeouts) retry with backoff, then fail closed. */
    private fun retryOrFail(job: AudioJob, ex: Exception): JobOutcome {
        val error = "${ex.javaClass.simpleName}: ${ex.message}"
        if (job.attempts >= job.maxAttempts) {
            log.error("Media job {} failed permanently after {} attempts", job.jobId, job.attempts, ex)
            reject(job, "processing failed after ${job.attempts} attempts")
            return JobOutcome.FAILED
        }
        val delay = JobBackoff.delayAfter(job.attempts)
        log.warn("Media job {} attempt {} failed; retrying in {}", job.jobId, job.attempts, delay, ex)
        tx.executeWithoutResult { media.retryLater(job.jobId, error, delay) }
        return JobOutcome.RETRY_SCHEDULED
    }

}
