# shellcheck shell=bash disable=SC2016,SC2034
# Example project config. Copy it into your own repository and change every value.
LINEAR_TEAM="ABC"
GH_REPO="example-owner/example-repo"
REPO_DIR="$HOME/code/example-repo"
DISPATCH_HOME="$HOME/example-dispatch"
WORKTREE_ROOT="$HOME/example-dispatch/worktrees"
PROMPT_FILE="$CONFIG_DIR/prompt.md"
GATES='"$DISPATCH_ENGINE/build-lock.sh" make test'

MAX_JOBS=2
# SLOT_DIR="$HOME/.dispatch-slots" # shares MACHINE_MAX_JOBS slots with the other projects on this machine
# MACHINE_MAX_JOBS=3
MODEL="opus"
# MODE="/poteto-mode"  # skill that every session starts in, "" for none
BUILD_LOCK="/tmp/example-build.lock"
JOB_BUDGET=3600       # seconds that one session attempt may run
PROGRESS_TIMEOUT=2400 # seconds without a new commit
# AUTO_COMPACT_WINDOW=200000 # tokens of context near which a session compacts it, 100000 to 1000000
# MAX_TURNS=300       # no limit if unset
# REVIEW_CAP=3        # fix rounds of a ticket before it is parked
# CI_CAP=10           # pushes of a ticket, which each start CI, before it is parked
# REVIEW_CONTRACT=".github/review-contract.md" # rules for self-reviews
# HIGH_RISK_PATHS="**/migrations/** **/auth/**" # only these can have an interrogate review, with LOCAL_REVIEW=off
# FINDING_LABELS=$'DEFECT\nNEEDS JUSTIFICATION\nNIT' # the last one requires zero findings, also no NITs
# DEFER_NITS=1        # a session may defer a NIT to a follow-up ticket
# RULE_AFTER_DEFECTS=2 # pull requests with a finding of the same category that lead to a ticket for a rule, 0 for never
# RULE_AFTER_NITS=3    # the same for NITs
# PULL_LABEL="dispatch-ready" # queue the Linear issues with this label, needs LINEAR_API_KEY in the environment
# PULL_STATE="Todo"    # and in this state
# PULL_OWNER="agent"   # and with the line "Owner: agent" in the description
# TICKET_TEMPLATE=$'@@TITLE@@\n\nTicket: @@TICKET@@\n\n@@DESCRIPTION@@'
# LOCAL_REVIEW=".github/workflows/claude-review.yml" # the review to run before each push, found by itself if unset
# LOCAL_REVIEW="off"   # needs a reason:
# LOCAL_REVIEW_OFF_REASON="this repository has no AI review"
