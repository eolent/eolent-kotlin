#!/usr/bin/env bash
# The sample host against the reference identity provider (KOTLIN-SPRING-PLAN K6): the provider is eolent-dotnet's
# deploy/reference-idp (ZITADEL and its claim target), up and bootstrapped; this checks that the Kotlin host
#   - accepts its tokens and signs people in through the identity module, with auto-provisioning off: the first
#     administrator by the invitation of the tenants seed, a second user by an invitation from the administrator;
#   - knows the provider's host user as the host operator of its bootstrap, who creates a second tenant;
#   - keeps the two tenants apart.
# The host runs under the production profile with reference-idp.properties only, so nothing for development is set.
# Each run creates its own second organisation (a random name), so it can run again on the same stack.
# Usage: samples/conformance-host/check-reference-idp.sh <path of deploy/reference-idp>
#   (from the repository root, after ./gradlew :samples:conformance-host:bootJar; Docker for a PostgreSQL; curl, jq, python3)
set -euo pipefail

idp="$(cd "${1:?usage: check-reference-idp.sh <path of eolent-dotnet/deploy/reference-idp>}" && pwd)"
jar="$(pwd)/samples/conformance-host/build/libs/conformance-host-0.1.0-SNAPSHOT.jar"
[ -f "$jar" ] || { echo "Build the sample first: ./gradlew :samples:conformance-host:bootJar" >&2; exit 1; }
work="$(mktemp -d)"
pg="eolent-kotlin-idp-pg-$$"
hostpid=""
failed=0
cleanup() {
  local status=$?
  [ -z "$hostpid" ] || kill "$hostpid" 2>/dev/null || true
  if [ "$status" != 0 ] || [ "$failed" != 0 ]; then [ ! -f "$work/host.log" ] || { echo "--- the host's log"; tail -n 80 "$work/host.log"; } >&2; fi
  docker rm -f "$pg" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT
ok() { echo "ok    $*"; }
bad() { echo "FAIL  $*" >&2; failed=1; }
# holds PERMISSION: whether the access response in $work/body lists exactly this permission
holds() { jq -e --arg p "$1" '.permissions | index($p) != null' "$work/body" >/dev/null; }
# expect ACTUAL EXPECTED DESCRIPTION
expect() { if [ "$1" = "$2" ]; then ok "$3 ($1)"; else bad "$3: expected $2, got $1"; fi; }

# --- 1. the provider's settings for a host, from its own script ---------------------------------------------------
settings="$("$idp/host-env.sh")"
value() { sed -n "s/^$1=//p" <<<"$settings"; }
for key in Authentication__Authority Authentication__Audience Tenants__Bootstrap__Id Identity__Bootstrap__HostOperators__0__Subject; do
  [ -n "$(value "$key")" ] || { echo "host-env.sh gave no $key: is the stack up and bootstrapped?" >&2; exit 1; }
done
issuer="$(value Authentication__Authority)"

# --- 2. a PostgreSQL and the host -----------------------------------------------------------------------------------
docker run -d --name "$pg" -e POSTGRES_USER=eolent -e POSTGRES_PASSWORD=eolent -e POSTGRES_DB=eolent -p 127.0.0.1::5432 postgres:18 >/dev/null
port="$(docker port "$pg" 5432/tcp | head -n 1 | sed 's/.*://')"
ready=0
for _ in $(seq 1 90); do
  if docker exec -e PGPASSWORD=eolent "$pg" psql -h 127.0.0.1 -U eolent -d eolent -tAc 'select 1' >/dev/null 2>&1; then ready=1; break; fi
  sleep 1
done
[ "$ready" = 1 ] || { echo "PostgreSQL did not answer within 90 seconds" >&2; exit 1; }

# A free port, so the checks never reach another process that listens on a fixed one.
hostport="$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()')"
base="http://127.0.0.1:$hostport"
EOLENT_PORT=$hostport \
EOLENT_DB_URL="jdbc:postgresql://127.0.0.1:$port/eolent" \
EOLENT_CURSOR_KEY="$(openssl rand -base64 32)" \
EOLENT_IDP_ISSUER="$issuer" \
EOLENT_IDP_AUDIENCE="$(value Authentication__Audience)" \
EOLENT_FIRST_TENANT_ID="$(value Tenants__Bootstrap__Id)" \
EOLENT_HOST_OPERATOR_SUBJECT="$(value Identity__Bootstrap__HostOperators__0__Subject)" \
  java -jar "$jar" --spring.config.location=classpath:/reference-idp.properties --spring.profiles.active=production \
  >"$work/host.log" 2>&1 &
hostpid=$!
started=0
for _ in $(seq 1 90); do
  kill -0 "$hostpid" 2>/dev/null || { echo "the host exited while starting" >&2; exit 1; }
  curl -fsS -o /dev/null "$base/health/ready" 2>/dev/null && { started=1; break; }
  sleep 1
done
[ "$started" = 1 ] || { echo "the host did not answer within 90 seconds" >&2; exit 1; }

# --- 3. calls --------------------------------------------------------------------------------------------------------
# call TOKEN METHOD PATH [JSON] [extra curl args...]: prints the status, leaves the body in $work/body
call() {
  local token="$1" method="$2" path="$3" data="${4:-}"
  shift $(( $# < 4 ? $# : 4 ))
  local args=(-sS -o "$work/body" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $token" -H "Content-Type: application/json")
  [ -z "$data" ] || args+=(-d "$data")
  curl "${args[@]}" "$@" "$base$path"
}

echo "-- health (no token, no tenant)"
expect "$(curl -sS -o "$work/body" -w '%{http_code}' "$base/health/ready")" 200 "GET /health/ready"

acme_admin="$("$idp/login.sh" admin@acme.test)"
acme_user="$("$idp/login.sh" user@acme.test)"

echo "-- the first administrator (the invitation of the tenants seed, auto-provisioning off)"
code=000
for _ in $(seq 1 30); do code="$(call "$acme_admin" GET /api/v1/me/access)" || code=000; [ "$code" = 200 ] && break; sleep 1; done
expect "$code" 200 "admin@acme.test signs in and reads /api/v1/me/access"
[ "$(jq -r '.tenantName // empty' "$work/body")" = "Acme" ] && ok "the access response names the tenant" || bad "no tenantName Acme in: $(cat "$work/body")"
holds Identity.Users.Invite && ok "the administrator holds Identity.Users.Invite" || bad "the administrator lacks Identity.Users.Invite: $(cat "$work/body")"

echo "-- a person without an invitation"
expect "$(call "$acme_user" GET /api/v1/me/access)" 401 "user@acme.test has no invitation yet"

echo "-- the administrator invites a user; the first sign-in binds the invitation"
expect "$(call "$acme_admin" POST /api/v1/users '{"email":"user@acme.test","displayName":"Acme user"}' -H "Idempotency-Key: kotlin-idp-$$")" 201 "the administrator invites user@acme.test"
# The same token as above: it was refused for the missing invitation, not for itself. The invitation committed before
# its 201, so the sign-in that binds it needs no wait (the administrator's came through the new tenant's event).
expect "$(call "$acme_user" GET /api/v1/me/access)" 200 "user@acme.test signs in after the invitation"
holds Identity.Users.Invite && bad "the invited user holds Identity.Users.Invite without a role" || ok "the invited user holds no administrator permission"
expect "$(call "$acme_user" GET /api/v1/users)" 403 "the user without a role cannot list users"

echo "-- the host operator creates a second tenant; add-tenant.sh gives it an organisation with that tenant's id"
suffix="$(openssl rand -hex 4)"
name="Kotlin $suffix"
mail="admin@kotlin-$suffix.test"
operator="$("$idp/login.sh" zitadel-admin@eolent-host.localhost)"
expect "$(call "$operator" GET /api/v1/tenants)" 200 "the host operator lists the tenants"
tenant="$(jq -nc --arg slug "kotlin-$suffix" --arg name "$name" --arg mail "$mail" '{slug:$slug,name:$name,administrator:{email:$mail}}')"
expect "$(call "$operator" POST /api/v1/tenants "$tenant")" 201 "the host operator creates a tenant"
second="$(jq -r .id "$work/body")"
[ -n "$second" ] && [ "$second" != null ] || { bad "no tenant id in: $(cat "$work/body")"; exit 1; }
"$idp/add-tenant.sh" "$second" "$name" "$mail" >/dev/null
second_admin="$("$idp/login.sh" "$mail")"
code=000
for _ in $(seq 1 30); do code="$(call "$second_admin" GET /api/v1/me/access)" || code=000; [ "$code" = 200 ] && break; sleep 1; done
expect "$code" 200 "$mail signs in to the new tenant"
[ "$(jq -r '.tenantName // empty' "$work/body")" = "$name" ] && ok "the access response names the new tenant" || bad "no tenantName $name in: $(cat "$work/body")"

echo "-- two tenants stay apart"
expect "$(call "$second_admin" GET /api/v1/users)" 200 "the new tenant's administrator lists its users"
jq -e --arg m "$mail" '[.items[].email] | index($m) != null' "$work/body" >/dev/null && ok "the list holds its administrator" || bad "the list lacks $mail: $(cat "$work/body")"
if jq -e '[.items[].email | select(endswith("@acme.test"))] | length > 0' "$work/body" >/dev/null; then bad "the list shows an Acme user"; else ok "the list holds no Acme user"; fi
acme_id="$(value Tenants__Bootstrap__Id)"
expect "$(call "$second_admin" GET /api/v1/users "" -H "X-Eolent-Tenant: $acme_id")" 403 "naming the Acme tenant is refused"
expect "$(call "$acme_admin" GET /api/v1/tenants)" 403 "a tenant administrator cannot use the host operations"

exit "$failed"
