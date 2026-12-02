package com.eolentislabs.eolent.kernel.versioning

/**
 * A Semantic Versioning 2.0.0 version, the `version` of a module manifest (hub ADR 0004). Ordered by SemVer precedence:
 * build metadata is kept but ignored when comparing, and a pre-release is below its release.
 */
public class SemanticVersion private constructor(
    public val major: Long,
    public val minor: Long,
    public val patch: Long,
    /** The dot-separated pre-release identifiers; empty for a release. */
    public val preRelease: List<String>,
    /** The build metadata after `+`, or null. */
    public val build: String?,
) : Comparable<SemanticVersion> {
    public val isPreRelease: Boolean get() = preRelease.isNotEmpty()

    override fun compareTo(other: SemanticVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
            .takeIf { it != 0 }
            ?: comparePreRelease(preRelease, other.preRelease)

    /** Equal by precedence: build metadata does not count, as in SemVer section 10. */
    override fun equals(other: Any?): Boolean = other is SemanticVersion && compareTo(other) == 0

    override fun hashCode(): Int = listOf(major, minor, patch, preRelease).hashCode()

    override fun toString(): String =
        buildString {
            append(major)
                .append('.')
                .append(minor)
                .append('.')
                .append(patch)
            if (preRelease.isNotEmpty()) append('-').append(preRelease.joinToString("."))
            if (build != null) append('+').append(build)
        }

    public companion object {
        private val PATTERN =
            Regex(
                """^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)""" +
                    """(?:-((?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*)(?:\.(?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*))*))?""" +
                    """(?:\+([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?$""",
            )
        private val NUMERIC = Regex("^\\d+$")

        /** The version in [text], or null when it is not a SemVer 2.0.0 version (or a number does not fit a Long). */
        public fun parseOrNull(text: String): SemanticVersion? {
            val match = PATTERN.matchEntire(text) ?: return null
            val (major, minor, patch, pre, build) = match.destructured
            return SemanticVersion(
                major.toLongOrNull() ?: return null,
                minor.toLongOrNull() ?: return null,
                patch.toLongOrNull() ?: return null,
                if (pre.isEmpty()) emptyList() else pre.split('.'),
                build.ifEmpty { null },
            )
        }

        public fun parse(text: String): SemanticVersion =
            parseOrNull(text) ?: throw IllegalArgumentException("'$text' is not a Semantic Versioning 2.0.0 version.")

        // SemVer section 11: a release is above any of its pre-releases; identifiers compare one by one, numbers
        // numerically and below text, and a shorter list that is a prefix of a longer one is lower.
        private fun comparePreRelease(
            left: List<String>,
            right: List<String>,
        ): Int {
            if (left.isEmpty() || right.isEmpty()) return right.size.compareTo(0) - left.size.compareTo(0)
            for (index in 0 until minOf(left.size, right.size)) {
                val result = compareIdentifier(left[index], right[index])
                if (result != 0) return result
            }
            return left.size.compareTo(right.size)
        }

        private fun compareIdentifier(
            left: String,
            right: String,
        ): Int {
            val leftNumeric = NUMERIC.matches(left)
            val rightNumeric = NUMERIC.matches(right)
            return when {
                leftNumeric && rightNumeric -> left.length.compareTo(right.length).takeIf { it != 0 } ?: left.compareTo(right)
                leftNumeric -> -1
                rightNumeric -> 1
                else -> left.compareTo(right)
            }
        }
    }
}
