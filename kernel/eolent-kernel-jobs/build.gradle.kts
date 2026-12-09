plugins { id("eolent.kotlin-library") }

description = "Eolent background jobs: schedules (cron, time zones, daylight saving), working-day calendars and the scheduler."

dependencies {
    api(project(":kernel:eolent-kernel"))
    // CronExpression: the next occurrence of a cron expression (Apache-2.0, version from the Spring Boot BOM).
    implementation("org.springframework:spring-context")
    // The public holidays of workingDays:CZ and workingDays:US (Apache-2.0, hub ADR 0014; JAXB binding, EDL-1.0).
    implementation(libs.jollyday.core)
    runtimeOnly(libs.jollyday.jaxb)
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}
