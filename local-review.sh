#!/usr/bin/env bash
# local-review.sh <sha> <branch>: runs the review of the CI on a commit, and fails unless it finds no DEFECT.
# git-hook.sh starts it before a push, in the worktree of the ticket. DISPATCH_LOCAL_REVIEW is the path of the project's
# review workflow, and DISPATCH_REVIEWS is the file that gets one line of JSON for each round.
set -u
umask 077
sha="$1" branch="$2" engine="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fix_attempts=1 # a DEFECT after these parks the ticket, so no push gets a third review
# A person started the session, often to go on after a park. So this limit does not apply, and the review gets the round 0,
# which gives the next session of the engine its fix attempts again.
by_hand="${DISPATCH_BY_HAND:-}"
refuse() { echo "dispatch: refused to push $branch: $*" >&2; exit 1; }

plain_git() { # git in a repository of its own, so that no setting of the clone, the user or the session applies
  env -i PATH="$PATH" HOME=/dev/null GIT_CONFIG_NOSYSTEM=1 git -C "$tmp/tree" "$@"
}
review() { # prints the result as JSON
  local base prs ref objects
  # The variables of the hook tie git to the ticket's repository, and turn on the push guard.
  # shellcheck disable=SC2046
  unset $(git rev-parse --local-env-vars)
  # shellcheck source=/dev/null
  . "$engine/subscription-only.sh" || return
  base="$(git rev-parse -q --verify "refs/remotes/origin/$DISPATCH_BASE_BRANCH")" || return
  # A checkout of the commit, as in CI, because the files in the worktree can differ. It uses the objects of the clone.
  objects="$(git rev-parse --path-format=absolute --git-path objects)" && mkdir "$tmp/tree" && plain_git init -q &&
    printf '%s\n' "$objects" > "$tmp/tree/.git/objects/info/alternates" &&
    plain_git checkout -q --detach "$sha" || return
  # The same text as in CI. Before the pull request exists, that is only the commits and the diff.
  prs="$(gh pr list -R "$DISPATCH_GH_REPO" --head "$branch" --state open --json title,body,isCrossRepository)" || return
  { printf '%s' "$prs" | jq -r '.[] | select(.isCrossRepository != true) | .title, .body' &&
    plain_git log "$base..$sha" && plain_git diff --patch-with-raw "$base...$sha"; } > "$tmp/changes" || return
  ref="$(sed -nE 's|^ *uses: *pcold/actions/\.github/workflows/claude-review\.yml@([A-Za-z0-9][^[:space:]]*).*|\1|p' \
    "$tmp/tree/$DISPATCH_LOCAL_REVIEW" | head -n 1)"
  [ -n "$ref" ] || { echo "$DISPATCH_LOCAL_REVIEW does not use the review of pcold/actions" >&2; return 1; }
  git init -q "$tmp/action" && git -C "$tmp/action" fetch -q --depth 1 https://github.com/pcold/actions "$ref" &&
    git -C "$tmp/action" checkout -q FETCH_HEAD || return
  cd "$tmp/tree" && GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 node "$engine/local-review.mjs" "$tmp/action" \
    "$DISPATCH_LOCAL_REVIEW" "$tmp/changes" "$base" "$sha"
}

# A head keeps its result, so that a push that failed afterwards does not pay for another review.
record="$(jq -sc --arg head "$sha" --arg by_hand "$by_hand" '
    (last | select(.parks and $by_hand == "")) // ([.[] | select(.head == $head)] | last) // empty' \
  "$DISPATCH_REVIEWS" 2> /dev/null)"
if [ -z "$record" ]; then
  # Even if the review does not finish, the engine must see that the ticket needs one.
  : >> "$DISPATCH_REVIEWS" || refuse "could not write the local reviews"
  tmp="$(mktemp -d)" || refuse "no temporary directory"
  trap 'rm -rf "${tmp:?}"' EXIT
  echo "dispatch: reviewing $sha before the push. This can take many minutes." >&2
  result="$(review)" || refuse "the local review did not finish. Push again to repeat it."
  last="$(tail -n 1 "$DISPATCH_REVIEWS" 2> /dev/null)"
  # The same head twice in a row is one round. Two pushes of it can run at once.
  record="$(printf '%s' "$result" | jq -c --arg ticket "$(basename "$DISPATCH_REVIEWS" .reviews)" --arg head "$sha" \
    --argjson last "${last:-null}" --argjson fix_attempts "$fix_attempts" --arg by_hand "$by_hand" '
      {ticket: $ticket, time: (now | floor), head: $head, round: (if $by_hand != "" then 0
        elif ($last.defects // 0) == 0 then 1 elif $last.head == $head then $last.round else $last.round + 1 end)} + . |
      .parks = (.defects > 0 and .round > $fix_attempts)')"
  if [ -z "$record" ] || ! printf '%s\n' "$record" >> "$DISPATCH_REVIEWS"; then
    refuse "could not save the local review"
  fi
fi
read -r reviewed defects round parks verdict <<< "$(printf '%s' "$record" |
  jq -r '"\(.head) \(.defects) \(.round) \(.parks) \(.verdict)"')"
echo "dispatch: local review of $reviewed: $verdict, $defects DEFECT" >&2
printf '%s' "$record" | jq -r '.findings[] | "- \(.severity) at \(.path):\(.line): \(.body)"' >&2
[ "$defects" != 0 ] || exit 0
why="the local review found a DEFECT. Fix the findings, commit and push again."
# A head that already has a review can have it from the other kind of session.
if [ -n "$by_hand" ] || [ "$round" = 0 ]; then refuse "$why"; fi
[ "$parks" != true ] ||
  refuse "a DEFECT is left after fix attempt $fix_attempts of $fix_attempts, so the engine parks the ticket." \
    "End with DISPATCH_RESULT: parked review-cap"
refuse "$why This is fix attempt $round of $fix_attempts."
