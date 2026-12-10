package com.eolentislabs.eolent.webhooks.application

import com.eolentislabs.eolent.kernel.secrets.SecretColumn
import com.eolentislabs.eolent.kernel.secrets.SecretPurposes

/**
 * The secret columns of the webhooks module (hub `spec/settings.md` section 2a, ADR 0026): the current and the previous
 * signing secret of a subscription. Tenant and host subscriptions share the table, so the columns belong to the host
 * jobs and one entity name serves both. Each value was protected under [SecretPurposes.WEBHOOK_SUBSCRIPTION] before,
 * which is read as a legacy purpose until the re-encryption job has rewritten the rows.
 */
public object WebhookSecrets {
    public val CURRENT: SecretColumn = column("secret", "secret_protected")
    public val PREVIOUS: SecretColumn = column("previousSecret", "previous_secret_protected")

    private fun column(
        property: String,
        column: String,
    ): SecretColumn =
        SecretColumn(
            module = "webhooks",
            entity = "WebhookSubscription",
            property = property,
            table = "eolent_webhook_subscription",
            column = column,
            legacyPurposes = listOf(SecretPurposes.WEBHOOK_SUBSCRIPTION),
        )
}
