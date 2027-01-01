package com.eolentislabs.eolent.load

import org.springframework.boot.logging.LogLevel
import org.springframework.boot.logging.LoggingSystem

/**
 * While a run works, only the load writes to the log (hub `spec/load.md` section 13): a create, the database layer and a
 * library log what they were given, and that is the old system's data. The levels are put back when the run ends. A load
 * program does nothing else meanwhile.
 */
internal object QuietLogs {
    const val LOGGER = "com.eolentislabs.eolent.load"

    fun <T> during(work: () -> T): T {
        val system = LoggingSystem.get(QuietLogs::class.java.classLoader)
        val before =
            system.loggerConfigurations
                .filter { !it.name.startsWith(LOGGER) && it.configuredLevel != null }
                .associate { it.name to it.configuredLevel }
        val own = system.getLoggerConfiguration(LOGGER)?.configuredLevel
        system.setLogLevel(LOGGER, LogLevel.INFO)
        before.keys.forEach { system.setLogLevel(it, LogLevel.OFF) }
        system.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.OFF)
        try {
            return work()
        } finally {
            system.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, before[LoggingSystem.ROOT_LOGGER_NAME] ?: LogLevel.INFO)
            before.forEach { (name, level) -> system.setLogLevel(name, level) }
            system.setLogLevel(LOGGER, own)
        }
    }
}
