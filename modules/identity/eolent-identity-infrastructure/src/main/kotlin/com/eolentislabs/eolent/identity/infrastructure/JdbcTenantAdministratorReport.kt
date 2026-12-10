package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorReport
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorState
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/**
 * Who holds the administrator role of each of some tenants, for the host operations of the tenants module. One statement
 * across tenants: it names every tenant it reads and every join keeps to the tenant, and no principal leaves it.
 */
public class JdbcTenantAdministratorReport(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : TenantAdministratorReport {
    override fun statesOf(tenantIds: Collection<UUID>): Map<UUID, TenantAdministratorState> {
        require(tenantIds.size <= TenantLookup.MAX_ITEMS) { "At most ${TenantLookup.MAX_ITEMS} tenants at once." }
        val wanted = tenantIds.distinct()
        if (wanted.isEmpty()) return emptyMap()
        val marks = wanted.joinToString { "?" }
        val holders =
            jdbc
                .sql(
                    "select distinct a.tenant_id, p.status from eolent_identity_role_assignment a " +
                        "join eolent_identity_role r on r.id = a.role_id and r.tenant_id = a.tenant_id " +
                        "join eolent_identity_principal p on p.id = a.principal_id and p.tenant_id = a.tenant_id " +
                        "where a.tenant_id in ($marks) and r.is_administrator = ? and p.status <> ?",
                ).params(wanted.map(vendor::uuid) + true + PrincipalStatus.DISABLED.apiName)
                .query { rs, _ -> checkNotNull(vendor.uuid(rs, "tenant_id")) to rs.getString("status") }
                .list()
                .groupBy({ it.first }, { it.second })
        return wanted.associateWith { state(holders[it].orEmpty()) }
    }

    private fun state(statuses: List<String>): TenantAdministratorState =
        when {
            PrincipalStatus.ACTIVE.apiName in statuses -> TenantAdministratorState.ACTIVE
            statuses.isNotEmpty() -> TenantAdministratorState.INVITED
            else -> TenantAdministratorState.NONE
        }
}
