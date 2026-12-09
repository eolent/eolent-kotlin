package com.eolentislabs.eolent.web.incoming

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFailsWith

class IncomingWebhookEndpointTest {
    private fun endpoint(eventId: IncomingEventId) =
        IncomingWebhookEndpoint(
            name = "partner",
            path = "/hooks/partner",
            tenant = IncomingTenant.Bound(UUID.randomUUID()),
            verification = IncomingVerification.Hmac(header = "X-Signature"),
            secretSetting = "Partner.Hooks.Secret",
            eventId = eventId,
        ) { _, _ -> IncomingWebhookResponse() }

    @Test
    fun `an HMAC endpoint takes its event id from the signed body, never from a header`() {
        assertFailsWith<IllegalArgumentException> { endpoint(IncomingEventId.Header()) }
        endpoint(IncomingEventId.JsonField("/id"))
    }
}
