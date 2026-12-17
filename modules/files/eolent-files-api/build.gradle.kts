plugins { id("eolent.kotlin-library") }

description = "Eolent files module, HTTP API: the operations a record's module maps, the wiring and the module's manifest."

dependencies {
    api(project(":modules:files:eolent-files-infrastructure"))
    api(project(":kernel:eolent-kernel-web"))
    compileOnly("jakarta.servlet:jakarta.servlet-api")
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
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
