package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.errors.EolentException
import jakarta.persistence.PersistenceException
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.validation.BindValidationException
import org.springframework.dao.DataAccessException
import org.springframework.util.PlaceholderResolutionException
import org.springframework.validation.FieldError
import java.io.FileNotFoundException
import java.net.SocketException
import java.nio.file.FileSystemException
import java.sql.SQLException

/**
 * What an error that stops a load may say: its type and the database's code, never its message, which can repeat a value
 * of the old data; and what to do about it.
 */
internal object LoadStopped {
    private const val MIGRATIONS =
        "A database lacks a table or column that the load needs: apply the application's migrations to its database " +
            "(`eolent migrations apply`), and check that the mapping names columns that the old data has."
    private const val LOGIN =
        "A database refuses the login: check the user and the password of the application's database or of the old data " +
            "(EOLENT_LOAD_SOURCE)."
    private const val RIGHTS = "The user of a database lacks a right: give it, or name another user for it."
    private const val SPACE = "The database has no space left: make room, then run the command again."
    private const val AGAIN = "Other work in the database got in the way: run the same command again."
    private const val NO_DATABASE = "The database does not exist: check its URL, or create it and apply the migrations."
    private const val UNREACHABLE =
        "A database did not answer: check that it runs and that the application's settings and EOLENT_LOAD_SOURCE (the " +
            "old data) name it, then run the command again."
    private const val OTHER =
        "What a run committed stays: run the same command again. If it stops at the same place, --verbose says where it " +
            "was thrown."

    // The states of PostgreSQL, and those that MySQL shares.
    private val STATES =
        mapOf(
            "42P01" to MIGRATIONS,
            "42703" to MIGRATIONS,
            "42S02" to MIGRATIONS,
            "42S22" to MIGRATIONS,
            "3D000" to NO_DATABASE,
            "28P01" to LOGIN,
            "28000" to LOGIN,
            "42501" to RIGHTS,
            "53100" to SPACE,
            "40001" to AGAIN,
            "40P01" to AGAIN,
            "55P03" to AGAIN,
        )

    // MySQL says these by number only.
    private val NUMBERS =
        mapOf(
            1021 to SPACE,
            1044 to RIGHTS,
            1049 to NO_DATABASE,
            1114 to SPACE,
            1142 to RIGHTS,
            1143 to RIGHTS,
            1205 to AGAIN,
        )

    /** The type, the codes and the advice. */
    fun describe(failure: Throwable): String {
        val chain = causes(failure)
        // A wrapper of a batch can carry no state where its cause has one.
        val errors = chain.filterIsInstance<SQLException>()
        val database = errors.firstOrNull { !it.sqlState.isNullOrEmpty() } ?: errors.firstOrNull()
        val state = database?.sqlState?.takeIf { it.isNotEmpty() }
        val name =
            failure.javaClass.simpleName + state?.let { " $it" }.orEmpty() +
                (failure as? EolentException)?.let { " " + it.type.code }.orEmpty()
        // A missing registration names types of the program only.
        val missing = chain.filterIsInstance<NoSuchBeanDefinitionException>().firstOrNull()
        if (database == null && missing != null) {
            return "$name.\n${missing.message}\n" +
                "The load program lacks a registration that the host has: add it to the load project."
        }
        val advice =
            NUMBERS[database?.errorCode]
                ?: STATES[state]
                ?: UNREACHABLE.takeIf { state?.startsWith("08") == true || chain.any { it is SocketException } }
                ?: OTHER
        return "$name.\n$advice"
    }

    /**
     * What a start that failed says: of a failure that is known to be about the setup, what its root cause says; of a
     * setting that cannot be bound, its name and never its value; of any other, what [describe] says.
     */
    fun start(failure: Throwable): String =
        when {
            !isOfSetup(failure) -> unbound(failure) ?: describe(failure)
            else -> said(causes(failure).last())
        }

    /**
     * Whether the message of the failure's root cause is known to hold no value: the root is judged by its own type,
     * whatever wraps it. Hibernate names the key of a record in an [IllegalStateException], a number that cannot be
     * read is named in an [IllegalArgumentException], a binding that does not validate lists the rejected values, and
     * a check of a setting can repeat what was set.
     */
    fun isOfSetup(failure: Throwable): Boolean {
        val chain = causes(failure)
        if (chain.any { it is SQLException || it is DataAccessException || it is PersistenceException }) return false
        return when (val root = chain.last()) {
            is LoadRefusedException, is FileSystemException, is FileNotFoundException,
            is NoSuchBeanDefinitionException, is PlaceholderResolutionException,
            -> true

            // With no cause it names the property and the type that it was to be.
            is BindException -> root.cause == null

            is IllegalStateException, is IllegalArgumentException -> root.message?.startsWith("Set ") == true

            else -> false
        }
    }

    // The message of a placeholder holds the whole text around it, which can hold a password.
    private fun said(root: Throwable): String =
        if (root is PlaceholderResolutionException) {
            "Could not resolve the placeholder '${root.placeholder}'."
        } else {
            root.message ?: root.javaClass.simpleName
        }

    private fun unbound(failure: Throwable): String? {
        val chain = causes(failure)
        val bind = chain.filterIsInstance<BindException>().lastOrNull() ?: return null
        val fields =
            chain
                .filterIsInstance<BindValidationException>()
                .flatMap { it.validationErrors.allErrors }
                .filterIsInstance<FieldError>()
                .map { it.field }
                .distinct()
        return "${failure.javaClass.simpleName}.\nThe settings under '${bind.name}' could not be bound" +
            (if (fields.isEmpty()) "" else " (${fields.joinToString()})") + ": check their values."
    }

    /** Where it and every cause were thrown: types and stacks, never a message, which can repeat a value. */
    fun trace(failure: Throwable): String =
        causes(failure).joinToString("\n") { cause ->
            cause.javaClass.simpleName + cause.stackTrace.joinToString("") { "\n\tat $it" }
        }

    /** The failure and its causes, the first cause last. */
    fun causes(failure: Throwable): List<Throwable> =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(DEPTH).toList()

    private const val DEPTH = 20
}
