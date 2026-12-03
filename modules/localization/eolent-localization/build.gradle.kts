plugins { id("eolent.kotlin-library") }

description =
    "Eolent localization module: the interface messages of every installed module and the setting Localization.DefaultCulture. " +
    "The artifact an application installs."

dependencies { api(project(":modules:localization:eolent-localization-api")) }
