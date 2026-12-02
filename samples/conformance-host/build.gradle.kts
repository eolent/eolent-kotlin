// Not published: the host the hub's conformance suite runs against in CI (job "conformance (sample)"). The suite is its test.
plugins {
    id("eolent.kotlin-base")
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":kernel:eolent-kernel-web"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
}
