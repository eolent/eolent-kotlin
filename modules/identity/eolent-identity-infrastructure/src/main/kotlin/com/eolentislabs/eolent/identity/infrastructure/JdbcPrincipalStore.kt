package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.PrincipalFilter
import com.eolentislabs.eolent.identity.application.PrincipalPage
import com.eolentislabs.eolent.identity.application.PrincipalPosition
import com.eolentislabs.eolent.identity.application.PrincipalStore
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.util.Locale
import java.util.UUID

/** The users of the current tenant on plain JDBC: every statement names the tenant of the scope. */
public class JdbcPrincipalStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : PrincipalStore {
    private val tenant: Any? get() = vendor.uuid(TenantContext.requireTenantId())

    override fun get(id: UUID): Principal? = one("id = ?", vendor.uuid(id))

    override fun findByEmail(email: String): Principal? = one("email = ?", email)

    override fun findBySubject(
        issuer: String,
        subject: String,
    ): Principal? =
        jdbc
            .sql("$SELECT where tenant_id = ? and issuer = ? and subject = ?")
            .params(listOf(tenant, issuer, subject))
            .query(::principal)
            .optional()
            .orElse(null)

    override fun touch(
        id: UUID,
        at: Instant,
        notBefore: Instant,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_identity_principal set last_seen_at = ? where tenant_id = ? and id = ? and status <> ? " +
                    "and (last_seen_at is null or last_seen_at <= ?)",
            ).params(
                listOf(
                    vendor.instant(at),
                    tenant,
                    vendor.uuid(id),
                    PrincipalStatus.DISABLED.apiName,
                    vendor.instant(notBefore),
                ),
            ).update() == 1

    override fun list(
        limit: Int,
        after: PrincipalPosition?,
        ascending: Boolean,
        filter: PrincipalFilter,
    ): PrincipalPage {
        val (where, values) = conditions(filter)
        val sign = if (ascending) ">" else "<"
        val direction = if (ascending) "" else " desc"
        val keyset = if (after == null) "" else " and (created_at $sign ? or (created_at = ? and id $sign ?))"
        val keyValues = after?.let { listOf(vendor.instant(it.createdAt), vendor.instant(it.createdAt), vendor.uuid(it.id)) }.orEmpty()
        val rows =
            jdbc
                .sql("$SELECT where $where$keyset order by created_at$direction, id$direction limit ?")
                .params(values + keyValues + (limit + 1))
                .query(::principal)
                .list()
        return PrincipalPage(rows.take(limit), rows.size > limit)
    }

    override fun count(filter: PrincipalFilter): Int {
        val (where, values) = conditions(filter)
        return jdbc
            .sql("select count(*) from eolent_identity_principal where $where")
            .params(values)
            .query(Int::class.java)
            .single()
    }

    override fun add(principal: Principal) {
        jdbc
            .sql(
                "insert into eolent_identity_principal (id, tenant_id, kind, email, display_name, status, source, issuer, subject, " +
                    "last_seen_at, created_at, updated_at, version) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(
                listOf(
                    vendor.uuid(principal.id),
                    vendor.uuid(principal.tenantId),
                    Principal.KIND_USER,
                    principal.email,
                    principal.displayName,
                    principal.status.apiName,
                    principal.source,
                    principal.issuer,
                    principal.subject,
                    vendor.instant(principal.lastSeenAt),
                    vendor.instant(principal.createdAt),
                    vendor.instant(principal.updatedAt),
                    principal.version,
                ),
            ).update()
    }

    // The time of the last sign-in only moves forward: a save of a user read before a sign-in wrote it (touch) keeps the
    // newer time, and a user with none keeps what the row has.
    override fun update(
        principal: Principal,
        expectedVersion: String,
    ): Boolean {
        val seen = principal.lastSeenAt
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
                "update eolent_identity_principal set email = ?, display_name = ?, status = ?, source = ?, issuer = ?, subject = ?, " +
                    "${lastSeen}updated_at = ?, version = ? where tenant_id = ? and id = ? and version = ?",
            ).params(
                listOf(
                    principal.email,
                    principal.displayName,
                    principal.status.apiName,
                    principal.source,
                    principal.issuer,
                    principal.subject,
                ) + (if (seen == null) emptyList() else listOf(vendor.instant(seen), vendor.instant(seen))) +
                    listOf(
                        vendor.instant(principal.updatedAt),
                        principal.version,
                        tenant,
                        vendor.uuid(principal.id),
                        expectedVersion,
                    ),
            ).update() == 1
    }

    private fun conditions(filter: PrincipalFilter): Pair<String, List<Any?>> {
        val clauses = mutableListOf("tenant_id = ?")
        val values = mutableListOf<Any?>(tenant)
        if (filter.statuses.isNotEmpty()) {
            clauses += "status in (" + filter.statuses.joinToString(", ") { "?" } + ")"
            values.addAll(filter.statuses.map { it.apiName })
        }
        filter.text?.takeIf { it.isNotEmpty() }?.let {
            // Ignoring case on both databases; the pattern's own wildcards are taken literally. The escape character is
            // '!', not a backslash, which MySQL string literals would take as an escape of their own.
            val pattern =
                "%" +
                    it
                        .lowercase(Locale.ROOT)
                        .replace("!", "!!")
                        .replace("%", "!%")
                        .replace("_", "!_") + "%"
            clauses += "(email like ? escape '!' or lower(display_name) like ? escape '!')"
            values += pattern
            values += pattern
        }
        filter.awaitingMove?.let { awaiting ->
            val issuer = awaiting.issuer
            when {
                issuer == null -> {
                    if (awaiting.waiting) clauses += "1 = 0"
                }

                awaiting.waiting -> {
                    clauses += "issuer = ?"
                    values += issuer
                }

                else -> {
                    clauses += "(issuer is null or issuer <> ?)"
                    values += issuer
                }
            }
        }
        return clauses.joinToString(" and ") to values
    }

    private fun one(
        condition: String,
        value: Any?,
    ): Principal? =
        jdbc
            .sql("$SELECT where tenant_id = ? and $condition")
            .params(listOf(tenant, value))
            .query(::principal)
            .optional()
            .orElse(null)

    private fun principal(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): Principal =
        Principal(
            checkNotNull(vendor.uuid(rs, "id")),
            checkNotNull(vendor.uuid(rs, "tenant_id")),
            rs.getString("email"),
            rs.getString("display_name"),
            checkNotNull(PrincipalStatus.of(rs.getString("status"))),
            rs.getString("source"),
            rs.getString("issuer"),
            rs.getString("subject"),
            vendor.instant(rs, "last_seen_at"),
            checkNotNull(vendor.instant(rs, "created_at")),
            checkNotNull(vendor.instant(rs, "updated_at")),
            rs.getString("version"),
        )

    private companion object {
        const val SELECT =
            "select id, tenant_id, email, display_name, status, source, issuer, subject, last_seen_at, created_at, updated_at, version " +
                "from eolent_identity_principal"
    }
}
