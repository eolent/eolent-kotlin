package com.eolentislabs.eolent.kernel.outgoing

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

// This module's tests have only the core kernel, as an application layer has: a use case catches the failure of an
// outgoing call and switches on its kind without eolent-kernel-http (hub plan collection-actions-and-failure-kinds, decision 5).
class OutgoingCallFailureTest {
    private fun interface SupplierClient {
        fun confirm(reference: String): String
    }

    // The use case: the client of the infrastructure layer lets the kernel's failure through; the use case decides.
    private class ConfirmBooking(
        private val supplier: SupplierClient,
    ) {
        fun confirm(reference: String): String =
            try {
                supplier.confirm(reference)
            } catch (failure: OutgoingCallFailure) {
                when (failure.kind) {
                    // The supplier may have done the work: check later.
                    OutgoingCallFailureKind.NoAnswer -> "unknown"

                    // The supplier answered and did not do it.
                    OutgoingCallFailureKind.Refused -> "refused ${failure.status}"

                    OutgoingCallFailureKind.NotConfigured, OutgoingCallFailureKind.CircuitOpen -> throw failure
                }
            }
    }

    private fun failing(failure: OutgoingCallFailure) = ConfirmBooking { throw failure }

    @Test
    fun `a use case catches the failure and switches on its kind`() {
        assertEquals("confirmed", ConfirmBooking { "confirmed" }.confirm("B-1"))
        assertEquals("unknown", failing(OutgoingCallFailure(OutgoingCallFailureKind.NoAnswer, "No answer.")).confirm("B-1"))
        val refused = OutgoingCallFailure(OutgoingCallFailureKind.Refused, "Refused.", client = "supplier", status = 409)
        assertEquals("refused 409", failing(refused).confirm("B-1"))
    }

    @Test
    fun `an uncaught failure is 503 Eolent Unavailable`() {
        val failure = OutgoingCallFailure(OutgoingCallFailureKind.CircuitOpen, "The circuit is open.", client = "supplier")
        val thrown = runCatching { failing(failure).confirm("B-1") }.exceptionOrNull()
        assertSame(failure, thrown)
        assertEquals(PlatformErrors.UNAVAILABLE, (thrown as EolentException).type)
    }
}
