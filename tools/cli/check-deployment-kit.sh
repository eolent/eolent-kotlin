#!/usr/bin/env bash
# Checks the deployment kit of an application made with `eolent new` (CI job "deployment kit (<database>)"):
#   tools/cli/check-deployment-kit.sh <application folder> <staging repository>
# The image builds from the application's Dockerfile with this commit's Eolent artifacts (copied in as
# .eolent-repository); the stack comes up in order (database healthy, migrate exits 0, host healthy); Caddy passes
# /openapi to the host and nothing else (not /health); neither the database nor the host is published; the first
# tenant of .env (a multi application) or the first administrator of .env (a single one, which has no tenants table: its
# invitation and the administrator role are there) is in the database; a second `up` (a repeated migration, a restarted host) changes nothing. When the
# application has a web project (web/, `eolent web add`, installed so that it has its lock file), the public service is
# the profile `web`: Caddy serves the web project's built files at / (and a record's address, a single page application)
# and still passes /api and /openapi to the host.
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/retry.sh"
app=$(cd "$1" && pwd)
staging=$(cd "$2" && pwd)
port=18088
cd "$app"
rm -rf .eolent-repository && cp -R "$staging" .eolent-repository
database=$(jq -r .database eolent.json)
tenancy=$(jq -r '.tenancy // "multi"' eolent.json)
tenant=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
administrator=first-admin@kit-check.example
profile=api
[[ ! -f web/package.json ]] || profile=web
# A web project that signs in at a provider is built with the issuer and its client there (the image refuses to build
# without them). The check has no provider: these values reach compose's interpolation of the web image's build
# arguments only, not .env, so the host still runs without a key source.
if [[ "$profile" == web ]] && grep -q '"oidc-client-ts"' web/package.json; then
  export EOLENT_JWT_ISSUER_URI=https://idp.example.test WEB_CLIENT_ID=kit-check WEB_SCOPE="openid profile"
fi

cd deploy
# The settings of the check replace the example's lines of the same name (not appended after them), and there is no
# identity provider in CI: without a key source the host refuses every token, and nothing here needs one.
grep -vE '^(COMPOSE_PROFILES|SITE_ADDRESS|HTTP_PORT|HTTPS_PORT|DATABASE_PASSWORD|DATABASE_ROOT_PASSWORD|EOLENT_CURSOR_KEY|EOLENT_JWT_ISSUER_URI|EOLENT_JWT_AUDIENCE)=' .env.example > .env
{
  echo "COMPOSE_PROJECT_NAME=eolent-kit-check"
  echo "COMPOSE_PROFILES=$profile"
  echo "SITE_ADDRESS=:80"
  echo "HTTP_PORT=$port"
  echo "HTTPS_PORT=18443"
  echo "DATABASE_PASSWORD=$(openssl rand -hex 24)"
  echo "DATABASE_ROOT_PASSWORD=$(openssl rand -hex 24)"
  echo "EOLENT_CURSOR_KEY=$(openssl rand -base64 32)"
  if [[ "$tenancy" == single ]]; then
    echo "EOLENT_IDENTITY_BOOTSTRAP_TENANT_ADMINISTRATORS_0=$administrator"
  else
    echo "EOLENT_TENANTS_SEED_0_ID=$tenant"
    echo "EOLENT_TENANTS_SEED_0_SLUG=main"
    echo "EOLENT_TENANTS_SEED_0_NAME=Main"
  fi
} >> .env
# The group the host reads the key ring through; new-key.sh writes it too, and the stack starts before the first key.
sed -i.bak "s/^EOLENT_KEYS_GID=.*/EOLENT_KEYS_GID=$(id -g)/" .env && rm -f .env.bak
# The same project as deploy/*.sh use: the name comes from .env (COMPOSE_PROJECT_NAME).
compose() { docker compose --env-file .env "$@"; }
trap 'compose logs --no-color > "${RUNNER_TEMP:-/tmp}/deployment-kit.log" 2>&1 || true; compose down -v --remove-orphans > /dev/null 2>&1 || true' EXIT

fail() { echo "FAIL  $*"; compose ps -a; compose logs --no-color --tail 80; exit 1; }
wait_healthy() {
  for _ in $(seq 1 90); do
    [[ "$(docker inspect -f '{{.State.Health.Status}}' "$(compose ps -q host)" 2>/dev/null)" == healthy ]] && return 0
    sleep 2
  done
  fail "the host did not become healthy"
}

# Built apart from the start: only the build downloads, so only it is retried (retry.sh).
retry compose build || fail "the images did not build"
compose up -d
wait_healthy
[[ "$(docker inspect -f '{{.State.ExitCode}}' "$(compose ps -a -q migrate)")" == 0 ]] || fail "migrate did not exit with 0"
echo "ok    the stack is up in order: database, migrate (exit 0), host (healthy)"

code=$(curl -s -o /tmp/openapi.json -w '%{http_code}' "http://localhost:$port/openapi/v1.json")
[[ "$code" == 200 ]] && jq -e '.paths | length > 0' /tmp/openapi.json > /dev/null || fail "Caddy does not pass /openapi/v1.json to the host ($code)"
code=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$port/health/ready")
[[ "$code" == 404 ]] || fail "/health/ready is reachable from outside ($code)"
echo "ok    Caddy passes /openapi to the host and not /health"

if [[ "$profile" == web ]]; then
  title=$(jq -r .name ../eolent.json)
  for page in / /projects/0192f000-0000-7000-8000-000000000001; do
    code=$(curl -s -o /tmp/page.html -w '%{http_code}' "http://localhost:$port$page")
    [[ "$code" == 200 ]] && grep -q "<title>$title</title>" /tmp/page.html && grep -q '<div id="root">' /tmp/page.html \
      || fail "Caddy does not serve the web project's page at $page ($code)"
  done
  script=$(grep -o 'src="/assets/[^"]*\.js"' /tmp/page.html | head -n 1 | sed 's/^src="//; s/"$//')
  [[ -n "$script" ]] || fail "the web project's page names no built script"
  code=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$port$script")
  [[ "$code" == 200 ]] || fail "Caddy does not serve the web project's script $script ($code)"
  [[ -z "$(compose ps -q caddy)" ]] || fail "the profile web runs the caddy service of the profile api too"
  # Its health check asks Caddy's admin endpoint, which web/Caddyfile must leave on.
  for _ in $(seq 1 30); do
    [[ "$(docker inspect -f '{{.State.Health.Status}}' "$(compose ps -q web)")" == healthy ]] && break
    sleep 2
  done
  [[ "$(docker inspect -f '{{.State.Health.Status}}' "$(compose ps -q web)")" == healthy ]] || fail "the web service is not healthy"
  echo "ok    Caddy serves the web project at / (its index for a record's address, its built script) and passes the API"
  # WEB_CONNECT_ORIGINS (hub ADR 0022) reaches the web service from .env or the shell, and is empty when it is not set.
  origins() { compose config --format json | jq -r '.services.web.environment.WEB_CONNECT_ORIGINS // empty'; }
  [[ -z "$(origins)" ]] || fail "WEB_CONNECT_ORIGINS is not empty when it is not set"
  [[ "$(WEB_CONNECT_ORIGINS=https://maps.example.com origins)" == https://maps.example.com ]] || fail "the web service does not pass WEB_CONNECT_ORIGINS on"
  echo "ok    the web service passes WEB_CONNECT_ORIGINS on"
fi

# `docker port` lists only the ports published on the machine (compose port answers even for an unpublished one).
[[ -z "$(docker port "$(compose ps -q database)")" ]] || fail "the database is published: $(docker port "$(compose ps -q database)")"
[[ -z "$(docker port "$(compose ps -q host)")" ]] || fail "the host is published: $(docker port "$(compose ps -q host)")"
echo "ok    only Caddy is published"

sql() {
  if [[ "$database" == postgresql ]]; then
    compose exec -T database psql -U app -d app -tAc "$1"
  else
    ( export MYSQL_PWD="$(grep '^DATABASE_PASSWORD=' .env | cut -d= -f2-)"; compose exec -T -e MYSQL_PWD database mysql -N -u app app -e "$1" )
  fi
}
# What the first start made from .env: the tenant, or the invited first administrator of the one built-in tenant.
first_start_made() {
  if [[ "$tenancy" == single ]]; then
    sql "select count(*) from eolent_identity_principal where email = '$administrator' and status = 'invited'"
  else
    sql "select count(*) from eolent_tenant where slug = 'main'"
  fi
}
made=$(first_start_made)
[[ "$made" == 1 ]] || fail "what .env asks the first start to make ($tenancy) is not in the database ($made)"
echo "ok    the first start made what .env asks for ($tenancy): the first tenant, or the first administrator's invitation"

compose up -d --force-recreate migrate host
wait_healthy
[[ "$(docker inspect -f '{{.State.ExitCode}}' "$(compose ps -a -q migrate)")" == 0 ]] || fail "a repeated migrate did not exit with 0"
echo "ok    a second start (migrate again, host restarted) works"

# --- backup, the restore drill, retention and the recovery (deploy/backup.sh, restore-drill.sh, restore.sh) ---------
# The key ring of secret settings: a key made by new-key.sh, read by the host, backed up apart from the dumps.
bash new-key.sh kit-check > /dev/null || fail "new-key.sh failed"
key_backups=$(mktemp -d)
printf 'EOLENT_SECRETS_CURRENT_KEY=kit-check\nKEY_BACKUP_DIR=%s\n' "$key_backups" >> .env
compose up -d --force-recreate migrate host
wait_healthy
echo "ok    the host starts with the key ring of deploy/keys"
[[ "$(ls -l keys/kit-check.key | cut -c1-10)" == "-rw-r-----" ]] || fail "new-key.sh made a key that others can read: $(ls -l keys/kit-check.key)"
echo "ok    the key is readable by its owner and group only, and the host reads it through EOLENT_KEYS_GID"
mkdir -p "$PWD/backups"
out=$(bash backup.sh --keys-to "$PWD/key-copies" 2>&1) && fail "backup.sh accepted a key folder inside deploy/: $out"
echo "ok    backup.sh refuses a key folder inside deploy/"
sql "create table kit_check_writes (n int)" > /dev/null
( for n in $(seq 1 600); do sql "insert into kit_check_writes values ($n)" > /dev/null 2>&1 || true; sleep 0.05; done ) &
writer=$!
dump=$(bash backup.sh) || fail "backup.sh failed"
kill "$writer" 2> /dev/null || true; wait "$writer" 2> /dev/null || true
[[ -f "$dump" && -f "$dump.counts" && -f "$dump.sha256" ]] || fail "backup.sh did not write the dump, its manifest and its checksum"
keys_tar="$key_backups/$(basename "$dump" .dump).keys.tar"
[[ -f "$keys_tar" && -f "$keys_tar.sha256" ]] || fail "backup.sh did not copy the key ring to KEY_BACKUP_DIR"
tar -tf "$keys_tar" | grep -qx 'kit-check.key' || fail "the key backup does not hold the key"
[[ "$(ls -l "$keys_tar" | cut -c1-10)" == "-rw-------" ]] || fail "the key backup is readable by others: $(ls -l "$keys_tar")"
echo "ok    a backup while writes arrive: $(basename "$dump")"

drill=$(bash restore-drill.sh 2>&1) || fail "the drill failed on a fresh backup: $drill"
[[ "$drill" == PASS:* ]] || fail "the drill did not say PASS: $drill"
echo "ok    the restore drill: $drill"

scratch=$(mktemp -d)
cp "$dump" "$dump.counts" "$dump.sha256" "$scratch/"
echo "table|not_a_table|1" >> "$scratch/$(basename "$dump").counts"
out=$(bash restore-drill.sh "$scratch/$(basename "$dump")" 2>&1) && fail "the drill passed a changed manifest: $out"
[[ "$out" == FAIL:* ]] || fail "the drill did not say FAIL for a changed manifest: $out"
cp "$dump" "$dump.counts" "$dump.sha256" "$scratch/"
printf 'x' >> "$scratch/$(basename "$dump")"
out=$(bash restore-drill.sh "$scratch/$(basename "$dump")" 2>&1) && fail "the drill passed a damaged dump: $out"
[[ "$out" == FAIL:* ]] || fail "the drill did not say FAIL for a damaged dump: $out"
echo "ok    the drill says FAIL for a changed manifest and for a damaged dump"

old="$(dirname "$dump")/app-20000101T000000Z.dump"
touch "$old" "$old.counts" "$old.sha256"
bash backup.sh --keep 1 > /dev/null || fail "backup.sh --keep 1 failed"
[[ ! -e "$old" && -e "$dump" ]] || fail "retention: the old dump stays or a recent one went"
echo "ok    retention removes old dumps and keeps the recent ones"

# A ring without the key .env names is refused before the database is touched.
sed -i.bak 's/^EOLENT_SECRETS_CURRENT_KEY=kit-check$/EOLENT_SECRETS_CURRENT_KEY=missing/' .env && rm -f .env.bak
out=$(bash restore.sh "$dump" --yes --keys-from "$key_backups" 2>&1) && fail "restore.sh accepted a ring without the current key: $out"
grep -q "nothing was changed" <<< "$out" || fail "restore.sh refused the ring late: $out"
sed -i.bak 's/^EOLENT_SECRETS_CURRENT_KEY=missing$/EOLENT_SECRETS_CURRENT_KEY=kit-check/' .env && rm -f .env.bak
[[ "$(cat keys/kit-check.key)" != "" ]] || fail "the refused restore changed deploy/keys"
echo "ok    restore.sh refuses a key ring without the current key, before anything changes"

original_key=$(cat keys/kit-check.key)
compose down -v > /dev/null 2>&1
rm -f keys/*.key
compose up -d database > /dev/null 2>&1
for _ in $(seq 1 60); do
  [[ "$(docker inspect -f '{{.State.Health.Status}}' "$(compose ps -q database)" 2>/dev/null)" == healthy ]] && break
  sleep 2
done
bash restore.sh "$dump" --yes --keys-from "$key_backups" > /dev/null || fail "restore.sh failed after the database volume and the keys were deleted"
[[ "$(cat keys/kit-check.key)" == "$original_key" ]] || fail "restore.sh did not put the key ring back"
wait_healthy
made=$(first_start_made)
[[ "$made" == 1 ]] || fail "after the recovery what the first start made is not there ($made)"
echo "ok    the recovery after the database volume and the keys were deleted: restored, keys back, migrated, host healthy, tenant back"
