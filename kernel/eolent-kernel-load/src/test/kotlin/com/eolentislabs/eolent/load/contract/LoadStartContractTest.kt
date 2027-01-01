package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.load.LoadProgram
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** A load program that cannot start says why once, without the log of the framework. */
class LoadStartContractTest {
    @Test
    fun `a wrong password is said once and nothing else is logged`() {
        val settings =
            mapOf(
                "spring.datasource.url" to LoadDatabase.create(),
                "spring.datasource.username" to LoadDatabase.user,
                "spring.datasource.password" to "not-the-password",
                "spring.flyway.locations" to
                    "classpath:db/migration/${if (LoadDatabase.isMySql) "mysql" else "postgresql"}",
            )
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val oldOut = System.out
        val oldErr = System.err
        // What the test sets is put back as it was, a property that the build set included.
        val before = settings.keys.associateWith(System::getProperty)
        settings.forEach { System.setProperty(it.key, it.value) }
        System.setOut(PrintStream(out))
        System.setErr(PrintStream(err))
        val code =
            try {
                LoadProgram.run(arrayOf("check"), SalesApp::class.java)
            } finally {
                System.setOut(oldOut)
                System.setErr(oldErr)
                before.forEach { (key, value) ->
                    if (value == null) System.clearProperty(key) else System.setProperty(key, value)
                }
            }

        assertEquals(1, code)
        assertContains(out.toString(), "Error: The load program could not start: ")
        assertContains(out.toString(), "A database refuses the login")
        assertFalse("\tat " in out.toString(), out.toString())
        assertFalse("UnsatisfiedDependencyException" in err.toString(), err.toString())
        assertFalse("Unable to start web server" in err.toString(), err.toString())
    }
}
