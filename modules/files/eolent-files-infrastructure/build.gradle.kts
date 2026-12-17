plugins { id("eolent.kotlin-library") }

description = "Eolent files module, infrastructure: the file tables (PostgreSQL and MySQL), the folder and S3 stores and the cleanup."

dependencies {
    api(project(":modules:files:eolent-files-application"))
    api(project(":kernel:eolent-kernel-data"))
    // No AWS type appears in the module's contract: it stays behind FileStore (ADR 0005 rule 3).
    implementation(libs.aws.sdk.s3)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers")
}
