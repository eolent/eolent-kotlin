plugins { id("eolent.kotlin-library") }

description = "Eolent files module, application layer: the rules of file names and types, the record files service and the store ports."

dependencies {
    api(project(":kernel:eolent-kernel"))
    api(project(":modules:files:eolent-files-contracts"))
}
