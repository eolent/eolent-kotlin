// A published Eolent library: explicit API mode, so every public declaration is a deliberate choice, and a Maven
// publication with the metadata Maven Central asks for (name, description, URL, licence, developer, source control),
// a sources jar and a javadoc jar. The publication goes to the root project's staging repository (build/staging-deploy);
// the release workflow signs it and uploads it to the Central Portal (docs/releasing.md).
plugins {
    id("eolent.kotlin-base")
    `java-library`
    `maven-publish`
}

kotlin { explicitApi() }

java { withSourcesJar() }

// Maven Central requires a javadoc jar. The API documentation is the KDoc in the sources jar; this jar says so.
val javadocReadme by tasks.registering {
    val readme = layout.buildDirectory.file("javadoc-readme/README.md")
    val text =
        "# ${project.name}\n\nThe API documentation is the KDoc in the sources jar " +
            "(${project.name}-${project.version}-sources.jar). See https://github.com/eolent/eolent-kotlin.\n"
    inputs.property("text", text)
    outputs.file(readme)
    doLast { readme.get().asFile.writeText(text) }
}

val javadocJar by tasks.registering(Jar::class) {
    archiveClassifier = "javadoc"
    from(javadocReadme)
}

publishing {
    publications {
        register<MavenPublication>("maven") {
            from(components["java"])
            artifact(javadocJar)
            // Concrete versions in the POM: the versions this build resolved, also of the dependencies whose version
            // comes from the Spring Boot BOM, so a Maven build gets what was tested.
            versionMapping {
                usage("java-api") { fromResolutionOf("runtimeClasspath") }
                usage("java-runtime") { fromResolutionResult() }
            }
            pom {
                name = project.name
                description = provider { project.description ?: error("${project.path} has no description") }
                url = "https://github.com/eolent/eolent-kotlin"
                inceptionYear = "2026"
                licenses {
                    license {
                        name = "Apache-2.0"
                        url = "https://www.apache.org/licenses/LICENSE-2.0"
                        distribution = "repo"
                    }
                }
                developers {
                    developer {
                        id = "eolentislabs"
                        name = "Eolentis Labs"
                        url = "https://eolentislabs.com"
                    }
                }
                organization {
                    name = "Eolentis Labs"
                    url = "https://eolentislabs.com"
                }
                scm {
                    url = "https://github.com/eolent/eolent-kotlin"
                    connection = "scm:git:https://github.com/eolent/eolent-kotlin.git"
                    developerConnection = "scm:git:ssh://git@github.com/eolent/eolent-kotlin.git"
                }
                issueManagement {
                    system = "GitHub"
                    url = "https://github.com/eolent/eolent-kotlin/issues"
                }
            }
        }
    }
    repositories {
        maven {
            name = "staging"
            url = uri(rootProject.layout.buildDirectory.dir("staging-deploy"))
        }
    }
}
