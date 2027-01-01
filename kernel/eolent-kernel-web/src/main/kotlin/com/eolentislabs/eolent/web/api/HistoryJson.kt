package com.eolentislabs.eolent.web.api

import tools.jackson.databind.JsonNode
import java.util.UUID

// Reading an entry of the audit log as a history shows it.

internal fun typeOf(entry: JsonNode): String? = text(entry.get("resource"), "type")

internal fun changes(entry: JsonNode): List<JsonNode> =
    entry
        .get("changes")
        ?.takeIf { it.isArray }
        ?.values()
        ?.toList()
        .orEmpty()

// The property a change is of: the first segment of its JSON pointer.
internal fun property(change: JsonNode): String =
    text(change, "path")
        .orEmpty()
        .split('/')
        .getOrNull(1)
        .orEmpty()

internal fun text(
    node: JsonNode?,
    name: String,
): String? = node?.get(name)?.takeIf { it.isString }?.stringValue()

internal fun identifier(node: JsonNode?): UUID? =
    node?.takeIf { it.isString }?.let { runCatching { UUID.fromString(it.stringValue()) }.getOrNull() }
