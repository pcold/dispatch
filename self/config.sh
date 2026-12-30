# shellcheck shell=bash disable=SC2016,SC2034
# Runs the tickets of this repository. The clone that contains this file is the engine and the source of the worktrees.
LINEAR_TEAM="SCA"
GH_REPO="pcold/dispatch"
REPO_DIR="$(dirname "$CONFIG_DIR")"
DISPATCH_HOME="$HOME/dispatch-self"
WORKTREE_ROOT="$DISPATCH_HOME/worktrees"
PROMPT_FILE="$CONFIG_DIR/prompt.md"
GATES='git ls-files -z "*.sh" "tests/stubs/*" | xargs -0 shellcheck && bash tests/run.sh'
LOCAL_REVIEW=".github/workflows/claude-review.yml"

BRANCH_PREFIX="disp"
MAX_JOBS=3      # "Blocked by:" lines, not this number, keep tickets that change the same files apart
JOB_BUDGET=7200 # a session here can need more than an hour, most of it for tests and reviews
SLOT_DIR="$HOME/.dispatch-slots"
MACHINE_MAX_JOBS=6
