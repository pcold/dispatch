#!/usr/bin/env bash
# catch-up.sh refresh <commit> | release <pull request> <its head> <its merge commit>
# Brings the branch of a stacked ticket up to date without a session. "refresh" merges a new commit of the branch that it builds
# on. "release" comes after the merge of that pull request: it merges BASE_BRANCH, pushes, and opens the pull request.
# job.sh runs it in the worktree, and starts a session if it fails. Prints the result of the job. Its log goes to stderr.
set -euo pipefail
exec 3>&1 1>&2
step() { printf '+ %s\n' "$*"; "$@"; }
stop() { echo "$*"; exit 1; }
# A squash or a rebase puts copies of the changes on BASE_BRANCH. This branch has them already, and each line that this
# ticket changed again would conflict. So merge what came before the copies, and then only record them as merged.
skip_copies() { # <head of the pull request> <its last commit on BASE_BRANCH>
  local commits copies n before="$2^1"
  # A rebase keeps the author date and the subject of each commit. A squash is one new commit.
  commits="$(git log --topo-order --no-merges --format='%at %s' "$1" --not "$2")"
  n="$(git rev-list --count --no-merges "$1" --not "$2")"
  copies="$(git log --first-parent -n "$n" --format='%at %s' "$2")"
  if [ "$copies" = "$commits" ]; then
    before="$2~$n"
  elif grep -qxF -e "${copies%%$'\n'*}" <<< "$commits"; then
    stop "It is not clear which commits before $2 came from the pull request."
  fi
  step git merge --no-edit "$before"
  step git merge --no-edit -s ours "$2"
}

[ "$(git symbolic-ref -q --short HEAD)" = "$DISPATCH_BRANCH" ] || stop "The worktree is not on the branch $DISPATCH_BRANCH."
step git fetch -q origin
if [ "$1" = refresh ]; then
  step git merge --no-edit "$2"
elif git merge-base --is-ancestor "$4" "refs/remotes/origin/$DISPATCH_BRANCH"; then
  # After its push, only a conflict round merges BASE_BRANCH again.
  echo "+ skipped, because an earlier attempt has pushed it: git merge origin/$DISPATCH_BASE_BRANCH"
else
  if ! git merge-base --is-ancestor "$4" HEAD; then
    # The branch of the pull request can be gone.
    step git fetch -q origin "refs/pull/$2/head"
    step git merge --no-edit "$3"
    if ! git rev-parse -q --verify "$4^2" > /dev/null; then skip_copies "$3" "$4"; fi
  fi
  step git merge --no-edit "origin/$DISPATCH_BASE_BRANCH"
fi
[ -e "$DISPATCH_PUSH_GUARD/complete" ] || stop "The session had not finished the ticket."
# Without the descriptors, because a daemon that the gate leaves behind would keep them open.
step bash -c "$DISPATCH_GATES" 3>&-
git diff --quiet HEAD || stop "The worktree has uncommitted changes."
sha="$(git rev-parse HEAD)"
if [ "$1" = refresh ]; then echo "ready-to-push $sha" >&3; exit; fi

step git push -q origin "HEAD:refs/heads/$DISPATCH_BRANCH"
# An earlier attempt can have opened it.
url="$(gh pr list -R "$DISPATCH_GH_REPO" --head "$DISPATCH_BRANCH" --state open --json url,isCrossRepository |
  jq -r 'map(select(.isCrossRepository != true))[0].url // empty')"
text="$DISPATCH_PUSH_GUARD/pull-request.md"
[ -n "$url" ] || url="$(tail -n +2 "$text" | gh pr create --draft -R "$DISPATCH_GH_REPO" --base "$DISPATCH_BASE_BRANCH" \
  --head "$DISPATCH_BRANCH" --title "$(head -n 1 "$text")" --body-file -)"
echo "ready ${url##*/} $sha" >&3
