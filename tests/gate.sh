#!/usr/bin/env bash
# The local gate: always the Kotlin tests, and the bash suite only if the branch or the worktree changes a bash file.
# Usage: <bash> tests/gate.sh
#        <bash> tests/gate.sh bash-changed [base]   # prints true or false; the CI asks this for its bash jobs
set -u
cd "$(dirname "${BASH_SOURCE[0]}")/.." || exit 1
BASH_FILES=('*.sh' transitions.txt 'tests/stubs/*' 'tests/*.graphql' 'example/*') # git pathspecs, in which * also matches a slash

bash_changed() { # [base]; also succeeds if git cannot tell, so that no error skips the bash suite
  local base untracked
  base="$(git merge-base "${1-origin/main}" HEAD)" || return 0
  untracked="$(git ls-files --others --exclude-standard -- "${BASH_FILES[@]}")" || return 0
  [ -z "$untracked" ] || return 0
  ! git diff --quiet "$base" HEAD -- "${BASH_FILES[@]}" || ! git diff --quiet HEAD -- "${BASH_FILES[@]}"
}

case "${1-gate}" in
  gate)
    ./gradlew check && "$BASH" tests/kotlin-suite.sh || exit 1
    bash_changed || { echo "gate: no bash file changed, so the bash suite does not run"; exit 0; }
    git ls-files -z '*.sh' 'tests/stubs/*' | xargs -0 shellcheck && "$BASH" tests/run.sh
    ;;
  bash-changed) shift; if bash_changed "$@"; then echo true; else echo false; fi ;;
  *) echo "usage: tests/gate.sh [bash-changed [base]]" >&2; exit 2 ;;
esac
