package com.eolentislabs.eolent.localization.contracts

/**
 * The body of `GET /api/v1/localization/resources/{culture}` (hub `spec/localization.md` section 6): the culture the
 * requested one resolved to, also the `Content-Language`, and every message key of every installed module with its
 * text for that culture, the fallback already applied (the tenant step excepted).
 */
public data class LocalizationResources(
    val culture: String,
    val messages: Map<String, String>,
)
