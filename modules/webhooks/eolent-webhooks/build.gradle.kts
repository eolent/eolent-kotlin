plugins { id("eolent.kotlin-library") }

description =
    "Eolent webhooks module: events delivered to HTTP receivers, signed with Standard Webhooks. The artifact an application installs."

dependencies { api(project(":modules:webhooks:eolent-webhooks-api")) }
