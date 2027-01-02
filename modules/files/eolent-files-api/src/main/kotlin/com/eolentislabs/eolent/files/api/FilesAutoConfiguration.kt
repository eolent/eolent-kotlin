package com.eolentislabs.eolent.files.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentSettingsAutoConfiguration
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.files.application.FileRows
import com.eolentislabs.eolent.files.application.FileScanner
import com.eolentislabs.eolent.files.application.FileStore
import com.eolentislabs.eolent.files.application.FilesOptions
import com.eolentislabs.eolent.files.application.PublicImagePublications
import com.eolentislabs.eolent.files.application.RecordFiles
import com.eolentislabs.eolent.files.application.RecordFilesService
import com.eolentislabs.eolent.files.application.RecordLoadFiles
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.files.contracts.RecordFileService
import com.eolentislabs.eolent.files.infrastructure.FileCleanup
import com.eolentislabs.eolent.files.infrastructure.FileCleanupLifecycle
import com.eolentislabs.eolent.files.infrastructure.FilesOfDeletedRecords
import com.eolentislabs.eolent.files.infrastructure.FolderFileStore
import com.eolentislabs.eolent.files.infrastructure.JdbcFileRows
import com.eolentislabs.eolent.files.infrastructure.S3FileStore
import com.eolentislabs.eolent.files.infrastructure.S3Location
import com.eolentislabs.eolent.kernel.audit.AuditEntryFactory
import com.eolentislabs.eolent.kernel.audit.AuditOptions
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.loading.LoadFileAdder
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.web.api.ListCursors
import jakarta.servlet.MultipartConfigElement
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Lazy
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import javax.sql.DataSource

/** `eolent.files.*`: where the content of files is, which no tenant and no setting can change. */
@ConfigurationProperties("eolent.files")
public data class FilesProperties(
    /** The folder of the content, on a volume that is backed up with the database. Required: the application must say where. */
    val folder: String? = null,
    /** How long content stays after its file was removed; at least seven days. */
    val keepRemoved: Duration = FilesOptions.SHORTEST_KEEP_REMOVED,
    /** How often the cleanup of content runs; it also runs at start. */
    val cleanupInterval: Duration = Duration.ofDays(1),
    /**
     * The largest multipart request the servlet container accepts, in bytes. The container spools a part to a temporary
     * file before the module reads it, so this keeps one request from filling the disk. The lower of this
     * and the setting `Files.Upload.MaxBytes` is the real limit of a file: raise both to allow bigger files.
     */
    val maxRequestBytes: Long = DEFAULT_MAX_REQUEST_BYTES,
    /** An S3-compatible bucket instead of the folder (`eolent.files.s3.*`); the bucket's presence selects it. */
    val s3: S3Properties = S3Properties(),
    /** `eolent.files.public.*`: public pictures. */
    val `public`: PublicProperties = PublicProperties(),
) {
    public fun options(): FilesOptions = FilesOptions(folder, keepRemoved, cleanupInterval)

    public companion object {
        /** 256 MiB. */
        public const val DEFAULT_MAX_REQUEST_BYTES: Long = 268_435_456L
    }
}

/** `eolent.files.public.*`: the public address of published pictures. */
public data class PublicProperties(
    /** A host name of its own for pictures (`https`, no path); addresses are then absolute and that host serves nothing else. */
    val baseUrl: String? = null,
    /** How many pictures a client address may ask for in a minute. */
    val requestsPerMinute: Int = 600,
) {
    init {
        require(requestsPerMinute >= 1) { "eolent.files.public.requests-per-minute is at least 1." }
        base()
    }

    public fun base(): URI? =
        baseUrl?.takeIf { it.isNotBlank() }?.let {
            val uri = URI.create(it)
            require(
                uri.scheme == "https" && uri.host != null && (uri.path.isEmpty() || uri.path == "/") &&
                    uri.query == null && uri.fragment == null && uri.userInfo == null,
            ) { "eolent.files.public.base-url is an https address with no path, query or user." }
            uri
        }
}

/** `eolent.files.s3.*`: a bucket for the content. The keys are a secret of the deployment and never come from the database. */
public data class S3Properties(
    val bucket: String? = null,
    val endpoint: String? = null,
    val region: String? = null,
    val prefix: String? = null,
    val pathStyle: Boolean = false,
    val accessKey: String? = null,
    val secretKey: String? = null,
) {
    public fun location(): S3Location? =
        bucket?.takeIf { it.isNotBlank() }?.let { S3Location(it, endpoint, region, prefix, pathStyle, accessKey, secretKey) }

    // A data class prints every field: the keys must never reach a log line or an exception message.
    override fun toString(): String =
        "S3Properties(bucket=$bucket, endpoint=$endpoint, region=$region, prefix=$prefix, pathStyle=$pathStyle, " +
            "accessKey=${if (accessKey.isNullOrBlank()) "none" else "***"}, secretKey=${if (secretKey.isNullOrBlank()) "none" else "***"})"
}

/**
 * The files module (hub `spec/files.md`): its tables, the folder store, the cleanup of content, and the services that the
 * module of a record uses to give its records files. The operations belong to that module's own controller; register
 * every entity that has files as a [RecordWithFiles] bean, so that its files go with the row.
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class, EolentSettingsAutoConfiguration::class])
@EnableConfigurationProperties(FilesProperties::class)
// One function for each bean.
@Suppress("TooManyFunctions")
public class FilesAutoConfiguration {
    @Bean
    public fun eolentFilesSchema(): ModuleSchema = ModuleSchema("files")

    /**
     * The limit of a file is the setting `Files.Upload.MaxBytes`, which the module checks while it reads the file, as long as
     * the setting is not above the cap of the servlet container: the container stores a part in a temporary file first, so
     * it has a cap of its own (`eolent.files.max-request-bytes`, 256 MiB by default), and the lower of the two wins. An
     * operator who raises the setting above the cap raises the cap with it; a request over the cap is answered `400`.
     */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentFilesMultipart(properties: FilesProperties): MultipartConfigElement =
        MultipartConfigElement("", properties.maxRequestBytes, properties.maxRequestBytes, THRESHOLD)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentFileRows(
        dataSource: DataSource,
        schema: EolentSchema,
    ): FileRows = JdbcFileRows(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentFileStore(properties: FilesProperties): FileStore {
        val bucket = properties.s3.location()
        check(bucket == null || properties.folder.isNullOrBlank()) {
            "The files are in a folder (eolent.files.folder) and in a bucket (eolent.files.s3.bucket) at once: name one place only."
        }
        return bucket?.let { S3FileStore(it) }
            ?: FolderFileStore(properties.folder?.takeIf { it.isNotBlank() }?.let { Path.of(it).toAbsolutePath() })
    }

    /** Builds the audit entry of an opening of a file; lazy, like the event factory it needs. */
    @Bean
    @Lazy
    @ConditionalOnMissingBean
    public fun eolentAuditEntryFactory(
        events: EventEnvelopeFactory,
        ids: IdGenerator,
        clock: Clock,
        options: ObjectProvider<AuditOptions>,
    ): AuditEntryFactory = AuditEntryFactory(events, ids, clock, options.getIfAvailable { AuditOptions() })

    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList")
    public fun eolentRecordFiles(
        rows: FileRows,
        store: FileStore,
        scanners: ObjectProvider<FileScanner>,
        settings: Settings,
        audit: ObjectProvider<AuditTrail>,
        entries: ObjectProvider<AuditEntryFactory>,
        writer: ObjectProvider<OutboxWriter>,
        ids: ObjectProvider<IdGenerator>,
        clock: ObjectProvider<Clock>,
        publications: PublicImagePublications,
    ): RecordFiles {
        val time = clock.getIfAvailable { Clock.systemUTC() }
        return RecordFiles(
            rows,
            store,
            scanners.orderedStream().toList(),
            settings,
            audit.ifAvailable,
            entries.ifAvailable,
            writer.ifAvailable,
            ids.getIfAvailable { UuidV7Generator(time) },
            time,
            publications = publications,
        )
    }

    /** What another module injects to attach files to its records: the files contract, not the module's classes. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentRecordFileService(files: RecordFiles): RecordFileService = RecordFilesService(files)

    /** What a load program adds the old files with (hub `spec/load.md` section 11.2). */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentLoadFileAdder(
        files: RecordFileService,
        records: ObjectProvider<RecordWithFiles>,
    ): LoadFileAdder = RecordLoadFiles(files) { records.orderedStream().toList() }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentRecordFilesApi(
        files: RecordFiles,
        unitOfWork: UnitOfWork,
        cursors: ListCursors,
        idempotency: ObjectProvider<IdempotencyStore>,
        json: JsonMapper,
        publications: PublicImagePublications,
    ): RecordFilesApi = RecordFilesApi(files, unitOfWork, cursors, idempotency.ifAvailable, json, publications)

    /** The files of a deleted record go with it, in the same unit of work. */
    @Bean
    public fun eolentFilesOfDeletedRecords(
        records: ObjectProvider<RecordWithFiles>,
        files: ObjectProvider<RecordFiles>,
    ): DeletionHandler = FilesOfDeletedRecords(records.orderedStream().toList()) { files.getObject() }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentFileCleanup(
        rows: FileRows,
        store: FileStore,
        properties: FilesProperties,
        clock: ObjectProvider<Clock>,
    ): FileCleanup = FileCleanup(rows, store, properties.options(), clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    public fun eolentFileCleanupLifecycle(
        cleanup: FileCleanup,
        store: FileStore,
        properties: FilesProperties,
    ): FileCleanupLifecycle = FileCleanupLifecycle(cleanup, store, properties.options())

    private companion object {
        const val THRESHOLD = 1_048_576
    }
}
