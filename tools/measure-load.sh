#!/usr/bin/env bash
# Time and memory of the load commands over a large old database, each run for real, on PostgreSQL in a container
# (Docker needed; several minutes). Usage, from the repository root: tools/measure-load.sh [invoices]
# A tenth as many customers as invoices; the default is 200000 invoices.
set -euo pipefail

rows="${1:-200000}"
out="$(mktemp)"
trap 'rm -f "$out"' EXIT
EOLENT_MEASURE_ROWS="$rows" EOLENT_MEASURE_OUTPUT="$out" \
    ./gradlew :kernel:eolent-kernel-load:test --tests '*LoadMeasureTest' --rerun -q
cat "$out"
