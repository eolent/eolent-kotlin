package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.secrets.SecretProtector
import com.eolentislabs.eolent.kernel.secrets.SecretUnreadableException
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * The deployment's keys for secret values (hub ADR 0020): AES-256 keys by id, and the id of the one new values use. Kept
 * apart from the database (a folder of key files, or the deployment's configuration), so a dump alone reveals nothing.
 */
public class SecretKeyRing(
    keys: Map<String, ByteArray>,
    /** The key new values are written with. */
    public val currentKeyId: String,
) {
    private val keys: Map<String, ByteArray> = keys.mapValues { it.value.copyOf() }

    init {
        require(keys.isNotEmpty()) { "A key ring has at least one key." }
        for ((id, key) in keys) {
            require(KEY_ID.matches(id)) { "The key id \"$id\" is not letters, digits, hyphens and underscores (at most 64)." }
            require(key.size == KEY_BYTES) { "The key \"$id\" has ${key.size} bytes; an AES-256 key has $KEY_BYTES." }
        }
        require(currentKeyId in keys) { "The current key \"$currentKeyId\" is not in the key ring (${keys.keys.sorted().joinToString()})." }
    }

    /** The ids of the keys, sorted. */
    public val keyIds: List<String> get() = keys.keys.sorted()

    internal fun key(id: String): ByteArray? = keys[id]

    public companion object {
        public const val KEY_BYTES: Int = 32
        private val KEY_ID = Regex("[A-Za-z0-9_-]{1,64}")

        /** The keys of [folder]: each file `<id>.key` holds one key, base64. */
        public fun fromFolder(
            folder: Path,
            currentKeyId: String,
        ): SecretKeyRing {
            require(Files.isDirectory(folder)) { "The key folder $folder does not exist." }
            val keys =
                folder
                    .listDirectoryEntries("*.key")
                    .filter { it.isRegularFile() }
                    .associate { it.name.removeSuffix(".key") to decode(it.name, Files.readString(it).trim()) }
            return SecretKeyRing(keys, currentKeyId)
        }

        /** Keys given as `id` to base64 text, for development and tests. */
        public fun fromBase64(
            keys: Map<String, String>,
            currentKeyId: String,
        ): SecretKeyRing = SecretKeyRing(keys.mapValues { decode(it.key, it.value.trim()) }, currentKeyId)

        /** A new random key, base64: what `deploy/new-key.sh` writes. */
        public fun newKey(): String = Base64.getEncoder().encodeToString(ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes))

        private fun decode(
            id: String,
            text: String,
        ): ByteArray =
            try {
                Base64.getDecoder().decode(text)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("The key \"$id\" is not base64 text.")
            }
    }
}

/**
 * AES-256-GCM with a random 96-bit nonce per value and the purpose as additional data, so a value protected for one
 * setting cannot be read as another's. The protected form is `v1:<key id>:<base64 of nonce, ciphertext and tag>`.
 */
public class AesGcmSecretProtector(
    private val ring: SecretKeyRing,
) : SecretProtector {
    private val random = SecureRandom()

    override fun protect(
        purpose: String,
        value: String,
    ): String {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = cipher(Cipher.ENCRYPT_MODE, ring.currentKeyId, nonce, purpose)
        val sealed = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return "$VERSION:${ring.currentKeyId}:" + Base64.getEncoder().encodeToString(nonce + sealed)
    }

    override fun unprotect(
        purpose: String,
        protected: String,
    ): String {
        val (keyId, payload) = parse(protected)
        val bytes = runCatching { Base64.getDecoder().decode(payload) }.getOrNull()?.takeIf { it.size > NONCE_BYTES }
        try {
            checkNotNull(bytes) { "A protected value of $purpose is not base64 of a nonce and a ciphertext." }
            val cipher = cipher(Cipher.DECRYPT_MODE, keyId, bytes.copyOfRange(0, NONCE_BYTES), purpose)
            return String(cipher.doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES), Charsets.UTF_8)
        } catch (exception: GeneralSecurityException) {
            // Never the value: the purpose and the key are enough to find the cause.
            throw SecretUnreadableException("A value of $purpose protected with key \"$keyId\" does not decrypt with it.", exception)
        } catch (exception: IllegalStateException) {
            throw SecretUnreadableException(checkNotNull(exception.message), exception)
        }
    }

    override fun needsReencryption(protected: String): Boolean = parse(protected).first != ring.currentKeyId

    private fun parse(protected: String): Pair<String, String> {
        val parts = protected.split(':', limit = PARTS)
        if (parts.size != PARTS ||
            parts[0] != VERSION
        ) {
            throw SecretUnreadableException("A protected value is not in the form $VERSION:<key>:<data>.")
        }
        return parts[1] to parts[2]
    }

    private fun cipher(
        mode: Int,
        keyId: String,
        nonce: ByteArray,
        purpose: String,
    ): Cipher {
        val key =
            ring.key(keyId)
                ?: throw SecretUnreadableException("A value was protected with key \"$keyId\", which the key ring does not have.")
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD("eolent-secret/$VERSION/$purpose".toByteArray(Charsets.UTF_8))
        }
    }

    private companion object {
        const val VERSION = "v1"
        const val PARTS = 3
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
