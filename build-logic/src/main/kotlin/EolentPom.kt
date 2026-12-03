import org.gradle.api.Project
import org.gradle.api.publish.maven.MavenPom

// The POM metadata Maven Central asks for (name, description, URL, licence, developer, source control), shared by the
// libraries (eolent.kotlin-library) and the command line (cli/eolent-cli), which publishes a self-contained jar.
fun MavenPom.eolentMetadata(project: Project) {
    name.set(project.name)
    description.set(project.provider { project.description ?: error("${project.path} has no description") })
    url.set("https://github.com/eolent/eolent-kotlin")
    inceptionYear.set("2026")
    licenses {
        license {
            name.set("Apache-2.0")
            url.set("https://www.apache.org/licenses/LICENSE-2.0")
            distribution.set("repo")
        }
    }
    developers {
        developer {
            id.set("eolentislabs")
            name.set("Eolentis Labs")
            url.set("https://eolentislabs.com")
        }
    }
    organization {
        name.set("Eolentis Labs")
        url.set("https://eolentislabs.com")
    }
    scm {
        url.set("https://github.com/eolent/eolent-kotlin")
        connection.set("scm:git:https://github.com/eolent/eolent-kotlin.git")
        developerConnection.set("scm:git:ssh://git@github.com/eolent/eolent-kotlin.git")
    }
    issueManagement {
        system.set("GitHub")
        url.set("https://github.com/eolent/eolent-kotlin/issues")
    }
}
