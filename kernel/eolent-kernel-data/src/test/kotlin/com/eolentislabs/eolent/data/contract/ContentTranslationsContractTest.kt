package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.ContentTranslations
import com.eolentislabs.eolent.data.TranslatedRecords
import com.eolentislabs.eolent.data.TranslationWrite
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.localization.ContentLanguages
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The modules of the translation contract: the setting of the languages and one entity with a translated title. */
@TestConfiguration(proxyBeanMethods = false)
open class TranslationModules {
    @Bean
    open fun translationModuleSet(): ModuleSet =
        ModuleSet.of(
            ContractApp.CONTRACT_MODULES.manifests +
                listOf(
                    ManifestReader.read(
                        """
                    { "manifestVersion": "0.2", "name": "localization", "version": "1.0.0",
                      "settings": [{ "name": "Localization.ContentLanguages", "valueType": "string", "default": "", "scope": "tenant" }] }
                    """,
                        "localization",
                    ),
                    ManifestReader.read(
                        """
                    { "manifestVersion": "0.2", "name": "words", "version": "1.0.0",
                      "dependencies": [{ "name": "localization", "versionRange": ">=1.0.0" }],
                      "entities": [{ "name": "Note", "translatedProperties": ["title"] }] }
                    """,
                        "words",
                    ),
                ),
        )

    @Bean
    open fun translatedNotes(): TranslatedRecords =
        TranslatedRecords("Words.Note", ContractNote::class.java, mapOf("title" to 200)) { (it as ContractNote).id }
}

/** The shared data contract of translated texts (hub spec/content-languages.md): every database of the CI matrix runs it. */
@SpringBootTest(classes = [ContractApp::class, TranslationModules::class])
class ContentTranslationsContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
        private val settings: Settings,
        private val translations: ContentTranslations,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())

        private fun <T> inTenant(
            tenant: UUID,
            block: () -> T,
        ): T = TenantContext.inTenant(tenant, block)

        private fun languages(value: String) = settings.set(ContentLanguages.SETTING, SettingLevel.TENANT, ManifestValue.Text(value))

        private fun note(body: Map<String, Any?>): UUID =
            unitOfWork.run {
                val id = ids.next()
                em.persist(ContractNote(id, "Zidle", "c$id", Clock.systemUTC().instant()))
                translations.apply(NOTES, id, body)
                id
            }

        private fun rows(id: UUID): Long =
            checkNotNull(
                jdbc.queryForObject(
                    "select count(*) from eolent_translation where record_id = ?",
                    Long::class.javaObjectType,
                    ContractDatabase.bind(id),
                ),
            )

        @Test
        fun `texts are written for offered languages, found, localized and kept when a language is taken away`() =
            inTenant(ids.next()) {
                languages("cs,en,de")
                val id = note(mapOf("translations" to mapOf("en" to mapOf("title" to "Chair"), "de" to mapOf("title" to "Stuhl"))))
                assertEquals(mapOf("en" to mapOf("title" to "Chair"), "de" to mapOf("title" to "Stuhl")), translations.read(NOTES, id))
                assertEquals(setOf(id), translations.matching(NOTES, "stu"))
                assertEquals(emptySet(), translations.matching(NOTES, "st%l"))
                val localized = translations.localize(NOTES, listOf(id), "en-GB") { mapOf("title" to "Zidle") }
                assertEquals(mapOf("language" to "en-GB", "title" to "Chair"), localized[id])
                assertFailsWith<ValidationException> {
                    unitOfWork.run { translations.apply(NOTES, id, mapOf("translations" to mapOf("cs" to mapOf("title" to "x")))) }
                }
                languages("cs,en")
                assertEquals(emptySet(), translations.matching(NOTES, "stu"))
                unitOfWork.run {
                    translations.apply(
                        NOTES,
                        id,
                        mapOf("translations" to emptyMap<String, Any?>()),
                        TranslationWrite.REPLACE,
                    )
                }
                assertEquals(emptyMap(), translations.read(NOTES, id))
                languages("cs,en,de")
                assertEquals(mapOf("de" to mapOf("title" to "Stuhl")), translations.read(NOTES, id))
            }

        @Test
        fun `a setting read by another request before the commit is not served stale after it`() =
            inTenant(ids.next()) {
                languages("cs")
                unitOfWork.run {
                    languages("cs,en")
                    // Another thread reads meanwhile: it sees the old value, and may cache it.
                    val tenant = TenantContext.requireTenantId()
                    val reader = Thread { TenantContext.inTenant(tenant) { translations.languages() } }
                    reader.start()
                    reader.join()
                }
                assertEquals(listOf("en"), translations.languages())
            }

        @Test
        fun `another tenant sees nothing and a deleted record takes its texts with it`() {
            val tenant = ids.next()
            val id =
                inTenant(tenant) {
                    languages("cs,en")
                    note(mapOf("translations" to mapOf("en" to mapOf("title" to "Chair"))))
                }
            inTenant(ids.next()) {
                languages("cs,en")
                assertEquals(emptyMap(), translations.read(NOTES, id))
                assertEquals(emptySet(), translations.matching(NOTES, "Chair"))
                unitOfWork.run { translations.remove(NOTES, listOf(id)) }
            }
            assertEquals(1L, rows(id))
            inTenant(tenant) { unitOfWork.run { em.remove(checkNotNull(em.find(ContractNote::class.java, id))) } }
            assertEquals(0L, rows(id))
        }

        companion object {
            private const val NOTES = "Words.Note"

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
