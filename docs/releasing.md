# Releasing the artifacts

Every artifact of `kernel/*`, `modules/*/*` and the command line `cli/eolent-cli` (42 of them, group `com.eolentislabs.eolent`) is released together, with one version (hub ADR 0004, lockstep). The release workflow (`.github/workflows/release.yml`) does everything up to the publication on every version tag, and publishes to Maven Central only when two switches are on. This page is the maintainer's guide; the gates a release must pass are in the hub's [release checklist](https://github.com/eolent/eolent/blob/main/docs/release-checklist.md).

## The version line

The version is the `version=` line of `gradle.properties`, and every module manifest carries the same one (`./gradlew checkManifestVersions`, part of `check`). The first alphas are `0.1.0-alpha.N`: `0.1.0-alpha.1` first, tried by a Claude dry run, then fixed as needed. Once that passes, this repository joins the version line of eolent-dotnet and eolent-react, so one release of the platform carries one number on every stack (the maintainer's decision of 2026-12-03). It joined with `0.2.0-alpha.5`, after `0.1.0-alpha.2` (2026-12-04).

## What the pipeline does

| Step | Where | What it guarantees |
|---|---|---|
| Build, tests, licences, OpenAPI comparison, conformance, browser tests | `ci.yml`, on every pull request | the code that is tagged was green |
| The tag gate | `release.yml`, job `stage` | the tag `v<version>` equals `gradle.properties` |
| The trademark gate | job `stage` | until `TRADEMARK_CLEARED` is `true`, only `X.Y.Z-alpha.N` |
| Build, unit tests, licences, staging | job `stage` | `publishAllPublicationsToStagingRepository` writes the 42 publications to `build/staging-deploy`; the command line's SHA-256 goes to `build/cli-pin` and the run's summary, for the Eolent plugin's launcher pin and the pin in [getting started](getting-started.md), section 2 |
| The staging check | job `stage`, `tools/release/check-publication.py` | every published project and nothing else; the jar, sources jar, javadoc jar, POM and Gradle module file of each, with matching MD5 and SHA-1; the POM metadata Maven Central requires; a version on every dependency; no MySQL or MariaDB driver (hub ADR 0014, decision 5) |
| SBOM | job `stage` | CycloneDX (`build/reports/cyclonedx/bom.json`) |
| Attestation | job `attest` | GitHub attests where every jar and POM was built (a signature without a key of ours) |
| Publication | job `publish` | below |

The staged files, the SBOM and the attestation are the artifacts of the run. To rehearse, run the workflow by hand from the Actions tab with `publish` off: nothing leaves GitHub. The signing of the attestation goes through the public Sigstore service, which sometimes answers 500 for a while: the attest step is tried a second time after a wait, whatever its first failure was (it cannot tell a Sigstore error from another one), and a second failure fails the job (rerun the failed jobs later).

## The two switches that guard publication

1. The repository variable **`PUBLISH_ENABLED`** is `true`.
2. The **`release` environment** has a required reviewer (the maintainer), who approves every publication.

Only a version tag publishes: a pushed tag, or a manual run started from a tag with `publish` on, never a branch. The publish job also refuses to run unless the CI workflow succeeded on the tagged commit, since the release does not run the database tests again. It asks that every CI run of the commit succeeded: a commit that has a failed run, even one followed by a green one, is not released; merge a fresh commit and tag that. It then signs every staged file with the PGP key of the `release` environment, zips the staging as a bundle, uploads it to the Central Portal's publisher API with `publishingType=AUTOMATIC` (the Portal validates it and publishes it when the validation passes) and waits until the deployment is `PUBLISHED`, or fails with the Portal's answer.

A published version cannot be changed or removed from Maven Central. A mistake is fixed with a new version.

## One-time setup (the maintainer, on the websites)

1. **The namespace.** In the [Central Portal](https://central.sonatype.com), sign in and add the namespace `com.eolentislabs`, verified by the DNS TXT record the Portal names, on `eolentislabs.com` (the group `com.eolentislabs.eolent` is inside it; the KOTLIN-SPRING-PLAN decision KQ2).
2. **A Portal user token.** Central Portal, Account, Generate User Token: its username and password become the secrets `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD` of the `release` environment.
3. **A PGP key for the signatures.** A key used only for these releases, for example `gpg --quick-gen-key "Eolentis Labs releases <...>" ed25519 sign 2y`, published to a key server Maven Central reads (`gpg --keyserver keys.openpgp.org --send-keys <id>`, and confirm the address it mails). The armoured secret key (`gpg --armor --export-secret-keys <id>`) and its passphrase become the secrets `MAVEN_SIGNING_KEY` and `MAVEN_SIGNING_PASSWORD` of the `release` environment.
4. **GitHub.** Repository settings, Environments: create `release` with the maintainer as required reviewer, and add the four secrets of steps 2 and 3 there, never as repository secrets.
5. Leave `PUBLISH_ENABLED` unset until steps 1 to 4 are done (the namespace shows as verified); then set it to `true`.

## To release

1. In a pull request: set `version=` in `gradle.properties` and the `version` of every module manifest (`checkManifestVersions` fails on one left behind), and write the release notes. [Getting started](getting-started.md) keeps the previous version until step 5. All checks green.
2. Tag the merge commit `v<version>` (for example `v0.2.0-alpha.10`) and push the tag. A tag that differs from the version stops the workflow.
3. Read the `stage` job: the staging check's line, the SBOM and the attestation.
4. With `PUBLISH_ENABLED` on, approve the `release` environment. The artifacts appear on Maven Central after the Portal's validation (the job waits for it), and in search some time later.
5. Once the artifacts are on Maven Central, move the pins that name the release. Until then, the website tells people to install the previous release.
   1. Compare the command line's SHA-256 in the run's summary with the one Maven Central serves for the jar (`curl -fsS https://repo1.maven.org/maven2/com/eolentislabs/eolent/eolent-cli/<version>/eolent-cli-<version>.jar.sha256`). If they differ, stop and find out why; if they match, that is the SHA-256 the pins below take.
   2. In a pull request here: the version of [getting started](getting-started.md) (its first lines, the launcher pin with the SHA-256 of sub-step 1, the dependency snippet) and the status line of `AGENTS.md`.
   3. In a pull request of the [Eolent plugin](https://github.com/eolent/eolent-claude-plugin): set `VERSION` to the release and `SHA256` to the SHA-256 of sub-step 1 in its launcher, `plugins/eolent/launcher/Eolent.java`.
   4. In a pull request of [Eolentis-Labs/web](https://github.com/Eolentis-Labs/web): the short path on Java on the front page of eolentislabs.com, `site/src/pages/index.astro`, sets `kotlinVersion`, `kotlinCommit` (the commit the tag points at, not the tag) and `kotlinCliSha256` (the SHA-256 of sub-step 1).

## Known gaps

- The javadoc jar holds a README that points at the KDoc in the sources jar; generated API documentation (Dokka) is a later addition.
- The SBOM is the CycloneDX report of the whole build, not one per artifact.
- The actions with write permissions (`attest-build-provenance`) are pinned to commit SHAs; the others use major tags.
