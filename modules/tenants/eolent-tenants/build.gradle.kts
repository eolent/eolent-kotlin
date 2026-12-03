plugins { id("eolent.kotlin-library") }

description = "Eolent tenants module: tenant management and host administration. The artifact an application installs."

dependencies { api(project(":modules:tenants:eolent-tenants-api")) }
