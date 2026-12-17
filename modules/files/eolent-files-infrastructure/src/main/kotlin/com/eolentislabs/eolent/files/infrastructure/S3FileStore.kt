package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.FileStore
import com.eolentislabs.eolent.files.application.FileStoreException
import com.eolentislabs.eolent.files.application.StorageKeys
import com.eolentislabs.eolent.files.application.StoredContent
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload
import software.amazon.awssdk.services.s3.model.CompletedPart
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import java.io.InputStream
import java.net.URI
import java.util.UUID

/** Where an S3-compatible bucket is and how to reach it (`eolent.files.s3.*`). Keys come from configuration, never from the database. */
public data class S3Location(
    val bucket: String,
    /** The address of a store that is not AWS; null for AWS. */
    val endpoint: String? = null,
    val region: String? = null,
    /** A prefix in front of every key, for a bucket that is shared. */
    val prefix: String? = null,
    /** Address the bucket in the path, which many stores need. */
    val pathStyle: Boolean = false,
    /** With [secretKey]; both null: the credentials of the machine. */
    val accessKey: String? = null,
    val secretKey: String? = null,
) {
    init {
        require(bucket.isNotBlank()) { "eolent.files.s3.bucket must not be blank." }
        require(accessKey.isNullOrBlank() == secretKey.isNullOrBlank()) {
            "eolent.files.s3 needs access-key and secret-key together (or neither, to use the credentials of the machine)."
        }
    }

    // A data class prints every field: the keys must never reach a log line or an exception message.
    override fun toString(): String =
        "S3Location(bucket=$bucket, endpoint=$endpoint, region=$region, prefix=$prefix, pathStyle=$pathStyle, " +
            "accessKey=${if (accessKey.isNullOrBlank()) "none" else "***"}, secretKey=${if (secretKey.isNullOrBlank()) "none" else "***"})"
}

/**
 * Content in an S3-compatible bucket: the key is the tenant id and the random id, under an optional prefix (spec/files.md
 * section 4). Nothing from a person's file name is ever part of a key, and no link with a token is handed out: content
 * passes through the application. The bucket is not part of the database backup, so it needs its own versioning.
 */
public class S3FileStore internal constructor(
    private val client: S3Client,
    private val bucket: String,
    prefix: String?,
) : FileStore,
    AutoCloseable {
    private val prefix: String = prefix?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "$it/" } ?: ""

    public constructor(location: S3Location) : this(client(location), location.bucket, location.prefix)

    override fun close(): Unit = client.close()

    override fun check() {
        val key = prefix + ".probe-" + UUID.randomUUID().toString().replace("-", "")
        try {
            try {
                client.putObject({ it.bucket(bucket).key(key) }, RequestBody.fromBytes(byteArrayOf(1)))
                client.getObjectAsBytes { it.bucket(bucket).key(key) }
            } finally {
                // Whatever failed above, the probe object does not stay in the bucket (this removes nothing when it was never written).
                client.deleteObject { it.bucket(bucket).key(key) }
            }
        } catch (exception: SdkException) {
            throw IllegalStateException(
                "The bucket of the files \"$bucket\" (eolent.files.s3) cannot be written, read and cleaned: ${exception.message}",
                exception,
            )
        }
    }

    override fun write(
        key: String,
        content: InputStream,
    ) {
        val objectKey = keyOf(key)
        // A part is read outside the guard: a client that goes away is not a failure of the store.
        val first = content.readNBytes(PART)
        try {
            if (first.size < PART) {
                client.putObject({ it.bucket(bucket).key(objectKey) }, RequestBody.fromBytes(first))
            } else {
                multipart(objectKey, first, content)
            }
        } catch (exception: SdkException) {
            throw failed("stored", exception)
        }
    }

    // The exception is rethrown unchanged: a half-finished upload is aborted whatever went wrong, including a client that went away.
    @Suppress("TooGenericExceptionCaught")
    private fun multipart(
        objectKey: String,
        first: ByteArray,
        content: InputStream,
    ) {
        val upload = client.createMultipartUpload { it.bucket(bucket).key(objectKey) }.uploadId()
        try {
            val parts = ArrayList<CompletedPart>()
            var bytes = first
            var number = 1
            while (bytes.isNotEmpty()) {
                val n = number
                val tag =
                    client
                        .uploadPart(
                            {
                                it
                                    .bucket(bucket)
                                    .key(objectKey)
                                    .uploadId(upload)
                                    .partNumber(n)
                            },
                            RequestBody.fromBytes(bytes),
                        ).eTag()
                parts +=
                    CompletedPart
                        .builder()
                        .partNumber(n)
                        .eTag(tag)
                        .build()
                number++
                bytes = content.readNBytes(PART)
            }
            client.completeMultipartUpload {
                it
                    .bucket(bucket)
                    .key(objectKey)
                    .uploadId(upload)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
            }
        } catch (exception: Exception) {
            // Whatever went wrong, including a client that went away, leaves no half-finished upload behind.
            try {
                client.abortMultipartUpload { it.bucket(bucket).key(objectKey).uploadId(upload) }
            } catch (abort: SdkException) {
                exception.addSuppressed(abort)
            }
            throw exception
        }
    }

    override fun openRead(key: String): InputStream? {
        val objectKey = keyOf(key)
        return try {
            client.getObject { it.bucket(bucket).key(objectKey) }
        } catch (_: NoSuchKeyException) {
            // Only a missing object is a missing file: a missing bucket (NoSuchBucket) is a failure of the store,
            // which the operator must hear about.
            null
        } catch (exception: SdkException) {
            throw failed("opened", exception)
        }
    }

    override fun delete(key: String) {
        val objectKey = keyOf(key)
        try {
            client.deleteObject { it.bucket(bucket).key(objectKey) }
        } catch (exception: SdkException) {
            throw failed("removed", exception)
        }
    }

    override fun list(): Sequence<StoredContent> =
        sequence {
            var token: String? = null
            do {
                val page =
                    try {
                        client.listObjectsV2 { it.bucket(bucket).prefix(prefix).continuationToken(token) }
                    } catch (exception: SdkException) {
                        throw failed("listed", exception)
                    }
                for (item in page.contents()) {
                    // Only what this class wrote: anything else in the bucket is somebody else's and is never listed, so never cleaned up.
                    val rest = item.key().removePrefix(prefix)
                    val slash = rest.indexOf('/')
                    val key = if (slash > 0) StorageKeys.of(rest.substring(0, slash), rest.substring(slash + 1)) else null
                    if (key != null) yield(StoredContent(key, item.lastModified()))
                }
                token = if (page.isTruncated == true) page.nextContinuationToken() else null
            } while (token != null)
        }

    private fun keyOf(key: String): String {
        val (tenant, name) = StorageKeys.split(key)
        return "$prefix$tenant/$name"
    }

    private fun failed(
        what: String,
        exception: Exception,
    ): FileStoreException = FileStoreException("Content could not be $what in the S3 bucket of the files.", exception)

    private companion object {
        /** The size of a part: more than the 5 MiB that S3 asks for, so content below it is one request. */
        const val PART = 8 * 1024 * 1024

        fun client(location: S3Location): S3Client {
            val builder =
                S3Client
                    .builder()
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(location.pathStyle).build())
                    // Stores that speak S3 but are not AWS often refuse the checksums that the newer SDK adds by default.
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            if (!location.endpoint.isNullOrBlank()) {
                builder.endpointOverride(URI.create(location.endpoint)).region(
                    Region.of(location.region?.takeIf { it.isNotBlank() } ?: "us-east-1"),
                )
            } else if (!location.region.isNullOrBlank()) {
                builder.region(Region.of(location.region))
            }
            builder.credentialsProvider(
                if (location.accessKey.isNullOrBlank()) {
                    DefaultCredentialsProvider.builder().build()
                } else {
                    StaticCredentialsProvider.create(AwsBasicCredentials.create(location.accessKey, location.secretKey))
                },
            )
            return builder.build()
        }
    }
}
