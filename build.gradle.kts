import com.github.jk1.license.filter.LicenseBundleNormalizer

plugins {
    alias(libs.plugins.license.report)
    alias(libs.plugins.cyclonedx)
    alias(libs.plugins.spotless)
}

// The build scripts outside the projects (root, settings, build-logic) get the same ktlint check as the projects.
spotless {
    kotlinGradle {
        ktlint()
        target("*.gradle.kts", "build-logic/*.gradle.kts", "build-logic/src/**/*.gradle.kts")
    }
}

group = "com.eolentislabs.eolent"
version = "0.1.0-SNAPSHOT"

subprojects {
    group = rootProject.group
    version = rootProject.version
}

// ADR 0005 rule 4: the licences of every published artifact's runtime dependencies, transitive ones included,
// are checked on every pull request against allowed-licenses.json. The tools/ projects are never published.
licenseReport {
    projects = subprojects.filter { it.path.startsWith(":kernel:") || it.path.startsWith(":modules:") }.toTypedArray()
    configurations = arrayOf("runtimeClasspath")
    allowedLicensesFile = file("allowed-licenses.json")
    filters = arrayOf(LicenseBundleNormalizer())
}
