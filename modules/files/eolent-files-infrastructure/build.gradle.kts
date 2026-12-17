plugins { id("eolent.kotlin-library") }

description = "Eolent files module, infrastructure: the file tables (PostgreSQL and MySQL), the folder store and the cleanup."

dependencies {
    api(project(":modules:files:eolent-files-application"))
    api(project(":kernel:eolent-kernel-data"))
}
