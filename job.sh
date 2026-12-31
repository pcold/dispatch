#!/usr/bin/env bash
# job.sh <ticket> <worktree> <log base> <exit file> <model> <permission mode> <session flag> <session id> \
#   <max turns or empty> <mode or empty> <auto-compact window>
# Runs one Claude session and records its exit code. Started by dispatch.sh.
set -u
umask 077
# Do not stop the session's background work 10 minutes after its last turn.
export CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS=0
# A push can run the local review, which can take longer than the 10 minutes that Claude allows a command by default.
[ -z "${DISPATCH_LOCAL_REVIEW:-}" ] || export BASH_MAX_TIMEOUT_MS=1800000
# build-lock.sh stops its command when this process is gone.
export DISPATCH_JOB_PID="$$"

worktree="$2" base="$3" exit_file="$4" model="$5" permission_mode="$6" session_flag="$7" session="$8"
max_turns="${9:-}" mode="${10:-}" auto_compact_window="${11:-}"
finish() { echo "$1" > "$exit_file.tmp" && mv -f "$exit_file.tmp" "$exit_file"; exit "$1"; }
not_started() { # <why, and what to do>
  echo "dispatch: session not started, because $1" > "$base.stderr"
  finish 98
}

# shellcheck source=/dev/null
. "$(dirname "$0")/subscription-only.sh" || not_started "subscription-only.sh is missing next to job.sh."
# An older dispatch.sh passes no auto-compact window, and its session would run without one.
[ "$#" -ge 11 ] || not_started "dispatch.sh was updated while it ran. Restart the dispatcher."
cd "$worktree" || finish 97
# Applies the push guard to the ticket's repository and all its worktrees, but not to other repositories that the
# session uses, such as test fixtures. The environment has priority over the git config files.
guard="${DISPATCH_PUSH_GUARD:-}"
n="${GIT_CONFIG_COUNT:-0}"
# In a dispatcher that a session started, replace the guard of that session. Its hooks would call themselves.
if [ "${DISPATCH_GIT_CONFIG_COUNT:-$n}" -lt "$n" ]; then n="$DISPATCH_GIT_CONFIG_COUNT"; fi
common_dir="$(git rev-parse --git-common-dir | sed 's/[][*?\\]/\\&/g')"
export DISPATCH_GIT_CONFIG_COUNT="$n" GIT_CONFIG_COUNT="$((n + 2))"
# The first setting is for the clone itself, the second for its worktrees. Neither matches a submodule.
export "GIT_CONFIG_KEY_$n=includeIf.gitdir:$common_dir.path" "GIT_CONFIG_VALUE_$n=$guard/gitconfig"
export "GIT_CONFIG_KEY_$((n + 1))=includeIf.gitdir:$common_dir/worktrees/*.path"
export "GIT_CONFIG_VALUE_$((n + 1))=$guard/gitconfig"
if [ ! -x "$guard/hooks/pre-push" ] ||
  ! cmp -s "$(dirname "$0")/git-hook.sh" "$guard/hooks/pre-push" ||
  [ "$(git rev-parse --git-path hooks)" != "$guard/hooks" ]; then
  not_started "the push guard is not active. See dispatch.log, and check that git is 2.31 or later."
fi
if [ -n "${DISPATCH_CATCH_UP:-}" ]; then
  # shellcheck disable=SC2086
  if result="$("$(dirname "$0")/catch-up.sh" $DISPATCH_CATCH_UP 2> "$base.catch-up" 9>&-)"; then
    jq -cn --arg result "DISPATCH_RESULT: $result" '{type: "result", result: $result}' > "$base.jsonl"
    finish 0
  fi
  # A person can hold the ticket and then stop the catch-up. That must not start a session. The next job tries again.
  [ ! -e "${exit_file%.exit}.held" ] || finish 1
  cat >> "$base.prompt.md" << END

Before this session, the engine brought the branch up to date with what it builds on. It stopped at the last step in
$base.catch-up. Read the end of that file first. The worktree can have an unfinished merge. Resolve it and
commit it, but never rebase. Then do what is left of the ticket.
END
  [ -n "${DISPATCH_STACKED_ON:-}" ] || cat >> "$base.prompt.md" << END
The ticket is not stacked any more. If "git merge origin/$DISPATCH_BASE_BRANCH" is not among the steps, run it too, before the
gate and the push. If $DISPATCH_PUSH_GUARD/pull-request.md exists, its first line is the title of
the pull request, and the rest is the description.
END
fi
rm -f "$guard/complete" # from here on, only a session can say that the ticket is finished
# Claude runs a slash command only from the first line. In the file, so that the log shows what the session got.
if [ -n "$mode" ]; then
  if ! { printf '%s\n' "$mode" && cat "$base.prompt.md"; } > "$base.prompt.tmp" ||
    ! mv -f "$base.prompt.tmp" "$base.prompt.md"; then
    not_started "its prompt could not be written."
  fi
fi
# With --settings, because the env block of a settings file on the machine replaces a variable that is only exported.
# The other three could move the threshold or turn it off. An empty variable counts as unset.
settings='{"autoCompactEnabled":true,"env":{"CLAUDE_CODE_AUTO_COMPACT_WINDOW":"'"$auto_compact_window"'",'\
'"CLAUDE_AUTOCOMPACT_PCT_OVERRIDE":"","DISABLE_AUTO_COMPACT":""}}'
# dispatch.sh finds a leftover session by "-p <session flag> <session id>", so keep them first.
# Descriptor 9 is the slot in SLOT_DIR. A daemon that the session starts must not keep it.
claude -p "$session_flag" "$session" --model "$model" --permission-mode "$permission_mode" \
  --settings "$settings" --output-format stream-json --verbose ${max_turns:+--max-turns "$max_turns"} \
  < "$base.prompt.md" > "$base.jsonl" 2> "$base.stderr" 9>&-
finish "$?"
