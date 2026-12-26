package com.eolentislabs.eolent.kernel.mail

import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MailMessageTest {
    private fun message(
        key: String = "k-1",
        to: List<String> = listOf("anna@example.test"),
        subject: String = "Hello",
        text: String = "Body",
        replyTo: String? = null,
    ) = MailMessage(key, to, subject, text, replyTo = replyTo)

    private fun pointers(message: MailMessage): List<String> =
        assertFailsWith<ValidationException> { message.validate() }.items.map { (it.location as ProblemLocation.Pointer).pointer }

    @Test
    fun `a valid message passes`() {
        message().validate()
        message(to = List(MailLimits.MAX_RECIPIENTS) { "a$it@example.test" }, replyTo = "boss@example.test").validate()
    }

    @Test
    fun `each broken rule is its own item`() {
        assertEquals(1, pointers(message(key = "")).size)
        assertEquals(1, pointers(message(key = "a".repeat(256))).size)
        assertEquals(1, pointers(message(key = "has space")).size)
        assertEquals(1, pointers(message(to = emptyList())).size)
        assertEquals(1, pointers(message(to = List(51) { "a$it@example.test" })).size)
        assertEquals(1, pointers(message(to = listOf("Anna <anna@example.test>"))).size)
        assertEquals(1, pointers(message(subject = "a\r\nBcc: b@example.test")).size)
        assertEquals(1, pointers(message(subject = " ")).size)
        assertEquals(1, pointers(message(subject = "s".repeat(256))).size)
        assertEquals(1, pointers(message(text = " ")).size)
        assertEquals(1, pointers(message(replyTo = "nope")).size)
        assertEquals(3, pointers(message(key = "", subject = "", text = "")).size)
    }

    @Test
    fun `an address is a plain dotted mailbox`() {
        for (good in listOf(
            "a@b.cz",
            "first.last+tag@sub.example.test",
            "a_b%c-d@x-y.example",
        )) {
            assertTrue(MailLimits.isAddress(good), good)
        }
        for (bad in listOf(
            "",
            "a",
            "a@b",
            "a@@b.cz",
            "a b@c.cz",
            "a@b.cz\n",
            "<a@b.cz>",
            "a@b.cz,c@d.cz",
            "\"a\"@b.cz",
            "a@-b.cz",
            "a".repeat(65) + "@b.cz",
        )) {
            assertFalse(MailLimits.isAddress(bad), bad)
        }
        assertFalse(MailLimits.isAddress(null))
    }

    @Test
    fun `the unavailable sender validates and queues nothing`() {
        assertEquals(MailQueueResult.NOT_AVAILABLE, UnavailableMailSender().queue(message()))
        assertFailsWith<ValidationException> { UnavailableMailSender().queue(message(to = emptyList())) }
    }

    @Test
    fun `a message names nothing of its content when printed`() {
        assertEquals("MailMessage(key=k-1)", message(subject = "Secret", text = "Secret").toString())
    }

    private fun rich(
        cc: List<String> = emptyList(),
        bcc: List<String> = emptyList(),
        attachments: List<MailAttachment> = emptyList(),
    ) = MailMessage("k-1", listOf("anna@example.test"), "Hello", "Body", cc = cc, bcc = bcc, attachments = attachments)

    private fun file(
        name: String = "report.txt",
        type: String = "text/plain",
        size: Int = 1,
    ) = MailAttachment(name, type, ByteArray(size))

    @Test
    fun `copies and attachments within the limits pass`() {
        rich(cc = listOf("b@example.test"), bcc = listOf("c@example.test"), attachments = listOf(file(), file("zpráva.txt"))).validate()
        rich(attachments = listOf(file(name = "n".repeat(255)))).validate()
        rich(attachments = listOf(file(size = MailLimits.MAX_ATTACHMENT_BYTES.toInt()))).validate()
        rich(attachments = List(MailLimits.MAX_ATTACHMENTS) { file("f$it.txt") }).validate()
    }

    @Test
    fun `the three lists together hold at most 50 addresses`() {
        fun many(
            tag: String,
            n: Int,
        ) = List(n) { "$tag$it@example.test" }
        assertEquals(
            listOf("/to"),
            pointers(MailMessage("k", many("t", 1) + many("u", 19), "s", "t", cc = many("c", 20), bcc = many("b", 11))),
        )
        MailMessage("k", many("t", 20), "s", "t", cc = many("c", 20), bcc = many("b", 10)).validate()
        assertEquals(listOf("/cc/0"), pointers(rich(cc = listOf("not an address"))))
        assertEquals(listOf("/bcc/0"), pointers(rich(bcc = listOf("x@example.test\r\nBcc: v@example.test"))))
    }

    @Test
    fun `an attachment that breaks a rule refuses the message`() {
        assertEquals(listOf("/attachments/0/name"), pointers(rich(attachments = listOf(file(name = "../etc/passwd")))))
        assertEquals(listOf("/attachments/0/name"), pointers(rich(attachments = listOf(file(name = "a\r\nb.txt")))))
        assertEquals(listOf("/attachments/0/name"), pointers(rich(attachments = listOf(file(name = "quote \"final\".txt")))))
        assertEquals(listOf("/attachments/0/name"), pointers(rich(attachments = listOf(file(name = "tab\there.txt")))))
        assertEquals(listOf("/attachments/0/name"), pointers(rich(attachments = listOf(file(name = "n".repeat(256))))))
        assertEquals(listOf("/attachments/0/name"), pointers(rich(attachments = listOf(file(name = "")))))
        assertEquals(listOf("/attachments/0/contentType"), pointers(rich(attachments = listOf(file(type = "text")))))
        assertEquals(listOf("/attachments/0/contentType"), pointers(rich(attachments = listOf(file(type = "text/plain; x=y")))))
        assertEquals(listOf("/attachments"), pointers(rich(attachments = List(6) { file("f$it.txt") })))
        assertEquals(
            listOf("/attachments"),
            pointers(rich(attachments = listOf(file(size = MailLimits.MAX_ATTACHMENT_BYTES.toInt() + 1)))),
        )
    }

    @Test
    fun `an address in two lists is one recipient of the envelope`() {
        val message =
            MailMessage(
                "k",
                listOf("a@example.test"),
                "s",
                "t",
                cc = listOf("B@example.test"),
                bcc = listOf("A@example.test", "b@example.test"),
            )
        assertEquals(listOf("a@example.test", "B@example.test"), message.envelopeRecipients())
    }

    @Test
    fun `an attachment names nothing of itself when printed, and compares by content`() {
        assertEquals("MailAttachment", MailAttachment("secret.txt", "text/plain", byteArrayOf(1)).toString())
        assertEquals(MailAttachment("a", "text/plain", byteArrayOf(1)), MailAttachment("a", "text/plain", byteArrayOf(1)))
        assertFalse(MailAttachment("a", "text/plain", byteArrayOf(1)) == MailAttachment("a", "text/plain", byteArrayOf(2)))
    }
}
