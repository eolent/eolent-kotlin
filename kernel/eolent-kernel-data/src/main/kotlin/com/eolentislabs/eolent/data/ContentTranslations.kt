package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.audit.AuditChange
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.localization.ContentLanguages
import com.eolentislabs.eolent.kernel.localization.Cultures
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.beans.factory.ObjectProvider
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.node.JsonNodeFactory
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * An entity with translated texts, which its module declares as a bean: [entity] as `Module.Entity` with the module's
 * PascalCase name, the JPA class [type] of its rows, the longest text of each translated property and how to read the id
 * of a row. The properties are those the manifest lists as `translatedProperties`, which is checked at startup.
 */
public class TranslatedRecords(
    public val entity: String,
    public val type: Class<*>,
    public val maxLengths: Map<String, Int>,
    public val id: (Any) -> UUID,
)

/** How [ContentTranslations.apply] reads the `translations` of a request. */
public enum class TranslationWrite {
    /** A create or a merge patch (RFC 7396): only what is named changes, null removes. */
    MERGE,

    /** A `PUT`: an object replaces the texts of the offered languages; none leaves them. */
    REPLACE,
}

/**
 * The texts of records in the content languages other than the main one (hub `spec/content-languages.md`), in
 * `eolent_translation`. A module's operations find the record as they always do (tenant, record access, soft delete) and
 * then read, write, localize and search its texts here; every call is for the current tenant. A write belongs to the
 * unit of work that is running. Texts of a language the tenant no longer offers are kept and not shown.
 */
@Suppress("TooManyFunctions") // One operation of the contract each.
public class ContentTranslations(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
    private val settings: Settings,
    private val records: ObjectProvider<TranslatedRecords>,
) {
    private data class Key(
        val language: String,
        val property: String,
    )

    private data class Row(
        val id: UUID,
        val language: String,
        val property: String,
        val text: String,
    )

    /** The languages in which records have translations: the tenant's content languages without the main one. */
    public fun languages(): List<String> =
        if (settings.isDeclared(ContentLanguages.SETTING)) {
            ContentLanguages.parse(settings.string(ContentLanguages.SETTING)).orEmpty().drop(1)
        } else {
            emptyList()
        }

    /** The `translations` of a record: by language and property, offered languages only; empty when there is none. */
    public fun read(
        entity: String,
        id: UUID,
    ): Map<String, Map<String, String>> {
        val shape = shape(entity)
        val texts = texts(entity, rows(entity, listOf(id), languages())[id].orEmpty())
        return languages()
            .associateWith { language ->
                shape.maxLengths.keys
                    .mapNotNull { property -> texts[Key(language, property)]?.let { property to it } }
                    .toMap()
            }.filterValues { it.isNotEmpty() }
    }

    /**
     * Applies the `translations` of the request [body] to the record, and answers the changes, as items of the record's
     * audit entry (`/translations/en/name`). When there is at least one, the record itself changed: the module gives it
     * a new version and publishes its update event.
     *
     * @throws ValidationException `400 Eolent.Validation`: a language that is not offered, a property that is not
     *   translated, a value that is not a text or is too long.
     */
    public fun apply(
        entity: String,
        id: UUID,
        body: Map<String, Any?>,
        write: TranslationWrite = TranslationWrite.MERGE,
    ): List<AuditChange> {
        if (FIELD !in body) return emptyList()
        val value = body[FIELD]
        if (value == null && write == TranslationWrite.REPLACE) return emptyList()
        val shape = shape(entity)
        val offered = languages()
        val stored = texts(entity, rows(entity, listOf(id), offered)[id].orEmpty())
        val wanted = wanted(shape, offered, stored, value, write)
        return save(entity, id, stored, wanted)
    }

    /**
     * The `localized` object of each record of [ids] for the asked [language]: the tag, then the text of each property
     * that has one, from that language, else its closest parent, else the plain value that [main] gives. A property
     * without a value is left out.
     */
    public fun localize(
        entity: String,
        ids: List<UUID>,
        language: String,
        main: (UUID) -> Map<String, String?>,
    ): Map<UUID, Map<String, String>> {
        val offered = languages()
        val chain = Cultures.withParents(language).mapNotNull { tag -> offered.firstOrNull { it.equals(tag, ignoreCase = true) } }
        val rows = rows(entity, ids, chain)
        return ids.associateWith { id ->
            val texts = texts(entity, rows[id].orEmpty())
            val plain = main(id)
            val localized = linkedMapOf("language" to language)
            for ((property, value) in plain) {
                val text = chain.firstNotNullOfOrNull { texts[Key(it, property)] } ?: value
                if (text != null) localized[property] = text
            }
            localized
        }
    }

    /** The records of which a text of one of [properties], in an offered language, contains [text], case ignored. */
    public fun matching(
        entity: String,
        text: String,
        properties: Collection<String> = shape(entity).maxLengths.keys,
    ): Set<UUID> {
        val offered = languages()
        if (offered.isEmpty() || properties.isEmpty()) return emptySet()
        val pattern = "%" + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"
        return jdbc
            .sql(
                "select distinct record_id from eolent_translation where tenant_id = ? and entity = ? " +
                    "and language in (${marks(offered)}) and property in (${marks(properties)}) " +
                    "and upper(value) like upper(?) escape '!'",
            ).params(listOf(tenant(), entity) + offered.map(::storedTag) + properties + pattern)
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "record_id")) }
            .list()
            .filterNotNull()
            .toSet()
    }

    /**
     * A digest of every translation of the record, hidden languages included: a part of the version of a record that has
     * no version column of its own (an imported entity).
     */
    public fun versionPart(
        entity: String,
        id: UUID,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        rows(entity, listOf(id), null)[id]
            .orEmpty()
            .sortedWith(compareBy({ it.language }, { it.property }))
            .forEach { row ->
                for (part in listOf(row.language, row.property, row.text)) {
                    digest.update(part.toByteArray())
                    digest.update(0)
                }
            }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Removes every translation of the records [ids] of [entity], of every language: the record is deleted for good. */
    public fun remove(
        entity: String,
        ids: List<UUID>,
    ) {
        for (chunk in ids.chunked(CHUNK)) {
            jdbc
                .sql("delete from eolent_translation where tenant_id = ? and entity = ? and record_id in (${marks(chunk)})")
                .params(listOf(tenant(), entity) + chunk.map { vendor.uuid(it) })
                .update()
        }
    }

    private fun wanted(
        shape: TranslatedRecords,
        offered: List<String>,
        stored: Map<Key, String>,
        value: Any?,
        write: TranslationWrite,
    ): Map<Key, String?> {
        // Every stored text of an offered language goes, then what the request names replaces it.
        val wanted = LinkedHashMap<Key, String?>()
        if (value == null || write == TranslationWrite.REPLACE) stored.keys.forEach { wanted[it] = null }
        if (value == null) return wanted
        val problems = mutableListOf<ValidationItem>()
        if (value !is Map<*, *>) refuse(PlatformErrors.Items.INVALID, "/$FIELD")
        for ((name, texts) in value) {
            val pointer = "/$FIELD/${escape(name.toString())}"
            val language = offered.firstOrNull { it.equals(name.toString(), ignoreCase = true) }
            when {
                language == null -> problems += item(PlatformErrors.Items.UNKNOWN_VALUE, pointer)
                texts == null -> shape.maxLengths.keys.forEach { wanted[Key(language, it)] = null }
                texts !is Map<*, *> -> problems += item(PlatformErrors.Items.INVALID, pointer)
                else -> language(shape, language, texts, pointer, wanted, problems)
            }
        }
        if (problems.isNotEmpty()) throw ValidationException(problems)
        return wanted
    }

    private fun language(
        shape: TranslatedRecords,
        language: String,
        texts: Map<*, *>,
        pointer: String,
        wanted: MutableMap<Key, String?>,
        problems: MutableList<ValidationItem>,
    ) {
        for ((name, text) in texts) {
            val property = name.toString()
            val propertyPointer = "$pointer/${escape(property)}"
            val limit = shape.maxLengths[property]
            when {
                limit == null -> {
                    problems += item(PlatformErrors.Items.UNKNOWN_VALUE, propertyPointer)
                }

                text != null && text !is String -> {
                    problems += item(PlatformErrors.Items.INVALID, propertyPointer)
                }

                text is String && text.length > limit -> {
                    problems +=
                        ValidationItem(
                            PlatformErrors.Items.TOO_LONG,
                            ProblemLocation.Pointer(propertyPointer),
                            arguments = mapOf("maxLength" to limit),
                        )
                }

                else -> {
                    wanted[Key(language, property)] = text?.takeIf { it.isNotBlank() }
                }
            }
        }
    }

    private fun save(
        entity: String,
        id: UUID,
        stored: Map<Key, String>,
        wanted: Map<Key, String?>,
    ): List<AuditChange> {
        val json = JsonNodeFactory.instance
        val changes = mutableListOf<AuditChange>()
        for ((key, text) in wanted) {
            val old = stored[key]
            if (old == text) continue
            val path = "/$FIELD/${escape(key.language)}/${escape(key.property)}"
            val where = listOf(tenant(), entity, vendor.uuid(id), storedTag(key.language), key.property)
            val condition = "where tenant_id = ? and entity = ? and record_id = ? and language = ? and property = ?"
            when {
                text == null -> {
                    jdbc.sql("delete from eolent_translation $condition").params(where).update()
                    changes += AuditChange.removed(path, json.stringNode(checkNotNull(old)))
                }

                old == null -> {
                    jdbc
                        .sql(
                            "insert into eolent_translation (tenant_id, entity, record_id, language, property, value) " +
                                "values (?, ?, ?, ?, ?, ?)",
                        ).params(where + text)
                        .update()
                    changes += AuditChange.created(path, json.stringNode(text))
                }

                else -> {
                    jdbc.sql("update eolent_translation set value = ? $condition").params(listOf(text) + where).update()
                    changes += AuditChange.changed(path, json.stringNode(old), json.stringNode(text))
                }
            }
        }
        return changes
    }

    // The rows of the records, of the named languages; null takes every language.
    private fun rows(
        entity: String,
        ids: List<UUID>,
        languages: List<String>?,
    ): Map<UUID, List<Row>> {
        if (ids.isEmpty() || languages?.isEmpty() == true) return emptyMap()
        val named = languages?.let { " and language in (${marks(it)})" }.orEmpty()
        return ids
            .chunked(CHUNK)
            .flatMap { chunk ->
                jdbc
                    .sql(
                        "select record_id, language, property, value from eolent_translation " +
                            "where tenant_id = ? and entity = ? and record_id in (${marks(chunk)})$named",
                    ).params(listOf(tenant(), entity) + chunk.map { vendor.uuid(it) } + languages.orEmpty().map(::storedTag))
                    .query { rs, _ ->
                        Row(
                            checkNotNull(vendor.uuid(rs, "record_id")),
                            rs.getString("language"),
                            rs.getString("property"),
                            rs.getString("value"),
                        )
                    }.list()
                    .filterNotNull()
            }.groupBy { it.id }
    }

    // The texts of the declared properties, under the spelling the tenant offers the language in now.
    private fun texts(
        entity: String,
        rows: List<Row>,
    ): Map<Key, String> {
        val properties = shape(entity).maxLengths.keys
        val offered = languages()
        return rows
            .filter { it.property in properties }
            .associate { row ->
                Key(offered.firstOrNull { it.equals(row.language, ignoreCase = true) } ?: row.language, row.property) to
                    row.text
            }
    }

    private fun shape(entity: String): TranslatedRecords =
        requireNotNull(records.orderedStream().toList().firstOrNull { it.entity == entity }) {
            "No TranslatedRecords bean for $entity."
        }

    // The spelling a tag is stored under, so that a tenant that changes only its case keeps its texts.
    private fun storedTag(language: String): String = language.lowercase(Locale.ROOT)

    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    private fun marks(values: Collection<*>): String = values.joinToString { "?" }

    private fun escape(name: String): String = name.replace("~", "~0").replace("/", "~1")

    private fun item(
        code: com.eolentislabs.eolent.kernel.errors.ErrorCode,
        pointer: String,
    ) = ValidationItem(code, ProblemLocation.Pointer(pointer))

    private fun refuse(
        code: com.eolentislabs.eolent.kernel.errors.ErrorCode,
        pointer: String,
    ): Nothing = throw ValidationException(listOf(item(code, pointer)))

    private companion object {
        const val FIELD = "translations"
        const val CHUNK = 500
    }
}

/** The translations of a record go with it when it is deleted for good, in the same unit of work; a soft delete keeps them. */
internal class TranslationsOfDeletedRecords(
    private val translations: ContentTranslations,
    private val records: ObjectProvider<TranslatedRecords>,
) : DeletionHandler {
    override fun deleted(
        deleted: List<Any>,
        outbox: Outbox,
    ) {
        for (shape in records.orderedStream().toList()) {
            val ids = deleted.filter { shape.type.isInstance(it) }.map(shape.id)
            if (ids.isNotEmpty()) translations.remove(shape.entity, ids)
        }
    }
}

// At startup: each bean names a declared entity and exactly the properties its manifest translates.
internal fun checkTranslatedRecords(
    modules: ModuleSet,
    records: List<TranslatedRecords>,
) {
    val declared =
        modules.manifests
            .flatMap { module -> module.entities.map { "${module.pascalName}.${it.name}" to it.translatedProperties.toSet() } }
            .toMap()
    for (shape in records) {
        check(declared[shape.entity] == shape.maxLengths.keys) {
            "TranslatedRecords ${shape.entity} names ${shape.maxLengths.keys}; the manifest translates ${declared[shape.entity]}."
        }
    }
    val missing = declared.filterValues { it.isNotEmpty() }.keys - records.map { it.entity }.toSet()
    check(missing.isEmpty()) { "Entities with translatedProperties need a TranslatedRecords bean: $missing" }
}
