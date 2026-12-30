# eolent-kotlin

The Kotlin and Spring Boot implementation of [Eolent](https://github.com/eolent/eolent), an open-source framework for multi-tenant business applications. It implements the same language-neutral specification as the C# reference implementation, [eolent-dotnet](https://github.com/eolent/eolent-dotnet), and works with the same [React kit](https://github.com/eolent/eolent-react).

> **Status: alpha.** The artifacts are on Maven Central (group `com.eolentislabs.eolent`, from `0.1.0-alpha.1`). Anything may change between alphas; see [stability](docs/stability.md).

## What it is

- A kernel and the platform modules (identity, tenants, audit, localization) on Kotlin 2.4, Spring Boot 4.2 and JDK 25.
- PostgreSQL and MySQL, both tested on every change.
- The `eolent` command line and its MCP server: `eolent new`, `module add`, `entity add`, `import add`, `migrations`, `web add` and `web sync` write an application, its modules, entities and web screens.
- Checked by the [Eolent conformance suite](https://github.com/eolent/eolent/tree/main/conformance), the same black-box tests that the C# implementation passes, on both databases; the React kit's own browser tests run against it, and it signs people in with the reference identity provider.

When this repository and the [specification](https://github.com/eolent/eolent/tree/main/spec) disagree, the specification wins.

Start with [getting started](docs/getting-started.md); every setting is in the [configuration reference](docs/configuration.md).

## Building

Needs JDK 25 and Docker. `./gradlew build` compiles and runs the unit tests; see [AGENTS.md](AGENTS.md) for the database tests and the layout.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## Security

See [SECURITY.md](SECURITY.md).

## License

Apache License 2.0. See [LICENSE](LICENSE).
