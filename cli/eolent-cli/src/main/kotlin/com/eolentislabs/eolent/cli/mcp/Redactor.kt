package com.eolentislabs.eolent.cli.mcp

/**
 * Takes secrets out of the text the server returns (the output of the programs it runs, quoted in reports): passwords
 * and keys in connection strings and in `name=value` settings, and authorization headers.
 */
internal object Redactor {
    // A quoted value (a password may hold a semicolon), the same with escaped quotes as inside a JSON string, or text up to
    // the next separator.
    private val connection =
        Regex(
            """(?i)\b(password|pwd|user id|uid|accountkey|sharedaccesskey)\s*=\s*""" +
                """(?:\\"(?:(?!\\").)*\\"|"[^"]*"|'[^']*'|(?:[^;&\s"\\]|\\(?!["']))*)""",
        )

    // Spring and environment settings: spring.datasource.password=..., DB_PASSWORD=..., eolent.jwt.secret=...
    // The name may be quoted (a JSON key, also escaped inside a JSON string).
    // The value is quoted (YAML's password: "x", also as escaped inside a JSON string) or bare.
    private val setting =
        Regex(
            """(?i)\b([\w.-]*(?:password|secret|token|credential|private[-_]?key|access[-_]?key|signing[-_]?key|cursor[-_]?key|""" +
                """api[-_]?key)[\w.-]*)(?:\\?["'])?\s*[=:]\s*""" +
                """(\\"(?:(?!\\").)*\\"|"[^"]*"|'[^']*'|[^\s"\\,;&]+)""",
        )

    private val header = Regex("""(?i)\b(authorization|bearer|basic)\b[:\s]+[^\s"\\]+(\s+[^\s"\\]+)?""")

    /** [text] with every secret value replaced by `***`. */
    fun redact(text: String): String {
        val withoutConnection = connection.replace(text) { "${it.groupValues[1]}=***" }
        val withoutSettings = setting.replace(withoutConnection) { "${it.groupValues[1]}=***" }
        return header.replace(withoutSettings) { "${it.groupValues[1]}: ***" }
    }
}
