package com.eolentislabs.eolent.cli.db

import java.io.IOException
import java.net.URLClassLoader
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.Driver
import java.sql.SQLException
import java.util.Properties
import java.util.logging.Level
import java.util.logging.Logger
import java.util.zip.ZipFile
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * One open connection to the database that is read. The PostgreSQL driver is in the command line's jar. A MySQL driver
 * is in no Eolent artifact (its licence; hub ADR 0014, decision 5): it is loaded from the built application or from
 * `--driver`.
 */
internal object DbConnections {
    private const val MYSQL_DRIVER = "com.mysql.cj.jdbc.Driver"
    private const val MYSQL_DRIVER_ENTRY = "com/mysql/cj/jdbc/Driver.class"
    private const val SEARCH_DEPTH = 5
    private const val CONNECT_TIMEOUT_SECONDS = "15"

    private val JAR_IN_BOOT_JAR = Regex("BOOT-INF/lib/mysql-connector-j-[^/]+\\.jar")

    // The driver's own warnings can quote the URL, password and all. Kept in a field: java.util.logging holds loggers weakly.
    private val postgresqlLog = Logger.getLogger("org.postgresql")

    const val HOW_TO_GET_THE_MYSQL_DRIVER =
        "build the application first (./gradlew bootJar), or give --driver <mysql-connector-j.jar or the application's jar>"

    /** The kind a JDBC URL is of; null for anything else. */
    fun kindOf(url: String): DbKind? =
        when {
            url.startsWith("jdbc:postgresql:") -> DbKind.POSTGRESQL
            url.startsWith("jdbc:mysql:") -> DbKind.MYSQL
            else -> null
        }

    /**
     * Opens [url] of [kind]; [driver] is `--driver`. Null when the driver does not understand the URL. [loadedFrom] is
     * told the name of the jar a MySQL driver came from, without its folder.
     */
    fun <T> open(
        kind: DbKind,
        url: String,
        workingDirectory: Path,
        driver: Path?,
        loadedFrom: (String) -> Unit = {},
        use: (Connection) -> T,
    ): T? =
        if (kind == DbKind.POSTGRESQL) {
            postgresqlLog.level = Level.OFF
            val properties = Properties()
            properties.setProperty("loginTimeout", CONNECT_TIMEOUT_SECONDS)
            properties.setProperty("ApplicationName", "eolent db import")
            org.postgresql
                .Driver()
                .connect(url, properties)
                ?.use(use)
        } else {
            loadMySql(driver ?: find(workingDirectory), loadedFrom) { loaded ->
                val properties = Properties()
                properties.setProperty("connectTimeout", "${CONNECT_TIMEOUT_SECONDS}000")
                loaded.connect(url, properties)?.use(use)
            }
        }

    /** The jar of a built application below [folder] that holds the MySQL driver. */
    fun find(folder: Path): Path =
        builtJars(folder)
            .filter { holdsDriver(it) }
            .maxByOrNull { Files.getLastModifiedTime(it) }
            ?: throw ImportException("no built application here has the MySQL driver: $HOW_TO_GET_THE_MYSQL_DRIVER")

    // The jars in any build/libs below the folder, without following links or entering hidden and dependency folders.
    private fun builtJars(folder: Path): List<Path> {
        val found = mutableListOf<Path>()

        fun walk(
            directory: Path,
            depth: Int,
        ) {
            val entries =
                try {
                    Files.list(directory).use { it.toList() }
                } catch (_: IOException) {
                    return
                }
            if (directory.fileName?.toString() == "libs" && directory.parent?.fileName?.toString() == "build") {
                found += entries.filter { it.extension == "jar" && it.isRegularFile() }
                return
            }
            if (depth == 0) return
            entries
                .filter { it.isDirectory() && !Files.isSymbolicLink(it) }
                .filterNot { it.fileName.toString().let { name -> name.startsWith(".") || name == "node_modules" } }
                .forEach { walk(it, depth - 1) }
        }
        walk(folder.toAbsolutePath(), SEARCH_DEPTH)
        return found
    }

    private fun holdsDriver(jar: Path): Boolean =
        try {
            ZipFile(jar.toFile()).use { zip ->
                zip.getEntry(MYSQL_DRIVER_ENTRY) != null || zip.entries().asSequence().any { JAR_IN_BOOT_JAR.matches(it.name) }
            }
        } catch (_: IOException) {
            false
        }

    private fun <T> loadMySql(
        jar: Path,
        loadedFrom: (String) -> Unit,
        use: (Driver) -> T,
    ): T {
        if (!jar.isRegularFile() || !holdsDriver(jar)) throw ImportException("$jar holds no MySQL driver: $HOW_TO_GET_THE_MYSQL_DRIVER")
        var extracted: Path? = null
        try {
            val library =
                ZipFile(jar.toFile()).use { zip ->
                    if (zip.getEntry(MYSQL_DRIVER_ENTRY) != null) {
                        loadedFrom(jar.fileName.toString())
                        jar
                    } else {
                        // A boot jar holds the driver as a jar inside: it is taken out for the time of the command.
                        val inner = zip.entries().asSequence().first { JAR_IN_BOOT_JAR.matches(it.name) }
                        val target = Files.createTempFile("eolent-mysql-driver-", ".jar")
                        extracted = target
                        loadedFrom("${jar.fileName} (${inner.name.substringAfterLast('/')})")
                        zip.getInputStream(inner).use { Files.copy(it, target, StandardCopyOption.REPLACE_EXISTING) }
                        target
                    }
                }
            return URLClassLoader(arrayOf(library.toUri().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
                val driver = loader.loadClass(MYSQL_DRIVER).getDeclaredConstructor().newInstance() as Driver
                use(driver)
            }
        } finally {
            extracted?.let { it.toFile().delete() }
        }
    }

    /**
     * [message] without any value of the connection URL: the host, the user, every parameter's value, and a password of
     * any length. With [keepDatabase], for a message in the command's own words, the name of the database stays unless it
     * is also a password: it is no secret, and a message about a module of the same name says nothing without it. A value
     * shorter than [SHORTEST_PART] is removed where it stands as a whole word, so that it does not take letters out of the
     * other words.
     */
    fun scrub(
        message: String,
        url: String?,
        keepDatabase: Boolean = false,
    ): String {
        val text = url.orEmpty()
        val values = mutableListOf<String>()
        val secrets = mutableSetOf<String>()

        fun add(
            value: String,
            secret: Boolean = false,
        ) {
            val spellings = listOfNotNull(value, decode(value))
            val parts = spellings + spellings.flatMap { it.split(',') }
            values += parts.filter { it.isNotEmpty() }
            if (secret) secrets += parts
        }

        val rest = text.substringAfter("//", text.substringAfterLast(':'))
        val authority = rest.substringBefore('/').substringBefore('?')
        if ('@' in authority) {
            val user = authority.substringBeforeLast('@')
            add(user.substringBefore(':'))
            add(user.substringAfter(':', ""), secret = true)
        }
        val hosts = authority.substringAfterLast('@')
        add(hosts)
        hosts.split(',').forEach { add(it.substringBeforeLast(':')) }
        // What else the URL holds: a user or a host of the database's name is taken out all the same.
        val others = mutableSetOf<String>()
        if ('@' in authority) others += authority.substringBeforeLast('@').split(':')
        others += hosts.split(',').flatMap { listOf(it, it.substringBeforeLast(':')) }
        val databases = mutableSetOf(rest.substringAfter('/', "").substringBefore('?'))
        add(databases.first())
        rest.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach {
            val name = it.substringBefore('=').lowercase()
            if (name in DATABASE_KEYS) databases += it.substringAfter('=', "") else others += it.substringAfter('=', "")
            add(it.substringAfter('=', it), secret = "password" in name || "pwd" in name)
        }
        // Whatever the form of the URL, and also when it is none: every piece between its separators.
        SEPARATORS.split(text).forEach { add(it.substringAfter('=').trim('"', '\'', ' ')) }

        // A password that the pieces above do not show as one: in a string that is no URL, before another key without a
        // separator, or in quotes.
        PASSWORDS.flatMap { it.findAll(text) }.forEach { add(it.groupValues[1], secret = true) }

        return removed(message, values, secrets, kept = if (keepDatabase) databases - others else emptySet())
    }

    private fun removed(
        message: String,
        values: List<String>,
        secrets: Set<String>,
        kept: Set<String>,
    ): String {
        val shown = kept.flatMap { listOfNotNull(it, decode(it)) }.map { it.lowercase() }.toSet()
        return values
            .filterNot { it.lowercase() in NOT_SECRET || (it.lowercase() in shown && it !in secrets) }
            .distinct()
            .sortedByDescending { it.length }
            .fold(message) { result, value ->
                if (value.length >= SHORTEST_PART || value in secrets) {
                    result.replace(value, "***", ignoreCase = true)
                } else {
                    result.replace(Regex("$NOT_AFTER_WORD${Regex.escape(value)}$NOT_BEFORE_WORD", RegexOption.IGNORE_CASE), "***")
                }
            }
    }

    private const val SHORTEST_PART = 3
    private const val NOT_AFTER_WORD = "(?<![\\p{L}\\p{N}_])"
    private const val NOT_BEFORE_WORD = "(?![\\p{L}\\p{N}_])"
    private val PASSWORDS =
        listOf(
            Regex("""(?:password|pwd|psw)\s*=\s*([^;&"'\s]+)""", RegexOption.IGNORE_CASE),
            Regex("""(?:password|pwd|psw)\s*=\s*["']([^"';&]+)""", RegexOption.IGNORE_CASE),
            // The password of the address of a URL, also of one that is none.
            Regex("""//[^/:;\s@]*:([^/;\s]+)@"""),
            Regex(""":([^:@/;\s]+)@"""),
        )
    private val SEPARATORS = Regex("[;&,()/?@:]")
    private val NOT_SECRET = setOf("", "jdbc", "mysql", "postgresql")
    private val DATABASE_KEYS = setOf("database", "databasename", "dbname")

    private fun decode(value: String): String? =
        try {
            URLDecoder.decode(value, Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }

    /** The database a MySQL connection is in: the schema that is read unless another is named. */
    fun database(connection: Connection): String? =
        try {
            connection.catalog?.ifEmpty { null }
        } catch (_: SQLException) {
            null
        }
}
