plugins { id("eolent.kotlin-library") }

description = "Eolent jobs module, application layer: jobs, runs, run now, pause and resume, holiday overrides, and the store ports."

dependencies {
    api(project(":modules:jobs:eolent-jobs-domain"))
    api(project(":modules:jobs:eolent-jobs-contracts"))
    api(project(":kernel:eolent-kernel-jobs"))
}
