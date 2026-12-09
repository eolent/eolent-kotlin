plugins { id("eolent.kotlin-library") }

description =
    "Eolent jobs module: background jobs on Eolent's own scheduler, their runs, schedules and holiday overrides. The artifact an application installs."

dependencies { api(project(":modules:jobs:eolent-jobs-api")) }
