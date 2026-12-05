#!/bin/bash
# Re-runs EVERY shared-vector generator and fails if the committed vector tree is not what they produce.
#
# Generators are discovered by name (tools/generate_*_vectors.py), never listed, so a new generator is
# checked the day it is added. Phase 4B (P5) found that an earlier verification had run 21 of the then
# 26 generators by hand-maintained list and reported "all 21"; this script exists so that cannot recur.
# tools/generate_test_media.py writes audio fixtures, not vectors, and is deliberately not matched.
#
# Every vector file is either produced by a generator or belongs to one of the HAND_WRITTEN sets
# below: the copy has every other vector file deleted before the generators run, so a set whose
# generator was removed (or never existed) shows up as "Only in" rather than passing unchecked.
#
# Runs in a temporary copy of tools/ and protocol/, so the working tree is never written to.
# Usage: tools/check_vector_generators.sh      (stdlib Python 3 only; no network)
set -euo pipefail

# Sets with no generator, maintained by hand (protocol/README.md rule 6). Adding one is a deliberate act.
HAND_WRITTEN="clock dedup envelope sas session-fsm"

repo="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cp -R "$repo/tools" "$repo/protocol" "$work/"
for set_dir in "$work"/protocol/vectors/*/; do
    set_name="$(basename "$set_dir")"
    case " $HAND_WRITTEN " in
        *" $set_name "*) ;;
        *) rm -f "$set_dir"/* ;;
    esac
done

per_generator_timeout=300
run_bounded() {
    if command -v timeout > /dev/null; then timeout "$per_generator_timeout" "$@"; else "$@"; fi
}

count=0
failed=0
for generator in "$work"/tools/generate_*_vectors.py; do
    count=$((count + 1))
    name="$(basename "$generator")"
    if ! (cd "$work" && run_bounded python3 "tools/$name" > "$work/$name.log" 2>&1); then
        echo "FAILED: $name"
        sed 's/^/    /' "$work/$name.log"
        failed=$((failed + 1))
    fi
done

if [ "$count" -eq 0 ]; then
    echo "no generators found under tools/ — refusing to report success"
    exit 1
fi
if [ "$failed" -ne 0 ]; then
    echo "$failed of $count vector generators failed"
    exit 1
fi
if ! diff -r "$repo/protocol" "$work/protocol"; then
    echo "the vector tree is not what its $count generators produce: edit the generator, never the JSON"
    exit 1
fi
echo "all $count vector generators ran; protocol/ reproduced byte-for-byte"
