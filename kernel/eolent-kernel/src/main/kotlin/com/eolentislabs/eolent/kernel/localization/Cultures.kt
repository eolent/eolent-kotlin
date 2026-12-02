package com.eolentislabs.eolent.kernel.localization

/** BCP 47 cultures and the choice of a request's culture (hub `spec/localization.md` sections 2 and 5). */
public object Cultures {
    private const val MAX_TAG_LENGTH = 35
    private val LANGUAGE = 2..3
    private val SUBTAG = 1..8

    /** True for a well-formed tag: a language of 2 or 3 letters, then subtags of 1 to 8 letters or digits. */
    public fun isValidTag(tag: String?): Boolean {
        if (tag.isNullOrEmpty() || tag.length > MAX_TAG_LENGTH) return false
        val parts = tag.split('-')
        return parts[0].length in LANGUAGE &&
            parts[0].all { it.isAsciiLetter() } &&
            parts.drop(1).all { part -> part.length in SUBTAG && part.all { it.isAsciiLetter() || it in '0'..'9' } }
    }

    /** The tag, then the tag with its last subtag removed, down to the language: `zh-Hant-TW`, `zh-Hant`, `zh`. */
    public fun withParents(tag: String): List<String> =
        generateSequence(tag) { current -> current.lastIndexOf('-').takeIf { it > 0 }?.let { current.substring(0, it) } }.toList()

    /**
     * The culture of [available] that equals [tag] or its closest parent, compared without case, in the spelling of
     * [available]; null when none does.
     */
    public fun match(
        tag: String,
        available: Collection<String>,
    ): String? = withParents(tag).firstNotNullOfOrNull { candidate -> available.firstOrNull { it.equals(candidate, ignoreCase = true) } }

    /**
     * The first culture of the `Accept-Language` header [acceptLanguage], by quality (in header order for equal quality),
     * that one of [available] matches; null when none does. The other listed cultures are not used for fallback.
     */
    public fun choose(
        acceptLanguage: String?,
        available: Collection<String>,
    ): String? = parse(acceptLanguage).firstNotNullOfOrNull { match(it, available) }

    /** The tags of an `Accept-Language` header by quality; `*`, quality 0 and tags that are not well formed are left out. */
    internal fun parse(header: String?): List<String> {
        if (header.isNullOrBlank()) return emptyList()
        return header
            .split(',')
            .mapNotNull { entry ->
                val pieces = entry.split(';').map { it.trim() }
                val quality =
                    pieces
                        .drop(1)
                        .lastOrNull { it.startsWith("q=", ignoreCase = true) }
                        ?.substring(2)
                        ?.toDoubleOrNull() ?: 1.0
                pieces[0].takeIf { it != "*" && quality > 0 && isValidTag(it) }?.let { it to quality }
            }.sortedByDescending { it.second } // stable: equal qualities keep the header order
            .map { it.first }
    }

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
}
