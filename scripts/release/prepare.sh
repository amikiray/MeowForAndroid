#!/usr/bin/env bash
# Prepare a release commit for MeowForAndroid:
#   scripts/release/prepare.sh [X.Y.Z[-prerelease]]
#
# Updates `defaultVersionName` and `defaultVersionCode` in build.gradle.kts.
# If no version is given, infers the next version from commits since the last v* tag.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GRADLE_FILE="${REPO_ROOT}/build.gradle.kts"

if [ ! -f "$GRADLE_FILE" ]; then
  echo "error: ${GRADLE_FILE} not found" >&2
  exit 1
fi

current_version=$(awk -F'"' '
  /val defaultVersionName[[:space:]]*=/ {
    if (!found) { print $2; found = 1 }
  }
' "$GRADLE_FILE")
current_code=$(awk '
  /val defaultVersionCode[[:space:]]*=/ {
    if (!found) { gsub(/[^0-9]/, "", $0); print $0; found = 1 }
  }
' "$GRADLE_FILE")

if [ -z "$current_version" ] || [ -z "$current_code" ]; then
  echo "error: could not parse defaultVersionName/defaultVersionCode from build.gradle.kts" >&2
  exit 1
fi

requested="${1:-}"
requested="${requested#v}"

semver_re='^([0-9]+)\.([0-9]+)\.([0-9]+)(-([0-9A-Za-z.-]+))?$'

if [ -n "$requested" ]; then
  new_version="$requested"
else
  if [[ ! "$current_version" =~ $semver_re ]]; then
    echo "error: current version '${current_version}' is not valid SemVer" >&2
    exit 1
  fi
  cur_major="${BASH_REMATCH[1]}"
  cur_minor="${BASH_REMATCH[2]}"
  cur_patch="${BASH_REMATCH[3]}"
  cur_pre="${BASH_REMATCH[5]:-}"

  if [ -n "$cur_pre" ] && ! git -C "$REPO_ROOT" rev-parse -q --verify "refs/tags/v${cur_major}.${cur_minor}.${cur_patch}" >/dev/null 2>&1; then
    # Promote prerelease (e.g. 2.5.12-alpha -> 2.5.12) if stable tag does not exist yet.
    new_version="${cur_major}.${cur_minor}.${cur_patch}"
  else
    last_tag=$(git -C "$REPO_ROOT" describe --tags --abbrev=0 --match 'v*' 2>/dev/null || true)
    range="${last_tag:+${last_tag}..HEAD}"
    subjects=$(git -C "$REPO_ROOT" log --no-merges --pretty='%s' ${range:+"$range"} 2>/dev/null || true)
    if printf '%s\n' "$subjects" | grep -qiE '^(feat|feature)(\([^)]*\))?!?:|breaking change'; then
      new_version="$((10#${cur_major})).$((10#${cur_minor} + 1)).0"
    else
      new_version="$((10#${cur_major})).$((10#${cur_minor})).$((10#${cur_patch} + 1))"
    fi
  fi
fi

if [[ ! "$new_version" =~ $semver_re ]]; then
  echo "error: invalid version '${new_version}' (expected X.Y.Z or X.Y.Z-prerelease)" >&2
  exit 1
fi

new_major="${BASH_REMATCH[1]}"
new_minor="${BASH_REMATCH[2]}"
new_patch="${BASH_REMATCH[3]}"

if [ "$new_version" = "$current_version" ]; then
  echo "error: target version '${new_version}' equals current version" >&2
  exit 1
fi

if git -C "$REPO_ROOT" rev-parse -q --verify "refs/tags/v${new_version}" >/dev/null 2>&1; then
  echo "error: tag v${new_version} already exists" >&2
  exit 1
fi

if [ -n "${VERSION_CODE:-}" ]; then
  if [[ ! "$VERSION_CODE" =~ ^[0-9]+$ ]] || [ "$((10#${VERSION_CODE}))" -lt 1 ] || [ "$((10#${VERSION_CODE}))" -gt 2147483647 ]; then
    echo "error: VERSION_CODE must be an integer in 1..2147483647 (got '${VERSION_CODE}')" >&2
    exit 1
  fi
  new_code="$((10#${VERSION_CODE}))"
else
  new_code=$(( 10#${new_major} * 100000 + 10#${new_minor} * 1000 + 10#${new_patch} ))
  if [ "$new_code" -lt 1 ] || [ "$new_code" -gt 2147483647 ]; then
    echo "error: computed versionCode ${new_code} is out of Android Int range (1..2147483647)" >&2
    exit 1
  fi
  if [ "$new_code" -lt "$((10#${current_code}))" ]; then
    echo "error: computed versionCode ${new_code} is lower than current ${current_code}; pass VERSION_CODE explicitly if intentional" >&2
    exit 1
  fi
fi

python3 - "$GRADLE_FILE" "$new_version" "$new_code" <<'PY'
import re, sys
path, new_ver, new_code = sys.argv[1], sys.argv[2], sys.argv[3]
with open(path, "r", encoding="utf-8") as f:
    text = f.read()

text, n1 = re.subn(
    r'(val defaultVersionName\s*=\s*")[^"]+(")',
    rf'\g<1>{new_ver}\2',
    text,
    count=1,
)
text, n2 = re.subn(
    r'(val defaultVersionCode\s*=\s*)[0-9]+',
    rf'\g<1>{new_code}',
    text,
    count=1,
)
if n1 != 1 or n2 != 1:
    sys.exit(f"error: failed to update build.gradle.kts (name={n1}, code={n2})")

with open(path, "w", encoding="utf-8") as f:
    f.write(text)
PY

echo "Prepared release: ${current_version} (${current_code}) -> ${new_version} (${new_code})"

if [ -n "${GITHUB_OUTPUT:-}" ]; then
  {
    echo "previous=${current_version}"
    echo "version=${new_version}"
    echo "version_code=${new_code}"
  } >> "$GITHUB_OUTPUT"
fi
