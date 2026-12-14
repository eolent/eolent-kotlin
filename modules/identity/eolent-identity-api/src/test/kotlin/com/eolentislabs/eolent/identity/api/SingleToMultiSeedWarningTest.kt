package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.tenants.api.TenantsAutoConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.SpringApplication
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.DynamicPropertyRegistry
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val FORMER_BUILT_IN_TENANT = "7c2e9d10-4b8a-4f6e-9a35-1d0c8b7e5f21"
private const val OTHER_TENANT = "0e4a6b8c-2d1f-4a3b-8c5d-9e7f1a2b3c4d"

private object MatchingSeedDatabase : DatabaseOfItsOwn()

private object WrongSeedDatabase : DatabaseOfItsOwn()

/**
 * The start-up warning of the tenants module when a database moved from `single` to `multi` holds data under a tenant
 * id that no tenant has (docs/plans/single-mode-tenancy.md, K-S5): the seed with the former built-in tenant's id is
 * silent, a seed with another id warns, naming the id the data uses. The move itself is [SingleToMultiTest].
 */
@ExtendWith(OutputCaptureExtension::class)
class SingleToMultiSeedWarningTest {
    private fun arguments(
        database: DatabaseOfItsOwn,
        vararg settings: String,
    ): Array<String> {
        val properties = mutableMapOf<String, String>()
        database.register(DynamicPropertyRegistry { name, value -> properties[name] = value.get().toString() })
        return (
            properties.map { (name, value) -> "--$name=$value" } +
                listOf("--server.port=0", "--eolent.identity.seed=", "--eolent.identity.host-seed=") +
                settings
        ).toTypedArray()
    }

    /** One run of the host as `single` that leaves data (the first administrator's invitation) under the built-in tenant. */
    private fun runSingle(database: DatabaseOfItsOwn) {
        SpringApplication(WithoutTenantsApplication::class.java)
            .run(
                *arguments(
                    database,
                    "--spring.autoconfigure.exclude=${TenantsAutoConfiguration::class.java.name}",
                    "--eolent.tenancy.mode=single",
                    "--eolent.tenancy.built-in-tenant-id=$FORMER_BUILT_IN_TENANT",
                    "--eolent.tenancy.built-in-tenant-name=Acme",
                    "--eolent.identity.bootstrap.tenant-administrators[0]=owner@warning.example",
                ),
            ).close()
    }

    /** Starts the host as `multi` with the seed [seedId]. */
    private fun runMulti(
        database: DatabaseOfItsOwn,
        seedId: String,
    ) {
        SpringApplication(IdentityTestApplication::class.java)
            .run(
                *arguments(
                    database,
                    "--eolent.tenants.seed[0].id=$seedId",
                    "--eolent.tenants.seed[0].slug=acme",
                    "--eolent.tenants.seed[0].name=Acme",
                ),
            ).close()
    }

    @Test
    fun `a seed with the former built-in tenant's id does not warn`(output: CapturedOutput) {
        runSingle(MatchingSeedDatabase)
        runMulti(MatchingSeedDatabase, FORMER_BUILT_IN_TENANT)
        assertFalse("moved from single to multi" in output.all, output.all)
        assertFalse("Could not check the tenant ids" in output.all, output.all)
        // The host started and seeded the tenant; the warning test below shows the same check does warn.
        assertTrue("Started " in output.all, output.all)
    }

    @Test
    fun `a seed with another id warns with the id the data uses and the host still starts`(output: CapturedOutput) {
        runSingle(WrongSeedDatabase)
        runMulti(WrongSeedDatabase, OTHER_TENANT)
        val warning = output.all.lines().singleOrNull { "WARN" in it && "moved from single to multi" in it }
        assertNotNull(warning, output.all)
        assertTrue("tenant id $FORMER_BUILT_IN_TENANT " in warning, warning)
        assertTrue("SEED_0_ID" in warning, warning)
    }
}
