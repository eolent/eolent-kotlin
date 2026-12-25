package com.eolentislabs.eolent.web.incoming

import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.mail.InboundMailHandler
import com.eolentislabs.eolent.kernel.mail.MailLimits
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("StringShouldBeRawString") // JSON fragments edited by replace: the escapes are the point
class InboundMailTest {
    private val json = JsonMapper.builder().build()
    private val neutral = NeutralInboundMailAdapter()
    private val postmark = PostmarkInboundMailAdapter()

    private fun neutral(data: String) = neutral.parse(json.readTree("""{"type":"mail.received","data":$data}"""))

    private val minimal =
        """{"messageId":"<m1@x.test>","from":{"address":"a@x.test","name":"A"},"to":[{"address":"b@x.test"}],"subject":"S",""" +
            """"receivedAt":"2026-12-25T10:00:00Z","attachments":[]}"""

    @Test
    fun `the neutral message is read as it is, and its message id is the event id`() {
        val message =
            neutral(
                """{"messageId":"<m1@x.test>","inReplyTo":"<m0@x.test>","references":["<m0@x.test>"],""" +
                    """"from":{"address":"a@x.test","name":"A"},""" +
                    """"to":[{"address":"b@x.test"}],"cc":[{"address":"c@x.test"}],"subject":"S","text":"T","html":"<p>T</p>",""" +
                    """"receivedAt":"2026-12-25T10:00:00Z","attachments":[""" +
                    """{"name":"a.txt","contentType":"text/plain","size":1,"contentBase64":"eA=="},""" +
                    """{"name":"big.pdf","contentType":"application/pdf","size":31457280}]}""",
            )
        message.validate()
        assertEquals("/data/messageId", neutral.eventIdPointer)
        assertEquals("<m1@x.test>", message.messageId)
        assertEquals("A", message.from.name)
        assertEquals(listOf("<m0@x.test>"), message.references)
        assertEquals(Instant.parse("2026-12-25T10:00:00Z"), message.receivedAt)
        assertEquals("x", String(message.attachments[0].content!!))
        assertNull(message.attachments[1].content)
        assertEquals(31457280, message.attachments[1].size)
    }

    @Test
    fun `a message that is not a neutral inbound message is a validation error`() {
        fun bad(data: String) = assertFailsWith<ValidationException> { neutral(data).validate() }
        bad(minimal.replace("\"messageId\":\"<m1@x.test>\",", ""))
        bad(minimal.replace("{\"address\":\"a@x.test\",\"name\":\"A\"}", "{\"name\":\"no address\"}"))
        bad(minimal.replace("[{\"address\":\"b@x.test\"}]", "[]"))
        bad(minimal.replace("\"attachments\":[]", "\"attachments\":[{\"name\":\"a.txt\",\"contentType\":\"text/plain\"}]"))
        assertFailsWith<ValidationException> { neutral(minimal.replace("2026-12-25T10:00:00Z", "yesterday")) }
        val withBadReference = minimal.replace("\"attachments\":[]", "\"references\":[1],\"attachments\":[]")
        assertFailsWith<ValidationException> { neutral(withBadReference) }
        assertFailsWith<ValidationException> { neutral.parse(json.readTree("""{"type":"other","data":$minimal}""")) }
        val notBase64 = "\"attachments\":[{\"name\":\"a\",\"contentType\":\"t/p\",\"size\":1,\"contentBase64\":\"***\"}]"
        assertFailsWith<ValidationException> { neutral(minimal.replace("\"attachments\":[]", notBase64)) }
    }

    private fun postmarkBody(attachments: String = "[]") =
        json.readTree(
            """{"MessageID":"provider-id","FromFull":{"Email":"a@x.test","Name":"A"},"ToFull":[{"Email":"b@x.test","Name":""}],""" +
                """"CcFull":[{"Email":"c@x.test","Name":"C"}],"Subject":"S",""" +
                """"Date":"Fri, 25 Dec 2026 10:00:00 +0000","TextBody":"T","HtmlBody":"",""" +
                """"Headers":[{"Name":"Message-ID","Value":"<real@x.test>"},{"Name":"In-Reply-To","Value":"<m0@x.test>"},""" +
                """{"Name":"References","Value":"<m-1@x.test> <m0@x.test>"}],"Attachments":$attachments}""",
        )

    @Test
    fun `a Postmark payload is mapped, with the provider's MessageID as the id and no empty bodies`() {
        val message = postmark.parse(postmarkBody())
        message.validate()
        assertEquals("provider-id", message.messageId)
        assertEquals("/MessageID", postmark.eventIdPointer)
        assertEquals("<m0@x.test>".trim('<', '>'), message.inReplyTo)
        assertEquals(listOf("m-1@x.test", "m0@x.test"), message.references)
        assertEquals(listOf("b@x.test"), message.to.map { it.address })
        assertNull(message.to[0].name)
        assertEquals("T", message.text)
        assertNull(message.html)
        assertEquals(Instant.parse("2026-12-25T10:00:00Z"), message.receivedAt)
    }

    @Test
    fun `Postmark attachments keep their content up to the cap, and the rest stay as name, type and size`() {
        fun file(
            name: String,
            bytes: Int,
        ): String {
            val content = Base64.getEncoder().encodeToString(ByteArray(bytes))
            return """{"Name":"$name","ContentType":"text/plain","ContentLength":$bytes,"Content":"$content"}"""
        }
        val six = (1..6).joinToString(",", "[", "]") { file("f$it.txt", 1) }
        val many = postmark.parse(postmarkBody(six)).attachments
        assertEquals(6, many.size)
        assertEquals(List(MailLimits.MAX_ATTACHMENTS) { true } + false, many.map { it.content != null })
        assertEquals(1, many[5].size)
        // A declared size is never trusted for the cap: the bytes that arrive are counted.
        val big = (MailLimits.MAX_ATTACHMENT_BYTES.toInt() / 2) + 1
        val three = postmark.parse(postmarkBody("[${file("a", big)},${file("b", big)},${file("c", 1)}]")).attachments
        assertEquals(listOf(true, false, true), three.map { it.content != null })
        assertEquals(big.toLong(), three[1].size)
    }

    @Test
    fun `an endpoint reads its event id from the body and needs a handler`() {
        val tenant = IncomingTenant.Bound(UUID.randomUUID())
        val handlers = listOf(InboundMailHandler { _, _ -> })
        val basic = IncomingVerification.Basic("u")
        val endpoint = InboundMail.endpoint("mail", "/hooks/mail", tenant, basic, "Mail.Secret", neutral, handlers)
        assertEquals(InboundMail.DEFAULT_MAX_BODY, endpoint.maxBodyBytes)
        assertTrue(endpoint.eventId is IncomingEventId.JsonField)
        assertFailsWith<IllegalArgumentException> {
            InboundMail.endpoint("mail", "/hooks/mail", tenant, IncomingVerification.Basic("u"), "Mail.Secret", neutral, emptyList())
        }
        assertFailsWith<IllegalArgumentException> { IncomingVerification.Basic("a:b") }
        assertFailsWith<IllegalArgumentException> { IncomingVerification.Basic("") }
    }

    private fun basic(
        user: String,
        password: String,
    ) = mapOf("authorization" to "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray()))

    private fun verifies(
        headers: Map<String, String>,
        secret: String = "s3cret",
    ) = Signatures.verify(IncomingVerification.Basic("conformance"), secret, headers, ByteArray(0), Instant.now(), Duration.ofMinutes(5))

    @Test
    fun `Basic credentials verify the user and the password, from the Authorization header only`() {
        assertTrue(verifies(basic("conformance", "s3cret")))
        assertTrue(verifies(mapOf("authorization" to "basic " + Base64.getEncoder().encodeToString("conformance:s3cret".toByteArray()))))
        assertFalse(verifies(basic("conformance", "wrong")))
        assertFalse(verifies(basic("someone", "s3cret")))
        assertFalse(verifies(emptyMap()))
        assertFalse(verifies(mapOf("authorization" to "Bearer abc")))
        assertFalse(verifies(mapOf("authorization" to "Basic !!!")))
        assertFalse(verifies(mapOf("authorization" to "Basic " + Base64.getEncoder().encodeToString("no-colon".toByteArray()))))
        // No secret set is a failed verification, never a pass with an empty password.
        assertFalse(verifies(basic("conformance", ""), secret = ""))
        assertEquals("Basic", IncomingVerification.Basic("conformance").toString())
    }

    @Test
    fun `the neutral adapter keeps content for 5 files and 10 MiB together, and the rest as name, type and size`() {
        fun file(
            name: String,
            bytes: Int,
        ): String {
            val content = Base64.getEncoder().encodeToString(ByteArray(bytes))
            return """{"name":"$name","contentType":"text/plain","size":$bytes,"contentBase64":"$content"}"""
        }
        val six = (1..6).joinToString(",") { file("f$it.txt", 1) }
        val many = neutral(minimal.replace("\"attachments\":[]", "\"attachments\":[$six]")).attachments
        assertEquals(List(MailLimits.MAX_ATTACHMENTS) { true } + false, many.map { it.content != null })
        val big = (MailLimits.MAX_ATTACHMENT_BYTES.toInt() / 2) + 1
        val sized = minimal.replace("\"attachments\":[]", "\"attachments\":[${file("a", big)},${file("b", big)}]")
        assertEquals(listOf(true, false), neutral(sized).attachments.map { it.content != null })
    }
}
