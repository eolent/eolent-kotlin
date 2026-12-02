package com.eolentislabs.eolent.kernel.settings

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.manifest.ManifestSetting
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The values read from the store, shared by every request of the process. One per application: each [Settings] that
 * shares it sees the others' writes at once.
 */
public class SettingCache {
    internal class Entry(
        val expires: Instant,
        val value: JsonNode?,
    )

    internal val entries = ConcurrentHashMap<SettingKey, Entry>()
    private val generation = AtomicLong()
    private val failedUntil = AtomicReference(Instant.MIN)
    private val nextSweep = AtomicReference(Instant.MIN)

    /** How many values are cached. */
    public val size: Int get() = entries.size

    /** Changes with every write, so a read that started before it can tell its value may be stale and does not keep it. */
    internal val currentGeneration: Long get() = generation.get()

    internal fun invalidate(key: SettingKey) {
        generation.incrementAndGet()
        entries.remove(key)
    }

    internal fun isBackingOff(now: Instant): Boolean = now < failedUntil.get()

    internal fun backOff(until: Instant) = failedUntil.set(until)

    // Drops expired entries at most once per interval, so entries of tenants and users that stopped asking do not pile up.
    internal fun sweepIfDue(
        now: Instant,
        interval: java.time.Duration,
    ) {
        val due = nextSweep.get()
        if (now < due || !nextSweep.compareAndSet(due, now + maxOf(interval, java.time.Duration.ofSeconds(1)))) return
        entries.entries.removeIf { it.value.expires <= now }
    }
}

/**
 * Reads and writes the settings that modules declare in their manifests (hub module schema `settings`).
 *
 * A read gives the effective value: the most specific level that the setting's scope allows and that has a value (user,
 * then tenant, then global), otherwise the manifest default, otherwise `false`, `0` or the empty string. A stored value
 * that does not have the setting's type is ignored, so a bad value can never break a read. Without a [SettingContext]
 * the context is the current tenant and, for a user caller, the current user.
 */
@Suppress("TooManyFunctions") // One typed read per value type is the API; splitting the class would only scatter it.
public class Settings(
    modules: ModuleSet,
    private val store: SettingStore,
    private val clock: Clock,
    private val options: SettingsOptions = SettingsOptions(),
    private val cache: SettingCache = SettingCache(),
) {
    private val declared: Map<String, ManifestSetting> = modules.manifests.flatMap { it.settings }.associateBy { it.name }

    /** True when an installed module declares the setting [name]. */
    public fun isDeclared(name: String): Boolean = name in declared

    /** The effective value of [name], of the setting's type: [ManifestValue.Number] for a `number` setting. */
    public fun value(
        name: String,
        context: SettingContext? = null,
    ): ManifestValue {
        val setting = find(name)
        val who = context ?: current()
        for (level in levels(setting.scope)) {
            if (!hasOwner(level, who)) continue
            read(key(setting, level, who))?.let { convert(setting.valueType, it) }?.let { return it }
        }
        return setting.default?.let { fromDefault(setting.valueType, it) } ?: typeDefault(setting.valueType)
    }

    public fun boolean(
        name: String,
        context: SettingContext? = null,
    ): Boolean = (typed(name, ManifestSetting.ValueType.BOOLEAN, context) as ManifestValue.Bool).value

    public fun long(
        name: String,
        context: SettingContext? = null,
    ): Long = (typed(name, ManifestSetting.ValueType.INTEGER, context) as ManifestValue.Integer).value

    public fun number(
        name: String,
        context: SettingContext? = null,
    ): BigDecimal = (typed(name, ManifestSetting.ValueType.NUMBER, context) as ManifestValue.Number).value

    public fun string(
        name: String,
        context: SettingContext? = null,
    ): String = (typed(name, ManifestSetting.ValueType.STRING, context) as ManifestValue.Text).value

    /**
     * The value stored at exactly [level], or null when the level has none or the setting's scope does not have it (no
     * fallback, no default): what a settings page shows as "overridden here".
     */
    public fun valueAt(
        name: String,
        level: SettingLevel,
        context: SettingContext? = null,
    ): ManifestValue? {
        val setting = find(name)
        val who = context ?: current()
        if (level !in levels(setting.scope) || !hasOwner(level, who)) return null
        return read(key(setting, level, who))?.let { convert(setting.valueType, it) }
    }

    /**
     * Stores [value] at [level]. The level must be one the setting's scope allows (a `global` setting only at the global
     * level, a `tenant` setting at global and tenant level), a tenant or user level needs the tenant (and the user) in
     * the context, and the value must have the setting's type (an integer is also a number).
     *
     * It does not check who may write the value: the caller authorizes first (the settings module checks the permission
     * of its operation). The checks here are of the request's content, so they answer `400`.
     *
     * @throws ValidationException `400 Eolent.Validation`: the level or the value is not acceptable.
     */
    public fun set(
        name: String,
        level: SettingLevel,
        value: ManifestValue,
        context: SettingContext? = null,
    ) {
        val setting = find(name)
        val who = context ?: current()
        checkLevel(setting, level, who)
        val json =
            toJson(setting.valueType, value)
                ?: throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/value"))
        val key = key(setting, level, who)
        store.set(key, json)
        cache.invalidate(key)
    }

    /** Removes the value at [level], so the next level or the default applies again. The caller authorizes first, as for [set]. */
    public fun remove(
        name: String,
        level: SettingLevel,
        context: SettingContext? = null,
    ) {
        val setting = find(name)
        val who = context ?: current()
        checkLevel(setting, level, who)
        val key = key(setting, level, who)
        store.remove(key)
        cache.invalidate(key)
    }

    private fun typed(
        name: String,
        type: ManifestSetting.ValueType,
        context: SettingContext?,
    ): ManifestValue {
        val setting = find(name)
        require(setting.valueType == type) { "The setting \"$name\" has the value type ${setting.valueType}, not $type." }
        return value(name, context)
    }

    private fun find(name: String): ManifestSetting =
        declared[name] ?: throw IllegalArgumentException("The setting \"$name\" is not declared by any installed module.")

    private fun current(): SettingContext {
        val caller = TenantContext.currentCaller
        val tenantId = TenantContext.currentTenantId
        return SettingContext(tenantId, caller?.id?.takeIf { caller.kind == PrincipalKind.USER && tenantId != null })
    }

    private fun read(key: SettingKey): JsonNode? {
        val now = clock.instant()
        cache.entries[key]?.takeIf { it.expires > now }?.let { return it.value }
        check(!cache.isBackingOff(now)) { "The settings store failed a moment ago; it is not asked again until the back-off has passed." }
        val generation = cache.currentGeneration
        val value =
            try {
                store.get(key)
            } catch (
                @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
            ) {
                // Whatever the store throws counts as a failure that starts the back-off; it is thrown on unchanged.
                if (!options.failureBackoff.isZero) cache.backOff(now + options.failureBackoff)
                throw exception
            }
        // A write that finished while the store was read may have made this value stale: serve it once, do not keep it.
        if (cache.currentGeneration == generation) {
            cache.entries[key] = SettingCache.Entry(now + options.cacheDuration, value)
            if (cache.currentGeneration != generation) cache.entries.remove(key)
            cache.sweepIfDue(now, options.cacheDuration)
        }
        return value
    }
}

private fun levels(scope: ManifestSetting.Scope): List<SettingLevel> =
    when (scope) {
        ManifestSetting.Scope.USER -> listOf(SettingLevel.USER, SettingLevel.TENANT, SettingLevel.GLOBAL)
        ManifestSetting.Scope.TENANT -> listOf(SettingLevel.TENANT, SettingLevel.GLOBAL)
        ManifestSetting.Scope.GLOBAL -> listOf(SettingLevel.GLOBAL)
    }

private fun hasOwner(
    level: SettingLevel,
    who: SettingContext,
): Boolean =
    when (level) {
        SettingLevel.USER -> who.userId != null
        SettingLevel.TENANT -> who.tenantId != null
        SettingLevel.GLOBAL -> true
    }

private fun key(
    setting: ManifestSetting,
    level: SettingLevel,
    who: SettingContext,
): SettingKey =
    when (level) {
        SettingLevel.USER -> SettingKey(setting.name, level, who.tenantId, who.userId)
        SettingLevel.TENANT -> SettingKey(setting.name, level, who.tenantId, null)
        SettingLevel.GLOBAL -> SettingKey(setting.name, level, null, null)
    }

private fun checkLevel(
    setting: ManifestSetting,
    level: SettingLevel,
    who: SettingContext,
) {
    if (level !in levels(setting.scope)) {
        throw ValidationException.of(PlatformErrors.Items.UNKNOWN_VALUE, ProblemLocation.Pointer("/level"))
    }
    if (!hasOwner(level, who)) {
        val missing = if (level == SettingLevel.USER && who.tenantId != null) "/userId" else "/tenantId"
        throw ValidationException.of(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer(missing))
    }
}

private fun convert(
    type: ManifestSetting.ValueType,
    node: JsonNode,
): ManifestValue? =
    when (type) {
        ManifestSetting.ValueType.BOOLEAN -> {
            if (node.isBoolean) ManifestValue.Bool(node.booleanValue()) else null
        }

        ManifestSetting.ValueType.INTEGER -> {
            if (node.isIntegralNumber &&
                node.canConvertToLong()
            ) {
                ManifestValue.Integer(node.longValue())
            } else {
                null
            }
        }

        ManifestSetting.ValueType.NUMBER -> {
            if (node.isNumber) ManifestValue.Number(node.decimalValue()) else null
        }

        ManifestSetting.ValueType.STRING -> {
            if (node.isString) ManifestValue.Text(node.stringValue()) else null
        }
    }

private fun toJson(
    type: ManifestSetting.ValueType,
    value: ManifestValue,
): JsonNode? {
    val nodes = JsonNodeFactory.instance
    return when {
        type == ManifestSetting.ValueType.BOOLEAN && value is ManifestValue.Bool -> {
            nodes.booleanNode(value.value)
        }

        type == ManifestSetting.ValueType.INTEGER && value is ManifestValue.Integer -> {
            nodes.numberNode(value.value)
        }

        type == ManifestSetting.ValueType.NUMBER && value is ManifestValue.Integer -> {
            nodes.numberNode(
                BigDecimal.valueOf(value.value),
            )
        }

        type == ManifestSetting.ValueType.NUMBER && value is ManifestValue.Number -> {
            nodes.numberNode(value.value)
        }

        type == ManifestSetting.ValueType.STRING && value is ManifestValue.Text -> {
            nodes.stringNode(value.value)
        }

        else -> {
            null
        }
    }
}

// The reader has checked the default's type; a whole number default of a number setting reads as a number.
private fun fromDefault(
    type: ManifestSetting.ValueType,
    value: ManifestValue,
): ManifestValue? = toJson(type, value)?.let { convert(type, it) }

private fun typeDefault(type: ManifestSetting.ValueType): ManifestValue =
    when (type) {
        ManifestSetting.ValueType.BOOLEAN -> ManifestValue.Bool(false)
        ManifestSetting.ValueType.INTEGER -> ManifestValue.Integer(0)
        ManifestSetting.ValueType.NUMBER -> ManifestValue.Number(BigDecimal.ZERO)
        ManifestSetting.ValueType.STRING -> ManifestValue.Text("")
    }
