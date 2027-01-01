package com.eolentislabs.eolent.kernel.errors

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ErrorsTest {
    @Test
    fun `codes are dotted PascalCase with at least two segments`() {
        ErrorCode("Identity.Users.EmailTaken")
        ErrorCode("Eolent.Validation")
        ErrorCode("Invoicing.Invoice2.Posted")
        for (bad in listOf(
            "Eolent",
            "eolent.Validation",
            "Identity..Users",
            "Identity.users",
            "Identity.Users.",
            "Identity.2Users",
            "Ident-ity.X",
        )) {
            assertFailsWith<IllegalArgumentException>(bad) { ErrorCode(bad) }
        }
    }

    @Test
    fun `module codes never use the platform prefix`() {
        assertEquals(ErrorCode("Identity.Users.EmailTaken"), ErrorCode.module("Identity", "Users", "EmailTaken"))
        assertFailsWith<IllegalArgumentException> { ErrorCode.module("Eolent", "Mine") }
        assertFailsWith<IllegalArgumentException> { ErrorCode.module("Identity") }
        assertTrue(PlatformErrors.VALIDATION.code.isPlatform)
        assertFalse(ErrorCode("Identity.Users.EmailTaken").isPlatform)
    }

    @Test
    fun `the platform registry has two-segment codes, unique, with the statuses of the spec`() {
        val codes = PlatformErrors.ALL.map { it.code.value }
        assertEquals(codes.size, codes.toSet().size)
        assertTrue(codes.all { it.split('.').size == 2 && it.startsWith("Eolent.") })
        assertEquals(24, codes.size)
        assertEquals(409, PlatformErrors.DUPLICATE.status)
        assertEquals(409, PlatformErrors.EXTERNALLY_MANAGED.status)
        assertEquals(422, PlatformErrors.IDEMPOTENCY_KEY_REUSE.status)
        assertEquals(428, PlatformErrors.PRECONDITION_REQUIRED.status)
    }

    @Test
    fun `framework statuses without a row map to BadRequest or Internal, keeping the actual status`() {
        assertEquals(PlatformErrors.METHOD_NOT_ALLOWED, PlatformErrors.forStatus(405))
        assertEquals(
            ErrorType(ErrorCode("Eolent.BadRequest"), 409),
            PlatformErrors.forStatus(409),
            "a framework 409 is not ExternallyManaged",
        )
        assertEquals(ErrorType(ErrorCode("Eolent.BadRequest"), 418), PlatformErrors.forStatus(418))
        assertEquals(ErrorType(ErrorCode("Eolent.Internal"), 502), PlatformErrors.forStatus(502))
        assertEquals(PlatformErrors.UNAVAILABLE, PlatformErrors.forStatus(503))
    }

    @Test
    fun `an item that is printed names its arguments without their values`() {
        val item = ValidationItem(PlatformErrors.Items.INVALID, arguments = mapOf("email" to "jana@example.com"))
        assertTrue("email" in item.toString())
        assertFalse("jana" in item.toString() || "jana" in listOf(item).toString())
        assertFalse("jana" in ValidationException(listOf(item)).toString())
    }

    @Test
    fun `a module compiled before items had arguments still finds its constructors`() {
        // The code is a value class: in compiled code it is its text, and a constructor has a marker at its end.
        val earlier = listOf(String::class.java, ProblemLocation::class.java, String::class.java)
        val constructors =
            ValidationItem::class.java.declaredConstructors.map { it.parameterTypes.toList() }.filter {
                it.take(
                    3,
                ) == earlier
            }
        assertTrue(constructors.any { it.size == 4 && it[3].simpleName == "DefaultConstructorMarker" })
        // The one with the bit mask, which Kotlin calls when a parameter is left out.
        assertTrue(constructors.any { it.size == 5 && it[3] == Int::class.java })
    }

    @Test
    fun `validation errors need an item, cap at 100 and say so`() {
        assertFailsWith<IllegalArgumentException> { ValidationException(emptyList()) }
        val many = (1..150).map { ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/f$it")) }
        val e = ValidationException(many)
        assertEquals(100, e.items.size)
        assertTrue(e.truncated)
        assertFalse(ValidationException(many.take(100)).truncated)
        assertEquals(400, e.type.status)
    }

    @Test
    fun `pointers are JSON Pointers`() {
        ProblemLocation.Pointer("/lines/0/amount")
        ProblemLocation.Pointer("")
        ProblemLocation.Pointer("/a~0b/c~1d")
        assertFailsWith<IllegalArgumentException> { ProblemLocation.Pointer("email") }
        assertFailsWith<IllegalArgumentException> { ProblemLocation.Pointer("/a~2b") }
        assertFailsWith<IllegalArgumentException> { ProblemLocation.Pointer("/a~") }
    }

    @Test
    fun `module conditions are 403, 409 or 422 with a module code`() {
        ModuleException(ErrorType(ErrorCode("Approvals.Requests.OwnRequest"), 403))
        assertFailsWith<IllegalArgumentException> { ModuleException(ErrorType(ErrorCode("Eolent.Forbidden"), 403)) }
        ModuleException(ErrorType(ErrorCode("Identity.Users.EmailTaken"), 409))
        assertFailsWith<IllegalArgumentException> { ModuleException(ErrorType(ErrorCode("Eolent.Forbidden"), 409)) }
        assertFailsWith<IllegalArgumentException> { ModuleException(ErrorType(ErrorCode("Identity.Users.Gone"), 410)) }
        assertEquals("Eolent.NotFound", NotFoundException().type.code.value)
    }

    @Test
    fun `platform errors cannot stand in for the codes that have their own rules`() {
        PlatformException(PlatformErrors.FORBIDDEN)
        PlatformException(PlatformErrors.forStatus(418))
        assertFailsWith<IllegalArgumentException> { PlatformException(PlatformErrors.VALIDATION) }
        assertFailsWith<IllegalArgumentException> { PlatformException(PlatformErrors.NOT_FOUND, "exists in tenant X") }
        assertFailsWith<IllegalArgumentException> { PlatformException(ErrorType(ErrorCode("Identity.Users.EmailTaken"), 409)) }
        assertFailsWith<IllegalArgumentException> { PlatformException(ErrorType(ErrorCode("Eolent.Forbidden"), 500)) }
        assertFailsWith<IllegalArgumentException> { PlatformException(ErrorType(ErrorCode("Eolent.Invented"), 400)) }
        assertFailsWith<IllegalArgumentException> { PlatformException(ErrorType(PlatformErrors.Items.REQUIRED, 400)) }
        assertFailsWith<IllegalArgumentException> { PlatformException(ErrorType(ErrorCode("Eolent.BadRequest"), 500)) }
        PlatformException(PlatformErrors.forStatus(502))
    }

    @Test
    fun `every framework status has an exception, 404 being NotFoundException`() {
        assertTrue(PlatformErrors.exceptionFor(404) is NotFoundException)
        for (status in (400..599).filter { it != 404 }) {
            assertEquals(status, PlatformErrors.exceptionFor(status).type.status, "status $status")
        }
        assertFailsWith<IllegalArgumentException> { ProblemLocation.Parameter(" ") }
    }
}
