#!/usr/bin/env bash
# dispatch.sh <config> run|once|status|cleanup <ticket>
# Runs queued tickets as headless Claude sessions, one git worktree each. See README.md.
# Must work under macOS bash 3.2 and with BSD tools.
set -u
umask 077
export GIT_TERMINAL_PROMPT=0

ENGINE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

die() { echo "dispatch: $*" >&2; exit 1; }
log() { printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >> "$DISPATCH_HOME/dispatch.log"; }

load_config() { # <file>
  local key
  # Clear the keys first so that only the config file can set them.
  unset LINEAR_TEAM GH_REPO REPO_DIR DISPATCH_HOME WORKTREE_ROOT PROMPT_FILE GATES \
    BASE_BRANCH BRANCH_PREFIX MAX_JOBS MODEL PERMISSION_MODE BUILD_LOCK LOOP_SLEEP
  [ -f "$1" ] || die "config file not found: $1"
  CONFIG_DIR="$(cd "$(dirname "$1")" && pwd)"
  # shellcheck source=/dev/null
  . "$CONFIG_DIR/$(basename "$1")" || die "could not load config: $1"

  for key in LINEAR_TEAM GH_REPO REPO_DIR DISPATCH_HOME WORKTREE_ROOT PROMPT_FILE GATES; do
    [ -n "${!key:-}" ] || die "config: $key is required"
  done
  : "${BASE_BRANCH:=main}" "${BRANCH_PREFIX:=dispatch}" "${MAX_JOBS:=1}" "${MODEL:=opus}"
  : "${PERMISSION_MODE:=bypassPermissions}" "${BUILD_LOCK:=}" "${LOOP_SLEEP:=30}"
  for key in REPO_DIR DISPATCH_HOME WORKTREE_ROOT PROMPT_FILE BUILD_LOCK; do
    case "${!key}" in /* | '') ;; *) die "config: $key must be an absolute path" ;; esac
  done
  for key in MAX_JOBS LOOP_SLEEP; do
    [[ "${!key}" =~ ^[1-9][0-9]*$ ]] || die "config: $key must be a positive integer"
  done
  [[ "$LINEAR_TEAM" =~ ^[A-Z][A-Z0-9]*$ ]] || die "config: LINEAR_TEAM must be an uppercase team key"
  [ -r "$PROMPT_FILE" ] || die "config: cannot read PROMPT_FILE $PROMPT_FILE"
  git -C "$REPO_DIR" rev-parse --git-dir > /dev/null 2>&1 || die "config: REPO_DIR is not a git repository"

  QUEUE="$DISPATCH_HOME/queue.txt"
  TICKETS="$DISPATCH_HOME/tickets"
  STATE="$DISPATCH_HOME/state"
  LOGS="$DISPATCH_HOME/logs"
  PIDFILE="$DISPATCH_HOME/dispatch.pid"
}

# ---------- ticket state: one key=value file per ticket ----------
sget() { # <ticket> <key>
  [ -f "$STATE/$1.state" ] || return 0
  sed -n "s/^$2=//p" "$STATE/$1.state"
}
sset() { # <ticket> <key> <value>
  local f="$STATE/$1.state"
  { [ ! -f "$f" ] || grep -v "^$2=" "$f"; printf '%s=%s\n' "$2" "$3"; } > "$f.tmp"
  mv -f "$f.tmp" "$f"
}
tickets_with_state() {
  local f
  for f in "$STATE"/*.state; do [ ! -f "$f" ] || basename "$f" .state; done
}
mark_stuck() { # <ticket> <reason>
  sset "$1" reason "$2"
  sset "$1" status stuck
  log "$1: stuck: $2"
}
process_matches() { # <pid> <text>; checks the command line because the OS reuses pids
  [ -n "$1" ] || return 1
  case "$(ps -ww -o command= -p "$1" 2>/dev/null)" in *"$2"*) return 0 ;; esac
  return 1
}
loop_pid() {
  local pid
  pid="$(cat "$PIDFILE" 2>/dev/null)"
  if process_matches "$pid" dispatch.sh; then echo "$pid"; fi
}

# ---------- queue ----------
norm_ticket() { # "ABC-12", "abc-12" or "12" -> ABC-12; prints nothing if invalid
  local t
  t="$(printf '%s' "$1" | tr -d '[:space:]' | tr '[:lower:]' '[:upper:]')"
  t="${t#"$LINEAR_TEAM"-}"
  if [[ "$t" =~ ^[1-9][0-9]*$ ]]; then echo "$LINEAR_TEAM-$t"; fi
}
queue_lines() { [ ! -f "$QUEUE" ] || LC_ALL=C awk '!/^[[:space:]]*(#|$)/' "$QUEUE"; }
drop_line() { # removes the first line equal to <line>
  LINE="$1" LC_ALL=C awk '!done && $0 == ENVIRON["LINE"] { done = 1; next } { print }' "$QUEUE" > "$QUEUE.tmp" &&
    mv -f "$QUEUE.tmp" "$QUEUE"
}
running_count() {
  local t n=0
  for t in $(tickets_with_state); do [ "$(sget "$t" status)" != running ] || n=$((n + 1)); done
  echo "$n"
}
fill_slots() {
  local line t rc
  while [ "$(running_count)" -lt "$MAX_JOBS" ]; do
    line="$(queue_lines | head -n 1)"
    [ -n "$line" ] || return 0
    t="$(norm_ticket "$line")"
    if [ -z "$t" ]; then
      log "queue: ignoring a line that is not a $LINEAR_TEAM ticket"
    elif [ -n "$(sget "$t" status)" ]; then
      log "queue: $t is already $(sget "$t" status); not launched again"
    else
      prepare_worktree "$t"; rc=$?
      if [ "$rc" = 2 ]; then return 0; fi # temporary failure: stays queued for the next pass
      if [ "$rc" = 0 ]; then launch "$t"; fi
    fi
    # Dropped only after the state is saved, so a crash cannot lose the ticket.
    drop_line "$line" || return 1
  done
}

# ---------- jobs ----------
prepare_worktree() { # <ticket>; 0 ready, 1 marked stuck, 2 temporary failure
  local t="$1" file="$TICKETS/$1.md" key slug branch wt prs
  if [ ! -s "$file" ]; then mark_stuck "$t" "no ticket file"; return 1; fi
  key="$(printf '%s' "$t" | tr '[:upper:]' '[:lower:]')"
  wt="$WORKTREE_ROOT/$key"
  if [ "$(sget "$t" worktree)" = "$wt" ] && [ -d "$wt" ]; then return 0; fi
  if [ -e "$wt" ]; then mark_stuck "$t" "$wt exists but was not created by the dispatcher"; return 1; fi
  slug="$(awk 'NF { print; exit }' "$file" | LC_ALL=C tr '[:upper:]' '[:lower:]' |
    LC_ALL=C sed -E 's/[^a-z0-9]+/-/g; s/^-//' | cut -c1-40 | sed 's/-$//')"
  branch="$BRANCH_PREFIX/$key-${slug:-ticket}"

  prs="$(gh pr list -R "$GH_REPO" --head "$branch" --state all --json state 2>> "$DISPATCH_HOME/dispatch.log" |
    jq '[.[] | select(.state != "CLOSED")] | length')"
  if [ -z "$prs" ]; then log "$t: could not list pull requests; will retry"; return 2; fi
  if [ "$prs" != 0 ]; then mark_stuck "$t" "a pull request already exists for $branch"; return 1; fi
  if ! git -C "$REPO_DIR" fetch -q origin 2>> "$DISPATCH_HOME/dispatch.log"; then
    log "$t: git fetch failed; will retry"; return 2
  fi

  sset "$t" worktree "$wt"
  sset "$t" branch "$branch"
  if git -C "$REPO_DIR" show-ref --verify -q "refs/heads/$branch"; then
    git -C "$REPO_DIR" worktree add -q "$wt" "$branch"
  else
    git -C "$REPO_DIR" worktree add -q --no-track -b "$branch" "$wt" "origin/$BASE_BRANCH"
  fi 2>> "$DISPATCH_HOME/dispatch.log" || { mark_stuck "$t" "git worktree add failed; see dispatch.log"; return 1; }
}
write_prompt() { # <ticket>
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
  cat << 'END'

This is a headless session: the process exits when your turn ends. End your final message with one line, exactly one of:
DISPATCH_RESULT: ready <pr-number> <full-head-sha>
DISPATCH_RESULT: stuck <short reason>
END
}
launch() { # <ticket>
  local t="$1" n=1 base
  while [ -e "$LOGS/$t-$n.prompt.md" ]; do n=$((n + 1)); done
  base="$LOGS/$t-$n"
  write_prompt "$t" > "$base.prompt.md"
  rm -f "${STATE:?}/${t:?}.exit"
  sset "$t" attempt "$n"
  sset "$t" log "$base.jsonl"
  sset "$t" pid ""
  sset "$t" status running
  # nohup and /dev/null: the job outlives the loop and never shares its stdin.
  DISPATCH_ENGINE="$ENGINE" BUILD_LOCK="$BUILD_LOCK" nohup "$BASH" "$ENGINE/job.sh" "$t" \
    "$(sget "$t" worktree)" "$base" "$STATE/$t.exit" "$MODEL" "$PERMISSION_MODE" \
    < /dev/null >> "$LOGS/job-wrapper.log" 2>&1 &
  sset "$t" pid "$!"
  log "$t: launched attempt $n, pid $!"
}
finish_job() { # <ticket>
  local t="$1" file code result
  file="$(sget "$t" log)"
  code="$(cat "$STATE/$t.exit" 2>/dev/null)"
  result="$(jq -rR 'fromjson? | objects | select(.type == "result") | .result // empty' "$file" 2>/dev/null |
    sed -n 's/^[[:space:]]*DISPATCH_RESULT:[[:space:]]*//p' | tail -n 1)"
  sset "$t" session "$(jq -rR 'fromjson? | objects | .session_id // empty' "$file" 2>/dev/null | head -n 1)"
  sset "$t" exit_code "${code:-unknown}"
  sset "$t" result "$result"
  if [ "$code" = 0 ] && [[ "$result" =~ ^ready\ [0-9]+\ [0-9a-f]{40}$ ]]; then
    sset "$t" status "done"
    log "$t: done: $result"
  elif [ "${result#stuck }" != "$result" ]; then
    mark_stuck "$t" "${result#stuck }"
  else
    mark_stuck "$t" "exit code ${code:-unknown} without a valid DISPATCH_RESULT"
  fi
  rm -f "${STATE:?}/${t:?}.exit"
}
reap() {
  local t
  for t in $(tickets_with_state); do
    [ "$(sget "$t" status)" = running ] || continue
    if [ ! -f "$STATE/$t.exit" ] && process_matches "$(sget "$t" pid)" "job.sh $t "; then continue; fi
    finish_job "$t"
  done
}

# ---------- commands ----------
run() { # <run|once>
  local tool pid stop=""
  for tool in claude gh git jq; do command -v "$tool" > /dev/null || die "$tool is not on PATH"; done
  mkdir -p "$TICKETS" "$STATE" "$LOGS" "$WORKTREE_ROOT" || die "could not create the state directories"
  pid="$(loop_pid)"
  [ -z "$pid" ] || die "already running as pid $pid"
  rm -f "${PIDFILE:?}"
  (set -o noclobber; echo "$$" > "$PIDFILE") 2>/dev/null || die "another dispatcher is starting"
  trap 'rm -f "${PIDFILE:?}"' EXIT
  # Only a flag: exiting inside launch could lose the pid of a new job.
  trap 'stop=1' TERM INT
  exec < /dev/null
  log "$1: start, pid $$, max $MAX_JOBS jobs, dispatch.sh cksum $(cksum < "$ENGINE/dispatch.sh")"
  while [ -z "$stop" ]; do
    reap
    fill_slots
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
  for t in $(tickets_with_state); do
    printf '%s %s attempt=%s pid=%s branch=%s %s\n' "$t" "$(sget "$t" status)" "$(sget "$t" attempt)" \
      "$(sget "$t" pid)" "$(sget "$t" branch)" "$(sget "$t" reason)"
  done
}
cleanup() { # <ticket>; removes the worktree and forgets the ticket, never discards work
  local t wt branch
  t="$(norm_ticket "$1")"
  if [ -z "$t" ] || [ ! -f "$STATE/$t.state" ]; then die "no state for ticket '$1'"; fi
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
  rm -f "${STATE:?}/${t:?}.state"
  log "$t: cleaned up"
}

usage="usage: dispatch.sh <config> run|once|status|cleanup <ticket>"
[ "$#" -ge 2 ] || die "$usage"
load_config "$1"
case "$2" in
  run | once) run "$2" ;;
  status) status ;;
  cleanup) cleanup "${3:-}" ;;
  *) die "$usage" ;;
esac
exit
