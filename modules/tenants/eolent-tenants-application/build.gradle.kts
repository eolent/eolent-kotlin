plugins { id("eolent.kotlin-library") }

description = "Eolent tenants module, application layer: the use cases and the store port."

dependencies {
    api(project(":modules:tenants:eolent-tenants-domain"))
    api(project(":modules:tenants:eolent-tenants-contracts"))
}
