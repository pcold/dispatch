#!/usr/bin/env bash
# Runs as the git hooks of a session in the ticket's repository, under the name of each hook. dispatch.sh and job.sh
# set it up. It refuses a push to the base branch or to the default branch of the remote, and then runs the project's
# own hook. The local review, if the project has one, comes last, because it takes the longest.
set -u
name="${0##*/}"
# The hooks directory without the git settings that job.sh added.
hook="$(GIT_CONFIG_COUNT="$DISPATCH_GIT_CONFIG_COUNT" git rev-parse --git-path hooks)/$name"
if [ "$name" != pre-push ]; then
  [ -x "$hook" ] || exit 0
  exec "$hook" "$@"
fi

refuse() { echo "dispatch: refused to push to $*" >&2; exit 1; }
refs="$(cat)" # <local ref> <local id> <remote ref> <remote id> on each line; the local ref can contain spaces
[ -z "$refs" ] || head="$(git ls-remote --symref "$2" HEAD)" || refuse "$1: could not read its default branch"
heads=""
while IFS= read -r line; do
  line="${line% *}"
  branch="${line##* }"
  sha="${line% *}"
  sha="${sha##* }"
  case "$branch" in refs/heads/*) ;; *) continue ;; esac
  if [ "$branch" = "refs/heads/$DISPATCH_BASE_BRANCH" ] ||
    printf '%s\n' "$head" | grep -qxF "ref: $branch	HEAD"; then
    refuse "${branch#refs/heads/}. Push to the ticket's own branch."
  fi
  # Only zeros means that the push deletes the branch.
  [[ "$sha" != *[1-9a-f]* ]] || heads="$heads$sha ${branch#refs/heads/}"$'\n'
done <<< "$refs"
if [ -x "$hook" ]; then
  if [ -n "$refs" ]; then printf '%s\n' "$refs"; fi | "$hook" "$@" || exit
fi
[ -n "${DISPATCH_LOCAL_REVIEW:-}" ] || exit 0
while read -r sha branch; do
  [ -z "$sha" ] || "$DISPATCH_ENGINE/local-review.sh" "$sha" "$branch" < /dev/null || exit 1
done <<< "$heads"
