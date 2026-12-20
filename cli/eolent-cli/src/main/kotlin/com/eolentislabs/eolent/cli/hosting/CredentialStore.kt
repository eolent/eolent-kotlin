package com.eolentislabs.eolent.cli.hosting

import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationFeature
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/** The sign-in at one Console. The file `~/.eolent/credentials.json` is shared with the .NET command line: the same names. */
internal data class StoredLogin(
    val server: String,
    val tokenEndpoint: String,
    val clientId: String,
    val accessToken: String,
    val expiresAt: Instant,
    val refreshToken: String?,
    val scope: String,
)

/** The sign-in could not be made, renewed or read: the message says what the person does next. */
internal class LoginException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** The sign-ins kept for the person alone in `~/.eolent/credentials.json`, and the access token of a Console. */
internal class CredentialStore(
    private val environment: HostingEnvironment,
) {
    private val file: Path get() = environment.homeFolder.resolve("credentials.json")

    fun all(): List<StoredLogin> = read()

    fun find(server: String): StoredLogin? = read().firstOrNull { it.server.equals(normalize(server), ignoreCase = true) }

    fun save(login: StoredLogin) {
        val kept = read().filterNot { it.server.equals(login.server, ignoreCase = true) }
        write(kept + login)
    }

    fun remove(server: String): Boolean {
        val all = read()
        val kept = all.filterNot { it.server.equals(normalize(server), ignoreCase = true) }
        if (kept.size == all.size) return false
        write(kept)
        return true
    }

    /** The token for [server]: EOLENT_TOKEN if set, else the stored one, renewed when it ends within a minute; null when none. */
    fun token(server: String): String? {
        environment.variable("EOLENT_TOKEN")?.takeIf { it.isNotEmpty() }?.let { return it }
        val login = find(server) ?: return null
        if (Duration.between(environment.now(), login.expiresAt) > Duration.ofMinutes(1)) return login.accessToken
        if (login.refreshToken.isNullOrEmpty()) {
            throw LoginException("The sign-in has ended and the provider gave no refresh token. Run `eolent login ${login.server}` again.")
        }
        val renewed = DeviceLogin.refresh(environment, login)
        save(renewed)
        return renewed.accessToken
    }

    private fun read(): List<StoredLogin> {
        if (!Files.isRegularFile(file)) return emptyList()
        return try {
            val root = hostingJson.readTree(Files.readString(file))
            if (root == null || !root.isArray) throw IllegalStateException("not a list")
            buildList { for (item in root) add(login(item)) }
        } catch (
            @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
        ) {
            throw LoginException("$file is not readable as the command line's sign-ins. Delete it and run `eolent login` again.", exception)
        }
    }

    private fun login(node: JsonNode): StoredLogin =
        StoredLogin(
            server = node.textOf("server") ?: error("server"),
            tokenEndpoint = node.textOf("tokenEndpoint") ?: error("tokenEndpoint"),
            clientId = node.textOf("clientId") ?: error("clientId"),
            accessToken = node.textOf("accessToken") ?: error("accessToken"),
            expiresAt = OffsetDateTime.parse(node.textOf("expiresAt") ?: error("expiresAt")).toInstant(),
            refreshToken = node.textOf("refreshToken"),
            scope = node.textOf("scope").orEmpty(),
        )

    private fun write(all: List<StoredLogin>) {
        val folder = environment.homeFolder
        Files.createDirectories(folder)
        val posix = folder.fileSystem.supportedFileAttributeViews().contains("posix")
        if (posix) {
            Files.setPosixFilePermissions(
                folder,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
            )
        }
        val items =
            all.map { login ->
                hostingJson.createObjectNode().also {
                    it.put("server", login.server)
                    it.put("tokenEndpoint", login.tokenEndpoint)
                    it.put("clientId", login.clientId)
                    it.put("accessToken", login.accessToken)
                    it.put("expiresAt", login.expiresAt.toString())
                    login.refreshToken?.let { token -> it.put("refreshToken", token) }
                    it.put("scope", login.scope)
                }
            }
        val array = hostingJson.createArrayNode().also { array -> items.forEach { array.add(it) } }
        // Created with the narrow mode from the start, so that no moment exists in which another user could read it.
        val temporary = folder.resolve("credentials.json.tmp")
        Files.deleteIfExists(temporary)
        if (posix) {
            Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else {
            Files.createFile(temporary)
        }
        try {
            val bytes =
                hostingJson
                    .writer()
                    .with(SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(array)
                    .toByteArray(Charsets.UTF_8)
            // Forced to disk before the move, so that a crash cannot leave an empty file in place of the sign-ins.
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                channel.write(ByteBuffer.wrap(bytes))
                channel.force(true)
            }
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
        } catch (exception: IOException) {
            Files.deleteIfExists(temporary)
            throw exception
        }
    }

    companion object {
        fun normalize(server: String): String = server.trim().trimEnd('/')
    }
}
