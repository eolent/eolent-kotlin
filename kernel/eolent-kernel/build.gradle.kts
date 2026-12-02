plugins { id("eolent.kotlin-library") }

description = "Eolent kernel: modules, tenancy, permissions, errors, events. No web and no persistence framework."

dependencies {
    // Validates module manifests against the hub's module.schema.json (Apache-2.0; reads JSON with Jackson 3).
    implementation(libs.json.schema.validator)
}
