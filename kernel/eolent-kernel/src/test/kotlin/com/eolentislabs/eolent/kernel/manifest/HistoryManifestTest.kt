package com.eolentislabs.eolent.kernel.manifest

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What a manifest entity with `history` must be (hub spec/history.md section 1). */
class HistoryManifestTest {
    private fun manifest(readHistory: String = "Shop.Orders.ReadHistory") =
        ManifestReader.read(
            """
            {
              "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
              "permissions": [{ "name": "Shop.Orders" }, { "name": "Shop.Orders.Read" }, { "name": "$readHistory" }],
              "entities": [{ "name": "Order", "history": true }],
              "operations": [
                { "operationId": "shopOrdersGet", "method": "GET", "path": "/api/v1/orders/{orderId}",
                  "permission": "Shop.Orders.Read", "entity": "Order" }
              ]
            }
            """,
            "shop",
        )

    @Test
    fun `an audited entity with a read and the permission has a history`() {
        assertTrue(manifest().entities.single().history)
    }

    @Test
    fun `history without the permission is refused`() {
        val refused = assertFailsWith<ManifestException> { manifest(readHistory = "Shop.Orders.Delete") }
        assertContains(refused.message!!, "Shop.Orders.ReadHistory")
    }
}
