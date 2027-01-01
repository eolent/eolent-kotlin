#!/usr/bin/env bash
# The import of an existing application, end to end (hub ADR 0017 and 0018), on the hub's sample shop: an application that
# `eolent new --tenancy multi --auth own` generates takes the shop's tables over with `eolent db import` (the owner's
# answers come from tools/cli/db-import/answer.py), the adoption scripts are run with the database's own client, and then
#   - the shop goes on writing its tables (tools/cli/db-import/shop-writes.sql), and every row it writes has an identifier,
#   - the application with the generated modules builds and its tests pass,
#   - the running application passes the hub's conformance categories bound tenant, imported entities and records over
#     several tables.
# Needs: Docker, a JDK, python3, jq, curl, Node.js 20 or later, and HUB, a folder with the hub at a commit that has
# conformance/fixtures/sample-shop.
# The application connects as its own database user, with what the report's "Grants" give it and no more, and has a
# table of its own made by its own migration. postgresql-public has the shop's tables in the schema public, as most old
# applications do; it also answers that the keys stay on the server, where the other two show the order's key as its number.
# Usage: HUB=<folder> tools/cli/check-db-import.sh postgresql|postgresql-public|mysql <staging repository>
set -euo pipefail

usage="Usage: check-db-import.sh postgresql|postgresql-public|mysql <staging repository>"
database=${1:-}
# The schema of the shop's tables on PostgreSQL.
owned=shop
# Whether the owner answers that people use the order's key as a number (answer.py and search.mjs read it).
export SHOWN_KEY=yes
[[ "$database" != postgresql-public ]] || { database=postgresql; owned=public; SHOWN_KEY=no; }
[[ "$database" == postgresql || "$database" == mysql ]] || { echo "$usage" >&2; exit 2; }
[[ -f "${HUB:-}/conformance/fixtures/sample-shop/$database.sql" ]] || { echo "HUB must be a folder of the hub with conformance/fixtures/sample-shop." >&2; exit 2; }
staging=$(cd "$2" && pwd)
cli=$(echo "$staging"/com/eolentislabs/eolent/eolent-cli/*/eolent-cli-*[0-9].jar)
hub=$(cd "$HUB" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
work=$(cd "$(mktemp -d)" && pwd -P)
container=eolent-db-import-$$
port=${PORT:-18096}

cleanup() {
  [[ -n "${host_pid:-}" ]] && kill "$host_pid" 2> /dev/null || true
  docker rm -f "$container" > /dev/null 2>&1 || true
  [[ -n "${KEEP_WORK:-}" ]] || rm -rf "$work"
}
trap cleanup EXIT
step() { echo; echo "== $*"; }

a=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
b=c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f
user_a=0192f000-0000-7000-8000-00000000000a
user_b=0192f000-0000-7000-8000-00000000000b
password="throwaway-$RANDOM$RANDOM"
app_password="throwaway-$RANDOM$RANDOM"

step "The sample shop on $database"
. "$here/retry.sh"
if [[ "$database" == postgresql ]]; then
  pull_image postgres:18
  docker run -d --name "$container" -e POSTGRES_PASSWORD="$password" -e POSTGRES_DB=shopdb -p 127.0.0.1::5432 postgres:18 > /dev/null
  db_port=$(docker port "$container" 5432 | head -n 1 | cut -d: -f2)
  user=postgres
  url="jdbc:postgresql://127.0.0.1:$db_port/shopdb"
  connection="$url?user=$user&password=$password"
  app_url=$url
  app_user="CREATE ROLE eolent_app LOGIN PASSWORD '$app_password';"
  # Over TCP: the server that initialises the database listens on its socket only.
  sql() { docker exec -i -e PGPASSWORD="$password" "$container" psql -h 127.0.0.1 -U postgres -d shopdb -X -q -t -A -v ON_ERROR_STOP=1; }
  # public is the schema that db import reads when none is named.
  schema=()
  [[ "$owned" == public ]] || schema=(--schema "$owned")
  shop="$owned."
else
  pull_image mysql:9.7
  docker run -d --name "$container" -e MYSQL_DATABASE=shopdb -e MYSQL_ROOT_PASSWORD="$password" -p 127.0.0.1::3306 mysql:9.7 > /dev/null
  db_port=$(docker port "$container" 3306 | head -n 1 | cut -d: -f2)
  user=root
  url="jdbc:mysql://127.0.0.1:$db_port/shopdb?allowPublicKeyRetrieval=true&useSSL=false"
  connection="$url&user=$user&password=$password"
  # The application's own tables are in a database of their own on the same server, which the report's grants make.
  app_url="jdbc:mysql://127.0.0.1:$db_port/eolent?allowPublicKeyRetrieval=true&useSSL=false"
  app_user="CREATE USER 'eolent_app'@'%' IDENTIFIED BY '$app_password';"
  # The check makes triggers as the other application's owner.
  sql() { docker exec -i -e MYSQL_PWD="$password" "$container" mysql -h 127.0.0.1 --protocol=tcp -uroot -N -B shopdb; }
  schema=()
  shop=""
fi
for _ in $(seq 1 90); do echo "SELECT 1;" | sql > /dev/null 2>&1 && break; sleep 2; done
if [[ "$owned" == public ]]; then
  sed -e '/^CREATE SCHEMA shop;/d' -e 's/shop\./public./g' "$hub/conformance/fixtures/sample-shop/$database.sql" | sql > /dev/null
else
  sql < "$hub/conformance/fixtures/sample-shop/$database.sql" > /dev/null
fi

# Beside the sample: a record whose only text is in its part, and a row that has no part.
sed "s/shop\./$shop/g" "$here/db-import/parts.sql" | sql > /dev/null

step "A new application, with the launcher pinned to the command line of this build"
cd "$work"
export EOLENT_REPOSITORY="$staging"
version=$(sed -n 's/^version=//p' "$here/../../gradle.properties")
sha=$(python3 -c 'import hashlib, sys; print(hashlib.sha256(open(sys.argv[1], "rb").read()).hexdigest())' "$cli")
mkdir launcher
sed -e "s/{{Version}}/$version/" -e "s/{{Sha256}}/$sha/" "$here/../../cli/launcher/Eolent.java" > launcher/Eolent.java
java launcher/Eolent.java new Acme --tenancy multi --auth own --database "$database" > /dev/null
cd Acme
eolent() { java eolent/Eolent.java "$@"; }
# The command line takes the MySQL driver from the built application.
./gradlew bootJar -q -Peolent.repository="$staging" --max-workers=4 < /dev/null > "$work/first.log" 2>&1 || { tail -n 30 "$work/first.log"; exit 1; }

step "eolent db import: the report, the owner's answers, the modules"
export EOLENT_DB_CONNECTION="$connection"
import() {
  eolent db import --module "$1" ${schema[@]+"${schema[@]}"} --tables "$2" > /dev/null
  python3 "$here/db-import/answer.py" "import/$1.import.json"
  eolent db import --module "$1" ${schema[@]+"${schema[@]}"} --tables "$2" > /dev/null
  eolent db import --module "$1" --generate > "$work/generate-$1.log" || { cat "$work/generate-$1.log"; exit 1; }
}
import Catalog categories
import Shop products,customers,orders,parties,party_customers,party_suppliers,party_persons,party_companies
import Cards members,member_cards

step "The adoption scripts, run by the database's own client"
for module in Catalog Shop Cards; do
  sql < "import/$module.adopt.$database.sql" > /dev/null
  [[ ! -f "import/$module.adopt-window.$database.sql" ]] || sql < "import/$module.adopt-window.$database.sql" > /dev/null
done

step "The application's own database user, with the report's grants"
echo "$app_user" | sql > /dev/null
# Each module's report lists them: the second run of what both list has to pass.
for module in Catalog Shop Cards; do
  jq -r '.grants[]' "import/$module.import.json" | sql > /dev/null
done

step "The shop goes on writing"
sed "s/shop\./$shop/g" "$here/db-import/shop-writes.sql" | sql > /dev/null
missing=$(echo "SELECT (SELECT COUNT(*) FROM ${shop}categories WHERE eolent_id IS NULL) + (SELECT COUNT(*) FROM ${shop}products WHERE eolent_id IS NULL) + (SELECT COUNT(*) FROM ${shop}parties WHERE eolent_id IS NULL) + (SELECT COUNT(*) FROM ${shop}orders WHERE eolent_id IS NULL);" | sql | tr -d '[:space:]')
[[ "$missing" == 0 ]] || { echo "Rows that the shop wrote have no identifier: $missing"; exit 1; }

step "The application with the generated modules: build and tests"
eolent migrations add OwnTable > /dev/null
for migration in src/main/resources/db/migration/*/V*__*.sql; do
  echo "CREATE TABLE acme_note (id int PRIMARY KEY);" >> "$migration"
done
{
  echo "eolent.bound-tenants.catalog=$a"
  echo "eolent.bound-tenants.shop=$a"
  echo "eolent.bound-tenants.cards=$a"
} >> src/main/resources/application-dev.properties
./gradlew build -q -Peolent.repository="$staging" --max-workers=4 < /dev/null > "$work/build.log" 2>&1 || { grep -E "^e:|^w:|FAILED|What went" -A3 "$work/build.log" | head -60; exit 1; }

step "The hub's conformance: bound tenant, imported entities, records over several tables"
permissions=Audit.AuditLogs.Read,$(cat modules/*/*-api/src/main/resources/META-INF/eolent/modules/*/module.json | jq -r '.permissions[].name' | paste -sd, -)
mode=(--eolent.access.host-principals-may-hold-tenant-permissions=true
  --eolent.tenants.seed[0].id=$a --eolent.tenants.seed[0].slug=alpha --eolent.tenants.seed[0].name=Alpha
  --eolent.tenants.seed[1].id=$b --eolent.tenants.seed[1].slug=beta --eolent.tenants.seed[1].name=Beta
  --eolent.identity.seed[0].tenant-id=$a --eolent.identity.seed[0].principal-id=$user_a
  --eolent.identity.seed[0].email=admin@alpha.example --eolent.identity.seed[0].permissions=$permissions
  --eolent.identity.seed[1].tenant-id=$b --eolent.identity.seed[1].principal-id=$user_b
  --eolent.identity.seed[1].email=admin@beta.example --eolent.identity.seed[1].permissions=$permissions)
java -jar build/libs/app.jar --spring.profiles.active=dev --server.port="$port" --spring.datasource.url="$app_url" \
  --spring.datasource.username=eolent_app --spring.datasource.password="$app_password" "${mode[@]}" > "$work/host.log" 2>&1 &
host_pid=$!
for _ in $(seq 1 90); do
  curl -sf "http://localhost:$port/health/ready" > /dev/null 2>&1 && break
  kill -0 "$host_pid" 2> /dev/null || break
  sleep 2
done
curl -sf "http://localhost:$port/health/ready" > /dev/null || { echo "The application did not become ready:"; tail -n 60 "$work/host.log"; exit 1; }

made=$(echo "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'eolent' AND table_name IN ('acme_note', 'eolent_outbox', 'flyway_schema_history');" | sql | tr -d '[:space:]')
[[ "$made" == 3 ]] || { echo "The application's own tables are not in eolent: $made of 3."; exit 1; }

secret=$(sed -n 's/^eolent.jwt.secret=//p' src/main/resources/application-dev.properties)
SECRET="$secret" A="$a" B="$b" USER_A="$user_a" USER_B="$user_b" node > "$work/tokens.env" <<'NODE'
const crypto = require("crypto");
const b64 = (v) => Buffer.from(JSON.stringify(v)).toString("base64url");
const token = (sub, tenant) => {
  const now = Math.floor(Date.now() / 1000);
  const body = `${b64({ alg: "HS256" })}.${b64({ iss: "urn:eolent:own-token-issuer", sub, iat: now, exp: now + 3600, jti: crypto.randomUUID(), tenant_id: tenant })}`;
  return `${body}.${crypto.createHmac("sha256", process.env.SECRET).update(body).digest("base64url")}`;
};
console.log(`EOLENT_TOKEN_TENANT_A=${token(process.env.USER_A, process.env.A)}`);
console.log(`EOLENT_TOKEN_TENANT_B=${token(process.env.USER_B, process.env.B)}`);
NODE
python3 "$here/db-import/fixtures.py" "$hub/conformance/fixtures/example-shop.json" "$a" "$b" "$database" "$work/fixtures.json" "$owned"
# The statements the suite runs as the other application: the database's own client reads one from the standard input.
{ declare -p container password; declare -f sql; echo sql; } > "$work/shop-sql"
set -a; . "$work/tokens.env"; set +a
(cd "$hub" && EOLENT_BASE_URL="http://localhost:$port" EOLENT_FIXTURES="$work/fixtures.json" EOLENT_SQL_COMMAND="bash $work/shop-sql" \
  node --test --test-concurrency=1 --test-reporter=spec conformance/tests/bound-tenant.test.mjs conformance/tests/imported-entities.test.mjs \
  conformance/tests/imported-records.test.mjs) | tee "$work/conformance.log" \
  || { echo "--- the application's log"; grep -E "ERROR|WARN|Exception" "$work/host.log" | tail -n 40; exit 1; }
# The one skipped test is the referrer's: a tenant-scoped module of the application's own that refers to an imported
# entity, which this application has not.
grep -q 'skipped 1$' "$work/conformance.log" || { echo "Another number of conformance tests was skipped than the one of the referrer."; exit 1; }

step "Two writers at once, and triggers of the other application"
EOLENT_BASE_URL="http://localhost:$port" EOLENT_SQL_COMMAND="bash $work/shop-sql" node "$here/db-import/writes.mjs" "$database" "$owned"   || { echo "--- the application's log"; grep -E "ERROR|WARN|Exception" "$work/host.log" | tail -n 40; exit 1; }
EOLENT_BASE_URL="http://localhost:$port" node "$here/db-import/search.mjs" \
  || { echo "--- the application's log"; grep -E "ERROR|WARN|Exception" "$work/host.log" | tail -n 40; exit 1; }
EOLENT_BASE_URL="http://localhost:$port" node "$here/db-import/parts.mjs" \
  || { echo "--- the application's log"; grep -E "ERROR|WARN|Exception" "$work/host.log" | tail -n 40; exit 1; }
! grep -q "refuse-me-42" "$work/host.log" || { echo "The database's message, with a value of the request, is in the log."; exit 1; }

echo
echo "The import of the sample shop on ${1} passes."
