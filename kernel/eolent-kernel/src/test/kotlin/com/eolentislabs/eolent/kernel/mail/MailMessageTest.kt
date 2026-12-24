package com.eolentislabs.eolent.kernel.mail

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
        assertFailsWith<ValidationException> { message.validate() }.items.map { it.location.toString() }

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
}
