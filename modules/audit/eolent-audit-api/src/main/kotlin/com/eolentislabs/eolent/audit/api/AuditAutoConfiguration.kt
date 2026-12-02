package com.eolentislabs.eolent.audit.api

import com.eolentislabs.eolent.audit.application.AuditConsumer
import com.eolentislabs.eolent.audit.infrastructure.JdbcAuditLog
import com.eolentislabs.eolent.audit.infrastructure.SchemaAuditEntryCheck
import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import javax.sql.DataSource

/**
 * The audit module (hub `spec/audit.md`): its tables, the consumer that writes the entries of the audit events (an
 * [com.eolentislabs.eolent.kernel.outbox.EventSubscriber] the outbox dispatcher delivers to), and the read operations.
 * With the module installed, the platform records the entries of changes, denied attempts and tenant switches.
 */
@AutoConfiguration(before = [EolentUnitOfWorkAutoConfiguration::class])
@Import(AuditLogController::class)
public class AuditAutoConfiguration {
    @Bean
    public fun eolentAuditSchema(): ModuleSchema = ModuleSchema("audit")

    @Bean
    @ConditionalOnMissingBean
    public fun eolentAuditLog(
        dataSource: DataSource,
        schema: EolentSchema,
    ): JdbcAuditLog = JdbcAuditLog(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentAuditConsumer(log: JdbcAuditLog): AuditConsumer = AuditConsumer(log, SchemaAuditEntryCheck())
}
