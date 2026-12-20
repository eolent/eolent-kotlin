#!/usr/bin/env bash
# The pin-on-main check (docs/plans/coupled-pr-ci.md of the hub, sections 4.1 and 6): for each ref file that a pull request changed, is the pinned commit an ancestor of the sibling's default branch?
# It only reports: a warning annotation when it is not (the sibling pull request is not merged yet, or was squashed away), and it always exits 0, so it never turns a run red.
# Usage: tools/cli/check-pin-on-main.sh <base commit of the pull request> [head commit, default HEAD]
#        tools/cli/check-pin-on-main.sh --self-test    (runs the check against temporary local repositories; CI runs it on every pull request)
# EOLENT_REMOTE_BASE overrides https://github.com/eolent (the self-test points it at local repositories).
set -uo pipefail

# The ref files of this repository and the sibling repository each one pins.
REF_FILES="dotnet-ref.txt react-ref.txt hub-ref.txt"
sibling_of() { case "$1" in dotnet-ref.txt) echo eolent-dotnet ;; react-ref.txt) echo eolent-react ;; hub-ref.txt) echo eolent ;; esac; }

# check <repository root> <base> <head>: prints "ok <file>" or "warning <file>" per changed ref file.
check() {
  local root="$1" base="$2" head="$3" file sibling ref url work main url_base
  url_base="${EOLENT_REMOTE_BASE:-https://github.com/eolent}"
  for file in $REF_FILES; do
    git -C "$root" diff --quiet "$base" "$head" -- "$file" && continue
    sibling=$(sibling_of "$file")
    ref=$(git -C "$root" show "$head:$file" 2>/dev/null | tr -d '[:space:]')
    if [[ ! "$ref" =~ ^[0-9a-f]{40}$ ]]; then
      echo "warning $file"; echo "::warning file=$file::$file does not hold a 40 character commit."; continue
    fi
    url="$url_base/$sibling.git"
    work=$(mktemp -d)
    git init -q "$work"
    # The default branch without a depth limit, then the pinned commit itself (it may be on a branch only).
    if ! git -C "$work" fetch -q --no-tags "$url" HEAD 2>/dev/null; then
      echo "warning $file"; echo "::warning file=$file::Could not fetch the default branch of eolent/$sibling, so the pin in $file could not be checked."; rm -rf "$work"; continue
    fi
    main=$(git -C "$work" rev-parse FETCH_HEAD)
    git -C "$work" cat-file -e "$ref^{commit}" 2>/dev/null || git -C "$work" fetch -q --no-tags "$url" "$ref" 2>/dev/null
    if git -C "$work" cat-file -e "$ref^{commit}" 2>/dev/null && git -C "$work" merge-base --is-ancestor "$ref" "$main"; then
      echo "ok $file"
    else
      echo "warning $file"
      echo "::warning file=$file::The commit pinned in $file ($ref) is not on the default branch of eolent/$sibling: the sibling pull request is not merged yet, or it was squash-merged. Merge the sibling first (with a merge commit), or move the pin to the merged commit before merging this pull request."
    fi
    rm -rf "$work"
  done
}

if [[ "${1:-}" == "--self-test" ]]; then
  failed=0
  self="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"
  dir="$(mktemp -d)"
  trap 'rm -rf "$dir"' EXIT
  export GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.test GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.test
  export EOLENT_REMOTE_BASE="$dir/remote"
  mkdir -p "$dir/remote"
  # Siblings with main (a, b) and a side branch (a, s) that is not merged; the same shape for all three.
  for name in eolent-dotnet eolent-react eolent; do
    sib="$dir/remote/$name.git"
    git init -q -b main "$sib"
    git -C "$sib" commit -q --allow-empty -m a; a=$(git -C "$sib" rev-parse HEAD)
    git -C "$sib" commit -q --allow-empty -m b; b=$(git -C "$sib" rev-parse HEAD)
    git -C "$sib" checkout -q -b side "$a"
    git -C "$sib" commit -q --allow-empty -m s; s=$(git -C "$sib" rev-parse HEAD)
    git -C "$sib" checkout -q main
    eval "a_$(echo "$name" | tr -- '-' '_')=$a b_$(echo "$name" | tr -- '-' '_')=$b s_$(echo "$name" | tr -- '-' '_')=$s"
  done
  # The repository under test: the base pins a in every ref file.
  repo="$dir/repo"
  git init -q -b main "$repo"
  echo "$a_eolent_dotnet" > "$repo/dotnet-ref.txt"
  echo "$a_eolent_react" > "$repo/react-ref.txt"
  echo "$a_eolent" > "$repo/hub-ref.txt"
  git -C "$repo" add -A; git -C "$repo" commit -q -m base; base=$(git -C "$repo" rev-parse HEAD)
  expect() { # expect <name> <want: ok|warning|none> <ref file> <ref file content>
    local out
    git -C "$repo" checkout -q "$base"
    printf '%s\n' "$4" > "$repo/$3"
    git -C "$repo" commit -q -a --allow-empty -m "case $1"
    out=$(check "$repo" "$base" HEAD 2>&1 | grep -E '^(ok|warning) ' | sed 's/ .*//' | sort -u | tr '\n' ' ')
    out="${out% }"; [[ -n "$out" ]] || out=none
    if [[ "$out" != "$2" ]]; then echo "FAIL: case '$1' gave '$out', expected '$2'." >&2; failed=1; fi
  }
  expect "dotnet pin on main" ok dotnet-ref.txt "$b_eolent_dotnet"
  expect "react pin on main" ok react-ref.txt "$b_eolent_react"
  expect "hub pin on main" ok hub-ref.txt "$b_eolent"
  expect "pin on main, older commit" none react-ref.txt "$a_eolent_react"
  expect "dotnet pin on an unmerged branch" warning dotnet-ref.txt "$s_eolent_dotnet"
  expect "react pin on an unmerged branch" warning react-ref.txt "$s_eolent_react"
  expect "hub pin on an unmerged branch" warning hub-ref.txt "$s_eolent"
  # A pin of one sibling is checked against that sibling, not another one.
  expect "react pin names a commit of the hub only" warning react-ref.txt "$s_eolent"
  expect "pin that does not exist" warning react-ref.txt "$(printf '0%.0s' {1..40})"
  expect "not a commit" warning dotnet-ref.txt "main"
  # A pull request that changes no ref file reports nothing; an unreachable sibling is a warning, not a failure.
  git -C "$repo" checkout -q "$base"; git -C "$repo" commit -q --allow-empty -m other
  [[ -z "$(check "$repo" "$base" HEAD)" ]] || { echo "FAIL: no ref file changed, but something was reported." >&2; failed=1; }
  EOLENT_REMOTE_BASE="$dir/nowhere" expect "sibling unreachable" warning react-ref.txt "$b_eolent_react"
  # The script exits 0 whatever it found.
  git -C "$repo" checkout -q "$base"; echo "$s_eolent_react" > "$repo/react-ref.txt"; git -C "$repo" commit -q -a -m warn
  ( cd "$repo" && bash "$self" "$base" HEAD >/dev/null 2>&1 ) || { echo "FAIL: the script exited non-zero over a warning." >&2; failed=1; }
  [[ "$failed" == 0 ]] && echo "The pin-on-main check behaves as written."
  exit "$failed"
fi

[[ $# -ge 1 ]] || { echo "Usage: tools/cli/check-pin-on-main.sh <base commit> [head commit]" >&2; exit 0; }
check "$(git rev-parse --show-toplevel)" "$1" "${2:-HEAD}"
exit 0
