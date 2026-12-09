plugins { id("eolent.kotlin-library") }

description =
    "Eolent settings module, application layer: the settings of a tenant and of the deployment, secrets write-only, and their re-encryption."

dependencies { api(project(":kernel:eolent-kernel")) }
