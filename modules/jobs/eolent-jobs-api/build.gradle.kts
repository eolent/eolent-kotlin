plugins { id("eolent.kotlin-library") }

description = "Eolent jobs module, HTTP API: the job, run and holiday operations, the scheduler's wiring and the module's manifest."

dependencies {
    api(project(":modules:jobs:eolent-jobs-infrastructure"))
    api(project(":kernel:eolent-kernel-web"))
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
}

dependencies {
    testImplementation(project(":kernel:eolent-kernel-data-postgresql"))
    testImplementation(project(":kernel:eolent-kernel-data-mysql"))
    testImplementation(project(":modules:audit:eolent-audit"))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    // GPLv2 with the Universal FOSS Exception: test scope only (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    // One database per run, like the shared data contracts: -Peolent.db=postgres:18 (or mysql:9.7, ...).
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
