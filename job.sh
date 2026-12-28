#!/usr/bin/env bash
# job.sh <ticket> <worktree> <log base> <exit file> <model> <permission mode>
# Runs one Claude session and records its exit code. Started by dispatch.sh.
set -u
umask 077
# Subscription login only: remove every variable that selects API or cloud billing.
unset ANTHROPIC_API_KEY ANTHROPIC_AUTH_TOKEN ANTHROPIC_BASE_URL \
  CLAUDE_CODE_USE_BEDROCK CLAUDE_CODE_USE_VERTEX CLAUDE_CODE_USE_FOUNDRY
# Do not stop the session's background work 10 minutes after its last turn.
export CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS=0

worktree="$2" base="$3" exit_file="$4" model="$5" permission_mode="$6"
finish() { echo "$1" > "$exit_file.tmp" && mv -f "$exit_file.tmp" "$exit_file"; exit "$1"; }

cd "$worktree" || finish 97
claude -p --model "$model" --permission-mode "$permission_mode" --output-format stream-json --verbose \
  < "$base.prompt.md" > "$base.jsonl" 2> "$base.stderr"
finish "$?"
