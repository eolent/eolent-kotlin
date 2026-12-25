package com.eolentislabs.eolent.kernel.mail

import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InboundMailMessageTest {
    private fun message(
        id: String = "<m1@mail.example.test>",
        from: String = "sender@example.test",
        to: List<String> = listOf("recipient@example.test"),
        cc: List<String> = emptyList(),
        attachments: List<InboundMailAttachment> = emptyList(),
    ) = InboundMailMessage(
        id,
        InboundMailAddress(from),
        to.map { InboundMailAddress(it) },
        "Subject",
        Instant.parse("2026-12-25T10:00:00Z"),
        attachments,
        cc = cc.map { InboundMailAddress(it) },
    )

    private fun pointers(message: InboundMailMessage) =
        assertFailsWith<ValidationException> { message.validate() }.items.map { (it.location as ProblemLocation.Pointer).pointer }

    @Test
    fun `a valid message passes, an attachment without its content too`() {
        message().validate()
        message(attachments = listOf(InboundMailAttachment("big.pdf", "application/pdf", 31_457_280))).validate()
        InboundMailMessage(
            "<m>",
            InboundMailAddress("a@b.example"),
            listOf(InboundMailAddress("c@d.example")),
            "",
            Instant.now(),
        ).validate()
    }

    @Test
    fun `each broken rule is its own item`() {
        assertEquals(listOf("/messageId"), pointers(message(id = " ")))
        assertEquals(listOf("/from"), pointers(message(from = "no address")))
        assertEquals(listOf("/to"), pointers(message(to = emptyList())))
        assertEquals(listOf("/to"), pointers(message(to = listOf("a@b.example", "x y@z.example"))))
        assertEquals(listOf("/cc"), pointers(message(cc = listOf("<a@b.example>"))))
        assertEquals(listOf("/attachments/0"), pointers(message(attachments = listOf(InboundMailAttachment("", "text/plain", 1)))))
        assertEquals(
            listOf("/attachments/1"),
            pointers(message(attachments = listOf(InboundMailAttachment("a", "t/p", 1), InboundMailAttachment("a", "t/p", -1)))),
        )
    }

    @Test
    fun `an inbound address is one plain mailbox`() {
        assertTrue(MailLimits.isInboundAddress("o'brien+tag=x@sub.example.test"))
        assertFalse(MailLimits.isInboundAddress("Anna <anna@example.test>"))
        assertFalse(MailLimits.isInboundAddress("a@b.example\r\nBcc: v@w.example"))
        assertFalse(MailLimits.isInboundAddress("a b@example.test"))
        assertFalse(MailLimits.isInboundAddress("@example.test"))
        assertFalse(MailLimits.isInboundAddress(null))
    }

    @Test
    fun `a message and an attachment name nothing of themselves when printed, and an attachment keeps its own bytes`() {
        assertEquals("InboundMailMessage", message().toString())
        val bytes = byteArrayOf(1, 2)
        val file = InboundMailAttachment("secret.txt", "text/plain", 2, bytes)
        assertEquals("InboundMailAttachment", file.toString())
        bytes[0] = 9
        assertEquals(1, file.content!![0].toInt())
        assertNull(InboundMailAttachment("a", "t/p", 1).content)
    }
}
