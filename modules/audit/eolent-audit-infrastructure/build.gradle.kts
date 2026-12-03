plugins { id("eolent.kotlin-library") }

description = "Eolent audit module, infrastructure: the log's tables (PostgreSQL and MySQL), the store, the reader, the entry check."

dependencies {
    api(project(":modules:audit:eolent-audit-application"))
    api(project(":kernel:eolent-kernel-data"))
    // Checks each entry against the hub's audit-entry.schema.json before it is written (Apache-2.0, hub ADR 0014).
    implementation(libs.json.schema.validator)
}
