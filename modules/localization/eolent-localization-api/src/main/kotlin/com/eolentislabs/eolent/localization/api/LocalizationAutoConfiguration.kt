package com.eolentislabs.eolent.localization.api

import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.localization.application.LocalizationResourcesService
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import

/**
 * The platform module `localization` (hub `spec/localization.md`): `localizationResourcesGet`, `localizationContentLanguagesGet` and
 * the setting `Localization.DefaultCulture`, which its manifest declares. Where the setting's values are stored is up to
 * the application: the data layer's settings store when it has a database. Without this module the default culture is
 * `en` (section 5).
 */
@AutoConfiguration
@Import(LocalizationResourcesController::class, ContentLanguagesController::class)
public class LocalizationAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentLocalizationResourcesService(
        localizer: MessageLocalizer,
        defaults: DefaultCultures,
    ): LocalizationResourcesService = LocalizationResourcesService(localizer, defaults)
}
