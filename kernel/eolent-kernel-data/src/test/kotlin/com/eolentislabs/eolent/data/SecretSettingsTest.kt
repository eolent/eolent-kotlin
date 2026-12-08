package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.secrets.SecretUnreadableException
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingKey
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.SettingStore
import com.eolentislabs.eolent.kernel.settings.Settings
import tools.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Secret settings (hub ADR 0020, spec/settings.md section 2): encrypted before they are stored, never written anywhere else. */
class SecretSettingsTest {
    private val modules =
        ModuleSet.of(
            listOf(
                ManifestReader.read(
                    """
                    { "manifestVersion": "0.2", "name": "register", "version": "1.0.0",
                      "settings": [ { "name": "Register.ApiKey", "valueType": "secret", "scope": "tenant" } ] }
                    """,
                    "register",
                ),
            ),
        )
    private val tenant = SettingContext(UUID.randomUUID())
    private val plain = "sk_live_51HxQ-a-very-secret-api-key"
    private val first = SecretKeyRing.newKey()
    private val second = SecretKeyRing.newKey()
    private val store = InMemorySettingStore()

    private fun settings(
        ring: SecretKeyRing,
        on: SettingStore = store,
    ) = Settings(modules, on, Clock.systemUTC(), secrets = AesGcmSecretProtector(ring))

    private val ringOne = SecretKeyRing.fromBase64(mapOf("k1" to first), "k1")
    private val ringTwo = SecretKeyRing.fromBase64(mapOf("k1" to first, "k2" to second), "k2")

    @Test
    fun `a secret is stored encrypted, read back plain, and its state shows only whether and when it was set`() {
        val settings = settings(ringOne)
        assertNull(settings.secret("Register.ApiKey", tenant))
        assertFalse(settings.state("Register.ApiKey", SettingLevel.TENANT, tenant).isSet)
        settings.set("Register.ApiKey", SettingLevel.TENANT, ManifestValue.Text(plain), tenant)
        val stored = store.get(SettingKey("Register.ApiKey", SettingLevel.TENANT, tenant.tenantId, null))!!.stringValue()
        assertTrue(stored.startsWith("v1:k1:"), stored)
        assertFalse(plain in stored)
        assertEquals(plain, settings.secret("Register.ApiKey", tenant))
        val state = settings.state("Register.ApiKey", SettingLevel.TENANT, tenant)
        assertTrue(state.isSet)
        assertNotNull(state.updatedAt)
        // Another tenant has none.
        assertNull(settings.secret("Register.ApiKey", SettingContext(UUID.randomUUID())))
    }

    @Test
    fun `an empty secret is refused`() {
        assertFailsWith<ValidationException> {
            settings(
                ringOne,
            ).set("Register.ApiKey", SettingLevel.TENANT, ManifestValue.Text(""), tenant)
        }
    }

    @Test
    fun `a rotated ring reads old values, and re-encryption writes them with the current key`() {
        settings(ringOne).set("Register.ApiKey", SettingLevel.TENANT, ManifestValue.Text(plain), tenant)
        val rotated = settings(ringTwo)
        assertEquals(plain, rotated.secret("Register.ApiKey", tenant))
        val (key, value) = store.all(listOf("Register.ApiKey")).single()
        assertTrue(rotated.reencrypt("Register.ApiKey", key, value))
        assertTrue(store.get(key)!!.stringValue().startsWith("v1:k2:"))
        assertFalse(rotated.reencrypt("Register.ApiKey", key, store.get(key)!!), "a value with the current key is left alone")
        // After re-encryption the old key can go.
        assertEquals(plain, settings(SecretKeyRing.fromBase64(mapOf("k2" to second), "k2")).secret("Register.ApiKey", tenant))
    }

    @Test
    fun `a value whose key is gone, or that was written for another purpose, does not read, and no message names it`() {
        settings(ringOne).set("Register.ApiKey", SettingLevel.TENANT, ManifestValue.Text(plain), tenant)
        val withoutKey = settings(SecretKeyRing.fromBase64(mapOf("k2" to second), "k2"))
        val missing = assertFailsWith<SecretUnreadableException> { withoutKey.secret("Register.ApiKey", tenant) }
        assertTrue("k1" in missing.message!!)
        val protector = AesGcmSecretProtector(ringOne)
        val elsewhere =
            assertFailsWith<SecretUnreadableException> { protector.unprotect("Other.Setting", protector.protect("Register.ApiKey", plain)) }
        for (message in listOf(
            missing,
            elsewhere,
        ).flatMap { generateSequence<Throwable>(it) { c -> c.cause }.toList() }.map { it.toString() }) {
            assertFalse(plain in message, message)
        }
    }

    @Test
    fun `the value never reaches the output or an exception, whatever path it takes`() {
        val captured = ByteArrayOutputStream()
        val out = System.out
        val err = System.err
        val failures = mutableListOf<Throwable>()
        System.setOut(PrintStream(captured, true))
        System.setErr(PrintStream(captured, true))
        try {
            val settings = settings(ringOne)
            settings.set("Register.ApiKey", SettingLevel.TENANT, ManifestValue.Text(plain), tenant)
            settings.secret("Register.ApiKey", tenant)
            settings.secret("Register.ApiKey", tenant) // from the cache
            failures +=
                runCatching {
                    settings(ringOne, FailingStore).set("Register.ApiKey", SettingLevel.TENANT, ManifestValue.Text(plain), tenant)
                }.exceptionOrNull()!!
            failures +=
                runCatching { settings.set("Register.ApiKey", SettingLevel.TENANT, ManifestValue.Integer(1), tenant) }.exceptionOrNull()!!
            failures +=
                runCatching {
                    settings(
                        SecretKeyRing.fromBase64(mapOf("k9" to second), "k9"),
                    ).secret("Register.ApiKey", tenant)
                }.exceptionOrNull()!!
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
        val texts = failures.flatMap { generateSequence(it) { c -> c.cause }.toList() }.map { it.toString() + it.stackTraceToString() }
        for (text in texts + captured.toString()) assertFalse(plain in text, "the secret appeared in: $text")
    }

    @Test
    fun `the key ring reads a folder of key files and refuses a wrong key`() {
        val folder = Files.createTempDirectory("keys")
        Files.writeString(folder.resolve("2026-12.key"), first)
        assertEquals(listOf("2026-12"), SecretKeyRing.fromFolder(folder, "2026-12").keyIds)
        assertFailsWith<IllegalArgumentException> { SecretKeyRing.fromFolder(folder, "missing") }
        assertFailsWith<IllegalArgumentException> { SecretKeyRing.fromBase64(mapOf("short" to "AAAA"), "short") }
    }

    // A store that fails every write with a message of its own; the value must not be in it either.
    private object FailingStore : SettingStore {
        override fun get(key: SettingKey): JsonNode? = null

        override fun set(
            key: SettingKey,
            value: JsonNode,
        ): Unit = throw IllegalStateException("The database refused the write of ${key.name}.")

        override fun remove(key: SettingKey) = Unit
    }
}
