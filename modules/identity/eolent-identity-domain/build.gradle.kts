plugins { id("eolent.kotlin-library") }

description = "Eolent identity module, domain layer: roles, their grants and assignments, with no framework."

dependencies { api(project(":kernel:eolent-kernel")) }
