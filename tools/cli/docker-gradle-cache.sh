#!/usr/bin/env bash
# Keeps the Gradle dependency cache of a generated application's Docker build between CI runs.
#   tools/cli/docker-gradle-cache.sh restore <folder>   put what the folder holds into the build's cache mount
#   tools/cli/docker-gradle-cache.sh save <folder>      write what the cache mount holds into the folder
# The application's Dockerfile builds with `RUN --mount=type=cache,target=/root/.gradle`. On a fresh runner that mount
# is empty, so every build downloads all its dependencies from Maven Central and the plugin portal, which now and then
# answer 429 Too Many Requests. CI keeps <folder> with actions/cache (restore before the check, save after it), so a
# build after the first one downloads little or nothing. Only caches/modules-2 is kept: the downloaded dependencies.
# The same cache id (the target path) as the application's Dockerfile, on the runner's own builder.
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/retry.sh"
mode=${1:?restore or save}
folder=${2:?the folder that holds the cache}
mkdir -p "$folder"
folder=$(cd "$folder" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

case "$mode" in
  restore)
    if [[ ! -d "$folder/modules-2" ]]; then
      echo "No saved Gradle cache in $folder: the Docker build starts with an empty one."
      exit 0
    fi
    cat > "$work/Dockerfile" <<'D'
FROM busybox
ARG STAMP
RUN --mount=type=cache,target=/root/.gradle \
    --mount=type=bind,source=.,target=/seed \
    echo "$STAMP" > /dev/null && mkdir -p /root/.gradle/caches && cp -a /seed/modules-2 /root/.gradle/caches/
D
    pull_dockerfile_images "$work/Dockerfile"
    # No --no-cache: it would also start the cache mount empty. The stamp makes the copy run again.
    docker buildx build --progress=plain --build-arg "STAMP=$(date +%s%N)" -f "$work/Dockerfile" "$folder"
    echo "Restored $(du -sh "$folder/modules-2" | cut -f1) of Gradle dependencies into the Docker build's cache."
    ;;
  save)
    # The stamp makes the copy run again: a layer that depends on nothing would be reused, and with it an old dump (and no
    # --no-cache, which would also start the cache mount empty).
    cat > "$work/Dockerfile" <<'D'
FROM busybox AS dump
ARG STAMP
RUN --mount=type=cache,target=/root/.gradle \
    echo "$STAMP" > /dev/null && mkdir -p /out && \
    if [ -d /root/.gradle/caches/modules-2 ]; then cp -a /root/.gradle/caches/modules-2 /out/; fi
FROM scratch
COPY --from=dump /out /
D
    pull_dockerfile_images "$work/Dockerfile"
    rm -rf "$folder/modules-2"
    docker buildx build --progress=plain --build-arg "STAMP=$(date +%s%N)" -f "$work/Dockerfile" \
      --output "type=local,dest=$folder" "$work"
    if [[ -d "$folder/modules-2" ]]; then
      echo "Saved $(du -sh "$folder/modules-2" | cut -f1) of Gradle dependencies from the Docker build's cache."
    else
      echo "The Docker build's cache holds no dependencies: nothing saved."
    fi
    ;;
  *)
    echo "usage: $0 restore|save <folder>" >&2
    exit 2
    ;;
esac
