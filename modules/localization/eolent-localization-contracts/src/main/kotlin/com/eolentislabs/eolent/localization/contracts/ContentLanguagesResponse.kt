package com.eolentislabs.eolent.localization.contracts

/** The body of `GET /api/v1/localization/content-languages`: the tenant's content languages, the main one first. */
public data class ContentLanguagesResponse(
    val languages: List<String>,
)
