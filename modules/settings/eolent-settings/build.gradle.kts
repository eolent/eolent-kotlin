plugins { id("eolent.kotlin-library") }

description =
    "Eolent settings module: the settings of tenants and of the deployment through the API, secret settings write-only. The artifact an application installs."

dependencies { api(project(":modules:settings:eolent-settings-api")) }
