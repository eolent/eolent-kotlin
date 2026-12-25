plugins { id("eolent.kotlin-library") }

description =
    "Eolent mail module: sends the e-mail that other modules queue in their units of work (hub ADR 0027). The artifact an application installs."

dependencies { api(project(":modules:mail:eolent-mail-api")) }
