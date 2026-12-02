plugins { id("eolent.kotlin-library") }

description =
    "Eolent audit module: the audit log, written from the audit events and read through the API. The artifact an application installs."

dependencies { api(project(":modules:audit:eolent-audit-api")) }
