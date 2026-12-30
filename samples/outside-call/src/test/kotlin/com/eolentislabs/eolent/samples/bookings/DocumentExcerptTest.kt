package com.eolentislabs.eolent.samples.bookings

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Code shown in a page is code that is compiled and tested. A fenced block that follows `<!-- excerpt: file name -->` is
 * the text of that file between the lines `// docs: begin name` and `// docs: end name`; this test fails when they
 * differ, and when something marked is not shown.
 */
class DocumentExcerptTest {
    // Gradle runs a project's tests in its folder.
    private val root = File("../..").canonicalFile
    private val code = "samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings"

    @Test
    fun `the page shows its code as it is`() {
        val page = root.resolve("docs/integrations.md").readText().replace("\r\n", "\n")
        val block = Regex("<!-- excerpt: (\\S+) (\\S+) -->\n```kotlin\n(.*?)\n```\n", RegexOption.DOT_MATCHES_ALL)
        val shown =
            block
                .findAll(page)
                .map { match ->
                    val (file, name, text) = match.destructured
                    assertEquals(excerpt(root.resolve(file), name), text.trimEnd('\n'), "$file $name")
                    "$file $name"
                }.toList()
        val marked =
            root.resolve(code).listFiles()!!.flatMap { file ->
                Regex("// docs: begin (\\S+)").findAll(file.readText()).map { "$code/${file.name} ${it.groupValues[1]}" }.toList()
            }
        assertTrue(shown.isNotEmpty())
        assertEquals(marked.sorted(), shown.sorted())
    }

    // The lines between the two markers, without their common indentation and without blank lines at either end.
    private fun excerpt(
        file: File,
        name: String,
    ): String {
        val lines = file.readLines()
        val begin = lines.indexOfFirst { it.trim() == "// docs: begin $name" }
        val end = lines.indexOfFirst { it.trim() == "// docs: end $name" }
        assertTrue(begin >= 0 && end > begin, "$file has no excerpt $name")
        return lines
            .subList(begin + 1, end)
            .joinToString("\n")
            .trimIndent()
            .trim('\n')
    }
}
