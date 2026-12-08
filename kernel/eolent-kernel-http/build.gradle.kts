plugins { id("eolent.kotlin-library") }

description =
    "Eolent outgoing HTTP calls: a RestClient per outside service with timeouts, safe retries, a circuit breaker, telemetry and the address check."

dependencies {
    api(project(":kernel:eolent-kernel"))
    // RestClient (Apache-2.0, from the Spring Boot BOM).
    api("org.springframework:spring-web")
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // Spans of the calls (Apache-2.0, from the Spring Boot BOM; already a dependency of spring-context).
    implementation("io.micrometer:micrometer-observation")
    // The circuit breaker and the jittered backoff (hub ADR 0014 row Resilience4j, decision IQ4).
    implementation(libs.resilience4j.circuitbreaker)
    implementation(libs.resilience4j.core)
    // The request factory: its DnsResolver pins the checked addresses (hub ADR 0014 row Apache HttpClient 5).
    implementation("org.apache.httpcomponents.client5:httpclient5")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}
