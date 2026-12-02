package com.eolentislabs.eolent.kernel.versioning

/**
 * A version range as a manifest dependency writes it, for example `>=1.0.0 <2.0.0`. Comparators separated by spaces
 * must all hold; alternatives are separated by `||`. A comparator is `>=`, `>`, `<=`, `<` or `=` (or nothing, meaning
 * `=`) followed by a version. Matching is plain SemVer precedence, as in eolent-dotnet, with no special rule for
 * pre-releases: `1.5.0-beta.1` and `2.0.0-rc.1` are inside `>=1.0.0 <2.0.0`, because both sort between the bounds.
 * `0.1.0-alpha.1` is below `>=0.1.0`, though, so a range that should accept the pre-releases of its lower bound names
 * one, as in `>=0.1.0-alpha.0 <1.0.0`; [hasPreReleaseBound] lets an error message suggest that.
 */
public class VersionRange private constructor(
    private val text: String,
    private val alternatives: List<List<Comparator>>,
) {
    /**
     * True when a comparator names a pre-release. Matching does not use it; it tells an error message whether to
     * suggest a pre-release lower bound for a pre-release that sorts below the range.
     */
    public val hasPreReleaseBound: Boolean get() = alternatives.any { set -> set.any { it.version.isPreRelease } }

    public fun isSatisfiedBy(version: SemanticVersion): Boolean = alternatives.any { set -> set.all { it.matches(version) } }

    override fun toString(): String = text

    private enum class Operator(
        val symbol: String,
    ) {
        // Longest symbols first, so `>=` is not read as `>` followed by `=1.0.0`.
        GREATER_OR_EQUAL(">="),
        LESS_OR_EQUAL("<="),
        GREATER(">"),
        LESS("<"),
        EQUAL("="),
    }

    private class Comparator(
        val operator: Operator,
        val version: SemanticVersion,
    ) {
        fun matches(candidate: SemanticVersion): Boolean {
            val comparison = candidate.compareTo(version)
            return when (operator) {
                Operator.GREATER_OR_EQUAL -> comparison >= 0
                Operator.LESS_OR_EQUAL -> comparison <= 0
                Operator.GREATER -> comparison > 0
                Operator.LESS -> comparison < 0
                Operator.EQUAL -> comparison == 0
            }
        }
    }

    public companion object {
        private val WHITESPACE = Regex("\\s+")

        /** The range in [text], or null when it is not one. */
        public fun parseOrNull(text: String): VersionRange? {
            val alternatives =
                text.split("||").map { alternative ->
                    val parts = alternative.trim().split(WHITESPACE).filter { it.isNotEmpty() }
                    if (parts.isEmpty()) return null
                    parts.map { parseComparator(it) ?: return null }
                }
            return VersionRange(text, alternatives)
        }

        public fun parse(text: String): VersionRange =
            parseOrNull(text) ?: throw IllegalArgumentException("'$text' is not a version range.")

        private fun parseComparator(part: String): Comparator? {
            val operator = Operator.entries.firstOrNull { part.startsWith(it.symbol) }
            val version = SemanticVersion.parseOrNull(part.removePrefix(operator?.symbol ?: "")) ?: return null
            return Comparator(operator ?: Operator.EQUAL, version)
        }
    }
}
