package com.eolentislabs.eolent.load

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanCreationException
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.sql.SQLException

/** What a load program that cannot start says (hub `spec/load.md` section 13): never a message of a database. */
@Suppress("FunctionNaming")
class LoadStartTest {
    // Spring reads a static bean method from the companion of a class it can make.
    @Suppress("UtilityClassWithPublicConstructor")
    @Configuration(proxyBeanMethods = false)
    class Refusing {
        companion object {
            @Bean
            @JvmStatic
            fun refusing(): BeanFactoryPostProcessor =
                BeanFactoryPostProcessor {
                    throw IllegalStateException("cannot read Novakova", SQLException("key (name)=(Novakova)", "23505"))
                }
        }
    }

    @Test
    fun `only an error of the setup keeps its message`() {
        val database = SQLException("key (name)=(Novakova)", "23505")
        val ofTheDatabase =
            listOf(
                database,
                BeanCreationException("Novakova", IllegalStateException("A failure: Novakova", database)),
                RuntimeException("Novakova", UnsupportedOperationException("Novakova")),
                // As Hibernate and the standard library name a key or a value, with no database behind.
                BeanCreationException("x", IllegalStateException("Multiple representations of the record [Customer#Novakova]")),
                NumberFormatException("For input string: \"Novakova\""),
            )
        for (failure in ofTheDatabase) {
            for (args in listOf(arrayOf("run"), arrayOf("run", "--verbose"), arrayOf("run", "--json", "--verbose"))) {
                val output = StringBuilder()

                assertThat(LoadCommandLine.couldNotStart(failure, args, LoadTerminal(output = output))).isEqualTo(1)

                assertThat(output.toString())
                    .contains("The load program could not start: " + failure.javaClass.simpleName)
                    .doesNotContain("Novakova")
                assertThat("\tat " in output || "\\tat " in output).isEqualTo(args.size > 1)
            }
        }
    }

    @Test
    fun `an error of the setup says the message of its first cause`() {
        val ofTheSetup =
            listOf(
                BeanCreationException("x", NoSuchBeanDefinitionException("com.example.Clock")),
                IllegalStateException("Set APP_CONNECTION to the database."),
                LoadRefusedException("There is no mapping load.json."),
            )
        for (failure in ofTheSetup) {
            val output = StringBuilder()

            LoadCommandLine.couldNotStart(failure, arrayOf("plan"), LoadTerminal(output = output))

            assertThat(output.toString()).contains("could not start: " + LoadStopped.causes(failure).last().message)
        }
    }

    @Test
    fun `a registration that is missing at a command is named`() {
        val missing = BeanCreationException("x", NoSuchBeanDefinitionException("com.example.Clock"))

        assertThat(LoadStopped.describe(missing)).contains("com.example.Clock", "lacks a registration")
        assertThat(LoadStopped.describe(SQLException("Novakova", "42P01"))).contains("eolent migrations apply")
    }

    @Test
    fun `an old database that cannot be read still says where`() {
        val source = PostgreSqlLoadSource("jdbc:postgresql://127.0.0.1:1/old?connectTimeout=3")

        assertThatThrownBy { source.open() }
            .isInstanceOfSatisfying(LoadFailedException::class.java) { assertThat(it.trace).contains("\tat ") }
    }

    @Test
    fun `a setting that is missing is named, and an empty state is none`() {
        val output = StringBuilder()
        val missing = BeanCreationException("x", IllegalStateException("Set APP_CONNECTION to the database."))

        LoadCommandLine.couldNotStart(missing, arrayOf("plan"), LoadTerminal(output = output))
        LoadCommandLine.couldNotStart(SQLException("Novakova", ""), arrayOf("plan"), LoadTerminal(output = output))

        assertThat(output.toString()).contains("Set APP_CONNECTION", "could not start: SQLException.\n")
    }

    @Test
    fun `nothing on either stream repeats the database when a start fails`() {
        val (out, err) = System.out to System.err
        val written = ByteArrayOutputStream()
        System.setOut(PrintStream(written, true))
        System.setErr(PrintStream(written, true))
        val exit =
            try {
                LoadProgram.run(arrayOf("plan", "--verbose"), Refusing::class.java)
            } finally {
                System.setOut(out)
                System.setErr(err)
            }

        assertThat(exit).isEqualTo(1)
        assertThat(written.toString()).contains("could not start", "\tat ").doesNotContain("Novakova")
    }
}
