package com.eolentislabs.eolent.data

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Hub rule ADR-0039-R1: no code switches the soft delete filter off except [SoftDeleteViews]. A source scan of every
 * production Kotlin file of the repository, so a new caller is found here and not in a review.
 */
class SoftDeleteRuleTest {
    @Test
    fun `only SoftDeleteViews disables a filter`() {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.exists(it.resolve("settings.gradle.kts")) }
        val offenders =
            Files
                .walk(root)
                .use { paths ->
                    paths
                        .filter { it.extension == "kt" && "/src/main/" in it.toString() && "/build/" !in it.toString() }
                        .filter { it.name != "SoftDeleteViews.kt" }
                        .filter { path -> Files.readAllLines(path).any { "disableFilter(" in it } }
                        .map { root.relativize(it).toString() }
                        .toList()
                }
        assertEquals(emptyList(), offenders, "disableFilter is called only by SoftDeleteViews (ADR-0039-R1)")
        assertTrue(Files.exists(root.resolve("kernel/eolent-kernel-data/src/main/kotlin/com/eolentislabs/eolent/data/SoftDeleteViews.kt")))
    }
}
