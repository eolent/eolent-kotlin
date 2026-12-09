# Stability and upgrades

What a version of the Eolent artifacts for Kotlin promises, and what an upgrade can ask of you.

## 1. What a version number means

The artifacts follow [Semantic Versioning](https://semver.org) and share one version (lockstep, hub ADR 0004). While the major version is `0`, a minor or alpha release may break things, and every break is listed in the release notes with what to do. The first versions are alphas: `0.1.0-alpha.N`. After the first alphas have been tried, this repository takes the version line of eolent-dotnet and eolent-react, so one release of the platform carries one number on every stack. Each release states the specification version it conforms to.

## 2. The surfaces, and how far each is stable

| Surface | In an alpha |
|---|---|
| **The HTTP API** of the platform modules | follows the [specification](https://github.com/eolent/eolent/tree/main/spec) and its conformance suite, and matches the operations the React kit expects. It changes when the specification changes, as for every implementation |
| **The module manifest** format | the hub's schema, versioned by the specification |
| **The Kotlin API** (public classes and functions of the artifacts) | may change in any alpha. Public declarations are deliberate (explicit API mode), but none is frozen yet. Calling it from Java is possible but not promised |
| **Configuration properties** (`eolent.*`) | may be renamed in an alpha; the release notes say so |
| **Database tables** | migrations only go forward: each release migrates the tables of the one before at startup (Flyway, a history per module). An alpha does not promise a migration from an older alpha than the one before |
| **The sample host** | a development host and a reference, not a product: anything in it may change |

## 3. What an upgrade can ask of you

- Change the version of every `com.eolentislabs.eolent` artifact at once (they are tested together only).
- Read the release notes: renamed properties, changed Kotlin API, and the specification version.
- Start the new version against a copy of your database first: the migrations run at startup.

## 4. Known limitations of the first alphas

- No project generator, command line or MCP server for the Kotlin stack yet, and no generator of web screens: you write the project and the screens yourself ([getting started](getting-started.md) gives a project's files). They are planned next.
- The javadoc jar points at the KDoc in the sources jar; there is no generated API documentation yet.
- PostgreSQL 17 and 18 and MySQL 8.4 and 9.7 are tested; other databases are not supported.
- The add-on modules live in their own repositories. Parties has a Kotlin implementation, [eolent-parties-kotlin](https://github.com/eolent/eolent-parties-kotlin) (PostgreSQL and MySQL; the same operations and OpenAPI contract as the .NET module), which is in development and not released yet; Invoicing has no Kotlin implementation yet.
- Setting values are stored and read (`Localization.DefaultCulture` among them), but there is no API to change them yet.
- Each instance remembers which user a token belongs to for up to 60 seconds (30 by default): another instance keeps admitting a disabled user for up to that long.

## 5. Support

There is no support promise for an alpha. Report problems as issues in this repository, and security problems as [SECURITY.md](../SECURITY.md) says.
