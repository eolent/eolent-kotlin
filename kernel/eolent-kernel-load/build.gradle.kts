plugins { id("eolent.kotlin-library") }

description =
    "The load of an old application's data into an Eolent application (hub spec/load.md): for a load program, never for a web application."

dependencies {
    api(project(":kernel:eolent-kernel"))
    api(project(":kernel:eolent-kernel-data"))
    api(project(":kernel:eolent-kernel-web"))
    // Reads the mapping and checks it against the hub's load-mapping.schema.json, as the kernel does its manifests.
    implementation(libs.json.schema.validator)
    // The request of a create is a Kotlin class: its constructor says which fields there are and which may be empty.
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // A load program is the application, with its controllers on the classpath; it starts no web server.
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation(project(":kernel:eolent-kernel-data-postgresql"))
    testImplementation(project(":kernel:eolent-kernel-data-mysql"))
    testImplementation(project(":modules:mail:eolent-mail"))
    testImplementation(project(":modules:jobs:eolent-jobs"))
    testImplementation(project(":modules:audit:eolent-audit"))
    testImplementation(project(":modules:files:eolent-files"))
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    testRuntimeOnly("org.postgresql:postgresql")
    // GPLv2 with the Universal FOSS Exception: test scope only, never in a published artifact (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    // One database per run: -Peolent.db=postgres:18 (or mysql:9.7, ...).
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
