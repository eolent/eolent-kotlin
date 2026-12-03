// The command line of the Kotlin stack. Published as ONE self-contained jar, so the launcher
// (cli/launcher/Eolent.java) can check a single pinned SHA-256 and run it with the JDK alone: the jar bundles its runtime
// dependencies (with their licence files under META-INF/licenses/) and its POM lists none.
plugins {
    id("eolent.kotlin-base")
    `java-library`
    `maven-publish`
}

description = "Eolent command line for the Kotlin stack: one self-contained jar, started by the Eolent launcher with the JDK alone."

dependencies {
    // Jackson 3 (version from the Spring Boot BOM): the --json report, later manifests and the MCP messages.
    implementation("tools.jackson.core:jackson-databind")
}

// The versions a generated application builds with: this release's Eolent version and the Kotlin and Spring Boot versions
// this repository is built and tested with, plus the Gradle of its wrapper (the template's wrapper is a copy of it).
val versionProperties by tasks.registering {
    val folder = layout.buildDirectory.dir("generated/version")
    val values =
        mapOf(
            "version" to project.version.toString(),
            "kotlin" to libs.versions.kotlin.get(),
            "springBoot" to
                libs.versions.spring.boot
                    .get(),
            "eolentReact" to
                libs.versions.eolent.react
                    .get(),
            "eolentWeb" to
                libs.versions.eolent.web
                    .get(),
        )
    inputs.properties(values)
    outputs.dir(folder)
    doLast {
        folder
            .get()
            .file("META-INF/eolent/cli/version.properties")
            .asFile
            .apply { parentFile.mkdirs() }
            .writeText(values.entries.joinToString("") { "${it.key}=${it.value}\n" })
    }
}

// The application template: src/main/templates/application, plus this repository's Gradle wrapper (so a generated
// application builds with the Gradle this repository is tested with), and an index of the files, since a jar's
// resources cannot be listed. A file ending in .tmpl is rendered by TemplateEngine; any other is copied as it is.
val applicationTemplate by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("generated/templates"))
    into("META-INF/eolent/templates/application") {
        from(layout.projectDirectory.dir("src/main/templates/application"))
        from(rootProject.layout.projectDirectory) { include("gradlew", "gradlew.bat", "gradle/wrapper/**") }
    }
    // The files `eolent module add` writes into an application.
    into("META-INF/eolent/templates/module") { from(layout.projectDirectory.dir("src/main/templates/module")) }
    // The files `eolent entity add` (and `module add` for its first entity) writes.
    into("META-INF/eolent/templates/entity") { from(layout.projectDirectory.dir("src/main/templates/entity")) }
    val base = layout.buildDirectory.dir("generated/templates/META-INF/eolent/templates")
    doLast {
        for (template in listOf("application", "module", "entity")) {
            val folder = base.get().dir(template).asFile
            val files =
                folder
                    .walkTopDown()
                    .filter { it.isFile && it.name != "index.txt" }
                    .map { it.relativeTo(folder).invariantSeparatorsPath }
                    .sorted()
                    .toList()
            folder.resolve("index.txt").writeText(files.joinToString("\n", postfix = "\n"))
        }
    }
}

sourceSets.main {
    resources.srcDir(versionProperties)
    resources.srcDir(applicationTemplate)
}
tasks.processResources {
    // The launcher travels in the jar too: `eolent new` writes it into an application with the pin it was started with.
    from(layout.projectDirectory.file("../launcher/Eolent.java")) { into("META-INF/eolent/launcher") }
}

// The launcher is compiled before it runs, by the JDK of the user. Compiling it for JDK 11 here proves that JDK 11 to 24
// get its "needs JDK 25" message instead of a compile error.
val compileLauncher by tasks.registering(JavaCompile::class) {
    source(layout.projectDirectory.dir("../launcher"))
    classpath = files()
    destinationDirectory = layout.buildDirectory.dir("launcher-jdk11")
    options.release = 11
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}
tasks.named("check") { dependsOn(compileLauncher) }

val bundledList by tasks.registering {
    val file = layout.buildDirectory.file("bundled/META-INF/eolent/cli/bundled.txt")
    // The jars that end up inside, as group:name:version (platforms such as BOMs have no jar and are not listed).
    val components =
        configurations.runtimeClasspath.flatMap { configuration ->
            configuration.incoming.artifacts.resolvedArtifacts.map { artifacts ->
                artifacts
                    .map { it.id.componentIdentifier }
                    .filterIsInstance<org.gradle.api.artifacts.component.ModuleComponentIdentifier>()
                    .map { "${it.group}:${it.module}:${it.version}" }
                    .sorted()
            }
        }
    inputs.property("components", components)
    outputs.dir(layout.buildDirectory.dir("bundled"))
    doLast {
        file
            .get()
            .asFile
            .apply { parentFile.mkdirs() }
            .writeText(components.get().joinToString("\n", postfix = "\n"))
    }
}

tasks.jar {
    manifest {
        attributes(
            "Main-Class" to "com.eolentislabs.eolent.cli.MainKt",
            "Implementation-Title" to "eolent-cli",
            "Implementation-Version" to project.version,
            // jackson-core ships classes for Java 17+ under META-INF/versions/17; without this they would be ignored.
            "Multi-Release" to "true",
        )
    }
    val runtime = configurations.runtimeClasspath
    inputs.files(runtime)
    from({
        runtime.get().filter { it.name.endsWith(".jar") }.map { jar ->
            zipTree(jar).matching {
                exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF")
                exclude("module-info.class", "META-INF/versions/*/module-info.class")
                exclude("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
            }
        }
    })
    // Each bundled library's licence and notice files, kept apart so none overwrites another (Apache-2.0 section 4).
    runtime.get().filter { it.name.endsWith(".jar") }.forEach { jar ->
        from(zipTree(jar).matching { include("META-INF/LICENSE*", "META-INF/NOTICE*") }) {
            eachFile { path = "META-INF/licenses/${jar.nameWithoutExtension}/$name" }
            includeEmptyDirs = false
        }
    }
    // What the jar bundles, by coordinates; their licences are checked by checkLicense like every published dependency.
    from(bundledList)
    // Two bundled libraries shipping the same file (a META-INF/services registration, say) fails the build instead of
    // silently keeping one. Directories repeat in every jar and are not files.
    duplicatesStrategy = DuplicatesStrategy.FAIL
    includeEmptyDirs = false
}

java { withSourcesJar() }

val javadocJar by tasks.registering(Jar::class) {
    archiveClassifier = "javadoc"
    val readme = layout.buildDirectory.file("javadoc-readme/README.md")
    doFirst {
        readme.get().asFile.apply { parentFile.mkdirs() }.writeText(
            "# eolent-cli\n\nA command line, not a library: run it with the Eolent launcher. See https://github.com/eolent/eolent-kotlin.\n",
        )
    }
    from(layout.buildDirectory.dir("javadoc-readme"))
}

publishing {
    publications {
        register<MavenPublication>("maven") {
            artifact(tasks.jar)
            artifact(tasks.named("sourcesJar"))
            artifact(javadocJar)
            pom { eolentMetadata(project) }
        }
    }
    repositories {
        maven {
            name = "staging"
            url = uri(rootProject.layout.buildDirectory.dir("staging-deploy"))
        }
    }
}

tasks.test {
    dependsOn(tasks.jar)
    systemProperty(
        "eolent.cli.jar",
        tasks.jar
            .get()
            .archiveFile
            .get()
            .asFile.absolutePath,
    )
    systemProperty("eolent.cli.version", project.version.toString())
    systemProperty(
        "eolent.launcher.source",
        layout.projectDirectory
            .file("../launcher/Eolent.java")
            .asFile.absolutePath,
    )
}
