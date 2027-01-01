package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.data.contract.ContractOrder
import com.eolentislabs.eolent.data.contract.ContractOrderLine
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import kotlin.test.Test
import kotlin.test.assertEquals

/** The lines classes against the `linesOf` of the manifests, with the classes of the data contract. */
class RecordLinesCheckTest {
    private val classes = listOf<Class<*>>(ContractOrder::class.java, ContractOrderLine::class.java)

    private fun modules(entities: String) =
        ModuleSet.of(
            listOf(
                ManifestReader.read(
                    """
                    { "manifestVersion": "0.2", "name": "contract", "version": "1.0.0",
                      "permissions": [{ "name": "Contract.Orders.ReadAll" }, { "name": "Contract.Orders.WriteAll" }],
                      "entities": [$entities] }
                    """,
                    "contract",
                ),
            ),
        )

    private val access =
        """"recordAccess": { "rule": "person", "readAll": "Contract.Orders.ReadAll", "writeAll": "Contract.Orders.WriteAll" }"""
    private val order = """{ "name": "Order", "softDelete": true, $access }"""
    private val line = """{ "name": "OrderLine", "linesOf": "Contract.Order" }"""

    @Test
    fun `classes that agree with the manifest have no problem`() {
        assertEquals(emptyList(), linesProblems(modules("$order, $line"), classes))
    }

    @Test
    fun `lines on one side only are refused`() {
        assertEquals(
            listOf("contract.OrderLine has linesOf but no entity class has @LinesOf for it"),
            linesProblems(modules("$order, $line"), emptyList()),
        )
        assertEquals(
            listOf("ContractOrderLine has @LinesOf for contract.OrderLine, whose manifest entity has no linesOf"),
            linesProblems(modules("""$order, { "name": "OrderLine" }"""), classes),
        )
        assertEquals(
            listOf("ContractOrderLine has @LinesOf for contract.OrderLine, which no manifest declares"),
            linesProblems(modules(order), classes),
        )
    }

    @Test
    fun `a record class that is not what the manifest says of the record is refused`() {
        assertEquals(
            listOf(
                "ContractOrder is SoftDeletable exactly when Order sets softDelete in the manifest",
                "ContractOrder and the recordAccess of Order in the manifest disagree",
            ),
            linesProblems(modules("""{ "name": "Order" }, $line"""), classes),
        )
    }
}
