plugins { id("eolent.kotlin-library") }

description = "Eolent identity module, infrastructure: the tables (PostgreSQL and MySQL) and the stores."

dependencies {
    api(project(":modules:identity:eolent-identity-application"))
    api(project(":kernel:eolent-kernel-data"))
}
