package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RecordOwnershipTest {
    private val own = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val writeAll = "Notes.Folders.WriteAll"

    private val departments =
        object : DepartmentMembership {
            override fun departmentsOf(userId: UUID): Set<UUID> = setOf(own)

            override fun isActive(departmentId: UUID): Boolean = departmentId == own || departmentId == other
        }

    private fun <T> asCaller(
        departmentIds: Set<UUID>,
        held: Set<String> = emptySet(),
        block: () -> T,
    ): T = RecordScopes.run(RecordScope(UUID.randomUUID(), departmentIds, held), block)

    private fun items(failure: ValidationException): List<String> = failure.items.map { it.code.value }

    @Test
    fun `a caller of one department names none and gets it`() {
        assertEquals(own, asCaller(setOf(own)) { RecordOwnership.chooseDepartment(departments, writeAll, null) })
    }

    @Test
    fun `no department or several, and none named, is required`() {
        for (ids in listOf(emptySet(), setOf(own, other))) {
            val refused =
                assertFailsWith<ValidationException> { asCaller(ids) { RecordOwnership.chooseDepartment(departments, writeAll, null) } }
            assertEquals(listOf(PlatformErrors.Items.REQUIRED.value), items(refused))
        }
    }

    @Test
    fun `a department the caller is not in is unknown, unless the caller holds writeAll and it is active`() {
        val refused =
            assertFailsWith<ValidationException> { asCaller(setOf(own)) { RecordOwnership.chooseDepartment(departments, writeAll, other) } }
        assertEquals(listOf(PlatformErrors.Items.UNKNOWN_VALUE.value), items(refused))
        assertEquals(other, asCaller(setOf(own), setOf(writeAll)) { RecordOwnership.chooseDepartment(departments, writeAll, other) })
        assertFailsWith<ValidationException> {
            asCaller(setOf(own), setOf(writeAll)) { RecordOwnership.chooseDepartment(departments, writeAll, UUID.randomUUID()) }
        }
    }

    @Test
    fun `giving a record away needs writeAll and an active department`() {
        assertEquals(own, asCaller(setOf(own)) { RecordOwnership.giveAway(departments, writeAll, own, own) })
        assertFailsWith<PlatformException> { asCaller(setOf(own)) { RecordOwnership.giveAway(departments, writeAll, own, other) } }
        assertEquals(other, asCaller(emptySet(), setOf(writeAll)) { RecordOwnership.giveAway(departments, writeAll, own, other) })
        assertFailsWith<ValidationException> {
            asCaller(emptySet(), setOf(writeAll)) { RecordOwnership.giveAway(departments, writeAll, own, UUID.randomUUID()) }
        }
        assertFailsWith<ValidationException> {
            asCaller(emptySet(), setOf(writeAll)) { RecordOwnership.giveAway(departments, writeAll, own, null) }
        }
    }
}
