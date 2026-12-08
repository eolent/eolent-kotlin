plugins { id("eolent.kotlin-library") }

description =
    "Eolent webhooks module, infrastructure: the subscription and delivery tables (PostgreSQL and MySQL), the outbox subscriber and the delivery dispatcher."

dependencies {
    api(project(":modules:webhooks:eolent-webhooks-application"))
    api(project(":kernel:eolent-kernel-data"))
    api(project(":kernel:eolent-kernel-http"))
}
