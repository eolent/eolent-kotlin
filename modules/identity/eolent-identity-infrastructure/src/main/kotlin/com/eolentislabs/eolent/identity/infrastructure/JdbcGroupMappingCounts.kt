package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.GroupMappingCounts
import com.eolentislabs.eolent.identity.application.GroupRoleSettings
import com.eolentislabs.eolent.identity.application.TenantRoleCounts
import com.eolentislabs.eolent.identity.domain.Role
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/**
 * Counts of the report of the mapping across tenants, for a host operation. Every statement names the tenants it reads and
 * every join keeps to the tenant; only holders who are active count; nothing that identifies a principal leaves it.
 */
public class JdbcGroupMappingCounts(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : GroupMappingCounts {
    override fun tenantRole(
        tenantIds: Collection<UUID>,
        roleName: String,
    ): TenantRoleCounts {
        val (condition, parameter) =
            if (roleName == GroupRoleSettings.ADMINISTRATOR) {
                "r.is_administrator = ?" to (true as Any)
            } else {
                "r.normalized_name = ?" to (Role.normalize(roleName) as Any)
            }
        var holders = 0
        var withRole = 0
        tenantIds.distinct().chunked(CHUNK).forEach { chunk ->
            val marks = chunk.joinToString { "?" }
            val tenants = chunk.map(vendor::uuid)
            holders +=
                jdbc
                    .sql(
                        "select count(*) from eolent_identity_role_assignment a " +
                            "join eolent_identity_role r on r.id = a.role_id and r.tenant_id = a.tenant_id " +
                            "join eolent_identity_principal p on p.id = a.principal_id and p.tenant_id = a.tenant_id " +
                            "where a.tenant_id in ($marks) and a.from_groups = ? and p.status = ? and $condition",
                    ).params(tenants + true + ACTIVE + parameter)
                    .query(Int::class.java)
                    .single()
            withRole +=
                jdbc
                    .sql("select count(distinct r.tenant_id) from eolent_identity_role r where r.tenant_id in ($marks) and $condition")
                    .params(tenants + parameter)
                    .query(Int::class.java)
                    .single()
        }
        return TenantRoleCounts(holders, withRole)
    }

    override fun hostHolders(roleName: String): Int {
        val (condition, parameter) =
            if (roleName == GroupRoleSettings.ADMINISTRATOR) {
                "r.is_administrator = ?" to (true as Any)
            } else {
                "r.normalized_name = ?" to (Role.normalize(roleName) as Any)
            }
        return jdbc
            .sql(
                "select count(*) from eolent_identity_host_role_assignment a " +
                    "join eolent_identity_host_role r on r.id = a.role_id " +
                    "join eolent_identity_host_operator o on o.id = a.operator_id " +
                    "where a.from_groups = ? and o.status = ? and $condition",
            ).params(listOf(true, ACTIVE, parameter))
            .query(Int::class.java)
            .single()
    }

    private companion object {
        const val CHUNK = 1000
        const val ACTIVE = "active"
    }
}
