plugins { id("eolent.kotlin-library") }

description = "Eolent kernel: modules, tenancy, permissions, errors, events. No web and no persistence framework."

dependencies {
    // Event data and the CloudEvents JSON of the envelope are Jackson 3 trees (version from the Spring Boot BOM).
    api("tools.jackson.core:jackson-databind")
    // Validates module manifests against the hub's module.schema.json (Apache-2.0; reads JSON with Jackson 3).
    implementation(libs.json.schema.validator)
}
