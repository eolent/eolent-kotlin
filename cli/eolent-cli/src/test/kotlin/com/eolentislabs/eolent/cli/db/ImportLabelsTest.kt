package com.eolentislabs.eolent.cli.db

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImportLabelsTest {
    private fun schema(vararg columns: Pair<String, String>): DbSchema {
        val schema = DbSchema(DbKind.POSTGRESQL, "18", "shop")
        columns.groupBy({ it.first }, { it.second }).forEach { (name, own) ->
            val table = DbTable(name)
            table.columns += DbColumn("id", "integer", "int4")
            own.forEach { table.columns += DbColumn(it, "varchar(100)", "varchar", length = 100) }
            table.primaryKey += "id"
            schema.tables += table
        }
        return schema
    }

    private fun plan(
        schema: DbSchema,
        previous: ImportReport? = null,
        description: ImportDescription? = null,
    ) = ImportPlanner.plan(PlanInput("Sales", schema, null, previous, description, emptyMap()))

    private fun described(
        entity: String,
        column: String,
    ) = ImportDescription(
        mapOf("orders" to TableDescription(label = entity, columns = mapOf("name" to ColumnDescription(label = column)))),
    )

    @Test
    fun `an english name is proposed in words with an english plural`() {
        val labels = plan(schema("order_lines" to "unit_price", "order_lines" to "product_sku")).labels!!

        assertEquals("en", labels.language)
        val entity = labels.entities.values.single()
        assertEquals("Order line" to "Order lines", entity.one to entity.many)
        assertEquals("Unit price", labels.fields["order_lines.unit_price"])
        assertEquals("Product SKU", labels.fields["order_lines.product_sku"])
    }

    @Test
    fun `names of another language get no english plural and a report keeps them`() {
        val report = plan(schema("fornecedor" to "nome", "fornecedor" to "valor_total"))
        val labels = report.labels!!

        assertEquals("other", labels.language)
        val entity = labels.entities.values.single()
        assertEquals("Fornecedor" to "Fornecedor", entity.one to entity.many)
        val read = ReportJson.read(ReportJson.write(report), "Sales.import.json")
        assertEquals("Valor total", read.labels!!.fields["fornecedor.valor_total"])
    }

    @Test
    fun `what the other application calls a row is proposed`() {
        val schema = schema("vendas_itensvenda" to "nome")
        schema.tables.single().verboseName = "itens venda"

        assertEquals(
            "Itens venda",
            plan(schema)
                .labels!!
                .entities.values
                .single()
                .one,
        )
    }

    @Test
    fun `a label that the owner changed stays and the rest is proposed anew`() {
        val schema = schema("fornecedor" to "nome", "fornecedor" to "valor_total")
        val first = plan(schema)
        val name = first.entities.single().name
        val said = first.labels!!
        said.entities.getValue(name).one = "Fornecedor de itens"
        said.entities.getValue(name).many = "Fornecedores"
        said.fields["fornecedor.nome"] = "Razão social"

        val again = plan(schema, first).labels!!

        val entity = again.entities.getValue(name)
        assertEquals("Fornecedor de itens" to "Fornecedores", entity.one to entity.many)
        assertEquals("Razão social", again.fields["fornecedor.nome"])
        assertEquals("Valor total", again.fields["fornecedor.valor_total"])
    }

    @Test
    fun `a label of the names file or the database follows its source, also through the written report`() {
        val schema = schema("orders" to "name")
        schema.tables.single().verboseName = "purchase"
        val first = plan(schema, null, described("Sales order", "Title"))

        val read = ReportJson.read(ReportJson.write(first), "Sales.import.json")
        val again = plan(schema, read, described("Customer order", "Subject")).labels!!

        assertEquals(
            "Customer order",
            again.entities.values
                .single()
                .one,
        )
        assertEquals(
            "Customer orders",
            again.entities.values
                .single()
                .many,
        )
        assertEquals("Subject", again.fields["orders.name"])

        val without = plan(schema, plan(schema, read)).labels!!

        assertEquals(
            "Purchase",
            without.entities.values
                .single()
                .one,
        )
        assertEquals("Name", without.fields["orders.name"])
    }

    @Test
    fun `an apostrophe is written as the typographic one`() {
        val schema = schema("orders" to "name")
        val first = plan(schema, null, described("Bon d'achat", "Nom"))
        first.labels!!.fields["orders.name"] = "Nom de l'article"

        val again = plan(schema, first, described("Bon d'achat", "Nom"))

        assertEquals(
            "Bon d’achat",
            again.labels!!
                .entities.values
                .single()
                .one,
        )
        assertEquals("Nom de l’article", again.labels!!.fields["orders.name"])
        assertTrue(again.problems.none { it.startsWith("labels") }, again.problems.toString())
    }

    @Test
    fun `a label of the names file that no screen can write is a problem`() {
        val problems = plan(schema("orders" to "name"), null, described("Order \"A\"", "Title")).problems

        assertTrue(problems.any { it.startsWith("labels, names file, orders:") }, problems.toString())
    }

    @Test
    fun `a label that would end a text of the screens is a problem`() {
        val schema = schema("orders" to "name")
        val first = plan(schema)
        first.labels!!.fields["orders.name"] = "The \"name\""

        val again = plan(schema, first)

        assertTrue(again.problems.any { it.startsWith("labels, orders.name:") }, again.problems.toString())
    }
}
