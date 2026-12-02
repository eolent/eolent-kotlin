plugins { id("eolent.kotlin-library") }

description = "Eolent on Spring MVC: module discovery, problem details, request tracing."

dependencies {
    api(project(":kernel:eolent-kernel"))
    api("org.springframework.boot:spring-boot-autoconfigure")
    api("org.springframework.boot:spring-boot-webmvc")
    // The servlet container brings the servlet API; a library compiles against it only.
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
}
