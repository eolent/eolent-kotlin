package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyRecord
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The tenants and principals of conformance/fixtures: the same ids as the hub's example fixtures. */
object Seed {
    val ALPHA = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
    val BETA = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")
    val TENANT_A = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), ALPHA.id)
    val TENANT_B = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000b"), BETA.id)
    val TENANT_A_LIMITED = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000a1"), ALPHA.id)
    val HOST = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-0000000000f0"))
    val HOST_SWITCH = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-0000000000f1"))

    /** The environment variables of the fixtures file and the principal each names. */
    val PRINCIPALS =
        linkedMapOf(
            "EOLENT_TOKEN_TENANT_A" to TENANT_A,
            "EOLENT_TOKEN_TENANT_B" to TENANT_B,
            "EOLENT_TOKEN_TENANT_A_LIMITED" to TENANT_A_LIMITED,
            "EOLENT_TOKEN_HOST" to HOST,
            "EOLENT_TOKEN_HOST_SWITCH" to HOST_SWITCH,
        )

    val OPERATOR: Set<PermissionName> = setOf("Tenants.Tenants.Switch", "Widgets.Widgets.Read").map(::PermissionName).toSet()

    val WIDGETS: Set<PermissionName> =
        setOf("Widgets.Widgets", "Widgets.Widgets.Read", "Widgets.Widgets.Create", "Widgets.Widgets.Update").map(::PermissionName).toSet()
}

@SpringBootApplication(proxyBeanMethods = false)
open class ConformanceHost {
    @Bean
    fun tenants(): TenantDirectory =
        object : TenantDirectory {
            private val all = listOf(Seed.ALPHA, Seed.BETA)

            override fun findById(id: UUID) = all.firstOrNull { it.id == id }

            override fun findBySlug(slug: String) = all.firstOrNull { it.slug == slug }
        }

    /**
     * The users of each tenant hold every widget permission; the limited user and the plain host principal hold none.
     * The switching operator's host-level role also names the widget read permission, so it can read a tenant's widgets
     * once it acts within the tenant (eolent.access.host-principals-may-hold-tenant-permissions).
     */
    @Bean
    fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ) = if (principalId == Seed.TENANT_A.id || principalId == Seed.TENANT_B.id) Seed.WIDGETS else emptySet()

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID) = if (principalId == Seed.HOST_SWITCH.id) Seed.OPERATOR else emptySet()

            override fun isHostAdministrator(principalId: UUID) = false
        }

    @Bean
    fun idempotency(): IdempotencyStore = MemoryIdempotencyStore()

    /** Writes each principal's token to the file the CI job reads (EOLENT_SAMPLE_TOKENS_FILE), as KEY=value lines. */
    @Bean
    fun tokensFile(
        tokens: OwnTokenIssuer,
        @Value("\${EOLENT_SAMPLE_TOKENS_FILE:}") file: String,
    ): ApplicationRunner =
        ApplicationRunner {
            if (file.isNotBlank()) {
                Files.writeString(
                    Path.of(file),
                    Seed.PRINCIPALS.entries.joinToString("\n", postfix = "\n") { (name, caller) -> "$name=${tokens.issue(caller)}" },
                )
            }
        }
}

/**
 * An idempotency store in memory. A real store saves the claim with the unit of work and detects a lost race at the
 * commit; this sample has no transactions, so its claim exists at once and a second claim of a key is refused.
 */
class MemoryIdempotencyStore : IdempotencyStore {
    private val records = ConcurrentHashMap<Pair<String, String>, IdempotencyRecord>()

    override fun find(
        subject: String,
        key: String,
    ) = records[subject to key]

    override fun claim(
        subject: String,
        key: String,
        requestHash: String,
    ) {
        // Atomic: of two requests with one key, the second is refused here and answered from the first.
        if (records.putIfAbsent(subject to key, IdempotencyRecord(requestHash, null)) != null) throw IdempotencyConflictException()
    }

    override fun complete(
        subject: String,
        key: String,
        response: IdempotencyResponse,
    ): Boolean {
        val claimed = records[subject to key] ?: return false
        records[subject to key] = IdempotencyRecord(claimed.requestHash, response)
        return true
    }

    override fun release(
        subject: String,
        key: String,
    ) {
        records.remove(subject to key)
    }
}

fun main(args: Array<String>) {
    runApplication<ConformanceHost>(*args)
}
