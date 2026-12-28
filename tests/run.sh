#!/usr/bin/env bash
# Runs every test_* function in its own directory, using the bash that runs this file for the engine.
# Usage: <bash> tests/run.sh [name filter]
# shellcheck disable=SC2016,SC2030,SC2031,SC2317,SC2329
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SHA=0123456789abcdef0123456789abcdef01234567

fail() { echo "    $*" >&2; exit 1; }
eq() { [ "$1" = "$2" ] || fail "expected '$2', got '$1'"; }
has() { grep -qF -- "$2" "$1" || fail "$1 does not contain '$2'"; }
eventually() { # <command...>
  local i=0
  until "$@"; do i=$((i + 1)); [ "$i" -lt 100 ] || fail "timed out: $*"; sleep 0.1; done
}

setup() {
  export STUB="$T/stub" HOME="$T/home" PATH="$ROOT/tests/stubs:$PATH"
  export GIT_CONFIG_NOSYSTEM=1 GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.com
  export GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.com
  mkdir -p "$STUB/release" "$HOME" "$T/d/tickets"
  git init -q --bare "$T/origin.git"
  git clone -q "$T/origin.git" "$T/repo" 2>/dev/null
  git -C "$T/repo" checkout -q -b main
  git -C "$T/repo" commit -q --allow-empty -m base
  git -C "$T/repo" push -q origin main
  echo 'Do @@TICKET@@ on @@BRANCH@@. Gate: @@GATES@@' > "$T/prompt.md"
  cat > "$T/config.sh" << END
LINEAR_TEAM=ABC
GH_REPO=example-owner/example-repo
REPO_DIR="$T/repo"
DISPATCH_HOME="$T/d"
WORKTREE_ROOT="$T/wt"
PROMPT_FILE="\$CONFIG_DIR/prompt.md"
GATES='make a && make "b|c" \\1'
LOOP_SLEEP=1
END
}
config() { printf '%s\n' "$@" >> "$T/config.sh"; }
dispatch() { "$BASH" "$ROOT/dispatch.sh" "$T/config.sh" "$@"; }
start_loop() { "$BASH" "$ROOT/dispatch.sh" "$T/config.sh" run & loop="$!"; }
stop_loop() { kill "$loop"; wait "$loop"; }
queue() { # <number...>
  local n
  for n in "$@"; do echo "Fix: the Thing #$n" > "$T/d/tickets/ABC-$n.md"; echo "$n" >> "$T/d/queue.txt"; done
}
state() { # <number> <key>
  [ ! -f "$T/d/state/ABC-$1.state" ] || sed -n "s/^$2=//p" "$T/d/state/ABC-$1.state"
}
started() { [ -f "$STUB/order" ] && [ "$(wc -l < "$STUB/order" | tr -d ' ')" = "$1" ]; }
release() { # <number> [exit code] [final message]
  printf '%s\n%s\n' "${2:-0}" "${3-All good.
DISPATCH_RESULT: ready 7 $SHA}" > "$T/release.tmp"
  mv -f "$T/release.tmp" "$STUB/release/ABC-$1"
}
finish() { release "$@"; eventually test -f "$T/d/state/ABC-$1.exit"; }

test_queue_order() {
  local n i=0
  queue 3 1 2
  printf '# comment\n\nnot a ticket \\1\nabc-5\r\nXYZ-9\n3\n' >> "$T/d/queue.txt"
  echo "last" > "$T/d/tickets/ABC-5.md"
  for n in 3 1 2 5; do
    i=$((i + 1))
    dispatch once; eventually started "$i"; finish "$n"
  done
  dispatch once
  eq "$(tr '\n' ' ' < "$STUB/order")" "ABC-3 ABC-1 ABC-2 ABC-5 "
  eq "$(grep -v '^#' "$T/d/queue.txt" | tr -d '\n')" ""
  has "$T/d/dispatch.log" "ABC-3 is already"
}
test_max_jobs() {
  config MAX_JOBS=2
  queue 1 2 3
  dispatch once; dispatch once; eventually started 2
  dispatch status > "$T/out"
  has "$T/out" "running: 2 of 2"; has "$T/out" "queued: 3"
  eq "$(state 3 status)" ""
  finish 1; dispatch once; eventually started 3
  eq "$(state 1 status) $(state 2 status) $(state 3 status)" "done running running"
}
test_worktree_lifecycle() {
  queue 1
  dispatch once; eventually started 1
  local wt="$T/wt/abc-1" branch="dispatch/abc-1-fix-the-thing-1"
  eq "$(cat "$STUB/calls/ABC-1/cwd")" "$wt"
  eq "$(git -C "$wt" branch --show-current)" "$branch"
  eq "$(git -C "$wt" rev-parse HEAD)" "$(git -C "$T/repo" rev-parse origin/main)"
  ! dispatch cleanup 1 2>/dev/null || fail "cleaned up a running job"
  finish 1; dispatch once
  touch "$wt/unsaved"
  ! dispatch cleanup 1 2>/dev/null || fail "cleaned up a dirty worktree"
  [ -f "$wt/unsaved" ] || fail "lost an uncommitted file"
  rm "${wt:?}/unsaved"
  dispatch cleanup ABC-1
  [ ! -e "$wt" ] || fail "worktree still exists"
  eq "$(git -C "$T/repo" branch --list "$branch")" ""
  eq "$(git -C "$T/repo" worktree list | wc -l | tr -d ' ')" 1
  eq "$(dispatch status | grep -c ABC-1)" 0
}
test_cleanup_keeps_unpushed_commits_for_requeue() {
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "local work"
  finish 1; dispatch once
  dispatch cleanup 1 > "$T/out"
  has "$T/out" "unpushed commits"
  queue 1
  dispatch once; eventually started 2
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s)" "local work"
  eq "$(state 1 attempt)" 2
}
test_foreign_directory_is_left_alone() {
  mkdir -p "$T/wt/abc-1"; touch "$T/wt/abc-1/mine"
  queue 1
  dispatch once
  eq "$(state 1 status)" stuck
  dispatch cleanup 1 || fail "could not forget the ticket"
  [ -f "$T/wt/abc-1/mine" ] || fail "removed a directory it did not create"
}
test_api_billing_never_reaches_child() {
  export ANTHROPIC_API_KEY=x ANTHROPIC_AUTH_TOKEN=x ANTHROPIC_BASE_URL=x CLAUDE_CODE_USE_BEDROCK=1
  export CLAUDE_CODE_USE_VERTEX=1 CLAUDE_CODE_USE_FOUNDRY=1 CLAUDE_CODE_OAUTH_TOKEN=x
  config 'export ANTHROPIC_API_KEY=from-config'
  queue 1
  dispatch once; eventually started 1
  ! grep -E '^(ANTHROPIC_|CLAUDE_CODE_USE_)' "$STUB/calls/ABC-1/env" || fail "billing variable reached claude"
  has "$STUB/calls/ABC-1/env" CLAUDE_CODE_OAUTH_TOKEN
}
test_model_and_prompt() {
  export MODEL=from-environment
  queue 1
  dispatch once; eventually started 1
  has "$STUB/calls/ABC-1/args" opus
  has "$STUB/calls/ABC-1/stdin" 'Do ABC-1 on dispatch/abc-1-fix-the-thing-1. Gate: make a && make "b|c" \1'
  has "$STUB/calls/ABC-1/stdin" "Fix: the Thing #1"
  has "$STUB/calls/ABC-1/stdin" "DISPATCH_RESULT: ready <pr-number>"
  finish 1
  config MODEL=other-model
  queue 2
  dispatch once; eventually started 2
  has "$STUB/calls/ABC-2/args" other-model
}
test_results() {
  config MAX_JOBS=5
  queue 1 2 3 4 5
  dispatch once; eventually started 5
  finish 1
  finish 2 0 "DISPATCH_RESULT: stuck needs a decision"
  finish 3 0 "I stopped early."
  finish 4 1
  kill "$(state 5 pid)"
  eventually eval '! kill -0 "$(state 5 pid)" 2>/dev/null'
  dispatch once
  eq "$(state 1 status) $(state 1 result) $(state 1 session)" "done ready 7 $SHA session-1"
  eq "$(state 2 status) $(state 2 reason)" "stuck needs a decision"
  eq "$(state 3 status) $(state 4 status) $(state 5 status)" "stuck stuck stuck"
  eq "$(state 5 exit_code)" unknown
}
test_temporary_failure_keeps_ticket_queued() {
  queue 1
  touch "$STUB/gh-down"; dispatch once
  eq "$(cat "$T/d/queue.txt")" 1
  rm "${STUB:?}/gh-down"; mv "$T/origin.git" "$T/away"; dispatch once
  eq "$(cat "$T/d/queue.txt")" 1
  mv "$T/away" "$T/origin.git"; dispatch once; eventually started 1
}
test_existing_pr_or_missing_ticket_is_stuck() {
  queue 1 2
  rm "${T:?}/d/tickets/ABC-1.md"
  echo '[{"state":"CLOSED"},{"state":"MERGED"}]' > "$STUB/prs.json"
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "stuck no ticket file"
  eq "$(state 2 status)" stuck
  [ ! -e "$STUB/order" ] || fail "launched a session"
}
test_jobs_survive_a_loop_restart() {
  local loop
  queue 1 2
  start_loop; eventually started 1
  ! dispatch once 2>/dev/null || fail "two dispatchers ran at once"
  has <(dispatch status) "loop: $loop"
  stop_loop
  [ ! -e "$T/d/dispatch.pid" ] || fail "pid file left behind"
  kill -0 "$(state 1 pid)" || fail "job stopped with the loop"
  start_loop; sleep 1.5
  started 1 || fail "a second job started over MAX_JOBS"
  release 1; eventually started 2
  eq "$(state 1 status)" "done"
  stop_loop
}
test_config_is_validated() {
  local key
  for key in LINEAR_TEAM GH_REPO REPO_DIR DISPATCH_HOME WORKTREE_ROOT PROMPT_FILE GATES; do
    grep -v "^$key=" "$T/config.sh" > "$T/partial.sh"
    ! env "$key=/ambient" "$BASH" "$ROOT/dispatch.sh" "$T/partial.sh" status 2> "$T/err" || fail "$key not required"
    has "$T/err" "$key is required"
  done
  config MAX_JOBS=0
  ! dispatch status 2> "$T/err" || fail "accepted MAX_JOBS=0"
}
test_build_lock() {
  local lock="$ROOT/build-lock.sh" i
  export BUILD_LOCK="$T/build.lock" T
  for i in 1 2 3 4; do
    "$BASH" "$lock" sh -c 'mkdir "$T/busy" || touch "$T/overlap"; sleep 0.2; rmdir "$T/busy"; echo x >> "$T/ran"' &
  done
  wait
  [ ! -e "$T/overlap" ] || fail "two holders at once"
  eq "$(wc -l < "$T/ran" | tr -d ' ')" 4
  "$BASH" "$lock" sh -c 'exit 7'; eq "$?" 7
  BUILD_LOCK="" "$BASH" "$lock" sh -c 'exit 8'; eq "$?" 8
}

echo "bash $BASH_VERSION"
failed=0
for name in $(declare -F | awk '{ print $3 }' | grep '^test_' | grep -e "${1:-.}"); do
  T="$(cd "$(mktemp -d)" && pwd -P)"
  if (setup && "$name"); then echo "ok   $name"; else echo "FAIL $name"; failed=1; fi
  # Let every remaining stub session exit before its directory is removed.
  for n in 1 2 3 4 5; do printf '0\n\n' > "$T/stub/release/ABC-$n"; done
  sleep 0.5
  rm -rf "${T:?}"
done
exit "$failed"
