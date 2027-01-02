#!/usr/bin/env bash
# Runs every test_* function in its own directory, using the bash that runs this file for the engine.
# Usage: [DISPATCH_IMPL=bash|kotlin] <bash> tests/run.sh [name filter]
# shellcheck disable=SC2016,SC2030,SC2031,SC2317,SC2329
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SHA=0123456789abcdef0123456789abcdef01234567
# The path below ROOT of the engine to test. The launcher of the Kotlin engine is a shell script too.
case "${DISPATCH_IMPL-bash}" in
  bash) ENGINE=dispatch.sh ;;
  kotlin) ENGINE=build/install/dispatch/bin/dispatch ;;
  *) echo "tests/run.sh: DISPATCH_IMPL must be bash or kotlin, not '$DISPATCH_IMPL'" >&2; exit 1 ;;
esac
GRACE=10 # half seconds that the processes of the last test have to end

fail() { echo "    $*" >&2; exit 1; }
eq() { [ "$1" = "$2" ] || fail "expected '$2', got '$1'"; }
has() { grep -qF -- "$2" "$1" || fail "$1 does not contain '$2'"; }
eventually() { # <command...>
  local i=0
  until "$@"; do i=$((i + 1)); [ "$i" -lt 500 ] || fail "timed out: $*"; sleep 0.02; done
}

setup() {
  export STUB="$T/stub" HOME="$T/home" PATH="$ROOT/tests/stubs:$PATH"
  export GIT_CONFIG_NOSYSTEM=1 GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.com
  export GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.com
  # The tests can run in a dispatched session, which has settings of its own engine.
  # A copy of the suite must not write to the summary of the CI job.
  unset GIT_CONFIG_COUNT BASH_MAX_TIMEOUT_MS LINEAR_API_KEY GITHUB_STEP_SUMMARY "${!DISPATCH_@}"
  mkdir -p "$STUB/release" "$STUB/linear" "$HOME" "$T/d/tickets"
  printf '%s\n' usage example-plugin:poteto-mode my-mode > "$STUB/commands"
  printf '#!/bin/sh\necho "$@" >> "%s/notified"\n' "$T" > "$T/notify"
  chmod +x "$T/notify"
  git init -q --bare "$T/origin.git"
  git -C "$T/origin.git" symbolic-ref HEAD refs/heads/main
  git clone -q "$T/origin.git" "$T/repo" 2>/dev/null
  git -C "$T/repo" checkout -q -b main
  echo 'Do @@TICKET@@ on @@BRANCH@@. Gate: @@GATES@@' > "$T/prompt.md"
  cat > "$T/config.sh" << END
LINEAR_TEAM=ABC
GH_REPO=example-owner/example-repo
PROMPT_FILE="$T/prompt.md"
LOCAL_REVIEW=
GATES='make a && make "b|c" \\1'
LOOP_SLEEP=1
NOTIFY_CMD="$T/notify"
END
  cat > "$T/machine.sh" << END
REPO_DIR="$T/repo"
DISPATCH_HOME="$T/d"
WORKTREE_ROOT="$T/wt"
END
  mkdir "$T/repo/.dispatch"
  cp "$T/config.sh" "$T/repo/.dispatch/config.sh"; cp "$T/config.sh" "$T/published.sh"
  git -C "$T/repo" add .dispatch; git -C "$T/repo" commit -q -m base
  git -C "$T/repo" push -q origin main
  git -C "$T/repo" remote set-head origin main # as in a clone of a repository that has commits
}
config() { # <line...>; adds each one to the file that can set its key
  local line
  for line in "$@"; do
    case "$line" in
      REPO_DIR=* | DISPATCH_HOME=* | WORKTREE_ROOT=* | DISPATCH_WEBHOOK_*) printf '%s\n' "$line" >> "$T/machine.sh" ;;
      *) printf '%s\n' "$line" >> "$T/config.sh" ;;
    esac
  done
}
publish_config() { # commits config.sh to main of the origin as .dispatch/config.sh, if it has changed
  ! cmp -s "$T/config.sh" "$T/published.sh" || return 0
  {
    printf 'commit refs/heads/main\ncommitter t <t@example.com> now\ndata 6\nconfig\nfrom refs/heads/main^0\n'
    printf 'M 100644 inline .dispatch/config.sh\ndata %s\n' "$(wc -c < "$T/config.sh" | tr -d ' ')"
    cat "$T/config.sh"
  } | git -C "$T/origin.git" fast-import --quiet --date-format=now && cp -f "$T/config.sh" "$T/published.sh"
}
dispatch() { publish_config; "$BASH" "$ROOT/$ENGINE" "$T/machine.sh" "$@"; }
start_loop() { # the only way for a test to start a loop, because the trap stops it however the test ends
  publish_config
  "$BASH" "$ROOT/$ENGINE" "$T/machine.sh" run & loop="$!"
  # shellcheck disable=SC2064
  trap "'$ROOT/kill-tree.sh' $loop" EXIT
}
clock() { echo "$1" > "$STUB/clock"; }
branches() { git -C "$T/repo" for-each-ref --format='%(refname:short)' "refs/heads/dispatch/*"; }
worktrees() { git -C "$T/repo" worktree list | tail -n +2 | wc -l | tr -d ' '; }
claude_pid() { # <number>
  ps -axww -o pid=,command= | awk -v s="$(state "$1" session)" '/ -p --/ && index($0, s) && !/job\.sh/ { print $1; exit }'
}
gone() { # <pid>
  case "$(ps -o stat= -p "$1")" in '' | Z*) return 0 ;; esac
  return 1
}
stop_loop() {
  local code
  kill "$loop"; wait "$loop"; code="$?"
  trap - EXIT # another process can get this pid now
  return "$code"
}
queue() { # <number...>
  local n
  for n in "$@"; do echo "Fix: the Thing #$n" > "$T/d/tickets/ABC-$n.md"; echo "$n" >> "$T/d/queue.txt"; done
}
merged() { # <branch> [title] [description] [base]; the only merged pull request
  jq -n --arg branch "$1" --arg title "${2:-}" --arg body "${3:-}" --arg base "${4:-main}" \
    '[{headRefName: $branch, title: $title, body: $body, base: $base}]' > "$STUB/merged.json"
}
blocked_ticket() { # queues ABC-1, which ABC-12 blocks
  queue 1
  echo "Blocked by: ABC-12" >> "$T/d/tickets/ABC-1.md"
}
stays_blocked() { # <why it must>
  dispatch once
  eq "$1: $(state 1 status) $(state 1 reason) $(cat "$T/d/queue.txt")" "$1:  blocked by ABC-12 1"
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
only_declared_transitions() {
  local found
  found="$(find "$T" -name dispatch.log -exec grep -F -e "undeclared transition" -e "undeclared pull request action" \
    -e "undeclared stop reason" {} +)"
  [ -z "$found" ] || fail "add it to transitions.txt, or to PR_ACTIONS or STOP_REASONS in dispatch.sh: $found"
}
finish() { release "$@"; eventually test -f "$T/d/state/ABC-$1.exit"; }

workflow_problems() { # <transitions.txt> <workflow.md>; prints each difference between the table and the full state machine
  # awk skips an empty file, and would then read the document as the table.
  [ -s "$1" ] || { echo "found no transitions"; return; }
  LC_ALL=C awk '
    FNR == 1 { file++ }
    file == 1 { code[$1]; for (i = 2; i <= NF; i++) { code[$1 " " $i]; code[$i] } next }
    /^## / { section = substr($0, 4); sections[section] }
    section == "Planned" && /^[-*+] / && !/^- SCA-[0-9]+: / { print "planned without a ticket: " $0 }
    section == "Planned" && /^ +[-*+] / && !/^ +- `[a-z_]+ -> [a-z_]+`: / { print "cannot read: " $0 }
    section == "Planned" {
      for (rest = $0; match(rest, /`[a-z_]+ -> [a-z_]+`/); rest = substr(rest, RSTART + RLENGTH)) {
        id = substr(rest, RSTART + 1, RLENGTH - 2); sub(/ -> /, " ", id)
        if (id in code) print "still planned: " id
      }
    }
    /^```/ { on = (section == "Full state machine" && $0 == "```mermaid"); next }
    !on || /^ *($|%%|flowchart [A-Z]+$|classDef [^;]*$)/ { next }
    {
      if (/^ *[a-z_]+ -->\|[^|]+\| [a-z_]+$/) {
        id = $1 " " $NF; used[$1]; used[$NF]
      } else if (/^ *[a-z_]+(\["[^"]*"\]|[{]"[^"]*"[}])(:::step)?$/) {
        id = $0; sub(/^ */, "", id); sub(/[^a-z_].*/, "", id); node[id]
      } else { print "cannot read: " $0; next }
      if (/planned/) print "planned, but in the diagram: " id
      if (/:::step$/) step[id]; else drawn[id]
    }
    END {
      for (id in code) if (!(id in drawn)) print "not drawn: " id
      for (id in drawn) {
        split(id, ends, " ") # a box has one end, a line has two
        if (!(ends[1] in step || ends[2] in step || id in code)) print "not in the code: " id
      }
      for (id in used) if (!(id in node)) print "has no node: " id
      if (!("Planned" in sections)) print "found no section Planned"
    }' "$1" "$2"
}

test_workflow_doc_matches_the_code() {
  local engine="$ROOT/dispatch.sh" doc="$ROOT/docs/workflow.md"
  eq "$(workflow_problems "$ROOT/transitions.txt" "$doc")" ""
  # The table is only complete if set_status is the one place that writes a status.
  eq "$(grep -cE 'sset [^ ]+ status ' "$engine")" 1
  # A status that is not a literal stays in the list as it is written, so it fails the comparison.
  eq "$(grep -oE '(set_status|check_transition) +[^ ]+ +[^ ;)]+' "$engine" | grep -vxF 'check_transition "$1" "$2"' |
    awk '{ gsub(/"/, "", $3); print $3 }' | sort -u)" \
    "$(awk '{ for (i = 2; i <= NF; i++) if ($i != "queued") print $i }' "$ROOT/transitions.txt" | sort -u)"
}
test_workflow_check_finds_differences() {
  # Its own small table and diagram, so that a change to the real ones cannot break these cases.
  printf '%s\n' 'queued running' 'running waiting' 'waiting running' > "$T/table"
  cat > "$T/diagram" << 'END'
## Main path
```mermaid
  a --> b
```
## Full state machine
a --> b outside the block is ignored
```mermaid
flowchart TD
  %% comment
  classDef step stroke-width: 3px

  queued["queued"]
  running["running<br/>with [brackets]"]
  waiting["waiting"]
  costs{"Costs"}:::step
  queued -->|start| running
  running -->|no result| waiting
  waiting -->|resume| running
  running -->|usage| costs
```
## Planned
- SCA-1: Parks tickets.
  - `running -> parked`: over the cap
END
  eq "$(workflow_problems "$T/table" "$T/diagram")" ""
  problem() { # <expected> <sed script for the table> <sed script for the diagram>
    sed -E "$2" "$T/table" > "$T/engine"; sed -E "$3" "$T/diagram" > "$T/doc"
    workflow_problems "$T/engine" "$T/doc" > "$T/out"
    has "$T/out" "$1"
  }
  problem "not drawn: running parked" 's/^running waiting$/running parked/' ''
  problem "not drawn: running parked" 's/^running waiting$/& parked/' ''
  problem "still planned: running parked" 's/^running waiting$/running parked/' ''
  problem "still planned: running waiting" '' 's/^- SCA-1: /&`a -> b`, `running -> waiting`. /'
  problem "planned without a ticket: * Parks" '' 's/^- SCA-1: /* /'
  problem "not in the code: running waiting" '/^running waiting$/d' ''
  problem "not in the code: costs" '' '/^ *costs/s/:::step//'
  problem "planned, but in the diagram: running costs" '' 's/usage/planned SCA-1: usage/'
  problem "found no section Planned" '' 's/^## Planned/& changes/'
  problem "planned without a ticket: - Parks" '' 's/SCA-1: //'
  problem "cannot read:   - running" '' 's/`running -> parked`/running to parked/'
  problem "not drawn: waiting" '' '/^ *waiting\[/d'
  problem "not drawn: waiting" '' '/^ *waiting\[/s/$/:::step/'
  problem "not drawn: running waiting" '' '/^ *running -->.* waiting$/d'
  problem "not drawn: queued" '' 's/^## Full.*/## Other/'
  problem "has no node: costs" '' '/^ *costs\{/d'
  problem "cannot read: " '' 's/^( *queued) -->/\1 ==>/'
  # Mermaid also accepts these, and each one would hide a line from the check.
  problem 'cannot read:   running["a"] -->' '' 's/^  running -->.* waiting$/  running["a"] -->|x| removed["b"]/'
  problem "cannot read:   running -.->" '' 's/^  running -->(.* waiting)$/  running -.->\1/'
  problem "cannot read:   classDef" '' '/^ *classDef/s/$/; running --> removed/'
  problem "cannot read: flowchart" '' '/^flowchart/s/$/; running --> removed/'
  problem "found no transitions" d ''
  eq "$(workflow_problems "$T/missing" "$T/diagram")" "found no transitions"
}

declared_reasons() { # <dispatch.sh>; prints "<status> <text>" for each reason to stop a ticket, as the table in the doc has it
  awk '
    /^(STOP_REASONS|PR_ACTIONS)="$/ { table = $0; next }
    $0 == "\"" { table = "" }
    table ~ /^STOP/ {
      text = $0; sub(/^[^ ]+ [^ ]+ /, "", text)
      if (split($2, part, "/") == 2) text = part[2] ": " text
      print part[1], text
    }
    table ~ /^PR/ && $5 == "park" { text = $0; for (i = 1; i <= 5; i++) sub(/^[^ ]+ /, "", text); print "parked review-cap: " text }
  ' "$1"
}
used_reasons() { # <dispatch.sh>; prints the name of each reason that the code uses. One that is not a literal stays as it is written
  {
    # reviews.sh next to it has whole texts. Each one gives the name of its row, or itself if it has none.
    sed -n '/^stop() /,/^}/p' "${1%/*}/reviews.sh" | grep -oE '"[a-z][^"]* [^"]*"' | tr -d '"' |
      sed -E -e 's/\\\([^)]*\)/<>/g' -e 's/(<>)+$//' | awk '
        FNR == NR { if (/^STOP_REASONS="$/) on = 1; else if ($0 == "\"") on = 0
          if (on && NF > 2) { name = $1; sub(/^[^ ]+ [^ ]+ (<[^>]*>)?/, ""); gsub(/<[^>]*>/, "<>"); sub(/(<>)+$/, ""); row[$0] = name }
          next }
        { print ($0 in row) ? row[$0] : $0 }' "$1" -
    # Without the definition of mark_stuck, which passes its arguments on.
    grep -oE '(mark_stuck +[^ ]+|reason_text) +[^ );]+' "$1" | grep -vxF 'reason_text "${@:2}"' | awk '{ print $NF }'
    # The rules that a session can report, and those that the engine sets itself.
    sed -n '/^rule_block() /,/^}/p' "$1" | sed -n -e "s/^  local .* rule='\(.*\)'\$/\1/p" -e 's/.*echo \([a-z][a-z-]*\).*/\1/p' |
      tr '|' '\n' | sed 's/:.*//'
    sed -n '/^unfinished_blocker() /,/^}/p' "$1" | grep -oE 'echo "[a-z][^"$]*' | sed -E 's/.*"|:$//g'
    grep -oE '(park "[$]t" |[^a-z_](block|capped)=)"?[a-z][a-z-]*' "$1" | sed -E 's/.*[ ="]//'
  } | sort -u
}
stop_reason_problems() { # <dispatch.sh> <workflow.md>; prints each reason that only the code, only STOP_REASONS or only the doc has
  local status
  declared_reasons "$1" | LC_ALL=C sort > "$T/declared"
  [ -s "$T/declared" ] || echo "found no STOP_REASONS"
  # A row that is not complete stays as it is written, so it fails the comparison, also if it is one too many.
  awk -F ' *[|] *' '/^## / { on = ($0 == "## Why it stopped") }
    !on || !/^ *[|]/ || /^[|] (Status|---) [|]/ { next }
    !/^[|] `/ || NF != 6 || $3 == "" || $4 == "" || $5 == "" { print "cannot read: " $0; next }
    { gsub(/`/, "", $2); gsub(/^`|`$/, "", $3); print $2, $3 }' "$2" |
    LC_ALL=C sort > "$T/documented"
  LC_ALL=C comm -23 "$T/declared" "$T/documented" | sed 's/^/not in the doc: /'
  LC_ALL=C comm -13 "$T/declared" "$T/documented" | sed 's/^/not in the code: /'
  sed -n '/^STOP_REASONS="$/,/^"$/p' "$1" | awk 'NF > 2 { print $1 }' | LC_ALL=C sort > "$T/names"
  used_reasons "$1" | LC_ALL=C sort > "$T/used"
  LC_ALL=C comm -13 "$T/names" "$T/used" | sed 's/^/has no row: /'
  LC_ALL=C comm -23 "$T/names" "$T/used" | sed 's/^/is never used: /'
  # The names above are only complete if every stop goes through these places.
  for status in stuck parked; do
    [ "$(grep -cE "set_status .*[ \"]$status([\" ;)]|\$)" "$1")" = 1 ] || echo "more than one place sets $status"
  done
  # A text in a variable is left to check_reason in dispatch.sh, which compares it with the rows when a ticket stops.
  grep -E '(^|[^a-z_=])park +["$]|mark_stuck .* session|(^|[^a-z_])(why|detail)="?[A-Za-z]' "$1" |
    grep -vE -e 'park "[$]t" (review-cap "[$]reason" [|]|"[$]block" "[$]detail";)' -e 'park "[$]t" [a-z-]+$' \
      -e 'park "[$][t1]" "[$]blocker"( [|][|] return 1| ;;)$' -e 'why="a push was refused because [$][(]cat "[$]refused"[)]"$' \
      -e 'mark_stuck "[$]t" session "[$][{]result#stuck [}]"$' | sed 's/^/cannot check the reason: /'
}
test_workflow_doc_has_every_stop_reason() {
  eq "$(stop_reason_problems "$ROOT/dispatch.sh" "$ROOT/docs/workflow.md")" ""
}
test_stop_reason_check_finds_differences() {
  problem() { # <expected> <file> <pattern of a line> <replacement for the line, where & is the line and @ a new line>
    cp "$ROOT/dispatch.sh" "$ROOT/reviews.sh" "$ROOT/docs/workflow.md" "$T/"
    LINE="$3" NEW="$4" awk '!done && index($0, ENVIRON["LINE"]) {
      done = 1; line = $0; n = split(ENVIRON["NEW"], new, "@")
      for (i = 1; i <= n; i++) if (new[i] == "&") print line; else if (new[i] != "") print new[i]
      next } { print }' "$2" > "$T/changed"
    ! cmp -s "$2" "$T/changed" || fail "no line with '$3'"
    cp "$T/changed" "$T/${2##*/}"
    stop_reason_problems "$T/dispatch.sh" "$T/workflow.md" > "$T/out"
    has "$T/out" "$1"
  }
  local engine="$ROOT/dispatch.sh" doc="$ROOT/docs/workflow.md"
  problem "not in the doc: stuck no luck" "$engine" 'STOP_REASONS="' '&@no-luck stuck no luck'
  problem "not in the doc: parked review-cap: no luck" "$engine" 'PR_ACTIONS="' '&@done draft no-luck * park no luck'
  problem "not in the doc: parked size-limit" "$doc" '| `parked` | `size-limit` |' ''
  problem "not in the doc: parked size-limit" "$doc" '| `parked` | `size-limit` |' '| `parked` | `size-limit` | Nothing. | |'
  problem "not in the code: stuck no luck" "$doc" '| `parked` | `size-limit` |' '&@| `stuck` | `no luck` | Nothing. | Always. |'
  problem "not in the code: cannot read: " "$doc" '| `parked` | `size-limit` |' '&@| `stuck` | `no luck` | Nothing. | |'
  problem "not in the code: cannot read: " "$doc" '| `parked` | `size-limit` |' '&@| `parked` | `size-limit` | | Always. |'
  problem "not in the code: parked size-limit" "$doc" '| `parked` | `size-limit` |' '&@&'
  problem "not in the code: parked size-limit" "$engine" 'size-limit parked size-limit' ''
  problem "has no row: no-luck" "$engine" 'mark_stuck "$t" no-worktree' '&@  mark_stuck "$t" no-luck'
  problem 'has no row: "no' "$engine" 'mark_stuck "$t" no-worktree' '&@  mark_stuck "$t" "no luck"'
  problem "has no row: no-luck" "$engine" "rule='review-cap|" "  local result ticket rule='no-luck|review-cap'"
  problem "has no row: no-luck" "$engine" 'park "$t" review-cap' '&@  park "$t" no-luck'
  problem "is never used: no-worktree" "$engine" 'mark_stuck "$t" no-worktree' ''
  problem "more than one place sets stuck" "$engine" 'set_status "$1" stuck' '&@&'
  problem "more than one place sets stuck" "$engine" 'mark_stuck "$t" no-worktree' '&@  set_status "$t" "stuck"'
  unchecked() { problem "cannot check the reason: " "$engine" "$1" "&@$2"; } # <pattern of a line> <line to add after it>
  unchecked 'mark_stuck "$t" no-worktree' '  park "$t" review-cap "the disk is full"'
  unchecked 'mark_stuck "$t" no-worktree' '  park "$1" no-luck'
  unchecked 'mark_stuck "$t" no-worktree' '  park "$t" "$why"'
  unchecked 'mark_stuck "$t" no-worktree' '  mark_stuck "$t" session "no luck"'
  unchecked 'block="$(rule_block' '  detail="no luck"'
  unchecked 'why="$(stop_reason' '        why="no luck"'
  problem "has no row: no-luck" "$engine" 'block="$(rule_block' '&@  block="no-luck"'
  problem "has no row: no-luck" "$engine" 'capped=review-cap' '    capped=no-luck detail="$why"'
  problem "has no row: no-luck" "$engine" 'echo "blocker-canceled:$b"; return ;;' '&@  echo "no-luck:$b"'
  problem "has no row: no luck with <> reviews" "$ROOT/reviews.sh" 'elif .count >= $cap then' '&@      "no luck with \($cap) reviews"'
  problem "is never used: no-drop" "$ROOT/reviews.sh" '"the DEFECT count did not drop' '      empty'
  problem "has no row: no-luck" "$engine" 'then echo awaiting-human; fi' '  if true; then echo no-luck; fi'
  : > "$T/dispatch.sh"
  stop_reason_problems "$T/dispatch.sh" "$doc" > "$T/out"
  has "$T/out" "found no STOP_REASONS"
}
test_undeclared_stop_reason_is_logged() {
  # Each one gives the text in a form that the check of the code cannot read.
  undeclared() { # <reason> <pattern of a line> <line to add after it> <command...>
    rm -rf "${T:?}/engine"; mkdir "$T/engine"
    cp "$REAL"/*.sh "$REAL/transitions.txt" "$T/engine/"
    LINE="$2" NEW="$3" awk '{ print } index($0, ENVIRON["LINE"]) { print ENVIRON["NEW"] }' "$REAL/dispatch.sh" > "$T/engine/dispatch.sh"
    ROOT="$T/engine"
    "${@:4}"
    has "$T/d/dispatch.log" "undeclared stop reason: $1"
    rm "$T/d/dispatch.log" # the runner fails a test that leaves this message
  }
  local REAL="$ROOT"
  run_one() { # <number> <final message>
    queue "$1"; dispatch once; eventually started "$1"; finish "$1" 0 "$2"; dispatch once
  }
  run_ready() { run_one 1 "DISPATCH_RESULT: ready 7 $SHA"; dispatch once; } # the pass after "done" checks the pull request
  pr .
  undeclared "parked review-cap: the disk is full" 'pr_action "$t" "$(sget "$t" status)"' \
    '  action=park reason="the disk is full"' run_ready
  undeclared "parked no-luck" 'local result ticket rule=' "  printf 'no-luck\n'; return" run_one 2 "DISPATCH_RESULT: parked"
  undeclared "parked review-cap: no luck" 'detail="$(reviews "$t" stop)"' '  detail=$(echo no luck)' run_one 3 "DISPATCH_RESULT: parked review-cap"
  undeclared "waiting no luck" 'why="${2:-' '    why=$(echo no luck)' run_one 4 ""
}
test_undeclared_transition_is_logged() {
  mkdir "$T/engine"
  cp "$ROOT"/*.sh "$T/engine/"
  sed '/^queued /s/ stuck//' "$ROOT/transitions.txt" > "$T/engine/transitions.txt"
  echo 1 >> "$T/d/queue.txt"
  "$BASH" "$T/engine/dispatch.sh" "$T/machine.sh" once
  eq "$(state 1 status)" stuck
  has "$T/d/dispatch.log" "ABC-1: undeclared transition: queued stuck"
  rm "$T/d/dispatch.log" # the runner fails a test that leaves this message
}

test_waiting_ticket_can_end_without_a_session() {
  config MAX_JOBS=2
  queue 1 2
  dispatch once; eventually started 2
  dispatch hold 1; dispatch hold 2
  finish 1 0 ""; finish 2 0 ""; dispatch once
  eq "$(state 1 status) $(state 2 status)" "waiting waiting"
  rm "$T/d/tickets/ABC-1.md"
  dispatch release 1; dispatch once
  eq "$(state 1 status)" stuck
  dispatch cleanup 2
  [ ! -e "$T/d/state/ABC-2.state" ] || fail "kept the state of a waiting ticket"
  queue 1
  echo '[{"number":7,"state":"MERGED"}]' > "$STUB/prs.json"
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "merged PR #7 is merged"
}
test_waiting_ticket_ends_when_merged() {
  queue 1
  dispatch once; eventually started 1
  dispatch hold 1
  finish 1 0 ""; dispatch once
  eq "$(state 1 status)" waiting
  echo '[{"state":"MERGED"}]' > "$STUB/prs.json"
  dispatch release 1; dispatch once
  eq "$(state 1 status)" merged
}
test_cleanup_of_a_blocked_ticket() {
  queue 1
  echo "Blocked by: ABC-2" >> "$T/d/tickets/ABC-1.md"
  dispatch once
  eq "$(state 1 reason)" "blocked by ABC-2"
  dispatch cleanup 1
  [ ! -e "$T/d/state/ABC-1.state" ] || fail "kept the state of a queued ticket"
}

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
dispatch2() { "$BASH" "$ROOT/$ENGINE" "$T/machine2.sh" "$@"; }
two_instances() { # <slots> <number...>; "dispatch" and "dispatch2" share the slots, and the second one gets these tickets
  local n
  config MAX_JOBS=3 "SLOT_DIR='$T/slots'" "MACHINE_MAX_JOBS=$1"
  sed -e "s|$T/d\"|$T/d2\"|" -e "s|$T/wt|$T/wt2|" "$T/machine.sh" > "$T/machine2.sh"
  mkdir -p "$T/d2/tickets"
  for n in "${@:2}"; do echo "Fix: the Thing #$n" > "$T/d2/tickets/ABC-$n.md"; echo "$n" >> "$T/d2/queue.txt"; done
}
both_start() { # <number>; one pass of each instance at the same time, true if that many sessions have started so far
  local first
  dispatch once & first="$!"
  dispatch2 once; wait "$first"
  started "$1"
}
running() { cat "$T"/d*/state/ABC-*.state | grep -c '^status=running$'; }
test_instances_share_the_slots_of_the_machine() {
  local job n
  two_instances 3 4 5
  queue 1 2 3
  eventually both_start 3
  both_start 3; sleep 0.5; both_start 3 || fail "started a job without a free slot"
  eq "$(running)" 3
  dispatch status > "$T/out"; dispatch2 status >> "$T/out"
  has "$T/out" "waits for a free slot in SLOT_DIR"
  # The end of one job makes room for exactly one more.
  n="$(head -n 1 "$STUB/order")"
  job="$(cat "$T"/d*/state/"$n.state" | sed -n 's/^pid=//p')"
  release "${n#ABC-}"; eventually gone "$job"
  eventually both_start 4
  both_start 4; sleep 0.5; both_start 4 || fail "started a job without a free slot"
  eq "$(running)" 3
}
test_slot_is_free_when_the_job_ends() {
  two_instances 1 2
  queue 1
  dispatch once; eventually started 1
  dispatch2 once; dispatch2 once
  eq "$(running) $(cat "$T/d2/queue.txt")" "1 2"
  [ ! -e "$T/wt2/abc-2" ] || fail "prepared a worktree without a free slot"
  finish 1; eventually gone "$(state 1 pid)"
  # The first instance has not collected the result, and does not have to.
  dispatch2 once; eventually started 2
  eq "$(tail -n 1 "$STUB/order")" ABC-2
}
test_slot_of_a_killed_job_is_reclaimed() {
  local session
  two_instances 1 2
  queue 1
  dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  dispatch hold 1
  session="$(claude_pid 1)"
  kill -9 "$(state 1 pid)"; eventually gone "$(state 1 pid)"
  dispatch2 once
  eq "$(running) $(cat "$T/d2/queue.txt")" "1 2" # not started next to the session that outlived its job
  kill -9 "$session"; eventually gone "$session"
  dispatch2 once; eventually started 2
}
resume_in_another_slot() { # ABC-2 ran in the second of two slots, and its resume takes the first one
  queue 1 2
  dispatch once; eventually started 2
  finish 1; finish 2 0 ""
  eventually gone "$(state 1 pid)"; eventually gone "$(state 2 pid)"
  dispatch once; eventually started 3
}
test_leftover_session_uses_only_one_slot() {
  local session
  two_instances 2 3 4
  resume_in_another_slot
  session="$(claude_pid 2)"
  kill -9 "$(state 2 pid)"; eventually gone "$(state 2 pid)"
  ! gone "$session" || fail "the session has ended with its job"
  dispatch2 once; eventually started 4
  eq "$(running) $(cat "$T/d2/queue.txt")" "2 4"
  kill -9 "$session"; eventually gone "$session"
  dispatch2 once; eventually started 5
}
test_resume_in_another_slot_leaves_the_old_one_free() {
  two_instances 2 3
  resume_in_another_slot
  dispatch2 once; eventually started 4
  eq "$(running)" 2
}
test_max_jobs_applies_below_the_slots() {
  two_instances 3 4 5
  config MAX_JOBS=1
  queue 1 2
  dispatch once; dispatch once; eventually started 1
  eq "$(cat "$T/d/queue.txt")" 2
  # The limit of the project is lower only for the first instance.
  config MAX_JOBS=3; publish_config
  dispatch2 once; eventually started 3
}
test_daemon_does_not_keep_the_slot() {
  local daemon
  two_instances 1 2
  echo 'echo "$$" > "'"$T"'/daemon.session"; exec sleep 300' > "$STUB/build"
  # Git runs this hook when the engine adds the worktree.
  printf '#!/bin/sh\nsleep 300 > /dev/null 2>&1 &\necho "$!" > "%s/daemon.git"\n' "$T" > "$T/repo/.git/hooks/post-checkout"
  chmod +x "$T/repo/.git/hooks/post-checkout"
  queue 1
  dispatch once; eventually test -s "$T/daemon.session"
  rm "${STUB:?}/build" "$T/repo/.git/hooks/post-checkout"
  finish 1; eventually gone "$(state 1 pid)"
  for daemon in session git; do
    ! gone "$(cat "$T/daemon.$daemon")" || fail "the daemon of the $daemon has ended"
  done
  dispatch2 once; eventually started 2
  kill "$(cat "$T/daemon.session")" "$(cat "$T/daemon.git")"
}
test_running_loop_does_not_keep_a_slot() {
  two_instances 1 2
  queue 1 3
  rm "$T/d/tickets/ABC-1.md" # so it gets no session
  start_loop; eventually started 1
  eq "$(state 1 status) $(cat "$STUB/order")" "stuck ABC-3"
  release 3; eventually grep -q '^status=done' "$T/d/state/ABC-3.state"
  dispatch2 once; eventually started 2
  stop_loop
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
  [ ! -e "$T/d/push-guard/ABC-1" ] || fail "the push guard still exists"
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
  queue 1
  dispatch once; eventually started 1
  ! grep -E '^(ANTHROPIC_|CLAUDE_CODE_USE_)' "$STUB/calls/ABC-1/env" || fail "billing variable reached claude"
  has "$STUB/calls/ABC-1/env" CLAUDE_CODE_OAUTH_TOKEN
  ! grep -E '^(ANTHROPIC_|CLAUDE_CODE_USE_)' "$STUB/asked-env" || fail "billing variable reached the check of MODE"
}
test_session_does_not_start_without_the_billing_list() {
  mkdir "$T/engine"
  cp "$ROOT/job.sh" "$T/engine/"
  ! "$BASH" "$T/engine/job.sh" ABC-1 "$T/repo" "$T/log" "$T/exit" opus x --session-id x "" "" 2> /dev/null ||
    fail "job.sh succeeded"
  eq "$(cat "$T/exit")" 98
  has "$T/log.stderr" "subscription-only.sh is missing"
}
first_line() { head -n 1 "$STUB/calls/ABC-$1/stdin"; }
test_mode_is_the_first_line_of_every_prompt() {
  export MODE=/from-environment
  queue 1
  dispatch once; eventually started 1
  eq "$(first_line 1)" /poteto-mode
  eq "$(sed -n 2p "$STUB/calls/ABC-1/stdin" | cut -c1-8)" "Do ABC-1"
  cmp "$STUB/calls/ABC-1/stdin" "$T/d/logs/ABC-1-1.prompt.md" || fail "the log is not the prompt of the session"
  finish 1 0 ""
  dispatch once; eventually started 2
  has "$STUB/calls/ABC-1/args" --resume
  eq "$(first_line 1) $(grep -cx /poteto-mode "$STUB/calls/ABC-1/stdin")" "/poteto-mode 1"
}
test_configured_mode_is_used() {
  config MODE=/my-mode
  queue 1
  dispatch once; eventually started 1
  eq "$(first_line 1)" /my-mode
  finish 1 0 ""
  dispatch once; eventually started 2
  eq "$(first_line 1)" /my-mode
}
test_empty_mode_turns_it_off() {
  config MODE=
  queue 1
  dispatch once; eventually started 1
  eq "$(first_line 1 | cut -c1-8)" "Do ABC-1"
  [ ! -e "$STUB/asked" ] || fail "asked claude for a skill that is not needed"
}
test_mode_check_has_a_time_limit() {
  queue 1
  touch "$STUB/slow"
  echo 1 > "$STUB/limit"
  ! dispatch once 2> "$T/err" || fail "waited for the answer"
  has "$T/err" "could not ask claude"
}
test_mode_check_does_not_let_a_second_dispatcher_in() {
  local loop second
  touch "$STUB/slow"
  dispatch once 2> "$T/err" & second="$!"
  eventually test -f "$STUB/asked"
  # Without a mode, this one starts while the other still waits for claude.
  config MODE=
  start_loop; eventually test -s "$T/d/dispatch.pid"
  rm "${STUB:?}/slow"
  ! wait "$second" || fail "two dispatchers ran at once"
  has "$T/err" "already running as pid $loop"
  eq "$(cat "$T/d/dispatch.pid")" "$loop"
  stop_loop
}
test_missing_mode_stops_the_engine() {
  local command
  queue 1
  # Names that only contain the name of the mode.
  printf '%s\n' usage poteto-mode-2 my-poteto-mode poteto-mode:other > "$STUB/commands"
  for command in run once; do
    # With a time limit, because a loop that starts would never end.
    ! perl -e 'alarm 10; exec @ARGV' "$BASH" "$ROOT/$ENGINE" "$T/machine.sh" "$command" 2> "$T/err" ||
      fail "$command started without the skill"
    has "$T/err" "claude has no skill for MODE /poteto-mode in $T/repo"
  done
  eq "$(cat "$STUB/asked")" "$T/repo"
  # The hooks of a project must not run just because the engine asks.
  eq "$(grep -A 1 -xF -e --settings "$STUB/asked-args" | tail -n 1)" '{"disableAllHooks":true}'
  dispatch status > /dev/null || fail "status needs the skill"
  touch "$STUB/no-answer"
  ! dispatch once 2> "$T/err" || fail "started without an answer"
  has "$T/err" "could not ask claude"
  has "$T/d/dispatch.log" "stub: no answer"
  eq "$(cat "$T/d/queue.txt")" 1
  [ ! -e "$STUB/order" ] || fail "started a session"
  [ ! -e "$T/d/dispatch.pid" ] || fail "pid file left behind"
  rm "${STUB:?}/no-answer"
  echo poteto-mode > "$STUB/commands"
  dispatch once; eventually started 1
}
project_settings() { # <json>; commits it as the Claude settings of the project
  mkdir -p "$T/repo/.claude"
  echo "$1" > "$T/repo/.claude/settings.json"
  git -C "$T/repo" add .claude
  git -C "$T/repo" commit -q -m settings
}
mode_is_missing() { # <plugin that has it>
  echo usage > "$STUB/commands"
  mkdir "$STUB/plugins"
  echo "${1%@*}:poteto-mode" > "$STUB/plugins/$1"
}
test_missing_mode_is_installed_from_the_project_settings() {
  export ANTHROPIC_API_KEY=x
  mode_is_missing second@market
  echo first:other > "$STUB/plugins/first@market"
  project_settings '{
    "extraKnownMarketplaces": {
      "market": {"source": {"source": "github", "repo": "example-owner/market"}},
      "pinned": {"source": {"source": "git", "url": "https://example.com/pinned.git", "ref": "v1"}}
    },
    "enabledPlugins": {
      "disabled@market": false, "broken@pinned": true, "known@elsewhere": true,
      "first@market": true, "second@market": true, "unneeded@market": true
    }
  }'
  queue 1
  dispatch once || fail "did not start"
  eventually started 1
  eq "$(first_line 1)" /poteto-mode
  eq "$(cat "$STUB/plugin-calls")" "$(sed "s|^|$T/repo: plugin |" << 'END'
marketplace add https://example.com/pinned.git#v1 --scope project
install broken@pinned --scope project
install known@elsewhere --scope project
marketplace add example-owner/market --scope project
install first@market --scope project
marketplace add example-owner/market --scope project
install second@market --scope project
END
)"
  has "$T/d/dispatch.log" "stub: cannot install broken@pinned"
  ! grep '^ANTHROPIC_' "$STUB/plugin-env" || fail "billing variable reached the install"
  finish 1
  dispatch once
  eq "$(wc -l < "$STUB/plugin-calls" | tr -d ' ')" 7
}
test_mode_that_names_its_plugin_installs_only_that_one() {
  config MODE=/second:poteto-mode
  mode_is_missing second@market
  project_settings '{
    "extraKnownMarketplaces": {"market": {"source": {"source": "github", "repo": "example-owner/market"}}},
    "enabledPlugins": {"first@market": true, "second@market": true}
  }'
  queue 1
  dispatch once || fail "did not start"
  eventually started 1
  ! grep -F first@market "$STUB/plugin-calls" || fail "installed a plugin that cannot have the skill"
}
test_only_marketplaces_that_claude_keeps_as_they_are_are_added() {
  mode_is_missing last@market
  project_settings '{
    "extraKnownMarketplaces": {
      "relative": {"source": {"source": "directory", "path": "tools/market"}},
      "extra": {"source": {"source": "github", "repo": "example-owner/extra", "path": "sub/marketplace.json"}},
      "suffix": {"source": {"source": "git", "url": "https://example.com/suffix"}},
      "directory": {"source": {"source": "directory", "path": "/example/directory"}},
      "file": {"source": {"source": "file", "path": "/example/marketplace.json"}},
      "market": {"source": {"source": "github", "repo": "example-owner/market", "ref": "v1"}}
    },
    "enabledPlugins": {
      "a@relative": true, "a@extra": true, "a@suffix": true, "a@directory": true, "a@file": true, "last@market": true
    }
  }'
  queue 1
  dispatch once || fail "did not start"
  eventually started 1
  eq "$(sed -n 's/.* marketplace add //p' "$STUB/plugin-calls")" "/example/directory --scope project
/example/marketplace.json --scope project
example-owner/market#v1 --scope project"
  eq "$(grep -c ' install ' "$STUB/plugin-calls")" 6
  has "$T/d/dispatch.log" "not adding the marketplace of a@relative"
}
test_missing_mode_that_no_plugin_has_stops_the_engine() {
  mode_is_missing unlisted@market
  queue 1
  project_settings '{"enabledPlugins": {"unlisted@market": false}}'
  ! dispatch once 2> "$T/err" || fail "started without the skill"
  [ ! -e "$STUB/plugin-calls" ] || fail "installed a disabled plugin"
  project_settings '{"enabledPlugins": {"example@market": true}}'
  ! dispatch once 2> "$T/err" || fail "started without the skill"
  has "$STUB/plugin-calls" "install example@market"
  has "$T/err" "claude has no skill for MODE /poteto-mode in $T/repo"
  has "$T/d/dispatch.log" "stub: cannot install example@market"
  [ ! -e "$STUB/order" ] || fail "started a session"
}
test_settings_of_this_repository_enable_the_default_mode() {
  local settings="$ROOT/.claude/settings.json"
  [ -f "$settings" ] || fail "no $settings"
  eq "$(jq -r '.enabledPlugins["pstack@cursor-plugins"]' "$settings")" true
  eq "$(jq -c '.extraKnownMarketplaces["cursor-plugins"].source' "$settings")" '{"source":"github","repo":"cursor/plugins"}'
}
test_model_and_prompt() {
  export MODEL=from-environment
  queue 1
  dispatch once; eventually started 1
  has "$STUB/calls/ABC-1/args" opus
  has "$STUB/calls/ABC-1/stdin" 'Do ABC-1 on dispatch/abc-1-fix-the-thing-1. Gate: make a && make "b|c" \1'
  has "$STUB/calls/ABC-1/stdin" "Fix: the Thing #1"
  has "$STUB/calls/ABC-1/stdin" "DISPATCH_RESULT: ready <pr-number>"
  has "$STUB/calls/ABC-1/stdin" "DISPATCH_RESULT: parked <rule>"
  finish 1
  config MODEL=other-model
  queue 2
  dispatch once; eventually started 2
  has "$STUB/calls/ABC-2/args" other-model
}
test_results() {
  config MAX_JOBS=5 MAX_RESUMES=0
  queue 1 2 3 4 5
  dispatch once; eventually started 5
  finish 1
  finish 2 0 "DISPATCH_RESULT: stuck needs a decision"
  finish 3 0 "I stopped early."
  finish 4 1
  kill "$(state 5 pid)"
  eventually eval '! kill -0 "$(state 5 pid)" 2>/dev/null'
  dispatch once
  eq "$(state 1 status) $(state 1 result) $(state 1 session)" "done ready 7 $SHA $(sed -n 3p "$STUB/calls/ABC-1/args")"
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
test_missing_ticket_is_stuck_and_merged_pr_is_merged() {
  queue 1 2
  rm "${T:?}/d/tickets/ABC-1.md"
  echo '[{"state":"CLOSED"},{"state":"MERGED"}]' > "$STUB/prs.json"
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "stuck no ticket file"
  eq "$(state 2 status)" merged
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
test_config_is_validated() { # with install, because status does not fetch a changed config
  local key value
  cp "$T/config.sh" "$T/whole.sh"; cp "$T/machine.sh" "$T/whole-machine.sh"
  for key in LINEAR_TEAM GH_REPO REPO_DIR DISPATCH_HOME WORKTREE_ROOT PROMPT_FILE GATES LOCAL_REVIEW; do
    grep -v "^$key=" "$T/whole.sh" > "$T/config.sh"; grep -v "^$key=" "$T/whole-machine.sh" > "$T/machine.sh"
    ! (export "$key=/ambient"; dispatch once) 2> "$T/err" || fail "$key not required"
    has "$T/err" "$key is required"
  done
  cp -f "$T/whole.sh" "$T/config.sh"; cp -f "$T/whole-machine.sh" "$T/machine.sh"
  dispatch once || fail "refused the whole config"
  config MAX_JOBS=0
  ! dispatch install 2> "$T/err" || fail "accepted MAX_JOBS=0"
  config MAX_JOBS=1
  for key in JOB_BUDGET PROGRESS_TIMEOUT MAX_TURNS REVIEW_CAP CI_CAP; do
    for value in 0 1h; do
      config "$key=$value"
      ! dispatch install 2> "$T/err" || fail "accepted $key=$value"
      has "$T/err" "$key must be a positive integer"
    done
    config "$key=5"
    dispatch install > /dev/null || fail "refused $key=5"
  done
  config SLOT_DIR=slots
  ! dispatch install 2> "$T/err" || fail "accepted a relative SLOT_DIR"
  has "$T/err" "SLOT_DIR must be an absolute path"
  config "SLOT_DIR='$T/slots'"
  ! MACHINE_MAX_JOBS=3 dispatch install 2> "$T/err" || fail "accepted SLOT_DIR without MACHINE_MAX_JOBS"
  has "$T/err" "MACHINE_MAX_JOBS must be a positive integer"
  config MACHINE_MAX_JOBS=3
  dispatch install > /dev/null || fail "refused MACHINE_MAX_JOBS=3"
  for value in my-mode "'/my-mode now'" '"/my-mode\nmore"' /; do
    config "MODE=$value"
    ! dispatch install 2> "$T/err" || fail "accepted MODE=$value"
    has "$T/err" "MODE must be one slash command"
  done
  config MODE=/my-plugin:my-mode
  LINEAR_API_KEY=lin_secret dispatch install > /dev/null || fail "refused a key from the environment"
  for value in @@TITLE@@ @@DESCRIPTION@@; do
    config "TICKET_TEMPLATE='$value'"
    ! dispatch install 2> "$T/err" || fail "accepted TICKET_TEMPLATE=$value"
    has "$T/err" "TICKET_TEMPLATE must contain @@TITLE@@ and @@DESCRIPTION@@"
  done
  config TICKET_TEMPLATE=
  config LINEAR_API_KEY=lin_secret
  ! dispatch install 2> "$T/err" || fail "accepted LINEAR_API_KEY in the config"
  has "$T/err" "cannot set LINEAR_API_KEY"
  ! LINEAR_API_KEY=lin_secret dispatch install 2> /dev/null || fail "accepted the key of the environment in the config"
}
test_config_comes_from_the_default_branch() {
  # Neither the branch that is checked out nor its files count.
  echo MAX_JOBS=7 > "$T/repo/.dispatch/config.sh"
  config MAX_JOBS=2; dispatch once
  has <(dispatch status) "running: 0 of 2"
  git -C "$T/origin.git" branch -q trunk main
  config MAX_JOBS=3; publish_config
  dispatch once
  has <(dispatch status) "running: 0 of 3"
  git -C "$T/origin.git" symbolic-ref HEAD refs/heads/trunk
  dispatch once
  has <(dispatch status) "running: 0 of 2"
  # The last one that is known serves while origin does not answer.
  mv "$T/origin.git" "$T/away"
  dispatch once 2> "$T/err" || fail "did not start without origin"
  has "$T/err" "as of its last fetch"; has "$T/d/dispatch.log" "as of its last fetch"
  has <(dispatch status) "running: 0 of 2"
}
test_other_commands_use_the_config_of_the_loop() {
  local loop
  config MAX_JOBS=2; queue 1; start_loop; eventually started 1
  # The loop fetches such a change too, but goes on with its own config.
  config MAX_JOBS=3 MAX_JOB=4; publish_config
  git -C "$T/repo" fetch -q origin
  has <(dispatch status) "running: 1 of 2"
  dispatch hold 2 || fail "a later config stopped hold"
  ! dispatch once 2> "$T/err" || fail "accepted the later config"
  has "$T/err" "cannot set MAX_JOB"
  has <(dispatch status) "running: 1 of 2"
  stop_loop
}
test_update_of_the_clone_does_not_get_the_webhook() {
  printf '#!/bin/sh\nenv | cut -d= -f1 >> "%s/hook-env"\n' "$T" > "$T/repo/.git/hooks/reference-transaction"
  chmod +x "$T/repo/.git/hooks/reference-transaction"
  config MAX_JOBS=2; publish_config # so that the fetch has something to update
  DISPATCH_WEBHOOK_URL=https://hooks.example DISPATCH_WEBHOOK_SECRET=x LINEAR_API_KEY=x dispatch install
  has "$T/hook-env" PATH
  ! grep -e DISPATCH_WEBHOOK -e LINEAR_API_KEY "$T/hook-env" || fail "passed on a secret"
}
test_project_without_a_config_is_refused() {
  git -C "$T/repo" rm -rq .dispatch
  git -C "$T/repo" commit -q -m "no config"; git -C "$T/repo" push -q origin main
  ! dispatch once 2> "$T/err" || fail "started without a config"
  has "$T/err" "no .dispatch/config.sh on the default branch"
}
test_each_key_has_only_one_file() {
  local line
  cp "$T/config.sh" "$T/whole.sh"; cp "$T/machine.sh" "$T/whole-machine.sh"
  # What the project sets, a key that it does not set, and a key that does not exist.
  for line in MAX_JOBS=2 LOCAL_REVIEW=review.yml "GATES='make test'" MAX_JOB=2; do
    cp -f "$T/whole-machine.sh" "$T/machine.sh"; echo "$line" >> "$T/machine.sh"
    ! dispatch once 2> "$T/err" || fail "accepted $line in the machine file"
    has "$T/err" "machine.sh line 4 cannot set ${line%%=*}"
  done
  cp -f "$T/whole-machine.sh" "$T/machine.sh"
  # Also variables of the shell and of the engine.
  for line in MAX_JOB=2 "IFS=," PATH=/bin ENGINE=/tmp "DISPATCH_HOME='$T/d3'" "REPO_DIR='$T/other'" DISPATCH_WEBHOOK_SECRET=private; do
    { echo "$line"; cat "$T/whole.sh"; } > "$T/config.sh"
    ! dispatch once 2> "$T/err" || fail "accepted $line in the project"
    has "$T/err" ".dispatch/config.sh line 1 cannot set ${line%%=*}"
    ! grep -qF private "$T/err" || fail "printed a private value"
  done
}
test_config_is_never_run() {
  local line
  export RAN="$T/ran"
  cp "$T/config.sh" "$T/whole.sh"; cp "$T/machine.sh" "$T/whole-machine.sh"
  for line in 'return 0' '[ x = y ] || return 0' 'touch "$RAN"' 'f() { touch "$RAN"; }' 'function f {' '}' \
    'export WORKTREE_ROOT=/x' 'unset WORKTREE_ROOT' 'WORKTREE_ROOT+=/x' 'WORKTREE_ROOT = /x' ' WORKTREE_ROOT=/x' '=/x'; do
    { cat "$T/whole-machine.sh"; echo "$line"; } > "$T/machine.sh"
    ! dispatch once 2> "$T/err" || fail "accepted $line"
    has "$T/err" "machine.sh line 4 is not KEY=value"
  done
  for line in '$(touch "$RAN")' '"$(touch "$RAN")"' '`touch "$RAN"`' '"`touch $RAN`"' '/x; touch "$RAN"' '/x # comment' '"/x" # comment' \
    '"/x" "y"' "'/x' 'y'" '"/x' "'/x" '"' '"/x\"' '"/x\y"' '$HOME' '"$RAN"' '"${HOME}"' '"$HOMES"' '"$"' '/~x' '/x*' '/x ' $'/x\r' $'"/x"\r' '(/x)'; do
    { cat "$T/whole-machine.sh"; echo "WORKTREE_ROOT=$line"; } > "$T/machine.sh"
    ! dispatch once 2> "$T/err" || fail "accepted the value $line"
    has "$T/err" "machine.sh line 4: cannot read the value of WORKTREE_ROOT"
  done
  cp -f "$T/whole-machine.sh" "$T/machine.sh"
  # The file of the project goes the same way.
  for line in 'return 0' 'MAX_JOBS=$(touch "$RAN")'; do
    { echo "# comment"; echo; echo "$line"; cat "$T/whole.sh"; } > "$T/config.sh"
    ! dispatch once 2> "$T/err" || fail "accepted $line in the project"
    has "$T/err" ".dispatch/config.sh line 3"
  done
  [ ! -e "$RAN" ] || fail "ran a line of a config"
}
test_values_can_be_quoted() {
  local home="$T/a \$HOME \"b\" \\n"
  mkdir -p "$home/tickets"; echo "Fix: one" > "$home/tickets/ABC-1.md"; echo "Fix: two" > "$home/tickets/ABC-2.md"
  # Single quotes keep every character. A value that a variable adds is not read again.
  config MAX_JOBS=2 "DISPATCH_HOME='$home'" 'WORKTREE_ROOT="$DISPATCH_HOME/wt"' \
    "GATES='a \"\$HOME\" \$(b) \`c\` \\n \\\\ # d; e'" "" "  # comment" 'BRANCH_PREFIX=x_1/y.z-2'
  printf 'MODEL="other-model"' >> "$T/config.sh" # without a line break at the end
  echo 1 > "$home/queue.txt"; dispatch once; eventually test -s "$STUB/calls/ABC-1/stdin"
  has "$STUB/calls/ABC-1/stdin" 'on x_1/y.z-2/abc-1-fix-one. Gate: a "$HOME" $(b) `c` \n \\ # d; e'
  has "$STUB/calls/ABC-1/args" other-model
  [ -d "$home/wt/abc-1" ] || fail "did not use WORKTREE_ROOT"
  # Double quotes have three variables and a few escapes. The last line of a key counts.
  config "" 'GATES="$HOME/x $REPO_DIR. '"'q'"' \"r\" \$HOME \\n \`s\` # t\nnext"'
  echo 2 > "$home/queue.txt"; dispatch once; eventually test -s "$STUB/calls/ABC-2/stdin"
  has "$STUB/calls/ABC-2/stdin" "Gate: $HOME/x $T/repo. 'q' \"r\" \$HOME \\n \`s\` # t"
  grep -qx next "$STUB/calls/ABC-2/stdin" || fail "no line break"
}
test_committed_configs_are_accepted() {
  local file
  for file in .dispatch/config.sh example/config.sh; do
    # Also with the keys that are commented out.
    sed -E 's/^#([A-Z_]+=)/\1/' "$ROOT/$file" > "$T/config.sh"
    dispatch install || fail "the engine refuses $file"
  done
  cp -f "$ROOT/example/machine.sh" "$T/machine.sh"
  git clone -q "$T/origin.git" "$HOME/code/example-repo"
  dispatch install || fail "the engine refuses example/machine.sh"
  [ -d "$HOME/example-dispatch/state" ] || fail "did not use the folders of example/machine.sh"
}
test_install_creates_only_the_folders_and_the_queue() {
  # The prompt can come later.
  config "DISPATCH_HOME='$T/new'" "WORKTREE_ROOT='$T/new/worktrees'" "SLOT_DIR='$T/slots'" MACHINE_MAX_JOBS=2 \
    'PROMPT_FILE="$DISPATCH_HOME/prompt.md"'
  dispatch install
  eq "$(cd "$T/new" && find . | sort | tr '\n' ' ')" ". ./events ./logs ./queue.txt ./rules ./state ./tickets ./worktrees "
  [ -d "$T/slots" ] || fail "did not create SLOT_DIR"
  echo 1 > "$T/new/queue.txt"
  dispatch install
  eq "$(cat "$T/new/queue.txt")" 1
  ! dispatch status 2> "$T/err" || fail "accepted a config without its prompt"
  has "$T/err" "cannot read PROMPT_FILE"
}
test_unknown_command_prints_usage() {
  dispatch bogus > "$T/out" 2>&1; eq "$?" 1
  eq "$(cat "$T/out")" "dispatch: usage: dispatch.sh <machine file> install|run|once|status|cleanup|hold|release <ticket>"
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

test_stalled_session_is_killed_and_resumed() {
  local first
  config STALL_TIMEOUT=100 MAX_RESUMES=1
  queue 1
  clock 5000; dispatch once; eventually started 1
  eventually test -s "$(state 1 log)"
  dispatch once
  first="$(claude_pid 1)"
  clock 5099; dispatch once
  echo '{}' >> "$(state 1 log)"
  clock 5100; dispatch once
  clock 5199; dispatch once
  started 1 || fail "stopped a session that made progress"
  clock 50; dispatch once
  clock 149; dispatch once
  started 1 || fail "a reboot looked like a stall"
  ! gone "$first" || fail "the first session is not running"
  clock 150; dispatch once; eventually started 2
  gone "$first" || fail "the stalled session is still running"
  has "$STUB/calls/ABC-1/args" --resume
  has "$STUB/calls/ABC-1/args" "$(state 1 session)"
  eq "$(state 1 status) $(state 1 resumes)" "running 1"
  eventually test -s "$(state 1 log)"
  dispatch once; clock 250; dispatch once
  eq "$(state 1 status)" stuck
  eventually test -s "$T/notified"
  eq "$(cat "$T/notified")" "stuck ABC-1 no output for 100 seconds, after 1 resumes"
}
talk() { echo '{}' >> "$(state 1 log)"; } # the session of ABC-1 writes output
test_session_over_its_budget_is_killed_and_resumed() {
  local first
  config JOB_BUDGET=100 STALL_TIMEOUT=60 MAX_RESUMES=1
  queue 1
  clock 5000; dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  first="$(claude_pid 1)"
  clock 5050; talk; dispatch once
  # Commits do not extend the budget.
  git -C "$T/wt/abc-1" commit -q --allow-empty -m work
  clock 5099; talk; dispatch once
  started 1 || fail "stopped a session within its budget"
  clock 5100; talk; dispatch once; eventually started 2
  gone "$first" || fail "the session over budget is still running"
  has "$STUB/calls/ABC-1/args" --resume
  has "$T/d/dispatch.log" "ABC-1: will resume: over budget of 100 seconds"
  eq "$(state 1 status) $(state 1 resumes)" "running 1"
  eventually test -s "$(state 1 log)"
  clock 5150; talk; dispatch once
  clock 5199; talk; dispatch once
  eq "$(state 1 status)" running
  clock 5200; talk; dispatch once
  eq "$(state 1 status)" stuck
  eventually test -s "$T/notified"
  eq "$(cat "$T/notified")" "stuck ABC-1 over budget of 100 seconds, after 1 resumes"
}
test_session_without_commits_is_killed_and_resumed() {
  local first
  config PROGRESS_TIMEOUT=100 STALL_TIMEOUT=60
  queue 1
  clock 5000; dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  first="$(claude_pid 1)"
  clock 5050; talk; dispatch once
  clock 5099; talk; git -C "$T/wt/abc-1" commit -q --allow-empty -m work; dispatch once
  clock 5150; talk; dispatch once
  # Neither a checkout nor a branch that git cannot read is a commit.
  git -C "$T/wt/abc-1" checkout -q --detach origin/main
  mv "$T/repo/.git/refs/heads/dispatch" "$T/away"; dispatch once
  mv "$T/away" "$T/repo/.git/refs/heads/dispatch"
  clock 5198; talk; dispatch once
  started 1 || fail "a commit did not reset the clock"
  clock 5199; talk; dispatch once; eventually started 2
  gone "$first" || fail "the session without commits is still running"
  has "$STUB/calls/ABC-1/args" --resume
  has "$T/d/dispatch.log" "ABC-1: will resume: no commits for 100 seconds"
  # The branch is the same, but the new attempt has its full time.
  eventually test -s "$(state 1 log)"
  clock 5250; talk; dispatch once
  clock 5298; talk; dispatch once
  eq "$(state 1 status) $(state 1 resumes) $(state 1 attempt)" "running 1 2"
}
test_sleep_does_not_count() {
  # The stub clock stands still, as the real one does while the machine sleeps, and the time of day goes on.
  config JOB_BUDGET=1 PROGRESS_TIMEOUT=1 STALL_TIMEOUT=1
  queue 1
  dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  dispatch once; sleep 2.1; dispatch once
  eq "$(state 1 status) $(state 1 attempt) $(state 1 resumes)" "running 1 "
}
test_parked_result_over_budget_is_not_resumed() {
  local loop
  config JOB_BUDGET=100
  queue 1
  dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  echo '{"type":"result","result":"DISPATCH_RESULT: parked review-cap"}' >> "$(state 1 log)"
  clock 1100; dispatch once
  start_loop; sleep 1.2; stop_loop
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
  started 1 || fail "launched a parked ticket"
}
test_max_turns() {
  export MAX_TURNS=9
  queue 1
  dispatch once; eventually started 1
  ! grep -qxF -e --max-turns "$STUB/calls/ABC-1/args" || fail "passed --max-turns without a setting"
  finish 1
  config MAX_TURNS=42
  queue 2
  dispatch once; eventually started 2
  eq "$(grep -A 1 -xF -e --max-turns "$STUB/calls/ABC-2/args" | tr '\n' ' ')" "--max-turns 42 "
}
test_auto_compact_window() {
  local value
  # Values of the machine, in the environment and in the settings of the user. None of them may count.
  export AUTO_COMPACT_WINDOW=300000 CLAUDE_CODE_AUTO_COMPACT_WINDOW=300000 CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=50 DISABLE_AUTO_COMPACT=1
  mkdir -p "$HOME/.claude"
  echo '{"autoCompactEnabled": false, "env": {"CLAUDE_CODE_AUTO_COMPACT_WINDOW": "250000",
    "CLAUDE_AUTOCOMPACT_PCT_OVERRIDE": "60", "DISABLE_AUTO_COMPACT": "1"}}' > "$HOME/.claude/settings.json"
  queue 1
  dispatch once; eventually started 1
  eq "$(cat "$STUB/calls/ABC-1/auto-compact")" "window=200000 percent= disabled= enabled=true"
  has "$T/d/dispatch.log" "$(state 1 session), auto-compact window 200000"
  finish 1
  for value in "''" 200k 0200000 -200000 99999 1000001 99999999999999999999; do
    config "AUTO_COMPACT_WINDOW=$value"
    ! dispatch install 2> "$T/err" || fail "accepted AUTO_COMPACT_WINDOW=$value"
    has "$T/err" "config: AUTO_COMPACT_WINDOW must be a number of tokens from 100000 to 1000000"
  done
  for value in AUTO_COMPACT_WINDOW=100000 AUTO_COMPACT_WINDOW=1000000; do
    config "$value"
    dispatch install > /dev/null || fail "refused $value"
  done
  config AUTO_COMPACT_WINDOW=150000
  queue 2
  dispatch once; eventually started 2
  eq "$(cat "$STUB/calls/ABC-2/auto-compact")" "window=150000 percent= disabled= enabled=true"
  has "$T/d/dispatch.log" "$(state 2 session), auto-compact window 150000"
}
second_dispatcher() { # starts its own ABC-1 and prints the pid of that job
  sed -e "s|$T/d\"|$T/d2\"|" -e "s|$T/wt|$T/wt2|" "$T/machine.sh" > "$T/machine2.sh"
  cp "$T/config.sh" "$T/first.sh"; config BRANCH_PREFIX=other; publish_config
  mkdir "$T/d2"; cp -R "$T/d/tickets" "$T/d2/tickets"; echo 1 > "$T/d2/queue.txt"
  dispatch2 once
  mv -f "$T/first.sh" "$T/config.sh"
  sed -n 's/^pid=//p' "$T/d2/state/ABC-1.state"
}
test_stopping_a_session_leaves_others_alone() {
  local lookalike other
  config STALL_TIMEOUT=100 MAX_JOBS=2
  queue 1 11
  other="$(second_dispatcher)"
  dispatch once; eventually started 3
  eventually test -s "$(state 11 log)"; eventually test -s "$(state 1 log)"
  lookalike="$(claude_pid 11)"
  dispatch once; clock 1100; echo '{}' >> "$(state 11 log)"
  dispatch once; eventually started 4
  eq "$(state 1 resumes) $(state 11 resumes)" "1 "
  ! gone "$lookalike" || fail "stopped the session of another ticket"
  ! gone "$other" || fail "stopped the job of another dispatcher"
}
test_job_without_a_saved_session_is_found_by_pid() {
  local other own
  config STALL_TIMEOUT=100
  queue 1
  other="$(second_dispatcher)"
  dispatch once; eventually started 2; eventually test -s "$(state 1 log)"
  own="$(state 1 pid)"
  grep -v '^session=' "$T/d/state/ABC-1.state" > "$T/state"; cp -f "$T/state" "$T/d/state/ABC-1.state"
  dispatch once; clock 1099; dispatch once
  started 2 || fail "took a live job for dead"
  clock 1100; dispatch once; eventually started 3
  gone "$own" || fail "the stalled job is still running"
  ! gone "$other" || fail "stopped the job of another dispatcher"
}
test_result_of_a_hung_session_counts() {
  config STALL_TIMEOUT=100
  queue 1
  dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  printf '{"type":"result","result":"DISPATCH_RESULT: ready 7 %s"}\n' "$SHA" >> "$(state 1 log)"
  dispatch once; clock 1100; dispatch once
  eq "$(state 1 status)" "done"
}
test_build_lock_never_outlives_its_job() {
  local build child waiter
  config 'BUILD_LOCK="$DISPATCH_HOME/build.lock"' MAX_RESUMES=0
  # Ignores SIGTERM and has a child, so only killing the whole tree works.
  printf 'trap "" TERM\nsleep 300 &\necho "$$ $!" > "%s/pids"\nwait\nsleep 300\n' "$T" > "$STUB/build"
  queue 1
  dispatch once; eventually test -s "$T/pids"
  read -r build child < "$T/pids"
  sleep 60 & waiter="$!"
  DISPATCH_JOB_PID="$waiter" BUILD_LOCK="$T/d/build.lock" "$BASH" "$ROOT/build-lock.sh" touch "$T/late" 2>/dev/null &
  kill -9 "$waiter" # a SIGTERM can get lost while the shell still starts the command
  wait "$!"; eq "$?" 1
  kill -9 "$(state 1 pid)"; eventually gone "$(state 1 pid)"
  DISPATCH_JOB_PID="$waiter" BUILD_LOCK="$T/free.lock" "$BASH" "$ROOT/build-lock.sh" touch "$T/late" 2>/dev/null
  eq "$?" 1
  BUILD_LOCK="$T/d/build.lock" "$BASH" "$ROOT/build-lock.sh" touch "$T/next"
  gone "$build" || fail "the build outlived its job"
  gone "$child" || fail "a child of the build outlived its job"
  [ ! -e "$T/late" ] || fail "a build started after its job had ended"
}
test_no_result_is_resumed_then_stuck() {
  local session i
  queue 1
  dispatch once; eventually started 1
  session="$(state 1 session)"
  finish 1 0 "I stopped early."; dispatch once; eventually started 2
  finish 1 1 ""; dispatch once; eventually started 3
  has "$STUB/calls/ABC-1/args" --resume
  has "$STUB/calls/ABC-1/stdin" "never open a second pull request"
  [ ! -e "$T/notified" ] || fail "notified too early"
  finish 1 0 "Still nothing."; dispatch once
  eq "$(state 1 status) $(state 1 session)" "stuck $session"
  eventually test -s "$T/notified"
  has "$T/notified" "stuck ABC-1 exit code 0 without a valid DISPATCH_RESULT, after 2 resumes"
  for i in 1 2; do dispatch once; done
  started 3 || fail "resumed a stuck ticket"
}
test_session_that_never_began_is_not_resumed() {
  queue 1
  touch "$STUB/no-session"
  dispatch once; eventually test -f "$T/d/state/ABC-1.exit"
  rm "${STUB:?}/no-session"
  dispatch once; eventually started 2
  has "$STUB/calls/ABC-1/args" --session-id
}
test_session_survives_an_attempt_that_fails_early() {
  local session
  config MAX_RESUMES=9
  queue 1
  dispatch once; eventually started 1
  session="$(state 1 session)"
  finish 1 0 ""
  echo "network error" > "$STUB/no-session"
  dispatch once; eventually started 2; eventually test -f "$T/d/state/ABC-1.exit"
  dispatch once; eventually started 3; eventually test -f "$T/d/state/ABC-1.exit"
  has "$STUB/calls/ABC-1/args" --resume
  has "$STUB/calls/ABC-1/args" "$session"
  echo "No conversation found with session ID: $session" > "$STUB/no-session"
  dispatch once; eventually started 4; eventually test -f "$T/d/state/ABC-1.exit"
  rm "${STUB:?}/no-session"
  dispatch once; eventually started 5
  has "$STUB/calls/ABC-1/args" --session-id
  [ "$(state 1 session)" != "$session" ] || fail "reused a session that Claude no longer has"
}
parks() { # <reason> <final message> [exit code]; the ticket parks, tells it once, and nothing launches it again
  local loop
  webhook
  queue 1
  dispatch once; eventually started 1
  finish 1 "${3:-0}" "$2"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked $1"
  has <(dispatch status) "ABC-1 parked"
  has <(dispatch status) "parked: ABC-1 ($1) "
  dispatch once; dispatch once
  start_loop; sleep 1.2; stop_loop
  echo 1 >> "$T/d/queue.txt"
  dispatch once
  has "$T/d/dispatch.log" "ABC-1: not launched, because it is parked: $1"
  eq "$(cat "$T/d/queue.txt")" ""
  started 1 || fail "launched a parked ticket"
  eventually test -s "$T/notified"
  eq "$(cat "$T/notified")" "parked ABC-1 $1"
  eq "$(sent '"\(.event) \(.ticket) \(.note)"')" "parked ABC-1 $1 "
  eq "$(state 1 status) $(state 1 reason) $(state 1 attempt) $(state 1 resumes)" "parked $1 1 "
}
test_review_cap_parks() { parks review-cap "DISPATCH_RESULT: parked review-cap"; }
test_size_limit_parks() { parks size-limit "DISPATCH_RESULT: parked size-limit"; }
test_nit_hold_parks() { parks nit-hold "DISPATCH_RESULT: parked nit-hold"; }
test_awaiting_human_parks() { parks awaiting-human "DISPATCH_RESULT: parked awaiting-human" 1; }
test_blocked_by_parks() {
  merged other "ABC-8: x"
  parks blocked-by:ABC-9 "DISPATCH_RESULT: parked blocked-by:ABC-9"
}
BASE1=1111111111111111111111111111111111111111 BASE2=2222222222222222222222222222222222222222
inputs() { # <jq filter>; changes the pull requests of the parked ticket's branch. The hours of "at" are in order.
  jq "def at(\$h): \"2026-01-02T0\(\$h):00:00Z\";
    def by(\$type; \$role; \$h; \$body): {author: {__typename: \$type}, authorAssociation: \$role, viewerDidAuthor: false, createdAt: at(\$h), body: \$body};
    def owner(\$h; \$body): by(\"User\"; \"OWNER\"; \$h; \$body) | .viewerDidAuthor = true;
    def answer(\$h; \$body): owner(\$h; \"\") + {first: {nodes: [{body: \$body}]}};
    def labeled(\$type; \$h): {createdAt: at(\$h), actor: {__typename: \$type}};
    def resolved(\$login): {isResolved: true, resolvedBy: {login: \$login}};
    $1" "$STUB/inputs.json" > "$T/inputs.tmp" && mv -f "$T/inputs.tmp" "$STUB/inputs.json"
}
parked_with_inputs() { # <reason>; parks ABC-1, whose pull request has a base, a label and a comment
  echo "[{\"headRefOid\": \"$SHA\", \"isCrossRepository\": false, \"labels\": {\"nodes\": []}, \"comments\": {\"nodes\": []}, \"reviews\": {\"nodes\": []}, \"marks\": {\"nodes\": []}, \"threads\": {\"nodes\": []}}]" > "$STUB/inputs.json"
  inputs '.[0].labels.nodes = [labeled("User"; 1)] | .[0].comments.nodes = [owner(1; "x")]'
  echo "$BASE1" > "$STUB/base"
  queue 1
  dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: parked $1"; dispatch once
  eq "$(state 1 status) $(state 1 inputs | cut -d " " -f 1-4)" "parked $BASE1 2026-01-02T01:00:00Z 2026-01-02T01:00:00Z 0"
}
stays_parked() { # <what changed>
  dispatch once
  eq "$1: $(state 1 status) $(state 1 attempt)" "$1: parked 1"
}
unparks() { # <reason> <what changed> [reason at first, if it was another one]
  dispatch once; eventually started 2
  eq "$(state 1 status) $(state 1 attempt) $(state 1 resumes)" "running 2 0"
  has "$STUB/calls/ABC-1/args" --resume
  has "$T/d/dispatch.log" "ABC-1: no longer parked, because of a change: $2"
  has "$STUB/calls/ABC-1/stdin" "This ticket was parked: $1. Since then there is a new input: $2."
  eventually test -s "$T/notified"
  eq "$(cat "$T/notified")" "parked ABC-1 ${3:-$1}"
}
test_label_unparks_review_cap() {
  parked_with_inputs review-cap
  inputs '.[0].labels.nodes += [labeled("Bot"; 2)]'; stays_parked "label of a bot"
  inputs '.[0].labels.nodes += [labeled("User"; 3)]'; unparks review-cap labels
}
test_base_merge_unparks_size_limit() {
  parked_with_inputs size-limit
  merged other "ABC-9: x"; stays_parked "another merge"
  inputs ".[0].headRefOid = \"$BASE2\""; stays_parked "push without a merge of the base"
  echo "$BASE2" > "$STUB/base"; unparks size-limit base
}
test_answer_unparks_nit_hold() {
  parked_with_inputs nit-hold
  inputs '.[0].reviews.nodes += [answer(2; "🤖 dispatch: Fixed in 1234567.")]'; stays_parked "answer of a worker"
  inputs '.[0].reviews.nodes += [by("Bot"; "NONE"; 3; "")]'; stays_parked "review of a bot"
  inputs '.[0].reviews.nodes += [answer(4; "Leave it.")]'; unparks nit-hold comments
}
test_comment_unparks_awaiting_human() {
  parked_with_inputs awaiting-human
  inputs '.[0].comments.nodes += [by("Bot"; "NONE"; 2; "x")]'; stays_parked "comment of a bot"
  inputs '.[0].comments.nodes += [by("User"; "NONE"; 3; "x")]'; stays_parked "comment of a stranger"
  inputs '.[0].comments.nodes += [owner(4; "🤖 dispatch: x")]'; stays_parked "comment of a worker"
  inputs '. += [.[0] | .isCrossRepository = true | .comments.nodes = [owner(5; "x")]]'; stays_parked "comment on a fork"
  inputs 'map(.comments.nodes = [])'; stays_parked "deleted comments"
  inputs '.[0].comments.nodes += [by("User"; "COLLABORATOR"; 6; "Do it.")]'; unparks awaiting-human comments
}
test_mark_as_ready_unparks_and_is_kept() {
  parked_with_inputs awaiting-human
  open_pr
  inputs '.[0].marks.nodes += [labeled("Bot"; 2)]'; stays_parked "marked ready by a workflow"
  marked User 03; inputs '.[0].marks.nodes += [labeled("User"; 3)]'; unparks awaiting-human ready
  [ ! -e "$STUB/flips" ] || fail "made a pull request a draft that a person marked ready"
  # Nor before it resumes a session that ended without a result.
  finish 1 0 ""; dispatch once; eventually started 3
  [ ! -e "$STUB/flips" ] || fail "made it a draft before a resume"
}
test_approval_unparks() {
  parked_with_inputs awaiting-human
  approves() { echo "by(\"$1\"; \"$2\"; $3; \"\") | .state = \"APPROVED\""; }
  inputs ".[0].reviews.nodes += [$(approves Bot NONE 2)]"; stays_parked "approval of a bot"
  inputs ".[0].reviews.nodes += [$(approves User NONE 3)]"; stays_parked "approval of a stranger"
  inputs ".[0].reviews.nodes += [$(approves User MEMBER 4)]"; unparks awaiting-human approval
}
test_resolved_thread_unparks() {
  parked_with_inputs review-cap
  inputs '.[0].threads.nodes = [{isResolved: false, resolvedBy: null}]'; stays_parked "new thread"
  inputs '.[0].threads.nodes += [resolved("github-actions[bot]")]'; stays_parked "thread that a bot resolved"
  inputs '.[0].threads.nodes[0] = resolved("person")'; unparks review-cap threads
}
test_resolved_threads_of_before_the_park_do_not_count() {
  parked_with_inputs awaiting-human
  # As an older engine recorded them, without the last three.
  inputs '.[0].marks.nodes = [labeled("User"; 2)] | .[0].threads.nodes = [resolved("person")] |
    .[0].reviews.nodes = [by("User"; "OWNER"; 2; "") | .state = "APPROVED"]'
  sed 's/^\(inputs=.*\) 0 0 0$/\1/' "$T/d/state/ABC-1.state" > "$T/state"; mv -f "$T/state" "$T/d/state/ABC-1.state"
  stays_parked "decisions that the older engine did not record"
  inputs '.[0].threads.nodes[0].isResolved = false'; stays_parked "thread that is open again"
  inputs '.[0].threads.nodes[0].isResolved = true'; unparks awaiting-human threads
}
test_finished_blocker_unparks_blocked_by() {
  parked_with_inputs blocked-by:ABC-9
  merged other "ABC-8: x"; stays_parked "merge of another ticket"
  merged other "ABC-9: x"; unparks blocked-by:ABC-9 blocker
}
test_blocker_that_is_done_in_linear_unparks() {
  export LINEAR_API_KEY=key
  echo started > "$STUB/linear/ABC-9"
  parked_with_inputs blocked-by:ABC-9
  touch "$STUB/linear-down"; stays_parked "Linear is down"
  rm "${STUB:?}/linear-down"; echo completed > "$STUB/linear/ABC-9"; unparks blocked-by:ABC-9 blocker
}
test_blocker_that_finished_before_the_park_unparks_once() {
  queue 1
  dispatch once; eventually started 1
  merged other "ABC-9: x"
  finish 1 0 "DISPATCH_RESULT: parked blocked-by:ABC-9"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked blocked-by:ABC-9"
  unparks blocked-by:ABC-9 blocker
  has "$T/d/dispatch.log" "ABC-1: every blocker is finished"
  # A session that does not accept that must not run again and again.
  # A push that a cap refused in the same session does not hide why.
  mkdir -p "$T/d/push-guard/ABC-1"; echo "of CI_CAP=1" > "$T/d/push-guard/ABC-1/refused"
  finish 1 0 "DISPATCH_RESULT: parked blocked-by:ABC-9"; dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason) $(state 1 attempt)" "parked awaiting-human 2"
  has "$T/d/dispatch.log" "ABC-1: parked: awaiting-human: its session reported blocked-by:ABC-9 again"
  repeat_is_notified() { grep -q "^parked ABC-1 awaiting-human: its session reported blocked-by:ABC-9 again" "$T/notified"; }
  eventually repeat_is_notified
}
test_blocker_that_one_source_does_not_know() {
  export LINEAR_API_KEY=key
  echo started > "$STUB/linear/ABC-9"
  parked_with_inputs blocked-by:ABC-9
  merged other "ABC-8: x"
  touch "$STUB/search-down" "$STUB/linear-error"; stays_parked "no answer"
  echo completed > "$STUB/linear/ABC-9"; stays_parked "an error with HTTP 200"
  rm "${STUB:?}/linear-error"; unparks blocked-by:ABC-9 blocker
}
test_every_parked_ticket_is_checked_for_its_blocker_in_each_pass() {
  local n
  config MAX_JOBS=3
  queue 1 2 3
  dispatch once; eventually started 3
  for n in 1 2 3; do finish "$n" 0 "DISPATCH_RESULT: parked blocked-by:ABC-9"; done
  dispatch once
  merged other "ABC-9: x"; dispatch once; eventually started 6
  eq "$(for n in 1 2 3; do state "$n" status; done | tr '\n' ' ')" "running running running "
}
test_parked_ticket_waits_for_the_blockers_in_its_file_too() {
  parked_with_inputs blocked-by:ABC-9
  echo "Blocked by: ABC-10, ABC-11" >> "$T/d/tickets/ABC-1.md"
  merged other "ABC-9: x"; stays_parked "blockers in the ticket file"
  has <(dispatch status) "parked: ABC-1 (blocked-by:ABC-10) "
  jq -n '[9, 10, 11] | map({headRefName: "other", title: "ABC-\(.): x"})' > "$STUB/merged.json"
  unparks blocked-by:ABC-10 blocker blocked-by:ABC-9
}
test_blocker_in_the_file_that_is_reported_after_it_finished() {
  parked_with_inputs blocked-by:ABC-9
  echo "Blocked by: ABC-10, ABC-11" >> "$T/d/tickets/ABC-1.md"
  jq -n '[9, 10, 11] | map({headRefName: "other", title: "ABC-\(.): x"})' > "$STUB/merged.json"
  unparks blocked-by:ABC-9 blocker
  finish 1 0 "DISPATCH_RESULT: parked blocked-by:ABC-11"; dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason) $(state 1 attempt)" "parked awaiting-human 2"
}
test_older_engine_parked_it_for_a_blocker() {
  parked_with_inputs blocked-by:ABC-9
  # That engine saved the blocker only in the reason, and recorded here that it was merged before.
  sed -e '/^blocker=/d' -e 's/^\(inputs=[^ ]* [^ ]* [^ ]*\) 0 0 /\1 1 - /' "$T/d/state/ABC-1.state" > "$T/state"
  mv -f "$T/state" "$T/d/state/ABC-1.state"
  echo "Blocked by: ABC-10" >> "$T/d/tickets/ABC-1.md"
  merged other "ABC-10: x"; stays_parked "blocker in the reason"
  merged other "ABC-9: x"; stays_parked "blocker in the ticket file"
  jq -n '[9, 10] | map({headRefName: "other", title: "ABC-\(.): x"})' > "$STUB/merged.json"
  unparks blocked-by:ABC-10 blocker blocked-by:ABC-9
}
notes() { sent '"\(.event) \(.note),"'; }
test_canceled_blocker_changes_the_reason_of_a_parked_ticket() {
  local down
  webhook
  export LINEAR_API_KEY=key
  echo started > "$STUB/linear/ABC-9"
  parked_with_inputs blocked-by:ABC-9
  merged other "ABC-8: x"
  echo canceled > "$STUB/linear/ABC-9"
  touch "$STUB/search-down"; stays_parked "GitHub does not say if it is merged"
  eq "$(state 1 reason)" "blocked-by:ABC-9"
  rm "${STUB:?}/search-down"; stays_parked "canceled"; stays_parked "canceled before"
  # A missing answer does not change the reason, so the next one does not report it again.
  for down in linear-down linear-error search-down gh-down; do
    touch "$STUB/$down"; stays_parked "$down"
    eq "$down: $(state 1 reason)" "$down: blocker-canceled:ABC-9"
    rm "${STUB:?}/$down"; stays_parked "after $down"
  done
  has <(dispatch status) "parked: ABC-1 (blocker-canceled:ABC-9) "
  has "$T/d/dispatch.log" "ABC-1: parked: blocker-canceled:ABC-9"
  two_lines() { [ "$(wc -l < "$T/notified" | tr -d ' ')" = 2 ]; }
  eventually two_lines
  eq "$(sort "$T/notified" | tr '\n' ,)" "parked ABC-1 blocked-by:ABC-9,parked ABC-1 blocker-canceled:ABC-9,"
  eq "$(notes)" "parked blocked-by:ABC-9, parked blocker-canceled:ABC-9, "
  # A person can reopen the issue and finish it.
  echo started > "$STUB/linear/ABC-9"; stays_parked "open again"
  eq "$(state 1 reason)" "blocked-by:ABC-9"
  echo completed > "$STUB/linear/ABC-9"; dispatch once; eventually started 2
}
test_comment_unparks_a_ticket_whose_blocker_is_canceled() {
  export LINEAR_API_KEY=key
  echo started > "$STUB/linear/ABC-9"
  parked_with_inputs blocked-by:ABC-9
  # The new reason must not hide a comment that no pass has seen yet.
  inputs '.[0].comments.nodes += [owner(2; "Go on without it.")]'
  echo canceled > "$STUB/linear/ABC-9"; dispatch once; eventually started 2
  has "$STUB/calls/ABC-1/stdin" "This ticket was parked: blocker-canceled:ABC-9. Since then there is a new input: comments."
}
test_canceled_blocker_parks_a_queued_ticket() {
  export LINEAR_API_KEY=lin_secret
  queue 1
  echo "Blocked by: ABC-11, ABC-12" >> "$T/d/tickets/ABC-1.md"
  echo started > "$STUB/linear/ABC-11"; echo canceled > "$STUB/linear/ABC-12"
  # Open pull requests of other tickets, which must stay as they are.
  echo '[{"number":8,"state":"OPEN","headRefOid":"x","isDraft":false}]' > "$STUB/prs.json"
  dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason) $(cat "$T/d/queue.txt")" "parked blocker-canceled:ABC-12 "
  eventually test -s "$T/notified"
  eq "$(cat "$T/notified")" "parked ABC-1 blocker-canceled:ABC-12"
  # A person decides that it does not need that blocker.
  sed 's/, ABC-12//' "$T/d/tickets/ABC-1.md" > "$T/ticket"; mv -f "$T/ticket" "$T/d/tickets/ABC-1.md"
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked blocked-by:ABC-11"
  rm "${STUB:?}/prs.json"
  echo completed > "$STUB/linear/ABC-11"; dispatch once; eventually started 1
  eq "$(state 1 status) $(cat "$STUB/flips" 2>/dev/null)" "running "
  has "$STUB/calls/ABC-1/args" --session-id
}
test_canceled_blocker_parks_a_ticket_that_waits_or_is_stuck() {
  export LINEAR_API_KEY=lin_secret
  queue 1
  dispatch once; eventually started 1
  echo "Blocked by: ABC-12" >> "$T/d/tickets/ABC-1.md"
  echo canceled > "$STUB/linear/ABC-12"
  finish 1 0 ""; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked blocker-canceled:ABC-12"
  echo completed > "$STUB/linear/ABC-12"; dispatch once; eventually started 2
  finish 1 0 "DISPATCH_RESULT: stuck x"; dispatch once
  echo canceled > "$STUB/linear/ABC-12"
  echo 1 >> "$T/d/queue.txt"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked blocker-canceled:ABC-12"
}
test_merged_blocker_that_is_canceled_is_finished() {
  export LINEAR_API_KEY=lin_secret
  blocked_ticket
  echo canceled > "$STUB/linear/ABC-12"
  merged other "ABC-12: x"; dispatch once; eventually started 1
}
test_pull_request_is_a_draft_before_a_parked_ticket_is_queued() {
  parked_with_inputs awaiting-human
  dispatch hold 1
  open_pr; dispatch once
  [ ! -e "$STUB/flips" ] || fail "changed the pull request of a parked ticket"
  inputs '.[0].comments.nodes += [owner(2; "x")]'; dispatch once
  eq "$(state 1 status) $(cat "$STUB/flips")" "waiting 7 draft=true"
  has "$T/d/dispatch.log" "ABC-1: PR #7 -> draft at $SHA: a resume is queued: a change: comments"
}
test_inputs_that_github_does_not_answer_are_no_change() {
  queue 1
  dispatch once; eventually started 1
  touch "$STUB/gh-down"
  finish 1 0 "DISPATCH_RESULT: parked awaiting-human"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "running could not park it yet; see dispatch.log"
  rm "${STUB:?}/gh-down"; dispatch once
  # Like a ticket that an older engine parked. The first answer is what later ones are compared with.
  sed '/^inputs=/d' "$T/d/state/ABC-1.state" > "$T/state"; mv -f "$T/state" "$T/d/state/ABC-1.state"
  stays_parked "first answer"
  eq "$(state 1 inputs)" "0 0 0 0 0 0 0 0"
  touch "$STUB/gh-down"; stays_parked "GitHub is down"
  rm "${STUB:?}/gh-down"
  echo '[{"headRefOid": "x", "labels": {"nodes": []}, "comments": {"nodes": []}, "reviews": {"nodes": []}, "marks": {"nodes": []}, "threads": {"nodes": []}}]' > "$STUB/inputs.json"
  echo '{"message": "Not Found"}' > "$STUB/base"; stays_parked "no answer about the base"
  eq "$(state 1 inputs)" "0 0 0 0 0 0 0 0"
}
test_parked_tickets_take_turns() {
  local n calls
  calls() { : > "$STUB/gh-calls"; dispatch once; wc -l < "$STUB/gh-calls" | tr -d ' '; }
  parked_with_inputs awaiting-human
  calls="$(calls)"
  config MAX_JOBS=3
  queue 2 3 4
  dispatch once; eventually started 4
  for n in 2 3 4; do dispatch hold "$n"; finish "$n" 0 "DISPATCH_RESULT: parked awaiting-human"; done
  dispatch once; dispatch hold 1
  # As an older engine leaves them, without inputs. Tickets that stay parked do not keep the others waiting.
  for n in 1 2 3 4; do sed '/^inputs=/d' "$T/d/state/ABC-$n.state" > "$T/state"; mv -f "$T/state" "$T/d/state/ABC-$n.state"; done
  # A pass makes no more requests for four parked tickets than for one.
  for n in 1 2 3 4; do eq "$(calls)" "$calls"; done
  eq "$(for n in 1 2 3 4; do state "$n" inputs | wc -l; done | tr -d ' ' | tr '\n' ' ')" "1 1 1 1 "
  # Each one gets its turn, for its inputs and for a merge.
  inputs '.[0].comments.nodes += [owner(2; "x")]'
  dispatch once; dispatch once
  eq "$(for n in 1 2 3 4; do state "$n" status; done | sort | tr '\n' ' ')" "parked parked waiting waiting "
  echo '[{"number":7,"state":"MERGED"}]' > "$STUB/prs.json"
  dispatch once; dispatch once
  eq "$(for n in 1 2 3 4; do state "$n" status; done | sort | tr '\n' ' ')" "merged merged merged merged "
}
test_prompt_names_the_new_input_until_a_result() {
  parked_with_inputs awaiting-human
  inputs '.[0].comments.nodes += [owner(2; "x")]'; unparks awaiting-human comments
  finish 1 0 ""; dispatch once; eventually started 3
  has "$STUB/calls/ABC-1/stdin" "a new input: comments."
  finish 1 0 "DISPATCH_RESULT: parked nit-hold"; dispatch once
  eq "$(state 1 unparked)" ""
  inputs '.[0].labels.nodes += [labeled("User"; 3)]'; dispatch once; eventually started 4
  has "$STUB/calls/ABC-1/stdin" "This ticket was parked: nit-hold. Since then there is a new input: labels."
  finish 1 0 "DISPATCH_RESULT: stuck x"; dispatch once
  eq "$(state 1 unparked)" ""
  echo 1 >> "$T/d/queue.txt"; dispatch once; eventually started 5
  ! grep -qF "This ticket was parked" "$STUB/calls/ABC-1/stdin" || fail "named an input that a session has handled"
}
test_each_park_tells_it_once() {
  parked_with_inputs awaiting-human
  dispatch hold 1
  inputs '.[0].comments.nodes += [owner(2; "x")]'; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "waiting no longer parked, because of a change: comments"
  dispatch release 1; dispatch once; eventually started 2
  finish 1 0 "DISPATCH_RESULT: parked review-cap"; dispatch once; dispatch once; dispatch once
  two_lines() { [ "$(wc -l < "$T/notified" | tr -d ' ')" = 2 ]; }
  eventually two_lines
  eq "$(tr '\n' , < "$T/notified")" "parked ABC-1 awaiting-human,parked ABC-1 review-cap,"
  # After it is unparked, a real stall still has its full number of resumes.
  inputs '.[0].comments.nodes += [owner(3; "x")]'; dispatch once; eventually started 3
  finish 1 0 ""; dispatch once; eventually started 4
  eq "$(state 1 status) $(state 1 resumes)" "running 1"
}
test_block_is_classified() {
  local n
  config MAX_JOBS=5
  queue 1 2 3 4 5
  dispatch once; eventually started 5
  finish 1 0 "DISPATCH_RESULT: stuck size-limit: 600 lines"
  finish 2 0 "DISPATCH_RESULT: stuck blocked-by: abc-9, which is open"
  finish 3 0 "DISPATCH_RESULT: parked blocked-by:XYZ-9"
  finish 4 0 "DISPATCH_RESULT: parked for a reason of its own"
  finish 5 0 "DISPATCH_RESULT: stuck size-limits.txt is missing"
  dispatch once
  eq "$(for n in 1 2 3 4; do echo "$(state "$n" status) $(state "$n" reason)"; done | tr '\n' ,)" \
    "parked size-limit,parked blocked-by:ABC-9,parked awaiting-human,parked awaiting-human,"
  eq "$(state 4 result)" "parked for a reason of its own"
  eq "$(state 5 status) $(state 5 reason)" "stuck size-limits.txt is missing"
}
test_block_is_classified_despite_its_punctuation() {
  config MAX_JOBS=5
  queue 1 2 3 4 5
  dispatch once; eventually started 5
  finish 1 0 "DISPATCH_RESULT: Parked: review-cap."
  finish 2 0 "DISPATCH_RESULT: parked: something else"
  finish 3 0 "DISPATCH_RESULT: stuck size-limit.txt is missing"
  finish 4 0 "DISPATCH_RESULT: stuck blocked-by: 3 failing tests"
  finish 5 0 "DISPATCH_RESULT: stuck blocked-by: network outage"
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
  eq "$(state 2 status) $(state 2 reason)" "parked awaiting-human"
  eq "$(state 3 status) $(state 3 reason)" "stuck size-limit.txt is missing"
  eq "$(state 4 status) $(state 4 reason)" "stuck blocked-by: 3 failing tests"
  eq "$(state 5 status) $(state 5 reason)" "stuck blocked-by: network outage"
}
test_stalls_are_resumed_until_a_rule_blocks() {
  config STALL_TIMEOUT=100
  queue 1
  dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  dispatch once; clock 1100; dispatch once; eventually started 2
  eventually test -s "$(state 1 log)"
  kill -9 "$(state 1 pid)"; eventually gone "$(state 1 pid)"
  dispatch once; eventually started 3
  eq "$(state 1 status) $(state 1 resumes)" "running 2"
  finish 1 0 "DISPATCH_RESULT: parked review-cap"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
}
test_park_opens_a_draft_that_says_why() {
  local head
  export LINEAR_API_KEY=lin_secret
  queue 1
  dispatch once; eventually started 1
  printf '#!/bin/sh\nexit 1\n' > "$T/repo/.git/hooks/pre-push"; chmod +x "$T/repo/.git/hooks/pre-push"
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "local work"
  head="$(git -C "$T/wt/abc-1" rev-parse HEAD)"
  : > "$STUB/gh-calls"; rm -rf "${STUB:?}/requests"
  finish 1 0 "DISPATCH_RESULT: parked awaiting-human: Which key, A or ghp_secret1?"; dispatch once
  eq "$(origin_ref "$(state 1 branch)")" "$head"
  has "$STUB/opened" "--draft --base main --head $(state 1 branch) --title ABC-1: Fix: the Thing #1 --body 🤖 dispatch:"
  eq "$(cat "$STUB/states")" "$head failure awaiting-human: Which key, A or [redacted]?"
  has <(dispatch status) "parked: ABC-1 (awaiting-human: Which key, A or ghp_secret1?) "
  # The state is only on the pull request: once, and in no issue on GitHub or in Linear.
  dispatch once; dispatch once
  eq "$(state 1 status) $(wc -l < "$STUB/opened" | tr -d ' ') $(wc -l < "$STUB/states" | tr -d ' ')" "parked 1 1"
  ! grep -q "^issue" "$STUB/gh-calls" || fail "used an issue"
  ! grep -rqE "issueCreate|commentCreate" "$STUB/requests" || fail "wrote to Linear"
}
test_every_reason_is_on_the_pull_request() {
  local n
  config MAX_JOBS=4
  queue 1 2 3 4
  dispatch once; eventually started 4
  echo "[{\"number\":7,\"state\":\"OPEN\",\"isDraft\":true,\"headRefOid\":\"$SHA\"}]" > "$STUB/prs.json"
  finish 1 0 "DISPATCH_RESULT: parked review-cap"
  finish 2 0 "DISPATCH_RESULT: parked size-limit"
  finish 3 0 "DISPATCH_RESULT: parked blocked-by:ABC-9"
  finish 4 0 "DISPATCH_RESULT: parked: $(printf 'é%.0s' {1..200})"
  dispatch once
  eq "$(LC_ALL=C sort "$STUB/states")" "$SHA failure awaiting-human: $(printf 'é%.0s' {1..124})
$SHA failure blocked-by:ABC-9
$SHA failure review-cap
$SHA failure size-limit"
  [ ! -e "$STUB/opened" ] || fail "opened a second pull request"
}
test_park_that_github_did_not_show_is_shown_later() {
  queue 1; dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: parked size-limit"; dispatch once
  eq "$(state 1 status) $(state 1 inputs)" "parked 0 0 0 0 0 0 0 0"
  [ ! -e "$STUB/opened" ] || fail "opened a pull request without commits"
  # As an older engine leaves a ticket whose branch has commits, but no pull request.
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "local work"
  touch "$STUB/create-down"; stays_parked "no pull request"
  has "$T/d/dispatch.log" "ABC-1: could not open a pull request for $(state 1 branch)"
  rm "${STUB:?}/create-down"; touch "$STUB/state-down"
  # Its own pull request has a base, which none had before, and is no input.
  echo "$BASE2" > "$STUB/base"; stays_parked "opened by the engine"
  [ ! -e "$STUB/states" ] || fail "set a status while GitHub was down"
  rm "${STUB:?}/state-down"; stays_parked "status"
  eq "$(cat "$STUB/states")" "$(git -C "$T/wt/abc-1" rev-parse HEAD) failure size-limit"
  # The status follows the head.
  open_pr; stays_parked "push"
  eq "$(tail -n 1 "$STUB/states")" "$SHA failure size-limit"
}
test_draft_of_the_engine_is_no_input_if_the_answer_got_lost() {
  queue 1; dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: parked size-limit"; dispatch once
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "local work"
  touch "$STUB/create-lost" "$STUB/state-lost"; echo "$BASE1" > "$STUB/base"
  stays_parked "create"; stays_parked "opened by the engine"; stays_parked "again"
  eq "$(wc -l < "$STUB/opened" | tr -d ' ')" 1
  # An answer of a person on that draft counts, and ends the failure that GitHub has.
  rm "${STUB:?}/state-lost"; inputs '.[0].comments.nodes = [owner(2; "Go on.")]'; unparks size-limit comments
  eq "$(tail -n 1 "$STUB/states" | cut -d " " -f 2-)" "success not parked"
}
test_draft_of_the_engine_needs_a_local_review_to_become_ready() {
  local head
  reviewed_session
  head="$(git -C "$T/wt/abc-1" rev-parse HEAD)"; echo "$BASE1" > "$STUB/base"
  finish 1 0 "DISPATCH_RESULT: parked awaiting-human: Which one?"; dispatch once
  eq "$(origin_ref "$THING") $(reviews)" "$head 0"
  inputs '.[0].comments.nodes = [owner(2; "A")]'; dispatch once; eventually started 2
  has "$STUB/calls/ABC-1/stdin" "If the engine opened the pull request, it pushed the branch without this review."
  pr ".headRefOid = \"$head\" | .oid = \"$head\""
  finish 1 0 "DISPATCH_RESULT: ready 7 $head"; dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "in_review the local review has not passed at $head"
}
test_ci_review_of_a_head_that_the_engine_pushed_is_no_second_round() {
  local head
  reviewed_session
  head="$(git -C "$T/wt/abc-1" rev-parse HEAD)"; echo "$BASE1" > "$STUB/base"
  finds DEFECT; push_refused "fewer than 1"
  finish 1 0 "DISPATCH_RESULT: parked awaiting-human: Which one?"; dispatch once
  eq "$(origin_ref "$THING")" "$head"
  ci_finds 1 1 1 "$head"
  inputs '.[0].comments.nodes = [owner(2; "A")]'; dispatch once; eventually started 2
  # The fix gets its review, and the DEFECTs of the CI are what the next one is compared with.
  work second; push_refused "the DEFECT count did not drop, from 1 to 1"
  eq "$(local_results)" "BLOCK 1,BLOCK 1"
}
test_question_of_awaiting_human_is_kept_whole() {
  local n=0 text want
  config MAX_JOBS=5
  while IFS='|' read -r text want; do
    n=$((n + 1))
    queue "$n"; dispatch once; eventually started "$n"
    finish "$n" 0 "DISPATCH_RESULT: $text"; dispatch once
    eq "$text: $(state "$n" reason) $(state "$n" why)" "$text: awaiting-human $want"
  done << 'END'
parked awaiting-humans must approve|awaiting-humans must approve
parked awaiting-human-approval: X|awaiting-human-approval: X
parked: .env needs a key|.env needs a key
Parked. Awaiting-Human. .env needs a key|.env needs a key
parked awaiting-human|
END
}
test_title_of_the_draft_names_its_own_ticket() {
  # The title of another ticket would count as the pull request of that one.
  queue 1; echo "ABC-10: follow-up" > "$T/d/tickets/ABC-1.md"
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "local work"
  finish 1 0 "DISPATCH_RESULT: parked size-limit"; dispatch once
  has "$STUB/opened" "--title ABC-1: ABC-10: follow-up --body"
}
test_first_pull_request_that_a_person_opens_unparks() {
  queue 1; dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: parked size-limit"; dispatch once
  open_pr; echo "$BASE1" > "$STUB/base"
  echo "[{\"headRefOid\": \"$SHA\", \"labels\": {\"nodes\": []}, \"comments\": {\"nodes\": []}, \"reviews\": {\"nodes\": []}, \"marks\": {\"nodes\": []}, \"threads\": {\"nodes\": []}}]" > "$STUB/inputs.json"
  unparks size-limit base
  [ ! -e "$STUB/opened" ] || fail "opened a second pull request"
}
test_closed_pull_request_of_a_parked_ticket_stays_the_only_one() {
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "local work"
  echo "[{\"number\":7,\"state\":\"CLOSED\",\"isDraft\":true,\"headRefOid\":\"$SHA\"}]" > "$STUB/prs.json"
  finish 1 0 "DISPATCH_RESULT: parked nit-hold"; dispatch once
  eq "$(state 1 status) $(cat "$STUB/states")" "parked $SHA failure nit-hold"
  [ ! -e "$STUB/opened" ] || fail "opened a second pull request"
}
test_every_reason_makes_a_draft_first() {
  queue 1
  dispatch once; eventually started 1
  open_pr; touch "$STUB/flip-down"
  finish 1 0 "DISPATCH_RESULT: parked size-limit"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "running could not park it yet; see dispatch.log"
  rm "${STUB:?}/flip-down"; dispatch once
  eq "$(state 1 status) $(cat "$STUB/flips")" "parked 7 draft=true"
}
test_status_ends_when_the_ticket_is_no_longer_parked() {
  parked_with_inputs awaiting-human
  open_pr; stays_parked "status"
  touch "$STUB/state-down"
  inputs '.[0].comments.nodes += [owner(2; "x")]'; unparks awaiting-human comments
  eq "$(cat "$STUB/states")" "$SHA failure awaiting-human"
  rm "${STUB:?}/state-down"; dispatch once; dispatch once
  eq "$(cat "$STUB/states")" "$SHA failure awaiting-human
$SHA success not parked"
  # The same reason at the same head is shown again.
  finish 1 0 "DISPATCH_RESULT: parked awaiting-human"; dispatch once
  eq "$(tail -n 1 "$STUB/states")" "$SHA failure awaiting-human"
  dispatch cleanup 1 > /dev/null
  eq "$(tail -n 1 "$STUB/states")" "$SHA success not parked"
}
test_ready_check_ignores_the_status_of_the_engine() {
  local own='{context: "dispatch/state", state: "FAILURE", createdAt: "2026-01-02T00:00:00Z"}'
  reported
  checked ".checks = [$own]" in_review "no check has run at the head" ""
  checked ".checks += [$own]" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
}
test_cleanup_ends_the_parked_status() {
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "local work"
  finish 1 0 "DISPATCH_RESULT: parked size-limit"; dispatch once
  dispatch cleanup 1 > "$T/out"
  echo 1 >> "$T/d/queue.txt"
  dispatch once; eventually started 2
  eq "$(state 1 status) $(git -C "$T/wt/abc-1" log -1 --format=%s)" "running local work"
}
test_blocked_ticket_waits_for_every_blocker() {
  config MAX_JOBS=3
  queue 1 2 3
  printf 'Blocked by: none\n' >> "$T/d/tickets/ABC-1.md"
  printf 'x\n\n- **Blocked by:** ABC-1 (first (part)), [ABC-4](https://example.com/ABC-4).\r\n' >> "$T/d/tickets/ABC-2.md"
  dispatch once; eventually started 2
  eq "$(sort "$STUB/order" | tr '\n' ' ')" "ABC-1 ABC-3 "
  has <(dispatch status) "queued: 2"
  has <(dispatch status) "ABC-2 queued attempt= pid= branch= reviews=0 defects= blocked by ABC-1"
  merged x/abc-1-y; dispatch once
  eq "$(state 2 reason)" "blocked by ABC-4"
  merged x/abc-41-y "ABC-41: x" "See ABC-4"; dispatch once
  touch "$STUB/gh-down"; dispatch once
  started 2 || fail "started a blocked ticket"
  rm "${STUB:?}/gh-down"
  echo '[{"headRefName":"other","title":"ABC-4: x"},{"headRefName":"x/abc-1-y","title":""}]' > "$STUB/merged.json"
  dispatch once; eventually started 3
  eq "$(state 2 status) $(state 2 reason)" "running "
  has "$T/d/dispatch.log" "ABC-2: every blocker is finished"
  eq "$(cat "$T/d/queue.txt")" ""
}
test_blocker_is_merged_by_branch_name() {
  blocked_ticket
  merged someone/abc-121-x; stays_blocked "another ticket"
  merged someone/xabc-12-x; stays_blocked "another team"
  merged abc-12-x; stays_blocked "no prefix"
  merged someone/ABC-12-x; dispatch once; eventually started 1
}
test_blocker_is_merged_by_title() {
  blocked_ticket
  merged other "ABC-121: x"; stays_blocked "another ticket"
  merged other "Revert ABC-12: x"; stays_blocked "not at the start"
  merged other "x" "Closes ABC-12"; stays_blocked "only in the description"
  merged other "ABC-12: x" "" "someone/abc-11-y"; stays_blocked "not merged into the base branch"
  merged other "ABC-12: x"; dispatch once; eventually started 1
}
test_blocker_with_an_old_merge_is_found() {
  config MAX_JOBS=2
  blocked_ticket
  queue 2
  echo "Blocked by: ABC-13" >> "$T/d/tickets/ABC-2.md"
  jq -n '[{headRefName: "other", title: "ABC-12: x"}, {headRefName: "dispatch/abc-13-x", title: "x"}] | map(.old = true)' \
    > "$STUB/merged.json"
  touch "$STUB/search-down"; dispatch once
  eq "$(tr '\n' ' ' < "$T/d/queue.txt")" "1 2 "
  rm "${STUB:?}/search-down"
  dispatch once; eventually started 2
}
test_ready_blocker_blocks_until_it_is_merged() {
  queue 12
  dispatch once; eventually started 1
  finish 12
  blocked_ticket
  dispatch once
  eq "$(state 12 status)" "done"
  stays_blocked "ready but not merged"
  merged dispatch/abc-12-fix-the-thing-12; dispatch once; eventually started 2
}
test_blocker_is_done_in_linear() {
  local type
  export LINEAR_API_KEY=lin_secret
  blocked_ticket
  stays_blocked "unknown issue"
  for type in unstarted started duplicate; do
    echo "$type" > "$STUB/linear/ABC-12"; stays_blocked "$type"
  done
  echo completed > "$STUB/linear/ABC-12"
  touch "$STUB/linear-down"; stays_blocked "Linear is down"
  has "$T/d/dispatch.log" "Linear refused a request with HTTP 500"
  rm "${STUB:?}/linear-down"
  (unset LINEAR_API_KEY; stays_blocked "no key") || exit 1
  dispatch once; eventually started 1
  has "$STUB/curl-config" 'header = "Authorization: lin_secret"'
  eventually test -f "$STUB/calls/ABC-1/env"
  ! grep -qx LINEAR_API_KEY "$STUB/calls/ABC-1/env" || fail "the session got the key"
  ! grep -rqF lin_secret "$T/d" "$STUB/curl-args" || fail "the key was logged or passed as an argument"
}
issues() { # <type...>; queues ABC-1 and up, whose Linear issues have these state types
  local type n=0
  export LINEAR_API_KEY=lin_secret
  config MAX_JOBS=9
  for type in "$@"; do n=$((n + 1)); echo "$type" > "$STUB/linear/ABC-$n"; queue "$n"; done
}
test_new_job_moves_its_issue_to_in_progress() {
  issues backlog triage unstarted
  dispatch once; eventually started 3
  eq "$(tr '\n' ' ' < "$STUB/moved")" "ABC-1 progress-uuid ABC-2 progress-uuid ABC-3 progress-uuid "
  has "$T/d/dispatch.log" "ABC-1: moved to In Progress in Linear"
  ! grep -rqF lin_secret "$T/d" "$STUB/curl-args" || fail "the key was logged or passed as an argument"
}
test_new_job_never_moves_its_issue_back() {
  # An issue in review has the type "started".
  issues started completed canceled duplicate
  dispatch once; eventually started 4
  eq "$(grep -c '"id":"ABC-[1-4]"' "$STUB/curl-args")" 4
  [ ! -e "$STUB/moved" ] || fail "moved $(cat "$STUB/moved")"
  ! grep -F "in Linear" "$T/d/dispatch.log" || fail "logged a move"
}
test_job_starts_even_if_linear_does_not_move_its_issue() {
  local failed="could not move it to In Progress in Linear"
  issues unstarted unstarted unstarted unstarted
  only() { echo "$1" > "$T/d/queue.txt"; dispatch once; eventually started "$1"; eq "$(state "$1" status)" running; }
  touch "$STUB/linear-down"; only 1
  has "$T/d/dispatch.log" "Linear refused a request with HTTP 500"
  has "$T/d/dispatch.log" "ABC-1: $failed"
  rm "${STUB:?}/linear-down"; touch "$STUB/linear-error"; only 2
  has "$T/d/dispatch.log" "ABC-2: $failed: Internal error"
  rm "${STUB:?}/linear-error"; echo 200 > "$STUB/read-only"; only 3
  has "$T/d/dispatch.log" "ABC-3: $failed: Invalid scope: write required"
  echo 400 > "$STUB/read-only"; only 4
  has "$T/d/dispatch.log" "Linear refused a request with HTTP 400: Invalid scope: write required"
  has "$T/d/dispatch.log" "ABC-4: $failed"
  ! grep -rqF lin_secret "$T/d" "$STUB/curl-args" || fail "the key was logged or passed as an argument"
}
test_resume_does_not_ask_linear() {
  issues unstarted
  dispatch once; eventually started 1
  has "$STUB/moved" "ABC-1 progress-uuid"
  rm "${STUB:?}/curl-args"
  finish 1 1 ""
  dispatch once; eventually started 2
  has "$STUB/calls/ABC-1/args" --resume
  [ ! -e "$STUB/curl-args" ] || fail "asked Linear"
}
test_new_job_without_a_key_does_not_ask_linear() {
  issues unstarted
  unset LINEAR_API_KEY
  dispatch once; eventually started 1
  [ ! -e "$STUB/curl-args" ] || fail "asked Linear"
  ! grep -F Linear "$T/d/dispatch.log" || fail "logged a move"
}
test_own_config_starts_a_ticket_once_its_blocker_is_merged() {
  local loop home="$HOME/dispatch-self"
  cp -R "$ROOT/.dispatch" "$T/repo/"
  cp -f "$ROOT/.dispatch/config.sh" "$T/config.sh"
  config LOOP_SLEEP=1 "DISPATCH_HOME='$home'"
  mkdir -p "$home/tickets"
  printf 'Fix: one\n' > "$home/tickets/SCA-1.md"
  printf 'Fix: two\n\nBlocked by: SCA-1\n' > "$home/tickets/SCA-2.md"
  printf '%s\n' SCA-2 SCA-1 > "$home/queue.txt"
  start_loop
  eventually started 1
  eventually test -f "$STUB/calls/SCA-1/stdin"
  has "$STUB/calls/SCA-1/stdin" "on branch disp/sca-1-fix-one,"
  ! grep -F @@ "$STUB/calls/SCA-1/stdin" || fail "a placeholder is left in the prompt"
  printf '0\nDISPATCH_RESULT: ready 7 %s\n' "$SHA" > "$T/release.tmp"
  mv -f "$T/release.tmp" "$STUB/release/SCA-1"
  eventually grep -qx "status=done" "$home/state/SCA-1.state"
  # A ticket that is queued now gets the free slot, without a restart and before the blocked one.
  printf 'Fix: three\n' > "$home/tickets/SCA-3.md"
  echo SCA-3 >> "$home/queue.txt"
  eventually started 2
  eq "$(tr '\n' ' ' < "$STUB/order")$(cat "$home/queue.txt")" "SCA-1 SCA-3 SCA-2"
  has "$home/state/SCA-2.state" "reason=blocked by SCA-1"
  merged disp/sca-1-fix-one
  eventually started 3
  eq "$(tail -n 1 "$STUB/order")" SCA-2
  stop_loop
}
test_unreadable_blocker_blocks() {
  local line n=0
  export LC_ALL=en_US.UTF-8
  config MAX_JOBS=9
  # A ticket that must not be read out of "ABC-1 2", "1_2" or "1(x)2".
  merged x/abc-12-y
  for line in "Blocked by:" "2) Blocked by: the API work" "Blocked by: ABC-9 and ABC-8" "> __Blocked By__ : XYZ-1" \
    "Blocked by: ABC-1 2" "Blocked  by: (to be decided)" "Blocked by: 1_2" "Blocked by: 1(x)2" \
    "$(printf 'Blocked by: ABC-12\377x')"; do
    n=$((n + 1)); queue "$n"; printf 'bad byte \377\n%s' "$line" >> "$T/d/tickets/ABC-$n.md"
  done
  queue 10; echo "This was Blocked by: ABC-1" >> "$T/d/tickets/ABC-10.md"
  echo "1 2" >> "$T/d/queue.txt"
  dispatch once; eventually started 1
  eq "$(cat "$STUB/order")" ABC-10
  eq "$(tr '\n' ' ' < "$T/d/queue.txt")" "1 2 3 4 5 6 7 8 9 "
  # The bad byte in the saved reason must not hide the other keys.
  echo "status=stuck" >> "$T/d/state/ABC-9.state"
  has <(dispatch status) "ABC-9 stuck"
  has "$T/d/dispatch.log" "ABC-2: blocked by 'the api work', which is not a ABC ticket"
}
test_held_ticket_is_skipped() {
  queue 1 2
  dispatch hold 1
  dispatch once; eventually started 1
  eq "$(cat "$STUB/order")" ABC-2
  has <(dispatch status) "held: ABC-1"
  dispatch hold abc-2
  finish 2 0 "no result"; dispatch once
  eq "$(state 2 status) $(cat "$T/d/queue.txt")" "waiting 1"
  dispatch release 2
  dispatch once; eventually started 2
  dispatch release 1
  finish 2; dispatch once; eventually started 3
  eq "$(tr '\n' ' ' < "$STUB/order")" "ABC-2 ABC-2 ABC-1 "
  ! dispatch hold nonsense 2>/dev/null || fail "held an invalid ticket"
}
test_cleanup_and_a_pass_exclude_each_other() {
  local pass cleaner
  queue 1
  dispatch once; eventually started 1
  finish 1 0 ""
  mkdir "$T/bin"
  # The list of all pull requests is the last question before a launch.
  printf '#!/bin/sh\ncase "$*" in *"--state all"*) touch "%s"; sleep 1.5 ;; esac\necho "[]"\n' "$T/asked" > "$T/bin/gh"
  chmod +x "$T/bin/gh"
  # cleanup waits for a pass that is starting the ticket.
  PATH="$T/bin:$PATH" dispatch once & pass="$!"
  eventually test -e "$T/asked"
  eq "$(state 1 status)" waiting
  ! dispatch cleanup 1 2> "$T/err" || fail "cleaned up a ticket that was starting"
  has "$T/err" "still running"
  wait "$pass"; eventually started 2
  [ -d "$T/wt/abc-1" ] || fail "removed the worktree of a running session"
  # A pass leaves all tickets alone during a cleanup.
  finish 1 0 "DISPATCH_RESULT: stuck x"
  "$BASH" -c 'sleep 60; :' dispatch.sh & cleaner="$!"
  touch "$T/d/state/cleaning.$cleaner"
  # Another cleanup that fails must not end the first one's lock.
  ! dispatch cleanup 1 2>/dev/null || fail "cleaned up a running ticket"
  dispatch once
  eq "$(state 1 status)" running
  kill "$cleaner"; wait "$cleaner" 2>/dev/null
  dispatch once
  eq "$(state 1 status)" stuck
  dispatch cleanup 1 || fail "could not clean up"
  eq "$(ls "$T/d/state")" "cleaning.$cleaner"
}
test_hold_during_a_slow_launch() {
  queue 1
  mkdir "$T/bin" "$T/d/state"
  printf '#!/bin/sh\ntouch "%s"\necho "[]"\n' "$T/d/state/ABC-1.held" > "$T/bin/gh"
  chmod +x "$T/bin/gh"
  PATH="$T/bin:$PATH" dispatch once
  eq "$(state 1 status) $(cat "$T/d/queue.txt")" " 1"
  dispatch release 1
  dispatch once; eventually started 1
}
test_restart_gives_all_resumes_again() {
  local loop
  config MAX_RESUMES=1
  queue 1
  dispatch once; eventually started 1
  finish 1 0 ""; dispatch once; eventually started 2
  finish 1 0 ""
  start_loop; eventually started 3; stop_loop
  [ ! -e "$T/notified" ] || fail "reported a ticket that the restart resumed"
}
test_crash_mid_session_is_resumed() {
  local loop session
  queue 1
  start_loop; eventually started 1
  eventually test -s "$(state 1 log)"
  session="$(state 1 session)"
  touch "$T/wt/abc-1/unsaved"
  kill -9 "$loop" "$(state 1 pid)" "$(claude_pid 1)"; wait "$loop" 2>/dev/null
  start_loop; eventually started 2
  stop_loop
  has "$STUB/calls/ABC-1/args" --resume
  has "$STUB/calls/ABC-1/args" "$session"
  [ -f "$T/wt/abc-1/unsaved" ] || fail "lost an uncommitted file"
  eq "$(worktrees)" 1
}
test_leftover_session_is_stopped_before_its_replacement() {
  local first
  queue 1
  dispatch once; eventually started 1; eventually test -s "$(state 1 log)"
  first="$(claude_pid 1)"
  kill -9 "$(state 1 pid)"; eventually gone "$(state 1 pid)"
  ! gone "$first" || fail "the session did not outlive job.sh"
  dispatch once; eventually started 2
  gone "$first" || fail "two sessions run at once"
}
test_unsaved_pid_does_not_start_a_second_session() {
  queue 1
  dispatch once; eventually started 1
  sed 's/^pid=.*/pid=/' "$T/d/state/ABC-1.state" > "$T/state"
  cp -f "$T/state" "$T/d/state/ABC-1.state"
  dispatch once; sleep 0.5
  started 1 || fail "started a second session"
}
test_job_is_found_under_a_non_ascii_path() {
  local home
  home="$(printf '%s/d\303\251' "$T")"
  mkdir -p "$home/tickets"
  config "DISPATCH_HOME='$home'"
  export LC_ALL=C
  echo "A title" > "$home/tickets/ABC-1.md"
  echo 1 > "$home/queue.txt"
  dispatch once; eventually started 1
  dispatch once; sleep 0.5
  started 1 || fail "took a live job for dead"
  has <(dispatch status) "ABC-1 running attempt=1"
}
test_ci_failure_is_retried_by_restart_and_requeue() {
  local loop
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m work
  echo '[{"state":"OPEN"}]' > "$STUB/prs.json"
  finish 1 0 "DISPATCH_RESULT: stuck CI failed: missing secret"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "stuck CI failed: missing secret"
  start_loop; eventually started 2; stop_loop
  has "$STUB/calls/ABC-1/args" --resume
  finish 1 0 "DISPATCH_RESULT: stuck review failed"; dispatch once
  echo ABC-1 >> "$T/d/queue.txt"
  dispatch once; eventually started 3
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s) $(worktrees) $(branches)" "work 1 dispatch/abc-1-fix-the-thing-1"
}
test_restart_leaves_a_held_stuck_ticket_alone() {
  local loop
  queue 1 2
  dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: stuck needs a person"
  dispatch hold 1
  dispatch once; eventually started 2
  start_loop; sleep 1.2; stop_loop
  eq "$(state 1 status) $(state 1 reason)" "stuck needs a person"
}
test_double_restart_equals_one() {
  local loop i
  config MAX_JOBS=3
  queue 1 2 3
  dispatch once; eventually started 3
  finish 1 0 "DISPATCH_RESULT: stuck CI failed"; finish 2; dispatch once
  for i in 1 2 3; do start_loop; eventually started 4; sleep 1.2; stop_loop; done
  started 4 || fail "a restart started another session"
  eq "$(state 1 status) $(state 2 status) $(state 3 status)" "running done running"
  eq "$(worktrees) $(branches | wc -l | tr -d ' ')" "3 3"
}
test_missing_worktree_is_created_again() {
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m work
  finish 1 0 "DISPATCH_RESULT: stuck x"; dispatch once
  rm -rf "${T:?}/wt/abc-1"
  echo "Another title" > "$T/d/tickets/ABC-1.md"
  echo 1 >> "$T/d/queue.txt"
  dispatch once; eventually started 2
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s) $(worktrees) $(branches)" "work 1 dispatch/abc-1-fix-the-thing-1"
}
test_pushed_branch_is_continued() {
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m pushed
  git -C "$T/wt/abc-1" push -q origin HEAD
  finish 1 0 "DISPATCH_RESULT: stuck x"; dispatch once
  dispatch cleanup 1
  eq "$(branches)" ""
  echo '[{"state":"OPEN"}]' > "$STUB/prs.json"
  echo 1 >> "$T/d/queue.txt"
  dispatch once; eventually started 2
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s)" pushed
}
test_branch_deleted_on_origin_is_not_continued() {
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m abandoned
  git -C "$T/wt/abc-1" push -q origin HEAD
  finish 1 0 "DISPATCH_RESULT: stuck x"; dispatch once
  git -C "$T/origin.git" update-ref -d refs/heads/dispatch/abc-1-fix-the-thing-1
  dispatch cleanup 1
  echo 1 >> "$T/d/queue.txt"
  dispatch once; eventually started 2
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s)" base
}
test_requeue_gives_all_resumes_again() {
  config MAX_RESUMES=1
  queue 1
  dispatch once; eventually started 1
  finish 1 0 ""; dispatch once; eventually started 2
  finish 1 0 ""; dispatch once
  eq "$(state 1 status)" stuck
  echo 1 >> "$T/d/queue.txt"
  dispatch once; eventually started 3
  finish 1 0 ""; dispatch once; eventually started 4
  eq "$(state 1 status) $(state 1 resumes)" "running 1"
}
host_tracks_main() { # a host config with which a plain push of a branch cut from origin/main goes to main
  git config --global branch.autoSetupMerge true
  git config --global push.default upstream
  git -C "$T/origin.git" symbolic-ref HEAD refs/heads/main
}
origin_ref() { git -C "$T/origin.git" rev-parse -q --verify "refs/heads/$1"; }
session_git() { # <git arguments...>; runs git in the worktree of ABC-1 with the git config of its session
  (
    while IFS= read -r line; do export "${line?}"; done < "$STUB/calls/ABC-1/git-env"
    git -C "$T/wt/abc-1" "$@"
  )
}
refused() { # <branch> <git push arguments...>
  local branch="$1" before
  shift
  before="$(origin_ref "$branch")"
  if [ "${1:-}" = -c ]; then set -- "$1" "$2" push; else set -- push "$@"; fi
  ! session_git "$@" 2> "$T/err" || fail "not refused: git $*"
  has "$T/err" "dispatch: refused to push to $branch"
  eq "$(origin_ref "$branch")" "$before"
}
test_ticket_branch_pushes_to_its_own_remote_branch() {
  local branch="dispatch/abc-1-fix-the-thing-1" main
  host_tracks_main
  main="$(origin_ref main)"
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m work
  session_git push -q || fail "a plain push failed"
  eq "$(origin_ref "$branch")" "$(git -C "$T/wt/abc-1" rev-parse HEAD)"
  eq "$(origin_ref main)" "$main"
  eq "$(git -C "$T/wt/abc-1" rev-parse --abbrev-ref '@{upstream}')" "origin/$branch"
}
test_reused_branch_stops_tracking_main() {
  local branch="dispatch/abc-1-fix-the-thing-1"
  host_tracks_main
  git -C "$T/repo" branch -q "$branch" origin/main
  eq "$(git -C "$T/repo" config "branch.$branch.merge")" refs/heads/main
  queue 1
  dispatch once; eventually started 1
  eq "$(git -C "$T/repo" config "branch.$branch.merge")" "refs/heads/$branch"
  # A worktree that an earlier version of the engine created.
  git -C "$T/repo" branch -q --set-upstream-to=origin/main "$branch"
  finish 1 0 ""; dispatch once; eventually started 2
  eq "$(git -C "$T/repo" config "branch.$branch.merge")" "refs/heads/$branch"
}
test_push_to_the_default_branch_is_refused() {
  host_tracks_main
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m "a message: to main"
  refused main origin HEAD:main
  refused main origin HEAD:refs/heads/main
  refused main "$T/origin.git" HEAD:main
  refused main origin 'HEAD^{/a message}:main'
  refused main --force origin HEAD HEAD:main
  refused main origin :main
  eq "$(origin_ref dispatch/abc-1-fix-the-thing-1)" ""
  # Even if the session makes its branch track main.
  git -C "$T/wt/abc-1" branch -q --set-upstream-to=origin/main
  refused main -c push.default=upstream
  session_git push -q origin HEAD:refs/heads/feature/main HEAD:refs/tags/main || fail "refused another ref named main"
}
test_push_is_refused_if_the_default_branch_is_unknown() {
  local ref="refs/heads/dispatch/abc-1-fix-the-thing-1"
  queue 1
  dispatch once; eventually started 1
  (
    while IFS= read -r line; do export "${line?}"; done < "$STUB/calls/ABC-1/git-env"
    cd "$T/wt/abc-1" || exit 0
    echo "HEAD $SHA $ref $SHA" | "$T/d/push-guard/ABC-1/hooks/pre-push" origin "$T/missing.git" 2> "$T/err"
  ) && fail "not refused"
  has "$T/err" "dispatch: refused to push to origin: could not read its default branch"
}
test_push_to_base_and_default_branch_is_refused() {
  host_tracks_main
  config BASE_BRANCH=develop; publish_config
  git -C "$T/origin.git" branch -q develop main
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m work
  refused develop origin HEAD:develop
  refused main origin HEAD:main
}
test_push_guard_keeps_the_hooks_of_the_project() {
  local hooks="$T/repo/.git/hooks"
  mkdir -p "$hooks"
  printf '#!/bin/sh\necho "$@" > "%s/pushed"\ncat >> "%s/pushed"\n[ ! -e "%s/deny" ]\n' "$T" "$T" "$T" > "$hooks/pre-push"
  printf '#!/bin/sh\necho hooked >> "$1"\n' > "$hooks/commit-msg"
  chmod +x "$hooks/pre-push" "$hooks/commit-msg"
  queue 1
  dispatch once; eventually started 1
  session_git commit -q --allow-empty -m work
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s)" "work hooked"
  touch "$T/deny"
  ! session_git push -q origin HEAD 2>/dev/null || fail "ignored the project's pre-push hook"
  rm "$T/deny"
  session_git push -q origin HEAD || fail "the push failed"
  has "$T/pushed" "origin $T/origin.git"
  has "$T/pushed" "refs/heads/dispatch/abc-1-fix-the-thing-1"
  # A relative path, as hook managers set it.
  git -C "$T/repo" config core.hooksPath .hooks
  mkdir "$T/wt/abc-1/.hooks"
  printf '#!/bin/sh\necho relative >> "$1"\n' > "$T/wt/abc-1/.hooks/commit-msg"
  chmod +x "$T/wt/abc-1/.hooks/commit-msg"
  session_git commit -q --allow-empty -m work
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s)" "work relative"
  # Installed only for a project that has it.
  [ ! -e "$T/d/push-guard/ABC-1/hooks/reference-transaction" ] || fail "a slow hook that the project lacks"
  printf '#!/bin/sh\ntouch "%s/transaction"\n' "$T" > "$T/wt/abc-1/.hooks/reference-transaction"
  chmod +x "$T/wt/abc-1/.hooks/reference-transaction"
  finish 1 0 ""; dispatch once; eventually started 2
  session_git commit -q --allow-empty -m work
  [ -f "$T/transaction" ] || fail "the project's reference-transaction hook did not run"
}
test_push_guard_covers_the_whole_ticket_repository_only() {
  mv "$T/repo" "$T/re[p]o*"
  config "REPO_DIR='$T/re[p]o*'"
  host_tracks_main
  queue 1
  dispatch once; eventually started 1
  git clone -q "$T/origin.git" "$T/other" 2>/dev/null
  git -C "$T/other" checkout -q -B main origin/main
  git -C "$T/other" commit -q --allow-empty -m "a test fixture"
  git -C "$T/wt/abc-1" commit -q --allow-empty -m work
  refused main origin HEAD:main
  git -C "$T/re[p]o*" commit -q --allow-empty -m "in the clone itself"
  ! session_git -C "$T/re[p]o*" push -q origin main 2> "$T/err" || fail "not refused in the clone itself"
  has "$T/err" "dispatch: refused to push to main"
  git -C "$T/wt/abc-1" -c protocol.file.allow=always submodule --quiet add "$T/origin.git" sub
  git -C "$T/wt/abc-1/sub" commit -q --allow-empty -m "in a submodule"
  session_git -C "$T/wt/abc-1/sub" push -q origin HEAD:main || fail "refused a push from a submodule"
  git -C "$T/other" pull -q --rebase
  session_git -C "$T/other" push -q origin main || fail "refused a push from another repository"
}
test_session_does_not_start_without_the_push_guard() {
  config MAX_RESUMES=0
  queue 1
  ln -s /nonexistent "$T/d/push-guard"
  dispatch once
  eventually test -f "$T/d/state/ABC-1.exit"
  dispatch once
  eq "$(state 1 status) $(state 1 exit_code)" "stuck 98"
  has "$T/d/logs/ABC-1-1.stderr" "the push guard is not active"
  rm "$T/d/push-guard"
  # A setting with a higher priority turns the guard off.
  echo 1 >> "$T/d/queue.txt"
  GIT_CONFIG_PARAMETERS="'core.hooksPath=/nonexistent'" dispatch once
  eventually test -f "$T/d/state/ABC-1.exit"
  dispatch once
  eq "$(state 1 attempt) $(state 1 status) $(state 1 exit_code)" "2 stuck 98"
  ! started 1 || fail "started a session"
}
test_push_guard_is_repaired_at_the_next_launch() {
  host_tracks_main
  queue 1
  dispatch once; eventually started 1
  git -C "$T/wt/abc-1" commit -q --allow-empty -m work
  echo '#!/bin/sh' > "$T/d/push-guard/ABC-1/hooks/pre-push"
  finish 1 0 ""; dispatch once; eventually started 2
  refused main origin HEAD:main
  chmod -x "$T/d/push-guard/ABC-1/hooks/pre-push"
  finish 1 0 ""; dispatch once; eventually started 3
  refused main origin HEAD:main
}
test_dispatcher_in_a_session_has_a_working_push_guard() {
  host_tracks_main
  export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=user.name GIT_CONFIG_VALUE_0=outer
  queue 1
  dispatch once; eventually started 1
  while IFS= read -r line; do export "${line?}"; done < "$STUB/calls/ABC-1/git-env"
  finish 1 0 ""; dispatch once; eventually started 2
  eq "$(session_git config user.name) $(sed -n 's/^GIT_CONFIG_COUNT=//p' "$STUB/calls/ABC-1/git-env")" "outer 3"
  # A hook that calls itself never returns.
  session_git commit -q --allow-empty -m work &
  eventually gone "$!"
  eq "$(git -C "$T/wt/abc-1" log -1 --format=%s)" work
  refused main origin HEAD:main
}
test_plain_push_ignores_the_push_settings_of_the_host() {
  local setting branch="dispatch/abc-1-fix-the-thing-1"
  git config --global remote.pushDefault fork
  git init -q --bare "$T/fork.git"
  git -C "$T/repo" remote add fork "$T/fork.git"
  queue 1
  dispatch once; eventually started 1
  for setting in nothing matching upstream current simple; do
    git config --global push.default "$setting"
    git -C "$T/wt/abc-1" commit -q --allow-empty -m "$setting"
    session_git push -q || fail "a plain push failed with push.default=$setting"
    eq "$(origin_ref "$branch")" "$(git -C "$T/wt/abc-1" rev-parse HEAD)"
  done
}
test_loop_of_an_older_engine_does_not_start_a_session() {
  ! "$BASH" "$ROOT/job.sh" ABC-1 "$T/repo" "$T/log" "$T/exit" opus x --session-id x || fail "job.sh succeeded"
  eq "$(cat "$T/exit")" 98
  has "$T/log.stderr" "Restart the dispatcher"
  # This one has the push guard, but does not pass an auto-compact window.
  rm "$T/exit"
  ! DISPATCH_PUSH_GUARD="$T" "$BASH" "$ROOT/job.sh" ABC-1 "$T/repo" "$T/log" "$T/exit" opus x --session-id x "" "" ||
    fail "job.sh succeeded without an auto-compact window"
  eq "$(cat "$T/exit")" 98
  has "$T/log.stderr" "Restart the dispatcher"
}

workflow() { # commits a review workflow to main, and serves a small copy of the shared review that it uses
  local actions="$T/actions/claude-review"
  mkdir -p "$actions/src"
  git config --global "url.$T/actions.insteadOf" https://github.com/pcold/actions
  cat > "$actions/action.yml" << 'END'
name: Claude review
inputs:
  contract: { required: true, description: Path of the review contract }
  instructions: { default: '', description: Text }
  standard-model: { default: standard-model, description: Model ID }
  high-risk-model: { default: risky-model, description: Model ID }
  high-risk-paths:
    description: Globs on a line each
    default: |
      **/auth/**
      *.tf
  max-turns: { default: '80', description: Turns }
  timeout-minutes: { default: '25', description: Minutes }

runs:
  using: composite
END
  cat > "$actions/src/review.ts" << 'END'
export const reviewPrompt = (e: NodeJS.ProcessEnv): string =>
  `contract: ${e.CONTRACT}\nchanges: ${e.CHANGES_FILE}\npaths: ${e.HIGH_RISK_PATHS}\n${e.INSTRUCTIONS}`;
export const reviewOptions = (e: NodeJS.ProcessEnv, model: string) => ({
  model, maxTurns: Number(e.MAX_TURNS), effort: 'high', tools: ['Read', 'Grep'], allowedTools: ['Read', 'Grep'],
  disallowedTools: ['Read(//proc/**)'], permissionMode: 'dontAsk', settingSources: [],
  outputFormat: { schema: { type: 'object' } }, extraArgs: {},
});
export const prepareFindings = (findings: object[]) => findings;
export const nitsBlockFrom = () => false;
export const composeSummary = ({ findings }: { findings: { severity: string }[] }, head: string): string =>
  `### Verdict: ${findings.some((f) => f.severity === 'DEFECT') ? 'BLOCK' : 'CLEAN'} at \`${head}\``;
END
  cat > "$actions/src/risk.ts" << 'END'
import { execFileSync } from 'node:child_process';
export const riskRulesFrom = (e: NodeJS.ProcessEnv) => e.HIGH_RISK_PATHS;
export const highRiskReasons = (rules: string, base: string, head: string, cwd: string): string[] =>
  execFileSync('git', ['diff', '--name-only', `${base}...${head}`], { cwd, encoding: 'utf8' }).split('\n').filter((f) => f.endsWith('.tf'));
END
  cat > "$actions/src/signIn.ts" << 'END'
export const withInputs = ({ INPUTS }: { INPUTS: string }) =>
  Object.fromEntries(Object.entries(JSON.parse(INPUTS)).map(([name, value]) => [name.toUpperCase().replaceAll('-', '_'), value]));
export const required = (e: NodeJS.ProcessEnv, name: string): string => e[name] || (() => { throw new Error(`${name} is not set`); })();
END
  git -C "$T/actions" init -q -b main
  git -C "$T/actions" add . && git -C "$T/actions" commit -q -m action
  cat > "$T/repo/review.yml" << 'END'
---
"on": pull_request
jobs:
  inline: { runs-on: x }
  status:
    steps:
    - run: x
    uses: pcold/actions/.github/workflows/review-status.yml@main
    with:
      starting: true
  review:
    needs:
    - status
    with: # a comment
      contract: docs/c#.md  # why
  # A comment: with a colon
      review-auth: sub
      max-turns: '7' # fewer
      standard-model: "the project's" # model
      high-risk-model: 'it''s risky'
      instructions: |
        First line.

          Second line.
    uses: pcold/actions/.github/workflows/claude-review.yml@main
  ready:
    uses: pcold/actions/.github/workflows/mark-ready.yml@main
    with:
      contract: of-another-job
END
  git -C "$T/repo" pull -q --ff-only origin main
  mkdir "$T/repo/docs"; touch "$T/repo/docs/c#.md"
  git -C "$T/repo" add review.yml docs && git -C "$T/repo" commit -q -m workflow && git -C "$T/repo" push -q origin main
}
reviewed_session() { # runs ABC-1 with the local review, and commits its first work
  workflow
  config LOCAL_REVIEW=review.yml
  queue 1
  dispatch once; eventually started 1
  work first
}
work() { git -C "$T/wt/abc-1" commit -q --allow-empty -m "$1"; }
finds() { # <severity...>; what the next local reviews find
  jq -n '[$ARGS.positional[] | {path: "a.sh", line: 5, severity: ., body: "\(.) text"}]' --args "$@" > "$STUB/findings.json"
}
reviews() { wc -l 2> /dev/null < "$STUB/reviews" | tr -d ' ' | grep . || echo 0; }
local_results() { jq -r '"\(.verdict) \(.defects)"' "$T/d/state/ABC-1.reviews" | paste -s -d , -; }
THING=dispatch/abc-1-fix-the-thing-1
push_refused() { # <message>
  local before; before="$(origin_ref "$THING")"
  ! session_git push -q 2> "$T/err" || fail "the push was not refused"
  has "$T/err" "$1"
  eq "$(origin_ref "$THING")" "$before"
}
push_passes() {
  session_git push -q 2> "$T/err" || fail "the push failed: $(cat "$T/err")"
  eq "$(origin_ref "$THING")" "$(git -C "$T/wt/abc-1" rev-parse HEAD)"
}
test_local_review_blocks_every_push_with_a_defect() {
  reviewed_session
  has "$STUB/calls/ABC-1/stdin" "give the push command a timeout of 1800000 ms"
  finds DEFECT NIT
  push_refused "- DEFECT at a.sh:5: DEFECT text"
  has "$T/err" "- NIT at a.sh:5: NIT text"
  has "$T/err" "The next review must find fewer than 1."
  # The same commit is not reviewed twice.
  finds
  push_refused "the local review found a DEFECT"
  eq "$(reviews)" 1
  work fixed; push_passes
  # A later push is reviewed too. The review before it found nothing, so its DEFECT is no lack of progress.
  finds DEFECT; work later
  push_refused "The next review must find fewer than 1."
  finds "NEEDS JUSTIFICATION" NIT; work fixed; push_passes
  has "$T/err" "- NEEDS JUSTIFICATION at a.sh:5"
  eq "$(local_results)" "BLOCK 1,CLEAN 0,BLOCK 1,CLEAN 0"
  eq "$(reviews)" 4
  # A push that deletes a branch or only sends a tag has nothing to review.
  session_git push -q origin HEAD:refs/tags/x ":$THING" || fail "the push failed"
  # The project's own hook comes first, and can refuse without paying for a review.
  mkdir -p "$T/repo/.git/hooks"
  printf '#!/bin/sh\necho "the project refuses" >&2\nexit 1\n' > "$T/repo/.git/hooks/pre-push"
  chmod +x "$T/repo/.git/hooks/pre-push"
  work more; push_refused "the project refuses"
  eq "$(reviews)" 4
}
test_converging_local_reviews_go_on_past_two() {
  reviewed_session
  finds DEFECT DEFECT DEFECT; push_refused "The next review must find fewer than 3."
  ! grep -q "Earlier reviews" "$STUB/review-stdin" || fail "the first review got earlier DEFECTs"
  finds DEFECT DEFECT NIT; work second; push_refused "The next review must find fewer than 2."
  finds DEFECT; work third; push_refused "The next review must find fewer than 1."
  finds; work fourth; push_passes
  eq "$(local_results) $(reviews)" "BLOCK 3,BLOCK 2,BLOCK 1,CLEAN 0 4"
  has <(dispatch status) "reviews=4 defects=3,2,1,0"
  # Each review sees the whole diff and what the ones before it reported.
  has "$STUB/review-stdin" "- a.sh:5: DEFECT text"
  ! grep -q "NIT text" "$STUB/review-stdin" || fail "a NIT counts as an earlier DEFECT"
  [ ! -e "$T/d/push-guard/ABC-1/refused" ] || fail "told the engine to park a ticket that makes progress"
}
parked_by_the_local_review() { # <reason>
  # Even a clean commit does not get out of it.
  local before; before="$(reviews)"
  finds; work later; push_refused "End with DISPATCH_RESULT: parked review-cap"
  eq "$(reviews)" "$before"
  # The engine parks the ticket, whatever the session says.
  finish 1; dispatch once
  eq "$(state 1 status) $(state 1 reason) $(state 1 why)" "parked review-cap a push was refused because $1"
  has <(dispatch status) "ABC-1 (review-cap: a push was refused because $1)"
  eventually test -f "$T/notified"
  eq "$(cat "$T/notified")" "parked ABC-1 review-cap: a push was refused because $1"
}
test_flat_count_of_local_reviews_parks() {
  reviewed_session
  finds DEFECT DEFECT; push_refused "The next review must find fewer than 2."
  work second; push_refused "the DEFECT count did not drop, from 2 to 2: a.sh:5, a.sh:5"
  has "$T/err" "- DEFECT at a.sh:5: DEFECT text"
  grep -qx BASH_MAX_TIMEOUT_MS "$STUB/calls/ABC-1/env" || fail "the session cannot wait for a review"
  parked_by_the_local_review "the DEFECT count did not drop, from 2 to 2: a.sh:5, a.sh:5"
  [ ! -e "$T/d/push-guard/ABC-1/pushes" ] || fail "counted a push that the review refused, which starts no CI"
  eq "$(jq -r '.findings[0].body' "$T/d/state/ABC-1.reviews" | sort -u)" "DEFECT text"
  # The log outlives cleanup, and the reviews do not, also those of the CI and the damaged records.
  touch "$T/d/state/ABC-1.ci-reviews" "$T/d/state/ABC-1.reviews.damaged" "$T/d/state/ABC-1.ci-reviews.damaged"
  dispatch cleanup 1 > /dev/null
  eq "$(find "$T/d/state" -name 'ABC-1.*reviews*')" ""
  eq "$(jq -r .ticket "$T/d/local-reviews.jsonl" | paste -s -d , -)" "ABC-1,ABC-1"
  echo 1 >> "$T/d/queue.txt"; dispatch once; eventually started 2
  push_passes
}
test_repeated_defect_of_a_local_review_parks() {
  reviewed_session
  finds DEFECT DEFECT DEFECT; push_refused "The next review must find fewer than 3."
  # The count drops, but two of them are back. The shared review has two marks for that.
  jq -n '{line: 7, severity: "DEFECT", body: "still wrong", posted: false} |
    [. + {path: "b.sh", posted: true}, . + {path: "c.sh", repeated: true}]' > "$STUB/findings.json"
  work second; push_refused "a DEFECT that was already reported is back: b.sh:7, c.sh:7"
  parked_by_the_local_review "a DEFECT that was already reported is back: b.sh:7, c.sh:7"
}
test_ceiling_of_local_reviews_parks() {
  reviewed_session
  finds DEFECT DEFECT DEFECT DEFECT DEFECT DEFECT; push_refused "fewer than 6"
  finds DEFECT DEFECT DEFECT DEFECT DEFECT; work second; push_refused "fewer than 5"
  finds DEFECT DEFECT DEFECT DEFECT; work third; push_refused "fewer than 4"
  finds DEFECT DEFECT DEFECT; work fourth; push_refused "fewer than 3"
  finds DEFECT DEFECT; work fifth; push_refused "all 5 reviews are used (REVIEW_CAP)"
  parked_by_the_local_review "all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT"
}
test_unparked_ticket_gets_its_reviews_again() {
  reviewed_session
  finds DEFECT; push_refused "fewer than 1"
  work second; push_refused "the DEFECT count did not drop, from 1 to 1"
  echo "$BASE1" > "$STUB/base"
  finish 1; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
  inputs '.[0].labels.nodes = [labeled("User"; 1)]'
  dispatch once; eventually started 2
  has <(dispatch status) "reviews=0 defects= "
  has "$STUB/calls/ABC-1/stdin" "parked: review-cap: a push was refused because the DEFECT count did not drop"
  work third; push_refused "fewer than 1"
  finds; work fourth; push_passes
  finish 1 0 "DISPATCH_RESULT: ready 7 $(git -C "$T/wt/abc-1" rev-parse HEAD)"; dispatch once
  eq "$(state 1 status) $(state 1 unparked)" "done "
}
test_local_review_that_does_not_finish_blocks() {
  reviewed_session
  push_refused "the local review did not finish"
  [ ! -s "$T/d/state/ABC-1.reviews" ] || fail "counted a round"
  finds
  touch "$STUB/gh-down"; push_refused "could not read the reviews of its pull request"; rm "$STUB/gh-down"
  # An input that it cannot read must not be left out.
  local form
  for form in '${{ x }}' "'\${{ x }}'" 'two\n        lines' '\n        below' '|\n        ${{ x }}' '>-\n        folded' '[a]' '|\n          x\n        # y'; do
    FORM="$form" perl -pe 's/docs.c#.md  # why/$ENV{FORM} =~ s{\\n}{\n}gr/e' "$T/repo/review.yml" > "$T/wt/abc-1/review.yml"
    git -C "$T/wt/abc-1" commit -q -a -m broken
    push_refused "cannot read"
  done
  # CI refuses a contract that is not there.
  sed 's/docs.c#.md/moved.md/' "$T/repo/review.yml" > "$T/wt/abc-1/review.yml"
  git -C "$T/wt/abc-1" add review.yml; work moved; push_refused "moved.md"
  has "$T/err" "the local review did not finish"
  # A review over its time limit, which is a third of a second here.
  sed 's/max-turns: .*/timeout-minutes: 0.005/' "$T/repo/review.yml" > "$T/wt/abc-1/review.yml"
  git -C "$T/wt/abc-1" add review.yml; work limited
  touch "$STUB/slow-review"; push_refused ETIMEDOUT; rm "$STUB/slow-review"
  has "$T/err" "the local review did not finish"
  [ ! -s "$T/d/state/ABC-1.reviews" ] || fail "counted a round"
  # A workflow with Windows line ends is a valid one.
  perl -pe 's/\n/\r\n/' "$T/repo/review.yml" > "$T/wt/abc-1/review.yml"
  git -C "$T/wt/abc-1" add review.yml; work repaired; push_passes
}
test_local_review_is_the_one_of_the_ci() {
  export ANTHROPIC_API_KEY=x CLAUDE_CODE_USE_BEDROCK=1
  reviewed_session
  finds
  echo '[{"title":"The title","body":"## Review"},{"title":"Of a fork","body":"","isCrossRepository":true}]' > "$STUB/prs.json"
  # No git setting of the user or the clone changes what the review sees.
  git config --global format.pretty oneline
  git config --global color.ui always
  git -C "$T/repo" config diff.noprefix true
  git -C "$T/repo" config format.pretty oneline
  export GIT_EXTERNAL_DIFF=false
  touch "$T/wt/abc-1/committed"; git -C "$T/wt/abc-1" add committed; work "a subject

a reason"
  touch "$T/wt/abc-1/uncommitted"
  push_passes
  eq "$(paste -s -d ' ' "$STUB/review-files")" "committed docs review.yml"
  eq "$(grep -v ^changes: "$STUB/review-stdin")" "contract: docs/c#.md
paths: **/auth/**
*.tf
First line.

  Second line."
  eq "$(head -n 2 "$STUB/review-changes" | paste -s -d ' ' -)" "The title ## Review"
  grep -qx "    a reason" "$STUB/review-changes" || fail "the review does not see the text of a commit"
  grep -qx "diff --git a/committed b/committed" "$STUB/review-changes" || fail "the review does not see the diff"
  ! grep -q "Of a fork" "$STUB/review-changes" || fail "read the pull request of a fork"
  eq "$(paste -s -d ' ' "$STUB/review-args")" "-p --model the project's --max-turns 7 --effort high --tools Read,Grep --allowedTools Read,Grep --disallowedTools Read(//proc/**) --permission-mode dontAsk --setting-sources  --json-schema {\"type\":\"object\"} --output-format json --no-session-persistence --strict-mcp-config"
  ! grep -E '^(ANTHROPIC_|CLAUDE_CODE_USE_)' "$STUB/review-env" || fail "billing variable reached the review"
  # The attributes of the project count, as in CI, and so does an empty input.
  echo '*.tf -diff' > "$T/wt/abc-1/.gitattributes"; echo text > "$T/wt/abc-1/x.tf"
  sed "s/max-turns: .*/high-risk-paths: ''/" "$T/repo/review.yml" > "$T/wt/abc-1/review.yml"
  git -C "$T/wt/abc-1" add .gitattributes x.tf review.yml; work risky; push_passes
  has "$STUB/review-args" "it's risky"
  has "$STUB/review-changes" "Binary files /dev/null and b/x.tf differ"
  has "$STUB/review-stdin" "paths: "
  ! grep -qF '*.tf' "$STUB/review-stdin" || fail "used the default of an empty input"
}
test_local_review_uses_the_checked_out_review() {
  local tree="$T/wt/abc-1" reference
  reviewed_session
  finds
  # Another reference never skips the review.
  for reference in ./.github/workflows/claude-review.yml@main ./.github/workflows/claude-review.yml.bak \
    ./.github/workflows/other.yml .github/workflows/claude-review.yml other/actions/.github/workflows/claude-review.yml@main \
    pcold/actions/.github/workflows/claude-review.yml; do
    review_from "$reference"; push_refused "review.yml does not use the review of pcold/actions"
  done
  # Neither does a local workflow without the code of the review.
  review_from ./.github/workflows/claude-review.yml; push_refused "claude-review/src/review.ts"
  has "$T/err" "the local review did not finish"
  eq "$(reviews)" 0
  # The review is the one in the pushed commit, not the published one or that of uncommitted files.
  mv "$T/actions/claude-review" "$tree/"; rm -rf "$T/actions"
  sed 's/contract: /own review: /' "$tree/claude-review/src/review.ts" > "$T/review.ts"
  cp -f "$T/review.ts" "$tree/claude-review/src/review.ts"
  git -C "$tree" add claude-review; review_from "./.github/workflows/claude-review.yml # local"
  echo 'throw 1;' >> "$tree/claude-review/src/review.ts"
  finds DEFECT; push_refused "- DEFECT at a.sh:5: DEFECT text"
  has "$STUB/review-stdin" "own review: docs/c#.md"
  has "$STUB/review-args" "the project's"
  finds; work fixed; push_passes
  eq "$(local_results) $(reviews)" "BLOCK 1,CLEAN 0 2"
}
review_from() { # <reference>; ABC-1 commits a workflow that uses this review
  REFERENCE="$1" perl -pe 's/uses: .*claude-review.*/uses: $ENV{REFERENCE}/' "$T/repo/review.yml" > "$T/wt/abc-1/review.yml"
  git -C "$T/wt/abc-1" add review.yml; work "$1"
}
skipping_the_review() { # ABC-1 pushes the refused commit with --no-verify and reports it
  local head
  session_git push -q --no-verify
  head="$(git -C "$T/wt/abc-1" rev-parse HEAD)"
  finish 1 0 "DISPATCH_RESULT: ready 7 $head"
  pr ".headRefOid = \"$head\" | .oid = \"$head\""; dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "in_review the local review has not passed at $head"
}
test_push_that_skips_the_local_review_stays_a_draft() {
  reviewed_session
  finds DEFECT; push_refused "the local review found a DEFECT"
  skipping_the_review
}
test_head_that_passed_the_local_review_is_marked_ready() {
  local head
  reviewed_session
  finds DEFECT; push_refused "the local review found a DEFECT"
  finds; work fixed; push_passes
  head="$(git -C "$T/wt/abc-1" rev-parse HEAD)"
  finish 1 0 "DISPATCH_RESULT: ready 7 $head"
  pr ".headRefOid = \"$head\" | .oid = \"$head\""; dispatch once; dispatch once
  eq "$(cat "$STUB/flips")" "7 draft=false"
}
test_push_after_an_unfinished_local_review_stays_a_draft() {
  reviewed_session
  push_refused "the local review did not finish"
  skipping_the_review
}
test_local_review_needs_a_node_that_runs_typescript() {
  config LOCAL_REVIEW=review.yml
  mkdir "$T/bin"; printf '#!/bin/sh\necho undefined\n' > "$T/bin/node"; chmod +x "$T/bin/node"
  ! PATH="$T/bin:$PATH" dispatch once 2> "$T/err" || fail "started with an old Node.js"
  has "$T/err" "LOCAL_REVIEW needs Node.js 22.18 or later"
}
test_empty_local_review_turns_it_off() {
  queue 1
  dispatch once; eventually started 1
  work first; push_passes
  eq "$(reviews) $(grep -c -e --no-verify "$STUB/calls/ABC-1/stdin")" "0 0"
  ! grep -qx BASH_MAX_TIMEOUT_MS "$STUB/calls/ABC-1/env" || fail "changed the time limit of commands"
}

head_adds() { # <text> [sha]; makes SHA, or this one, a commit that changes tests.sh of main to this text
  local blob tree
  blob="$(printf '%s\n' "$1" | git -C "$T/repo" hash-object -w --stdin)"
  tree="$(printf '100644 blob %s\ttests.sh\n' "$blob" | git -C "$T/repo" mktree)"
  git -C "$T/repo" update-ref "refs/replace/${2:-$SHA}" "$(git -C "$T/repo" commit-tree "$tree" -p origin/main -m head)"
}
EDGE_CASES='<h2 dir="auto">Edge cases</h2>
<markdown-accessiblity-table><table role="table">
<thead>
<tr>
<th>Input</th>
<th>Case</th>
<th>Expected behavior</th>
<th>Test</th>
</tr>
</thead>'
edge_cases() { # <cell of the column Test>...; the HTML that GitHub makes of a table with a row for each cell
  printf '%s\n<tbody>\n' "$EDGE_CASES"
  printf '<tr>\n<td>a</td>\n<td>empty</td>\n<td>b</td>\n<td>%s</td>\n</tr>\n' "$@" |
    sed 's/`\([^`]*\)`/<code class="notranslate">\1<\/code>/g'
  printf '</tbody>\n</table></markdown-accessiblity-table>\n'
}
PASSED='{name: "test", status: "COMPLETED", conclusion: "SUCCESS", startedAt: "2026-01-01T00:00:00Z", checkSuite: {app: {slug: "github-actions"}, workflowRun: {event: "pull_request", workflow: {name: "CI"}}}}'
pr() { # <jq filter>; the pull request of ABC-1, by default a draft that passes the ready check, with the filter applied
  local head
  jq -n --arg sha "$SHA" --arg body "$(edge_cases '`test_empty`')" "{bodyHTML: \$body, state: \"OPEN\", isDraft: true, headRefName: \"dispatch/abc-1-fix-the-thing-1\",
    headRefOid: \$sha, oid: \$sha, mergeStateStatus: \"CLEAN\", mergeable: \"MERGEABLE\", threads: [true, true], checks: [$PASSED]} | $1 |
    .threads |= [to_entries[] | .key as \$n | .value | if type == \"object\" then .id = \"T\(\$n)\" | .first.nodes[0].url = \"https://r/\(\$n)\" else . end]" > "$STUB/pr.json"
  head="$(jq -r .headRefOid "$STUB/pr.json")"
  [ "${#head}" != 40 ] || [ -e "$T/repo/.git/refs/replace/$head" ] || head_adds 'test_empty() { :; }' "$head"
}
reported() { # ABC-1 has reported pull request 7 as ready, and nothing has checked it yet
  queue 1
  dispatch once; eventually started 1
  finish 1; dispatch once
  eq "$(state 1 status)" "done"
}
round_done() { # ABC-1 has had its fix round at the reported head already
  echo "round=1 $SHA" >> "$T/d/state/ABC-1.state"
}
LEFT="review findings are still open after a fix round at this head:"
checked() { # <jq filter> <status> <reason> <flips>; what one pass makes of the pull request
  rm -f "${STUB:?}/flips"
  pr "$1"; dispatch once
  eq "$1: $(state 1 status), $(state 1 reason), $(cat "$STUB/flips" 2>/dev/null)" "$1: $2, $3, $4"
}
webhook() { # turns the webhook on
  config 'DISPATCH_WEBHOOK_URL=https://hooks.example/private-path' "DISPATCH_WEBHOOK_SECRET='hook secret'"
}
sent() { cat "$STUB"/webhook/*.body 2>/dev/null | jq -r "${1:-.event}" | tr '\n' ' '; }

test_draft_is_marked_ready_then_reported_once() {
  webhook
  reported
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  has "$T/d/dispatch.log" "ABC-1: PR #7 -> ready at $SHA: the ready check passed"
  eq "$(sent)" ""
  dispatch once
  eq "$(state 1 status)" ready_to_merge
  eq "$(sent '"\(.event) \(.ticket) \(.pr) \(.sha)"')" "ready ABC-1 7 $SHA "
  dispatch once
  # Not again after the ticket was not ready for a while either.
  checked '.isDraft = false | .mergeStateStatus = "UNKNOWN"' in_review "the merge state of PR #7 is UNKNOWN" ""
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
  eq "$(sent)" "ready "
  echo 1 >> "$T/d/queue.txt"; dispatch once
  started 1 || fail "launched a ticket that is ready to merge"
}
described() { # <HTML of the description> [problem]; whether the ready check accepts the edge cases in it
  local reason="PR #7 is marked ready, not confirmed yet" flips="7 draft=false"
  [ -z "${2:-}" ] || reason="the edge-case table is not complete: $2" flips=""
  checked ".bodyHTML = $(printf '%s' "$1" | jq -Rs .)" in_review "$reason" "$flips"
}
NO_HEADING='the description has no heading "## Edge cases"'
NO_TABLE='no table with rows and a column "Test" under "## Edge cases"'
test_missing_edge_case_table_is_refused() {
  local complete tag
  complete="$(edge_cases '`test_empty`')"
  reported
  described "" "$NO_HEADING"
  for tag in h1 h3 p; do described "${complete//h2/$tag}" "$NO_HEADING"; done
  described "${complete/Edge cases/More edge cases}" "$NO_HEADING"
  described '<h2 dir="auto">Edge cases</h2>' "$NO_TABLE"
  described "$EDGE_CASES
</table></markdown-accessiblity-table>" "$NO_TABLE"
  described "${complete/<th>Test</<th>Notes<}" "$NO_TABLE"
  # The table of another section does not count.
  for tag in h1 h2; do
    described "${complete/<\/h2>/</h2>
<$tag dir=\"auto\">Tests</$tag>}" "$NO_TABLE"
  done
  checked '.isDraft = false | .bodyHTML = ""' in_review "the edge-case table is not complete: $NO_HEADING" "7 draft=true"
}
test_edge_case_table_in_a_code_block_is_refused() {
  reported
  # GitHub made this from a table in a fence and from one that a tab indents. It leaves out a comment.
  described '<div class="highlight highlight-text-md" dir="auto"><pre class="notranslate"><span class="pl-mh">## <span class="pl-en">Edge cases</span></span>
<span class="pl-ml">|</span> Test <span class="pl-ml">|</span>
<span class="pl-ml">|</span> --- <span class="pl-ml">|</span>
<span class="pl-ml">|</span> <span class="pl-s">`</span><span class="pl-c1">test_empty</span><span class="pl-s">`</span> <span class="pl-ml">|</span></pre></div>
<pre class="notranslate"><code class="notranslate">## Edge cases

| Test |
| --- |
| `test_empty` |
</code></pre>' "$NO_HEADING"
  described '<h2 dir="auto">Edge cases</h2>
<pre class="notranslate"><code class="notranslate">| Test |
| --- |
| `test_empty` |

None: an example.
</code></pre>' "$NO_TABLE"
}
test_complete_edge_case_table_passes() {
  reported
  head_adds "test_empty() { :; }
it('is <b> & \"c\" | d')
test_a() { :; }; test_b() { :; }
color '#ffffff'"
  described "<h2 dir=\"auto\">Why</h2>
<p dir=\"auto\">A <code class=\"notranslate\">reason</code>.</p>
$(edge_cases '`test_empty`' '`test_a` and `test_b`')
<h2 dir=\"auto\">Review</h2>"
  # GitHub made this from "## Edge Cases <!-- one row per case -->", a list with "---" below it, a table without outer
  # pipes, a line below the table that a tab indents, another table, a list, and an underlined heading with a table.
  described '<h2 dir="auto">Edge Cases </h2>
<ul dir="auto">
<li>A list that<br>
goes on</li>
</ul>
<hr>
<markdown-accessiblity-table><table role="table">
<thead>
<tr>
<th align="left">Input</th>
<th align="center">Tests</th>
<th>Notes</th>
</tr>
</thead>
<tbody>
<tr>
<td align="left"><code class="notranslate">a | b</code></td>
<td align="center"><code class="notranslate">test_a</code> and <code class="notranslate">it('"'is &lt;b&gt; &amp; \"c\" | d'"')</code></td>
<td><code class="notranslate">not_a_test</code></td>
</tr>
</tbody>
</table></markdown-accessiblity-table>
<pre class="notranslate"><code class="notranslate">make test
</code></pre>
<h3 dir="auto">More</h3>
<markdown-accessiblity-table><table role="table">
<thead>
<tr>
<th>Test</th>
</tr>
</thead>
<tbody>
<tr>
<td><code class="notranslate">#ffffff<span class="ml-1 d-inline-block border circle color-border-subtle" style="background-color: #ffffff; height: 8px; width: 8px;"></span></code></td>
</tr>
</tbody>
</table></markdown-accessiblity-table>
<ul dir="auto">
<li>A note with <code class="notranslate">code</code>.</li>
</ul>
<h2 dir="auto">Verification</h2>
<markdown-accessiblity-table><table role="table">
<thead>
<tr>
<th>Test</th>
</tr>
</thead>
<tbody>
<tr>
<td>none</td>
</tr>
</tbody>
</table></markdown-accessiblity-table>'
}
test_edge_case_row_without_a_test_is_refused() {
  local problem="no test in backticks in the row | a | empty | b |"
  reported
  described "$(edge_cases '`test_empty`' '')" "$problem |"
  described "$(edge_cases '`test_empty`' '` `')" "$problem |"
  described "$(edge_cases '`test_empty`' 'a &lt; test_empty')" "$problem a < test_empty |"
  # Text directly below the table, which GitHub shows as a row.
  described "$(edge_cases '`test_empty`' | sed 's/<\/tbody>/<tr>\
<td>Text with <code class="notranslate">code<\/code><\/td>\
<td><\/td>\
<td><\/td>\
<td><\/td>\
<\/tr>\
&/')" "no test in backticks in the row | Text with code | | | |"
}
test_edge_case_table_with_a_nested_table() {
  local nested='<table role="table"><tbody><tr><th>Test</th></tr><tr><td>x</td><td>y</td></tr></tbody></table>'
  reported
  # Only HTML in the description can nest tables. The rows after the nested one count, and its own rows do not.
  described "$(edge_cases "\`test_empty\`$nested" '')" "no test in backticks in the row | a | empty | b | |"
  described "$(edge_cases "\`test_empty\`$nested" '`test_x`')" "the pull request adds no line with test_x"
  described "$(edge_cases "$nested")" "no test in backticks in the row | a | empty | b | Testxy |"
  described "$(edge_cases "$nested\`test_empty\`" '`test_empty`' | sed "s|<th>Case</th>|<th>Case$nested</th>|")"
}
test_edge_case_test_outside_the_diff_is_refused() {
  local name
  git -C "$T/repo" checkout -q main
  printf '%s\n' 'test_kept() { :; }' 'test_deleted() { :; }' 'test_old() { :; }' > "$T/repo/tests.sh"
  git -C "$T/repo" add tests.sh; git -C "$T/repo" commit -q -m tests; git -C "$T/repo" push -q origin main
  reported
  head_adds "test_kept() { :; }
test_new() { :; }
++ test_plus
test_empty_list() { :; }"
  for name in test_nowhere test_empty test_kept test_deleted test_old 'test_n.*' tests.sh; do
    described "$(edge_cases '`test_new`' "\`$name\`")" "the pull request adds no line with $name"
  done
  described "$(edge_cases '`x y`, `test_new`' '`z`')" "the pull request adds no line with x y, z"
  described "$(edge_cases '`test_new`, `test_plus`')"
}
test_edge_case_test_in_a_moved_file_is_refused() {
  local moved
  git -C "$T/repo" checkout -q main
  printf '%s\n' 'test_moved() { :; }' 'test_b() { :; }' 'test_c() { :; }' 'test_d() { :; }' > "$T/repo/old.sh"
  git -C "$T/repo" add old.sh; git -C "$T/repo" commit -q -m tests; git -C "$T/repo" push -q origin main
  git -C "$T/repo" config diff.renames false
  reported
  moved="$(git -C "$T/repo" show main:old.sh)
test_new() { :; }"
  head_adds "$moved"
  described "$(edge_cases '`test_moved`')" "the pull request adds no line with test_moved"
  described "$(edge_cases '`test_new`')"
}
test_edge_case_test_in_a_binary_file_counts() {
  reported
  echo '* binary' > "$T/repo/.git/info/attributes"
  described "$(edge_cases '`test_empty`')"
}
test_change_without_an_input_needs_a_reason() {
  local heading='<h2 dir="auto">Edge cases</h2>'
  reported
  described "$heading
<p dir=\"auto\">None:</p>" "$NO_TABLE"
  described "$heading
<p dir=\"auto\">None: it only changes a text.</p>"
  described "$heading
<p dir=\"auto\">A note.<br>
None: <code class=\"notranslate\">README.md</code> only.<br>
Another note.</p>"
  # The reason does not replace the tests of a table.
  described "$(edge_cases '`test_x`')
<p dir=\"auto\">None: it only changes a text.</p>" "the pull request adds no line with test_x"
}
test_edge_cases_wait_for_a_readable_diff() {
  reported
  pr .
  git -C "$T/repo" update-ref -d "refs/replace/$SHA"
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "in_review could not read the diff of PR #7; see dispatch.log"
  [ ! -e "$STUB/flips" ] || fail "changed the pull request"
}
test_ticket_of_an_older_engine_needs_no_edge_cases() {
  reported
  sed '/^edge_cases=/d' "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
  described ""
}
test_prompt_asks_for_the_edge_cases_first() {
  queue 1; dispatch once; eventually started 1
  has "$STUB/calls/ABC-1/stdin" "Before you write any other code"
  has "$STUB/calls/ABC-1/stdin" '| Input | Case | Expected behavior | Test |'
  has "$STUB/calls/ABC-1/stdin" 'or if tests that were there before cover every case, write "None: <reason>"'
  has "$STUB/calls/ABC-1/stdin" "so you may always edit the description to add or correct it"
  grep -qx "## Edge cases" "$STUB/calls/ABC-1/stdin" || fail "the prompt has no heading"
}
test_head_that_moves_during_the_change_is_not_ready() {
  local other="${SHA%7}8"
  webhook
  reported
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  checked ".isDraft = false | .headRefOid = \"$other\" | .oid = \"$other\"" in_review \
    "the head is $other, not the reported $SHA" "7 draft=true"
  has "$T/d/dispatch.log" "ABC-1: PR #7 -> draft at $other: the head is $other"
  eq "$(sent)" ""
}
marked() { # <User|Bot> <hour>; adds an event that marked the pull request ready
  echo "{\"createdAt\": \"2026-01-02T$2:00:00Z\", \"actor\": {\"__typename\": \"$1\"}}" >> "$STUB/marked.json"
}
pushed() { echo "2026-01-02T$1:00:00Z" > "$STUB/pushed"; }
test_mark_of_a_person_is_kept_until_a_push() {
  local other="${SHA%7}8" bad='.isDraft = false | .checks[0].conclusion = "FAILURE"' down
  reported
  pushed 01; marked User 02
  checked "$bad" in_review "failed checks: test" ""
  # If GitHub does not answer, it stays as it is, and the next pass asks again.
  pushed 03
  for down in marks pushes; do
    touch "$STUB/$down-down"; checked "$bad" in_review "failed checks: test" ""; rm "${STUB:?}/$down-down"
    has "$T/d/dispatch.log" "ABC-1: could not read who marked PR #7 ready, or when its branch was last pushed"
  done
  checked "$bad | .headRefOid = \"$other\" | .oid = \"$other\"" in_review "the head is $other, not the reported $SHA" "7 draft=true"
  # The mark of a workflow is no decision of a person.
  marked Bot 04; checked "$bad" in_review "failed checks: test" "7 draft=true"
}
test_mark_of_a_person_is_kept_in_a_round() {
  reported
  pushed 01; marked User 02
  checked "$FINDINGS | .isDraft = false | .threads = [found(\"DEFECT\")]" running "" ""
  eventually started 2
  finish 1; dispatch once
  checked "$FINDINGS | .isDraft = false | .threads = [found(\"DEFECT\")]" in_review "$LEFT DEFECT at a.sh:5" ""
  checked "$CONFLICT | .isDraft = false" running "" ""
}
test_mark_of_a_person_is_kept_when_the_verdict_is_block() {
  queue 1; dispatch once; eventually started 1
  pushed 01; marked User 02
  pr "$FINDINGS | $DISPUTED | .isDraft = false"
  finish 1; dispatch once; eventually started 2
  finish 1; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
  [ ! -e "$STUB/flips" ] || fail "made it a draft before a round or a park"
}
test_own_mark_is_not_that_of_a_person() {
  local bad='.isDraft = false | .checks[0].conclusion = "FAILURE"'
  reported
  pushed 01; marked User 01
  # The engine has the account of the person, so GitHub shows the same actor for both.
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"; marked User 02
  checked "$bad" in_review "failed checks: test" "7 draft=true"
  marked User 03
  checked "$bad" in_review "failed checks: test" ""
  # Also if a person made it a draft and marked it ready before the engine looked again.
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"; marked User 04
  marked User 05
  checked "$bad" in_review "failed checks: test" ""
}
test_mark_of_a_person_after_a_failed_one_of_the_engine_is_kept() {
  reported
  pushed 01
  touch "$STUB/marks-down"; checked . in_review "could not mark PR #7 ready" ""; rm "${STUB:?}/marks-down"
  touch "$STUB/flip-down"; checked . in_review "could not mark PR #7 ready" ""; rm "${STUB:?}/flip-down"
  marked User 02
  checked '.isDraft = false | .checks[0].conclusion = "FAILURE"' in_review "failed checks: test" ""
}
test_mark_of_a_person_after_the_engine_was_killed_is_kept() {
  local bad='.checks[0].conclusion = "FAILURE"'
  reported
  pushed 01
  touch "$STUB/flip-kills"; pr .
  ! dispatch once 2> /dev/null || fail "the engine was not killed"
  rm "${STUB:?}/flip-kills"
  checked "$bad" in_review "failed checks: test" ""
  marked User 02
  checked ".isDraft = false | $bad" in_review "failed checks: test" ""
}
test_mark_of_a_person_just_before_that_of_the_engine_is_kept() {
  reported
  pushed 01
  touch "$STUB/flip-late"; checked . in_review "PR #7 is marked ready, not confirmed yet" ""; rm "${STUB:?}/flip-late"
  marked User 02
  checked '.isDraft = false | .checks[0].conclusion = "FAILURE"' in_review "failed checks: test" ""
}
test_ready_check_refuses() {
  local back="7 draft=true" old='.startedAt = "2025-01-01T00:00:00Z"' new='.startedAt = "2027-01-01T00:00:00Z"'
  reported
  not_ready() { checked ".isDraft = false | $1" in_review "$2" "$3"; }
  not_ready '.oid = "x"' "GitHub does not list the checks of the head yet" ""
  not_ready '.checks = null' "no check has run at the head" "$back"
  not_ready '.checks = []' "no check has run at the head" "$back"
  not_ready '.checks[0].conclusion = "SKIPPED"' "no check has run at the head" "$back"
  not_ready '.checks[0].conclusion = "FAILURE"' "failed checks: test" "$back"
  not_ready '.checks[0].conclusion = "CANCELLED"' "failed checks: test" "$back"
  not_ready '.checks += [{context: "deploy", state: "ERROR"}]' "failed checks: deploy" "$back"
  # A skipped run does not hide a failure, a failed push run is not a passed pull request run, and the newest run counts.
  not_ready ".checks[0].conclusion = \"FAILURE\" | .checks += [$PASSED | $new | .conclusion = \"SKIPPED\"]" "failed checks: test" "$back"
  not_ready ".checks += [$PASSED | $old | .conclusion = \"FAILURE\" | .checkSuite.workflowRun.event = \"push\"]" "failed checks: test" "$back"
  not_ready ".checks += [$PASSED | $new | .conclusion = \"FAILURE\"]" "failed checks: test" "$back"
  # Another app can use the same name for its check, and so can a commit status.
  not_ready ".checks += [$PASSED | $old | .conclusion = \"FAILURE\" | .checkSuite = {app: {slug: \"other\"}},
    {context: \"test\", state: \"SUCCESS\", createdAt: \"2028-01-01T00:00:00Z\"}]" "failed checks: test" "$back"
  not_ready '.threads = [true, false]' "unresolved review threads: 1" "$back"
  # None of these needs a change of the code, so the pull request stays as it is.
  not_ready '.checks += [{name: "lint", status: "QUEUED"}]' "checks are still running" ""
  not_ready '.checks += [{context: "deploy", state: "PENDING"}]' "checks are still running" ""
  not_ready '.total = 101' "more than 100 checks at the head, which the engine cannot read" ""
  not_ready '.mergeStateStatus = "BLOCKED"' "the merge state of PR #7 is BLOCKED" ""
  not_ready '.state = "CLOSED"' "PR #7 is CLOSED" ""
  # Nor may the engine touch the pull request of somebody else.
  not_ready '.headRefName = "other" | .checks = []' "PR #7 is not from the branch of the ticket" ""
  not_ready '.isCrossRepository = true | .state = "MERGED"' "PR #7 is not from the branch of the ticket" ""
  # A conflict that GitHub finds later would not make it a draft again.
  checked '.mergeStateStatus = "UNKNOWN" | .mergeable = "UNKNOWN"' in_review "GitHub has not checked PR #7 for merge conflicts yet" ""
  checked '.checks[0].conclusion = "FAILURE"' in_review "failed checks: test" ""
  checked ".isDraft = false | .checks += [$PASSED | $old | .conclusion = \"FAILURE\"]" ready_to_merge "PR #7 is ready to merge at $SHA" ""
  checked '.isDraft = false | .checks[0].conclusion = "FAILURE"' in_review "failed checks: test" "$back"
}
test_readme_shows_the_pull_request_actions() {
  cp "$ROOT/README.md" "$T/doc"
  "$BASH" "$ROOT/update-docs.sh" "$T/doc" || fail "could not generate the table"
  cmp -s "$ROOT/README.md" "$T/doc" || fail "the README differs from PR_ACTIONS in dispatch.sh; run ./update-docs.sh"
  # It repairs an edit by hand, and does not write without the markers.
  sed '/^| .*`the ready check passed`/d' "$ROOT/README.md" > "$T/doc"
  ! cmp -s "$ROOT/README.md" "$T/doc" || fail "the README has no row for the action ready"
  "$BASH" "$ROOT/update-docs.sh" "$T/doc"
  cmp -s "$ROOT/README.md" "$T/doc" || fail "did not repair the table"
  sed '/PR_ACTIONS end/d' "$ROOT/README.md" > "$T/doc"; cp "$T/doc" "$T/before"
  ! "$BASH" "$ROOT/update-docs.sh" "$T/doc" 2> /dev/null || fail "accepted a file without the end marker"
  cmp -s "$T/before" "$T/doc" || fail "changed a file without the end marker"
}
test_every_pull_request_action_is_exercised() {
  local engine="$ROOT" ROOT="$T/engine" review='{name: "review", status: "COMPLETED", conclusion: "SUCCESS"}' n loop
  # A copy of the engine that also records each row that it uses.
  mkdir "$ROOT"; cp "$engine"/*.sh "$engine/transitions.txt" "$ROOT"
  workflow
  awk '{ print } /^    if \[\[ ",\$tickets,"/ { print "echo \"$tickets $prs $checks $merges\" >> \"$STUB/rows\"" }' \
    "$engine/dispatch.sh" > "$ROOT/dispatch.sh"
  printf '#!/bin/sh\nexit "$(cat "%s/gate-exit")"\n' "$T" > "$T/gate"; chmod +x "$T/gate"; echo 0 > "$T/gate-exit"
  config MAX_JOBS=9 REVIEW_CHECKS=review "FINDINGS_GATE='$T/gate'" "$ALL_LABELS" LOCAL_REVIEW=review.yml
  row() { checked ".isDraft = false | .checks += [$review] | $1" "${4:-in_review}" "$2" "$3"; }
  reported
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "done could not read PR #7; see dispatch.log"
  row '.headRefName = "other"' "PR #7 is not from the branch of the ticket" ""
  row '.state = "CLOSED"' "PR #7 is CLOSED" ""
  row '.headRefOid = "x"' "the head is x, not the reported $SHA" "7 draft=true"
  echo '{"head":"other","defects":0}' > "$T/d/state/ABC-1.reviews"
  row . "the local review has not passed at $SHA" "7 draft=true"
  rm "$T/d/state/ABC-1.reviews"
  row '.oid = "x"' "GitHub does not list the checks of the head yet" ""
  row '.total = 101' "more than 100 checks at the head, which the engine cannot read" ""
  row '.checks[0].status = "QUEUED"' "checks are still running" ""
  row '.checks = []' "no check has run at the head" "7 draft=true"
  # A newer bash can give "&" a meaning in a replacement.
  row '.checks[0] += {name: "a & <pr>", conclusion: "FAILURE"}' "failed checks: a & <pr>" "7 draft=true"
  row '.checks |= .[:1]' "review checks without a success at the head: review" "7 draft=true"
  row '.threads = [false]' "unresolved review threads: 1" "7 draft=true"
  row "$FINDINGS | .comments = [outside]" "" "7 draft=true" running
  finish 1; dispatch once
  row "$FINDINGS | .comments = [outside]" "$LEFT NIT at b c.sh:9" "7 draft=true"
  row "$PEOPLE | .comments = [told(8)]" "" "7 draft=true" running
  finish 1; dispatch once
  row "$PEOPLE | .comments = [told(8)]" "$STILL pull request" "7 draft=true"
  row '.comment_total = 101' "more than 100 comments or reviews, which the engine cannot read" ""
  row "$FINDINGS | .comments = [counts(1)]" "the AI review counts findings, but the engine finds none in its comments" ""
  row '.checks[0].checkSuite = "x"' "could not read the checks of PR #7" ""
  row '.bodyHTML = ""' "the edge-case table is not complete: $NO_HEADING" "7 draft=true"
  pr ".isDraft = false | .checks += [$review]"
  mv "$T/repo/.git/refs/replace" "$T/replace"
  dispatch once; eq "$(state 1 reason)" "could not read the diff of PR #7; see dispatch.log"
  mv "$T/replace" "$T/repo/.git/refs/replace"
  echo 1 > "$T/gate-exit"; row . "the findings gate reports open findings" "7 draft=true"
  echo 2 > "$T/gate-exit"; row . "the findings gate gave no answer" ""
  echo 0 > "$T/gate-exit"
  row '.mergeable = "CONFLICTING"' "" "7 draft=true" running
  finish 1; dispatch once
  row '.mergeable = "CONFLICTING"' "PR #7 still has merge conflicts after a conflict round at this head" "7 draft=true"
  row '.isDraft = true | .mergeable = "UNKNOWN"' "GitHub has not checked PR #7 for merge conflicts yet" ""
  row '.isDraft = true' "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  row '.mergeStateStatus = "BLOCKED"' "the merge state of PR #7 is BLOCKED" ""
  row . "PR #7 is ready to merge at $SHA" "" ready_to_merge
  row "$FINDINGS | .comments = [verdicts(\"BLOCK at 0123456\")]" review-cap "7 draft=true" parked
  # As before its fix round.
  sed -e 's/^status=.*/status=in_review/' -e '/^round=/d' "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
  row "$FINDINGS | .comments = [verdicts(\"BLOCK at 0123456\")]" "" "7 draft=true" running
  pr .; finish 1; dispatch once
  # Parked tickets stay so, so put it back each time.
  back() { sed 's/^status=.*/status=in_review/' "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"; }
  config CI_CAP=1; echo x > "$T/d/push-guard/ABC-1/pushes"
  sed -E "s/^(round|conflict)=.*/other=1/" "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
  row '.mergeable = "CONFLICTING"' review-cap "7 draft=true" parked; back
  row "$FINDINGS | .comments = [outside]" review-cap "7 draft=true" parked; back
  config CI_CAP=10
  row '.state = "MERGED"' "PR #7 is merged" "" merged
  # The rows for a search by the branch.
  rm "${STUB:?}/order"; queue 2 3 4; dispatch once; eventually started 3
  dispatch hold 2; dispatch hold 3
  for n in 2 3; do finish "$n" 0 ""; done; finish 4 0 "DISPATCH_RESULT: stuck x"
  open_pr; rm -f "${STUB:?}/flips"; dispatch once
  has "$T/d/dispatch.log" "ABC-2: PR #7 -> draft at $SHA: a resume is queued: exit code 0"
  open_pr; rm -f "${STUB:?}/flips"; dispatch once
  eq "$(state 2 status) $(state 4 status) $(cat "$STUB/flips")" "waiting stuck 7 draft=true"
  grep -q "ABC-2: PR #7 -> draft at $SHA: a resume is queued\$" "$T/d/dispatch.log" || fail "the log does not say why"
  open_pr; dispatch release 2; dispatch once; eventually started 4
  open_pr; start_loop; eventually started 5; stop_loop
  has "$T/d/dispatch.log" "ABC-4: PR #7 -> draft at $SHA: a retry is queued"
  queue 5; dispatch once; eventually started 6
  echo '[{"number":9,"state":"MERGED"}]' > "$STUB/prs.json"; dispatch once
  eq "$(state 3 status) $(state 3 reason)" "merged PR #9 is merged"
  open_pr; finish 5 0 "DISPATCH_RESULT: parked review-cap"; dispatch once
  has "$T/d/dispatch.log" "ABC-5: PR #7 -> draft at $SHA: the ticket is about to be parked: review-cap"
  eq "$(sort -u "$STUB/rows")" \
    "$(sed -n '/^PR_ACTIONS="$/,/^"$/p' "$engine/dispatch.sh" | awk 'NF > 1 { print $1, $2, $3, $4 }' | sort)"
}
test_draft_of_a_protected_branch_is_marked_ready() {
  reported
  checked '.mergeStateStatus = "BLOCKED"' in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
}
test_unreadable_pull_request_changes_nothing() {
  reported
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "done could not read PR #7; see dispatch.log"
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
  rm "${STUB:?}/pr.json"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "ready_to_merge could not read PR #7; see dispatch.log"
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
}
test_review_checks_are_required_if_configured() {
  local review='{name: "review / AI review", status: "COMPLETED", conclusion: "SUCCESS"}' missing="review checks without a success at the head"
  config 'REVIEW_CHECKS="review / AI review\nsecond"'
  reported
  checked . in_review "$missing: review / AI review, second" ""
  checked ".checks += [$review, ($review | .name = \"second\" | .conclusion = \"SKIPPED\")]" in_review "$missing: second" ""
  checked ".isDraft = false | .checks += [$review, ($review | .name = \"second\" | .conclusion = \"NEUTRAL\")]" in_review "$missing: second" "7 draft=true"
  checked ".checks += [$review, {context: \"second\", state: \"SUCCESS\"}]" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
}
# What the shared review and a worker write, as jq functions for the filter of "pr". The review is from January 2.
FIX=aaaaaaa1111111111111111111111111111111aa EARLY=bbbbbbb2222222222222222222222222222222bb MERGE=ccccccc3333333333333333333333333333333cc
FINDINGS="def by(\$who; \$body): {author: {login: \$who}, viewerDidAuthor: (\$who == \"owner\"), createdAt: \"2026-01-02T00:00:00Z\", body: \$body};
  def review(\$body): by(\"github-actions\"; \$body);
  def thread(\$first; \$last): {isResolved: false, isOutdated: false, path: \"a.sh\", line: 5, originalLine: 4, first: {nodes: [\$first]}, last: {nodes: [\$last]}};
  def found(\$label): review(\"**\(\$label)** It is wrong.\") | thread(.; .);
  def answered(\$body): thread(review(\"**DEFECT** It is wrong.\"); by(\"owner\"; \$body));
  def comment(\$id; \$c): \$c + {url: \"https://github.com/o/r/pull/7#issuecomment-\(\$id)\"};
  def outside: comment(12; review(\"\`b c.sh:9\` **NIT** [docs] It is unclear.\"));
  def counts(\$n): comment(1; review(\"<!-- claude-review -->\\n**Verdict: CLEAN** at \`0123456\`\\r\\n\\r\\n- DEFECT: \(\$n)\\r\\n- NIT: 1\\r\\n\"));
  def verdicts(\$text): comment(1; review(\"<!-- claude-review -->\\n\" + ([\$text | splits(\", \") | \"**Verdict: \" + sub(\" at \"; \"** at \`\") + \"\`\\r\\n\"] | join(\"\"))));
  .commits = [{oid: \"$FIX\", committedDate: \"2026-01-03T00:00:00Z\", parents: {totalCount: 1}},
    {oid: \"$EARLY\", committedDate: \"2026-01-01T00:00:00Z\", parents: {totalCount: 1}},
    {oid: \"$MERGE\", committedDate: \"2026-01-03T00:00:00Z\", parents: {totalCount: 2}}]"
# A project that requires zero findings.
ALL_LABELS='FINDING_LABELS="DEFECT\nNEEDS JUSTIFICATION\nNIT"'
FIXED="🤖 dispatch: Fixed in ${FIX:0:7}: it is right now."
test_findings_block_until_they_are_addressed() {
  local link="https://github.com/o/r/pull/7#issuecomment-12" defect='(outside | .body |= sub("NIT"; "DEFECT"))'
  local reason="🤖 dispatch: No change: the caller checks it." defer="🤖 dispatch: Deferred to ABC-9: it needs a design."
  config "$ALL_LABELS"
  reported; round_done
  open() { checked "$FINDINGS | $1" in_review "$LEFT $2" ""; }
  addressed() { checked "$FINDINGS | $1" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"; }

  # Findings in threads.
  open '.threads = [found("DEFECT")]' "DEFECT at a.sh:5"
  open '.threads = [found("NEEDS JUSTIFICATION")]' "NEEDS JUSTIFICATION at a.sh:5"
  open '.threads = [found("NIT")]' "NIT at a.sh:5"
  open '.threads = [found("NIT") | .isOutdated = true | .line = null]' "NIT at a.sh:4"
  addressed '.threads = [found("DEFECT") | .isResolved = true]'
  open '.threads = [found("DEFECT") | .isResolved = true] + [found("NIT"), found("NEEDS JUSTIFICATION")]' \
    "NIT at a.sh:5, NEEDS JUSTIFICATION at a.sh:5"

  # A DEFECT also needs a commit after it. A merge of the base branch is none.
  open '.commits |= .[1:] | .threads = [found("DEFECT") | .isResolved = true]' "DEFECT at a.sh:5"
  open ".commits |= .[1:] | .threads = [answered(\"$reason\") | .isResolved = true]" "DEFECT at a.sh:5"
  open ".commits |= .[1:] | .comments = [$defect + {minimizedReason: \"resolved\"}]" "DEFECT at b c.sh:9"
  addressed ".comments = [$defect + {minimizedReason: \"resolved\"}]"
  addressed '.commits |= .[1:] | .threads = [found("NEEDS JUSTIFICATION") | .isResolved = true]'

  # Only the reply of a worker that names a later commit of the pull request replaces the resolution.
  addressed ".threads = [answered(\"$FIXED\")]"
  addressed ".threads = [answered(\"🤖 dispatch: Fixed in $FIX.\"), answered(\"$FIXED\")]"
  open ".threads = [answered(\"$FIXED\"), found(\"NIT\")]" "NIT at a.sh:5"
  open '.threads = [answered("🤖 dispatch: Left for a follow-up.")]' "DEFECT at a.sh:5"
  open ".threads = [answered(\"🤖 dispatch: Fixed in ${EARLY:0:7}.\")]" "DEFECT at a.sh:5"
  open ".threads = [answered(\"🤖 dispatch: Fixed in ${MERGE:0:7}.\")]" "DEFECT at a.sh:5"
  open '.threads = [answered("🤖 dispatch: Fixed in ddddddd.")]' "DEFECT at a.sh:5"
  open ".threads = [answered(\"Fixed in $FIX.\")]" "DEFECT at a.sh:5"
  open ".threads = [answered(\"$FIXED\") | .last.nodes[0].viewerDidAuthor = false]" "DEFECT at a.sh:5"

  # So does a reason, but not a promise, and not for a DEFECT. Only a project that allows it can defer a NIT, and nobody
  # can defer more.
  local justify='.first.nodes[0].body = "**NEEDS JUSTIFICATION** Why?"'
  addressed ".threads = [answered(\"$reason\") | $justify]"
  open ".threads = [answered(\"$reason\")]" "DEFECT at a.sh:5"
  open ".threads = [answered(\"$reason\") | $justify | .last.nodes[0].viewerDidAuthor = false]" "NEEDS JUSTIFICATION at a.sh:5"
  open ".threads = [answered(\"🤖 dispatch: No change: \") | $justify]" "NEEDS JUSTIFICATION at a.sh:5"
  addressed ".comments = [outside, comment(13; by(\"owner\"; \"$reason See $link.\"))]"
  open ".comments = [outside, comment(13; by(\"owner\"; \"$defer See $link.\"))]" "NIT at b c.sh:9"
  config DEFER_NITS=1
  addressed ".comments = [outside, comment(13; by(\"owner\"; \"$defer See $link.\"))]"
  open ".threads = [answered(\"$defer\")]" "DEFECT at a.sh:5"

  # A finding outside the diff is a comment without a thread.
  open '.comments = [outside]' "NIT at b c.sh:9"
  addressed '.comments = [outside + {minimizedReason: "resolved"}]'
  open '.comments = [outside + {minimizedReason: "outdated"}]' "NIT at b c.sh:9"
  addressed ".comments = [outside, comment(13; by(\"owner\"; \"$FIXED See $link.\"))]"
  open ".comments = [outside, comment(13; by(\"owner\"; \"$FIXED\"))]" "NIT at b c.sh:9"
  open ".comments = [outside, comment(13; by(\"owner\"; \"$FIXED See ${link}3.\"))]" "NIT at b c.sh:9"
  open ".comments = [outside, comment(13; by(\"stranger\"; \"$FIXED See $link.\"))]" "NIT at b c.sh:9"
  open ".comments = [outside, comment(13; by(\"owner\"; \"$FIXED See $link.\")),
    comment(14; by(\"owner\"; \"🤖 dispatch: Reverted, see $link.\"))]" "NIT at b c.sh:9"
  open '.threads = [found("DEFECT")] | .comments = [outside]' "DEFECT at a.sh:5, NIT at b c.sh:9"
  checked "$FINDINGS | .isDraft = false | .comments = [outside]" in_review "$LEFT NIT at b c.sh:9" "7 draft=true"
}
test_findings_start_one_fix_round_for_all_of_them() {
  local prompt="$STUB/calls/ABC-1/stdin" head="${SHA%7}8" found='.threads = [found("DEFECT"), found("NIT")] | .comments = [outside]'
  reported
  ! grep -qF "fix round" "$prompt" || fail "the first session is no fix round"
  eq "$(state 1 resumes)" ""
  echo "resumes=2" >> "$T/d/state/ABC-1.state" # all that it may have, but the round gets its own
  # Not while a check runs, because the round must also know its result. A failed one belongs to the same round.
  checked "$FINDINGS | $found | .checks[0].status = \"QUEUED\"" in_review "checks are still running" ""
  checked "$FINDINGS | $found | .checks = []" in_review "no check has run at the head" ""
  checked "$FINDINGS | $found | .checks = null" in_review "no check has run at the head" ""
  checked "$FINDINGS | $found | .isDraft = false | .checks[0].conclusion = \"FAILURE\"" running "" "7 draft=true"
  eventually started 2
  has "$T/d/dispatch.log" "ABC-1: fix round 1: unaddressed review findings: DEFECT at a.sh:5"
  has "$prompt" "These findings block: DEFECT, NEEDS JUSTIFICATION. "
  eq "$(grep -A 5 "^This session is a fix round" "$prompt" | grep '^- ')" "- DEFECT at a.sh:5: https://r/0
- NIT at a.sh:5: https://r/1
- NIT at b c.sh:9: https://github.com/o/r/pull/7#issuecomment-12"
  # A session that crashes in the round is resumed in the same round.
  finish 1 1 ""; dispatch once
  eq "$(state 1 status)" running
  eventually started 3
  has "$prompt" "- DEFECT at a.sh:5: https://r/0"
  # It pushes once, and both are fixed at the new head.
  finish 1 0 "DISPATCH_RESULT: ready 7 $head"; dispatch once
  checked "$FINDINGS | .headRefOid = \"$head\" | .oid = \"$head\" | .threads = [answered(\"$FIXED\"), (found(\"NIT\") | .isResolved = true)]" \
    in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  eq "$(state 1 round), $(wc -l < "$STUB/order" | tr -d ' ')" "1 $SHA, 3"
}
test_round_with_answers_only_stays_at_its_head() {
  reported
  checked "$FINDINGS | .isDraft = false | .threads = [found(\"NEEDS JUSTIFICATION\")]" running "" "7 draft=true"
  eventually started 2
  pr "$FINDINGS | .threads = [found(\"NEEDS JUSTIFICATION\") | .last.nodes[0] = by(\"owner\"; \"🤖 dispatch: No change: the caller checks it.\")]"
  finish 1; dispatch once; dispatch once; dispatch once
  eq "$(state 1 status) $(cat "$STUB/flips")" "ready_to_merge 7 draft=true
7 draft=false"
  # Nothing that starts CI or a review: no push, no label, no edit of the pull request, and no other session.
  eq "$(sort -u "$STUB/gh-calls")" "api graphql
pr list
pr ready"
  eq "$(origin_ref "$(state 1 branch)")" ""
  started 2 || fail "started another session"
}
DISPUTED='.commits |= .[1:] | .threads = [answered("🤖 dispatch: No change: it passed on my machine.") | .isResolved = true] | .comments = [verdicts("CLEAN at 0123456, BLOCK at 0123456")]'
test_ready_is_refused_while_the_verdict_is_block() {
  local prompt="$STUB/calls/ABC-1/stdin" log="$T/d/dispatch.log" left="unaddressed review findings: DEFECT at a.sh:5, verdict BLOCK at 0123456"
  queue 1; dispatch once; eventually started 1
  has "$prompt" "Only a commit settles a DEFECT"
  dispatch hold 1
  echo "unparked=This ticket was parked." >> "$T/d/state/ABC-1.state"
  pr "$FINDINGS | $DISPUTED | .isDraft = false"
  finish 1; dispatch once
  eq "$(state 1 status) $(state 1 reason) $(cat "$STUB/flips")" "waiting fix round 1: $left 7 draft=true"
  eq "$(state 1 unparked)" ""
  dispatch release 1; dispatch once; eventually started 2
  has "$prompt" "- DEFECT at a.sh:5: https://r/0"
  has "$prompt" "- verdict BLOCK at 0123456, which only a new commit or a new review can change: https://github.com/o/r/pull/7#issuecomment-1"
  # The round changed nothing, so another one would not either.
  finish 1; dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
  left="review-cap: the review verdict is BLOCK after a fix round at this head: ${left#*: }"
  has "$log" "ABC-1: parked: $left"
  eventually grep -qxF "parked ABC-1 $left" "$T/notified"
  started 2 || fail "started a second round at the same head"
  [ ! -e "$T/d/state/ABC-1.round" ] || fail "kept the tasks of a round that has ended"
  ! grep -qF "ABC-1: done" "$log" || fail "accepted the result"
  eq "$(jq -r .at "$T/d/findings.jsonl")" "a.sh:5"
}
test_only_a_final_verdict_at_the_head_refuses_ready() {
  local head="${SHA%7}8" n=1
  queue 1; dispatch once; eventually started 1
  accepted() { # <jq filter>
    pr "$FINDINGS | $1"; finish 1; dispatch once
    eq "$1: $(state 1 status)" "$1: done"
    sed 's/^status=.*/status=waiting/' "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
    dispatch once; n=$((n + 1)); eventually started "$n"
  }
  accepted '.comments = [verdicts("BLOCK at 0123456, CLEAN at 0123456")]'
  accepted '.comments = [verdicts("BLOCK at 89abcde")]'
  accepted '.comments = [verdicts("BLOCK at 0123456") | .author.login = "person"]'
  accepted '.comments = [verdicts("BLOCK at 0123456")] | .headRefName = "other"'
  accepted '.comments = [verdicts("BLOCK at 0123456")] | .isCrossRepository = true'
  accepted '.comments = [verdicts("BLOCK at 0123456")] | .state = "MERGED"'
  # A running check can be another review of the same head. The ready check judges the verdict after it.
  pr "$FINDINGS | $DISPUTED | .checks[0].status = \"QUEUED\""
  finish 1; dispatch once
  eq "$(state 1 status)" "done"
  checked "$FINDINGS | $DISPUTED | .checks[0].status = \"QUEUED\"" in_review "checks are still running" ""
  dispatch hold 1
  checked "$FINDINGS | .comments = [verdicts(\"BLOCK at 0123456\")]" waiting "fix round 1: unaddressed review findings: verdict BLOCK at 0123456" ""
  # The verdict at the head counts, also if the session reports an older commit.
  dispatch release 1; dispatch once; eventually started $((n + 1)); dispatch hold 1
  pr "$FINDINGS | .headRefOid = \"89abcdef$SHA\" | .oid = .headRefOid | .comments = [verdicts(\"BLOCK at 89abcde\")]"
  finish 1; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "waiting fix round 2: unaddressed review findings: verdict BLOCK at 89abcde"
}
test_refused_ready_over_a_cap_parks_without_a_round() {
  webhook
  queue 1; dispatch once; eventually started 1
  used_reviews
  # Also if there is a conflict that has had its round.
  echo "conflict=1 $SHA" >> "$T/d/state/ABC-1.state"
  pr "$FINDINGS | $DISPUTED | $CONFLICT | .isDraft = false"
  finish 1; dispatch once
  eq "$(cat "$STUB/flips")" "7 draft=true"
  parked_once "no fix round is left because all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT: DEFECT at a.sh:5, verdict BLOCK at 0123456"
  started 1 || fail "started a round over the cap"
}
test_verdict_after_the_last_push_parks() {
  webhook
  config CI_CAP=1
  queue 1; dispatch once; eventually started 1
  echo "$SHA" > "$T/d/push-guard/ABC-1/pushes"
  pr "$FINDINGS | .checks[0].status = \"QUEUED\""
  finish 1; dispatch once
  checked "$FINDINGS | .comments = [verdicts(\"BLOCK at 0123456\")]" parked review-cap ""
  parked_once "no fix round is left because of CI_CAP=1: verdict BLOCK at 0123456"
}
test_verdict_counts_at_a_head_without_checks() {
  queue 1; dispatch once; eventually started 1; dispatch hold 1
  pr "$FINDINGS | $DISPUTED | .checks = []"
  finish 1; dispatch once
  eq "$(state 1 status) $(state 1 round)" "waiting 1 $SHA"
}
test_ready_is_not_parked_before_the_pull_request_is_a_draft() {
  queue 1; dispatch once; eventually started 1; round_done
  pr "$FINDINGS | $DISPUTED | .isDraft = false"
  touch "$STUB/flip-down"; finish 1; dispatch once
  eq "$(state 1 status)" "done"
  rm "${STUB:?}/flip-down"; dispatch once
  eq "$(state 1 status) $(cat "$STUB/flips")" "parked 7 draft=true"
}
test_verdict_counts_at_a_head_without_a_local_review() {
  workflow; config LOCAL_REVIEW=review.yml
  reported; dispatch hold 1
  echo '{"head":"other","defects":0}' > "$T/d/state/ABC-1.reviews"
  checked "$FINDINGS | .comments = [verdicts(\"BLOCK at 0123456\")]" waiting \
    "fix round 1: unaddressed review findings: verdict BLOCK at 0123456" ""
}
test_late_verdict_after_the_round_parks() {
  queue 1; dispatch once; eventually started 1; round_done
  pr "$FINDINGS | $DISPUTED | .isDraft = false | .checks[0].status = \"QUEUED\""
  finish 1; dispatch once
  eq "$(state 1 status)" "done"
  # The pull request must be a draft first, because nothing tries that again for a parked ticket.
  touch "$STUB/flip-down"
  checked "$FINDINGS | $DISPUTED | .isDraft = false" in_review \
    "the review verdict is BLOCK after a fix round at this head: DEFECT at a.sh:5, verdict BLOCK at 0123456" ""
  rm "${STUB:?}/flip-down"
  dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason) $(cat "$STUB/flips")" "parked review-cap 7 draft=true"
  eventually grep -qF "parked ABC-1 review-cap: the review verdict is BLOCK after a fix round" "$T/notified"
  started 1 || fail "started a second round at the same head"
}
test_refused_ready_with_a_conflict_gets_a_conflict_round() {
  queue 1; dispatch once; eventually started 1
  pr "$FINDINGS | $DISPUTED | $CONFLICT"
  finish 1; dispatch once; eventually started 2
  has "$T/d/dispatch.log" "ABC-1: conflict round 1: PR #7 has merge conflicts"
  has "$STUB/calls/ABC-1/stdin" "- DEFECT at a.sh:5: https://r/0"
  # Its own round for the findings is still left.
  finish 1; dispatch once; eventually started 3
  has "$T/d/dispatch.log" "ABC-1: fix round 1: unaddressed review findings: DEFECT at a.sh:5"
  finish 1; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
}
test_round_that_cannot_be_saved_is_tried_again() {
  queue 1; dispatch once; eventually started 1; dispatch hold 1
  pr "$FINDINGS | $DISPUTED"
  mkdir "$T/d/state/ABC-1.round"; finish 1; dispatch once 2> /dev/null
  eq "$(state 1 status) $(state 1 resumes)" "done "
  rmdir "$T/d/state/ABC-1.round"; dispatch once
  eq "$(state 1 status) $(state 1 round)" "waiting 1 $SHA"
}
test_each_head_gets_only_one_fix_round() {
  local head="${SHA%7}8" defect="$FINDINGS | .threads = [found(\"DEFECT\")]"
  reported
  dispatch hold 1
  checked "$defect" waiting "fix round 1: unaddressed review findings: DEFECT at a.sh:5" ""
  dispatch release 1; dispatch once; eventually started 2
  finish 1; dispatch once
  checked "$defect" in_review "$LEFT DEFECT at a.sh:5" ""
  dispatch once
  started 2 || fail "started a second round at the same head"
  # The session of a person, or a resumed one, reports a new head, and the review finds something there.
  sed "s/^result=.*/result=ready 7 $head/" "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
  checked "$defect | .headRefOid = \"$head\" | .oid = \"$head\"" running "" ""
  eq "$(state 1 round)" "2 $head"
}
CONFLICT='.mergeStateStatus = "DIRTY" | .mergeable = "CONFLICTING"'
# What people write. Each comment has a URL of its own, and "pr" gives the first one of a thread another.
PEOPLE="$FINDINGS | def person(\$n; \$body): by(\"person\"; \$body) | .author.__typename = \"User\" | .authorAssociation = \"MEMBER\" | .url = \"https://r/c\(\$n)\";
  def asked(\$n): person(\$n; \"Why?\") | thread(.; .);
  def told(\$n): comment(\$n; person(0; \"Rename it.\"));
  def engine(\$body): by(\"owner\"; \"🤖 dispatch: \(\$body)\") | .author.__typename = \"User\" | .authorAssociation = \"OWNER\";
  def reviewed(\$state): person(0; \"Split it.\") | .state = \$state | .url = \"https://github.com/o/r/pull/7#pullrequestreview-5\"; ."
STILL="comments of a person are unanswered after a fix round at this head:"
test_comment_of_a_person_starts_a_fix_round() {
  local prompt="$STUB/calls/ABC-1/stdin" ask
  reported
  ask="$PEOPLE | .threads = [asked(1), found(\"DEFECT\")] | .comments = [told(8)]"
  # Not while a check runs, as for a finding.
  checked "$ask | .checks[0].status = \"QUEUED\"" in_review "checks are still running" ""
  checked "$ask | .isDraft = false" running "" "7 draft=true"
  eventually started 2
  has "$T/d/dispatch.log" "ABC-1: fix round 1: unanswered comments of a person: a.sh:5, pull request"
  eq "$(grep -A 5 "^This session is a fix round" "$prompt" | grep '^- ')" "- DEFECT at a.sh:5: https://r/1
- comment of a person (a.sh:5): https://r/c1
- comment of a person (pull request): https://github.com/o/r/pull/7#issuecomment-8"
  has "$prompt" 'comment that you write with "🤖 dispatch:", because the engine takes any other one for that of a person.'
  # The session answers and pushes nothing.
  pr "$PEOPLE | .threads = [asked(1) | .isResolved = true] | .comments = [told(8), comment(9; engine(\"Renamed, see https://github.com/o/r/pull/7#issuecomment-8.\"))]"
  finish 1; dispatch once; dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 round)" "ready_to_merge 1 $SHA"
}
test_what_is_no_open_comment_of_a_person_starts_no_round() {
  reported
  thread() { checked "$PEOPLE | .threads = [$1]" in_review "unresolved review threads: 1" ""; }
  passes() { checked "$PEOPLE | $1" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"; }
  thread 'asked(1) | .last.nodes += [engine("No change: it is the style here.")]'
  thread 'engine("No change: it is the style here.") | thread(.; .)'
  thread 'review("It is unclear.") | thread(.; .)'
  thread 'asked(1) | .last.nodes[0].author = {login: "helper", __typename: "Bot"}'
  thread 'asked(1) | .last.nodes[0].author = null'
  thread 'asked(1) | .last.nodes[0].authorAssociation = "CONTRIBUTOR"'
  thread 'asked(1) | del(.last.nodes[0].authorAssociation)'
  thread 'asked(1) | .last.nodes[0].minimizedReason = "outdated"'
  thread 'asked(1) | .last.nodes[0].state = "PENDING"'
  thread 'asked(1) | .last.nodes = []'
  passes '.threads = [asked(1) | .isResolved = true]'
  passes '.comments = [told(8) | .minimizedReason = "resolved"]'
  passes '.comments = [told(8) | .authorAssociation = "NONE"]'
  passes '.comments = [told(8) | .body = ""]'
  passes '.comments = [comment(8; engine("Pushed."))]'
  passes '.comments = [told(8), comment(9; engine("Done, see https://github.com/o/r/pull/7#issuecomment-8"))]'
  passes '.reviews = [reviewed("APPROVED"), reviewed("DISMISSED"), reviewed("PENDING"), (reviewed("COMMENTED") | .body = "")]'
  passes '.reviews = [reviewed("COMMENTED")] | .comments = [comment(9; engine("Done, see https://github.com/o/r/pull/7#pullrequestreview-5."))]'
  passes '.reviews = null'
  started 1 || fail "started a round"
}
test_every_form_of_a_comment_of_a_person_starts_a_round() {
  reported; dispatch hold 1
  asks() { # <jq filter> <place>
    checked "$PEOPLE | $1" waiting "fix round 1: unanswered comments of a person: $2" ""
    sed -e 's/^status=.*/status=in_review/' -e '/^round=/d' -e '/^heard=/d' "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
  }
  asks '.threads = [asked(1) | .isOutdated = true | .line = null]' "a.sh:4"
  asks '.threads = [asked(1) | .line = null | .originalLine = null]' "a.sh"
  asks '.threads = [asked(1) | .path = "a\nb.sh"]' "a b.sh:5"
  asks '.threads = [asked(1) | .last.nodes[0].body = "🤖 dispatch: is what I would write."]' "a.sh:5"
  asks '.threads = [asked(1) | .last.nodes[0] |= (.viewerDidAuthor = true | .authorAssociation = "OWNER")]' "a.sh:5"
  asks '.threads = [asked(1) | .last.nodes[0].authorAssociation = "COLLABORATOR"]' "a.sh:5"
  asks '.threads = [asked(1) | .last.nodes += [review("It is unclear.")]]' "a.sh:5"
  asks '.threads = [asked(1) | .last.nodes |= [engine("No change: it is right.")] + .]' "a.sh:5"
  asks '.threads = [found("NIT") | .last.nodes += [person(2; "Fix this one.")]]' "a.sh:5"
  asks '.comments = [told(8)]' "pull request"
  asks '.comments = [told(8), comment(9; engine("Done, see https://github.com/o/r/pull/7#issuecomment-80."))]' "pull request"
  asks '.comments = [told(8), comment(9; person(0; "See https://github.com/o/r/pull/7#issuecomment-8."))]' "pull request"
  asks '.reviews = [reviewed("COMMENTED")]' "pull request"
  asks '.reviews = [reviewed("CHANGES_REQUESTED")]' "pull request"
}
test_more_reviews_than_the_engine_reads_do_not_pass() {
  reported
  checked "$PEOPLE | .review_total = 101" in_review "more than 100 comments or reviews, which the engine cannot read" ""
  checked "$PEOPLE | .reviews = [reviewed(\"APPROVED\")] | .review_total = 1" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
}
test_new_comment_after_a_round_starts_another_at_the_same_head() {
  local head="${SHA%7}8"
  reported; round_done # for findings, before the first comment
  checked "$PEOPLE | .threads = [asked(1)]" running "" ""; eventually started 2
  finish 1; dispatch once
  checked "$PEOPLE | .threads = [asked(1)]" in_review "unresolved review threads: 1" ""
  checked "$PEOPLE | .threads = [asked(1) | .last.nodes += [person(2; \"And this?\")]]" running "" ""; eventually started 3
  finish 1; dispatch once
  checked "$PEOPLE | .comments = [told(8)]" running "" ""; eventually started 4
  finish 1; dispatch once
  checked "$PEOPLE | .isDraft = false | .comments = [told(8)]" in_review "$STILL pull request" "7 draft=true"
  dispatch once
  started 4 || fail "started another round for the same comment"
  # As for a finding, an open one gets a round at the next head.
  sed "s/^result=.*/result=ready 7 $head/" "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
  checked "$PEOPLE | .headRefOid = \"$head\" | .oid = \"$head\" | .comments = [told(8)]" running "" ""
  has "$T/d/dispatch.log" "ABC-1: fix round 5: unanswered comments of a person: pull request"
}
test_round_for_comments_only_leaves_the_head_its_round_for_findings() {
  local answered="$PEOPLE | .comments = [told(8), comment(9; engine(\"Done, see https://github.com/o/r/pull/7#issuecomment-8.\"))]"
  reported
  checked "$PEOPLE | .checks = [] | .comments = [told(8)]" running "" ""; eventually started 2
  finish 1; dispatch once
  checked "$answered | .threads = [found(\"DEFECT\")]" running "" ""; eventually started 3
  has "$T/d/dispatch.log" "ABC-1: fix round 2: unaddressed review findings: DEFECT at a.sh:5"
  finish 1; dispatch once
  # A new comment does not give the finding another round after its own.
  checked "$answered | .threads = [found(\"DEFECT\"), asked(1)]" running "" ""; eventually started 4
  finish 1; dispatch once
  checked "$answered | .threads = [found(\"DEFECT\")]" in_review "$LEFT DEFECT at a.sh:5" ""
  started 4 || fail "started another round for the same finding"
}
test_verdict_after_a_round_for_comments_only_starts_a_round() {
  local answered="$PEOPLE | $DISPUTED | .comments += [told(8), comment(9; engine(\"Done, see https://github.com/o/r/pull/7#issuecomment-8.\"))]"
  reported
  checked "$PEOPLE | .comments = [told(8)]" running "" ""; eventually started 2
  finish 1; dispatch once
  checked "$answered" running "" ""; eventually started 3
  finish 1; dispatch once
  parked_because "the review verdict is BLOCK after a fix round at this head"
}
test_new_comment_of_a_person_starts_the_caps_again() {
  local head="${SHA%7}8" ask="$PEOPLE | .comments = [told(8)]" cap="all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT"
  config CI_CAP=1
  reported
  used_reviews; echo "$SHA" > "$T/d/push-guard/ABC-1/pushes"
  touch "$STUB/reviews-down"
  checked "$ask" in_review "could not reset the reviews of PR #7; see dispatch.log" ""
  rm "${STUB:?}/reviews-down"
  checked "$ask" running "" ""; eventually started 2
  has <(dispatch status) "reviews=0 defects= "
  commit one; session_git push -q origin HEAD || fail "refused a push for the comment"
  # The same comment does not do so at the next head, because that would never end.
  config CI_CAP=9; used_reviews
  finish 1 0 "DISPATCH_RESULT: ready 7 $head"
  ask="$ask | .headRefOid = \"$head\" | .oid = \"$head\""; pr "$ask"; dispatch once
  eq "$(state 1 status) $(state 1 why)" "parked no fix round is left because $cap: pull request"
}
test_comment_of_a_person_with_a_conflict_gets_one_round() {
  local ask="$PEOPLE | $CONFLICT | .threads = [asked(1)]"
  reported; used_reviews
  checked "$ask" running "" ""; eventually started 2
  has "$T/d/dispatch.log" "ABC-1: conflict round 1: PR #7 has merge conflicts"
  has "$STUB/calls/ABC-1/stdin" "- comment of a person (a.sh:5): https://r/c1"
  finish 1; dispatch once
  checked "$ask" in_review "PR #7 still has merge conflicts after a conflict round at this head" ""
  checked "$ask | .comments = [told(8)]" running "" ""; eventually started 3
  has "$T/d/dispatch.log" "ABC-1: fix round 1: unanswered comments of a person: pull request"
}
test_comment_of_a_person_comes_before_a_failed_ready_check() {
  local ask="$PEOPLE | .comments = [told(8)]" reason="unanswered comments of a person: pull request" n=0
  workflow; config LOCAL_REVIEW=review.yml
  reported; dispatch hold 1
  first() { # <jq filter>
    checked "$ask | $1" waiting "fix round $((n += 1)): $reason" ""
    sed -e 's/^status=.*/status=in_review/' -e '/^heard=/d' "$T/d/state/ABC-1.state" > "$T/state"; cp "$T/state" "$T/d/state/ABC-1.state"
  }
  first '.checks = []'
  first '.checks[0].conclusion = "FAILURE"'
  echo '{"head":"other","defects":0}' > "$T/d/state/ABC-1.reviews"
  first .
}
test_refused_ready_with_a_comment_of_a_person_gets_one_round() {
  queue 1; dispatch once; eventually started 1
  pr "$PEOPLE | $DISPUTED | .threads += [asked(1)]"
  finish 1; dispatch once; eventually started 2
  has "$T/d/dispatch.log" "ABC-1: fix round 1: unanswered comments of a person: a.sh:5"
  has "$STUB/calls/ABC-1/stdin" "- verdict BLOCK at 0123456"
  has "$STUB/calls/ABC-1/stdin" "- comment of a person (a.sh:5): https://r/c1"
  finish 1; dispatch once
  parked_because "the review verdict is BLOCK after a fix round at this head"
}
test_merge_conflict_starts_a_conflict_round() {
  local prompt="$STUB/calls/ABC-1/stdin" head="${SHA%7}8" session
  reported
  session="$(state 1 session)"
  echo "resumes=2" >> "$T/d/state/ABC-1.state" # all that it may have, but the round gets its own
  checked "$CONFLICT | .checks[0].status = \"QUEUED\"" in_review "checks are still running" ""
  # GitHub starts no CI for a pull request with a conflict, so the round needs no check. The findings belong to it too.
  checked "$FINDINGS | $CONFLICT | .isDraft = false | .checks = [] | .threads = [found(\"DEFECT\")]" running "" "7 draft=true"
  eventually started 2
  has "$T/d/dispatch.log" "ABC-1: conflict round 1: PR #7 has merge conflicts"
  eq "$(state 1 session)" "$session"
  has "$prompt" "This session is a fix round or a conflict round. "
  has "$prompt" '"git merge origin/main". Never rebase, and never force-push.'
  has "$prompt" "- DEFECT at a.sh:5: https://r/0"
  # A session that crashes in the round is resumed in the same round.
  finish 1 1 ""; dispatch once; eventually started 3
  has "$prompt" '"git merge origin/main"'
  finish 1 0 "DISPATCH_RESULT: ready 7 $head"; dispatch once
  checked ".headRefOid = \"$head\" | .oid = \"$head\"" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  # The base branch can move on and conflict with the new head too, even if the ticket was ready to merge.
  dispatch once
  eq "$(state 1 status)" ready_to_merge
  checked "$CONFLICT | .isDraft = false | .headRefOid = \"$head\" | .oid = \"$head\"" running "" "7 draft=true"
  eq "$(state 1 conflict), $(state 1 round)" "2 $head, "
}
test_each_head_gets_only_one_conflict_round() {
  reported; round_done # which does not use up the conflict round
  checked "$CONFLICT" running "" ""
  eventually started 2
  finish 1; dispatch once
  checked "$CONFLICT" in_review "PR #7 still has merge conflicts after a conflict round at this head" ""
  dispatch once
  started 2 || fail "started a second conflict round at the same head"
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
}
test_conflict_round_waits_for_blockers_and_slots() {
  reported
  echo "Blocked by: ABC-2" >> "$T/d/tickets/ABC-1.md"
  checked "$CONFLICT" waiting "blocked by ABC-2" ""
  started 1 || fail "started a conflict round before the blocker was merged"
  queue 3; dispatch once; eventually started 2
  echo '[{"title":"ABC-2: x","headRefName":"x"}]' > "$STUB/merged.json"
  dispatch once
  eq "$(state 1 status) $(state 3 status)" "waiting running"
  finish 3; dispatch once; eventually started 3
  eq "$(state 1 status)" running
  has "$STUB/calls/ABC-1/stdin" '"git merge origin/main"'
}
used_reviews() { # [number]; ABC-1 has used this many reviews, by default all, and each found fewer DEFECTs
  jq -nc --argjson n "${1:-5}" 'range($n) | {time: ., head: "\(.)", defects: (5 - .), findings: []}' > "$T/d/state/ABC-1.reviews"
}
parked_once() { # <reason of the message>; ABC-1 stays parked, with one message and one event
  local loop
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
  dispatch once; start_loop; sleep 1.2; stop_loop
  eventually test -f "$T/notified"
  eq "$(cat "$T/notified")" "parked ABC-1 review-cap: $1"
  eq "$(sent '"\(.event) \(.ticket) \(.note)"')" "parked ABC-1 review-cap: $1 "
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
}
test_review_cap_parks_instead_of_another_round() {
  local defect="$FINDINGS | .isDraft = false | .threads = [found(\"DEFECT\")]" reason="no fix round is left because all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT: DEFECT at a.sh:5"
  webhook
  reported
  used_reviews
  # Not before the pull request is a draft, because the engine leaves that of a parked ticket alone.
  touch "$STUB/flip-down"
  checked "$defect" in_review "$reason" ""
  [ ! -e "$T/notified" ] || fail "escalated before it was parked"
  rm "${STUB:?}/flip-down"
  mkdir "$T/d/events/ABC-1-parked-1.tmp" # so that the event cannot be saved
  checked "$defect" in_review "$reason" "7 draft=true"
  rmdir "$T/d/events/ABC-1-parked-1.tmp"
  checked "$defect" parked review-cap "7 draft=true"
  parked_once "$reason"
  started 1 || fail "started a round over the cap"
}
test_last_round_under_the_cap_runs() {
  reported
  used_reviews 4
  checked "$FINDINGS | .threads = [found(\"DEFECT\")]" running "" ""
  eq "$(state 1 round)" "1 $SHA"
  used_reviews
  # At the cap, a NIT needs no round, and a pull request without open findings goes on.
  eventually started 2; finish 1; dispatch once
  checked "$FINDINGS | .threads = [found(\"NIT\")]" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  [ ! -e "$T/notified" ] || fail "escalated without need"
}
commit() { git -C "$T/wt/abc-1" commit -q --allow-empty -m "$1"; }
over_ci_cap() { # the second push of ABC-1 is refused
  config CI_CAP=1
  queue 1
  dispatch once; eventually started 1
  commit one; session_git push -q origin HEAD || fail "refused the first push"
  session_git push -q origin HEAD:refs/heads/dispatch/again || fail "counted the same head twice"
  session_git push -q origin :dispatch/again || fail "counted a deletion"
  commit two
  session_git push -q --dry-run origin HEAD || fail "refused a dry run"
  session_git push -qn origin HEAD || fail "refused a dry run"
  [ ! -e "$T/d/push-guard/ABC-1/refused" ] || fail "a dry run used up the cap"
  refused origin
}
test_ci_cap_stops_pushes_and_parks() {
  webhook
  over_ci_cap
  eq "$(git -C "$T/origin.git" log -1 --format=%s "$(state 1 branch)")" one
  # The session gives no result. A resume could not push either.
  open_pr; touch "$STUB/flip-down"
  finish 1 0 ""; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "running could not park it yet; see dispatch.log"
  rm "${STUB:?}/flip-down"; dispatch once
  eq "$(cat "$STUB/flips")" "7 draft=true"
  parked_once "a push was refused because of CI_CAP=1"
  started 1 || fail "resumed a session that cannot push"
  # A person decides to go on, which gives the ticket all its pushes again.
  dispatch cleanup 1 > /dev/null; echo 1 >> "$T/d/queue.txt"; echo '[]' > "$STUB/prs.json"
  dispatch once; eventually started 2
  commit three; session_git push -q origin HEAD || fail "refused a push after the cleanup"
}
test_new_input_gives_a_capped_ticket_its_caps_again() {
  config CI_CAP=1
  parked_with_inputs review-cap
  used_reviews
  echo "$SHA" > "$T/d/push-guard/ABC-1/pushes"
  inputs '.[0].comments.nodes += [owner(2; "Go on.")]'; dispatch once; eventually started 2
  has <(dispatch status) "reviews=0 defects= "
  commit one; session_git push -q origin HEAD || fail "refused a push after a new input"
}
test_new_input_keeps_the_caps_of_another_reason() {
  parked_with_inputs awaiting-human
  used_reviews
  echo "$SHA" > "$T/d/push-guard/ABC-1/pushes"
  inputs '.[0].comments.nodes += [owner(2; "Go on.")]'; dispatch once; eventually started 2
  has <(dispatch status) "reviews=5 defects=5,4,3,2,1"
  eq "$(cat "$T/d/push-guard/ABC-1/pushes")" "$SHA"
}
test_reason_of_the_session_counts_after_a_refused_push() {
  webhook
  over_ci_cap
  finish 1 0 "DISPATCH_RESULT: parked size-limit"; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "parked size-limit"
  eventually test -s "$T/notified"
  eq "$(cat "$T/notified")" "parked ABC-1 size-limit"
  eq "$(sent .note)" "size-limit "
}
test_two_pushes_at_once_cannot_both_use_the_last_push() {
  local n head
  config CI_CAP=1
  # Each push waits in the project's hook until the other one is there too, so both have passed the first look at the cap.
  mkdir "$T/there"
  cat > "$T/repo/.git/hooks/pre-push" << END
#!/bin/sh
: > "$T/there/\$\$"
n=0
while [ "\$(ls "$T/there" | wc -l)" -lt 2 ]; do n=\$((n + 1)); [ "\$n" -lt 100 ] || exit 1; sleep 0.1; done
END
  chmod +x "$T/repo/.git/hooks/pre-push"
  queue 1
  dispatch once; eventually started 1
  for n in 1 2; do
    commit "$n"; head="$(git -C "$T/wt/abc-1" rev-parse HEAD)"
    { session_git push -q origin "$head:refs/heads/dispatch/at-once-$n" 2> "$T/err$n"; echo "$?" > "$T/code$n"; } &
  done
  wait
  eq "$(find "$T/there" -type f | wc -l | tr -d ' ')" 2
  eq "$(sort "$T/code1" "$T/code2" | tr '\n' ' ')" "0 1 "
  eq "$(git -C "$T/origin.git" for-each-ref 'refs/heads/dispatch/at-once-*' | wc -l | tr -d ' ')" 1
  eq "$(grep -c . "$T/d/push-guard/ABC-1/pushes")" 1
  has <(cat "$T/err1" "$T/err2") "the ticket has used its 1 pushes (CI_CAP)"
  [ -e "$T/d/push-guard/ABC-1/refused" ] || fail "did not tell the engine about the refused push"
}
parked_because() { # <why>
  eq "$(state 1 status) $(state 1 reason)" "parked review-cap"
  case "$(state 1 why)" in "$1"*) ;; *) fail "parked because: $(state 1 why)" ;; esac
}
CI_HEADS=(aaaaaaa1111111111111111111111111111111aa ddddddd4444444444444444444444444444444dd eeeeeee5555555555555555555555555555555ee)
ci_finds() { # <number> <open DEFECTs> <new DEFECTs> [head] [number of the review that found the others]; the CI has reviewed ABC-1
  local head="${4:-${CI_HEADS[$1 - 1]}}"
  pr "$FINDINGS | .headRefOid = \"$head\" | .oid = \"$head\" | .isDraft = false |
    .commits = [{oid: \"$head\", committedDate: \"2026-01-01T00:00:00Z\", parents: {totalCount: 1}}] |
    .threads = [range($2) | . as \$n | found(\"DEFECT\") | .line = 10 * $1 + \$n] |
    .comments = [comment(1; review(\"<!-- claude-review -->\\n<!-- claude-review-head: $head $SHA eA== 0 -->\\n<!-- claude-review-history: $1 1 x${CI_PROGRESS:+ $CI_PROGRESS} -->\\n\" +
      \"<!-- claude-review-history: 99 1 x repeated-defect -->\\n\" +
      \"**Verdict: \" + (if $2 > 0 then \"BLOCK\" else \"CLEAN\" end) + \"** at \`${head:0:7}\`\\n\\n- DEFECT: $2\\n\"))]"
  # An earlier comment keeps its URL.
  jq "(.threads | to_entries) as \$all | .threads = [\$all[] | .key as \$n | .value |
    .first.nodes[0].url = \"https://r/\(if \$n < $3 then $1 else ${5:-$1 - 1} end)-\(\$n)\"]" "$STUB/pr.json" > "$STUB/pr.tmp" && mv -f "$STUB/pr.tmp" "$STUB/pr.json"
}
ci_review() { # <number> <open DEFECTs> <new DEFECTs>; the session of ABC-1 ends after that review
  ci_finds "$@"
  finish 1 0 "DISPATCH_RESULT: ready 7 ${CI_HEADS[$1 - 1]}"; dispatch once; dispatch once
}
test_converging_reviews_of_the_ci_go_on_past_two() {
  queue 1; dispatch once; eventually started 1
  ci_review 1 3 3; eventually started 2
  ci_review 2 2 2; eventually started 3
  has <(dispatch status) "reviews=2 defects=3,2 "
  ci_review 3 1 1; eventually started 4
  eq "$(state 1 status)" running
  has <(dispatch status) "reviews=3 defects=3,2,1 "
}
test_flat_count_of_the_ci_parks() {
  queue 1; dispatch once; eventually started 1
  ci_review 1 2 2; eventually started 2
  ci_review 2 2 2
  parked_because "no fix round is left because the DEFECT count did not drop, from 2 to 2: a.sh:20, a.sh:21"
  started 2 || fail "started a round without progress"
}
test_repeated_defect_of_the_ci_parks() {
  queue 1; dispatch once; eventually started 1
  ci_review 1 3 3; eventually started 2
  # Two are left, and only one of them is new.
  ci_review 2 2 1
  parked_because "no fix round is left because a DEFECT that was already reported is back"
}
test_defect_of_the_ci_that_is_back_in_a_new_comment_parks() {
  queue 1; dispatch once; eventually started 1
  ci_review 1 3 3; eventually started 2
  # The session resolved the threads, so the review comments on the two that still stand again.
  CI_PROGRESS=repeated-defect ci_review 2 2 2
  parked_because "no fix round is left because a DEFECT that was already reported is back"
}
test_second_review_of_a_head_that_still_has_a_defect_parks() {
  queue 1; dispatch once; eventually started 1
  ci_review 1 3 3; eventually started 2
  # The session only answered and asked for a new review, which still finds one.
  ci_finds 2 1 1 "${CI_HEADS[0]}"
  commit fixed; refused_by_reviews "a DEFECT that was already reported is back"
  finish 1; dispatch once
  parked_because "a push was refused because a DEFECT that was already reported is back"
}
test_new_input_gives_a_ticket_its_reviews_of_the_ci_again() {
  parked_with_inputs review-cap
  jq -nc 'range(5) | {pr: 7, ci: (. + 1), time: ., head: "\(.)", defects: (5 - .), findings: []}' > "$T/d/state/ABC-1.ci-reviews"
  has <(dispatch status) "reviews=5 defects=5,4,3,2,1 "
  inputs '.[0].comments.nodes += [owner(2; "Go on.")]'; dispatch once; eventually started 2
  has <(dispatch status) "reviews=0 defects= "
  # The CI has reported them before, but the reviews before the input do not count.
  CI_PROGRESS=repeated-defect ci_finds 6 2 2 "${CI_HEADS[0]}"
  commit fixed; session_git push -q origin HEAD || fail "refused a push after a new input"
  has <(dispatch status) "reviews=1 defects=2 "
}
test_review_that_the_ci_finished_after_the_park_does_not_count_after_a_new_input() {
  parked_with_inputs review-cap
  jq -nc '{pr: 7, ci: 1, time: 1, head: "a", defects: 2, findings: []}' > "$T/d/state/ABC-1.ci-reviews"
  ci_finds 2 1 1
  inputs '.[0].comments.nodes += [owner(2; "Go on.")]'
  touch "$STUB/reviews-down"; dispatch once
  eq "$(state 1 status)" parked
  has <(dispatch status) "reviews=1 defects=2 "
  rm "${STUB:?}/reviews-down"; dispatch once; eventually started 2
  has <(dispatch status) "reviews=0 defects= "
  # The first new one has as many DEFECTs as that review, which is no lack of progress.
  ci_finds 3 1 1; commit fixed; session_git push -q origin HEAD || fail "compared with a review before the new input"
  has <(dispatch status) "reviews=1 defects=1 "
}
test_review_that_runs_at_a_new_input_is_the_first_new_one() {
  parked_with_inputs review-cap
  # The summary has the number of review 5, which the engine has not seen, and no verdict while review 6 runs.
  ci_finds 5 2 2 "${CI_HEADS[0]}"
  jq '.comments[0].body |= sub("\\*\\*Verdict(.|\n)*"; "**Review running** at `1234567`")' "$STUB/pr.json" > "$STUB/pr.tmp" && mv -f "$STUB/pr.tmp" "$STUB/pr.json"
  has "$STUB/pr.json" "Review running"
  inputs '.[0].comments.nodes += [owner(2; "Go on.")]'; dispatch once; eventually started 2
  has <(dispatch status) "reviews=0 defects= "
  ci_finds 6 1 1 "${CI_HEADS[1]}"
  commit fixed; session_git push -q origin HEAD || fail "counted the reviews before the new input"
  has <(dispatch status) "reviews=1 defects=1 "
}
test_damaged_record_of_the_reviews_starts_again_after_a_new_input() {
  parked_with_inputs review-cap
  ci_finds 5 2 2 "${CI_HEADS[0]}"
  echo "no JSON" > "$T/d/state/ABC-1.ci-reviews"
  echo "no JSON" > "$T/d/state/ABC-1.reviews"
  # An earlier damaged record is kept too.
  echo "older" > "$T/d/state/ABC-1.ci-reviews.damaged"
  commit one; ! session_git push -q origin HEAD 2> "$T/err" || fail "the push was not refused"
  has "$T/err" "dispatch: refused to push, because the record of the reviews is damaged: $T/d/state/ABC-1.reviews or $T/d/state/ABC-1.ci-reviews. End with DISPATCH_RESULT: parked review-cap"
  inputs '.[0].comments.nodes += [owner(2; "Go on.")]'; dispatch once; eventually started 2
  eq "$(cat "$T/d/state/ABC-1.reviews.damaged" "$T/d/state/ABC-1.ci-reviews.damaged")" $'no JSON\nolder\nno JSON'
  has <(dispatch status) "reviews=0 defects= "
  session_git push -q origin HEAD || fail "refused a push after a new input"
}
test_defect_of_the_ci_that_is_back_after_a_clean_review_parks() {
  queue 1; dispatch once; eventually started 1
  ci_finds 1 1 1; commit one; session_git push -q origin HEAD || fail "refused the first fix"
  ci_finds 2 0 0; commit two; session_git push -q origin HEAD || fail "refused a push after a clean review"
  ci_finds 3 1 0 "" 1; commit three; refused_by_reviews "a DEFECT that was already reported is back"
}
test_review_of_the_ci_counts_before_the_local_ones_of_newer_heads() {
  queue 1; dispatch once; eventually started 1
  jq -nc --arg head "${CI_HEADS[0]}" '{time: 10, head: $head, defects: 0, findings: []}, {time: 20, head: "b", defects: 1, findings: []}' \
    > "$T/d/state/ABC-1.reviews"
  ci_finds 1 2 2; commit one; session_git push -q origin HEAD || fail "the count dropped from 2 to 1"
  has <(dispatch status) "reviews=3 defects=0,2,1 "
}
order_is() { # <DEFECT counts in the right order> <local reviews> <reviews of the CI>; each one is a jq filter
  jq -nc "def by(\$head; \$defects): {time: 10, head: \$head, defects: \$defects, findings: []}; $2" > "$T/x.reviews"
  jq -nc "def by(\$n; \$head; \$defects): {pr: 7, ci: \$n, time: 10, head: \$head, defects: \$defects, findings: []}; $3" > "$T/x.ci-reviews"
  eq "$2, $3: $("$ROOT/reviews.sh" "$T/x.reviews" status)" "$2, $3: reviews=$(echo "$1" | tr , '\n' | wc -l | tr -d ' ') defects=$1"
}
test_reviews_of_the_same_second_keep_their_order() {
  order_is 3,2,1 'by("a"; 3), by("b"; 1)' 'by(1; "a"; 2)'
  # Two reviews of the CI for one head, also if two pushes at once recorded them in the wrong order.
  order_is 4,3,2,1 'by("a"; 4), by("b"; 1)' 'by(1; "a"; 3), by(2; "a"; 2)'
  order_is 4,3,2,1 'by("a"; 4), by("b"; 1)' 'by(2; "a"; 2), by(1; "a"; 3)'
  # Two pushes at once can also both record the local review of one head.
  order_is 3,2,1 'by("a"; 3), by("a"; 3), by("b"; 1)' 'by(1; "a"; 2)'
}
test_review_of_the_ci_without_a_local_one_of_its_head_comes_last_in_its_second() {
  order_is 3,2,1 'by("a"; 3), by("b"; 2)' 'by(1; "c"; 1)'
}
test_reviews_with_another_form_of_the_time_keep_their_order() {
  order_is 3,2,1 'by("a"; 3), by("b"; 1) | del(.time)' 'by(1; "a"; 2)'
  # An older engine saved whole seconds.
  order_is 3,2,1 'by("a"; 3), (by("b"; 1) | .time = 10.5)' 'by(1; "a"; 2)'
  order_is 3,2,1 '(by("a"; 3) | .time = 10.25), (by("b"; 1) | .time = 10.5)' 'by(1; "a"; 2)'
}
test_reviews_are_saved_with_their_full_time() {
  local file
  reviewed_session
  finds; ci_finds 1 1 1; push_passes
  for file in reviews ci-reviews; do
    eq "$file: $(jq '.time > (.time | floor)' "$T/d/state/ABC-1.$file")" "$file: true"
  done
}
test_reviews_of_a_replaced_pull_request_count_from_one_again() {
  queue 1; dispatch once; eventually started 1
  jq -nc 'range(3) | {pr: 7, ci: (. + 1), time: ., head: "\(.)", defects: (9 - .), findings: []}' > "$T/d/state/ABC-1.ci-reviews"
  ci_finds 1 2 2; jq '.number = 8' "$STUB/pr.json" > "$STUB/pr.tmp" && mv -f "$STUB/pr.tmp" "$STUB/pr.json"
  commit one; session_git push -q origin HEAD || fail "the count dropped from 7 to 2"
  has <(dispatch status) "reviews=4 defects=9,8,7,2 "
  ci_finds 2 2 2; jq '.number = 8' "$STUB/pr.json" > "$STUB/pr.tmp" && mv -f "$STUB/pr.tmp" "$STUB/pr.json"
  commit two; refused_by_reviews "the DEFECT count did not drop, from 2 to 2"
  has <(dispatch status) "reviews=5 defects=9,8,7,2,2 "
}
test_review_of_the_ci_without_a_number_is_the_first() {
  queue 1; dispatch once; eventually started 1
  ci_finds 1 2 2
  jq '.comments[0].body |= gsub("<!-- claude-review-history[^\n]*\n"; "")' "$STUB/pr.json" > "$STUB/pr.tmp" && mv -f "$STUB/pr.tmp" "$STUB/pr.json"
  # GitHub answers for the reviews only after the session has ended.
  touch "$STUB/reviews-down"; finish 1 0 "DISPATCH_RESULT: ready 7 ${CI_HEADS[0]}"; dispatch once
  eq "$(state 1 status)" "done"
  rm "${STUB:?}/reviews-down"; dispatch once; eventually started 2
  has <(dispatch status) "reviews=1 defects=2 "
}
test_no_round_starts_before_the_reviews_are_read() {
  queue 1; dispatch once; eventually started 1
  ci_review 1 2 2; eventually started 2
  touch "$STUB/reviews-down"
  ci_review 2 2 2
  eq "$(state 1 status) $(state 1 reason)" "in_review could not read the reviews of PR #7"
  started 2 || fail "started a round without the last review"
  rm "${STUB:?}/reviews-down"; dispatch once
  parked_because "no fix round is left because the DEFECT count did not drop, from 2 to 2"
}
test_unreadable_record_of_the_reviews_parks_instead_of_a_round() {
  reported
  echo "no JSON" > "$T/d/state/ABC-1.reviews"
  checked "$FINDINGS | .threads = [found(\"DEFECT\")]" parked review-cap ""
  parked_because "no fix round is left because the engine could not read its reviews, see dispatch.log"
  started 1 || fail "started a round"
}
test_defect_without_a_place_has_none_in_the_reason() {
  jq -nc '{pr: 7, ci: (1, 2), time: 1, head: "a", defects: 1, findings: [{severity: "DEFECT", path: null, line: null, body: "text"}]}' > "$T/x.ci-reviews"
  eq "$("$ROOT/reviews.sh" "$T/x.reviews" stop)" "the DEFECT count did not drop, from 1 to 1"
  eq "$("$ROOT/reviews.sh" "$T/x.reviews" earlier | tail -n 1)" "- text"
}
test_local_reviews_and_those_of_the_ci_have_one_ceiling() {
  queue 1; dispatch once; eventually started 1
  jq -nc 'range(4) | {time: ., head: "\(.)", defects: (9 - .), findings: []}' > "$T/d/state/ABC-1.reviews"
  ci_review 1 1 1
  parked_because "no fix round is left because all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT"
  has <(dispatch status) "reviews=5 defects=9,8,7,6,1 "
}
test_push_after_reviews_of_the_ci_without_progress_is_refused() {
  queue 1; dispatch once; eventually started 1
  commit one; session_git push -q origin HEAD || fail "refused the first push"
  # Two pushes at once can both record a review.
  jq -nc '{pr: 7, ci: 1, time: 1, head: "a", defects: 2, findings: []} | ., .' > "$T/d/state/ABC-1.ci-reviews"
  commit again; session_git push -q origin HEAD || fail "counted a review twice"
  jq -nc '{pr: 7, ci: 1, time: 1, head: "a", defects: 1, findings: []}, {pr: 7, ci: 2, time: 2, head: "b", defects: 1, findings: []}' > "$T/d/state/ABC-1.ci-reviews"
  commit two; refused_by_reviews "the DEFECT count did not drop, from 1 to 1"
  finish 1 0 ""; dispatch once
  parked_because "a push was refused because the DEFECT count did not drop, from 1 to 1"
}
refused_by_reviews() { # <why>
  ! session_git push -q origin HEAD 2> "$T/err" || fail "the push was not refused"
  has "$T/err" "dispatch: refused to push, because $1"
}
test_ci_cap_alone_parks_instead_of_a_round() {
  webhook
  over_ci_cap
  finish 1; dispatch once # it went on with the head that it had pushed
  checked '.isDraft = false | .checks[0].status = "QUEUED"' in_review "checks are still running" ""
  checked "$FINDINGS | .isDraft = false | .threads = [found(\"DEFECT\")]" parked review-cap "7 draft=true"
  eq "$(state 1 round)" ""
  parked_once "no fix round is left because of CI_CAP=1: DEFECT at a.sh:5"
}
test_ci_cap_parks_instead_of_a_conflict_round() {
  webhook
  config CI_CAP=1
  reported
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  echo "$SHA" > "$T/d/push-guard/ABC-1/pushes"
  checked "$CONFLICT | .isDraft = false" parked review-cap "7 draft=true"
  parked_once "PR #7 has merge conflicts, and no round is left because of CI_CAP=1"
}
test_conflict_comes_before_the_edge_cases() {
  reported
  checked "$CONFLICT | .bodyHTML = \"\"" running "" ""
  has "$T/d/dispatch.log" "ABC-1: conflict round 1: PR #7 has merge conflicts"
}
test_ci_cap_parks_a_conflict_without_edge_cases() {
  webhook
  config CI_CAP=1
  reported
  echo "$SHA" > "$T/d/push-guard/ABC-1/pushes"
  checked "$CONFLICT | .bodyHTML = \"\"" parked review-cap ""
  parked_once "PR #7 has merge conflicts, and no round is left because of CI_CAP=1"
}
test_conflict_round_is_no_way_around_the_review_cap() {
  local other="${SHA%7}8"
  webhook
  reported
  used_reviews
  checked "$FINDINGS | $CONFLICT | .threads = [found(\"DEFECT\")] | .headRefOid = \"$other\"" in_review \
    "the head is $other, not the reported $SHA" ""
  # GitHub may start no checks while there is a conflict, and the findings count all the same.
  checked "$FINDINGS | $CONFLICT | .isDraft = false | .checks = [] | .threads = [found(\"DEFECT\")]" parked review-cap "7 draft=true"
  parked_once "PR #7 has merge conflicts, and no round is left because all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT"
}
test_conflict_without_a_blocking_finding_needs_no_fix_round() {
  reported
  used_reviews 4
  checked "$FINDINGS | $CONFLICT | .threads = [found(\"NIT\")]" running "" ""
  has "$T/d/dispatch.log" "ABC-1: conflict round 1: PR #7 has merge conflicts"
  eventually started 2; commit merged; session_git push -q origin HEAD || fail "refused the push of the round"
}
test_conflict_round_whose_push_would_be_refused_does_not_start() {
  webhook
  reported
  used_reviews
  checked "$FINDINGS | $CONFLICT | .threads = [found(\"NIT\")]" parked review-cap ""
  parked_once "PR #7 has merge conflicts, and no round is left because all 5 reviews are used (REVIEW_CAP), and the last one found a DEFECT"
  ! session_git push -q origin HEAD 2> "$T/err" || fail "the push was not refused"
}
test_project_hook_that_refuses_uses_no_push() {
  config CI_CAP=1
  printf '#!/bin/sh\n[ ! -e "%s/deny" ]\n' "$T" > "$T/repo/.git/hooks/pre-push"; chmod +x "$T/repo/.git/hooks/pre-push"
  queue 1
  dispatch once; eventually started 1
  touch "$T/deny"; commit one
  ! session_git push -q origin HEAD 2> /dev/null || fail "ignored the project's hook"
  rm "$T/deny"; commit two
  session_git push -q origin HEAD || fail "counted a push that the project refused"
}
run_review() ( # [interrogate]; as the session of ABC-1 does it
  while IFS= read -r line; do export "${line?}"; done < "$STUB/calls/ABC-1/git-env"
  cd "$T/wt/abc-1" && ANTHROPIC_API_KEY=x "$BASH" "$ROOT/self-review.sh" "$@" > "$T/out" 2> "$T/err"
)
self_review() { # <exit code> [interrogate]
  run_review "${@:2}"
  eq "$? $(cat "$T/err")" "$1 $(cat "$T/err")"
}
self_finds() { printf 'a.sh:1 **%s** It is wrong.\n\nSELF_REVIEW: %s\n' "$1" "$2" > "$STUB/self-review"; }
change() { # <file>; a commit that changes it
  mkdir -p "$(dirname "$T/wt/abc-1/$1")"
  echo x >> "$T/wt/abc-1/$1"; git -C "$T/wt/abc-1" add "$1"; commit "$1"
}
self_reviews() { grep -c . "$STUB/self-reviews" 2> /dev/null; }
refused_self_review() { # <reason> [interrogate]; it is logged, and starts no review
  local before
  before="$(self_reviews)"
  self_review 3 "${@:2}"
  has "$T/err" "dispatch: refused a self-review: $1"
  has "$T/d/dispatch.log" "ABC-1: refused a self-review (${2:-review}): $1"
  eq "$(self_reviews)" "$before"
}
self_review_session() { queue 1; dispatch once; eventually started 1; change a.sh; }
test_first_self_review_always_runs() {
  config "REVIEW_CONTRACT=docs/rules.md" "$ALL_LABELS"
  self_review_session
  self_finds NIT clean; self_review 0
  has "$T/out" "a.sh:1 **NIT**"
  has "$STUB/self-reviews" "-p --model opus --permission-mode default"
  has "$STUB/self-review-prompt" 'Review the whole diff "git diff origin/main...HEAD"'
  has "$STUB/self-review-prompt" "Follow docs/rules.md if"
  has "$STUB/self-review-prompt" "DEFECT, NEEDS JUSTIFICATION. A preference" # a NIT does not block here in any project
  ! grep -q ANTHROPIC "$STUB/self-review-env" || fail "API billing reached the review"
  # The next push gets a first review again, also if nothing blocked before the last one.
  session_git push -q origin HEAD; change b.sh
  self_review 0
  eq "$(self_reviews)" 2
}
test_second_self_review_needs_a_blocking_finding_and_a_changed_diff() {
  self_review_session
  self_finds DEFECT blocking; self_review 0
  refused_self_review "the diff has not changed since the first one"
  commit "no change of the diff"
  refused_self_review "the diff has not changed since the first one"
  change a.sh; self_finds NIT clean; self_review 0
  # Never a third one, whatever the second one found. A dry run is no push.
  change a.sh
  session_git push -q --dry-run origin HEAD
  refused_self_review "there were two before this push already"
  eq "$(self_reviews)" 2
}
test_third_self_review_is_refused_after_two_that_block() {
  config 'HIGH_RISK_PATHS="x/**\na.sh"'
  self_review_session
  self_finds DEFECT blocking; self_review 0 interrogate
  change a.sh; self_review 0
  change a.sh
  refused_self_review "there were two before this push already"
  refused_self_review "there were two before this push already" interrogate
}
test_nits_start_no_second_self_review() {
  self_review_session
  self_finds NIT clean; self_review 0
  change a.sh
  refused_self_review "the first one before this push found nothing that blocks"
}
test_interrogate_needs_a_high_risk_diff() {
  self_review_session
  self_finds DEFECT blocking
  refused_self_review "the diff is not high-risk" interrogate
  change src/auth/login.sh; self_review 0 interrogate
  eq "$(head -n 1 "$STUB/self-review-prompt")" /interrogate
  has "$STUB/self-reviews" "--permission-mode bypassPermissions"
  # It counts as one review.
  refused_self_review "the diff has not changed since the first one"
  change a.sh; self_review 0
  change a.sh; refused_self_review "there were two before this push already"
}
test_build_in_a_self_review_uses_the_lock_of_the_project() {
  local limit
  config "BUILD_LOCK='$T/build.lock'" "HIGH_RISK_PATHS=a.sh"
  self_review_session
  echo "echo \"built under \$BUILD_LOCK\" > '$T/built'" > "$STUB/self-review-build"
  self_finds NIT clean
  # The lock of the review would never be free, so do not wait for it without a limit.
  (BUILD_LOCK="$T/build.lock" self_review 0 interrogate) & limit="$!"
  eventually gone "$limit"
  eq "$(cat "$T/built" 2> /dev/null)" "built under $T/build.lock"
}
test_prompt_offers_interrogate_by_default() {
  queue 1; dispatch once; eventually started 1
  has "$STUB/calls/ABC-1/stdin" 'you can run "$DISPATCH_ENGINE/self-review.sh" interrogate in the background'
}
test_empty_high_risk_paths_turn_interrogate_off() {
  config "HIGH_RISK_PATHS=''"
  self_review_session
  ! grep -qF 'self-review.sh" interrogate' "$STUB/calls/ABC-1/stdin" || fail "offers a review that is always refused"
  change src/auth/login.sh
  refused_self_review "the diff is not high-risk" interrogate
}
test_failed_self_review_does_not_count() {
  self_review_session
  self_review 1 # the stub has no answer
  echo "I could not finish." > "$STUB/self-review"; self_review 1
  has "$T/err" "it reported no result"
  has "$T/out" "I could not finish." # it may still have findings
  echo y >> "$T/wt/abc-1/a.sh"; self_finds DEFECT blocking; self_review 1
  has "$T/err" "commit your changes first"
  git -C "$T/wt/abc-1" checkout -q a.sh; self_review 0
  eq "$(wc -l < "$T/d/push-guard/ABC-1/self-reviews" | tr -d ' ')" 1
}
test_self_review_ends_with_all_its_processes_at_the_time_limit() {
  config "HIGH_RISK_PATHS=a.sh"
  self_review_session
  self_finds NIT clean
  printf '%s\n' "echo \$\$ > '$T/build-pid'" "sleep 60; :" > "$STUB/self-review-build"
  echo 2 > "$STUB/limit"; self_review 1 interrogate
  has "$T/err" "claude ended with exit code 124"
  eventually gone "$(cat "$T/build-pid")"
  [ ! -e "$T/d/push-guard/ABC-1/self-reviews" ] || fail "counted a review without a result"
}
test_self_review_needs_the_settings_of_the_engine() {
  ! DISPATCH_PUSH_GUARD="$T" "$BASH" "$ROOT/self-review.sh" 2> "$T/err" || fail "ran without settings"
  has "$T/err" "Restart the dispatcher"
}
test_two_self_reviews_at_once_are_not_both_the_first() {
  self_review_session
  self_finds NIT clean
  run_review & run_review &
  wait
  eq "$(self_reviews)" 1
  has "$T/d/dispatch.log" "ABC-1: refused a self-review (review): the first one before this push found nothing that blocks"
}
test_self_reviews_are_refused_with_the_local_review() {
  local refusal why="every push runs the local review already"
  reviewed_session
  has "$STUB/calls/ABC-1/stdin" "Do not review the diff in any other way"
  ! grep -qF self-review.sh "$STUB/calls/ABC-1/stdin" || fail "offers a review that is always refused"
  self_finds DEFECT blocking; finds DEFECT
  # Each kind is tried before the first push and after each refused one, always with a new high-risk diff.
  for refusal in "fewer than 1" "parked review-cap" "parked review-cap"; do
    change src/auth/login.sh
    refused_self_review "$why" interrogate
    refused_self_review "$why"
    push_refused "$refusal"
  done
  eq "$(reviews) $(self_reviews)" "2 "
}
test_nits_alone_are_closed_without_a_round() {
  local nits='.threads = [found("NIT"), (found("NIT") | .last.nodes[0] = by("owner"; "🤖 dispatch: No change: it is the style here.")), (found("NIT") | .isResolved = true)] | .comments = [outside]'
  reported
  touch "$STUB/answer-down"
  checked "$FINDINGS | $nits | .mergeable = \"UNKNOWN\"" in_review "GitHub has not checked PR #7 for merge conflicts yet" ""
  ! grep -qF "close a NIT" "$T/d/dispatch.log" || fail "closed a NIT although the pull request is not ready"
  # Even a NIT that cannot be closed blocks nothing.
  checked "$FINDINGS | $nits" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  has "$T/d/dispatch.log" "ABC-1: could not close a NIT of PR #7; will retry"
  rm "${STUB:?}/answer-down"
  dispatch once; dispatch once
  eq "$(state 1 status) $(state 1 reason)" "ready_to_merge PR #7 is ready to merge at $SHA"
  # Each thread is closed once, and only the one without an answer gets one.
  eq "$(cat "$STUB/answers")" "T0 reply=true
T1 reply=false"
  eq "$(jq -c '[.threads[].isResolved]' "$STUB/pr.json")" "[true,true,true]"
  # The thread in which a person has the last word is not for the engine to close.
  checked "$FINDINGS | .isDraft = false | .threads = [thread(review(\"**NIT** No.\"); by(\"person\"; \"Please do.\"))]" in_review "unresolved review threads: 1" "7 draft=true"
  checked "$FINDINGS | .threads = [thread(review(\"**NIT** No.\"); by(\"owner\"; \"I will look.\"))]" in_review "unresolved review threads: 1" ""
  eq "$(wc -l < "$STUB/answers" | tr -d ' ')" 2
  # It is no round, so it does not count as one.
  eq "$(state 1 round)" ""
  started 1 || fail "started a session for a NIT"
  eq "$(origin_ref "$(state 1 branch)")" ""
}
test_every_finding_is_logged_once() {
  local n
  reported
  for n in 1 2; do
    pr "$FINDINGS | .threads = [found(\"DEFECT\") | .isResolved = true] + [review(\"**NIT** [naming] It is unclear.\") | thread(.; .)] | .comments = [outside]"
    dispatch once
  done
  checked "$FINDINGS | .state = \"MERGED\" | .comments = [outside | .url += \"3\"]" merged "PR #7 is merged" ""
  eq "$(cat "$T/d/findings.jsonl")" '{"ticket":"ABC-1","pr":7,"severity":"DEFECT","category":"","at":"a.sh:5","url":"https://r/0"}
{"ticket":"ABC-1","pr":7,"severity":"NIT","category":"naming","at":"a.sh:5","url":"https://r/1"}
{"ticket":"ABC-1","pr":7,"severity":"NIT","category":"docs","at":"b c.sh:9","url":"https://github.com/o/r/pull/7#issuecomment-12"}
{"ticket":"ABC-1","pr":7,"severity":"NIT","category":"docs","at":"b c.sh:9","url":"https://github.com/o/r/pull/7#issuecomment-123"}'
}
test_other_threads_and_comments_are_not_findings() {
  reported
  pass() { checked "$FINDINGS | $1" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"; }
  # The reply that addresses a finding does not address the thread of a person.
  checked "$FINDINGS | .threads = [thread(by(\"person\"; \"**DEFECT** No.\"); by(\"owner\"; \"$FIXED\"))]" in_review "unresolved review threads: 1" ""
  checked "$FINDINGS | .threads = [found(\"Note\")]" in_review "unresolved review threads: 1" ""
  pass '.comments = [comment(2; by("person"; "`a.sh:1` **DEFECT** No.")), comment(3; review("A **DEFECT** in the text.")), comment(4; by(null; "x") | .author = null)]'
}
test_unreadable_findings_do_not_pass() {
  local lost="the AI review counts findings, but the engine finds none in its comments"
  reported
  checked "$FINDINGS | .comments = [counts(1)]" in_review "$lost" ""
  checked "$FINDINGS | .isDraft = false | .comments = [counts(1)]" in_review "$lost" ""
  checked "$FINDINGS | .comment_total = 101" in_review "more than 100 comments or reviews, which the engine cannot read" ""
  # A NIT that it can read does not make up for a defect that it cannot.
  checked "$FINDINGS | .comments = [counts(1), outside]" in_review "$lost" ""
  checked "$FINDINGS | .comments = [counts(1)] | .threads = [found(\"DEFECT\") | .isResolved = true]" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  checked "$FINDINGS | .comments = [counts(0)]" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
}
test_finding_labels_are_configurable() {
  config 'FINDING_LABELS="Bug (sure)\nNIT"'
  reported; round_done
  checked "$FINDINGS | .threads = [found(\"Bug (sure)\"), found(\"NIT\")]" in_review \
    "$LEFT Bug (sure) at a.sh:5, NIT at a.sh:5" ""
  checked "$FINDINGS | .threads = [found(\"DEFECT\")]" in_review "unresolved review threads: 1" ""
  checked "$FINDINGS | .comments = [outside | .body |= sub(\"NIT\"; \"DEFECT\")]" in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
}
test_findings_gate_of_the_project() {
  local pass parent child
  printf '#!/bin/sh\necho "$@" > "%s/asked"\nenv > "%s/gate-env"\necho finding\nexit "$(cat "%s/gate-exit")"\n' "$T" "$T" "$T" > "$T/gate"
  export ANTHROPIC_API_KEY=x
  chmod +x "$T/gate"
  config "FINDINGS_GATE='$T/gate'"
  reported
  echo 1 > "$T/gate-exit"
  checked . in_review "the findings gate reports open findings" ""
  eq "$(cat "$T/asked") $(cat "$T/d/logs/ABC-1.findings")" "ABC-1 7 $SHA finding"
  ! grep '^ANTHROPIC_' "$T/gate-env" || fail "billing variable reached the gate"
  checked '.isDraft = false' in_review "the findings gate reports open findings" "7 draft=true"
  echo 2 > "$T/gate-exit"
  checked '.isDraft = false' in_review "the findings gate gave no answer" ""
  echo 0 > "$T/gate-exit"
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  # Neither a gate that cannot start nor one that hangs passes.
  printf '#!/nonexistent\n' > "$T/gate"
  checked . in_review "the findings gate gave no answer" ""
  printf '#!/bin/sh\nsleep 20 &\necho "$!" > "%s/child"\nwait\n' "$T" > "$T/gate"; echo 1 > "$STUB/limit"
  checked . in_review "the findings gate gave no answer" ""
  eventually gone "$(cat "$T/child")"
  # The same if the gate is interrupted, for example with Ctrl-C.
  rm "${STUB:?}/limit" "$T/child"
  printf '#!/bin/sh\nsleep 20 &\necho "$PPID $!" > "%s/child"\nwait\n' "$T" > "$T/gate"
  dispatch once & pass="$!"
  eventually test -s "$T/child"
  read -r parent child < "$T/child"
  kill -INT "$parent"; wait "$pass"
  eventually gone "$child"
  eq "$(state 1 reason)" "the findings gate gave no answer"
}
test_failed_change_is_tried_again_without_an_event() {
  webhook
  reported
  touch "$STUB/flip-down"
  checked . in_review "could not mark PR #7 ready" ""
  has "$T/d/dispatch.log" "ABC-1: could not change PR #7 to ready at $SHA: the ready check passed"
  checked '.isDraft = false | .threads = [false]' in_review "unresolved review threads: 1" ""
  has "$T/d/dispatch.log" "ABC-1: could not change PR #7 to draft at $SHA: unresolved review threads: 1"
  eq "$(sent)" ""
  rm "${STUB:?}/flip-down"
  dispatch once
  eq "$(cat "$STUB/flips")" "7 draft=true"
  checked . in_review "PR #7 is marked ready, not confirmed yet" "7 draft=false"
  dispatch once
  eq "$(state 1 status) $(sent)" "ready_to_merge ready "
}
test_merge_closes_the_ticket() {
  webhook
  config MAX_JOBS=2
  reported
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
  checked '.state = "MERGED"' merged "PR #7 is merged" ""
  dispatch once
  eq "$(sent)" "ready merged "
  echo 1 >> "$T/d/queue.txt"; dispatch once
  started 1 || fail "launched a merged ticket"
  dispatch cleanup 1
  # Also without the ready check, and in each status that has a pull request.
  queue 1; dispatch once; eventually started 2; finish 1; dispatch once
  checked '.state = "MERGED" | .checks = []' merged "PR #7 is merged" ""
  dispatch cleanup 1
  queue 1; dispatch once; eventually started 3; finish 1; dispatch once
  checked '.checks = []' in_review "no check has run at the head" ""
  dispatch cleanup 1
  queue 1; dispatch once; eventually started 4; finish 1; dispatch once
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
  dispatch cleanup 1
  eq "$(sent)" "ready merged "
}
test_merge_closes_a_ticket_without_a_reported_pull_request() {
  local n
  webhook
  config MAX_JOBS=4
  queue 1 2 3 4
  dispatch once; eventually started 4
  dispatch hold 3
  finish 1 0 "DISPATCH_RESULT: parked awaiting-human"; finish 2 0 "DISPATCH_RESULT: stuck x"; finish 3 0 ""; finish 4
  dispatch once
  eq "$(for n in 1 2 3 4; do state "$n" status; done | tr '\n' ' ')" "parked stuck waiting done "
  # An older engine set "done" for a merged pull request that no session had reported.
  sed 's/^result=.*/result=/' "$T/d/state/ABC-4.state" > "$T/state"; cp -f "$T/state" "$T/d/state/ABC-4.state"
  printf '%s\n' 'reason=the pull request for dispatch/abc-5-x is merged' 'status=done' > "$T/d/state/ABC-5.state"
  echo '[{"number":7,"state":"MERGED"}]' > "$STUB/prs.json"
  dispatch once
  eq "$(for n in 1 2 3 4 5; do state "$n" status; done | tr '\n' ' ')" "merged merged merged merged merged "
  eq "$(sent)" "parked stuck merged merged merged merged merged "
}
test_pull_request_of_a_fork_does_not_count() {
  queue 1
  dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: parked awaiting-human"; dispatch once
  echo '[{"number":8,"state":"MERGED","isCrossRepository":true}]' > "$STUB/prs.json"
  dispatch once
  eq "$(state 1 status)" parked
  echo '[{"number":8,"state":"OPEN","isCrossRepository":true},{"number":7,"state":"MERGED","isCrossRepository":false}]' > "$STUB/prs.json"
  dispatch once
  eq "$(state 1 status) $(state 1 reason)" "merged PR #7 is merged"
}
open_pr() { # an open pull request that is ready for review
  jq -n --arg sha "$SHA" '[{number: 7, state: "OPEN", isDraft: false, headRefOid: $sha},
    {number: 8, state: "OPEN", isDraft: false, isCrossRepository: true, headRefOid: $sha}]' > "$STUB/prs.json"
}
test_pull_request_is_a_draft_before_a_resume_is_queued() {
  queue 1
  dispatch once; eventually started 1
  dispatch hold 1
  open_pr
  finish 1 0 ""; dispatch once
  eq "$(state 1 status) $(cat "$STUB/flips")" "waiting 7 draft=true"
  has "$T/d/dispatch.log" "ABC-1: PR #7 -> draft at $SHA: a resume is queued: exit code 0"
}
test_failed_draft_of_a_held_ticket_is_tried_again() {
  queue 1
  dispatch once; eventually started 1
  dispatch hold 1
  open_pr; touch "$STUB/flip-down"
  finish 1 0 ""; dispatch once
  [ ! -e "$STUB/flips" ] || fail "changed the pull request"
  rm "${STUB:?}/flip-down"; dispatch once
  eq "$(state 1 status) $(cat "$STUB/flips")" "waiting 7 draft=true"
}
test_session_does_not_start_before_the_pull_request_is_a_draft() {
  config MAX_JOBS=2 MAX_RESUMES=1
  queue 1
  dispatch once; eventually started 1
  open_pr; touch "$STUB/flip-down"
  finish 1 0 ""; dispatch once
  eq "$(state 1 status)" waiting
  started 1 || fail "resumed while the pull request was ready for review"
  has "$T/d/dispatch.log" "ABC-1: could not change PR #7 to draft"
  eq "$(state 1 reason)" "could not make its pull request a draft; see dispatch.log"
  rm "${STUB:?}/flip-down"
  dispatch once; eventually started 2
  eq "$(cat "$STUB/flips")" "7 draft=true"
  # The same for a retry from the queue. Only this ticket waits, and it stays in the queue.
  finish 1 0 ""; dispatch once
  eq "$(state 1 status)" stuck
  open_pr; touch "$STUB/flip-down"
  echo 1 >> "$T/d/queue.txt"; dispatch once
  eq "$(state 1 status) $(cat "$T/d/queue.txt")" "stuck 1"
  rm "${STUB:?}/flip-down"
  dispatch once; eventually started 3
  eq "$(wc -l < "$STUB/flips" | tr -d ' ')" 2
}
test_retry_after_a_restart_makes_a_draft_first() {
  local loop
  queue 1
  dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: stuck x"; dispatch once
  open_pr
  start_loop; eventually started 2; stop_loop
  has "$T/d/dispatch.log" "ABC-1: PR #7 -> draft at $SHA: a retry is queued"
}
test_sessions_are_told_to_open_a_draft() {
  queue 1
  dispatch once; eventually started 1
  has "$STUB/calls/ABC-1/stdin" "gh pr create --draft"
  has "$STUB/calls/ABC-1/stdin" '- "🤖 dispatch: Fixed in <commit sha>:"'
  has "$STUB/calls/ABC-1/stdin" "put all fixes into one push"
  ! grep -qF "Deferred to" "$STUB/calls/ABC-1/stdin" || fail "offers to defer a NIT"
  config DEFER_NITS=1 "$ALL_LABELS" MAX_JOBS=2
  queue 2
  dispatch once; eventually started 2
  has "$STUB/calls/ABC-2/stdin" '- "🤖 dispatch: Deferred to <ticket>: <reason>"'
  has "$STUB/calls/ABC-2/stdin" "These findings block: DEFECT, NEEDS JUSTIFICATION, NIT. "
}
test_webhook_is_signed_and_private() {
  local body config signed
  # From the environment, and exported, as a service manager would set them.
  export DISPATCH_WEBHOOK_URL=https://hooks.example/private-path DISPATCH_WEBHOOK_SECRET="hook secret"
  queue 1
  dispatch once; eventually started 1
  finish 1 0 "DISPATCH_RESULT: stuck \"quoted\" ghp_abc123"; dispatch once
  eq "$(sent '"\(.event) \(.ticket) \(.note)"')" 'stuck ABC-1 "quoted" [redacted] '
  [ "$(sent .time)" -gt 1700000000 ] || fail "no time"
  body="$(cat "$STUB/webhook/0.body")" config="$STUB/webhook/0.config"
  has "$config" 'url = "https://hooks.example/private-path"'
  signed="$(sed -n 's/.*Signature: t=\([0-9]*\),v1=.*/\1/p' "$config").$body"
  # openssl as a second implementation
  has "$config" ",v1=$(printf '%s' "$signed" | openssl dgst -sha256 -hmac "hook secret" | sed 's/.* //')\""
  webhook; dispatch status > "$T/out" 2>&1
  ! grep -rlF -e "hook secret" -e hooks.example -e private-path "$T/d" "$T/out" "$STUB/curl-args" || fail "leaked the URL or the secret"
  ! grep DISPATCH_WEBHOOK "$STUB/calls/ABC-1/env" "$STUB/asked-env" "$STUB/curl-env" || fail "passed on the URL or the secret"
}
test_event_is_kept_until_it_is_accepted() {
  webhook
  echo 1 > "$T/d/queue.txt"
  echo 500 0.1 > "$STUB/webhook-code"; dispatch once
  has "$T/d/dispatch.log" "was not accepted, HTTP 500; will retry"
  # One that is always refused does not hold up the next.
  echo 2 > "$T/d/queue.txt"; dispatch once
  eq "$(sent .ticket)" "ABC-1 ABC-1 ABC-2 "
  rm "${STUB:?}/webhook-code"; echo 0.000000 > "$STUB/webhook-fails"; dispatch once
  has "$T/d/dispatch.log" "was not accepted, HTTP 000; will retry"
  rm "${STUB:?}/webhook-fails"; dispatch once; dispatch once
  eq "$(sent .id | tr ' ' '\n' | grep . | sort | uniq -c | awk '{ print $1 }' | tr '\n' ' ')" "4 2 "
  ! grep -rqF hooks.example "$T/d" || fail "logged the host"
  # The same problem again is a new event.
  echo 1 > "$T/d/queue.txt"; dispatch once
  eq "$(sent .ticket | wc -w | tr -d ' ')" 7
}
test_event_that_may_have_arrived_is_not_sent_again() {
  webhook
  echo 1 > "$T/d/queue.txt"
  echo 0.05 > "$STUB/webhook-fails"; dispatch once
  has "$T/d/dispatch.log" "not sent again, because it may have arrived"
  rm "${STUB:?}/webhook-fails"; dispatch once
  eq "$(sent)" "stuck "
  # Ctrl-C can end curl while it waits for the answer.
  echo 2 > "$T/d/queue.txt"
  touch "$STUB/webhook-killed"; dispatch once
  rm "${STUB:?}/webhook-killed"; dispatch once
  eq "$(sent .ticket)" "ABC-1 ABC-2 "
}
test_status_waits_until_its_event_is_saved() {
  webhook
  reported
  mkdir "$T/d/events/ABC-1-ready-7-$SHA.tmp" "$T/d/events/ABC-1-merged-7.tmp"
  checked '.isDraft = false' in_review "PR #7 is ready to merge at $SHA" ""
  has "$T/d/dispatch.log" "ABC-1: could not save the event ready"
  rmdir "$T/d/events/ABC-1-ready-7-$SHA.tmp"; dispatch once
  eq "$(state 1 status) $(sent)" "ready_to_merge ready "
  checked '.state = "MERGED"' ready_to_merge "PR #7 is merged" ""
  rmdir "$T/d/events/ABC-1-merged-7.tmp"; dispatch once
  eq "$(state 1 status) $(sent)" "merged ready merged "
  # Also for a merge that an older engine recorded only in the reason.
  printf '%s\n' 'reason=the pull request for dispatch/abc-5-x is merged' 'status=done' > "$T/d/state/ABC-5.state"
  echo '[{"number":9,"state":"MERGED"}]' > "$STUB/prs.json"
  mkdir "$T/d/events/ABC-5-merged-9.tmp"; dispatch once
  eq "$(state 5 status)" "done"
  rmdir "$T/d/events/ABC-5-merged-9.tmp"; dispatch once
  eq "$(state 5 status) $(sent .pr)" "merged 7 7 9 "
}
test_outdated_ready_event_is_not_sent() {
  webhook
  reported
  echo 500 0.1 > "$STUB/webhook-code"
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
  rm "${STUB:?}/webhook-code" "${STUB:?}"/webhook/*
  checked '.isDraft = false | .threads = [false]' in_review "unresolved review threads: 1" "7 draft=true"
  eq "$(sent)" ""
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
  eq "$(sent)" "ready "
}
test_cleanup_withdraws_a_ready_event() {
  webhook
  reported
  echo 500 0.1 > "$STUB/webhook-code"
  checked '.isDraft = false' ready_to_merge "PR #7 is ready to merge at $SHA" ""
  rm "${STUB:?}/webhook-code" "${STUB:?}"/webhook/*
  dispatch cleanup 1; dispatch once
  eq "$(sent)" ""
}
test_merge_of_another_pull_request_of_the_branch_counts() {
  local filter
  config MAX_JOBS=9
  for filter in '.state = "CLOSED"' '.headRefName = "other"' unreadable; do
    rm -f "${STUB:?}/prs.json" "${STUB:?}/pr.json" "${STUB:?}/order"
    reported
    [ "$filter" = unreadable ] || pr "$filter"
    dispatch once
    [ "$(state 1 status)" != merged ] || fail "$filter: merged without a merge"
    echo '[{"number":9,"state":"MERGED"},{"number":7,"state":"CLOSED"}]' > "$STUB/prs.json"
    dispatch once
    eq "$filter: $(state 1 status) $(state 1 reason)" "$filter: merged PR #9 is merged"
    dispatch cleanup 1
  done
}
test_no_webhook_without_a_setting() {
  echo 1 > "$T/d/queue.txt"
  dispatch once
  eq "$(state 1 status) $(ls "$T/d/events")" "stuck "
  [ ! -e "$STUB/curl-args" ] || fail "called curl"
}
test_config_of_checks_and_webhook_is_validated() {
  local url
  cp "$T/config.sh" "$T/plain.sh"; cp "$T/machine.sh" "$T/plain-machine.sh"
  refuses() { # <message> <line...>
    cp -f "$T/plain.sh" "$T/config.sh"; cp -f "$T/plain-machine.sh" "$T/machine.sh"; config "${@:2}"
    ! dispatch once 2> "$T/err" || fail "accepted ${*:2}"
    has "$T/err" "$1"
    ! grep -qF private "$T/err" || fail "printed a private value"
  }
  refuses "FINDINGS_GATE must be an absolute path" FINDINGS_GATE=gate
  refuses "LOCAL_REVIEW must be the path of a workflow in the repository" LOCAL_REVIEW=/review.yml
  refuses "DEFER_NITS must be 1 or empty" DEFER_NITS=yes
  refuses "RULE_AFTER_NITS must be a number" RULE_AFTER_NITS=many
  refuses "RULE_AFTER_DEFECTS must be a number" RULE_AFTER_DEFECTS=02
  refuses "FINDINGS_GATE is not executable" "FINDINGS_GATE='$T/config.sh'"
  refuses "DISPATCH_WEBHOOK_SECRET must be" DISPATCH_WEBHOOK_URL=https://private.example
  refuses "DISPATCH_WEBHOOK_URL must be" DISPATCH_WEBHOOK_SECRET=private
  for url in http://private.example "'https://private.example/ x'" "'https://private.example/\"x'" "'https://private.example/\\x'"; do
    refuses "DISPATCH_WEBHOOK_URL must be" DISPATCH_WEBHOOK_SECRET=x "DISPATCH_WEBHOOK_URL=$url"
  done
  refuses "DISPATCH_WEBHOOK_SECRET must be" DISPATCH_WEBHOOK_URL=https://private.example 'DISPATCH_WEBHOOK_SECRET="private\nx"'
  # The other commands work in a shell without the secret.
  dispatch status > /dev/null || fail "status needs the webhook"
}

# ---------- rules against recurring findings ----------
found() { # <severity> <category> <pr...>; the engine has logged such a finding in each of these pull requests
  local pr
  touch "$T/d/findings.jsonl"
  for pr in "${@:3}"; do
    printf '{"ticket":"ABC-9","pr":%s,"severity":"%s","category":"%s","at":"a.sh:5","url":"https://r/old%s"}\n' "$pr" "$1" "$2" \
      "$(wc -l < "$T/d/findings.jsonl" | tr -d ' ')" >> "$T/d/findings.jsonl"
  done
}
filed() { # <title...>; one pass has left exactly these tickets in Linear since the start
  dispatch once
  eq "$(jq -r '.title | sub(".*: "; "")' "$STUB/created" 2>/dev/null | tr '\n' ' ')" "${*:+$* }"
}
linear_on() { # also holds the tickets that Linear creates, so that they stay in the queue
  local n
  export LINEAR_API_KEY=lin_secret
  mkdir -p "$T/d/state"
  for n in 101 102 103; do : > "$T/d/state/ABC-$n.held"; done
}
test_recurring_findings_become_one_ticket() {
  local ticket="$T/d/tickets/ABC-101.md"
  linear_on
  reported
  found DEFECT naming 5 5
  filed
  # The second pull request is the one that the engine reads in this pass.
  pr "$FINDINGS | .threads = [review(\"**DEFECT** [naming] It is wrong.\") | thread(.; .)]"
  filed naming; filed naming
  eq "$(jq -c '[.teamId, .priority]' "$STUB/created") $(cat "$T/d/queue.txt")" '["team-uuid",1] ABC-101'
  eq "$(head -n 1 "$ticket")" "Make the build fail on recurring review findings: naming"
  has "$ticket" "lint,
formatter, test or harness rule"
  eq "$(grep '^- ' "$ticket")" "- DEFECT in [PR #5](https://github.com/example-owner/example-repo/pull/5): https://r/old0
- DEFECT in [PR #5](https://github.com/example-owner/example-repo/pull/5): https://r/old1
- DEFECT in [PR #7](https://github.com/example-owner/example-repo/pull/7): https://r/0"
  eq "$(jq -r .description "$STUB/created")" "$(tail -n +3 "$ticket")"
  ! grep -rqF lin_secret "$T/d" "$STUB/curl-args" || fail "the key was logged or passed as an argument"
}
test_linear_gets_every_request_with_its_variables() {
  # One pass sends each request of the engine once: the state of a blocker, the move of an issue, a rule ticket, and the
  # ready issues with what blocks them.
  linear_on
  board '{n: 2}'; config PULL_LABEL=ready
  blocked_ticket; echo completed > "$STUB/linear/ABC-12"; echo unstarted > "$STUB/linear/ABC-1"
  found DEFECT naming 5 6
  filed naming; eventually started 1
  eq "$(cat "$STUB/requests"/linear.* | jq -c '.variables | if .input then .input |= (.title |= length > 0 | .description |= length > 0) else . end' | LC_ALL=C sort)" \
    "$(sed 's/ .*//' "$STUB/issues" | jq -cR '{id: "ABC-1", state: "progress-uuid"}, {id: "ABC-1"}, {id: ., team: "ABC"},
      {input: {id: ., teamId: "team-uuid", priority: 1, title: true, description: true}}, null,
      {team: "ABC", state: "Todo", label: "ready", after: null}, {id: "ABC-2"}' | LC_ALL=C sort)"
  # A new request must be added here, so that a parser reads it.
  eq "$(grep -cE '\(linear ' "$ROOT/dispatch.sh")" "$(find "$STUB/requests" -name 'linear.*' | wc -l | tr -d ' ')"
}

# ---------- ready issues in Linear ----------
board() { # <jq objects>; the issues in Linear, ready unless they say otherwise; n is the number and the default age
  jq -n "[$1] | map({identifier: \"ABC-\\(.n)\", title: \"Title \\(.n)\", description: \"Text \\(.n)\", priority: 3, state: \"Todo\",
    label: \"ready\", createdAt: \"2026-01-0\\(.n)T00:00:00.000Z\"} + del(.n))" > "$STUB/board.json"
}
pulls() { # <tickets...>; after one pass, the queue has exactly these
  dispatch once
  touch "$T/d/queue.txt"
  eq "$(tr '\n' ' ' < "$T/d/queue.txt")" "${*:+$* }"
}
pull_on() { # holds every ticket, so that it stays in the queue
  local n
  export LINEAR_API_KEY=lin_secret
  config PULL_LABEL=ready "$@"
  mkdir -p "$T/d/state"
  for n in 1 2 3 4 5 6 7; do : > "$T/d/state/ABC-$n.held"; done
}
test_ready_issues_are_queued_in_order() {
  pull_on
  board '{n: 1}, {n: 2, priority: 0}, {n: 3, priority: 1}, {n: 4, state: "Backlog"}, {n: 5, label: "other"},
    {n: 6, createdAt: "2025-12-31T00:00:00.000Z"}, {n: 7, priority: 1}'
  pulls ABC-3 ABC-7 ABC-6 ABC-1 ABC-2
  eq "$(cat "$T/d/tickets/ABC-3.md")" "Title 3

Text 3"
  # The next pass finds the same issues.
  pulls ABC-3 ABC-7 ABC-6 ABC-1 ABC-2
  ! grep -rqF lin_secret "$T/d" "$STUB/curl-args" || fail "the key was logged or passed as an argument"
}
test_ready_state_and_owner_come_from_the_config() {
  pull_on "PULL_STATE='Up Next'" "PULL_OWNER='Agent One'"
  board '{n: 1}, {n: 2, state: "Up Next"}, {n: 3, state: "Up Next", description: null},
    {n: 4, state: "Up Next", description: "Intro\n\n* **Owner:** agent one (since May (EU))\r\nOwner: other"},
    {n: 5, state: "Up Next", description: "Owner: Agent One Two"}, {n: 6, state: "Up Next", description: "Owner: other\nOwner: Agent One"},
    {n: 7, state: "Up Next", description: "The owner: Agent One"}'
  pulls ABC-4
}
test_owner_ignores_only_the_case_of_ascii_letters() {
  pull_on "PULL_OWNER='Émile'"
  board '{n: 1, description: "Owner: ÉMILE"}, {n: 2, description: "Owner: émile"}'
  pulls ABC-1
}
test_current_text_is_pulled_after_a_hold() {
  # With a free slot and without the hold, the pass between the two deletions would make the ticket stuck.
  pull_on; board '{n: 1}'
  pulls ABC-1
  board '{n: 1, description: "New text"}'
  rm "${T:?}/d/tickets/ABC-1.md"; pulls ABC-1
  rm "${T:?}/d/queue.txt"; pulls ABC-1
  has "$T/d/tickets/ABC-1.md" "New text"
}
test_ticket_template_comes_from_the_config() {
  pull_on 'TICKET_TEMPLATE="@@TITLE@@ (@@TICKET@@)\nRules first.\n@@DESCRIPTION@@\nThe end."'
  # Text of an issue is neither run nor used as a template.
  board '{n: 1, title: "A \"b\"\n$(touch pwned) & \\1 @@DESCRIPTION@@ @@TICKET@@",
    description: "`touch pwned` @@TITLE@@ @@TICKET@@ $HOME\n\\2 é"}, {n: 2, description: null}'
  (cd "$T" && pulls ABC-1 ABC-2) || exit 1
  eq "$(cat "$T/d/tickets/ABC-1.md")" 'A "b" $(touch pwned) & \1 @@DESCRIPTION@@ @@TICKET@@ (ABC-1)
Rules first.
`touch pwned` @@TITLE@@ @@TICKET@@ $HOME
\2 é
The end.'
  eq "$(cat "$T/d/tickets/ABC-2.md")" "Title 2 (ABC-2)
Rules first.

The end."
  [ ! -e "$T/pwned" ] || fail "ran the text of an issue"
}
test_pulled_ticket_waits_for_what_blocks_its_issue() {
  pull_on
  rm "$T/d/state/ABC-1.held"
  board '{n: 1, blocks: [["blocks", 12, "started"], ["blocks", 13, "completed"], ["blocks", 14, "canceled"], ["related", 15, "started"],
    ["blocks", 16, "backlog"]] | map({type: .[0], issue: {identifier: "ABC-\(.[1])", state: {type: .[2]}}})}'
  pulls ABC-1
  eq "$(tail -n 1 "$T/d/tickets/ABC-1.md")" "Blocked by: ABC-12, ABC-14, ABC-16"
  eq "$(state 1 reason)" "blocked by ABC-12"
}
test_pulled_ticket_parks_if_its_blocker_was_canceled_before() {
  pull_on MAX_JOBS=2
  rm "$T/d/state/ABC-1.held" "$T/d/state/ABC-2.held"
  board '{n: 1, blocks: [["blocks", 14, "canceled"]]}, {n: 2, blocks: [["blocks", 15, "canceled"]]} |
    .blocks |= map({type: .[0], issue: {identifier: "ABC-\(.[1])", state: {type: .[2]}}})'
  echo canceled > "$STUB/linear/ABC-14"; echo canceled > "$STUB/linear/ABC-15"
  merged other "ABC-15: x"
  pulls; eventually started 1
  eq "$(cat "$STUB/order") $(state 1 status) $(state 1 reason)" "ABC-2 parked blocker-canceled:ABC-14"
  # A person decides that it does not need its only blocker.
  sed '/^Blocked by:/d' "$T/d/tickets/ABC-1.md" > "$T/ticket"; mv -f "$T/ticket" "$T/d/tickets/ABC-1.md"
  dispatch once; eventually started 2
  eq "$(state 1 status)" running
}
test_pulled_ticket_waits_if_its_issue_has_too_many_relations() {
  pull_on
  rm "$T/d/state/ABC-1.held"
  board '{n: 1, blocks: [range(12; 18) | {type: "related", issue: {identifier: "ABC-\(.)", state: {type: "started"}}}]}'
  pulls ABC-1
  eq "$(state 1 reason)" "blocked by 'more relations than the engine reads', which is not a ABC ticket"
}
test_ready_issue_is_not_queued_twice() {
  local status
  pull_on
  board '{n: 1}, {n: 2}, {n: 3}, {n: 4}, {n: 5}, {n: 6}, {n: 7}'
  # In the queue in each form, the last one without a newline.
  printf '# ABC-7\n1\n abc-2 \nABC-3' > "$T/d/queue.txt"
  # In flight without a line in the queue.
  echo '[{"number":8,"title":"ABC-4: x","headRefName":"b"},{"number":9,"title":"x","headRefName":"me/abc-5-x"},
    {"number":10,"title":"ABC-7: x","headRefName":"b","isCrossRepository":true}]' > "$STUB/prs.json"
  for status in running waiting "done" in_review ready_to_merge merged stuck parked; do
    printf 'status=%s\n' "$status" > "$T/d/state/ABC-6.state"
    cp "$T/d/queue.txt" "$T/queue"
    dispatch once
    eq "$(cat "$T/d/queue.txt")" "# ABC-7
1
 abc-2 
ABC-3
ABC-7"
    cp "$T/queue" "$T/d/queue.txt"
  done
}
test_pull_keeps_a_ticket_file_that_exists() {
  pull_on
  board '{n: 1}, {n: 2}'
  echo "My own text" > "$T/d/tickets/ABC-1.md"
  : > "$T/d/tickets/ABC-2.md"
  pulls ABC-1 ABC-2
  eq "$(cat "$T/d/tickets/ABC-1.md") $(head -n 1 "$T/d/tickets/ABC-2.md")" "My own text Title 2"
}
test_nothing_is_queued_without_every_answer() {
  local down
  pull_on
  board '{n: 1}, {n: 2}, {n: 3}'
  for down in linear-down linear-error second-page-down gh-down; do
    touch "$STUB/$down"; pulls; rm "$STUB/$down"
    eq "$down: $(ls "$T/d/tickets")" "$down: "
  done
  has "$T/d/dispatch.log" "could not ask Linear which issues are ready: Internal error"
  # Only one of the issues has no answer. The others wait for it, so that the order stays the same.
  echo ABC-2 > "$STUB/relations-down"; pulls; rm "$STUB/relations-down"
  has "$T/d/dispatch.log" "ABC-2: could not write its file or ask Linear what blocks it: No relations"
  eq "$(ls "$T/d/tickets")" ""
  board '{n: 1, description: "New text"}, {n: 2}, {n: 3}'
  pulls ABC-1 ABC-2 ABC-3
  eq "$(tail -n 1 "$T/d/tickets/ABC-1.md")" "New text"
}
test_killed_pull_leaves_no_wrong_ticket_file() {
  local n
  pull_on
  # ABC-1 was killed before its line was in the queue, and ABC-2 and ABC-3 after it. A person has written ABC-3 since then.
  for n in 1 2 3; do echo "Pulled $n" > "$T/d/tickets/ABC-$n.pulled"; done
  printf 'ABC-2\nABC-3\n' > "$T/d/queue.txt"
  echo "My own text" > "$T/d/tickets/ABC-3.md"
  touch "$STUB/linear-down"
  pulls ABC-2 ABC-3
  eq "$(cd "$T/d/tickets" && grep . ./*)" "./ABC-2.md:Pulled 2
./ABC-3.md:My own text"
}
test_pull_is_off_by_default_and_needs_the_key() {
  board '{n: 1}'
  (export LINEAR_API_KEY=lin_secret; pulls) || exit 1
  [ ! -e "$STUB/curl-args" ] || fail "asked Linear without PULL_LABEL"
  config PULL_LABEL=ready
  ! dispatch once 2> "$T/err" || fail "started without the key"
  has "$T/err" "PULL_LABEL needs LINEAR_API_KEY"
  dispatch status > /dev/null || fail "status needs the key"
}
test_pulled_issue_only_moves_forward() {
  local type
  pull_on MAX_JOBS=3
  rm "$T/d/state"/ABC-[123].held
  # A person can move an issue on after the pass has read it as ready.
  echo unstarted > "$STUB/linear/ABC-1"; echo started > "$STUB/linear/ABC-2"; echo completed > "$STUB/linear/ABC-3"
  board '{n: 1}, {n: 2}, {n: 3}'
  dispatch once; eventually started 3
  eq "$(cat "$STUB/moved")" "ABC-1 progress-uuid"
  finish 1; finish 2; finish 3
  pulls
  eq "$(cat "$STUB/moved") $(wc -l < "$STUB/order" | tr -d ' ')" "ABC-1 progress-uuid 3"
}
test_rule_ticket_links_the_latest_findings() {
  linear_on
  # shellcheck disable=SC2046 # one word for each pull request
  found DEFECT naming $(seq 1 21)
  filed naming
  eq "$(grep -c '^- ' "$T/d/tickets/ABC-101.md") $(grep '^- ' "$T/d/tickets/ABC-101.md" | sed 's/.*: //' | sed -n '1p;$p' | tr '\n' ' ')" \
    "20 https://r/old1 https://r/old20 "
}
test_each_severity_has_its_own_threshold() {
  linear_on
  # Not enough of either, although it is three pull requests together.
  found NIT docs 1 2; found DEFECT docs 3
  filed
  found NIT docs 2; filed
  found NIT docs 4; filed docs
  found "NEEDS JUSTIFICATION" tests 1 2; filed docs tests
}
test_thresholds_are_a_setting_of_the_project() {
  linear_on
  config RULE_AFTER_DEFECTS=3 RULE_AFTER_NITS=1
  found DEFECT naming 1 2; filed
  found NIT style 1; filed style
  found DEFECT naming 3; filed style naming
  config RULE_AFTER_DEFECTS=0 RULE_AFTER_NITS=0
  found DEFECT docs 1 2 3; found NIT docs 1 2 3
  filed style naming
}
test_findings_without_a_class_file_nothing() {
  linear_on
  found DEFECT "" 1 2 3; found NIT other 1 2 3
  filed
  [ ! -e "$STUB/curl-args" ] || fail "asked Linear"
  found NIT docs 1 2 3
  (unset LINEAR_API_KEY; filed) || exit 1
  filed docs
}
test_rule_ticket_is_not_filed_again_while_open_or_declined() {
  local type
  linear_on
  found DEFECT naming 1 2; filed naming
  for type in started canceled duplicate deleted; do
    echo "$type" > "$STUB/linear/ABC-101"
    found DEFECT naming 3 4; filed naming
  done
  # It is another category that recurs.
  found DEFECT docs 3 4; filed naming docs
}
test_rule_ticket_is_filed_again_if_findings_recur_after_it_is_done() {
  linear_on
  found DEFECT naming 1 2; filed naming
  found DEFECT naming 3; filed naming
  echo completed > "$STUB/linear/ABC-101"
  # Only what the engine finds from now on counts.
  found DEFECT naming 4; filed naming; filed naming
  found DEFECT naming 5; filed naming naming
  eq "$(tr '\n' ' ' < "$T/d/queue.txt")" "ABC-102 ABC-101 "
  # Somebody has deleted the log, so nothing in the new one has been counted.
  rm "$T/d/findings.jsonl"; echo completed > "$STUB/linear/ABC-102"
  found DEFECT naming 6; filed naming naming
  found DEFECT naming 7; filed naming naming naming
}
test_rule_ticket_starts_before_the_rest_of_the_queue() {
  linear_on
  rm "$T/d/state/ABC-101.held"
  printf '# next\n' > "$T/d/queue.txt"
  queue 1 2
  found DEFECT naming 1 2
  dispatch once; eventually started 1
  eq "$(cat "$STUB/order") $(tr '\n' ' ' < "$T/d/queue.txt")" "ABC-101 # next 1 2 "
  eventually test -s "$STUB/calls/ABC-101/stdin"
  has "$STUB/calls/ABC-101/stdin" "https://r/old1"
  release 101
}
test_lost_answer_of_linear_does_not_file_twice() {
  local record="$T/d/rules/naming"
  an_hour_later() { sed 's/ [0-9]*$/ 0/' "$record" > "$T/record"; cp "$T/record" "$record"; }
  linear_on
  found DEFECT naming 1 2
  touch "$STUB/linear-down"; filed
  rm "${STUB:?}/linear-down"; filed # not in every pass
  an_hour_later
  echo 400 > "$STUB/read-only"; filed
  has "$T/d/dispatch.log" "Linear refused a request with HTTP 400: Invalid scope: write required"
  has "$T/d/dispatch.log" "rules: could not file a ticket for the category naming; next try in an hour"
  an_hour_later
  echo 200 > "$STUB/read-only"; filed
  has "$T/d/dispatch.log" "rules: could not file a ticket for the category naming: Invalid scope: write required; next try in an hour"
  rm "${STUB:?}/read-only"; an_hour_later
  touch "$STUB/answer-lost"; filed naming
  eq "$(cat "$T/d/queue.txt" 2>/dev/null)" ""
  rm "${STUB:?}/answer-lost"; an_hour_later
  filed naming
  eq "$(cat "$T/d/queue.txt")" ABC-101
  # The engine did not get to know this one before a person declined it.
  found DEFECT docs 1 2
  touch "$STUB/answer-lost"; filed naming docs
  rm "${STUB:?}/answer-lost"; record="$T/d/rules/docs"; an_hour_later
  echo canceled > "$STUB/linear/ABC-102"
  filed naming docs
  eq "$(cat "$T/d/queue.txt")" ABC-101
}
suite_with() { # <tests>; prints the path of a copy of this suite with these tests, for a filter that selects only them
  # The copy uses the scripts of this repository, so it can still stop its loops when the directory of this run is gone.
  {
    sed '/^echo "bash /,$d' "$ROOT/tests/run.sh"
    printf 'ROOT=%q GRACE=2\n%s\n' "$ROOT" "$1"
    sed -n '/^echo "bash /,$p' "$ROOT/tests/run.sh"
  } > "$T/copy.sh"
  echo "$T/copy.sh"
}
test_suite_fails_if_a_loop_outlives_it() {
  local suite
  suite="$(suite_with 'test_copy() {
    # Like a person who reads a file of the test in another terminal.
    perl -e "setpgrp; exec @ARGV" sh -c "sleep 60; :" "$T/reader" & echo "$!" > "$LOOP_PID.reader"
    "$BASH" "$ROOT/dispatch.sh" "$T/machine.sh" run &
    eventually test -s "$T/d/dispatch.pid"; cp "$T/d/dispatch.pid" "$LOOP_PID"
  }')"
  trap '[ ! -s "$T/pid.reader" ] || kill -- "-$(cat "$T/pid.reader")"' EXIT
  ! LOOP_PID="$T/pid" TMPDIR="$T" "$BASH" "$suite" '^test_copy$' > "$T/out" 2>&1 || fail "the suite passed"
  has "$T/out" "ok   test_copy"
  has "$T/out" "FAIL processes outlived the tests:"
  grep "^ *$(cat "$T/pid") .*/test_copy/machine.sh run$" "$T/out" > /dev/null || fail "the loop is not reported"
  gone "$(cat "$T/pid")" || fail "the loop still runs"
  grep "^ *$(cat "$T/pid.reader") .*/test_copy/reader$" "$T/out" > /dev/null || fail "the process in another group is not reported"
  ! gone "$(cat "$T/pid.reader")" || fail "the process in another group was stopped"
}
test_loop_of_a_failed_test_is_stopped() {
  local suite
  suite="$(suite_with 'test_copy() {
    local loop
    queue 1; start_loop; eventually started 1
    echo "$loop $(state 1 pid)" > "$LOOP_PID"
    fail "on purpose"
  }')"
  ! LOOP_PID="$T/pid" TMPDIR="$T" "$BASH" "$suite" '^test_copy$' > "$T/out" 2>&1 || fail "the suite passed"
  has "$T/out" "FAIL test_copy"
  ! grep -F outlived "$T/out" || fail "the test left its loop to the check at the end"
  gone "$(cut -d ' ' -f 1 "$T/pid")" || fail "the loop still runs"
  gone "$(cut -d ' ' -f 2 "$T/pid")" || fail "the job of the loop still runs"
}
test_unset_variable_fails_the_suite() { # the EXIT traps must not hide it
  local suite
  suite="$(suite_with 'test_copy() { local loop; start_loop; true; echo "$not_set"; }')"
  ! TMPDIR="$T" "$BASH" "$suite" '^test_copy$' > "$T/out" 2>&1 || fail "the suite passed"
  has "$T/out" "FAIL test_copy"
  # In the shell that runs the tests, instead of the check of the requests.
  suite="$(suite_with 'test_copy() { :; }; node() { echo "$not_set"; }')"
  ! TMPDIR="$T" "$BASH" "$suite" '^test_copy$' > "$T/out" 2>&1 || fail "the suite passed after an error of its own"
  has "$T/out" "ok   test_copy"
}
test_loop_of_an_interrupted_suite_is_stopped() {
  local suite signal pid
  suite="$(suite_with 'test_copy() {
    local loop
    start_loop; eventually test -s "$T/d/dispatch.pid"
    # One process, because a command that bash has forked but not yet executed can lose the signal and outlive the suite.
    perl -e "open my \$file, q(>), \$ENV{STARTED} or die; sleep 2"
  }
  test_copy_2() { touch "$STARTED.next"; }')"
  # The signal goes to the whole process group, as from Ctrl-C, or only to the process that runs the tests.
  for signal in "INT -" "TERM -" "TERM "; do
    STARTED="$T/started" TMPDIR="$T" perl -e 'setpgrp; $SIG{INT} = "DEFAULT"; exec @ARGV' "$BASH" "$suite" '^test_copy' > "$T/out" 2>&1 & pid="$!"
    # A signal to this run does not reach that group.
    # shellcheck disable=SC2064
    trap "kill -- -$pid; wait $pid" EXIT
    eventually test -e "$T/started"
    kill "-${signal% *}" -- "${signal#* }$pid"
    ! wait "$pid" || fail "the suite passed after $signal"
    trap - EXIT
    # A stopped loop can leave its last pause (LOOP_SLEEP=1) behind, which ends by itself.
    eq "$signal: $(ps -axww -o pgid=,stat=,command= | awk -v group="$pid" '$1 == group && $2 !~ /^Z/ && $3 " " $4 != "sleep 1"')" "$signal: "
    [ ! -e "$T/started.next" ] || fail "the suite went on after $signal"
    eq "$(find "$T" -maxdepth 1 -name 'dispatch-tests.*')" ""
    rm "${T:?}/started"
  done
}
test_summary_lists_the_slowest_tests() {
  local suite
  # Without the real setup, because only the times matter here.
  suite="$(suite_with 'setup() { mkdir -p "$T/stub/release"; }
  for n in 1 2 3 4 5 6 7 8 9 10 11; do eval "test_copy_$n() { :; }"; done
  test_copy_7() { sleep 0.5; }
  test_copy_9() { sleep 1; exit 1; }')"
  ! GITHUB_STEP_SUMMARY="$T/summary" TMPDIR="$T" "$BASH" "$suite" '^test_copy' > "$T/out" 2>&1 || fail "the suite passed"
  grep -qE '^FAIL test_copy_9 \([0-9]+[.,][0-9]+ s\)$' "$T/out" || fail "the output has no time"
  has "$T/summary" "### Slowest tests, bash $BASH_VERSION"
  eq "$(sed -n 's/^| \(test_[a-z0-9_]*\) |.*/\1/p' "$T/summary" | head -n 2 | tr '\n' ' ')" "test_copy_9 test_copy_7 "
  eq "$(grep -c '^| test_' "$T/summary")" 10
}
test_kotlin_suite_runs_the_listed_tests_on_kotlin() {
  export COPY="$T/copy"
  mkdir -p "$COPY/tests" "$COPY/build/install/dispatch/bin"
  cp "$ROOT/tests/kotlin-suite.sh" "$COPY/tests/"
  printf '#!/bin/sh\necho "gradlew $*" >> "$COPY/ran"\n' > "$COPY/gradlew"; chmod +x "$COPY/gradlew"
  echo 'echo "$@" >> "$COPY/ran"' > "$COPY/build/install/dispatch/bin/dispatch"
  mv -f "$(suite_with 'test_copy() {
    local loop ROOT="$COPY"
    dispatch once; dispatch2 status
    start_loop; wait "$loop"; trap - EXIT
  }
  test_copy_2() { touch "$COPY/not-listed"; }
  test_copy_3() { fail "on purpose"; }')" "$COPY/tests/run.sh"
  kotlin_suite() { # <line of the list...>
    rm -f "${COPY:?}/ran"
    printf '%s\n' "$@" > "$COPY/tests/kotlin-suite.txt"
    TMPDIR="$T" "$BASH" "$COPY/tests/kotlin-suite.sh" > "$T/out" 2>&1
  }
  kotlin_suite "# a comment" "" test_copy || fail "a valid list failed: $(cat "$T/out")"
  eq "$(sed 's|/[^ ]*/||' "$COPY/ran" | tr '\n' ',')" "gradlew -q -p copy installDist,machine.sh once,machine2.sh status,machine.sh run,"
  ! kotlin_suite test_copy_3 test_copy || fail "a failed test passed"
  has "$T/out" "kotlin-suite: test_copy_3 failed or is not a test"
  has "$T/out" "ok   test_copy ("
  ! kotlin_suite test_cop test_copy || fail "a name that is not a test passed"
  has "$T/out" "kotlin-suite: test_cop failed or is not a test"
  ! kotlin_suite test_copy test_copy || fail "a duplicate passed"
  has "$T/out" "kotlin-suite: listed twice: test_copy"
  ! kotlin_suite "# nothing" || fail "an empty list passed"
  [ ! -e "$COPY/not-listed" ] || fail "ran a test that is not listed"
}
gate_repo() { # goes to a repository with the gate, whose checks only note in $T/ran that they ran, and fail if $FAILS names them
  local check
  cd "$T/repo" && mkdir -p "$T/bin" tests/stubs src && cp "$ROOT/tests/gate.sh" tests/ || exit
  for check in ./gradlew tests/kotlin-suite.sh tests/run.sh "$T/bin/shellcheck"; do
    printf '#!/bin/sh\necho "${0##*/}" $1 >> "%s/ran"\n[ "${0##*/}" != "${FAILS:-}" ]\n' "$T" > "$check"
    chmod +x "$check"
  done
  PATH="$T/bin:$PATH"
  touch dispatch.sh tests/stubs/gh src/Main.kt; echo '*.log.sh' > .gitignore
  git add -A; git commit -q -m gate; git push -q origin main; git checkout -q -b ticket
}
gate_runs() { # <kotlin or all> <case>
  local want="gradlew check,kotlin-suite.sh,"
  [ "$1" = kotlin ] || want="${want}shellcheck .dispatch/config.sh,run.sh,"
  rm -f "${T:?}/ran"
  "$BASH" tests/gate.sh > "$T/out" 2>&1 || fail "$2: the gate failed: $(cat "$T/out")"
  eq "$2: $(tr '\n' ',' < "$T/ran")" "$2: $want"
}
gate_change() { # <path...>; the branch gets one commit, which adds a line to each file
  local path
  git reset -q --hard origin/main
  for path in "$@"; do mkdir -p "$(dirname "$path")"; echo "# x" >> "$path"; done
  git add -A; git commit -q -m change
}
test_gate_skips_the_bash_suite_without_a_bash_change() {
  gate_repo
  gate_runs kotlin "no change"
  gate_change src/Main.kt build.gradle.kts README.md .github/workflows/ci.yml tests/kotlin-suite.txt
  gate_runs kotlin "a Kotlin slice"
  gate_change src/run.sh.kt src/dispatch_sh docs/example/a tests/stubs.md src/tests/stubs/a linear.graphql \
    docs/transitions.txt
  gate_runs kotlin "similar names"
}
test_gate_runs_the_bash_suite_after_a_bash_change() {
  local path
  gate_repo
  for path in dispatch.sh transitions.txt new.sh .dispatch/config.sh src/a/b.sh tests/run.sh tests/stubs/gh tests/stubs/a/b \
    tests/linear.graphql example/prompt.md example/a/b $'src/\303\274 "a"\nb.sh'; do
    gate_change "$path"
    gate_runs all "$path"
  done
  gate_change src/Main.kt dispatch.sh
  gate_runs all "Kotlin and bash"
}
test_gate_counts_a_deleted_or_renamed_bash_file() {
  gate_repo
  git rm -q tests/stubs/gh; git commit -q -m change
  gate_runs all "deleted"
  git reset -q --hard origin/main; git mv dispatch.sh src/dispatch.txt; git commit -q -m change
  gate_runs all "renamed to a name that does not count"
  git reset -q --hard origin/main; git mv src/Main.kt example.sh; git commit -q -m change
  gate_runs all "renamed to a bash file"
  git reset -q --hard origin/main; chmod +x dispatch.sh; git commit -q -a -m change
  gate_runs all "only the mode"
}
test_gate_counts_changes_without_a_commit() {
  gate_repo
  echo "# x" >> dispatch.sh
  gate_runs all "not staged"
  git add dispatch.sh
  gate_runs all "staged"
  git commit -q -m change; git show origin/main:dispatch.sh > dispatch.sh
  gate_runs all "committed, then undone without a commit"
  git reset -q --hard origin/main; touch src/new.sh
  gate_runs all "untracked"
  mv src/new.sh src/new.log.sh
  gate_runs kotlin "ignored"
}
test_gate_compares_with_the_merge_base() {
  gate_repo
  git checkout -q main; echo "# x" >> dispatch.sh; git commit -q -a -m other; git push -q origin main
  git checkout -q ticket
  gate_runs kotlin "a bash change that only main has"
  git merge -q --no-edit origin/main
  gate_runs kotlin "main merged into the branch"
}
test_gate_runs_the_bash_suite_if_it_cannot_compare() {
  gate_repo
  eq "$("$BASH" tests/gate.sh bash-changed origin/main)" false
  eq "$("$BASH" tests/gate.sh bash-changed)" false
  eq "$("$BASH" tests/gate.sh bash-changed "" 2> /dev/null)" true
  eq "$("$BASH" tests/gate.sh bash-changed 0000000000000000000000000000000000000000 2> /dev/null)" true
  eq "$("$BASH" tests/gate.sh bash-changed "$(git commit-tree -m root "HEAD^{tree}")" 2> /dev/null)" true
  git update-ref -d refs/remotes/origin/main
  gate_runs all "no origin/main"
}
test_gate_compares_with_the_given_base() {
  gate_repo
  gate_change dispatch.sh
  echo x >> src/Main.kt; git commit -q -a -m kotlin
  eq "$("$BASH" tests/gate.sh bash-changed HEAD^)" false
  eq "$("$BASH" tests/gate.sh bash-changed HEAD~2)" true
}
test_gate_fails_if_a_check_fails() {
  local check
  gate_repo
  gate_change dispatch.sh
  for check in gradlew kotlin-suite.sh shellcheck run.sh; do
    ! FAILS="$check" "$BASH" tests/gate.sh > /dev/null 2>&1 || fail "passed although $check failed"
  done
}
test_gate_refuses_an_unknown_argument() {
  local argument
  gate_repo
  for argument in "" bash_changed --help; do
    ! "$BASH" tests/gate.sh "$argument" 2> "$T/err" || fail "accepted '$argument'"
    has "$T/err" "usage: tests/gate.sh"
  done
  [ ! -e "$T/ran" ] || fail "ran a check"
}

echo "bash $BASH_VERSION"
# npm writes node_modules/.package-lock.json at the end of an installation.
[ "$ROOT/tests/node_modules/.package-lock.json" -nt "$ROOT/tests/package-lock.json" ] ||
  (cd "$ROOT/tests" && npm ci --ignore-scripts --no-audit --no-fund) || exit 1
# Every path of a test is below SUITE, so a command line with SUITE in it belongs to this run.
SUITE="$(mktemp -d "${TMPDIR:-/tmp}/dispatch-tests.XXXXXX")" && SUITE="$(cd "$SUITE" && pwd -P)" || exit 1
survivors() { # <pid, process group and command line> of each process of this run that is still alive
  ps -axww -o pid=,pgid=,command= | suite="$SUITE/" awk 'index($0, ENVIRON["suite"])'
}
clean_up() {
  local pids
  trap '' HUP INT TERM # a second Ctrl-C must not cut this short
  # Only in the process group of this run. In another one it can be a person who reads a file of a test.
  pids="$(survivors | awk -v group="$(ps -o pgid= -p "$$" | tr -d ' ')" '$2 == group { print $1 }')"
  # shellcheck disable=SC2086
  [ -z "$pids" ] || "$ROOT/kill-tree.sh" $pids
  rm -rf "${SUITE:?}"
}
trap clean_up EXIT
trap 'exit 1' HUP INT TERM
run_test() { # <name>, with its directory in T
  if (setup && "$1" && only_declared_transitions); then result="ok  "; else result=FAIL; failed=1; fi
  # Let every remaining stub session exit before its directory is removed.
  for n in 1 2 3 4 5; do printf '0\n\n' > "$T/stub/release/ABC-$n"; done
  for n in {1..25}; do [ -n "$(survivors)" ] || break; sleep 0.02; done
}
failed=0 requests="$SUITE/requests" TIMEFORMAT=%1R
mkdir "$requests"
for name in $(declare -F | awk '{ print $3 }' | grep '^test_' | grep -e "${1:-.}"); do
  T="$SUITE/$name"
  mkdir "$T"
  # Only the time goes to the file. The test keeps the standard error of the suite.
  { time run_test "$name" 2>&3 3>&-; } 3>&2 2> "$SUITE/time"
  seconds="$(cat "$SUITE/time")"
  echo "$result $name ($seconds s)"
  echo "$seconds $name" >> "$SUITE/times"
  [ ! -d "$T/stub/requests" ] || mv "$T/stub/requests" "$requests/$name"
  rm -rf "${T:?}"
done
# A job can need a moment to end after its session.
for ((n = 0; n < GRACE; n++)); do [ -n "$(survivors)" ] || break; sleep 0.5; done
left="$(survivors)"
[ -z "$left" ] || { printf 'FAIL processes outlived the tests:\n%s\n' "$left"; failed=1; }
node "$ROOT/tests/graphql.mjs" "$requests" || failed=1 # only once, because each start of node takes time
if [ -n "${GITHUB_STEP_SUMMARY:-}" ] && [ -f "$SUITE/times" ]; then
  {
    printf '### Slowest tests, bash %s\n\n| Test | Seconds |\n| --- | ---: |\n' "$BASH_VERSION"
    sort -rn "$SUITE/times" | head -n 10 | awk '{ print "| " $2 " | " $1 " |" }'
    printf '\nAll tests took %s s.\n' "$SECONDS"
  } >> "$GITHUB_STEP_SUMMARY"
fi
exit "$failed"
