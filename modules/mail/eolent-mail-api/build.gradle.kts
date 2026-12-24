plugins { id("eolent.kotlin-library") }

description = "Eolent mail module, wiring: the auto-configuration, the dispatcher's lifecycle, the jobs and the module's manifest."

dependencies {
    api(project(":modules:mail:eolent-mail-infrastructure"))
    api(project(":kernel:eolent-kernel-web"))
}

dependencies {
    testImplementation(project(":kernel:eolent-kernel-data-postgresql"))
    testImplementation(project(":kernel:eolent-kernel-data-mysql"))
    testImplementation(project(":modules:audit:eolent-audit"))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    // GPLv2 with the Universal FOSS Exception: test scope only (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
