plugins { id("eolent.kotlin-library") }

description = "Eolent webhooks module, HTTP API: the subscription and delivery operations, the wiring and the module's manifest."

dependencies {
    api(project(":modules:webhooks:eolent-webhooks-infrastructure"))
    api(project(":kernel:eolent-kernel-web"))
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
}

dependencies {
    testImplementation(project(":kernel:eolent-kernel-data-postgresql"))
    testImplementation(project(":kernel:eolent-kernel-data-mysql"))
    testImplementation(project(":modules:audit:eolent-audit"))
    testImplementation(libs.standardwebhooks)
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
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
