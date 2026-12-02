plugins { id("eolent.kotlin-library") }

description = "Eolent tenants module, infrastructure: the tables (PostgreSQL and MySQL), the store and the tenant directory."

dependencies {
    api(project(":modules:tenants:eolent-tenants-application"))
    api(project(":kernel:eolent-kernel-data"))
}
