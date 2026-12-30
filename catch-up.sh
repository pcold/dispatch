#!/usr/bin/env bash
# catch-up.sh refresh <commit> | release <pull request> <its head> <its merge commit>
# Brings the branch of a held ticket up to date without a session. "refresh" merges a new commit of the branch that it builds
# on. "release" comes after the merge of that pull request: it merges BASE_BRANCH, pushes, and opens the pull request.
# job.sh runs it in the worktree, and starts a session if it fails. Prints the result of the job. Its log goes to stderr.
set -euo pipefail
exec 3>&1 1>&2
step() { printf '+ %s\n' "$*"; "$@"; }
stop() { echo "$*"; exit 1; }

branch="$(git symbolic-ref --short HEAD)"
step git fetch -q origin
if [ "$1" = refresh ]; then
  step git merge --no-edit "$2"
elif ! git merge-base --is-ancestor "$4" HEAD; then # otherwise an earlier attempt has done it
  # The branch of the pull request can be gone.
  step git fetch -q origin "refs/pull/$2/head"
  step git merge --no-edit "$3"
  # A squash is a new commit with the same changes, so each line that this ticket changed again would conflict with it. This
  # branch has those changes already. So merge what came before the squash, and then only record the squash as merged.
  if git rev-parse -q --verify "$4^1" > /dev/null && ! git rev-parse -q --verify "$4^2" > /dev/null; then
    step git merge --no-edit "$4^1"
    step git merge --no-edit -s ours "$4"
  fi
  step git merge --no-edit "origin/$DISPATCH_BASE_BRANCH"
fi
[ -n "${DISPATCH_COMPLETE:-}" ] || stop "The session had not finished the ticket."
# Without the descriptors, because a daemon that the gate leaves behind would keep them open.
step bash -c "$DISPATCH_GATES" 3>&-
git diff --quiet HEAD || stop "The worktree has uncommitted changes."
sha="$(git rev-parse HEAD)"
if [ "$1" = refresh ]; then echo "ready-to-push $sha" >&3; exit; fi

step git push -q origin "HEAD:refs/heads/$branch"
# An earlier attempt can have opened it.
url="$(gh pr list -R "$DISPATCH_GH_REPO" --head "$branch" --state open --json url,isCrossRepository |
  jq -r 'map(select(.isCrossRepository != true))[0].url // empty')"
text="$DISPATCH_PUSH_GUARD/pull-request.md"
[ -n "$url" ] || url="$(tail -n +2 "$text" | gh pr create --draft -R "$DISPATCH_GH_REPO" --base "$DISPATCH_BASE_BRANCH" \
  --head "$branch" --title "$(head -n 1 "$text")" --body-file -)"
echo "ready ${url##*/} $sha" >&3
