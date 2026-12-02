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
    // The Jakarta EE API jars accepted one by one in hub ADR 0014 (license-ignored-packages.json). The report excludes them
    // by name; checkIgnoredPackages makes sure the version is the one accepted, so a new version needs a new decision.
    excludes = ignoredPackages().keys.toTypedArray()
}

fun ignoredPackages(): Map<String, String> {
    @Suppress("UNCHECKED_CAST")
    val json = groovy.json.JsonSlurper().parse(file("license-ignored-packages.json")) as Map<String, Any>

    @Suppress("UNCHECKED_CAST")
    val packages = json["packages"] as List<Map<String, String>>
    return packages.associate { it.getValue("moduleName") to it.getValue("moduleVersion") }
}

val checkIgnoredPackages by tasks.registering {
    description = "Fails when a package of license-ignored-packages.json resolves to a version other than the one accepted."
    val ignored = ignoredPackages()
    val resolved =
        provider {
            subprojects
                .filter { it.path.startsWith(":kernel:") || it.path.startsWith(":modules:") }
                .flatMap { project ->
                    project.configurations
                        .getByName("runtimeClasspath")
                        .incoming.resolutionResult.allComponents
                        .mapNotNull { it.moduleVersion }
                        .map { "${it.group}:${it.name}" to it.version }
                }.toSet()
        }
    doLast {
        val wrong = resolved.get().filter { (name, version) -> name in ignored && ignored[name] != version }
        check(wrong.isEmpty()) { "Accepted only in another version (hub ADR 0014, license-ignored-packages.json): $wrong" }
    }
}

tasks.named("checkLicense") { dependsOn(checkIgnoredPackages) }
