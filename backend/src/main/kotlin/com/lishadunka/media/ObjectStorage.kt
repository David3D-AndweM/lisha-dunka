package com.lishadunka.media

import io.minio.DownloadObjectArgs
import io.minio.GetPresignedObjectUrlArgs
import io.minio.MinioClient
import io.minio.RemoveObjectArgs
import io.minio.StatObjectArgs
import io.minio.UploadObjectArgs
import io.minio.errors.ErrorResponseException
import io.minio.http.Method
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration

/**
 * Private object storage port (S3 protocol). Buckets are never public; listeners receive media through the CDN
 * using playback grants, and uploaders receive one short-lived, single-object upload URL.
 */
interface ObjectStorage {
    /** A time-limited URL allowing exactly one PUT to [key] in [bucket]. */
    fun presignedPut(bucket: String, key: String, ttl: Duration): String

    /** Object size in bytes, or null if the object does not exist. */
    fun sizeOf(bucket: String, key: String): Long?

    fun download(bucket: String, key: String, target: Path)

    fun upload(bucket: String, key: String, source: Path, contentType: String)

    fun delete(bucket: String, key: String)
}

class S3ObjectStorage(private val client: MinioClient) : ObjectStorage {

    override fun presignedPut(bucket: String, key: String, ttl: Duration): String =
        client.getPresignedObjectUrl(
            GetPresignedObjectUrlArgs.builder().method(Method.PUT).bucket(bucket).`object`(key).expiry(ttl.seconds.toInt()).build(),
        )

    override fun sizeOf(bucket: String, key: String): Long? = try {
        client.statObject(StatObjectArgs.builder().bucket(bucket).`object`(key).build()).size()
    } catch (ex: ErrorResponseException) {
        if (ex.errorResponse().code() == "NoSuchKey") null else throw ex
    }

    override fun download(bucket: String, key: String, target: Path) {
        client.downloadObject(DownloadObjectArgs.builder().bucket(bucket).`object`(key).filename(target.toString()).overwrite(true).build())
    }

    override fun upload(bucket: String, key: String, source: Path, contentType: String) {
        client.uploadObject(UploadObjectArgs.builder().bucket(bucket).`object`(key).filename(source.toString()).contentType(contentType).build())
    }

    override fun delete(bucket: String, key: String) {
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket).`object`(key).build())
    }
}

/** Filesystem stand-in for tests and offline development. Never use where real users upload. */
class FilesystemObjectStorage(private val root: Path) : ObjectStorage {

    override fun presignedPut(bucket: String, key: String, ttl: Duration): String = resolve(bucket, key).toUri().toString()

    override fun sizeOf(bucket: String, key: String): Long? = resolve(bucket, key).takeIf(Files::exists)?.let(Files::size)

    override fun download(bucket: String, key: String, target: Path) {
        Files.copy(resolve(bucket, key), target, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun upload(bucket: String, key: String, source: Path, contentType: String) {
        val target = resolve(bucket, key)
        Files.createDirectories(target.parent)
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun delete(bucket: String, key: String) {
        Files.deleteIfExists(resolve(bucket, key))
    }

    /** Resolves inside the root only; keys are server-generated but traversal is still refused. */
    fun resolve(bucket: String, key: String): Path {
        val path = root.resolve(bucket).resolve(key).normalize()
        require(path.startsWith(root.resolve(bucket).normalize())) { "object key escapes its bucket" }
        return path
    }
}

@Configuration
class ObjectStorageConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun objectStorage(properties: MediaProperties): ObjectStorage {
        val storage = properties.storage
        return when (storage.kind) {
            MediaProperties.StorageKind.S3 -> {
                require(storage.endpoint.isNotBlank()) { "lisha.media.storage.endpoint is required for S3 storage" }
                require(storage.accessKey.isNotBlank() && storage.secretKey.isNotBlank()) { "S3 credentials are required" }
                S3ObjectStorage(
                    MinioClient.builder().endpoint(storage.endpoint).region(storage.region).credentials(storage.accessKey, storage.secretKey).build(),
                )
            }
            MediaProperties.StorageKind.FILESYSTEM -> {
                val root = requireNotNull(storage.filesystemRoot) { "lisha.media.storage.filesystem-root is required for FILESYSTEM storage" }
                log.warn("Using FILESYSTEM object storage at {}. This is for tests and offline development only.", root)
                FilesystemObjectStorage(root.toAbsolutePath().normalize())
            }
        }
    }
}
