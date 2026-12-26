plugins { id("eolent.kotlin-library") }

description = "Eolent mail module, application layer: the settings, the delivery rules, the transport and store ports."

dependencies { api(project(":kernel:eolent-kernel")) }
