package com.eolentislabs.eolent.load

import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The legacy identifier `<source>:<name>:<key>` (hub `spec/load.md` section 8.1). */
public object LegacyIds {
    /** The longest identifier (ADR 0009), in UTF-16 code units. */
    public const val MAX_LENGTH: Int = 100

    /** The longest `<source>:<name>:`. */
    public const val MAX_PREFIX_LENGTH: Int = 35

    /**
     * The identifier of the row whose key columns hold [values], already written as text. When the whole would pass
     * [MAX_LENGTH], the key is replaced by its SHA-256 and `fullKey` holds the escaped key; otherwise it is null.
     */
    public fun of(
        source: String,
        name: String,
        values: List<String>,
    ): LegacyId {
        require(source.isNotEmpty() && name.isNotEmpty()) { "A legacy identifier has a source and a name." }
        val key = values.joinToString("+") { it.replace("%", "%25").replace(":", "%3A").replace("+", "%2B") }
        val full = "$source:$name:$key"
        return if (full.length <= MAX_LENGTH) LegacyId(full, null) else LegacyId("$source:$name:${sha256(key)}", key)
    }

    // What a set of many rows keeps of a text in place of the text: half of its SHA-256, sixteen bytes a row.
    internal fun short(text: String): UUID = shortOfKey(sha256(text))

    // The same of a text whose SHA-256 is at hand, the key of a map row.
    internal fun shortOfKey(legacyKey: String): UUID {
        val bytes = ByteBuffer.wrap(HexFormat.of().parseHex(legacyKey, 0, SHORT_DIGITS))
        return UUID(bytes.long, bytes.long)
    }

    private const val SHORT_DIGITS = 32

    internal fun sha256(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    /** A value of the old database as text, as keys, maps and conditions compare it; null when the type has none. */
    internal fun text(value: Any): String? =
        when (value) {
            is String -> value
            is Boolean -> value.toString()
            is Byte, is Short, is Int, is Long, is BigInteger -> value.toString()
            is BigDecimal -> decimalText(value)
            is UUID -> value.toString()
            is LocalDate -> value.format(DateTimeFormatter.ISO_LOCAL_DATE)
            is ByteArray -> HexFormat.of().formatHex(value)
            else -> null
        }

    internal fun decimalText(value: BigDecimal): String = if (value.signum() == 0) "0" else value.stripTrailingZeros().toPlainString()
}

/** A legacy identifier, with the escaped key when the identifier holds its hash. */
public data class LegacyId(
    val value: String,
    val fullKey: String?,
)

/**
 * The key of a migration (hub `spec/load.md` section 8.2): the ids of loaded records are derived with it, so the same
 * old record gets the same id in every load, and nobody can work an id out from an old number. It is kept by the owner
 * and never stored: the database holds its fingerprint only. Its text form says nothing.
 */
public class LoadKey private constructor(
    private val key: ByteArray,
) {
    /** The fingerprint of the key, which the load map stores. */
    public val fingerprint: String get() = HexFormat.of().formatHex(hmac("eolent-load-key"))

    /**
     * The id of the record of [entity] with the legacy identifier [legacyId] in the tenant: a UUID of version 8. With
     * [further] above 0, the id of a further row that the create of that record makes.
     */
    public fun idOf(
        tenantId: UUID,
        entity: String,
        legacyId: String,
        further: Int = 0,
    ): UUID {
        val text = "$tenantId\n$entity\n$legacyId"
        val hash = hmac(if (further == 0) text else "$text\n$further")
        hash[VERSION_BYTE] = ((hash[VERSION_BYTE].toInt() and LOW_NIBBLE) or VERSION_8).toByte()
        hash[VARIANT_BYTE] = ((hash[VARIANT_BYTE].toInt() and LOW_SIX) or VARIANT).toByte()
        val bytes = ByteBuffer.wrap(hash)
        return UUID(bytes.long, bytes.long)
    }

    override fun toString(): String = "LoadKey"

    private fun hmac(text: String): ByteArray =
        Mac
            .getInstance(ALGORITHM)
            .apply { init(SecretKeySpec(key, ALGORITHM)) }
            .doFinal(text.toByteArray(Charsets.UTF_8))

    public companion object {
        /** The environment variable that holds the key, base64 of at least 32 random bytes. */
        public const val ENVIRONMENT_VARIABLE: String = "EOLENT_LOAD_KEY"

        private const val MINIMUM_BYTES = 32
        private const val ALGORITHM = "HmacSHA256"
        private const val VERSION_BYTE = 6
        private const val VARIANT_BYTE = 8
        private const val LOW_NIBBLE = 0x0f
        private const val LOW_SIX = 0x3f
        private const val VERSION_8 = 0x80
        private const val VARIANT = 0x80

        private const val RANDOM_BYTES = 32

        // A key of no consequence, for what only names the records it would make.
        internal fun random(): LoadKey = LoadKey(ByteArray(RANDOM_BYTES).also(SecureRandom()::nextBytes))

        /** The key from its base64 text. A refusal never repeats the text. */
        public fun fromBase64(text: String?): LoadKey {
            val compact = text?.filterNot(Char::isWhitespace).orEmpty()
            val bytes =
                if (compact.length % 4 != 0) {
                    null
                } else {
                    try {
                        Base64.getDecoder().decode(compact)
                    } catch (
                        @Suppress("SwallowedException") invalid: IllegalArgumentException,
                    ) {
                        null
                    }
                }
            if (bytes == null || bytes.size < MINIMUM_BYTES) {
                throw LoadRefusedException(
                    "The load key in $ENVIRONMENT_VARIABLE is not base64 of at least $MINIMUM_BYTES bytes.",
                )
            }
            return LoadKey(bytes)
        }

        /** The key of [ENVIRONMENT_VARIABLE]. */
        public fun fromEnvironment(): LoadKey = fromBase64(System.getenv(ENVIRONMENT_VARIABLE))
    }
}
