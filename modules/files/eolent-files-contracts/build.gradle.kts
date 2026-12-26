plugins { id("eolent.kotlin-library") }

description = "Eolent files module, contracts: what another module uses to attach files to its records (spec/files.md)."

dependencies { api(project(":kernel:eolent-kernel")) }
