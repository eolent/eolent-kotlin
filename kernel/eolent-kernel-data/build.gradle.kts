plugins { id("eolent.kotlin-library") }

description = "Eolent on Hibernate and JDBC: tenant partitioning that fails closed, the unit of work with its outbox, unique violations."

dependencies {
    api(project(":kernel:eolent-kernel"))
    api("org.springframework.boot:spring-boot-autoconfigure")
    // Hibernate ORM 7 and Spring's JPA support with Boot's auto-configuration; no Spring Data, no driver.
    api("org.springframework.boot:spring-boot-hibernate")
    // The kernel's own tables, with a history of their own; the vendor support comes with -data-postgresql or -data-mysql.
    api("org.flywaydb:flyway-core")
    // Binds the Kotlin @ConfigurationProperties classes, with their default values.
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation(project(":kernel:eolent-kernel-data-postgresql"))
    testImplementation(project(":kernel:eolent-kernel-data-mysql"))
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
