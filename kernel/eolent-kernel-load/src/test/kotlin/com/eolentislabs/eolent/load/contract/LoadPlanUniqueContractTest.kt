package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadPlanReport
import com.eolentislabs.eolent.load.LoadPlanRequest
import com.eolentislabs.eolent.load.LoadRunnerFactory
import org.assertj.core.api.Assertions.assertThat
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

    private fun plan(host: Host): LoadPlanReport =
        host.context
            .getBean(LoadRunnerFactory::class.java)
            .runner()
            .plan(LoadPlanRequest(LoadMapping.parse(MAPPING), FolderLoadSource(folder), TENANT_A))
}
