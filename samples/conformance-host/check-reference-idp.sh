#!/usr/bin/env bash
# The sample host against the reference identity provider (KOTLIN-SPRING-PLAN K6; the checks: tools/reference-idp/check.sh).
# The host runs under the production profile with reference-idp.properties only, so nothing for development is set.
# Usage: samples/conformance-host/check-reference-idp.sh <path of deploy/reference-idp>
#   (from the repository root, after ./gradlew :samples:conformance-host:bootJar; Docker for a PostgreSQL; curl, jq, python3)
set -euo pipefail

idp="${1:?usage: check-reference-idp.sh <path of eolent-dotnet/deploy/reference-idp>}"
jar="$(pwd)/samples/conformance-host/build/libs/conformance-host.jar"
[ -f "$jar" ] || { echo "Build the sample first: ./gradlew :samples:conformance-host:bootJar" >&2; exit 1; }

start_host() {
  # A production host refuses inline keys: the key ring of the sample's secret settings is a folder with one random key,
  # in check.sh's work folder, which its cleanup removes.
  local keys="$WORK/keys"
  [ -f "$keys/reference.key" ] || { mkdir -p "$keys" && head -c 32 /dev/urandom | base64 > "$keys/reference.key"; }
  EOLENT_SECRETS_KEYS_PATH="$keys" EOLENT_SECRETS_CURRENT_KEY=reference \
  EOLENT_PORT="$HOST_PORT" EOLENT_DB_URL="$DB_URL" EOLENT_DB_USER="$DB_USER" EOLENT_DB_PASSWORD="$DB_PASSWORD" \
  EOLENT_CURSOR_KEY="$CURSOR_KEY" EOLENT_IDP_ISSUER="$IDP_ISSUER" EOLENT_IDP_AUDIENCE="$IDP_AUDIENCE" \
  EOLENT_FIRST_TENANT_ID="$FIRST_TENANT_ID" EOLENT_FIRST_TENANT_SLUG="$FIRST_TENANT_SLUG" \
  EOLENT_FIRST_TENANT_NAME="$FIRST_TENANT_NAME" EOLENT_FIRST_ADMINISTRATOR_EMAIL="$FIRST_ADMINISTRATOR_EMAIL" \
  EOLENT_HOST_OPERATOR_SUBJECT="$HOST_OPERATOR_SUBJECT" \
    exec java -jar "$jar" --spring.config.location=classpath:/reference-idp.properties --spring.profiles.active=production
}

# shellcheck source=../../tools/reference-idp/check.sh
source "$(dirname "${BASH_SOURCE[0]}")/../../tools/reference-idp/check.sh"
