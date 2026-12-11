package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.ExternalCheck
import com.eolentislabs.eolent.identity.application.ExternalGrantRow
import com.eolentislabs.eolent.identity.application.ExternalGrantSource
import com.eolentislabs.eolent.identity.application.ExternalRoleGrants
import com.eolentislabs.eolent.identity.application.ExternalScope
import com.eolentislabs.eolent.identity.application.ExternalSubject
import com.eolentislabs.eolent.identity.application.ExternalSubjects
import com.eolentislabs.eolent.identity.application.GroupMappingCounts
import com.eolentislabs.eolent.identity.application.GroupMappingReports
import com.eolentislabs.eolent.identity.application.GroupSightingStore
import com.eolentislabs.eolent.identity.application.Sighting
import com.eolentislabs.eolent.identity.application.SightingKinds
import com.eolentislabs.eolent.identity.application.SightingUpdate
import com.eolentislabs.eolent.identity.application.TenantRoleCounts
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The external part of the report of the mapping: when the permission service last allowed each row of the mapping. */
class ExternalGrantsReportTest {
    private val tenant = UUID.randomUUID()
    private val user = UUID.randomUUID()
    private val clock = Clock.fixed(Instant.parse("2026-12-11T10:00:00Z"), ZoneOffset.UTC)
    private val rows =
        listOf(
            ExternalGrantRow(ExternalCheck("users", "view"), listOf("Identity.Users.Read"), ExternalScope.TENANT),
            ExternalGrantRow(ExternalCheck("operators", "manage"), listOf("Identity.HostOperators.Manage"), ExternalScope.HOST),
        )

    // An in-memory store: the recorder of the test writes straight through.
    private val sightings =
        object : GroupSightingStore {
            val all = mutableMapOf<Pair<String, String>, Sighting>()

            override fun upsert(
                updates: List<SightingUpdate>,
                now: Instant,
            ) {
                updates.forEach { u ->
                    val old = all[u.kind to u.name]
                    all[u.kind to u.name] =
                        Sighting(u.kind, u.name, (old?.tokens ?: 0) + u.tokens, if (u.seen) now else old?.lastSeenAt, now)
                }
            }

            override fun list(): List<Sighting> = all.values.toList()

            override fun ensureSince(now: Instant): Instant = now

            override fun prune(cutoff: Instant): Int = 0
        }

    private val identity =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> = emptySet()

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ): Boolean = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> = emptySet()

            override fun isHostAdministrator(principalId: UUID): Boolean = false
        }

    private val subjects =
        object : ExternalSubjects {
            override fun ofUser(
                tenantId: UUID,
                principalId: UUID,
            ): ExternalSubjects.Found = ExternalSubjects.Found.Known(ExternalSubject("https://idp.example", "person", tenantId), false)

            override fun ofOperator(operatorId: UUID): ExternalSubjects.Found? = null
        }

    private fun grants(allowed: Set<ExternalCheck>) =
        ExternalRoleGrants(
            identity,
            ExternalGrantSource { _, checks -> checks.filter { it in allowed }.toSet() },
            subjects,
            rows,
            clock,
            Duration.ZERO,
            // The recorder of the test writes through at once.
            writeThrough(),
        )

    private fun writeThrough() =
        object : com.eolentislabs.eolent.identity.application.GroupMappingRecorder {
            override fun recordToken(groups: Collection<String>?) = Unit

            override fun recordExternal(
                scope: ExternalScope,
                check: ExternalCheck,
                allowed: Boolean,
            ) {
                sightings.upsert(
                    listOf(
                        SightingUpdate(
                            SightingKinds.EXTERNAL,
                            com.eolentislabs.eolent.identity.application.GroupMappingReport
                                .externalKey(scope, check.resource, check.verb),
                            1,
                            allowed,
                        ),
                    ),
                    clock.instant(),
                )
            }
        }

    private fun report() =
        GroupMappingReports(
            sightings,
            object : GroupMappingCounts {
                override fun tenantRole(
                    tenantIds: Collection<UUID>,
                    roleName: String,
                ): TenantRoleCounts = TenantRoleCounts(0, 0)

                override fun hostHolders(roleName: String): Int = 0
            },
            emptyMap(),
            emptyMap(),
            "groups",
            rows,
            null,
            clock,
        ).get()

    @Test
    fun `the report shows when the service last allowed each row, and a row it never allowed has no time`() {
        grants(setOf(ExternalCheck("users", "view"))).tenantGrants(tenant, user)
        val report = checkNotNull(report().externalGrants)
        val users = report.first { it.resource == "users" }
        assertNotNull(users.lastAllowedAt, "the service allowed the row")
        assertEquals(1, users.answers)
        assertEquals(ExternalScope.TENANT, users.scope)
        assertEquals(listOf("Identity.Users.Read"), users.grants)
        // The host row is asked only of operators: nothing asked it here.
        assertNull(report.first { it.resource == "operators" }.lastAllowedAt)
    }

    @Test
    fun `a row the service denied is counted as an answer but has no allowed time`() {
        grants(emptySet()).tenantGrants(tenant, user)
        val users = checkNotNull(report().externalGrants).first { it.resource == "users" }
        assertEquals(1, users.answers)
        assertNull(users.lastAllowedAt)
    }
}
