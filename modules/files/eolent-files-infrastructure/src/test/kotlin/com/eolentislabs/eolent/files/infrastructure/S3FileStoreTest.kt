package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.FileStoreException
import com.eolentislabs.eolent.files.application.StorageKeys
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.util.Random
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The S3 store against Adobe S3Mock (Apache-2.0) in Docker, through Testcontainers. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3FileStoreTest {
    private lateinit var server: GenericContainer<*>
    private lateinit var endpoint: String

    @BeforeAll
    fun start() {
        server =
            GenericContainer(DockerImageName.parse("adobe/s3mock:5.2.3"))
                .withExposedPorts(PORT)
                .withEnv("COM_ADOBE_TESTING_S3MOCK_STORE_INITIAL_BUCKETS", "files-test")
                .waitingFor(Wait.forLogMessage(".*Started S3MockApplication.*", 1))
        server.start()
        endpoint = "http://${server.host}:${server.getMappedPort(PORT)}"
    }

    @AfterAll
    fun stop() = server.stop()

    private fun store(
        prefix: String? = null,
        bucket: String = "files-test",
        endpoint: String = this.endpoint,
    ) = S3FileStore(S3Location(bucket, endpoint, "us-east-1", prefix, pathStyle = true, accessKey = "test", secretKey = "test"))

    /** Lists [this] while an object of somebody else is in the bucket under the same prefix; the object is removed again. */
    private fun S3FileStore.listWithForeignObject(): List<com.eolentislabs.eolent.files.application.StoredContent> =
        S3Client
            .builder()
            .endpointOverride(URI.create(endpoint))
            .region(Region.US_EAST_1)
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
            .build()
            .use { raw ->
                raw.putObject({ it.bucket("files-test").key("tenant-a/report.txt") }, RequestBody.fromString("not ours"))
                try {
                    list().toList()
                } finally {
                    raw.deleteObject { it.bucket("files-test").key("tenant-a/report.txt") }
                }
            }

    private fun key() = StorageKeys.new(UUID.randomUUID())

    @Test
    fun `content is written, read, listed and deleted`() {
        store().use { store ->
            store.check()
            val key = key()
            store.write(key, ByteArrayInputStream("signed contract".toByteArray()))
            assertEquals("signed contract", store.openRead(key)!!.use { String(it.readAllBytes()) })
            assertTrue(store.list().any { it.key == key })
            store.delete(key)
            assertNull(store.openRead(key))
            store.delete(key)
        }
    }

    @Test
    fun `content larger than one part is stored in parts and read back whole`() {
        store().use { store ->
            val bytes = ByteArray(20 * 1024 * 1024).also { Random(7).nextBytes(it) }
            val key = key()
            // A stream that hands out small pieces, like the body of an upload.
            store.write(
                key,
                object : InputStream() {
                    private var position = 0

                    override fun read(): Int = if (position < bytes.size) bytes[position++].toInt() and 0xff else -1

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        if (position >= bytes.size) return -1
                        val n = minOf(len, bytes.size - position, 65536)
                        System.arraycopy(bytes, position, b, off, n)
                        position += n
                        return n
                    }
                },
            )
            assertContentEquals(bytes, store.openRead(key)!!.use { it.readAllBytes() })
            store.delete(key)
        }
    }

    @Test
    fun `a prefix keeps content apart and what is not ours is never listed`() {
        store().use { plain ->
            store("tenant-a").use { inA ->
                store("tenant-b/").use { inB ->
                    val key = key()
                    inA.write(key, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                    assertNull(inB.openRead(key))
                    assertNull(plain.openRead(key))
                    assertTrue(inB.list().none { it.key == key })
                    assertTrue(inA.list().any { it.key == key })

                    // Somebody else's object in the same place.
                    assertTrue(inA.listWithForeignObject().none { it.key.contains("report") })
                    inA.delete(key)
                }
            }
        }
    }

    @Test
    fun `a missing bucket is a failure of the store and not a missing file`() {
        store(bucket = "no-such-bucket").use { store ->
            assertFailsWith<FileStoreException> { store.openRead(key()) }
        }
    }

    @Test
    fun `a key that is not ours is refused`() {
        store().use { store ->
            assertFailsWith<IllegalArgumentException> { store.openRead("../secret") }
            assertFailsWith<IllegalArgumentException> { store.write("a/b", ByteArrayInputStream(byteArrayOf(1))) }
        }
    }

    @Test
    fun `the check stops the start when the bucket is missing`() {
        store(bucket = "no-such-bucket").use { store ->
            val failure = assertFailsWith<IllegalStateException> { store.check() }
            assertNotNull(failure.message)
            assertTrue(failure.message!!.contains("no-such-bucket"))
        }
    }

    @Test
    fun `a store that cannot be reached is a failure of the store`() {
        store(endpoint = "http://127.0.0.1:1").use { store ->
            assertFailsWith<FileStoreException> { store.delete(key()) }
        }
    }

    @Test
    fun `the keys are never printed`() {
        val text = S3Location("b", accessKey = "AKIDEXAMPLE", secretKey = "hush-hush-secret").toString()
        assertTrue(!text.contains("hush-hush-secret") && !text.contains("AKIDEXAMPLE"))
        assertTrue(text.contains("bucket=b"))
    }

    @Test
    fun `a location needs both keys or neither`() {
        assertFailsWith<IllegalArgumentException> { S3Location("b", accessKey = "only-one") }
        assertFailsWith<IllegalArgumentException> { S3Location(" ") }
    }

    private companion object {
        const val PORT = 9090
    }
}
