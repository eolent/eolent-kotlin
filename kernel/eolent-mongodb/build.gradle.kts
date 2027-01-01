plugins { id("eolent.kotlin-library") }

description =
    "Optional: MongoDB beside the relational data of an Eolent application: a connection with a readiness check and collections that always filter by the current tenant."

dependencies {
    api(project(":kernel:eolent-kernel"))
    // Filters, Updates, Aggregates, Indexes and the BSON types that modules write their queries with (Apache-2.0, from the
    // Spring Boot BOM). Not the driver's client: it is not on the compile classpath of who uses this artifact, so a module
    // cannot pass by the tenant collections (hub spec/mongodb.md section 5).
    api("org.mongodb:mongodb-driver-core")
    api("org.mongodb:bson")
    implementation("org.mongodb:mongodb-driver-sync")
    // The readiness check of /health/ready.
    implementation(project(":kernel:eolent-kernel-web"))
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.mongodb:mongodb-driver-sync")
    testImplementation("org.testcontainers:testcontainers-mongodb")
}
