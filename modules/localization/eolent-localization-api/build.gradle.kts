plugins { id("eolent.kotlin-library") }

description = "Eolent localization module, HTTP API: the public resources operation and the module's manifest."

dependencies {
    api(project(":modules:localization:eolent-localization-application"))
    api(project(":kernel:eolent-kernel-web"))
    compileOnly("jakarta.servlet:jakarta.servlet-api")
}

dependencies {
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
}
