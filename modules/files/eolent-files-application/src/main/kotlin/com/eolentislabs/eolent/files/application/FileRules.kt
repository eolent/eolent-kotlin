package com.eolentislabs.eolent.files.application

import java.util.Locale

/** The longest values of a stored file. */
public object FileLimits {
    /** The longest file name. */
    public const val NAME: Int = 255

    /** The longest display name of the person who added the file; a longer one is cut. */
    public const val CREATED_BY_NAME: Int = 200

    /** The longest owner type and owner id. */
    public const val OWNER: Int = com.eolentislabs.eolent.files.contracts.FileOwner.MAX_LENGTH
}

/** The cleaning of a file name given at upload (spec/files.md section 2). */
public object FileNames {
    private val REVERSING = setOf(0x200E, 0x200F, 0x061C)

    /**
     * The last segment of [given] (after `/` or `\`) without control characters, the marks that reverse the direction of
     * text included (they make `exe.pdf` look like another type), and without spaces around it. Empty when nothing is
     * left.
     */
    public fun clean(given: String?): String {
        if (given.isNullOrEmpty()) return ""
        val last = given.substring(maxOf(given.lastIndexOf('/'), given.lastIndexOf('\\')) + 1)
        val text = StringBuilder(last.length)
        var i = 0
        while (i < last.length) {
            val code = last.codePointAt(i)
            i += Character.charCount(code)
            // A half of a surrogate pair becomes the replacement character instead of failing in the database.
            val point = if (code in 0xD800..0xDFFF) 0xFFFD else code
            val control = Character.getType(point) == Character.CONTROL.toInt()
            val reversing = point in 0x202A..0x202E || point in 0x2066..0x2069 || point in REVERSING
            if (!control && !reversing) text.appendCodePoint(point)
        }
        return text.toString().trim()
    }

    /** The extension of a cleaned name in lower case and without the dot; empty when it has none. */
    public fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot < 0) "" else name.substring(dot + 1).lowercase(Locale.ROOT)
    }
}

/** The media types of the extensions, and the first bytes that some of them must have. */
public object FileTypes {
    /** How many first bytes [matches] needs. */
    public const val HEADER_LENGTH: Int = 12

    private val mediaTypes =
        mapOf(
            "pdf" to "application/pdf",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "gif" to "image/gif",
            "webp" to "image/webp",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "doc" to "application/msword",
            "xls" to "application/vnd.ms-excel",
            "ppt" to "application/vnd.ms-powerpoint",
            "odt" to "application/vnd.oasis.opendocument.text",
            "ods" to "application/vnd.oasis.opendocument.spreadsheet",
            "odp" to "application/vnd.oasis.opendocument.presentation",
            "txt" to "text/plain",
            "csv" to "text/csv",
            "eml" to "message/rfc822",
            "msg" to "application/vnd.ms-outlook",
            "zip" to "application/zip",
        )

    /** The media type of [extension]; `application/octet-stream` for one that an operator allowed and this list does not know. */
    public fun mediaType(extension: String): String = mediaTypes[extension] ?: "application/octet-stream"

    /** The extensions of the setting `Files.Upload.AllowedTypes`: lower case, without a leading dot, in the order given. */
    public fun parse(setting: String?): List<String> =
        (setting ?: "")
            .split(',')
            .map { it.trim().trimStart('.').lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }

    /** Whether [header], the first bytes of the content, fits [extension]. True for a type whose first bytes are not checked. */
    public fun matches(
        extension: String,
        header: ByteArray,
    ): Boolean =
        when (extension) {
            "pdf" -> {
                header.startsWith("%PDF-".toByteArray(Charsets.US_ASCII))
            }

            "png" -> {
                header.startsWith(
                    PNG_SIGNATURE,
                )
            }

            "jpg", "jpeg" -> {
                header.startsWith(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
            }

            "gif" -> {
                header.startsWith("GIF87a".toByteArray(Charsets.US_ASCII)) ||
                    header.startsWith("GIF89a".toByteArray(Charsets.US_ASCII))
            }

            "webp" -> {
                header.size >= HEADER_LENGTH &&
                    header.startsWith("RIFF".toByteArray(Charsets.US_ASCII)) &&
                    header.copyOfRange(WEBP_AT, HEADER_LENGTH).contentEquals("WEBP".toByteArray(Charsets.US_ASCII))
            }

            else -> {
                true
            }
        }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}

private const val WEBP_AT = 8

private val PNG_SIGNATURE =
    byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
