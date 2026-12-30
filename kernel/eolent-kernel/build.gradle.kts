plugins { id("eolent.kotlin-library") }

description = "Eolent kernel: modules, tenancy, permissions, errors, events. No web and no persistence framework."

dependencies {
    // Event data and the CloudEvents JSON of the envelope are Jackson 3 trees (version from the Spring Boot BOM).
    api("tools.jackson.core:jackson-databind")
    // Finds the Kotlin properties that start with `is`, whose names Jackson would change.
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // Validates module manifests against the hub's module.schema.json (Apache-2.0; reads JSON with Jackson 3).
    implementation(libs.json.schema.validator)
    // ICU MessageFormat with CLDR plural rules for the messages of spec/localization.md (Unicode-3.0, hub ADR 0005).
    implementation(libs.icu4j)
}
