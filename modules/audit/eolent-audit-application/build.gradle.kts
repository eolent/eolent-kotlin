plugins { id("eolent.kotlin-library") }

description = "Eolent audit module, application layer: the consumer of the audit events and the store and reader ports."

dependencies { api(project(":modules:audit:eolent-audit-domain")) }
