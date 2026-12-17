plugins { id("eolent.kotlin-library") }

description = "Eolent files module, HTTP API: the operations a record's module maps, the wiring and the module's manifest."

dependencies {
    api(project(":modules:files:eolent-files-infrastructure"))
    api(project(":kernel:eolent-kernel-web"))
    compileOnly("jakarta.servlet:jakarta.servlet-api")
}
