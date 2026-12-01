# eolent-kotlin

The Kotlin and Spring Boot implementation of [Eolent](https://github.com/eolent/eolent), an open-source framework for multi-tenant business applications. It implements the same language-neutral specification as the C# reference implementation, [eolent-dotnet](https://github.com/eolent/eolent-dotnet), and works with the same [React kit](https://github.com/eolent/eolent-react).

> **Status: pre-alpha, nothing published.** This repository has just been created. There is no code yet, and no packages on Maven Central. Do not depend on anything here.

## What it will be

- A kernel and the platform modules (identity, tenants, audit, localization) on Kotlin, Spring Boot and the JDK's current LTS release.
- PostgreSQL and MySQL, both tested on every change.
- Checked by the [Eolent conformance suite](https://github.com/eolent/eolent/tree/main/conformance), the same black-box tests that the C# implementation passes.

When this repository and the [specification](https://github.com/eolent/eolent/tree/main/spec) disagree, the specification wins.

## Building

Needs JDK 25 and Docker. `./gradlew build` compiles and runs the unit tests; see [AGENTS.md](AGENTS.md) for the database tests and the layout.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## Security

See [SECURITY.md](SECURITY.md).

## License

Apache License 2.0. See [LICENSE](LICENSE).
