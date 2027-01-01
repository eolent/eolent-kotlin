package com.eolentislabs.eolent.localization.api

import com.eolentislabs.eolent.kernel.localization.ContentLanguages
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.localization.contracts.ContentLanguagesResponse
import com.eolentislabs.eolent.web.security.EolentOperation
import org.springframework.beans.factory.ObjectProvider
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/**
 * `GET /api/v1/localization/content-languages` (`localizationContentLanguagesGet`, hub `spec/content-languages.md`): any
 * signed-in user of the tenant. An application that stores no settings keeps one language, so it answers an empty list.
 */
@RestController
public class ContentLanguagesController(
    private val settings: ObjectProvider<Settings>,
) {
    @GetMapping("/api/v1/localization/content-languages")
    @EolentOperation("localizationContentLanguagesGet", authenticated = true)
    public fun languages(): ContentLanguagesResponse {
        val value = settings.ifAvailable?.string(ContentLanguages.SETTING).orEmpty()
        return ContentLanguagesResponse(ContentLanguages.parse(value).orEmpty())
    }
}
