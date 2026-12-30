package com.eolentislabs.eolent.data

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.event.ApplicationStartedEvent
import org.springframework.context.ApplicationListener
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import kotlin.system.exitProcess

/**
 * `--eolent.data.migrate-only=true`: the host starts as usual, so the application's Flyway migrations and the kernel's
 * and modules' tables are migrated, and then exits with 0 before any application runner (seeds, bootstraps) runs and
 * before it serves a request. A deployment runs it once before the host (the `migrate` service of a generated
 * application's deployment kit); a failed migration fails the start, so the exit code is not 0.
 *
 * While it runs, the web server takes a free port (it does not take the host's) and the outbox loop and the job
 * scheduler are off: they would still hold a connection when the application closes, and the driver logs that as a
 * broken one.
 */
public class EolentMigrateOnly :
    EnvironmentPostProcessor,
    ApplicationListener<ApplicationStartedEvent> {
    override fun postProcessEnvironment(
        environment: ConfigurableEnvironment,
        application: SpringApplication,
    ) {
        if (!environment.getProperty(MIGRATE_ONLY, Boolean::class.java, false)) return
        val settings =
            mapOf(
                "server.port" to "0",
                "eolent.data.outbox.dispatch" to "false",
                "eolent.jobs.enabled" to "false",
                "spring.main.banner-mode" to "off",
            )
        environment.propertySources.addFirst(MapPropertySource("eolentMigrateOnly", settings))
    }

    override fun onApplicationEvent(event: ApplicationStartedEvent) {
        val context = event.applicationContext
        if (!context.environment.getProperty(MIGRATE_ONLY, Boolean::class.java, false)) return
        System.err.println("eolent: the database is migrated; exiting before the host serves anything")
        exitProcess(SpringApplication.exit(context, { 0 }))
    }

    private companion object {
        const val MIGRATE_ONLY = "eolent.data.migrate-only"
    }
}
