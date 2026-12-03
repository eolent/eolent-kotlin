plugins { id("eolent.kotlin-library") }

description = "Eolent identity module, HTTP API: roles, grants, permissions, me/access, and the module's manifest."

dependencies {
    api(project(":modules:identity:eolent-identity-infrastructure"))
    api(project(":kernel:eolent-kernel-web"))
    compileOnly("jakarta.servlet:jakarta.servlet-api")
}

dependencies {
    // The tenants module: identity depends on it (its manifest), and a seeded tenant gets its administrator role.
    testImplementation(project(":modules:tenants:eolent-tenants"))
    // The audit module: the roles record their changes, and a role may be granted its permission.
    testImplementation(project(":modules:audit:eolent-audit"))
    testImplementation(project(":kernel:eolent-kernel-data-postgresql"))
    testImplementation(project(":kernel:eolent-kernel-data-mysql"))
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
