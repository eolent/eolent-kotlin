// Not published. The sample host the hub's conformance suite runs against in CI: the kernel's web layer with an
// in-memory, tenant-scoped widgets collection, the fixtures' tenants and principals, and their tokens.
plugins {
    id("eolent.kotlin-base")
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":kernel:eolent-kernel-web"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
}
