plugins { id("eolent.kotlin-library") }

description = "Eolent on Spring MVC: module discovery, problem details, request tracing, authentication, tenancy and permissions."

dependencies {
    api(project(":kernel:eolent-kernel"))
    api("org.springframework.boot:spring-boot-autoconfigure")
    api("org.springframework.boot:spring-boot-webmvc")
    // Verifies bearer tokens (JWT, with JWKS or a shared key); Spring Security's filter chain is not used.
    api("org.springframework.security:spring-security-oauth2-jose")
    // Binds the Kotlin @ConfigurationProperties classes, with their default values.
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // The OpenAPI 3.1 description at /openapi/v1.json (hub spec/api-conventions.md section 1), with the Eolent profile.
    api(libs.springdoc.webmvc.api) {
        // Logging is the application's choice (hub ADR 0014: Logback is never a dependency of an Eolent artifact).
        exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
    }
    // The servlet container brings the servlet API; a library compiles against it only.
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
}
