plugins { id("eolent.kotlin-library") }

description = "Eolent tenants module, contracts: what other modules may use (lookup, administrator handover, events)."

dependencies { api(project(":kernel:eolent-kernel")) }
