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
include(":kernel:eolent-kernel-jobs")
include(":kernel:eolent-kernel-http")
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
include(":modules:localization:eolent-localization-contracts")
include(":modules:localization:eolent-localization-application")
include(":modules:localization:eolent-localization-api")
include(":modules:localization:eolent-localization")
include(":modules:identity:eolent-identity-domain")
include(":modules:identity:eolent-identity-contracts")
include(":modules:identity:eolent-identity-application")
include(":modules:identity:eolent-identity-infrastructure")
include(":modules:identity:eolent-identity-api")
include(":modules:identity:eolent-identity")
include(":modules:jobs:eolent-jobs-domain")
include(":modules:jobs:eolent-jobs-contracts")
include(":modules:jobs:eolent-jobs-application")
include(":modules:jobs:eolent-jobs-infrastructure")
include(":modules:jobs:eolent-jobs-api")
include(":modules:jobs:eolent-jobs")
include(":modules:settings:eolent-settings-application")
include(":modules:settings:eolent-settings-api")
include(":modules:settings:eolent-settings")
include(":cli:eolent-cli")
include(":samples:conformance-host")
