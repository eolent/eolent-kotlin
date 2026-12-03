#!/usr/bin/env bash
# Checks the deployment kit of an application made with `eolent new` (CI job "deployment kit (<database>)"):
#   tools/cli/check-deployment-kit.sh <application folder> <staging repository>
# The image builds from the application's Dockerfile with this commit's Eolent artifacts (copied in as
# .eolent-repository); the stack comes up in order (database healthy, migrate exits 0, host healthy); Caddy passes
# /openapi to the host and nothing else (not /health); neither the database nor the host is published; the first
# tenant of .env is in the database; a second `up` (a repeated migration, a restarted host) changes nothing.
set -euo pipefail
app=$(cd "$1" && pwd)
staging=$(cd "$2" && pwd)
port=18088
cd "$app"
rm -rf .eolent-repository && cp -R "$staging" .eolent-repository
database=$(jq -r .database eolent.json)
tenant=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10

cd deploy
# The settings of the check replace the example's lines of the same name (not appended after them), and there is no
# identity provider in CI: without a key source the host refuses every token, and nothing here needs one.
grep -vE '^(SITE_ADDRESS|HTTP_PORT|HTTPS_PORT|DATABASE_PASSWORD|EOLENT_CURSOR_KEY|EOLENT_JWT_ISSUER_URI|EOLENT_JWT_AUDIENCE)=' .env.example > .env
{
  echo "SITE_ADDRESS=:80"
  echo "HTTP_PORT=$port"
  echo "HTTPS_PORT=18443"
  echo "DATABASE_PASSWORD=$(openssl rand -hex 24)"
  echo "EOLENT_CURSOR_KEY=$(openssl rand -base64 32)"
  echo "EOLENT_TENANTS_SEED_0_ID=$tenant"
  echo "EOLENT_TENANTS_SEED_0_SLUG=main"
  echo "EOLENT_TENANTS_SEED_0_NAME=Main"
} >> .env
compose() { docker compose --project-name eolent-kit-check "$@"; }
trap 'compose logs --no-color > "${RUNNER_TEMP:-/tmp}/deployment-kit.log" 2>&1 || true; compose down -v --remove-orphans > /dev/null 2>&1 || true' EXIT

fail() { echo "FAIL  $*"; compose ps -a; compose logs --no-color --tail 80; exit 1; }
wait_healthy() {
  for _ in $(seq 1 90); do
    [[ "$(docker inspect -f '{{.State.Health.Status}}' "$(compose ps -q host)" 2>/dev/null)" == healthy ]] && return 0
    sleep 2
  done
  fail "the host did not become healthy"
}

compose up -d --build
wait_healthy
[[ "$(docker inspect -f '{{.State.ExitCode}}' "$(compose ps -a -q migrate)")" == 0 ]] || fail "migrate did not exit with 0"
echo "ok    the stack is up in order: database, migrate (exit 0), host (healthy)"

code=$(curl -s -o /tmp/openapi.json -w '%{http_code}' "http://localhost:$port/openapi/v1.json")
[[ "$code" == 200 ]] && jq -e '.paths | length > 0' /tmp/openapi.json > /dev/null || fail "Caddy does not pass /openapi/v1.json to the host ($code)"
code=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$port/health/ready")
[[ "$code" == 404 ]] || fail "/health/ready is reachable from outside ($code)"
echo "ok    Caddy passes /openapi to the host and not /health"

# `docker port` lists only the ports published on the machine (compose port answers even for an unpublished one).
[[ -z "$(docker port "$(compose ps -q database)")" ]] || fail "the database is published: $(docker port "$(compose ps -q database)")"
[[ -z "$(docker port "$(compose ps -q host)")" ]] || fail "the host is published: $(docker port "$(compose ps -q host)")"
echo "ok    only Caddy is published"

query="select count(*) from eolent_tenant where slug = 'main'"
if [[ "$database" == postgresql ]]; then
  tenants=$(compose exec -T database psql -U app -d app -tAc "$query")
else
  tenants=$(compose exec -T database sh -c "mysql -N -u app -p\"\$MYSQL_PASSWORD\" app -e \"$query\"" 2> /dev/null)
fi
[[ "$tenants" == 1 ]] || fail "the first tenant is not in the database ($tenants)"
echo "ok    the first tenant of .env is in the database"

compose up -d --force-recreate migrate host
wait_healthy
[[ "$(docker inspect -f '{{.State.ExitCode}}' "$(compose ps -a -q migrate)")" == 0 ]] || fail "a repeated migrate did not exit with 0"
echo "ok    a second start (migrate again, host restarted) works"
