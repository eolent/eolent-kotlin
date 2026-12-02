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
include(":modules:tenants:eolent-tenants-domain")
include(":modules:tenants:eolent-tenants-contracts")
include(":modules:tenants:eolent-tenants-application")
include(":modules:tenants:eolent-tenants-infrastructure")
include(":modules:tenants:eolent-tenants-api")
include(":modules:tenants:eolent-tenants")
include(":modules:audit:eolent-audit-domain")
include(":modules:audit:eolent-audit-application")
include(":modules:audit:eolent-audit-infrastructure")
include(":modules:audit:eolent-audit-api")
include(":modules:audit:eolent-audit")
include(":samples:conformance-host")
