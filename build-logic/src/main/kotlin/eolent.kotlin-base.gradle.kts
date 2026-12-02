// Shared settings for every Kotlin project of this repository.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("com.diffplug.spotless")
    id("dev.detekt")
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        allWarningsAsErrors = true
        // -java-parameters: Spring binds request parameters and constructor arguments by name.
        freeCompilerArgs.addAll("-Xjsr305=strict", "-java-parameters")
    }
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    // The Spring Boot BOM manages every Spring, Hibernate, Jackson, JUnit and Testcontainers version.
    "implementation"(platform(catalog.findLibrary("spring-boot-bom").get()))
    // Tests run on exactly the versions an application gets from the Spring Boot BOM; conflict resolution would otherwise
    // pick a newer one a dependency asks for (swagger-core asks for a newer Jackson). Not part of what is published.
    "testImplementation"(enforcedPlatform(catalog.findLibrary("spring-boot-bom").get()))
    "testImplementation"("org.junit.jupiter:junit-jupiter")
    "testImplementation"("org.jetbrains.kotlin:kotlin-test-junit5")
    "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

spotless {
    kotlin {
        ktlint()
        target("src/**/*.kt")
    }
    kotlinGradle {
        ktlint()
        target("*.gradle.kts")
    }
}

// Static analysis. detekt 2.0 is the line that supports Kotlin 2.x; it runs as part of `check`, so it blocks a
// pull request like the compiler warnings and ktlint do. The shared configuration only changes detekt's defaults.
detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    parallel = true
}
