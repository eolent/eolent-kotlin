#!/usr/bin/env bash
# Drives the screens of a generated application in a browser. An application with the entities that people make
# (required text, long text, groups, a lookup with an order, a reference, a child section, soft delete, a
# department-owned entity, an import) is generated, its web project type-checked, tested and built, its host started on
# PostgreSQL behind a stand-in identity provider, and Playwright (tools/cli/web-browser/screens) works with it as an
# administrator and as a person who may only read. The other checks type the screens and test them with a client that
# is made up; this one presses the buttons. The same check as eolent-dotnet's build/check-generated-screens.sh.
#
#   tools/cli/check-generated-screens.sh <staging repository> <folder with the kit tarballs>
#
# The staging repository is what `./gradlew publishAllPublicationsToStagingRepository` wrote (build/staging-deploy); the
# kit (@eolent/*) is taken from the tarballs that `pnpm check:packages` of eolent-react writes.
# Needs: Docker, a JDK 25, curl, jq, python3, Node.js 22.18 or later.
# Optional: EOLENT_BROWSER_RESULTS=<folder> keeps the logs and screenshots of a failure there;
# EOLENT_BROWSER_SKIP_INSTALL=1 skips `playwright install`.
set -euo pipefail

usage="usage: tools/cli/check-generated-screens.sh <staging repository> <folder with the kit tarballs>"
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../.." && pwd)
repository=$(cd "${1:?$usage}" && pwd)
tarballs=$(cd "${2:?$usage}" && pwd)
work=$(mktemp -d)
pids=()
pg="eolent-screens-pg-$$"
cleanup() {
  local status=$?
  for pid in ${pids[@]+"${pids[@]}"}; do pkill -P "$pid" 2> /dev/null || true; kill "$pid" 2> /dev/null || true; wait "$pid" 2> /dev/null || true; done
  if [[ "$status" != 0 && -n "${EOLENT_BROWSER_RESULTS:-}" ]]; then
    mkdir -p "$EOLENT_BROWSER_RESULTS"
    cp "$work"/*.log "$EOLENT_BROWSER_RESULTS/" 2> /dev/null || true
    # Playwright's traces record the requests with their Authorization header: they are not kept.
    if [[ -d "$work/results" ]]; then
      find "$work/results" -name '*.zip' -delete || true
      cp -R "$work/results/." "$EOLENT_BROWSER_RESULTS/" || true
    fi
  fi
  docker rm -f "$pg" > /dev/null 2>&1 || true
  rm -rf "$work" || { sleep 2; rm -rf "$work" || true; }
}
trap cleanup EXIT

export EOLENT_REPOSITORY="$repository"
export EOLENT_WEB_PACKAGE="${EOLENT_WEB_PACKAGE:-$(ls "$tarballs"/eolent-web-[0-9]*.tgz | head -n 1)}"
free_port() { python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'; }

echo "1. Generate the application."
version=$(sed -n 's/^version=//p' "$root/gradle.properties")
jar="$repository/com/eolentislabs/eolent/eolent-cli/$version/eolent-cli-$version.jar"
sha=$(python3 -c 'import hashlib, sys; print(hashlib.sha256(open(sys.argv[1], "rb").read()).hexdigest())' "$jar")
mkdir -p "$work/launcher"
sed -e "s/{{Version}}/$version/" -e "s/{{Sha256}}/$sha/" "$root/cli/launcher/Eolent.java" > "$work/launcher/Eolent.java"
run() { java "$1" "${@:2}" > "$work/step.log" 2>&1 || { cat "$work/step.log"; echo "Failed: eolent ${*:2}"; exit 1; }; }
cd "$work"
run launcher/Eolent.java new Shop
cd Shop
eolent() { run eolent/Eolent.java "$@"; }
# --auth proxy: the host checks the tokens of an identity provider and keeps users, roles and departments, and the web
# project holds no token, so the browser needs no sign-in pages.
eolent web add --auth proxy
eolent module add Work --entity Priority --plural Priorities --lookup --row Low --row Normal --row 'Urgent=Very urgent' --ui
eolent entity add Project --module Work --field name:string:required --field code:string:required:20 --key code --field summary:text --field 'status:string:required:20:values=Open|Done:default=Open' --field priorityId:guid:required:ref=Priority --field street:string:100:group=Address --field city:string:100:group=Address --field budget:decimal:precision=18,2 --field due:date --field billable:bool --ui --delete
eolent entity add Activity --plural Activities --module Work --field name:string:required --field notes:text --field position:int --field projectId:guid:required:ref=Project --ui --delete
eolent entity add Dossier --plural Dossiers --module Work --field name:string:required --field notes:string:200 --owned department --ui --delete
./gradlew --no-daemon -q bootJar -x test "-Peolent.repository=$repository" > "$work/build.log" 2>&1 || { tail -n 40 "$work/build.log"; echo "The application does not build."; exit 1; }

echo "2. The web project against the kit: type-check, tests, build."
mkdir -p web/kit
for package in $(jq -r '.dependencies | keys[] | select(startswith("@eolent/")) | sub("^@eolent/"; "")' web/package.json); do
  files=("$tarballs"/eolent-"$package"-[0-9]*.tgz)
  [[ "${#files[@]}" = 1 && -f "${files[0]}" ]] || { echo "Expected one tarball of @eolent/$package in $tarballs, found: ${files[*]}"; exit 1; }
  cp "${files[0]}" web/kit/
  (cd web && npm pkg set "dependencies.@eolent/$package=file:kit/$(basename "${files[0]}")")
done
(cd web && npm install --no-audit --no-fund) > "$work/npm.log" 2>&1 || { tail -n 20 "$work/npm.log"; exit 1; }
eolent web sync
(cd web && npm run typecheck && NO_COLOR=1 npm test && npm run build) > "$work/web.log" 2>&1 || { tail -n 40 "$work/web.log"; echo "The web project fails."; exit 1; }

echo "3. Start the database, the identity provider, the host and the web server."
. "$here/retry.sh"
pull_image postgres:18
docker run -d --name "$pg" -e POSTGRES_USER=shop -e POSTGRES_PASSWORD=shop -e POSTGRES_DB=shop -p 127.0.0.1::5432 postgres:18 > /dev/null
db_port=$(docker port "$pg" 5432/tcp | head -n 1 | sed 's/.*://')
for _ in $(seq 1 60); do docker exec "$pg" pg_isready -h 127.0.0.1 -U shop -d shop > /dev/null 2>&1 && break; sleep 1; done
docker exec "$pg" pg_isready -h 127.0.0.1 -U shop -d shop > /dev/null || { echo "PostgreSQL did not start."; exit 1; }
issuer_port=$(free_port)
node "$here/web-browser/issuer.mjs" serve "$work/issuer.pem" "$issuer_port" > "$work/issuer.log" 2>&1 &
pids+=("$!")
token_of() { node "$here/web-browser/issuer.mjs" token "$work/issuer.pem" "$issuer_port" "$1" "$1@shop.test"; }
for _ in $(seq 1 30); do [[ -f "$work/issuer.pem" ]] && curl -fsS -o /dev/null "http://127.0.0.1:$issuer_port/jwks" 2> /dev/null && break; sleep 1; done
admin="$(token_of admin)"
reader="$(token_of reader)"

api_port=$(free_port)
api="http://127.0.0.1:$api_port"
# The profile local-idp of a generated application: tokens of an outside identity provider, and the first
# administrator invited by the address.
PORT="$api_port" DB_URL="jdbc:postgresql://127.0.0.1:$db_port/shop" DB_PASSWORD=shop \
  Authentication__Authority="http://127.0.0.1:$issuer_port" Authentication__Audience=shop \
  Tenants__Bootstrap__Id=0198a000-0000-7000-8000-000000000001 Tenants__Bootstrap__Name=Shop \
  Tenants__Bootstrap__AdministratorEmail=admin@shop.test \
  java -jar build/libs/app.jar --spring.profiles.active=local-idp > "$work/host.log" 2>&1 &
host_pid=$!
pids+=("$host_pid")
for _ in $(seq 1 180); do
  curl -fsS -o /dev/null "$api/health/ready" 2> /dev/null && break
  kill -0 "$host_pid" 2> /dev/null || break
  sleep 1
done
curl -fsS -o /dev/null "$api/health/ready" 2> /dev/null || { tail -n 40 "$work/host.log"; echo "The host did not become ready."; exit 1; }

call() { # token method path [body]: the answer is in $work/answer; anything but 2xx stops the check
  local status
  status=$(curl -sS -o "$work/answer" -w '%{http_code}' -X "$2" -H "Authorization: Bearer $1" -H 'Content-Type: application/json' ${4:+--data "$4"} "$api$3" || true) # no answer at all is 000, and is reported below
  [[ "$status" == 2* ]] || { tail -n 20 "$work/host.log"; echo "$2 $3: $status $(head -c 400 "$work/answer")"; exit 1; }
}
answer() { jq -r "$1" "$work/answer"; }
# The administrator signs in (the invitation of the start is bound), invites a reader with a role that reads, and both are members of the department Sales.
call "$admin" GET /api/v1/me/access
call "$admin" GET '/api/v1/users?limit=50'
admin_id=$(answer '.items[] | select(.email == "admin@shop.test") | .id')
call "$admin" POST /api/v1/roles '{"name":"Reader","description":"Reads the work"}'
role=$(answer .id)
call "$admin" POST "/api/v1/roles/$role/grants" '{"permissions":["Work.Priorities.Read","Work.Projects.Read","Work.Activities.Read","Work.Dossiers.Read"]}'
call "$admin" POST /api/v1/users "{\"email\":\"reader@shop.test\",\"displayName\":\"Reader\",\"roleIds\":[\"$role\"]}"
reader_id=$(answer .id)
call "$reader" GET /api/v1/me/access
call "$admin" POST /api/v1/departments '{"name":"Sales","code":"SAL"}'
department=$(answer .id)
call "$admin" PUT "/api/v1/departments/$department/members/$admin_id"
call "$admin" PUT "/api/v1/departments/$department/members/$reader_id"

web_port=$(free_port)
web="http://127.0.0.1:$web_port"
(cd web && EOLENT_API_URL="$api" exec node_modules/.bin/vite preview --host 127.0.0.1 --port "$web_port" --strictPort) > "$work/vite.log" 2>&1 &
pids+=("$!")
for _ in $(seq 1 60); do curl -fsS -o /dev/null "$web/" 2> /dev/null && break; sleep 1; done

echo "4. The browser."
cd "$here/web-browser"
npm ci --no-audit --no-fund > "$work/playwright.log" 2>&1 || { tail -n 20 "$work/playwright.log"; exit 1; }
[[ -n "${EOLENT_BROWSER_SKIP_INSTALL:-}" ]] || npx playwright install --with-deps chromium > "$work/playwright.log" 2>&1 || { tail -n 20 "$work/playwright.log"; exit 1; }
ADMIN_TOKEN="$admin" READER_TOKEN="$reader" WEB_URL="$web" PLAYWRIGHT_OUTPUT="$work/results" npx playwright test --config screens.config.ts \
  || { grep -E "WARN|ERROR|Exception" "$work/host.log" | tail -n 20; exit 1; }
echo "The generated screens work in a browser."
