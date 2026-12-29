#!/usr/bin/env bash
# job.sh <ticket> <worktree> <log base> <exit file> <model> <permission mode> <session flag> <session id> \
#   [max turns]
# Runs one Claude session and records its exit code. Started by dispatch.sh.
set -u
umask 077
# Subscription login only: remove every variable that selects API or cloud billing.
unset ANTHROPIC_API_KEY ANTHROPIC_AUTH_TOKEN ANTHROPIC_BASE_URL \
  CLAUDE_CODE_USE_BEDROCK CLAUDE_CODE_USE_VERTEX CLAUDE_CODE_USE_FOUNDRY
# Do not stop the session's background work 10 minutes after its last turn.
export CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS=0
# build-lock.sh stops its command when this process is gone.
export DISPATCH_JOB_PID="$$"

worktree="$2" base="$3" exit_file="$4" model="$5" permission_mode="$6" session_flag="$7" session="$8" max_turns="${9:-}"
finish() { echo "$1" > "$exit_file.tmp" && mv -f "$exit_file.tmp" "$exit_file"; exit "$1"; }
no_guard() { # <what to do>
  echo "dispatch: session not started, because the push guard is not active. $1" > "$base.stderr"
  finish 98
}

cd "$worktree" || finish 97
# Applies the push guard to the ticket's repository and all its worktrees, but not to other repositories that the
# session uses, such as test fixtures. The environment has priority over the git config files.
guard="${DISPATCH_PUSH_GUARD:-}"
[ -n "$guard" ] || no_guard "Restart the dispatcher, because dispatch.sh was updated while it ran."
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
  no_guard "See dispatch.log, and check that git is 2.31 or later."
fi
# dispatch.sh finds a leftover session by "-p <session flag> <session id>", so keep them first.
claude -p "$session_flag" "$session" --model "$model" --permission-mode "$permission_mode" \
  --output-format stream-json --verbose ${max_turns:+--max-turns "$max_turns"} \
  < "$base.prompt.md" > "$base.jsonl" 2> "$base.stderr"
finish "$?"
