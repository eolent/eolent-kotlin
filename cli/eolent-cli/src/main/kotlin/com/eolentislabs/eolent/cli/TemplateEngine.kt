package com.eolentislabs.eolent.cli

/**
 * The placeholder engine of the templates: `{{Name}}` is replaced by a value, `{{#Flag}}...{{/Flag}}` is kept
 * only when the flag is on and `{{^Flag}}...{{/Flag}}` only when it is off. Blocks do not nest. Nothing else is logic:
 * a template stays readable as the file it produces. An unknown name or an unclosed block is an error, so a template
 * and its generator cannot drift apart silently.
 */
class TemplateEngine(
    private val values: Map<String, String>,
    private val flags: Set<String> = emptySet(),
) {
    fun render(template: String): String {
        val withBlocks = block.replace(template) { match -> keepOrDrop(match) }
        check(!withBlocks.contains("{{#") && !withBlocks.contains("{{^") && !withBlocks.contains("{{/")) {
            "A block is not closed, or blocks are nested: ${withBlocks.substringAfter("{{").take(CONTEXT)}"
        }
        return placeholder.replace(withBlocks) { match ->
            val name = match.groupValues[1]
            values[name] ?: error("No value for {{$name}}")
        }
    }

    private fun keepOrDrop(match: MatchResult): String {
        val (kind, name, body, closing) = match.destructured
        check(name == closing) { "The block {{$kind$name}} is closed by {{/$closing}}" }
        val on = name in flags
        return if ((kind == "#") == on) body else ""
    }

    private companion object {
        const val CONTEXT = 40
        val block = Regex("""\{\{([#^])([A-Za-z][A-Za-z0-9]*)}}(.*?)\{\{/([A-Za-z][A-Za-z0-9]*)}}""", RegexOption.DOT_MATCHES_ALL)
        val placeholder = Regex("""\{\{([A-Za-z][A-Za-z0-9]*)}}""")
    }
}
