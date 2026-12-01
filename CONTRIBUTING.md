# Contributing to eolent-kotlin

This repository follows the contribution rules of the hub: [CONTRIBUTING.md in eolent/eolent](https://github.com/eolent/eolent/blob/main/CONTRIBUTING.md). The points that matter here:

1. Keep pull requests small and focused on one plan item.
2. Sign off every commit with `git commit -s`. The DCO check in CI rejects commits without a `Signed-off-by` line ([ADR 0002](https://github.com/eolent/eolent/blob/main/docs/adr/0002-developer-certificate-of-origin.md)).
3. Run `./gradlew build` before opening a pull request. Warnings are errors, and ktlint formatting is checked (`./gradlew spotlessApply` fixes it).
4. Adding a dependency: check its licence against [ADR 0005](https://github.com/eolent/eolent/blob/main/docs/adr/0005-technology-choices-and-dependency-policy.md), add its version to `gradle/libs.versions.toml` (unless the Spring Boot BOM manages it) and add a row to the ADR's table in the hub. CI runs a licence check on every pull request.
5. Never commit secrets, credentials or personal data.

By contributing, you agree that your contributions are licensed under the Apache License 2.0.
