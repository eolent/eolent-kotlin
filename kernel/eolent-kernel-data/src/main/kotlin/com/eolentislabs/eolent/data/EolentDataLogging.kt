package com.eolentislabs.eolent.data

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

/**
 * Hibernate logs the database's own message of every refused statement, and that message holds values a client sent
 * (MySQL: `Duplicate entry 'x' for key 'table.index'`; PostgreSQL: `Key (code)=(x) already exists`). Its logger is off
 * unless the application's own settings turn it on: the failure still reaches the caller as an exception, and whoever
 * does not handle it logs it.
 */
public class EolentDataLogging : EnvironmentPostProcessor {
    override fun postProcessEnvironment(
        environment: ConfigurableEnvironment,
        application: SpringApplication,
    ) {
        // Last: anything the application says about this logger wins.
        environment.propertySources.addLast(MapPropertySource("eolentDataLogging", mapOf<String, Any>(SQL_ERRORS to "off")))
    }

    private companion object {
        const val SQL_ERRORS = "logging.level.org.hibernate.orm.jdbc.error"
    }
}
