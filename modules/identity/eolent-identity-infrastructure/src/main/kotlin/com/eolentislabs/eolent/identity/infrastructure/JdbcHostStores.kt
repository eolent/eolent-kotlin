package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.identity.application.HostOperatorPage
import com.eolentislabs.eolent.identity.application.HostOperatorStore
import com.eolentislabs.eolent.identity.application.HostPosition
import com.eolentislabs.eolent.identity.application.HostRoleAssignmentStore
import com.eolentislabs.eolent.identity.application.HostRoleGrantStore
import com.eolentislabs.eolent.identity.application.HostRolePage
import com.eolentislabs.eolent.identity.application.HostRoleStore
import com.eolentislabs.eolent.identity.domain.HostOperator
import com.eolentislabs.eolent.identity.domain.HostRole
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** The keyset condition and values of a page that starts after [after]. */
private fun keyset(
    vendor: SqlVendor,
    after: HostPosition?,
    ascending: Boolean,
): Pair<String, List<Any?>> {
    if (after == null) return "" to emptyList()
    val sign = if (ascending) ">" else "<"
    return " where (created_at $sign ? or (created_at = ? and id $sign ?))" to
        listOf(vendor.instant(after.createdAt), vendor.instant(after.createdAt), vendor.uuid(after.id))
}

/** A duplicate insert lost a race to a parallel change: it is repeated from a fresh read. */
private fun <T> duplicateIsConflict(work: () -> T): T =
    try {
        work()
    } catch (failure: DataIntegrityViolationException) {
        if (UniqueViolations.read(failure) == null) throw failure
        throw ConcurrencyConflictException()
    }

/** The operators of the deployment on plain JDBC. */
public class JdbcHostOperatorStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : HostOperatorStore {
    override fun get(id: UUID): HostOperator? = one("id = ?", listOf(vendor.uuid(id)))

    override fun findBySubject(
        issuer: String,
        subject: String,
    ): HostOperator? = one("issuer = ? and subject = ?", listOf(issuer, subject))

    override fun list(
        limit: Int,
        after: HostPosition?,
        ascending: Boolean,
    ): HostOperatorPage {
        val (where, values) = keyset(vendor, after, ascending)
        val direction = if (ascending) "" else " desc"
        val rows =
            jdbc
                .sql("$SELECT$where order by created_at$direction, id$direction limit ?")
                .params(values + (limit + 1))
                .query(::hostOperator)
                .list()
        return HostOperatorPage(rows.take(limit), rows.size > limit)
    }

    override fun count(): Int = jdbc.sql("select count(*) from eolent_identity_host_operator").query(Int::class.java).single()

    override fun add(hostOperator: HostOperator) {
        jdbc
            .sql(
                "insert into eolent_identity_host_operator (id, issuer, subject, display_name, status, last_seen_at, created_at, " +
                    "updated_at, version) values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(
                listOf(
                    vendor.uuid(hostOperator.id),
                    hostOperator.issuer,
                    hostOperator.subject,
                    hostOperator.displayName,
                    hostOperator.status.apiName,
                    vendor.instant(hostOperator.lastSeenAt),
                    vendor.instant(hostOperator.createdAt),
                    vendor.instant(hostOperator.updatedAt),
                    hostOperator.version,
                ),
            ).update()
    }

    // The time of the last sign-in only moves forward, as for users: a save of an operator read before a sign-in wrote
    // it keeps the newer time.
    override fun update(
        hostOperator: HostOperator,
        expectedVersion: String,
    ): Boolean {
        val seen = hostOperator.lastSeenAt
        val lastSeen =
            if (seen ==
                null
            ) {
                ""
            } else {
                "last_seen_at = case when last_seen_at is null or last_seen_at < ? then ? else last_seen_at end, "
            }
        return jdbc
            .sql(
                "update eolent_identity_host_operator set display_name = ?, status = ?, ${lastSeen}updated_at = ?, version = ? " +
                    "where id = ? and version = ?",
            ).params(
                listOf(hostOperator.displayName, hostOperator.status.apiName) +
                    (if (seen == null) emptyList() else listOf(vendor.instant(seen), vendor.instant(seen))) +
                    listOf(
                        vendor.instant(hostOperator.updatedAt),
                        hostOperator.version,
                        vendor.uuid(hostOperator.id),
                        expectedVersion,
                    ),
            ).update() == 1
    }

    override fun touch(
        id: UUID,
        at: Instant,
        notBefore: Instant,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_identity_host_operator set last_seen_at = ? where id = ? and status <> ? " +
                    "and (last_seen_at is null or last_seen_at <= ?)",
            ).params(listOf(vendor.instant(at), vendor.uuid(id), PrincipalStatus.DISABLED.apiName, vendor.instant(notBefore)))
            .update() == 1

    private fun one(
        condition: String,
        values: List<Any?>,
    ): HostOperator? =
        jdbc
            .sql("$SELECT where $condition")
            .params(values)
            .query(::hostOperator)
            .optional()
            .orElse(null)

    private fun hostOperator(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): HostOperator =
        HostOperator(
            checkNotNull(vendor.uuid(rs, "id")),
            rs.getString("issuer"),
            rs.getString("subject"),
            rs.getString("display_name"),
            checkNotNull(PrincipalStatus.of(rs.getString("status"))),
            vendor.instant(rs, "last_seen_at"),
            checkNotNull(vendor.instant(rs, "created_at")),
            checkNotNull(vendor.instant(rs, "updated_at")),
            rs.getString("version"),
        )

    private companion object {
        const val SELECT =
            "select id, issuer, subject, display_name, status, last_seen_at, created_at, updated_at, version from eolent_identity_host_operator"
    }
}

/** The host roles of the deployment on plain JDBC. */
public class JdbcHostRoleStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : HostRoleStore {
    override fun get(id: UUID): HostRole? = one("id = ?", vendor.uuid(id))

    override fun findByName(normalizedName: String): HostRole? = one("normalized_name = ?", normalizedName)

    override fun administrator(): HostRole? = one("is_administrator = ?", true)

    override fun list(
        limit: Int,
        after: HostPosition?,
        ascending: Boolean,
    ): HostRolePage {
        val (where, values) = keyset(vendor, after, ascending)
        val direction = if (ascending) "" else " desc"
        val rows =
            jdbc
                .sql("$SELECT$where order by created_at$direction, id$direction limit ?")
                .params(values + (limit + 1))
                .query(::role)
                .list()
        return HostRolePage(rows.take(limit), rows.size > limit)
    }

    override fun count(): Int = jdbc.sql("select count(*) from eolent_identity_host_role").query(Int::class.java).single()

    override fun add(role: HostRole) {
        jdbc
            .sql(
                "insert into eolent_identity_host_role (id, name, normalized_name, description, is_administrator, created_at, " +
                    "updated_at, version) values (?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(
                listOf(
                    vendor.uuid(role.id),
                    role.name,
                    role.normalizedName,
                    role.description,
                    role.isAdministrator,
                    vendor.instant(role.createdAt),
                    vendor.instant(role.updatedAt),
                    role.version,
                ),
            ).update()
    }

    override fun update(
        role: HostRole,
        expectedVersion: String,
    ): Boolean =
        jdbc
            .sql("update eolent_identity_host_role set updated_at = ?, version = ? where id = ? and version = ?")
            .params(listOf(vendor.instant(role.updatedAt), role.version, vendor.uuid(role.id), expectedVersion))
            .update() == 1

    override fun remove(id: UUID) {
        jdbc.sql("delete from eolent_identity_host_role where id = ?").params(listOf(vendor.uuid(id))).update()
    }

    private fun one(
        condition: String,
        value: Any?,
    ): HostRole? =
        jdbc
            .sql("$SELECT where $condition")
            .params(listOf(value))
            .query(::role)
            .optional()
            .orElse(null)

    private fun role(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): HostRole =
        HostRole(
            checkNotNull(vendor.uuid(rs, "id")),
            rs.getString("name"),
            rs.getString("description"),
            rs.getBoolean("is_administrator"),
            checkNotNull(vendor.instant(rs, "created_at")),
            checkNotNull(vendor.instant(rs, "updated_at")),
            rs.getString("version"),
        )

    private companion object {
        const val SELECT = "select id, name, description, is_administrator, created_at, updated_at, version from eolent_identity_host_role"
    }
}

/** The grants of the host roles on plain JDBC. */
public class JdbcHostRoleGrantStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : HostRoleGrantStore {
    override fun permissionsOf(roleIds: Collection<UUID>): Map<UUID, List<String>> {
        if (roleIds.isEmpty()) return emptyMap()
        val marks = roleIds.joinToString(", ") { "?" }
        return jdbc
            .sql("select role_id, permission from eolent_identity_host_role_grant where role_id in ($marks)")
            .params(roleIds.map(vendor::uuid))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "role_id")) to rs.getString("permission") }
            .list()
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, permissions) -> permissions.sorted() }
    }

    override fun add(
        roleId: UUID,
        permission: String,
        at: Instant,
    ) {
        duplicateIsConflict {
            jdbc
                .sql("insert into eolent_identity_host_role_grant (role_id, permission, created_at) values (?, ?, ?)")
                .params(listOf(vendor.uuid(roleId), permission, vendor.instant(at)))
                .update()
        }
    }

    override fun remove(
        roleId: UUID,
        permission: String,
    ): Boolean =
        jdbc
            .sql("delete from eolent_identity_host_role_grant where role_id = ? and permission = ?")
            .params(listOf(vendor.uuid(roleId), permission))
            .update() > 0

    override fun removeAll(roleId: UUID) {
        jdbc.sql("delete from eolent_identity_host_role_grant where role_id = ?").params(listOf(vendor.uuid(roleId))).update()
    }
}

/** Who holds which host role, on plain JDBC. Only an active operator holds anything. */
public class JdbcHostRoleAssignmentStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : HostRoleAssignmentStore {
    override fun roleIdsOf(operatorIds: Collection<UUID>): Map<UUID, List<UUID>> {
        if (operatorIds.isEmpty()) return emptyMap()
        val marks = operatorIds.joinToString(", ") { "?" }
        return jdbc
            .sql("select operator_id, role_id from eolent_identity_host_role_assignment where operator_id in ($marks)")
            .params(operatorIds.map(vendor::uuid))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "operator_id")) to checkNotNull(vendor.uuid(rs, "role_id")) }
            .list()
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, roles) -> roles.sorted() }
    }

    override fun add(
        operatorId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean {
        if (roleId in roleIdsOf(listOf(operatorId))[operatorId].orEmpty()) return false
        duplicateIsConflict {
            jdbc
                .sql("insert into eolent_identity_host_role_assignment (operator_id, role_id, created_at) values (?, ?, ?)")
                .params(listOf(vendor.uuid(operatorId), vendor.uuid(roleId), vendor.instant(at)))
                .update()
        }
        return true
    }

    override fun remove(
        operatorId: UUID,
        roleId: UUID,
    ): Boolean =
        jdbc
            .sql("delete from eolent_identity_host_role_assignment where operator_id = ? and role_id = ?")
            .params(listOf(vendor.uuid(operatorId), vendor.uuid(roleId)))
            .update() > 0

    override fun countHolders(
        roleId: UUID,
        activeOnly: Boolean,
    ): Int {
        val active = if (activeOnly) " and o.status = ?" else ""
        return jdbc
            .sql(
                "select count(*) from eolent_identity_host_role_assignment a " +
                    "join eolent_identity_host_operator o on o.id = a.operator_id where a.role_id = ?$active",
            ).params(listOf(vendor.uuid(roleId)) + if (activeOnly) listOf(PrincipalStatus.ACTIVE.apiName) else emptyList())
            .query(Int::class.java)
            .single()
    }

    override fun permissionsOf(operatorId: UUID): Set<String> =
        jdbc
            .sql(
                "select distinct g.permission from eolent_identity_host_role_assignment a " +
                    "join eolent_identity_host_role_grant g on g.role_id = a.role_id " +
                    "join eolent_identity_host_operator o on o.id = a.operator_id where a.operator_id = ? and o.status = ?",
            ).params(listOf(vendor.uuid(operatorId), PrincipalStatus.ACTIVE.apiName))
            .query { rs, _ -> rs.getString(1) }
            .list()
            .toSet()

    override fun isAdministrator(operatorId: UUID): Boolean =
        jdbc
            .sql(
                "select count(*) from eolent_identity_host_role_assignment a join eolent_identity_host_role r on r.id = a.role_id " +
                    "join eolent_identity_host_operator o on o.id = a.operator_id " +
                    "where a.operator_id = ? and r.is_administrator = ? and o.status = ?",
            ).params(listOf(vendor.uuid(operatorId), true, PrincipalStatus.ACTIVE.apiName))
            .query(Int::class.java)
            .single() > 0
}
