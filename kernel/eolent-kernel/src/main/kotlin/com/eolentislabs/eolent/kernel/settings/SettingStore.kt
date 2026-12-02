package com.eolentislabs.eolent.kernel.settings

import tools.jackson.databind.JsonNode
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The level a setting value is stored at. */
public enum class SettingLevel {
    /** One value for the deployment. */
    GLOBAL,

    /** A value of one tenant, overriding the global one. */
    TENANT,

    /** A value of one user in a tenant, overriding the tenant and global ones. */
    USER,
}

/** Who a setting is read or written for: no tenant and no user is the deployment itself. */
public data class SettingContext(
    val tenantId: UUID? = null,
    val userId: UUID? = null,
) {
    init {
        require(userId == null || tenantId != null) { "A user's setting belongs to the user in a tenant." }
    }

    public companion object {
        public val GLOBAL: SettingContext = SettingContext()
    }
}

/** The owner of a value at one level: the tenant and user it is stored under (both null at the global level). */
public data class SettingKey(
    val name: String,
    val level: SettingLevel,
    val tenantId: UUID?,
    val userId: UUID?,
)

/**
 * Where setting values are stored, as JSON values. The settings module implements it over a database. Calls block; they
 * run on virtual threads.
 */
public interface SettingStore {
    /** The value stored at exactly this key, or null when none is set. */
    public fun get(key: SettingKey): JsonNode?

    /** Stores a value at this key, replacing the earlier one. */
    public fun set(
        key: SettingKey,
        value: JsonNode,
    )

    /** Removes the value at this key, so the next level, or the default, applies again. */
    public fun remove(key: SettingKey)
}

/** A [SettingStore] in memory, for tests, samples and development. */
public class InMemorySettingStore : SettingStore {
    private val values = ConcurrentHashMap<SettingKey, JsonNode>()

    override fun get(key: SettingKey): JsonNode? = values[key]?.deepCopy()

    override fun set(
        key: SettingKey,
        value: JsonNode,
    ) {
        values[key] = value.deepCopy()
    }

    override fun remove(key: SettingKey) {
        values.remove(key)
    }
}

private const val DEFAULT_CACHE_SECONDS = 30L
private const val DEFAULT_BACKOFF_SECONDS = 5L

/** Settings of the settings system. */
public data class SettingsOptions(
    /**
     * How long a value read from the store is cached in the process. A write through [Settings] drops the entry at once;
     * a write by another instance reaches this one within this time.
     */
    val cacheDuration: Duration = Duration.ofSeconds(DEFAULT_CACHE_SECONDS),
    /**
     * After a store read fails, reads that are not cached fail at once for this long instead of asking the store again,
     * so an outage of the store does not add its latency to every request. Zero turns it off.
     */
    val failureBackoff: Duration = Duration.ofSeconds(DEFAULT_BACKOFF_SECONDS),
) {
    init {
        require(!cacheDuration.isNegative && !failureBackoff.isNegative) { "The durations are not negative." }
    }
}
