package com.eolentislabs.eolent.kernel.persistence

import java.security.MessageDigest

/** The version of a record from the versions the database keeps for its rows (`xmin`, or a column of the table). */
public object RowVersions {
    private const val VERSION_BYTES = 16

    /**
     * One opaque value for the rows of a record, root first and in the same order every time: it changes when any of them
     * changes, and when a part appears or disappears (null is a row that is not there). It is a valid `version` of the API.
     */
    public fun combine(vararg versions: Any?): String {
        val text = StringBuilder()
        for (version in versions) {
            val value = if (version is ByteArray) version.toHexString() else version?.toString()
            // The length keeps two different lists of values from giving one text.
            text.append(if (value == null) "-" else "${value.length}:$value").append(';')
        }
        return MessageDigest
            .getInstance("SHA-256")
            .digest(text.toString().encodeToByteArray())
            .copyOf(VERSION_BYTES)
            .toHexString()
    }
}
