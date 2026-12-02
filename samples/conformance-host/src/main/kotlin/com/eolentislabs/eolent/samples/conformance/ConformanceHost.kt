package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.identity.application.IdentityRoleGrants
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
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
}

@SpringBootApplication(proxyBeanMethods = false)
open class ConformanceHost {
    /**
     * The tenants' users hold what the identity module gives them (eolent.identity.seed). Host roles are not built yet,
     * so the host principals' grants are still given here: the switching operator's host-level role names the switch and
     * the widget read permission, so it can read a tenant's widgets once it acts within the tenant
     * (eolent.access.host-principals-may-hold-tenant-permissions); the plain host principal holds none.
     */
    @Bean
    fun grants(stores: IdentityStores): RoleGrants {
        val identity = IdentityRoleGrants(stores.assignments)
        return object : RoleGrants by identity {
            override fun hostGrants(principalId: UUID) = if (principalId == Seed.HOST_SWITCH.id) Seed.OPERATOR else emptySet()
        }
    }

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

fun main(args: Array<String>) {
    runApplication<ConformanceHost>(*args)
}
