package com.eolentislabs.eolent.cli

import java.nio.file.Files
import java.nio.file.Path

private const val COMMAND = "add kafka"
private const val CATALOG = "gradle/libs.versions.toml"
private const val BUILD = "build.gradle.kts"
private const val COMPOSE = "compose.yaml"
private const val DEV_PROPERTIES = "src/main/resources/application-dev.properties"
private const val BROKER_IMAGE = "apache/kafka:4.1.1"

private val BROKER =
    """
    |  # The Kafka broker of the development machine (the Kafka module, spec/kafka.md). No TLS, no sign-in, and reachable
    |  # from this machine only; never deploy it. Production connects to a broker of your own over TLS.
    |  kafka:
    |    image: $BROKER_IMAGE
    |    ports: ["127.0.0.1:9092:9092"]
    """.trimMargin()

/**
 * `eolent add kafka`: the optional Kafka module (hub `spec/kafka.md`) in the application: its dependency, the jobs module its
 * queued jobs need, a development broker and the dev profile's `eolent.kafka.*`. The module's migrations come with its
 * artifact. A file the command cannot change safely is a skipped step that says what to write by hand.
 */
internal class KafkaAdd(
    private val args: Args,
    private val workingDirectory: Path,
) {
    fun run(): Report {
        if (args.positional.size > 2) return failed("eolent add kafka takes no other words")
        if (Application.at(workingDirectory) == null) return failed(Application.NOT_AN_APPLICATION)
        val plan = FilePlan(workingDirectory, args.dryRun)
        wireJobs(plan, workingDirectory)
        wireModule(plan)
        val modules = moduleNames()
        developmentBroker(plan)
        developmentProperties(plan, modules)
        plan.commit(COMMAND)?.let { return it }
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = plan.steps, error = null, next = next(modules))
    }

    private fun failed(message: String): Report = Report(COMMAND, ok = false, dryRun = args.dryRun, emptyList(), message, emptyList())

    // The file as this run leaves it so far, or null when it is not there.
    private fun text(
        plan: FilePlan,
        path: String,
    ): String? =
        plan.planned(path)?.toString(Charsets.UTF_8)
            ?: workingDirectory.resolve(path).takeIf { Files.isRegularFile(it) }?.let(Files::readString)

    private fun skipped(
        plan: FilePlan,
        path: String,
        why: String,
    ) {
        plan.steps += ReportStep("edit", path, "skipped", why)
    }

    private fun wireModule(plan: FilePlan) {
        addAfter(
            plan,
            CATALOG,
            "eolent-kafka = { module = \"com.eolentislabs.eolent:eolent-kafka\", version.ref = \"eolent\" }",
            "eolent-kafka",
        ) { it.startsWith("eolent-kernel-web = ") }
        addAfter(plan, BUILD, "    implementation(libs.eolent.kafka)", "the Kafka module") {
            it.trim() == "implementation(libs.eolent.kernel.web)"
        }
    }

    private fun addAfter(
        plan: FilePlan,
        path: String,
        line: String,
        what: String,
        anchor: (String) -> Boolean,
    ) {
        val lines = text(plan, path)?.lines().orEmpty()
        if (line in lines) return skipped(plan, path, "already so")
        val at = lines.indexOfFirst(anchor)
        if (at < 0) return skipped(plan, path, "the Kafka module needs this line, which is not there: ${line.trim()}")
        plan.edit(
            path,
            lines
                .toMutableList()
                .apply { add(at + 1, line) }
                .joinToString("\n")
                .toByteArray(),
            what,
        )
    }

    private fun developmentBroker(plan: FilePlan) {
        val byHand = "a development broker is the image $BROKER_IMAGE on 127.0.0.1:9092"
        val lines = text(plan, COMPOSE)?.lines() ?: return skipped(plan, COMPOSE, "the file does not exist: $byHand")
        if (lines.any { it.trim().startsWith("image: apache/kafka") }) return skipped(plan, COMPOSE, "it has a broker already")
        val at = lines.indexOfFirst { it.trimEnd() == "services:" }
        if (at < 0) return skipped(plan, COMPOSE, "it has no line \"services:\": $byHand")
        val changed = lines.toMutableList().apply { addAll(at + 1, BROKER.lines()) }
        plan.change(COMPOSE, changed.joinToString("\n").toByteArray(), "the development broker")
    }

    private fun developmentProperties(
        plan: FilePlan,
        modules: List<String>,
    ) {
        val present =
            text(plan, DEV_PROPERTIES)
                ?: return skipped(
                    plan,
                    DEV_PROPERTIES,
                    "the file does not exist: set eolent.kafka.brokers, security-protocol, topic-out and event-types by hand",
                )
        if (present.lines().any { it.trimStart().startsWith("eolent.kafka.") }) {
            return skipped(plan, DEV_PROPERTIES, "eolent.kafka is set already")
        }
        val block =
            buildString {
                append("# Kafka (spec/kafka.md): the development broker of compose.yaml, without TLS; a production host refuses that.\n")
                append("eolent.kafka.brokers=localhost:9092\n")
                append("eolent.kafka.security-protocol=PLAINTEXT\n")
                if (modules.isNotEmpty()) {
                    append("eolent.kafka.topic-out=events\n")
                    append("eolent.kafka.event-types=").append(modules.joinToString(",") { "$it.*" }).append('\n')
                }
            }
        plan.change(DEV_PROPERTIES, (present.trimEnd('\n') + "\n" + block).toByteArray(), "the development broker (eolent.kafka)")
    }

    // The names in the manifests of the application's own modules: the first part of their event types.
    private fun moduleNames(): List<String> {
        val modules = workingDirectory.resolve("modules")
        if (!Files.isDirectory(modules)) return emptyList()
        return Files
            .list(modules)
            .use { folders -> folders.map { it.fileName.toString() }.toList() }
            .mapNotNull { kebab ->
                val manifest = "modules/$kebab/$kebab-api/src/main/resources/META-INF/eolent/modules/$kebab/module.json"
                Manifests.read(workingDirectory.resolve(manifest))?.get("name")?.asString()
            }.distinct()
            .sorted()
    }

    private fun next(modules: List<String>): List<String> =
        listOfNotNull(
            if (modules.isEmpty()) {
                "the application has no module of its own yet, so nothing is written to a topic: after eolent module add, " +
                    "set eolent.kafka.topic-out and event-types (\"<module>.*\") in $DEV_PROPERTIES"
            } else {
                null
            },
            "docker compose up -d   (with the development broker), then run the host: the events of your modules are " +
                "written to the topic of eolent.kafka.topic-out",
            "a new module publishes no event of its own: a use case publishes one (outbox.publish in its unit of work) and " +
                "the module's manifest declares it under events",
            "to read a topic, set eolent.kafka.topics-in[0].name with topics-in[0].trusted=true or topics-in[0].tenant=<id>, " +
                "and eolent.kafka.consumer-group; in production set eolent.kafka.brokers (TLS is required) and the secret " +
                "setting Kafka.Sasl.Password",
            "grant Kafka.Messages.Retry to the roles that may run a failed message again",
            "trust: whoever reads the topic the application writes reads the events of all tenants. Erasure: set a retention " +
                "on each topic and do not compact the one the application writes",
            "./gradlew build",
        )
}
