plugins { id("eolent.kotlin-library") }

description = "Eolent identity module: roles, grants and the permissions of the callers. The artifact an application installs."

dependencies { api(project(":modules:identity:eolent-identity-api")) }
