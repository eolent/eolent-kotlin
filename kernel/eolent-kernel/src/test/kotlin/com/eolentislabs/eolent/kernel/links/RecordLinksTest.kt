package com.eolentislabs.eolent.kernel.links

import com.eolentislabs.eolent.kernel.secrets.SecretProtector
import com.eolentislabs.eolent.kernel.secrets.SecretUnreadableException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordLinksTest {
    /** A protector that seals with the purpose and a key, as the real one does: another purpose or key does not open it. */
    private class TestProtector(
        private val key: String = "k1",
    ) : SecretProtector {
        override fun protect(
            purpose: String,
            value: String,
        ): String = "v1:$key:" + Base64.getEncoder().encodeToString("$purpose|$value".toByteArray())

        override fun unprotect(
            purpose: String,
            protected: String,
        ): String {
            val parts = protected.split(':', limit = 3)
            if (parts.size != 3 || parts[0] != "v1" || parts[1] != key) throw SecretUnreadableException("not readable")
            val plain = String(Base64.getDecoder().decode(parts[2]))
            if (!plain.startsWith("$purpose|")) throw SecretUnreadableException("not readable")
            return plain.removePrefix("$purpose|")
        }

        override fun needsReencryption(protected: String): Boolean = false
    }

    private val now = Instant.parse("2026-12-25T10:00:00Z")
    private val tenant = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
    private val record = UUID.fromString("0198c0de-0000-7000-8000-000000000001")

    private fun signer(
        at: Instant = now,
        key: String = "k1",
    ) = SecretRecordLinkSigner(TestProtector(key), Clock.fixed(at, ZoneOffset.UTC))

    @Test
    fun `a link opens its record for its purpose and names nothing else`() {
        val token = signer().sign("helpdesk.ticket", tenant, record, Duration.ofDays(7))
        assertTrue(token.all { it.isLetterOrDigit() || it == '-' || it == '_' }, "URL-safe")
        val link = signer(now.plusSeconds(60)).verify("helpdesk.ticket", token)
        assertEquals(RecordLinkStatus.VALID, link.status)
        assertEquals(tenant, link.tenantId)
        assertEquals(record, link.recordId)
        assertEquals(now.plus(Duration.ofDays(7)), link.expiresAt)
        assertEquals("RecordLink(VALID)", link.toString())
    }

    @Test
    fun `a link past its expiry is expired and still names the record`() {
        val token = signer().sign("helpdesk.ticket", tenant, record, Duration.ofHours(1))
        val link = signer(now.plus(Duration.ofHours(1))).verify("helpdesk.ticket", token)
        assertEquals(RecordLinkStatus.EXPIRED, link.status)
        assertEquals(record, link.recordId)
    }

    @Test
    fun `another purpose, another key, damage and garbage are invalid and name nothing`() {
        val token = signer().sign("helpdesk.ticket", tenant, record, Duration.ofDays(1))
        val invalid =
            listOf(
                signer().verify("helpdesk.reply", token),
                signer(key = "k2").verify("helpdesk.ticket", token),
                signer().verify("helpdesk.ticket", token.dropLast(3) + "AAA"),
                signer().verify("helpdesk.ticket", "not a token"),
                signer().verify("helpdesk.ticket", ""),
                signer().verify("helpdesk.ticket", Base64.getUrlEncoder().withoutPadding().encodeToString("v1:k1:***".toByteArray())),
            )
        invalid.forEach {
            assertEquals(RecordLinkStatus.INVALID, it.status)
            assertNull(it.tenantId)
            assertNull(it.recordId)
            assertNull(it.expiresAt)
        }
    }

    @Test
    fun `a payload that is not a tenant, a record and a time is invalid`() {
        val protector = TestProtector()

        fun verify(payload: String): RecordLinkStatus {
            val sealed = protector.protect("Eolent.RecordLinks.v1/p", payload)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(sealed.toByteArray())
            return SecretRecordLinkSigner(protector, Clock.fixed(now, ZoneOffset.UTC)).verify("p", token).status
        }
        val ids = "${tenant.toString().replace("-", "")}.${record.toString().replace("-", "")}"
        assertEquals(RecordLinkStatus.VALID, verify("$ids.${now.epochSecond + 5}"))
        assertEquals(RecordLinkStatus.INVALID, verify(ids))
        assertEquals(RecordLinkStatus.INVALID, verify("$ids.-5"))
        assertEquals(RecordLinkStatus.INVALID, verify("$ids.x"))
        assertEquals(RecordLinkStatus.INVALID, verify("nope.$ids.1"))
        assertEquals(RecordLinkStatus.INVALID, verify("$ids.99999999999999999999"))
    }

    @Test
    fun `a link refuses what it cannot carry`() {
        val signer = signer()
        assertFailsWith<IllegalArgumentException> { signer.sign(" ", tenant, record, Duration.ofDays(1)) }
        assertFailsWith<IllegalArgumentException> { signer.sign("p", UUID(0, 0), record, Duration.ofDays(1)) }
        assertFailsWith<IllegalArgumentException> { signer.sign("p", tenant, UUID(0, 0), Duration.ofDays(1)) }
        assertFailsWith<IllegalArgumentException> { signer.sign("p", tenant, record, Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { signer.sign("p", tenant, record, Duration.ofDays(367)) }
        assertTrue(signer.sign("p", tenant, record, RecordLinkSigner.MAXIMUM_LIFETIME).isNotEmpty())
        assertFailsWith<IllegalArgumentException> { RecordLink.of(RecordLinkStatus.INVALID, tenant, record, now) }
    }

    @Test
    fun `the signer without a key ring signs nothing and trusts nothing`() {
        val none = UnavailableRecordLinkSigner()
        assertFailsWith<IllegalStateException> { none.sign("p", tenant, record, Duration.ofDays(1)) }
        assertEquals(RecordLinkStatus.INVALID, none.verify("p", signer().sign("p", tenant, record, Duration.ofDays(1))).status)
        assertFalse(signer().sign("p", tenant, record, Duration.ofDays(1)) == signer().sign("p", tenant, record, Duration.ofDays(2)))
        assertNotEquals(signer().sign("p", tenant, record, Duration.ofDays(1)), "")
    }
}
