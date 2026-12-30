// Not published: the example of docs/integrations.md, "A call between two commits" (a booking confirmed at a supplier),
// compiled and tested on the databases of the CI matrix. The page shows excerpts of this code.
plugins { id("eolent.kotlin-base") }

dependencies {
    implementation(project(":kernel:eolent-kernel-web"))
    implementation(project(":kernel:eolent-kernel-data"))
    implementation(project(":kernel:eolent-kernel-http"))
    testImplementation(project(":kernel:eolent-kernel-data-postgresql"))
    testImplementation(project(":kernel:eolent-kernel-data-mysql"))
    testImplementation(project(":modules:audit:eolent-audit"))
    testImplementation(project(":modules:jobs:eolent-jobs"))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testRuntimeOnly("org.postgresql:postgresql")
    // GPLv2 with the Universal FOSS Exception: test scope only (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    // One database per run, like the shared data contracts: -Peolent.db=postgres:18 (or mysql:9.7, ...).
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
    // The page whose excerpts a test compares with this code.
    inputs.file(rootProject.file("docs/integrations.md"))
}
