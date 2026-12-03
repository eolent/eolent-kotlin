package com.eolentislabs.eolent.localization.api

import com.eolentislabs.eolent.kernel.localization.SettingsDefaultCultures
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import kotlin.test.assertEquals

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class LocalizationTestApplication {
    /** The settings in memory: the data layer keeps them in the application's database. */
    @Bean
    open fun settings(modules: ModuleSet): Settings = Settings(modules, InMemorySettingStore(), Clock.systemUTC())
}

/** The public resources operation of the localization module (hub spec/localization.md sections 5 and 6). */
@SpringBootTest(classes = [LocalizationTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class LocalizationResourcesTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val settings: Settings,
    ) {
        private val mapper = JsonMapper.builder().build()

        private fun get(
            path: String,
            vararg headers: Pair<String, String>,
        ) = client
            .get()
            .uri(path)
            .headers { h -> headers.forEach { (n, v) -> h.add(n, v) } }
            .exchange()
            .returnResult(String::class.java)

        private fun culture(requested: String): String =
            mapper.readTree(get("/api/v1/localization/resources/$requested").responseBody).get("culture").stringValue()

        @AfterEach
        fun reset() {
            settings.remove(SettingsDefaultCultures.SETTING, SettingLevel.GLOBAL, SettingContext.GLOBAL)
        }

        @Test
        fun `a culture is served with its fallback, publicly, and cached by entity tag`() {
            val czech = get("/api/v1/localization/resources/cs-CZ")
            assertEquals(200, czech.status.value(), czech.responseBody)
            val body = mapper.readTree(czech.responseBody)
            assertEquals("cs", body.get("culture").stringValue())
            assertEquals("cs", czech.responseHeaders.getFirst("Content-Language"))
            assertEquals("public, max-age=300", czech.responseHeaders.cacheControl)
            assertEquals("Nenalezeno", body.at("/messages/Eolent.NotFound.Title").stringValue())
            val etag = czech.responseHeaders.eTag!!
            assertEquals(304, get("/api/v1/localization/resources/cs-CZ", "If-None-Match" to etag).status.value())
            assertEquals(304, get("/api/v1/localization/resources/cs-CZ", "If-None-Match" to "W/$etag").status.value(), "weak")
            assertEquals(304, get("/api/v1/localization/resources/cs-CZ", "If-None-Match" to "\"other\", $etag").status.value())
            assertEquals("en", culture("de"))
            val invalid = get("/api/v1/localization/resources/not_a_culture")
            assertEquals(400, invalid.status.value())
            assertEquals("culture", mapper.readTree(invalid.responseBody).at("/errors/0/parameter").stringValue())
        }

        @Test
        fun `a culture with no messages is served in the deployment's default culture, or in English when it has none`() {
            settings.set(SettingsDefaultCultures.SETTING, SettingLevel.GLOBAL, ManifestValue.Text("cs"), SettingContext.GLOBAL)
            assertEquals("cs", culture("de"))
            assertEquals("en", culture("en-GB"), "a culture that has messages is its own")
            settings.set(SettingsDefaultCultures.SETTING, SettingLevel.GLOBAL, ManifestValue.Text("fr"), SettingContext.GLOBAL)
            assertEquals("en", culture("de"), "a default with no messages is not claimed")
        }
    }
