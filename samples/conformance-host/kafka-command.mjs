// The command of the conformance suite's Kafka categories (fixtures "kafka", spec/kafka.md) for a broker in a container of the image apache/kafka, named by EOLENT_SAMPLE_KAFKA_CONTAINER:
//   node kafka-command.mjs write <topic> <key>   (the value on standard input)
//   node kafka-command.mjs read <topic>          (every record so far, one JSON object per line with key, value and headers)
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";

const container = process.env.EOLENT_SAMPLE_KAFKA_CONTAINER ?? "eolent-kafka";
const [command, topic, key] = process.argv.slice(2);
const tool = (name, args, input) =>
  execFileSync("docker", ["exec", "-i", container, `/opt/kafka/bin/${name}`, "--bootstrap-server", "localhost:9092", "--topic", topic, ...args], {
    input,
    encoding: "utf8",
    maxBuffer: 32 * 1024 * 1024,
    stdio: ["pipe", "pipe", "pipe"]
  });

if (command === "write" && topic && key !== undefined) {
  // A record is one line for the console producer: the suite's values are JSON, where a line break outside a string changes nothing.
  const value = readFileSync(0, "utf8").replace(/[\r\n\t]+/g, " ");
  tool("kafka-console-producer.sh", ["--property", "parse.key=true", "--property", "key.separator=\t"], `${key}\t${value}\n`);
} else if (command === "read" && topic) {
  const printed = tool("kafka-console-consumer.sh", ["--partition", "0", "--offset", "earliest", "--timeout-ms", "2000", "--property", "print.headers=true", "--property", "print.key=true"]);
  for (const line of printed.split("\n").filter(Boolean)) {
    const [headers, recordKey, ...value] = line.split("\t");
    const named = headers === "NO_HEADERS" ? [] : headers.split(",").map((h) => [h.slice(0, h.indexOf(":")), h.slice(h.indexOf(":") + 1)]);
    console.log(JSON.stringify({ key: recordKey, value: value.join("\t"), headers: Object.fromEntries(named) }));
  }
} else {
  console.error("usage: kafka-command.mjs write <topic> <key> | read <topic>");
  process.exit(2);
}
