package com.eolentislabs.eolent.kernel.localization

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import java.time.Clock
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalizationTest {
    private fun manifest(name: String): ModuleManifest =
        assertNotNull(javaClass.getResourceAsStream("/hub-examples/$name")).let { ManifestReader.read(it, name) }

    private fun file(path: String): ResourceFile =
        assertNotNull(
            javaClass.getResourceAsStream("/hub-examples/$path"),
        ).let { ResourceFile.read(it, ResourceFile.cultureOf(path), path) }

    private val identity = manifest("identity.module.json")
    private val tenants = manifest("tenants.module.json")
    private val localizer =
        MessageLocalizer(
            listOf(
                MessageLocalizer.platform(),
                ModuleMessages.of(identity, listOf(file("i18n/en.json"), file("i18n/cs.json"))),
                ModuleMessages.of(tenants, listOf(file("i18n/tenants/en.json"))),
            ),
        )

    @Test
    fun `Accept-Language is read by quality, and a region falls back to its language`() {
        assertEquals("cs", localizer.chooseCulture("sv;q=0.9, cs-CZ;q=0.8, en;q=0.5"))
        assertEquals("en", localizer.chooseCulture("sv, en-GB;q=0.2, cs;q=0"))
        assertEquals("cs", localizer.chooseCulture("CS"))
        assertNull(localizer.chooseCulture("sv, *"))
        assertNull(localizer.chooseCulture(null))
        // A malformed quality leaves the entry out instead of ranking it first.
        assertEquals("en", localizer.chooseCulture("cs;q=high, en;q=0.5"))
        assertEquals("en", localizer.chooseCulture("cs;q=1.5, en;q=0.5"))
        assertEquals("cs", localizer.chooseCulture("en;q=0.100, cs;q=1.000"))
        assertEquals(listOf("zh-Hant-TW", "zh-Hant", "zh"), Cultures.withParents("zh-Hant-TW"))
        assertTrue(Cultures.isValidTag("pt-BR"))
        assertTrue(!Cultures.isValidTag("e") && !Cultures.isValidTag("en_US") && !Cultures.isValidTag("en--x"))
    }

    @Test
    fun `a message comes from the chosen culture and falls back key by key`() {
        val czech = LocalizationContext("cs")
        assertEquals(LocalizedText("Uživatelé", "cs"), localizer.localize("Identity.Users", czech))
        // tenants has no Czech file: its message falls back to English.
        assertEquals(
            LocalizedText("Tenant slug already in use", "en"),
            localizer.localize("Tenants.Tenants.SlugTaken.Title", czech),
        )
        assertEquals("Nenalezeno", localizer.localize("Eolent.NotFound.Title", LocalizationContext("cs-CZ"))?.text)
        assertEquals(LocalizedText("Uživatelé", "cs"), localizer.localize("Identity.Users", LocalizationContext("CS-cz")))
        // The tenant default comes before the deployment default.
        assertEquals("cs", localizer.localize("Identity.Users", LocalizationContext(null, "cs", "en"))?.culture)
        assertEquals("cs", localizer.localize("Identity.Users", LocalizationContext(null, null, "cs"))?.culture)
        // A culture named by two steps keeps the place of the first: the tenant's en comes before the deployment's cs.
        assertEquals("en", localizer.localize("Identity.Users", LocalizationContext(null, "EN", "cs"))?.culture)
        assertEquals("cs", localizer.localize("Identity.Users", LocalizationContext("cs", "en", "cs"))?.culture)
    }

    @Test
    fun `arguments are formatted with ICU, and a missing one falls back instead of showing a placeholder`() {
        assertEquals(
            "A user with the email jana@example.com already exists in this tenant.",
            localizer.localize("Identity.Users.EmailTaken.Detail", arguments = mapOf("email" to "jana@example.com"))?.text,
        )
        assertNull(localizer.localize("Identity.Users.EmailTaken.Detail"))
        assertNull(localizer.localize("Identity.Users.EmailTaken.Detail", arguments = mapOf("email" to null)), "null counts as missing")
        assertEquals(LocalizedText("Identity.Unknown", MessageLocalizer.UNTRANSLATED), localizer.localizeOrKey("Identity.Unknown"))
    }

    @Test
    fun `a message that cannot be formatted is logged without the value of the argument`() {
        val source = """{ "Shop.Orders.Count.Detail": "{count, number} orders" }"""
        val broken = MessageLocalizer(listOf(ModuleMessages("Shop", "en", listOf(ResourceFile.read(source, "en", "en.json")))))
        val records = mutableListOf<LogRecord>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    records += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        val logger = Logger.getLogger(MessageLocalizer::class.java.name)
        logger.addHandler(handler)
        try {
            assertNull(broken.localize("Shop.Orders.Count.Detail", arguments = mapOf("count" to "jana@example.com")))
        } finally {
            logger.removeHandler(handler)
        }
        val logged = records.single()
        assertNull(logged.thrown)
        assertTrue("jana" !in logged.message, logged.message)
    }

    @Test
    fun `plural forms follow the culture's CLDR rules`() {
        val shop =
            ManifestReader.read(
                """
                { "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
                  "localization": { "defaultCulture": "en", "resources": ["en.json", "cs.json"] } }
                """,
                "shop",
            )
        val plural = "Shop.Items"
        val messages =
            MessageLocalizer(
                listOf(
                    ModuleMessages.of(
                        shop,
                        listOf(
                            ResourceFile.read("""{ "$plural": "{count, plural, one {# item} other {# items}}" }""", "en", "en.json"),
                            ResourceFile.read(
                                """{ "$plural": "{count, plural, one {# položka} few {# položky} other {# položek}}" }""",
                                "cs",
                                "cs.json",
                            ),
                        ),
                    ),
                ),
            )

        fun czech(count: Int) = messages.localize(plural, LocalizationContext("cs"), mapOf("count" to count))?.text
        assertEquals(listOf("1 položka", "3 položky", "5 položek"), listOf(czech(1), czech(3), czech(5)))
        assertEquals("1 item", messages.localize(plural, arguments = mapOf("count" to 1))?.text)
    }

    @Test
    fun `the frontend gets every key in the resolved culture with the fallback applied`() {
        val (culture, messages) = localizer.all("cs-CZ")
        assertEquals("cs", culture)
        assertEquals("Uživatelé", messages["Identity.Users"])
        assertEquals("Tenant slug already in use", messages["Tenants.Tenants.SlugTaken.Title"])
        assertEquals(localizer.keys, messages.keys)
        assertEquals("en", localizer.all("sv").first)
        val invalid = assertFailsWith<ValidationException> { localizer.all("not a tag") }.items.single()
        assertEquals(PlatformErrors.Items.INVALID, invalid.code)
        assertEquals(ProblemLocation.Parameter("culture"), invalid.location)
    }

    @Test
    fun `the platform messages come in every language of the languages plan with the keys of English`() {
        val files = MessageLocalizer.platform().files.associateBy { it.culture }
        val english = files.getValue("en").messages
        for (culture in listOf("cs", "de", "es", "fr", "it", "pt-BR", "pl", "nl", "sk", "ja", "zh-Hans")) {
            val file = files[culture]
            assertNotNull(file, "no platform messages in $culture")
            assertEquals(english.keys, file.messages.keys, "the keys of $culture")
        }
        assertEquals("de", MessageLocalizer(listOf(MessageLocalizer.platform())).chooseCulture("de-AT, en;q=0.5"))
        assertEquals("pt-BR", MessageLocalizer(listOf(MessageLocalizer.platform())).chooseCulture("pt-BR"))
    }

    @Test
    fun `the platform has a title for every platform code and a detail for every item code`() {
        val english =
            MessageLocalizer
                .platform()
                .files
                .single { it.culture == "en" }
                .messages
        for (type in PlatformErrors.ALL) assertTrue("${type.code}.Title" in english, "${type.code}.Title")
        val items =
            listOf(
                PlatformErrors.Items.REQUIRED,
                PlatformErrors.Items.INVALID,
                PlatformErrors.Items.UNKNOWN_VALUE,
            )
        for (code in items) assertTrue("$code.Detail" in english, "$code.Detail")
    }

    @Test
    fun `a resource file is flat, with valid keys and ICU messages`() {
        val failure =
            assertFailsWith<ResourceException> {
                ResourceFile.read(
                    """{ "shop.items": "x", "Shop.A": { "B": "c" }, "Shop.B": "{open", "Shop.C": "{0} items", "Shop.D": "'{'ok'}'" }""",
                    "en",
                    "en.json",
                )
            }
        assertEquals(4, failure.problems.size, failure.problems.toString())
        // ICU's parser accepts any type name; the format it builds does not.
        assertFailsWith<ResourceException> { ResourceFile.read("""{ "Shop.A": "{n, nosuchtype}" }""", "en", "en.json") }
        assertFailsWith<ResourceException> { ResourceFile.read("[]", "en", "en.json") }
        assertFailsWith<ResourceException> { ResourceFile.read("""{ "Shop.A": "a", "Shop.A": "b" }""", "en", "en.json") }
        assertEquals(setOf("count", "name"), MessageSyntax.arguments("{name} has {count, plural, one {# item} other {# items}}"))
    }

    @Test
    fun `the files are checked against the manifest`() {
        fun problems(vararg files: ResourceFile) =
            assertFailsWith<ResourceException> { ModuleMessages.of(identity, files.toList()) }.problems

        val english = file("i18n/en.json")
        assertTrue(problems().any { "defaultCulture file en.json is missing" in it })
        val missingTitle = ResourceFile.read("""{ "Identity.Menu": "I", "Identity.Users": "U" }""", "en", "en.json")
        assertTrue(problems(missingTitle).any { "Identity.Users.EmailTaken.Title" in it })
        val extra = ResourceFile.read("""{ "Identity.Other": "x", "Billing.X": "y" }""", "cs", "cs.json")
        val found = problems(english, extra)
        assertTrue(found.any { "\"Identity.Other\" is not in the defaultCulture file" in it }, found.toString())
        assertTrue(found.any { "does not begin with \"Identity.\"" in it }, found.toString())
        val badArgument =
            ResourceFile.read(
                """
                { "Identity.Menu": "I", "Identity.Users": "U",
                  "Identity.Users.EmailTaken.Title": "T", "Identity.Users.EmailTaken.Detail": "{who}" }
                """,
                "en",
                "en.json",
            )
        assertTrue(problems(badArgument).any { "uses the argument \"who\"" in it })
        val twice = problems(english, ResourceFile.read("""{ "Identity.Menu": "I" }""", "EN", "EN.json"))
        assertTrue(twice.any { "two files for the culture en" in it }, twice.toString())
        val spelled = problems(ResourceFile.read("""{ "Identity.Menu": "I" }""", "EN", "EN.json"))
        assertTrue(spelled.any { "its file is EN.json; the spelling must be the same" in it }, spelled.toString())
        val unlisted = ResourceFile.read("""{ "Identity.Menu": "I" }""", "de", "de.json")
        assertTrue(problems(english, unlisted).any { "de.json is not listed" in it })
    }

    @Test
    fun `the default cultures come from the Localization DefaultCulture setting when it is declared`() {
        val modules = ModuleSet.of(listOf(manifest("localization.module.json")))
        val settings = Settings(modules, InMemorySettingStore(), Clock.systemUTC())
        val defaults = SettingsDefaultCultures(settings)
        val tenant = UUID.randomUUID()
        assertEquals("en", defaults.deploymentDefault())
        assertNull(defaults.tenantDefault(tenant))
        settings.set(SettingsDefaultCultures.SETTING, SettingLevel.TENANT, ManifestValue.Text("cs"), SettingContext(tenant))
        settings.set(SettingsDefaultCultures.SETTING, SettingLevel.GLOBAL, ManifestValue.Text("not a culture!"))
        assertEquals("cs", defaults.tenantDefault(tenant))
        assertEquals("en", defaults.deploymentDefault(), "a bad value is ignored")
        val context = localizer.context("sv", tenant, defaults)
        assertEquals(LocalizationContext(null, "cs", "en"), context)
        // Without the localization module the deployment default is en and there is no tenant default.
        val bare = SettingsDefaultCultures(Settings(ModuleSet.of(emptyList()), InMemorySettingStore(), Clock.systemUTC()))
        assertEquals("en", bare.deploymentDefault())
        assertNull(bare.tenantDefault(tenant))
    }
}
