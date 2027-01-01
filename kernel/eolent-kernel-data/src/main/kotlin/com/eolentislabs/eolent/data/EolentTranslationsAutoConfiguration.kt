package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler
import com.eolentislabs.eolent.kernel.settings.Settings
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import javax.sql.DataSource

/** [ContentTranslations] of an application with settings, the removal of a deleted record's texts and the startup check. */
@AutoConfiguration(after = [EolentSettingsAutoConfiguration::class])
@ConditionalOnBean(EolentSchema::class, ModuleSet::class)
public class EolentTranslationsAutoConfiguration {
    /** The texts of records in the other content languages (hub spec/content-languages.md). */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentContentTranslations(
        dataSource: DataSource,
        schema: EolentSchema,
        settings: Settings,
        records: ObjectProvider<TranslatedRecords>,
    ): ContentTranslations = ContentTranslations(JdbcClient.create(dataSource), schema.vendor, settings, records)

    @Bean
    internal fun eolentTranslationsOfDeletedRecords(
        translations: ContentTranslations,
        records: ObjectProvider<TranslatedRecords>,
    ): DeletionHandler = TranslationsOfDeletedRecords(translations, records)

    @Bean
    internal fun eolentTranslatedRecordsCheck(
        modules: ModuleSet,
        records: ObjectProvider<TranslatedRecords>,
    ): SmartInitializingSingleton = SmartInitializingSingleton { checkTranslatedRecords(modules, records.orderedStream().toList()) }
}
