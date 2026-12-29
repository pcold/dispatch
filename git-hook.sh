#!/usr/bin/env bash
# Runs as every git hook of a session in the ticket's repository, under the name of the hook. dispatch.sh and job.sh
# set it up. A push to the base branch or to the default branch of the remote is refused. Then the project's own hook runs.
set -u
name="$(basename "$0")"
# The hooks directory without the git settings that job.sh added.
hook="$(GIT_CONFIG_COUNT="$DISPATCH_GIT_CONFIG_COUNT" git rev-parse --git-path hooks)/$name"
if [ "$name" != pre-push ]; then
  [ -x "$hook" ] || exit 0
  exec "$hook" "$@"
fi

refuse() { echo "dispatch: refused to push to $*" >&2; exit 1; }
refs="$(cat)" # <local ref> <local id> <remote ref> <remote id> on each line; the local ref can contain spaces
[ -z "$refs" ] || head="$(git ls-remote --symref "$2" HEAD)" || refuse "$1: could not read its default branch"
while IFS= read -r line; do
  line="${line% *}"
  branch="${line##* }"
  case "$branch" in refs/heads/*) ;; *) continue ;; esac
  if [ "$branch" = "refs/heads/$DISPATCH_BASE_BRANCH" ] ||
    printf '%s\n' "$head" | grep -qxF "ref: $branch	HEAD"; then
    refuse "${branch#refs/heads/}. Push to the ticket's own branch."
  fi
done <<< "$refs"
[ -x "$hook" ] || exit 0
if [ -n "$refs" ]; then printf '%s\n' "$refs"; fi | "$hook" "$@"
