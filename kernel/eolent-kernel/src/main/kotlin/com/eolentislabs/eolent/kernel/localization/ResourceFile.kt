package com.eolentislabs.eolent.kernel.localization

import com.ibm.icu.text.MessageFormat
import com.ibm.icu.text.MessagePattern
import com.ibm.icu.util.ULocale
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.json.JsonMapper
import java.io.InputStream

/** A resource file read and checked: the messages of one culture of one module (hub `spec/localization.md` section 3). */
public class ResourceFile private constructor(
    /** The culture, in the spelling of the file name. */
    public val culture: String,
    /** Message keys and their ICU MessageFormat texts. */
    public val messages: Map<String, String>,
) {
    public companion object {
        private val KEY = Regex("[A-Z][A-Za-z0-9]*(\\.[A-Z][A-Za-z0-9]*)+")
        private val MAPPER: JsonMapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()

        /**
         * Reads the file of [culture] from [json]. [source] names it in problems.
         *
         * @throws ResourceException the file is not a flat object of valid keys and valid messages; every problem is listed.
         */
        public fun read(
            json: String,
            culture: String,
            source: String,
        ): ResourceFile {
            val problems = mutableListOf<String>()
            if (!Cultures.isValidTag(culture)) problems += "\"$culture\" is not a BCP 47 culture"
            val root = parse(json, source)
            val messages = linkedMapOf<String, String>()
            for ((key, value) in root.properties()) {
                when {
                    !KEY.matches(key) -> {
                        problems += "\"$key\" is not a message key (dotted PascalCase segments)"
                    }

                    !value.isString -> {
                        problems += "\"$key\" is not a string; the file is flat"
                    }

                    else -> {
                        MessageSyntax.problem(value.stringValue())?.let { problems += "\"$key\": $it" }
                            ?: run { messages[key] = value.stringValue() }
                    }
                }
            }
            if (problems.isNotEmpty()) throw ResourceException(source, problems)
            return ResourceFile(culture, messages)
        }

        private fun parse(
            json: String,
            source: String,
        ): tools.jackson.databind.JsonNode {
            val root =
                try {
                    MAPPER.readTree(json)
                } catch (exception: JacksonException) {
                    throw ResourceException(source, listOf("not JSON: ${exception.originalMessage}"), exception)
                }
            if (!root.isObject) throw ResourceException(source, listOf("a resource file is a JSON object"))
            return root
        }

        public fun read(
            stream: InputStream,
            culture: String,
            source: String,
        ): ResourceFile = read(stream.use { String(it.readAllBytes(), Charsets.UTF_8) }, culture, source)

        /** The culture of a resource path: the file name without `.json`, for example `i18n/pt-BR.json` is `pt-BR`. */
        public fun cultureOf(path: String): String = path.substringAfterLast('/').removeSuffix(".json")
    }
}

/** A resource file, or a module's set of them, is not valid. */
public class ResourceException(
    public val source: String,
    problems: List<String>,
    cause: Throwable? = null,
) : RuntimeException("$source: the messages are not valid:\n" + problems.joinToString("\n") { "  - $it" }, cause) {
    public val problems: List<String> = problems.toList()
}

/** The ICU MessageFormat syntax of messages, read with ICU's own parser. */
public object MessageSyntax {
    /** Why [message] is not a valid ICU message with named arguments, or null when it is. */
    public fun problem(message: String): String? {
        val pattern =
            try {
                MessagePattern(message)
            } catch (exception: IllegalArgumentException) {
                return "not an ICU message: ${exception.message}"
            }
        if (pattern.hasNumberedArguments()) return "arguments are named, not numbered"
        // The parser accepts any argument type name; building the format checks that ICU knows the types and styles, so
        // a message the localizer could not build is refused with its file.
        return try {
            MessageFormat(message, ULocale.ROOT)
            null
        } catch (exception: IllegalArgumentException) {
            "not an ICU message: ${exception.message}"
        }
    }

    /** The names of the arguments [message] uses, in any form (simple, number, date, plural, select). */
    public fun arguments(message: String): Set<String> {
        val pattern = MessagePattern(message)
        return (0 until pattern.countParts())
            .map { pattern.getPart(it) }
            .filter { it.type == MessagePattern.Part.Type.ARG_NAME }
            .map { pattern.getSubstring(it) }
            .toSet()
    }
}
