// Not published. Proves in CI that each database of the matrix starts and takes a Flyway migration from its
// vendor location. The shared data contracts replace it in K4.
plugins { id("eolent.kotlin-base") }

dependencies {
    testImplementation("org.flywaydb:flyway-core")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.flywaydb:flyway-mysql")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testRuntimeOnly("org.postgresql:postgresql")
    // GPLv2 with the Universal FOSS Exception: test scope only, never in a published artifact (plan section 5, ADR 0005).
    testRuntimeOnly("com.mysql:mysql-connector-j")
    testRuntimeOnly("org.slf4j:slf4j-simple")
}

tasks.test {
    // -Peolent.db=postgres:18 (or mysql:9.7, ...) picks the image; CI runs one job per database of the matrix.
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
