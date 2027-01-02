package com.eolentislabs.eolent.cli.db

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportPlannerTest {
    // Orders that refer to customers, and a previous report that may have skipped or renamed things.
    private fun plan(previous: ImportReport? = null): ImportReport {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        val customers = DbTable("customers")
        customers.columns += DbColumn("id", "integer", "int4")
        customers.primaryKey += "id"
        val orders = DbTable("orders")
        orders.columns += DbColumn("id", "integer", "int4")
        orders.columns += DbColumn("customer_id", "integer", "int4")
        orders.primaryKey += "id"
        orders.foreignKeys += DbForeignKey("fk", listOf("customer_id"), "shop", "customers", listOf("id"), true)
        schema.tables += customers
        schema.tables += orders
        return ImportPlanner.plan(PlanInput("Sales", schema, null, previous, null, emptyMap()))
    }

    private fun ImportReport.order() = entities.single { it.root == "orders" }

    @Test
    fun `a filter by a reference to a table without an entity is a problem of the report, until it is taken out`() {
        val report = plan()
        assertEquals(listOf("customerId"), report.order().filterBy)

        // The owner takes the customers' entity away and leaves the list as it was.
        report.entities.removeAll { it.root == "customers" }
        val problem = "filterBy names customerId, which refers to a table without an entity"
        val again = plan(report)
        assertTrue(again.problems.any { problem in it }, again.problems.toString())

        again.order().filterBy = emptyList()
        val fixed = plan(again)
        assertTrue(fixed.problems.none { problem in it }, fixed.problems.toString())
    }

    @Test
    fun `a list can be sorted by a column that may be empty and not by a yes or no`() {
        fun schema() =
            DbSchema(DbKind.POSTGRESQL, "18", "shop").also { schema ->
                val orders = DbTable("orders")
                orders.columns += DbColumn("id", "integer", "int4")
                orders.columns += DbColumn("name", "varchar(100)", "varchar", length = 100)
                orders.columns += DbColumn("issued_on", "date", "date", nullable = true)
                orders.columns += DbColumn("paid", "boolean", "bool", nullable = true)
                orders.primaryKey += "id"
                schema.tables += orders
            }
        val first = ImportPlanner.plan(PlanInput("Sales", schema(), null, null, null, emptyMap()))
        assertTrue(first.problems.none { "sortBy" in it }, first.problems.toString())
        val order = first.entities.single()
        order.sortBy = order.sortBy.orEmpty() + "issuedOn"

        val sorted = ImportPlanner.plan(PlanInput("Sales", schema(), null, first, null, emptyMap()))

        assertTrue(sorted.problems.none { "sortBy" in it }, sorted.problems.toString())
        sorted.entities.single().let { it.sortBy = it.sortBy.orEmpty() + "paid" }
        val again = ImportPlanner.plan(PlanInput("Sales", schema(), null, sorted, null, emptyMap()))

        val problem = again.problems.single { "sortBy names paid, which cannot be sorted by" in it }
        assertEquals(problem, assertFailsWith<ImportException> { ImportModel.build(again) }.message)
    }

    @Test
    fun `a reference to a record over two tables has its name and is a column of the list`() {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        val people = DbTable("people")
        people.columns += DbColumn("id", "integer", "int4")
        people.columns += DbColumn("name", "varchar(100)", "varchar", length = 100)
        people.primaryKey += "id"
        val customers = DbTable("customers")
        customers.columns += DbColumn("person_id", "integer", "int4")
        customers.columns += DbColumn("credit", "numeric", "numeric")
        customers.primaryKey += "person_id"
        val orders = DbTable("orders")
        orders.columns += DbColumn("id", "integer", "int4")
        orders.columns += DbColumn("customer_id", "integer", "int4")
        orders.columns += DbColumn("total", "numeric", "numeric")
        orders.primaryKey += "id"
        orders.foreignKeys += DbForeignKey("fk", listOf("customer_id"), "shop", "customers", listOf("person_id"), true)
        schema.tables += people
        schema.tables += customers
        schema.tables += orders
        schema.sharedKeys += DbSharedKey("customers", "people")

        val report = ImportPlanner.plan(PlanInput("Sales", schema, null, null, null, emptyMap()))

        val order = report.entities.single { it.root == "orders" }
        assertEquals(listOf("customerId", "total"), ImportListColumns.of(report, order))
        assertTrue("customerId" in order.filterBy.orEmpty())
    }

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

    private fun table(
        name: String,
        vararg columns: Pair<String, String>,
    ): DbTable {
        val table = DbTable(name)
        columns.forEach { (column, type) ->
            val length = if (type == "varchar") 100 else null
            table.columns += DbColumn(column, type, type, length = length, nullable = column in setOf("remark", "discount"))
        }
        table.primaryKey += "id"
        return table
    }

    @Test
    fun `a reference whose table is imported later joins a list of filters that the owner keeps`() {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        schema.tables += table("customers", "id" to "int4", "name" to "varchar")
        schema.tables += table("places", "id" to "int4", "name" to "varchar")
        val orders = table("orders", "id" to "int4", "customer_id" to "int4", "place_id" to "int4")
        orders.foreignKeys += DbForeignKey("a", listOf("customer_id"), "shop", "customers", listOf("id"), true)
        orders.foreignKeys += DbForeignKey("b", listOf("place_id"), "shop", "places", listOf("id"), true)
        schema.tables += orders

        fun planned(
            previous: ImportReport?,
            vararg tables: String,
        ) = ImportPlanner.plan(PlanInput("Sales", schema, tables.toList(), previous, null, emptyMap()))

        val first = planned(null, "customers", "orders")
        assertEquals(listOf("customerId"), first.order().filterBy)

        val again = planned(first, "customers", "orders", "places")
        assertEquals(listOf("customerId", "placeId"), again.order().filterBy!!.sorted())

        // What the owner takes out of the list afterwards stays out.
        again.order().filterBy = listOf("customerId")
        assertEquals(listOf("customerId"), planned(again, "customers", "orders", "places").order().filterBy)
    }

    @Test
    fun `a whole number key without a name is asked about, and the columns are chosen by what they say`() {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        schema.tables += table("customers", "id" to "int4", "name" to "varchar")
        val orders =
            table(
                "orders",
                "id" to "int4",
                "due_on" to "date",
                "total" to "numeric",
                "remark" to "text",
                "discount" to "numeric",
                "state" to "varchar",
                "customer_id" to "int4",
            )
        orders.foreignKeys += DbForeignKey("fk", listOf("customer_id"), "shop", "customers", listOf("id"), true)
        orders.column("state")!!.codes = listOf("N", "P")
        schema.tables += orders

        val report = ImportPlanner.plan(PlanInput("Sales", schema, null, null, null, emptyMap()))

        assertNull(report.table("customers")!!.key!!.shown)
        assertEquals(
            "number",
            report
                .table("orders")!!
                .key!!
                .shown!!
                .property,
        )
        assertEquals(listOf("customerId", "state", "total", "dueOn"), ImportListColumns.of(report, report.order()))
    }

    @Test
    fun `the time of a create is a column where there is no other date, and the time of a change never is`() {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        schema.tables +=
            table(
                "orders",
                "id" to "int4",
                "name" to "varchar",
                "total" to "numeric",
                "created_at" to "timestamptz",
                "updated_at" to "timestamptz",
            )
        val report = ImportPlanner.plan(PlanInput("Sales", schema, null, null, null, emptyMap()))
        val stamps = report.table("orders")!!.columns.mapNotNull { it.timestamp }
        assertEquals(listOf("createdAt", "updatedAt"), stamps.map { it.role })

        // Before the owner answers, and after a yes to both.
        for (answer in listOf(null, true)) {
            stamps.forEach { it.confirmed = answer }

            assertEquals(listOf("total", "createdAt"), ImportListColumns.of(report, report.order()), answer.toString())
        }
    }

    @Test
    fun `a search takes the codes and numbers of the list and never a number of a person`() {
        val people =
            table(
                "people",
                "id" to "int4",
                "name" to "varchar",
                "codigo_interno" to "varchar",
                "tax_number" to "varchar",
                "sigla" to "varchar",
                "city" to "varchar",
                "cpf" to "varchar",
            )
        people.uniques += DbUnique("people_sigla", listOf("sigla"), valid = true)
        people.uniques += DbUnique("people_cpf", listOf("cpf"), valid = true)
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        schema.tables += people
        val report = ImportPlanner.plan(PlanInput("Sales", schema, null, null, null, emptyMap()))
        val person = report.entities.single()
        person.columns = listOf("codigoInterno", "taxNumber", "sigla", "city", "cpf")

        assertEquals(listOf("codigoInterno", "sigla"), ImportSearch.columns(report, person))

        person.searchBy = listOf("city", "name")
        assertEquals(listOf("city"), ImportSearch.columns(report, person))
    }

    @Test
    fun `a list is sorted by the dates and amounts that every record has`() {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        schema.tables +=
            table("orders", "id" to "int4", "name" to "varchar", "due_on" to "date", "total" to "numeric", "discount" to "numeric")

        val report = ImportPlanner.plan(PlanInput("Sales", schema, null, null, null, emptyMap()))

        assertEquals(listOf("name", "dueOn", "total"), report.entities.single().sortBy)
    }

    @Test
    fun `a module with nothing to generate says which tables another one holds`() {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        schema.tables += table("orders", "id" to "int4", "name" to "varchar")
        val earlier = mapOf("orders" to EarlierTable("Sales", "Order", "id"))

        val report = ImportPlanner.plan(PlanInput("Stock", schema, null, null, null, earlier))

        val open = ImportModel.open(report)
        assertTrue(open.any { "the module Sales already holds orders" in it }, open.toString())
    }
}
