package com.eolentislabs.eolent.load

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.UUID

@Suppress("FunctionNaming")
class LoadPlanUniqueTest {
    private enum class Stage { Open, Done }

    @Test
    fun `a value of the old data and of a record have one form`() {
        val moment = Instant.parse("2024-03-05T10:30:00Z")
        val id = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")
        listOf(
            Triple("true", true, Boolean::class.java),
            Triple(moment, OffsetDateTime.parse("2024-03-05T12:30:00+02:00"), OffsetDateTime::class.java),
            Triple(moment, LocalDateTime.parse("2024-03-05T10:30:00"), LocalDateTime::class.java),
            Triple("2024-03-05T10:30:00Z", moment, Instant::class.java),
            Triple("2024-03-05", LocalDate.parse("2024-03-05"), LocalDate::class.java),
            Triple("done", Stage.Done, Stage::class.java),
            Triple("1.5", BigDecimal("1.50"), BigDecimal::class.java),
            Triple(7, 7L, Long::class.java),
            Triple(0.1, 0.1f, Float::class.java),
            Triple(id.toString().uppercase(), id, UUID::class.java),
            Triple(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3), ByteArray::class.java),
        ).forEach { (old, held, type) ->
            assertThat(PlanUnique.canonical(old, type)).`as`("$old").isEqualTo(PlanUnique.canonical(held, type))
        }
        assertThat(PlanUnique.canonical("007", String::class.java)).isEqualTo("007")
        // To an index these are two values.
        assertThat(PlanUnique.canonical(" text ", String::class.java)).isEqualTo(" text ")
    }

    @Test
    fun `only a condition of not null and not deleted is understood`() {
        mapOf(
            "" to false,
            "(code IS NOT NULL)" to false,
            "((code IS NOT NULL) AND (name IS NOT NULL))" to false,
            "(NOT is_deleted)" to true,
            "(is_deleted = false)" to true,
            "((is_deleted = false) AND (code IS NOT NULL))" to true,
        ).forEach { (condition, leftOut) ->
            assertThat(LoadIndexes.deletedLeftOut(condition)).`as`(condition).isEqualTo(leftOut)
        }
        listOf(
            "((code IS NOT NULL) AND ((kind)::text = 'main'::text))",
            "((code IS NOT NULL) OR (name IS NOT NULL))",
            "is_deleted",
            "(code IS NULL)",
            "(NOT is_archived)",
        ).forEach { assertThat(LoadIndexes.deletedLeftOut(it)).`as`(it).isNull() }
    }

    @Test
    fun `a rule leaves deleted records out when every index of its fields does`() {
        val cases =
            listOf(listOf(true) to true, listOf(false) to false, listOf(true, false) to false, listOf(false, true) to false)
        cases.forEach { (indexes, leftOut) ->
            val declared = LoadUniqueRule(listOf("code"), "Sales.Customers.CodeTaken")
            val rules = mutableListOf(declared)

            val liveOnly = PlanUnique.add(rules, indexes.map { listOf("code") to it })

            assertThat(rules).containsExactly(declared)
            assertThat(declared in liveOnly).`as`("$indexes").isEqualTo(leftOut)
        }
    }

    @Test
    fun `the name of a collation says whether accents count`() {
        listOf("0900_ai_ci", "general_ci", "unicode_ci", "unicode_520_ci").forEach {
            assertThat(LoadIndexes.ignoresAccents("utf8mb4_$it")).`as`(it).isTrue()
        }
        listOf("0900_as_ci", "0900_as_cs", "0900_bin", "bin", "general_cs", "czech_ci").forEach {
            assertThat(LoadIndexes.ignoresAccents("utf8mb4_$it")).`as`(it).isFalse()
        }
    }

    @Test
    fun `a quoted name of a table keeps its case`() {
        assertThat(LoadIndexes.tableName("shop.\"SalesTag\"", mysql = false)).isEqualTo("SalesTag")
        assertThat(LoadIndexes.tableName("SalesTag", mysql = false)).isEqualTo("salestag")
        assertThat(LoadIndexes.tableName("`SalesTag`", mysql = true)).isEqualTo("SalesTag")
        assertThat(LoadIndexes.tableName("SalesTag", mysql = true)).isEqualTo("SalesTag")
    }
}
