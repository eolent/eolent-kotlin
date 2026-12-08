plugins { id("eolent.kotlin-library") }

description = "Eolent jobs module, contracts: what other modules use to start a job from their own code."

dependencies { api(project(":kernel:eolent-kernel")) }
