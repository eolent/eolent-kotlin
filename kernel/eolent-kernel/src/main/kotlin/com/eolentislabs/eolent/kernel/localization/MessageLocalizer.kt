package com.eolentislabs.eolent.kernel.localization

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.ibm.icu.text.MessageFormat
import com.ibm.icu.util.ULocale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A message and the culture whose file supplied it, for `Content-Language`. */
public data class LocalizedText(
    val text: String,
    val culture: String,
)

/** What a request says about the language: the culture chosen from `Accept-Language`, and the default cultures. */
public data class LocalizationContext(
    val chosenCulture: String? = null,
    val tenantDefaultCulture: String? = null,
    val deploymentDefaultCulture: String = ENGLISH,
) {
    public companion object {
        public const val ENGLISH: String = "en"
        public val NONE: LocalizationContext = LocalizationContext()
    }
}

/** The default cultures of hub `spec/localization.md` section 5, steps 3 and 4. */
public interface DefaultCultures {
    /** The deployment's default culture: `en` unless the deployment sets one. */
    public fun deploymentDefault(): String

    /** The default culture of [tenantId], or null when it sets none. */
    public fun tenantDefault(tenantId: UUID): String?

    public companion object {
        /** No settings system: the deployment default is `en`, and no tenant has its own. */
        public val ENGLISH: DefaultCultures =
            object : DefaultCultures {
                override fun deploymentDefault(): String = LocalizationContext.ENGLISH

                override fun tenantDefault(tenantId: UUID): String? = null
            }
    }
}

/**
 * The default cultures from the setting `Localization.DefaultCulture` of the platform module `localization`: the
 * tenant's own value is step 3, the global value step 4. When no installed module declares the setting there is no
 * tenant default and the deployment default is `en`. A value that is not a well-formed tag is ignored, so a bad value
 * can never break an error response.
 */
public class SettingsDefaultCultures(
    private val settings: Settings,
) : DefaultCultures {
    override fun deploymentDefault(): String {
        if (!settings.isDeclared(SETTING)) return LocalizationContext.ENGLISH
        return valid(settings.valueAt(SETTING, SettingLevel.GLOBAL, SettingContext.GLOBAL)) ?: LocalizationContext.ENGLISH
    }

    override fun tenantDefault(tenantId: UUID): String? {
        if (!settings.isDeclared(SETTING)) return null
        return valid(settings.valueAt(SETTING, SettingLevel.TENANT, SettingContext(tenantId)))
    }

    private fun valid(value: Any?): String? =
        (value as? com.eolentislabs.eolent.kernel.manifest.ManifestValue.Text)?.value?.takeIf(Cultures::isValidTag)

    public companion object {
        public const val SETTING: String = "Localization.DefaultCulture"
    }
}

/**
 * The messages of every installed module and of the platform, merged by culture, with the per-key fallback of hub
 * `spec/localization.md` section 5 and ICU MessageFormat with CLDR plural rules. Thread-safe.
 */
public class MessageLocalizer(
    modules: List<ModuleMessages>,
) {
    private val logger: System.Logger = System.getLogger(MessageLocalizer::class.java.name)

    // culture (lowercase) -> key -> message, and the spelling of each culture's files.
    private val byCulture = mutableMapOf<String, MutableMap<String, String>>()
    private val spelling = mutableMapOf<String, String>()
    private val defaultCultureOfKey = mutableMapOf<String, String>()

    // Every message compiled once, when the localizer is built: a message that ICU cannot build fails at startup, not on
    // the first error response that needs it, and its argument names are not parsed again on every request.
    private class Compiled(
        val format: MessageFormat,
        val arguments: Set<String>,
    )

    private val compiled = mutableMapOf<Pair<String, String>, Compiled>()

    // Each broken message is reported once, not on every request that meets it.
    private val reported: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    init {
        val prefixes = modules.groupBy { it.prefix }.filterValues { it.size > 1 }.keys
        require(prefixes.isEmpty()) { "Two message sets share the prefix ${prefixes.joinToString()}." }
        for (module in modules) {
            for (file in module.files) {
                val culture = file.culture.lowercase()
                spelling.putIfAbsent(culture, file.culture)
                val messages = byCulture.getOrPut(culture) { mutableMapOf() }
                for ((key, message) in file.messages) {
                    require(messages.putIfAbsent(key, message) == null) { "The key $key is in two files of the culture ${file.culture}." }
                    defaultCultureOfKey.putIfAbsent(key, module.defaultCulture)
                    compiled[culture to key] =
                        Compiled(MessageFormat(message, ULocale.forLanguageTag(file.culture)), MessageSyntax.arguments(message))
                }
            }
        }
    }

    /** The cultures that have messages, in the spelling of their files. */
    public val cultures: Set<String> get() = spelling.values.toSet()

    /** Every key of every module and of the platform. */
    public val keys: Set<String> get() = defaultCultureOfKey.keys

    /** The culture of a request from its `Accept-Language` header, or null when no listed culture has messages. */
    public fun chooseCulture(acceptLanguage: String?): String? = Cultures.choose(acceptLanguage, cultures)

    /** The context of a request: its chosen culture and the default cultures of its tenant and the deployment. */
    public fun context(
        acceptLanguage: String?,
        tenantId: UUID?,
        defaults: DefaultCultures,
    ): LocalizationContext =
        LocalizationContext(chooseCulture(acceptLanguage), tenantId?.let(defaults::tenantDefault), defaults.deploymentDefault())

    /**
     * The message [key] in the first culture of the fallback that has it and can format it with [arguments]: a message
     * that uses an argument the caller does not supply falls back, so no placeholder is ever shown. Null when no culture
     * can, which for an error `detail` means the field is left out.
     */
    public fun localize(
        key: String,
        context: LocalizationContext = LocalizationContext.NONE,
        arguments: Map<String, Any?> = emptyMap(),
    ): LocalizedText? {
        for (culture in fallback(key, context)) {
            if (byCulture[culture.lowercase()]?.containsKey(key) != true) continue
            format(culture, key, arguments)?.let { return LocalizedText(it, spelling.getValue(culture.lowercase())) }
        }
        return null
    }

    /** Like [localize], but a UI label with no message is the key itself, in the undetermined culture `und`. */
    public fun localizeOrKey(
        key: String,
        context: LocalizationContext = LocalizationContext.NONE,
        arguments: Map<String, Any?> = emptyMap(),
    ): LocalizedText = localize(key, context, arguments) ?: LocalizedText(key, UNTRANSLATED)

    /**
     * The messages for the frontend (hub `spec/localization.md` section 6): the culture [requested] resolves to (a file
     * of it or of its parent tags, else [deploymentDefault]) and every key with the fallback applied except the tenant
     * step. The texts are not formatted: the frontend formats them with its own arguments.
     *
     * @throws ValidationException `400 Eolent.Validation` with an `Eolent.Validation.Invalid` item for the path parameter
     *   `culture` when [requested] is not a BCP 47 tag.
     */
    public fun all(
        requested: String,
        deploymentDefault: String = LocalizationContext.ENGLISH,
    ): Pair<String, Map<String, String>> {
        if (!Cultures.isValidTag(requested)) {
            throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("culture"))
        }
        // A culture with no messages is served in the deployment default; a deployment default with no messages either is
        // not claimed: the messages are then English, and so is the culture the answer names.
        val resolved = Cultures.match(requested, cultures) ?: Cultures.match(deploymentDefault, cultures) ?: LocalizationContext.ENGLISH
        val context = LocalizationContext(resolved, null, deploymentDefault)
        val messages =
            keys.sorted().associateWith { key ->
                fallback(key, context).firstNotNullOfOrNull { byCulture[it.lowercase()]?.get(key) } ?: key
            }
        return resolved to messages
    }

    // Steps 1 to 6 of section 5, without repeats.
    private fun fallback(
        key: String,
        context: LocalizationContext,
    ): List<String> =
        buildList {
            context.chosenCulture?.let { addAll(Cultures.withParents(it)) }
            context.tenantDefaultCulture?.let { add(it) }
            add(context.deploymentDefaultCulture)
            add(LocalizationContext.ENGLISH)
            defaultCultureOfKey[key]?.let { add(it) }
        }.distinctBy { it.lowercase() }

    private fun format(
        culture: String,
        key: String,
        arguments: Map<String, Any?>,
    ): String? {
        val message = compiled.getValue(culture.lowercase() to key)
        // A null value counts as missing: ICU would show it as the placeholder {name}, which the specification forbids.
        val missing = message.arguments.filter { arguments[it] == null }
        if (missing.isNotEmpty()) {
            report(culture, key, "needs the arguments $missing, which were not supplied")
            return null
        }
        // Whatever an argument does when it is formatted (a wrong type, a toString that fails), the answer is still written
        // without this text. The exception is not logged: its message can quote the argument's value.
        return try {
            // An ICU MessageFormat is not thread-safe.
            synchronized(message.format) { message.format.format(arguments) }
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") exception: RuntimeException,
        ) {
            report(culture, key, "could not be formatted (${exception.javaClass.simpleName})")
            null
        }
    }

    private fun report(
        culture: String,
        key: String,
        problem: String,
    ) {
        if (reported.add(culture.lowercase() to key)) {
            logger.log(System.Logger.Level.WARNING, "The message $key ($culture) $problem")
        }
    }

    public companion object {
        /** The BCP 47 tag of an undetermined language: the culture of a key that no file translates. */
        public const val UNTRANSLATED: String = "und"

        /**
         * The languages of the platform's own messages: English, Czech and the ten languages of the languages plan
         * (machine drafts, unreviewed).
         */
        private val PLATFORM_CULTURES =
            listOf("en", "cs", "de", "es", "fr", "it", "pt-BR", "pl", "nl", "sk", "ja", "zh-Hans")

        /** The platform's own messages (`Eolent.*`) in every language of [PLATFORM_CULTURES]. */
        public fun platform(): ModuleMessages =
            ModuleMessages(
                "Eolent",
                LocalizationContext.ENGLISH,
                PLATFORM_CULTURES.map { culture ->
                    val path = "/com/eolentislabs/eolent/kernel/localization/$culture.json"
                    val stream = checkNotNull(MessageLocalizer::class.java.getResourceAsStream(path)) { "$path is missing" }
                    ResourceFile.read(stream, culture, path)
                },
            )
    }
}
