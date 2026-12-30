package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import kotlin.test.Test
import kotlin.test.assertEquals

class PluralFallbackTest {
    @Test
    fun `an entity without a list operation has the English plural`() {
        val manifest = JsonMapper.builder().build().readTree("""{"operations": []}""")
        assertEquals("Categories", EntityDefinitions.pluralOf(manifest, "Category"))
    }
}
