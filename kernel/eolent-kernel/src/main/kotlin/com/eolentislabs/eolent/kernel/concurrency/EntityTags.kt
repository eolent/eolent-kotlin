package com.eolentislabs.eolent.kernel.concurrency

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException

/**
 * An entity with optimistic concurrency (hub `spec/api-conventions.md` section 7). The data layer gives [version] a new
 * value whenever the row is added or changed and uses it as the concurrency token, so a change made against a stale copy
 * fails instead of overwriting a newer one. The API exposes it as the `version` property and as the strong `ETag`. Module
 * code never sets it.
 */
public interface Versioned {
    public val version: String
}

/** The `version` values, `ETag` and `If-Match` headers of hub `spec/api-conventions.md` section 7 (RFC 9110). */
public object EntityTags {
    /** A version is a non-empty string of visible ASCII (`0x21` to `0x7E`) other than the double quote. */
    public fun isValidVersion(version: String): Boolean = version.isNotEmpty() && version.all { it in '!'..'~' && it != '"' }

    /** The strong `ETag` header of [version]: `"<version>"`. */
    public fun etag(version: String): String {
        require(isValidVersion(version)) { "\"$version\" is not a version: visible ASCII other than the double quote." }
        return "\"$version\""
    }

    /**
     * Checks the `If-Match` header of a `PATCH`, `DELETE` or `PUT` on a resource whose current version is [current]. It
     * passes when the header is `*` or lists [current] as a strong entity tag; a weak tag (`W/"..."`) never matches,
     * because `If-Match` compares strongly.
     *
     * @throws PlatformException `428 Eolent.PreconditionRequired` when [ifMatch] is null or blank, and
     *   `412 Eolent.PreconditionFailed` when it does not match, including a header that is not a list of entity tags.
     */
    public fun checkIfMatch(
        ifMatch: String?,
        current: String,
    ) {
        if (ifMatch.isNullOrBlank()) {
            throw PlatformException(
                PlatformErrors.PRECONDITION_REQUIRED,
                "This change needs an If-Match header with the resource's version.",
            )
        }
        if (!matches(ifMatch, current)) {
            throw PlatformException(PlatformErrors.PRECONDITION_FAILED, "The resource was changed since the version in If-Match.")
        }
    }

    /** True when the `If-Match` header [ifMatch] is `*` or lists [current] as a strong entity tag. */
    public fun matches(
        ifMatch: String,
        current: String,
    ): Boolean {
        val header = ifMatch.trim()
        if (header == "*") return true
        val tags = parse(header) ?: return false
        return tags.any { (weak, value) -> !weak && value == current }
    }

    // RFC 9110 section 8.8.3: entity-tag = [ "W/" ] DQUOTE *etagc DQUOTE, etagc = %x21 / %x23-7E / obs-text, in a
    // comma-separated list whose empty elements are allowed.
    private const val TAG = """(W/)?"([!#-~\u0080-\uFFFF]*)""""
    private val TAG_PATTERN = Regex(TAG)
    private val LIST_PATTERN = Regex("""[\s,]*$TAG(\s*,[\s,]*(?:$TAG)?)*\s*""")

    private fun parse(header: String): List<Pair<Boolean, String>>? {
        if (!LIST_PATTERN.matches(header)) return null
        return TAG_PATTERN.findAll(header).map { (it.groupValues[1].isNotEmpty()) to it.groupValues[2] }.toList()
    }
}
