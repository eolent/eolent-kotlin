package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.settings.SettingStore
import com.eolentislabs.eolent.kernel.settings.Settings
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import javax.sql.DataSource

/**
 * The settings of the modules (hub module schema `settings`) stored in the application's database ([JdbcSettingStore]),
 * unless the application declares its own [SettingStore], and the [Settings] that read and write them. With them, the
 * setting `Localization.DefaultCulture` of the localization module decides the default cultures. It runs after the web
 * kernel, which reads the installed modules: an application without them has no settings to read.
 */
@AutoConfiguration(
    after = [EolentUnitOfWorkAutoConfiguration::class],
    afterName = ["com.eolentislabs.eolent.web.EolentKernelAutoConfiguration"],
)
@ConditionalOnBean(EolentSchema::class)
public class EolentSettingsAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSettingStore(
        dataSource: DataSource,
        schema: EolentSchema,
        clock: ObjectProvider<Clock>,
    ): SettingStore = JdbcSettingStore(JdbcClient.create(dataSource), schema.vendor, clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(ModuleSet::class)
    public fun eolentSettings(
        modules: ModuleSet,
        store: SettingStore,
        clock: ObjectProvider<Clock>,
    ): Settings = Settings(modules, store, clock.getIfAvailable { Clock.systemUTC() })
}
