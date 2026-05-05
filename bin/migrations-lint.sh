#!/usr/bin/env bash
# Lint the resources/migrations directory.
#
# Checks:
#   1. File naming follows NNN-kebab-name.{up,down}.sql
#   2. Each up.sql has a matching down.sql with the same prefix+name
#   3. Numeric IDs are dense (no gaps starting at 001)
#   4. Each up.sql contains at least one CREATE, ALTER, or DO statement
#   5. Each down.sql contains at least one DROP, ALTER, or DO statement
#
# Exits non-zero on any failure. Outputs a single status line per
# migration plus a summary at the end. No external dependencies.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MIG_DIR="$REPO_ROOT/resources/migrations"

if [[ ! -d "$MIG_DIR" ]]; then
    echo "FAIL: migrations directory missing: $MIG_DIR" >&2
    exit 1
fi

cd "$MIG_DIR"

errors=0
warn() { echo "WARN: $*" >&2; }
fail() { echo "FAIL: $*" >&2; errors=$((errors + 1)); }
ok()   { echo "OK:   $*"; }

# 1. naming + 2. pairing
shopt -s nullglob
ups=( *.up.sql )
downs=( *.down.sql )

if (( ${#ups[@]} == 0 )); then
    fail "no *.up.sql files found"
    exit 1
fi

# Build sorted list of prefixes from up files
prefixes=()
for f in "${ups[@]}"; do
    if [[ ! "$f" =~ ^([0-9]{3})-([a-z0-9-]+)\.up\.sql$ ]]; then
        fail "bad up.sql name: $f"
        continue
    fi
    prefix="${BASH_REMATCH[1]}"
    name="${BASH_REMATCH[2]}"
    pair="$prefix-$name.down.sql"

    if [[ ! -f "$pair" ]]; then
        fail "missing down pair: $pair"
        continue
    fi

    if ! grep -qiE '\b(CREATE|ALTER|DO)\b' "$f"; then
        fail "$f has no CREATE, ALTER, or DO statement"
        continue
    fi

    if ! grep -qiE '\b(DROP|ALTER|DO)\b' "$pair"; then
        fail "$pair has no DROP/ALTER/DO statement"
        continue
    fi

    prefixes+=("$prefix")
    ok "$f <-> $pair"
done

# Orphaned down files
for f in "${downs[@]}"; do
    if [[ ! "$f" =~ ^([0-9]{3})-([a-z0-9-]+)\.down\.sql$ ]]; then
        fail "bad down.sql name: $f"
        continue
    fi
    prefix="${BASH_REMATCH[1]}"
    name="${BASH_REMATCH[2]}"
    if [[ ! -f "$prefix-$name.up.sql" ]]; then
        fail "orphan down file (no matching up): $f"
    fi
done

# 3. dense IDs starting at 001
sorted_unique=$(printf '%s\n' "${prefixes[@]}" | sort -u)
i=1
while IFS= read -r p; do
    expected=$(printf '%03d' "$i")
    if [[ "$p" != "$expected" ]]; then
        fail "non-dense IDs: expected $expected, got $p"
    fi
    i=$((i + 1))
done <<< "$sorted_unique"

if (( errors > 0 )); then
    echo
    echo "FAILED: $errors issue(s)" >&2
    exit 1
fi

count=$(printf '%s\n' "${prefixes[@]}" | sort -u | wc -l | tr -d ' ')
echo
echo "PASSED: $count migration pair(s)"
