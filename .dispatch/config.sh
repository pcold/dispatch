# shellcheck shell=bash disable=SC2016,SC2034
# Runs the tickets of this repository. The clone in REPO_DIR is also the engine.
LINEAR_TEAM="SCA"
GH_REPO="pcold/dispatch"
PROMPT_FILE="$REPO_DIR/.dispatch/prompt.md"
GATES='git ls-files -z "*.sh" "tests/stubs/*" | xargs -0 shellcheck && bash tests/run.sh'
LOCAL_REVIEW=".github/workflows/claude-review.yml"

BRANCH_PREFIX="disp"
MAX_JOBS=3      # "Blocked by:" lines, not this number, keep tickets that change the same files apart
JOB_BUDGET=7200 # a session here can need more than an hour, most of it for tests and reviews
SLOT_DIR="$HOME/.dispatch-slots"
MACHINE_MAX_JOBS=6
