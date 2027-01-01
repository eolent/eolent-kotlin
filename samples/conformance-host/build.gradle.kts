// Not published: the host the hub's conformance suite runs against in CI (job "conformance (sample, <database>)"). The
// suite is its test.
plugins {
    id("eolent.kotlin-base")
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(project(":kernel:eolent-kernel-web"))
    implementation(project(":kernel:eolent-kernel-data-postgresql"))
    implementation(project(":kernel:eolent-kernel-data-mysql"))
    implementation(project(":modules:tenants:eolent-tenants"))
    implementation(project(":modules:audit:eolent-audit"))
    implementation(project(":modules:localization:eolent-localization"))
    implementation(project(":modules:identity:eolent-identity"))
    implementation(project(":modules:jobs:eolent-jobs"))
    implementation(project(":modules:kafka:eolent-kafka"))
    implementation(project(":modules:settings:eolent-settings"))
    implementation(project(":modules:webhooks:eolent-webhooks"))
    implementation(project(":modules:files:eolent-files"))
    implementation(project(":modules:mail:eolent-mail"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    // The application's own choice of MySQL driver (GPLv2 with the Universal FOSS Exception, hub ADR 0014 decision 5):
    // this sample is an application, never a published artifact.
    runtimeOnly("com.mysql:mysql-connector-j")
}

// One name whatever the version, for the scripts and the CI jobs that start it.
tasks.bootJar { archiveFileName = "conformance-host.jar" }
