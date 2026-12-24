plugins { id("eolent.kotlin-library") }

description =
    "Eolent mail module, infrastructure: the message table (PostgreSQL and MySQL), the sender, and the SMTP transport on Angus Mail."

dependencies {
    api(project(":modules:mail:eolent-mail-application"))
    api(project(":kernel:eolent-kernel-data"))
    api(project(":kernel:eolent-kernel-http"))
    // The SMTP library of hub ADR 0027 decision 10 (version from the Spring Boot BOM): EPL-2.0 or GPL-2.0 with the Classpath
    // Exception, a named exception in license-ignored-packages.json.
    // The address check's resolver is an Apache HttpClient DnsResolver (the relay is resolved through it, never by the library).
    compileOnly("org.apache.httpcomponents.client5:httpclient5")
    implementation("org.eclipse.angus:angus-mail")
    runtimeOnly("org.eclipse.angus:angus-activation")
}
