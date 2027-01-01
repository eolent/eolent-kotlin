import com.github.jk1.license.filter.LicenseBundleNormalizer

plugins {
    alias(libs.plugins.license.report)
    alias(libs.plugins.cyclonedx)
    // Every project's plugins come from build-logic. Loading them once here, without applying them, gives all projects one
    // Kotlin Gradle plugin; Kotlin 2.5 fails a build that loads it more than once.
    id("eolent.kotlin-base") apply false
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
// The version of every published artifact (lockstep, hub ADR 0004) lives in gradle.properties: a release tag names it.

subprojects {
    group = rootProject.group
    version = rootProject.version
}

// ADR 0005 rule 4: the licences of every published artifact's runtime dependencies, transitive ones included,
// are checked on every pull request against allowed-licenses.json; for the command line (cli/) that is what its jar bundles. The tools/ projects are never published.
licenseReport {
    // The root project comes first: plugin 3.1 reads its own settings from the first project of the list. The root has
    // no runtimeClasspath, so it adds no dependencies to the report.
    projects =
        arrayOf(rootProject) +
        subprojects
            .filter {
                it.path.startsWith(
                    ":kernel:",
                ) || it.path.startsWith(":modules:") || it.path.startsWith(":cli:")
            }.toTypedArray()
    configurations = arrayOf("runtimeClasspath")
    allowedLicensesFile = file("allowed-licenses.json")
    filters = arrayOf(LicenseBundleNormalizer())
    // The packages accepted one by one in hub ADRs 0014 and 0049 (license-ignored-packages.json). The report excludes them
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
    // The roots of the published projects' runtime graphs, as lazy providers taken now: the task reads no Project at run
    // time, so it works with the configuration cache, and a project without a runtimeClasspath is skipped.
    val roots =
        subprojects
            .filter { it.path.startsWith(":kernel:") || it.path.startsWith(":modules:") || it.path.startsWith(":cli:") }
            .mapNotNull { project ->
                project.configurations
                    .findByName("runtimeClasspath")
                    ?.incoming
                    ?.resolutionResult
                    ?.rootComponent
            }
    doLast {
        val seen = mutableSetOf<String>()
        val wrong = mutableSetOf<String>()

        fun visit(component: org.gradle.api.artifacts.result.ResolvedComponentResult) {
            val version = component.moduleVersion ?: return
            val name = "${version.group}:${version.name}"
            if (!seen.add("$name:${version.version}")) return
            if (name in ignored && ignored[name] != version.version) wrong += "$name:${version.version}"
            component.dependencies
                .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                .forEach { visit(it.selected) }
        }
        roots.forEach { visit(it.get()) }
        check(wrong.isEmpty()) { "Accepted only in another version (license-ignored-packages.json names the decision): $wrong" }
    }
}

tasks.named("checkLicense") { dependsOn(checkIgnoredPackages) }

// Hub ADR 0004: the version of a module's manifest is the version of the packages this repository publishes. A release
// bumps gradle.properties, and this check fails on any manifest left behind.
val checkManifestVersions by tasks.registering {
    description = "Fails when a published module's manifest has another version than the packages."
    val expected = version.toString()
    val manifests =
        fileTree("modules") { include("*/*-api/src/main/resources/META-INF/eolent/modules/*/module.json") }
    inputs.files(manifests)
    doLast {
        val wrong =
            manifests.files.mapNotNull { file ->
                @Suppress("UNCHECKED_CAST")
                val json = groovy.json.JsonSlurper().parse(file) as Map<String, Any>
                file.takeIf { json["version"] != expected }?.let { "${it.relativeTo(rootDir)}: ${json["version"]}" }
            }
        check(manifests.files.isNotEmpty()) { "No module manifest found." }
        check(wrong.isEmpty()) { "Module manifests whose version is not $expected:\n" + wrong.joinToString("\n") }
    }
}

tasks.named("check") { dependsOn(checkManifestVersions) }
