#!/usr/bin/env bash
# Fails if anything the build pulls from outside is referenced by a name that
# can change underneath us. See docs/ARCHITECTURE.md section 10.
#
# Checked:
#   - GitHub Actions `uses:` must be pinned to a 40-character commit SHA.
#   - Compose `image:` must be pinned by sha256 digest, unless the image is
#     built in this repository (name starts with "homeshield/").
#   - Dockerfile `FROM` and `COPY --from=` must be pinned by sha256 digest,
#     unless they name `scratch` or an earlier build stage.
#
# Usage: check-pins.sh [directory]   (defaults to the repository root)
set -euo pipefail

root="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
fail=0

report() {
  # path to show, line number, message
  printf '%s:%s: %s\n' "$1" "$2" "$3"
  fail=1
}

find_files() {
  find "$root" \
    \( -name .git -o -name node_modules -o -name build -o -name .gradle \) -prune \
    -o -type f \( "$@" \) -print | sort
}

sha_re='@[0-9a-f]{40}$'
digest_re='@sha256:[0-9a-f]{64}$'

check_workflow() {
  local file="$1" shown="${1#"$root"/}" line n=0 ref
  while IFS= read -r line || [[ -n "$line" ]]; do
    n=$((n + 1))
    if [[ "$line" =~ ^[[:space:]]*-?[[:space:]]*uses:[[:space:]]*[\'\"]?([^\'\"[:space:]#]+) ]]; then
      ref="${BASH_REMATCH[1]}"
      if [[ "$ref" == ./* ]]; then
        continue
      elif [[ "$ref" == docker://* ]]; then
        [[ "$ref" =~ $digest_re ]] || report "$shown" "$n" "container action not pinned by digest: $ref"
      else
        [[ "$ref" =~ $sha_re ]] || report "$shown" "$n" "action not pinned to a commit SHA: $ref"
      fi
    fi
  done <"$file"
}

check_compose() {
  local file="$1" shown="${1#"$root"/}" line n=0 ref
  while IFS= read -r line || [[ -n "$line" ]]; do
    n=$((n + 1))
    if [[ "$line" =~ ^[[:space:]]*image:[[:space:]]*[\'\"]?([^\'\"[:space:]#]+) ]]; then
      ref="${BASH_REMATCH[1]}"
      [[ "$ref" == homeshield/* ]] && continue
      [[ "$ref" =~ $digest_re ]] || report "$shown" "$n" "image not pinned by digest: $ref"
    fi
  done <"$file"
}

check_dockerfile() {
  local file="$1" shown="${1#"$root"/}" line n=0 ref lower word
  local -a stages=()
  local -a words=()
  is_stage() {
    local s
    for s in "${stages[@]:-}"; do
      [[ -n "$s" && "$s" == "$1" ]] && return 0
    done
    return 1
  }
  while IFS= read -r line || [[ -n "$line" ]]; do
    n=$((n + 1))
    read -r -a words <<<"$line" || true
    [[ "${#words[@]}" -eq 0 ]] && continue
    lower="${words[0],,}"

    if [[ "$lower" == "from" ]]; then
      ref=""
      local i=1
      while [[ "$i" -lt "${#words[@]}" && "${words[$i]}" == --* ]]; do i=$((i + 1)); done
      ref="${words[$i]:-}"
      if [[ -z "$ref" ]]; then
        report "$shown" "$n" "FROM with no image"
      elif [[ "$ref" == *'$'* ]]; then
        report "$shown" "$n" "base image set by a variable, cannot be checked: $ref"
      elif [[ "${ref,,}" != "scratch" ]] && ! is_stage "${ref,,}"; then
        [[ "$ref" =~ $digest_re ]] || report "$shown" "$n" "base image not pinned by digest: $ref"
      fi
      # Record the stage name from "... AS name".
      local j=$((i + 1))
      if [[ "$j" -lt "${#words[@]}" && "${words[$j],,}" == "as" ]]; then
        stages+=("${words[$((j + 1))],,}")
      fi
    elif [[ "$lower" == "copy" || "$lower" == "run" ]]; then
      for word in "${words[@]}"; do
        if [[ "$word" == --from=* ]]; then
          ref="${word#--from=}"
          [[ "$ref" =~ ^[0-9]+$ ]] && continue
          is_stage "${ref,,}" && continue
          [[ "$ref" =~ $digest_re ]] || report "$shown" "$n" "--from image not pinned by digest: $ref"
        fi
      done
    fi
  done <"$file"
}

while IFS= read -r f; do
  check_workflow "$f"
done < <(
  if [[ -d "$root/.github" ]]; then
    find "$root/.github" -type f \( -name '*.yml' -o -name '*.yaml' \) \
      \( -path '*/workflows/*' -o -path '*/actions/*' \) | sort
  fi
)

while IFS= read -r f; do
  check_compose "$f"
done < <(find_files -name 'compose*.yml' -o -name 'compose*.yaml' -o -name 'docker-compose*.yml' -o -name 'docker-compose*.yaml')

while IFS= read -r f; do
  check_dockerfile "$f"
done < <(find_files -name 'Dockerfile' -o -name 'Dockerfile.*' -o -name '*.Dockerfile')

if [[ "$fail" -ne 0 ]]; then
  echo "check-pins: unpinned references found" >&2
  exit 1
fi
echo "check-pins: everything is pinned"
