#!/usr/bin/env bash
# Runs each bash test in tests/kotlin-suite.txt against the Kotlin engine.
# Usage: <bash> tests/kotlin-suite.sh
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
failed=0
unset GITHUB_STEP_SUMMARY # each run would add its own table

names="$(sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e '/^#/d' -e '/^$/d' "$ROOT/tests/kotlin-suite.txt")" || exit 1
[ -n "$names" ] || { echo "kotlin-suite: tests/kotlin-suite.txt lists no test" >&2; exit 1; }
"$ROOT/gradlew" -q -p "$ROOT" installDist || exit 1

while IFS= read -r name; do
  results="$(DISPATCH_IMPL=kotlin "$BASH" "$ROOT/tests/run.sh" "^$name\$" < /dev/null)"; code="$?"
  printf '%s\n' "$results"
  # The suite passes if its filter selects nothing, so this also looks for the result of the test.
  if [ "$code" != 0 ] || ! grep -F "ok   $name (" <<< "$results" > /dev/null; then
    echo "kotlin-suite: $name failed or is not a test" >&2; failed=1
  fi
done <<< "$names"

twice="$(sort <<< "$names" | uniq -d | tr '\n' ' ')"
[ -z "$twice" ] || { echo "kotlin-suite: listed twice: $twice" >&2; failed=1; }
exit "$failed"
