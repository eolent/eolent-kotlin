plugins { id("eolent.kotlin-library") }

description = "Eolent on MySQL: the kernel's tables (Flyway, db/eolent/mysql) and Flyway's MySQL support. The application adds the driver."

dependencies {
    api(project(":kernel:eolent-kernel-data"))
    api("org.flywaydb:flyway-mysql")
    // No MySQL driver: both are copyleft, so the application adds com.mysql:mysql-connector-j itself (hub ADR 0014,
    // decision 5).
}
