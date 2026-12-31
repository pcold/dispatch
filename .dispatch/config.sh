# shellcheck shell=bash disable=SC2016,SC2034
# Runs the tickets of this repository. The clone in REPO_DIR is also the engine, which reads this file as data.
LINEAR_TEAM="SCA"
GH_REPO="pcold/dispatch"
PROMPT_FILE="$REPO_DIR/.dispatch/prompt.md"
GATES='git ls-files -z "*.sh" "tests/stubs/*" | xargs -0 shellcheck && bash tests/run.sh'
LOCAL_REVIEW=".github/workflows/claude-review.yml"

BRANCH_PREFIX="disp"
# "Blocked by:" lines, not this number, keep tickets that change the same files apart.
MAX_JOBS=3
# A session here can need more than an hour, most of it for tests and reviews.
JOB_BUDGET=7200
SLOT_DIR="$HOME/.dispatch-slots"
MACHINE_MAX_JOBS=6
# Off until the Kotlin cutover (SCA-462), because these tickets would add rules for bash code that the port replaces.
RULE_AFTER_NITS=0
