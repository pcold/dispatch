# shellcheck shell=bash disable=SC2016,SC2034
# Example project config. Copy it to .dispatch/config.sh in your own repository and change every value.
# The engine reads it as data and does not run it. Each line is KEY=value, and a comment needs a line of its own.
LINEAR_TEAM="ABC"
GH_REPO="example-owner/example-repo"
PROMPT_FILE="$REPO_DIR/.dispatch/prompt.md"
GATES='"$DISPATCH_ENGINE/build-lock.sh" make test'
# Or ".github/workflows/claude-review.yml", to run the review of the CI before each push.
LOCAL_REVIEW=""

MAX_JOBS=2
# Shares MACHINE_MAX_JOBS slots with the other projects on this machine.
#SLOT_DIR="$HOME/.dispatch-slots"
#MACHINE_MAX_JOBS=3
MODEL="opus"
# Skill that every session starts in, "" for none.
#MODE="/poteto-mode"
BUILD_LOCK="/tmp/example-build.lock"
# Seconds that one session attempt may run.
JOB_BUDGET=3600
# Seconds without a new commit.
PROGRESS_TIMEOUT=2400
# Tokens of context near which a session compacts it, 100000 to 1000000.
#AUTO_COMPACT_WINDOW=200000
# No limit if unset.
#MAX_TURNS=300
# Reviews of a ticket in total, local ones and those of the CI, before it is parked.
#REVIEW_CAP=5
# Pushes of a ticket, which each start CI, before it is parked.
#CI_CAP=10
# Rules for self-reviews.
#REVIEW_CONTRACT=".github/review-contract.md"
# Only these can have an interrogate review, without LOCAL_REVIEW.
#HIGH_RISK_PATHS="**/migrations/** **/auth/**"
# The last one requires zero findings, also no NITs.
#FINDING_LABELS="DEFECT\nNEEDS JUSTIFICATION\nNIT"
# A session may defer a NIT to a follow-up ticket.
#DEFER_NITS=1
# Findings of the same category that lead to a ticket for a rule, 0 for never. For NITs, the number of pull requests.
#RULE_AFTER_DEFECTS=3
#RULE_AFTER_NITS=3
# Display name in Linear of the assignee of such a ticket.
#RULE_ASSIGNEE="agent"
# Counts the findings together with the other projects on this machine that have the same directory.
#RULES_DIR="$HOME/.dispatch-rules"
# Queue the Linear issues with this label, in this state and with the line "Owner: agent" in the description. Needs
# LINEAR_API_KEY in the environment.
#PULL_LABEL="dispatch-ready"
#PULL_STATE="Todo"
#PULL_OWNER="agent"
#TICKET_TEMPLATE="@@TITLE@@\n\nTicket: @@TICKET@@\n\n@@DESCRIPTION@@"
