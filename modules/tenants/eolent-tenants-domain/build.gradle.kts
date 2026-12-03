plugins { id("eolent.kotlin-library") }

description = "Eolent tenants module, domain layer: the tenant and its rules, with no framework."

dependencies { api(project(":kernel:eolent-kernel")) }
