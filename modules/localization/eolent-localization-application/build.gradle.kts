plugins { id("eolent.kotlin-library") }

description = "Eolent localization module, application layer: the messages of every installed module for a culture."

dependencies { api(project(":modules:localization:eolent-localization-contracts")) }
