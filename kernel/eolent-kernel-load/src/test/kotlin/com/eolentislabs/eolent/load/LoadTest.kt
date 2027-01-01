package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.core.json.JsonReadFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** What a load does before it reads a row: the pinned values, the key, the mapping and the plan. The mappings are written out, one case on a line. */
@Suppress("FunctionNaming", "MaxLineLength")
class LoadTest {
    class Item(
        val name: String,
        val count: Int? = null,
        val details: JsonField? = null,
    )

    @Test
    fun `a cell held back from a spreadsheet is read back as it was`() {
        val cells =
            mapOf("plain" to "plain", "'quoted" to "'quoted", "=1+1" to "'=1+1", "'=1+1" to "''=1+1", "'" to "'")
        cells.forEach { (value, written) ->
            assertThat(LoadCsv.guard(value)).isEqualTo(written)
            assertThat(LoadCsv.unguard(written)).isEqualTo(value)
        }
    }

    @Test
    fun `the pinned vectors of the specification hold`() {
        val root = JsonMapper().readTree(resource("hub-spec/load-vectors.json"))
        val key = LoadKey.fromBase64(root.get("loadKey").asString())
        assertThat(key.fingerprint).isEqualTo(root.get("fingerprint").asString())
        val tenant = UUID.fromString(root.get("tenantId").asString())
        val records = root.get("records").values().toList()
        assertThat(records).isNotEmpty()
        for (record in records) {
            val values = record.get("key").values().map { it.asString() }
            val legacyId = LegacyIds.of(record.get("source").asString(), record.get("name").asString(), values).value
            assertThat(legacyId).isEqualTo(record.get("legacyId").asString())
            assertThat(key.idOf(tenant, record.get("entity").asString(), legacyId).toString()).isEqualTo(record.get("id").asString())
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["SECRET", "not base64 SECRET!", "U0VDUkVU"])
    fun `a key that is too short or not base64 is refused without being repeated`(text: String?) {
        assertThatThrownBy { LoadKey.fromBase64(text) }
            .isInstanceOf(LoadRefusedException::class.java)
            .hasMessageContaining("EOLENT_LOAD_KEY")
            .satisfies({ assertThat(it.stackTraceToString()).doesNotContain("SECRET", "U0VD") })
    }

    @ParameterizedTest
    @ValueSource(strings = ["minimal", "invoices"])
    fun `the valid examples of the specification are read`(name: String) {
        assertThat(LoadMapping.parse(resource("hub-spec/load-examples/valid/$name.json")).entries).isNotEmpty()
    }

    @ParameterizedTest
    @CsvSource("plain, plain", "\"'quoted\", \"'quoted\"", "=1+1, \"'=1+1\"", "\"'=1+1\", \"''=1+1\"", "\"'\", \"'\"", quoteCharacter = '"')
    fun `a cell held back from a spreadsheet is read back as it was`(
        value: String,
        written: String,
    ) {
        assertThat(LoadCsv.guard(value)).isEqualTo(written)
        assertThat(LoadCsv.unguard(written)).isEqualTo(value)
    }

    @ParameterizedTest
    @ValueSource(strings = ["[]", """[{ "field": "name", "compare": "lowercase" }]"""])
    fun `a merge rule that compares nothing or in an unknown way is refused`(by: String) {
        val json = JsonMapper.builder().enable(JsonReadFeature.ALLOW_JAVA_COMMENTS).build()
        val mapping = json.readTree(resource("hub-spec/load-examples/valid/invoices.json")) as ObjectNode
        (mapping.get("merge").get(0) as ObjectNode).set("by", json.readTree(by))

        assertThatThrownBy { LoadMapping.parse(mapping.toString()) }
            .isInstanceOf(LoadRefusedException::class.java)
            .hasMessageContaining("/merge/0/by")
    }

    @Test
    fun `every invalid example of the specification is refused`() {
        val folder = java.io.File(checkNotNull(javaClass.classLoader.getResource("hub-spec/load-examples/invalid")).toURI())
        val files = checkNotNull(folder.listFiles())

        assertThat(files).hasSize(9)
        for (file in files) {
            assertThatThrownBy { LoadMapping.parse(file.readText()) }.describedAs(file.name).isInstanceOf(LoadRefusedException::class.java)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "password, true",
        "password_hash, false",
        "user_Password, true",
        "client-secret, true",
        "RefreshToken, true",
        "API_KEY, true",
        "private-key, true",
        "secretary, false",
        "key, false",
    )
    fun `columns are secret by the end of their name`(
        column: String,
        secret: Boolean,
    ) {
        assertThat(LoadPlan.isSecretName(column)).isEqualTo(secret)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = [
            """"name": { "column": "title" }|"target": "Shop.Other", "from": "items", "key": ["id"]|``|no writer""",
            """"name": { "column": "title" }|"target": "Shop.Rate", "from": "items", "key": ["id"]|``|not tenant-scoped""",
            """"name": { "column": "title" }|"target": "Shop.Item", "from": "a_table_with_a_very_long_name_indeed", "key": ["id"]|``|shorter alias""",
            """"name": { "column": "title" }|"target": "Shop.Item", "from": "items", "key": ["api_key"]|``|secret""",
            """"name": { "column": "pin" }|``|, "secretColumns": ["items.pin"]|secret""",
            """"name": { "column": "other.title" }|``|``|does not read""",
            """"name": { "column": "title" }, "colour": { "column": "c" }|``|``|not a field""",
            """"count": { "column": "n" }|``|``|name""",
            """"name": { "column": "a", "round": true }|``|``|"round" is for a decimal field""",
            """"name": { "user": "a" }|``|``|needs the "users" part""",
        ],
    )
    fun `a mapping that does not fit the application is refused before anything is read`(
        fields: String,
        entry: String,
        rest: String,
        problem: String,
    ) {
        assertThatThrownBy { plan(fields, entry.ifEmpty { ENTRY }, rest) }
            .isInstanceOf(LoadRefusedException::class.java)
            .hasMessageContaining(problem)
    }

    @ParameterizedTest
    @CsvSource("'  Novák  ', Novák", "Jana, Jana")
    fun `text is trimmed`(
        old: String,
        expected: String,
    ) {
        assertThat(prepare(NAME, 1, old).values["name"]).isEqualTo(expected)
    }

    @ParameterizedTest
    @CsvSource("'', false, ", "'   ', false, ", "'   ', true, ''")
    fun `a text that is empty is no value unless the mapping keeps it`(
        old: String,
        keep: Boolean,
        expected: String?,
    ) {
        val rule = if (keep) ", \"keepEmpty\": true" else ""
        assertThat(prepare("\"name\": { \"column\": \"title\"$rule }", 1, old).values["name"]).isEqualTo(expected)
    }

    @Test
    fun `an optional value that is empty changes no hash`() {
        val without = prepare(NAME, 1, "x")
        val with = prepare("$NAME, \"count\": { \"column\": \"n\" }", 1, "  ", "x")

        assertThat(with.hash).isEqualTo(without.hash).isNotEqualTo(prepare(NAME, 1, "y").hash)
    }

    @Test
    fun `a transform that answers no value leaves the field empty`() {
        val transforms = listOf(LoadTransform("drop") { null })
        val plan = plan("""$NAME, "count": { "column": "n", "transform": "drop" }""", transforms = transforms)

        val row = LoadValues.prepare(plan, "old", plan.entries[0], listOf<Any?>(1, "7", "x"))

        assertThat(row.rejection).isNull()
        assertThat(row.values["count"]).isNull()
    }

    @ParameterizedTest
    @CsvSource("5.00, true", "5.5, false", "five, false")
    fun `a whole number is read exactly or the row is rejected`(
        old: String,
        accepted: Boolean,
    ) {
        assertThat(prepare("$NAME, \"count\": { \"column\": \"n\" }", 1, old, "x").rejection == null).isEqualTo(accepted)
    }

    @ParameterizedTest
    @CsvSource(
        // In summer and in winter.
        "2024-07-01T12:00:00, 2024-07-01T10:00:00Z",
        "2024-01-01T12:00:00, 2024-01-01T11:00:00Z",
        // A time that does not exist is moved forward by the gap; one that exists twice is the earlier.
        "2024-03-31T02:30:00, 2024-03-31T01:30:00Z",
        "2024-10-27T02:30:00, 2024-10-27T00:30:00Z",
        "2024-07-01T12:00:00+05:00, 2024-07-01T07:00:00Z",
    )
    fun `a moment without a zone is read in the zone of the mapping`(
        old: String,
        expected: String,
    ) {
        assertThat(LoadValues.moment(ZoneId.of("Europe/Prague"), old)?.instant).isEqualTo(Instant.parse(expected))
    }

    @Test
    fun `a JSON field is read from JSON text or an object, and anything else rejects the row`() {
        val fields = "$NAME, \"details\": { \"column\": \"d\" }"
        val expected = JsonField.parse("""{"size":1}""")

        // The columns of the row: the key, "d", then "title".
        assertThat(prepare(fields, 1, """ { "size": 1.0 } """, "x").values["details"]).isEqualTo(expected)
        assertThat(prepare(fields, 1, JsonField.of(mapOf("size" to 1)), "x").values["details"]).isEqualTo(expected)
        for (old in listOf<Any>("[1]", "{", 5)) assertThat(prepare(fields, 1, old, "x").rejection).isNotNull()
    }

    private fun resource(name: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { name }.use { String(it.readAllBytes(), Charsets.UTF_8) }

    private fun plan(
        fields: String,
        entry: String = ENTRY,
        rest: String = "",
        transforms: List<LoadTransform> = emptyList(),
    ): LoadPlan {
        val manifest =
            """
            { "manifestVersion": "0.2", "name": "shop", "version": "0.1.0",
              "entities": [{ "name": "Item" }, { "name": "Rate", "tenancy": "none" }] }
            """.trimIndent()
        val writers =
            listOf("Item", "Rate").map {
                LoadWriter("shop", it, Item::class, Item::class, create = { _: Item, record -> record.id })
            }
        val mapping =
            LoadMapping.parse(
                """{ "mappingVersion": "1", "source": "old", "timeZone": "Europe/Prague"$rest, "entities": [ { $entry, "fields": { $fields } } ] }""",
            )
        return LoadPlan.build(mapping, writers, transforms, ModuleSet.of(listOf(ManifestReader.read(manifest, "shop"))))
    }

    private fun prepare(
        fields: String,
        vararg row: Any?,
    ): PreparedRow {
        val plan = plan(fields)
        return LoadValues.prepare(plan, "old", plan.entries[0], row.toList())
    }

    private companion object {
        const val ENTRY = """"target": "Shop.Item", "from": "items", "key": ["id"]"""
        const val NAME = """"name": { "column": "title" }"""
    }
}
