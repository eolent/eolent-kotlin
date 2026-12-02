plugins { id("eolent.kotlin-library") }

description = "Eolent identity module, contracts: what other modules may use (the events)."

dependencies { api(project(":kernel:eolent-kernel")) }
