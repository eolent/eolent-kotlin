plugins { id("eolent.kotlin-library") }

description = "Eolent on Hibernate: tenant partitioning that fails closed, unique violations."

dependencies {
    api(project(":kernel:eolent-kernel"))
    api("org.springframework.boot:spring-boot-autoconfigure")
    // Hibernate ORM 7 and Spring's JPA support with Boot's auto-configuration; no Spring Data, no driver.
    api("org.springframework.boot:spring-boot-hibernate")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.flywaydb:flyway-mysql")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testRuntimeOnly("org.postgresql:postgresql")
    // GPLv2 with the Universal FOSS Exception: test scope only, never in a published artifact (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    // The shared data contracts run on one database per run: -Peolent.db=postgres:18 (or mysql:9.7, ...). CI runs one job
    // per database of the matrix.
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
