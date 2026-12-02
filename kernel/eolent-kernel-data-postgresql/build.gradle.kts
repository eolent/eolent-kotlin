plugins { id("eolent.kotlin-library") }

description = "Eolent on PostgreSQL: the kernel's tables (Flyway, db/eolent/postgresql), Flyway's PostgreSQL support and the driver."

dependencies {
    api(project(":kernel:eolent-kernel-data"))
    api("org.flywaydb:flyway-database-postgresql")
    // BSD-2-Clause (hub ADR 0014). Its checker-qual dependency carries annotations for compile-time checks only.
    runtimeOnly("org.postgresql:postgresql") { exclude(group = "org.checkerframework") }
}
