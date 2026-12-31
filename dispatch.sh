#!/usr/bin/env bash
# dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>
# Runs queued tickets as headless Claude sessions, one git worktree each. See README.md.
# Must work under macOS bash 3.2 and with BSD tools.
set -u
umask 077
export GIT_TERMINAL_PROMPT=0

ENGINE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

die() { echo "dispatch: $*" >&2; exit 1; }
log() { printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >> "$DISPATCH_HOME/dispatch.log"; }

# A project sets these in .dispatch/config.sh on its default branch, and the machine file sets the others. No key is in
# both lists, so a machine file cannot override what a project sets.
PROJECT_KEYS="LINEAR_TEAM GH_REPO PROMPT_FILE GATES LOCAL_REVIEW BASE_BRANCH BRANCH_PREFIX MAX_JOBS MODEL MODE
  PERMISSION_MODE BUILD_LOCK LOOP_SLEEP STALL_TIMEOUT JOB_BUDGET PROGRESS_TIMEOUT MAX_TURNS MAX_RESUMES NOTIFY_CMD
  REVIEW_CHECKS FINDINGS_GATE FINDING_LABELS DEFER_NITS RULE_AFTER_DEFECTS RULE_AFTER_NITS SLOT_DIR MACHINE_MAX_JOBS
  REVIEW_CAP CI_CAP REVIEW_CONTRACT HIGH_RISK_PATHS AUTO_COMPACT_WINDOW PULL_LABEL PULL_STATE PULL_OWNER TICKET_TEMPLATE"
MACHINE_KEYS="REPO_DIR DISPATCH_HOME WORKTREE_ROOT DISPATCH_WEBHOOK_URL DISPATCH_WEBHOOK_SECRET"

# Both files are data. The engine never runs them, so all that a line can do is set one key of its file.
parse_value() { # <text after "KEY=">; sets value, and fails if the text does not have one of the forms in the README
  local rest="$1" part
  value=""
  case "$rest" in
    \'*\')
      value="${rest#?}" value="${value%?}"
      [[ "$value" != *\'* ]]
      return
      ;;
    \"*\") rest="${rest#?}" rest="${rest%?}" ;;
    *[!A-Za-z0-9_./:@%+,-]*) return 1 ;;
    *) value="$rest"; return ;;
  esac
  while [ -n "$rest" ]; do
    case "$rest" in
      '\n'*) value="$value"$'\n' rest="${rest#??}" ;;
      \\[\\\"\$\`]*) value="$value${rest:1:1}" rest="${rest#??}" ;;
      \$*)
        part="${rest#?}" part="${part%%[!A-Za-z0-9_]*}"
        case "$part" in HOME | REPO_DIR | DISPATCH_HOME) ;; *) return 1 ;; esac
        [ -n "${!part:-}" ] || return 1
        value="$value${!part}" rest="${rest#?"$part"}"
        ;;
      [\\\"\`]*) return 1 ;;
      *) part="${rest%%[\\\"\$\`]*}" value="$value$part" rest="${rest#"$part"}" ;;
    esac
  done
}
load_keys() { # <file name for messages> <its text> <keys that it can set>
  local line key value n=0
  while IFS= read -r line; do
    n=$((n + 1))
    [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
    key="${line%%=*}"
    case "$key" in "$line" | '' | *[!A-Z_]*) die "config: $1 line $n is not KEY=value" ;; esac
    case " ${3//[[:space:]]/ } " in *" $key "*) ;; *) die "config: $1 line $n cannot set $key" ;; esac
    # The message does not have the value, because that can be secret.
    parse_value "${line#*=}" || die "config: $1 line $n: cannot read the value of $key. See \"File format\" in the README"
    printf -v "$key" '%s' "$value"
  done < <(printf '%s\n' "$2")
}
load_config() { # <machine file> <command>
  local key file=.dispatch/config.sh
  # Clear the keys first so that only the two files can set them.
  # shellcheck disable=SC2086
  unset $PROJECT_KEYS REPO_DIR DISPATCH_HOME WORKTREE_ROOT
  # Only the engine uses these. Its sessions and the other commands that it starts, such as a git hook, must not inherit
  # them, and no message may contain them. The machine file can set the last two.
  : "${LINEAR_API_KEY:=}" "${DISPATCH_WEBHOOK_URL:=}" "${DISPATCH_WEBHOOK_SECRET:=}"
  export -n LINEAR_API_KEY DISPATCH_WEBHOOK_URL DISPATCH_WEBHOOK_SECRET
  if [ ! -f "$1" ] || [ ! -r "$1" ]; then die "cannot read the machine file: $1"; fi
  load_keys "$1" "$(cat "$1")" "$MACHINE_KEYS"
  for key in REPO_DIR DISPATCH_HOME WORKTREE_ROOT; do
    [ -n "${!key:-}" ] || die "config: $key is required in $1"
    [[ "${!key}" = /* ]] || die "config: $key must be an absolute path"
  done
  git -C "$REPO_DIR" rev-parse --git-dir > /dev/null 2>&1 || die "config: REPO_DIR is not a git repository"
  LOADED_CONFIG="$DISPATCH_HOME/loaded-config.sh" CONFIG_TEXT=""
  case "$2" in
    install | run | once)
      if ! { git -C "$REPO_DIR" fetch -q origin && git -C "$REPO_DIR" remote set-head origin --auto > /dev/null; }; then
        echo "dispatch: could not update $REPO_DIR, so this uses $file as of its last fetch" >&2
        [ ! -d "$DISPATCH_HOME" ] || log "$2: could not update $REPO_DIR, so this uses $file as of its last fetch"
      fi
      ;;
    # The loop goes on with the config of its start, so a later one must not change or break these commands.
    *) [ ! -f "$LOADED_CONFIG" ] || { CONFIG_TEXT="$(cat "$LOADED_CONFIG")" file="$LOADED_CONFIG"; } ;;
  esac
  [ -n "$CONFIG_TEXT" ] || CONFIG_TEXT="$(git -C "$REPO_DIR" cat-file blob "refs/remotes/origin/HEAD:$file" 2> /dev/null)" ||
    die "config: no $file on the default branch of origin in $REPO_DIR. If it is there now, run install"
  load_keys "$file" "$CONFIG_TEXT" "$PROJECT_KEYS"
  # Without this, bash 3.2 expands the braces of a quoted "$(jq '{q: "f {a, b}"}')", and passes on several broken arguments.
  set +B

  for key in LINEAR_TEAM GH_REPO PROMPT_FILE GATES; do
    [ -n "${!key:-}" ] || die "config: $key is required"
  done
  # An unset key once meant that nobody saw that a project had no local review.
  [ -n "${LOCAL_REVIEW+x}" ] || die 'config: LOCAL_REVIEW is required. Set it to "" to turn the local review off'
  : "${BASE_BRANCH:=main}" "${BRANCH_PREFIX:=dispatch}" "${MAX_JOBS:=1}" "${MODEL:=opus}"
  : "${PERMISSION_MODE:=bypassPermissions}" "${BUILD_LOCK:=}" "${LOOP_SLEEP:=30}"
  : "${STALL_TIMEOUT:=1800}" "${MAX_RESUMES:=2}" "${NOTIFY_CMD:=}"
  : "${JOB_BUDGET:=3600}" "${PROGRESS_TIMEOUT:=2400}" "${MAX_TURNS:=}"
  : "${SLOT_DIR:=}"
  : "${REVIEW_CHECKS:=}" "${FINDINGS_GATE:=}" "${DEFER_NITS:=}" "${FINDING_LABELS:=DEFECT
NEEDS JUSTIFICATION}"
  : "${REVIEW_CAP:=5}" "${CI_CAP:=10}" "${REVIEW_CONTRACT:=.github/review-contract.md}"
  # The default of the shared review in pcold/actions. Without a colon, because an empty value means that no diff is high-risk.
  : "${HIGH_RISK_PATHS=**/migration/** **/migrations/** **/auth/** **/authentication/** **/authorization/** **/crypto/** \
**/security/** **/*.tf .github/actions/** .github/workflows/**}"
  : "${RULE_AFTER_DEFECTS:=2}" "${RULE_AFTER_NITS:=3}"
  : "${PULL_LABEL:=}" "${PULL_STATE:=Todo}" "${PULL_OWNER:=}" "${TICKET_TEMPLATE:=@@TITLE@@

@@DESCRIPTION@@}"
  : "${MODE=/poteto-mode}" # without a colon, because an empty value turns it off
  : "${AUTO_COMPACT_WINDOW=200000}" # the same, but an empty value is an error
  [[ "$AUTO_COMPACT_WINDOW" =~ ^([1-9][0-9]{5}|1000000)$ ]] ||
    die "config: AUTO_COMPACT_WINDOW must be a number of tokens from 100000 to 1000000"
  [[ "$MODE" =~ ^(/[^[:space:]]+)?$ ]] || die "config: MODE must be one slash command without arguments, or empty"
  for key in PROMPT_FILE BUILD_LOCK NOTIFY_CMD FINDINGS_GATE SLOT_DIR; do
    case "${!key}" in /* | '') ;; *) die "config: $key must be an absolute path" ;; esac
  done
  for key in MAX_JOBS LOOP_SLEEP STALL_TIMEOUT JOB_BUDGET PROGRESS_TIMEOUT REVIEW_CAP CI_CAP ${MAX_TURNS:+MAX_TURNS} \
    ${SLOT_DIR:+MACHINE_MAX_JOBS}; do
    [[ "${!key:-}" =~ ^[1-9][0-9]*$ ]] || die "config: $key must be a positive integer"
  done
  for key in RULE_AFTER_DEFECTS RULE_AFTER_NITS; do
    [[ "${!key}" =~ ^(0|[1-9][0-9]*)$ ]] || die "config: $key must be a number"
  done
  [[ "$MAX_RESUMES" =~ ^[0-9]+$ ]] || die "config: MAX_RESUMES must be a number"
  [[ "$LINEAR_TEAM" =~ ^[A-Z][A-Z0-9]*$ ]] || die "config: LINEAR_TEAM must be an uppercase team key"
  [[ "$DEFER_NITS" =~ ^1?$ ]] || die "config: DEFER_NITS must be 1 or empty"
  [[ "$LOCAL_REVIEW" != /* ]] || die "config: LOCAL_REVIEW must be the path of a workflow in the repository"
  [[ "$TICKET_TEMPLATE" = *@@TITLE@@* && "$TICKET_TEMPLATE" = *@@DESCRIPTION@@* ]] ||
    die "config: TICKET_TEMPLATE must contain @@TITLE@@ and @@DESCRIPTION@@"
  [ -z "$FINDINGS_GATE" ] || [ -x "$FINDINGS_GATE" ] || die "config: FINDINGS_GATE is not executable"
  # A prompt in DISPATCH_HOME can only be written after install.
  [ "$2" = install ] || [ -r "$PROMPT_FILE" ] || die "config: cannot read PROMPT_FILE $PROMPT_FILE"

  QUEUE="$DISPATCH_HOME/queue.txt"
  TICKETS="$DISPATCH_HOME/tickets"
  STATE="$DISPATCH_HOME/state"
  LOGS="$DISPATCH_HOME/logs"
  EVENTS="$DISPATCH_HOME/events"
  RULES="$DISPATCH_HOME/rules"
  PIDFILE="$DISPATCH_HOME/dispatch.pid"
}

# Every status change the engine makes, as "from to". docs/workflow.md draws the same ones, and
# tests/run.sh compares the two. A ticket without a status is "queued". "removed" is after cleanup.
TRANSITIONS="
queued running
queued merged
queued stuck
queued parked
queued removed
running done
running waiting
running stuck
running parked
waiting running
waiting merged
waiting stuck
waiting parked
waiting removed
stuck running
stuck waiting
stuck merged
stuck parked
stuck removed
parked waiting
parked merged
parked removed
done in_review
done merged
done removed
in_review ready_to_merge
in_review waiting
in_review parked
in_review merged
in_review removed
ready_to_merge in_review
ready_to_merge merged
ready_to_merge removed
merged removed
"

# What the engine does to a pull request. The first row that matches counts. Run ./update-docs.sh after a change, because
# the README shows this table. A cell is a list of values or a pattern. The columns are:
#   ticket: its status, or what the engine is about to do with it
#   pull request: the reported one, or "branch-..." for what a search by the ticket's branch found
#   check: the result of ready_check, is_unreviewed, edge_cases or FINDINGS_GATE
#   merge: mergeStateStatus/mergeable of GitHub, and "/again" after a conflict that is still there after its round, or
#     "/capped" if no_round_reason prints why it gets none
#   action: see check_pr
#   reason: the rest of the line
PR_ACTIONS="
done,in_review,ready_to_merge merged * * merge PR #<pr> is merged
done,in_review,ready_to_merge unreadable * * leave could not read PR #<pr>; see dispatch.log
done,in_review,ready_to_merge other-branch * * wait PR #<pr> is not from the branch of the ticket
done,in_review,ready_to_merge closed * * wait PR #<pr> is CLOSED
done,in_review,ready_to_merge draft,ready other-head * draft the head is <detail>, not the reported <sha>
done,in_review,ready_to_merge draft,ready unreviewed * draft the local review has not passed at <sha>
done,in_review,ready_to_merge draft,ready unlisted * wait GitHub does not list the checks of the head yet
done,in_review,ready_to_merge draft,ready too-many * wait more than 100 checks at the head, which the engine cannot read
done,in_review,ready_to_merge draft,ready running * wait checks are still running
done,in_review,ready_to_merge draft,ready * */CONFLICTING conflict PR #<pr> has merge conflicts
done,in_review,ready_to_merge draft,ready * */CONFLICTING/capped park PR #<pr> has merge conflicts, and no round is left because <detail>
done,in_review,ready_to_merge draft,ready commented * round unanswered comments of a person: <detail>
done,in_review,ready_to_merge draft,ready blocked * round unaddressed review findings: <detail>
done,in_review,ready_to_merge draft,ready still-blocked * park the review verdict is BLOCK after a fix round at this head: <detail>
done,in_review,ready_to_merge draft,ready capped * park no fix round is left because <detail>
done,in_review,ready_to_merge draft,ready * */CONFLICTING/again draft PR #<pr> still has merge conflicts after a conflict round at this head
done,in_review,ready_to_merge draft,ready no-checks * draft no check has run at the head
done,in_review,ready_to_merge draft,ready unaddressed * round unaddressed review findings: <detail>
done,in_review,ready_to_merge draft,ready still-unaddressed * draft review findings are still open after a fix round at this head: <detail>
done,in_review,ready_to_merge draft,ready failed * draft failed checks: <detail>
done,in_review,ready_to_merge draft,ready review-missing * draft review checks without a success at the head: <detail>
done,in_review,ready_to_merge draft,ready threads * draft unresolved review threads: <detail>
done,in_review,ready_to_merge draft,ready still-commented * draft comments of a person are unanswered after a fix round at this head: <detail>
done,in_review,ready_to_merge draft,ready unread-comments * wait more than 100 comments or reviews, which the engine cannot read
done,in_review,ready_to_merge draft,ready lost-findings * wait the AI review counts findings, but the engine finds none in its comments
done,in_review,ready_to_merge draft,ready edge-cases * draft the edge-case table is not complete: <detail>
done,in_review,ready_to_merge draft,ready edge-cases-unknown * wait could not read the diff of PR #<pr>; see dispatch.log
done,in_review,ready_to_merge draft,ready findings * draft the findings gate reports open findings
done,in_review,ready_to_merge draft,ready findings-unknown * wait the findings gate gave no answer
done,in_review,ready_to_merge draft,ready unknown * wait could not read the checks of PR #<pr>
done,in_review,ready_to_merge draft pass */MERGEABLE ready the ready check passed
done,in_review,ready_to_merge draft pass * wait GitHub has not checked PR #<pr> for merge conflicts yet
done,in_review,ready_to_merge ready pass CLEAN/* confirm PR #<pr> is ready to merge at <sha>
done,in_review,ready_to_merge ready pass * wait the merge state of PR #<pr> is <detail>
done,in_review,ready_to_merge,waiting,stuck,parked,session-starting branch-merged * * merge PR #<pr> is merged
waiting branch-open * * draft a resume is queued
resume-queued branch-open * * draft a resume is queued: <detail>
retry-queued branch-open * * draft a retry is queued
session-starting branch-open * * draft a session is about to start
parking branch-open * * draft the ticket is about to be parked: <detail>
done,in_review,ready_to_merge,stuck,parked branch-open * * leave
done,in_review,ready_to_merge,waiting,stuck,parked,session-starting branch-none,branch-unknown * * leave
"

# Every other reason why a ticket stops, one in each row: a name for the code, the status that the ticket gets, and the
# text for the user. In "parked/<rule>", the engine parks the ticket under that rule, which comes before the text. What is in
# <> varies, or can be missing. The three texts about reviews come from reviews.sh.
# docs/workflow.md explains these reasons and those of the rows with the action "park" above. tests/run.sh compares them.
STOP_REASONS="
review-cap parked review-cap
size-limit parked size-limit
nit-hold parked nit-hold
awaiting-human parked awaiting-human<: what a person must decide>
blocked-by parked blocked-by:<ticket>
blocker-canceled parked blocker-canceled:<ticket>
blocker-again parked/awaiting-human its session reported blocked-by:<ticket> again after it was resumed because that is finished
push-refused parked/review-cap a push was refused because of CI_CAP=<CI_CAP>
defect-back parked/review-cap <a push was refused because >a DEFECT that was already reported is back<: findings>
no-drop parked/review-cap <a push was refused because >the DEFECT count did not drop, from <number> to <number><: findings>
reviews-used parked/review-cap <a push was refused because >all <REVIEW_CAP> reviews are used (REVIEW_CAP)<, and the last one found a DEFECT>
no-ticket-file stuck no ticket file
other-directory stuck <worktree> exists but was not created by the dispatcher
no-worktree stuck git worktree add failed; see dispatch.log
session stuck <reason of the session>
no-resumes stuck <reason of the last stop>, after <number> resumes
no-result waiting exit code <code> without a valid DISPATCH_RESULT
over-budget waiting over budget of <JOB_BUDGET> seconds
no-output waiting no output for <STALL_TIMEOUT> seconds
no-commits waiting no commits for <PROGRESS_TIMEOUT> seconds
"

# ---------- ticket state: one key=value file per ticket ----------
sget() { # <ticket> <key>
  [ -f "$STATE/$1.state" ] || return 0
  LC_ALL=C sed -n "s/^$2=//p" "$STATE/$1.state"
}
sset() { # <ticket> <key> <value>
  local f="$STATE/$1.state"
  { [ ! -f "$f" ] || LC_ALL=C grep -v "^$2=" "$f"; printf '%s=%s\n' "$2" "$3"; } > "$f.tmp"
  mv -f "$f.tmp" "$f"
}
check_transition() { # <ticket> <new status>; only logs, because losing a status is worse. The tests fail on it.
  local from
  from="$(sget "$1" status)"
  from="${from:-queued}"
  [ "$from" != "$2" ] || return 0
  case "$TRANSITIONS" in *$'\n'"$from $2"$'\n'*) ;; *) log "$1: undeclared transition: $from $2" ;; esac
}
set_status() { # <ticket> <status>
  check_transition "$1" "$2"
  sset "$1" status "$2"
}
tickets_with_state() {
  local f
  for f in "$STATE"/*.state; do [ ! -f "$f" ] || basename "$f" .state; done
}
because() { # <ticket> <reason>; says why a ticket waits, and logs it only when it changes
  [ "$(sget "$1" reason)" != "$2" ] || return 0
  sset "$1" reason "$2"
  log "$1: $2"
}
mark_merged() { # <ticket> <pr> <sha> <reason>; fails if the event is not saved, so that the next pass tries again
  because "$1" "$4"
  withdraw_ready "$1"
  queue_event merged "$1" "$2" "$3" "$4" "$2" || return 1
  set_status "$1" merged
}
reason_text() { # <name> [value...]; prints the text of its row in STOP_REASONS, with the values for its <placeholders>
  local rest text="" value
  rest=${STOP_REASONS#*$'\n'"$1 "}
  if [ "$rest" = "$STOP_REASONS" ]; then log "undeclared stop reason: $*"; echo "$*"; return; fi
  rest=${rest%%$'\n'*}
  rest="${rest#* }"
  shift
  for value in "$@"; do text="$text${rest%%<*}$value" rest="${rest#*>}"; done
  printf '%s\n' "$text$rest"
}
check_reason() { # <ticket> <status> <text>; only logs a reason without a row, as check_transition does
  local row
  while IFS= read -r row; do
    # shellcheck disable=SC2053 # each <placeholder> of the row is a "*" here
    [[ "$3" != $row ]] || return 0
  done <<< "$(printf '%s' "$STOP_REASONS" "$PR_ACTIONS" | sed -nE -e 's/^([^ ]+ ){4}park /- parked review-cap: /' \
    -e 's/^[^ ]+ parked\/([^ ]+) /- parked \1: /' -e 's/<[^>]*>/*/g' -e "s/^[^ ]+ $2 //p")"
  log "$1: undeclared stop reason: $2 $3"
}
park() { # <ticket> <rule> [detail]; fails if a pull request stays ready or the event is not saved, so that the next pass tries again
  local note="$2${3:+: $3}" key
  # A ticket that never started has no branch.
  [ -z "$(sget "$1" branch)" ] || draft_before "$1" parking "$2" || return 1
  # The result of an attempt can park the ticket only once, so its number keeps a second try from sending the event again.
  key="$(sget "$1" attempt)"
  [[ "$2" != blocker-canceled:* ]] || key="$key-$(date +%s)" # without a result, so each time is an event of its own
  queue_event parked "$1" "" "" "$note" "$key" || return 1
  sset "$1" unparked ""
  [[ "$2" != blocked-by:* ]] || sset "$1" blocker "${2#*:}"
  sset "$1" reason "$2"
  sset "$1" why "${3:-}"
  # If it fails, the ticket is parked anyway, because it would keep its slot for as long as GitHub refuses. check_prs tries again.
  show_parked "$1"
  # If it is parked already, a decision of a person that no pass has seen yet must still count.
  # If GitHub does not answer, the next pass records them.
  [ "$(sget "$1" status)" = parked ] || sset "$1" inputs "$(park_inputs "$1")"
  set_status "$1" parked
  check_reason "$1" parked "$note"
  log "$1: parked: $note"
  notify parked "$1" "$note"
}
park_note() { # <ticket>; prints why it is parked, as "<rule>" or "<rule>: <detail>"
  printf '%s%s' "$(sget "$1" reason)" "$(sget "$1" why | sed 's/^./: &/')"
}
notify() { # <stuck|parked> <ticket> <reason>; called once, when the ticket gets the status
  # In the background, so that a slow command cannot stop the loop.
  if [ -n "$NOTIFY_CMD" ]; then
    nohup "$NOTIFY_CMD" "$1" "$2" "$3" < /dev/null >> "$DISPATCH_HOME/dispatch.log" 2>&1 3<&- &
  fi
}
mark_stuck() { # <ticket> <name in STOP_REASONS> [value...]
  local reason
  reason="$(reason_text "${@:2}")"
  sset "$1" reason "$reason"
  set_status "$1" stuck
  queue_event stuck "$1" "" "" "$reason" "$(date +%s)-$$" # each time is an event of its own
  log "$1: stuck: $reason"
  notify stuck "$1" "$reason"
}
rule_block() { # <result>; prints the reason to park the ticket, or nothing if no rule blocks it
  local result ticket rule='review-cap|size-limit|nit-hold|awaiting-human|blocked-by:[[:space:]]*([a-z0-9]+-[0-9]+)'
  result="$(printf '%s' "$1" | LC_ALL=C tr '[:upper:]' '[:lower:]')"
  # A reason must end as a word does, so that "size-limit.txt" is not one.
  rule="^(parked|stuck)[[:space:]:.]+($rule)[.]?([[:space:],;:]|\$)"
  if [[ "$result" =~ $rule ]]; then
    ticket="${BASH_REMATCH[3]}"
    if [ -z "$ticket" ]; then echo "${BASH_REMATCH[2]}"; return; fi
    ticket="$(norm_ticket "$ticket")"
    if [ -n "$ticket" ]; then echo "blocked-by:$ticket"; return; fi
  fi
  # A rule that the engine cannot name still blocks the next attempt.
  if [[ "$result" =~ ^parked([^a-z0-9]|$) ]]; then echo awaiting-human; fi
}
process_matches() { # <pid> <text>; checks the command line because the OS reuses pids
  [ -n "$1" ] || return 1
  case "$(ps -ww -o command= -p "$1" 2>/dev/null)" in *"$2"*) return 0 ;; esac
  return 1
}
find_pids() { # <text> <text>; processes whose command line contains both texts in this order
  ps -axww -o pid=,command= | FIRST="$1" SECOND="$2" LC_ALL=C awk '
    (i = index($0, ENVIRON["FIRST"])) && index(substr($0, i), ENVIRON["SECOND"]) { print $1 }'
}
loop_pid() {
  local pid
  pid="$(cat "$PIDFILE" 2>/dev/null)"
  if process_matches "$pid" dispatch.sh; then echo "$pid"; fi
}

# ---------- queue ----------
norm_ticket() { # "ABC-12", "abc-12" or "12" -> ABC-12; prints nothing if invalid
  local t
  t="$(printf '%s\n' "$1" | LC_ALL=C sed -E 's/^[[:space:]]+//; s/[[:space:]]+$//' |
    LC_ALL=C tr '[:lower:]' '[:upper:]')"
  t="${t#"$LINEAR_TEAM"-}"
  if [[ "$t" =~ ^[1-9][0-9]*$ ]]; then echo "$LINEAR_TEAM-$t"; fi
}
queue_lines() { [ ! -f "$QUEUE" ] || LC_ALL=C awk '!/^[[:space:]]*(#|$)/' "$QUEUE"; }
queued_tickets() { # prints them on one line
  queue_lines | while IFS= read -r line; do norm_ticket "$line"; done | tr '\n' ' '
}
drop_line() { # removes the first line equal to <line>
  LINE="$1" LC_ALL=C awk '!done && $0 == ENVIRON["LINE"] { done = 1; next } { print }' "$QUEUE" > "$QUEUE.tmp" &&
    mv -f "$QUEUE.tmp" "$QUEUE"
}
put_first() { # <ticket>; makes it the first line of the queue
  { printf '%s\n' "$1" && { [ ! -f "$QUEUE" ] || LINE="$1" LC_ALL=C awk '$0 != ENVIRON["LINE"]' "$QUEUE"; }; } > "$QUEUE.tmp" &&
    mv -f "$QUEUE.tmp" "$QUEUE"
}
running_count() {
  local t n=0
  for t in $(tickets_with_state); do [ "$(sget "$t" status)" != running ] || n=$((n + 1)); done
  echo "$n"
}
blockers() ( # <ticket>; prints each item of its "Blocked by:" lines in lower case
  # In a UTF-8 locale an invalid byte would end the output early and could hide a blocker.
  export LC_ALL=C
  # GNU sed drops the newline of a last line that has none, and with it an empty item.
  { cat "$TICKETS/$1.md" 2>/dev/null; echo; } | tr '*_[]\r' ' ' | tr '[:upper:]' '[:lower:]' |
    sed -nE 's/^([-+>#[:space:]]|[0-9]+[.)])*blocked[[:space:]]+by[[:space:]]*:[[:space:]]*//p' |
    sed -E -e ':a' -e 's/\([^()]*\)/ /' -e 'ta' -e 's/[[:space:].,;]+$//' -e 's/;/,/g' | tr ',' '\n'
)
merged_prs() { # <limit> <search>; prints pull requests that are merged into BASE_BRANCH as JSON
  gh pr list -R "$GH_REPO" --state merged --base "$BASE_BRANCH" --search "$2" --limit "$1" \
    --json title,headRefName < /dev/null 2>> "$DISPATCH_HOME/dispatch.log"
}
has_pr_of() { # <ticket>; true if the title or the branch of a pull request on stdin names the ticket
  # Not "jq -e": version 1.6 succeeds on empty input.
  [ "$(jq --arg t "$1" 'any(.[]; (.title | startswith($t + ":")) or
    (.headRefName | test("/" + $t + "-"; "i")))' 2>/dev/null)" = true ]
}
is_merged() { # <ticket>; 1 if not, 2 if GitHub does not answer
  local recent="$STATE/merged-prs.json" key prs
  # GitHub cannot search for a part of a branch name, so look through the latest merges. One list serves a whole pass.
  if [ ! -f "$recent" ] && merged_prs 200 sort:updated-desc > "$recent.tmp"; then mv -f "$recent.tmp" "$recent"; fi
  if [ -f "$recent" ] && has_pr_of "$1" < "$recent"; then return 0; fi
  # Older ones: the text search covers titles, and "head:" finds branches that start with the text.
  key="$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')"
  prs="$(merged_prs 100 "(\"$1\" OR head:$BRANCH_PREFIX/$key-)")" || return 2
  if printf '%s' "$prs" | has_pr_of "$1"; then return 0; fi
  [ -f "$recent" ] || return 2
  return 1
}
linear_error() { # <answer>; prints the reason that it gives, or nothing
  printf '%s' "$1" | jq -r '.errors[0].message // empty | gsub("[[:cntrl:]]"; " ")' 2>/dev/null
}
linear() { # <request>; sends JSON to the Linear API and prints the answer, fails without a key or if it is not HTTP 2xx
  local answer code why
  [ -n "${LINEAR_API_KEY:-}" ] || return 1
  # The key goes through stdin, because ps shows arguments. -q ignores a .curlrc, which could log the key.
  answer="$(printf 'header = "Authorization: %s"\n' "$LINEAR_API_KEY" |
    curl -q -sS --max-time 10 -K - -w '\n%{http_code}' -H "Content-Type: application/json" --data "$1" \
      https://api.linear.app/graphql 2>> "$DISPATCH_HOME/dispatch.log")" || return 1
  code="${answer##*$'\n'}" answer="${answer%$'\n'*}"
  if [[ "$code" != 2* ]]; then
    # Not with --fail of curl, which would drop the reason.
    why="$(linear_error "$answer")"
    log "Linear refused a request with HTTP $code${why:+: $why}"
    return 1
  fi
  printf '%s' "$answer"
}
linear_state() { # <ticket>; prints the type of its state, or nothing without a key or an answer
  # The types are the same in every team, unlike the names of the states. An error can also come with HTTP 200.
  printf '%s' "$(linear "{\"query\":\"{ issue(id: \\\"$1\\\") { state { type } } }\"}")" |
    jq -r '.data.issue.state.type // empty' 2>/dev/null
}
start_in_linear() { # <ticket>; moves its issue to In Progress, but only forward; a failure is only logged
  local answer type state name why
  [ -n "$LINEAR_API_KEY" ] || return 0
  # shellcheck disable=SC2016
  answer="$(linear "$(jq -cn --arg id "$1" '{variables: {id: $id}, query: "query($id: String!) { issue(id: $id) {
    state { type } team { states(filter: {type: {eq: \"started\"}}) { nodes { id name position } } } } }"}')")"
  # In Review has the type "started" too, but a higher position. The names can differ between teams.
  read -r type state name <<< "$(printf '%s' "$answer" | jq -r '.data.issue |
    [.state.type, (.team.states.nodes | min_by(.position) | .id, .name)] | join(" ")' 2>/dev/null)"
  case "$type" in
    triage | backlog | unstarted)
      # shellcheck disable=SC2016
      answer="$(linear "$(jq -cn --arg id "$1" --arg state "$state" '{variables: {id: $id, state: $state},
        query: "mutation($id: String!, $state: String!) { issueUpdate(id: $id, input: {stateId: $state}) { success } }"}')")"
      if [ "$(printf '%s' "$answer" | jq -r '.data.issueUpdate.success' 2>/dev/null)" = true ]; then
        log "$1: moved to $name in Linear"
        return 0
      fi
      ;;
    "") ;; # no answer, or an error, which can also come with HTTP 200
    *) return 0 ;;
  esac
  why="$(linear_error "$answer")"
  log "$1: could not move it to In Progress in Linear${why:+: $why}"
}
unfinished_blocker() { # <ticket> [blocker that its session named]; prints nothing if every blocker is merged or Done, else a
  # reason to park the ticket: "blocker-canceled:<ticket>", or "blocked-by:" with the first open one if none is canceled
  local item b merged open=""
  while IFS= read -r item; do
    case "$item" in none | nothing | -) continue ;; esac
    b="$(norm_ticket "$item")"
    if [ -z "$b" ]; then
      b="'$item', which is not a $LINEAR_TEAM ticket"
    else
      # Not its status here: "done" only means that its session reported a pull request.
      is_merged "$b"
      merged="$?"
      [ "$merged" != 0 ] || continue
      case "$(linear_state "$b") $merged" in
        "completed "*) continue ;;
        "canceled 1") echo "blocker-canceled:$b"; return ;;
        "canceled 2" | " "*)
          # GitHub or Linear does not answer. That is no news about a ticket that is parked because this one is canceled, and
          # another reason would report it again after the next answer.
          if [ "$(sget "$1" reason)" = "blocker-canceled:$b" ]; then echo "blocker-canceled:$b"; return; fi
          ;;
      esac
    fi
    open="${open:-$b}"
  done < <([ -z "${2:-}" ] || echo "$2"; blockers "$1")
  [ -z "$open" ] || echo "blocked-by:$open"
}
claim_slot() { # <ticket>; locks a free slot in SLOT_DIR as descriptor 9; fails if there is none
  # The job inherits the descriptor, so the kernel frees the slot when the job ends, also after a crash.
  local n=1 session leftover=" "
  [ -n "$SLOT_DIR" ] || return 0
  while [ "$n" -le "$MACHINE_MAX_JOBS" ]; do
    SLOT="$SLOT_DIR/slot.$n"
    n=$((n + 1))
    # shellcheck disable=SC2016
    if { exec 9>> "$SLOT"; } 2>> "$DISPATCH_HOME/dispatch.log" && perl -MErrno=EWOULDBLOCK -MFcntl=:flock -e '
      open(my $slot, ">>&=", 9) or die "slot: $!\n";
      exit 0 if flock($slot, LOCK_EX | LOCK_NB);
      die "slot: cannot lock: $!\n" if $! != EWOULDBLOCK;
      exit 1' 2>> "$DISPATCH_HOME/dispatch.log"; then
      # The session can outlive job.sh. Until it is stopped, it still uses the slot. If it has a job.sh, that is a resume,
      # which holds a slot of its own. After a resume, more than one file can name the session, but it uses only one slot.
      session="$(cat "$SLOT")"
      if [ -z "$session" ] || [[ "$leftover" = *" $session "* ]] || [ -z "$(find_pids " -p --" " $session ")" ] ||
        [ -n "$(find_pids "/job.sh " " $session")" ]; then return 0; fi
      leftover="$leftover$session "
    fi
  done
  exec 9>&-
  because "$1" "waits for a free slot in SLOT_DIR"
  return 1
}
start_ticket() { # <ticket>; 0 launched, finished or refused, 1 this ticket must wait, 2 no ticket can start now
  local t="$1" blocker
  # Every launch, retry and resume comes through here.
  if [ "$(sget "$t" status)" = parked ]; then
    log "$t: not launched, because it is parked: $(sget "$t" reason)"
    return 0
  fi
  [ "$(running_count)" -lt "$MAX_JOBS" ] || return 2
  [ ! -e "$STATE/$t.held" ] || return 1
  blocker="$(unfinished_blocker "$t")"
  case "$blocker" in
    blocker-canceled:*)
      sset "$t" blocker none # it is from the ticket file, not from a session
      park "$t" "$blocker" || return 1
      return 0
      ;;
    ?*) because "$t" "blocked by ${blocker#*:}"; return 1 ;;
  esac
  [[ "$(sget "$t" reason)" != "blocked by "* ]] || because "$t" "every blocker is finished"
  claim_slot "$t" || return 2
  # Only a check until the launch, because git can start a daemon, which would inherit the slot and keep it.
  exec 9>&-
  prepare_worktree "$t"
  case "$?" in 1) return 0 ;; 2) return 2 ;; 3) return 1 ;; esac
  # The calls to GitHub and git take time, in which the ticket can be held.
  [ ! -e "$STATE/$t.held" ] || return 1
  claim_slot "$t" || return 2
  launch "$t"
  exec 9>&- # now only the job has the slot
  # Not for a resume. After the launch, because Linear can take a while to answer.
  [ -n "$(sget "$t" began)" ] || start_in_linear "$t"
  return 0
}
fill_slots() {
  local t line
  for t in $(tickets_with_state); do
    [ "$(sget "$t" status)" = waiting ] || continue
    start_ticket "$t"
    [ "$?" != 2 ] || return 0
  done
  while IFS= read -r line <&3; do
    [ -n "$line" ] || continue
    t="$(norm_ticket "$line")"
    if [ -z "$t" ]; then
      log "queue: ignoring a line that is not a $LINEAR_TEAM ticket"
    else
      case "$(sget "$t" status)" in
        running | waiting | "done" | in_review | ready_to_merge | merged) log "queue: $t is already $(sget "$t" status); not launched again" ;;
        *)
          [ -z "$(sget "$t" resumes)" ] || sset "$t" resumes 0
          start_ticket "$t"
          case "$?" in 1) continue ;; 2) return 0 ;; esac
          ;;
      esac
    fi
    # Dropped only after the state is saved, so a crash cannot lose the ticket.
    drop_line "$line" || return 1
  done 3<<< "$(queue_lines)"
}

# ---------- pull requests ----------
pr_action() { # <ticket> <ticket column> <pull request> <check> <merge> <pr> <sha> <detail>; sets action and reason
  local tickets prs checks merges
  while read -r tickets prs checks merges action reason; do
    # shellcheck disable=SC2053 # the merge column has patterns
    if [[ ",$tickets," = *",$2,"* && ",$prs," = *",$3,"* && "$4" = $checks && "$5" = $merges ]]; then
      reason="${reason//<pr>/$6}" reason="${reason//<sha>/$7}"
      # Not with //, because a newer bash gives "&" in the new text a meaning.
      [[ "$reason" != *"<detail>"* ]] || reason="${reason%%<detail>*}$8${reason#*<detail>}"
      return 0
    fi
  done <<< "$PR_ACTIONS"
  action=leave reason=""
  log "$1: undeclared pull request action: $2 $3 $4 $5"
}
last_mark() { # <ticket> <pr>; prints when it was last marked ready, by whom, and its branch, or nothing without an answer
  local since=""
  # The engine can have the GitHub account of a person. Its own mark is the only one since the time that set_draft saved.
  [[ "$(sget "$1" marked)" != "$2 "* ]] || since="$(sget "$1" marked)"
  # shellcheck disable=SC2016
  gh api graphql -f owner="${GH_REPO%%/*}" -f repo="${GH_REPO#*/}" -F pr="$2" -f query='
    query($owner: String!, $repo: String!, $pr: Int!) { repository(owner: $owner, name: $repo) { pullRequest(number: $pr) {
      headRefName timelineItems(last: 20, itemTypes: [READY_FOR_REVIEW_EVENT]) { nodes {
        ... on ReadyForReviewEvent { createdAt actor { __typename } }
      } }
    } } }' < /dev/null 2>> "$DISPATCH_HOME/dispatch.log" | jq -r --arg since "${since#* }" '
    .data.repository.pullRequest // empty | .timelineItems.nodes as $marks | "\($marks[-1].createdAt // 0) \(
      if $marks[-1].actor.__typename != "User" then "nobody"
      elif $since != "" and ([$marks[] | select(.createdAt > $since)] | length) == 1 then "engine"
      else "person" end) \(.headRefName)"' 2>> "$DISPATCH_HOME/dispatch.log"
}
stays_ready() { # <ticket> <pr>; 0 if a person marked it ready and nobody has pushed since, 1 if not, 2 without an answer
  local at by branch pushed
  read -r at by branch <<< "$(last_mark "$1" "$2")"
  [ -n "$branch" ] || return 2
  [ "$by" = person ] || return 1
  # Not the date of the head, because a commit can be much older than its push.
  pushed="$(gh api -X GET "repos/$GH_REPO/activity" -f ref="refs/heads/$branch" -F per_page=1 < /dev/null 2>> "$DISPATCH_HOME/dispatch.log" |
    jq -r '.[0].timestamp // 0' 2>> "$DISPATCH_HOME/dispatch.log")"
  [ -n "$pushed" ] || return 2
  [[ ! "$pushed" > "$at" ]]
}
set_draft() { # <ticket> <draft|ready> <pr> <sha> <reason>; leaves a pull request ready if stays_ready
  local undo="" at="" said code unread="$1: could not read who marked PR #$3 ready, or when its branch was last pushed"
  if [ "$2" = ready ]; then
    read -r at _ <<< "$(last_mark "$1" "$3")"
    [ -n "$at" ] || { log "$unread"; return 1; }
  else
    undo=--undo
    stays_ready "$1" "$3"
    case "$?" in 0) return 0 ;; 2) log "$unread"; return 1 ;; esac
  fi
  said="$(gh pr ready "$3" -R "$GH_REPO" ${undo:+"$undo"} 2>&1 > /dev/null < /dev/null)"
  code="$?"
  [ -z "$said" ] || printf '%s\n' "$said" >> "$DISPATCH_HOME/dispatch.log"
  if [ "$code" = 0 ]; then
    # Only now, so that a mark counts as that of a person if the engine is killed before this. gh also succeeds if somebody
    # else has just marked the pull request ready, and says so.
    if [ "$2" = ready ] && [[ "$said" != *"is already"* ]]; then sset "$1" marked "$3 $at"; fi
    log "$1: PR #$3 -> $2 at $4: $5"
  else
    log "$1: could not change PR #$3 to $2 at $4: $5"
    return 1
  fi
}
draft_branch_prs() { # <ticket> <branch> <reason>; must succeed before a session works on the branch again
  local prs pr sha
  prs="$(gh pr list -R "$GH_REPO" --head "$2" --state open --json number,headRefOid,isDraft,isCrossRepository \
    < /dev/null 2>> "$DISPATCH_HOME/dispatch.log")" || { log "$1: could not list pull requests to make them drafts"; return 1; }
  while read -r pr sha; do
    [ -z "$pr" ] || set_draft "$1" draft "$pr" "$sha" "$3" || return 1
  done <<< "$(printf '%s' "$prs" |
    jq -r '.[] | select(.isDraft == false and .isCrossRepository != true) | "\(.number) \(.headRefOid)"')"
}
draft_before() { # <ticket> <resume-queued|retry-queued|parking> [detail]; if a queued one fails, the start of the session tries it again
  local action reason
  pr_action "$1" "$2" branch-open - - "" "" "${3:-}"
  [ "$action" != draft ] || draft_branch_prs "$1" "$(sget "$1" branch)" "$reason"
}
branch_pr() { # <branch>; prints "open <pr> <sha>", "merged <pr> <sha>", "none <pr> <sha>" if one is closed, or "none", or
  # nothing if GitHub does not answer.
  # GitHub compares only the name, and anyone can open a pull request from a fork that has a branch of the same name.
  gh pr list -R "$GH_REPO" --head "$1" --state all --json number,state,headRefOid,isCrossRepository \
    < /dev/null 2>> "$DISPATCH_HOME/dispatch.log" |
    jq -r 'map(select(.isCrossRepository != true) | {(.state): "\(.number) \(.headRefOid)"}) | reverse | add // {} |
      if .OPEN then "open \(.OPEN)" elif .MERGED then "merged \(.MERGED)" else "none \(.CLOSED // "")" end'
}
OWN_DRAFT="🤖 dispatch: The engine opened this draft" # the start of its text, which check_inputs looks for
open_draft() { # <ticket> <branch>; opens a draft for commits that have no pull request, so that GitHub shows the ticket
  local title
  [ -n "$(git -C "$REPO_DIR" rev-list -n 1 "refs/heads/$2" --not "refs/remotes/origin/$BASE_BRANCH" 2> /dev/null)" ] || return 0
  # Without the hooks, which could stop the loop for minutes or refuse the push again in every pass. So no local review has
  # passed this head, and it cannot become ready.
  [ -z "$LOCAL_REVIEW" ] || : >> "$STATE/$1.reviews" || return 1
  # If it fails, the branch can still be on origin, with other commits.
  git -C "$REPO_DIR" push -q --no-verify origin "refs/heads/$2:refs/heads/$2" < /dev/null 2>> "$DISPATCH_HOME/dispatch.log" ||
    log "$1: could not push $2 to open its pull request"
  title="$(awk 'NF { print; exit }' "$TICKETS/$1.md" | sed 's/^#* *//')"
  case "$title" in "$1" | "$1:"* | "$1 "*) ;; *) title="$1: $title" ;; esac
  gh pr create -R "$GH_REPO" --draft --base "$BASE_BRANCH" --head "$2" --title "$(public_text 200 "$title")" \
    --body "$OWN_DRAFT because $1 is parked and its branch had no pull request. The commit status \`dispatch/state\` says why it is parked." \
    < /dev/null > /dev/null 2>> "$DISPATCH_HOME/dispatch.log" || { log "$1: could not open a pull request for $2"; return 1; }
  log "$1: opened a draft pull request for $2"
}
set_state() { # <ticket> <sha> <failure|success> <text>; sets the commit status dispatch/state, unless it is set already
  [ "$(sget "$1" shown)" != "$2 $3 $4" ] || return 0
  # If the answer gets lost, GitHub can still have the failure, and show_unparked must end it.
  [ "$3" != failure ] || sset "$1" shown "$2 failure"
  gh api "repos/$GH_REPO/statuses/$2" --silent -f context=dispatch/state -f state="$3" \
    -f description="$(public_text 140 "$4")" < /dev/null 2>> "$DISPATCH_HOME/dispatch.log" ||
    { log "$1: could not set the commit status dispatch/state at $2"; return 1; }
  sset "$1" shown "$2 $3 $4"
}
show_parked() { # <ticket>; its pull request shows why it is parked. Can run again at any time, also after a push.
  local branch found sha
  branch="$(sget "$1" branch)"
  [ -n "$branch" ] || return 0
  read -r found _ sha <<< "$(branch_pr "$branch")"
  # Not if a person has closed one.
  if [ "$found" = none ] && [ -z "$sha" ]; then
    open_draft "$1" "$branch" || return 1
    read -r found _ sha <<< "$(branch_pr "$branch")"
  fi
  [ "$found" = merged ] || [ -z "$sha" ] || set_state "$1" "$sha" failure "$(park_note "$1")"
}
show_unparked() { # <ticket>; ends the failure, which would keep GitHub from reporting the pull request as CLEAN
  local sha state
  read -r sha state _ <<< "$(sget "$1" shown)"
  [ "$state" != failure ] || set_state "$1" "$sha" success "not parked"
}
check_branch() { # <ticket>; looks by the branch for a merge, or for an open pull request that must be a draft
  local branch found pr sha action reason
  branch="$(sget "$1" branch)"
  # For a merge that it found before a launch, an older engine saved the branch only in this reason.
  if [ -z "$branch" ] && [[ "$(sget "$1" reason)" =~ ^the\ pull\ request\ for\ ([^ ]+)\ is\ merged$ ]]; then
    branch="${BASH_REMATCH[1]}"
    sset "$1" branch "$branch" # the reason can change before the merge is recorded
  fi
  [ -n "$branch" ] || return 0
  read -r found pr sha <<< "$(branch_pr "$branch")"
  pr_action "$1" "$(sget "$1" status)" "branch-${found:-unknown}" - - "$pr" "$sha" ""
  case "$action" in
    merge) mark_merged "$1" "$pr" "$sha" "$reason" ;;
    draft) draft_branch_prs "$1" "$branch" "$reason" ;; # again, if it failed or a person changed it
  esac
}
pr_info() { # <pr>; one query, so that the head, its checks, the threads and the comments belong together
  local pages
  # shellcheck disable=SC2016
  pages="$(gh api graphql --paginate -f owner="${GH_REPO%%/*}" -f repo="${GH_REPO#*/}" -F pr="$1" -f query='
    query($owner: String!, $repo: String!, $pr: Int!, $endCursor: String) {
      repository(owner: $owner, name: $repo) { pullRequest(number: $pr) {
        bodyHTML state isDraft headRefName headRefOid isCrossRepository mergeStateStatus mergeable
        reviewThreads(first: 100, after: $endCursor) { pageInfo { hasNextPage endCursor } nodes {
          id isResolved path line originalLine
          first: comments(first: 1) { nodes { author { login } createdAt url body } }
          last: comments(last: 20) { nodes { author { login __typename } authorAssociation viewerDidAuthor state url minimizedReason body } }
        } }
        comments(last: 100) { totalCount nodes { author { login __typename } authorAssociation viewerDidAuthor createdAt url minimizedReason body } }
        reviews(last: 100) { totalCount nodes { author { login __typename } authorAssociation viewerDidAuthor state url minimizedReason body } }
        fixes: commits(last: 100) { nodes { commit { oid committedDate parents { totalCount } } } }
        commits(last: 1) { nodes { commit { oid statusCheckRollup { contexts(first: 100) { totalCount nodes {
          ... on CheckRun { name status conclusion startedAt checkSuite { app { slug } workflowRun { event workflow { name } } } }
          ... on StatusContext { context state createdAt }
        } } } } } }
      } }
    }' < /dev/null 2>> "$DISPATCH_HOME/dispatch.log")" || return 1
  printf '%s' "$pages" | findings_gate 2>> "$DISPATCH_HOME/dispatch.log"
}
# Reads the pages of pr_info. Prints the pull request with these fields instead of its threads and comments:
#   open      number of unresolved threads that are not findings of the AI review, or in which somebody else has the last word
#   reviews   the number of reviews that the CI has completed, as the last one says
#   blocked   true if the verdict of the review at the head is BLOCK
#   findings  the findings that block and are not addressed, as "DEFECT at a.sh:5", and that verdict
#   round     as lines of a prompt: every finding that is not addressed, also a NIT that does not block, the comments in "asked"
#             and that verdict
#   asked     the comments of a person that no worker has answered, each with its place and URL
#   nits      the other unresolved threads of NITs that do not block, with "answered" if a worker wrote the last comment
#   log       every finding, as a line of findings.jsonl without the ticket and the pull request
#   unread    true if there are more comments or reviews than the query returns
#   lost      true if the review counts findings that block, but none of its comments is one
findings_gate() {
  jq -sce --arg labels "$FINDING_LABELS" --arg defer "$DEFER_NITS" '
    ($labels | split("\n") | map(select(. != ""))) as $labels | [.[].data.repository.pullRequest] |
    .[0] as $pr | [.[].reviewThreads.nodes[]] as $threads | $pr.comments.nodes as $comments |
    [$pr.fixes.nodes[].commit | select(.parents.totalCount < 2)] as $commits |
    # The format is that of the shared review in pcold/actions. The place is only in a comment outside the diff.
    def by_review: .author.login == "github-actions";
    def finding: select(by_review) | .url as $url | .body |
      capture("^(`(?<at>.+?:[0-9]+)` )?\\*\\*(?<severity>.+?)\\*\\* (\\[(?<category>[a-z]+)\\] )?") |
      .severity as $severity | .blocks = any($labels[]; . == $severity) | select(.blocks or $severity == "NIT") | .url = $url;
    def by_worker: .viewerDidAuthor and (.body | startswith("🤖 dispatch:"));
    # Anyone can comment in a public repository. The engine can also see comments that its own account has not submitted yet.
    def by_person: .author.__typename == "User" and (.authorAssociation // "" | test("^(OWNER|MEMBER|COLLABORATOR)$")) and
      (by_worker | not) and (.minimizedReason // "") == "" and (.body | test("\\S")) and
      (.state // "" | test("^(PENDING|APPROVED|DISMISSED)$") | not);
    # Words do not settle a DEFECT, whoever closed it. That takes a fix, or a test that shows that the finding is wrong.
    def closable($severity; $since): $severity != "DEFECT" or any($commits[]; .committedDate > $since);
    def answers($severity; $since): by_worker and (.body |
      any(scan("\\b[0-9a-f]{7,40}\\b"); . as $id | any($commits[]; .committedDate > $since and (.oid | startswith($id)))) or
      ($severity != "DEFECT" and test("^🤖 dispatch: No change: *\\S")) or
      ($defer != "" and $severity == "NIT" and test("^🤖 dispatch: Deferred to [A-Z][A-Z0-9]*-[0-9]+: *\\S")));
    [$threads[] | . as $thread | .first.nodes[0] | .createdAt as $since | finding | . + {
      thread: $thread.id, minor: ((.blocks or $thread.isResolved) | not), answered: ($thread.last.nodes[-1] | by_worker),
      other: ($thread.last.nodes[-1] | (by_worker or by_review) | not),
      at: "\($thread.path):\($thread.line // $thread.originalLine)",
      addressed: (.severity as $severity | ($thread.isResolved and closable($severity; $since)) or ($thread.last.nodes[-1] | answers($severity; $since)))}] as $inline |
    [$comments[] | . as $comment | (.url | split("#") | last) as $id | finding | .severity as $severity | . + {
      addressed: (($comment.minimizedReason == "resolved" and closable($severity; $comment.createdAt)) or
        ([$comments[] | select(by_worker and (.body | test("\($id)\\b")))] | last // {} | answers($severity; $comment.createdAt)))}] as $outside |
    ($inline + $outside) as $all |
    ([$threads[] | select(.isResolved | not) | (.path + ((.line // .originalLine) | if . then ":\(.)" else "" end)) as $at |
      (reduce .last.nodes[]? as $comment ([]; if $comment | by_worker then [] elif $comment | by_person then . + [$comment] else . end))[] |
      {at: $at, url}] +
    [($comments[], $pr.reviews.nodes[]?) | select(by_person) | (.url | split("#") | last) as $id |
      select(any($comments[]; by_worker and (.body | test("\($id)\\b"))) | not) | {at: "pull request", url}]) as $asked |
    [$comments[] | select(by_review and (.body | startswith("<!-- claude-review -->"))) | {url, line: (.body | splits("\r?\n"))}] as $summary |
    # The last verdict counts, as for the review itself, because the text of the model comes before it.
    [[$summary[] | .url as $url | .line | capture("^\\*\\*Verdict: (?<verdict>[A-Z ]+)\\*\\* at `(?<at>[0-9a-f]{7,40})`$") | .url = $url] |
      last // empty | .at as $at | select(.verdict == "BLOCK" and ($pr.headRefOid | startswith($at)))] as $blocked |
    [$summary[].line | . as $line | $labels[] | . as $severity | $line | select(startswith("- \($severity): ")) | ltrimstr("- \($severity): ") |
      tonumber? | select(. > 0)] as $counts |
    $pr | del(.reviewThreads, .comments, .reviews, .fixes) + {
      open: ([$threads[] | select((.isResolved | not) and ([.first.nodes[0] | finding] == []))] + [$inline[] | select(.minor and .other)] | length),
      reviews: ([$summary[].line | capture("^<!-- claude-review-history: (?<n>[0-9]+) ") | .n | tonumber][0] //
        if any($summary[]; .line | startswith("<!-- claude-review-head: ")) then 1 else 0 end),
      blocked: ($blocked != []),
      findings: ([$all[] | select(.blocks and (.addressed | not)) | "\(.severity) at \(.at)"] + [$blocked[] | "verdict BLOCK at \(.at)"]),
      round: ([$all[] | select(.addressed | not) | "- \(.severity) at \(.at): \(.url)" | gsub("[[:cntrl:]]"; " ")] +
        [$asked[] | "- comment of a person (\(.at)): \(.url)" | gsub("[[:cntrl:]]"; " ")] +
        [$blocked[] | "- verdict BLOCK at \(.at), which only a new commit or a new review can change: \(.url)"]),
      asked: $asked,
      nits: [$inline[] | select(.minor and (.other | not)) | {thread, answered}],
      log: [$all[] | {severity, category: (.category // ""), at, url}],
      unread: ($pr.comments.totalCount > ($comments | length) or $pr.reviews.totalCount > ($pr.reviews.nodes | length)),
      lost: ($counts != [] and ([$all[] | select(.blocks)] == []))
    }'
}
log_findings() { # <ticket> <pr> <pr info>; adds each finding once to findings.jsonl, so that recurring ones can be counted
  local file="$DISPATCH_HOME/findings.jsonl" url line
  while IFS=$'\t' read -r url line; do
    [ -n "$url" ] || continue
    grep -qsF "\"url\":\"$url\"" "$file" || printf '%s\n' "$line" >> "$file"
  done <<< "$(printf '%s' "$3" | jq -r --arg ticket "$1" --argjson pr "$2" \
    '.log[] | "\(.url)\t\({ticket: $ticket, pr: $pr} + . | tojson)"')"
}
close_nits() { # <ticket> <pr> <pr info>; a NIT that no session closed must not keep the pull request from being merged
  local thread answered
  while read -r thread answered; do
    [ -n "$thread" ] || continue
    # shellcheck disable=SC2016
    if gh api graphql -f thread="$thread" -F reply="$([ "$answered" = true ] && echo false || echo true)" \
      -f body="🤖 dispatch: No change: a NIT does not hold back the pull request, and no session took it up." -f query='
      mutation($thread: ID!, $body: String!, $reply: Boolean!) {
        addPullRequestReviewThreadReply(input: {pullRequestReviewThreadId: $thread, body: $body}) @include(if: $reply) { clientMutationId }
        resolveReviewThread(input: {threadId: $thread}) { clientMutationId }
      }' < /dev/null > /dev/null 2>> "$DISPATCH_HOME/dispatch.log"; then
      log "$1: closed a NIT of PR #$2"
    else log "$1: could not close a NIT of PR #$2; will retry"; fi
  done <<< "$(printf '%s' "$3" | jq -r '.nits[] | "\(.thread) \(.answered)"')"
}
merge_task() { # the first item of a conflict round
  cat << END
- The pull request has merge conflicts with $BASE_BRANCH. If GitHub reports none any more, skip this item. Otherwise:
  - Do not wait for checks first. None is running, and CI may not start while there is a conflict.
  - Run "git fetch origin" and "git merge origin/$BASE_BRANCH". Never rebase, and never force-push.
  - Resolve each conflict only with what $BASE_BRANCH and the branch already have, if that is enough. Commit the merge
    without any other change. Fixes for findings and failed checks go into commits of their own after it.
  - Then run this, and push once when it passes: $GATES
  - Wait for the checks at the new head. Ask for a new review only if the last verdict was not carried to that head.
END
}
start_round() { # <ticket> <round|conflict> <sha> <pr info> <reason>; queues one session for a conflict and all that is open
  local n last at="$3" name="fix round"
  [ "$2" = round ] || name="conflict round"
  read -r n last <<< "$(sget "$1" "$2")"
  n="$((${n:-0} + 1))"
  # A round for comments only leaves the head its round for findings, which can still arrive.
  if [ "$2" = round ] && printf '%s' "$4" | jq -e '.findings == []' > /dev/null; then at="${last:--}"; fi
  { [ "$2" = round ] || merge_task; printf '%s' "$4" | jq -r '.round[]'; } > "$STATE/$1.round" ||
    { log "$1: could not save the findings; will retry"; return 1; }
  sset "$1" resumes 0
  because "$1" "$name $n: $5"
  set_status "$1" waiting
  # Not before the status, because a crash in between must not lose a comment.
  sset "$1" heard "$3 $(printf '%s' "$4" | jq -r '[.asked[].url] | join(" ")')"
  # Last, because a head has only one round of each kind, and a crash before this line must not use it up.
  sset "$1" "$2" "$n $at"
}
reviews() { # <ticket> <command of reviews.sh>
  DISPATCH_REVIEW_CAP="$REVIEW_CAP" "$ENGINE/reviews.sh" "$STATE/$1.reviews" "${@:2}" 2>> "$DISPATCH_HOME/dispatch.log"
}
new_reviews() { # <ticket> <pr> <pr info> <branch>; records the last review of the CI, and fails if it is new and GitHub does not answer
  local n; n="$(printf '%s' "$3" | jq -r .reviews)"
  # One more request only after a new review.
  [ "$n" = 0 ] || [ "$2 $n" = "$(sget "$1" ci_reviews)" ] || { reviews "$1" fetch "$GH_REPO" "$4" && sset "$1" ci_reviews "$2 $n"; }
}
no_round_reason() { # <ticket>; prints why the ticket gets no other round, because the push of the round would be refused, or nothing
  local pushes
  pushes="$(grep -c . "$DISPATCH_HOME/push-guard/$1/pushes" 2> /dev/null)"
  if [ "${pushes:-0}" -ge "$CI_CAP" ]; then echo "of CI_CAP=$CI_CAP"
  else reviews "$1" stop || echo "the engine could not read its reviews, see dispatch.log"; fi
}
ready_check() { # <pr info> <sha> <heard of the ticket>; prints a value of the check column of PR_ACTIONS, and its <detail>
  printf '%s' "$1" | jq -r --arg sha "$2" --arg heard "$3" --arg reviews "$REVIEW_CHECKS" '
    .commits.nodes[0].commit as $commit | ($commit.statusCheckRollup.contexts // {totalCount: 0, nodes: []}) as $all |
    # The status that the engine sets itself is not a check.
    [$all.nodes[] | select(.context != "dispatch/state") | (.name // .context) as $name | .checkSuite.workflowRun as $run | {
      name: $name, key: [.checkSuite.app.slug, $run.workflow.name, $run.event, $name], at: (.startedAt // .createdAt // ""),
      result: (if .status and .status != "COMPLETED" then "PENDING" else .conclusion // .state end)
    }] as $runs |
    # The newest run of a check counts, as on GitHub. A skipped one says nothing, so it must not hide a failure.
    [$runs | map(select(.result != "SKIPPED")) | group_by(.key)[] | max_by(.at)] as $last |
    [$last[] | select(.result != "SUCCESS" and .result != "NEUTRAL") | .name] as $failed |
    [$reviews | split("\n")[] | select(. != "") | . as $review |
      select(any($last[]; .name == $review and .result == "SUCCESS") | not)] as $missing |
    # Each comment gets one round at a head. A new one there gets another.
    ($heard | split(" ")) as $heard | [.asked[] | select($heard[0] != $sha or (.url as $url | $heard | index($url) | not)) | .at] as $asked |
    if .headRefOid != $sha then "other-head \(.headRefOid)"
    elif $commit.oid != $sha then "unlisted"
    elif $all.totalCount > ($all.nodes | length) then "too-many"
    elif any($runs[]; .result == "PENDING" or .result == "EXPECTED") then "running"
    # Only now, so that a round knows the result of the checks, but before the failures, which it fixes too.
    elif $asked != [] then "commented \($asked | unique | join(", "))"
    elif .blocked then "blocked \(.findings | join(", "))"
    elif $last == [] then "no-checks"
    elif .findings != [] then "unaddressed \(.findings | join(", "))"
    elif $failed != [] then "failed \($failed | unique | join(", "))"
    elif $missing != [] then "review-missing \($missing | join(", "))"
    elif .open > 0 then "threads \(.open)"
    elif .asked != [] then "still-commented \([.asked[].at] | unique | join(", "))"
    elif .unread then "unread-comments"
    elif .lost then "lost-findings"
    else "pass" end | gsub("[[:cntrl:]]"; " ")' 2>> "$DISPATCH_HOME/dispatch.log"
}
edge_tests() { # reads a description as the HTML of GitHub, prints each test that its edge-case table names, or fails and prints what is wrong
  LC_ALL=C awk '
    function refuse(why) { print why; refused = 1; exit 1 }
    function plain(html) { # the text of it, on one line
      gsub(/[[:cntrl:]]/, " ", html); gsub(/&lt;/, "<", html); gsub(/&gt;/, ">", html); gsub(/&quot;/, "\"", html)
      gsub(/&#39;/, "\047", html); gsub(/&amp;/, "\\&", html); gsub(/^ +| +$/, "", html)
      return html
    }
    BEGIN { RS = "<" } # So a record is a tag and the text after it. GitHub escapes these signs in a text and in an attribute.
    { tag = after = $0; sub(/[^a-z0-9\/].*/, "", tag); sub(/^[^>]*>/, "", after) }
    tag ~ /^\/h[12]$/ { section = (tag == "/h2" && tolower(plain(text)) ~ /^edge +cases$/); found = found || section }
    section && !table && (tag == "br" || tag == "/p") && plain(text) ~ /^None: *[^ ]/ { none = 1 }
    # table is the depth, because HTML in a description can nest tables. The rows and cells are those of the outer one.
    tag == "table" && (table || section) && ++table == 1 { column = 0 }
    tag == "/table" && table { table-- }
    table == 1 && tag == "tr" { cell = names = header = 0; row = "" }
    table == 1 && tag ~ /^t[hd]$/ { cell++; row = row " | " }
    table == 1 && tag == "/th" && !column && tolower(plain(text)) ~ /^tests?$/ { column = cell; header = 1 }
    tag == "code" { name = "" }
    table && tag == "/code" && column && cell == column && plain(name) != "" { tests = tests plain(name) "\n"; names++ }
    table == 1 && tag == "/tr" && column && !header && !names {
      row = plain(row); gsub(/ +/, " ", row); refuse("no test in backticks in the row " row " |")
    }
    tag ~ /^h[12]$/ || (table == 1 && tag ~ /^t[hd]$/) || (!table && tag ~ /^(p|br|li)$/) { text = "" }
    { text = text after; name = name after; if (table) row = row after }
    END {
      if (refused) exit 1
      if (!found) refuse("the description has no heading \"## Edge cases\"")
      if (tests == "" && !none) refuse("no table with rows and a column \"Test\" under \"## Edge cases\"")
      printf "%s", tests
    }'
}
edge_cases() { # <pr info> <sha>; prints "pass", or a value of the check column of PR_ACTIONS and its <detail>
  local tests name added missing=""
  tests="$(printf '%s' "$1" | jq -r '.bodyHTML // ""' | edge_tests)" || { echo "edge-cases $tests"; return 0; }
  # From the clone, because GitHub refuses to show a large diff. The session pushed the head from here.
  # The options override the git config of the host. Without the detection of renames, a moved file is all new.
  # Only what the diff adds, so that the name of an unchanged, deleted or renamed test does not count.
  added="$(set -o pipefail
    git -C "$REPO_DIR" diff --no-ext-diff --no-textconv --no-color --text --find-renames -l0 "origin/$BASE_BRANCH...$2" \
      2>> "$DISPATCH_HOME/dispatch.log" | LC_ALL=C tr -d '\000' |
      LC_ALL=C awk '/^diff /{ lines = 0 } lines && /^\+/{ print substr($0, 2) } /^@@/{ lines = 1 }')" ||
    { echo edge-cases-unknown; return 0; }
  while IFS= read -r name; do
    [ -z "$name" ] || LC_ALL=C grep -qwF -e "$name" <<< "$added" || missing="${missing:+$missing, }$name"
  done <<< "$tests"
  if [ -n "$missing" ]; then echo "edge-cases the pull request adds no line with $missing"; else echo pass; fi
}
reset_caps() { # <ticket>; what it has used of its caps does not count any more. Fails if GitHub does not answer
  reviews "$1" reset "$GH_REPO" "$(sget "$1" branch)" || { log "$1: could not reset its reviews; will retry"; return 1; }
  rm -f "${DISPATCH_HOME:?}/push-guard/${1:?}/pushes" "$DISPATCH_HOME/push-guard/$1/self-reviews"
}
had_round() { # <ticket> <sha> <pr info>; changes check, merge and detail of the caller if the head has had its round or may have none
  local cap
  # Only for a comment that no round had, at any head. Otherwise one that stays open would allow rounds without end.
  if [ "$check" = commented ] && printf '%s' "$3" | jq -e --arg heard "$(sget "$1" heard)" \
    '($heard | split(" ")) as $heard | any(.asked[].url; . as $url | $heard | index($url) | not)' > /dev/null; then
    reset_caps "$1" || return 1
  fi
  cap="$(no_round_reason "$1")"
  case "$check" in unaddressed | blocked | commented)
    # ready_check knows which comments have had theirs.
    if [ "$check" != commented ] && [[ "$(sget "$1" round)" = *" $2" ]]; then check="still-$check"
    elif [ -n "$cap" ]; then check=capped detail="$cap: $detail"; fi
    ;;
  esac
  [[ "$merge" = */CONFLICTING ]] || return 0
  if [[ "$(sget "$1" conflict)" = *" $2" ]]; then merge="$merge/again"
  elif [ -n "$cap" ]; then
    merge="$merge/capped"
    [ "$check" = other-head ] || detail="$cap" # the row for another head comes first, and names that head
  fi
}
refuse_ready() { # <ticket> <pr>; true if the verdict at the head is BLOCK or a person has commented
  # Queues a round, or sets block and detail to park the ticket.
  local info head draft merge branch check action reason
  # If GitHub does not answer here or below, the ticket becomes done, and check_pr reads the same verdict in a later pass.
  info="$(pr_info "$2")" || return 1
  read -r head draft merge branch <<< "$(printf '%s' "$info" | jq -r 'select(.state == "OPEN" and .isCrossRepository != true) |
    "\(.headRefOid) \(.isDraft) \(.mergeStateStatus)/\(.mergeable) \(.headRefName)"')"
  [ -n "$head" ] && [ "$branch" = "$(sget "$1" branch)" ] || return 1
  # Not "blocked" while a check runs, because that can be a new review of this head. check_pr waits for its end.
  read -r check detail <<< "$(ready_check "$info" "$head" "$(sget "$1" heard)")"
  [[ "$check" = blocked || "$check" = commented ]] && new_reviews "$1" "$2" "$info" "$branch" || return 1
  log_findings "$1" "$2" "$info"
  had_round "$1" "$head" "$info" || return 1
  pr_action "$1" "done" draft "$check" "$merge" "$2" "$head" "$detail"
  [ "$draft" = true ] || set_draft "$1" draft "$2" "$head" "$reason" || return 1
  if [ "$action" = park ]; then
    block=review-cap detail="$reason"
    rm -f "${STATE:?}/$1.round" # the round has ended
  else start_round "$1" "$action" "$head" "$info" "$reason"; fi
}
is_unreviewed() { # <ticket> <sha>; true if a local review of the ticket has started, but none passed this head
  # Before the first one, the head can be older than the setting.
  [ -n "$LOCAL_REVIEW" ] && [ -f "$STATE/$1.reviews" ] &&
    [ "$(jq -s --arg head "$2" 'any(.[]; .head == $head and .defects == 0)' "$STATE/$1.reviews" 2>> "$DISPATCH_HOME/dispatch.log")" != true ]
}
check_pr() { # <ticket>; its session reported a ready pull request
  local t="$1" pr sha info found=unreadable head="" merge="-" branch check="-" detail="" action reason
  [[ "$(sget "$t" result)" =~ ^ready\ ([0-9]+)\ ([0-9a-f]{40})$ ]] || { check_branch "$t"; return 0; }
  pr="${BASH_REMATCH[1]}" sha="${BASH_REMATCH[2]}"
  if info="$(pr_info "$pr")"; then
    [ "$(sget "$t" status)" != "done" ] || set_status "$t" in_review
    read -r found head merge branch <<< "$(printf '%s' "$info" |
      jq -r '(if .state != "OPEN" then .state | ascii_downcase elif .isDraft then "draft" else "ready" end) +
        " \(.headRefOid) \(.mergeStateStatus)/\(.mergeable) \(.headRefName)" + if .isCrossRepository then " of a fork" else "" end')"
    if [ "$branch" = "$(sget "$t" branch)" ]; then log_findings "$t" "$pr" "$info"; else found=other-branch; fi
  fi
  case "$found" in
    unreadable | other-branch | closed)
      # Another pull request from the branch can be the one that is merged.
      check_branch "$t"
      [ "$(sget "$t" status)" != merged ] || return 0
      ;;
    draft | ready)
      # Without them, a round could start whose push the hook refuses.
      new_reviews "$t" "$pr" "$info" "$branch" || { because "$t" "could not read the reviews of PR #$pr"; return 0; }
      read -r check <<< "$(ready_check "$info" "$sha" "$(sget "$t" heard)")"
      detail="${check#* }" check="${check%% *}"
      # A push with --no-verify skips the hook that runs the local review.
      case "$check" in other-head | blocked | commented) ;; *) ! is_unreviewed "$t" "$sha" || check=unreviewed ;; esac
      # One round for each head. Another one would find the same, and only a push gives the review something new.
      had_round "$t" "$sha" "$info" || { because "$t" "could not reset the reviews of PR #$pr; see dispatch.log"; return 0; }
      ;;
  esac
  # The prompt of an older engine did not ask for the table. A conflict comes first, and its cap can be in detail.
  if [ "$check" = pass ] && [[ "$merge" != */CONFLICTING* ]] && [ -n "$(sget "$t" edge_cases)" ]; then
    read -r check detail <<< "$(edge_cases "$info" "$sha")"
  fi
  if [ "$check" = pass ] && [ -n "$FINDINGS_GATE" ]; then
    # At the time limit, or if this is stopped, the whole process group ends, so that no child of the gate stays behind.
    # A gate can call claude, so it gets no variables for API billing either.
    # shellcheck source=/dev/null
    (. "$ENGINE/subscription-only.sh" || exit 2
      exec perl -e 'my $limit = shift; my $pid = fork // exit 126;
      if (!$pid) { setpgrp; exec @ARGV or exit 127 }
      $SIG{ALRM} = $SIG{INT} = $SIG{TERM} = $SIG{HUP} = sub { kill KILL => -$pid; exit 124 };
      alarm $limit; waitpid $pid, 0; exit($? & 127 ? 125 : $? >> 8)' 60 "$FINDINGS_GATE" "$t" "$pr" "$sha" \
      < /dev/null > "$LOGS/$t.findings" 2>&1)
    case "$?" in
      0) ;;
      1) check=findings ;;
      *) check=findings-unknown ;;
    esac
  fi
  if [ "$check" = pass ]; then
    [[ "$merge" = */capped ]] || detail="${merge%%/*}"
    [[ "$merge" != */MERGEABLE ]] || close_nits "$t" "$pr" "$info"
  fi
  pr_action "$t" "$(sget "$t" status)" "$found" "${check:-unknown}" "$merge" "$pr" "$sha" "$detail"
  case "$action" in
    leave) because "$t" "$reason"; return 0 ;;
    merge) mark_merged "$t" "$pr" "$head" "$reason"; return 0 ;;
    confirm)
      because "$t" "$reason"
      queue_event ready "$t" "$pr" "$sha" "PR #$pr is ready to merge" "$pr-$sha" || return 0
      set_status "$t" ready_to_merge
      return 0
      ;;
    draft | round | conflict) [ "$found" = draft ] || set_draft "$t" draft "$pr" "$head" "$reason" ;; # if this fails, the next pass tries again
    park) [ "$found" = draft ] || set_draft "$t" draft "$pr" "$head" "$reason" || action=draft ;; # the next pass parks it
    ready)
      # The next pass reads the pull request again, so a push during the change cannot count as ready.
      # A draft can stay BLOCKED until it is marked ready, so its merge state cannot be a condition in the table.
      if set_draft "$t" ready "$pr" "$head" "$reason"; then
        reason="PR #$pr is marked ready, not confirmed yet"
      else reason="could not mark PR #$pr ready"; fi
      ;;
  esac
  set_status "$t" in_review
  withdraw_ready "$t"
  case "$action" in
    round | conflict) start_round "$t" "$action" "$sha" "$info" "$reason" ;;
    park) park "$t" review-cap "$reason" || because "$t" "$reason" ;;
    *) because "$t" "$reason" ;;
  esac
}
# What a parked ticket waits for besides its blockers, as "<base> <label> <comment> 0 0 <ready> <approval> <resolved>",
# each 0 if there is none:
#   base     the commit of BASE_BRANCH that its pull request is based on; a merge into BASE_BRANCH alone does not change it
#   label    the time at which a person last added or removed a label; not the labels, because workflows change them too
#   comment  the time of the last comment, review comment or answer in a thread by a person who can decide something
#   0 0      an older engine kept something about the blocker here, and its tickets can still be parked
#   ready    the time at which a person last marked a pull request ready
#   approval the time of the last approval by a person who can decide something
#   resolved how many of the last 100 review threads a person has resolved, because GitHub does not say when
park_inputs() { # <ticket>; fails if GitHub does not answer
  local head label="" comment="" ready="" approval="" resolved="" base=0
  # A ticket that never started has no branch, and without a name GitHub could give the pull requests of other branches.
  [ -n "$(sget "$1" branch)" ] || { echo "0 0 0 0 0 0 0 0"; return; }
  # shellcheck disable=SC2016
  read -r head label comment ready approval resolved <<< "$(gh api graphql -f owner="${GH_REPO%%/*}" -f repo="${GH_REPO#*/}" -f branch="$(sget "$1" branch)" -f query='
    query($owner: String!, $repo: String!, $branch: String!) { repository(owner: $owner, name: $repo) {
      pullRequests(headRefName: $branch, first: 30, orderBy: {field: CREATED_AT, direction: DESC}) { nodes {
        headRefOid isCrossRepository
        labels: timelineItems(last: 100, itemTypes: [LABELED_EVENT, UNLABELED_EVENT]) { nodes {
          ... on LabeledEvent { createdAt actor { __typename } }
          ... on UnlabeledEvent { createdAt actor { __typename } }
        } }
        comments(last: 100) { nodes { author { __typename } authorAssociation viewerDidAuthor createdAt body } }
        marks: timelineItems(last: 20, itemTypes: [READY_FOR_REVIEW_EVENT]) { nodes {
          ... on ReadyForReviewEvent { createdAt actor { __typename } }
        } }
        threads: reviewThreads(last: 100) { nodes { isResolved resolvedBy { login } } }
        reviews(last: 10, states: [COMMENTED, CHANGES_REQUESTED, APPROVED]) { nodes { author { __typename } authorAssociation
          viewerDidAuthor state createdAt: submittedAt body first: comments(first: 1) { nodes { body } } } }
      } }
    } }' < /dev/null 2>> "$DISPATCH_HOME/dispatch.log" | jq -r '
    .data.repository.pullRequests.nodes | map(select(.isCrossRepository | not)) |
    # An answer in a thread is a review with one comment. Anyone can comment in a public repository.
    def by_person: .author.__typename == "User" and (.authorAssociation | test("^(OWNER|MEMBER|COLLABORATOR)$")) and
      ((.viewerDidAuthor and (.first.nodes[0].body // .body | startswith("🤖 dispatch:"))) | not);
    [.[].labels.nodes[] | select(.actor.__typename == "User") | .createdAt] as $labels |
    [.[] | (.comments, .reviews).nodes[] | select(by_person)] as $said |
    [$said[] | select(.state != "APPROVED") | .createdAt] as $comments | [$said[] | select(.state == "APPROVED") | .createdAt] as $approvals |
    [.[].marks.nodes[] | select(.actor.__typename == "User") | .createdAt] as $marks |
    # GitHub gives a bot that resolves a thread the type User too, so only its login tells.
    [.[].threads.nodes[] | select(.isResolved and (.resolvedBy.login // "[bot]" | endswith("[bot]") | not))] as $resolved |
    "\(.[0].headRefOid // 0) \($labels | max // 0) \($comments | max // 0) \($marks | max // 0) \($approvals | max // 0) \($resolved | length)"' 2>> "$DISPATCH_HOME/dispatch.log")"
  [ -n "$resolved" ] || return 1
  if [ "$head" != 0 ]; then
    # Only the first page lists the changed files.
    base="$(gh api "repos/$GH_REPO/compare/$BASE_BRANCH...$head?per_page=1&page=2" --jq .merge_base_commit.sha \
      < /dev/null 2>> "$DISPATCH_HOME/dispatch.log")" && [[ "$base" =~ ^[0-9a-f]{40}$ ]] || return 1
  fi
  echo "$base $label $comment 0 0 $ready $approval $resolved"
}
check_inputs() { # <ticket>; lets a parked ticket run again if one of its inputs is new
  local now base label comment ready approval resolved own changed=""
  local old_base old_label old_comment old_ready old_approval old_resolved
  now="$(park_inputs "$1")" || return 0
  read -r base label comment _ _ ready approval resolved <<< "$now"
  read -r old_base old_label old_comment _ _ old_ready old_approval old_resolved <<< "$(sget "$1" inputs)"
  if [ -z "$old_base" ]; then sset "$1" inputs "$now"; return 0; fi
  # The first pull request is no input if the engine opened it.
  if [ "$old_base" = 0 ] && [ "$base" != 0 ]; then
    own="$(gh pr list -R "$GH_REPO" --head "$(sget "$1" branch)" --state all --json body,isCrossRepository < /dev/null 2>> "$DISPATCH_HOME/dispatch.log" |
      jq --arg own "$OWN_DRAFT" 'any(.[]; .isCrossRepository != true and (.body // "" | startswith($own)))')"
    [ -n "$own" ] || return 0
    [ "$own" = false ] || old_base="$base"
  fi
  # Only something newer counts. A deleted comment does not.
  [ "$base" = 0 ] || [ "$base" = "$old_base" ] || changed="base"
  [[ ! "$label" > "$old_label" ]] || changed="labels"
  [[ ! "$comment" > "$old_comment" ]] || changed="comments"
  # An older engine did not record these three, so what they are now is no change.
  [[ ! "$ready" > "${old_ready:-$ready}" ]] || changed="ready"
  [[ ! "$approval" > "${old_approval:-$approval}" ]] || changed="approval"
  [ "$resolved" -le "${old_resolved:-$resolved}" ] || changed="threads"
  if [ -n "$changed" ]; then unpark "$1" "$changed"; return; fi
  # The number of now, so that a thread that a person opens and resolves again counts.
  sset "$1" inputs "$old_base $old_label $old_comment 0 0 $ready $approval $resolved"
}
check_blockers() { # <ticket>; lets a ticket that is parked for a blocker run again once every blocker is finished
  local reason named blocker item
  reason="$(sget "$1" reason)" named="$(sget "$1" blocker)"
  case "$reason" in blocked-by:* | blocker-canceled:*) ;; *) return 0 ;; esac
  # The reason can change to another blocker below. An older engine saved the one that the session named only there.
  [ -n "$named" ] || { named="${reason#*:}"; sset "$1" blocker "$named"; }
  blocker="$(unfinished_blocker "$1" "$named")"
  case "$blocker" in
    "$reason") ;;
    "")
      log "$1: every blocker is finished"
      sset "$1" unblocked "$(sget "$1" unblocked) $named $(blockers "$1" | while IFS= read -r item; do norm_ticket "$item"; done | tr '\n' ' ')"
      unpark "$1" blocker
      ;;
    blocker-canceled:*) park "$1" "$blocker" ;;
    *) because "$1" "$blocker" ;;
  esac
}
unpark() { # <ticket> <input that is new>
  if [ "$(sget "$1" reason)" = review-cap ]; then
    # Without this, the next push or finding would park it again. A head still has only one round, so its SHA stays.
    reset_caps "$1" || return 0
  fi
  # Without a branch, that would change the pull requests of other tickets.
  [ -z "$(sget "$1" branch)" ] || draft_before "$1" resume-queued "a change: $2"
  show_unparked "$1" # if it fails, check_prs tries again
  sset "$1" unparked "This ticket was parked: $(park_note "$1"). Since then there is a new input: $2."
  sset "$1" resumes 0
  set_status "$1" waiting
  because "$1" "no longer parked, because of a change: $2"
}
check_prs() {
  local t n next="" min=0 max=0
  for t in $(tickets_with_state); do
    [ "$(sget "$t" status)" = parked ] || show_unparked "$t"
    case "$(sget "$t" status)" in
      "done" | in_review | ready_to_merge) check_pr "$t" ;;
      waiting | stuck) check_branch "$t" ;;
      parked)
        check_blockers "$t"
        [ "$(sget "$t" status)" = parked ] || continue
        n="$(sget "$t" checked)" n="${n:-0}"
        if [ -z "$next" ] || [ "$n" -lt "$min" ]; then next="$t" min="$n"; fi
        [ "$n" -le "$max" ] || max="$n"
        ;;
    esac
  done
  # Apart from its blockers, only one parked ticket in each pass, in turn, so that many of them cannot use up the request
  # limit of GitHub.
  [ -n "$next" ] || return 0
  sset "$next" checked "$((max + 1))"
  check_branch "$next"
  [ "$(sget "$next" status)" = parked ] || return 0
  check_inputs "$next"
  [ "$(sget "$next" status)" != parked ] || show_parked "$next"
}

# ---------- rules against recurring findings ----------
rule_ticket() { # <category>; reads its findings, prints a ticket if enough pull requests have one, or nothing
  jq -rs --arg category "$1" --arg repo "$GH_REPO" --argjson defects "$RULE_AFTER_DEFECTS" --argjson nits "$RULE_AFTER_NITS" '
    def recur($limit): $limit > 0 and (map(.pr) | unique | length >= $limit);
    if (map(select(.severity == "NIT")) | recur($nits)) or (map(select(.severity != "NIT")) | recur($defects)) then
      "Make the build fail on recurring review findings: \($category)", "",
      "The AI review keeps finding problems of the category \"\($category)\" in different pull requests. Add a lint,",
      "formatter, test or harness rule that makes the build fail on this class of problem, so that it cannot come back.",
      "", "The latest findings:", "",
      (.[-20:][] | "- \(.severity) in [PR #\(.pr)](https://github.com/\($repo)/pull/\(.pr)): \(.url)")
    else empty end'
}
save_rule() { # <category> <lines> <issue> <ticket> <tried>; see file_rule
  printf '%s\n' "$2 $3 $4 $5" > "$RULES/$1.tmp" && mv -f "$RULES/$1.tmp" "$RULES/$1"
}
file_rule() { # <category>; files a ticket if its findings recur, unless an earlier one is open or was declined
  # The record of a category has the number of lines of findings.jsonl that do not count any more, the id of the Linear
  # issue, its ticket, and the time of a request that has not succeeded. "-" stands for none.
  local lines=0 issue=- ticket=- tried=0 total now new text="" team="" found="" type="" answer="" why
  local file="$DISPATCH_HOME/findings.jsonl"
  [ ! -s "$RULES/$1" ] || read -r lines issue ticket tried < "$RULES/$1"
  total="$(wc -l < "$file" | tr -d ' ')" now="$(date +%s)"
  [ "$lines" -le "$total" ] || lines=0 # somebody has shortened the file
  new="$(tail -n "+$((lines + 1))" "$file" | jq -cR --arg category "$1" 'fromjson? | select(.category == $category)')"
  [ -n "$new" ] || return 0
  if [ "$ticket" = - ]; then
    text="$(printf '%s' "$new" | rule_ticket "$1")"
    [ -n "$text" ] || return 0
  fi
  [ "$((now - tried))" -ge 3600 ] || return 0
  # The engine chooses the id and saves it first, so that a crash or a lost answer cannot lead to a second issue.
  [ "$issue" != - ] || issue="$(new_uuid)"
  save_rule "$1" "$lines" "$issue" "$ticket" "$now" || return 0
  # shellcheck disable=SC2016
  answer="$(linear "$(jq -cn --arg id "$issue" --arg team "$LINEAR_TEAM" '{
    variables: {id: $id, team: $team}, query: "query($id: ID!, $team: String!) {
      teams(filter: {key: {eq: $team}}) { nodes { id } }
      issues(filter: {id: {eq: $id}}, includeArchived: true) { nodes { identifier state { type } } } }"}')")"
  read -r team found type <<< "$(printf '%s' "$answer" |
    jq -r '.data | [.teams.nodes[0].id // empty, (.issues.nodes[0] // empty | .identifier, .state.type)] | join(" ")' 2>/dev/null)"
  if [ -z "$team" ]; then
    why="$(linear_error "$answer")"
    log "rules: could not ask Linear about the category $1 and the team $LINEAR_TEAM${why:+: $why}; next try in an hour"
    return 0
  fi
  case "$ticket $type" in
    # A person closed it before the engine got to know its ticket.
    "- completed" | "- canceled" | "- duplicate") save_rule "$1" "$total" "$issue" "$found" 0; return 0 ;;
    "- "*) ;;
    # The rule exists, so the count starts again with the new findings.
    *" completed") save_rule "$1" "$lines" - - 0; return 0 ;;
    # It is open or was declined, so the new findings do not count.
    *) save_rule "$1" "$total" "$issue" "$ticket" 0; return 0 ;;
  esac
  if [ -z "$found" ]; then
    # shellcheck disable=SC2016
    answer="$(linear "$(jq -cn --arg id "$issue" --arg team "$team" --arg text "$text" '{
      variables: {input: ($text | split("\n") | {id: $id, teamId: $team, priority: 1, title: .[0], description: (.[2:] | join("\n"))})},
      query: "mutation($input: IssueCreateInput!) { issueCreate(input: $input) { issue { identifier } } }"}')")"
    found="$(printf '%s' "$answer" | jq -r '.data.issueCreate.issue.identifier // empty' 2>/dev/null)"
  fi
  found="$(norm_ticket "$found")"
  if [ -z "$found" ] || ! printf '%s\n' "$text" > "$TICKETS/$found.md" || ! put_first "$found"; then
    why="$(linear_error "$answer")"
    log "rules: could not file a ticket for the category $1${why:+: $why}; next try in an hour"
    return 0
  fi
  save_rule "$1" "$total" "$issue" "$found" 0
  log "$found: filed and queued first, because review findings of the category $1 recur"
}
file_rules() {
  local category
  [ -n "$LINEAR_API_KEY" ] || return 0
  # "other" is not one class of problem, so no rule could enforce it.
  for category in $(jq -rR 'fromjson? | .category' "$DISPATCH_HOME/findings.jsonl" 2>/dev/null | sort -u); do
    [ "$category" = other ] || file_rule "$category"
  done
}

# ---------- ready issues in Linear ----------
ready_issues() { # prints each issue that is ready as a line of JSON, the most urgent and then the oldest first; fails without all pages
  local after=null answer why issues=""
  while [ "$after" != '""' ]; do
    # shellcheck disable=SC2016
    answer="$(linear "$(jq -cn --arg team "$LINEAR_TEAM" --arg state "$PULL_STATE" --arg ready "$PULL_LABEL" --argjson after "$after" '{
      variables: {team: $team, state: $state, label: $ready, after: $after},
      query: "query($team: String!, $state: String!, $label: String!, $after: String) { issues(first: 100, after: $after, filter: {
        team: {key: {eq: $team}}, state: {name: {eq: $state}}, labels: {some: {name: {eq: $label}}}}) {
          nodes { identifier title description priority createdAt } pageInfo { hasNextPage endCursor } } }"}')")"
    after="$(printf '%s' "$answer" | jq -c '.data.issues | select(.nodes) | .pageInfo |
      if .hasNextPage then .endCursor // empty else "" end' 2>/dev/null)"
    if [ -z "$after" ]; then
      why="$(linear_error "$answer")"
      log "could not ask Linear which issues are ready${why:+: $why}"
      return 1
    fi
    issues="$issues$(printf '%s' "$answer" | jq -c '.data.issues.nodes[]')"$'\n'
  done
  # The priority 0 means that the issue has none.
  printf '%s' "$issues" | jq -cs --arg owner "$PULL_OWNER" '
    def name: until(test("\\([^()]*\\)") | not; gsub("\\([^()]*\\)"; "")) | gsub("^[\\s*_]+|[\\s*_]+$"; "") | ascii_downcase;
    def owner: [split("\n")[] | capture("^[-+*_>#\\s]*owner[*_\\s]*:(?<name>.*)$"; "i").name][0] // "" | name;
    map(select($owner == "" or (.description // "" | owner) == ($owner | name))) |
    sort_by((if .priority == 0 then 5 else .priority end), .createdAt)[]'
}
write_ticket() { # <ticket> <issue>; writes its text for place_tickets, from TICKET_TEMPLATE and the issues that block it in Linear
  local answer why
  # shellcheck disable=SC2016
  answer="$(linear "$(jq -cn --arg id "$1" '{variables: {id: $id}, query: "query($id: String!) { issue(id: $id) {
    inverseRelations(first: 250) { nodes { type issue { identifier state { type } } } pageInfo { hasNextPage } } } }"}')")"
  # Through stdin, because a description can be longer than an argument may be.
  printf '%s\n' "$2" "$answer" | jq -rs --arg ticket "$1" --arg template "$TICKET_TEMPLATE" '
    .[0] as $issue | (.[1].data.issue.inverseRelations // error("no answer")) |
    # A canceled one stays in, because unfinished_blocker decides about it. The last text is not a ticket, so it blocks until
    # a person has looked.
    [(.nodes[] | select(.type == "blocks").issue | select(.state.type != "completed").identifier),
      if .pageInfo.hasNextPage then "more relations than the engine reads" else empty end] as $blockers |
    # Split at every mark before the text of the issue is in, because that can contain a mark.
    [$template | split("@@TITLE@@")[] | [split("@@DESCRIPTION@@")[] | split("@@TICKET@@") | join($ticket)] |
      join($issue.description // "")] | join($issue.title | gsub("[[:cntrl:]]"; " ")) |
    if $blockers == [] then . else . + "\n\nBlocked by: " + ($blockers | join(", ")) end' \
    > "$TICKETS/$1.pulled" 2>/dev/null && return 0
  why="$(linear_error "$answer")"
  log "$1: could not write its file or ask Linear what blocks it${why:+: $why}"
  return 1
}
pull_tickets() { # queues each ready issue, unless the queue, a status or an open pull request already has it; without every answer, none
  local issues issue t known prs="" new=""
  [ -n "$PULL_LABEL" ] || return 0
  issues="$(ready_issues)" || return 0
  known=" $(queued_tickets) "
  while IFS= read -r issue <&3; do
    t="$(norm_ticket "$(printf '%s' "$issue" | jq -r .identifier)")"
    if [ -z "$t" ] || [[ "$known" = *" $t "* ]] || [ -n "$(sget "$t" status)" ]; then continue; fi
    [ -n "$prs" ] || prs="$(gh pr list -R "$GH_REPO" --state open --limit 1000 --json title,headRefName,isCrossRepository \
      < /dev/null 2>> "$DISPATCH_HOME/dispatch.log")" || return 0
    # Anybody can open one from a fork, with any title.
    if printf '%s' "$prs" | jq 'map(select(.isCrossRepository | not))' | has_pr_of "$t"; then continue; fi
    # A person can have written the file already.
    [ -s "$TICKETS/$t.md" ] || write_ticket "$t" "$issue" || return 0
    known="$known$t " new="$new $t"
  done 3<<< "$issues"
  # The last line of a queue that was edited by hand can lack its newline.
  [ -z "$new" ] || [ ! -s "$QUEUE" ] || [ -z "$(tail -c 1 "$QUEUE")" ] || echo >> "$QUEUE" || return 0
  for t in $new; do
    echo "$t" >> "$QUEUE" || return 0
    log "$t: queued, because its Linear issue is ready"
  done
}
place_tickets() { # moves the files that write_ticket wrote into place, or removes them if their pass did not queue the ticket
  # A pass can end or be killed at any point. The line in the queue decides, so that an old text is never used later.
  local file t queued=""
  for file in "$TICKETS"/*.pulled; do
    [ -f "$file" ] || continue
    t="$(basename "$file" .pulled)" queued="${queued:- $(queued_tickets) }"
    # A person can have written the file in the meantime.
    if [[ "$queued" = *" $t "* ]] && [ ! -s "$TICKETS/$t.md" ]; then mv -f "$file" "$TICKETS/$t.md"; else rm -f "$file"; fi
  done
}

# ---------- webhook ----------
public_text() { # <limit> <text>; prints its start without what looks like a token, because a session can have written it
  jq -rn --argjson limit "$1" --arg text "$2" \
    '$text | gsub("(sk-ant-|gh[a-z]_|github_pat_)[A-Za-z0-9_-]+"; "[redacted]") | .[0:$limit]'
}
queue_event() { # <event> <ticket> <pr> <sha> <note> <key>; the same event and key are sent only once
  local id="$2-$1-$6"
  if [ -z "$DISPATCH_WEBHOOK_URL" ] || [ -e "$EVENTS/$id.json" ] || [ -e "$EVENTS/$id.sent" ]; then return 0; fi
  if ! jq -cn --arg id "$id" --arg event "$1" --arg ticket "$2" --arg pr "$3" --arg sha "$4" --arg note "$(public_text 300 "$5")" '
    {id: $id, time: (now | floor), event: $event, ticket: $ticket, pr: $pr, sha: $sha, note: $note}' \
    > "$EVENTS/$id.tmp" || ! mv -f "$EVENTS/$id.tmp" "$EVENTS/$id.json"; then
    log "$2: could not save the event $1"
    return 1
  fi
}
withdraw_ready() { # <ticket>; its pull request is not ready any more, and a ready event is still waiting
  rm -f "${EVENTS:?}/${1:?}"-ready-*.json
}
send_events() {
  local f sent id body now sig code tls
  [ -n "$DISPATCH_WEBHOOK_URL" ] || return 0
  for f in "$EVENTS"/*.json; do
    [ -f "$f" ] || continue
    id="$(basename "$f" .json)" sent="${f%.json}.sent" body="$(cat "$f")" now="$(date +%s)"
    # ps shows arguments, so the secret goes through stdin, and so do the URL and the signature below.
    sig="$(printf '%s\n%s.%s' "$DISPATCH_WEBHOOK_SECRET" "$now" "$body" | perl -MDigest::SHA=hmac_sha256_hex -e '
      chomp(my $key = <STDIN>); local $/; my $text = <STDIN>; print hmac_sha256_hex($text, $key)' 2> /dev/null)"
    [ "${#sig}" = 64 ] || { log "webhook: could not sign $id"; return 0; }
    # Marked as sent first. After a crash or a lost answer it may have arrived, and must not arrive twice.
    mv -f "$f" "$sent" || return 0
    # The errors of curl can name the host, so they are not logged.
    # tls is the time until the TLS handshake ended. Before that, curl sends nothing.
    read -r code tls <<< "$(printf 'url = "%s"\nheader = "X-Dispatch-Signature: t=%s,v1=%s"\n' "$DISPATCH_WEBHOOK_URL" "$now" "$sig" |
      curl -q -g -s -o /dev/null -w '%{http_code} %{time_appconnect}' --max-time 10 -K - \
        -H "Content-Type: application/json" --data-binary "$body" 2> /dev/null)"
    if [[ "$code" = 2* ]]; then
      log "webhook: sent $id"
    elif [ -z "$code" ] || [[ "$code" = 000 && "$tls" = *[1-9]* ]]; then # curl was killed, or got no answer
      log "webhook: no answer for $id; not sent again, because it may have arrived"
    else
      mv -f "$sent" "$f"
      log "webhook: $id was not accepted, HTTP $code; will retry"
      # Without a connection, the others would only wait for the time limit too.
      [ "$code" != 000 ] || return 0
    fi
  done
}

# ---------- jobs ----------
install_push_guard() { # <ticket>; job.sh points the git of its session at these hooks
  local hook dir="$DISPATCH_HOME/push-guard/$1" wt
  wt="$(sget "$1" worktree)"
  mkdir -p "$dir/hooks" && git config -f "$dir/gitconfig" core.hooksPath "$dir/hooks" &&
    git config -f "$dir/gitconfig" push.default simple || return 1
  # Git then ignores the project's hooks directory, so every hook that a session can trigger needs an entry.
  # Copies, and checked at each launch, because a hook installer in a session can write to this directory.
  for hook in applypatch-msg pre-applypatch post-applypatch pre-commit pre-merge-commit prepare-commit-msg \
    commit-msg post-commit pre-rebase post-checkout post-merge pre-push pre-auto-gc post-rewrite \
    sendemail-validate post-index-change reference-transaction; do
    case "$hook" in post-index-change | reference-transaction)
      # Git runs these many times in a rebase or fetch, so only if the project has them.
      (cd "$wt" && [ -x "$(git rev-parse --git-path hooks)/$hook" ]) || continue ;;
    esac
    { [ -x "$dir/hooks/$hook" ] && cmp -s "$ENGINE/git-hook.sh" "$dir/hooks/$hook"; } ||
      { cp "$ENGINE/git-hook.sh" "$dir/hook.tmp" && mv -f "$dir/hook.tmp" "$dir/hooks/$hook"; } || return 1
  done
}
track_own_branch() { # <branch>; a plain push must not depend on the git config of the host
  git -C "$REPO_DIR" config --replace-all "branch.$1.remote" origin &&
    git -C "$REPO_DIR" config --replace-all "branch.$1.pushRemote" origin &&
    git -C "$REPO_DIR" config --replace-all "branch.$1.merge" "refs/heads/$1"
}
prepare_worktree() { # <ticket>; 0 ready, 1 finished without a session, 2 temporary failure, 3 only this ticket must wait
  local t="$1" file="$TICKETS/$1.md" key slug branch wt found pr sha base pushed action reason
  if [ ! -s "$file" ]; then mark_stuck "$t" no-ticket-file; return 1; fi
  key="$(printf '%s' "$t" | tr '[:upper:]' '[:lower:]')"
  wt="$(sget "$t" worktree)"
  if [ -z "$wt" ]; then
    wt="$WORKTREE_ROOT/$key"
    if [ -e "$wt" ]; then mark_stuck "$t" other-directory "$wt"; return 1; fi
  fi
  branch="$(sget "$t" branch)"
  if [ -z "$branch" ]; then
    slug="$(awk 'NF { print; exit }' "$file" | LC_ALL=C tr '[:upper:]' '[:lower:]' |
      LC_ALL=C sed -E 's/[^a-z0-9]+/-/g; s/^-//' | cut -c1-40 | sed 's/-$//')"
    branch="$BRANCH_PREFIX/$key-${slug:-ticket}"
  fi

  read -r found pr sha <<< "$(branch_pr "$branch")"
  pr_action "$t" session-starting "branch-${found:-unknown}" - - "$pr" "$sha" ""
  case "$action" in
    merge) mark_merged "$t" "$pr" "$sha" "$reason" || return 2; return 1 ;;
    draft)
      draft_branch_prs "$t" "$branch" "$reason" ||
        { because "$t" "could not make its pull request a draft; see dispatch.log"; return 3; }
      ;;
  esac
  if [ -z "$found" ]; then log "$t: could not list pull requests; will retry"; return 2; fi
  if [ -e "$wt/.git" ]; then
    track_own_branch "$branch" 2>> "$DISPATCH_HOME/dispatch.log" && return 0
    log "$t: could not set the upstream of $branch; will retry"; return 2
  fi
  # Asks origin, because fetch keeps the refs of branches that were deleted there.
  if ! pushed="$(git -C "$REPO_DIR" ls-remote origin "refs/heads/$branch" 2>> "$DISPATCH_HOME/dispatch.log")" ||
    ! git -C "$REPO_DIR" fetch -q origin 2>> "$DISPATCH_HOME/dispatch.log"; then
    log "$t: git fetch failed; will retry"; return 2
  fi

  sset "$t" worktree "$wt"
  sset "$t" branch "$branch"
  # If the directory is gone, git still has it registered and would refuse to add it again.
  git -C "$REPO_DIR" worktree remove "$wt" 2>/dev/null
  if git -C "$REPO_DIR" show-ref --verify -q "refs/heads/$branch"; then
    git -C "$REPO_DIR" worktree add -q "$wt" "$branch"
  else
    base="origin/$BASE_BRANCH"
    if [ -n "$pushed" ]; then base="origin/$branch"; fi
    git -C "$REPO_DIR" worktree add -q --no-track -b "$branch" "$wt" "$base"
  fi 2>> "$DISPATCH_HOME/dispatch.log" || { mark_stuck "$t" no-worktree; return 1; }
  track_own_branch "$branch" 2>> "$DISPATCH_HOME/dispatch.log" ||
    { log "$t: could not set the upstream of $branch; will retry"; return 2; }
}
write_prompt() { # <ticket>
  local labels defer=""
  labels="$(printf '%s\n' "$FINDING_LABELS" | sed '/^$/d' | paste -s -d , -)"
  [ -z "$DEFER_NITS" ] ||
    defer=$'\n- "🤖 dispatch: Deferred to <ticket>: <reason>", only for a NIT, and after you created that follow-up ticket'
  TICKET="$1" BRANCH="$(sget "$1" branch)" WORKTREE="$(sget "$1" worktree)" \
    GH_REPO="$GH_REPO" BASE_BRANCH="$BASE_BRANCH" GATES="$GATES" awk '
    BEGIN { n = split("TICKET BRANCH WORKTREE GH_REPO BASE_BRANCH GATES", keys, " ") }
    {
      for (i = 1; i <= n; i++) {
        mark = "@@" keys[i] "@@"; out = ""
        while (at = index($0, mark)) {
          out = out substr($0, 1, at - 1) ENVIRON[keys[i]]
          $0 = substr($0, at + length(mark))
        }
        $0 = out $0
      }
      print
    }' "$PROMPT_FILE"
  printf '\nTicket %s:\n\n' "$1"
  cat "$TICKETS/$1.md"
  cat << END

An earlier session may have started this ticket. Check the worktree, the branch and its pull request first. Keep existing
commits and uncommitted changes, do not repeat finished work, and never open a second pull request.

Before you write any other code, list the edge cases of every input that the change parses or matches: empty, missing,
nested, defaults, renamed or deleted, and unusual valid forms. Then write a test for each one, and only then the
implementation. Put the table into the description of the pull request in this form, and keep both in step:

## Edge cases

| Input | Case | Expected behavior | Test |
| --- | --- | --- | --- |
| \`LIMIT\` in the config | empty | the default applies | \`test_empty_limit\` |

The last column names each covering test in backticks, exactly as a line that the pull request adds has it. A test that
was there before does not count, so list the cases that one covers in a sentence below the table, after an empty line.
If the change parses and matches no input, or if tests that were there before cover every case, write "None: <reason>"
below the heading instead of the table, and name these tests in the reason. The engine does not mark the pull request ready
without this, so you may always edit the description to add or correct it.

Open the pull request as a draft, with "gh pr create --draft", and leave it a draft. The engine marks it ready after its
own check of the reported head. If it is ready already, a person may have decided that, so do not make it a draft unless
you push. If its description says that the engine opened it, replace the title and the description with your own when you push.

Every push starts CI and can start a review, and both cost money. So handle what CI and the AI review find in rounds:

- Before you fix any of it, wait until the checks and the review at the head have ended. Then collect every open finding
  and every failed check, and put all fixes into one push. Never push only some of them.
- These findings block: ${labels//,/, }. Fix each one. Except for a DEFECT, you can instead answer it with a concrete
  reason why it needs no change.
- Only a commit settles a DEFECT: a fix, or, if you dispute it, a committed test that pins the disputed behavior. An answer
  or a resolved thread without a later commit leaves it open.
- A NIT that does not block never justifies a push or a new review. If you push for another reason, fix the NITs that are
  cheap and in scope in the same push. Answer the others in one line.
- Ask for a new review only after that push. If answers are enough, do not push, do not ask for a review, do not edit the
  pull request, and report the same head again. They are never enough while the verdict of the review at the head is BLOCK.
  If no DEFECT is open then, answer the findings and ask for one new review of the same head.
- Go on with fixes and full reviews while each review finds fewer DEFECTs than the one before. A git hook refuses the next
  push, and the engine parks the ticket, if a DEFECT that was already reported is back, if the count did not drop, or after
  $REVIEW_CAP reviews in total, local ones and those of the CI. If the hook does, end with "DISPATCH_RESULT: parked review-cap".
- The ticket may push $CI_CAP heads in total, and a git hook refuses the next one. If it does, end with
  "DISPATCH_RESULT: parked review-cap".

Answer each finding in its thread, and then resolve the thread (resolveReviewThread). If it is not in a thread, write a
comment on the pull request with the link to the comment with the finding. Start the answer with one of these:
- "🤖 dispatch: Fixed in <commit sha>:", after the push. Only a commit that you made after the finding counts.
  For a DEFECT that you dispute, name the commit with the test, and say why the finding is wrong.
- "🤖 dispatch: No change: <reason>", but not for a DEFECT$defer

A person can comment too, in a thread, on the pull request or in a review. Make the change or answer, and put every change
into the same push as the fixes. Reply in the thread, and resolve it when the comment is addressed. If the comment is not in
a thread, reply with a comment on the pull request that has the link to it. If answers are enough, push nothing. Start every
comment that you write with "🤖 dispatch:", because the engine takes any other one for that of a person.

The engine does not mark the pull request ready while a finding that blocks has no such answer. It refuses the result
"ready" while the verdict of the review at the head is BLOCK. If that head has had a round for this, it parks the ticket.

END
  if [ -n "$LOCAL_REVIEW" ]; then cat << 'END'
Every push first runs the review of the CI on the pushed commit, and is refused if that finds a DEFECT. So run your other
checks before it, and give the push command a timeout of 1800000 ms. A refused push prints the findings. Fix all of them
and commit before you push again. If a DEFECT is wrong, commit a test that pins the behavior, and give the reason in the
commit message, which the review reads. Do not use --no-verify, because the pull request then stays a draft.
If the engine opened the pull request, it pushed the branch without this review. If you have not pushed a commit since
then, make one, if need be with --allow-empty, and push it before you report ready.

END
  else
    cat << 'END'
If you review the diff yourself before a push, commit first, and then only run "$DISPATCH_ENGINE/self-review.sh". It can
take 25 minutes, so run it in the background and wait for it. It allows one review before each push, and a second one only
if the first found something that blocks and your fix changed the diff. If it refuses, go on without another review.

END
    [ -z "$HIGH_RISK_PATHS" ] || cat << 'END'
If the diff is high-risk, you can run "$DISPATCH_ENGINE/self-review.sh" interrogate in the background before the push. This
is a review by several models. It counts as one review, and the script refuses it if the diff is not high-risk.

END
  fi
  printf 'Do not review the diff in any other way, also not with subagents.\n\n'
  if [ -n "$(sget "$1" unparked)" ]; then
    printf '%s\n%s\n\n' "$(sget "$1" unparked)" "Look at it before anything else, because it can change what stopped the ticket."
  fi
  if [ -s "$STATE/$1.round" ]; then
    echo "This session is a fix round or a conflict round. This was open when it was queued. Handle all of it in this round:"
    echo
    cat "$STATE/$1.round"
    echo
  fi
  cat << 'END'
This is a headless session: the process exits when your turn ends. End your final message with one line, exactly one of:
DISPATCH_RESULT: ready <pr-number> <full-head-sha>
DISPATCH_RESULT: parked <rule>
DISPATCH_RESULT: stuck <short reason>

Use parked if a rule stops you and another attempt would fail the same way. <rule> is exactly one of:
- review-cap: the reviews make no progress, or the ticket has used all the reviews or pushes that it may have
- size-limit: the change is larger than the project allows
- nit-hold: only minor review findings are left, and the project does not let you go on
- awaiting-human: <question>: a person must decide or do something first. Ask in one short line without secrets, because
  the pull request shows it
- blocked-by:<ticket>: another ticket must be finished first
Use stuck for every other problem.
END
}
new_uuid() {
  perl -e 'printf "%04x%04x-%04x-4%03x-a%03x-%04x%04x%04x",
    map { int rand $_ } 65536, 65536, 65536, 4096, 4096, 65536, 65536, 65536'
}
launch() { # <ticket>
  local t="$1" n=1 base session flag=--resume
  while [ -e "$LOGS/$t-$n.prompt.md" ]; do n=$((n + 1)); done
  base="$LOGS/$t-$n"
  write_prompt "$t" > "$base.prompt.md"
  sset "$t" edge_cases 1
  # Without the guard, job.sh does not start the session.
  install_push_guard "$t" 2>> "$DISPATCH_HOME/dispatch.log" || log "$t: could not install the push guard"
  rm -f "${STATE:?}/${t:?}.exit"
  session="$(sget "$t" session)"
  if [ -z "$(sget "$t" began)" ]; then
    flag=--session-id
    session="$(new_uuid)"
    sset "$t" session "$session"
  fi
  sset "$t" attempt "$n"
  sset "$t" log "$base.jsonl"
  sset "$t" pid ""
  sset "$t" budget ""
  sset "$t" progress ""
  sset "$t" commit ""
  stop_reason "$t" > /dev/null
  sset "$t" reason ""
  rm -f "${DISPATCH_HOME:?}/push-guard/${t:?}/refused"
  set_status "$t" running
  [ -z "$SLOT_DIR" ] || echo "$session" > "$SLOT"
  # nohup and /dev/null: the job outlives the loop and never shares its stdin.
  DISPATCH_ENGINE="$ENGINE" BUILD_LOCK="$BUILD_LOCK" DISPATCH_BASE_BRANCH="$BASE_BRANCH" \
    DISPATCH_CI_CAP="$CI_CAP" DISPATCH_REVIEW_CAP="$REVIEW_CAP" DISPATCH_REVIEW_CONTRACT="$REVIEW_CONTRACT" DISPATCH_PERMISSION_MODE="$PERMISSION_MODE" \
    DISPATCH_HIGH_RISK_PATHS="${HIGH_RISK_PATHS//$'\n'/ }" \
    DISPATCH_BLOCKING_LABELS="$(printf '%s\n' "$FINDING_LABELS" | sed -e '/^$/d' -e '/^NIT$/d' | paste -s -d , -)" \
    DISPATCH_LOCAL_REVIEW="$LOCAL_REVIEW" DISPATCH_REVIEWS="$STATE/$t.reviews" DISPATCH_GH_REPO="$GH_REPO" \
    DISPATCH_PUSH_GUARD="$DISPATCH_HOME/push-guard/$t" nohup "$BASH" "$ENGINE/job.sh" "$t" \
    "$(sget "$t" worktree)" "$base" "$STATE/$t.exit" "$MODEL" "$PERMISSION_MODE" \
    "$flag" "$session" "$MAX_TURNS" "$MODE" "$AUTO_COMPACT_WINDOW" < /dev/null >> "$LOGS/job-wrapper.log" 2>&1 3<&- &
  sset "$t" pid "$!"
  log "$t: launched attempt $n, pid $!, $flag $session, auto-compact window $AUTO_COMPACT_WINDOW"
}
finish_job() { # <ticket> [why the engine stopped it]
  local t="$1" file code result session block why n capped="" detail="" refused="$DISPATCH_HOME/push-guard/$1/refused"
  file="$(sget "$t" log)"
  code="$(cat "$STATE/$t.exit" 2>/dev/null)"
  result="$(jq -rR 'fromjson? | objects | select(.type == "result") | .result // empty' "$file" 2>/dev/null |
    sed -n 's/^[[:space:]]*DISPATCH_RESULT:[[:space:]]*//p' | tail -n 1)"
  # Claude can resume a session once it has begun. Keep it if a later attempt fails before Claude opens it.
  session="$(jq -rR 'fromjson? | objects | select(.subtype == "init") | .session_id // empty' "$file" \
    2>/dev/null | head -n 1)"
  if [ -n "$session" ]; then
    sset "$t" session "$session"
    sset "$t" began 1
  elif grep -qsF "No conversation found" "${file%.jsonl}.stderr"; then
    sset "$t" began ""
  fi
  sset "$t" exit_code "${code:-unknown}"
  sset "$t" result "$result"
  block="$(rule_block "$result")"
  if [[ "$block" = blocked-by:* && " $(sget "$t" unblocked) " = *" ${block#*:} "* ]]; then
    # Without this, a session that does not accept that its blocker is finished would run again and again.
    detail="$(reason_text blocker-again "${block#*:}")" block=awaiting-human
  fi
  reviews "$t" fetch "$GH_REPO" "$(sget "$t" branch)" # if it fails, the next push or pass tries again
  if [ -e "$refused" ]; then
    why="$(reason_text push-refused "$CI_CAP")"
    [ ! -s "$refused" ] || why="a push was refused because $(cat "$refused")"
    # Reviews without progress count, whatever the session reported. Over a cap, another session could not push either.
    if [[ "$why" = *DEFECT* ]]; then block=review-cap detail="$why"
    elif [ "${block:-review-cap}" = review-cap ]; then capped=review-cap detail="$why"; fi
  elif [ "$block" = review-cap ]; then detail="$(reviews "$t" stop)"; fi
  if [ "$block" = awaiting-human ] && [ -z "$detail" ]; then
    # What the person must decide is the rest of the line.
    detail="$(printf '%s' "$result" | perl -pe '
      s/^(parked|stuck)([\s:,;]|\.(?=\s|$))*//i; s/^[\s:.]*awaiting-human\.?(?=[\s,;:]|$)([\s:,;]|\.(?=\s|$))*//i')"
  fi
  if [ -z "$block" ] && [ "${code:-0}" = 0 ] && [[ "$result" =~ ^ready\ ([0-9]+)\ [0-9a-f]{40}$ ]] &&
    ! refuse_ready "$t" "${BASH_REMATCH[1]}"; then
    rm -f "${STATE:?}/${t:?}.round"
    sset "$t" unparked ""
    set_status "$t" "done"
    log "$t: done: $result"
  elif [ "$(sget "$t" status)" = waiting ]; then # refuse_ready has queued a round
    sset "$t" unparked ""
  elif [ -n "$block$capped" ]; then
    block="${block:-$capped}"
    # Another attempt would fail the same way, so this uses no resume. If a step fails, the next pass comes here again.
    if ! park "$t" "$block" "$detail"; then
      because "$t" "could not park it yet; see dispatch.log"
      return 0
    fi
    log "$t: the session reported: $result"
  elif [ "${result#stuck }" != "$result" ]; then
    sset "$t" unparked ""
    mark_stuck "$t" session "${result#stuck }"
  else
    why="${2:-$(reason_text no-result "${code:-unknown}")}"
    check_reason "$t" waiting "$why" # also before the ticket gets stuck, because that reason contains this one
    n="$(sget "$t" resumes)"
    if [ "${n:-0}" -ge "$MAX_RESUMES" ]; then
      mark_stuck "$t" no-resumes "$why" "${n:-0}"
    else
      draft_before "$t" resume-queued "$why"
      sset "$t" resumes "$((${n:-0} + 1))"
      sset "$t" reason "$why"
      set_status "$t" waiting
      log "$t: will resume: $why"
    fi
  fi
  rm -f "${STATE:?}/${t:?}.exit"
}
unchanged_for() { # <ticket> <key> <value> <now> <seconds>; true if <value> has been the same for that long
  local last since
  # The state holds the last value and the time at which it was first seen.
  read -r last since <<< "$(sget "$1" "$2")"
  # The clock restarts at zero when the machine does.
  if [ "$3" != "$last" ] || [ "$4" -lt "$since" ]; then
    sset "$1" "$2" "$3 $4"
    return 1
  fi
  [ "$(($4 - since))" -ge "$5" ]
}
stop_reason() { # <ticket>; prints why its session must be stopped, or nothing. The first call starts the timers.
  # State keys: budget is for JOB_BUDGET, progress (the log size) for STALL_TIMEOUT, commit for PROGRESS_TIMEOUT.
  local t="$1" now size head
  # A clock that stops while the machine sleeps, so that waking up does not look like a stall.
  now="$(perl -MTime::HiRes=clock_gettime -e 'print int(clock_gettime($^O eq "darwin" ? 8 : 1))')"
  [ -n "$now" ] || return 0
  size="$(wc -c 2>/dev/null < "$(sget "$t" log)" | tr -d ' ')"
  # The ticket's branch and not HEAD, because a checkout is not progress.
  head="$(git -C "$REPO_DIR" rev-parse -q --verify "refs/heads/$(sget "$t" branch)" 2>/dev/null)"
  if unchanged_for "$t" budget "$(sget "$t" attempt)" "$now" "$JOB_BUDGET"; then
    reason_text over-budget "$JOB_BUDGET"
  elif unchanged_for "$t" progress "${size:-0}" "$now" "$STALL_TIMEOUT"; then
    reason_text no-output "$STALL_TIMEOUT"
  # If git cannot read the branch, that is neither a commit nor a stall.
  elif [ -n "$head" ] && unchanged_for "$t" commit "$head" "$now" "$PROGRESS_TIMEOUT"; then
    reason_text no-commits "$PROGRESS_TIMEOUT"
  fi
}
reap() {
  local t why job session
  for t in $(tickets_with_state); do
    [ "$(sget "$t" status)" = running ] || continue
    why=""
    if [ ! -f "$STATE/$t.exit" ]; then
      session="$(sget "$t" session)"
      if [ -n "$session" ]; then
        # Not by a path: ps can escape its characters.
        job="$(find_pids "/job.sh $t " " $session")"
      else # started by an engine version that did not save the session
        job="$(sget "$t" pid)"
        process_matches "$job" "job.sh $t " || job=""
      fi
      if [ -n "$job" ]; then
        why="$(stop_reason "$t")"
        [ -n "$why" ] || continue
        log "$t: stopping the session: $why"
      fi
      # The session can outlive job.sh. It must not run next to the one that replaces it.
      [ -z "$session" ] || session="$(find_pids " -p --" " $session ")"
      # shellcheck disable=SC2086
      "$ENGINE/kill-tree.sh" $job $session || { log "$t: could not stop the session; will retry"; continue; }
    fi
    finish_job "$t" "$why"
  done
}
retry_incomplete() { # a restart gives every unfinished ticket its full number of resumes again
  local t
  for t in $(tickets_with_state); do
    case "$(sget "$t" status)" in
      running | waiting) sset "$t" resumes 0 ;;
      stuck)
        [ ! -e "$STATE/$t.held" ] || continue
        sset "$t" resumes 0
        [ -z "$(sget "$t" branch)" ] || draft_before "$t" retry-queued
        set_status "$t" waiting
        log "$t: retrying after a restart; it was stuck: $(sget "$t" reason)"
        ;;
    esac
  done
}

cleanup_is_running() {
  local f
  for f in "$STATE"/cleaning.*; do
    if process_matches "${f##*.}" dispatch.sh; then return 0; fi
  done
  return 1
}

# ---------- commands ----------
repo_claude() { # <seconds> <args...>; runs claude in REPO_DIR, because a project can have skills and plugins of its own
  (
    # shellcheck source=/dev/null
    . "$ENGINE/subscription-only.sh" || exit
    cd "$REPO_DIR" && exec perl -e 'alarm shift; exec @ARGV' "$1" claude "${@:2}" 2>> "$DISPATCH_HOME/dispatch.log"
  )
}
has_mode() { # whether claude has the skill of MODE; stops the engine if claude does not answer
  local commands
  # The first event of a session lists its commands. /usage needs no model, so this uses no tokens.
  commands="$(echo /usage | repo_claude 60 -p --no-session-persistence --settings '{"disableAllHooks":true}' \
    --output-format stream-json --verbose |
    jq -rR 'fromjson? | objects | select(.subtype == "init") | .slash_commands[]?')"
  [ -n "$commands" ] || die "could not ask claude in $REPO_DIR for its skills, to check MODE; see dispatch.log"
  # The skill of a plugin is listed as plugin:skill, and claude also accepts it without the plugin.
  case $'\n'"$commands"$'\n' in *[$'\n':]"${MODE#/}"$'\n'*) return 0 ;; esac
  return 1
}
mode_plugins() { # prints "plugin@marketplace<tab>source" for each enabled plugin of the project that can have the skill of MODE
  local settings="$REPO_DIR/.claude/settings.json"
  [ -f "$settings" ] || return 0
  # The source is empty unless "marketplace add" can take all of it as its one argument. Otherwise claude would rewrite
  # the settings file, or take a relative path for a GitHub repository.
  jq -r --arg mode "${MODE#/}" '
    def argument:
      (.ref // "" | if . == "" then . else "#" + . end) as $ref | del(.ref)
      | if . == {source: "github", repo} then .repo + $ref
        elif . == {source: "git", url} and (.url | endswith(".git")) then .url + $ref
        elif $ref == "" and (. == {source: "directory", path} or . == {source: "file", path})
          and (.path | startswith("/")) then .path
        else "" end;
    .extraKnownMarketplaces as $markets | .enabledPlugins // {} | to_entries[] | select(.value) | .key
    | split("@") as [$plugin, $market] | select(($mode | contains(":") | not) or ($mode | startswith($plugin + ":")))
    | [., ($markets[$market // ""].source // {} | argument)] | @tsv' "$settings" 2>> "$DISPATCH_HOME/dispatch.log"
}
check_mode() { # stops the engine if claude does not have the skill of MODE; a session would only ignore the command
  local plugin source
  if [ -z "$MODE" ] || has_mode; then return 0; fi
  # Claude enables the plugins of a project's settings, but does not install them. The project scope covers the
  # worktrees too, and changes nothing for the other projects of the user.
  while IFS=$'\t' read -r plugin source; do
    log "MODE $MODE is missing: installing plugin $plugin"
    if [ -n "$source" ]; then
      repo_claude 300 plugin marketplace add "$source" --scope project < /dev/null
    else
      log "not adding the marketplace of $plugin: the settings have no source for it that the engine can add"
    fi
    repo_claude 300 plugin install "$plugin" --scope project < /dev/null
    if has_mode; then return 0; fi
  done < <(mode_plugins) >> "$DISPATCH_HOME/dispatch.log"
  die "claude has no skill for MODE $MODE in $REPO_DIR. Install it there or for the user, enable its plugin in" \
    ".claude/settings.json there (dispatch.log has the errors of an install), or set MODE in the config"
}
create_folders() {
  mkdir -p "$TICKETS" "$STATE" "$LOGS" "$EVENTS" "$RULES" "$WORKTREE_ROOT" ${SLOT_DIR:+"$SLOT_DIR"} ||
    die "could not create the state directories"
}
run() { # <run|once>
  local tool pid stop="" retry="$1"
  for tool in claude gh git jq perl ${LOCAL_REVIEW:+node} ${LINEAR_API_KEY:+curl} ${DISPATCH_WEBHOOK_URL:+curl}; do
    command -v "$tool" > /dev/null || die "$tool is not on PATH"
  done
  # The shared review is written in TypeScript.
  [ -z "$LOCAL_REVIEW" ] || [ "$(node -p process.features.typescript)" = strip ] || die "LOCAL_REVIEW needs Node.js 22.18 or later"
  if [ -n "$DISPATCH_WEBHOOK_URL$DISPATCH_WEBHOOK_SECRET" ]; then
    # Not in load_config, because the other commands must also work in a shell that does not have the secret.
    # Both go into a curl config or a pipe, where a quote or a line break would end them early.
    [[ "$DISPATCH_WEBHOOK_URL" =~ ^https://[^[:space:]\"\\]+$ ]] || die "DISPATCH_WEBHOOK_URL must be an https URL"
    [[ "$DISPATCH_WEBHOOK_SECRET" =~ ^[^[:cntrl:]]+$ ]] || die "DISPATCH_WEBHOOK_SECRET must be one line of text"
    perl -MDigest::SHA -e 1 2> /dev/null || die "the webhook needs the perl module Digest::SHA"
  fi
  [ -z "$PULL_LABEL" ] || [ -n "$LINEAR_API_KEY" ] || die "PULL_LABEL needs LINEAR_API_KEY in the environment"
  create_folders
  check_mode # can take minutes, so it must not come between the search for another dispatcher and the pid file
  pid="$(loop_pid)"
  [ -z "$pid" ] || die "already running as pid $pid"
  rm -f "${PIDFILE:?}"
  (set -o noclobber; echo "$$" > "$PIDFILE") 2>/dev/null || die "another dispatcher is starting"
  trap 'rm -f "${PIDFILE:?}"' EXIT
  { printf '%s\n' "$CONFIG_TEXT" > "$LOADED_CONFIG.tmp" && mv -f "$LOADED_CONFIG.tmp" "$LOADED_CONFIG"; } ||
    die "could not save the config"
  # Only a flag: exiting inside launch could lose the pid of a new job.
  trap 'stop=1' TERM INT
  exec < /dev/null
  log "$1: start, pid $$, max $MAX_JOBS jobs, dispatch.sh cksum $(cksum < "$ENGINE/dispatch.sh")"
  while [ -z "$stop" ]; do
    echo "$$" > "$STATE/busy"
    if ! cleanup_is_running; then
      [ "$retry" != run ] || retry_incomplete
      retry=""
      rm -f "${STATE:?}/merged-prs.json"
      check_prs
      reap
      file_rules
      pull_tickets
      place_tickets
      fill_slots
      send_events
    fi
    rm -f "${STATE:?}/busy"
    [ "$1" = run ] || break
    sleep "$LOOP_SLEEP" > /dev/null 2>&1 &
    wait "$!"
  done
  log "$1: stop, pid $$"
}
status() {
  local t pid
  pid="$(loop_pid)"
  echo "loop: ${pid:-not running}"
  echo "running: $(running_count) of $MAX_JOBS"
  echo "queued: $(queue_lines | tr '\n' ' ')"
  echo "held: $(for t in "$STATE"/*.held; do [ ! -e "$t" ] || basename "$t" .held; done | tr '\n' ' ')"
  echo "parked: $(for t in $(tickets_with_state); do
    [ "$(sget "$t" status)" != parked ] || printf '%s (%s) ' "$t" "$(park_note "$t")"
  done)"
  for t in $(tickets_with_state); do
    printf '%s %s attempt=%s pid=%s branch=%s %s %s\n' "$t" "$(sget "$t" status | grep . || echo queued)" "$(sget "$t" attempt)" \
      "$(sget "$t" pid)" "$(sget "$t" branch)" "$(reviews "$t" status)" "$(sget "$t" reason)"
  done
}
cleanup() { # <ticket>; removes the worktree and forgets the ticket, never discards work
  local t wt branch
  t="$(norm_ticket "$1")"
  if [ -z "$t" ] || [ ! -f "$STATE/$t.state" ]; then die "no state for ticket '$1'"; fi
  # A pass must not start the ticket meanwhile. Each side writes its own file before it looks for the
  # other's, so at least one of them sees the other.
  : > "$STATE/cleaning.$$"
  trap 'rm -f "${STATE:?}/cleaning.$$"' EXIT
  while [ -e "$STATE/busy" ] && [ -n "$(loop_pid)" ]; do sleep 0.2; done
  [ "$(sget "$t" status)" != running ] || die "$t is still running"
  wt="$(sget "$t" worktree)"
  branch="$(sget "$t" branch)"
  if [ -n "$wt" ] && [ -d "$wt" ]; then
    git -C "$REPO_DIR" worktree remove "$wt" || die "$t: worktree left in place: $wt"
  fi
  if [ -n "$branch" ] && git -C "$REPO_DIR" show-ref --verify -q "refs/heads/$branch"; then
    if [ -z "$(git -C "$REPO_DIR" rev-list -n 1 "$branch" --not --remotes)" ]; then
      git -C "$REPO_DIR" branch -q -D "$branch"
    else
      echo "$t: kept local branch $branch because it has unpushed commits"
    fi
  fi
  show_unparked "$t" || echo "$t: could not end the commit status dispatch/state, which still says that the ticket is parked"
  check_transition "$t" removed
  rm -rf "${DISPATCH_HOME:?}/push-guard/${t:?}"
  withdraw_ready "$t"
  if [ -f "$STATE/$t.reviews" ]; then
    # Kept outside the state, to compare it with findings.jsonl. If the ticket is queued again, its local reviews start again.
    cat "$STATE/$t.reviews" >> "$DISPATCH_HOME/local-reviews.jsonl" && rm -f "${STATE:?}/$t.reviews"
  fi
  rm -f "${STATE:?}/${t:?}.state" "${STATE:?}/$t.round" "${STATE:?}/$t.ci-reviews" "${STATE:?}/$t".*reviews.damaged
  log "$t: cleaned up"
}

set_hold() { # <hold|release> <ticket>
  local t
  t="$(norm_ticket "$2")"
  [ -n "$t" ] || die "not a $LINEAR_TEAM ticket: '$2'"
  # A file of its own, because the running loop rewrites the ticket's state file.
  if [ "$1" = hold ]; then
    mkdir -p "$STATE" && : > "$STATE/$t.held"
  else
    rm -f "${STATE:?}/$t.held"
  fi || die "$t: could not $1"
  log "$t: $1"
}

usage="usage: dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>"
[ "$#" -ge 2 ] || die "$usage"
load_config "$1" "$2"
case "$2" in
  install)
    create_folders
    : >> "$QUEUE" || die "could not create $QUEUE"
    ;;
  run | once) run "$2" ;;
  status) status ;;
  cleanup) cleanup "${3:-}" ;;
  hold | release) set_hold "$2" "${3:-}" ;;
  *) die "$usage" ;;
esac
exit
