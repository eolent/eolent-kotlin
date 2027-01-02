package com.eolentislabs.eolent.kernel.settings

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.localization.ContentLanguages
import com.eolentislabs.eolent.kernel.manifest.ManifestSetting
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.secrets.SecretProtector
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
    /** Encrypts and decrypts secret settings; without it a secret can be neither written nor read. */
    private val secrets: SecretProtector? = null,
) {
    /**
     * Called after a value was written or removed, with the action that drops it from the cache once more. A write inside
     * a transaction is not visible to other readers until the commit, so one of them can cache the old value again in
     * between: the data layer runs the action after the transaction.
     */
    public var afterWrite: (again: () -> Unit) -> Unit = {}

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
            read(key(setting, level, who))?.let { decode(setting, it) }?.let { return it }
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
        return read(key(setting, level, who))?.let { decode(setting, it) }
    }

    /**
     * The stored JSON at exactly [level], read from the store and never from the cache, or null when the level has none:
     * what a change replaces, for its audit entry. A cached value can be older than the row (another instance wrote it),
     * and it need not have the setting's type. A secret is returned protected. Who may read it is for the caller to check.
     */
    public fun storedAt(
        name: String,
        level: SettingLevel,
        context: SettingContext? = null,
    ): JsonNode? {
        val setting = find(name)
        val who = context ?: current()
        if (level !in levels(setting.scope) || !hasOwner(level, who)) return null
        return store.entry(key(setting, level, who))?.value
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
        if (name == ContentLanguages.SETTING && value is ManifestValue.Text && ContentLanguages.parse(value.value) == null) {
            throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/value"))
        }
        val json =
            encode(setting, value)
                ?: throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/value"))
        val key = key(setting, level, who)
        store.set(key, json)
        forget(key)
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
        forget(key)
    }

    /**
     * The plain value of the secret setting [name] that applies (tenant, then global), or null when none is set: what a
     * module's code sends to an outside service. Never log it.
     */
    public fun secret(
        name: String,
        context: SettingContext? = null,
    ): String? {
        val setting = find(name)
        require(setting.valueType == ManifestSetting.ValueType.SECRET) { "The setting \"$name\" is not a secret setting." }
        val who = context ?: current()
        for (level in levels(setting.scope)) {
            if (!hasOwner(level, who)) continue
            read(key(setting, level, who))?.let { decode(setting, it) }?.let { return (it as ManifestValue.Text).value }
        }
        return null
    }

    /** Whether a value is stored at exactly [level], and when it last changed: what the API shows of a secret. */
    public fun state(
        name: String,
        level: SettingLevel,
        context: SettingContext? = null,
    ): SettingState {
        val setting = find(name)
        val who = context ?: current()
        if (level !in levels(setting.scope) || !hasOwner(level, who)) return SettingState(false, null)
        val entry = store.entry(key(setting, level, who)) ?: return SettingState(false, null)
        return SettingState(true, entry.updatedAt)
    }

    /**
     * Writes [name]'s value at [key] again with the current key when it was protected with an older one, unless it changed
     * meanwhile. Returns true when it wrote it. The re-encryption jobs call it for every stored secret.
     */
    public fun reencrypt(
        name: String,
        key: SettingKey,
        stored: JsonNode,
    ): Boolean {
        val setting = find(name)
        val protector = secrets ?: return false
        if (setting.valueType != ManifestSetting.ValueType.SECRET || !stored.isString) return false
        if (!protector.needsReencryption(stored.stringValue())) return false
        val again = JsonNodeFactory.instance.stringNode(protector.protect(name, protector.unprotect(name, stored.stringValue())))
        val replaced = store.replace(key, stored, again)
        if (replaced) cache.invalidate(key)
        return replaced
    }

    /** The names of the declared secret settings. */
    public val secretNames: List<String> get() = declared.values.filter { it.valueType == ManifestSetting.ValueType.SECRET }.map { it.name }

    private fun forget(key: SettingKey) {
        cache.invalidate(key)
        afterWrite { cache.invalidate(key) }
    }

    private fun decode(
        setting: ManifestSetting,
        node: JsonNode,
    ): ManifestValue? {
        if (setting.valueType != ManifestSetting.ValueType.SECRET) return convert(setting.valueType, node)
        if (!node.isString) return null
        return ManifestValue.Text(protector(setting).unprotect(setting.name, node.stringValue()))
    }

    // A secret is protected before the store sees it; an empty one is refused (spec/settings.md section 2).
    private fun encode(
        setting: ManifestSetting,
        value: ManifestValue,
    ): JsonNode? {
        if (setting.valueType != ManifestSetting.ValueType.SECRET) return toJson(setting.valueType, value)
        val text = (value as? ManifestValue.Text)?.value?.takeIf { it.isNotEmpty() } ?: return null
        return JsonNodeFactory.instance.stringNode(protector(setting).protect(setting.name, text))
    }

    private fun protector(setting: ManifestSetting): SecretProtector =
        checkNotNull(secrets) {
            "The secret setting \"${setting.name}\" needs the deployment's key ring: configure eolent.secrets (docs/configuration.md)."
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

        // A secret's stored form is protected text; Settings decodes it, never this function.
        ManifestSetting.ValueType.STRING, ManifestSetting.ValueType.SECRET -> {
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

        (type == ManifestSetting.ValueType.STRING || type == ManifestSetting.ValueType.SECRET) && value is ManifestValue.Text -> {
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
        ManifestSetting.ValueType.STRING, ManifestSetting.ValueType.SECRET -> ManifestValue.Text("")
    }
