# Sourced by CI steps that build a generated application's images. The Docker build downloads from Maven Central (and
# npm) without the runner's Gradle cache, and Central now and then answers 429 Too Many Requests. Gradle's cache mount
# keeps what an attempt downloaded, so the next one asks for less.
#   retry <command> [argument...]
# Three attempts, EOLENT_RETRY_DELAY seconds (default 60) before the second and three times that before the third.
retry() {
  local attempt delay=${EOLENT_RETRY_DELAY:-60}
  for attempt in 1 2; do
    "$@" && return 0
    echo "attempt $attempt of 3 failed, the next one in $delay s: $*" >&2
    sleep "$delay"
    delay=$((delay * 3))
  done
  echo "attempt 3 of 3: $*" >&2
  "$@"
}
