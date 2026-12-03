package com.eolentislabs.eolent.tenants.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.tenants.application.PendingAdministratorStore
import com.eolentislabs.eolent.tenants.application.ReleasedSlugStore
import com.eolentislabs.eolent.tenants.application.TenantPage
import com.eolentislabs.eolent.tenants.application.TenantPosition
import com.eolentislabs.eolent.tenants.application.TenantStore
import com.eolentislabs.eolent.tenants.domain.PendingAdministrator
import com.eolentislabs.eolent.tenants.domain.ReleasedSlug
import com.eolentislabs.eolent.tenants.domain.Tenant
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.util.Locale
import java.util.UUID

/**
 * The tenants' tables on plain JDBC. Every statement runs on the connection of the active transaction (the unit of work's),
 * so the changes commit with its events. The tables are not tenant-scoped: no tenant condition applies.
 */
public class JdbcTenantStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : TenantStore {
    override fun get(id: UUID): Tenant? =
        jdbc
            .sql("$SELECT where id = ?")
            .args(vendor.uuid(id))
            .query(::tenant)
            .optional()
            .orElse(null)

    override fun getMany(ids: Collection<UUID>): List<Tenant> {
        if (ids.isEmpty()) return emptyList()
        val marks = ids.joinToString(", ") { "?" }
        return jdbc
            .sql("$SELECT where id in ($marks)")
            .args(*ids.map(vendor::uuid).toTypedArray())
            .query(::tenant)
            .list()
    }

    override fun findBySlug(slug: String): Tenant? =
        jdbc
            .sql("$SELECT where slug = ?")
            .args(slug)
            .query(::tenant)
            .optional()
            .orElse(null)

    override fun list(
        limit: Int,
        after: TenantPosition?,
        status: TenantStatus?,
        text: String?,
    ): TenantPage {
        val (where, values) = conditions(status, text, after)
        val rows =
            jdbc
                .sql("$SELECT$where order by created_at desc, id desc limit ?")
                .args(*(values + (limit + 1)).toTypedArray())
                .query(::tenant)
                .list()
        return TenantPage(rows.take(limit), rows.size > limit)
    }

    override fun count(
        status: TenantStatus?,
        text: String?,
    ): Int {
        val (where, values) = conditions(status, text, null)
        return jdbc
            .sql("select count(*) from eolent_tenant$where")
            .args(*values.toTypedArray())
            .query(Int::class.java)
            .single()
    }

    override fun add(tenant: Tenant) {
        jdbc
            .sql(
                "insert into eolent_tenant (id, slug, name, status, suspended_at, created_at, updated_at, version) " +
                    "values (?, ?, ?, ?, ?, ?, ?, ?)",
            ).args(
                vendor.uuid(tenant.id),
                tenant.slug,
                tenant.name,
                status(tenant.status),
                vendor.instant(tenant.suspendedAt),
                vendor.instant(tenant.createdAt),
                vendor.instant(tenant.updatedAt),
                tenant.version,
            ).update()
    }

    override fun update(
        tenant: Tenant,
        expectedVersion: String,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_tenant set slug = ?, name = ?, status = ?, suspended_at = ?, updated_at = ?, version = ? " +
                    "where id = ? and version = ?",
            ).args(
                tenant.slug,
                tenant.name,
                status(tenant.status),
                vendor.instant(tenant.suspendedAt),
                vendor.instant(tenant.updatedAt),
                tenant.version,
                vendor.uuid(tenant.id),
                expectedVersion,
            ).update() == 1

    private fun conditions(
        status: TenantStatus?,
        text: String?,
        after: TenantPosition?,
    ): Pair<String, List<Any?>> {
        val clauses = mutableListOf<String>()
        val values = mutableListOf<Any?>()
        status?.let {
            clauses += "status = ?"
            values += status(it)
        }
        text?.takeIf { it.isNotEmpty() }?.let {
            // Ignoring case on both databases; the pattern's own wildcards are taken literally. The escape character is
            // '!', not a backslash, which MySQL string literals would take as an escape of their own.
            val pattern =
                "%" +
                    it
                        .lowercase(Locale.ROOT)
                        .replace("!", "!!")
                        .replace("%", "!%")
                        .replace("_", "!_") + "%"
            clauses += "(lower(slug) like ? escape '!' or lower(name) like ? escape '!')"
            values += pattern
            values += pattern
        }
        after?.let {
            clauses += "(created_at < ? or (created_at = ? and id < ?))"
            values += vendor.instant(it.createdAt)
            values += vendor.instant(it.createdAt)
            values += vendor.uuid(it.id)
        }
        return (if (clauses.isEmpty()) "" else " where " + clauses.joinToString(" and ")) to values
    }

    private fun tenant(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): Tenant =
        Tenant(
            checkNotNull(vendor.uuid(rs, "id")),
            rs.getString("slug"),
            rs.getString("name"),
            if (rs.getString("status") == SUSPENDED) TenantStatus.SUSPENDED else TenantStatus.ACTIVE,
            vendor.instant(rs, "suspended_at"),
            checkNotNull(vendor.instant(rs, "created_at")),
            checkNotNull(vendor.instant(rs, "updated_at")),
            rs.getString("version"),
        )

    private fun status(status: TenantStatus): String = if (status == TenantStatus.SUSPENDED) SUSPENDED else ACTIVE

    private companion object {
        const val SELECT = "select id, slug, name, status, suspended_at, created_at, updated_at, version from eolent_tenant"
        const val ACTIVE = "active"
        const val SUSPENDED = "suspended"
    }
}

/** The released slugs on plain JDBC, in the active transaction. */
public class JdbcReleasedSlugStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : ReleasedSlugStore {
    override fun get(slug: String): ReleasedSlug? =
        jdbc
            .sql("select slug, tenant_id, released_at from eolent_tenant_released_slug where slug = ?")
            .args(slug)
            .query { rs, _ ->
                ReleasedSlug(
                    rs.getString("slug"),
                    checkNotNull(vendor.uuid(rs, "tenant_id")),
                    checkNotNull(vendor.instant(rs, "released_at")),
                )
            }.optional()
            .orElse(null)

    override fun save(released: ReleasedSlug) {
        // An upsert: two renames that give up one slug at once do not fail on each other.
        val sql =
            when (vendor) {
                SqlVendor.POSTGRESQL -> {
                    "insert into eolent_tenant_released_slug (slug, tenant_id, released_at) values (?, ?, ?) " +
                        "on conflict (slug) do update set tenant_id = excluded.tenant_id, released_at = excluded.released_at"
                }

                SqlVendor.MYSQL -> {
                    "insert into eolent_tenant_released_slug (slug, tenant_id, released_at) values (?, ?, ?) as new " +
                        "on duplicate key update tenant_id = new.tenant_id, released_at = new.released_at"
                }
            }
        jdbc.sql(sql).args(released.slug, vendor.uuid(released.tenantId), vendor.instant(released.releasedAt)).update()
    }

    override fun remove(slug: String) {
        jdbc.sql("delete from eolent_tenant_released_slug where slug = ?").args(slug).update()
    }
}

/** The pending first administrators on plain JDBC, in the active transaction. */
public class JdbcPendingAdministratorStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : PendingAdministratorStore {
    override fun get(tenantId: UUID): PendingAdministrator? =
        jdbc
            .sql("select tenant_id, email, created_at from eolent_tenant_pending_administrator where tenant_id = ?")
            .args(vendor.uuid(tenantId))
            .query { rs, _ ->
                PendingAdministrator(
                    checkNotNull(vendor.uuid(rs, "tenant_id")),
                    rs.getString("email"),
                    checkNotNull(vendor.instant(rs, "created_at")),
                )
            }.optional()
            .orElse(null)

    override fun add(pending: PendingAdministrator) {
        jdbc
            .sql("insert into eolent_tenant_pending_administrator (tenant_id, email, created_at) values (?, ?, ?)")
            .args(vendor.uuid(pending.tenantId), pending.email, vendor.instant(pending.createdAt))
            .update()
    }

    override fun remove(tenantId: UUID) {
        jdbc.sql("delete from eolent_tenant_pending_administrator where tenant_id = ?").args(vendor.uuid(tenantId)).update()
    }

    override fun removeExpired(before: Instant) {
        jdbc.sql("delete from eolent_tenant_pending_administrator where created_at < ?").args(vendor.instant(before)).update()
    }
}

// JdbcClient's vararg takes no nulls from Kotlin; its list form does, and a null binds SQL NULL.
internal fun JdbcClient.StatementSpec.args(vararg values: Any?): JdbcClient.StatementSpec = params(values.toList())
