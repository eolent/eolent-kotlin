#!/usr/bin/env bash
# The browser check of the web project of an application made with `eolent new` (CI job "web project (generated
# application)"):
#   tools/cli/check-web-browser.sh <application folder> [<staging repository>]
# The application has a web project made with `eolent web add --auth own`, installed and synced, and the module
# TimeTracking with Project and Ticket and their screens. It starts PostgreSQL in Docker, the host with the dev profile
# (its own tokens, the seeded tenant and administrator) on port 8081, and the web project's Vite development server on
# port 5173 (which passes /api to the host), then runs the Playwright tests of tools/cli/web-browser against them.
# EOLENT_BROWSER_RESULTS=<folder> keeps the logs (the token redacted) and Playwright's screenshots of a failure there
# (not its traces, which hold the token).
set -euo pipefail
app=$(cd "$1" && pwd)
repository=()
[[ -z "${2:-}" ]] || repository=("-Peolent.repository=$(cd "$2" && pwd)")
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
work=$(mktemp -d)
pg="eolent-web-browser-pg-$$"
hostpid=""
webpid=""
cleanup() {
  local status=$?
  for pid in "$hostpid" "$webpid"; do
    if [[ -n "$pid" ]]; then pkill -P "$pid" 2> /dev/null || true; kill "$pid" 2> /dev/null || true; fi
  done
  if [[ "$status" != 0 ]]; then
    # The log is printed and kept: not the administrator's token.
    sed 's/^\(DEV TOKEN [^ ]*: \).*/\1<redacted>/' "$work/host.log" > "$work/host.redacted" 2> /dev/null && mv "$work/host.redacted" "$work/host.log" || true
    { echo "--- the host's log"; tail -n 60 "$work/host.log"; echo "--- the web server's log"; tail -n 30 "$work/web.log"; } >&2 2> /dev/null || true
    if [[ -n "${EOLENT_BROWSER_RESULTS:-}" ]]; then
      mkdir -p "$EOLENT_BROWSER_RESULTS"
      cp "$work/host.log" "$work/web.log" "$EOLENT_BROWSER_RESULTS/" 2> /dev/null || true
      # Playwright's traces record the requests with their Authorization header: only the screenshots and the error
      # context are kept (a trace is for a local run, where nothing is uploaded).
      if [[ -d "$work/results" ]]; then
        find "$work/results" -name '*.zip' -delete || true
        cp -R "$work/results/." "$EOLENT_BROWSER_RESULTS/" || true
      fi
    fi
  fi
  docker rm -f "$pg" > /dev/null 2>&1 || true
  rm -rf "$work" || true
}
trap cleanup EXIT

for port in 8081 5173; do
  ! curl -s -o /dev/null --max-time 2 "http://localhost:$port/" || { echo "Something already answers on port $port." >&2; exit 1; }
done

# The application's development database (compose.yaml's settings), on a port of its own.
name=$(jq -r .name "$app/eolent.json" | tr '[:upper:]' '[:lower:]')
. "$here/retry.sh"
pull_image postgres:18
docker run -d --name "$pg" -e POSTGRES_USER="$name" -e POSTGRES_PASSWORD="$name" -e POSTGRES_DB="$name" -p 127.0.0.1::5432 postgres:18 > /dev/null
port=$(docker port "$pg" 5432/tcp | head -n 1 | sed 's/.*://')
for _ in $(seq 1 60); do docker exec "$pg" pg_isready -h 127.0.0.1 -U "$name" -d "$name" > /dev/null 2>&1 && break; sleep 1; done
docker exec "$pg" pg_isready -h 127.0.0.1 -U "$name" -d "$name" > /dev/null || { echo "PostgreSQL did not start." >&2; exit 1; }

cd "$app"
./gradlew --no-daemon -q bootJar -x test "${repository[@]}"
DB_URL="jdbc:postgresql://127.0.0.1:$port/$name" java -jar build/libs/app.jar --spring.profiles.active=dev > "$work/host.log" 2>&1 &
hostpid=$!
for _ in $(seq 1 180); do
  curl -sf -o /dev/null http://localhost:8081/health/ready && break
  kill -0 "$hostpid" 2> /dev/null || { echo "The host exited while starting." >&2; exit 1; }
  sleep 1
done
curl -sf -o /dev/null http://localhost:8081/health/ready || { echo "The host did not get ready on port 8081." >&2; exit 1; }
# The line DevTokens.kt of the application template prints with the dev profile: DEV TOKEN <address>: <token>.
# It can come a moment after the host answers ready, so it is waited for.
line=""
for _ in $(seq 1 30); do
  line=$(grep -m 1 '^DEV TOKEN [^ ]*: ' "$work/host.log" || true)
  [[ -z "$line" ]] || break
  sleep 1
done
[[ -n "$line" ]] || { echo "The host printed no line 'DEV TOKEN <address>: <token>' (src/main/kotlin/.../DevTokens.kt)." >&2; exit 1; }
email=$(sed 's/^DEV TOKEN \([^ ]*\): .*/\1/' <<< "$line")
token=$(sed 's/^DEV TOKEN [^ ]*: //' <<< "$line")
echo "ok    the host is ready on port 8081 (dev profile, PostgreSQL)"

(cd web && exec npm run dev -- --strictPort) > "$work/web.log" 2>&1 &
webpid=$!
for _ in $(seq 1 60); do curl -sf -o /dev/null http://localhost:5173/ && break; sleep 1; done
curl -sf -o /dev/null http://localhost:5173/ || { echo "The web project's development server did not start on port 5173." >&2; exit 1; }
echo "ok    the web project's development server is up on port 5173"

cd "$here/web-browser"
npm ci --no-audit --no-fund > /dev/null
[[ -n "${EOLENT_BROWSER_SKIP_INSTALL:-}" ]] || npx playwright install --with-deps chromium > /dev/null
WEB_URL=http://localhost:5173 DEV_TOKEN="$token" ADMIN_EMAIL="$email" APP_NAME="$(jq -r .name "$app/eolent.json")" PLAYWRIGHT_OUTPUT="$work/results" npx playwright test
