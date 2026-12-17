plugins { id("eolent.kotlin-library") }

description =
    "Eolent files module: the files that other modules attach to their records (spec/files.md). The artifact an application installs."

dependencies { api(project(":modules:files:eolent-files-api")) }
