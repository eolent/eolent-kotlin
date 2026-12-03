package com.eolentislabs.eolent.localization.application

import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.LocalizationContext
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.localization.contracts.LocalizationResources
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** The messages for a culture and a hash of their content, which the HTTP layer turns into an `ETag`. */
public data class LocalizationResourcesResult(
    val resources: LocalizationResources,
    /** A hash of the culture and every key and text: equal for equal content, whatever installed it. */
    val contentHash: String,
)

/**
 * Resolves a culture and gives the messages of every installed module for it (hub `spec/localization.md` section 6):
 * the culture resolves to messages of that culture, else of its parent tags, else the deployment's default culture,
 * else `en`; when the setting store cannot be read, the deployment default is `en`. The tenant is not used, and
 * `Accept-Language` is not read: the caller names the culture. The catalog never changes after startup, so an answer is
 * kept while the deployment default is the same.
 */
public class LocalizationResourcesService(
    private val localizer: MessageLocalizer,
    private val defaults: DefaultCultures,
) {
    private val cache = ConcurrentHashMap<Pair<String, String>, LocalizationResourcesResult>()

    /**
     * The messages for [culture].
     *
     * @throws com.eolentislabs.eolent.kernel.errors.ValidationException `400 Eolent.Validation` with an invalid item for
     *   the path parameter `culture`: the value is not a BCP 47 tag.
     */
    public fun get(culture: String): LocalizationResourcesResult {
        val deploymentDefault = deploymentDefault()
        val (resolved, messages) = localizer.all(culture, deploymentDefault)
        // The keys are a culture the catalog has messages for and the deployment default, so the entries are few; the
        // cap only guards against a pathological history of the setting.
        if (cache.size >= MAX_ENTRIES) cache.clear()
        return cache.computeIfAbsent(resolved to deploymentDefault) {
            LocalizationResourcesResult(LocalizationResources(resolved, messages), hash(resolved, messages))
        }
    }

    // A public answer survives an outage of the setting store: the deployment default is then en, as where no setting
    // exists (section 5), like the problem responses do.
    @Suppress("TooGenericExceptionCaught")
    private fun deploymentDefault(): String =
        try {
            defaults.deploymentDefault()
        } catch (failure: RuntimeException) {
            log.log(System.Logger.Level.WARNING, "The default culture could not be read; en is used", failure)
            LocalizationContext.ENGLISH
        }

    private fun hash(
        culture: String,
        messages: Map<String, String>,
    ): String {
        // Length-prefixed, so no key or text can be made to look like another pair.
        val text = StringBuilder(culture).append('\n')
        messages.toSortedMap().forEach { (key, value) ->
            text
                .append(key.length)
                .append(':')
                .append(key)
                .append(value.length)
                .append(':')
                .append(value)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toString().toByteArray(Charsets.UTF_8))
        return digest.toHexString().take(HASH_LENGTH)
    }

    private val log: System.Logger = System.getLogger(LocalizationResourcesService::class.java.name)

    private companion object {
        const val MAX_ENTRIES = 256
        const val HASH_LENGTH = 32
    }
}
