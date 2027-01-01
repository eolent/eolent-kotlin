package com.eolentislabs.eolent.mongodb

import com.eolentislabs.eolent.web.platform.ReadinessCheck
import com.eolentislabs.eolent.web.platform.ReadinessReasons
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EolentMongoAutoConfigurationTest {
    private val runner = ApplicationContextRunner().withConfiguration(AutoConfigurations.of(EolentMongoAutoConfiguration::class.java))

    @ParameterizedTest
    @CsvSource(
        "'', content",
        "mongodb://localhost, ''",
        "nonsense://user:s3cret-word@host, content",
    )
    fun `a configuration that is missing or unreadable does not start and does not quote the connection string`(
        uri: String,
        database: String,
    ) {
        runner.withPropertyValues("eolent.mongodb.uri=$uri", "eolent.mongodb.database=$database").run { context ->
            val failure = assertNotNull(context.startupFailure)
            assertFalse(failure.stackTraceToString().contains("s3cret-word"))
        }
    }

    @ParameterizedTest
    @CsvSource(
        "mongodb://db.example.com, false",
        "'mongodb://db.example.com/?tls=true&tlsInsecure=true', false",
        "mongodb://db.example.com/?tls=true, true",
        // Not an option of the Java driver: the certificate is still checked.
        "'mongodb://db.example.com/?tls=true&tlsAllowInvalidCertificates=true', true",
        "mongodb+srv://db.example.com, true",
        "mongodb+srv://db.example.com/?tls=false, false",
    )
    fun `in production the connection is encrypted`(
        uri: String,
        starts: Boolean,
    ) {
        val production =
            runner.withPropertyValues("eolent.mongodb.uri=$uri", "eolent.mongodb.database=content", "spring.profiles.active=production")
        production.run { context -> assertEquals(starts, context.startupFailure == null) }
    }

    @Test
    fun `a server that does not answer makes the host not ready and no more`() {
        val uri = "mongodb://user:s3cret-word@127.0.0.1:1/?serverSelectionTimeoutMS=500"
        runner.withPropertyValues("eolent.mongodb.uri=$uri", "eolent.mongodb.database=content").run { context ->
            assertNull(context.startupFailure)
            assertEquals(ReadinessReasons.MONGODB_UNREACHABLE, context.getBean(ReadinessCheck::class.java).check())
        }
    }

    @Test
    fun `an unused connection closes`() {
        assertThrows<IllegalStateException> { MongoConnection("", "") }
        MongoConnection("mongodb://localhost", "content").close()
    }
}
