package com.eolentislabs.eolent.cli.db

import kotlin.test.Test
import kotlin.test.assertEquals

class ImportPlannerTest {
    @Test
    fun `a column that may be empty names a record only where it says it is a name`() {
        for ((column, nullable, shown) in listOf(
            Triple("remark", true, null),
            Triple("remark", false, "remark"),
            Triple("name", true, "name"),
        )) {
            val table = DbTable("order_lines")
            table.columns += DbColumn("id", "integer", "int4")
            table.columns += DbColumn(column, "varchar(100)", "varchar", length = 100, nullable = nullable)
            table.primaryKey += "id"
            val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
            schema.tables += table

            val report = ImportPlanner.plan(PlanInput("Sales", schema, null, null, null, emptyMap()))

            assertEquals(shown, report.entities.single().displayField, column)
        }
    }
}
