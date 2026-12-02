plugins { id("eolent.kotlin-library") }

description = "Eolent identity module, application layer: the use cases of roles and grants, and the store ports."

dependencies {
    api(project(":modules:identity:eolent-identity-domain"))
    api(project(":modules:identity:eolent-identity-contracts"))
    // The tenants module's events: a new tenant gets its administrator role (hub ADR 0004: another module through its
    // contracts only).
    api(project(":modules:tenants:eolent-tenants-contracts"))
}
