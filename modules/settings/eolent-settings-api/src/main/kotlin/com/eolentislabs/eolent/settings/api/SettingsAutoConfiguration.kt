package com.eolentislabs.eolent.settings.api

import com.eolentislabs.eolent.data.EolentSettingsAutoConfiguration
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.SecretColumnRows
import com.eolentislabs.eolent.data.SecretProtectorHolder
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobContext
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.secrets.SecretColumn
import com.eolentislabs.eolent.kernel.settings.SettingKey
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.SettingStore
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.settings.application.SettingsService
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * The settings module (hub `spec/settings.md` section 3): the operations on the values of the tenant and of the
 * deployment over the kernel's setting store, and the jobs `Settings.Secrets.Reencrypt` (per tenant) and
 * `Settings.HostSecrets.Reencrypt` (host), which write secret values protected with an older key of the ring again with
 * the current one, so the older key can be removed once a run leaves none (they run where the jobs module runs). After
 * the settings they do the same for the secret columns that modules declare ([SecretColumn], hub ADR 0026).
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class, EolentSettingsAutoConfiguration::class])
@Import(SettingsController::class)
public class SettingsAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSettingsService(
        modules: ModuleSet,
        settings: Settings,
        unitOfWork: UnitOfWork,
        audit: ObjectProvider<AuditTrail>,
    ): SettingsService = SettingsService(modules, settings, unitOfWork, audit.ifAvailable)

    @Bean
    public fun eolentSettingsReencrypt(
        settings: Settings,
        store: SettingStore,
        columns: ObjectProvider<SecretColumn>,
        rows: SecretColumnRows,
        secrets: SecretProtectorHolder,
    ): JobRegistration =
        JobRegistration(
            "Settings.Secrets.Reencrypt",
            EolentJob { context ->
                val tenant = TenantContext.requireTenantId()
                reencrypt(settings, store, context) { it.level != SettingLevel.GLOBAL && it.tenantId == tenant }
                if (secrets.protector != null) {
                    reencryptColumns(columns.orderedStream().toList().filter { it.tenantScoped }, tenant, rows, context)
                }
            },
        )

    @Bean
    public fun eolentSettingsHostReencrypt(
        settings: Settings,
        store: SettingStore,
        columns: ObjectProvider<SecretColumn>,
        rows: SecretColumnRows,
        secrets: SecretProtectorHolder,
    ): JobRegistration =
        JobRegistration(
            "Settings.HostSecrets.Reencrypt",
            EolentJob { context ->
                reencrypt(settings, store, context) { it.level == SettingLevel.GLOBAL }
                if (secrets.protector != null) {
                    reencryptColumns(columns.orderedStream().toList().filterNot { it.tenantScoped }, null, rows, context)
                }
            },
        )

    private fun reencrypt(
        settings: Settings,
        store: SettingStore,
        context: JobContext,
        mine: (SettingKey) -> Boolean,
    ) {
        var written = 0
        val values = store.all(settings.secretNames).filter { mine(it.first) }
        for ((key, value) in values) {
            context.checkNotCancelled()
            if (settings.reencrypt(key.name, key, value)) written++
        }
        logger.log(System.Logger.Level.INFO, "Re-encrypted $written of ${values.size} secret values with the current key")
    }

    // A column that cannot be walked (a table or column that is not there) does not keep the others on their old key;
    // the run still fails and names it.
    private fun reencryptColumns(
        columns: List<SecretColumn>,
        tenant: UUID?,
        rows: SecretColumnRows,
        context: JobContext,
    ) {
        val failed = mutableListOf<Pair<SecretColumn, RuntimeException>>()
        for (column in columns) {
            context.checkNotCancelled()
            try {
                val result = rows.reencrypt(column, tenant) { context.checkNotCancelled() }
                logger.log(
                    System.Logger.Level.INFO,
                    "Re-encrypted ${result.rewritten} values of ${column.module}.${column.entity}.${column.property}, " +
                        "${result.unreadable} cannot be read",
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (
                @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
            ) {
                failed += column to exception
            }
        }
        if (failed.isNotEmpty()) {
            val names = failed.joinToString { "${it.first.module}.${it.first.entity}.${it.first.property}" }
            val failure = IllegalStateException("Secret columns could not be re-encrypted: $names.", failed.first().second)
            failed.drop(1).forEach { failure.addSuppressed(it.second) }
            throw failure
        }
    }

    private companion object {
        val logger: System.Logger = System.getLogger(SettingsAutoConfiguration::class.java.name)
    }
}
