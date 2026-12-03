plugins { id("eolent.kotlin-library") }

description = "Eolent audit module, domain layer: the stored audit entry, with no framework."

dependencies { api(project(":kernel:eolent-kernel")) }
