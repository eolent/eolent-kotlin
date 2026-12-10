package com.eolentislabs.eolent.kernel.secrets

import java.util.UUID

/** The purposes secrets are protected for ([SecretProtector]). A secret setting's purpose is the setting's name. */
public object SecretPurposes {
    /**
     * The one purpose every webhook signing secret was protected for before hub ADR 0026. It is only read, as a legacy
     * purpose, until the re-encryption job has rewritten every row under [record].
     */
    public const val WEBHOOK_SUBSCRIPTION: String = "Webhooks.Subscription"

    /**
     * The purpose of a secret that belongs to a record (hub `spec/settings.md` section 2a, ADR 0026): it names the
     * module, the entity, the property and the record's id, so a value written for one row does not decrypt for another
     * row or another property.
     */
    public fun record(
        module: String,
        entity: String,
        property: String,
        id: UUID,
    ): String {
        require(module.isNotEmpty() && entity.isNotEmpty() && property.isNotEmpty()) {
            "A record purpose names the module, the entity and the property."
        }
        return "Record:$module.$entity.$property:$id"
    }
}

/**
 * A column that holds a protected secret of a record. A module declares each as a bean: its secret storage is then
 * registered (a production host keeps its key ring) and the re-encryption jobs of the settings module rewrite the values
 * whose key is old, so an old key can be removed.
 *
 * [module], [entity] and [property] are the names of the manifest and go into the purpose. [table], [column], [idColumn]
 * (a UUID) and [tenantColumn] are the database's names; a column without a [tenantColumn] belongs to the host job.
 * [legacyPurposes] are the purposes the column was written under before, tried in order when the record purpose cannot
 * read a value.
 */
public data class SecretColumn(
    val module: String,
    val entity: String,
    val property: String,
    val table: String,
    val column: String,
    val idColumn: String = "id",
    val tenantColumn: String? = null,
    val legacyPurposes: List<String> = emptyList(),
) {
    init {
        // The database names go into SQL text: only plain identifiers.
        for (name in listOfNotNull(table, column, idColumn, tenantColumn)) {
            require(IDENTIFIER.matches(name)) { "\"$name\" is not a table or column name (letters, digits, underscores)." }
        }
    }

    /** True when the rows belong to tenants and the per-tenant job rewrites them. */
    public val tenantScoped: Boolean get() = tenantColumn != null

    /** The purpose of the value of the record [id]. */
    public fun purposeFor(id: UUID): String = SecretPurposes.record(module, entity, property, id)

    private companion object {
        val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}

/** What [RecordSecrets.read] found in a readable value. Its text form does not hold the value. */
public class RecordSecretReading(
    /** The secret. Never put it into a log, an exception message, an event or a response. */
    public val value: String,
    /** True when only a legacy purpose could read it. */
    public val legacy: Boolean,
    /** True when it should be written again: a legacy purpose, or a key that is no longer the current one. */
    public val needsReencryption: Boolean,
) {
    override fun toString(): String = "RecordSecretReading(legacy=$legacy, needsReencryption=$needsReencryption)"
}

/**
 * Protects and reveals the secrets of records (hub `spec/settings.md` section 2a). The value of a row is stored under
 * the purpose of that row, so a protected text copied to another row cannot be read there. No member puts a value, plain
 * or protected, into an exception message or a log line.
 */
public class RecordSecrets(
    private val protector: SecretProtector?,
) {
    /** The protected text to store in [column] of the record [id]. An empty value is refused: the API answers `400` before this. */
    public fun protect(
        column: SecretColumn,
        id: UUID,
        value: String,
    ): String {
        require(value.isNotEmpty()) { "A secret cannot be empty." }
        return protector().protect(column.purposeFor(id), value)
    }

    /**
     * The secret of the record [id], or null when it cannot be read (its key is gone, or the text is damaged or belongs
     * elsewhere); that is logged with the row's id and the property.
     */
    public fun reveal(
        column: SecretColumn,
        id: UUID,
        protected: String,
    ): String? {
        val reading = read(column, id, protected)
        if (reading == null) {
            logger.log(
                System.Logger.Level.WARNING,
                "The secret ${column.module}.${column.entity}.${column.property} of record $id cannot be decrypted",
            )
        }
        return reading?.value
    }

    /** Reads a value under the record purpose, then under each legacy purpose of the column; null when none can. It logs nothing. */
    public fun read(
        column: SecretColumn,
        id: UUID,
        protected: String,
    ): RecordSecretReading? {
        val protector = protector()
        for (purpose in listOf(column.purposeFor(id)) + column.legacyPurposes) {
            val value =
                try {
                    protector.unprotect(purpose, protected)
                } catch (_: SecretUnreadableException) {
                    continue
                }
            val legacy = purpose in column.legacyPurposes
            return RecordSecretReading(value, legacy, legacy || protector.needsReencryption(protected))
        }
        return null
    }

    private fun protector(): SecretProtector =
        checkNotNull(protector) {
            "A secret of a record needs the deployment's key ring: configure eolent.secrets (docs/configuration.md)."
        }

    private companion object {
        val logger: System.Logger = System.getLogger(RecordSecrets::class.java.name)
    }
}
