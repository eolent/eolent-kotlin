pluginManagement { includeBuild("build-logic") }

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories { mavenCentral() }
}

rootProject.name = "eolent-kotlin"

include(":kernel:eolent-kernel")
include(":kernel:eolent-kernel-web")
include(":tools:db-smoke")
include(":samples:conformance-host")
