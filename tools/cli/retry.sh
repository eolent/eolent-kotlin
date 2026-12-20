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

# Docker Hub now and then answers a pull with a 502 or a timeout. A pull that exits non-zero is tried up to 3 times, 10 s
# before the second attempt and 30 s before the third (retry's delay of 10 s, three times that for the third). The wrapper
# does not tell a 502 from a missing tag, so an image that cannot be pulled costs about 40 s more before it fails.
#   pull_image <image>
# `docker run`, `docker compose up` and `docker build` then find the image locally and pull nothing themselves.
pull_image() {
  EOLENT_RETRY_DELAY=10 retry docker pull "$1"
}

# pull_dockerfile_images <Dockerfile>: pull_image of each FROM image of the file, before a `docker build` of it. A stage
# that names an earlier stage of the same file, `scratch`, and an image that is an ARG (its value is not known here) are
# skipped; the build pulls those itself, once, as before.
pull_dockerfile_images() {
  local image images
  images=$(awk '
    toupper($1) == "FROM" {
      i = 2
      while ($i ~ /^--/) i++
      image = $i
      if (image != "scratch" && image !~ /\$/ && !(tolower(image) in stage)) print image
      if (toupper($(i + 1)) == "AS") stage[tolower($(i + 2))] = 1
    }' "$1") || return 1
  while IFS= read -r image; do
    [ -z "$image" ] || pull_image "$image"
  done <<< "$images"
}

# pull_compose_images [docker compose arguments]: pull_image of each image of the services that have no `build:` section
# (a built service's image is made by the build, not pulled), before `docker compose up`. The arguments are those that
# choose the project and the profiles (--env-file .env, -f file), as `docker compose` takes them before `config`.
pull_compose_images() {
  local config image images
  config=$(docker compose "$@" config --format json) || return 1
  images=$(jq -r '.services[] | select(has("build") | not) | .image // empty' <<< "$config" | sort -u) || return 1
  while IFS= read -r image; do
    [ -z "$image" ] || pull_image "$image"
  done <<< "$images"
}
