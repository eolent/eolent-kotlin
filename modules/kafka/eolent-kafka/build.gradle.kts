plugins { id("eolent.kotlin-library") }

description =
    "Eolent Kafka module: chosen events written to one Apache Kafka topic, and topics read into events (spec/kafka.md). The artifact an application installs."

dependencies {
    api(project(":modules:jobs:eolent-jobs"))
    api(project(":kernel:eolent-kernel-data"))
    implementation("org.apache.kafka:kafka-clients") {
        // Leaves the snappy codec out; a topic compressed with snappy then cannot be read.
        // exclude(group = "org.xerial.snappy", module = "snappy-java")
    }
    implementation("io.micrometer:micrometer-core")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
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
    testImplementation("org.testcontainers:testcontainers-kafka")
    // GPLv2 with the Universal FOSS Exception: test scope only (hub ADR 0014, decision 5).
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

tasks.test {
    // One database per run, like the shared data contracts: -Peolent.db=postgres:18 (or mysql:9.7, ...).
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
}
