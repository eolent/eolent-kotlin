#!/usr/bin/env bash
# Self-test of tools/cli/retry.sh: a fake `docker` (and `sleep`) on the PATH, no real Docker and no waiting.
#   tools/cli/check-retry.sh
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/bin"
cat > "$work/bin/docker" <<'D'
#!/usr/bin/env bash
# The first $FAKE_FAILURES calls of `docker pull` fail; every call is logged.
echo "docker $*" >> "$FAKE_LOG"
if [[ "$1" == compose ]]; then
  [[ -z "${FAKE_COMPOSE_FAIL:-}" ]] || exit 1
  echo '{"services":{"db":{"image":"postgres:18"},"host":{"image":"app-host:local","build":{"context":".."}},"proxy":{"image":"caddy:2-alpine"},"x":{"build":{"context":"."}}}}'
  exit 0
fi
[[ "$1" == pull ]] || exit 0
n=$(grep -c '^docker pull ' "$FAKE_LOG")
[[ "$n" -gt "${FAKE_FAILURES:-0}" ]]
D
cat > "$work/bin/sleep" <<'D'
#!/usr/bin/env bash
echo "sleep $*" >> "$FAKE_LOG"
D
chmod +x "$work/bin/docker" "$work/bin/sleep"
export PATH="$work/bin:$PATH" FAKE_LOG="$work/log"
. "$here/retry.sh"

fail() { echo "FAIL  $*"; cat "$FAKE_LOG"; exit 1; }
count() { grep -c "^$1" "$FAKE_LOG" || true; }

# Two failures, then success: three pulls, waits of 10 s and 30 s.
: > "$FAKE_LOG"; FAKE_FAILURES=2 pull_image alpha:1 2> /dev/null || fail "pull_image gave up after two failures"
[[ "$(count 'docker pull alpha:1')" == 3 ]] || fail "expected three pulls"
[[ "$(grep '^sleep' "$FAKE_LOG" | tr '\n' ' ')" == "sleep 10 sleep 30 " ]] || fail "expected waits of 10 s and 30 s"
echo "ok    two failures, then success: 3 pulls, 10 s and 30 s apart"

# Success at once: one pull, no wait.
: > "$FAKE_LOG"; FAKE_FAILURES=0 pull_image alpha:1
[[ "$(count 'docker pull')" == 1 && "$(count sleep)" == 0 ]] || fail "expected one pull and no wait"
echo "ok    success at once: 1 pull, no wait"

# Always failing: three attempts, then the failure.
: > "$FAKE_LOG"; if FAKE_FAILURES=99 pull_image alpha:1 2> /dev/null; then fail "pull_image passed an image that cannot be pulled"; fi
[[ "$(count 'docker pull')" == 3 ]] || fail "expected three attempts before the failure"
echo "ok    always failing: 3 attempts, then the failure"

# FROM images: stages that name an earlier stage, scratch, ARG images and options are handled.
cat > "$work/Dockerfile" <<'D'
ARG BASE=x
FROM --platform=linux/amd64 node:22 AS build
FROM build AS test
FROM scratch
FROM ${BASE}
from caddy:2-alpine as serve
COPY --from=build /a /b
FROM serve
D
: > "$FAKE_LOG"; pull_dockerfile_images "$work/Dockerfile"
[[ "$(grep '^docker pull' "$FAKE_LOG" | tr '\n' ' ')" == "docker pull node:22 docker pull caddy:2-alpine " ]] || fail "wrong FROM images pulled"
echo "ok    FROM images: node:22 and caddy:2-alpine only"

# Compose services: only those without a build section are pulled (a built image is made, not pulled).
: > "$FAKE_LOG"; pull_compose_images --env-file .env
[[ "$(grep '^docker pull' "$FAKE_LOG" | tr '\n' ' ')" == "docker pull caddy:2-alpine docker pull postgres:18 " ]] || fail "wrong compose images pulled"
echo "ok    compose images: caddy:2-alpine and postgres:18 only"

# A compose file that cannot be read stops the function: no silent "nothing to pull".
: > "$FAKE_LOG"; if (set +o pipefail; FAKE_COMPOSE_FAIL=1 pull_compose_images --env-file .env 2> /dev/null); then fail "pull_compose_images passed a compose file that cannot be read"; fi
echo "ok    compose config failure: the function fails, with pipefail off too"
