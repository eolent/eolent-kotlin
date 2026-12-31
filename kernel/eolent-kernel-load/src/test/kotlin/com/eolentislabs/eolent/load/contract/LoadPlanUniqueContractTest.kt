package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadPlanReport
import com.eolentislabs.eolent.load.LoadPlanRequest
import com.eolentislabs.eolent.load.LoadRunnerFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/** A plan names the rows that a unique rule will refuse (hub `spec/load.md` section 1). */
@Suppress("FunctionNaming")
class LoadPlanUniqueContractTest : LoadHarness() {
    @Test
    fun `a plan names what a run would refuse for a unique value, without the value`() {
        val host = host()
        TenantContext.inTenant(TENANT_A) { host.sales.createCustomer(CreateCustomer("C004", "Typed by hand")) }
        val rows = clients()
        rows[1]["code"] = "C001"
        write("clients", rows)
        write("bills", bills())

        val plan = plan(host)

        assertThat(plan.repeated).hasSize(2)
        val twice = plan.repeated.single { !it.alreadyThere }
        assertThat(twice.entity).isEqualTo("Sales.Customer")
        assertThat(twice.fields).containsExactly("code")
        assertThat(twice.code).isEqualTo("Eolent.Validation.Duplicate")
        assertThat(twice.legacyIds).containsExactly("oldshop:clients:1", "oldshop:clients:2")
        assertThat(plan.repeated.single { it.alreadyThere }.legacyIds).containsExactly("oldshop:clients:4")
        val customers = plan.entries.single { it.entity == "Sales.Customer" }
        assertThat(customers.rejected).isEqualTo(2)
        // The bills of the two clients that would not be there.
        val invoices = plan.entries.single { it.entity == "Sales.Invoice" }
        assertThat(invoices.rejected).isPositive().isEqualTo(invoices.forReferred)

        val result = run(host)

        assertThat(result.rejected.map { it.legacyId }.toSet()).isEqualTo(plan.rejected.map { it.legacyId }.toSet())
    }

    @Test
    fun `a plan after a run does not count a record against the row it was made from`() {
        val host = host()
        writeSample()
        run(host)

        val plan = plan(host)

        assertThat(plan.repeated).isEmpty()
        assertThat(plan.rejected).isEmpty()
    }

    @Test
    fun `a plan compares texts as the index of the database does`() {
        val host = host()
        // The schema of the contract compares byte by byte; on MySQL give the column a collation without case.
        if (LoadDatabase.isMySql) {
            host.execute("alter table sales_customer modify code varchar(20) collate utf8mb4_0900_ai_ci not null")
        }
        val rows = clients()
        rows[1]["code"] = "c001"
        write("clients", rows)
        write("bills", bills())

        val plan = plan(host)
        val result = run(host)

        assertThat(plan.repeated.size).isEqualTo(if (LoadDatabase.isMySql) 1 else 0)
        assertThat(result.rejected.map { it.legacyId }.toSet()).isEqualTo(plan.rejected.map { it.legacyId }.toSet())
    }

    @Test
    fun `a plan ignores accents where the collation of the column does`() {
        // PostgreSQL's collations compare byte by byte here.
        assumeTrue(LoadDatabase.isMySql)
        val host = host()
        host.execute("alter table sales_customer modify code varchar(20) collate utf8mb4_general_ci not null")
        val rows = clients()
        rows[1]["code"] = "Č001"
        write("clients", rows)
        write("bills", bills())

        val plan = plan(host)
        val result = run(host)

        assertThat(plan.repeated).hasSize(1)
        assertThat(result.rejected.map { it.legacyId }.toSet()).isEqualTo(plan.rejected.map { it.legacyId }.toSet())
    }

    @Test
    fun `a row is behind another only when nothing else would refuse it`() {
        val host = host()
        val rows = clients(5)
        rows[1]["code"] = "C001"
        write("clients", rows)
        val bills = bills(6)
        // This one refers to a refused row and lacks a number too.
        bills[5]["no"] = null
        write("bills", bills)

        val invoices = plan(host).entries.single { it.entity == "Sales.Invoice" }

        assertThat(invoices.rejected).isEqualTo(2)
        assertThat(invoices.forReferred).isEqualTo(1)
    }

    @Test
    fun `a deleted record holds no value where the index leaves it out`() {
        // MySQL has no index with a condition.
        assumeFalse(LoadDatabase.isMySql)
        val host = host()
        host.execute("alter table sales_customer drop constraint uq_sales_customer_code")
        host.execute("create unique index live_code on sales_customer (tenant_id, code) where not is_deleted")
        TenantContext.inTenant(TENANT_A) { host.sales.createCustomer(CreateCustomer("C001", "Typed by hand")) }
        host.execute("update sales_customer set is_deleted = true")
        write("clients", clients(1))
        write("bills", emptyList())

        assertThat(plan(host).repeated).isEmpty()
        assertThat(run(host).rejected).isEmpty()
    }

    @Test
    fun `an index over some of the records only is not read as a rule`() {
        assumeFalse(LoadDatabase.isMySql)
        val host = host()
        host.execute("alter table sales_customer drop constraint uq_sales_customer_code")
        host.execute("create unique index main_code on sales_customer (tenant_id, code) where note = 'main'")
        val rows = clients(2)
        rows[1]["code"] = "C001"
        write("clients", rows)
        write("bills", emptyList())

        // Were the condition not told by the driver, the index would count for every record and the plan would name both.
        assertThat(plan(host).repeated).isEmpty()
        assertThat(run(host).rejected).isEmpty()
    }

    @Test
    fun `a space in front of a value makes it another one, as it does for the index`() {
        val host = host()
        TenantContext.inTenant(TENANT_A) { host.sales.createCustomer(CreateCustomer("C001", "Typed by hand")) }
        // As a record written before the application checked its values.
        host.execute("update sales_customer set code = ' C001'")
        write("clients", clients(1))
        write("bills", emptyList())

        assertThat(plan(host).repeated).isEmpty()
        assertThat(run(host).rejected).isEmpty()
    }

    @Test
    fun `a column of a fixed width holds its value without the padding`() {
        assumeFalse(LoadDatabase.isMySql)
        val host = host()
        host.execute("alter table sales_customer alter column code type char(20)")
        TenantContext.inTenant(TENANT_A) { host.sales.createCustomer(CreateCustomer("C001", "Typed by hand")) }
        write("clients", clients(1))
        write("bills", emptyList())

        assertThat(plan(host).repeated.map { it.alreadyThere }).containsExactly(true)
        assertThat(run(host).rejected).hasSize(1)
    }

    private fun plan(host: Host): LoadPlanReport =
        host.context
            .getBean(LoadRunnerFactory::class.java)
            .runner()
            .plan(LoadPlanRequest(LoadMapping.parse(MAPPING), FolderLoadSource(folder), TENANT_A))
}
