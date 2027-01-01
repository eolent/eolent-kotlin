import java.util.zip.ZipFile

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
    // Jackson 3 (version from the Spring Boot BOM): the --json report, the manifests and the MCP messages.
    implementation("tools.jackson.core:jackson-databind")
    // eolent mcp: the official MCP Java SDK, its stdio transport and Jackson 3 mapping.
    implementation(libs.mcp.core)
    implementation(libs.mcp.json.jackson3)
    // The SDK logs through SLF4J; without a provider it writes three warning lines on stderr at every start.
    runtimeOnly("org.slf4j:slf4j-nop")
    // eolent db import reads PostgreSQL with the driver the kernel is tested with. There is no MySQL driver here: its
    // licence keeps it out of every Eolent artifact (hub ADR 0014, decision 5); the command loads the application's.
    implementation("org.postgresql:postgresql")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-mysql")
    // GPLv2 with the Universal FOSS Exception: test scope only.
    testRuntimeOnly("com.mysql:mysql-connector-j")
    constraints {
        // Reactor comes from the Spring Boot BOM (a release); the SDK alone would ask for a release candidate.
        implementation("io.projectreactor:reactor-core") { version { require("3.9.0") } }
        // One version of the schema validator in the CLI, the one the kernel is tested with.
        implementation(libs.json.schema.validator)
    }
}

// A pre-release (alpha, beta, milestone, release candidate, snapshot) bundled into the jar fails the build: the CLI
// ships only released libraries.
val checkReleasedDependencies by tasks.registering {
    val components =
        configurations.runtimeClasspath.flatMap { configuration ->
            configuration.incoming.artifacts.resolvedArtifacts.map { artifacts ->
                artifacts
                    .map { it.id.componentIdentifier }
                    .filterIsInstance<org.gradle.api.artifacts.component.ModuleComponentIdentifier>()
                    .map { "${it.group}:${it.module}:${it.version}" }
            }
        }
    inputs.property("components", components)
    doLast {
        val preRelease = Regex("""(?i)[.-](alpha|beta|m\d+|rc\d*|cr\d*|snapshot)([.-]?\d*)?$""")
        val found = components.get().filter { preRelease.containsMatchIn(it.substringAfterLast(':')) }
        check(found.isEmpty()) { "The CLI would bundle pre-release versions: $found" }
    }
}
tasks.named("check") { dependsOn(checkReleasedDependencies) }

// ServiceLoader registrations that several bundled jars ship under one name (jackson-core and jackson-dataformat-yaml
// both register a TokenStreamFactory) are merged, not dropped: dropping either would break JSON or YAML at runtime.
val mergedServices by tasks.registering {
    val out = layout.buildDirectory.dir("merged-services")
    val runtime = configurations.runtimeClasspath
    inputs.files(runtime)
    outputs.dir(out)
    doLast {
        val merged = sortedMapOf<String, MutableSet<String>>()
        runtime.get().filter { it.name.endsWith(".jar") }.forEach { jar ->
            ZipFile(jar).use { zip ->
                zip
                    .entries()
                    .asSequence()
                    .filter { !it.isDirectory && it.name.startsWith("META-INF/services/") }
                    .forEach { entry ->
                        val lines =
                            zip
                                .getInputStream(entry)
                                .bufferedReader()
                                .readLines()
                                .map { it.trim() }
                        merged.getOrPut(entry.name) { linkedSetOf() } += lines.filter { it.isNotEmpty() && !it.startsWith("#") }
                    }
            }
        }
        out.get().asFile.deleteRecursively()
        merged.forEach { (name, lines) ->
            out
                .get()
                .file(name)
                .asFile
                .apply { parentFile.mkdirs() }
                .writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }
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
    // The files `eolent job add` and `eolent client add` write.
    into("META-INF/eolent/templates/history") { from(layout.projectDirectory.dir("src/main/templates/history")) }
    into("META-INF/eolent/templates/bulk") { from(layout.projectDirectory.dir("src/main/templates/bulk")) }
    into("META-INF/eolent/templates/job") { from(layout.projectDirectory.dir("src/main/templates/job")) }
    into("META-INF/eolent/templates/queued-job") { from(layout.projectDirectory.dir("src/main/templates/queued-job")) }
    into("META-INF/eolent/templates/client") { from(layout.projectDirectory.dir("src/main/templates/client")) }
    // The files `eolent action add` writes.
    into("META-INF/eolent/templates/action") { from(layout.projectDirectory.dir("src/main/templates/action")) }
    // The files `eolent action add --collection` writes.
    into("META-INF/eolent/templates/collection-action") { from(layout.projectDirectory.dir("src/main/templates/collection-action")) }
    // The files `eolent attachments add` (and `entity add --attachments`) writes.
    into("META-INF/eolent/templates/attachments") { from(layout.projectDirectory.dir("src/main/templates/attachments")) }
    // The files `eolent import add` (and the import of `entity add`) writes.
    into("META-INF/eolent/templates/import") { from(layout.projectDirectory.dir("src/main/templates/import")) }
    // The files `eolent entity add --lines-of` writes.
    into("META-INF/eolent/templates/lines") { from(layout.projectDirectory.dir("src/main/templates/lines")) }
    // The user documents of this version, for eolent mcp's search_docs and read_doc (eolent-docs/<file>): every docs/*.md
    // but releasing.md, which is for this repository's maintainers.
    into("META-INF/eolent/docs") {
        from(rootProject.layout.projectDirectory.dir("docs")) {
            include("*.md")
            exclude("releasing.md")
        }
        // The manifest's JSON schema, the copy this version of the kernel checks module.json against: search_docs renders
        // it as eolent-docs/schema/module.schema.md, one section per definition.
        into("schema") {
            from(
                rootProject.layout.projectDirectory.file(
                    "kernel/eolent-kernel/src/main/resources/com/eolentislabs/eolent/kernel/manifest/module.schema.json",
                ),
            )
        }
    }
    val base = layout.buildDirectory.dir("generated/templates/META-INF/eolent/templates")
    doLast {
        val docs =
            base
                .get()
                .asFile.parentFile
                .resolve("docs")
        docs.resolve("index.txt").writeText(
            docs
                .walkTopDown()
                .filter { it.isFile && it.name != "index.txt" }
                .map { it.relativeTo(docs).invariantSeparatorsPath }
                .sorted()
                .joinToString("\n", postfix = "\n"),
        )
        for (template in listOf(
            "application",
            "module",
            "entity",
            "job",
            "queued-job",
            "client",
            "action",
            "collection-action",
            "attachments",
            "import",
            "lines",
            "history",
            "bulk",
        )) {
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
                // The OSGi manifest of a bundled library means nothing in a jar that bundles it.
                exclude("META-INF/versions/*/OSGI-INF/**")
                exclude("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module", "META-INF/services/**")
            }
        }
    })
    from(mergedServices)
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
    // The database tests of eolent db import run on one database per run, as the data contracts do.
    systemProperty("eolent.db", providers.gradleProperty("eolent.db").getOrElse("postgres:18"))
    systemProperty(
        "eolent.launcher.source",
        layout.projectDirectory
            .file("../launcher/Eolent.java")
            .asFile.absolutePath,
    )
}
