package com.eolentislabs.eolent.files.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.files.application.FileRows
import com.eolentislabs.eolent.files.application.FileStore
import com.eolentislabs.eolent.files.application.PublicImageEncoder
import com.eolentislabs.eolent.files.application.PublicImagePublications
import com.eolentislabs.eolent.files.application.PublicImageRows
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.files.infrastructure.ImageIoPublicImageEncoder
import com.eolentislabs.eolent.files.infrastructure.JdbcPublicImageRows
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.jdbc.core.simple.JdbcClient
import java.net.URI
import java.time.Clock
import javax.sql.DataSource

/** The public pictures of the files module (hub `spec/files.md` section 8): their rows, their encoder and their address. */
@AutoConfiguration(after = [FilesAutoConfiguration::class])
public class FilesPublicImagesAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentPublicImageRows(
        dataSource: DataSource,
        schema: EolentSchema,
    ): PublicImageRows = JdbcPublicImageRows(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentPublicImageEncoder(): PublicImageEncoder = ImageIoPublicImageEncoder()

    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList")
    public fun eolentPublicImagePublications(
        rows: PublicImageRows,
        store: FileStore,
        encoder: PublicImageEncoder,
        settings: Settings,
        audit: ObjectProvider<AuditTrail>,
        clock: ObjectProvider<Clock>,
        properties: FilesProperties,
    ): PublicImagePublications =
        PublicImagePublications(
            rows,
            store,
            encoder,
            settings,
            audit.ifAvailable,
            clock.getIfAvailable { Clock.systemUTC() },
            properties.`public`.base(),
        )

    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList")
    public fun eolentPublishedRecords(
        modules: ModuleSet,
        records: ObjectProvider<RecordWithFiles>,
        tenants: ObjectProvider<TenantDirectory>,
        tenancy: ObjectProvider<TenancyOptions>,
        entities: ObjectProvider<EntityManager>,
        unitOfWork: UnitOfWork,
        files: FileRows,
    ): PublishedRecords =
        RecordsOfPublishedImages(
            modules,
            records.orderedStream().toList(),
            { tenants.ifAvailable },
            { tenancy.ifAvailable },
            { entities.getObject() },
            unitOfWork,
            files,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentPublicImagesController(
        publications: PublicImagePublications,
        records: PublishedRecords,
        store: FileStore,
        settings: Settings,
        properties: FilesProperties,
        clock: ObjectProvider<Clock>,
    ): PublicImagesController =
        PublicImagesController(
            publications,
            records,
            store,
            settings,
            PublicImageRate(properties.`public`.requestsPerMinute, clock.getIfAvailable { Clock.systemUTC() }),
        )

    /** Only with a host name of its own for pictures: that host answers the pictures and nothing else. */
    @Bean
    public fun eolentPublicImageHostFilter(properties: FilesProperties): FilterRegistrationBean<PublicImageHostFilter> {
        val base = properties.`public`.base()
        val registration = FilterRegistrationBean(PublicImageHostFilter(base ?: URI.create("https://none.invalid")))
        registration.order = Ordered.HIGHEST_PRECEDENCE
        registration.isEnabled = base != null
        return registration
    }
}
