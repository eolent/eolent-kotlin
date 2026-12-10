package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.secrets.SecretColumn
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener

/**
 * Warns after the start while any secret column still holds values on a legacy purpose: a release that removes the
 * legacy fallback must not be installed while it does. It never stops the host; a column that cannot be read is logged
 * and skipped. It runs in the background and decrypts every row of each column that has a legacy purpose, because only
 * decrypting tells which purpose a value is on; the cost ends when the column's legacy purposes are removed.
 */
public class LegacySecretCheck(
    private val columns: List<SecretColumn>,
    private val rows: SecretColumnRows,
) {
    @EventListener(ApplicationReadyEvent::class)
    public fun start() {
        if (columns.any { it.legacyPurposes.isNotEmpty() }) {
            Thread.ofVirtual().name("eolent-legacy-secrets").start(::check)
        }
    }

    /** Runs the check once. */
    public fun check() {
        for (column in columns.filter { it.legacyPurposes.isNotEmpty() }) {
            val name = "${column.module}.${column.entity}.${column.property}"
            try {
                val count = rows.countLegacy(column)
                if (count.legacy > 0) {
                    logger.log(
                        System.Logger.Level.WARNING,
                        "${count.legacy} values of the secret $name are still on a legacy purpose; the re-encryption jobs " +
                            "rewrite them. Do not upgrade past the release that removes the legacy purpose until this is zero",
                    )
                }
                if (count.unreadable > 0) {
                    logger.log(System.Logger.Level.WARNING, "${count.unreadable} values of the secret $name cannot be decrypted")
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
            ) {
                logger.log(System.Logger.Level.WARNING, "The legacy-purpose values of the secret $name could not be counted", exception)
            }
        }
    }

    private companion object {
        val logger: System.Logger = System.getLogger(LegacySecretCheck::class.java.name)
    }
}
