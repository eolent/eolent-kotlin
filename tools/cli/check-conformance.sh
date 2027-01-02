#!/usr/bin/env bash
# The hub's conformance suite against an application made with `eolent new`, with a module made by `eolent module add`
# (CI job "conformance (generated application, <database>)"):
#   tools/cli/check-conformance.sh <application folder> <staging repository> <hub commit>
# The application gets a module Widgets (entity Widget), the shape of the hub's fixtures; it runs with its development
# profile (its own key) and the fixtures' principals as seeds, given whole on the command line (Spring binds an indexed
# list from one source only, so they replace the development seeds rather than add to them), on a database in Docker;
# the principals' tokens are signed with the application's development key. The mode is the application's (`tenancy` of
# its eolent.json): a multi application gets the fixtures' two tenants, host principals and tokens with tenant_id; a
# single application (the default of `eolent new`) gets the hub's tenant "a" as its built-in tenant, the people of the
# single fixtures and tokens without tenant_id (hub conformance/fixtures/example-single.json), and claims the categories
# that need no second tenant and no host principal.
# For the integrations categories (jobs, secretSettings, webhooks, incomingWebhooks) tools/cli/conformance/patch-widgets.py
# changes the generated application; its docstring lists each deviation from what `eolent` writes. The suite's webhook
# receiver runs on the loopback, which the host exempts from its address check (a test deployment only).
set -euo pipefail
app=$(cd "$1" && pwd)
staging=$(cd "$2" && pwd)
hub_ref=$3
port=18095
receiver_port=18096
here=$(cd "$(dirname "$0")" && pwd)
work=$(cd "$(mktemp -d)" && pwd -P)
database=$(jq -r .database "$app/eolent.json")
tenancy=$(jq -r '.tenancy // "multi"' "$app/eolent.json")
[[ "$tenancy" == single || "$tenancy" == multi ]] || { echo "eolent.json: tenancy is $tenancy" >&2; exit 1; }
container=eolent-conformance-db-$$

cleanup() {
  [[ -n "${host_pid:-}" ]] && kill "$host_pid" 2> /dev/null || true
  [[ -n "${receiver_pid:-}" ]] && kill "$receiver_pid" 2> /dev/null || true
  docker rm -f "$container" > /dev/null 2>&1 || true
}
trap cleanup EXIT

cd "$app"
EOLENT_REPOSITORY="$staging" java eolent/Eolent.java module add Widgets --entity Widget \
  --field name:string:required:200 --field attributes:json:5000 --field code:string:20:sortable --json > "$work/module.json"
jq -e .ok "$work/module.json" > /dev/null || { cat "$work/module.json"; exit 1; }
python3 "$here/conformance/patch-widgets.py" "$app"
./gradlew --no-daemon -q bootJar -Peolent.repository="$staging"

. "$here/retry.sh"
if [[ "$database" == postgresql ]]; then
  pull_image postgres:18
  docker run -d --name "$container" -e POSTGRES_USER=app -e POSTGRES_PASSWORD=app -e POSTGRES_DB=app -p 127.0.0.1::5432 postgres:18 > /dev/null
  url="jdbc:postgresql://127.0.0.1:$(docker port "$container" 5432 | head -n 1 | cut -d: -f2)/app"
else
  pull_image mysql:9.7
  docker run -d --name "$container" -e MYSQL_DATABASE=app -e MYSQL_USER=app -e MYSQL_PASSWORD=app -e MYSQL_RANDOM_ROOT_PASSWORD=yes -p 127.0.0.1::3306 mysql:9.7 > /dev/null
  url="jdbc:mysql://127.0.0.1:$(docker port "$container" 3306 | head -n 1 | cut -d: -f2)/app?allowPublicKeyRetrieval=true&useSSL=false"
fi
for _ in $(seq 1 60); do
  if [[ "$database" == postgresql ]]; then docker exec "$container" pg_isready -h 127.0.0.1 -U app > /dev/null 2>&1 && break
  else docker exec "$container" mysqladmin ping -h 127.0.0.1 -u app -papp --silent > /dev/null 2>&1 && break; fi
  sleep 2
done

git init -q "$work/hub"
git -C "$work/hub" fetch -q --depth 1 https://github.com/eolent/eolent.git "$hub_ref"
git -C "$work/hub" checkout -q FETCH_HEAD
node "$work/hub/conformance/webhook-receiver/server.mjs" --port "$receiver_port" > "$work/receiver.log" 2>&1 &
receiver_pid=$!
EOLENT_INCOMING_WEBHOOK_SECRET=$(cd "$work/hub" && node -e 'import("./conformance/stub/webhooks.mjs").then((m) => console.log(m.INCOMING_SECRET))')
export EOLENT_INCOMING_WEBHOOK_SECRET

a=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
b=c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f
widgets=Widgets.Widgets,Widgets.Widgets.Read,Widgets.Widgets.Create,Widgets.Widgets.Update
# What the fixtures give tenant principals for the integrations categories; not Widgets.Jobs.Admin (the restricted job's).
integrations=Jobs.Runs.Read,Jobs.Calendars.Manage,Jobs.Schedules.Manage,Widgets.Jobs,Widgets.Jobs.Run,Settings.Settings.Read,Settings.Settings.Manage,Webhooks.Subscriptions.Manage
host_integrations=Jobs.HostRuns.Read,Widgets.HostJobs.Run,Settings.HostSettings.Read,Settings.HostSettings.Manage,Webhooks.HostSubscriptions.Manage
common=(--spring.profiles.active=dev --server.port=$port
  --spring.datasource.url="$url" --spring.datasource.username=app --spring.datasource.password=app
  --eolent.events.schema-base-uri=https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/
  --eolent.jobs.poll-interval=PT1S
  --eolent.outgoing-addresses.exempt=127.0.0.1:$receiver_port --eolent.outgoing-addresses.require-https=false)
if [[ "$tenancy" == single ]]; then
  # The built-in tenant is the hub's tenant "a"; no tenant-id on a seed means the built-in tenant. No tenants module, no host
  # principals, so no host seed and no switching.
  mode=(--eolent.tenancy.built-in-tenant-id=$a
    --eolent.identity.seed[0].principal-id=0192f000-0000-7000-8000-00000000000a --eolent.identity.seed[0].email=admin@main.example
    --eolent.identity.seed[0].permissions=$widgets,Audit.AuditLogs.Read,$integrations
    --eolent.identity.seed[1].principal-id=0192f000-0000-7000-8000-0000000000a1 --eolent.identity.seed[1].email=limited@main.example)
else
  mode=(--eolent.access.host-principals-may-hold-tenant-permissions=true
    --eolent.tenants.seed[0].id=$a --eolent.tenants.seed[0].slug=main --eolent.tenants.seed[0].name=Main
    --eolent.tenants.seed[1].id=$b --eolent.tenants.seed[1].slug=beta --eolent.tenants.seed[1].name=Beta
    --eolent.identity.seed[0].tenant-id=$a --eolent.identity.seed[0].principal-id=0192f000-0000-7000-8000-00000000000a
    --eolent.identity.seed[0].email=admin@main.example
    --eolent.identity.seed[0].permissions=$widgets,Audit.AuditLogs.Read,$integrations
    --eolent.identity.seed[1].tenant-id=$b --eolent.identity.seed[1].principal-id=0192f000-0000-7000-8000-00000000000b
    --eolent.identity.seed[1].email=user@beta.example --eolent.identity.seed[1].permissions=$widgets,Audit.AuditLogs.Read,$integrations
    --eolent.identity.seed[2].tenant-id=$a --eolent.identity.seed[2].principal-id=0192f000-0000-7000-8000-0000000000a1
    --eolent.identity.seed[2].email=limited@main.example
    --eolent.identity.host-seed[0].principal-id=0192f000-0000-7000-8000-0000000000f0
    --eolent.identity.host-seed[0].permissions=$host_integrations
    --eolent.identity.host-seed[1].principal-id=0192f000-0000-7000-8000-0000000000f1
    --eolent.identity.host-seed[1].permissions=Tenants.Tenants.Switch,Widgets.Widgets.Read)
fi
java -jar build/libs/app.jar "${common[@]}" "${mode[@]}" > "$work/host.log" 2>&1 &
host_pid=$!
for _ in $(seq 1 90); do
  curl -sf "http://localhost:$port/health/ready" > /dev/null 2>&1 && break
  kill -0 "$host_pid" 2> /dev/null || { tail -n 80 "$work/host.log"; exit 1; }
  sleep 2
done
curl -sf "http://localhost:$port/health/ready" > /dev/null || { tail -n 80 "$work/host.log"; exit 1; }

# Tokens as OwnTokenIssuer makes them: HS256 with the development key's bytes, its issuer, the principal id as subject.
secret=$(sed -n 's/^eolent.jwt.secret=//p' src/main/resources/application-dev.properties)
SECRET="$secret" TENANCY="$tenancy" node > "$work/tokens.env" <<'NODE'
const crypto = require("crypto");
const b64 = (v) => Buffer.from(typeof v === "string" ? v : JSON.stringify(v)).toString("base64url");
const token = (sub, tenant) => {
  const now = Math.floor(Date.now() / 1000);
  const claims = { iss: "urn:eolent:own-token-issuer", sub, iat: now, exp: now + 3600, jti: crypto.randomUUID() };
  if (tenant) claims.tenant_id = tenant;
  const body = `${b64({ alg: "HS256" })}.${b64(claims)}`;
  return `${body}.${crypto.createHmac("sha256", process.env.SECRET).update(body).digest("base64url")}`;
};
const a = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10", b = "c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f";
const admin = "0192f000-0000-7000-8000-00000000000a", limited = "0192f000-0000-7000-8000-0000000000a1";
if (process.env.TENANCY === "single") {
  // The people of a single deployment have no tenant_id; the one token that names a tenant names another one.
  console.log(`EOLENT_TOKEN_TENANT_A=${token(admin)}`);
  console.log(`EOLENT_TOKEN_TENANT_A_LIMITED=${token(limited)}`);
  console.log(`EOLENT_TOKEN_NO_TENANT_CLAIM=${token(admin)}`);
  console.log(`EOLENT_TOKEN_OTHER_TENANT_CLAIM=${token(admin, b)}`);
} else {
  console.log(`EOLENT_TOKEN_TENANT_A=${token(admin, a)}`);
  console.log(`EOLENT_TOKEN_TENANT_B=${token("0192f000-0000-7000-8000-00000000000b", b)}`);
  console.log(`EOLENT_TOKEN_TENANT_A_LIMITED=${token(limited, a)}`);
  console.log(`EOLENT_TOKEN_HOST=${token("0192f000-0000-7000-8000-0000000000f0")}`);
  console.log(`EOLENT_TOKEN_HOST_SWITCH=${token("0192f000-0000-7000-8000-0000000000f1")}`);
}
NODE

if [[ "$tenancy" == single ]]; then
cat > "$work/fixtures.json" <<JSON
{
  "fixturesVersion": "0.1",
  "tenants": { "a": { "id": "$a", "slug": "main" } },
  "principals": {
    "tenantA": { "tokenEnv": "EOLENT_TOKEN_TENANT_A" },
    "tenantALimited": { "tokenEnv": "EOLENT_TOKEN_TENANT_A_LIMITED" },
    "noTenantClaim": { "tokenEnv": "EOLENT_TOKEN_NO_TENANT_CLAIM" },
    "otherTenantClaim": { "tokenEnv": "EOLENT_TOKEN_OTHER_TENANT_CLAIM" }
  },
  "resource": {
    "collectionPath": "/api/v1/widgets",
    "createBody": { "name": "conformance widget" },
    "updateBody": { "name": "conformance widget, changed" },
    "permission": "Widgets.Widgets.Create",
    "sortProperty": "name",
    "jsonField": { "property": "attributes", "maxLength": 5000 }
  },
  "optionalSort": { "collectionPath": "/api/v1/widgets", "createBody": { "name": "conformance widget to sort" }, "property": "code" },
  "deployment": {
    "tenancy": "single",
    "hostOnlyPaths": ["/api/v1/tenants"],
    "capabilities": ["audit", "concurrency", "idempotency", "localization"],
    "culture": "cs"
  }
}
JSON
else
cat > "$work/fixtures.json" <<JSON
{
  "fixturesVersion": "0.1",
  "tenants": { "a": { "id": "$a", "slug": "main" }, "b": { "id": "$b", "slug": "beta" } },
  "principals": {
    "tenantA": { "tokenEnv": "EOLENT_TOKEN_TENANT_A" },
    "tenantB": { "tokenEnv": "EOLENT_TOKEN_TENANT_B" },
    "tenantALimited": { "tokenEnv": "EOLENT_TOKEN_TENANT_A_LIMITED" },
    "host": { "tokenEnv": "EOLENT_TOKEN_HOST" },
    "hostSwitch": { "tokenEnv": "EOLENT_TOKEN_HOST_SWITCH" }
  },
  "resource": {
    "collectionPath": "/api/v1/widgets",
    "createBody": { "name": "conformance widget" },
    "updateBody": { "name": "conformance widget, changed" },
    "permission": "Widgets.Widgets.Create",
    "sortProperty": "name",
    "jsonField": { "property": "attributes", "maxLength": 5000 }
  },
  "optionalSort": { "collectionPath": "/api/v1/widgets", "createBody": { "name": "conformance widget to sort" }, "property": "code" },
  "deployment": {
    "capabilities": ["audit", "concurrency", "idempotency", "localization", "jobs", "secretSettings", "webhooks", "incomingWebhooks"],
    "culture": "cs",
    "tenancy": "multi"
  },
  "jobs": {
    "succeeds": "Widgets.Jobs.Touch",
    "slow": "Widgets.Jobs.Slow",
    "fails": { "name": "Widgets.Jobs.Fail", "maxAttempts": 3 },
    "restricted": "Widgets.Jobs.Restricted",
    "host": "Widgets.Jobs.HostTouch"
  },
  "secretSettings": { "name": "Widgets.Register.ApiKey" },
  "webhooks": { "eventType": "widgets.widget.created", "privateUrl": "https://127.0.0.1:9/hook" },
  "incomingWebhooks": {
    "path": "/hooks/conformance/alpha",
    "secretEnv": "EOLENT_INCOMING_WEBHOOK_SECRET",
    "effectPath": "/api/v1/widgets?q={marker}"
  }
}
JSON
fi

set -a; . "$work/tokens.env"; set +a
cd "$work/hub"
EOLENT_BASE_URL="http://localhost:$port" EOLENT_FIXTURES="$work/fixtures.json" EOLENT_REQUIRE_ALL_PRINCIPALS=1 \
  EOLENT_WEBHOOK_RECEIVER_URL="http://127.0.0.1:$receiver_port" \
  node --test conformance/tests/*.test.mjs || { echo "--- host log"; tail -n 120 "$work/host.log"; exit 1; }
