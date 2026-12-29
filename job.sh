#!/usr/bin/env bash
# job.sh <ticket> <worktree> <log base> <exit file> <model> <permission mode> <session flag> <session id>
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

worktree="$2" base="$3" exit_file="$4" model="$5" permission_mode="$6" session_flag="$7" session="$8"
finish() { echo "$1" > "$exit_file.tmp" && mv -f "$exit_file.tmp" "$exit_file"; exit "$1"; }

cd "$worktree" || finish 97
# Applies the push guard to the ticket's repository and all its worktrees, but not to other repositories that the
# session uses, such as test fixtures. The environment has priority over the git config files.
guard="${DISPATCH_PUSH_GUARD:-}"
n="${GIT_CONFIG_COUNT:-0}"
common_dir="$(git rev-parse --git-common-dir | sed 's/[][*?\\]/\\&/g')"
export DISPATCH_GIT_CONFIG_COUNT="$n" GIT_CONFIG_COUNT="$((n + 2))"
# The first setting is for the clone itself, the second for its worktrees.
export "GIT_CONFIG_KEY_$n=includeIf.gitdir:$common_dir.path" "GIT_CONFIG_VALUE_$n=$guard/gitconfig"
export "GIT_CONFIG_KEY_$((n + 1))=includeIf.gitdir:$common_dir/.path" "GIT_CONFIG_VALUE_$((n + 1))=$guard/gitconfig"
if ! cmp -s "$(dirname "$0")/git-hook.sh" "$guard/hooks/pre-push" ||
  [ "$(git rev-parse --git-path hooks)" != "$guard/hooks" ]; then
  echo "dispatch: the push guard is not active, so the session was not started. It needs git 2.31 or later." > "$base.stderr"
  finish 98
fi
# dispatch.sh finds a leftover session by "-p <session flag> <session id>", so keep them first.
claude -p "$session_flag" "$session" --model "$model" --permission-mode "$permission_mode" \
  --output-format stream-json --verbose \
  < "$base.prompt.md" > "$base.jsonl" 2> "$base.stderr"
finish "$?"
