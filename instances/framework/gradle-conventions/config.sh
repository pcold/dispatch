# shellcheck shell=bash disable=SC2016,SC2034
LINEAR_TEAM="SCA"
GH_REPO="pcold/gradle-conventions"
REPO_DIR="$HOME/framework-dispatch/repos/gradle-conventions"
DISPATCH_HOME="$HOME/framework-dispatch/gradle-conventions"
WORKTREE_ROOT="$DISPATCH_HOME/worktrees"
PROMPT_FILE="$DISPATCH_HOME/prompt.md"
GATES='"$DISPATCH_ENGINE/build-lock.sh" ./gradlew check'
LOCAL_REVIEW=".github/workflows/claude-review.yml"

BRANCH_PREFIX="disp"
MODEL="opus"
MAX_JOBS=3
# Gates that ran in parallel overloaded the machine, got HTTP 429 from Maven Central and failed tests at random.
BUILD_LOCK="/tmp/uni-gradle.lock"
SLOT_DIR="$HOME/.dispatch-slots"
MACHINE_MAX_JOBS=6
