#!/usr/bin/env bash
# An application made with `eolent new` against the reference identity provider (CI job "reference identity provider
# (generated application)"; the checks: tools/reference-idp/check.sh):
#   tools/cli/check-reference-idp.sh <application folder> <staging repository> <path of deploy/reference-idp> [local-idp]
# With local-idp it runs the application by the commands of its AGENTS.md "Run it locally" instead (start_local_host):
# migrations apply, then bootRun with the local-idp profile and host-env.sh's settings; nothing from deploy/.env.example.
# The application (PostgreSQL) runs as its deployment kit runs it, without Docker for the host: its jar under the
# production profile (the image's SPRING_PROFILES_ACTIVE and SERVER_PORT), the database by the compose file's Spring
# names (SPRING_DATASOURCE_*; the database is check.sh's own PostgreSQL with its user, not the compose service and its
# user app, which the deployment kit's job covers), a migration of its own first (the migrate service: --eolent.data.migrate-only=true) and the host after it
# with Flyway off, and every other setting from the lines of deploy/.env.example, filled in as a deployer fills .env:
# the provider, the first tenant and its administrator's invitation, the first host operator. No seed, no own key.
set -euo pipefail
app=$(cd "$1" && pwd)
staging=$(cd "$2" && pwd)
idp="$3"
mode="${4:-deployment}"
[[ "$mode" == deployment || "$mode" == local-idp ]] || { echo "the fourth argument is local-idp or nothing" >&2; exit 2; }
TENANCY="$(jq -r '.tenancy // "multi"' "$app/eolent.json")"
[[ "$(jq -r .database "$app/eolent.json")" == postgresql ]] || { echo "the check runs an application made with --database postgresql" >&2; exit 2; }
(cd "$app" && ./gradlew --no-daemon -q bootJar -Peolent.repository="$staging")

# env_file KEY=VALUE...: deploy/.env.example with each KEY's line (commented out or not) set to VALUE, as a .env; a
# KEY the example lacks stops the check, since a deployer would not know to set it.
# It holds secrets, so it lives in the run's folder (WORK), which ends with the run.
env_file() {
  local file pair key
  file="$(mktemp "$WORK/env.XXXXXX")"
  cp "$app/deploy/.env.example" "$file"
  for pair in "$@"; do
    key="${pair%%=*}"
    grep -qE "^#?$key=" "$file" || { echo "deploy/.env.example has no line $key" >&2; return 1; }
    # Through the environment, not awk -v, which would read backslashes in the value as escapes.
    KEY="$key" LINE="$pair" awk 'BEGIN { pattern = "^#?" ENVIRON["KEY"] "=" } $0 ~ pattern { print ENVIRON["LINE"]; next } { print }' "$file" > "$file.new"
    mv "$file.new" "$file"
  done
  echo "$file"
}

start_host() {
  [[ "$mode" == deployment ]] || start_local_host
  local env line first_lines
  if [[ "$TENANCY" == single ]]; then
    # One tenant, no host operator: the first administrator is invited by the address, as deploy/.env.example says.
    first_lines=("EOLENT_IDENTITY_BOOTSTRAP_TENANT_ADMINISTRATORS_0=$FIRST_ADMINISTRATOR_EMAIL")
  else
    first_lines=(
      "EOLENT_TENANTS_SEED_0_ID=$FIRST_TENANT_ID"
      "EOLENT_TENANTS_SEED_0_SLUG=$FIRST_TENANT_SLUG"
      "EOLENT_TENANTS_SEED_0_NAME=$FIRST_TENANT_NAME"
      "EOLENT_TENANTS_SEED_0_ADMINISTRATOR_EMAIL=$FIRST_ADMINISTRATOR_EMAIL"
      "EOLENT_IDENTITY_BOOTSTRAP_HOST_OPERATORS_0_ISSUER=$IDP_ISSUER"
      "EOLENT_IDENTITY_BOOTSTRAP_HOST_OPERATORS_0_SUBJECT=$HOST_OPERATOR_SUBJECT"
      "EOLENT_IDENTITY_BOOTSTRAP_HOST_OPERATORS_0_DISPLAY_NAME=Host operator"
    )
  fi
  env="$(env_file \
    "DATABASE_PASSWORD=$DB_PASSWORD" \
    "EOLENT_CURSOR_KEY=$CURSOR_KEY" \
    "EOLENT_JWT_ISSUER_URI=$IDP_ISSUER" \
    "EOLENT_JWT_AUDIENCE=$IDP_AUDIENCE" \
    "${first_lines[@]}")"
  echo "--- the .env of the check"
  grep -vE '^(#|$)' "$env" | sed -E 's/^(DATABASE_PASSWORD|EOLENT_CURSOR_KEY)=.*/\1=(set)/'
  # As compose reads an env_file: KEY=VALUE lines, the rest of the line is the value (no quotes, no expansion).
  while IFS= read -r line; do
    if [[ "$line" =~ ^[A-Za-z_][A-Za-z0-9_]*= ]]; then export "${line?}"; fi
  done < "$env"
  rm -f "$env"
  # The reference provider puts a tenant_id (Acme's) into every token. A single host has no tenant claim to read: it
  # is told another name for the claim, so the tokens are, to it, tokens with no tenant claim, as a provider that adds
  # none gives (a tenant_id that names another tenant is refused, which is the right answer for a provider that adds one).
  [[ "$TENANCY" != single ]] || export EOLENT_IDENTITY_SIGN_IN_CLAIMS_TENANT=no_tenant_claim
  export SPRING_PROFILES_ACTIVE=production SERVER_PORT="$HOST_PORT" \
    SPRING_DATASOURCE_URL="$DB_URL" SPRING_DATASOURCE_USERNAME="$DB_USER" SPRING_DATASOURCE_PASSWORD="$DATABASE_PASSWORD"
  # The key ring of secret settings (a generated application installs the mail module, whose SMTP password is one): a key file
  # in a folder, as deploy/keys is, because the host does not start without it (hub ADR 0020).
  keys="$(mktemp -d)"
  openssl rand -base64 32 > "$keys/reference-check.key"
  export EOLENT_SECRETS_KEYS_PATH="$keys" EOLENT_SECRETS_CURRENT_KEY=reference-check
  cd "$app"
  echo "--- migrate"
  java -jar build/libs/app.jar --eolent.data.migrate-only=true
  echo "--- host"
  SPRING_FLYWAY_ENABLED=false EOLENT_DATA_MIGRATE=false exec java -jar build/libs/app.jar
}

# The application's local run against the provider, by the commands of the generated AGENTS.md ("Run it locally"):
# `java eolent/Eolent.java migrations apply`, then `export $("$IDP/host-env.sh")` and
# `./gradlew bootRun --args='--spring.profiles.active=local-idp'`, with no EOLENT_CURSOR_KEY. What differs, and why:
# the database is check.sh's (DB_URL, DB_USER, DB_PASSWORD, which the profiles read) instead of `docker compose up -d`'s,
# the port is a free one (PORT) instead of 8081, and the Eolent artifacts come from the staging repository.
start_local_host() {
  cd "$app"
  unset EOLENT_CURSOR_KEY
  export PORT="$HOST_PORT"
  echo "--- migrations apply"
  EOLENT_REPOSITORY="$staging" java eolent/Eolent.java migrations apply
  echo "--- host (local-idp, bootRun)"
  # shellcheck disable=SC2046
  export $("$idp/host-env.sh")
  exec ./gradlew --no-daemon -q bootRun -Peolent.repository="$staging" --args='--spring.profiles.active=local-idp'
}

# shellcheck source=../reference-idp/check.sh
source "$(dirname "${BASH_SOURCE[0]}")/../reference-idp/check.sh"
