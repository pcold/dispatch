#!/usr/bin/env bash
# Runs as the git hooks of a session in the ticket's repository, under the name of each hook. The push guard installs it.
set -u
name="${0##*/}"
# The hooks directory without the git settings that the job of the session added.
hook="$(GIT_CONFIG_COUNT="${DISPATCH_GIT_CONFIG_COUNT:?}" git rev-parse --git-path hooks)/$name" || exit 1
if [ "$name" = pre-push ]; then
  # Git runs this hook for a dry run too, and only its command line tells the two apart.
  exec "${DISPATCH_ENGINE:?}/bin/dispatch" --pre-push "$(ps -ww -o command= -p "$PPID")" "$hook" "$@"
fi
[ -x "$hook" ] || exit 0
exec "$hook" "$@"
