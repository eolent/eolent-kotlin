plugins { id("eolent.kotlin-library") }

description = "Eolent webhooks module, application layer: subscriptions, deliveries, signing, and the store ports."

dependencies { api(project(":kernel:eolent-kernel")) }
