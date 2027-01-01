package com.eolentislabs.eolent.kernel.events

import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EventEnvelopeTest {
    // The example of hub spec/events.md section 4.
    private val example =
        """
        {
          "specversion": "1.0",
          "id": "a1b2c3d4-0000-4000-8000-000000000001",
          "source": "urn:eolent:module:identity",
          "type": "identity.user.created",
          "time": "2026-11-19T09:30:12Z",
          "datacontenttype": "application/json",
          "subject": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d",
          "tenantid": "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10",
          "traceparent": "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
          "actortype": "user",
          "actorid": "2c4e6a80-1f3b-4d5c-8e7a-9b0c1d2e3f40",
          "data": { "email": "jana@example.com", "displayName": "Jana Novakova" }
        }
        """

    @Test
    fun `the example of the specification reads, and writes back as the same JSON`() {
        val event = EventEnvelope.fromJson(example)
        assertEquals("identity", event.module)
        assertEquals(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), event.context.tenantId)
        assertEquals(ActorType.USER, event.context.actorType)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", event.trace.traceId)
        val mapper = JsonMapper.builder().build()
        assertEquals(mapper.readTree(example), mapper.readTree(event.toJson()))
        assertEquals(event, EventEnvelope.fromJson(event.toJson()))
    }

    @Test
    fun `an agent event and the optional attributes survive the round trip`() {
        val json =
            example
                .replace(""""actortype": "user"""", """"actortype": "agent", "onbehalfof": "0f9d3c5e-5a77-4f86-9d1c-2f1b2f0c9a11"""")
                .replace(""""subject"""", """"tracestate": "a=1", "dataschema": "https://x.example/s.json", "subject"""")
        val event = EventEnvelope.fromJson(json)
        assertEquals(UUID.fromString("0f9d3c5e-5a77-4f86-9d1c-2f1b2f0c9a11"), event.context.onBehalfOf)
        assertEquals("a=1", event.trace.tracestate)
        assertEquals(event, EventEnvelope.fromJson(event.toJson()))
    }

    @Test
    fun `attributes the profile does not define are ignored`() {
        val event = EventEnvelope.fromJson(example.replace("\"subject\"", "\"identityscope\": \"admin\", \"subject\""))
        assertFalse("identityscope" in event.toJson())
    }

    @Test
    fun `an event without a tenant has no tenantid`() {
        val event = EventEnvelope.fromJson(example.replace("\"tenantid\": \"6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10\",", ""))
        assertNull(event.context.tenantId)
        assertFalse("tenantid" in event.toJson())
    }

    @Test
    fun `text that is not an Eolent event is refused with the reason`() {
        val cases =
            mapOf(
                "not json" to "not JSON",
                "[]" to "a JSON object",
                example.replace("\"specversion\": \"1.0\"", "\"specversion\": \"0.3\"") to "specversion",
                example.replace("\"traceparent\"", "\"x\"") to "\"traceparent\" is missing",
                example.replace("00-4bf9", "ff-4bf9") to "not a W3C traceparent",
                example.replace("\"actortype\": \"user\"", "\"actortype\": \"robot\"") to "\"robot\"",
                example.replace("\"actorid\": \"2c4e6a80-1f3b-4d5c-8e7a-9b0c1d2e3f40\"", "\"actorid\": 7") to "\"actorid\" is not a string",
                example.replace("\"time\": \"2026-11-19T09:30:12Z\"", "\"time\": \"yesterday\"") to "RFC 3339",
                example.replace("urn:eolent:module:identity", "urn:other") to "does not name a module",
                example.replace("\"data\": {", "\"data\": [], \"x\": {") to "\"data\" is not a JSON object",
                example.replace("\"subject\"", "\"id\": \"again\", \"subject\"") to "not JSON",
            )
        for ((json, reason) in cases) {
            val failure = assertFailsWith<EventFormatException>(reason) { EventEnvelope.fromJson(json) }
            assertTrue(reason in failure.message.orEmpty(), "expected <$reason> in <${failure.message}>")
        }
    }

    @Test
    fun `a traceparent follows the W3C format`() {
        assertTrue(TraceContext.isValidTraceparent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
        assertFalse(TraceContext.isValidTraceparent("00-00000000000000000000000000000000-00f067aa0ba902b7-01"))
        assertFalse(TraceContext.isValidTraceparent("00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01"))
        assertFalse(TraceContext.isValidTraceparent("00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01"))
        assertTrue(TraceContext.isValidTraceparent(TraceContext.newTrace().traceparent))
        // A later version parses as 00 and may carry more fields; 00 itself may not, and ff is never valid.
        assertTrue(TraceContext.isValidTraceparent("01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
        assertTrue(TraceContext.isValidTraceparent("cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-future"))
        assertFalse(TraceContext.isValidTraceparent("cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01future"))
        assertFalse(TraceContext.isValidTraceparent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-x"))
        assertFalse(TraceContext.isValidTraceparent("ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", TraceContext("cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-x").traceId)
    }

    @Test
    fun `an outside source may be anything but the application's own, however it is written`() {
        val own = EventEnvelope.fromJson(example)
        assertEquals("", own.copy(source = "urn:partner:shop").module)
        for (source in listOf("urn:eolent:other", "URN:EOLENT:module:x", "urn:eolent%3Amodule:x", "urn%3aeolent:module:x", "")) {
            assertFailsWith<IllegalArgumentException>(source) { own.copy(source = source) }
        }
        assertTrue(EventEnvelope.isReservedSource("%75rn:Eolent%3Amodule:identity"))
    }
}
