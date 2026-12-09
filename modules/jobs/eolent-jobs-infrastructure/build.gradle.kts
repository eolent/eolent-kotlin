plugins { id("eolent.kotlin-library") }

description = "Eolent jobs module, infrastructure: the run, lock, schedule and holiday tables (PostgreSQL and MySQL) and their JDBC store."

dependencies {
    api(project(":modules:jobs:eolent-jobs-application"))
    api(project(":kernel:eolent-kernel-data"))
}
