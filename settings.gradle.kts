pluginManagement { includeBuild("build-logic") }

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories { mavenCentral() }
}

rootProject.name = "eolent-kotlin"

include(":kernel:eolent-kernel")
include(":kernel:eolent-kernel-web")
include(":kernel:eolent-kernel-data")
include(":kernel:eolent-kernel-data-postgresql")
include(":kernel:eolent-kernel-data-mysql")
include(":samples:conformance-host")
