package com.eolentislabs.eolent.kernel.audit

import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import kotlin.test.Test
import kotlin.test.assertEquals

class AuditChangesTest {
    private val mapper = JsonMapper.builder().build()

    private fun json(text: String): ObjectNode = mapper.readTree(text) as ObjectNode

    private fun changes(
        before: String?,
        after: String?,
        vararg sensitive: String,
    ): String =
        AuditChanges
            .between(before?.let(::json), after?.let(::json), sensitive.toList())
            .joinToString(",", "[", "]") { it.toString() }

    @Test
    fun `a create records each property that has a value`() {
        assertEquals(
            """[{"path":"/name","new":"Jana"},{"path":"/tags","new":["a"]}]""",
            changes(null, """{ "name": "Jana", "phone": null, "tags": ["a"] }"""),
        )
    }

    @Test
    fun `an update records exactly the changed properties, a removed value and a null value apart`() {
        assertEquals(
            """[{"path":"/name","old":"J.","new":"Jana"},{"path":"/phone","old":"123"},{"path":"/email","old":"a@x","new":null},""" +
                """{"path":"/city","new":"Brno"}]""",
            changes(
                """{ "name": "J.", "age": 30, "phone": "123", "email": "a@x" }""",
                """{ "name": "Jana", "age": 30, "email": null, "city": "Brno" }""",
            ),
        )
    }

    @Test
    fun `objects are compared property by property`() {
        assertEquals(
            """[{"path":"/address/street","old":"A","new":"B"}]""",
            changes("""{ "address": { "street": "A", "zip": "1" } }""", """{ "address": { "street": "B", "zip": "1" } }"""),
        )
    }

    @Test
    fun `secret names, listed properties and values that contain a secret are redacted`() {
        assertEquals(
            """[{"path":"/password","redacted":true},{"path":"/cardNumber","redacted":true},{"path":"/apiKeys","redacted":true},""" +
                """{"path":"/passwordHash","redacted":true}]""",
            changes(
                null,
                """{ "password": "x", "cardNumber": "4111", "apiKeys": [{ "clientSecret": "s" }], "passwordHash": "h" }""",
                "cardnumber",
            ),
        )
        assertEquals(
            """[{"path":"/login/accessToken","redacted":true},{"path":"/settings","redacted":true}]""",
            changes(
                """{ "login": { "accessToken": "a" }, "settings": [1] }""",
                """{ "login": { "accessToken": "b" }, "settings": [{ "refreshToken": "t" }] }""",
            ),
        )
    }

    @Test
    fun `an update inside an object redacts only its secret properties`() {
        assertEquals(
            """[{"path":"/credentials/username","old":"jana","new":"jn"},{"path":"/credentials/password","redacted":true}]""",
            changes(
                """{ "credentials": { "username": "jana", "password": "a" } }""",
                """{ "credentials": { "username": "jn", "password": "b" } }""",
            ),
        )
        // On a create the same object is one value, recorded whole, so it is redacted whole.
        assertEquals(
            """[{"path":"/credentials","redacted":true}]""",
            changes(null, """{ "credentials": { "username": "jana", "password": "a" } }"""),
        )
    }

    @Test
    fun `equal numbers of different types are no change`() {
        val before = json("""{ "total": 1, "lines": [{ "qty": 2 }] }""")
        val after = json("""{ "total": 1.0, "lines": [{ "qty": 2.00 }] }""").put("total", 1L)
        assertEquals(emptyList(), AuditChanges.between(before, after))
        assertEquals(1, AuditChanges.between(before, json("""{ "total": 1.5, "lines": [{ "qty": 2 }] }""")).size)
    }

    @Test
    fun `an object that becomes a plain value is recorded whole, and redacted when it held a secret`() {
        assertEquals(
            """[{"path":"/address","old":{"street":"A"},"new":"Brno"},{"path":"/login","redacted":true}]""",
            changes("""{ "address": { "street": "A" }, "login": { "password": "p" } }""", """{ "address": "Brno", "login": "none" }"""),
        )
    }

    @Test
    fun `paths are JSON Pointers and a delete has no change set`() {
        assertEquals("""[{"path":"/a~1b~0c","new":1}]""", changes(null, """{ "a/b~c": 1 }"""))
        assertEquals("[]", changes("""{ "a": 1 }""", null))
    }
}
